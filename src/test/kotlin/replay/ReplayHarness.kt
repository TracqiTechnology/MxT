package replay

import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.preferences.bin.BinFilePreferences
import data.preferences.xdf.XdfFilePreferences
import data.writer.BinWriter
import domain.math.map.Map3d
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.junit.jupiter.api.Assumptions
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.prefs.Preferences
import kotlin.math.abs
import kotlin.math.max

/**
 * Session replay harness: drives the app's REAL data wiring, the way a user
 * session does, with no test-only state shortcuts.
 *
 *  - The XDF and BIN are loaded by setting the file preferences, exactly like the
 *    Configuration screen does. [XdfParser.init] and [BinParser.init] run their
 *    background collectors; nothing is injected with setMapListForTesting or
 *    setTableDefinitionsForTesting.
 *  - Writes go through [BinWriter.write], whose write event triggers the
 *    background re-parse. The harness waits until what the screens would show
 *    ([BinParser.mapList]) matches what is actually on disk.
 *  - Checks are the three replay oracles: the after-BIN bytes, typed value ==
 *    shown value, and no spill outside the written table.
 *
 * The harness deliberately uses only APIs that have existed since March 2026 so
 * the bug zoo can overlay it onto old commits (see tools/bug-zoo).
 *
 * The harness holds BinParser's parse lock while it writes or decodes for its own
 * oracle, so its own GraalJS use never overlaps the app's background re-parse.
 * The app's concurrency is still exercised; the harness just does not add races
 * of its own.
 */
object ReplayHarness {
    private val initialized = AtomicBoolean(false)
    private val prefsSnapshotted = AtomicBoolean(false)
    private val prefNodes = listOf(BinFilePreferences::class.java.name, XdfFilePreferences::class.java.name)
    private val savedPrefs = mutableMapOf<String, Map<String, String>>()

    const val DEFAULT_TIMEOUT_MS = 180_000L

    /**
     * Starts the app's background parsers, as Main.kt does. Normally once per JVM;
     * a test base that stops the collectors in teardown (ReplayTestBase) reports
     * that through [notifyCollectorsStopped], after which the next call restarts
     * them — so harness/zoo tests and stop-in-teardown tests can share one JVM in
     * either order. The preferences snapshot and its restoring shutdown hook are
     * still installed exactly once.
     */
    fun ensureStarted() {
        if (prefsSnapshotted.compareAndSet(false, true)) {
            snapshotPrefs()
            Runtime.getRuntime().addShutdownHook(Thread { restorePrefs() })
        }
        if (!initialized.compareAndSet(false, true)) return
        XdfParser.init()
        BinParser.init()
    }

    /**
     * Called by a test base whose teardown stopped XdfParser/BinParser collectors
     * (stopCollectorsForTesting()), so the next [ensureStarted] starts them again.
     */
    internal fun notifyCollectorsStopped() {
        initialized.set(false)
    }

    /**
     * Opens a session on private copies of [xdf] and [bin] (the originals are
     * never written). [xdfTransform] lets a test replay a file as the user had it
     * (e.g. re-encoded). [expectNamesFrom] is the XDF whose table names prove the
     * load finished; it defaults to [xdf].
     */
    fun open(
        xdf: File,
        bin: File,
        xdfTransform: ((ByteArray) -> ByteArray)? = null,
        expectNamesFrom: File = xdf,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS
    ): ReplaySession {
        ReplayFixtures.require(xdf)
        ReplayFixtures.require(bin)
        ensureStarted()
        val dir = Files.createTempDirectory("mxt-replay").toFile()
        val xdfCopy = File(dir, xdf.name)
        val binCopy = File(dir, bin.name)
        val xdfBytes = xdf.readBytes()
        xdfCopy.writeBytes(xdfTransform?.invoke(xdfBytes) ?: xdfBytes)
        bin.copyTo(binCopy)
        val expectedNames = XdfParser.parseToList(ByteArrayInputStream(expectNamesFrom.readBytes()))
            .second.map { it.tableName }
        val hidden = expectedNames.groupBy { it.lowercase() }.values.filter { it.size > 1 }
        if (hidden.isNotEmpty()) {
            println("FINDING: ${xdf.name} repeats ${hidden.size} table names (ignoring case); the app shows one of each: ${hidden.take(3)}")
        }
        return ReplaySession(dir, xdfCopy, binCopy, expectedNames, timeoutMs).also { it.load() }
    }

    internal fun parseMutex(): Mutex? = runCatching {
        val field = BinParser::class.java.getDeclaredField("parseMutex")
        field.isAccessible = true
        field.get(BinParser) as Mutex
    }.getOrNull()

    /** The BIN the app's map list was read from, or null on commits whose BinParser does not say. */
    @Suppress("UNCHECKED_CAST")
    internal fun mapSource(): StateFlow<File?>? = runCatching {
        BinParser::class.java.getMethod("getMapSource").invoke(BinParser) as StateFlow<File?>
    }.getOrNull()

    /**
     * The XDF [XdfParser] parsed the shown tables from, and the tables, or null on commits that do not tag them.
     * Read from the private flow by name, so this file keeps compiling where the bug zoo overlays it.
     */
    internal fun xdfDefinitionsWithSource(): Pair<File?, List<TableDefinition>>? = runCatching {
        val field = XdfParser::class.java.getDeclaredField("_definitionsWithSource")
        field.isAccessible = true
        val value = (field.get(XdfParser) as StateFlow<*>).value!!
        val getFile = value.javaClass.getMethod("getFile")
        val getDefinitions = value.javaClass.getMethod("getDefinitions")
        @Suppress("UNCHECKED_CAST")
        (getFile.invoke(value) as File?) to (getDefinitions.invoke(value) as List<TableDefinition>)
    }.getOrNull()

    /** The XDF the app's map list was decoded with, or null on commits whose BinParser does not say. */
    @Suppress("UNCHECKED_CAST")
    internal fun xdfSource(): StateFlow<File?>? = runCatching {
        val field = BinParser::class.java.getDeclaredField("_xdfSource")
        field.isAccessible = true
        field.get(BinParser) as StateFlow<File?>
    }.getOrNull()

    private fun snapshotPrefs() {
        for (node in prefNodes) {
            val p = Preferences.userRoot().node(node)
            savedPrefs[node] = p.keys().associateWith { p.get(it, "") }
        }
    }

    private fun restorePrefs() {
        for ((node, values) in savedPrefs) {
            runCatching {
                val p = Preferences.userRoot().node(node)
                p.clear()
                values.forEach { (k, v) -> p.put(k, v) }
                p.flush()
            }
        }
    }
}

/** Where the replay fixtures live. Default: the repository root (Gradle's test working dir). */
object ReplayFixtures {
    private val root: File = File(
        System.getProperty("mxt.replay.fixtures") ?: System.getenv("MXT_REPLAY_FIXTURES") ?: "."
    )

    /** When true (CI), a missing fixture fails the test instead of skipping it. */
    val strict: Boolean = (System.getProperty("mxt.replay.strict") ?: System.getenv("MXT_REPLAY_STRICT")) == "true"

    fun file(relative: String): File = File(root, relative)

    fun require(file: File) {
        if (file.exists()) return
        if (strict) throw AssertionError("Replay fixture missing: ${file.path}")
        Assumptions.assumeTrue(false, "Replay fixture not available: ${file.path}")
    }

    val MED17_404E_XDF get() = file("example/med17/404E/404E_normal.xdf")
    val MED17_404E_BIN get() = file("example/med17/404E/MED17_1_62_STOCK.bin")
    val MED9_XDF get() = file("example/med9/1K090711S.xdf")
    val MED9_BIN get() = file("example/med9/MED9_STOCK.bin")

    fun med17Log(name: String): File = file("example/med17/logs/$name")

    /** The tuner's DS1 logs (MED17.1.62, 404E). */
    val MED17_LOGS = listOf(
        "2023-05-19_21.08.33_log.csv",
        "2023-05-19_21.31.12_log.csv",
        "2024-05-19_00.38.06_log.csv",
        "2024-10-25_17.50.39_log.csv",
        "2025-01-21_16.24.32_log(1).csv",
        "2026-03-22_18.13.11_log.csv"
    )
}

class ReplaySession internal constructor(
    private val dir: File,
    val xdfFile: File,
    val binFile: File,
    private val expectedNames: List<String>,
    private val timeoutMs: Long
) : AutoCloseable {

    /** False when the app never produced the XDF's table definitions (load failed). */
    var xdfLoaded: Boolean = false
        private set

    /** The table definitions the app parsed from the XDF, as the screens see them. */
    val definitions: List<TableDefinition> get() = XdfParser.tableDefinitions.value

    /** What the screens show right now. */
    val shown: List<Pair<TableDefinition, Map3d>> get() = BinParser.mapList.value

    fun shown(def: TableDefinition): Map3d =
        shown.firstOrNull { it.first == def }?.second
            ?: throw AssertionError("'${def.tableName}' is not in the app's map list")

    fun shown(name: String): Pair<TableDefinition, Map3d> =
        shown.firstOrNull { it.first.tableName == name }
            ?: throw AssertionError("No table named '$name' in the app's map list")

    fun bytes(): ByteArray = binFile.readBytes()

    /**
     * Puts earlier bytes back on disk (under the parse lock), so one bad write does
     * not leak into the next check. The app is not told; its next write re-reads all.
     */
    fun restore(bytes: ByteArray) = withParseLock { binFile.writeBytes(bytes) }

    internal fun load() {
        XdfFilePreferences.setFile(xdfFile)
        val wantedXdf = xdfFile.canonicalFile
        xdfLoaded = waitUntil(timeoutMs) {
            // Two XDFs of one family have the same table names, so the names alone are also satisfied by the
            // previous XDF's tables: they must have been parsed from the selected XDF (#259).
            val tagged = ReplayHarness.xdfDefinitionsWithSource()
            if (tagged != null) tagged.first?.canonicalFile == wantedXdf && tagged.second.map { it.tableName } == expectedNames
            else definitions.map { it.tableName } == expectedNames
        }
        if (!xdfLoaded) return
        BinFilePreferences.setFile(binFile)
        awaitShownMatchesDisk()
    }

    /** Decodes [defs] from the bytes on disk with the app's own parser (under its parse lock). */
    fun decodeFromDisk(defs: List<TableDefinition>): List<Map3d> {
        val bytes = bytes()
        return withParseLock { BinParser.parseToList(ByteArrayInputStream(bytes), defs).map { it.second } }
    }

    /**
     * Waits until the app's map list was read from [binFile], contains every XDF table and
     * every table of [only], and, for [only] (default: everything shown), equals what is on
     * disk now. The source matters: another pair's list over an identical BIN holds the same
     * names and values.
     */
    fun awaitShownMatchesDisk(only: List<TableDefinition>? = null) {
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastChecked: Any? = null
        var lastProblem = "the map list stayed empty"
        val source = ReplayHarness.mapSource()
        val wanted = binFile.canonicalFile
        // A list decoded with another XDF's tables holds the same names (#259); only for a session on an XDF.
        val xdfSource = ReplayHarness.xdfSource().takeIf {
            xdfFile.extension.equals("xdf", ignoreCase = true) && XdfFilePreferences.file.value.canonicalFile == xdfFile.canonicalFile
        }
        val wantedXdf = xdfFile.canonicalFile
        while (System.currentTimeMillis() < deadline) {
            val readFrom = source?.value
            val current = shown
            // Read the source on both sides of the list, so the two belong together.
            val ours = source == null || (source.value == readFrom && readFrom?.canonicalFile == wanted)
            if (!ours && current.isNotEmpty()) {
                lastProblem = "the map list (${current.size} shown) is not from $binFile but from ${readFrom ?: "no file"}"
            }
            val decodedWith = xdfSource?.value
            val xdfOurs = xdfSource == null || decodedWith == null || decodedWith.canonicalFile == wantedXdf
            if (ours && !xdfOurs && current.isNotEmpty()) {
                lastProblem = "the map list (${current.size} shown) was decoded with the tables of $decodedWith, not of $xdfFile"
            }
            if (ours && xdfOurs && current !== lastChecked && current.isNotEmpty()) {
                lastChecked = current
                // The app keeps one table per name, ignoring case (BinParser.mergeDefinitions),
                // so an XDF that repeats a name in another case shows it once.
                val names = current.mapTo(HashSet()) { it.first.tableName.lowercase() }
                val missing = expectedNames.filter { it.lowercase() !in names }
                // A table that is not shown cannot be said to match the disk.
                val absent = only.orEmpty().filter { def -> current.none { it.first == def } }
                if (missing.isEmpty() && absent.isEmpty()) {
                    // Decode the same full list the app decoded: a table can borrow an axis
                    // from another table, so decoding a subset alone can differ.
                    val disk = decodeFromDisk(current.map { it.first })
                    val differing = current.indices.filter { i ->
                        (only == null || only.any { it == current[i].first }) && current[i].second != disk[i]
                    }
                    if (differing.isEmpty()) return
                    lastProblem = "${differing.size} shown maps differ from disk, first: " +
                        differing.take(3).joinToString("; ") { describeDifference(current[it].first.tableName, current[it].second, disk[it]) }
                } else if (missing.isNotEmpty()) {
                    lastProblem = "${missing.size} XDF tables missing from the map list (${current.size} shown), " +
                        "first: ${missing.take(3)}"
                } else {
                    lastProblem = absent.take(3).joinToString("; ") { "'${it.tableName}' is not in the app's map list" }
                }
            }
            Thread.sleep(50)
        }
        throw AssertionError(
            "Shown maps never matched the BIN on disk within ${timeoutMs}ms: $lastProblem"
        )
    }

    private fun describeDifference(name: String, shown: Map3d, disk: Map3d): String {
        fun first(label: String, a: Array<Double>, b: Array<Double>): String? {
            if (a.size != b.size) return "$label size ${a.size} vs ${b.size}"
            val i = a.indices.firstOrNull { a[it] != b[it] } ?: return null
            return "$label[$i] ${a[i]} vs ${b[i]}"
        }
        val where = first("x", shown.xAxis, disk.xAxis) ?: first("y", shown.yAxis, disk.yAxis)
            ?: if (shown.zAxis.size != disk.zAxis.size) "z rows ${shown.zAxis.size} vs ${disk.zAxis.size}"
            else shown.zAxis.indices.firstNotNullOfOrNull { r -> first("z[$r]", shown.zAxis[r], disk.zAxis[r]) }
        return "'$name' ${where ?: "equal content, unequal objects"} (shown vs disk)"
    }

    /** Writes through the app's BinWriter and waits for the background re-parse to show it. */
    fun write(def: TableDefinition, map: Map3d) {
        withParseLock { BinWriter.write(binFile, def, map) }
        awaitShownMatchesDisk(listOf(def))
    }

    /** Writes several tables back to back, as bulk apply does, then waits for the re-parse. */
    fun writeAll(writes: List<Pair<TableDefinition, Map3d>>) {
        for ((def, map) in writes) withParseLock { BinWriter.write(binFile, def, map) }
        awaitShownMatchesDisk(writes.map { it.first })
    }

    /**
     * Writes every table in [writes] back to back, collecting per-table failures
     * without aborting the batch, then waits once for the background re-parse to
     * reflect every table that succeeded.
     */
    fun writeAllCollectingFailures(writes: List<Pair<TableDefinition, Map3d>>): List<String> {
        val failures = mutableListOf<String>()
        val succeeded = mutableListOf<TableDefinition>()
        for ((def, map) in writes) {
            runCatching { withParseLock { BinWriter.write(binFile, def, map) } }
                .onSuccess { succeeded += def }
                .onFailure { failures += "'${def.tableName}': ${it.message}" }
        }
        if (succeeded.isNotEmpty()) awaitShownMatchesDisk(succeeded)
        return failures
    }

    private fun <T> withParseLock(block: () -> T): T {
        val mutex = ReplayHarness.parseMutex() ?: return block()
        return runBlocking { mutex.withLock { block() } }
    }

    override fun close() {
        dir.deleteRecursively()
    }

    private fun waitUntil(timeout: Long, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeout
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return true
            Thread.sleep(50)
        }
        return condition()
    }
}

/** The replay oracles. Each returns a list of human-readable problems (empty = pass). */
object ReplayOracles {

    /** Offsets of bytes that differ between two BIN images. */
    fun changedOffsets(before: ByteArray, after: ByteArray): List<Int> {
        require(before.size == after.size) { "BIN size changed: ${before.size} -> ${after.size}" }
        return before.indices.filter { before[it] != after[it] }
    }

    /** Typed == shown, value by value. [tolerance] defaults to exact (for values taken from the BIN). */
    fun typedEqualsShown(label: String, typed: Map3d, shown: Map3d, tolerance: (Double) -> Double = { 1e-9 * max(1.0, abs(it)) }): List<String> {
        val problems = mutableListOf<String>()
        fun axis(name: String, t: Array<Double>, s: Array<Double>) {
            if (t.isEmpty()) return
            if (t.size != s.size) { problems += "$label $name: typed ${t.size} points, shown ${s.size}"; return }
            for (i in t.indices) if (!(abs(t[i] - s[i]) <= tolerance(t[i]))) {
                problems += "$label $name[$i]: typed ${t[i]}, shown ${s[i]}"
                if (problems.size > 10) return
            }
        }
        axis("x", typed.xAxis, shown.xAxis)
        axis("y", typed.yAxis, shown.yAxis)
        if (typed.zAxis.size != shown.zAxis.size) problems += "$label z: typed ${typed.zAxis.size} rows, shown ${shown.zAxis.size}"
        else for (r in typed.zAxis.indices) {
            if (typed.zAxis[r].size != shown.zAxis[r].size) { problems += "$label z[$r]: typed ${typed.zAxis[r].size} cols, shown ${shown.zAxis[r].size}"; continue }
            for (c in typed.zAxis[r].indices) {
                val t = typed.zAxis[r][c]; val s = shown.zAxis[r][c]
                if (!(abs(t - s) <= tolerance(t))) {
                    problems += "$label z[$r][$c]: typed $t, shown $s"
                    if (problems.size > 10) return problems
                }
            }
        }
        return problems
    }

    /**
     * No spill: every table except [written] (and tables that share its bytes)
     * decodes to the same values before and after.
     */
    fun noSpill(
        session: ReplaySession,
        written: List<TableDefinition>,
        before: List<Map3d>,
        all: List<TableDefinition>
    ): List<String> {
        val after = session.decodeFromDisk(all)
        val problems = mutableListOf<String>()
        for (i in all.indices) {
            val def = all[i]
            if (written.any { it == def || sharesBytes(def, it) }) continue
            if (before[i] != after[i]) {
                problems += "'${def.tableName}' changed although only ${written.size} other table(s) were written"
                if (problems.size > 20) break
            }
        }
        return problems
    }

    /** Upper bound on how many bytes a write of [def] may change. */
    /**
     * Splits the changed bytes of an unchanged write into one-raw-count rounding drift
     * inside the table's own z cells (the open round-trip bug class) and anything else.
     * Returns (drifted cells, other changed bytes).
     */
    fun splitDrift(def: TableDefinition, before: ByteArray, after: ByteArray): Pair<Int, List<Int>> {
        val z = def.zAxis
        val size = max(1, z.sizeBits / 8)
        val end = z.address + max(z.rowCount, 1) * max(z.columnCount, 1) * size
        val changed = changedOffsets(before, after)
        val (inZ, outside) = changed.partition { it >= z.address && it < end }
        fun raw(b: ByteArray, at: Int): Long = (0 until size).fold(0L) { acc, k ->
            val i = if (z.lsbFirst) at + size - 1 - k else at + k
            (acc shl 8) or (b[i].toLong() and 0xff)
        }
        val cells = inZ.map { it - Math.floorMod(it - z.address, size) }.distinct()
        val modulus = 1L shl (8 * size)
        fun countDiff(at: Int): Long = abs(raw(before, at) - raw(after, at)).let { minOf(it, modulus - it) } // signed wrap
        val (drift, big) = cells.partition { !z.isFloat && countDiff(it) <= 1 }
        return drift.size to (outside + inZ.filter { o -> big.any { o >= it && o < it + size } })
    }

    fun maxBytesFor(def: TableDefinition, withAxes: Boolean): Int {
        fun bytes(count: Int, bits: Int) = count * max(1, bits / 8)
        val z = def.zAxis
        var total = bytes(max(z.rowCount, 1) * max(z.columnCount, 1), z.sizeBits)
        if (withAxes) {
            def.xAxis?.let { total += bytes(max(it.indexCount, 1), it.sizeBits) }
            def.yAxis?.let { total += bytes(max(it.indexCount, 1), it.sizeBits) }
        }
        return total
    }

    private fun span(def: TableDefinition): IntRange {
        val z = def.zAxis
        val start = listOfNotNull(z.address, def.xAxis?.address, def.yAxis?.address).filter { it > 0 }.minOrNull() ?: z.address
        val end = z.address + max(z.rowCount, 1) * max(z.columnCount, 1) * max(1, z.sizeBits / 8)
        return start until max(end, start + 1)
    }

    /** True when [a] reads any address inside [b]'s data span (aliases, axis helper tables). */
    fun sharesBytes(a: TableDefinition, b: TableDefinition): Boolean {
        val s = span(b)
        return listOfNotNull(a.zAxis.address, a.xAxis?.address, a.yAxis?.address).any { it in s } ||
            listOfNotNull(b.zAxis.address, b.xAxis?.address, b.yAxis?.address).any { it in span(a) }
    }

    /** z rotated one column (or one row for single-column maps): every value is one the BIN already holds. */
    fun rotateZ(map: Map3d): Map3d {
        val z = map.zAxis
        val rotated = if (z.isNotEmpty() && z[0].size > 1) {
            Array(z.size) { r -> Array(z[r].size) { c -> z[r][(c + 1) % z[r].size] } }
        } else {
            Array(z.size) { r -> z[(r + 1) % z.size].copyOf() }
        }
        return Map3d(map.xAxis, map.yAxis, rotated)
    }
}

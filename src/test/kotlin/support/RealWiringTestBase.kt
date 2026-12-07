package support

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.preferences.SharedAxisPreferences
import data.preferences.bin.BinFilePreferences
import data.preferences.platform.EcuPlatformPreference
import data.preferences.xdf.XdfFilePreferences
import data.profile.ConfigurationProfile
import data.profile.ProfileManager
import domain.math.map.Map3d
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest

/**
 * Base for real-wiring end-to-end tests (bug #15 TESTS requirement): the XDF
 * and BIN are loaded the way the app loads them — through
 * [XdfFilePreferences]/[BinFilePreferences] with [XdfParser.init] and
 * [BinParser.init] collectors running. No `set*ForTesting` anywhere.
 *
 * Subclasses must be tagged `@Tag("replay")`.
 */
abstract class RealWiringTestBase(
    private val platform: EcuPlatform,
    private val xdfRelPath: String,
    private val binRelPath: String,
    private val profileResource: String,
    /** A table title that must be present once THIS platform's parse lands. */
    private val probeTable: String
) {
    companion object {
        val PROJECT_ROOT: File = File(System.getProperty("user.dir"))

        // MED17 404E
        const val MED17_XDF = "example/med17/404E/404E_normal.xdf"
        const val MED17_BIN = "example/med17/404E/MED17_1_62_STOCK.bin"
        const val MED17_PROFILE = "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json"
        const val KFMIOP_TITLE = "Opt eng tq"
        const val KFMIRL_TITLE = "Tgt filling"
        const val KFZWOP_TITLE = "Opt model ref ignition"
        const val KFZW_TITLE = "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 0"

        // ME7 551M
        const val ME7_XDF = "example/me7/xdf/8D0907551M-20190711.xdf"
        const val ME7_BIN = "example/me7/bin/8D0907551M-0002.bin"
        const val ME7_PROFILE = "/profiles/MBox.mxtprofile.json"

        private val profileJson = Json { ignoreUnknownKeys = true }

        const val DEFAULT_TIMEOUT_MS = 120_000L

        // Table names each XDF parses to, computed once per JVM (a 6 MB XDF
        // takes seconds to parse) and used to recognise when the app's own
        // collector has published THIS file's definitions.
        private val expectedNamesByXdf = mutableMapOf<String, List<String>>()

        private fun expectedTableNames(xdf: File): List<String> = synchronized(expectedNamesByXdf) {
            expectedNamesByXdf.getOrPut(xdf.canonicalPath) {
                XdfParser.parseToList(java.io.ByteArrayInputStream(xdf.readBytes())).second.map { it.tableName }
            }
        }
    }

    private lateinit var globalState: GlobalTestStateSnapshot
    /** The open car's draft BIN: every write of the session lands here; R0 stays at [stockBinCopy]'s bytes. */
    protected lateinit var tempBinFile: File
    private var draftCar: DraftTestCar? = null
    protected lateinit var stockBinCopy: File
    protected lateinit var profile: ConfigurationProfile

    protected val xdfFile get() = File(PROJECT_ROOT, xdfRelPath)
    protected val stockBinFile get() = File(PROJECT_ROOT, binRelPath)

    /**
     * Waits for any in-flight background re-parse: a parse already running
     * when the previous test ended would otherwise publish a stale mapList
     * into this test (see BinParser.stopCollectorsForTesting's rationale).
     */
    private fun awaitParseQuiescence() {
        val mutex = replay.ReplayHarness.parseMutex() ?: return
        runBlocking { mutex.withLock { } }
    }

    @BeforeTest
    open fun setUp() {
        awaitParseQuiescence()
        globalState = GlobalTestStateSnapshot.capture()
        SharedAxisPreferences.clear()
        EcuPlatformPreference.platform = platform

        // MED17 fixtures are private (#122): resolve through PrivateTestData so a
        // missing install skips (or fails when CI requires it) instead of
        // asserting on raw files. ME7 fixtures are still in-repo.
        val resolvedXdf = if (xdfRelPath.startsWith("example/med17/")) PrivateTestData.file(xdfRelPath)
            else xdfFile.also { replay.ReplayFixtures.require(it) }
        // MXT_REPLAY_MED17_BIN=/abs/path.bin replays the MED17 suite on another
        // 404E BIN (e.g. a tuned file from the private me7-internal corpus).
        val med17BinOverride = System.getenv("MXT_REPLAY_MED17_BIN")?.takeIf { it.isNotBlank() }
        val resolvedBin = when {
            binRelPath.startsWith("example/med17/") && med17BinOverride != null ->
                File(med17BinOverride).also { replay.ReplayFixtures.require(it) }
            binRelPath.startsWith("example/med17/") -> PrivateTestData.file(binRelPath)
            else -> stockBinFile.also { replay.ReplayFixtures.require(it) }
        }

        val source = File.createTempFile("replay_test_", ".bin")
        resolvedBin.copyTo(source, overwrite = true)
        stockBinCopy = File.createTempFile("replay_stock_", ".bin")
        resolvedBin.copyTo(stockBinCopy, overwrite = true)

        // Drive the app's own wiring: file preferences + init() collectors.
        // ReplayHarness (#125) owns the once-per-JVM init so the bug-zoo and
        // these tests never start duplicate collectors.
        XdfFilePreferences.setFile(resolvedXdf)
        draftCar = DraftTestCar.start(source)
        source.delete()
        tempBinFile = draftCar!!.draftBin
        replay.ReplayHarness.ensureStarted()

        // Await THIS XDF's parse, then apply the profile so map preferences
        // resolve against it. The parser's StateFlow does not re-emit a list
        // equal to the current one, and the previous test (a #125 replay/zoo
        // session, or another platform) may have left other definitions, so
        // wait for exactly this XDF's table names rather than "non-empty".
        val expectedNames = expectedTableNames(resolvedXdf)
        awaitTableDefinitions { defs -> defs.map { it.tableName } == expectedNames }
        val stream = ProfileManager::class.java.getResourceAsStream(profileResource)
            ?: error("Profile not found on classpath: $profileResource")
        profile = profileJson.decodeFromString(
            ConfigurationProfile.serializer(), stream.bufferedReader().readText()
        )
        ProfileManager.applyProfile(profile)

        // Await the app adopting this test's BIN before any screen is
        // composed. A map list left by the previous session can be EQUAL to
        // this one (same stock BIN), and an equal list is never re-emitted, so
        // identity cannot prove the parse landed: wait until the parser's
        // collector has switched to this file, let its parse finish, then
        // require the shown probe table to match the bytes on disk.
        awaitCondition("BinParser to adopt ${tempBinFile.path}") {
            currentParserBinFile()?.canonicalPath == tempBinFile.canonicalPath
        }
        awaitParseQuiescence()
        val probeDef = XdfParser.tableDefinitions.value.first { it.tableName == probeTable }
        val probeOnDisk = decodeFromDisk(tempBinFile, probeDef)
        awaitMapList { maps ->
            maps.any { it.first == probeDef && it.second == probeOnDisk && it.second.zAxis.isNotEmpty() }
        }
    }

    /** The BIN file BinParser's collector currently parses (private state, read like ReplayHarness reads parseMutex). */
    private fun currentParserBinFile(): File? = runCatching {
        val field = BinParser::class.java.getDeclaredField("binaryFile")
        field.isAccessible = true
        field.get(BinParser) as File
    }.getOrNull()

    /** Decodes [def] from [file] with the app's own parser, under its parse lock. */
    private fun decodeFromDisk(file: File, def: TableDefinition): Map3d {
        val bytes = file.readBytes()
        val decode = { BinParser.parseToList(java.io.ByteArrayInputStream(bytes), listOf(def)).single().second }
        val mutex = replay.ReplayHarness.parseMutex() ?: return decode()
        return runBlocking { mutex.withLock { decode() } }
    }

    private fun awaitCondition(what: String, timeoutMs: Long = DEFAULT_TIMEOUT_MS, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(25)
        }
        if (!condition()) throw AssertionError("Timed out after ${timeoutMs}ms waiting for $what")
    }

    @AfterTest
    open fun tearDown() {
        // Let any re-parse started by this test's writes finish before the
        // global state is restored, so it cannot publish into the next test.
        awaitParseQuiescence()
        draftCar?.close()
        draftCar = null
        if (::stockBinCopy.isInitialized && stockBinCopy.exists()) stockBinCopy.delete()
        if (::globalState.isInitialized) globalState.restore()
        awaitParseQuiescence()
    }

    protected fun awaitTableDefinitions(
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        predicate: (List<TableDefinition>) -> Boolean
    ): List<TableDefinition> = runBlocking {
        withTimeout(timeoutMs) { XdfParser.tableDefinitions.first { predicate(it) } }
    }

    protected fun awaitMapList(
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        predicate: (List<Pair<TableDefinition, Map3d>>) -> Boolean
    ): List<Pair<TableDefinition, Map3d>> = try {
        runBlocking {
            withTimeout(timeoutMs) { BinParser.mapList.first { predicate(it) } }
        }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        val current = BinParser.mapList.value
        val bin = BinFilePreferences.file.value
        val xdf = XdfFilePreferences.file.value
        throw AssertionError(
            "awaitMapList timed out after ${timeoutMs}ms. mapList=${current.size} tables " +
                "(first: ${current.take(2).map { it.first.tableName }}), " +
                "bin=${bin.path} exists=${bin.exists()}, xdf=${xdf.path} exists=${xdf.exists()}, " +
                "xdfDefs=${XdfParser.tableDefinitions.value.size}, " +
                "xdfParseError=${XdfParser.parseError.value}",
            e
        )
    }

    /** The currently parsed map for an exact table title, or null. */
    protected fun parsedMap(title: String): Pair<TableDefinition, Map3d>? =
        BinParser.mapList.value.find { it.first.tableName == title }

    /** Await the app's own re-parse after a write until [predicate] holds for [title]. */
    protected fun awaitParsedMap(
        title: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        predicate: (Map3d) -> Boolean
    ): Map3d = runBlocking {
        withTimeout(timeoutMs) {
            BinParser.mapList
                .first { list -> list.find { it.first.tableName == title }?.second?.let(predicate) == true }
                .find { it.first.tableName == title }!!.second
        }
    }

    protected fun readBinBytes(file: File, address: Long, length: Int): ByteArray {
        val bytes = ByteArray(length)
        java.io.RandomAccessFile(file, "r").use { raf ->
            raf.seek(address)
            raf.readFully(bytes)
        }
        return bytes
    }

    protected fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }
}

/** MED17 404E stock-BIN real-wiring base (private fixtures, #122). */
@RequiresPrivateTestData
abstract class Med17RealWiringTestBase : RealWiringTestBase(
    EcuPlatform.MED17,
    RealWiringTestBase.MED17_XDF,
    RealWiringTestBase.MED17_BIN,
    RealWiringTestBase.MED17_PROFILE,
    probeTable = RealWiringTestBase.KFZW_TITLE
)

/** ME7 551M stock-BIN real-wiring base. */
abstract class Me7RealWiringTestBase : RealWiringTestBase(
    EcuPlatform.ME7,
    RealWiringTestBase.ME7_XDF,
    RealWiringTestBase.ME7_BIN,
    RealWiringTestBase.ME7_PROFILE,
    probeTable = "KFZWOP"
)

package replay

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.preferences.bin.BinFilePreferences
import data.preferences.platform.EcuPlatformPreference
import data.preferences.xdf.XdfFilePreferences
import domain.math.map.Map3d
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Switching to a car whose XDF has the same table names as the previous one's but other addresses or equations
 * (the 404A -> 404E -> 404G step of the real-file sweep, #250). The new XDF takes a moment to parse; until it has,
 * [XdfParser.tableDefinitions] still holds the previous XDF's tables. A BIN chosen in that window must not be
 * published decoded with them: the screens would show it with the old XDF's addresses and equations, and a write
 * from them would put those into the new BIN.
 *
 * The 404E XDF is the one the app is switched to. The previous XDF is a copy of it with one table's z equation
 * changed (`X*0.0078125-0.0` -> `X*0.015625-0.0`), so both have the same table names and that one table differs.
 * The new XDF's parse is held back (collector stopped) for the time the switch is observed.
 */
class XdfSwitchReplayTest : ReplayTestBase() {

    private class Files4(val dir: File, val real: File, val variant: File, val first: File, val second: File)

    @Test
    fun `a BIN chosen before the new XDF is parsed is not published with the previous XDF's tables`() = withFiles { f ->
        val realDefs = XdfParser.parseToList(ByteArrayInputStream(f.real.readBytes())).second
        val variantDefs = XdfParser.parseToList(ByteArrayInputStream(f.variant.readBytes())).second
        val (probe, variantProbe) = probeOf(realDefs, variantDefs)

        // The previous car: the variant XDF with the BIN, until the app shows that.
        XdfFilePreferences.setFile(f.variant)
        BinFilePreferences.setFile(f.first)
        awaitFlowUntil("the first BIN decoded with the previous XDF") {
            BinParser.mapSource.value == f.first && BinParser.mapList.value.any { it.first == variantProbe }
        }

        // The new XDF's parse has not finished.
        XdfParser.stopCollectorsForTesting()
        val published = Collections.synchronizedList(mutableListOf<Pair<File, List<Pair<TableDefinition, Map3d>>>>())
        val recorder = CoroutineScope(Dispatchers.Unconfined)
        recorder.launch {
            // publish sets the list before the source, so each value is read with the list it names.
            BinParser.mapSource.filterNotNull().collect { source -> published += source to BinParser.mapList.value }
        }
        try {
            // The switch: both preferences, as File > Open car does.
            XdfFilePreferences.setFile(f.real)
            BinFilePreferences.setFile(f.second)
            Thread.sleep(OBSERVE_MS)

            // The new XDF's parse finishes.
            XdfParser.init()
            awaitFlowUntil("the second BIN decoded with the new XDF") {
                BinParser.mapSource.value == f.second && BinParser.mapList.value.any { it.first == probe }
            }
        } finally {
            recorder.cancel()
        }

        val ofSecond = published.filter { it.first == f.second }
        val stale = ofSecond.filter { (_, list) -> list.any { it.first == variantProbe } }
        assertTrue(
            stale.isEmpty(),
            "${stale.size} of ${ofSecond.size} publications of ${f.second.name} held the previous XDF's table " +
                "'${probe.tableName}' (z ${variantProbe.zAxis.equation}) instead of the selected XDF's " +
                "(z ${probe.zAxis.equation})"
        )

        val shown = BinParser.mapList.value
        val shownNames = shown.mapTo(HashSet()) { it.first.tableName.lowercase() }
        val missing = realDefs.map { it.tableName }.filter { it.lowercase() !in shownNames }
        assertTrue(missing.isEmpty(), "${missing.size} of the XDF's tables are not shown, first: ${missing.take(3)}")
        val expected = decode(f.second, realDefs).first { it.first == probe }.second
        val actual = assertNotNull(shown.firstOrNull { it.first == probe }, "'${probe.tableName}' is shown").second
        assertTrue(
            expected.zAxis.contentDeepEquals(actual.zAxis),
            "'${probe.tableName}' z as decoded from ${f.second.name} with the selected XDF"
        )
    }

    /** The switch with nothing held back: both files open and the full list is published, as before. */
    @Test
    fun `a BIN chosen with its XDF is published with every table of that XDF`() = withFiles { f ->
        val realDefs = XdfParser.parseToList(ByteArrayInputStream(f.real.readBytes())).second
        val (probe, _) = probeOf(realDefs, XdfParser.parseToList(ByteArrayInputStream(f.variant.readBytes())).second)
        XdfFilePreferences.setFile(f.real)
        BinFilePreferences.setFile(f.first)
        awaitFlowUntil("the BIN decoded with the XDF") {
            BinParser.mapSource.value == f.first && BinParser.mapList.value.any { it.first == probe }
        }
        val shown = BinParser.mapList.value
        val shownNames = shown.mapTo(HashSet()) { it.first.tableName.lowercase() }
        val missing = realDefs.map { it.tableName }.filter { it.lowercase() !in shownNames }
        assertTrue(missing.isEmpty(), "${missing.size} of the XDF's tables are not shown, first: ${missing.take(3)}")
    }

    // ── helpers ───────────────────────────────────────────────────────────

    private companion object {
        /** Long enough for a publish of the 15 ms MED17 parse to land, far longer than it needs. */
        const val OBSERVE_MS = 3_000L
        const val ORIGINAL_EQUATION = "X*0.0078125-0.0"
        const val CHANGED_EQUATION = "X*0.015625-0.0"
    }

    /**
     * The first table the app shows that the two XDFs define differently, as (selected XDF's, previous XDF's).
     * The app keeps one table per name (BinParser.mergeDefinitions), so both lists are merged the way it does
     * before they are compared; with the same names they merge to the same tables in the same order.
     */
    private fun probeOf(real: List<TableDefinition>, variant: List<TableDefinition>): Pair<TableDefinition, TableDefinition> {
        assertEquals(real.map { it.tableName }, variant.map { it.tableName }, "the two XDFs must have the same tables")
        val shownReal = BinParser.mergeDefinitions(real, emptyList())
        val shownVariant = BinParser.mergeDefinitions(variant, emptyList())
        assertEquals(shownReal.map { it.tableName }, shownVariant.map { it.tableName })
        val i = shownReal.indices.first { shownReal[it] != shownVariant[it] }
        return shownReal[i] to shownVariant[i]
    }

    /** Waits for [condition], failing when it does not hold within the harness' load timeout. */
    private fun awaitFlowUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + ReplayHarness.DEFAULT_TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(25)
        }
        fail("Timed out waiting for $what")
    }

    private fun decode(bin: File, defs: List<TableDefinition>): List<Pair<TableDefinition, Map3d>> {
        val bytes = bin.readBytes()
        val mutex = assertNotNull(ReplayHarness.parseMutex(), "BinParser's parse lock")
        return runBlocking { mutex.withLock { BinParser.parseToList(ByteArrayInputStream(bytes), defs) } }
    }

    private fun withFiles(block: (Files4) -> Unit) {
        val xdf = ReplayFixtures.MED17_404E_XDF
        val bin = ReplayFixtures.MED17_404E_BIN
        ReplayFixtures.require(xdf)
        ReplayFixtures.require(bin)
        val dir = Files.createTempDirectory("mxt-xdf-switch").toFile()
        try {
            val xdfText = String(xdf.readBytes(), Charsets.ISO_8859_1)
            // The first table's z equation: the first MATH after the first z axis.
            val zAt = xdfText.indexOf("<XDFAXIS id=\"z\">")
            val at = xdfText.indexOf("<MATH equation=\"$ORIGINAL_EQUATION\"", zAt)
            assertTrue(zAt >= 0 && at > zAt, "the 404E XDF no longer has the equation this test changes")
            val changed = xdfText.replaceRange(at, at + "<MATH equation=\"$ORIGINAL_EQUATION\"".length, "<MATH equation=\"$CHANGED_EQUATION\"")
            val real = File(dir, "404E_real.xdf").also { it.writeBytes(xdf.readBytes()) }
            val variant = File(dir, "404E_previous.xdf").also { it.writeBytes(changed.toByteArray(Charsets.ISO_8859_1)) }
            val first = bin.copyTo(File(dir, "first.bin"))
            val second = bin.copyTo(File(dir, "second.bin"))
            EcuPlatformPreference.platform = EcuPlatform.MED17
            block(Files4(dir, real, variant, first, second))
        } finally {
            dir.deleteRecursively()
        }
    }
}

package replay

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.preferences.bin.BinFilePreferences
import data.preferences.platform.EcuPlatformPreference
import data.preferences.xdf.XdfFilePreferences
import domain.math.map.Map3d
import kotlinx.coroutines.flow.StateFlow
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * What BinParser does after a parse throws (#202), and when the same BIN path is chosen again (#203).
 *
 * The 551M 0002 BIN with the 2019 XDF. KFZW z[0][8] is the signed byte at 0x11C7A x 0.75: `f2` = -14 -> -10.5, and
 * with that byte set by hand to `f3` = -13 -> -9.75 (derivation in [ConfigurationW6]). A copy of the XDF with KFZW's
 * z equation `0.750000 * X` -> `0.375000 * X` shows -14 x 0.375 = -5.25 there.
 *
 * The XDF that makes the parser throw is a copy with one axis's `<indexcount>` set to -1: reading that axis
 * allocates an array of negative size, which is not an IOException.
 */
class BinParserResilienceAndReopenReplayTest : ReplayTestBase() {

    private companion object {
        val XDF = ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf")
        val BIN = ReplayFixtures.file("example/me7/bin/8D0907551M-0002.bin")
        const val OFFSET = 0x11C7A
        const val TIMEOUT_MS = 60_000L
    }

    @AfterTest
    fun clearPreferences() {
        XdfFilePreferences.clear()
        BinFilePreferences.clear()
    }

    @Test
    fun `a definition that makes the parser throw does not stop the next XDF from being read`() {
        ReplayFixtures.require(XDF); ReplayFixtures.require(BIN)
        withTemp { dir ->
            val throwing = File(dir, "throwing.xdf").also { it.writeBytes(xdfThatThrows(XDF)) }
            val other = File(dir, "other.xdf").also { it.writeBytes(xdfWithKfzwEquation(XDF, "0.375000 * X")) }
            ReplayHarness.open(XDF, BIN).use { s ->
                assertEquals(-10.5, kfzwCell(), "KFZW z[0][8] with the first XDF")

                val before = tables()
                XdfFilePreferences.setFile(throwing)
                awaitUntil("the throwing XDF parsed") { tables() !== before }
                Thread.sleep(2_000) // the BIN read with those tables runs and throws

                XdfFilePreferences.setFile(other)
                awaitUntil("the BIN decoded with the next XDF, after the one that made the parse throw") {
                    ReplayHarness.mapSource()?.value?.canonicalFile == s.binFile.canonicalFile && kfzwCell() == -5.25
                }
            }
        }
    }

    @Test
    fun `a parse that throws is published as the parse error and the next read clears it`() {
        ReplayFixtures.require(XDF); ReplayFixtures.require(BIN)
        withTemp { dir ->
            val throwing = File(dir, "throwing.xdf").also { it.writeBytes(xdfThatThrows(XDF)) }
            ReplayHarness.open(XDF, BIN).use { s ->
                val error = assertNotNull(parseError(), "BinParser.parseError (not on this commit)")
                assertNull(error.value, "no error while the shown maps were read cleanly")

                XdfFilePreferences.setFile(throwing)
                awaitUntil("the parse error of the throwing XDF") { error.value != null }

                XdfFilePreferences.setFile(s.xdfFile)
                awaitUntil("the error cleared by the next read") {
                    error.value == null && ReplayHarness.mapSource()?.value?.canonicalFile == s.binFile.canonicalFile && kfzwCell() == -10.5
                }
            }
        }
    }

    @Test
    fun `choosing the same BIN path again reads the file's bytes from disk again`() {
        ReplayFixtures.require(XDF); ReplayFixtures.require(BIN)
        ReplayHarness.open(XDF, BIN).use { s ->
            assertEquals(-10.5, kfzwCell(), "KFZW z[0][8] as first read")
            val changed = s.bytes().also { it[OFFSET] = 0xF3.toByte() }
            s.restore(changed) // changed outside MxT; the app is not told

            // File > Open Bin... with the path that is already open.
            BinFilePreferences.setFile(File(s.binFile.path))

            awaitUntil("KFZW z[0][8] read from the changed file") { kfzwCell() == -9.75 }
        }
    }

    // ── helpers ───────────────────────────────────────────────────────────────────────────────────────────────

    /** BinParser.parseError, or null on a commit that has none. */
    @Suppress("UNCHECKED_CAST")
    private fun parseError(): StateFlow<String?>? = runCatching {
        BinParser::class.java.getMethod("getParseError").invoke(BinParser) as StateFlow<String?>
    }.getOrNull()

    private fun tables(): List<TableDefinition> = data.parser.xdf.XdfParser.tableDefinitions.value

    private fun kfzwCell(list: List<Pair<TableDefinition, Map3d>> = BinParser.mapList.value): Double? =
        list.firstOrNull { it.first.tableName == "KFZW" }?.second?.zAxis?.get(0)?.get(8)

    private fun awaitUntil(what: String, condition: () -> Boolean) {
        val deadline = System.currentTimeMillis() + TIMEOUT_MS
        while (System.currentTimeMillis() < deadline) {
            if (condition()) return
            Thread.sleep(25)
        }
        fail("Timed out waiting for $what; KFZW z[0][8] shown: ${kfzwCell()}, maps shown: ${BinParser.mapList.value.size}")
    }

    private fun withTemp(block: (File) -> Unit) {
        val dir = Files.createTempDirectory("mxt-resilience").toFile()
        try { EcuPlatformPreference.platform = EcuPlatform.ME7; block(dir) } finally { dir.deleteRecursively() }
    }

    /** [xdf] with the x axis of the "Ignition angle map" KFZW given an index count of -1. */
    private fun xdfThatThrows(xdf: File): ByteArray {
        val text = String(xdf.readBytes(), Charsets.ISO_8859_1)
        val table = text.indexOf("<description>Ignition angle map</description>")
        val x = text.indexOf("<indexcount>12</indexcount>", table)
        assertTrue(table > 0 && x > table, "the XDF no longer has the axis this test changes")
        return text.replaceRange(x, x + "<indexcount>12</indexcount>".length, "<indexcount>-1</indexcount>")
            .toByteArray(Charsets.ISO_8859_1)
    }

    private fun xdfWithKfzwEquation(xdf: File, equation: String): ByteArray {
        val text = String(xdf.readBytes(), Charsets.ISO_8859_1)
        val table = text.indexOf("<description>Ignition angle map</description>")
        val z = text.indexOf("<XDFAXIS id=\"z\">", table)
        val at = text.indexOf("<MATH equation=\"0.750000 * X\">", z)
        assertTrue(table > 0 && z > table && at > z, "the XDF no longer has the equation this test changes")
        return text.replaceRange(at, at + "<MATH equation=\"0.750000 * X\">".length, "<MATH equation=\"$equation\">")
            .toByteArray(Charsets.ISO_8859_1)
    }
}

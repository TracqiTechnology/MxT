package replay

import data.model.EcuPlatform
import data.parser.xdf.XdfParser
import data.preferences.bin.BinFilePreferences
import data.preferences.platform.EcuPlatformPreference
import data.preferences.xdf.XdfFilePreferences
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * [ReplaySession.load] must not take the previous XDF's tables for the selected XDF's (#259).
 *
 * Two XDFs of one family have the same table names, so a wait on the names alone is satisfied by the tables that
 * are still shown from the previous XDF. Here the previous XDF is a copy of the 404E one with one table's z equation
 * changed (`X*0.0078125-0.0` -> `X*0.015625-0.0`), and the XDF parser's collector is stopped, so the selected XDF
 * is never parsed: the load must then report that the XDF did not load.
 */
class ReplayHarnessXdfSourceTest : ReplayTestBase() {

    @AfterTest
    fun clearPreferences() {
        XdfFilePreferences.clear()
        BinFilePreferences.clear()
    }

    @Test
    fun `load does not accept the previous XDF's tables, which have the same names, as the selected XDF's`() {
        val xdf = ReplayFixtures.MED17_404E_XDF
        val bin = ReplayFixtures.MED17_404E_BIN
        ReplayFixtures.require(xdf); ReplayFixtures.require(bin)
        val dir = Files.createTempDirectory("mxt-harness-xdf-source").toFile()
        try {
            EcuPlatformPreference.platform = EcuPlatform.MED17
            val text = String(xdf.readBytes(), Charsets.ISO_8859_1)
            val zAt = text.indexOf("<XDFAXIS id=\"z\">")
            val at = text.indexOf("<MATH equation=\"X*0.0078125-0.0\"", zAt)
            assertTrue(zAt >= 0 && at > zAt, "the 404E XDF no longer has the equation this test changes")
            val previous = File(dir, "404E_previous.xdf").also {
                it.writeBytes(text.replaceRange(at, at + "<MATH equation=\"X*0.0078125-0.0\"".length, "<MATH equation=\"X*0.015625-0.0\"")
                    .toByteArray(Charsets.ISO_8859_1))
            }

            // The previous car: its XDF and BIN, loaded by the app.
            ReplayHarness.open(previous, bin).use { first -> assertTrue(first.xdfLoaded, "the previous XDF loads") }

            // The next XDF's parse does not run.
            XdfParser.stopCollectorsForTesting()
            try {
                val outcome = runCatching { ReplayHarness.open(xdf, bin, timeoutMs = 5_000L) }
                val loaded = outcome.getOrNull()
                outcome.exceptionOrNull()?.let {
                    throw AssertionError("load() took the previous XDF's tables for the selected XDF's and went on to read the BIN: ${it.message}")
                }
                loaded!!.use { assertFalse(it.xdfLoaded, "xdfLoaded, with the selected XDF never parsed") }
            } finally {
                XdfParser.init()
            }

            // With the parser running, the same load succeeds.
            ReplayHarness.open(xdf, bin).use { assertEquals(true, it.xdfLoaded, "the selected XDF loads once it is parsed") }
        } finally {
            dir.deleteRecursively()
        }
    }
}

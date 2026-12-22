package replay

import data.model.EcuPlatform
import support.TestCarFixture
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * A car whose XDF ends after its last table, with no closing `</XDFFORMAT>`, as every MED17 "big" XDF does.
 * The app must show that car's maps exactly as it does with the closed file.
 */
class UnclosedXdfReplayTest : ReplayTestBase() {

    @Test
    fun `a car with an XDF that never closes its root shows every map of the BIN`() {
        val xdf = ReplayFixtures.file("example/me7/xdf/8D0907551M-20190711.xdf")
        val bin = ReplayFixtures.file("example/me7/bin/8D0907551M-0002.bin")
        ReplayFixtures.require(xdf)
        ReplayFixtures.require(bin)
        val dir = Files.createTempDirectory("mxt-unclosed-xdf").toFile()
        try {
            val whole = xdf.readText(Charsets.ISO_8859_1)
            val closeTag = "</XDFFORMAT>"
            assertTrue(whole.trimEnd().endsWith(closeTag), "the fixture must end with $closeTag")
            val unclosed = File(dir, "unclosed.xdf").apply {
                writeText(whole.trimEnd().removeSuffix(closeTag), Charsets.ISO_8859_1)
            }

            val closedMaps = mapsShown(bin, xdf)
            assertTrue(closedMaps.size > 400, "the closed XDF shows only ${closedMaps.size} maps")
            assertEquals(closedMaps, mapsShown(bin, unclosed))
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun mapsShown(bin: File, xdf: File) = TestCarFixture().use { active ->
        ReplayHarness.setActiveFixture(active)
        active.openCar(family = EcuPlatform.ME7, bin = bin, xdf = xdf, awaitParse = false, awaitDefinitions = false)
        val deadline = System.currentTimeMillis() + ReplayHarness.DEFAULT_TIMEOUT_MS
        while (active.tables.isEmpty() && active.calibration.state.value.xdfParseError == null) {
            if (System.currentTimeMillis() > deadline) fail("Timed out waiting for the maps of ${xdf.name}")
            Thread.sleep(25)
        }
        assertNull(active.calibration.state.value.xdfParseError, "${xdf.name} must load without an error")
        active.tables
    }
}

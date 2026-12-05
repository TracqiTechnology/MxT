package replay

import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import data.preferences.bin.BinFilePreferences
import data.preferences.kp.KpFilePreferences
import data.preferences.xdf.XdfFilePreferences
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/**
 * The harness's own load barrier ([ReplaySession.awaitShownMatchesDisk]). Master's full-scope run on edc4917
 * (run 47408412720) sampled 'DLBTS' while opening the S4 16-bit KFZW KP: that KP has no DLBTS. The pair before it,
 * the 2019 KP, uses the same BIN, so its map list passed the barrier before the app had read the new pair's files.
 *
 * Which names each KP holds is read from the KP's own text ([ConfigurationW6.kpText]).
 */
@RequiresPrivateTestData
class LoadBarrierReplayTest : ReplayTestBase() {

    private companion object {
        const val KP_2019 = "example/me7/kp/8D0907551M-20190711.kp"
        const val KP_S4_16BIT = "example/me7/s4/8D0907551M-0002 (16Bit KFZW).kp"
        const val BIN_16BIT = "example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin"

        /** In the 2019 KP, not in the S4 16-bit KFZW KP. */
        val ONLY_IN_2019 = listOf("DLBTS", "KFMIOP", "KFFWTBR")

        /** In both KPs, as MxT lists them. */
        val IN_S4 = listOf("KFZW 16", "KFZW2 16", "KFMIRL")

        const val BIN_0002 = "example/me7/bin/8D0907551M-0002.bin"

        const val SHORT_TIMEOUT_MS = 10_000L
    }

    @Test
    fun `a load does not accept the previous pair's map list`() = ConfigurationW6.withOwnPreferences {
        val kp2019 = ReplayFixtures.file(KP_2019)
        val kpS4 = PrivateTestData.file(KP_S4_16BIT)
        val bin = ReplayFixtures.file(BIN_16BIT)
        assertKpTexts(ConfigurationW6.kpText(kp2019), ConfigurationW6.kpText(kpS4))

        // The pair before it in BinSweepPairs, opened and closed as WiringSampleTest does.
        ConfigurationW6.openKp(kp2019, bin).use { previous ->
            val names = previous.shown.map { it.first.tableName }
            assertTrue(names.containsAll(ONLY_IN_2019 + IN_S4), "the 2019 KP's list")
        }

        // The app has not got to the new pair's files yet: its BIN and XDF collectors are held off.
        BinParser.stopCollectorsForTesting()
        XdfParser.stopCollectorsForTesting()

        val dir = Files.createTempDirectory("mxt-replay-barrier").toFile()
        val kpCopy = kpS4.copyTo(dir.resolve(kpS4.name))
        val binCopy = bin.copyTo(dir.resolve(bin.name))
        XdfFilePreferences.clear()
        KpFilePreferences.setFile(kpCopy)
        ConfigurationW6.awaitKpDefinitions(kpS4)
        BinFilePreferences.setFile(binCopy)
        val expected = ConfigurationW6.kpNames(kpS4).present

        ReplaySession(dir, kpCopy, binCopy, expected, SHORT_TIMEOUT_MS).use {
            val barrier = runCatching { it.awaitShownMatchesDisk() }
            val stale = it.shown.map { shown -> shown.first.tableName }.filter { name -> name in ONLY_IN_2019 }
            assertTrue(
                barrier.exceptionOrNull() is AssertionError,
                "the load barrier accepted the previous pair's map list: ${it.shown.size} maps shown, " +
                    "with $stale, which ${kpS4.name} does not hold (barrier: ${barrier.exceptionOrNull() ?: "returned"})"
            )

            // The app gets to the files: the same barrier passes, on this pair's own list.
            ReplayHarness.notifyCollectorsStopped()
            ReplayHarness.ensureStarted()
            val loaded = ReplaySession(dir, kpCopy, binCopy, expected, ReplayHarness.DEFAULT_TIMEOUT_MS)
            loaded.awaitShownMatchesDisk()
            val names = loaded.shown.map { shown -> shown.first.tableName }
            assertEquals(emptyList(), IN_S4.filter { name -> name !in names }, "maps of ${kpS4.name} not shown")
            assertEquals(emptyList(), ONLY_IN_2019.filter { name -> name in names }, "maps ${kpS4.name} does not hold")
        }
    }

    @Test
    fun `a write's barrier fails when the written definition is not shown`() = ConfigurationW6.withOwnPreferences {
        val kp2019 = ReplayFixtures.file(KP_2019)
        val kpS4 = PrivateTestData.file(KP_S4_16BIT)
        val bin = ReplayFixtures.file(BIN_16BIT)
        assertKpTexts(ConfigurationW6.kpText(kp2019), ConfigurationW6.kpText(kpS4))

        // Over another BIN, so that this list cannot pass for the next pair's on a barrier without a source.
        val dlbts = ConfigurationW6.openKp(kp2019, ReplayFixtures.file(BIN_0002)).use { it.shown("DLBTS").first }

        ConfigurationW6.openKp(kpS4, bin).use { s ->
            val impatient = ReplaySession(
                s.binFile.parentFile, s.xdfFile, s.binFile, ConfigurationW6.kpNames(kpS4).present, SHORT_TIMEOUT_MS
            )
            // A definition that is shown passes.
            impatient.awaitShownMatchesDisk(listOf(s.shown("KFMIRL").first))
            // One that is not shown cannot be said to match the disk; write() relies on this before shown(def).
            val failure = assertFailsWith<AssertionError> { impatient.awaitShownMatchesDisk(listOf(dlbts)) }
            assertTrue("'DLBTS'" in failure.message.orEmpty(), "the failure names the table: ${failure.message}")
        }
    }

    private fun assertKpTexts(kp2019: String, kpS4: String) {
        assertEquals(emptyList(), ONLY_IN_2019.filter { it !in kp2019 }, "names the 2019 KP's text lacks")
        assertEquals(emptyList(), ONLY_IN_2019.filter { it in kpS4 }, "names the S4 KP's text holds")
    }
}

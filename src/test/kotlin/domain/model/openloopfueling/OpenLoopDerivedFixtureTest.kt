package domain.model.openloopfueling

import data.contract.Me7LogFileContract
import domain.math.map.Map3d
import domain.model.openloopfueling.correction.OpenLoopMlhfmCorrectionManager
import support.OpenLoopPair
import java.io.File
import kotlin.math.abs
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * DERIVED-fixture coverage for the open-loop transient-compensation filter,
 * through the real ME7 log parser and the real Zeitronix parser.
 *
 * No repo ME7 log carries rkukg_w, so the fixture
 * `src/test/resources/openloop/log_derived_openloop_rkukg.csv` is a DERIVED
 * fixture: 401 data rows of the real log_typical_20181230_101420.csv around
 * its second WOT pull (from local data row 150) with a hand-added rkukg_w column
 * set to 0.75 for the pull's first 20 samples (tip-in transient compensation,
 * ME7 FR me7-raw.txt 158187, 163437) and 0 elsewhere. The filter must drop the
 * 19 interior flagged samples (pull index 0 is already edge-excluded) and
 * report the count.
 *
 * Expected values come from the committed offline derivation
 * (src/test/resources/closedloop/derive_closedloop_expected.py,
 * derived_open_loop() section) — stock curve decoded from the BIN bytes, the
 * documented pipeline reimplemented from the FR semantics; no MxT code produced
 * an expected number. MLHFM: the real 551M g/s curve (0x14254, 0.027778·X),
 * voltage breakpoints from the XDF labels, loaded via the static parsers.
 */
class OpenLoopDerivedFixtureTest {

    companion object {
        private val PROJECT_ROOT = File(System.getProperty("user.dir"))
        private val FIXTURE = File(PROJECT_ROOT, "src/test/resources/openloop/log_derived_openloop_rkukg.csv")
        private val XDF_FILE = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")
        private val BIN_FILE = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin")

        /** What the derivation finds for this cut of the log, whose RPM fits best 0.01 s from the whole log's offset. */
        private const val OFFSET_SECONDS = 18863.081

        /** bin index → offline-derived corrected g/s with the rkukg_w filter active. */
        private val EXPECTED = mapOf(
            167 to 23.18396122321051,
            168 to 23.685737765753448,
            170 to 24.30440421932893,
            362 to 144.37445807878902
        )
    }

    private fun realMlhfm(): Map3d {
        val defs = data.parser.xdf.XdfParser.parseToList(java.io.FileInputStream(XDF_FILE)).second
        val gsDef = defs.single {
            it.tableName == "MLHFM" && it.zAxis.equation == "0.027778 * X"
        }
        return data.parser.bin.BinParser.parseToList(java.io.FileInputStream(BIN_FILE), listOf(gsDef))
            .single().second
    }

    @Test
    fun `open loop drops flagged transient samples and reports the count`() {
        assertTrue(FIXTURE.isFile, "Derived fixture missing: ${FIXTURE.absolutePath}")
        val logs = OpenLoopPair.withWideband(FIXTURE, OFFSET_SECONDS)
        assertTrue(logs.me7[Me7LogFileContract.Header.TRANSIENT_COMPENSATION_HEADER]!!.isNotEmpty(),
            "Parser must pick up the added rkukg_w column")

        val manager = OpenLoopMlhfmCorrectionManager(
            minThrottleAngle = 80.0, minRpm = 2000.0,
            minPointsMe7 = 75, minPointsAfr = 150, maxAfr = 16.0
        )
        manager.correct(listOf(logs), realMlhfm())
        val correction = manager.openLoopCorrection
        assertNotNull(correction)

        val report = correction.transientFilterReport
        assertTrue(report.applied, "rkukg_w logged → filter applied")
        assertEquals("rkukg_w", report.channel)
        assertEquals(19, report.removed,
            "the pull's 19 interior rkukg_w != 0 samples are dropped (index 0 is edge-excluded)")

        for ((bin, expected) in EXPECTED) {
            val actual = correction.correctedMlhfm.zAxis[bin][0]
            assertTrue(abs(actual - expected) <= expected * 1e-6,
                "corrected[$bin]: expected offline-derived $expected, got $actual — " +
                    "with the flagged tip-in samples included bins 167 to 170 land about 1 % lower")
        }
    }
}

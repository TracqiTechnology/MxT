package domain.model.openloopfueling

import data.contract.Me7LogFileContract
import data.parser.afrlog.AfrLogParser
import data.parser.me7log.Me7LogParser
import domain.math.map.Map3d
import domain.model.openloopfueling.correction.OpenLoopMlhfmCorrectionManager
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
 * fixture: data rows 5950..6350 of the real log_typical_20190105_094614.csv
 * (one WOT pull at local data rows 154..245) with a hand-added rkukg_w column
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
        private val ZEIT = File(PROJECT_ROOT, "example/me7/logs/ziet/zeitronix.csv")
        private val XDF_FILE = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")
        private val BIN_FILE = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin")

        /** bin index → offline-derived corrected g/s with the rkukg_w filter active. */
        private val EXPECTED = mapOf(
            215 to 37.424808300333375,
            219 to 38.93160970571888,
            370 to 148.75691900414392
        )
    }

    // Pin the contract header names for the parser (same global-state hazard as
    // ClosedLoopDerivedFixtureTest; see that test's KDoc).
    private lateinit var savedHeaders: Map<Me7LogFileContract.Header, String>

    @BeforeTest
    fun pinContractHeaders() {
        savedHeaders = Me7LogFileContract.Header.entries.associateWith { it.header }
        val defaults = mapOf(
            Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER to Me7LogFileContract.TIME_COLUMN_LABEL,
            Me7LogFileContract.Header.RPM_COLUMN_HEADER to Me7LogFileContract.RPM_COLUMN_LABEL,
            Me7LogFileContract.Header.STFT_COLUMN_HEADER to Me7LogFileContract.STFT_COLUMN_LABEL,
            Me7LogFileContract.Header.LTFT_COLUMN_HEADER to Me7LogFileContract.LTFT_COLUMN_LABEL,
            Me7LogFileContract.Header.MAF_VOLTAGE_HEADER to Me7LogFileContract.MAF_VOLTAGE_LABEL,
            Me7LogFileContract.Header.MAF_GRAMS_PER_SECOND_HEADER to Me7LogFileContract.MAF_GRAMS_PER_SECOND_LABEL,
            Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER to Me7LogFileContract.THROTTLE_PLATE_ANGLE_LABEL,
            Me7LogFileContract.Header.LAMBDA_CONTROL_ACTIVE_HEADER to Me7LogFileContract.LAMBDA_CONTROL_ACTIVE_LABEL,
            Me7LogFileContract.Header.ENGINE_LOAD_HEADER to Me7LogFileContract.ENGINE_LOAD_LABEL,
            Me7LogFileContract.Header.REQUESTED_LAMBDA_HEADER to Me7LogFileContract.REQUESTED_LAMBDA_LABEL,
            Me7LogFileContract.Header.FUEL_INJECTOR_ON_TIME_HEADER to Me7LogFileContract.FUEL_INJECTOR_ON_TIME_LABEL,
            Me7LogFileContract.Header.TRANSIENT_COMPENSATION_HEADER to Me7LogFileContract.TRANSIENT_COMPENSATION_LABEL
        )
        for ((header, label) in defaults) header.header = label
    }

    @AfterTest
    fun restoreHeaders() {
        for ((header, value) in savedHeaders) header.header = value
    }

    private fun realMlhfm(): Map3d {
        val defs = data.parser.xdf.XdfParser.parseToList(java.io.FileInputStream(XDF_FILE)).second
        val gsDef = defs.single {
            it.tableName == "MLHFM" && it.zAxis.equation == "0.027778 * X"
        }
        return data.parser.bin.BinParser.parseToList(java.io.FileInputStream(BIN_FILE), listOf(gsDef))
            .single().second
    }

    private fun parseZeitronix(): Map<String, List<Double>> {
        // Same seam the open-loop golden test uses: parseFile is private.
        val method = AfrLogParser::class.java.getDeclaredMethod("parseFile", File::class.java)
        method.isAccessible = true
        @Suppress("UNCHECKED_CAST")
        return method.invoke(AfrLogParser, ZEIT) as Map<String, List<Double>>
    }

    @Test
    fun `open loop drops flagged transient samples and reports the count`() {
        assertTrue(FIXTURE.isFile, "Derived fixture missing: ${FIXTURE.absolutePath}")
        val me7Log = Me7LogParser().parseLogFile(Me7LogParser.LogType.OPEN_LOOP, FIXTURE)
        assertTrue(me7Log[Me7LogFileContract.Header.TRANSIENT_COMPENSATION_HEADER]!!.isNotEmpty(),
            "Parser must pick up the added rkukg_w column")

        val manager = OpenLoopMlhfmCorrectionManager(
            minThrottleAngle = 80.0, minRpm = 2000.0,
            minPointsMe7 = 75, minPointsAfr = 150, maxAfr = 16.0
        )
        manager.correct(me7Log, parseZeitronix(), realMlhfm())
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
                    "with the flagged tip-in samples included this lands elsewhere")
        }
    }
}

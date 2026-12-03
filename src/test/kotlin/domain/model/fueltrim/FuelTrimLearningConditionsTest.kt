package domain.model.fueltrim

import data.contract.Med17LogFileContract.Header as H
import data.parser.med17log.Med17LogParser
import data.preferences.fueltrim.FuelTrimPreferences
import java.io.File
import java.util.prefs.Preferences
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A fuel trim sample may only correct rk_w when the ECU itself would have been
 * learning mixture adaptation (Funktionsrahmen MED17.1.62, function LRAEB; line
 * numbers refer to its text export).
 */
class FuelTrimLearningConditionsTest {

    /** One DS1 row; a null slow channel is a row between that channel's samples. */
    private data class Row(
        val time: Double,
        val load: Double,
        val ltft: Double,
        val tmot: Double? = null,
        val lambdaSetpoint: Double? = null
    )

    private fun analyze(vararg files: List<Row>, loadBins: DoubleArray): FuelTrimDiagnosticResult {
        val parsed = files.map { rows ->
            val csv = File.createTempFile("mxt-fuel-trim-learning-", ".csv")
            try {
                csv.writeText(buildString {
                    appendLine("DS1 firmware:test,MED17")
                    appendLine(
                        "Time(s),Eng spd(nmot_w)(1/min),Load rel(rl_w)(%),Lambda STFT(frm_w)(-)," +
                            "FT mult mix(fra_w)(-),Temp coolant(tmot)(Grad C),Lambda setpoint(lamsbg_w)(-)"
                    )
                    for (r in rows) {
                        appendLine("${r.time},2400,${r.load},1.0,${r.ltft},${r.tmot ?: ""},${r.lambdaSetpoint ?: ""}")
                    }
                })
                Med17LogParser().parseLogFile(Med17LogParser.LogType.FUEL_TRIM, csv)
            } finally {
                csv.delete()
            }
        }
        return FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(
            logData = FuelTrimAnalyzer.mergeAlignedLogs(parsed),
            rpmBins = doubleArrayOf(2400.0),
            loadBins = loadBins,
            settings = FuelTrimSettings()
        )
    }

    private fun FuelTrimDiagnosticResult.removedBy(labelStart: String): Int =
        filterStats.singleOrNull { it.label.startsWith(labelStart) }?.samplesRemoved ?: 0

    // TMRAA, start value 65 °C: "tmot > TMRAA" (l.1123927, l.1124575-1124579).
    @Test
    fun `samples at or below 65 degrees coolant are not learned`() {
        val result = analyze(
            listOf(
                // Cold idle: fra_w asks +21 %. tmot is sampled on every other row.
                Row(0.0, 20.0, 1.21, tmot = 58.5), Row(0.1, 20.0, 1.21),
                Row(0.2, 20.0, 1.21, tmot = 65.0), Row(0.3, 20.0, 1.21),
                // Warmed past the threshold: +10 %.
                Row(0.4, 40.0, 1.10, tmot = 65.3), Row(0.5, 40.0, 1.10),
                Row(0.6, 40.0, 1.10)
            ),
            loadBins = doubleArrayOf(20.0, 40.0)
        )

        assertEquals(0, result.diagnostics[0][0].sampleCount, "cold samples must not reach the cell")
        assertEquals(0.0, result.corrections[0][0], 1e-9)
        assertEquals(3, result.diagnostics[0][1].sampleCount)
        assertEquals(10.0, result.corrections[0][1], 1e-6)
        assertEquals(4, result.removedBy("Warm engine"))
    }

    // "tmot > TMRAA" (l.1123927) needs a known tmot. DS1 logs tmot more slowly than
    // frm_w: in the 2023-05-19_21.08.33 log, data rows 0..8 (frm_w about 1.23,
    // fra_w 0.99942, so +23 %) come before the first tmot sample, 51.8 °C at row 9.
    @Test
    fun `rows before a log's first coolant sample are not learned`() {
        val result = analyze(
            listOf(
                Row(39.729, 20.0, 1.23), Row(39.739, 20.0, 1.23), Row(39.749, 20.0, 1.23),
                Row(39.759, 40.0, 1.10, tmot = 90.0), Row(39.769, 40.0, 1.10), Row(39.779, 40.0, 1.10)
            ),
            loadBins = doubleArrayOf(20.0, 40.0)
        )

        assertEquals(0, result.diagnostics[0][0].sampleCount, "rows of unknown coolant temperature are not known warm")
        assertEquals(0.0, result.corrections[0][0], 1e-9)
        assertEquals(3, result.diagnostics[0][1].sampleCount)
        assertEquals(10.0, result.corrections[0][1], 1e-6)
        assertEquals(3, result.removedBy("Warm engine"))
    }

    @Test
    fun `merged logs hold coolant per file and a file without the channel keeps its rows`() {
        val result = analyze(
            // This file never logs tmot: the warm-engine condition cannot be applied to it.
            listOf(Row(0.0, 20.0, 1.10), Row(0.1, 20.0, 1.10), Row(0.2, 20.0, 1.10)),
            // This one does: its two rows ahead of the first sample are not known warm,
            // and the warm sample of an earlier file must not be carried into them.
            listOf(Row(0.0, 40.0, 1.23), Row(0.1, 40.0, 1.23), Row(0.2, 40.0, 1.10, tmot = 90.0)),
            listOf(Row(0.0, 40.0, 1.23), Row(0.1, 40.0, 1.10, tmot = 90.0), Row(0.2, 40.0, 1.10)),
            loadBins = doubleArrayOf(20.0, 40.0)
        )

        assertEquals(3, result.diagnostics[0][0].sampleCount)
        assertEquals(3, result.diagnostics[0][1].sampleCount)
        assertEquals(10.0, result.corrections[0][1], 1e-6)
        assertEquals(3, result.removedBy("Warm engine"))
    }

    @Test
    fun `the summary names the warm engine among what was filtered`() {
        val result = analyze(
            listOf(Row(0.0, 20.0, 1.21, tmot = 58.5), Row(0.1, 20.0, 1.21), Row(0.2, 20.0, 1.21)),
            loadBins = doubleArrayOf(20.0)
        )

        val summary = result.warnings.first()
        assertEquals(true, "3 filtered: warm engine/" in summary, summary)
    }

    // LAMGAMN 0.98 < lambda setpoint < LAMGAMX 1.02 (l.1124045, start values l.1124436-1124452).
    @Test
    fun `with default settings only a lambda setpoint between 0_98 and 1_02 is learned`() {
        val result = analyze(
            listOf(
                Row(0.0, 20.0, 1.10, lambdaSetpoint = 1.0156),
                Row(0.1, 20.0, 1.10, lambdaSetpoint = 0.9844),
                // Overrun in the 2024-10-25 log: setpoint 1.0469, fra_w 0.791.
                Row(100.0, 40.0, 0.791, lambdaSetpoint = 1.0469),
                Row(100.1, 40.0, 0.791, lambdaSetpoint = 0.9688)
            ),
            loadBins = doubleArrayOf(20.0, 40.0)
        )

        assertEquals(2, result.diagnostics[0][0].sampleCount)
        assertEquals(0, result.diagnostics[0][1].sampleCount, "setpoints outside the range must not be learned")
        assertEquals(2, result.removedBy("Lambda request"))
    }

    @Test
    fun `a stored lambda deviation is kept and an unset one defaults to the FR range`() {
        val node = Preferences.userNodeForPackage(FuelTrimPreferences::class.java)
        val previous = node.get("maximum_lambda_deviation", null)
        try {
            node.remove("maximum_lambda_deviation")
            assertEquals(0.02, FuelTrimPreferences.load().maximumLambdaDeviation, 1e-12)
            node.putDouble("maximum_lambda_deviation", 0.04)
            assertEquals(0.04, FuelTrimPreferences.load().maximumLambdaDeviation, 1e-12)
        } finally {
            if (previous == null) node.remove("maximum_lambda_deviation")
            else node.put("maximum_lambda_deviation", previous)
        }
    }

    /**
     * Runs [block] on the preferences node of [FuelTrimPreferences] as an older MxT
     * left it (empty until [block] fills it), and puts the node back afterwards.
     * The node is the test JVM's in-memory one; the guard keeps the user's real
     * desktop preferences out of reach if the factory is ever not installed.
     */
    private fun withOlderProfile(block: (Preferences) -> Unit) {
        assertEquals("support.InMemoryPreferencesFactory", System.getProperty("java.util.prefs.PreferencesFactory"))
        val node = Preferences.userNodeForPackage(FuelTrimPreferences::class.java)
        val previous = node.keys().associateWith { node.get(it, null) }
        try {
            node.clear()
            block(node)
        } finally {
            node.clear()
            previous.forEach { (key, value) -> node.put(key, value) }
        }
    }

    // Before the FR range, 0.05 was the default, and Apply Settings stored it with
    // whatever the user did change.
    @Test
    fun `a profile that stored the former lambda deviation default loads the FR range`() = withOlderProfile { node ->
        node.putDouble("maximum_lambda_deviation", 0.05)
        node.putDouble("std_dev_limit_percent", 25.0)

        val loaded = FuelTrimPreferences.load()

        assertEquals(0.02, loaded.maximumLambdaDeviation, 1e-12)
        assertEquals(25.0, loaded.outlierTolerancePercent, 1e-12)
    }

    @Test
    fun `a lambda deviation the user chose is kept by the migration`() = withOlderProfile { node ->
        node.putDouble("maximum_lambda_deviation", 0.03)

        assertEquals(0.03, FuelTrimPreferences.load().maximumLambdaDeviation, 1e-12)
    }

    @Test
    fun `the lambda deviation is migrated once and a later choice of 0_05 is kept`() {
        withOlderProfile { node ->
            node.putDouble("maximum_lambda_deviation", 0.05)
            assertEquals(0.02, FuelTrimPreferences.load().maximumLambdaDeviation, 1e-12)

            FuelTrimPreferences.save(FuelTrimPreferences.load().copy(maximumLambdaDeviation = 0.05))

            assertEquals(0.05, FuelTrimPreferences.load().maximumLambdaDeviation, 1e-12)
            assertEquals(0.05, FuelTrimPreferences.load().maximumLambdaDeviation, 1e-12)
        }
        // A value saved before anything was loaded is a choice too.
        withOlderProfile {
            FuelTrimPreferences.save(FuelTrimSettings(maximumLambdaDeviation = 0.05))

            assertEquals(0.05, FuelTrimPreferences.load().maximumLambdaDeviation, 1e-12)
        }
    }

    // lamsbg_w is logged more slowly than rl_w and frm_w; the setpoint holds until its next sample.
    @Test
    fun `rows between two lambda setpoint samples carry the last setpoint`() {
        val result = analyze(
            listOf(
                Row(0.0, 40.0, 0.791, lambdaSetpoint = 1.0469),
                Row(0.1, 40.0, 0.791),
                Row(0.2, 40.0, 0.791),
                Row(0.3, 40.0, 0.791)
            ),
            loadBins = doubleArrayOf(40.0)
        )

        assertEquals(0, result.diagnostics[0][0].sampleCount)
        assertEquals(4, result.removedBy("Lambda request"))
    }

    // After the setpoint returns, adaptation stays disabled for KLTONLRALAF (rich) /
    // KLTONLRALAM (lean): 1, 3, 5 s after 1, 5, 15 s outside (l.1124056-1124069,
    // tables 5415/5416 at l.1125045-1125095).
    @Test
    fun `learning resumes only after the FR delay that follows a lambda excursion`() {
        val learned = 1.10
        val blocked = 1.30
        fun inside(time: Double, ltft: Double) = Row(time, 20.0, ltft, lambdaSetpoint = 1.0)
        fun outside(time: Double, setpoint: Double) = Row(time, 20.0, blocked, lambdaSetpoint = setpoint)

        val result = analyze(
            listOf(
                inside(0.0, learned),
                // Rich for 6 s: delay 3 + (6 - 5) * 0.2 = 3.2 s from the return at 10.0.
                outside(4.0, 0.875), outside(9.9, 0.875),
                inside(10.0, blocked), inside(11.0, blocked), inside(13.1, blocked),
                inside(13.3, learned),
                // Lean for 0.5 s: below the first breakpoint, 1 s from 20.5.
                outside(20.0, 1.0469),
                inside(20.5, blocked), inside(21.4, blocked),
                inside(21.6, learned),
                // Lean for 30 s: beyond the last breakpoint, 5 s from 60.0.
                outside(30.0, 1.0469),
                inside(60.0, blocked), inside(64.9, blocked),
                inside(65.1, learned),
                // The file ends inside an excursion.
                outside(70.0, 0.875)
            ),
            // Another file starts its own clock and has seen no excursion.
            listOf(inside(0.0, learned)),
            loadBins = doubleArrayOf(20.0)
        )

        assertEquals(5, result.diagnostics[0][0].sampleCount)
        assertEquals(10.0, result.diagnostics[0][0].meanTrimPercent, 1e-6)
        assertEquals(7, result.removedBy("Lambda re-enable delay"))
    }

    // Without the channel the warm-engine condition cannot be applied, and the screen must say so.
    @Test
    fun `a log without tmot is analysed and reports the channel as missing`() {
        val data = mapOf(
            H.TIME_STAMP_COLUMN_HEADER to listOf(0.0, 0.1, 0.2),
            H.RPM_COLUMN_HEADER to listOf(2400.0, 2400.0, 2400.0),
            H.ENGINE_LOAD_HEADER to listOf(20.0, 20.0, 20.0),
            H.LTFT_COLUMN_HEADER to listOf(1.10, 1.10, 1.10)
        )
        val result = FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(
            logData = data, rpmBins = doubleArrayOf(2400.0), loadBins = doubleArrayOf(20.0),
            settings = FuelTrimSettings()
        )
        assertEquals(3, result.diagnostics[0][0].sampleCount)
        assertEquals(true, "tmot" in result.missingChannels)
    }
}

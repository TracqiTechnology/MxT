package domain.model.med17.rows

import data.contract.Med17LogFileContract
import data.contract.Med17LogFileContract.Header as H
import data.parser.med17log.Med17LogParser
import data.parser.med17log.Med17LogParser.LogType
import domain.model.fueltrim.FuelTrimAnalyzer
import domain.model.fueltrim.FuelTrimSettings
import org.junit.jupiter.api.io.TempDir
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Issue #463: some DS1 logs count milliseconds under `Time(s)`. Read as seconds, FuelTrim's 1000 rpm/s limit
 * rejects nothing, because every step looks a thousand times longer than it was.
 */
class Med17LogMillisecondTimeTest {

    @TempDir
    lateinit var dir: File

    /** A DS1 log with one row per time, engine speed climbing 50 rpm a row. */
    private fun log(name: String, times: List<String>): File = File(dir, name).apply {
        writeText(
            buildString {
                appendLine("DS1 firmware:test,MED17")
                appendLine("Time(s),Eng spd(nmot_w) (1/min),Load(rl_w) (%),STFT(frm_w) (-)")
                times.forEachIndexed { i, time -> appendLine("$time,${2000 + 50 * i},40.0,1.02") }
            }
        )
    }

    private fun parseTimes(vararg files: File): List<Double> =
        Med17LogParser().parseLogFiles(LogType.FUEL_TRIM, files.toList()) { _, _ -> }
            .getValue(H.TIME_STAMP_COLUMN_HEADER)

    private fun removedByRpmRate(
        data: Map<H, List<Double>>,
        settings: FuelTrimSettings = FuelTrimSettings()
    ): Int = FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(logData = data, settings = settings)
        .filterStats.single { it.label == "RPM transient" }.samplesRemoved

    private fun assertTimes(expected: List<Double>, actual: List<Double>) {
        assertEquals(expected.size, actual.size, "rows")
        expected.zip(actual).forEach { (e, a) -> assertEquals(e, a, 1e-9) }
    }

    @Test
    fun `milliseconds under Time(s) are read as seconds`() {
        val times = parseTimes(log("ms.csv", List(30) { (5000 + 10 * it).toString() }))

        assertTimes(List(30) { 5.0 + 0.010 * it }, times)
    }

    @Test
    fun `the rpm rate limit rejects fast rows of a millisecond log`() {
        // 50 rpm in 10 ms is 5000 rpm/s, over the 1000 rpm/s limit: every row after the first.
        val data = Med17LogParser().parseLogFile(
            LogType.FUEL_TRIM,
            log("ms.csv", List(30) { (5000 + 10 * it).toString() })
        )

        assertEquals(29, removedByRpmRate(data))
    }

    @Test
    fun `whole seconds one apart stay seconds`() {
        val times = parseTimes(log("slow.csv", List(30) { (100 + it).toString() }))

        assertTimes(List(30) { 100.0 + it }, times)
    }

    @Test
    fun `fractional seconds stay as written`() {
        val written = List(30) { "%.3f".format(java.util.Locale.ROOT, 3.0 + 0.012 * it) }

        assertTimes(written.map { it.toDouble() }, parseTimes(log("fractions.csv", written)))
    }

    @Test
    fun `only the millisecond file of a pool is scaled`() {
        val times = parseTimes(
            log("seconds.csv", List(10) { (100 + it).toString() }),
            log("ms.csv", List(10) { (5000 + 10 * it).toString() })
        )

        assertTimes(List(10) { 100.0 + it } + List(10) { 5.0 + 0.010 * it }, times)
    }

    @Test
    @RequiresPrivateTestData
    fun `the private millisecond log has rows the rpm rate limit rejects`() {
        val data = Med17LogParser().parseLogFile(
            LogType.FUEL_TRIM,
            PrivateTestData.resource("logs/2025-01-21_16.24.32_log(1).csv")
        )

        val steps = data.getValue(H.TIME_STAMP_COLUMN_HEADER).zipWithNext { a, b -> b - a }.filter { it > 0 }.sorted()
        val medianStep = steps[steps.size / 2]
        assertTrue(medianStep in 0.005..0.05, "median step $medianStep s")
        assertTrue(removedByRpmRate(data) > 0, "no row rejected by rpm rate")
    }
}

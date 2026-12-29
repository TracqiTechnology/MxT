package data.adapter

import data.contract.LogHeaderConfig
import data.contract.Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER
import data.contract.Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER
import ecu.shared.Me7StyleLogAdapter
import java.io.File
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class Me7StyleLogAdapterTest {
    @TempDir
    lateinit var directory: File

    private fun logs(): List<File> = listOf(
        log("stock-1.csv", 1013.0, 1800.0, 5),
        log("5120.csv", 506.5, 900.0, 2),
        log("stock-2.csv", 1013.0, 1800.0, 7),
    )

    private fun log(name: String, baro: Double, boost: Double, rows: Int): File =
        File(directory, name).apply {
            writeText(buildString {
                appendLine("TIME,nmot,wdkba,ldtvm,pus_w,pvdks_w,gangi,plsol_w,pssol_w,rlsol_w,rl_w")
                repeat(rows) { row ->
                    appendLine("$row,3500,95,50,$baro,$boost,3,$boost,$boost,160,150")
                }
            })
        }

    @Test
    fun `PLSOL normalizes pressure for each file in a mixed revision`() {
        val values = Me7StyleLogAdapter().parsePlsolLogs(logs(), "mixed revision", false, { _, _ -> }, LogHeaderConfig.DEFAULT)
        assertEquals(List(14) { 1013.0 }, values.baroValues.map { it * values.pressureScale })
        assertEquals(List(14) { 1800.0 }, values.pressureValues.map { it * values.pressureScale })
    }

    @Test
    fun `LDRPID normalizes pressure for each file in a mixed revision`() {
        val values = Me7StyleLogAdapter().parseLdrpidLogs(
            logs(), "mixed revision", null, 0.078125, true, { _, _ -> }, LogHeaderConfig.DEFAULT,
        ).me7FormatValues
        assertEquals(List(14) { 1013.0 }, values.getValue(BAROMETRIC_PRESSURE_HEADER))
        assertEquals(List(14) { 1800.0 }, values.getValue(ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER))
    }

    @Test
    fun `optimizer normalizes pressure for each file in a mixed revision`() {
        val values = Me7StyleLogAdapter().parseOptimizerLogs(
            logs(), "mixed revision", 80.0, { _, _ -> }, LogHeaderConfig.DEFAULT,
        )
        assertEquals(List(14) { 1013.0 }, values.me7FormatValues?.get(BAROMETRIC_PRESSURE_HEADER))
        assertEquals(List(14) { 1800.0 }, values.me7FormatValues?.get(ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER))
    }

    @Test
    fun `present but inconclusive baro falls back to the scale of each revision`() {
        val converted = log("converted.csv", 575.0, 900.0, 2)
        val stock = log("stock.csv", 575.0, 1800.0, 2)
        val unambiguous = log("normal-baro.csv", 1013.0, 1800.0, 2)
        val highAltitude = log("stock-at-altitude.csv", 650.0, 1800.0, 2)
        val files = listOf(converted, stock, unambiguous, highAltitude)
        val fallback: (File) -> Boolean = { it != stock }
        val adapter = Me7StyleLogAdapter()
        val plsol = adapter.parsePlsolLogs(files, "mixed baro", { _, _ -> }, LogHeaderConfig.DEFAULT, fallback)
        assertEquals(List(8) { 1800.0 }, plsol.pressureValues.map { it * plsol.pressureScale })
        val optimizer = adapter.parseOptimizerLogs(files, "mixed baro", 80.0, { _, _ -> }, LogHeaderConfig.DEFAULT, fallback)
        assertEquals(List(8) { 1800.0 }, optimizer.me7FormatValues?.get(ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER))
        val ldrpid = adapter.parseLdrpidLogs(files, "mixed baro", 0.078125, true, { _, _ -> }, LogHeaderConfig.DEFAULT, fallback)
        assertEquals(List(8) { 1800.0 }, ldrpid.me7FormatValues.getValue(ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER))
    }
    @Test
    fun `ME7 logs still require a barometer column`() {
        val log = log("missing-baro.csv", 506.5, 900.0, 2)
        log.writeText(log.readLines().joinToString("\n") { row ->
            row.split(',').filterIndexed { index, _ -> index != 4 }.joinToString(",")
        })
        val parsed = Me7StyleLogAdapter().parsePlsolLogs(
            listOf(log), "missing barometer", true, { _, _ -> }, LogHeaderConfig.DEFAULT,
        )
        assertTrue(parsed.pressureValues.isEmpty())
        assertTrue(parsed.problem?.contains("pus_w") == true, parsed.problem)
    }

    @Test
    fun `a log lacking a configured column is named in skippedNote or warning when another log is usable`() {
        val usable = log("usable.csv", 1013.0, 1800.0, 3)
        val incomplete = File(directory, "no-baro.csv").apply {
            writeText("TIME,nmot,wdkba,ldtvm,pvdks_w,gangi,plsol_w,pssol_w,rlsol_w,rl_w\n0,3500,95,50,1800,3,1800,1800,160,150\n")
        }
        val headers = LogHeaderConfig(
            me7 = LogHeaderConfig.DEFAULT.me7 + (BAROMETRIC_PRESSURE_HEADER to "baro_custom"),
            med17 = LogHeaderConfig.DEFAULT.med17,
        )
        val usableCustom = File(directory, "usable-custom.csv").apply {
            writeText(usable.readText().replace("pus_w", "baro_custom"))
        }
        val adapter = Me7StyleLogAdapter()
        val files = listOf(usableCustom, incomplete)

        val opt = adapter.parseOptimizerLogs(files, "mixed", 80.0, { _, _ -> }, headers)
        assertEquals(null, opt.fatalError)
        assertEquals(3, opt.me7FormatValues[BAROMETRIC_PRESSURE_HEADER]?.size)
        assertTrue(opt.warning?.contains("no-baro.csv") == true, "optimizer warning: ${opt.warning}")
        assertTrue(opt.warning?.contains("baro_custom") == true, "optimizer warning: ${opt.warning}")

        val ldr = adapter.parseLdrpidLogs(files, "mixed", null, 0.078125, false, { _, _ -> }, headers)
        assertEquals(3, ldr.me7FormatValues[BAROMETRIC_PRESSURE_HEADER]?.size)
        assertTrue(ldr.skippedNote?.contains("no-baro.csv") == true, "ldrpid skippedNote: ${ldr.skippedNote}")
        assertTrue(ldr.skippedNote?.contains("baro_custom") == true, "ldrpid skippedNote: ${ldr.skippedNote}")
    }

}

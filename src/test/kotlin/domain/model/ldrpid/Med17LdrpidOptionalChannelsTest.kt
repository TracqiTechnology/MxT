package domain.model.ldrpid

import data.contract.LogHeaderConfig
import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
import domain.math.map.Map3d
import ecu.registry.EcuModules
import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * tans and plsolr_w in a MED17 boost log, read through the MED17 module as the app reads them. The logs are written
 * here in Dyno Spectrum's layout; no recorded data is in them.
 */
class Med17LdrpidOptionalChannelsTest {

    private val directory = Files.createTempDirectory("mxt-med17-ldrpid-").toFile()

    @AfterTest
    fun cleanUp() {
        directory.deleteRecursively()
    }

    private val required = "Time(s),Engine speed(nmot_w) (1/min),Throttle(wdkba) (%),Baro(pu_w) (hPa)," +
        "WGDC(tvldste_w) (%),Manifold abs press(psrg_w) (hPa),Requested pressure(pvds_w) (hPa)"

    private fun log(name: String, header: String, rows: List<String>): File = File(directory, name).apply {
        writeText((listOf("DS1 firmware:test,MED17", header) + rows).joinToString("\n", postfix = "\n"))
    }

    private fun withoutChannels(name: String = "plain.csv") = log(
        name, required,
        listOf("0.0,3000,95,1000,40,1500,1900", "0.1,3000,95,1000,60,1800,1900")
    )

    /** The second row has a blank tans and a plsolr_w that is not a number; neither may cost the row. */
    private fun withChannels(name: String = "tans.csv") = log(
        name, "$required,Charge air temp(tans) (degC),Rel requested(plsolr_w) (hPa)",
        listOf("0.0,3000,95,1000,40,1500,1900,-10,900", "0.1,3000,95,1000,60,1800,1900,,n/a")
    )

    private fun parse(vararg files: File): Map<Header, List<Double>> =
        EcuModules.forPlatform(EcuPlatform.MED17).logs.parseLdrpidLogs(
            files = files.toList(), label = "test", emptyMessage = null, kfldimxXSlope = null,
            carIs5120 = false, onProgress = { _, _ -> }, headers = LogHeaderConfig()
        ).me7FormatValues

    private fun Map<Header, List<Double>>.column(header: Header): List<Double> = getValue(header)

    @Test
    fun `a log with neither channel gives the rows it always did`() {
        val values = parse(withoutChannels())

        assertEquals(listOf(3000.0, 3000.0), values.column(Header.RPM_COLUMN_HEADER))
        assertEquals(listOf(95.0, 95.0), values.column(Header.THROTTLE_PLATE_ANGLE_HEADER))
        assertEquals(listOf(40.0, 60.0), values.column(Header.WASTEGATE_DUTY_CYCLE_HEADER))
        assertEquals(listOf(1000.0, 1000.0), values.column(Header.BAROMETRIC_PRESSURE_HEADER))
        assertEquals(listOf(1500.0, 1800.0), values.column(Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER))
        assertEquals(listOf(1900.0, 1900.0), values.column(Header.REQUESTED_PRESSURE_HEADER))
        assertTrue(values.column(Header.INTAKE_TEMPERATURE_HEADER).all { it.isNaN() })
        assertTrue(values.column(Header.RELATIVE_REQUESTED_PRESSURE_HEADER).all { it.isNaN() })
    }

    @Test
    fun `a log with neither channel gives the results it always did`() {
        val values = parse(withoutChannels())
        val asBefore = values - Header.INTAKE_TEMPERATURE_HEADER - Header.RELATIVE_REQUESTED_PRESSURE_HEADER

        val corrected = LdrpidTansCorrection.apply(values)
        val kfldrl = Map3d(arrayOf(40.0, 60.0), arrayOf(3000.0), arrayOf(arrayOf(40.0, 60.0)))
        val kfldimx = Map3d(arrayOf(500.0, 800.0), arrayOf(3000.0), arrayOf(arrayOf(40.0, 60.0)))
        val now = BoostControlProposal.propose(values, kfldrl, kfldimx)
        val before = BoostControlProposal.propose(asBefore, kfldrl, kfldimx)

        assertFalse(corrected.correctedTo20C)
        assertEquals(0, corrected.rowsWithoutTans)
        // 500 and 800 mbar over ambient, in psi.
        assertEquals(7.2519, now.measured.nonLinearOutput.zAxis[0][0], 1e-3)
        assertEquals(11.6030, now.measured.nonLinearOutput.zAxis[0][1], 1e-3)
        assertEquals(
            before.kfldrl.zAxis.map { it.toList() }, now.kfldrl.zAxis.map { it.toList() }
        )
        assertEquals(
            before.kfldimx.zAxis.map { it.toList() }, now.kfldimx.zAxis.map { it.toList() }
        )
        assertEquals(before.kfldimx.xAxis.toList(), now.kfldimx.xAxis.toList())
    }

    @Test
    fun `tans and plsolr_w are read row by row, and cold air is pooled at 20 degrees`() {
        val values = parse(withChannels())

        assertEquals(listOf(40.0, 60.0), values.column(Header.WASTEGATE_DUTY_CYCLE_HEADER))
        assertEquals(-10.0, values.column(Header.INTAKE_TEMPERATURE_HEADER)[0])
        assertTrue(values.column(Header.INTAKE_TEMPERATURE_HEADER)[1].isNaN())
        assertEquals(900.0, values.column(Header.RELATIVE_REQUESTED_PRESSURE_HEADER)[0])
        assertTrue(values.column(Header.RELATIVE_REQUESTED_PRESSURE_HEADER)[1].isNaN())

        val corrected = LdrpidTansCorrection.apply(values)

        assertTrue(corrected.correctedTo20C)
        assertEquals(1, corrected.rowsWithoutTans)
        // 500 mbar over ambient at -10 °C is 500 / sqrt(293.15 / 263.15) = 473.7255 mbar at 20 °C.
        assertEquals(
            1473.7255, corrected.values.getValue(Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER)[0], 1e-3
        )
    }

    @Test
    fun `a log without the channels stays aligned beside one that has them`() {
        val values = parse(withoutChannels(), withChannels())

        val tans = values.column(Header.INTAKE_TEMPERATURE_HEADER)
        assertEquals(4, tans.size)
        assertEquals(4, values.column(Header.RELATIVE_REQUESTED_PRESSURE_HEADER).size)
        assertTrue(tans[0].isNaN() && tans[1].isNaN() && tans[3].isNaN())
        assertEquals(-10.0, tans[2])
    }
}

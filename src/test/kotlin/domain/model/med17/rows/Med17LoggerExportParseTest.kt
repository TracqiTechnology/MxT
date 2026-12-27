package domain.model.med17.rows

import data.contract.Med17LogFileContract.Header as H
import data.logger.CsvExporter
import data.logger.LogSample
import data.logger.LogSession
import data.logger.LogVariable
import data.logger.uds.StandardUdsDids
import data.parser.ecu.EcuFileParser
import data.parser.med17log.Med17LogParser
import data.parser.med17log.Med17LogParser.LogType
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What the Logger can record for weighing rows, and a log it wrote: comments, names, a units row and an alias row, then the samples. */
class Med17LoggerExportParseTest {

    @TempDir
    lateinit var dir: File

    @Test
    fun `an exported Logger session is read back sample for sample`() {
        val names = listOf("nmot_w", "rl_w", "frm_w")
        val session = LogSession(names.mapIndexed { i, name -> LogVariable(name, "alias $name", "-", i + 1) })
        session.samples += LogSample(0.0, doubleArrayOf(0.0, 2000.0, 40.0, 1.02))
        session.samples += LogSample(0.05, doubleArrayOf(0.05, 2100.0, 42.0, 0.98))
        val file = File(dir, "logger.csv")
        CsvExporter.export(session, file)

        val data = Med17LogParser().parseLogFile(LogType.FUEL_TRIM, file)

        assertEquals(listOf(0.0, 0.05), data.getValue(H.TIME_STAMP_COLUMN_HEADER))
        assertEquals(listOf(2000.0, 2100.0), data.getValue(H.RPM_COLUMN_HEADER))
        assertEquals(listOf(40.0, 42.0), data.getValue(H.ENGINE_LOAD_HEADER))
        assertEquals(listOf(1.02, 0.98), data.getValue(H.STFT_MIXED_COLUMN_HEADER))
    }

    private fun readBack(names: List<String>, values: List<Double>): Map<H, List<Double>> {
        val session = LogSession(names.mapIndexed { i, name -> LogVariable(name, name, "-", i + 1) })
        session.samples += LogSample(0.0, doubleArrayOf(0.0) + values.toDoubleArray())
        val file = File(dir, "logger.csv")
        CsvExporter.export(session, file)
        return Med17LogParser().parseLogFile(LogType.FUEL_TRIM, file)
    }

    @Test
    fun `the bundled ecu file lists the four stock channels and a log of them is read back`() {
        val ecu = EcuFileParser.parse(File(System.getProperty("user.dir"), "example/med17/MED17_D17162A01C000.ecu"))
        val channels = Med17RowChannels.STOCK_LOGGER
        assertTrue(ecu.entries.keys.containsAll(channels), "missing ${channels - ecu.entries.keys}")

        val data = readBack(listOf("nmot_w", "rl_w", "frm_w") + channels, listOf(3000.0, 90.0, 1.02, 0.25, 0.5, 0.75, 64.0))

        assertEquals(listOf(0.25), data.getValue(H.INTAKE_CAM_FACTOR_HEADER))
        assertEquals(listOf(0.5), data.getValue(H.EXHAUST_CAM_FACTOR_HEADER))
        assertEquals(listOf(0.75), data.getValue(H.FLAP_FACTOR_HEADER))
        assertEquals(listOf(64.0), data.getValue(H.VALVE_LIFT_STATE_HEADER))
    }

    @Test
    fun `the standard identifiers list both trims and a log of them is read back`() {
        val trims = Med17RowChannels.TRIMS
        assertTrue(StandardUdsDids.BY_NAME.keys.containsAll(trims), "missing ${trims - StandardUdsDids.BY_NAME.keys}")

        val data = readBack(listOf("nmot_w", "rl_w") + trims, listOf(3000.0, 90.0, 3.0, -4.0))

        assertEquals(1.03, data.getValue(H.STFT_COLUMN_HEADER).single(), 1e-9)
        assertEquals(0.96, data.getValue(H.LONG_TERM_FT_HEADER).single(), 1e-9)
    }
}

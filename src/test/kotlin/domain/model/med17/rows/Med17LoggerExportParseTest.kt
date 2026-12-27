package domain.model.med17.rows

import data.contract.Med17LogFileContract.Header as H
import data.logger.CsvExporter
import data.logger.LogSample
import data.logger.LogSession
import data.logger.LogVariable
import data.parser.med17log.Med17LogParser
import data.parser.med17log.Med17LogParser.LogType
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** A log the MxT Logger itself wrote: comments, names, a units row and an alias row, then the samples. */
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
}

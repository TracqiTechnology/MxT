package data.logger

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneId
import kotlin.test.assertEquals

class CsvExporterStartTimeTest {

    @TempDir
    lateinit var dir: File

    @Test
    fun `the exported header carries the session's start, not the time of the export`() {
        // A recording made on 17 May 2023 at 09:41:07 local time, exported long afterwards.
        val started = LocalDateTime.of(2023, 5, 17, 9, 41, 7).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        val session = LogSession(
            variables = listOf(
                LogVariable("TimeStamp", "TIME", "sec.ms", 0),
                LogVariable("nmot_w", "EngineSpeed", "1/min", 1),
            ),
            samples = mutableListOf(
                LogSample(0.0, doubleArrayOf(0.0, 2400.0)),
                LogSample(0.05, doubleArrayOf(0.05, 2450.0)),
            ),
            startTime = started,
        )
        val file = File(dir, "recording.csv")

        CsvExporter.export(session, file)

        val header = file.readLines().first { it.startsWith("; Log started at:") }
        assertEquals("; Log started at: 2023-05-17 09:41:07", header)
    }
}

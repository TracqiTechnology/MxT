package data.logs

import data.contract.LogHeaderConfig
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.project.Car
import data.project.Revision
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals

class LearnedTrimSettleTest {
    @TempDir lateinit var dir: File

    private fun recording(
        rev: Int, name: String, start: String, seconds: Int,
        first: Double, last: Double, header: String = "stft_pct,ltft_pct",
    ): StoredLog {
        val file = File(dir, "$name.csv").apply {
            writeText("; MxT Logger Export\nTIME,$header\n0,0,$first\n$seconds,0,$last\n")
        }
        return StoredLog(
            "car", rev, file, LogOrigin.RECORDED, file.name, null, name,
            LogFacts(LogKind.MXT_LOGGER_CSV, startedAt = start, durationSeconds = seconds.toDouble()),
        )
    }

    private fun snapshot(family: EcuPlatform, logs: List<StoredLog>): CarLogAnalysisSnapshot {
        val revisions = (0..4).map {
            Revision(it, "rev $it", binFileName = "$it.bin", sourceFileName = "$it.bin", createdAt = "2026-12-01T00:00:00Z")
        }
        val car = Car("car", "owner", "test", family, revisions = revisions, createdAt = "2026-12-01T00:00:00Z")
        val bins = revisions.associate { it.number to File(dir, it.binFileName).apply { writeText(name) } }
        val definition = TableDefinition("Fuel", "KFKHFM", null, null, data.parser.xdf.AxisDefinition(
            id = "z", type = 0, address = 1, indexCount = 1, sizeBits = 8, rowCount = 1, columnCount = 1,
            unit = "", equation = "X", varId = "", axisValues = emptyList(),
        ))
        val analyzer = RevisionLogAnalyzer(binFingerprinter = { file, _ ->
            when (file.nameWithoutExtension) {
                "0" -> "stock"
                "1", "2" -> "injectors"
                else -> "fuel pump"
            }
        })
        val request = RevisionLogAnalyzer.AnalysisRequest(
            car, 4, logs.groupBy { it.revision }, LogHeaderConfig.DEFAULT, listOf(definition), bins,
        )
        analyzer.computeMissing(request)
        val result = analyzer.peekSnapshot(request)
        assertEquals(true, result.ready)
        assertEquals(setOf(1, 3), result.fuelChangeRevisions)
        return result
    }

    @Test
    fun `the first day settles retrospectively across short logs and same-fuel revisions`() {
        val moving = recording(1, "moving", "2026-12-02T07:00:00", 70, 0.0, 8.0)
        val reset = recording(1, "reset", "2026-12-02T07:05:00", 100, 0.0, 0.0)
        val firstSteady = recording(1, "starts", "2026-12-02T07:10:00", 35, 2.0, 3.0)
        val flat = recording(1, "flat", "2026-12-02T07:15:00", 60, 12.0, 12.0)
        val secondSteady = recording(2, "settles", "2026-12-02T07:20:00", 25, 2.6, 3.5)
        val shortOnly = recording(3, "short", "2026-12-04T08:00:00", 22, 0.0, 1.0)
        val noLearnedTrim = recording(3, "no-trim", "2026-12-04T08:05:00", 60, 0.0, 10.0, "nmot_w,stft_pct")
        val laterDay = recording(4, "later", "2026-12-05T07:00:00", 10, 2.0, 3.0)
        val result = snapshot(EcuPlatform.MED17, listOf(laterDay, reset, noLearnedTrim, secondSteady, flat, moving, shortOnly, firstSteady))
        assertEquals(setOf(moving.id, reset.id, shortOnly.id), result.stillAdapting)
    }

    @Test
    fun `a flat trim adds no time and a moving additive trim can restart a run`() {
        val first = recording(1, "first", "2026-12-02T07:00:00", 35, 0.0, 1.0, "fra_w,rka_w")
        val flat = recording(1, "flat", "2026-12-02T07:05:00", 200, 1.0, 1.0, "fra_w,rka_w")
        val shifted = recording(1, "shifted", "2026-12-02T07:10:00", 40, 3.0, 4.0, "fra_w,rka_w")
        val finish = recording(1, "finish", "2026-12-02T07:20:00", 20, 3.5, 4.5, "fra_w,rka_w")
        assertEquals(setOf(first.id, flat.id), snapshot(EcuPlatform.ME7, listOf(first, flat, shifted, finish)).stillAdapting)
    }
}

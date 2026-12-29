package replay

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onAllNodesWithTag
import data.logger.CsvExporter
import data.logger.LogSample
import data.logger.LogSession
import data.logger.LogVariable
import data.model.EcuPlatform
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.io.TempDir
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.runReplayUiTest
import ui.screens.fueltrim.FuelTrimScreen
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

@Tag("internal-fixture")
@RequiresPrivateTestData
@OptIn(ExperimentalTestApi::class)
class FuelTrimStockLoggerTest {
    @TempDir
    lateinit var temp: File

    @Test
    fun `Logger percent trims correct exactly the three direct homogeneous tables on a full stock definition`() {
        val xdf = File(System.getProperty("mxt.internal.fixtures"), "med17/Big XDF/404E_big.xdf")
        assertTrue(xdf.isFile, "Missing private full definition")
        val bin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        val raw = RawXdf(xdf)
        val trim = raw.tables.filter {
            Regex("""\bInjSys_RelMCorHom[1-3]_MAP\b""", RegexOption.IGNORE_CASE).containsMatchIn(it.description)
        }
        assertEquals(3, trim.size)
        assertEquals(4, raw.tables.count { it.description.contains("RelMCorHSp", ignoreCase = true) })

        DraftSessions.open(xdf, bin, family = EcuPlatform.MED17).use { session ->
            val before = session.bytes()
            val load = commonPoint(trim.map { it.x!!.values(before).flatten() })
            val rpm = commonPoint(trim.map { it.y!!.values(before).flatten() })
            val log = temp.resolve("logger-stock.csv")
            CsvExporter.export(
                LogSession(
                    variables = listOf(
                        LogVariable("nmot_w", "Engine speed", "rpm", 1),
                        LogVariable("rl_w", "Engine load", "%", 2),
                        LogVariable("stft_pct", "Short term fuel trim", "%", 3),
                        LogVariable("ltft_pct", "Long term fuel trim", "%", 4),
                    ),
                    samples = MutableList(100) { i ->
                        LogSample(i / 10.0, doubleArrayOf(i / 10.0, rpm, load, 12.5, 0.0))
                    },
                ),
                log,
            )
            session.fixture.clearMap(CalibrationMapSlot.KFMIOP)
            CarLogs.open(listOf(log), fixture = session.fixture)

            runReplayUiTest(testTimeout = 10.minutes) {
                setContent { session.fixture.ProvideKoin { FuelTrimScreen() } }
                awaitTag("fuel-trim-status", 120_000) { it.startsWith("✓ Loaded 1 file(s)") }
                assertTrue(onAllNodesWithTag("map-switch-picker").fetchSemanticsNodes().isEmpty())
                writeFuelTrim(3)
                session.awaitShownMatchesDisk()
            }

            val after = session.bytes()
            val unchanged = after.copyOf()
            for (table in trim) {
                val c = table.x!!.values(before).flatten().indexOf(load)
                val r = table.y!!.values(before).flatten().indexOf(rpm)
                val axis = table.z
                val cell = axis.address!! + (axis.bits / 8) * if (axis.byColumn) c * axis.rows + r else r * axis.cols + c
                assertTrue(abs(axis.raw(after, r, c) - axis.raw(before, r, c) * 1.125) <= 1.0)
                before.copyInto(unchanged, cell, cell, cell + axis.bits / 8)
            }
            assertContentEquals(before, unchanged, "only the three independently located cells differ")
        }
    }

    private fun commonPoint(axes: List<List<Double>>): Double =
        axes.map { it.toSet() }.reduce(Set<Double>::intersect).sorted().let { it[it.size / 2] }
}

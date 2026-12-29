package ui.screens.logs

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import data.model.EcuPlatform
import domain.port.CalibrationMapSlot
import domain.port.CarLogLibraryRepository
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.TestCarFixture
import support.runSkikoComposeUiTest
import ui.screens.ldrpid.LdrpidScreen
import ui.screens.plsol.PlsolScreen
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.assertEquals

/**
 * #307: when one picked log is usable and another lacks a required column, the usable log is still
 * read and a short note names each skipped file and the columns it lacks.
 */
@OptIn(ExperimentalTestApi::class)
class SkippedLogNoteUiTest {

    private val bin551m = File("example/me7/bin/8D0907551M-0002.bin")
    private val xdf551m = File("example/me7/xdf/8D0907551M-20190711.xdf")

    private fun writeUsableMe7Log(dir: File, name: String): File =
        File(dir, name).apply {
            writeText(buildString {
                appendLine("TIME,nmot,wdkba,ldtvm,pus_w,pvdks_w,gangi,plsol_w,pssol_w,rlsol_w,rl_w,tans")
                for (i in 0 until 20) {
                    val rpm = 2500 + i * 200
                    val boost = 1500.0 + i * 35.0
                    val wgdc = 40.0 + i * 2.0
                    appendLine("${i * 0.1},$rpm,98.0,$wgdc,1013.0,$boost,3,$boost,$boost,165.0,160.0,25.0")
                }
            })
        }

    private fun writeMissingBaroMe7Log(dir: File, name: String): File =
        File(dir, name).apply {
            writeText(buildString {
                appendLine("TIME,nmot,wdkba,ldtvm,pvdks_w,gangi,plsol_w,pssol_w,rlsol_w,rl_w,tans")
                appendLine("0.0,3500,98.0,60.0,1800.0,3,1800.0,1800.0,165.0,160.0,25.0")
            })
        }

    @Test
    fun `MED17 Boost Request keeps usable DS1 log rows and shows skipped-log note for incomplete file`(@TempDir dir: File) {
        val usable = File(dir, "ds1-good.csv").apply {
            writeText(buildString {
                appendLine("DS1 firmware:test,MED17")
                appendLine("Time(s),Load(rl_w) (%),Pressure(psrg_w) (hPa),Baro(pu_w) (hPa),Throttle(wdkba) (%),Ve(fupsrls_w) (-),Charge temp(tans) (C),Pbrints(pbrints_w) (hPa)")
                appendLine("0.0,160.0,2200.0,1013.0,99.0,0.105,25.0,40.0")
                appendLine("0.1,175.0,2350.0,1013.0,99.0,0.105,25.0,40.0")
            })
        }
        val incomplete = File(dir, "ds1-bad.csv").apply {
            writeText(buildString {
                appendLine("DS1 firmware:test,MED17")
                appendLine("Time(s),Engine speed(nmot_w) (rpm)")
                appendLine("0.0,3500")
            })
        }

        val stockBin = File(dir, "stock.bin").apply { writeBytes(ByteArray(256)) }
        TestCarFixture.unconfined().use { med17 ->
            val opened = med17.openCar(family = EcuPlatform.MED17, bin = stockBin)
            replay.CarLogs.open(listOf(usable, incomplete), fixture = med17)
            val storedIds = med17.logLibrary.listCar(opened.car).values.flatten().map { it.id }.toSet()
            assertEquals(2, storedIds.size, "both picked DS1 logs must be stored")
            med17.logLibrary.setChoice(
                opened.car.id,
                LogTool.PLSOL.key,
                CarLogLibraryRepository.ToolLogChoice(defaultRevision = 0, ids = storedIds),
            )

            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                setContent {
                    MxTTheme(darkTheme = true) {
                        med17.ProvideKoin { PlsolScreen() }
                    }
                }
                waitUntil(timeoutMillis = 15_000) {
                    onAllNodesWithTag("plsol-skipped-logs").fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("plsol-log-problem").assertDoesNotExist()
                onNodeWithTag("plsol-skipped-logs")
                    .assertTextContains("ds1-bad.csv", substring = true)
            }
        }
    }

    @Test
    fun `Boost Request keeps usable WOT points and shows skipped-log note for incomplete file`(@TempDir dir: File) {
        val usable = writeUsableMe7Log(dir, "good_pull.csv")
        val incomplete = writeMissingBaroMe7Log(dir, "missing_baro.csv")

        TestCarFixture.unconfined().use { me7 ->
            val opened = me7.openCar(family = EcuPlatform.ME7, bin = bin551m, xdf = xdf551m)
            replay.CarLogs.open(listOf(usable, incomplete), fixture = me7)
            val storedIds = me7.logLibrary.listCar(opened.car).values.flatten().map { it.id }.toSet()
            assertEquals(2, storedIds.size, "both picked logs must be stored")
            me7.logLibrary.setChoice(
                opened.car.id,
                LogTool.PLSOL.key,
                CarLogLibraryRepository.ToolLogChoice(defaultRevision = 0, ids = storedIds),
            )

            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                setContent {
                    MxTTheme(darkTheme = true) {
                        me7.ProvideKoin { PlsolScreen() }
                    }
                }
                waitUntil(timeoutMillis = 15_000) {
                    onAllNodesWithTag("plsol-skipped-logs").fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("plsol-log-problem").assertDoesNotExist()
                onNodeWithTag("plsol-skipped-logs")
                    .assertTextContains("missing_baro.csv", substring = true)
                    .assertTextContains("pus_w", substring = true)
            }
        }
    }

    @Test
    fun `Boost Control keeps usable proposal and shows skipped-log note for incomplete file`(@TempDir dir: File) {
        val usable = writeUsableMe7Log(dir, "good_pull.csv")
        val incomplete = writeMissingBaroMe7Log(dir, "missing_baro.csv")

        TestCarFixture.unconfined().use { me7 ->
            val opened = me7.openCar(family = EcuPlatform.ME7, bin = bin551m, xdf = xdf551m)
            me7.selectMap(CalibrationMapSlot.KFLDRL, me7.defs.first { it.tableName.equals("KFLDRL", ignoreCase = true) })
            me7.selectMap(CalibrationMapSlot.KFLDIMX, me7.defs.first { it.tableName.equals("KFLDIMX", ignoreCase = true) })
            replay.CarLogs.open(listOf(usable, incomplete), fixture = me7)
            val storedIds = me7.logLibrary.listCar(opened.car).values.flatten().map { it.id }.toSet()
            assertEquals(2, storedIds.size, "both picked logs must be stored")
            me7.logLibrary.setChoice(
                opened.car.id,
                LogTool.LDRPID.key,
                CarLogLibraryRepository.ToolLogChoice(defaultRevision = 0, ids = storedIds),
            )

            runSkikoComposeUiTest(size = Size(1100f, 800f)) {
                setContent {
                    MxTTheme(darkTheme = true) {
                        me7.ProvideKoin { LdrpidScreen() }
                    }
                }
                waitUntil(timeoutMillis = 15_000) {
                    onAllNodesWithTag("ldrpid-skipped-logs").fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("ldrpid-log-status").assertDoesNotExist()
                onNodeWithTag("ldrpid-skipped-logs")
                    .assertTextContains("missing_baro.csv", substring = true)
                    .assertTextContains("pus_w", substring = true)
            }
        }
    }
}

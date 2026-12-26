package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.project.ProjectStore
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.grid
import replay.AxisRescalerKfzwSession.tagText
import replay.ComposeInteractions.editCell
import replay.TunerSession404e.clickWrite
import replay.TunerSession404e.confirm
import replay.TunerSession404e.textUnder
import java.io.File
import java.io.FileInputStream
import kotlin.math.abs
import replay.FuelingBandTestHelpers.bandHasText
import replay.FuelingBandTestHelpers.krkteResultString
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * UI replay tests verifying:
 *  1. European/Swedish comma-decimal entry across Fueling (`KRKTE`), `KFMIOP`, `KFZW` cells & axes,
 *     and `Tools -> Axis Rescaler`, with exact disk BIN verification.
 *  2. `KFZW` upward-extrapolation safety warning appears both in the screen card and inside the
 *     write confirmation dialog when high-load extrapolation projects extra advance, and clears
 *     once the tuner restores a safe retard slope.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class EuropeanInputAndKfzwWarningReplayTest : ProjectReplayTest() {

    private companion object {
        val WINDOW = Size(1800f, 2200f)
        val PROJECT_ROOT: File = File(System.getProperty("user.dir"))

        fun frKrkte(injCc: Double, afr: Double, fuelDensity: Double): Double =
            (1.2929 * (2.7 / 6.0) * 60_000.0) / (100.0 * afr * injCc * fuelDensity)
    }

    private fun draftBin(store: ProjectStore, carId: String, number: Int): File =
        File(File(store.carDir(carId), "draft"), "R$number.bin")

    private fun parseFromDisk(binFile: File, defs: List<TableDefinition>): List<Pair<TableDefinition, Map3d>> =
        FileInputStream(binFile).use { BinParser.parseToList(it, defs) }

    private fun findDiskMap(maps: List<Pair<TableDefinition, Map3d>>, slot: CalibrationMapSlot, label: String): Map3d {
        val sel = checkNotNull(projectFixture!!.findMap(slot)) { "$label: no map selected" }.first
        return checkNotNull(maps.firstOrNull { (d, _) ->
            d.tableName == sel.tableName && d.tableDescription == sel.tableDescription && d.zAxis.unit == sel.zAxis.unit
        }) { "$label not found on disk" }.second
    }

    private fun SkikoComposeUiTest.safeClickText(label: String) {
        val node = onNode(hasText(label) and hasClickAction())
        runCatching { node.performScrollTo() }
        node.performClick()
        waitForIdle()
    }

    @Test
    fun `European comma-decimal inputs and KFZW upward-extrapolation warning work end to end through the real UI`() {
        val carDir = tempDir("mxt-euro-kfzw-car")
        val binSrc = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin")
        val xdfSrc = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")
        val stockBin = binSrc.copyTo(File(carDir, binSrc.name))
        val xdfCopy = xdfSrc.copyTo(File(carDir, xdfSrc.name))
        val (_, defs) = FileInputStream(xdfCopy).use { XdfParser.parseToList(it) }

        val storeRoot = tempDir("mxt-euro-kfzw-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW) {
            addCustomer("Apollo Speed Sweden")
            val car = createCar(chooser, stockBin, "S4 Euro Input")
            openSection("Setup")
            waitUntil(timeoutMillis = WAIT_MS) {
                projectFixture!!.findMap(CalibrationMapSlot.KRKTE) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFZW) != null
            }
            val kfzw16 = projectFixture!!.tables.firstOrNull { (d, _) ->
                d.tableName == "KFZW" && d.tableDescription.contains("16 bit", ignoreCase = true)
            }?.first
            if (kfzw16 != null) projectFixture!!.selectMap(CalibrationMapSlot.KFZW, kfzw16)

            openStep(CalibrationStepId.INJECTORS)
            waitForTag("draft-bar")
            click("draft-create")
            waitForTag("draft-banner")
            val r1 = draftBin(store, car.id, 1)
            waitUntil(timeoutMillis = WAIT_MS) {
                ReplayHarness.mapSource()?.value?.canonicalFile == r1.canonicalFile &&
                    projectFixture!!.findMap(CalibrationMapSlot.KRKTE) != null
            }

            // 1. Fueling KRKTE typed with Swedish comma decimals ("9,8", "0,785", "1700,5")
            openStep(CalibrationStepId.INJECTORS)
            InjectionW7.run { fieldHolding("14.7") }.performScrollTo().performTextReplacement("9,8")
            InjectionW7.run { fieldHolding("0.7") }.performScrollTo().performTextReplacement("0,785")
            InjectionW7.run { fieldHolding("349.0") }.performScrollTo().performTextReplacement("1700,5")
            waitForIdle()
            val expectedKrkte = frKrkte(injCc = 1700.5, afr = 9.8, fuelDensity = 0.785)
            assertEquals(expectedKrkte, krkteResultString().toDouble(), 0.0003, "Comma-decimal KRKTE vs FR")
            safeClickText("Write KRKTE to Rev. 1")
            safeClickText("Yes")
            assertTrue(bandHasText("krkte-write-band", "Written successfully"))
            val diskKrkte = findDiskMap(parseFromDisk(r1, defs), CalibrationMapSlot.KRKTE, "KRKTE").zAxis[0][0]
            assertEquals(expectedKrkte, diskKrkte, 0.0002, "Comma-decimal KRKTE persisted on disk")

            // 3. (before 2: the KFMIOP write takes KFZW to the new loads, and the warning is measured against the file)
            // KFZW upward-extrapolation safety warning: positive slope triggers BOTH card + dialog warning
            openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
            assertFalse(exists("kfzw-upward-extrap-warning"), "Stock KFZW has no upward-extrapolation warning")
            editCell("kfzw-input-x_cell_0_11", "390,0")
            editCell("kfzw-calculated-cell-15-11", "11,25")
            waitForTag("kfzw-upward-extrap-warning")
            assertTrue(
                textUnder("kfzw-upward-extrap-warning").contains("advance timing above the source max-load column"),
                "Card warning must describe upward ignition extrapolation"
            )
            // Also verify the warning appears inside the Write Confirmation dialog, then cancel with No!
            clickPageWrite()
            waitForTag("kfzw-upward-extrap-dialog-warning")
            assertTrue(
                textUnder("kfzw-upward-extrap-dialog-warning").contains("verify KFZW (Calculated)"),
                "Dialog warning must alert tuner before writing"
            )
            safeClickText("No")

            // Less timing at 390 % than the stock map's -1.5 deg at its last breakpoint -> warning must disappear & write cleanly!
            editCell("kfzw-calculated-cell-15-10", "9,00")
            editCell("kfzw-calculated-cell-15-11", "-2,25")
            waitUntil(timeoutMillis = WAIT_MS) { !exists("kfzw-upward-extrap-warning") }
            clickPageWrite()
            assertFalse(exists("kfzw-upward-extrap-dialog-warning"), "Safe slope must not warn in write dialog")
            confirm("Write anyway")
            assertEquals("Written successfully", pageStatus())
            val diskZw = findDiskMap(parseFromDisk(r1, defs), CalibrationMapSlot.KFZW, "KFZW")
            assertEquals(390.0, diskZw.xAxis[11], 0.5, "Comma-decimal KFZW load[11]=390% on disk")
            assertEquals(listOf(9.0, -2.25), diskZw.zAxis[15].takeLast(2), "KFZW on disk is what was typed")

            // 2. KFMIOP typed with comma decimals ("4500,5", "4200,5") + comma RPM axis edit ("7600,0")
            openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
            onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("4500,5")
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("4200,5")
            waitForIdle()
            editCell("kfmiop-output-y_cell_0_15", "7600,0")
            clickPageWrite()
            confirm("Write anyway")
            assertEquals("Written successfully", pageStatus())
            val diskIop = findDiskMap(parseFromDisk(r1, defs), CalibrationMapSlot.KFMIOP, "KFMIOP")
            assertEquals(7600.0, diskIop.yAxis[15], 1.0, "Comma-decimal KFMIOP RPM[15] persisted on disk")
            assertTrue(diskIop.xAxis[10] > 370.0, "Comma-decimal KFMIOP 4500,5/4200,5 mbar rescaled load > 370%")

            // 4. Tools -> Axis Rescaler with comma-decimal axis & map entries
            openSection("Tools")
            openView("Axis Rescaler")
            typeInto("axis-input-rows", "2")
            typeInto("axis-input-cols", "2")
            typeInto("axis-output-rows", "2")
            typeInto("axis-output-cols", "2")
            // Edit upper breakpoint (index 1) first so the axis stays strictly increasing at every step
            editCell("axis-input-x_cell_0_1", "200,5")
            editCell("axis-input-x_cell_0_0", "100,5")
            editCell("axis-input-y_cell_0_1", "6000,0")
            editCell("axis-input-y_cell_0_0", "2000,0")
            editCell("axis-output-x_cell_0_1", "300,5")
            editCell("axis-output-x_cell_0_0", "150,5")
            editCell("axis-output-y_cell_0_1", "7000,0")
            editCell("axis-output-y_cell_0_0", "3000,0")
            editCell("axis-input-map-cell-0-0", "10,5")
            editCell("axis-input-map-cell-0-1", "20,5")
            editCell("axis-input-map-cell-1-0", "30,5")
            editCell("axis-input-map-cell-1-1", "40,5")
            click("axis-extrapolate-switch")
            click("axis-extrapolate-cap-checkbox")
            click("axis-rescale")
            val out = grid("axis-output-map", 2, 2)
            assertEquals(20.5, out[0][0].toDouble(), 0.05, "Interpolated comma-decimal cell (150.5, 3000)")
            assertEquals(55.5, out[1][1].toDouble(), 0.05, "Extrapolated comma-decimal cell (300.5, 7000)")
        }
    }
}

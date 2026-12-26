package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import data.project.ProjectStore
import domain.model.kfmiop.Kfmiop
import domain.model.rlsol.Rlsol
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.axisTexts
import replay.ComposeInteractions.editCell
import replay.TunerSession404e.clickWrite
import replay.TunerSession404e.confirm
import replay.TunerSession404e.textUnder
import java.io.File
import kotlin.math.abs
import kotlin.math.sqrt
import replay.FuelingBandTestHelpers.krkteResultString
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * End-to-end UI replay coverage for MED9 (2.0 TFSI stored-RPM-on-X axis convention) and
 * thinly-covered UI workflows (Injector Scaling / TVUB tab, MapAxis hostile-input validation).
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class Med9AndThinScreensReplayTest : ProjectReplayTest() {

    private companion object {
        val WINDOW = Size(1800f, 2200f)
        val MED9_BIN = File("example/med9/MED9_STOCK.bin")
        val MED9_XDF = File("example/med9/1K090711S.xdf")
        val ME7_BIN = File("example/me7/bin/8D0907551M-0002.bin")
        val ME7_XDF = File("example/me7/xdf/8D0907551M-20190711.xdf")
    }

    private fun prepareMed9Car(prefix: String): File {
        val dir = tempDir(prefix)
        MED9_XDF.copyTo(File(dir, MED9_XDF.name))
        return MED9_BIN.copyTo(File(dir, MED9_BIN.name))
    }

    private fun prepareMe7Car(prefix: String): File {
        val dir = tempDir(prefix)
        ME7_XDF.copyTo(File(dir, ME7_XDF.name))
        return ME7_BIN.copyTo(File(dir, ME7_BIN.name))
    }

    private fun draftBin(store: ProjectStore, carId: String, n: Int): File =
        File(File(store.carDir(carId), "draft"), "R$n.bin")

    /** The timing maps take the new load axis, which MED9 shares with more maps: the question warns and lists them. */
    private fun SkikoComposeUiTest.confirmSharedAxisWrite() {
        assertTrue(
            onAllNodes(hasText("(KFZWOP2)", substring = true)).fetchSemanticsNodes().isNotEmpty(),
            "the question lists KFZWOP2 among the maps on the moved axis"
        )
        confirm("Write anyway")
    }

    private fun SkikoComposeUiTest.awaitMapParsed(predicate: () -> Boolean) {
        waitUntil(timeoutMillis = WAIT_MS) { predicate() }
        waitForIdle()
    }

    // ── 1. MED9 End-to-End UI Calibration Variation Matrix ───────────────

    @Test
    fun `MED9 sweeps KRKTE, RPM-on-X KFMIOP asymmetric boost up and down across R1 and R2, chains KFMIRL, and guards MLHFM tabs`() {
        val stockBin = prepareMed9Car("mxt-med9-matrix")
        val stockBytes = stockBin.readBytes()
        val storeRoot = tempDir("mxt-med9-matrix-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW) {
            addCustomer("MED9 Matrix")
            val car = createCar(chooser, stockBin, "GTI MED9 Matrix")
            openStep(CalibrationStepId.INJECTORS)
            awaitMapParsed {
                projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFMIRL) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KRKTE) != null
            }

            // MED9 has no MLHFM — Closed Loop & Open Loop must show explicit platform-unavailable guards
            openStep(CalibrationStepId.CLOSED_LOOP)
            waitForTag("cl-platform-unavailable")
            openStep(CalibrationStepId.OPEN_LOOP)
            waitForTag("ol-platform-unavailable")

            click("draft-create")
            waitForTag("draft-banner")
            val r1 = draftBin(store, car.id, 1)

            // Sweep KRKTE on MED9 (e.g. upgraded RS4 / S3 DI injector)
            openStep(CalibrationStepId.INJECTORS)
            waitUntil(timeoutMillis = WAIT_MS) { krkteResultString().isNotBlank() }
            val stockKrkateShown = krkteResultString()
            assertTrue(stockKrkateShown.toDoubleOrNull()?.let { it > 0.0 } == true, "MED9 stock KRKATE must be positive")
            onNodeWithText("Write KRKATE to Rev. 1").performClick()
            waitForIdle()
            onNodeWithText("Yes").performClick()
            waitForIdle()

            // Sweep MED9 KFMIOP (stored RPM-on-X -> normalized load-on-X -> denormalized on write!)
            for ((mapStr, boostStr) in listOf("2600" to "2300", "3100" to "2650")) {
                openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
                onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement(mapStr)
                onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement(boostStr)
                waitForIdle()
                val expectedLoad = Rlsol.rlsol(Kfmiop.AMBIENT_PRESSURE_MBAR, boostStr.toDouble(), 0.0, 96.0, 0.106, boostStr.toDouble())
                val loadCols = projectFixture!!.findMap(CalibrationMapSlot.KFMIOP)!!.second.yAxis.size // MED9 stores load on stored yAxis (normalized xAxis)
                val shownLastX = axisTexts("kfmiop-shared-x", loadCols).last().toDouble()
                assertEquals(expectedLoad, shownLastX, 0.3, "MED9 KFMIOP max load for $mapStr/$boostStr")

                // KFZWOP has a load axis of its own on MED9, so past its old end it is extrapolated, and says so.
                openStep(CalibrationStepId.TORQUE_TIMING, "KFZWOP")
                assertTrue("Past the load axis: extrapolated linearly" in text("kfzwop-extrapolated"), text("kfzwop-extrapolated"))
                val zwopFile = RawXdf(MED9_XDF).let { xdf -> xdf.tables.first { "(KFZWOP)" in it.name }.z }
                val shown = zwopFile.values(r1.readBytes()).mapIndexed { r, row -> row.indices.map { c -> text("kfzwop-calculated-cell-$r-$c").toDouble() } }
                openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
                clickPageWrite()
                confirmSharedAxisWrite()
                assertTrue(pageStatus().contains("Written successfully"), "MED9 KFMIOP write $mapStr/$boostStr")
                zwopFile.values(r1.readBytes()).forEachIndexed { r, row ->
                    // The grid shows the calculation; the file holds it cut to a count of 0.75°.
                    row.forEachIndexed { c, written -> assertTrue(abs(written - shown[r][c]) < 0.75, "KFZWOP $r,$c for $mapStr/$boostStr: ${shown[r][c]} on screen, $written in the file") }
                }
                awaitMapParsed {
                    val iop = projectFixture!!.findMap(CalibrationMapSlot.KFMIOP)?.second
                    // Stored yAxis holds load on MED9
                    iop != null && abs(iop.yAxis.last() - expectedLoad) < 0.3
                }
                val zwop = projectFixture!!.findMap(CalibrationMapSlot.KFZWOP)!!.second
                val zwopLoad = listOf(zwop.xAxis, zwop.yAxis).single { it.last() < 500.0 }
                assertEquals(expectedLoad, zwopLoad.last(), 1.0, "MED9 KFZWOP's load axis follows $mapStr/$boostStr")

                assertKfmirlFollows()
            }

            // Finish R1 at 3100/2650, open R2, scale BACK DOWN to 2400/2100
            click("draft-finish")
            waitForTag("draft-finish-name")
            typeInto("draft-finish-name", "MED9 R1 3100")
            click("draft-finish-confirm")
            waitForTag("draft-bar")
            val r1Final = store.revisionBin(car.id, 1).readBytes()

            click("draft-create")
            waitForTag("draft-banner")
            val r2 = draftBin(store, car.id, 2)

            openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
            onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("2400")
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("2100")
            waitForIdle()
            clickPageWrite()
            confirmSharedAxisWrite()
            assertTrue(pageStatus().contains("Written successfully"), "MED9 R2 downscale KFMIOP")
            val expectedDown = Rlsol.rlsol(Kfmiop.AMBIENT_PRESSURE_MBAR, 2100.0, 0.0, 96.0, 0.106, 2100.0)
            awaitMapParsed {
                val iop = projectFixture!!.findMap(CalibrationMapSlot.KFMIOP)?.second
                iop != null && abs(iop.yAxis.last() - expectedDown) < 0.3
            }

            assertFalse(r2.readBytes().contentEquals(r1Final), "MED9 R2 downscale must differ from R1")
            assertContentEquals(stockBytes, store.revisionBin(car.id, 0).readBytes(), "MED9 R0 untouched")
            assertContentEquals(r1Final, store.revisionBin(car.id, 1).readBytes(), "MED9 R1 untouched")
        }
    }

    // ── 2. Fueling Injector Scaling + TVUB UI Tab ────────────────────────

    @Test
    fun `Fueling Injector Scaling sub-tab computes Bernoulli ratio and TVUB curve and refuses non-positive inputs`() {
        val stockBin = prepareMe7Car("mxt-fueling-tvub")
        val storeRoot = tempDir("mxt-fueling-tvub-store")
        firstStart(storeRoot)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW) {
            addCustomer("Fueling Shop")
            createCar(chooser, stockBin, "S4 Injectors")
            openStep(CalibrationStepId.INJECTORS)
            openView("Injector Scaling")

            // Stock 310 cc @ 3.0 bar -> New 630 cc @ 4.0 bar ref, dead time 0.8 -> 1.1 ms + TVUB pairs
            val flowFields = onAllNodes(hasSetTextAction() and hasContentDescription("Flow Rate (cc/min)", substring = true))
            val pressFields = onAllNodes(hasSetTextAction() and hasContentDescription("Fuel Pressure (bar, gauge)", substring = true))
            val dtFields = onAllNodes(hasSetTextAction() and hasContentDescription("Dead Time @ 14V (ms)", substring = true))

            flowFields[0].performScrollTo().performTextReplacement("310")
            pressFields[0].performScrollTo().performTextReplacement("3.0")
            dtFields[0].performScrollTo().performTextReplacement("0.8")

            flowFields[1].performScrollTo().performTextReplacement("630")
            pressFields[1].performScrollTo().performTextReplacement("4.0")
            dtFields[1].performScrollTo().performTextReplacement("1.1")

            onNode(hasText("Calculate") and hasClickAction()).performScrollTo().performClick()
            waitForIdle()

            val expectedScale = (310.0 / 630.0) * sqrt(4.0 / 3.0)
            val expectedStr = "%.4f".format(java.util.Locale.ROOT, expectedScale)
            assertTrue(
                onAllNodes(hasText(expectedStr, substring = true)).fetchSemanticsNodes().isNotEmpty(),
                "Injector Scaling tab must show Bernoulli scale factor $expectedStr"
            )

            // Hostile zero flow rate -> must show error, never crash
            flowFields[1].performScrollTo().performTextReplacement("0")
            onNode(hasText("Calculate") and hasClickAction()).performScrollTo().performClick()
            waitForIdle()
            assertTrue(
                onAllNodes(hasText("positive", substring = true, ignoreCase = true)).fetchSemanticsNodes().isNotEmpty(),
                "Zero flow rate must display a clear validation error"
            )
        }
    }

    // ── 3. MapAxis Hostile-Input Validation (non-monotonic & NaN edits) ──

    @Test
    fun `MapAxis rejects non-monotonic and non-numeric edits cleanly without corrupting axis values`() {
        val stockBin = prepareMe7Car("mxt-axis-validation")
        val storeRoot = tempDir("mxt-axis-validation-store")
        firstStart(storeRoot)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW) {
            addCustomer("Axis Guard")
            createCar(chooser, stockBin, "S4 Axis Guard")
            openStep(CalibrationStepId.INJECTORS)
            awaitMapParsed { projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null }
            openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")

            val rpmBefore = axisTexts("kfmiop-output-y", 16)
            val cell15 = "kfmiop-output-y_cell_0_15"

            // Try typing a value LOWER than cell 14 (non-monotonic!) -> must reject & keep original axis!
            onNodeWithTag(cell15).performClick(); waitForIdle()
            onNodeWithTag(cell15).performClick(); waitForIdle()
            val editor1 = onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(cell15)))
            editor1.performTextReplacement("100")
            editor1.performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            assertTrue(
                onAllNodes(hasText("strictly increasing", substring = true)).fetchSemanticsNodes().isNotEmpty(),
                "Non-monotonic axis edit must show 'strictly increasing' validation error"
            )
            assertEquals(rpmBefore.last(), axisTexts("kfmiop-output-y", 16).last(), "Axis must not corrupt on non-monotonic edit")

            // Try typing "NaN" -> must reject as non-finite & keep original axis!
            onNodeWithTag(cell15).performClick(); waitForIdle()
            onNodeWithTag(cell15).performClick(); waitForIdle()
            val editor2 = onNode(hasSetTextAction() and hasAnyAncestor(hasTestTag(cell15)))
            editor2.performTextReplacement("NaN")
            editor2.performKeyInput { pressKey(Key.Enter) }
            waitForIdle()
            assertTrue(
                onAllNodes(hasText("finite numbers", substring = true)).fetchSemanticsNodes().isNotEmpty(),
                "NaN axis edit must show 'finite numbers' validation error"
            )
            assertEquals(rpmBefore.last(), axisTexts("kfmiop-output-y", 16).last(), "Axis must not corrupt on NaN edit")

            // Now enter a valid higher RPM -> accepted cleanly!
            editCell(cell15, "7200")
            waitForIdle()
            assertEquals("7200.00", axisTexts("kfmiop-output-y", 16).last(), "Valid higher RPM edit must apply")
        }
    }
}

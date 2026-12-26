package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.geometry.Size
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import data.model.EcuPlatform
import data.project.CarContext
import data.project.ProjectStore
import data.repository.CarSharedAxisWorkspace
import di.CarScopeOwner
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import domain.port.SharedAxisWorkspace
import org.junit.jupiter.api.Tag
import org.koin.dsl.module
import replay.AxisRescalerKfzwSession.axisTexts
import replay.TunerSession404e.clickWrite
import replay.TunerSession404e.confirm
import replay.TunerSession404e.textUnder
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import java.io.File
import java.util.Locale
import replay.FuelingBandTestHelpers.bandBefore
import replay.FuelingBandTestHelpers.krkteResultString
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Universal UI reactivity, post-write survival/idempotency, cross-car isolation, and
 * European-locale (`sv_SE`) invariants verified end-to-end through the real Compose UI.
 */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class UniversalScreenInvariantsReplayTest : ProjectReplayTest() {

    private companion object {
        val WINDOW = Size(1800f, 2200f)
        val ME7_XDF = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val ME7_BIN = File("example/me7/bin/8D0907551M-0002.bin")
        const val MED17_XDF_REL = "example/med17/404E/404E_normal.xdf"
        const val MED17_BIN_REL = "example/med17/404E/MED17_1_62_STOCK.bin"
    }

    private fun prepare551mCarFiles(prefix: String): File {
        val dir = tempDir(prefix)
        ME7_XDF.copyTo(File(dir, ME7_XDF.name))
        return ME7_BIN.copyTo(File(dir, ME7_BIN.name))
    }

    private fun prepare404eCarFiles(prefix: String): File {
        val dir = tempDir(prefix)
        val xdf = PrivateTestData.file(MED17_XDF_REL)
        val bin = PrivateTestData.file(MED17_BIN_REL)
        xdf.copyTo(File(dir, xdf.name))
        return bin.copyTo(File(dir, bin.name))
    }

    private fun draftBin(store: ProjectStore, carId: String, number: Int): File =
        File(File(store.carDir(carId), "draft"), "R$number.bin")

    private fun SkikoComposeUiTest.awaitMapParsed(predicate: () -> Boolean) {
        waitUntil(timeoutMillis = WAIT_MS) { predicate() }
        waitForIdle()
    }

    // ── 1. Dual Injection post-write non-double-scaling invariant ─────────

    @Test
    @RequiresPrivateTestData
    fun `Dual Injection clears scaling result after Write so a second click cannot double-scale KRKTE_PFI or KRKTE_GDI`() {
        val stockBin = prepare404eCarFiles("mxt-inv-dual")
        val storeRoot = tempDir("mxt-inv-dual-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW) {
            addCustomer("Invariant Dual")
            val car = createCar(chooser, stockBin, "RS3 Dual Inv", chooseProfileOption = 0)
            openStep(CalibrationStepId.INJECTORS)
            awaitMapParsed {
                projectFixture!!.findMap(CalibrationMapSlot.KRKTE_PFI) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KRKTE_GDI) != null
            }

            click("draft-create")
            waitForTag("draft-banner")
            val r1 = draftBin(store, car.id, 1)

            // Port injector: calculate & write once -> Write button must immediately disable!
            openStep(CalibrationStepId.INJECTORS, "Dual Injection")
            InjectionW7.run { field("Flow Rate (cc/min)", 1) }.performScrollTo().performTextReplacement("440")
            onNodeWithText("Calculate Port KRKATE Scale Factor").performScrollTo().performClick()
            waitForIdle()
            onNodeWithText("Write KRKATE_PFI to Rev. 1").performScrollTo().performClick()
            waitForIdle()
            onNodeWithText("Yes").performClick()
            waitForIdle()
            val afterPfiWrite = r1.readBytes()
            onNodeWithText("Write KRKATE_PFI to Rev. 1").assertIsNotEnabled()
            assertFalse(
                onAllNodes(hasText("KRKATE_PFI scale factor:", substring = true)).fetchSemanticsNodes().isNotEmpty(),
                "Port Result card must clear after Write instead of recomputing scaleFactor^2"
            )

            // Direct injector: calculate & write once -> Write button must immediately disable!
            openView("Direct Injector")
            InjectionW7.run { field("Flow Rate (cc/min)", 1) }.performScrollTo().performTextReplacement("1615.5")
            onNodeWithText("Calculate DI KRKATE Scale Factor").performScrollTo().performClick()
            waitForIdle()
            onNodeWithText("Write KRKATE_GDI to Rev. 1").performScrollTo().performClick()
            waitForIdle()
            onNodeWithText("Yes").performClick()
            waitForIdle()
            val afterGdiWrite = r1.readBytes()
            assertFalse(afterGdiWrite.contentEquals(afterPfiWrite), "DI write must modify BIN")
            onNodeWithText("Write KRKATE_GDI to Rev. 1").assertIsNotEnabled()
            assertFalse(
                onAllNodes(hasText("KRKATE_GDI scale factor:", substring = true)).fetchSemanticsNodes().isNotEmpty(),
                "DI Result card must clear after Write instead of recomputing scaleFactor^2"
            )
        }
    }

    // ── 2. MapPickerDialog filter-typing selection invariant ────────────

    @Test
    fun `MapPickerDialog selects the filtered match when typing instead of snapping back to initialValue`() {
        val stockBin = prepare551mCarFiles("mxt-inv-picker")
        val storeRoot = tempDir("mxt-inv-picker-store")
        firstStart(storeRoot)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW) {
            addCustomer("Invariant Picker")
            createCar(chooser, stockBin, "S4 Picker")
            openStep(CalibrationStepId.INJECTORS)
            awaitMapParsed { projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null }

            openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
            val beforeMapName = projectFixture!!.findMap(CalibrationMapSlot.KFMIOP)!!.first.tableName
            onNodeWithText("Select Map").performClick()
            waitForTag("map-picker-set")

            // Type a filter that excludes KFMIOP and matches KFMIRL -> pressing Set must pick the filtered match!
            onNode(hasSetTextAction() and hasText("Filter", substring = true)).performTextReplacement("KFMIRL")
            waitForIdle()
            click("map-picker-set")
            waitForIdle()

            val afterMapName = projectFixture!!.findMap(CalibrationMapSlot.KFMIOP)?.first?.tableName
            assertTrue(
                afterMapName != null && afterMapName != beforeMapName && afterMapName.contains("KFMIRL", ignoreCase = true),
                "MapPickerDialog must select the filtered KFMIRL match instead of snapping back to $beforeMapName (got $afterMapName)"
            )
        }
    }

    // ── 3. Cross-car isolation invariant (ME7 <-> MED17) ────────────────

    @Test
    @RequiresPrivateTestData
    fun `switching between ME7 and MED17 cars clears LdrpidOptimizerBridge and refreshes profile-backed screens without leaks`() {
        val me7Bin = prepare551mCarFiles("mxt-inv-xcar-me7")
        val med17Bin = prepare404eCarFiles("mxt-inv-xcar-med17")
        val storeRoot = tempDir("mxt-inv-xcar-store")
        val createdWorkspaces = mutableListOf<Pair<EcuPlatform, CarSharedAxisWorkspace>>()
        val observerModule = module {
            scope<CarScopeOwner> {
                scoped<SharedAxisWorkspace> { (carContext: CarContext) ->
                    CarSharedAxisWorkspace(
                        calibration = get(),
                        binWriteGateway = get(),
                        platform = carContext.family,
                    ).also { createdWorkspaces += carContext.family to it }
                }
            }
        }
        val chooser = FakeFileChooser()

        TestCarFixture(
            root = storeRoot,
            extraModules = listOf(observerModule),
            deleteRootOnClose = false,
        ).use { active ->
            ReplayHarness.setActiveFixture(active)
            active.controller.startup(legacyPrefsRoot = isolatedPrefsRoot("empty"))

            app(chooser, window = WINDOW) {
                addCustomer("Two Car Shop")
                val me7Car = createCar(chooser, me7Bin, "Shop S4 ME7")
                openStep(CalibrationStepId.INJECTORS)
                awaitMapParsed { active.findMap(CalibrationMapSlot.KRKTE) != null }
                openStep(CalibrationStepId.INJECTORS)
                waitUntil(timeoutMillis = WAIT_MS) { exists("krkte-cylinder-displacement") }
                assertEquals("0.45", text("krkte-cylinder-displacement"), "ME7 2.7T per-cylinder displacement")

                // Simulate exporting KFLDRL from LDRPID on the ME7 car's CarScope workspace
                val me7Workspace = createdWorkspaces.last { it.first == EcuPlatform.ME7 }.second
                me7Workspace.exportLdrpidKfldrl(Map3d(arrayOf(10.0), arrayOf(2000.0), arrayOf(arrayOf(15.0))))
                assertTrue(me7Workspace.peekLdrpidKfldrl() != null, "Bridge populated on ME7")

                // Navigate back to Customer Home and create a MED17 car
                click("rail-all-cars")
                waitForTag("customer-home-new-car")
                val med17Car = createCar(chooser, med17Bin, "Shop RS3 MED17", chooseProfileOption = 0)
                openStep(CalibrationStepId.INJECTORS)
                awaitMapParsed { active.findMap(CalibrationMapSlot.KRKTE_PFI) != null }
                // Switching cars opens a fresh CarScope workspace with no leaked KFLDRL export
                val med17Workspace = createdWorkspaces.last { it.first == EcuPlatform.MED17 }.second
                assertTrue(med17Workspace !== me7Workspace, "MED17 must have its own CarScope workspace")
                assertTrue(med17Workspace.importLdrpidKfldrl() == null, "Bridge must clear on car switch")

                openStep(CalibrationStepId.INJECTORS)
                waitUntil(timeoutMillis = WAIT_MS) { exists("krkte-cylinder-displacement") }
                assertEquals("0.496", text("krkte-cylinder-displacement"), "MED17 2.5T per-cylinder displacement (no ME7 leak)")

                // Switch directly back to the ME7 car from the rail and verify Fueling immediately reflects ME7 again
                click("rail-car-${me7Car.id}")
                waitForTag("revisions-title")
                openStep(CalibrationStepId.INJECTORS)
                awaitMapParsed { active.findMap(CalibrationMapSlot.KRKTE) != null }
                val returnedMe7Workspace = createdWorkspaces.last { it.first == EcuPlatform.ME7 }.second
                assertTrue(returnedMe7Workspace !== me7Workspace, "Returning to ME7 must open a fresh CarScope")
                assertTrue(returnedMe7Workspace.importLdrpidKfldrl() == null, "Previous ME7 bridge must not leak across car switch")

                openStep(CalibrationStepId.INJECTORS)
                waitUntil(timeoutMillis = WAIT_MS) { exists("krkte-cylinder-displacement") }
                assertEquals("0.45", text("krkte-cylinder-displacement"), "Returning to ME7 car restores ME7 displacement")

                // Touch med17Car reference to verify both exist cleanly
                assertTrue(med17Car.id != me7Car.id)
            }
        }
    }

    // ── 4. Post-write idempotency & zero-drift invariant ────────────────

    @Test
    fun `writing KRKTE and KFMIOP+KFMIRL twice in a row is idempotent on disk with zero byte drift`() {
        val stockBin = prepare551mCarFiles("mxt-inv-idemp")
        val storeRoot = tempDir("mxt-inv-idemp-store")
        val store = firstStart(storeRoot)
        val chooser = FakeFileChooser()

        app(chooser, window = WINDOW) {
            addCustomer("Invariant Idempotency")
            val car = createCar(chooser, stockBin, "S4 Idempotent")
            openStep(CalibrationStepId.INJECTORS)
            awaitMapParsed {
                projectFixture!!.findMap(CalibrationMapSlot.KRKTE) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null &&
                    projectFixture!!.findMap(CalibrationMapSlot.KFMIRL) != null
            }

            click("draft-create")
            waitForTag("draft-banner")
            val r1 = draftBin(store, car.id, 1)

            // KRKTE write twice -> identical bytes
            openStep(CalibrationStepId.INJECTORS)
            waitUntil(timeoutMillis = WAIT_MS) { bandBefore("krkte-write-band") != null }
            InjectionW7.run { fieldHolding("349.0") }.performScrollTo().performTextReplacement("550")
            waitForIdle()
            onNodeWithText("Write KRKTE to Rev. 1").performClick() // pinned band, nothing to scroll
            waitForIdle()
            onNodeWithText("Yes").performClick()
            waitForIdle()
            val afterKrkte1 = r1.readBytes()
            onNodeWithText("Write KRKTE to Rev. 1").performClick() // pinned band, nothing to scroll
            waitForIdle()
            onNodeWithText("Yes").performClick()
            waitForIdle()
            assertContentEquals(afterKrkte1, r1.readBytes(), "Second identical KRKTE write must produce identical BIN bytes")

            // KFMIOP + KFMIRL write -> wait for re-parse -> the same write again, and KFMIRL alone -> identical bytes
            openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
            onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("3000")
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("2500")
            waitForIdle()
            clickPageWrite()
            confirm("Write anyway")
            assertTrue(pageStatus().contains("Written successfully"))
            awaitMapParsed {
                val iop = projectFixture!!.findMap(CalibrationMapSlot.KFMIOP)?.second
                iop != null && kotlin.math.abs(iop.xAxis.last() - 239.279) < 0.1 // rl(2500 mbar) as the file holds it: 10209 x 0.023438
            }

            assertKfmirlFollows()
            val afterIrl1 = r1.readBytes()

            // Read back, neither KFMIOP with KFMIRL nor KFMIRL alone holds anything to write: the file stays as it is.
            waitForIdle()
            pageWriteButton().assertIsNotEnabled()
            click("kfmiop-keep")
            pageWriteButton().assertIsNotEnabled()
            assertContentEquals(afterIrl1, r1.readBytes(), "nothing to write after the re-read")

            // The same target entered again asks for what the file already holds.
            click("kfmiop-keep")
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("")
            waitForIdle()
            onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("2500")
            waitForIdle()
            pageWriteButton().assertIsNotEnabled()
            assertContentEquals(afterIrl1, r1.readBytes(), "the same target again leaves the file as it is")
        }
    }

    // ── 5. Swedish European Locale (sv_SE) Live UI Invariant ────────────

    @Test
    fun `ME7 Fueling, PLSOL, and KFMIOP format dot-decimals and write cleanly under Swedish locale (sv_SE)`() {
        val prevLocale = Locale.getDefault()
        Locale.setDefault(Locale("sv", "SE"))
        try {
            val stockBin = prepare551mCarFiles("mxt-inv-svse")
            val storeRoot = tempDir("mxt-inv-svse-store")
            val store = firstStart(storeRoot)
            val chooser = FakeFileChooser()

            app(chooser, window = WINDOW) {
                addCustomer("Apollo Sweden")
                val car = createCar(chooser, stockBin, "S4 Sweden")
                openStep(CalibrationStepId.INJECTORS)
                awaitMapParsed {
                    projectFixture!!.findMap(CalibrationMapSlot.KRKTE) != null &&
                        projectFixture!!.findMap(CalibrationMapSlot.KFMIOP) != null
                }

                click("draft-create")
                waitForTag("draft-banner")
                val r1 = draftBin(store, car.id, 1)

                openStep(CalibrationStepId.INJECTORS)
                waitUntil(timeoutMillis = WAIT_MS) { bandBefore("krkte-write-band") != null }
                val binText = bandBefore("krkte-write-band")!!
                assertTrue("." in binText && "," !in binText, "krkte before value must use dot decimal in sv_SE: '$binText'")
                val resultText = krkteResultString()
                assertTrue(resultText.toDoubleOrNull() != null && "," !in resultText, "krkte result must parse as dot-decimal in sv_SE: '$resultText'")

                openStep(CalibrationStepId.TORQUE_TIMING, "KFMIOP")
                onNodeWithTag("kfmiop-target-map-pressure").performTextReplacement("3000")
                onNodeWithTag("kfmiop-target-boost-pressure").performTextReplacement("2500")
                waitForIdle()
                val shownX = axisTexts("kfmiop-shared-x", 11)
                assertTrue(shownX.all { "," !in it && it.toDoubleOrNull() != null }, "KFMIOP axis cells must use dot decimals in sv_SE: $shownX")

                clickPageWrite()
                confirm("Write anyway")
                assertTrue(pageStatus().contains("Written successfully"), "KFMIOP write must succeed in sv_SE")
                assertFalse(r1.readBytes().contentEquals(stockBin.readBytes()), "KFMIOP write in sv_SE must modify BIN")
            }
        } finally {
            Locale.setDefault(prevLocale)
        }
    }
}

package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * End-to-end replay for the per-car definition library, per-revision definition picker,
 * active revision vs. "On the car" switching, and binary + definition visibility in Calibration.
 */
@OptIn(ExperimentalTestApi::class)
class DefinitionLibraryAndRevisionSwitchReplayTest : ProjectReplayTest() {

    private val me7Bin get() = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin")
    private val xdfFirst get() = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")
    private val xdfSecond get() = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")

    @Test
    fun `car holds shared definition set, revisions pick from it, and Calibration shows active binary and definition`() {
        val dir = tempDir("mxt-user")
        val stock = me7Bin.copyTo(File(dir, me7Bin.name))
        val firstXdf = xdfFirst.copyTo(File(dir, xdfFirst.name))
        val secondXdf = xdfSecond.copyTo(File(tempDir("mxt-xdf2"), xdfSecond.name))
        val tuned = me7Bin.copyTo(File(tempDir("mxt-tuned"), "v196_16bit.bin"))

        val root = tempDir("mxt-store")
        val store = firstStart(root)
        val chooser = FakeFileChooser()

        app(chooser) {
            addCustomer("Kaleb")
            val car = createCar(chooser, stock, "2000 Audi S4")
            waitForTag("revisions-definitions")
            assertEquals(1, store.cars.value.single().definitionLibrary.size)
            assertTrue(text("revision-def-0").contains(firstXdf.name))

            // Add a second XDF to the car's shared definition set
            chooser.queueOpen(secondXdf)
            click("revisions-add-definition")
            waitUntil(timeoutMillis = WAIT_MS) { store.cars.value.single().definitionLibrary.size == 2 }
            assertTrue(exists("definition-entry-0"))
            assertTrue(exists("definition-entry-1"))

            // Import R1 and pick the second XDF from the car's set
            chooser.queueOpen(tuned)
            click("revisions-import")
            waitForTag("import-name")
            typeInto("import-name", "v1.9.6")
            click("import-def-option-1")
            click("import-on-the-car")
            click("import-confirm")
            waitForTag("revision-row-1")

            assertTrue(text("revision-def-1").contains(secondXdf.name), "R1 uses the 2nd XDF")
            assertTrue(text("revision-def-0").contains(firstXdf.name), "R0 keeps the 1st XDF")
            assertEquals(2, store.cars.value.single().definitionLibrary.size, "No duplicate definitions")
            assertEquals(secondXdf.canonicalFile, projectFixture!!.workspace.state.value.xdfFile.canonicalFile)
            assertEquals(store.revisionBin(car.id, 1).canonicalFile, projectFixture!!.workspace.state.value.binFile.canonicalFile)

            // Column alignment: R1 (Active + On the car, no Open/Mark buttons) aligns with R0 (which has both)
            val def0Left = onNodeWithTag("revision-def-0").fetchSemanticsNode().boundsInRoot.left
            val def1Left = onNodeWithTag("revision-def-1").fetchSemanticsNode().boundsInRoot.left
            assertEquals(def0Left, def1Left, 1f, "Definition column must stay aligned across rows with/without buttons")
            val logs0Right = onNodeWithTag("revision-logs-0").fetchSemanticsNode().boundsInRoot.right
            val logs1Right = onNodeWithTag("revision-logs-1").fetchSemanticsNode().boundsInRoot.right
            assertEquals(logs0Right, logs1Right, 1f, "Logs column must stay aligned across rows with/without buttons")

            // Open Calibration: DraftBanner clearly shows both R1 · v1.9.6 and the 2nd XDF filename
            openStep(CalibrationStepId.INJECTORS)
            waitForTag("draft-bar")
            assertTrue(text("draft-context-bin").contains("Rev. 1"), "Calibration banner names active revision")
            assertTrue(text("draft-context-bin").contains("v1.9.6"), "Calibration banner names active binary name")
            assertTrue(text("draft-context-def").contains(secondXdf.name), "Calibration banner names active definition")

            // Back to Revisions -> Open R0: switches binary + definition back to R0 + 1st XDF
            openSection("Revisions")
            waitForTag("revision-open-0")
            click("revision-open-0")
            waitUntil(timeoutMillis = WAIT_MS) {
                projectFixture!!.workspace.state.value.xdfFile.canonicalFile == firstXdf.canonicalFile &&
                    projectFixture!!.workspace.state.value.binFile.canonicalFile == store.revisionBin(car.id, 0).canonicalFile
            }
            assertEquals(1, projectFixture!!.openCar?.revisions?.firstOrNull { it.onTheCar }?.number, "R1 remains On the car")

            // Back to Calibration: DraftBanner now shows R0 · Stock and the 1st XDF, and branches draft from R0
            openStep(CalibrationStepId.INJECTORS)
            waitForTag("draft-bar")
            assertTrue(text("draft-context-bin").contains("Rev. 0"))
            assertTrue(text("draft-context-def").contains(firstXdf.name))
            click("draft-create")
            waitForTag("draft-banner")
            assertTrue(text("draft-banner-summary").startsWith("Rev. 2 DRAFT · From Rev. 0"))
            assertTrue(text("draft-context-def").contains(firstXdf.name))
        }
    }
}

package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.ui.test.ExperimentalTestApi
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** The boost page follows a stock R0 and a converted R1 without writing a setting. */
@OptIn(ExperimentalTestApi::class)
class Hack5120RevisionSwitchReplayTest : ProjectReplayTest() {

    @Test
    fun `opening stock and converted revisions resolves their own scales`() {
        val dir = tempDir("mxt-user")
        val stock = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002.bin").copyTo(File(dir, "stock.bin"))
        File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(dir, "8D0907551M-20190711.xdf"))
        val converted = File(PROJECT_ROOT, "example/me7/bin/8D0907551M-0002 (stock MAP 5120).bin").copyTo(File(tempDir("mxt-tuned"), "converted.bin"))
        val store = firstStart(tempDir("mxt-store"))
        val chooser = FakeFileChooser()

        app(chooser) {
            addCustomer("Shop")
            val car = createCar(chooser, stock, "2000 Audi S4")
            fun modes() = store.cars.value.single().revisions.associate { it.number to it.hack5120 }
            fun openRevision(number: Int) {
                openSection("Revisions")
                waitForTag("revision-open-$number")
                click("revision-open-$number")
                waitUntil(timeoutMillis = WAIT_MS) {
                    projectFixture!!.workspace.state.value.binFile.canonicalFile == store.revisionBin(car.id, number).canonicalFile
                }
            }
            fun assertShown(badge: Boolean) {
                openStep(CalibrationStepId.BOOST_REQUEST)
                waitUntil(timeoutMillis = WAIT_MS) {
                    exists("plsol-5120-badge") == badge && projectFixture!!.settings.hack5120.value == badge
                }
            }

            assertShown(badge = false)

            openSection("Revisions")
            chooser.queueOpen(converted)
            click("revisions-import")
            waitForTag("import-name")
            typeInto("import-name", "Converted")
            click("import-confirm")
            waitForTag("revision-row-1")
            if (exists("revision-open-1")) openRevision(1)

            assertShown(badge = true)
            assertEquals(mapOf<Int, Boolean?>(0 to false, 1 to false), modes())

            openRevision(0)
            assertShown(badge = false)
            openRevision(1)
            assertShown(badge = true)
            assertFalse(store.cars.value.single().hack5120, "Detection does not rewrite the legacy setting")
        }
    }
}

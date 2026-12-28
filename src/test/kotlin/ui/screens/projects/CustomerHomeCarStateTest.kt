package ui.screens.projects

import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.runComposeUiTest
import data.logs.CarLogListing
import data.logs.ImportResult
import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.MapAssignment
import data.project.draft.DraftCar
import domain.session.CarCardMetadata
import domain.session.CarCardState
import domain.session.CarFlow
import domain.session.CarFlowHistory
import domain.session.flowIdentity
import ecu.registry.EcuModules
import support.TestCarFixture
import ui.navigation.NavigationState
import ui.theme.MxTTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class CustomerHomeCarStateTest {
    private val family = EcuPlatform.ME7
    private val setup = CarSetup(maps = EcuModules.forPlatform(family).mapCatalog.setupSlots.associate {
        it.slot.storageKey to MapAssignment("Assigned", null, null)
    })

    @Test
    fun `closed cards read setup, ordinary draft and indexed logs without opening a calibration`() {
        TestCarFixture().use { fixture ->
            val customer = fixture.ensureCustomer()
            val missing = fixture.store.createCarWithoutBin(customer.id, "Missing stock", family, null, CarDefinitions(), null, null)
            val draft = createCar(fixture, "Ordinary draft")
            val logless = createCar(fixture, "Logless")
            val logged = createCar(fixture, "Logged")
            fixture.drafts.create(DraftCar(draft.id, fixture.store.carDir(draft.id)))
            assertIs<ImportResult.Imported>(fixture.logLibrary.import(logged, 0, listOf(publicLog())).single())
            fixture.controller.openCustomer(customer.id)

            runComposeUiTest {
                setContent { fixture.ProvideKoin { MxTTheme { CustomerHomeScreen(NavigationState()) } } }
                waitUntil(timeoutMillis = 10_000) {
                    onAllNodes(hasTestTag("car-card-next-${draft.id}") and hasText("Rev. 1 to finish"), useUnmergedTree = true)
                        .fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("car-card-next-${missing.id}", useUnmergedTree = true).assertTextEquals("Pick the stock BIN")
                onNodeWithTag("car-card-next-${draft.id}", useUnmergedTree = true).assertTextEquals("Rev. 1 to finish")
                waitUntil(timeoutMillis = 10_000) {
                    onAllNodes(hasTestTag("car-card-next-${logless.id}") and hasText("Waiting for logs · Rev. 0"), useUnmergedTree = true)
                        .fetchSemanticsNodes().isNotEmpty()
                }
                onNodeWithTag("car-card-next-${logged.id}", useUnmergedTree = true).assertTextEquals("Ready to calibrate")
            }

            assertNull(fixture.openCar)
            assertTrue(fixture.calibration.state.value.tables.isEmpty())
            assertTrue(fixture.koin.get<CarFlowHistory>().scans.value.isEmpty())
        }
    }

    @Test
    fun `customer card renders each scanned state and drops a result after its closed draft changes`() {
        TestCarFixture().use { fixture ->
            val car = createCar(fixture, "Scanned")
            fixture.controller.openCustomer(car.customerId)
            val draftCar = DraftCar(car.id, fixture.store.carDir(car.id))
            val metadata = CarCardMetadata.read(car, fixture.drafts.stateOf(draftCar), fixture.logLibrary.listCarCached(car))
            val scans = mutableStateOf(emptyMap<String, CarFlow>())
            val expected = listOf(
                CarCardState.WaitingForLogs(6) to "Waiting for logs · Rev. 6",
                CarCardState.FixedDutyRun(6, 30) to "Rev. 6 · 30 % run to finish",
                CarCardState.OscillationRun(6) to "Rev. 6 · oscillation run to finish",
                CarCardState.ToWrite(3) to "3 to write",
                CarCardState.ChangesToFinish(6, 1) to "Rev. 6 · 1 change to finish",
                CarCardState.ChangesToFinish(6, 2) to "Rev. 6 · 2 changes to finish",
                CarCardState.UpToDate to "Up to date",
            )
            val tag = "car-card-next-${car.id}"
            runComposeUiTest {
                setContent { fixture.ProvideKoin { MxTTheme { CustomerHomeScreen(NavigationState(), scans.value) } } }
                for ((state, label) in expected) {
                    runOnIdle {
                        scans.value = mapOf(car.id to CarFlow(settled = true, source = car.flowIdentity(), card = state, cardMetadata = metadata))
                    }
                    waitUntil(timeoutMillis = 10_000) {
                        onAllNodes(hasTestTag(tag) and hasText(label), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                    }
                    onNodeWithTag(tag, useUnmergedTree = true).assertTextEquals(label)
                }

                fixture.drafts.create(draftCar)
                waitUntil(timeoutMillis = 10_000) {
                    onAllNodes(hasTestTag(tag) and hasText("Rev. 1 to finish"), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
                }
            }
            assertNull(fixture.openCar)
        }
    }

    @Test
    fun `an unread latest revision log cannot produce a waiting label`() {
        TestCarFixture().use { fixture ->
            val car = createCar(fixture, "Unindexed")
            val state = fixture.drafts.stateOf(DraftCar(car.id, fixture.store.carDir(car.id)))
            val unread = File(fixture.store.revisionLogDir(car.id, 0), "unread.csv")
            val metadata = CarCardMetadata.read(car, state, CarLogListing(emptyMap(), listOf(unread)))
            assertNull(metadata.waitingRevision)
        }
    }

    private fun createCar(fixture: TestCarFixture, name: String): Car {
        val stock = File(fixture.root, "source.bin").apply { writeBytes(ByteArray(16)) }
        val definition = File(fixture.root, "source.xdf").apply { writeText("Unopened") }
        return fixture.store.createCar(
            fixture.ensureCustomer().id, name, family, stock,
            CarDefinitions(xdf = definition.absolutePath), profileName = null, partNumber = null,
            setup = setup, workingBinIsR0 = true,
        )
    }

    private fun publicLog(): File = File("example/me7/logs/me7/me7logger.csv")
}

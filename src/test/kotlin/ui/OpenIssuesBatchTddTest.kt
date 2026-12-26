package ui

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runComposeUiTest
import data.adapter.ParserLogSessionRepository
import data.model.EcuPlatform
import data.preferences.InMemoryUiPreferencesStore
import data.project.CarContext
import data.project.CarDefinitions
import data.project.ProjectStore
import data.repository.AppProjectController
import data.repository.StoreCalibrationRepository
import data.repository.createStoreBinWriteGateway
import di.LocalCarScope
import di.LocalCarSession
import di.LocalMxTKoin
import di.MxTKoin
import di.ProvideCarScope
import di.mxTStoreAppModule
import domain.port.ClosedLoopLogOutcome
import domain.port.DispatcherProvider
import domain.session.CarSession
import ecu.api.EcuWorkflowDescriptor.CalibrationGroupId
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Runnable
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.scope.Scope
import support.TestCarFixture
import ui.navigation.CarSection
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.screens.a2ltoxdf.A2lToXdfScreen
import ui.screens.closedloop.ClosedLoopScreen
import ui.screens.openloop.OpenLoopScreen
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.CoroutineContext
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertTrue

/**
 * Red-before-green TDD coverage for:
 * - #381: [ProvideCarScope] opens the car's Koin scope outside composition rather than inside `remember`.
 * - #379: Motronic hides unsupported Optimizer and Simulate rail entries and Setup optimizer guidance,
 *   and switching from an Optimizer/Simulate view on ME7 to Motronic leaves the unsupported section.
 * - #378: MLHFM, A2L, and log-header prompts reference "Setup" instead of retired "Configuration".
 * - #339: Definition switching A -> B -> A without BIN reload restores A's map list and deduplicates
 *   duplicate synchronous `combine` emissions for an already in-flight `(carId, defKey, binKey)`.
 */
@OptIn(ExperimentalTestApi::class)
class OpenIssuesBatchTddTest {

    private fun writeSimpleXdf(file: File, mapName: String, addressHex: String): File = file.apply {
        writeText(
            """
            <XDFFORMAT version="1.60">
              <XDFTABLE uniqueid="0x1">
                <title>$mapName</title>
                <description>Test table $mapName</description>
                <XDFAXIS id="x" uniqueid="0x0">
                  <indexcount>2</indexcount>
                  <LABEL index="0" value="0.0"/>
                  <LABEL index="1" value="1.0"/>
                </XDFAXIS>
                <XDFAXIS id="y" uniqueid="0x0">
                  <indexcount>2</indexcount>
                  <LABEL index="0" value="1000.0"/>
                  <LABEL index="1" value="2000.0"/>
                </XDFAXIS>
                <XDFAXIS id="z" uniqueid="0x0">
                  <EMBEDDEDDATA mmedaddress="$addressHex" mmedelementsizebits="8" mmedrowcount="2" mmedcolcount="2"/>
                  <units>%</units>
                  <MATH equation="X"><VAR id="X"/></MATH>
                </XDFAXIS>
              </XDFTABLE>
            </XDFFORMAT>
            """.trimIndent()
        )
    }

    @Test
    fun `issue 381 - ProvideCarScope opens and swaps CarScope outside composition`(@TempDir dir: File) = runComposeUiTest {
        val inComposition = AtomicBoolean(false)
        val trackingArmed = AtomicBoolean(false)
        val openedDuringComposition = AtomicBoolean(false)
        val openCalls = AtomicInteger(0)

        val trackingDispatchers = object : DispatcherProvider {
            override val main: CoroutineDispatcher = Dispatchers.Unconfined
            override val io: CoroutineDispatcher = Dispatchers.Unconfined
            override val default: CoroutineDispatcher
                get() {
                    if (trackingArmed.get()) {
                        openCalls.incrementAndGet()
                        if (inComposition.get()) {
                            openedDuringComposition.set(true)
                        }
                    }
                    return Dispatchers.Unconfined
                }
        }

        val store = ProjectStore(File(dir, "store"))
        val controller = AppProjectController(store, dispatchers = trackingDispatchers)
        val koinApp = MxTKoin.createApplication(
            listOf(
                mxTStoreAppModule(
                    controller = controller,
                    uiPreferences = InMemoryUiPreferencesStore(),
                    dispatchers = trackingDispatchers,
                )
            )
        )
        try {
            val cust = store.addCustomer("You")
            val binA = File(dir, "a.bin").apply { writeBytes(ByteArray(64) { 1 }) }
            val binB = File(dir, "b.bin").apply { writeBytes(ByteArray(64) { 2 }) }
            val carA = store.createCar(cust.id, "Car A", EcuPlatform.ME7, binA, CarDefinitions(), null, null)
            val carB = store.createCar(cust.id, "Car B", EcuPlatform.ME7, binB, CarDefinitions(), null, null)
            controller.openCar(carA.id)

            var activeCar by mutableStateOf(carA)
            val observedScope = AtomicReference<Scope?>()
            val observedSession = AtomicReference<CarSession?>()

            trackingArmed.set(true)
            setContent {
                androidx.compose.runtime.CompositionLocalProvider(LocalMxTKoin provides koinApp.koin) {
                    inComposition.set(true)
                    val ctx = CarContext.forCar(activeCar)
                    ProvideCarScope(carContext = ctx, scopeKey = "car-${activeCar.id}") {
                        observedScope.set(LocalCarScope.current)
                        observedSession.set(LocalCarSession.current)
                    }
                    inComposition.set(false)
                }
            }
            waitForIdle()

            assertTrue(openCalls.get() >= 1, "Expected CarScope / CarSession initialization to run")
            assertFalse(
                openedDuringComposition.get(),
                "ProvideCarScope must open CarScope outside composition (e.g. in an effect), never inside composition"
            )
            val scopeA = assertNotNull(observedScope.get(), "Child content must receive opened LocalCarScope")
            val sessionA = assertNotNull(observedSession.get(), "Child content must receive opened LocalCarSession")
            assertEquals(carA.id, sessionA.context.carId)
            assertFalse(scopeA.closed)

            // Switching scopeKey must close Car A's scope and open Car B's scope outside composition too.
            controller.openCar(carB.id)
            activeCar = carB
            waitForIdle()

            assertFalse(
                openedDuringComposition.get(),
                "Swapping CarScope to another car must also open the new scope outside composition"
            )
            val scopeB = assertNotNull(observedScope.get())
            val sessionB = assertNotNull(observedSession.get())
            assertNotSame(scopeA, scopeB)
            assertTrue(scopeA.closed, "Outgoing CarScope must be closed when scopeKey changes")
            assertFalse(scopeB.closed)
            assertEquals(carB.id, sessionB.context.carId)
        } finally {
            trackingArmed.set(false)
            koinApp.close()
            controller.close()
        }
    }

    @Test
    fun `issue 379 - Motronic hides Optimizer and Simulate rail items and leaves unsupported sections on car switch`(
        @TempDir dir: File,
    ) = runComposeUiTest {
        val motBin = File("example/motronic/06A906018CG.bin").copyTo(File(dir, "mot.bin"))
        val motXdf = File("example/motronic/06A906018CG.xdf").copyTo(File(dir, "mot.xdf"))
        val me7Bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(dir, "me7.bin"))
        val me7Xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(dir, "me7.xdf"))

        TestCarFixture.unconfined(root = File(dir, "store")).use { fixture ->
            val customer = fixture.ensureCustomer("Tuner")
            val motCar = fixture.store.createCar(
                customerId = customer.id,
                name = "AGU 1.8T",
                family = EcuPlatform.MOTRONIC,
                stockBin = motBin,
                definitions = CarDefinitions(xdf = motXdf.absolutePath),
                profileName = null,
                partNumber = null,
            )
            val me7Car = fixture.store.createCar(
                customerId = customer.id,
                name = "B5 S4",
                family = EcuPlatform.ME7,
                stockBin = me7Bin,
                definitions = CarDefinitions(xdf = me7Xdf.absolutePath),
                profileName = null,
                partNumber = null,
            )
            fixture.controller.openCar(motCar.id)
            val navState = NavigationState()

            setContent {
                fixture.ProvideKoin {
                    ui.theme.MxTTheme(darkTheme = true) {
                        MxTApp(navState = navState)
                    }
                }
            }
            waitForIdle()

            // Motronic: calibration groups are enabled, Simulate and retired Calibration/Optimizer items are absent.
            onNodeWithTag("rail-sub-Fueling").assertExists().assertIsEnabled()
            onNodeWithTag("rail-sub-Boost").assertExists().assertIsEnabled()
            onNodeWithTag("rail-sub-Calibration").assertDoesNotExist()
            onNodeWithTag("rail-sub-Optimizer").assertDoesNotExist()
            onNodeWithTag("rail-sub-Simulate").assertDoesNotExist()

            // Motronic Boost group shows Boost Control without Signal Chain.
            onNodeWithTag("rail-sub-Boost").performClick()
            waitForIdle()
            onNodeWithTag("step-BOOST_CONTROL").assertExists()
            onNodeWithTag("step-SIGNAL_CHAIN").assertDoesNotExist()

            // Setup screen on Motronic must not offer "Start Optimizing".
            onNodeWithTag("rail-sub-Setup").performClick()
            waitForIdle()
            onNodeWithText("Map Definitions", substring = true).assertExists()
            onNodeWithText("Start Optimizing").assertDoesNotExist()

            // Switch to ME7: Signal Chain and Simulate appear and are enabled.
            fixture.controller.openCar(me7Car.id)
            waitForIdle()
            assertTrue(navState.openStep(CalibrationStepId.SIGNAL_CHAIN))
            waitForIdle()
            onNodeWithTag("step-SIGNAL_CHAIN").assertExists()
            onNodeWithTag("rail-sub-Simulate").assertExists().assertIsEnabled()
            navState.navigateToSimulate()
            waitForIdle()
            assertEquals(CarSection.Simulate, navState.carSection)

            // Programmatically switching back to Motronic while on Simulate must fall back off Simulate.
            fixture.controller.openCar(motCar.id)
            waitForIdle()
            assertNotEquals(CarSection.Simulate, navState.carSection)
            assertFalse(navState.openStep(CalibrationStepId.SIGNAL_CHAIN))
            onNodeWithTag("rail-sub-Simulate").assertDoesNotExist()
        }
    }

    @Test
    fun `issue 378 - MLHFM, A2L, and log refusal prompts use Setup instead of retired Configuration`(@TempDir dir: File) {
        val badCsv = File(dir, "missing_cols.csv").apply {
            writeText("TimeStamp,nmot_w\n0.0,1500.0\n0.1,1600.0\n")
        }
        val logRepo = ParserLogSessionRepository(
            dispatchers = object : DispatcherProvider {
                override val main: CoroutineDispatcher = Dispatchers.Unconfined
                override val io: CoroutineDispatcher = Dispatchers.Unconfined
                override val default: CoroutineDispatcher = Dispatchers.Unconfined
            }
        )
        try {
            val clOutcome = runBlocking { logRepo.loadClosedLoopFiles(listOf(badCsv), label = badCsv.name) }
            val clReason = (clOutcome as ClosedLoopLogOutcome.Empty).reason
            assertTrue("Setup → Log Headers" in clReason, "Closed-loop missing column reason must name Setup: $clReason")
            assertFalse("Configuration" in clReason, "Retired Configuration name in closed-loop reason: $clReason")

            val olOutcome = runBlocking { logRepo.loadOpenLoopFiles(listOf(badCsv)) }
            assertTrue(olOutcome.logs.isEmpty(), "a log without the columns must not be read")
            val olReason = olOutcome.problems.single()
            assertTrue("Setup → Log Headers" in olReason, "Open-loop missing column reason must name Setup: $olReason")
            assertFalse("Configuration" in olReason, "Retired Configuration name in open-loop reason: $olReason")
        } finally {
            logRepo.close()
        }

        runComposeUiTest {
            TestCarFixture.unconfined(root = File(dir, "store")).use { fixture ->
                val customer = fixture.ensureCustomer("You")
                val car = fixture.store.createCarWithoutBin(
                    customerId = customer.id,
                    name = "Unconfigured ME7",
                    family = EcuPlatform.ME7,
                    workingBin = null,
                    definitions = CarDefinitions(),
                    profileName = null,
                    partNumber = null,
                )
                fixture.controller.openCar(car.id)

                var screenIndex by mutableStateOf(0)
                setContent {
                    fixture.ProvideKoin {
                        ui.theme.MxTTheme(darkTheme = true) {
                            when (screenIndex) {
                                0 -> ClosedLoopScreen()
                                1 -> OpenLoopScreen()
                                else -> A2lToXdfScreen()
                            }
                        }
                    }
                }
                waitForIdle()

                onNodeWithText("MLHFM is not in this definition").assertExists()
                onNodeWithText("Open Setup").assertExists()
                onNodeWithText("Configuration", substring = true).assertDoesNotExist()

                screenIndex = 1
                waitForIdle()
                onNodeWithText("MLHFM is not in this definition").assertExists()
                onNodeWithText("Open Setup").assertExists()
                onNodeWithText("Configuration", substring = true).assertDoesNotExist()

                screenIndex = 2
                waitForIdle()
                onNodeWithText("No A2L file loaded. Load one in Setup → A2L Calibration File.").assertExists()
            }
        }
    }

    @Test
    fun `issue 339 - StoreCalibrationRepository deduplicates in-flight combine emissions and restores map list on A to B to A without BIN reload`(
        @TempDir dir: File,
    ) {
        val xdfA = writeSimpleXdf(File(dir, "A.xdf"), "MAP_A", "0x10")
        val xdfB = writeSimpleXdf(File(dir, "B.xdf"), "MAP_B", "0x20")
        val bin = File(dir, "stock.bin").apply { writeBytes(ByteArray(64) { 42 }) }

        val ioDispatchCount = AtomicInteger(0)
        val countingIo = object : CoroutineDispatcher() {
            override fun dispatch(context: CoroutineContext, block: Runnable) {
                ioDispatchCount.incrementAndGet()
                Dispatchers.IO.dispatch(context, block)
            }
        }
        val dispatchers = object : DispatcherProvider {
            override val main: CoroutineDispatcher = Dispatchers.Unconfined
            override val io: CoroutineDispatcher = countingIo
            override val default: CoroutineDispatcher = Dispatchers.Default
        }

        val store = ProjectStore(File(dir, "store"))
        val controller = AppProjectController(store, dispatchers = dispatchers)
        val gw = createStoreBinWriteGateway(controller.draftService)
        val cal = StoreCalibrationRepository(controller, gw, dispatchers)
        try {
            val cust = store.addCustomer("You")
            val car = store.createCar(cust.id, "ME7", EcuPlatform.ME7, bin, CarDefinitions(xdf = xdfA.absolutePath), null, null)
            controller.openCar(car.id)

            val deadlineInit = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadlineInit && cal.state.value.tables.map { it.first.tableName } != listOf("MAP_A")) {
                Thread.sleep(10)
            }
            assertEquals(listOf("MAP_A"), cal.state.value.tables.map { it.first.tableName })

            // Single switch to B: synchronous duplicate combine(openCar, cars) emissions must NOT cancel and re-launch B twice.
            ioDispatchCount.set(0)
            controller.switchDefinitionFile(xdf = xdfB)
            val deadlineB = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadlineB && cal.state.value.tables.map { it.first.tableName } != listOf("MAP_B")) {
                Thread.sleep(10)
            }
            assertEquals(listOf("MAP_B"), cal.state.value.tables.map { it.first.tableName })
            assertEquals(
                1,
                ioDispatchCount.get(),
                "Switching to XDF B once must dispatch exactly 1 background parse job instead of cancelling/re-launching on duplicate combine emission"
            )

            // Switch back to A and let it settle before testing A -> B -> A without BIN reload.
            controller.switchDefinitionFile(xdf = xdfA)
            val deadlineA0 = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadlineA0 && cal.state.value.tables.map { it.first.tableName } != listOf("MAP_A")) {
                Thread.sleep(10)
            }
            assertEquals(listOf("MAP_A"), cal.state.value.tables.map { it.first.tableName })

            // 1) Deterministic A -> B -> A while parseMutex is held (B is never picked up) WITHOUT reloading BIN.
            runBlocking { cal.parseMutex.lock() }
            try {
                controller.switchDefinitionFile(xdf = xdfB)
                assertTrue(cal.state.value.tables.isEmpty(), "Switching away from A must immediately drop shown maps (#200)")
                controller.switchDefinitionFile(xdf = xdfA)
            } finally {
                cal.parseMutex.unlock()
            }

            val deadlineHeld = System.currentTimeMillis() + 5_000L
            while (System.currentTimeMillis() < deadlineHeld && cal.state.value.tables.map { it.first.tableName } != listOf("MAP_A")) {
                Thread.sleep(10)
            }
            assertEquals(listOf("MAP_A"), cal.state.value.tables.map { it.first.tableName })
            assertEquals(42.0, cal.state.value.tables.single().second.zAxis[0][0], 1e-6)

            // 2) 15 rounds of back-to-back unthrottled A -> B -> A on real Dispatchers.IO without BIN reload (#339 reproducer).
            repeat(15) { round ->
                controller.switchDefinitionFile(xdf = xdfB)
                controller.switchDefinitionFile(xdf = xdfA)
                val deadline = System.currentTimeMillis() + 5_000L
                while (System.currentTimeMillis() < deadline && cal.state.value.tables.map { it.first.tableName } != listOf("MAP_A")) {
                    Thread.sleep(10)
                }
                assertEquals(
                    listOf("MAP_A"),
                    cal.state.value.tables.map { it.first.tableName },
                    "Round $round: A -> B -> A left map list empty or on wrong definition"
                )
            }
        } finally {
            cal.close()
            controller.close()
        }
    }
}

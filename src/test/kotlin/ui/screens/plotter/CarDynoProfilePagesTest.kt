package ui.screens.plotter

import data.adapter.PlantSimulationGateway
import data.project.CarContext
import di.MxTKoin
import domain.model.logplotter.PlotterRun
import domain.model.logplotter.UniversalLogLoader
import domain.model.logplotter.VehicleDynoProfile
import domain.port.DispatcherProvider
import domain.port.SimulationGateway
import domain.port.SimulationLogRef
import domain.port.SimulationRunRequest
import domain.session.CarSession
import kotlinx.coroutines.Dispatchers
import org.junit.jupiter.api.io.TempDir
import org.koin.dsl.module
import support.TestCarFixture
import support.writeConstantAccelMe7Csv
import ui.screens.simulator.SimulatorToolLogsInput
import ui.screens.simulator.SimulatorViewModel
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The Plotter and Simulate use the dyno settings saved with the car. */
class CarDynoProfilePagesTest {
    @TempDir
    lateinit var dir: File

    private val requests = mutableListOf<SimulationRunRequest>()
    private val gateway = object : SimulationGateway by PlantSimulationGateway() {
        private val real = PlantSimulationGateway()
        override fun runComparison(request: SimulationRunRequest) = real.runComparison(request).also { requests += request }
    }
    private val open = mutableListOf<AutoCloseable>()

    @AfterTest
    fun close() = open.asReversed().forEach { it.close() }

    private fun app(): TestCarFixture = TestCarFixture(
        root = File(dir, "store"),
        dispatchers = object : DispatcherProvider {
            override val main = Dispatchers.Unconfined
            override val io = Dispatchers.Unconfined
            override val default = Dispatchers.Unconfined
        },
        extraModules = listOf(module { single<SimulationGateway> { gateway } }),
        deleteRootOnClose = false,
    ).also { open += it }

    private fun TestCarFixture.newCar(name: String = "Test car"): String {
        val bin = File("example/me7/bin/8D0907551M-0002.bin")
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        assertTrue(bin.isFile && xdf.isFile, "ME7 example fixtures are missing")
        return openCar(
            carName = name,
            bin = bin.copyTo(File(dir, "$name.bin")),
            xdf = xdf.copyTo(File(dir, "$name.xdf")),
        ).car.id
    }

    private fun TestCarFixture.session(carId: String): CarSession {
        val car = controller.cars.value.first { it.id == carId }
        val (scope, session) = MxTKoin.openCarScope(koin, CarContext.forCar(car))
        open += AutoCloseable { scope.close() }
        return session
    }

    private fun TestCarFixture.plotter(carId: String, session: CarSession = session(carId)): LogPlotterViewModel =
        LogPlotterViewModel(session).also { vm ->
            open += vm
            vm.bindCar(controller.cars.value.first { it.id == carId })
        }

    private fun TestCarFixture.simulate(session: CarSession): SimulatorViewModel {
        val simulate = SimulatorViewModel(session, cars = controller.cars).also { open += it }
        val log = SimulationLogRef("log", "sha", 0, writeConstantAccelMe7Csv(File(dir, "pull.csv")), hack5120 = false)
        simulate.onToolLogsChanged(
            SimulatorToolLogsInput(
                reloads = 1,
                customised = false,
                selectedLogs = listOf(log),
                sameEcuLogsByRevision = mapOf(0 to listOf(log)),
            )
        )
        return simulate
    }

    private fun TestCarFixture.carJson(carId: String): String = File(store.carDir(carId), "car.json").readText()

    private fun TestCarFixture.saved(carId: String): VehicleDynoProfile? =
        controller.cars.value.first { it.id == carId }.setup.dynoProfile

    private val LogPlotterViewModel.profile get() = uiState.value.dynoProfile

    @Test
    fun `a change is saved with the car and shown again after a restart`() {
        val first = app()
        val id = first.newCar()
        val before = first.carJson(id)
        val vm = first.plotter(id)
        assertEquals(VehicleDynoProfile.B5_S4, vm.profile)
        val csv = writeConstantAccelMe7Csv(File(dir, "run.csv"))
        val side = UniversalLogLoader.load(csv, PlotterRun.BASE_ID, "Base", hack5120 = false)
        vm.bindCar(first.openCar!!, run = PlotterRun(id, "run", side, side.copy(id = PlotterRun.CANDIDATE_ID)))
        assertEquals(before, first.carJson(id), "opening saves nothing")

        vm.updateDynoProfile(vm.profile.copy(curbWeightKg = 1900.0))
        first.close()
        open.remove(first)

        val next = app()
        next.controller.openCar(id)
        assertEquals(1900.0, next.plotter(id).profile.curbWeightKg)
    }

    @Test
    fun `a change still being typed is saved when it is finished`() {
        val app = app()
        val id = app.newCar()
        val vm = app.plotter(id)
        val before = app.carJson(id)

        vm.previewDynoProfile(vm.profile.copy(curbWeightKg = 1800.0))
        vm.previewDynoProfile(vm.profile.copy(curbWeightKg = 1900.0))
        assertEquals(1900.0, vm.profile.curbWeightKg)
        assertEquals(before, app.carJson(id))

        vm.settleDynoProfile()
        assertEquals(1900.0, app.saved(id)?.curbWeightKg)
    }

    @Test
    fun `a value no car has is refused with the reason and what was there stays`() {
        val app = app()
        val id = app.newCar()
        val vm = app.plotter(id)
        val before = app.carJson(id)

        // "1" on the way to "12" is a ratio a car has; "12" is not, so neither is kept.
        vm.previewDynoProfile(vm.profile.copy(gearRatios = vm.profile.gearRatios + (3 to 1.0)))
        vm.previewDynoProfile(vm.profile.copy(gearRatios = vm.profile.gearRatios + (3 to 12.0)))
        vm.settleDynoProfile()

        assertEquals(VehicleDynoProfile.B5_S4, vm.profile)
        assertTrue("G3 ratio" in vm.uiState.value.statusNotice.orEmpty())
        assertEquals(before, app.carJson(id))
    }

    @Test
    fun `choosing the preset the car already reads as saves it`() {
        val app = app()
        val id = app.newCar()
        val vm = app.plotter(id)

        vm.updateDynoProfile(vm.profile)

        assertEquals(VehicleDynoProfile.B5_S4, app.saved(id))
    }

    @Test
    fun `a save after another car was opened lands on the car it was made for`() {
        val app = app()
        val first = app.newCar("First")
        val vm = app.plotter(first)
        vm.previewDynoProfile(vm.profile.copy(curbWeightKg = 1900.0))

        val second = app.newCar("Second")
        val untouched = app.carJson(second)
        vm.settleDynoProfile()

        assertEquals(1900.0, app.saved(first)?.curbWeightKg)
        assertEquals(untouched, app.carJson(second))
    }

    @Test
    fun `Simulate passes the saved profile and calculates again when the Plotter changes it`() {
        val app = app()
        val id = app.newCar()
        val session = app.session(id)
        val simulate = app.simulate(session)
        fun peakHp() = assertNotNull(simulate.uiState.value.comparison).baseResult.metrics.peakPowerHp
        assertEquals(VehicleDynoProfile.B5_S4, requests.last().dynoProfile)
        val preset = peakHp()

        val vm = app.plotter(id, session)
        vm.updateDynoProfile(vm.profile.copy(curbWeightKg = 2200.0))

        assertEquals(2200.0, requests.last().dynoProfile?.curbWeightKg)
        assertTrue(peakHp() > preset * 1.1, "a heavier car needs more power for the same log: ${peakHp()} vs $preset")
    }

    @Test
    fun `Simulate runs a car with nothing saved on the Plotter's preset, and saving a display setting changes nothing`() {
        val app = app()
        val id = app.newCar("S6 test")
        val session = app.session(id)
        val simulate = app.simulate(session)
        fun peakHp() = assertNotNull(simulate.uiState.value.comparison).baseResult.metrics.peakPowerHp
        val vm = app.plotter(id, session)
        assertEquals(VehicleDynoProfile.S6_C7_5, vm.profile)
        assertEquals(vm.profile, requests.last().dynoProfile)
        val before = peakHp()

        vm.updateDynoProfile(vm.profile.copy(showCrankEstimate = true))

        assertEquals(before, peakHp(), 1e-9)
    }
}

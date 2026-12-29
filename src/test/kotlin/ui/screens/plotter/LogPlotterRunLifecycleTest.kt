package ui.screens.plotter

import data.logs.LogFacts
import data.logs.LogKind
import data.logs.LogOrigin
import data.logs.StoredLog
import data.model.EcuPlatform
import data.project.Car
import data.project.CarContext
import di.CarScopeOwner
import di.FakeLogPlotterRepository
import di.MxTKoin
import di.fakeMxTModule
import domain.model.logplotter.LogChannel
import domain.model.logplotter.LogTable
import domain.model.logplotter.PlotterRun
import domain.model.logplotter.UniversalLogLoader
import domain.model.simulator.Me7Simulator
import domain.model.simulator.PidSimulator
import domain.model.simulator.plant.KnockRiskLevel
import domain.model.simulator.plant.PullMetrics
import domain.model.simulator.plant.PullSimulationResult
import domain.model.simulator.plant.SimulatedStep
import domain.model.simulator.plant.SimulationConditions
import domain.port.DispatcherProvider
import domain.session.CarSession
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.koin.core.parameter.parametersOf
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LogPlotterRunLifecycleTest {

    private class GatedDispatchers(
        override val io: CoroutineDispatcher,
        override val default: CoroutineDispatcher = Dispatchers.Unconfined,
        override val main: CoroutineDispatcher = Dispatchers.Unconfined,
    ) : DispatcherProvider

    private fun med17Car(id: String = "car-rs3") = Car(
        id = id,
        customerId = "cust-1",
        name = "Audi RS3",
        family = EcuPlatform.MED17,
        createdAt = "2026-01-01T00:00:00Z",
    )

    private fun storedDs1Log(carId: String, file: File) = StoredLog(
        carId = carId,
        revision = 0,
        file = file,
        origin = LogOrigin.IMPORTED,
        originalName = file.name,
        addedAt = "2026-01-01T00:00:00Z",
        sha256 = "sha-0-${file.name}",
        facts = LogFacts(kind = LogKind.DS1_CSV),
    )

    private fun realDs1Table(file: File, id: String): LogTable {
        val n = 30
        val time = DoubleArray(n) { it * 0.1 }
        fun ch(name: String, unit: String, value: (Int) -> Double) =
            LogChannel(name, name, unit, values = DoubleArray(n, value))
        return UniversalLogLoader.assemble(
            id = id,
            label = "Rev. 0 · ${file.name}",
            revision = 0,
            sourceFile = file,
            kind = LogKind.DS1_CSV,
            timeSec = time,
            rawChannels = listOf(
                ch("Eng spd(nmot_w) (1/min)", "1/min") { 2500.0 + 140.0 * it },
                ch("Accelerator(wped_w) (%)", "%") { 100.0 },
                ch("Throttle(wdkba) (%)", "%") { 100.0 },
                ch("Gear(gangi) ()", "") { 3.0 },
                ch("Boost(pvdg1_w) (hPa)", "hPa") { 2100.0 },
            ),
        )
    }

    private fun simulatedPull(boostMbar: Double): PullSimulationResult {
        val steps = (0 until 30).map { i ->
            SimulatedStep(
                timeSec = i * 0.1,
                rpm = 2500.0 + 140.0 * i,
                targetLoadUncappedPct = 195.0,
                rlsolPct = 195.0,
                torqueCapped = false,
                pssolMbar = boostMbar,
                plsolMbar = boostMbar,
                pvdksMbar = boostMbar,
                relativeBoostMbar = boostMbar - 1000.0,
                ldeMbar = 0.0,
                wgdcPct = 65.0,
                lditvPct = 30.0,
                kfldimxLimitPct = 80.0,
                pidMode = PidSimulator.PidMode.QUASI_STATIONARY,
                rlTruePct = 180.0,
                rlEcuPct = 180.0,
                airflowKgH = 900.0,
                targetLambda = 0.82,
                predictedLambda = 0.82,
                predictedStftPct = 0.0,
                timingDeg = 14.0,
                timingDeltaDeg = 0.0,
                optimalTimingDeg = 18.0,
                knockRisk = KnockRiskLevel.LOW,
                torqueNm = 520.0,
                powerHp = 390.0,
                dominantError = Me7Simulator.ErrorSource.ON_TARGET,
            )
        }
        val metrics = PullMetrics(
            0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0,
            0, 0.0, 0.0, 0.0, 0.0, 0, 0, 0, Me7Simulator.ErrorSource.ON_TARGET,
        )
        return PullSimulationResult("sim", SimulationConditions(gear = 3), steps, metrics)
    }

    private fun plotterRun(carId: String, runId: String, baseBoostMbar: Double, candBoostMbar: Double) = PlotterRun(
        carId = carId,
        runId = runId,
        base = PlotterRun.table(
            PlotterRun.BASE_ID, "Rev. 0 · simulated base", 0, EcuPlatform.MED17, simulatedPull(baseBoostMbar)
        ),
        candidate = PlotterRun.table(
            PlotterRun.CANDIDATE_ID, "Rev. 0 · simulated candidate", 0, EcuPlatform.MED17, simulatedPull(candBoostMbar)
        ),
    )

    @Test
    fun `async file load preserves active run, second run replaces first, and late load after leaving run does not revive it`(
        @TempDir dir: File
    ) {
        val car = med17Car()
        val realFile = File(dir, "ds1_r0.csv").apply { writeText("stub") }
        val stored = storedDs1Log(car.id, realFile)
        val repo = FakeLogPlotterRepository().apply {
            cars += car
            carLogs[car.id] = mutableMapOf(0 to listOf(stored))
            tablesByPath[realFile.absolutePath] = realDs1Table(realFile, stored.id)
        }

        // 1 & 2: Async real-log completion keeps run1 tables + DS1 naming, and run2 replaces run1
        run {
            val io = StandardTestDispatcher()
            val koinApp = MxTKoin.createApplication(listOf(fakeMxTModule(dispatchers = GatedDispatchers(io), plotter = repo)))
            val scope = koinApp.koin.createScope<CarScopeOwner>("run-replace")
            try {
                val vm = LogPlotterViewModel(scope.get<CarSession> { parametersOf(CarContext.forCar(car)) })
                val run1 = plotterRun(car.id, "run-1", baseBoostMbar = 1950.0, candBoostMbar = 2250.0)

                vm.bindCar(car, run = run1)
                assertTrue(vm.uiState.value.isLoadingLogs)
                assertEquals(listOf(PlotterRun.BASE_ID, PlotterRun.CANDIDATE_ID), vm.uiState.value.loadedTables.map { it.id })

                io.scheduler.advanceUntilIdle()
                val loaded = vm.uiState.value
                assertFalse(loaded.isLoadingLogs)
                assertEquals(listOf(stored.id, PlotterRun.BASE_ID, PlotterRun.CANDIDATE_ID), loaded.loadedTables.map { it.id })
                assertEquals(
                    2250.0,
                    loaded.tablesById.getValue(PlotterRun.CANDIDATE_ID).channel("Boost(pvdg1_w) (hPa)")?.values?.first()
                )
                assertEquals(
                    listOf("Gear(gangi) ()"),
                    loaded.parameterCatalog.map { it.id }.filter { "gangi" in it }
                )
                assertEquals(
                    setOf("${stored.id}#P1", "${PlotterRun.BASE_ID}#P1", "${PlotterRun.CANDIDATE_ID}#P1"),
                    loaded.selectedPullIds
                )

                val run2 = plotterRun(car.id, "run-2", baseBoostMbar = 1950.0, candBoostMbar = 2420.0)
                vm.bindCar(car, run = run2)
                val replaced = vm.uiState.value
                assertEquals(
                    2420.0,
                    replaced.tablesById.getValue(PlotterRun.CANDIDATE_ID).channel("Boost(pvdg1_w) (hPa)")?.values?.first()
                )
                assertTrue("${PlotterRun.CANDIDATE_ID}#P1" in replaced.selectedPullIds)
                vm.close()
            } finally {
                scope.close()
                koinApp.close()
            }
        }

        // 3: Leaving the run before an in-flight log load finishes neither drops the real log nor revives the run
        run {
            val io = StandardTestDispatcher()
            val koinApp = MxTKoin.createApplication(listOf(fakeMxTModule(dispatchers = GatedDispatchers(io), plotter = repo)))
            val scope = koinApp.koin.createScope<CarScopeOwner>("run-leave-before-io")
            try {
                val vm = LogPlotterViewModel(scope.get<CarSession> { parametersOf(CarContext.forCar(car)) })
                vm.bindCar(car, run = plotterRun(car.id, "run-1", baseBoostMbar = 1950.0, candBoostMbar = 2250.0))
                assertTrue(vm.uiState.value.isLoadingLogs)

                // Navigate back to normal Plotter (run = null) before disk IO finishes
                vm.bindCar(car, run = null)
                assertTrue(vm.uiState.value.runTables.isEmpty())

                io.scheduler.advanceUntilIdle()
                val settled = vm.uiState.value
                assertFalse(settled.isLoadingLogs)
                assertTrue(settled.runTables.isEmpty())
                assertEquals(listOf(stored.id), settled.loadedTables.map { it.id })
                assertEquals(setOf("${stored.id}#P1"), settled.selectedPullIds)
                vm.close()
            } finally {
                scope.close()
                koinApp.close()
            }
        }
    }
}

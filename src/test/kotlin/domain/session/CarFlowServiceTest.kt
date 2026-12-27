package domain.session

import data.project.CarContext
import data.project.draft.DraftCar
import di.MxTKoin
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import domain.port.CalibrationMapSlot.KFPRG
import domain.port.CalibrationMapSlot.KFURL
import domain.port.CalibrationMapSlot.KRKTE
import domain.port.CalibrationMapSlot.WDKUGDN
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.ALPHA_N
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.INJECTORS
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import support.RealWiringTestBase.Companion.ME7_BIN
import support.RealWiringTestBase.Companion.ME7_PROFILE
import support.RealWiringTestBase.Companion.ME7_XDF
import support.TestCarFixture
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import ui.screens.wdkugdn.WdkugdnViewModel

class CarFlowServiceTest {
    @Test
    fun `scan offers KRKTE only until its stored value matches the result and never writes itself`() = withCar { fixture ->
        val car = assertNotNull(fixture.openCar)
        val (scope, session) = MxTKoin.openCarScope(fixture.koin, CarContext.forCar(car))
        try {
            val service = scope.get<CarFlowService>()
            val bin = assertNotNull(fixture.calibration.state.value.binFile)
            val original = bin.readBytes()
            val commit = session.binWriter.commitCount.value
            val axes = session.sharedAxes.kfmiopEditedXAxis.firstValue()
            val closedLoop = session.logs.closedLoopLogs.value
            val openLoop = session.logs.openLoopLogs.value
            val wideband = session.logs.widebandLogs.value
            val throttle = session.logs.kfvpdksdLogs.value

            assertFalse(service.state.value.settled)
            service.start()
            assertEquals(StepStatus.READY, service.state.firstValue { it.settled }.status(INJECTORS))
            assertContentEquals(original, bin.readBytes())
            assertEquals(commit, session.binWriter.commitCount.value)
            assertContentEquals(axes, session.sharedAxes.kfmiopEditedXAxis.firstValue())
            assertEquals(closedLoop, session.logs.closedLoopLogs.value)
            assertEquals(openLoop, session.logs.openLoopLogs.value)
            assertEquals(wideband, session.logs.widebandLogs.value)
            assertEquals(throttle, session.logs.kfvpdksdLogs.value)

            val (definition, _) = assertNotNull(session.calibration.findMap(KRKTE))
            // The default M-box settings calculate the stock injector's value at this file's resolution.
            // Use the page's displayed default proposal so this also exercises the writer's quantization.
            val vm = scope.get<ui.screens.krkte.KrkteViewModel> {
                org.koin.core.parameter.parametersOf(CarContext.forCar(car))
            }
            val pageValue = vm.uiState.value.valueToWrite
            vm.close()
            val write = session.binWriter.writeToDraft(definition, Map3d().apply { zAxis = arrayOf(arrayOf(pageValue)) })
            assertEquals(BinWriteOutcome.Success, write)
            service.state.firstValue { it.settled && it.status(INJECTORS) == StepStatus.DONE }

            val draft = assertNotNull(fixture.drafts.draftOf(DraftCar(car.id, fixture.store.carDir(car.id))))
            assertEquals(commit + 1, session.binWriter.commitCount.value)
            assertFalse(original.contentEquals(draft.binFile.readBytes()))
            assertContentEquals(original, bin.readBytes())
        } finally {
            scope.close()
        }
    }

    @Test
    fun `Alpha N is quiet until a VE write changes its result and remains so after reopening`() = withCar { fixture ->
        fun tuneAssignment(prefix: String, chooseLarge: Boolean) {
            val candidates = fixture.tables.map { it.first }.filter { it.tableName.startsWith(prefix) }
            fun factor(definition: data.parser.xdf.TableDefinition) =
                Regex("^[0-9.eE+-]+").find(definition.zAxis.equation.trim())?.value?.toDouble() ?: 0.0
            val pick = if (chooseLarge) candidates.maxByOrNull(::factor) else candidates.minByOrNull(::factor)
            fixture.selectMap(if (prefix == "KFURL") KFURL else KFPRG, assertNotNull(pick))
        }

        tuneAssignment("KFURL", chooseLarge = true)
        tuneAssignment("KFPRG", chooseLarge = false)
        val wdkugdn = assertNotNull(fixture.findMap(WDKUGDN))
        var expected = StepStatus.NONE
        fun withNewScan(action: (CarSession) -> Unit) {
            val ctx = CarContext.forCar(assertNotNull(fixture.openCar))
            val (scope, session) = MxTKoin.openCarScope(fixture.koin, ctx)
            try {
                val flow = scope.get<CarFlowService>()
                flow.start()
                assertEquals(expected, flow.state.firstValue { it.settled }.status(ALPHA_N))
                action(session)
            } finally {
                scope.close()
            }
        }

        fun writeVe(session: CarSession, factor: Double) {
            val (definition, map) = assertNotNull(session.calibration.findMap(KFURL))
            val tuned = Map3d(emptyArray(), emptyArray(), Array(map.zAxis.size) { r ->
                Array(map.zAxis[r].size) { c -> map.zAxis[r][c] * factor }
            })
            val commit = session.binWriter.commitCount.value
            assertEquals(BinWriteOutcome.Success, session.binWriter.writeToDraft(definition, tuned))
            fixture.awaitCalibrationState { it.readCommit > commit && !it.isReading && !it.isRereadPending }
        }

        withNewScan { session ->
            WdkugdnViewModel(session).use { vm ->
                assertTrue(vm.uiState.value.canWriteWdkugdn)
                assertEquals(wdkugdn.second, vm.uiState.value.wdkugdnPair?.second)
            }
            writeVe(session, 1.15)
        }
        expected = StepStatus.READY
        withNewScan { session ->
            val commit = session.binWriter.commitCount.value
            WdkugdnViewModel(session).use { vm ->
                assertTrue(vm.uiState.value.canWriteWdkugdn)
                vm.requestWdkugdnWrite()
                assertEquals(BinWriteOutcome.Success, vm.confirmWrite())
            }
            fixture.awaitCalibrationState { it.readCommit > commit && !it.isReading && !it.isRereadPending }
        }
        expected = StepStatus.DONE
        withNewScan { session -> writeVe(session, 1.17) }
        expected = StepStatus.READY
        withNewScan { }
    }

    @Test
    fun `closing a session cancels an unfinished proposal without publishing it`() = withCar { fixture ->
        val car = assertNotNull(fixture.openCar)
        val (scope, session) = MxTKoin.openCarScope(fixture.koin, CarContext.forCar(car))
        val entered = CompletableDeferred<Unit>()
        val cancelled = CompletableDeferred<Unit>()
        val probe = StepProbe(
            stop = FlowStop(INJECTORS, "KRKTE"),
            maps = { listOfNotNull(it.map(KRKTE)?.first) },
            prepare = {
                StepProposal(emptyList()) {
                    try {
                        entered.complete(Unit)
                        awaitCancellation()
                    } finally {
                        cancelled.complete(Unit)
                    }
                }
            },
        )
        val service = CarFlowService(
            session, fixture.controller, fixture.drafts, fixture.logLibrary,
            FlowLogSelection { _, _ -> FlowLogs(emptyList()) }, session.logs, listOf(probe),
        )
        try {
            runBlocking {
                withTimeout(30_000) {
                    service.start()
                    entered.await()
                    scope.close()
                    cancelled.await()
                    assertEquals(CarFlow(), service.state.value)
                }
            }
        } finally {
            if (!scope.closed) scope.close()
        }
    }

    private fun withCar(block: (TestCarFixture) -> Unit) {
        TestCarFixture().use { fixture ->
            val source = File(ME7_BIN)
            val definition = File(ME7_XDF)
            check(source.isFile && definition.isFile) { "Missing the public ME7 test fixture" }
            val bin = source.copyTo(File(fixture.root, "source.bin"))
            fixture.openCar(bin = bin, xdf = definition)
            fixture.applyBundledProfile(ME7_PROFILE)
            fixture.settings.updateHardware { it.copy(injectorCcMin = 550.0) }
            fixture.awaitCalibrationState { it.tables.isNotEmpty() && fixture.findMap(KRKTE) != null }
            block(fixture)
        }
    }

    private fun <T> kotlinx.coroutines.flow.Flow<T>.firstValue(predicate: suspend (T) -> Boolean = { true }): T =
        runBlocking { withTimeout(30_000) { first(predicate) } }
}

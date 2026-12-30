package ui.screens.kfzw

import data.project.CarContext
import domain.math.map.Map3d
import domain.model.kfzw.Me7IatKnockSplit
import domain.port.BinWriteGateway
import domain.port.BinWriteOutcome
import di.MxTKoin
import domain.session.CarFlowService
import domain.session.FlowLog
import domain.session.FlowLogSelection
import domain.session.FlowLogs
import domain.session.FlowStop
import domain.session.RememberingLogReader
import domain.session.StepStatus
import ecu.api.EcuModule
import ecu.api.EcuWorkflowDescriptor
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.TORQUE_TIMING
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Test
import org.koin.core.parameter.parametersOf
import support.RealWiringTestBase.Companion.ME7_BIN
import support.RealWiringTestBase.Companion.ME7_PROFILE
import support.RealWiringTestBase.Companion.ME7_XDF
import support.TestCarFixture
import java.io.File
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/**
 * The capability that says Intake Temp writes KFZWWLNM, on the Knock page and on the status rail's probe. The public
 * ME7 definition holds the map and its weight. ME7 sets the capability.
 */
class Me7IatKnockSplitPageAndRailTest {

    /** Ten rows of [retard] degrees at 4000 rpm and 150 % load in each of two intake temperatures. */
    private fun log(fixture: TestCarFixture, name: String, referenceRetard: Double, warmRetard: Double) =
        File(fixture.root, name).apply {
            writeText(buildString {
                appendLine("TimeStamp,nmot,nmot_w,wdkba,rl_w,rlsol_w,pssol_w,pvdks_w,pus_w,ldtvm,ti_b1,fr_w,fra_w,b_lr,lamsbg_w,tmot,dwkrz_0,zwout,tans")
                appendLine("s,rpm,rpm,%,%,%,mbar,mbar,mbar,%,ms,-,-,-,-,C,deg,deg,C")
                repeat(20) {
                    val (retard, air) = if (it < 10) referenceRetard to 25 else warmRetard to 45
                    appendLine("${it * 0.05},4000,4000,100,150,155,2100,2080,1013,65,11.5,1,1,0,0.82,92,$retard,11,$air")
                }
            })
        }

    private fun context(fixture: TestCarFixture, intakeTempWrites: Boolean): CarContext {
        val context = CarContext.forCar(assertNotNull(fixture.openCar))
        val real = context.module
        val workflow = object : EcuWorkflowDescriptor by real.workflow {
            override val capabilities = real.workflow.capabilities.copy(intakeTempWritesKfzwwlnm = intakeTempWrites)
        }
        return context.copy(module = object : EcuModule by real {
            override val workflow = workflow
        })
    }

    private fun withCar(openDraft: Boolean = false, block: (TestCarFixture) -> Unit) {
        TestCarFixture().use { fixture ->
            val bin = File(ME7_BIN).copyTo(File(fixture.root, "source.bin"))
            fixture.openCar(bin = bin, xdf = File(ME7_XDF), openDraft = openDraft)
            fixture.applyBundledProfile(ME7_PROFILE)
            fixture.awaitCalibrationState { it.tables.isNotEmpty() }
            block(fixture)
        }
    }

    /** The greatest timing the Knock page would take out of any KFZW cell. */
    private fun pageRetard(intakeTempWrites: Boolean): Double {
        var greatest = 0.0
        withCar { fixture ->
            val context = context(fixture, intakeTempWrites)
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, context, "split-page")
            try {
                val page = scope.get<KfzwViewModel> { parametersOf(context) }
                runBlocking { withTimeout(30_000) { page.uiState.first { it.kfzwPair != null } } }
                page.refreshKnockOverlay(listOf(log(fixture, "page.csv", referenceRetard = 1.5, warmRetard = 4.5)))
                runBlocking { withTimeout(30_000) { page.uiState.first { it.knockIsRead && it.knockOverlay != null } } }
                val (definition, proposed) = page.knockWriteCandidates().first()
                val file = assertNotNull(page.knockFileMap(definition))
                greatest = file.zAxis.indices.maxOf { r ->
                    file.zAxis[r].indices.maxOf { c -> abs(file.zAxis[r][c] - proposed.zAxis[r][c]) }
                }
            } finally {
                scope.close()
            }
        }
        return greatest
    }

    @Test
    fun `the Knock page takes all of the knock while Intake Temp does not write KFZWWLNM`() {
        assertEquals(4.5, pageRetard(intakeTempWrites = false), 1e-6)
    }

    @Test
    fun `the Knock page takes the level at 20 to 30 degrees once Intake Temp writes KFZWWLNM`() {
        assertEquals(1.5, pageRetard(intakeTempWrites = true), 1e-6)
    }

    /** The rail's Knock stop for a log whose knock is all in warm air. */
    private fun railStatus(intakeTempWrites: Boolean): StepStatus? {
        var status: StepStatus? = null
        withCar { fixture ->
            val (scope, session) = MxTKoin.openCarScope(fixture.koin, context(fixture, intakeTempWrites), "split-rail")
            try {
                val knock = log(fixture, "rail.csv", referenceRetard = 0.0, warmRetard = 3.0)
                val service = CarFlowService(
                    session, fixture.controller, fixture.drafts, fixture.logLibrary,
                    FlowLogSelection { _, tool -> FlowLogs(if (tool == "kfzw") listOf(FlowLog(knock.name, 0, knock)) else emptyList()) },
                    RememberingLogReader(session.logs, session.workspace),
                )
                service.start()
                val state = runBlocking { withTimeout(30_000) { service.state.first { it.settled } } }
                status = state.stops[FlowStop(TORQUE_TIMING, "Knock")]
            } finally {
                scope.close()
            }
        }
        return status
    }

    @Test
    fun `the status rail offers the warm knock to KFZW while Intake Temp does not write KFZWWLNM`() {
        assertEquals(StepStatus.READY, railStatus(intakeTempWrites = false))
    }

    @Test
    fun `the status rail offers KFZW nothing for warm knock once Intake Temp writes KFZWWLNM`() {
        assertEquals(StepStatus.NONE, railStatus(intakeTempWrites = true))
    }

    /** FZWWLRLN to zero in the draft: the warm-up offset then acts nowhere, and all knock is KFZW's. */
    private fun stopWeighting(fixture: TestCarFixture, writer: BinWriteGateway) {
        val (definition, weight) = assertNotNull(Me7IatKnockSplit.weightMap(fixture.calibration.state.value.tables))
        val zero = Map3d(weight).apply { zAxis.forEach { it.fill(0.0) } }
        assertEquals(BinWriteOutcome.Success, writer.writeBatchToDraft(listOf(definition to zero)))
        fixture.awaitCalibrationState { state ->
            Me7IatKnockSplit.weightMap(state.tables)?.second?.zAxis?.all { row -> row.all { it == 0.0 } } == true
        }
    }

    @Test
    fun `an open Knock page takes all of the knock once FZWWLRLN stops weighing the warm-up offset`() =
        withCar(openDraft = true) { fixture ->
            val context = context(fixture, intakeTempWrites = true)
            val (scope, session) = MxTKoin.openCarScope(fixture.koin, context, "split-reweigh")
            try {
                val page = scope.get<KfzwViewModel> { parametersOf(context) }
                runBlocking { withTimeout(30_000) { page.uiState.first { it.kfzwPair != null } } }
                page.refreshKnockOverlay(listOf(log(fixture, "page.csv", referenceRetard = 1.5, warmRetard = 4.5)))
                runBlocking { withTimeout(30_000) { page.uiState.first { it.knockIsRead && it.knockOverlay != null } } }
                fun mostPulled() = page.knockWriteCandidates().firstOrNull()?.let { (definition, proposed) ->
                    val file = assertNotNull(page.knockFileMap(definition))
                    file.zAxis.indices.maxOf { r ->
                        file.zAxis[r].indices.maxOf { c -> abs(file.zAxis[r][c] - proposed.zAxis[r][c]) }
                    }
                }
                assertEquals(1.5, assertNotNull(mostPulled()), 1e-6)

                stopWeighting(fixture, session.binWriter)
                runBlocking { withTimeoutOrNull(10_000) { while (mostPulled() != 4.5) delay(50) } }

                assertEquals(4.5, assertNotNull(mostPulled()), 1e-6)
            } finally {
                scope.close()
            }
        }

    @Test
    fun `the status rail offers KFZW the warm knock once FZWWLRLN stops weighing the warm-up offset`() =
        withCar(openDraft = true) { fixture ->
            val (scope, session) = MxTKoin.openCarScope(fixture.koin, context(fixture, true), "split-rail-reweigh")
            try {
                val knock = log(fixture, "rail.csv", referenceRetard = 0.0, warmRetard = 3.0)
                val service = CarFlowService(
                    session, fixture.controller, fixture.drafts, fixture.logLibrary,
                    FlowLogSelection { _, tool ->
                        FlowLogs(if (tool == "kfzw") listOf(FlowLog(knock.name, 0, knock)) else emptyList())
                    },
                    RememberingLogReader(session.logs, session.workspace),
                )
                service.start()
                val stop = FlowStop(TORQUE_TIMING, "Knock")
                val before = runBlocking { withTimeout(30_000) { service.state.first { it.settled } } }
                assertEquals(StepStatus.NONE, before.stops[stop])

                stopWeighting(fixture, session.binWriter)
                runBlocking {
                    withTimeoutOrNull(10_000) { service.state.first { it.settled && it.stops[stop] == StepStatus.READY } }
                }

                assertEquals(StepStatus.READY, service.state.value.stops[stop])
            } finally {
                scope.close()
            }
        }
}

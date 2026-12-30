package domain.session

import data.model.EcuPlatform
import data.project.CarContext
import di.MxTKoin
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.INTAKE_TEMP
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.jupiter.api.Test
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import kotlin.test.assertEquals
import kotlin.test.assertNotNull

/** The rail's Intake Temp stop on a MED17 draft, whose Intake Temp page writes the load limit as well. */
class Med17IntakeTempStopTest {

    @Test
    @RequiresPrivateTestData
    fun `a draft where Intake Temp wrote only the load limit has its Intake Temp stop done`() {
        val xdf = PrivateTestData.file("example/med17/404E/404E_normal.xdf")
        val stock = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        TestCarFixture().use { fixture ->
            fixture.openCar(family = EcuPlatform.MED17, bin = stock, xdf = xdf, openDraft = true)
            val (scope, session) = MxTKoin.openCarScope(
                fixture.koin, CarContext.forCar(assertNotNull(fixture.openCar)), "med17-iat-stop"
            )
            try {
                val service = CarFlowService(
                    session, fixture.controller, fixture.drafts, fixture.logLibrary,
                    FlowLogSelection { _, _ -> FlowLogs(emptyList()) }, session.logs,
                )
                service.start()
                val stop = FlowStop(INTAKE_TEMP)
                fun settled(predicate: (CarFlow) -> Boolean = { true }) =
                    runBlocking { withTimeout(60_000) { service.state.first { it.settled && predicate(it) } } }
                assertEquals(StepStatus.NONE, settled().stops[stop])

                // One load cell of the map switch a tuner typed into, a percent lower.
                val (definition, file) = session.calibration.state.value.tables.first {
                    it.first.tableDescription.startsWith("KFRLXTSRN Gasoline 3 ")
                }
                val lowered = Map3d(file).apply { zAxis[1][2] = zAxis[1][2] - 1.0 }
                assertEquals(BinWriteOutcome.Success, session.binWriter.writeBatchToDraft(listOf(definition to lowered)))

                runBlocking {
                    withTimeoutOrNull(60_000) { service.state.first { it.settled && it.stops[stop] == StepStatus.DONE } }
                }
                assertEquals(StepStatus.DONE, service.state.value.stops[stop])
            } finally {
                scope.close()
            }
        }
    }
}

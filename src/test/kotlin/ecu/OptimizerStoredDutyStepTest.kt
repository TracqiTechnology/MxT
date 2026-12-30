package ecu

import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
import domain.math.map.Map3d
import domain.model.ldrpid.BoostControlProposal
import ecu.api.EcuOptimizerAdapter
import ecu.registry.EcuModules
import ecu.shared.StaticVeOptimizerPipeline
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class OptimizerStoredDutyStepTest {

    private val rpmAxis = arrayOf(2500.0, 3500.0, 4500.0, 5500.0)
    private val loadAxis = arrayOf(400.0, 800.0, 1200.0)
    private val dutyAxis = arrayOf(0.0, 50.0, 100.0)

    private val identityKfldrl = Map3d(
        dutyAxis,
        rpmAxis,
        Array(rpmAxis.size) { arrayOf(0.0, 50.0, 100.0) }
    )
    private val kfldimx = Map3d(
        loadAxis,
        rpmAxis,
        Array(rpmAxis.size) { arrayOf(70.0, 70.0, 70.0) }
    )
    private val kfldrq2 = Map3d(
        arrayOf(100.0, 200.0, 400.0),
        rpmAxis,
        Array(rpmAxis.size) { arrayOf(2.0, 4.0, 6.0) }
    )

    // Controller duty is 69.7 % against KFLDIMX 70.0 % (0.3 % below limit):
    // outside default 0.005 % step, inside storedDutyStep = 0.5 %.
    private fun pullValues(): Map<Header, List<Double>> {
        val n = 12
        return mapOf(
            Header.TIME_STAMP_COLUMN_HEADER to List(n) { it * 0.05 },
            Header.RPM_COLUMN_HEADER to List(n) { 3000.0 + it * 150.0 },
            Header.THROTTLE_PLATE_ANGLE_HEADER to List(n) { 98.0 },
            Header.WASTEGATE_DUTY_CYCLE_HEADER to List(n) { 69.7 },
            Header.BAROMETRIC_PRESSURE_HEADER to List(n) { 1000.0 },
            Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to List(n) { 1600.0 },
            Header.REQUESTED_PRESSURE_HEADER to List(n) { 1800.0 },
            Header.REQUESTED_LOAD_HEADER to List(n) { 160.0 },
            Header.ENGINE_LOAD_HEADER to List(n) { 150.0 },
            Header.ACTUAL_LOAD_HEADER to List(n) { 150.0 },
            Header.INTAKE_TEMPERATURE_HEADER to List(n) { 20.0 },
        )
    }

    private fun requestWithStep(step: Double): EcuOptimizerAdapter.AnalysisRequest {
        val values = pullValues()
        return EcuOptimizerAdapter.AnalysisRequest(
            values = values,
            kfldrlMap = identityKfldrl,
            kfldimxMap = kfldimx,
            kfldrq2Map = kfldrq2,
            toleranceMbar = 30.0,
            minThrottleAngle = 80.0,
            boost = BoostControlProposal.Inputs(
                values = values,
                kfldrl = identityKfldrl,
                kfldimx = kfldimx,
                storedDutyStep = step,
            ),
        )
    }

    @Test
    fun `ME7 StaticVeOptimizerPipeline passes storedDutyStep from boost inputs to PidGainOptimizer`() {
        val pipeline = StaticVeOptimizerPipeline(EcuPlatform.ME7)
        val fine = assertNotNull(pipeline.analyze(requestWithStep(0.005)).pidOptimization)
        val coarse = assertNotNull(pipeline.analyze(requestWithStep(0.5)).pidOptimization)

        assertEquals(0, fine.atIlimitCount, "0.3 % below limit must not trigger at 0.005 % step")
        assertTrue(coarse.atIlimitCount > 0, "0.3 % below limit must count as at I-limit with storedDutyStep = 0.5")
    }

    @Test
    fun `MED17 Med17OptimizerAdapter passes storedDutyStep from boost inputs to PidGainOptimizer`() {
        val optimizer = EcuModules.forPlatform(EcuPlatform.MED17).optimizer
        val fine = assertNotNull(assertNotNull(optimizer.analyze(requestWithStep(0.005))).pidOptimization)
        val coarse = assertNotNull(assertNotNull(optimizer.analyze(requestWithStep(0.5))).pidOptimization)

        assertEquals(0, fine.atIlimitCount, "0.3 % below limit must not trigger at 0.005 % step")
        assertTrue(coarse.atIlimitCount > 0, "0.3 % below limit must count as at I-limit with storedDutyStep = 0.5")
    }
}

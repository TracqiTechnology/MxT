package domain.model.logplotter

import data.logs.LogKind
import data.model.EcuPlatform
import domain.model.simulator.Me7Simulator
import domain.model.simulator.PidSimulator
import domain.model.simulator.plant.KnockRiskLevel
import domain.model.simulator.plant.PullMetrics
import domain.model.simulator.plant.PullSimulationResult
import domain.model.simulator.plant.SimulatedStep
import domain.model.simulator.plant.SimulationConditions
import kotlin.test.Test
import domain.model.logplotter.VehicleDynoProfile
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class PlotterRunTest {
    private fun table(id: String, vararg channels: LogChannel) = UniversalLogLoader.assemble(
        id, id, revision = 8, sourceFile = null, kind = LogKind.DS1_CSV,
        timeSec = doubleArrayOf(0.0, 0.1), rawChannels = channels.toList()
    )

    private fun channel(name: String, unit: String, vararg values: Double, id: String = name) =
        LogChannel(id = id, name = name, unit = unit, values = values)

    @Test
    fun `a simulated channel takes the id and unit the real log has for that signal`() {
        val real = table(
            "real",
            channel("Ignition angle(zwist) (grad KW)", "grad KW", 11.0, 12.0),
            channel("Air mass flow(mshfm_w) (kg/h)", "kg/h", 500.0, 600.0)
        )
        val simulated = table(
            PlotterRun.BASE_ID,
            channel("zwist", "°KW", 9.0, 10.0),
            channel("mshfm_w", "g/s", 100.0, 200.0),
            channel("sim_torque", "Nm", 300.0, 310.0)
        )

        val named = PlotterRun.namedAs(simulated, listOf(real))

        assertContentEquals(doubleArrayOf(9.0, 10.0), named.channel("Ignition angle(zwist) (grad KW)")?.values)
        val air = named.channel("Air mass flow(mshfm_w) (kg/h)")!!
        assertEquals("kg/h", air.unit)
        assertContentEquals(doubleArrayOf(360.0, 720.0), air.values)
        assertContentEquals(doubleArrayOf(300.0, 310.0), named.channel("sim_torque")?.values)
        assertEquals(PlotterRun.BASE_ID, named.id)
    }

    @Test
    fun `a run whose throttle closes on the way is still one pull, named as the simulated side`() {
        val rpm = DoubleArray(60) { 2000.0 + 75.0 * it }
        fun values(of: (Int) -> Double) = DoubleArray(rpm.size, of)
        val run = UniversalLogLoader.assemble(
            PlotterRun.BASE_ID, "Rev. 8 · simulated base", revision = 8, sourceFile = null, kind = LogKind.ME7LOGGER_CSV,
            timeSec = values { it * 0.1 },
            rawChannels = listOf(
                LogChannel("nmot", "nmot", "1/min", values = rpm),
                LogChannel("wdkba", "wdkba", "%", values = values { if (it < 25) 100.0 else Double.NaN }),
                LogChannel("wped_w", "wped_w", "%", values = values { 100.0 })
            )
        )

        val pull = VirtualDynoCalculator.segmentAndAnalyzePulls(run, VehicleDynoProfile.B5_S4).single()

        assertEquals(6425.0, pull.rpmEnd)
        assertEquals("Sim base (G${pull.gear})", pull.shortLabel)
    }

    private fun simulatedPull() = PullSimulationResult(
        calibrationLabel = "sim",
        conditions = SimulationConditions(gear = 3),
        steps = (0..1).map {
            SimulatedStep(
                timeSec = it * 0.1, rpm = 3000.0 + 100 * it, targetLoadUncappedPct = 190.0, rlsolPct = 190.0, torqueCapped = false,
                pssolMbar = 2000.0, plsolMbar = 2000.0, pvdksMbar = 2000.0, relativeBoostMbar = 1000.0, ldeMbar = 0.0,
                wgdcPct = 65.0, lditvPct = 35.0, kfldimxLimitPct = 75.0, pidMode = PidSimulator.PidMode.QUASI_STATIONARY,
                rlTruePct = 175.0, rlEcuPct = 175.0, airflowKgH = 720.0, targetLambda = 0.82, predictedLambda = 0.82,
                predictedStftPct = 0.0, timingDeg = 14.0, timingDeltaDeg = 0.0, optimalTimingDeg = 18.0, knockRisk = KnockRiskLevel.LOW,
                torqueNm = 420.0, powerHp = 280.0, dominantError = Me7Simulator.ErrorSource.ON_TARGET
            )
        },
        metrics = PullMetrics(0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0, 0.0, 0.0, 0.0, 0.0, 0, 0, 0, Me7Simulator.ErrorSource.ON_TARGET)
    )

    @Test
    fun `an opened run has its gear once, under the name the real log has`() {
        val real = table("real", channel("Gear(gangi) ()", "", 3.0, 3.0))
        for (platform in listOf(EcuPlatform.ME7, EcuPlatform.MED17)) {
            val run = PlotterRun.table(PlotterRun.BASE_ID, "Rev. 8 · simulated base", 8, platform, simulatedPull())
            assertEquals(1, run.channels.count { it.name == "gangi" }, "$platform")

            val named = PlotterRun.namedAs(run, listOf(real))

            val offered = LogChannelCatalog.buildCatalog(listOf(real, named), PlotterUnits.METRIC)
            assertEquals(listOf("Gear(gangi) ()"), offered.map { it.id }.filter { "gangi" in it }, "$platform")
        }
    }
}

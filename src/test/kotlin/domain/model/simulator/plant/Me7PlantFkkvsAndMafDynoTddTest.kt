package domain.model.simulator.plant

import data.model.EcuPlatform
import domain.math.map.Map3d
import domain.model.logplotter.VehicleDynoProfile
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import kotlin.math.PI

class Me7PlantFkkvsAndMafDynoTddTest {

    private fun map2d(x: DoubleArray, y: DoubleArray, fn: (Double, Double) -> Double): Map3d =
        Map3d(
            x.toTypedArray(),
            y.toTypedArray(),
            Array(y.size) { r -> Array(x.size) { c -> fn(x[c], y[r]) } }
        )

    private fun baseMe7Snapshot(
        fkkvsVal: Double = 1.0,
        kfkhfmVal: Double = 1.0
    ): EcuCalibrationSnapshot {
        val rpm16 = doubleArrayOf(
            440.0, 720.0, 1000.0, 1240.0, 1520.0, 1760.0, 2000.0, 2520.0,
            3000.0, 3520.0, 4000.0, 4520.0, 5000.0, 5520.0, 6000.0, 6520.0
        )
        val ti16 = doubleArrayOf(
            1.0, 2.0, 3.0, 4.0, 5.0, 6.0, 7.0, 8.0,
            9.0, 10.0, 11.0, 12.0, 13.0, 14.0, 15.0, 16.0
        )
        val load10 = doubleArrayOf(20.0, 40.0, 60.0, 80.0, 100.0, 120.0, 140.0, 160.0, 180.0, 200.0)
        val fkkvsMap = map2d(ti16, rpm16) { _, _ -> fkkvsVal }
        val kfkhfmMap = map2d(load10, rpm16) { _, _ -> kfkhfmVal }
        val tvubMap = Map3d(
            arrayOf(8.0, 10.0, 12.0, 14.0, 16.0),
            arrayOf(0.0),
            arrayOf(arrayOf(1.6, 1.2, 0.9, 0.7, 0.5))
        )
        val ldrxnMap = Map3d(
            arrayOf(2000.0, 3000.0, 4000.0, 5000.0, 6000.0, 6700.0),
            arrayOf(0.0),
            arrayOf(arrayOf(120.0, 140.0, 180.0, 200.0, 200.0, 195.0))
        )
        val base = EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(
                dummyDef("FKKVS") to fkkvsMap,
                dummyDef("KFKHFM") to kfkhfmMap,
                dummyDef("TVUB") to tvubMap,
                dummyDef("LDRXN") to ldrxnMap,
                dummyDef("KRKTE") to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.03363)))
            ),
            platform = EcuPlatform.ME7,
            label = "test-me7"
        )
        return base
    }

    private fun dummyDef(name: String): data.parser.xdf.TableDefinition =
        data.parser.xdf.TableDefinition(
            tableName = name,
            tableDescription = name,
            xAxis = data.parser.xdf.AxisDefinition("x", 0, 0, 16, 16, 1, 16, "", "X", "X", emptyList()),
            yAxis = data.parser.xdf.AxisDefinition("y", 0, 0, 16, 16, 16, 1, "", "X", "X", emptyList()),
            zAxis = data.parser.xdf.AxisDefinition("z", 0, 0, 0, 16, 16, 16, "", "X", "X", emptyList())
        )

    @Test
    fun `FuelingPlantModel commandedFuelRatio reflects ME7 FKKVS and KFKHFM changes`() {
        val base = baseMe7Snapshot(fkkvsVal = 1.0, kfkhfmVal = 1.0)
        val candFkkvs = baseMe7Snapshot(fkkvsVal = 0.90, kfkhfmVal = 1.0)
        val candKfkhfm = baseMe7Snapshot(fkkvsVal = 1.0, kfkhfmVal = 1.05)

        val fueling = FuelingPlantModel(
            rpmGrid = doubleArrayOf(2000.0, 4000.0, 6000.0),
            loadGrid = doubleArrayOf(50.0, 120.0, 200.0),
            baseTrimFactorGrid = Array(3) { DoubleArray(3) { 1.0 } },
            targetLambdaGrid = Array(3) { DoubleArray(3) { 0.80 } },
            globalMedianTrimFactor = 1.0,
            fuelSampleCount = 100
        )

        val rFkkvs = fueling.commandedFuelRatio(
            base = base,
            candidate = candFkkvs,
            rpm = 5000.0,
            loadPct = 180.0,
            trueAirflowKgH = 900.0,
            targetLambda = 0.80
        )
        assertEquals(0.90, rFkkvs, 0.015, "FKKVS scaled to 0.90 must reduce commanded fuel ratio to ~0.90")

        val rKfkhfm = fueling.commandedFuelRatio(
            base = base,
            candidate = candKfkhfm,
            rpm = 5000.0,
            loadPct = 180.0,
            trueAirflowKgH = 900.0,
            targetLambda = 0.80
        )
        assertEquals(1.05, rKfkhfm, 0.015, "KFKHFM scaled to 1.05 must increase commanded fuel ratio to ~1.05")
    }

    @Test
    fun `EnginePlantCalibrator fits ME7 DynoPlantModel from road-load velocity and timestamp kinematics`() {
        // Synthesize a high-output big-turbo B5 S4 3rd-gear pull from exact VehicleDynoProfile.B5_S4 physics:
        // True crank torque = 3.20 Nm / % load (e.g., 640 Nm at 200% load -> ~560 crank HP @ 6200 RPM!),
        // well above the generic 0.94 Nm/L fallback (2.538 Nm/% load -> ~2.41 @ 6200 RPM).
        val profile = VehicleDynoProfile.B5_S4
        val gear = 3
        val totalRatio = profile.totalRatioForGear(gear)!!
        val wheelRadiusM = (profile.tireDiameterMm / 1000.0) * 0.5
        val effMassKg = profile.totalMassKg * profile.rotatingInertiaFactor
        val airDensity = 1.204 // 20°C @ 1013 mbar
        val aeroCoeff = 0.5 * airDensity * profile.dragCoefficientCd * profile.frontalAreaM2
        val rollForceN = profile.rollingResistanceCrr * profile.totalMassKg * 9.80665
        val lossKeep = 1.0 - profile.drivetrainLossPct / 100.0

        val trueNmPerLoad = 3.20
        val loadPct = 200.0
        val samples = mutableListOf<EngineLogSample>()

        var rpm = 3000.0
        var t = 0.0
        val dt = 0.04
        while (rpm <= 6500.0 && t < 15.0) {
            val omega = rpm * 2.0 * PI / 60.0
            val vMs = (rpm / 60.0 / totalRatio) * (2.0 * PI * wheelRadiusM)
            val crankTqNm = trueNmPerLoad * loadPct
            val wheelPowerW = crankTqNm * omega * lossKeep
            val fWheelN = wheelPowerW / vMs.coerceAtLeast(1.0)
            val aMs2 = ((fWheelN - aeroCoeff * vMs * vMs - rollForceN) / effMassKg).coerceAtLeast(0.2)
            val dRpmDt = (aMs2 / (2.0 * PI * wheelRadiusM)) * totalRatio * 60.0

            samples += EngineLogSample(
                timeSec = t,
                rpm = rpm,
                throttlePct = 100.0,
                baroMbar = 1013.25,
                iatC = 20.0,
                requestedLoadPct = loadPct,
                actualLoadPct = loadPct,
                requestedMapMbar = 2500.0,
                actualMapMbar = 2500.0,
                wgdcPct = 65.0,
                speedKmh = vMs * 3.6,
                gear = gear
            )
            rpm += dRpmDt * dt
            t += dt
        }

        val baseCal = baseMe7Snapshot()
        val plant = EnginePlantCalibrator.calibrate(samples, baseCal)

        // At 5500 RPM, generic 0.94 Nm/L gives ~2.50 Nm/% load; kinematics fit must recover ~3.20 Nm/% load!
        val predTq5500 = plant.dyno.predictTorqueNm(
            rpm = 5500.0,
            actualLoadPct = 200.0,
            timingDeg = null,
            optimalTimingDeg = null,
            baseTimingDeg = null
        )
        val recoveredNmPerLoad = predTq5500 / 200.0
        assertTrue(
            recoveredNmPerLoad in 2.95..3.45,
            "Road-load velocity+timestamp kinematics must recover ~3.20 Nm/% load (not flat 0.94 Nm/L = 2.50), got $recoveredNmPerLoad"
        )
    }
}

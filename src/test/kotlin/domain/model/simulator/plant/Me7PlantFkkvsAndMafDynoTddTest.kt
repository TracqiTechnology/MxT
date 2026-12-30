package domain.model.simulator.plant

import agent.MxTAgentEngine
import data.model.EcuPlatform
import domain.math.map.Map3d
import domain.model.logplotter.VehicleDynoProfile
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Locale
import kotlin.math.PI

class Me7PlantFkkvsAndMafDynoTddTest {

    private val me7Bin = File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.bin")
    private val me7Xdf = File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.xdf")

    private fun map2d(x: DoubleArray, y: DoubleArray, fn: (Double, Double) -> Double): Map3d =
        Map3d(
            x.toTypedArray(),
            y.toTypedArray(),
            Array(y.size) { r -> Array(x.size) { c -> fn(x[c], y[r]) } }
        )

    private fun baseMe7Snapshot(
        krkteVal: Double = 0.03363,
        fkkvsFn: (tiMs: Double, rpm: Double) -> Double = { _, _ -> 1.0 },
        kfkhfmFn: (loadPct: Double, rpm: Double) -> Double = { _, _ -> 1.0 }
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
        val fkkvsMap = map2d(ti16, rpm16, fkkvsFn)
        val kfkhfmMap = map2d(load10, rpm16, kfkhfmFn)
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
        return EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(
                dummyDef("FKKVS") to fkkvsMap,
                dummyDef("KFKHFM") to kfkhfmMap,
                dummyDef("TVUB") to tvubMap,
                dummyDef("LDRXN") to ldrxnMap,
                dummyDef("KRKTE") to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(krkteVal)))
            ),
            platform = EcuPlatform.ME7,
            label = "test-me7"
        )
    }

    private fun dummyDef(name: String): data.parser.xdf.TableDefinition =
        data.parser.xdf.TableDefinition(
            tableName = name,
            tableDescription = name,
            xAxis = data.parser.xdf.AxisDefinition("x", 0, 0, 16, 16, 1, 16, "", "X", "X", emptyList()),
            yAxis = data.parser.xdf.AxisDefinition("y", 0, 0, 16, 16, 16, 1, "", "X", "X", emptyList()),
            zAxis = data.parser.xdf.AxisDefinition("z", 0, 0, 0, 16, 16, 16, "", "X", "X", emptyList())
        )

    private fun synthesizeRoadLoadPull(
        profile: VehicleDynoProfile,
        trueNmPerLoad: Double,
        loadPct: Double = 200.0,
        gear: Int = 3,
        loggedGear: Int = gear,
        includeSpeedKmh: Boolean = true
    ): List<EngineLogSample> {
        val totalRatio = profile.totalRatioForGear(gear)!!
        val wheelRadiusM = (profile.tireDiameterMm / 1000.0) * 0.5
        val effMassKg = profile.totalMassKg * profile.rotatingInertiaFactor
        val airDensity = 1.204 // 20°C @ 1013.25 mbar
        val aeroCoeff = 0.5 * airDensity * profile.dragCoefficientCd * profile.frontalAreaM2
        val rollForceN = profile.rollingResistanceCrr * profile.totalMassKg * 9.80665
        val lossKeep = 1.0 - profile.drivetrainLossPct / 100.0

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
                speedKmh = if (includeSpeedKmh) vMs * 3.6 else Double.NaN,
                gear = loggedGear
            )
            rpm += dRpmDt * dt
            t += dt
        }
        return samples
    }

    /**
     * ME7's RKTI reads FKKVS over engine speed and the effective injection time te, and adds TVUB after it. Here
     * te = 160 % x 0.04 ms/% / 0.80 = 8.0 ms, on a flat TVUB of 1.0 ms: the 8 ms cell, not the 9 ms of te + TVUB.
     */
    @Test
    fun `FKKVS is read at the injection time before the dead time is added`() {
        val axis = doubleArrayOf(2.0, 4.0, 6.0, 8.0, 10.0)
        val rpm = doubleArrayOf(4000.0, 6000.0)
        fun bin(at8ms: Double) = EcuCalibrationSnapshot(
            label = "fkkvs", platform = EcuPlatform.ME7, krkte = 0.04,
            tvub = Map3d(arrayOf(14.0), arrayOf(0.0), arrayOf(arrayOf(1.0))),
            fkkvs = map2d(axis, rpm) { ms, _ -> if (ms == 8.0) at8ms else 1.0 }
        )
        val fueling = FuelingPlantModel(
            rpmGrid = rpm, loadGrid = doubleArrayOf(100.0, 200.0),
            baseTrimFactorGrid = Array(2) { DoubleArray(2) { 1.0 } },
            targetLambdaGrid = Array(2) { DoubleArray(2) { 0.80 } },
            globalMedianTrimFactor = 1.0, fuelSampleCount = 100
        )

        val ratio = fueling.commandedFuelRatio(
            base = bin(1.0), candidate = bin(0.9), rpm = 5000.0, loadPct = 160.0, trueAirflowKgH = 700.0, targetLambda = 0.80
        )
        assertEquals(0.90, ratio, 1e-6)
    }

    @Test
    fun `FuelingPlantModel commandedFuelRatio reflects non-constant ME7 FKKVS, injector-swap ti, and KFKHFM changes`() {
        // At rpm=5000, load=180%, lambda=0.80, KRKTE=0.03363: te = 180 * 0.03363 / 0.80 = 7.56675 ms, which is what FKKVS
        // is read at. TVUB (0.70 ms at 14 V) is added after it.
        // Vary FKKVS across (te, rpm) so wrong coordinates (te=0..4ms, te+TVUB=8.27ms or swapped axes) fail.
        val base = baseMe7Snapshot(
            krkteVal = 0.03363,
            fkkvsFn = { _, _ -> 1.0 },
            kfkhfmFn = { _, _ -> 1.0 }
        )
        val candFkkvs = baseMe7Snapshot(
            krkteVal = 0.03363,
            fkkvsFn = { ti, rpm ->
                when {
                    // 0.88 over 7..8 ms, falling from 8 ms on: te=7.57ms reads 0.88, te+TVUB=8.27ms would read 0.86
                    rpm in 4500.0..5500.0 && ti >= 7.0 && ti <= 8.0 -> 0.88
                    rpm in 4500.0..5500.0 && ti > 8.0 && ti < 10.0 -> 0.80
                    ti < 7.0 -> 1.25
                    else -> 1.0
                }
            }
        )
        val candKfkhfm = baseMe7Snapshot(
            krkteVal = 0.03363,
            kfkhfmFn = { load, rpm ->
                when {
                    rpm in 4500.0..5500.0 && load in 160.0..200.0 -> 1.08
                    load <= 60.0 -> 0.85
                    else -> 1.0
                }
            }
        )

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
        assertEquals(0.88, rFkkvs, 0.01, "FKKVS at (5000 RPM, te=7.57ms) must reduce commanded fuel ratio to 0.88")

        val rKfkhfm = fueling.commandedFuelRatio(
            base = base,
            candidate = candKfkhfm,
            rpm = 5000.0,
            loadPct = 180.0,
            trueAirflowKgH = 900.0,
            targetLambda = 0.80
        )
        assertEquals(1.08, rKfkhfm, 0.01, "KFKHFM at (5000 RPM, load=180%) must increase commanded fuel ratio to 1.08")

        // Unchanged non-1.0 FKKVS / KFKHFM maps must yield ratio == 1.0 (pins / fkkvsBase and / kfkhfmBase)
        assertEquals(
            1.0,
            fueling.commandedFuelRatio(candFkkvs, candFkkvs, 5000.0, 180.0, 900.0, targetLambda = 0.80),
            1e-6,
            "Identical non-1.0 FKKVS maps must yield commandedFuelRatio == 1.0"
        )
        assertEquals(
            1.0,
            fueling.commandedFuelRatio(candKfkhfm, candKfkhfm, 5000.0, 180.0, 900.0, targetLambda = 0.80),
            1e-6,
            "Identical non-1.0 KFKHFM maps must yield commandedFuelRatio == 1.0"
        )

        // Verify FKKVS change shifts simulated STFT through ClosedLoopEngineSimulator
        val pull = synthesizeRoadLoadPull(VehicleDynoProfile.B5_S4, trueNmPerLoad = 3.0, gear = 3, includeSpeedKmh = true)
        val plant = EnginePlantCalibrator.calibrate(pull, base)
        val cond = ClosedLoopEngineSimulator.defaultConditionsFor(plant).copy(startRpm = 4600.0, endRpm = 5400.0)
        val simCmp = ClosedLoopEngineSimulator.compareBins(plant, base, candFkkvs, cond)
        assertTrue(
            simCmp.candidateResult.metrics.meanStftPct > simCmp.baseResult.metrics.meanStftPct + 2.0,
            "Reducing FKKVS to 0.88 in 4600..5400 RPM must shift simulated STFT positive (leaner): " +
                "base=${simCmp.baseResult.metrics.meanStftPct}, cand=${simCmp.candidateResult.metrics.meanStftPct}"
        )

        // Verify injector-swap candidate lookup uses candidate's own KRKTE pulsewidth (te ~7.57ms),
        // not base's larger KRKTE=0.06726 pulsewidth (~15.13ms)
        val baseBigKrkte = baseMe7Snapshot(krkteVal = 0.06726, fkkvsFn = { _, _ -> 1.0 })
        val candSwap = baseMe7Snapshot(
            krkteVal = 0.03363,
            fkkvsFn = { ti, _ -> if (ti in 7.0..10.0) 0.90 else 1.20 }
        )
        val rSwap = fueling.commandedFuelRatio(
            base = baseBigKrkte,
            candidate = candSwap,
            rpm = 5000.0,
            loadPct = 180.0,
            trueAirflowKgH = 900.0,
            targetLambda = 0.80
        )
        // Expected: (0.03363 / 0.06726) * (0.90 / 1.0) = 0.45 (not 0.50 * 1.20 = 0.60!)
        assertEquals(0.45, rSwap, 0.015, "Injector swap must query candidate FKKVS at candidate te (~7.57ms), not base te (~15.13ms)")

        // Verify EcuCalibrationSnapshot.diffAgainst surfaces FKKVS and KFKHFM changes
        assertTrue(base.diffAgainst(candFkkvs).any { it.mapName == "FKKVS" }, "diffAgainst must report FKKVS")
        assertTrue(base.diffAgainst(candKfkhfm).any { it.mapName == "KFKHFM" }, "diffAgainst must report KFKHFM")
    }

    @Test
    fun `EnginePlantCalibrator fits ME7 DynoPlantModel from road-load kinematics, RPM gearing, and MAF fallback`() {
        val profile = VehicleDynoProfile.B5_S4
        val baseCal = baseMe7Snapshot()

        // 1) Logged VSS + timestamps: tight 3.10..3.30 tolerance proves aero drag + rolling resistance are applied
        val vssPull = synthesizeRoadLoadPull(profile, trueNmPerLoad = 3.20, gear = 3, includeSpeedKmh = true)
        val plantVss = EnginePlantCalibrator.calibrate(vssPull, baseCal)
        val nmPerLoadVss = plantVss.dyno.predictTorqueNm(5500.0, 200.0, null, null, null) / 200.0
        assertTrue(
            nmPerLoadVss in 3.10..3.30,
            "Road-load VSS+timestamp kinematics must recover 3.20±0.10 Nm/% load, got $nmPerLoadVss"
        )

        // 2) RPM + gearing velocity fallback when speedKmh is absent (NaN)
        val rpmOnlyPull = synthesizeRoadLoadPull(profile, trueNmPerLoad = 3.20, gear = 3, includeSpeedKmh = false)
        val plantRpm = EnginePlantCalibrator.calibrate(rpmOnlyPull, baseCal)
        val nmPerLoadRpm = plantRpm.dyno.predictTorqueNm(5500.0, 200.0, null, null, null) / 200.0
        assertTrue(
            nmPerLoadRpm in 3.10..3.30,
            "Road-load RPM+gearing fallback must recover 3.20±0.10 Nm/% load, got $nmPerLoadRpm"
        )

        // 3) Logged VSS takes precedence over wrong logged gear ratio (true 3rd-gear speed with gear=2 tag)
        val vssWrongGear = synthesizeRoadLoadPull(profile, trueNmPerLoad = 3.20, gear = 3, loggedGear = 2, includeSpeedKmh = true)
        val plantVssPrecedence = EnginePlantCalibrator.calibrate(vssWrongGear, baseCal)
        val nmPerLoadPrec = plantVssPrecedence.dyno.predictTorqueNm(5500.0, 200.0, null, null, null) / 200.0
        assertTrue(
            nmPerLoadPrec in 3.10..3.30,
            "Logged VSS must take precedence over wrong gear tag (2nd vs 3rd), got $nmPerLoadPrec"
        )

        // 4) Priority 3 MAF airflow fallback when no valid acceleration pull exists (steady-state WOT dyno points)
        val mafSamples = (0 until 24).map { i ->
            val rpm = 4600.0 + (i % 6) * 280.0
            val load = 200.0
            val targetNmPerLoad = 3.10
            val mafGs = (targetNmPerLoad * load * rpm) / 8785.0
            EngineLogSample(
                timeSec = i * 0.05,
                rpm = rpm,
                throttlePct = 100.0,
                baroMbar = 1013.25,
                iatC = 20.0,
                requestedLoadPct = load,
                actualLoadPct = load,
                requestedMapMbar = 2500.0,
                actualMapMbar = 2500.0,
                wgdcPct = 65.0,
                mafFlowGs = mafGs
            )
        }
        val plantMaf = EnginePlantCalibrator.calibrate(mafSamples, baseCal)
        val nmPerLoadMaf = plantMaf.dyno.predictTorqueNm(5500.0, 200.0, null, null, null) / 200.0
        assertTrue(
            nmPerLoadMaf in 2.95..3.25,
            "MAF airflow fallback must recover ~3.10 Nm/% load (above 0.94 Nm/L = 2.50), got $nmPerLoadMaf"
        )

        // 5) Bogus MAF (outside 1.45x nominal bound) falls back safely to 0.94 Nm/L displacement curve
        val bogusMafSamples = mafSamples.map { it.copy(mafFlowGs = 2000.0) }
        val plantFallback = EnginePlantCalibrator.calibrate(bogusMafSamples, baseCal)
        val nmPerLoadFallback = plantFallback.dyno.predictTorqueNm(5500.0, 200.0, null, null, null) / 200.0
        assertTrue(
            nmPerLoadFallback in 2.40..2.58,
            "Out-of-bounds MAF must fall back to nominal 0.94 Nm/L (~2.50 Nm/% load), got $nmPerLoadFallback"
        )
    }

    @Test
    fun `AgentSimulationAndExportService forwards dynoProfile and invalidates plant cache on weight change`(@TempDir dir: File) {
        assertTrue(me7Bin.isFile && me7Xdf.isFile, "Missing canonical ME7 fixtures")
        val tmpBin = File(dir, me7Bin.name).also { Files.copy(me7Bin.toPath(), it.toPath(), StandardCopyOption.REPLACE_EXISTING) }
        val tmpXdf = File(dir, me7Xdf.name).also { Files.copy(me7Xdf.toPath(), it.toPath(), StandardCopyOption.REPLACE_EXISTING) }

        // Write a real ME7Logger-format CSV synthesized from a 3rd-gear B5 S4 pull
        val pull = synthesizeRoadLoadPull(VehicleDynoProfile.B5_S4, trueNmPerLoad = 3.10, gear = 3, includeSpeedKmh = true)
        val csvFile = File(dir, "pull_roadload.csv")
        csvFile.writeText(buildString {
            appendLine("TimeStamp,nmot,wdkba,rlsol_w,rl_w,plsol,pvdks_w,ldtvm,vfil_w,gangi,pus_w,tans")
            appendLine("sec,rpm,%,%,%,mbar,mbar,%,km/h,gear,mbar,C")
            for (s in pull) {
                appendLine(
                    String.format(
                        Locale.ROOT,
                        "%.3f,%.1f,%.1f,%.1f,%.1f,%.1f,%.1f,%.1f,%.2f,%d,%.1f,%.1f",
                        s.timeSec, s.rpm, s.throttlePct, s.requestedLoadPct, s.actualLoadPct,
                        s.requestedMapMbar, s.actualMapMbar, s.wgdcPct, s.speedKmh, s.gear, s.baroMbar, s.iatC
                    )
                )
            }
        })

        val eng = MxTAgentEngine(storeRoot = File(dir, "store"))
        try {
            assertTrue(eng.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", tmpXdf.absolutePath)
                put("bin_path", tmpBin.absolutePath)
                put("platform", "ME7")
                put("hack_5120", true)
            })["ok"]!!.jsonPrimitive.boolean)
            assertTrue(eng.callTool("mxt_logs", buildJsonObject {
                put("action", "load")
                put("paths", kotlinx.serialization.json.buildJsonArray { add(kotlinx.serialization.json.JsonPrimitive(csvFile.absolutePath)) })
            })["ok"]!!.jsonPrimitive.boolean)

            // First simulate with lighter curb weight (3300 lb)
            assertTrue(eng.callTool("mxt_dyno", buildJsonObject {
                put("action", "set_profile"); put("curb_weight_lb", 3300.0)
            })["ok"]!!.jsonPrimitive.boolean)
            val simLight = eng.callTool("mxt_simulate", buildJsonObject { put("mode", "plant") })
            assertTrue(simLight["ok"]!!.jsonPrimitive.boolean, "simLight failed: $simLight")
            assertTrue(
                simLight["calibrated_wot_pulls"]!!.jsonPrimitive.content.toInt() >= 1,
                "Expected >= 1 calibrated WOT pull from CSV: $simLight"
            )
            val hpLight = simLight["base"]!!.jsonObject["peak_hp"]!!.jsonPrimitive.double

            // Now change curb weight to 4500 lb — plant cache MUST invalidate and predicted HP MUST rise!
            assertTrue(eng.callTool("mxt_dyno", buildJsonObject {
                put("action", "set_profile"); put("curb_weight_lb", 4500.0)
            })["ok"]!!.jsonPrimitive.boolean)
            val simHeavy = eng.callTool("mxt_simulate", buildJsonObject { put("mode", "plant") })
            assertTrue(simHeavy["ok"]!!.jsonPrimitive.boolean, "simHeavy failed: $simHeavy")
            val hpHeavy = simHeavy["base"]!!.jsonObject["peak_hp"]!!.jsonPrimitive.double

            assertTrue(
                hpHeavy > hpLight + 35.0,
                "Raising vehicle weight (3300->4500 lb) must invalidate plant cache and raise predicted HP: light=$hpLight, heavy=$hpHeavy"
            )
        } finally {
            eng.close()
        }
    }

    @Test
    fun `MED17 FKKVSPFI is not misclassified as full-fueling FKKVS at 0 percent PFI share`() {
        // Real MED17 404{A,E,G,H,J,L} XDF metadata: PFI-only map has description "FKKVSPFI tevfak_w(ms) vs nmot_w(1/min) = --"
        val rpm = doubleArrayOf(1000.0, 2000.0, 4000.0, 5500.0, 6500.0)
        val ti = doubleArrayOf(1.0, 3.0, 6.0, 10.0, 15.0)
        val fkkvsPfiDef = data.parser.xdf.TableDefinition(
            tableName = "PFI Fueling Correction",
            tableDescription = "FKKVSPFI tevfak_w(ms) vs nmot_w(1/min) = --",
            xAxis = data.parser.xdf.AxisDefinition("x", 0, 0x1000, ti.size, 16, 1, ti.size, "ms", "X", "X", emptyList()),
            yAxis = data.parser.xdf.AxisDefinition("y", 0, 0x1100, rpm.size, 16, rpm.size, 1, "1/min", "X", "X", emptyList()),
            zAxis = data.parser.xdf.AxisDefinition("z", 0, 0x2000, ti.size * rpm.size, 16, rpm.size, ti.size, "--", "X", "X", emptyList())
        )
        val krktePfiDef = data.parser.xdf.TableDefinition(
            tableName = "KRKATEPFI",
            tableDescription = "KRKATEPFI",
            xAxis = null,
            yAxis = null,
            zAxis = data.parser.xdf.AxisDefinition("z", 0, 0x3000, 1, 16, 1, 1, "ms/%", "X", "X", emptyList())
        )
        val krkteGdiDef = data.parser.xdf.TableDefinition(
            tableName = "KRKATE",
            tableDescription = "KRKATE",
            xAxis = null,
            yAxis = null,
            zAxis = data.parser.xdf.AxisDefinition("z", 0, 0x3002, 1, 16, 1, 1, "ms/%", "X", "X", emptyList())
        )
        val tvubMap = Map3d(arrayOf(10.0, 12.0, 14.0, 16.0), arrayOf(0.0), arrayOf(arrayOf(1.2, 0.9, 0.7, 0.5)))

        fun buildMed17Snap(fkkvsPfiVal: Double): EcuCalibrationSnapshot = EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(
                fkkvsPfiDef to map2d(ti, rpm) { _, _ -> fkkvsPfiVal },
                krktePfiDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.045))),
                krkteGdiDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.028))),
                dummyDef("TVUB_PFI") to tvubMap,
            ),
            platform = EcuPlatform.MED17,
            label = "med17-$fkkvsPfiVal",
            profile = null
        )

        val baseSnap = buildMed17Snap(1.0)
        val candSnap = buildMed17Snap(0.85)

        // FKKVSPFI must NOT be misbound to ME7's full-fueling FKKVS slot
        assertTrue(
            baseSnap.diffAgainst(candSnap).none { it.mapName == "FKKVS" },
            "MED17 FKKVSPFI must not bind to full-fueling FKKVS snapshot slot"
        )

        // At 4000 RPM / 180% load where PFI share = 0.0 (100% GDI), editing FKKVSPFI must NOT shift fueling!
        val fueling = FuelingPlantModel(
            rpmGrid = doubleArrayOf(2000.0, 4000.0, 6000.0),
            loadGrid = doubleArrayOf(50.0, 120.0, 200.0),
            baseTrimFactorGrid = Array(3) { DoubleArray(3) { 1.0 } },
            targetLambdaGrid = Array(3) { DoubleArray(3) { 0.80 } },
            globalMedianTrimFactor = 1.0,
            fuelSampleCount = 100,
            pfiShareByRpm = doubleArrayOf(0.0, 0.0, 0.0)
        )
        val ratio = fueling.commandedFuelRatio(
            base = baseSnap,
            candidate = candSnap,
            rpm = 4000.0,
            loadPct = 180.0,
            trueAirflowKgH = 850.0,
            targetLambda = 0.80
        )
        assertEquals(1.0, ratio, 1e-6, "At 0% PFI share (100% GDI), editing MED17 FKKVSPFI must leave commandedFuelRatio at 1.0")

        // Also pin the EnginePlantModel !hasMed17Dual defense-in-depth guard when a dual-injection MED17 XDF
        // names a PFI correction table "FKKVS_PFI" (which binds byBoschSymbol("FKKVS")): ratio must still stay 1.0!
        val fkkvsUnderscoreDef = fkkvsPfiDef.copy(tableName = "FKKVS_PFI")
        fun buildMed17WithBoundFkkvs(valFactor: Double): EcuCalibrationSnapshot = EcuCalibrationSnapshot.fromMapList(
            mapList = listOf(
                fkkvsUnderscoreDef to map2d(ti, rpm) { _, _ -> valFactor },
                krktePfiDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.045))),
                krkteGdiDef to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.028))),
                dummyDef("TVUB_PFI") to tvubMap,
            ),
            platform = EcuPlatform.MED17,
            label = "med17-bound-$valFactor",
            profile = null
        )
        val dualGuardRatio = fueling.commandedFuelRatio(
            base = buildMed17WithBoundFkkvs(1.0),
            candidate = buildMed17WithBoundFkkvs(0.85),
            rpm = 4000.0,
            loadPct = 180.0,
            trueAirflowKgH = 850.0,
            targetLambda = 0.80
        )
        assertEquals(1.0, dualGuardRatio, 1e-6, "Dual-injection MED17 guard must never apply single-injector FKKVS unweighted")
    }
}

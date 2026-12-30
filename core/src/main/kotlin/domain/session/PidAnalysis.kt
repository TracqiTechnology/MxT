package domain.session

import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
import domain.math.map.Map3d
import domain.model.ldrpid.BoostControlProposal
import domain.model.ldrpid.IlimitChannels
import domain.model.ldrpid.IlimitMaps
import domain.model.ldrpid.IlimitTerms
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.PidGainOptimizer
import domain.model.optimizer.PullSegmenter
import domain.model.simulator.plant.EcuCalibrationSnapshot
import ecu.api.EcuMapCatalog

/** One of the three gain maps, as the file stores it, with the largest value its cells can hold. */
data class PidGainMap(val map: Map3d, val maxEncodable: Double?)

/**
 * [PidGainOptimizer] over the full-throttle pulls of an LDRPID log. The gain maps go in as the file stores them and
 * the suggestions come back the same way round; [kfldrl] and [kfldimx] are RPM on the y axis.
 */
fun optimizePidGains(
    values: Map<Header, List<Double>>,
    q0: PidGainMap?,
    q1: PidGainMap?,
    q2: PidGainMap?,
    kfldrl: Map3d,
    kfldimx: Map3d,
    platform: EcuPlatform,
    ilimitMaps: IlimitMaps = IlimitMaps.EMPTY,
    ilimitChannels: IlimitChannels = IlimitChannels.EMPTY,
    runFileKfldimxByRow: List<Map3d?> = emptyList(),
    pressureUnit: Double = BoostControlProposal.pressureUnitOf(values),
    dutyStepPct: Double = 0.005,
    minThrottleAngle: Double = 80.0,
): PidGainOptimizer.PidOptimizationResult? {
    if (q0 == null && q1 == null && q2 == null) return null
    return runCatching {
        val rpms = values[Header.RPM_COLUMN_HEADER].orEmpty()
        val wdk = values[Header.THROTTLE_PLATE_ANGLE_HEADER].orEmpty()
        val act = values[Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER].orEmpty()
        val req = values[Header.REQUESTED_PRESSURE_HEADER].orEmpty()
        val relReqs = values[Header.RELATIVE_REQUESTED_PRESSURE_HEADER].orEmpty()
        val baro = values[Header.BAROMETRIC_PRESSURE_HEADER].orEmpty()
        val wgdc = values[Header.WASTEGATE_DUTY_CYCLE_HEADER].orEmpty()
        val tans = values[Header.INTAKE_TEMPERATURE_HEADER].orEmpty()
        val times = values[Header.TIME_STAMP_COLUMN_HEADER].orEmpty()
        val count = listOf(rpms.size, wdk.size, act.size, req.size, baro.size, wgdc.size).minOrNull() ?: 0
        val wot = buildList {
            for (i in 0 until count) {
                val r = rpms[i]; val t = wdk[i]; val a = act[i]; val q = req[i]; val b = baro[i]; val w = wgdc[i]
                if (!r.isFinite() || !t.isFinite() || !a.isFinite() || !q.isFinite() || !b.isFinite() || !w.isFinite()) continue
                if (t < minThrottleAngle || r < 1000.0 || q <= 0.0 || a <= 0.0) continue
                val rawRelReq = IlimitTerms.kfldimxInputRequest(
                    cwldimxAboveZero = ilimitMaps.cwldimxAboveZero,
                    loggedRelativeRequest = relReqs.getOrNull(i) ?: Double.NaN,
                    requestedPressure = q,
                    ambientPressure = b,
                    loggedBaseBoost = ilimitChannels.baseBoostPressure.getOrNull(i) ?: Double.NaN,
                )
                val relReq = if (rawRelReq.isFinite()) rawRelReq.coerceAtLeast(0.0) else Double.NaN
                val rowInput = IlimitTerms.RowInput(
                    rpm = r,
                    relReqInMapUnits = relReq,
                    baroPhysicalHpa = b / pressureUnit,
                    tansC = tans.getOrNull(i) ?: Double.NaN,
                    coolantC = ilimitChannels.coolantC.getOrNull(i) ?: Double.NaN,
                    batteryVoltage = ilimitChannels.batteryVoltage.getOrNull(i) ?: Double.NaN,
                    loggedIlimitRef = ilimitChannels.iLimitRef.getOrNull(i) ?: Double.NaN,
                    loggedIlimitCorr = ilimitChannels.iLimitCorr.getOrNull(i) ?: Double.NaN,
                    loggedIlimit = ilimitChannels.iLimit.getOrNull(i) ?: Double.NaN,
                )
                val effectiveLimit = IlimitTerms.effectiveLimit(
                    row = rowInput,
                    fileKfldimx = kfldimx,
                    maps = ilimitMaps,
                    runFileKfldimx = runFileKfldimxByRow.getOrNull(i),
                    fallbackRelReq = (q - b).coerceAtLeast(0.0),
                )
                add(
                    OptimizerCalculator.WotLogEntry(
                        rpm = r,
                        requestedLoad = 100.0,
                        actualLoad = 100.0,
                        requestedMap = q,
                        actualMap = a,
                        barometricPressure = b,
                        wgdc = w,
                        throttleAngle = t,
                        timestampSec = times.getOrNull(i)?.takeIf { it.isFinite() },
                        effectiveIlimitPct = effectiveLimit,
                    )
                )
            }
        }
        val pulls = PullSegmenter.segmentPulls(wot)
        val pullLists = pulls.mapNotNull { p ->
            if (p.sampleCount >= 5) wot.subList(p.startIdx, (p.endIdx + 1).coerceAtMost(wot.size))
            else null
        }.ifEmpty { if (wot.size >= 5) listOf(wot) else emptyList() }

        // The optimizer reads rpm on y; a file may store a gain map the other way round.
        val norms = listOf(q0, q1, q2).map { gain ->
            val turned = gain != null && EcuCalibrationSnapshot.isRpmOnXAxis(gain.map)
            EcuMapCatalog.NormalizedPidMap(
                pair = null,
                forAnalysis = gain?.let { if (turned) Map3d.transpose(it.map) else it.map },
                writeDenormalize = { if (turned) Map3d.transpose(it) else it },
                transposed = turned
            )
        }
        val raw = PidGainOptimizer.optimize(
            pulls = pullLists,
            kfldrq0 = norms[0].forAnalysis,
            kfldrq1 = norms[1].forAnalysis,
            kfldrq2 = norms[2].forAnalysis,
            kfldrl = kfldrl,
            kfldimx = kfldimx,
            platform = platform,
            maxEncodableQ0 = q0?.maxEncodable,
            maxEncodableQ1 = q1?.maxEncodable,
            maxEncodableQ2 = q2?.maxEncodable,
            dutyStepPct = dutyStepPct,
        ) ?: return@runCatching null
        raw.copy(
            suggestedKfldrq0 = raw.suggestedKfldrq0?.let(norms[0].writeDenormalize),
            suggestedKfldrq1 = raw.suggestedKfldrq1?.let(norms[1].writeDenormalize),
            suggestedKfldrq2 = raw.suggestedKfldrq2?.let(norms[2].writeDenormalize),
            kfldrq0Delta = raw.kfldrq0Delta?.let(norms[0]::denormalizeDelta),
            kfldrq1Delta = raw.kfldrq1Delta?.let(norms[1]::denormalizeDelta),
            kfldrq2Delta = raw.kfldrq2Delta?.let(norms[2]::denormalizeDelta),
            kfldrq1UpperLimits = raw.kfldrq1UpperLimits?.let(norms[1].writeDenormalize),
        )
    }.getOrNull()
}

/** Which role a gain map fills in the closed-loop controller. */
enum class PidGainRole { DYNAMIC_P, DYNAMIC_I, DYNAMIC_D }

/** One dynamic gain map present in the open definition. */
data class PidGainEntry(val symbol: String, val role: PidGainRole, val table: FlowTable)

package ui.screens.ldrpid

import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.me7.Hack5120Mode
import domain.model.optimizer.OptimizerCalculator
import domain.model.optimizer.PidGainOptimizer
import domain.model.optimizer.PullSegmenter
import domain.model.simulator.plant.EcuCalibrationSnapshot
import ecu.api.EcuMapCatalog

/** How the definition scales KFLDIMX's load axis, which decides how a 5120 car's logs are read. */
internal fun loadAxisSlope(kfldimx: Pair<TableDefinition, Map3d>): Double? = Hack5120Mode.linearSlope(
    if (EcuCalibrationSnapshot.isRpmOnXAxis(kfldimx.second)) kfldimx.first.yAxis else kfldimx.first.xAxis
)

/** One of the three gain maps, as the file stores it, with the largest value its cells can hold. */
internal data class PidGainMap(val map: Map3d, val maxEncodable: Double?)

/**
 * [PidGainOptimizer] over the full-throttle pulls of an LDRPID log. The gain maps go in as the file stores them and
 * the suggestions come back the same way round; [kfldrl] and [kfldimx] are RPM on the y axis.
 */
internal fun optimizePidGains(
    values: Map<Header, List<Double>>,
    q0: PidGainMap?,
    q1: PidGainMap?,
    q2: PidGainMap?,
    kfldrl: Map3d,
    kfldimx: Map3d,
    platform: EcuPlatform
): PidGainOptimizer.PidOptimizationResult? {
    if (q0 == null && q1 == null && q2 == null) return null
    return runCatching {
        val rpms = values[Header.RPM_COLUMN_HEADER].orEmpty()
        val wdk = values[Header.THROTTLE_PLATE_ANGLE_HEADER].orEmpty()
        val act = values[Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER].orEmpty()
        val req = values[Header.REQUESTED_PRESSURE_HEADER].orEmpty()
        val baro = values[Header.BAROMETRIC_PRESSURE_HEADER].orEmpty()
        val wgdc = values[Header.WASTEGATE_DUTY_CYCLE_HEADER].orEmpty()
        val times = values[Header.TIME_STAMP_COLUMN_HEADER].orEmpty()
        val count = listOf(rpms.size, wdk.size, act.size, req.size, baro.size, wgdc.size).minOrNull() ?: 0
        val wot = buildList {
            for (i in 0 until count) {
                val r = rpms[i]; val t = wdk[i]; val a = act[i]; val q = req[i]; val b = baro[i]; val w = wgdc[i]
                if (!r.isFinite() || !t.isFinite() || !a.isFinite() || !q.isFinite() || !b.isFinite() || !w.isFinite()) continue
                if (t < 80.0 || r < 1000.0 || q <= 0.0 || a <= 0.0) continue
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
                        timestampSec = times.getOrNull(i)?.takeIf { it.isFinite() }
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
            maxEncodableQ2 = q2?.maxEncodable
        ) ?: return@runCatching null
        raw.copy(
            suggestedKfldrq0 = raw.suggestedKfldrq0?.let(norms[0].writeDenormalize),
            suggestedKfldrq1 = raw.suggestedKfldrq1?.let(norms[1].writeDenormalize),
            suggestedKfldrq2 = raw.suggestedKfldrq2?.let(norms[2].writeDenormalize),
            kfldrq0Delta = raw.kfldrq0Delta?.let(norms[0]::denormalizeDelta),
            kfldrq1Delta = raw.kfldrq1Delta?.let(norms[1]::denormalizeDelta),
            kfldrq2Delta = raw.kfldrq2Delta?.let(norms[2]::denormalizeDelta)
        )
    }.getOrNull()
}

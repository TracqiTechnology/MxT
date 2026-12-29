package domain.model.simulator.plant

import java.io.File
import java.util.Locale
import kotlin.math.min
import kotlin.math.pow

/**
 * A turbo written out here, apart from the model under test: with the wastegate shut boost climbs at
 * [spoolAt4000] x (rpm / 4000)² mbar/s, and the wastegate settles it on [spring] + [gain] x duty within a third of a second.
 */
internal data class TestTurbo(val spring: Double = 600.0, val gain: Double = 14.0, val spoolAt4000: Double = 700.0) {

    fun pull(
        duty: Double, rpmPerSec: Double = 450.0, gear: Int = 3, iat: Double = 25.0, file: String = "$gear-$duty.csv",
        row: (EngineLogSample) -> EngineLogSample = { it }
    ): LoggedWotPull {
        val rows = mutableListOf<EngineLogSample>()
        var boost = 100.0
        val fine = 0.001
        var step = 0
        while (true) {
            val t = step * fine
            val rpm = 2200.0 + rpmPerSec * t
            if (rpm > 6600.0) break
            if (step % 50 == 0) {
                val pressure = 1000.0 + boost
                rows += row(
                    EngineLogSample(
                        timeSec = t, rpm = rpm, throttlePct = 100.0, pedalPct = 100.0, baroMbar = 1000.0, iatC = iat, coolantC = 90.0,
                        requestedLoadPct = 200.0, actualLoadPct = (pressure - 70.0) * 0.1, requestedMapMbar = 2600.0, actualMapMbar = pressure,
                        wgdcPct = duty, timingDeg = 12.0, gear = gear, sourceFile = file,
                        observed = RawObservations(prePressureMbar = pressure)
                    )
                )
            }
            boost += min(spoolAt4000 * (rpm / 4000.0).pow(2), (spring + gain * duty - boost) / 0.35) * fine
            step++
        }
        return LoggedWotPull(rows, gear, rows.first().rpm, rows.last().rpm, rows.last().timeSec, file)
    }

    companion object {
        /** RMS error of [turbo] over [pull] after spool, from the pull's first row, speed and duty alone. */
        fun missOf(turbo: TurboDynamics, pull: LoggedWotPull): Double {
            var boost = pull.samples.first().relativeBoostMbar
            val squares = pull.samples.zipWithNext().mapNotNull { (a, b) ->
                boost = turbo.next(boost, a.rpm, a.wgdcPct, a.baroMbar, a.iatC, b.timeSec - a.timeSec)
                (boost - b.relativeBoostMbar).pow(2).takeIf { b.rpm >= 3500.0 }
            }
            return kotlin.math.sqrt(squares.average())
        }

        /** [rows] as ME7Logger writes them, started at [clock]. */
        fun me7Csv(file: File, rows: List<EngineLogSample>, clock: String? = null): File = file.apply {
            parentFile.mkdirs()
            val channels = listOf<Pair<String, (EngineLogSample) -> Double>>(
                "nmot" to { it.rpm }, "wped_w" to { it.pedalPct }, "wdkba" to { it.throttlePct }, "pus_w" to { it.baroMbar }, "tans" to { it.iatC },
                "tmot" to { it.coolantC }, "rlsol_w" to { it.requestedLoadPct }, "rl_w" to { it.actualLoadPct }, "pssol_w" to { it.requestedMapMbar },
                "pvdks_w" to { it.actualMapMbar }, "ps_w" to { it.manifoldMbar }, "ldtvm" to { it.wgdcPct }, "zwout" to { it.timingDeg },
                "gangi" to { it.gear.toDouble() }, "dwkrz_1" to { -it.maxKnockRetardDeg }, "dwkrz_2" to { 0.0 }, "lamsbg_w" to { it.targetLambda }
            ).filter { (_, of) -> rows.all { of(it).isFinite() } }
            writeText(
                (listOfNotNull(clock?.let { "Log started at:  $it" }, "TimeStamp," + channels.joinToString(",") { it.first }) +
                    rows.map { r -> "%.3f,".format(Locale.ROOT, r.timeSec) + channels.joinToString(",") { "%.4f".format(Locale.ROOT, it.second(r)) } }).joinToString("\n")
            )
        }
    }
}

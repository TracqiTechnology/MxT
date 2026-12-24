package domain.model.intaketemp

import domain.model.simulator.plant.EngineLogSample
import java.io.File
import java.util.Locale
import kotlin.math.exp
import kotlin.math.sqrt

/** Full-pedal logs whose numbers follow from the formulas beside them, as samples or as an ME7Logger CSV. */
internal object ColdLogs {

    fun pull(
        rpm: Double, iat: Double, n: Int = 20, load: Double = 130.0, map: Double = 1560.0, request: Double = 1560.0, duty: Double = 60.0,
        knock: Double = 0.0, ti: Double = Double.NaN
    ) = List(n) { i ->
        EngineLogSample(
            timeSec = i * 0.05, rpm = rpm, throttlePct = 100.0, iatC = iat, actualLoadPct = load, actualMapMbar = map, requestedMapMbar = request,
            wgdcPct = duty, maxKnockRetardDeg = knock, injectionTimeMs = ti, pedalPct = 100.0
        )
    }

    /** A turbo that makes 150 hPa and 7 hPa per % of duty over ambient at 25 °C: a pull at each of three duties. */
    val turbo: List<List<EngineLogSample>> = listOf(35.0, 60.0, 82.0).map { duty ->
        (0..80).map { i ->
            val pressure = 1013.0 + 150.0 + 7.0 * duty
            val load = (pressure - 70.0) * 0.106
            EngineLogSample(
                timeSec = i * 0.04, rpm = 2200.0 + 55.0 * i, throttlePct = 100.0, iatC = 25.0, coolantC = 92.0, requestedLoadPct = load, actualLoadPct = load,
                requestedMapMbar = pressure, actualMapMbar = pressure, wgdcPct = duty, gear = 3, pedalPct = 100.0
            )
        }
    }

    /** That turbo held shut at 95 % in 0 °C air: 815 hPa x sqrt(298.15 / 273.15), 1864.5 hPa absolute. */
    fun shut(rpm: Double, request: Double, load: Double = 130.0, duty: Double = 95.0) =
        pull(rpm, 0.0, map = 1013.0 + (150.0 + 7.0 * duty) * sqrt(298.15 / 273.15), request = request, duty = duty, load = load)

    /**
     * Logs of one tune at 5000 rpm, [logs] at 5 °C and as many at [warmest]. Load at the same boost differs by [perC] per °C
     * below 20.25 °C from what the stock file makes of it, and boost at the same duty by [boostPerC] from a turbo that
     * follows the square root of density.
     */
    fun density(perC: Double, warmest: Double = 30.0, scatter: Double = 0.0, logs: Int = 10, boostPerC: Double = 0.0): List<List<EngineLogSample>> =
        listOf(5.0, warmest).flatMap { iat ->
            (0 until logs).map { log ->
                // At 5000 rpm KFPRG is 50 hPa, KFURL 0.101, KFPBRK 1.0 here; KFFWTBR 0.039 warms the air towards 90 °C.
                val air = iat + (90.0 - iat) * 0.039
                val fwftbrta = 0.9219 + (0.9376 - 0.9219) * (iat / 9.75).coerceAtMost(1.0) + if (iat > 9.75) 0.0156 * (iat - 9.75) / 10.125 else 0.0
                val map = 1013.0 + 547.0 * sqrt(293.15 / (iat + 273.15)) * exp(boostPerC * (minOf(iat, 20.25) - 20.25))
                val load = (map - 50.0) * KFURL_5000 * 273.0 / (air + 273.0) * fwftbrta * exp(perC * (minOf(iat, 20.25) - 20.25))
                pull(5000.0, iat, n = 12, load = load * (1 + scatter * if (log % 2 == 0) 1 else -1), map = map)
            }
        }

    /** KFURL at 5000 rpm: `xxd` and 0.0000152588 x X. */
    private const val KFURL_5000 = 0.101

    fun rows(logs: List<List<EngineLogSample>>, tune: String = "tune"): List<IntakeTempRow> =
        logs.flatMapIndexed { i, samples -> samples.map { IntakeTempRow(tune, "$i.csv", it) } }

    /** [samples] as ME7Logger writes them, [without] some of its channels. */
    fun csv(file: File, samples: List<EngineLogSample>, vararg without: String): File {
        val channels = listOf<Pair<String, (EngineLogSample) -> Double>>(
            "nmot" to { it.rpm }, "rl_w" to { it.actualLoadPct }, "tans" to { it.iatC }, "tmot" to { it.coolantC }, "pvdks_w" to { it.actualMapMbar },
            "pssol_w" to { it.requestedMapMbar }, "pus_w" to { it.baroMbar }, "ldtvm" to { it.wgdcPct }, "wped_w" to { it.pedalPct }, "wdkba" to { it.throttlePct },
            "ti_b1" to { it.injectionTimeMs }, "dwkrz_0" to { 0.0 }, "dwkrz_1" to { -it.maxKnockRetardDeg }
        ).filter { (name, value) -> without.none { name.startsWith(it) } && samples.all { value(it).isFinite() } }
        val lines = samples.map { s -> (listOf("%.3f".format(Locale.ROOT, s.timeSec)) + channels.map { "%.4f".format(Locale.ROOT, it.second(s)) }).joinToString(",") }
        file.parentFile.mkdirs()
        file.writeText((listOf("TimeStamp," + channels.joinToString(",") { it.first }) + lines).joinToString("\n"))
        return file
    }

    /** [xdf] with KFTARX's engine speeds at 0x1BDB6, KFURL's: ten rising ones, so the byte pair in front is not KFTARX's count of 8. */
    fun kftarxElsewhere(xdf: File, to: File): File = to.apply {
        val text = xdf.readText(Charsets.ISO_8859_1)
        val table = Regex("<XDFTABLE(?:(?!</XDFTABLE>).)*<title>KFTARX</title>.*?</XDFTABLE>", RegexOption.DOT_MATCHES_ALL).findAll(text).single().value
        check("0x12AB6" in table) { "$xdf has KFTARX's engine speeds elsewhere" }
        writeText(text.replace(table, table.replace("0x12AB6", "0x1BDB6")), Charsets.ISO_8859_1)
    }
}

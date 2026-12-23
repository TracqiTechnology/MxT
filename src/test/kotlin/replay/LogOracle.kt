package replay

import java.io.File
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * What a session's logs ask of the boost and throttle maps, worked out from the CSV text and the BIN's bytes by the
 * rules of Bosch's Funktionsrahmen. The rules and their sources are written out in [LdrpidW4], [OptimizerW9] and
 * [ThrottleW10], which hold hand-derived tables for a few BINs; this works for every BIN. No code here is MxT's.
 * [pressureUnit] is what the BIN calls one logged hPa: 0.5 where it counts in halves for a bigger sensor.
 */
class LogOracle(private val proof: TuneProof, logs: List<File>, private val pressureUnit: Double) {

    /** One full-throttle row: engine speed, pressure before the throttle, ambient, the two duties and the requested boost over ambient. */
    private class Row(val rpm: Double, val pressure: Double, val ambient: Double, val duty: Double?, val steadyDuty: Double?, val request: Double?,
        val load: Double?, val askedLoad: Double?, val askedPressure: Double?, val intake: Double?)

    private val med17 = proof.pair.platform == "MED17"
    private val who = "${proof.pair} ${proof.tune.word}"

    private val rows: List<Row> = logs.flatMap { log ->
        val lines = log.readLines(Charsets.ISO_8859_1)
        fun column(cells: List<String>, signal: String) = cells.indexOfFirst { it.trim() == signal || "($signal)" in it }
        val throttle = "wdkba"
        val header = lines.indexOfFirst { column(it.split(','), throttle) >= 0 && column(it.split(','), if (med17) "nmot_w" else "nmot") >= 0 }
        if (header < 0) return@flatMap emptyList()
        val at = (if (med17) listOf(throttle, "nmot_w", "pvdg1_w", "pu_w", "ldtvm_w", "tvldste_w", "pvds_w") else listOf(throttle, "nmot", "pvdks_w", "pus_w", "ldtvm", "ldtvm", "pssol_w"))
            .map { column(lines[header].split(','), it) }
        val more = listOf("rl", "rl_w", "rlsol_w", if (med17) "pvds_w" else "pssol_w", "tans").map { column(lines[header].split(','), it) }
        val direct = if (med17) -1 else column(lines[header].split(','), "plsolr_w")
        lines.drop(header + 1).mapNotNull { line ->
            val cells = line.split(',')
            fun value(i: Int) = if (i < 0) null else cells.getOrNull(i)?.trim()?.toDoubleOrNull()
            val v = at.map(::value)
            if ((v[0] ?: 0.0) < 80 || v[1] == null || v[2] == null || v[3] == null) null
            else Row(v[1]!!, v[2]!! * pressureUnit, v[3]!! * pressureUnit, v[4], v[5], (value(direct) ?: v[6]?.let { it - v[3]!! })?.let { it * pressureUnit },
                value(more[0]) ?: value(more[1]), value(more[2]), value(more[3])?.let { it * pressureUnit }, value(more[4]))
        }
    }

    /** Index of the breakpoint nearest to [value]; a tie goes to the upper one, and a breakpoint that is there several times counts as its first. */
    private fun nearest(axis: List<Double>, value: Double): Int = axis.indexOf(axis.minWith(compareBy({ abs(it - value) }, { -it })))

    /** Rows by engine speed, columns by the other axis, whichever way round the BIN stores the table. */
    private class Upright(t: RawXdf.Table, bin: ByteArray) {
        val z = t.z.values(bin).let { v -> if (t.speedAxis(bin) === t.x) List(v[0].size) { c -> List(v.size) { r -> v[r][c] } } else v }
        val rpm = t.speedAxis(bin).values(bin).flatten()
        val x = t.otherAxis(bin).values(bin).flatten()
        val count = t.z.oneCount(bin)
        val xCount = t.otherAxis(bin).oneCount(bin)
    }

    /** Mean boost over ambient (hPa) of the logged rows nearest to each engine speed and controller duty. */
    private fun measured(rpm: List<Double>, duty: List<Double>): Map<Pair<Int, Int>, Double> =
        rows.filter { it.duty != null && it.pressure > it.ambient }.groupBy({ nearest(rpm, it.rpm) to nearest(duty, it.duty!!) }, { it.pressure - it.ambient }).mapValues { it.value.average() }

    /** The speeds LDRPID can linearize: at least two measured duties, and more duty always gave more boost. */
    private fun rising(cells: Map<Pair<Int, Int>, Double>, row: Int): Boolean =
        cells.filterKeys { it.first == row }.toSortedMap(compareBy { it.second }).values.toList().let { m -> m.size >= 2 && m.zipWithNext().all { (a, b) -> b > a } }

    private fun List<List<String>>.numbers() = map { row -> row.map { it.replace(",", "").toDouble() } }

    /** "Boost tables" on screen (psi) against the logs: each measured cell is the mean of its logged rows. Returns the speeds with a rising curve. */
    fun boostTable(drl: RawXdf.Table, bin: ByteArray, shown: List<List<String>>): List<Int> {
        val t = Upright(drl, bin); val cells = measured(t.rpm, t.x); val screen = shown.numbers()
        assertTrue(cells.isNotEmpty(), "$who: the logs hold no boosted full-throttle row")
        for ((cell, hpa) in cells) {
            val (r, c) = cell
            assertEquals(hpa * PSI, screen[r][c], 0.0051 + hpa * PSI * 1e-4, "$who: boost at ${t.rpm[r]} rpm and ${t.x[c]} % duty: the logs' mean")
        }
        return t.rpm.indices.filter { rising(cells, it) }
    }

    /**
     * KFLDRL makes the duty the controller asks for give a straight line of boost: at each duty breakpoint it holds the
     * duty that gave the line's boost in the logs. A speed whose boost did not rise with duty keeps the BIN's row.
     */
    fun linearized(drl: RawXdf.Table, before: ByteArray, after: ByteArray, shown: List<List<String>>, usable: List<Int>) {
        val old = Upright(drl, before); val new = Upright(drl, after); val curve = shown.numbers()
        val logged = measured(old.rpm, old.x).keys.map { it.first }.toSet()
        for (r in new.z.indices) {
            if (r !in usable) {
                if (r in logged) assertEquals(old.z[r], new.z[r], "$who: KFLDRL at ${old.rpm[r]} rpm, where boost does not rise with duty, stays the BIN's")
                continue
            }
            val line = { duty: Double -> curve[r].first() + (curve[r].last() - curve[r].first()) * (duty - old.x.first()) / (old.x.last() - old.x.first()) }
            for (c in new.x.indices) {
                val got = at(old.x, curve[r], new.z[r][c])
                val slope = curve[r].zipWithNext().zip(old.x.zipWithNext()).filter { (_, d) -> d.second > d.first }.maxOf { (p, d) -> abs(p.second - p.first) / (d.second - d.first) }
                // MxT bends the curve between two measured duties, this reads it straight: at most a fifth of that step apart.
                val i = old.x.indexOfLast { it <= new.z[r][c] }.coerceIn(0, old.x.size - 2)
                if (abs(got - line(new.x[c])) > 0.03 + slope * new.count * 1.01 + abs(curve[r][i + 1] - curve[r][i]) * 0.2) fail("$who: KFLDRL at ${new.rpm[r]} rpm, ${new.x[c]} %: ${new.z[r][c]} % duty gave $got psi in the logs, the straight line has ${line(new.x[c])}")
            }
        }
    }

    /** KFLDIMX holds the duty that gives its breakpoint's boost on that straight line; other speeds keep the BIN's curve, read at the new breakpoints. */
    fun limited(imx: RawXdf.Table, drl: RawXdf.Table, before: ByteArray, after: ByteArray, shown: List<List<String>>, usable: List<Int>) {
        val old = Upright(imx, before); val new = Upright(imx, after); val duty = Upright(drl, before).x; val curve = shown.numbers()
        val logged = measured(old.rpm, duty).keys.map { it.first }.toSet()
        var checked = 0
        for (r in new.z.indices) for (c in new.x.indices) {
            val x = new.x[c]
            if (r in usable) {
                val low = curve[r].first() / PSI; val high = curve[r].last() / PSI
                if (x <= low || x >= high) continue
                val want = duty.last() * (x - low) / (high - low)
                assertEquals(want, new.z[r][c], new.count * 1.01 + duty.last() * (1.4 + new.xCount) / (high - low), "$who: KFLDIMX at ${new.rpm[r]} rpm and $x hPa on the straight line")
                checked++
            } else if (r in logged) {
                val want = at(old.x, old.z[r], x)
                val slack = listOf(-new.xCount, new.xCount).maxOf { abs(at(old.x, old.z[r], x + it) - want) }
                assertEquals(want, new.z[r][c], new.count * 1.01 + slack + 1e-9, "$who: KFLDIMX at ${new.rpm[r]} rpm and $x hPa keeps the BIN's curve")
                checked++
            }
        }
        assertTrue(checked > 0, "$who: no KFLDIMX cell could be checked against the logs")
    }

    /**
     * The Optimizer's KFLDIMX: where the logs held a boost request steadily, the highest duty that held it plus 8 %,
     * its margin on screen. With [throughKfldrl] that is the controller's own duty, which KFLDRL turns into the logged
     * one. Returns how many cells the logs reach.
     */
    fun steadyDuty(imx: RawXdf.Table, drl: RawXdf.Table, before: ByteArray, after: ByteArray, throughKfldrl: Boolean): Int {
        val new = Upright(imx, after); val old = Upright(imx, before); val line = Upright(drl, before)
        val held = rows.filter { it.steadyDuty != null && it.request != null && abs(it.request - (it.pressure - it.ambient)) <= 50 * pressureUnit && it.pressure > it.ambient }
        var checked = 0
        for ((cell, samples) in held.groupBy { nearest(old.rpm, it.rpm) to nearest(old.x, it.request!!) }) {
            val (r, c) = cell
            val asked = samples.map { s ->
                val row = line.z[nearest(line.rpm, s.rpm)]
                if (!throughKfldrl) s.steadyDuty!! else back(row, line.x, s.steadyDuty!!)
            }
            if (asked.any { it.isNaN() }) continue
            val want = minOf(asked.max() * 1.08, 100.0)
            // The ECU reads the first of equal breakpoints below them and the last above: the duty belongs in every one.
            for (same in new.x.indices) if (new.x[same] == new.x[c]) {
                assertEquals(want, new.z[r][same], 0.02 + new.count, "$who: the Optimizer's KFLDIMX at ${new.rpm[r]} rpm and ${new.x[c]} hPa (column $same), from ${samples.size} steady rows")
            }
            checked++
        }
        // MED9's logs name these signals differently.
        assertTrue(checked > 0 || proof.pair.platform == "MED9", "$who: the logs reach no KFLDIMX cell, but the Optimizer changed the map")
        return checked
    }

    /**
     * KFMIOP: where full-throttle rows at 3500 rpm or more ask for under 95 % of the [target] load, torque holds them back.
     * Their speed's row is raised by target over what they ask on average, 30 % at most. A row that would pass the largest
     * value the map can store stays, and so does every other.
     */
    fun raisedTorque(iop: RawXdf.Table, before: ByteArray, after: ByteArray, target: Double) {
        val old = Upright(iop, before); val new = Upright(iop, after)
        for ((r, speed) in old.rpm.withIndex()) {
            val held = rows.filter { it.askedLoad != null && abs(it.rpm - speed) < 250 && it.rpm >= 3500 && it.askedLoad < target * 0.95 }.map { it.askedLoad!! }
            val asked = if (held.isEmpty()) 1.0 else minOf(1.30, target / held.average())
            val factor = if (asked <= 1.005 || old.z[r].max() * asked > iop.z.largest()) 1.0 else asked
            for (c in old.x.indices) assertEquals(old.z[r][c] * factor, new.z[r][c], old.count * 1.01 + old.z[r][c] * 1e-3, "$who: the Optimizer's KFMIOP at $speed rpm and ${old.x[c]} % load, from ${held.size} held-back rows")
        }
    }

    /**
     * KFPBRK corrects the filling model: rl = (1.016 * KFPBRK * pvdks - 70 * pu / 1013) * KFURL * ftbr, with
     * ftbr = 273 / (273 + T) * (tans + 673.425) / 731.334 and T = tans + 0.02 * (96 - tans) (BGSRM; see [OptimizerChain]).
     * A speed's row moves by the logged load over the model's, averaged over the rows within 200 rpm whose pressure is
     * within 30 hPa of the requested one. A [halved] BIN's KFURL is per half hPa in the ECU's own scale, 0.3 / 65536 a
     * count, and per logged hPa in a definition's smaller one.
     */
    fun filling(brk: RawXdf.Table, url: RawXdf.Table, before: ByteArray, after: ByteArray, halved: Boolean) {
        val old = Upright(brk, before); val new = Upright(brk, after)
        val unit = (if (halved && url.z.oneCount(before) > 4e-6) 0.5 else 1.0) / pressureUnit
        val slope = Upright(url, before)
        fun brakeAt(rpm: Double, load: Double) = at(old.rpm, old.z.map { at(old.x, it, load) }, rpm)
        fun model(row: Row): Double {
            val tans = row.intake ?: 20.0
            val warm = 273 / (273 + tans + 0.02 * (96 - tans)) * (tans + 673.425) / 731.334
            fun load(brake: Double) = (1.016 * brake * row.pressure - 70 * row.ambient / 1013) * unit * at(slope.rpm, slope.z.map { it[0] }, row.rpm) * warm
            return load(brakeAt(row.rpm, load(1.016)))
        }
        var checked = 0
        for ((r, speed) in old.rpm.withIndex()) {
            val near = rows.filter { it.load != null && it.load > 0 && it.askedPressure != null && abs(it.rpm - speed) < 200 && abs(it.pressure - it.askedPressure) <= 30 * pressureUnit }
            val want = if (near.isEmpty()) 1.0 else near.map { it.load!! / model(it) }.average()
            val got = new.z[r].sum() / old.z[r].sum()
            assertEquals(want, got, 0.002 * want, "$who: the Optimizer's KFPBRK at $speed rpm, from ${near.size} logged rows")
            for (c in old.x.indices) assertEquals(old.z[r][c] * got, new.z[r][c], old.count * 2.01, "$who: the Optimizer's KFPBRK at $speed rpm: every load by one factor")
            if (near.isNotEmpty()) checked++
        }
        assertTrue(checked > 0, "$who: the logs reach no KFPBRK row, but the Optimizer changed the map")
    }

    /**
     * KFVPDKSD opens the throttle fully only above the pressure ratio the turbo reaches at that speed: at or below the
     * median ratio of the logs every cell throttles, above the highest one it is open.
     */
    fun throttled(sd: RawXdf.Table, after: ByteArray) {
        val t = Upright(sd, after); val open = t.z.flatten().max()
        var checked = 0
        for ((r, samples) in rows.groupBy { nearest(t.rpm, it.rpm) }) {
            val ratios = samples.map { it.pressure / it.ambient }.sorted()
            for (c in t.x.indices) {
                if (c > 0 && t.x[c] <= ratios[ratios.size / 2] || c == 0) assertTrue(t.z[r][c] < open * 0.96, "$who: KFVPDKSD at ${t.rpm[r]} rpm throttles below a ratio of ${t.x[c]}, which the logs reach")
                else if (t.x[c] > ratios.last() + t.xCount) assertEquals(open, t.z[r][c], open * 1e-3, "$who: KFVPDKSD at ${t.rpm[r]} rpm is open above every ratio in the logs")
                else continue
                checked++
            }
        }
        assertTrue(checked > 0, "$who: no KFVPDKSD cell could be checked against the logs")
    }

    companion object {
        /** 1 hPa in psi, as the boost tables show it. */
        const val PSI = 0.0145038

        /** The controller duty that KFLDRL's [row] turns into [duty]; NaN where the row falls, or holds that value over a stretch, so that no single one does. */
        private fun back(row: List<Double>, x: List<Double>, duty: Double): Double =
            if (row.zipWithNext().any { (a, b) -> b < a } || row.count { it == duty } > 1 || duty >= row.last() && row.count { it == row.last() } > 1 || duty <= row.first() && row.count { it == row.first() } > 1) Double.NaN else at(row, x, duty)

        fun at(xs: List<Double>, ys: List<Double>, x: Double): Double {
            if (x <= xs.first()) return ys.first()
            if (x >= xs.last()) return ys.last()
            val i = xs.indexOfLast { it <= x }
            return ys[i] + (ys[i + 1] - ys[i]) * (x - xs[i]) / (xs[i + 1] - xs[i])
        }

        /**
         * WDKUGDN: the throttle angle above which the plate no longer throttles (pressure ratio 0.95), from the engine's
         * own filling model at 1013 hPa and 0 °C: rl = KFURL (0.95 x 1013 - KFPRG), msn = rl KUMSRL n / KLAF(0.95),
         * angle = KFWDKMSN(n, msn). Derivation and line numbers: derive_wdkugdn_161.py.
         */
        fun unthrottledAngle(xdf: RawXdf, bin: ByteArray, wdkugdn: RawXdf.Table, url: RawXdf.Table, prg: RawXdf.Table): List<Double> {
            fun map(name: String) = xdf.tables.first { it.name == name }
            fun firstCam(t: RawXdf.Table, rpm: Double) = Upright(t, bin).let { u -> at(u.rpm, u.z.map { it.first() }, rpm) }
            val klaf = xdf.tables.firstOrNull { it.name == "KLAF" }?.z?.values(bin)?.flatten()?.get(450) ?: 0.4493
            val kumsrl = xdf.tables.filter { it.name == "KUMSRL" }.minOf { it.z.values(bin)[0][0] }
            val desired = map("KFWDKMSN") // columns: engine speed, rows: air mass
            val rpm = desired.x!!.values(bin).flatten(); val mass = desired.y!!.values(bin).flatten(); val angle = desired.z.values(bin)
            return listOfNotNull(wdkugdn.x, wdkugdn.y).first { it.values(bin).flatten().size == wdkugdn.z.values(bin).flatten().size }.values(bin).flatten().map { n ->
                val msn = firstCam(url, n) * (0.95 * 1013 - firstCam(prg, n)) * kumsrl * n / klaf
                at(mass, angle.map { row -> at(rpm, row, n) }, msn)
            }
        }
    }
}

package replay

import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * What a session's logs ask of the boost and throttle maps, worked out from the CSV text and the BIN's bytes by the
 * rules of Bosch's Funktionsrahmen. The rules and their sources are written out in [LdrpidW4], [OptimizerW9] and
 * [ThrottleW10], which hold hand-derived tables for a few BINs; this works for every BIN. No code here is MxT's.
 * [pressureUnit] is what the BIN calls one logged hPa: 0.5 where it counts in halves for a bigger sensor, 1 again
 * where the definition shows those halves doubled.
 */
class LogOracle(private val proof: TuneProof, private val logs: List<File>, private val pressureUnit: Double) {

    /** One full-throttle row: engine speed, pressure before the throttle, ambient, the two duties and the requested boost over ambient. */
    private class Row(val rpm: Double, val pressure: Double, val ambient: Double, val duty: Double?, val steadyDuty: Double?, val request: Double?,
        /** rl, a byte in steps of 0.75 %, and the word of it, which VE Model reads: rl_w where it is logged. */
        val load: Double?, val fineLoad: Double?, val askedLoad: Double?, val askedPressure: Double?, val intake: Double?,
        /** ME7 only: the boost controller's own setpoint (plsol_w, else plsol) and plsolr_w where it is logged. */
        val setpoint: Double?, val loggedRequest: Double?,
        /** MED17 only: the gear, and the map switch slot the row ran with the fuel its log held. */
        val gear: Double?, val slot: Pair<String, Int>?,
        /** What the ECU's corrections of KFLDIMX read: coolant, battery voltage, ldimxr_w and ldimxrk_w, and MED17's base boost plgru_w. */
        val coolant: Double?, val battery: Double?, val limit: Double?, val learnedLimit: Double?, val baseBoost: Double?)

    private val med17 = proof.pair.platform == "MED17"
    private val who = "${proof.pair} ${proof.tune.word}"

    /** A BIN whose pressures are halved so that a sensor beyond 2560 hPa fits. */
    private val halved = "5120" in proof.pair.toString()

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
        val plsol = listOf("plsol_w", "plsol").map { column(lines[header].split(','), it) }.firstOrNull { it >= 0 } ?: -1
        // MED17 logs ldtvm_w and, one sample later, tvldste_w: the duty of both pages is ldtvm_w, and tvldste_w
        // only for a log without the column. A row with a blank ldtvm_w has no duty.
        val duties = if (at[4] < 0) listOf(5, 5) else listOf(4, 4)
        val corrections = listOf(listOf("tmot"), listOf("ubsq", "wub", "ub"), listOf("ldimxr_w"), listOf("ldimxrk_w"), listOf("plgru_w", "plgru"))
            .map { names -> names.map { column(lines[header].split(','), it) }.firstOrNull { it >= 0 } ?: -1 }
        val torqueColumns = listOf("gangi", "mapswitch", "ethanolpercent").map { if (med17) column(lines[header].split(','), it) else -1 }
        // MED17's bank is chosen by the fuel of the whole log: Ethanol where its median content is 50 % or more.
        val ethanol = lines.drop(header + 1).mapNotNull { it.split(',').getOrNull(torqueColumns[2])?.trim()?.toDoubleOrNull() }.sorted()
        val bank = if (ethanol.isNotEmpty() && ethanol[ethanol.size / 2] >= 50) "Ethanol" else "Gasoline"
        lines.drop(header + 1).mapNotNull { line ->
            val cells = line.split(',')
            fun value(i: Int) = if (i < 0) null else cells.getOrNull(i)?.trim()?.toDoubleOrNull()
            val v = at.map(::value)
            if ((v[0] ?: 0.0) < 80 || v[1] == null || v[2] == null || v[3] == null) null
            else Row(v[1]!!, v[2]!! * pressureUnit, v[3]!! * pressureUnit, v[duties[0]], v[duties[1]], (value(direct) ?: v[6]?.let { it - v[3]!! })?.let { it * pressureUnit },
                value(more[0]) ?: value(more[1]), value(more[1]) ?: value(more[0]), value(more[2]), value(more[3])?.let { it * pressureUnit }, value(more[4]),
                value(plsol)?.let { it * pressureUnit }, value(direct)?.let { it * pressureUnit },
                value(torqueColumns[0]), value(torqueColumns[1])?.let { bank to it.toInt() },
                value(corrections[0]), value(corrections[1]), value(corrections[2]), value(corrections[3]), value(corrections[4])?.let { it * pressureUnit })
        }
    }

    fun med17PullConditions(): List<Triple<Double, Int, Double?>> = rows
        .filter { it.rpm.isFinite() && it.rpm > 0.0 }
        .map { Triple(it.rpm, it.gear?.toInt()?.takeIf { gear -> gear in 1..7 } ?: 3, it.intake) }
        .distinctBy { (rpm, gear, iat) -> Triple((rpm / 50).toInt(), gear, iat?.div(5)?.toInt()) }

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

    /** The cells of a table on screen; an empty one is NaN. */
    private fun List<List<String>>.numbers() = map { row -> row.map { if (it.isBlank()) Double.NaN else it.replace(",", "").toDouble() } }

    /** The columns the screen shows a boost in: from the lowest duty logged at this speed to the highest. */
    private fun span(curve: List<Double>): IntRange = curve.indexOfFirst { !it.isNaN() }..curve.indexOfLast { !it.isNaN() }

    /**
     * What the ECU adds to KFLDIMX on this logged row before KFLDRL (ME7 LDRPID, me7-raw.txt l.143589-143659; MED17.1.62 fig. 558,
     * l.108479-108559), in % of controller duty: ldimxr_w less the KFLDIMX of the [stock] file that ran the log, where the row has both. Without
     * them KFLDIOPU at the ambient pressure, LDIATA at the intake temperature, KFLDIWL's warm cell and KFLDIBS at the battery voltage
     * of [bin]. KFLDIOPU goes only with a warm KFLDIWL where the file has one, and alone only where it is 0 at sea level: MED17's two cancel out in a warm
     * engine. What the ECU has learned (ldimxrk_w - ldimxr_w) comes on top.
     */
    private fun added(row: Row, bin: ByteArray, stock: ByteArray, imx: RawXdf.Table): Double {
        val learned = if (row.limit != null && row.learnedLimit != null) row.learnedLimit - row.limit else 0.0
        // CWLDIMX over 0 makes KFLDIMX read the request over base boost, not over ambient.
        val overBase = correction("CWLDIMX")?.let { it.z.values(bin)[0][0] > 0 } == true
        val asked = when {
            row.loggedRequest != null -> row.loggedRequest
            overBase -> if (row.askedPressure != null && row.baseBoost != null) row.askedPressure - row.baseBoost else null
            else -> (if (med17) row.askedPressure else row.setpoint)?.let { it - row.ambient }
        }
        if (row.limit != null && asked != null) return row.limit - imx.at(stock, asked, row.rpm) + learned
        val altitude = correction("KFLDIOPU")?.let { Upright(it, bin) }
        val warmUp = correction("KFLDIWL")
        val ambient = row.ambient / pressureUnit
        // The 551M's definitions list this axis at 1/2 of the pressure.
        fun offset() = altitude!!.let { t -> at(t.rpm, t.z.map { at(t.x, it, if (t.x.max() < 650) ambient / 2 else ambient) }, row.rpm) }
        val air = when {
            altitude == null -> 0.0
            warmUp != null -> {
                val start = warmUp.y!!.values(bin).flatten(); val mass = warmUp.x!!.values(bin).flatten()
                if (row.coolant == null || row.coolant < minOf(70.0, start.max())) 0.0
                else offset() + warmUp.z.values(bin)[start.indexOf(start.max())][mass.indexOf(mass.max())]
            }
            altitude.z.all { abs(it[altitude.x.indexOf(altitude.x.max())]) <= 0.5 } -> offset()
            else -> 0.0
        }
        val intake = if (row.intake == null) 0.0 else correction("LDIATA")?.let { t ->
            at(listOfNotNull(t.x, t.y).first { it.address != null && it.rows * it.cols > 1 }.values(bin).flatten(), t.z.values(bin).flatten(), row.intake)
        } ?: 0.0
        val battery = if (row.battery == null) 0.0 else correction("KFLDIBS")?.let { t ->
            val volts = t.x!!.values(bin).flatten() // in mV
            at(t.y!!.values(bin).flatten(), t.z.values(bin).map { at(volts, it, if (volts.max() > 100 && row.battery < 100) row.battery * 1000 else row.battery) }, row.rpm)
        } ?: 0.0
        return air + intake + battery + learned
    }

    /** The map or codeword of this Bosch name: ME7's definitions title it so, MED17's descriptions begin with it. */
    private fun correction(symbol: String): RawXdf.Table? =
        proof.xdf.tables.firstOrNull { (it.name == symbol || it.symbol == symbol) && (symbol == "CWLDIMX" || it.z.rows * it.z.cols > 1) }

    /** "Boost tables" on screen (psi) against the logs: each measured cell is the mean of its logged rows. Returns the speeds with a rising curve. */
    fun boostTable(drl: RawXdf.Table, bin: ByteArray, shown: List<List<String>>): List<Int> {
        val t = Upright(drl, bin); val cells = measured(t.rpm, t.x); val screen = shown.numbers()
        assertTrue(cells.isNotEmpty(), "$who: the logs hold no boosted full-throttle row")
        for ((cell, hpa) in cells) {
            val (r, c) = cell
            val physicalPsi = hpa / pressureUnit * PSI
            assertEquals(physicalPsi, screen[r][c], 0.0051 + physicalPsi * 1e-4, "$who: boost at ${t.rpm[r]} rpm and ${t.x[c]} % duty: the logs' mean")
        }
        for ((r, columns) in cells.keys.groupBy({ it.first }, { it.second })) for (c in t.x.indices) if (c < columns.min() || c > columns.max())
            assertTrue(screen[r][c].isNaN(), "$who: boost at ${t.rpm[r]} rpm and ${t.x[c]} % duty, which these logs do not reach, shows ${screen[r][c]}")
        return t.rpm.indices.filter { rising(cells, it) }
    }

    /**
     * KFLDRL makes the duty the controller asks for give a straight line of boost: at each duty breakpoint it holds the
     * duty that gave the line's boost in the logs. The line runs from the lowest duty logged to the highest; outside it KFLDRL gives
     * the duty it is asked for. A speed whose boost did not rise with duty keeps the BIN's row.
     */
    fun linearized(drl: RawXdf.Table, before: ByteArray, after: ByteArray, shown: List<List<String>>, usable: List<Int>) {
        val old = Upright(drl, before); val new = Upright(drl, after); val curve = shown.numbers()
        val logged = measured(old.rpm, old.x).keys.map { it.first }.toSet()
        for (r in new.z.indices) {
            if (r !in usable) {
                if (r in logged) assertEquals(old.z[r], new.z[r], "$who: KFLDRL at ${old.rpm[r]} rpm, where boost does not rise with duty, stays the BIN's")
                continue
            }
            val logs = span(curve[r]); val x = old.x.slice(logs); val y = curve[r].slice(logs)
            val line = { duty: Double -> y.first() + (y.last() - y.first()) * (duty - x.first()) / (x.last() - x.first()) }
            for (c in new.x.indices) {
                if (c !in logs) {
                    assertEquals(new.x[c], new.z[r][c], new.count * 1.01, "$who: KFLDRL at ${new.rpm[r]} rpm and ${new.x[c]} %, which these logs do not reach, gives the duty it is asked for")
                    continue
                }
                val got = at(x, y, new.z[r][c])
                val slope = y.zipWithNext().zip(x.zipWithNext()).filter { (_, d) -> d.second > d.first }.maxOf { (p, d) -> abs(p.second - p.first) / (d.second - d.first) }
                // MxT bends the curve between two measured duties, this reads it straight: at most a fifth of that step apart.
                val i = x.indexOfLast { it <= new.z[r][c] }.coerceIn(0, x.size - 2)
                if (abs(got - line(new.x[c])) > 0.03 + slope * new.count * 1.01 + abs(y[i + 1] - y[i]) * 0.2) fail("$who: KFLDRL at ${new.rpm[r]} rpm, ${new.x[c]} %: ${new.z[r][c]} % duty gave $got psi in the logs, the straight line has ${line(new.x[c])}")
            }
        }
    }

    /**
     * KFLDIMX holds the duty that gives its breakpoint's boost on that straight line, less what the ECU adds to KFLDIMX itself at this speed in the
     * logs: [added]. Above the line it holds the line's end; below, the file's duty read there, at most the line's start. Other
     * speeds keep the BIN's curve, read at the new breakpoints. [stock] is the file the logs were recorded with.
     */
    fun limited(imx: RawXdf.Table, drl: RawXdf.Table, before: ByteArray, after: ByteArray, stock: ByteArray, shown: List<List<String>>, usable: List<Int>) {
        val old = Upright(imx, before); val new = Upright(imx, after); val duty = Upright(drl, before).x; val curve = shown.numbers()
        val corrections = rows.filter { it.duty != null && it.pressure > it.ambient }.groupBy({ nearest(old.rpm, it.rpm) }, { added(it, before, stock, imx) }).mapValues { it.value.average() }
        val logged = measured(old.rpm, duty).keys.map { it.first }.toSet()
        var checked = 0
        for (r in new.z.indices) for (c in new.x.indices) {
            val x = new.x[c]
            if (r in usable) {
                val logs = span(curve[r])
                val low = curve[r][logs.first] / PSI * pressureUnit
                val high = curve[r][logs.last] / PSI * pressureUnit
                fun net(asked: Double) = (asked - corrections.getValue(r)).coerceIn(0.0, 100.0)
                val slope = (duty[logs.last] - duty[logs.first]) / (high - low)
                // The screen's boost has two decimals of a psi, 0.7 hPa: a breakpoint that close to the line's start can be on either side of it.
                if (abs(x - low) <= 1.4 + new.xCount) continue
                if (x < low) {
                    val file = if (new.x == old.x) old.z[r][c] else at(old.x, old.z[r], x)
                    val slack = if (new.x == old.x) 0.0 else listOf(-new.xCount, new.xCount).maxOf { abs(at(old.x, old.z[r], x + it) - file) }
                    assertEquals(minOf(file, net(duty[logs.first])), new.z[r][c], new.count * 1.01 + slack + 0.001, "$who: KFLDIMX at ${new.rpm[r]} rpm and $x hPa, below the logged boost: the file's, at most the line's start")
                } else {
                    val want = net(minOf(duty[logs.first] + slope * (x - low), duty[logs.last]))
                    assertEquals(want, new.z[r][c], new.count * 1.01 + slope * (1.4 + new.xCount), "$who: KFLDIMX at ${new.rpm[r]} rpm and $x hPa on the straight line, less the ${corrections[r]} % the ECU adds")
                }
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

    /** The rows on which boost was within 50 hPa of the request: what the duty that holds a request is read from. */
    private val steady by lazy { rows.filter { it.steadyDuty != null && it.request != null && abs(it.request - (it.pressure - it.ambient)) <= 50 * pressureUnit && it.pressure > it.ambient } }

    /**
     * Whether the logs say what duty [asked] mbar of boost takes at this speed: they held a request that low, or more duty gave more boost from there up.
     * Where they do not, KFLDIMX keeps the file's duty, and fitting cannot bring boost to its target.
     */
    fun reaches(imx: RawXdf.Table, drl: RawXdf.Table, bin: ByteArray, rpm: Double, asked: Double): Boolean {
        val speeds = Upright(imx, bin).rpm; val r = nearest(speeds, rpm)
        val cells = measured(speeds, Upright(drl, bin).x)
        return steady.any { nearest(speeds, it.rpm) == r && it.request!! <= (asked + 50) * pressureUnit } ||
            rising(cells, r) && cells.filterKeys { it.first == r }.values.min() <= asked * pressureUnit
    }

    /**
     * Signal Chain's KFLDIMX: where the logs held a boost request steadily, the highest duty that held it plus 8 %,
     * its margin on screen. With [throughKfldrl] that is the controller's own duty, which KFLDRL turns into the logged
     * one. What the ECU adds to KFLDIMX itself comes off each row first: [added]. [stock] is the file the logs were recorded with. Returns how many cells the
     * logs reach.
     */
    fun steadyDuty(imx: RawXdf.Table, drl: RawXdf.Table, before: ByteArray, after: ByteArray, stock: ByteArray, throughKfldrl: Boolean): Int {
        val new = Upright(imx, after); val old = Upright(imx, before); val line = Upright(drl, before)
        var checked = 0
        for ((cell, samples) in steady.groupBy { nearest(old.rpm, it.rpm) to nearest(old.x, it.request!!) }) {
            val (r, c) = cell
            val asked = samples.map { s ->
                val row = line.z[nearest(line.rpm, s.rpm)]
                val duty = if (!throughKfldrl) s.steadyDuty!! else back(row, line.x, s.steadyDuty!!)
                if (duty.isNaN()) duty else (duty - added(s, before, stock, imx)).coerceIn(0.0, 100.0)
            }
            if (asked.any { it.isNaN() }) continue
            val want = minOf(asked.max() * 1.08, 100.0)
            // The ECU reads the first of equal breakpoints below them and the last above: the duty belongs in every one.
            for (same in new.x.indices) if (new.x[same] == new.x[c]) {
                assertEquals(want, new.z[r][same], 0.02 + new.count, "$who: Signal Chain's KFLDIMX at ${new.rpm[r]} rpm and ${new.x[c]} hPa (column $same), from ${samples.size} steady rows")
            }
            checked++
        }
        // MED9's logs name these signals differently.
        assertTrue(checked > 0 || proof.pair.platform == "MED9", "$who: the logs reach no KFLDIMX cell, but Signal Chain changed the map")
        return checked
    }

    /** The load a row is meant to reach, and whether torque is what keeps it from a lower ask. */
    private class Target(val row: Row, val load: Double, val torqueHolds: Boolean)

    /**
     * Each full-throttle row's target from the file in [bin], at the row's engine speed. ME7: LDRXN in its % listing.
     * MED17: the lower of the torque request and KFRLXTSRN of the slot the logs ran, with the row's gear and intake
     * temperature; LDRXN only where the file has neither. The torque request is the lowest of KLMDMXNMOT, KFMDRLMXNMOT and
     * the full-pedal share (#643: the last pedal column of AccPed_trqEng1_MAP over MDNORM, where the file has both), turned
     * into load by [irl]. Torque holds a row back only where that load is below 96 % of KFRLXTSRN.
     */
    private fun targets(bin: ByteArray, irl: RawXdf.Table?): List<Target> {
        val wot = rows.filter { it.askedLoad != null && it.load != null && it.askedPressure != null }
        fun named(name: String) = proof.xdf.tables.filter { t ->
            listOf(t.name, t.description).any { it == name || it.startsWith("$name ") || it.startsWith("$name[") || it.endsWith(" $name") || it.endsWith("_$name") }
        }
        fun table(name: String) = named(name).firstOrNull()
        /** A curve over engine speed, whichever axis lists it. */
        fun curve(t: RawXdf.Table): (Double) -> Double {
            val speeds = (if ((t.x?.values(bin)?.flatten()?.size ?: 0) > 1) t.x!! else t.y!!).values(bin).flatten()
            val values = t.z.values(bin).flatten()
            return { rpm -> at(speeds, values, rpm) }
        }
        // Some definitions also list LDRXN in psi or bar: only the listing in % holds loads.
        val limit = (named("LDRXN") + proof.xdf.tables.filter { it.name.startsWith("LDRXN_") })
            .firstOrNull { t -> t.z.values(bin).flatten().max() in 40.0..450.0 }?.let(::curve)
        if (!med17) return wot.mapNotNull { row -> limit?.let { Target(row, it(row.rpm), true) } }

        fun surface(t: RawXdf.Table): (Double, Double) -> Double {
            val u = Upright(t, bin)
            return { rpm, other -> at(u.rpm, u.z.map { at(u.x, it, other) }, rpm) }
        }
        // A row without a gear or an intake temperature is read with the ones usual in the logs.
        val gear = wot.mapNotNull { it.gear }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key?.coerceIn(2.0, 5.0) ?: 3.0
        val intake = wot.mapNotNull { it.intake }.sorted().let { if (it.isEmpty()) 25.0 else it[it.size / 2] }
        val slot = wot.mapNotNull { it.slot }.groupingBy { it }.eachCount().entries
            .maxWithOrNull(compareBy({ it.value }, { it.key.second }))?.key
        val most = table("KLMDMXNMOT")?.let(::curve)
        val byGear = (table("KFMDRLMXNMOT") ?: table("KFMDMAXNMOTS"))?.let(::surface)
        val warm = (slot?.let { table("KFRLXTSRN ${it.first} ${it.second}") } ?: table("KFRLXTSRN"))?.let(::surface)
        val filling = irl?.let(::surface)
        val pedal = table("AccPed_trqEng1_MAP[0]") ?: table("AccPed_trqEng1_MAP")
        val normalization = table("MDNORM")?.z?.values(bin)?.flatten()?.first()?.takeIf { it > 0.0 }
        fun fullPedal(rpm: Double): Double? = if (pedal == null || normalization == null) null
        else (pedal.at(bin, pedal.otherAxis(bin).values(bin).flatten().last(), rpm) / normalization * 100.0).takeIf { it > 0.0 }
        return wot.mapNotNull { row ->
            val limits = listOfNotNull(most?.invoke(row.rpm), byGear?.invoke(row.rpm, row.gear?.takeIf { it in 1.0..7.0 } ?: gear))
                .filter { it in 15.0..120.0 }
            val torque = (limits + listOfNotNull(fullPedal(row.rpm))).minOrNull()
            val byTorque = torque?.let { filling?.invoke(row.rpm, it) }
            val byTemperature = warm?.invoke(row.rpm, row.intake ?: intake)?.takeIf { it in 40.0..450.0 }
            val load = listOfNotNull(byTorque, byTemperature).minOrNull() ?: limit?.invoke(row.rpm) ?: return@mapNotNull null
            val holds = if (byTemperature == null) true else byTorque != null && byTorque < byTemperature * 0.96
            Target(row, load, holds)
        }
    }

    /**
     * KFMIOP: full-throttle rows at 3500 rpm or more that ask for under 95 % of their own target are held back by torque.
     * Their speed's row is raised by the mean of their targets over the mean of what they ask, 30 % at most. A row that
     * would pass the largest value the map can store stays, and so does every other. [shown] is the target the page
     * names: the mean target over the full-throttle rows.
     */
    fun raisedTorque(iop: RawXdf.Table, irl: RawXdf.Table?, before: ByteArray, after: ByteArray, shown: String): Pair<Int, Int> {
        val targets = targets(before, irl)
        assertTrue(targets.isNotEmpty(), "$who: the file names no target for any full-throttle row")
        val mean = targets.map { it.load }.average()
        val written = if (mean == Math.rint(mean)) "%.0f".format(Locale.ROOT, mean) else "%.1f".format(Locale.ROOT, mean)
        assertEquals(written, shown, "$who: the target Signal Chain names, against the file's at each logged row")
        val old = Upright(iop, before); val new = Upright(iop, after)
        for ((r, speed) in old.rpm.withIndex()) {
            val held = targets.filter { it.torqueHolds && abs(it.row.rpm - speed) < 250 && it.row.rpm >= 3500 && it.row.askedLoad!! < it.load * 0.95 }
            val asked = if (held.isEmpty()) 1.0 else minOf(1.30, held.map { it.load }.average() / held.map { it.row.askedLoad!! }.average())
            val factor = if (asked <= 1.005 || old.z[r].max() * asked > iop.z.largest()) 1.0 else asked
            for (c in old.x.indices) assertEquals(old.z[r][c] * factor, new.z[r][c], old.count * 1.01 + old.z[r][c] * 1e-3, "$who: Signal Chain's KFMIOP at $speed rpm and ${old.x[c]} % load, from ${held.size} held-back rows")
        }
        val judged = targets.filter { it.row.rpm >= 3500 }
        return judged.count { it.torqueHolds && it.row.askedLoad!! < it.load * 0.95 } to judged.size
    }

    /**
     * Where Signal Chain raised rows of KFMIOP and left KFMIRL, its inverse: no speed of KFMIRL may read a raised row.
     * KFMIRL's rows are the inverse of KFMIOP at their own speeds, between two rows of it, and a speed past its last
     * row keeps what the file has. Returns the number of raised rows.
     */
    fun leavesRequests(iop: RawXdf.Table, irl: RawXdf.Table, before: ByteArray, after: ByteArray): Int {
        val old = Upright(iop, before); val new = Upright(iop, after)
        val raised = old.rpm.indices.filter { old.z[it] != new.z[it] }
        for (speed in Upright(irl, before).rpm.filter { it >= old.rpm.first() && it <= old.rpm.last() }) {
            val read = old.rpm.indices.filter { r -> old.rpm[r] == speed || speed > old.rpm[r] && r < old.rpm.lastIndex && speed < old.rpm[r + 1] || speed < old.rpm[r] && r > 0 && speed > old.rpm[r - 1] }
            assertTrue(read.none { it in raised }, "$who: Signal Chain raised KFMIOP at ${read.map { old.rpm[it] }} rpm, which KFMIRL reads at $speed rpm, and left KFMIRL")
        }
        return raised.size
    }

    /**
     * KFPBRK corrects the filling model: rl = (KFPBRK * pvdks - KFPRG * pu / 1013) * KFURL * ftbr, with
     * ftbr = 273 / (273 + T) * (tans + 673.425) / 731.334 and T = tans + 0.02 * (96 - tans) (BGSRM; see [OptimizerChain]).
     * A speed's row moves by the logged load over the model's, averaged over the rows within 200 rpm whose pressure is
     * within 30 hPa of the requested one. A [halved] BIN's KFURL is per half hPa in the ECU's own scale, 0.3 / 65536 a
     * count, and per logged hPa in a definition's smaller one, which is half of what a BIN with the stock sensor means.
     * KFURL and KFPRG are written together with KFPBRK, so the model is the one [after] holds: KFPBRK takes what they
     * leave. A row that would move by 2 % or less stays. The ECU counts KFPRG in 1 / 25.6 hPa, a [halved] BIN in half ones,
     * whichever scale the definition shows; without [prg] it is 70 hPa. The three together must read the logs closer.
     */
    fun filling(brk: RawXdf.Table, url: RawXdf.Table, prg: RawXdf.Table?, before: ByteArray, after: ByteArray) {
        val old = Upright(brk, before); val new = Upright(brk, after)
        val ecuScale = url.z.oneCount(before) > 4e-6
        val unit = (if (halved && ecuScale) 0.5 else if (!halved && !ecuScale) 2.0 else 1.0) / pressureUnit
        fun model(row: Row, bin: ByteArray, brake: Upright): Double {
            val slope = Upright(url, bin)
            val residual = prg?.let { t -> Upright(t, bin).let { u -> at(u.rpm, u.z.map { it[0] }, row.rpm) / u.count / 25.6 * (if (halved) 2 else 1) } } ?: 70.0
            val tans = row.intake ?: 20.0
            val warm = 273 / (273 + tans + 0.02 * (96 - tans)) * (tans + 673.425) / 731.334
            fun load(share: Double) = (share * row.pressure - residual * row.ambient / 1013) * unit * at(slope.rpm, slope.z.map { it[0] }, row.rpm) * warm
            return load(load(1.016).let { first -> at(brake.rpm, brake.z.map { at(brake.x, it, first) }, row.rpm) })
        }
        var checked = 0
        for ((r, speed) in old.rpm.withIndex()) {
            val near = rows.filter { it.fineLoad != null && it.fineLoad > 0 && it.askedPressure != null && abs(it.rpm - speed) < 200 && abs(it.pressure - it.askedPressure) <= 30 * pressureUnit }
            val left = if (near.isEmpty()) 1.0 else near.map { it.fineLoad!! / model(it, after, old) }.average()
            val got = new.z[r].sum() / old.z[r].sum()
            // At the edge of the 2 % either is right.
            val want = if (abs(left - 1) <= 0.0205 && abs(got - 1) < 1e-4) got else if (abs(left - 1) < 0.0195) 1.0 else left
            assertEquals(want, got, 0.002 * want, "$who: Signal Chain's KFPBRK at $speed rpm, from ${near.size} logged rows")
            for (c in old.x.indices) assertEquals(old.z[r][c] * got, new.z[r][c], old.count * 2.01, "$who: Signal Chain's KFPBRK at $speed rpm: every load by one factor")
            if (near.isNotEmpty()) checked++
        }
        assertTrue(checked > 0, "$who: the logs reach no KFPBRK row, but Signal Chain changed the map")
        val judged = rows.filter { it.fineLoad != null && it.fineLoad > 0 && it.askedPressure != null && abs(it.pressure - it.askedPressure) <= 30 * pressureUnit }
        fun miss(bin: ByteArray, brake: Upright) = judged.map { (model(it, bin, brake) - it.fineLoad!!).let { d -> d * d } }.average()
        assertTrue(miss(after, new) < miss(before, old), "$who: the filling maps Signal Chain wrote read ${judged.size} logged rows no closer than the file's: ${miss(before, old)} -> ${miss(after, new)}")
    }

    /**
     * KFVPDKSE, the steady map, opens the throttle fully only above the pressure ratio the turbo reaches at that speed: at or below the
     * median ratio of the logs every cell throttles, above the highest one it is open.
     */
    fun throttled(sd: RawXdf.Table, after: ByteArray) {
        val t = Upright(sd, after); val open = t.z.flatten().max()
        var checked = 0
        for ((r, samples) in rows.groupBy { nearest(t.rpm, it.rpm) }) {
            val ratios = samples.map { it.pressure / it.ambient }.sorted()
            for (c in t.x.indices) {
                // The lowest rpm row never reaches PSPVDKUG, whatever the logs hold there.
                if (r == 0 || c == 0 || t.x[c] <= ratios[ratios.size / 2]) assertTrue(t.z[r][c] < open * 0.96, "$who: ${sd.name} at ${t.rpm[r]} rpm throttles below a ratio of ${t.x[c]}, which the logs reach")
                else if (t.x[c] > ratios.last() + t.xCount) assertEquals(open, t.z[r][c], open * 1e-3, "$who: ${sd.name} at ${t.rpm[r]} rpm is open above every ratio in the logs")
                else continue
                checked++
            }
        }
        assertTrue(checked > 0, "$who: no ${sd.name} cell could be checked against the logs")
    }

    /** The rows of [log] in which every one of [signals] is a number; null where the log lacks one of them. [others] are NaN where missing. */
    private fun read(log: File, signals: List<String>, others: List<String> = emptyList()): List<Map<String, Double>>? {
        val lines = log.readLines(Charsets.ISO_8859_1)
        val header = lines.indexOfFirst { l -> l.split(',').map { it.trim() }.let { "nmot" in it && "TimeStamp" in it } }
        if (header < 0) return null
        val names = lines[header].split(',').map { it.trim() }
        if (signals.any { it !in names }) return null
        return lines.drop(header + 1).mapNotNull { line ->
            val cells = line.split(',').map { it.trim().toDoubleOrNull() }
            fun value(signal: String) = names.indexOf(signal).takeIf { it >= 0 }?.let(cells::getOrNull)
            if (signals.any { value(it) == null }) null else signals.associateWith { value(it)!! } + others.associateWith { value(it) ?: Double.NaN }
        }
    }

    /**
     * MLHFM from the lambda controller, by the guide's "Closed Loop MLHFM" (the same rules as derive_closedloop_expected.py):
     * every row with the controller on, the throttle over [throttle] °, the speed over [rpm] and the meter's voltage moving
     * by less than [steepest] V/s says how far fr_w x fra_w is from 1, times its voltage over its breakpoint's. A breakpoint
     * with more than five rows gets the mean of their mean and their most frequent values; five neighbours are averaged,
     * and the air mass is raised by the result.
     */
    fun airMass(table: RawXdf.Table, before: ByteArray, after: ByteArray, throttle: Double, rpm: Double, steepest: Double) {
        val volts = listOfNotNull(table.y, table.x).firstNotNullOf { a -> (if (a.address == null) a.labels else a.values(before).flatten()).takeIf { it.size > 1 } }
        val errors = List(volts.size) { mutableListOf<Double>() }
        for (log in logs) {
            val samples = read(log, listOf("TimeStamp", "nmot", "fr_w", "fra_w", "uhfm_w", "wdkba", "B_lr")) ?: continue
            for ((last, now) in samples.zipWithNext()) {
                val volt = now.getValue("uhfm_w")
                val slope = abs((volt - last.getValue("uhfm_w")) / (now.getValue("TimeStamp") - last.getValue("TimeStamp")))
                if (now["B_lr"] != 1.0 || now.getValue("wdkba") <= throttle || now.getValue("nmot") <= rpm || !(slope < steepest)) continue
                val k = nearest(volts, volt)
                if (volts[k] > 0) errors[k] += (now.getValue("fr_w") * now.getValue("fra_w") - 1) * (volt / volts[k])
            }
        }
        val measured = errors.map { e ->
            if (e.size <= 5) return@map 0.0
            val often = e.groupingBy { it }.eachCount().let { n -> n.filterValues { it == n.values.max() }.keys }
            (e.average() + often.sum()) / (1 + often.size)
        }
        val correction = measured.indices.map { i -> if (i < 2 || i >= measured.size - 2) measured[i] else measured.subList(i - 2, i + 3).average() }
        val old = table.z.values(before).flatten(); val new = table.z.values(after).flatten()
        assertTrue(correction.count { it != 0.0 } >= 5, "$who: the logs correct only ${correction.count { it != 0.0 }} values of the air mass meter")
        for (i in old.indices) {
            val want = if (old[i] <= 0) old[i] else minOf(old[i] * (1 + correction[i]), table.z.largest())
            assertEquals(want, new[i], table.z.oneCount(before) * 1.01 + abs(want) * 1e-6, "$who: MLHFM at ${volts[i]} V, from ${errors[i].size} logged rows")
        }
    }

    /**
     * FKKVS from the same trims, by engine speed and injection time: the median fr_w x fra_w of a cell's warm rows at lambda 1
     * (within 3 %), where there are five or more and it is 1.5 % or more from 1, the screen's own settings. No value leaves 0.7 to 1.4.
     */
    fun fuelSupply(table: RawXdf.Table, before: ByteArray, after: ByteArray) {
        val old = Upright(table, before); val new = Upright(table, after)
        // Bosch's DAMOS: 1/375 ms per count, whatever the definition says (three of them 0.004).
        val times = table.otherAxis(before).let { a -> (0 until a.rows).flatMap { r -> (0 until a.cols).map { a.raw(before, r, it) / 375.0 } } }
        fun cell(axis: List<Double>, v: Double) = axis.indexOf(axis.minBy { abs(it - v) })
        val cells = logs.flatMap { read(it, listOf("nmot", "ti_b1", "fr_w"), listOf("fra_w", "B_lr", "lamsbg_w", "tmot")).orEmpty() }.filter { s ->
            val learned = s.getValue("fra_w").let { if (it.isNaN()) 1.0 else it }
            s.getValue("nmot") >= 400 && s.getValue("ti_b1") >= 0.15 && s.getValue("fr_w") in 0.70..1.35 && learned in 0.70..1.35 &&
                !(s.getValue("tmot") < 65) && s["B_lr"] != 0.0 && !(abs(s.getValue("lamsbg_w") - 1) > 0.03)
        }.groupBy({ cell(old.rpm, it.getValue("nmot")) to cell(times, it.getValue("ti_b1")) }, { (it.getValue("fr_w") * it.getValue("fra_w").let { l -> if (l.isNaN()) 1.0 else l }).coerceIn(0.70, 1.35) })
        var checked = 0
        for (r in old.z.indices) for (c in old.z[r].indices) {
            val trims = cells[r to c].orEmpty().sorted()
            val median = if (trims.isEmpty()) 1.0 else (trims[(trims.size - 1) / 2] + trims[trims.size / 2]) / 2
            if (abs(abs(median - 1) - 0.015) < 1e-9) continue // on the edge of being corrected
            val corrected = trims.size >= 5 && abs(median - 1) > 0.015
            val want = if (corrected) (old.z[r][c] * median).coerceIn(0.70, 1.40) else old.z[r][c]
            assertEquals(want, new.z[r][c], if (corrected) old.count * 1.01 + 1e-4 else 1e-9, "$who: FKKVS at ${old.rpm[r]} rpm and ${times[c]} ms, from ${trims.size} logged rows")
            if (corrected) checked++
        }
        assertTrue(checked >= 5, "$who: the logs correct only $checked values of FKKVS")
    }

    /** A full-throttle row as the ECU reads KFLDRL for it: the cells and their weights, the duty it asks and whether it held its request. */
    private class Read(val interval: Pair<Int, Int>, val weights: Map<Pair<Int, Int>, Double>, val need: Double, val held: Boolean)

    /** The rows between the same four cells: their mean reading, what they ask of it and how far they lie from that. */
    private class Reading(val rows: List<Read>) {
        val held = rows.first().held
        val weights = rows.flatMap { it.weights.entries }.groupBy({ it.key }, { it.value }).mapValues { (_, shares) -> shares.sum() / rows.size }
        val need = rows.sumOf { it.need } / rows.size
        val scatter = kotlin.math.sqrt(rows.sumOf { (it.need - need) * (it.need - need) } / rows.size)
        fun shown(z: List<List<Double>>) = weights.entries.sumOf { (cell, w) -> w * z[cell.first][cell.second] }
    }

    /**
     * The logs' demands on KFLDRL, judged as the ECU reads it: bilinearly, at a row's engine speed and the controller
     * duty KFLDIMX gives its requested boost. A row within 30 hPa of the request needs the duty it ran; another 0.04 %
     * more per missing hPa, 25 % at most. Rows between the same four cells are one reading, the ones on their request
     * alone where there are any.
     */
    private inner class FeedForward(drl: RawXdf.Table, imx: RawXdf.Table, bin: ByteArray, at20C: Boolean) {
        val old = Upright(drl, bin)
        private val request = Upright(imx, bin)

        private fun bracket(axis: List<Double>, value: Double): Pair<Int, Double> {
            if (value <= axis.first()) return 0 to 0.0
            if (value >= axis.last()) return axis.lastIndex to 0.0
            val high = axis.indexOfFirst { it > value }
            return high - 1 to (value - axis[high - 1]) / (axis[high] - axis[high - 1])
        }

        /** Equal breakpoints are one column. */
        fun column(c: Int) = old.x.indexOf(old.x[c])
        fun anchored(r: Int, c: Int) = old.x[c] <= 0.5 && old.z[r][c] <= 0.5

        // ME7's boost controller works on plsol - pvdkds, never on pssol_w (derive_ldrpid_pid.py has the same rule).
        private val me7 = proof.pair.platform == "ME7"
        private fun setpoint(row: Row) = if (me7) row.setpoint else row.askedPressure
        private fun boostAsked(row: Row) = if (me7) row.loggedRequest ?: row.setpoint?.let { it - row.ambient } else row.request

        private fun validIntake(value: Double?) = value != null && value.isFinite() && value > -273.15

        private fun hasIntake(log: File): Boolean = log.bufferedReader(Charsets.ISO_8859_1).use { reader ->
            val lines = reader.lineSequence().iterator()
            val names = lines.asSequence().map { it.split(',') }.firstOrNull { cells ->
                cells.any { it.trim() == "wdkba" || "(wdkba)" in it }
            } ?: return@use false
            val intake = names.indexOfFirst { it.trim() == "tans" || "(tans)" in it }
            intake >= 0 && lines.asSequence().any { line ->
                validIntake(line.split(',').getOrNull(intake)?.trim()?.toDoubleOrNull())
            }
        }

        private val correctIntake = at20C && logs.any(::hasIntake)

        // ME7 Funktionsrahmen, LDRPID 25.10 names intake temperature as a correction. Its mass-flow law
        // "Wurzel tnorm/tans" gives the Kelvin ratio for boost over ambient at the 293.15 K reference.
        val readings: List<Reading> = rows.filter { it.steadyDuty != null && boostAsked(it) != null && setpoint(it) != null && it.pressure > it.ambient }.mapNotNull { row ->
            val actual = if (correctIntake) {
                val intake = row.intake?.takeIf(::validIntake) ?: return@mapNotNull null
                row.ambient + (row.pressure - row.ambient) / kotlin.math.sqrt(293.15 / (intake + 273.15))
            } else row.pressure
            val duty = at(request.rpm, request.z.map { at(request.x, it, boostAsked(row)!!) }, row.rpm).coerceIn(0.0, 100.0)
            val (r, rt) = bracket(old.rpm, row.rpm)
            val (c, ct) = bracket(old.x, duty)
            val weights = mutableMapOf<Pair<Int, Int>, Double>()
            for ((i, rowShare) in listOf(r to 1.0 - rt, r + 1 to rt)) for ((j, colShare) in listOf(c to 1.0 - ct, c + 1 to ct)) {
                if (rowShare * colShare > 1e-9) weights.merge(i to column(j), rowShare * colShare, Double::plus)
            }
            val error = (setpoint(row)!! - actual) / pressureUnit
            val held = abs(error) <= 30
            val need = if (held) row.steadyDuty!!.coerceIn(0.0, 100.0) else row.steadyDuty!! + (error * 0.04).coerceIn(-25.0, 25.0)
            Read(r to c, weights, need, held)
        }.filterNot { read -> read.weights.keys.all { anchored(it.first, it.second) } }
            .groupBy { it.interval }.values.map { group -> Reading(group.filter { it.held }.ifEmpty { group }) }

        /** What a reading gives with every movable cell at [duty]. */
        private fun Reading.atMost(duty: Double) = weights.entries.sumOf { (cell, w) -> w * if (anchored(cell.first, cell.second)) old.z[cell.first][cell.second] else duty }

        /** Readings of rows on their request that no table gives: they stay half a percent short with every movable cell at 100 %. */
        val beyond = readings.filter { it.held && it.need > it.atMost(100.0) + 0.5 }

        /** The readings a table answers to: the rows on their request, and the steps off it that a table can hold. */
        val used = readings.filter { it.held || it.need <= it.atMost(100.0) + 0.5 && it.need >= it.atMost(0.0) - 0.5 }
    }

    /** The engine speeds at which the logs prove a duty over 100 %: there MxT must refuse the whole KFLDRL. */
    fun feedForwardBeyond(drl: RawXdf.Table, imx: RawXdf.Table, bin: ByteArray, at20C: Boolean): List<Double> = FeedForward(drl, imx, bin, at20C).let { ff ->
        ff.beyond.flatMap { reading -> reading.weights.keys.filterNot { ff.anchored(it.first, it.second) }.map { ff.old.rpm[it.first] } }.distinct().sorted()
    }

    /**
     * Signal Chain's KFLDRL in its feed-forward mode. The logs must prove no duty over 100 %. Each reading of rows on
     * their request is met within their scatter, or its speed is one the screen [named]. A cell that under one row
     * reads stays within 15 % of the file's value unless the order of duties holds it to a neighbour. The new table
     * reads the logs closer than the old one, keeps every speed non-decreasing within 0..100 % and 0 % at 0 %, and
     * leaves the speeds no row reaches.
     */
    fun feedForward(drl: RawXdf.Table, imx: RawXdf.Table, before: ByteArray, after: ByteArray, named: Set<Double>, at20C: Boolean) {
        val ff = FeedForward(drl, imx, before, at20C)
        val old = ff.old; val new = Upright(drl, after)
        assertTrue(ff.beyond.isEmpty(), "$who: the logs need more than 100 % duty at ${feedForwardBeyond(drl, imx, before, at20C)} rpm, but MxT wrote a KFLDRL")
        assertTrue(ff.used.isNotEmpty(), "$who: the logs reach no KFLDRL cell")
        val held = ff.used.filter { it.held }
        for (reading in held) {
            val miss = abs(reading.shown(new.z) - reading.need)
            if (miss <= 0.5 + new.count + reading.scatter) continue
            val speeds = reading.weights.keys.map { old.rpm[it.first] }.toSet()
            assertTrue(speeds.any { speed -> named.any { abs(it - speed) < 1 } }, "$who: KFLDRL reads ${reading.shown(new.z)} % at $speeds rpm where ${reading.rows.size} rows held ${reading.need} % (scatter ${reading.scatter}), and the screen names only $named")
        }
        val judged = held.ifEmpty { ff.used }
        fun miss(z: List<List<Double>>) = judged.sumOf { r -> (r.shown(z) - r.need).let { it * it } }
        assertTrue(miss(new.z) < miss(old.z) || judged.all { abs(it.shown(new.z) - it.need) <= 0.5 + new.count }, "$who: the feed-forward KFLDRL reads the logs no closer than the file's")

        val reached = ff.used.flatMap { r -> r.weights.keys.map { it.first } }.toSet()
        val support = mutableMapOf<Pair<Int, Int>, Double>()
        for (row in ff.used.flatMap { it.rows }) for ((cell, w) in row.weights) support.merge(cell, w, Double::plus)
        for (r in old.z.indices) {
            if (r !in reached) {
                assertEquals(old.z[r], new.z[r], "$who: KFLDRL at ${old.rpm[r]} rpm, which no row reaches")
                continue
            }
            for (c in old.x.indices) {
                assertTrue(new.z[r][c] in -new.count..(100.0 + new.count), "$who: KFLDRL at ${old.rpm[r]} rpm is ${new.z[r][c]} %")
                if (c > 0) assertTrue(new.z[r][c] >= new.z[r][c - 1] - new.count, "$who: KFLDRL falls at ${old.rpm[r]} rpm and ${old.x[c]} %")
                if (ff.anchored(r, c)) assertEquals(old.z[r][c], new.z[r][c], new.count, "$who: 0 % stays 0 % at ${old.rpm[r]} rpm")
                val heldByOrder = old.x.indices.any { k -> old.x[k] != old.x[c] && abs(new.z[r][k] - new.z[r][c]) <= new.count }
                val rows = support[r to ff.column(c)] ?: 0.0
                if (rows < 1 && !heldByOrder) assertEquals(old.z[r][c], new.z[r][c], 15 + new.count, "$who: KFLDRL at ${old.rpm[r]} rpm and ${old.x[c]} %, which only $rows rows read")
            }
        }
    }

    /**
     * KFTARX for cold air, by BGSRM (me7-raw.txt l.54322) and LDRLMX (l.142472): the load limit is LDRXN x KFTARX, and
     * the pressure it needs is (load / (KFURL ftbr) + KFPRG) / KFPBRK with ftbr = 273 / (273 + air) x FWFTBRTA(tans),
     * air = tans + (90 - tans) KFFWTBR. Each cold cell must ask for the pressure the file asks for at 20 °C, or for less where
     * [limits] (the page's words, by engine speed and temperature) says what holds it; never for less load than at 20 °C.
     * The cell typed on the page, [byHand] (rpm, °C, %), asks for just that. Warmer cells and those below 2000 rpm stay. All pressures are the BIN's own, halved or not.
     */
    fun coldAir(tarx: RawXdf.Table, before: ByteArray, after: ByteArray, limits: Map<Double, List<String>>, byHand: Triple<Double, Double, Double>) {
        val torque = Upright(map("KFMIRL"), after)
        val (limitAt, loads) = loadLimit(after)
        val pressure = pressures(after)
        val old = Upright(tarx, before); val new = Upright(tarx, after)
        val mild = old.x.minBy { abs(it - 20) }
        for ((r, rpm) in old.rpm.withIndex()) for ((c, tans) in old.x.withIndex()) {
            val where = "$who: KFTARX at ${rpm.toInt()} rpm and $tans °C"
            if (rpm < 2000 || tans >= mild) { assertEquals(old.z[r][c], new.z[r][c], 1e-9, "$where is not cold air under boost"); continue }
            val full = at(limitAt, loads, rpm); val asked = new.z[r][c] * full
            val least = old.z[r][old.x.indexOf(mild)] * full
            val count = new.count * full + 0.02
            val want = pressure(rpm, least, mild); val got = pressure(rpm, asked, tans)
            val slack = pressure(rpm, asked + count, tans) - got + 1e-3 * want
            if (abs(rpm - byHand.first) < 1 && abs(tans - byHand.second) < 0.01) {
                assertEquals("set by hand", limits[rpm]?.getOrNull(old.x.sorted().indexOf(tans)), where)
                assertEquals(byHand.third, asked, count, "$where was set by hand")
                continue
            }
            assertTrue(asked >= least - count, "$where asks for $asked %, less than the $least of $mild °C")
            val why = limits[rpm]?.getOrNull(old.x.sorted().indexOf(tans)) ?: fail("$where: the page gives no limit, only $limits")
            val held = when (why) {
                "same boost" -> null
                "peak load" -> maxOf(least, loads.max())
                "KFMIRL" -> maxOf(least, at(torque.rpm, torque.z.map { it.last() }, rpm))
                "knock" -> maxOf(least, full)
                "KFLDHBN" -> {
                    val most = Upright(map("KFLDHBN"), after).let { u -> at(u.rpm, u.z.map { at(u.x, it, tans) }, rpm) } * 1013 * pressureUnit
                    if (asked > least + count) assertEquals(most, got, slack + 1e-3 * most, "$where is held by KFLDHBN")
                    asked
                }
                "injectors", "airflow meter" -> asked
                else -> fail("$where: the page gives '$why' for its limit")
            }
            if (held == null) assertEquals(want, got, slack, "$where asks for $asked %: the pressure of $least % at $mild °C")
            else { assertEquals(held, asked, count, "$where is held by $why"); assertTrue(got <= want + slack || asked <= least + count, "$where: held by $why, but at $got it asks for more than the $want of $mild °C") }
        }
    }

    private fun map(name: String) = proof.xdf.tables.first { it.name == name || name == "LDRXN" && it.name.startsWith("LDRXN_") }

    /** LDRXN's engine speeds and loads. */
    private fun loadLimit(bin: ByteArray): Pair<List<Double>, List<Double>> = map("LDRXN").let { limit ->
        (if ((limit.x?.values(bin)?.flatten()?.size ?: 0) > 1) limit.x!! else limit.y!!).values(bin).flatten() to limit.z.values(bin).flatten()
    }

    /**
     * The pressure a load needs at an engine speed and an intake temperature, as [coldAir] gives the formula. The 2017 XDFs
     * and the 5120 definition list KFURL and KFPRG only as a doubled sensor reads them, in twice the BIN's own pressures.
     */
    private fun pressures(bin: ByteArray): (Double, Double, Double) -> Double {
        fun first(name: String, rpm: Double) = Upright(map(name), bin).let { u -> at(u.rpm, u.z.map { it.first() }, rpm) }
        fun curve(name: String, x: Double) = map(name).let { t -> at(t.x!!.values(bin).flatten().takeIf { it.size > 1 } ?: t.y!!.values(bin).flatten(), t.z.values(bin).flatten(), x) }
        val own = (if (map("KFURL").z.oneCount(bin) < 4e-6) 0.5 else 1.0) * (if (halved && pressureUnit == 1.0) 2 else 1)
        val coolant = Upright(map("KFFWTBR"), bin); val brake = Upright(map("KFPBRK"), bin)
        return { rpm, load, tans ->
            val air = tans + (90 - tans) * at(coolant.rpm, coolant.z.map { at(coolant.x, it, load) }, rpm)
            val warm = 273 / (273 + air) * curve("FWFTBRTA", tans)
            own * (load / (first("KFURL", rpm) * warm) + first("KFPRG", rpm)) / at(brake.rpm, brake.z.map { at(brake.x, it, load) }, rpm)
        }
    }

    /** The boost (psi) the page gives each engine speed under boost, at 20 °C and in the coldest air of [tarx], is what [bin] asks for there. */
    fun coldRequests(tarx: RawXdf.Table, bin: ByteArray, shown: Map<Double, List<Double>>) {
        val factors = Upright(tarx, bin); val pressure = pressures(bin)
        val (limitAt, loads) = loadLimit(bin)
        val columns = listOf(factors.x.minBy { abs(it - 20) }, factors.x.min())
        assertEquals(factors.rpm.filter { it >= 2000 }, shown.keys.sorted(), "$who: the engine speeds of the Limits view")
        for ((rpm, psi) in shown) for ((i, tans) in columns.withIndex()) {
            val load = at(limitAt, loads, rpm) * factors.z[factors.rpm.indexOf(rpm)][factors.x.indexOf(tans)]
            assertEquals((pressure(rpm, load, tans) / pressureUnit - 1013) * PSI, psi[i], 0.1, "$who: psi asked for at ${rpm.toInt()} rpm and $tans °C")
        }
    }

    /** The page may leave LDIATA alone only where [bin]'s KFLDIMX holds 0 % up to 50 hPa over the boost asked for in mild air, at each speed of KFTARX under boost. */
    fun noDutyInMildAir(tarx: RawXdf.Table, bin: ByteArray) {
        val factors = Upright(tarx, bin); val duty = Upright(map("KFLDIMX"), bin)
        val (limitAt, loads) = loadLimit(bin)
        val mild = factors.x.minBy { abs(it - 20) }
        for ((r, rpm) in factors.rpm.withIndex()) if (rpm >= 2000) {
            val boost = pressures(bin)(rpm, at(limitAt, loads, rpm) * factors.z[r][factors.x.indexOf(mild)], mild) - 1013 * pressureUnit
            val held = at(duty.rpm, duty.z.map { at(duty.x, it, boost + 50 * pressureUnit) }, rpm)
            assertEquals(0.0, held, duty.count * 0.5, "$who: LDIATA stays, but KFLDIMX gives $held % at ${rpm.toInt()} rpm and 50 hPa over the $boost asked for at $mild °C")
        }
        proof.saw("Cold air", "no duty in mild air for LDIATA to take out", 0.0, 0.0)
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
         * angle = KFWDKMSN(n, msn). Derivation and line numbers: derive_wdkugdn_161.py. With KFURL and KFPRG at half and twice
         * the ECU's scale, 1013 hPa is right for a [halved] BIN and 2026 for one with the stock sensor.
         */
        fun unthrottledAngle(xdf: RawXdf, bin: ByteArray, wdkugdn: RawXdf.Table, url: RawXdf.Table, prg: RawXdf.Table, halved: Boolean): List<Double> {
            val pressure = if (!halved && url.z.oneCount(bin) < 4e-6) 2026 else 1013
            fun map(name: String) = xdf.tables.first { it.name == name }
            fun firstCam(t: RawXdf.Table, rpm: Double) = Upright(t, bin).let { u -> at(u.rpm, u.z.map { it.first() }, rpm) }
            val klaf = xdf.tables.firstOrNull { it.name == "KLAF" }?.z?.values(bin)?.flatten()?.get(450) ?: 0.4493
            val kumsrl = xdf.tables.filter { it.name == "KUMSRL" }.minOf { it.z.values(bin)[0][0] }
            val desired = map("KFWDKMSN") // columns: engine speed, rows: air mass
            val rpm = desired.x!!.values(bin).flatten(); val mass = desired.y!!.values(bin).flatten(); val angle = desired.z.values(bin)
            return listOfNotNull(wdkugdn.x, wdkugdn.y).first { it.values(bin).flatten().size == wdkugdn.z.values(bin).flatten().size }.values(bin).flatten().map { n ->
                val msn = firstCam(url, n) * (0.95 * pressure - firstCam(prg, n)) * kumsrl * n / klaf
                at(mass, angle.map { row -> at(rpm, row, n) }, msn)
            }
        }
    }
}

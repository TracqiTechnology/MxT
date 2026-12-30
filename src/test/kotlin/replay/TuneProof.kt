package replay

import domain.model.me7.Me7Checksum
import java.io.File
import kotlin.math.abs
import kotlin.math.pow
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** Which way a session turns every knob: more boost, timing, fuel and airflow scaling, or less of each. */
enum class Tune(val sign: Int, val word: String) {
    MORE(1, "more"), LESS(-1, "less");

    /** [change] in this tune's direction. */
    fun by(change: Double): Double = sign * change
}

/**
 * What one real-UI tuning session did, checked against the files and written down as it happens.
 *
 * Every line needs four readings: the BIN before (through [RawXdf], not MxT's parser), the same values on the
 * screen before the edit, the result on the screen, and the BIN after the write. A map gets a line only when
 * all of them agree and the values moved the way the session asked, so a report cannot list work that was not done.
 */
class TuneProof(val pair: BinPair, val tune: Tune, val xdf: RawXdf) {

    data class Line(val step: String, val map: String, val before: Double, val after: Double, val cells: Int)

    /** The rk_w tables proper: the definitions list their axes under longer names. */
    private val rkw = Regex("Rel fuel mass fac inj type corr HO[123](?: (?:Gasoline|Ethanol) \\d+)?")
    private val nativeRkwTitles = setOf(
        "InjSys_RelMCorHom1_MAP", "InjSys_RelMCorHom2_MAP", "InjSys_RelMCorHom3_MAP",
    )
    private val rkwTables by lazy {
        xdf.tables.filter { table ->
            val title = table.title.trim()
            rkw.matches(title) || title.substringAfterLast(' ').substringAfterLast('.') in nativeRkwTitles
        }
    }

    private val lines = mutableListOf<Line>()
    private val touched = mutableSetOf<Int>()
    val maps: Set<String> get() = lines.map { it.map }.toSet()

    fun table(title: String, address: Int): RawXdf.Table =
        if (pair.isKp) xdf.tables.firstOrNull { it.z.address == address } ?: fail("$pair: no table at 0x${address.toString(16)} in the companion XDF")
        else xdf.table(title, address)

    /** What the definitions call a map whose slot has another name. */
    private val bosch = mapOf("RKW" to listOf("RK_W", "INJSYS_RELMCORHOM1_MAP"), "KRKTE_PFI" to listOf("KRKATEPFI"), "KRKTE_GDI" to listOf("KRKATE"), "KRKTE" to listOf("KRKATE"), "TVUB_PFI" to listOf("TVUBAT", "TVUB"),
        "KFZW" to listOf("IGCTL_AGGDIOUT_GM_0_", "IGCTL_AGGDIPFIOUT_GM_0_"), "KFZWOP" to listOf("ZWOPTL1_CL.TRQMOD_AGOPT.TRQMOD_AGOPT_GM"))

    /** [table] is the map the app takes it for: the definition calls it [slot] itself, not only by a name that starts or ends so. */
    fun assertIs(slot: String, table: RawXdf.Table) {
        if (pair.platform != "ME7" && pair.platform != "MED17") return // the other families put maps of their own names in these slots
        val called = "${table.title} ${table.description}".uppercase()
        val names = listOf(slot, slot.replace("KFMI", "KFLMI"), slot.replace("_", "")) + bosch[slot].orEmpty()
        if (names.none { Regex("(?<![A-Z0-9])${Regex.escape(it)}(?![A-Z0-9])").containsMatchIn(called) }) fail("$pair ${tune.word}: the app takes ${table.name} (${table.description.lines().first()}) for $slot")
    }

    /** Fuel Trim's grid shows one of the BIN's rk_w tables as it is stored. */
    fun showsATrim(bin: ByteArray, shown: List<List<String>>) {
        val tried = rkwTables.map { t -> runCatching { assertShows("Fuel Trim's grid at 0x${t.z.address?.toString(16)}", t.z, bin, shown, rounding = true) }.exceptionOrNull() ?: return }
        throw tried.firstOrNull() ?: AssertionError("$pair ${tune.word}: the definition has no rk_w table")
    }

    /** The table called [title] whose values in [bin] are the ones on the screen (a definition may list a map twice, in two units). */
    fun shownTable(title: String, bin: ByteArray, shown: List<List<String>>): RawXdf.Table {
        val named = xdf.tables.filter { it.name.trim() == title.trim() || it.title.trim() == title.trim() }
        assertTrue(named.isNotEmpty(), "$pair ${tune.word}: the definition has no table '$title'")
        val errors = named.map { t -> runCatching { assertShows("$title on opening", t.z, bin, shown) }.exceptionOrNull() }
        return named[errors.indexOfFirst { it == null }.takeIf { it >= 0 } ?: throw errors.first()!!]
    }

    /** The screen shows [axis] as [bin] holds it, to the shown decimals (rows and columns may be swapped). */
    fun assertShows(what: String, axis: RawXdf.Axis, bin: ByteArray, shown: List<List<String>>, rounding: Boolean = false) {
        val stored = axis.values(bin).let { v -> if (shown.size == v.size && shown[0].size == v[0].size) v else List(v[0].size) { c -> List(v.size) { r -> v[r][c] } } }
        assertEquals(stored.size to stored[0].size, shown.size to shown[0].size, "$pair ${tune.word}: $what: rows and columns")
        val count = if (rounding) axis.oneCount(bin) else 0.0
        for (r in stored.indices) for (c in stored[r].indices) {
            val text = shown[r][c].replace(",", "")
            val value = text.toDoubleOrNull() ?: fail("$pair ${tune.word}: $what[$r][$c] shows '${shown[r][c]}', not a number")
            val lastDigit = 10.0.pow(-(text.substringAfter('.', "").length))
            val scale = if (pair.isKp) abs(stored[r][c]) * 1e-4 else 0.0 // six decimals of a scale such as 0.001526
            if (abs(value - stored[r][c]) > lastDigit * 0.501 + count * 1.001 + scale + 1e-9)
                fail("$pair ${tune.word}: $what[$r][$c] shows $text but the BIN holds ${stored[r][c]} (one count is ${axis.oneCount(bin)})")
        }
    }

    /**
     * [map] was written in [step]: the screen's result [shown] is in the BIN, nothing outside the map and
     * [shares] moved, and the values it was meant to change went [direction] (+1 up, -1 down, 0 either way).
     * [torqueScale] is what the write multiplied ME7's torque per load by, if it did: MDNORM and the torques in % of it go with it.
     */
    fun wrote(
        step: String, map: String, table: RawXdf.Table, before: ByteArray, after: ByteArray,
        shown: List<List<String>>? = null, direction: Int, shares: List<RawXdf.Table> = emptyList(),
        listed: List<String>? = null, movesAxes: Boolean = false, torqueScale: Double? = null,
    ) {
        for (t in listOf(table) + shares) for (a in listOfNotNull(t.x, t.y)) if (!movesAxes && a.address != null)
            assertEquals(a.values(before), a.values(after), "$pair ${tune.word}: $step: writing $map moved an axis of ${t.name}")
        if (shown != null) assertShows("$step: result of $map", table.z, after, shown, rounding = true)
        val followers = if (listed == null) emptyList() else followers(step, map, listOf(table) + shares, before, after, listed, torqueScale) + (torqueScale?.let { torqueInNm(step, before, after, it) } ?: emptyList())
        val own = (listOf(table) + shares + followers).flatMap { listOfNotNull(it.z.bytes, it.x?.bytes, it.y?.bytes) }
        val outside = SweepOracles.nonChecksumChangedOffsets(before, after).filter { o -> own.none { o in it } }
        assertTrue(outside.isEmpty(), "$pair ${tune.word}: $step: writing $map also changed ${outside.size} bytes outside it, first at 0x${outside.firstOrNull()?.toString(16)}")
        val old = table.z.values(before); val new = table.z.values(after)
        var up = 0; var down = 0; var sumOld = 0.0; var sumNew = 0.0; var n = 0
        for (r in old.indices) for (c in old[r].indices) {
            if (new[r][c] > old[r][c]) up++ else if (new[r][c] < old[r][c]) down++
            sumOld += old[r][c]; sumNew += new[r][c]; n++
        }
        assertTrue(up + down > 0, "$pair ${tune.word}: $step: the write left every value of $map as it was")
        when (direction) {
            1 -> assertTrue(up > 0 && down == 0, "$pair ${tune.word}: $step: $map must go up, but $down of $n cells went down ($up up)")
            -1 -> assertTrue(down > 0 && up == 0, "$pair ${tune.word}: $step: $map must go down, but $up of $n cells went up ($down down)")
        }
        own.forEach { range -> touched += range }
        lines += Line(step, map, sumOld / n, sumNew / n, up + down)
    }

    /** [copy] holds what [map] gives at the copy's own breakpoints after the write, and moved with it. */
    fun copied(step: String, copy: RawXdf.Table, map: RawXdf.Table, before: ByteArray, after: ByteArray) {
        val speeds = copy.speedAxis(after).values(after).flatten(); val others = copy.otherAxis(after).values(after).flatten()
        val onX = copy.speedAxis(after) === copy.x
        val now = copy.z.values(after)
        val same = map.speedAxis(after).values(after).flatten() == speeds && map.otherAxis(after).values(after).flatten() == others && (map.speedAxis(after) === map.x) == onX
        val from = map.z.values(after)
        for (s in speeds.indices) for (o in others.indices) {
            val (r, c) = if (onX) o to s else s to o
            val want = if (same) from[r][c] else map.at(after, others[o], speeds[s])
            assertEquals(want, now[r][c], copy.z.oneCount(after) * 1.01, "$pair ${tune.word}: $step: ${copy.symbol} at ${speeds[s]} rpm and ${others[o]} copies ${map.name}")
        }
        lines += Line(step, "${copy.symbol} (copy)", copy.z.values(before).flatten().average(), now.flatten().average(), now.indices.sumOf { r -> now[r].indices.count { now[r][it] != copy.z.values(before)[r][it] } })
    }

    private val kpText: String? by lazy { if (pair.isKp) ConfigurationW6.kpText(pair.xdf) else null }

    /**
     * Whether the car's own definition, not only the XDF this test reads the BIN with, gives MxT a map called [name].
     * A KP may leave one out (KFMDS). MxT reads a KP's maps named with their address, "KRKTE (AR 1EB44)", those
     * without one that are listed once, and of those the 2019 KP lists for two boost sensors the stock one's.
     */
    fun defines(name: String): Boolean {
        val kp = kpText ?: return xdf.tables.any { it.name == name }
        val records = Regex("(?<![A-Z0-9_])${Regex.escape(name)}(?= \\((?:AR|RS4) |\\x00)").findAll(kp).toList()
        return records.size == 1 || name in forTwoSensors || records.any { kp.startsWith(" (", it.range.last + 1) }
    }

    /** What WinOLS's CSV export of the 2019 KP lists twice, the second time at twice the pressure per count. */
    private val forTwoSensors: Set<String> by lazy {
        if (pair.xdf.name != "8D0907551M-20190711.kp") emptySet() else ("DSLGRAD|DSLOFS|DPVDKDWG|DIFFMAX|PUSMAX|PUSMIN|DPVLMS|LDEIAO|LDEIAP|" +
            "LDEIAPS|LDEIAU|UMDYLDR|DLUL|EDLDRP|DPDSVLU|PUMX|PSAPES|LDRQ1DY|LDRQ1ST|PUEBKV").split('|').toSet()
    }

    /** Whether a step has written a map the simulator reads boost and load from. */
    val changesBoost: Boolean get() = maps.any { it in setOf("KFMIOP", "KFMIRL", "KFLDRL", "KFLDIMX") }

    /**
     * The other maps that read an axis this write moved, one of [written]'s: the map it is for, and those that went
     * with it. The dialog must have named each one ([listed]), and each must still give the value it gave before at
     * every engine speed and load: its cells are moved onto the new breakpoints, here by an interpolation of the
     * test's own. The timing maps that went with a torque write keep their values too, where they had any.
     */
    private fun followers(step: String, map: String, written: List<RawXdf.Table>, before: ByteArray, after: ByteArray, listed: List<String>, torqueScale: Double?): List<RawXdf.Table> {
        val moved = written.flatMap { listOfNotNull(it.x, it.y) }.filter { it.address != null && it.values(before) != it.values(after) }.map { it.address }.toSet()
        for (t in written.drop(1)) if (Regex("^KFZW(OP)?2?(?![A-Z0-9_])").containsMatchIn(t.name) && listOfNotNull(t.x, t.y).any { it.address in moved })
            follows(step, t, before, after, onlyCovered = true)
        val onMovedAxes = xdf.tables.filter { t -> defines(t.name) && listOfNotNull(t.x, t.y).any { it.address in moved } }
            .distinctBy { it.z.address }
        val copies = if (pair.platform == "MED17") unlistedCopies(xdf, onMovedAxes.filter { it.isIgnitionAngle }, before) else emptyList()
        val sharing = (onMovedAxes + copies).filter { t -> written.none { it.z.address == t.z.address } }
        val ignitionAxes = if (pair.platform == "MED17") med17IgnitionLoadAddresses(xdf) else emptySet()
        for (t in sharing) {
            // KFMDS is already calculated and named in the Torque & Timing question when torqueScale != null (#446).
            if (!(t.name == "KFMDS" && torqueScale != null)) {
                assertTrue(listed.any { t.name in it }, "$pair ${tune.word}: $step: ${t.name} reads an axis of $map, but the write dialog lists only $listed")
            }
            val scale = if (t.name == "KFMDS") torqueScale ?: 1.0 else 1.0
            if (!follows(step, t, before, after, scale = scale, ignitionAxes = ignitionAxes)) continue
            val old = t.z.values(before); val new = t.z.values(after)
            lines += Line(step, "${t.name} (${if (scale == 1.0) "same values" else "same Nm"} on the new axis)", old.flatten().average(), new.flatten().average(), new.indices.sumOf { r -> new[r].indices.count { new[r][it] != old[r][it] } })
        }
        return sharing
    }

    /**
     * MDNORM, the Nm that 100 % torque stands for, after a KFMIOP write that multiplied torque per load by [scale]: the old
     * Nm over it, to 10 Nm, and at most the 1270 Nm that Motor 1 can carry. The idle reserve and the anti-jerk limits, torques
     * in % of it on axes of their own, go x [scale]. A map the car's definition lacks is left out.
     */
    private fun torqueInNm(step: String, before: ByteArray, after: ByteArray, scale: Double): List<RawXdf.Table> {
        val inPercent = listOf("KFMRES", "KFMRESK", "KFDMDARO", "KFDMDADP").mapNotNull { name -> xdf.tables.firstOrNull { it.name == name }?.takeIf { defines(name) } }
        for (t in inPercent) {
            val was = t.z.values(before).flatten(); val now = t.z.values(after).flatten()
            for (i in was.indices) assertEquals(was[i] * scale, now[i], t.z.oneCount(before) * 0.51 + was[i] * 0.002, "$pair ${tune.word}: $step: ${t.name} held ${was[i]} %, and torque per load went x $scale")
            lines += Line(step, "${t.name} (same Nm)", was.average(), now.average(), was.indices.count { was[it] != now[it] })
        }
        val norm = xdf.tables.firstOrNull { it.name == "MDNORM" }?.takeIf { defines(it.name) } ?: return inPercent
        val old = norm.z.values(before)[0][0]; val new = norm.z.values(after)[0][0]
        assertEquals(minOf(old / scale, maxOf(old, 1270.0)), new, 5.0 + old * 0.004, "$pair ${tune.word}: $step: MDNORM was $old Nm, and torque per load went x $scale")
        assertTrue(new != old, "$pair ${tune.word}: $step: MDNORM stayed at $old Nm")
        lines += Line(step, "MDNORM (Nm of 100 % torque)", old, new, 1)
        return inPercent + norm
    }

    /** [t] gives on its new breakpoints what it gave there before; with [onlyCovered], where it had values before. False for a table with no readable axes, which says nothing. */
    private fun follows(
        step: String, t: RawXdf.Table, before: ByteArray, after: ByteArray, onlyCovered: Boolean = false,
        scale: Double = 1.0, tableLabel: String = t.name, ignitionAxes: Set<Int> = emptySet(),
    ): Boolean {
        val x = t.x?.takeIf { it.address != null } ?: return false; val y = t.y?.takeIf { it.address != null } ?: return false
        val old = t.z.values(before); val new = t.z.values(after)
        val xOld = x.values(before).flatten(); val yOld = y.values(before).flatten()
        val xNew = x.values(after).flatten(); val yNew = y.values(after).flatten()
        if (old.size != yOld.size || old[0].size != xOld.size || (xOld + yOld).any { !it.isFinite() } || xOld.zipWithNext().any { (a, b) -> b <= a } || yOld.zipWithNext().any { (a, b) -> b <= a }) return false
        val floor = (-13.5).takeIf { t.isIgnitionAngle }
        val transposed = if (y.address in ignitionAxes) xOld.indices.map { c -> old.map { it[c] } } else null
        fun at(load: Double, speed: Double): Double {
            return if (transposed != null) {
                between(transposed, yOld, xOld, speed, load, slopeX = true, floor = floor)
            } else between(old, xOld, yOld, load, speed, slopeX = x.address in ignitionAxes, floor = floor)
        }
        for (r in new.indices) for (c in new[r].indices) {
            if (onlyCovered && (xNew[c] !in xOld.first()..xOld.last() || yNew[r] !in yOld.first()..yOld.last())) continue
            val want = at(xNew[c], yNew[r]) * scale
            // One count of the value, and what one count of either breakpoint changes.
            val dx = x.oneCount(after); val dy = y.oneCount(after)
            val slack = listOf(dx to 0.0, -dx to 0.0, 0.0 to dy, 0.0 to -dy).maxOf { (a, b) -> abs(at(xNew[c] + a, yNew[r] + b) * scale - want) }
            if (abs(want - new[r][c]) > t.z.oneCount(before) * 1.01 + slack + abs(1 - scale).coerceAtMost(1.0) * want * 0.002 + 1e-9)
                fail("$pair ${tune.word}: $step: $tableLabel[$r][$c] is ${new[r][c]} on the new axis; the map gave ${want / scale} there before, x $scale")
        }
        return true
    }

    private fun between(z: List<List<Double>>, xs: List<Double>, ys: List<Double>, x: Double, y: Double, slopeX: Boolean = false, floor: Double? = null): Double {
        fun place(axis: List<Double>, v: Double, slope: Boolean = false): Pair<Int, Double> {
            val held = if (slope) v.coerceAtLeast(axis.first()) else v.coerceIn(axis.first(), axis.last())
            val i = (axis.indexOfLast { it <= held }).coerceIn(0, maxOf(axis.size - 2, 0))
            return i to if (axis.size == 1) 0.0 else (held - axis[i]) / (axis[i + 1] - axis[i])
        }
        val (c, u) = place(xs, x, slopeX); val (r, v) = place(ys, y)
        fun row(i: Int): Double {
            val value = z[i][c] + (z[i][minOf(c + 1, xs.lastIndex)] - z[i][c]) * u
            return if (floor != null && u > 1) maxOf(value, minOf(floor, z[i].min())) else value
        }
        return row(r) + (row(minOf(r + 1, ys.lastIndex)) - row(r)) * v
    }

    /**
     * KFMIRL answers "which load gives this torque", so putting each written load back into KFMIOP must give the
     * torque of its column. Loads the torque map cannot reach say nothing and are not counted; returns how many were.
     */
    fun inverse(step: String, irl: RawXdf.Table, iop: RawXdf.Table, bin: ByteArray, stockBin: ByteArray): Int {
        fun upright(t: RawXdf.Table, b: ByteArray): Triple<List<List<Double>>, List<Double>, List<Double>> {
            val z = t.z.values(b)
            val sideways = t.speedAxis(b) === t.x
            return Triple(if (sideways) List(z[0].size) { c -> List(z.size) { r -> z[r][c] } } else z, t.otherAxis(b).values(b).flatten(), t.speedAxis(b).values(b).flatten())
        }
        val (torque, loads, rpm) = upright(iop, bin)
        val (load, torques, speeds) = upright(irl, bin)
        val was = upright(irl, stockBin).first
        var checked = 0
        for (r in speeds.indices) for (c in torques.indices) {
            val top = between(torque, loads, rpm, loads.last(), speeds[r])
            if (load[r][c] == was[r][c] || torques[c] >= top || load[r][c] <= loads.first() || load[r][c] >= loads.last()) continue
            val dl = irl.z.oneCount(bin) + iop.otherAxis(bin).oneCount(bin)
            val back = between(torque, loads, rpm, load[r][c], speeds[r])
            val slack = listOf(-dl, dl).maxOf { abs(between(torque, loads, rpm, load[r][c] + it, speeds[r]) - back) } + iop.z.oneCount(bin) * 1.01 + irl.otherAxis(bin).oneCount(bin)
            if (abs(back - torques[c]) > slack)
                fail("$pair ${tune.word}: $step: at ${speeds[r]} rpm KFMIRL asks ${load[r][c]} % load for ${torques[c]} % torque, but KFMIOP gives $back % there")
            checked++
        }
        assertTrue(checked > 0, "$pair ${tune.word}: $step: no KFMIRL cell could be checked against KFMIOP")
        return checked
    }

    /**
     * The torque map for another sensor range: 100 % torque now stands for [sensor] times the old boost range, so at
     * the same load a cell reads that much less. Each cell must be its old torque per load times one common factor, returned.
     */
    fun assertTorqueRescaled(step: String, table: RawXdf.Table, before: ByteArray, after: ByteArray, sensor: Double): Double {
        val old = table.z.values(before); val new = table.z.values(after)
        val loads = table.otherAxis(before).values(before).flatten(); val moved = table.otherAxis(before).values(after).flatten()
        val sideways = table.speedAxis(before) === table.x
        val count = table.z.oneCount(before); val dx = table.otherAxis(before).oneCount(before)
        fun stretch(r: Int, c: Int): Double = (if (sideways) r else c).let { if (loads[it] == 0.0) 1.0 else moved[it] / loads[it] }
        val (r0, c0) = old.indices.flatMap { r -> old[r].indices.map { r to it } }.maxBy { (r, c) -> old[r][c] }
        val factor = new[r0][c0] / old[r0][c0] / stretch(r0, c0)
        assertTrue(abs(factor * sensor - 1) < 0.08, "$pair ${tune.word}: $step: the sensor range went x $sensor, but torque per load went x $factor")
        for (r in old.indices) for (c in old[r].indices) {
            val load = loads[if (sideways) r else c]
            val slack = count * 2.01 + old[r][c] * (count / old[r0][c0] + if (load == 0.0) 0.0 else dx * 2 / load)
            if (abs(new[r][c] - old[r][c] * factor * stretch(r, c)) > slack)
                fail("$pair ${tune.word}: $step: ${table.name}[$r][$c] went from ${old[r][c]} to ${new[r][c]}; torque per load was scaled by $factor and its load by ${stretch(r, c)}")
        }
        return factor
    }

    /** Every value is [factor] times what it was. Only one that the BIN cannot hold stops short, at the last count of its type. */
    fun assertScaled(step: String, table: RawXdf.Table, before: ByteArray, after: ByteArray, factor: Double) {
        val old = table.z.values(before); val new = table.z.values(after)
        val last = (1L shl (table.z.bits - if (table.z.signed) 1 else 0)) - 1
        for (r in old.indices) for (c in old[r].indices) {
            val want = old[r][c] * factor
            val full = table.z.raw(after, r, c) == last && table.z.value(last.toDouble()) < want
            if (!full) assertEquals(want, new[r][c], table.z.oneCount(before) * 1.01 + abs(want) * 0.002, "$pair ${tune.word}: $step: ${table.name}[$r][$c], ${old[r][c]} x $factor")
        }
    }

    /** Signal Chain raises a whole engine speed of the torque map by one factor, so its shape over load stays. */
    fun assertRowsScaled(step: String, table: RawXdf.Table, before: ByteArray, after: ByteArray) {
        val sideways = table.speedAxis(before) === table.x
        fun rows(b: ByteArray) = table.z.values(b).let { v -> if (sideways) List(v[0].size) { c -> List(v.size) { r -> v[r][c] } } else v }
        val count = table.z.oneCount(before)
        for ((r, pair) in rows(before).zip(rows(after)).withIndex()) {
            val (old, new) = pair
            if (old == new) continue
            val top = old.indices.maxBy { old[it] }
            val factor = new[top] / old[top]
            assertTrue(factor > 1, "${this.pair} ${tune.word}: $step: ${table.name} row $r goes down, x $factor")
            for (c in old.indices) assertEquals(old[c] * factor, new[c], count * 2.01 + old[c] * count / old[top], "${this.pair} ${tune.word}: $step: ${table.name}[$r][$c] with its row x $factor")
        }
    }

    /** The [fuel] map-switch slots of the injector constant [native], by their descriptions. */
    fun slots(native: String, fuel: String): List<RawXdf.Table> =
        xdf.tables.filter { Regex("$native $fuel \\d+ .*").matches(it.description.trim()) }.distinctBy { it.z.address }

    /** On DS1: all 20 map-switch slots of [native] (native scalar untouched). On stock: the single native [table]. */
    fun injectorWrite(step: String, native: String, table: RawXdf.Table, before: ByteArray, after: ByteArray, e0: Double, e100: Double?, direction: Int) {
        if (e100 != null) assertTrue(e100 / e0 in 1.3..1.8, "$pair ${tune.word}: $step: ethanol needs about 1.5 times the fuel, not ${e100 / e0}")
        val copies = listOf("Gasoline" to e0, "Ethanol" to e100).flatMap { (fuel, value) ->
            val tables = slots(native, fuel)
            // The big definitions leave out Dyno Spectrum's slots: the constant is all there is to write.
            assertEquals(if (RealCars.isBig(pair)) 0 else 10, tables.size, "$pair ${tune.word}: $step: $fuel slots of $native in the definition")
            for (t in tables) assertEquals(value!!, t.z.values(after)[0][0], t.z.oneCount(after) * 0.51 + 5.1e-5, "$pair ${tune.word}: $step: ${t.name}")
            tables
        }
        if (copies.isNotEmpty()) {
            assertEquals(table.z.values(before), table.z.values(after), "$pair ${tune.word}: $step: DS1 write must not touch native ${table.name}")
            wrote(step, "$native x ${copies.size}", copies.first(), before, after, direction = direction, shares = copies.drop(1))
        } else {
            wrote(step, "$native x 1", table, before, after, direction = direction)
        }
    }

    /**
     * The [count] ignition maps of the map switch on a load axis with one edited [column] at [target]. The other maps
     * on the same axis must be named in the dialog ([listed]) and follow. Each one still gives, at every engine speed
     * and load it covered before, the angle it gave there.
     */
    fun rescaledCopies(step: String, before: ByteArray, after: ByteArray, count: Int, column: Int, target: Double, shown: List<String>, listed: List<String>, warned: Boolean) {
        val changed = xdf.tables.filter { t -> t.x?.address != null && t.y?.address != null && listOfNotNull(t.x, t.y, t.z).any { it.values(before) != it.values(after) } }.distinctBy { it.z.address }
        val copies = changed.filter { Regex(".* (Gasoline|Ethanol) \\d+").matches(it.name) }
        val unlisted = unlistedCopies(xdf, changed.filter { it.isIgnitionAngle }, before)
        assertEquals(count, copies.size, "$pair ${tune.word}: $step: maps on screen and changed in the BIN")
        for (t in changed) {
            if (t !in copies) assertTrue(listed.any { t.name in it }, "$pair ${tune.word}: $step: ${t.name} changed too, but the write dialog does not name it")
            follows(step, t, before, after, onlyCovered = true)
        }
        val load = copies.first().otherAxis(before)
        for (t in unlisted) {
            val label = "${t.name} (z 0x${t.z.address!!.toString(16)})"
            assertTrue(label in listed, "$pair ${tune.word}: $step: the write dialog does not name $label")
            follows(step, t, before, after, ignitionAxes = setOf(requireNotNull(load.address)))
        }
        for (t in copies) if (!warned) { // past the old end the angles are guessed: never more than the last known one, or the screen must have warned
            val end = load.values(before).flatten().last(); val loads = load.values(after).flatten()
            val old = t.z.values(before); val new = t.z.values(after)
            for (r in new.indices) for (c in loads.indices) if (loads[c] > end)
                assertTrue(new[r][c] <= old[r].last() + t.z.oneCount(before) * 1.01, "$pair ${tune.word}: $step: ${t.name}[$r][$c] is more advanced than the map ever was at that speed, and the screen did not warn")
        }
        assertTrue(copies.all { it.otherAxis(before).address == load.address }, "$pair ${tune.word}: $step: the switch maps read different load axes")
        val oldLoads = load.values(before).flatten()
        val newLoads = load.values(after).flatten()
        assertTrue(abs(target - newLoads[column]) <= load.oneCount(after) * 1.01, "$step: edited ignition load breakpoint")
        assertTrue(oldLoads.indices.all { it == column || oldLoads[it] == newLoads[it] }, "$step: the other ignition breakpoints stay as stored")
        wroteAxis(step, "KFZW load axis x $count", load, before, after, shown, tune.sign, column)
        wrote(step, "KFZW x $count", copies.first { it.z.values(before) != it.z.values(after) }, before, after, direction = 0, shares = changed + unlisted, movesAxes = true)
    }

    /**
     * No value of [table] that changed went below [low] or above [high] times what it was. Signal Chain starts a
     * D gain of 0 at a quarter of its neighbours' mean.
     */
    fun assertBounded(step: String, table: RawXdf.Table, before: ByteArray, after: ByteArray, low: Double, high: Double) {
        val old = table.z.values(before); val new = table.z.values(after); val count = table.z.oneCount(before) * 1.01
        for (r in old.indices) for (c in old[r].indices) {
            val was = old[r][c]; val now = new[r][c]
            if (now == was) continue
            val pairs = listOf(listOf(r - 1 to c, r + 1 to c), listOf(r to c - 1, r to c + 1)).map { side -> side.mapNotNull { (i, j) -> old.getOrNull(i)?.getOrNull(j) }.filter { it > 1e-4 } }
            val allowed = if (was <= 1e-4) pairs.any { near -> near.isNotEmpty() && abs(now - near.average() / 4) <= count } else now in was * low - count..was * high + count
            assertTrue(allowed, "$pair ${tune.word}: $step: ${table.name}[$r][$c] went from $was to $now in one step")
        }
    }

    /** Checks the delivered fuel correction against the old map at the written breakpoints and bounds the byte changes. */
    fun trimmed(step: String, before: ByteArray, after: ByteArray, count: Int, asked: Double) {
        val tables = rkwTables.distinctBy { it.z.address }
        val splitBank = Regex("\\b(Gasoline|Ethanol) [0-9]$")
        val grouped = tables.groupBy { splitBank.find(it.title)?.groupValues?.get(1) }
        assertEquals(3, grouped[null].orEmpty().size, "$pair: three Bosch trim maps")
        val corrected = mutableListOf<RawXdf.Table>()
        for (table in tables) {
            val x = requireNotNull(table.x)
            val y = requireNotNull(table.y)
            val xs = x.values(before).flatten(); val ys = y.values(before).flatten()
            val old = table.z.values(before)
            val written = table.z.values(after)
            val epsilon = table.z.oneCount(before) * 2.01
            val ratios = y.values(after).flatten().flatMapIndexed { r, speed ->
                x.values(after).flatten().mapIndexedNotNull { c, load ->
                    val base = between(old, xs, ys, load, speed, slopeX = true)
                    (written[r][c] / base).takeIf { base > epsilon * 20 && abs(written[r][c] - base) > epsilon }
                }
            }
            if (ratios.isEmpty()) continue
            val address = table.z.address?.toString(16)
            assertTrue(ratios.size >= 5, "$pair: only ${ratios.size} corrected cells at 0x$address")
            val delta = ratios.average() - 1
            assertTrue(delta * (asked - 1) > 0 && abs(delta) in abs(asked - 1) * 0.3..abs(asked - 1) * 2,
                "$pair: $step asks for x $asked, the table at 0x$address went x ${delta + 1}")
            corrected += table
        }
        for ((bank, group) in grouped) {
            if (bank == null || group.any { it in corrected }) assertTrue(corrected.containsAll(group), "$pair: partial trim of ${bank ?: "Bosch"} maps")
        }
        if (grouped.size > 1) assertTrue(corrected.size > 3, "$pair: none of the switched copies received a correction")

        val movedAxes = tables.flatMap { listOfNotNull(it.x, it.y) }
            .filter { it.address != null && it.values(before) != it.values(after) }.map { it.address }.toSet()
        val siblings = xdf.tables.filter { t ->
            tables.none { it.z.address == t.z.address } && (t.x?.address in movedAxes || t.y?.address in movedAxes)
        }.distinctBy { it.z.address }
        siblings.forEach { follows(step, it, before, after, onlyCovered = true, tableLabel = "0x${it.z.address?.toString(16)}") }
        val constants = if (grouped.size == 1) listOf("Gasoline", "Ethanol").flatMap { fuel ->
            (slots("KRKATE", fuel) + slots("KRKATEPFI", fuel)).filter { it.z.values(before) != it.z.values(after) }
        } else emptyList()
        fun moved(axis: RawXdf.Axis?) = axis?.bytes?.any { before[it] != after[it] } == true
        val changed = (tables + siblings + constants).filter { moved(it.z) || moved(it.x) || moved(it.y) }
        assertEquals(count, changed.size, "$pair: $step: screen proposed $count tables and ${changed.size} changed")
        wrote(step, "rk_w homogeneous", corrected.first(), before, after, direction = 0, shares = changed, movesAxes = true)
    }

    /** An axis written with a map: the screen's breakpoints are in the BIN and its edited point moved [direction]. */
    fun wroteAxis(step: String, what: String, axis: RawXdf.Axis, before: ByteArray, after: ByteArray, shown: List<String>, direction: Int, column: Int = shown.lastIndex) {
        val old = axis.values(before).flatten(); val new = axis.values(after).flatten()
        assertEquals(new.size, shown.size, "$pair ${tune.word}: $what: breakpoints on screen")
        // A staged tune may end an axis by repeating its last breakpoint; MxT must not add a repeat of its own.
        for (i in 1 until new.size) assertTrue(new[i] > new[i - 1] || new[i] == new[i - 1] && old[i] == old[i - 1], "$pair ${tune.word}: $what does not rise in the BIN: $new")
        for (i in new.indices) {
            val decimals = shown[i].substringAfter('.', "").length
            val value = shown[i].replace(",", "").toDoubleOrNull() ?: fail("$pair ${tune.word}: $what[$i] shows '${shown[i]}'")
            if (abs(value - new[i]) > 10.0.pow(-decimals) * 0.501 + axis.oneCount(after) * 1.001)
                fail("$pair ${tune.word}: $what[$i] shows ${shown[i]} but the BIN holds ${new[i]}")
        }
        val moved = new[column] - old[column]
        if (direction != 0) assertTrue(moved * direction > 0, "$pair ${tune.word}: $step: breakpoint $column of $what must go ${if (direction > 0) "up" else "down"}")
        lines += Line(step, what, old[column], new[column], new.indices.count { new[it] != old[it] })
    }

    /** A step with no map of its own (a check, the simulator, a finding), with a before and after reading. */
    fun saw(step: String, what: String, before: Double, after: Double) { lines += Line(step, what, before, after, 0) }

    /** Nothing in the finished BIN differs from the stock one except the maps this session wrote. */
    fun assertOnlyWrittenMapsDiffer(stock: ByteArray, finished: ByteArray) {
        // ME7's checksums are 73 fields of at most 8 bytes (3 ROMSYS sums, 3 CRC32s, the main ROM sum, 2 monitoring blocks,
        // 64 multipoint blocks); MxT's own list of them must not hide more of the BIN than that.
        val checksums = Me7Checksum.checksumByteRanges(finished)
        assertTrue(checksums.size <= 73 && checksums.all { it.count() <= 8 }, "$pair ${tune.word}: ${checksums.size} checksum fields, the longest ${checksums.maxOfOrNull { it.count() }} bytes")
        val stray = SweepOracles.nonChecksumChangedOffsets(stock, finished).filter { it !in touched }
        assertTrue(stray.isEmpty(), "$pair ${tune.word}: ${stray.size} bytes of the exported BIN changed outside the maps this session wrote, first at 0x${stray.firstOrNull()?.toString(16)}")
    }

    /** Every one of [expected] was written or seen; "A | B" asks for either. */
    fun assertDid(vararg expected: String) {
        val missing = expected.filter { one -> one.split(" | ").none { it in maps } }
        assertTrue(missing.isEmpty(), "$pair ${tune.word}: the session never got to $missing; it did $maps")
    }

    /** One line per check: how far the map or reading moved and in how many cells. The maps' own values stay out of it: MED17's are private. */
    fun save() {
        val out = File("build/reports/real-tune").apply { mkdirs() }
        val name = "$pair ${tune.word}".replace(Regex("[^A-Za-z0-9.-]+"), "_")
        File(out, "$name.tsv").writeText(
            lines.joinToString("\n", postfix = "\n") { listOf(pair.platform, pair.label, tune.word, it.step, it.map, "%+.2f".format(java.util.Locale.ROOT, if (it.before == 0.0) 0.0 else (it.after / it.before - 1) * 100), it.cells).joinToString("\t") }
        )
        println("TUNED $pair ${tune.word}: ${lines.size} checks, ${maps.size} maps and readings")
    }
}

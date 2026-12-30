package domain.model.intaketemp

import data.parser.bin.InlineLayout
import data.parser.xdf.TableDefinition
import domain.model.CalibrationDefaults
import domain.model.kfzw.KfzwKnockOverlay
import domain.model.kfzw.Me7IatKnockSplit
import domain.math.storedAtOrAbove
import domain.math.storedAtOrBelow
import domain.math.map.Map3d
import domain.model.me7.Me7ProtectionMaps
import domain.model.plsol.Plsol
import domain.model.rlsol.Rlsol
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EngineLogSample
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt

/** What holds a cold KFTARX cell where it is. */
enum class ColdLimit(val label: String) {
    SAME_BOOST("same boost"),
    PEAK_LOAD("peak load"),
    KNOCK("knock"),
    INJECTORS("injectors"),
    AIRFLOW_METER("airflow meter"),
    LOAD_REQUEST("KFMIRL"),
    PRESSURE_RATIO("KFLDHBN"),
    SET_BY_HAND("set by hand"),
    /** Warm air, or below the engine speeds where the turbo sets the load: the BIN's own value stays. */
    UNCHANGED("unchanged")
}

/** The tables of the intake temperature page, as the open definition names them. */
data class IntakeTempTables(
    val kftarx: Pair<TableDefinition, Map3d>? = null,
    val fwftbrta: Pair<TableDefinition, Map3d>? = null,
    val ldiata: Pair<TableDefinition, Map3d>? = null,
    val kftarxzk: Pair<TableDefinition, Map3d>? = null,
    /** The warm-up ignition offset by engine speed and intake temperature; only read where [kfzw] is there too. */
    val kfzwwlnm: Pair<TableDefinition, Map3d>? = null,
    val kfzw: Pair<TableDefinition, Map3d>? = null,
    val fzwwlrln: Pair<TableDefinition, Map3d>? = null,
    /** The address of a KFTARX axis the ECU does not use: every row or column would be taken for another one. */
    val wrongAxis: Int? = null
) {
    companion object {
        /**
         * [bin] is the file the tables were read from. An ME7 reads an axis with its count in front, so KFTARX with one that
         * has none is a definition for another ECU: its cells would be filled for the wrong engine speeds.
         */
        fun resolve(tables: List<Pair<TableDefinition, Map3d>>, kfzw: Pair<TableDefinition, Map3d>?, bin: ByteArray): IntakeTempTables {
            fun named(symbol: String) = tables.firstOrNull { (d, m) ->
                !Me7ProtectionMaps.isAxisOrPointerTable(d) && m.zAxis.isNotEmpty() && m.zAxis.sumOf { it.size } > 1 &&
                    d.tableName.trim().let { n -> n.equals(symbol, true) || n.startsWith("$symbol ", true) || n.startsWith("$symbol(", true) || n.startsWith("[$symbol]", true) }
            }
            val kftarx = named("KFTARX")
            val wrong = kftarx?.first?.let { listOfNotNull(it.xAxis, it.yAxis) }?.firstOrNull { !it.isVirtual && it.indexCount > 1 && !InlineLayout.hasEcuCount(bin, it) }
            return IntakeTempTables(
                kftarx, named("FWFTBRTA"), named("LDIATA"), named("KFTARXZK"),
                Me7IatKnockSplit.offsetMap(tables), kfzw, Me7IatKnockSplit.weightMap(tables), wrong?.address
            )
        }
    }
}

/** What the tuner typed over the proposal, by the maps' breakpoints. */
data class IntakeTempTyped(
    val kftarx: Map<LoadCell, Double> = emptyMap(),
    val kftarxzk: Map<LoadCell, Double> = emptyMap(),
    val ldiata: Map<Double, Double> = emptyMap(),
    val fwftbrta: Map<Double, Double> = emptyMap(),
    val kfzwwlnm: Map<LoadCell, Double> = emptyMap(),
)

/**
 * The file the logs were driven on: what they correct starts from its values, so that the same logs never take the
 * same knock or the same filling out twice. [kfzw] and [tables] give the knock split its level, weight and map.
 */
data class IntakeTempLogged(
    val fwftbrta: Map3d? = null,
    val kfzw: Map3d? = null,
    val tables: List<Pair<TableDefinition, Map3d>> = emptyList(),
    /** The logs of that revision, for the knock. */
    val knock: List<EngineLogSample> = emptyList(),
    /** False where that file cannot be read: nothing is taken from another one's values for these logs. */
    val readable: Boolean = true,
) {
    companion object {
        /**
         * [rows] by the file each was driven on, oldest revision first. [revisionOf] says which revision that is, and
         * [tablesOf] gives that revision's tables (of [definitions]), or null where it cannot be read. Both take null
         * for a log of no known revision, which the caller answers with the file on the car.
         */
        inline fun byFile(
            rows: List<IntakeTempRow>,
            definitions: IntakeTempTables,
            revisionOf: (IntakeTempRow) -> Int?,
            tablesOf: (revision: Int?) -> List<Pair<TableDefinition, Map3d>>?,
        ): List<IntakeTempLogged> =
            rows.groupBy(revisionOf).entries.sortedBy { it.key ?: Int.MAX_VALUE }.map { (revision, ofIt) ->
                val tables = tablesOf(revision)
                IntakeTempLogged(
                    tables?.firstOrNull { it.first.zAxis.address == definitions.fwftbrta?.first?.zAxis?.address }?.second,
                    tables?.firstOrNull { it.first.zAxis.address == definitions.kfzw?.first?.zAxis?.address }?.second,
                    tables.orEmpty(), ofIt.map { it.sample }, readable = tables != null,
                )
            }
    }
}

/** The logged knock against intake temperature, and whether the definition can say where KFZWWLNM acts. */
data class IntakeTempKnock(
    /** (°C, degrees of retard) of every full-load sample with an intake temperature. */
    val points: List<Pair<Double, Double>>,
    val weightMissing: Boolean,
)

/** A table's [proposed] values, as the BIN would store them, and why they are what they are; the axes are the BIN's. */
data class ProposedTable(val definition: TableDefinition, val current: Map3d, val proposed: Map3d, val note: String) {
    val changedCells: Int
        get() = current.zAxis.indices.sumOf { r -> current.zAxis[r].indices.count { c -> abs(current.zAxis[r][c] - proposed.zAxis[r][c]) > 1e-6 } }
}

/** What one engine speed asks for in the coldest air of KFTARX, today and with the proposal; pressures are hPa absolute. */
data class ColdRequest(
    val rpm: Double,
    /** What the file asks for at the reference temperature: LDRXN x KFTARX. */
    val referenceLoadPct: Double,
    val referencePressure: Double,
    val coldLoadPct: Double,
    val coldPressure: Double,
    val proposedColdLoadPct: Double,
    val proposedColdPressure: Double,
    val limit: ColdLimit
)

/** A cell of KFTARX, by its breakpoints. */
data class LoadCell(val rpm: Double, val iatC: Double)

/** A load set by hand that is above what [limit] allows there. */
data class OverLimit(val cell: LoadCell, val loadPct: Double, val limit: ColdLimit, val limitLoadPct: Double)

/**
 * Loads by engine speed (rows) and intake temperature (columns), whichever way round the BIN has KFTARX. [target] is what
 * the proposal asks for as KFTARX stores it, and [overLimit] the typed cells that ask for more than the car's limits.
 */
class LoadTables(val target: Map3d, val overLimit: List<OverLimit>)

/**
 * Boost-against-intake-temperature chart data for the Intake Temp page (`s4-Boost-Intake_Temp.png`).
 * Logged full-pedal boost points `(iatC, boostMbarOverAmbient)` alongside the theoretical
 * `sqrt((T_ref + 273.15) / (T + 273.15))` density scaling curve anchored at [referenceBoostMbar].
 */
data class BoostVsIatChartData(
    val referenceC: Double,
    val referenceBoostMbar: Double?,
    val loggedPointsMbar: List<Pair<Double, Double>>,
    val densityCurveMbar: List<Pair<Double, Double>>,
) {
    fun loggedPointsPsi(): List<Pair<Double, Double>> =
        loggedPointsMbar.map { (t, mbar) -> t to (mbar * 0.0145038) }

    fun densityCurvePsi(): List<Pair<Double, Double>> =
        densityCurveMbar.map { (t, mbar) -> t to (mbar * 0.0145038) }
}

data class IntakeTempResult(
    val referenceC: Double,
    val coldC: Double,
    val peakLoadPct: Double,
    val kftarx: ProposedTable?,
    /** The limit of every KFTARX cell, laid out as its values are. */
    val limits: List<List<ColdLimit>>,
    val fwftbrta: ProposedTable?,
    val ldiata: ProposedTable?,
    val kftarxzk: ProposedTable?,
    val kfzwwlnm: ProposedTable?,
    val knock: IntakeTempKnock?,
    val requests: List<ColdRequest>,
    val loads: LoadTables?,
    val densityFit: TemperatureFit?,
    val boostFit: TemperatureFit?,
    val coldRows: Int,
    val notes: List<String>
) {
    /** The tables in the order the page shows them. */
    val tables: List<ProposedTable> get() = listOfNotNull(kftarx, kftarxzk, ldiata, fwftbrta, kfzwwlnm)

    /** The tables this proposal changes. */
    val changed: List<ProposedTable> get() = tables.filter { it.changedCells > 0 }
}

/**
 * ME7's intake temperature calibration.
 *
 * The baseline is the ECU's own pressure model (BGSRM, BRLPSSOL; me7-raw.txt l.54322, l.130334): cold air fills the
 * cylinders better, so the same boost is more load. KFTARX x LDRXN (LDRLMX, l.142472) sets the load, so the KFTARX that
 * asks in the cold for the boost the file asks for at 20 °C leaves the wastegate, whose duty barely knows the temperature,
 * on the request, and the throttle open. That load is then held to what the car can take; no limit goes below the file's
 * own load at 20 °C, for warm air has it too.
 *
 * Logs refine the baseline where they say something: FWFTBRTA when load at the same boost moves with temperature unlike
 * the ECU assumes, LDIATA for how much more boost the same duty makes in the cold, and KFZWWLNM where warm air knocks
 * more than air at 20 to 30 °C. KFTARXZK, the load limit under knock control, follows KFTARX.
 */
object IntakeTempCalibrator {
    const val REFERENCE_C = 20.0
    /** Below it LDRXN is no boost limit but a ceiling above what the engine draws in by itself (LDRLMX, l.142497). */
    const val MIN_BOOST_RPM = 2000.0
    const val KNOCK_LIMIT_DEG = 3.0
    const val INJECTOR_DUTY_LIMIT_PCT = 85.0
    const val MAX_DENSITY_CORRECTION = 0.03
    private const val KNOCK_SHARE = 0.10
    private const val COLD_BELOW_REFERENCE_C = 5.0
    private const val MIN_ROWS = 10
    private const val RPM_WINDOW = 400.0
    /** A sample counts for the engine speed it is nearest to, but no further away than half the widest gap in KFTARX. */
    private const val CHART_RPM = 4000.0
    private const val CHART_RPM_WINDOW = 250.0
    private const val WARM_COOLANT_C = 90.0
    private const val STANDARD_PRESSURE = 1013.0
    internal const val MAX_LDIATA_TRIM_PCT = 15.0
    /** Fewer cold full-pedal samples near an engine speed than this do not show that it is free of knock. */
    private const val MIN_KNOCK_ROWS = 10
    /** A controller demand high enough that KFLDRL has turned it into duty where it controls at all. */
    private const val KFLDRL_KNEE_PCT = 30.0

    fun analyze(
        calibration: EcuCalibrationSnapshot,
        tables: IntakeTempTables,
        rows: List<IntakeTempRow>,
        peakLoadPct: Double? = null,
        /**
         * Loads set by hand. In air of the reference temperature and warmer, and below the speeds where the turbo sets the
         * load, they are the file's own request from then on, which colder air follows.
         */
        edits: Map<LoadCell, Double> = emptyMap(),
        typed: IntakeTempTyped = IntakeTempTyped(),
        /** The files the logs were driven on, oldest first, each with its own logs; empty takes the open one for all. */
        logged: List<IntakeTempLogged> = emptyList(),
        /** What a table reads back once a value is written to it. */
        stored: (TableDefinition, Double) -> Double = { _, value -> value }
    ): IntakeTempResult {
        fun propose(table: Pair<TableDefinition, Map3d>, change: Change): ProposedTable {
            val (definition, current) = table
            change.map.zAxis.forEachIndexed { r, row -> for (c in row.indices) if (row[c] != current.zAxis[r][c]) row[c] = stored(definition, row[c]) }
            return ProposedTable(definition, current, change.map, change.note)
        }
        /** As [stored], but never past a limit: rounding to the nearest count could cross one. */
        fun within(definition: TableDefinition, value: Double, atLeast: Double, atMost: Double): Double {
            val axis = definition.zAxis
            val nearest = stored(definition, value)
            return when {
                nearest > atMost + 1e-9 -> storedAtOrBelow(axis, atMost) { stored(definition, it) }
                nearest < atLeast - 1e-9 -> storedAtOrAbove(axis, atLeast) { stored(definition, it) }
                else -> nearest
            }
        }
        val notes = mutableListOf<String>()
        val kftarx = tables.kftarx?.second
        val ldrxn = calibration.ldrxn?.zAxis?.flatMap { it.asList() }?.filter { it.isFinite() && it > 0.0 }.orEmpty()
        val peak = peakLoadPct?.takeIf { it.isFinite() && it > 0.0 } ?: ldrxn.maxOrNull() ?: 0.0
        val iatAxis = kftarx?.let { if (EcuCalibrationSnapshot.isRpmOnXAxis(it)) it.yAxis else it.xAxis }
        val reference = iatAxis?.minByOrNull { abs(it - REFERENCE_C) } ?: REFERENCE_C
        val cold = iatAxis?.minOrNull() ?: 0.0
        if (tables.wrongAxis != null) {
            val reason = "This definition reads KFTARX with an axis the ECU does not use (0x${tables.wrongAxis.toString(16).uppercase(Locale.ROOT)}), " +
                "so values would land on the wrong engine speeds. Open the car with a definition that has the right one; for the 551M that is 8D0907551M-20190711.xdf."
            return IntakeTempResult(reference, cold, peak, null, emptyList(), null, null, null, null, null, emptyList(), null, null, null, 0, listOf(reason))
        }
        fun follows(cell: LoadCell) = cell.iatC < reference && cell.rpm >= MIN_BOOST_RPM
        val edits = edits + typed.kftarx.mapNotNull { (cell, factor) -> calibration.ldrxnAt(cell.rpm)?.let { cell to factor * it } }
        // The file as it asks for mild and warm air once the loads set by hand there are in it.
        val asked = kftarx?.let(::Map3d)?.also { map ->
            forEachCell(map) { cell, row, col ->
                val load = edits[cell]?.takeUnless { follows(cell) } ?: return@forEachCell
                map.zAxis[row][col] = stored(tables.kftarx.first, load / (calibration.ldrxnAt(cell.rpm) ?: return@forEachCell))
            }
        }
        // The logs' load was filled by the FWFTBRTA of the file they were driven on.
        val newest = logged.lastOrNull()
        val filled = newest?.fwftbrta ?: tables.fwftbrta?.second
        val base = calibration.copy(
            kftarx = asked ?: calibration.kftarx,
            fwftbrta = filled ?: calibration.fwftbrta,
        )

        val open = rows.filter { (_, _, s) ->
            s.iatLogged && s.throttlePct >= 90.0 && s.rpm >= 3000.0 && s.coolantC >= 65.0 && s.actualLoadPct > 60.0 &&
                s.actualMapMbar > s.baroMbar + 100.0
        }
        val densityFit = TemperatureFit.of(open.mapNotNull { densityPoint(it, base) }, reference)
        val boostFit = TemperatureFit.of(open.mapNotNull { boostPoint(it) }, reference)
        val coldRows = rows.count { (_, _, s) -> isFullPedal(s) && s.iatC <= reference - COLD_BELOW_REFERENCE_C && s.rpm >= MIN_BOOST_RPM }

        val fwftbrta = tables.fwftbrta?.let { table ->
            val from = filled ?: table.second
            // Without the file the logs were driven on, what they show may already be written.
            val change = proposeFwftbrta(from, densityFit.takeUnless { newest?.readable == false }, reference) { value, atLeast, atMost -> within(table.first, value, atLeast, atMost) }
            // A cell the logs do not move keeps what the open file holds, which may be a correction already written.
            val out = Map3d(table.second)
            out.zAxis.forEachIndexed { r, row ->
                for (c in row.indices) if (abs(change.map.zAxis[r][c] - from.zAxis[r][c]) > 1e-9) row[c] = change.map.zAxis[r][c]
            }
            applyTyped(out, typed.fwftbrta)
            propose(table, Change(out, change.note))
        }
        // The load is worked out with the filling that is written beside it.
        val model = if (fwftbrta != null) base.copy(fwftbrta = fwftbrta.proposed) else base

        val limits = mutableListOf<MutableList<ColdLimit>>()
        val requests = mutableListOf<ColdRequest>()
        val most = mutableMapOf<LoadCell, Pair<ColdLimit, Double>>()
        val proposedKftarx = if (kftarx == null || iatAxis == null || base.ldrxnAt(MIN_BOOST_RPM) == null) {
            notes += if (kftarx == null) "This definition has no KFTARX, so the load cannot follow the intake temperature." else "This definition has no LDRXN, so there is no load to correct."
            null
        } else {
            val rpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(kftarx)
            val rpms = if (rpmOnX) kftarx.xAxis else kftarx.yAxis
            val out = Map3d(asked!!)
            kftarx.zAxis.forEach { row -> limits += MutableList(row.size) { ColdLimit.UNCHANGED } }
            // KFLDHBN, the most the compressor may do, has its own value for every temperature (LDRLMX, l.142485).
            fun compressor(rpm: Double, iat: Double) = base.kfldhbnAt(rpm, iat)?.let { ColdLimit.PRESSURE_RATIO to loadAt(model, rpm, it * STANDARD_PRESSURE, iat) }
            val passed = mutableMapOf<ColdLimit, MutableList<Double>>()
            for (r in rpms.indices) {
                val rpm = rpms[r]
                val full = base.ldrxnAt(rpm) ?: continue
                val load = full * (base.kftarxAt(rpm, reference) ?: continue)
                for (cell in edits.keys) if (cell.rpm == rpm && !follows(cell)) {
                    (caps(base, rows, rpm, load, full, reference, peak).filter { it.first != ColdLimit.KNOCK } + listOfNotNull(compressor(rpm, cell.iatC)))
                        .minByOrNull { it.second }?.let { most[cell] = it }
                }
                if (rpm < MIN_BOOST_RPM) continue
                val referencePressure = pressure(model, rpm, load, reference)
                val caps = caps(base, rows, rpm, load, full, reference, peak)
                if (LoadCell(rpm, reference) !in edits) for ((limit, highest) in caps) if (highest < load) passed.getOrPut(limit) { mutableListOf() } += rpm
                for (t in iatAxis.indices) {
                    val iat = iatAxis[t]
                    val (row, col) = if (rpmOnX) t to r else r to t
                    if (iat < reference) {
                        val sameBoost = loadAt(model, rpm, referencePressure, iat)
                        val lowest = (caps + listOfNotNull(compressor(rpm, iat))).minByOrNull { it.second }
                        val (limit, allowed) = lowest?.takeIf { it.second < sameBoost } ?: (ColdLimit.SAME_BOOST to sameBoost)
                        val byHand = edits[LoadCell(rpm, iat)]
                        val factor = (byHand ?: maxOf(load, allowed)) / full
                        // A limit the mild-air load is already past holds nothing back.
                        val highest = lowest?.second?.takeIf { byHand == null && it >= load }
                        out.zAxis[row][col] = if (highest == null) factor else within(tables.kftarx.first, factor, Double.NEGATIVE_INFINITY, highest / full)
                        limits[row][col] = if (byHand == null) limit else ColdLimit.SET_BY_HAND
                        if (byHand != null) most[LoadCell(rpm, iat)] = limit to maxOf(load, allowed)
                    }
                    if (iat == cold) {
                        val now = full * kftarx.zAxis[row][col]
                        val next = full * out.zAxis[row][col]
                        requests += ColdRequest(rpm, load, referencePressure, now, pressure(base, rpm, now, iat), next, pressure(model, rpm, next, iat), limits[row][col])
                    }
                }
            }
            for ((limit, speeds) in passed) {
                notes += (if (limit == ColdLimit.PEAK_LOAD) "The file asks for more than ${"%.0f".format(Locale.ROOT, peak)} % in mild air already" else "The file's own load in mild air is past a limit already (${limit.label})") +
                    " at ${speeds.joinToString(", ") { "%.0f".format(Locale.ROOT, it) }} rpm. This page only limits what cold air adds; lower LDRXN to limit warm air too."
            }
            propose(tables.kftarx, Change(out, "The boost the file asks for at ${"%.0f".format(Locale.ROOT, reference)} °C, up to each engine speed's limit. Warmer air and engine speeds below ${"%.0f".format(Locale.ROOT, MIN_BOOST_RPM)} rpm stay as they are." +
                if (edits.isEmpty()) "" else " ${edits.size} ${if (edits.size == 1) "load is" else "loads are"} set by hand."))
        }
        val ldiata = tables.ldiata?.let { table ->
            val change = proposeLdiata(table.second, model, boostFit, reference, requests, notes)
            applyTyped(change.map, typed.ldiata)
            propose(table, change)
        }
        val kftarxzk = tables.kftarxzk?.let { companion ->
            val main = tables.kftarx?.second
            propose(companion, proposeKftarxzk(companion, main, proposedKftarx?.proposed ?: main, typed.kftarxzk, stored))
        }
        val (kfzwwlnm, knock) = proposeKfzwwlnm(tables, logged.ifEmpty { listOf(IntakeTempLogged(knock = rows.map { it.sample })) }, typed.kfzwwlnm, stored)

        if (logged.any { !it.readable }) {
            notes += "Logs whose revision cannot be read take nothing out of FWFTBRTA or KFZWWLNM."
        }
        val below = "%.0f".format(Locale.ROOT, reference - COLD_BELOW_REFERENCE_C)
        val unchecked = requests.filter { q -> coldPulls(rows, q.rpm, q.referenceLoadPct, reference).count { it.knockLogged } < MIN_KNOCK_ROWS }.map { it.rpm }
        notes += when {
            rows.isEmpty() -> "No logs: this is the ECU's own model. Check the first cold pulls for knock before trusting the extra load."
            unchecked.isEmpty() -> "$coldRows full-pedal samples below $below °C."
            else -> "$coldRows full-pedal samples below $below °C. Knock in cold air is not checked at ${unchecked.joinToString(", ") { "%.0f".format(Locale.ROOT, it) }} rpm: " +
                "too few of them there have dwkrz. Log cold pulls there before trusting the extra load."
        }
        val loads = proposedKftarx?.let { loadTables(it.proposed, base, edits, most) }
        return IntakeTempResult(reference, cold, peak, proposedKftarx, limits, fwftbrta, ldiata, kftarxzk, kfzwwlnm, knock, requests, loads, densityFit, boostFit, coldRows, notes)
    }

    /** Typed values of a curve over intake temperature, stored as one row or one column. */
    private fun applyTyped(curve: Map3d, typed: Map<Double, Double>) {
        if (typed.isEmpty()) return
        forEachTemperature(curve) { iat, value -> typed[iat] ?: value }
    }

    /** The KFTARX factor the ECU reads at [rpm] and [iatC]. */
    private fun factorAt(kftarx: Map3d, rpm: Double, iatC: Double): Double =
        if (EcuCalibrationSnapshot.isRpmOnXAxis(kftarx)) kftarx.lookup(rpm, iatC) else kftarx.lookup(iatC, rpm)

    /**
     * KFTARXZK, the load limit by intake temperature under knock control, follows KFTARX where KFTARX changes, by the
     * share of it the file holds there, and by [CalibrationDefaults.KFTARXZK_SHARE_OF_KFTARX] where the file holds none
     * below KFTARX. A lowered KFTARX never raises it. Without KFTARX to follow, only what is typed changes.
     */
    private fun proposeKftarxzk(
        companion: Pair<TableDefinition, Map3d>,
        file: Map3d?,
        proposed: Map3d?,
        typed: Map<LoadCell, Double>,
        stored: (TableDefinition, Double) -> Double,
    ): Change {
        val (definition, current) = companion
        val out = Map3d(current)
        forEachCell(current) { cell, row, col ->
            val byHand = typed[cell]
            if (byHand != null) {
                out.zAxis[row][col] = byHand
                return@forEachCell
            }
            if (file == null || proposed == null) return@forEachCell
            val before = factorAt(file, cell.rpm, cell.iatC)
            val after = factorAt(proposed, cell.rpm, cell.iatC)
            if (abs(after - before) <= 1e-9 || before <= 0.0) return@forEachCell
            val held = current.zAxis[row][col]
            val share = (held / before).takeIf { it < 1.0 - 1e-9 } ?: CalibrationDefaults.KFTARXZK_SHARE_OF_KFTARX
            val followed = share * after
            out.zAxis[row][col] = stored(definition, if (after < before) minOf(held, followed) else followed)
        }
        return Change(out, if (file == null) "" else "Follows KFTARX.")
    }

    /**
     * What warm air knocks more than air at 20 to 30 °C comes out of KFZWWLNM, from the engine speed it was logged at
     * ([Me7IatKnockSplit]). Each file's logs take from that file's own map, and timing is never given back, so the same
     * logs read again after a write take nothing more.
     */
    private fun proposeKfzwwlnm(
        tables: IntakeTempTables,
        logged: List<IntakeTempLogged>,
        typed: Map<LoadCell, Double>,
        stored: (TableDefinition, Double) -> Double,
    ): Pair<ProposedTable?, IntakeTempKnock?> {
        val (definition, current) = tables.kfzwwlnm ?: return null to null
        val out = Map3d(current)
        var weightMissing = false
        for (file in logged.filter { it.readable }) {
            val drivenOn = file.tables.takeIf { it.isNotEmpty() }
            val weight = if (drivenOn != null) Me7IatKnockSplit.weightMap(drivenOn) else tables.fzwwlrln
            if (weight == null) {
                weightMissing = true
                continue
            }
            val kfzw = file.kfzw ?: tables.kfzw?.second ?: continue
            val from = drivenOn?.let(Me7IatKnockSplit::offsetMap)?.second ?: current
            val split = Me7IatKnockSplit.split(file.knock, kfzw, drivenOn ?: listOf(tables.kfzwwlnm, weight))
            val pulls = Me7IatKnockSplit.projectExcessOntoKfzwwlnm(split, from)
            val atOrAbove = KfzwKnockOverlay.storable(definition.zAxis) { _, value -> stored(definition, value) }
            val pulled = Me7IatKnockSplit.applyToKfzwwlnm(from, pulls, atOrAbove)
            for (r in out.zAxis.indices) for (c in out.zAxis[r].indices) {
                if (pulls[r][c] > 0.0) out.zAxis[r][c] = minOf(out.zAxis[r][c], pulled.zAxis[r][c])
            }
        }
        forEachCell(out) { cell, row, col -> typed[cell]?.let { out.zAxis[row][col] = stored(definition, it) } }
        val points = logged.flatMap { it.knock }
            .filter { it.iatLogged && it.maxKnockRetardDeg.isFinite() && KfzwKnockOverlay.isEligible(it) }
            .map { it.iatC to abs(it.maxKnockRetardDeg) }
        return ProposedTable(definition, current, out, "Takes out the knock warm air adds.") to
            IntakeTempKnock(points, weightMissing)
    }

    private fun loadTables(kftarx: Map3d, cal: EcuCalibrationSnapshot, edits: Map<LoadCell, Double>, most: Map<LoadCell, Pair<ColdLimit, Double>>): LoadTables {
        val rpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(kftarx)
        val rpms = if (rpmOnX) kftarx.xAxis else kftarx.yAxis
        val temperatures = if (rpmOnX) kftarx.yAxis else kftarx.xAxis
        fun table(value: (Int, Int) -> Double) = Map3d(temperatures.clone(), rpms.clone(), Array(rpms.size) { r -> Array(temperatures.size) { t -> value(r, t) } })
        val target = table { r, t -> (cal.ldrxnAt(rpms[r]) ?: 0.0) * (if (rpmOnX) kftarx.zAxis[t][r] else kftarx.zAxis[r][t]) }
        val over = edits.keys.mapNotNull { cell ->
            val (limit, highest) = most[cell] ?: return@mapNotNull null
            val load = target.zAxis[rpms.indexOf(cell.rpm)][temperatures.indexOf(cell.iatC)]
            if (load > highest + 0.05) OverLimit(cell, load, limit, highest) else null
        }
        return LoadTables(target, over.sortedWith(compareBy({ it.cell.rpm }, { it.cell.iatC })))
    }

    /** The cells of a KFTARX, by its breakpoints. */
    fun cells(kftarx: Map3d): Set<LoadCell> = buildSet { forEachCell(kftarx) { cell, _, _ -> add(cell) } }

    private inline fun forEachCell(kftarx: Map3d, action: (LoadCell, Int, Int) -> Unit) {
        val rpmOnX = EcuCalibrationSnapshot.isRpmOnXAxis(kftarx)
        for (row in kftarx.zAxis.indices) for (col in kftarx.zAxis[row].indices) {
            action(if (rpmOnX) LoadCell(kftarx.xAxis[col], kftarx.yAxis[row]) else LoadCell(kftarx.yAxis[row], kftarx.xAxis[col]), row, col)
        }
    }

    /** pssol (hPa absolute at sea level) this BIN asks for at [loadPct]. */
    fun pressure(cal: EcuCalibrationSnapshot, rpm: Double, loadPct: Double, iatC: Double): Double {
        val me7 = cal.toMe7CalibrationSet()
        return Plsol.pssol(
            pu = STANDARD_PRESSURE, ps = STANDARD_PRESSURE, tans = iatC, tmot = WARM_COOLANT_C, kfurl = me7.kfurlAt(rpm), rlsol = loadPct,
            kfprg = me7.kfprgAt(rpm), fpbrkds = me7.kfpbrkAt(loadPct, rpm), ftbr = cal.ftbrAt(rpm, loadPct, iatC, WARM_COOLANT_C)
        )
    }

    /** The load that needs [pressure]: [pressure] solved the other way round. */
    private fun loadAt(cal: EcuCalibrationSnapshot, rpm: Double, pressure: Double, iatC: Double): Double {
        var low = 10.0
        var high = 480.0
        repeat(40) { val mid = (low + high) / 2; if (pressure(cal, rpm, mid, iatC) < pressure) low = mid else high = mid }
        return (low + high) / 2
    }

    // ── What the car can take ────────────────────────────────────────────

    /** Every limit on the load at [rpm]; [load] is what the file asks for in mild air and [full] LDRXN. */
    private fun caps(cal: EcuCalibrationSnapshot, rows: List<IntakeTempRow>, rpm: Double, load: Double, full: Double, referenceC: Double, peak: Double): List<Pair<ColdLimit, Double>> {
        val near = pulls(rows, rpm, load)
        val cold = coldPulls(rows, rpm, load, referenceC).filter { it.knockLogged }
        return buildList {
            add(ColdLimit.PEAK_LOAD to peak)
            if (cold.isNotEmpty() && cold.count { it.maxKnockRetardDeg >= KNOCK_LIMIT_DEG } >= KNOCK_SHARE * cold.size) add(ColdLimit.KNOCK to full)
            near.filter { it.injectionTimeMs > 0.0 }.takeIf { it.size >= MIN_ROWS }?.let { injected ->
                add(ColdLimit.INJECTORS to median(injected.map { it.actualLoadPct * INJECTOR_DUTY_LIMIT_PCT / (it.injectionTimeMs * it.rpm / 1200.0) }))
            }
            // 100 % load is 1.2929 g of air per litre, taken in every other turn of the engine.
            val meterTop = cal.mlhfm?.zAxis?.flatMap { it.asList() }?.filter { it.isFinite() }?.maxOrNull()?.takeIf { it > 100.0 }
            if (meterTop != null) add(ColdLimit.AIRFLOW_METER to 100.0 * (meterTop / 3.6) / (cal.displacementLiters * 1.2929 * rpm / 120.0))
            cal.kfmirlMaxLoadAt(rpm)?.let { add(ColdLimit.LOAD_REQUEST to it) }
        }
    }

    /** The full-pedal samples near [rpm] at about the load the file asks for there. */
    private fun pulls(rows: List<IntakeTempRow>, rpm: Double, load: Double): List<EngineLogSample> =
        rows.map { it.sample }.filter { abs(it.rpm - rpm) <= RPM_WINDOW && isFullPedal(it) && it.actualLoadPct >= 0.75 * load }

    private fun coldPulls(rows: List<IntakeTempRow>, rpm: Double, load: Double, referenceC: Double): List<EngineLogSample> =
        pulls(rows, rpm, load).filter { it.iatC <= referenceC - COLD_BELOW_REFERENCE_C }

    internal fun isFullPedal(s: EngineLogSample): Boolean =
        (if (s.pedalPct.isFinite()) s.pedalPct else s.throttlePct) >= 90.0

    // ── What the logs say about temperature ──────────────────────────────

    /** Measured load per hPa of cylinder pressure against what ftbr makes of the same sample. */
    private fun densityPoint(row: IntakeTempRow, cal: EcuCalibrationSnapshot): TemperatureFit.Companion.Point? {
        val s = row.sample
        val model = Rlsol.rlsol(
            pu = s.baroMbar, ps = s.actualMapMbar, tans = s.iatC, tmot = s.coolantC, kfurl = cal.toMe7CalibrationSet().kfurlAt(s.rpm),
            plsol = s.actualMapMbar, kfprg = cal.toMe7CalibrationSet().kfprgAt(s.rpm), fpbrkds = cal.toMe7CalibrationSet().kfpbrkAt(s.actualLoadPct, s.rpm),
            ftbr = cal.ftbrAt(s.rpm, s.actualLoadPct, s.iatC, s.coolantC)
        )
        if (!model.isFinite() || model <= 0.0) return null
        return TemperatureFit.Companion.Point(row.tune, row.log, Math.round(s.rpm / 300) to Math.round(s.actualMapMbar / 150), s.iatC, ln(s.actualLoadPct / model))
    }

    /** Boost at the same duty and engine speed, against the square root of density the simulator's turbo follows. */
    private fun boostPoint(row: IntakeTempRow): TemperatureFit.Companion.Point? {
        val s = row.sample
        if (s.wgdcPct !in 5.0..93.0) return null
        val boost = (s.actualMapMbar - s.baroMbar) / turboResponse(s.iatC, REFERENCE_C)
        return TemperatureFit.Companion.Point(row.tune, row.log, Math.round(s.rpm / 300) to Math.round(s.wgdcPct / 6), s.iatC, ln(boost))
    }

    /** How much more boost the same duty makes at [iatC] than at [referenceC]: as in TurboPlantModel. */
    internal fun turboResponse(iatC: Double, referenceC: Double): Double = sqrt((referenceC + 273.15) / (iatC + 273.15))

    /**
     * Theoretical constant-air-mass turbo density curve `B(T) = B_ref * sqrt((T_ref + 273.15) / (T + 273.15))`
     * over [temperaturesC], matching `TurboPlantModel` and the `Boost against intake temperature` chart.
     */
    fun densityCurve(
        referenceBoostMbar: Double,
        referenceC: Double = REFERENCE_C,
        temperaturesC: List<Double> = (-10..70 step 5).map { it.toDouble() },
    ): List<Pair<Double, Double>> {
        if (!referenceBoostMbar.isFinite() || referenceBoostMbar <= 0.0) return emptyList()
        return temperaturesC.filter { it.isFinite() && it > -273.0 }.map { t ->
            t to (referenceBoostMbar * turboResponse(t, referenceC))
        }
    }

    /**
     * Builds the `Boost against intake temperature` chart data from [calibration] and [rows]:
     * full-pedal logged boost `(iatC, pvdks - baro)` points within 250 rpm of 4000 and the theoretical `sqrt(T_ref / T)`
     * density curve anchored at 4000 rpm target boost (or median logged boost near [referenceC]
     * when `LDRXN` is absent).
     */
    fun boostVsIatChart(
        calibration: EcuCalibrationSnapshot,
        rows: List<IntakeTempRow>,
        referenceC: Double = REFERENCE_C,
    ): BoostVsIatChartData {
        val calRefBoost = calibration.ldrxnAt(CHART_RPM)?.let { load ->
            val factor = calibration.kftarxAt(CHART_RPM, referenceC) ?: 1.0
            (pressure(calibration, CHART_RPM, load * factor, referenceC) - STANDARD_PRESSURE)
                .takeIf { it.isFinite() && it > 0.0 }
        }
        return boostVsIatChart(rows, referenceC, calRefBoost)
    }

    /**
     * The logged full-pedal boost against intake temperature, with the square-root curve through [fileBoostMbar], what
     * the file asks at the reference temperature; without it, through what the logs made near that temperature.
     */
    fun boostVsIatChart(
        rows: List<IntakeTempRow>,
        referenceC: Double = REFERENCE_C,
        fileBoostMbar: Double? = null,
    ): BoostVsIatChartData {
        val samples = rows.map { it.sample }
            .filter { s ->
                s.iatLogged && isFullPedal(s) && s.rpm >= 2500.0 &&
                    s.baroMbar > 0.0 && s.actualMapMbar.isFinite()
            }
        val logged = samples.map { s -> s.iatC to (s.actualMapMbar - s.baroMbar) }

        val atChartRpm = logged.filterIndexed { i, _ -> abs(samples[i].rpm - CHART_RPM) <= CHART_RPM_WINDOW }
        val anchor = atChartRpm.ifEmpty { logged }
        val refBoost = fileBoostMbar ?: anchor
            .filter { (t, _) -> abs(t - referenceC) <= 10.0 }
            .ifEmpty { anchor }
            .map { it.second }
            .takeIf { it.isNotEmpty() }
            ?.let(::median)

        val minT = ((logged.minOfOrNull { it.first } ?: -10.0).coerceAtMost(-10.0) / 5.0).toInt() * 5
        val maxT = (((logged.maxOfOrNull { it.first } ?: 70.0).coerceAtLeast(70.0) / 5.0).toInt() + 1) * 5
        val temps = (minT.coerceAtLeast(-30)..maxT.coerceAtMost(100) step 5).map { it.toDouble() }
        val curve = if (refBoost != null && refBoost.isFinite() && refBoost > 0.0) {
            densityCurve(refBoost, referenceC, temps)
        } else {
            emptyList()
        }
        return BoostVsIatChartData(
            referenceC = referenceC,
            referenceBoostMbar = refBoost,
            loggedPointsMbar = atChartRpm,
            densityCurveMbar = curve,
        )
    }

    // ── The other tables ─────────────────────────────────────────────────

    private class Change(val map: Map3d, val note: String)

    private fun proposeFwftbrta(
        current: Map3d,
        fit: TemperatureFit?,
        referenceC: Double,
        within: (value: Double, atLeast: Double, atMost: Double) -> Double,
    ): Change {
        val out = Map3d(current)
        val note = when {
            fit == null -> "Unchanged: no tune's logs span ${"%.0f".format(Locale.ROOT, TemperatureFit.MIN_SPAN_C)} °C of intake temperature."
            fit.logs < TemperatureFit.MIN_LOGS -> "Unchanged: it takes at least ${TemperatureFit.MIN_LOGS} logs of different temperatures to tell, and there are ${fit.logs} logs."
            !fit.significant -> "Unchanged: load at the same boost follows the ECU's model within the scatter (${percent(fit)}, ${fit.logs} logs)."
            else -> {
                // To the breakpoint below the coldest log, or the curve would fall short of the correction between the two.
                val edge = (if (out.xAxis.size > 1) out.xAxis else out.yAxis).filter { it <= fit.coldestC }.maxOrNull() ?: fit.coldestC
                val atReference = EcuCalibrationSnapshot.lookup1d(current, referenceC) ?: return Change(out, "Unchanged: FWFTBRTA is not a curve over temperature.")
                forEachTemperature(out) { iat, value ->
                    if (iat >= referenceC) value
                    else {
                        // The logs go on asking until all of their difference is written, so the limit also counts from the ECU's standard curve.
                        val usual = atReference * standardFilling(iat) / standardFilling(referenceC)
                        val atLeast = maxOf(value * (1 - MAX_DENSITY_CORRECTION), minOf(value, usual * (1 - MAX_DENSITY_CORRECTION)))
                        val atMost = minOf(value * (1 + MAX_DENSITY_CORRECTION), maxOf(value, usual * (1 + MAX_DENSITY_CORRECTION)))
                        within((value * fit.factor(iat, referenceC, edge)).coerceIn(atLeast, atMost), atLeast, atMost)
                    }
                }
                "Load at the same boost differs from the ECU's model by ${percent(fit)} (${fit.logs} logs)."
            }
        }
        return Change(out, note)
    }

    /** The straight line FWFTBRTA follows by the Funktionsrahmen (BGSRM). */
    private fun standardFilling(iatC: Double): Double = (iatC + 673.425) / 731.334

    /**
     * KFLDIMX already gives the integrator less when less boost is asked for (LDRPID, l.144417), so LDIATA only has to
     * take out what the turbo makes on top in cold air at the same duty.
     */
    private fun proposeLdiata(current: Map3d, cal: EcuCalibrationSnapshot, fit: TemperatureFit?, referenceC: Double, requests: List<ColdRequest>, notes: MutableList<String>): Change {
        val measured = fit?.takeIf { it.significant }
        val step = 50.0
        val around = requests.filter { controls(cal, it.rpm) }.mapNotNull { q ->
            val boost = q.referencePressure - STANDARD_PRESSURE
            val low = cal.kfldimxAt(q.rpm, boost - step, boost - step + STANDARD_PRESSURE)
            val high = cal.kfldimxAt(q.rpm, boost + step, boost + step + STANDARD_PRESSURE)
            if (low == null || high == null) null else Triple(boost, low, high)
        }
        val perHpa = around.filter { (boost, low, high) -> boost >= step && high > low }.map { (boost, low, high) -> boost * (high - low) / (2 * step) }
        if (perHpa.isEmpty()) {
            val spring = around.isNotEmpty() && around.all { (_, _, high) -> high <= 0.0 }
            return Change(
                Map3d(current),
                if (spring) "Unchanged: KFLDIMX gives no duty at the boost this file asks for, so there is nothing to take out."
                else "Unchanged: KFLDIMX does not say how much duty a change of boost takes."
            )
        }
        val duty = median(perHpa)
        val atReference = EcuCalibrationSnapshot.lookup1d(current, referenceC) ?: return Change(Map3d(current), "Unchanged: LDIATA is not a curve over temperature.")
        val out = Map3d(current)
        forEachTemperature(out) { iat, value ->
            if (iat >= referenceC) value
            else {
                val more = turboResponse(iat, referenceC) * (measured?.factor(iat, referenceC) ?: 1.0) - 1.0
                atReference - (duty * more).coerceIn(0.0, MAX_LDIATA_TRIM_PCT)
            }
        }
        val shut = requests.filterNot { controls(cal, it.rpm) }.map { it.rpm }
        if (shut.isNotEmpty()) notes += "KFLDRL holds the wastegate at one duty up to ${"%.0f".format(Locale.ROOT, shut.max())} rpm, so LDIATA cannot act there."
        return Change(
            out,
            if (measured != null) "Takes out the extra boost the same duty made in the cold (${measured.logs} logs)."
            else "Takes out the extra boost the same duty makes in denser air."
        )
    }

    /** Whether KFLDRL turns a change of the controller's demand into one of the wastegate's duty at [rpm]. */
    private fun controls(cal: EcuCalibrationSnapshot, rpm: Double): Boolean {
        val shut = cal.kfldrlAt(rpm, 0.0) ?: return false
        return (cal.kfldrlAt(rpm, KFLDRL_KNEE_PCT) ?: shut) - shut >= 5.0
    }

    private inline fun forEachTemperature(map: Map3d, value: (Double, Double) -> Double) {
        val onX = map.xAxis.size > 1
        val axis = if (onX) map.xAxis else map.yAxis
        for (i in axis.indices) if (onX) map.zAxis[0][i] = value(axis[i], map.zAxis[0][i]) else map.zAxis[i][0] = value(axis[i], map.zAxis[i][0])
    }

    private fun percent(fit: TemperatureFit): String = "%+.1f ± %.1f %% per 10 °C".format(Locale.ROOT, fit.perC * 1000, fit.se * 1000)

    internal fun median(values: List<Double>): Double = values.sorted().let { if (it.size % 2 == 1) it[it.size / 2] else (it[it.size / 2 - 1] + it[it.size / 2]) / 2 }
}

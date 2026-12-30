package domain.model.intaketemp

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.CalibrationDefaults
import domain.model.boostrequest.Ds1Fuel
import domain.model.boostrequest.Ds1LimitFile
import domain.model.boostrequest.Ds1LoadTable
import domain.model.boostrequest.ValueStorage
import java.util.Locale
import kotlin.math.abs

/** The MED17 Intake Temp tables as the open definition holds them. */
data class Med17IntakeTables(
    /** LDIATA, the I-limit offset by intake temperature. */
    val ldiata: Pair<TableDefinition, Map3d>?,
    /** The file's I-limit offset by outside-air temperature and engine speed. */
    val outsideAir: Pair<TableDefinition, Map3d>?,
    /** The load limit by intake manifold temperature, of each map switch and fuel or of a stock file. */
    val limits: Ds1LimitFile,
)

/** What was typed over the new values, by each table's breakpoints; the load limit for each map switch of its own. */
data class Med17IntakeTyped(
    /** (intake °C) to % duty. */
    val ldiata: Map<Double, Double> = emptyMap(),
    /** (x breakpoint, y breakpoint) to % duty. */
    val outsideAir: Map<Pair<Double, Double>, Double> = emptyMap(),
    /** Map switch to (intake °C, rpm) to % load. */
    val load: Map<Int, Map<Pair<Double, Double>, Double>> = emptyMap(),
)

/** The load limit of one fuel of the picked map switch, as it would be written; `loads[intake][rpm]`. */
class Med17LoadView(
    val fuel: Ds1Fuel,
    val table: Ds1LoadTable,
    val loads: List<List<Double>>,
    val changed: Set<Pair<Int, Int>>,
)

data class Med17IntakeProposal(
    val ldiata: ProposedTable?,
    val outsideAir: ProposedTable?,
    val loads: List<Med17LoadView>,
    /** The duty the logs hold the requested boost with at 20 °C, or null where none does. */
    val dutyOnTarget: Double?,
    val writes: List<Pair<TableDefinition, Map3d>>,
    /** What [writes] change, by what each is. */
    val changedNames: List<String>,
    val refusal: String?,
)

/**
 * MED17's intake temperature calibration. The same duty makes more boost in cold air, so below 20 °C LDIATA comes down
 * by what the duty on target is worth under the square-root correction, as on ME7. No log says how much load to pull
 * when the manifold is hot, and none gives the outside-air offset: both tables stay as the file has them unless typed.
 */
object Med17IntakeTemp {
    const val LDIATA = "LDIATA"
    const val OUTSIDE_AIR = "BstCtl_rIntglLimAmbT_M"
    const val LDIATA_NAME = "LDIATA"
    const val OUTSIDE_AIR_NAME = "I-limit by outside air"
    const val LOAD_NAME = "Load limit"

    private const val MIN_RPM = 2500.0
    private const val WARM_COOLANT_C = 70.0

    fun resolve(tables: List<Pair<TableDefinition, Map3d>>): Med17IntakeTables {
        fun named(symbol: String) = tables.firstOrNull { (definition, map) ->
            val title = definition.tableName.trim()
            val described = definition.tableDescription.trim().substringBefore(' ')
            map.zAxis.sumOf { it.size } > 1 && (described.equals(symbol, true) || title.equals(symbol, true) ||
                title.startsWith("$symbol ", true))
        }
        return Med17IntakeTables(named(LDIATA), named(OUTSIDE_AIR), Ds1LimitFile.resolve(tables))
    }

    /**
     * The median duty of the warm full-pedal samples that are on the requested boost, each as it would be at 20 °C;
     * null where no log shows one.
     */
    fun dutyOnTarget(rows: List<IntakeTempRow>): Double? = rows.map { it.sample }
        .filter { s ->
            s.iatLogged && IntakeTempCalibrator.isFullPedal(s) && s.rpm >= MIN_RPM &&
                (!s.coolantLogged || s.coolantC >= WARM_COOLANT_C) && s.wgdcPct.isFinite() && s.wgdcPct > 0.0 &&
                s.requestedMapMbar.isFinite() && s.actualMapMbar.isFinite() &&
                abs(s.actualMapMbar - s.requestedMapMbar) <= CalibrationDefaults.MED17_ON_TARGET_BOOST_MBAR
        }
        .map { it.wgdcPct * IntakeTempCalibrator.turboResponse(it.iatC, IntakeTempCalibrator.REFERENCE_C) }
        .takeIf { it.isNotEmpty() }
        ?.let(IntakeTempCalibrator::median)

    fun propose(
        tables: Med17IntakeTables,
        rows: List<IntakeTempRow>,
        typed: Med17IntakeTyped,
        picked: Int,
        allSwitches: Boolean,
        storage: ValueStorage,
    ): Med17IntakeProposal {
        var refusal: String? = null
        fun refuse(reason: String) {
            if (refusal == null) refusal = reason
        }

        /** [asked] as [definition] stores it; a value the file already holds keeps its bytes. */
        fun stored(definition: TableDefinition, asked: Double, held: Double): Double {
            if (abs(asked - held) <= 1e-9) return held
            val range = storage.range(definition.zAxis)
            if (!asked.isFinite() || (range != null && (asked < range.start || asked > range.endInclusive))) {
                refuse(
                    "${definition.tableName} stores ${two(range?.start ?: 0.0)} to ${two(range?.endInclusive ?: 0.0)}, " +
                        "not ${two(asked)}"
                )
                return asked
            }
            return storage.stored(definition.zAxis, asked)
        }

        val writes = mutableListOf<Pair<TableDefinition, Map3d>>()
        val names = mutableListOf<String>()

        val duty = dutyOnTarget(rows)
        val ldiata = tables.ldiata?.let { (definition, current) ->
            val onX = current.xAxis.size > 1
            val axis = (if (onX) current.xAxis else current.yAxis).toList()
            val values = axis.indices.map { if (onX) current.zAxis[0][it] else current.zAxis[it][0] }
            // The first breakpoint the rule leaves alone anchors the cold ones, so a second write changes nothing.
            val anchor = axis.indices.filter { axis[it] >= IntakeTempCalibrator.REFERENCE_C }.minByOrNull { axis[it] }
                ?: axis.indices.maxByOrNull { axis[it] }
            val out = axis.indices.map { i ->
                val iat = axis[i]
                val calculated = if (duty == null || anchor == null || iat >= IntakeTempCalibrator.REFERENCE_C || i == anchor) {
                    values[i]
                } else {
                    val more = IntakeTempCalibrator.turboResponse(iat, IntakeTempCalibrator.REFERENCE_C) - 1.0
                    values[anchor] - (duty * more).coerceIn(0.0, IntakeTempCalibrator.MAX_LDIATA_TRIM_PCT)
                }
                stored(definition, typed.ldiata[iat] ?: calculated, values[i])
            }
            val proposed = Map3d(current)
            out.forEachIndexed { i, value -> if (onX) proposed.zAxis[0][i] = value else proposed.zAxis[i][0] = value }
            val note = if (duty == null) "No log holds the boost on target, so LDIATA stays."
            else "Takes out the extra boost ${two(duty)} % duty makes in denser air."
            ProposedTable(definition, current, proposed, note)
        }

        val outsideAir = tables.outsideAir?.let { (definition, current) ->
            val proposed = Map3d(current)
            for (r in proposed.zAxis.indices) for (c in proposed.zAxis[r].indices) {
                val value = typed.outsideAir[current.xAxis[c] to current.yAxis[r]] ?: continue
                proposed.zAxis[r][c] = stored(definition, value, current.zAxis[r][c])
            }
            ProposedTable(definition, current, proposed, "As the file has it.")
        }

        listOfNotNull(ldiata?.let { it to LDIATA_NAME }, outsideAir?.let { it to OUTSIDE_AIR_NAME })
            .filter { it.first.changedCells > 0 }
            .forEach { (table, name) ->
                writes += table.definition to table.proposed
                names += name
            }

        val file = tables.limits
        val cells = typed.load[picked].orEmpty()
        fun loadsWith(table: Ds1LoadTable): List<List<Double>> = table.intakeC.mapIndexed { t, iat ->
            table.rpm.mapIndexed { r, rpm ->
                val held = table.loads[t][r]
                cells[iat to rpm]?.let { stored(table.definition, it, held) } ?: held
            }
        }
        val views = file.fuels.mapNotNull { fuel ->
            val table = file.load[fuel to picked] ?: return@mapNotNull null
            val loads = loadsWith(table)
            val changed = buildSet {
                loads.forEachIndexed { t, row -> row.forEachIndexed { r, value -> if (value != table.loads[t][r]) add(t to r) } }
            }
            Med17LoadView(fuel, table, loads, changed)
        }
        if (cells.isNotEmpty()) {
            val lead = views.firstOrNull()?.table
            // What leaves the picked switch as it is leaves every switch as it is.
            val changesPicked = views.any { it.changed.isNotEmpty() }
            val targets = if (allSwitches && !file.stock && changesPicked) (0 until Ds1LimitFile.SWITCH_COUNT).toList()
            else listOf(picked)
            var loadChanged = false
            for (switch in targets) for (fuel in file.fuels) {
                val table = file.load[fuel to switch]
                val problem = file.problem(Ds1LimitFile.LOAD, fuel, switch)
                if (table == null || problem != null) {
                    refuse(problem ?: "${Ds1LimitFile.LOAD} is not in this definition")
                    continue
                }
                if (lead != null && (table.rpm != lead.rpm || table.intakeC != lead.intakeC)) {
                    refuse("Map switch $switch ${fuel.label}: ${Ds1LimitFile.LOAD} is on other axes than map switch $picked")
                    continue
                }
                val loads = loadsWith(table)
                if (loads == table.loads) continue
                writes += table.definition to table.withLoads(loads)
                loadChanged = true
            }
            if (loadChanged) names += LOAD_NAME
        }

        return Med17IntakeProposal(ldiata, outsideAir, views, duty, writes, names, refusal)
    }

    private fun two(value: Double) = String.format(Locale.ROOT, "%.2f", value).removeSuffix(".00")
}

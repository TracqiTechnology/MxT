package domain.model.boostrequest

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.project.MapAssignment
import domain.math.storedAtOrAbove
import domain.math.map.Map3d
import domain.model.me7.Me7ProtectionMaps
import domain.model.calibration.MapSlotResolver
import domain.model.rlsol.Rlsol
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.port.CalibrationMapSlot
import java.util.Locale

/*
 * Boost Request on an engine with an LDRXN curve (ME7, MED9): the tuner asks for boost, and LDRXN is the load it
 * takes, by the FR's relative-load relation (Rlsol: me7-raw.txt l.54322, l.54365-54368, l.130334-130343).
 * KFLDHBN is the highest compressor pressure ratio over engine speed and intake temperature; times ambient pressure
 * it is the highest absolute boost (l.142485-142510). LDRXNZK is about 15 % below LDRXN (l.142595-142597).
 */

private const val KNOCK_OF_PRIMARY = 0.85
private const val COOLANT_C = 96.0
/** The ambient pressure the ceiling's ratio is worked at; at altitude the ECU then holds that same ratio. */
private const val SEA_LEVEL_MBAR = 1013.0
/** The rounding of the load to pressure conversion, nothing a tuner types. */
private const val CEILING_SLACK_MBAR = 1e-6

/** KFLDHBN read as engine speed across and intake temperature down, whichever way round the file stores it. */
class CeilingTable(
    val definition: TableDefinition,
    val native: Map3d,
    val rpm: List<Double>,
    val intakeC: List<Double>,
    /** `ratios[intake][rpm]` */
    val ratios: List<List<Double>>,
    private val rpmInColumns: Boolean,
    /** Other ratio tables of the same name, at other addresses. */
    val others: List<String> = emptyList(),
) {
    fun withRatios(updated: List<List<Double>>): Map3d {
        val z = if (rpmInColumns) {
            Array(intakeC.size) { t -> Array(rpm.size) { r -> updated[t][r] } }
        } else {
            Array(rpm.size) { r -> Array(intakeC.size) { t -> updated[t][r] } }
        }
        return Map3d(native.xAxis, native.yAxis, z)
    }

    /** The ratio the ECU reads at [rpm] and [iatC] from [table], held at the table's edges. */
    fun ratioAt(table: List<List<Double>>, atRpm: Double, iatC: Double): Double =
        Map3d(
            rpm.toTypedArray(), intakeC.toTypedArray(),
            Array(intakeC.size) { t -> table[t].toTypedArray() }
        ).lookup(atRpm, iatC)

    val identity: String get() = identityOf(definition, native)
}

/** The maps of the open file the request is worked out from and written to. */
class LoadRequestFile(
    val ldrxn: Resolved<RpmCurve>,
    val knock: Resolved<RpmCurve>,
    val ceiling: Resolved<CeilingTable>,
    /** KFURL over engine speed as the file holds it; null where it has none. */
    val tableKfurl: ((Double) -> Double)?,
    /** KFPRG over engine speed, or the default where the file has none. */
    val kfprg: (Double) -> Double,
    /** Where KFMIOP's load axis ends: the most load the torque structure can be asked for. */
    val loadAxisEnd: Double?,
) {
    companion object {
        fun resolve(
            platform: EcuPlatform,
            tables: List<Pair<TableDefinition, Map3d>>,
            selectedMaps: Map<String, MapAssignment>,
            hack5120: Boolean,
        ): LoadRequestFile {
            val snapshot = EcuCalibrationSnapshot.fromMapList(
                mapList = tables, platform = platform, label = "file", hack5120 = hack5120, selectedMaps = selectedMaps
            )
            val calibration = snapshot.toMe7CalibrationSet()
            return LoadRequestFile(
                ldrxn = resolveCurve(tables, "LDRXN", listOf("LDRXN", "LDXRN")),
                knock = resolveCurve(tables, "LDRXNZK", listOf("LDRXNZK", "LDXRNZK")),
                ceiling = resolveCeiling(tables, selectedMaps),
                tableKfurl = snapshot.kfurl?.let { { rpm: Double -> calibration.kfurlAt(rpm) } },
                kfprg = calibration::kfprgAt,
                loadAxisEnd = snapshot.kfmiopMaxLoadAxis(),
            )
        }

        private fun resolveCurve(
            tables: List<Pair<TableDefinition, Map3d>>,
            name: String,
            symbols: List<String>,
        ): Resolved<RpmCurve> {
            val named = tables.filter { (d, _) ->
                !isAxisOrPointerView(d) && symbols.any { namesSymbol(d.tableName, it) }
            }
            if (named.isEmpty()) return Resolved.Absent
            val views = named.filterNot { isPressureView(it.first) || it.first.tableDescription.contains("psi", true) }
            if (views.isEmpty()) return Resolved.Unusable("$name is only in pressure units in this definition")
            if (views.distinctBy { it.first.zAxis.address }.size > 1) {
                return Resolved.Unusable("$name is in this definition at more than one address")
            }
            val (definition, map) = views.first()
            val rpm: List<Double>
            val values: List<Double>
            when {
                map.zAxis.size == 1 && map.zAxis[0].size == map.xAxis.size && map.xAxis.size >= 2 -> {
                    rpm = map.xAxis.toList()
                    values = map.zAxis[0].toList()
                }
                map.zAxis.size == map.yAxis.size && map.yAxis.size >= 2 && map.zAxis.all { it.size == 1 } -> {
                    rpm = map.yAxis.toList()
                    values = map.zAxis.map { it[0] }
                }
                else -> return Resolved.Unusable("$name in this definition is not a curve over engine speed")
            }
            if (!isAscending(rpm) || rpm.first() < 0.0 || values.any { !it.isFinite() }) {
                return Resolved.Unusable("$name in this definition has no usable engine speed axis")
            }
            return Resolved.Found(RpmCurve(definition, map, rpm, values))
        }

        private fun resolveCeiling(
            tables: List<Pair<TableDefinition, Map3d>>,
            selectedMaps: Map<String, MapAssignment>,
        ): Resolved<CeilingTable> {
            val assigned = MapSlotResolver.resolve(selectedMaps[CalibrationMapSlot.KFLDHBN.storageKey], tables)
            val named = tables.filter { (d, _) -> !isAxisOrPointerView(d) && namesSymbol(d.tableName, "KFLDHBN") }
            val chosen = assigned
                ?: Me7ProtectionMaps.resolve(tables, Me7ProtectionMaps.Me7MapSpec.KFLDHBN)
                ?: named.firstOrNull { !isPressureView(it.first) }
                ?: named.firstOrNull()
                ?: return Resolved.Absent
            val (definition, map) = chosen
            if (isPressureView(definition) || definition.tableDescription.contains("psi", true)) {
                return Resolved.Unusable("KFLDHBN is only in pressure units in this definition")
            }
            // A 16-bit patch definition lists the 8-bit table as well: the page says which of them it writes.
            val others = named
                .filter { !isPressureView(it.first) && it.first.zAxis.address != definition.zAxis.address }
                .map { it.first.tableName }.distinct()
            if (map.zAxis.size < 2 || map.zAxis[0].size < 2 || map.yAxis.size != map.zAxis.size ||
                map.xAxis.size != map.zAxis[0].size || map.zAxis.any { row -> row.any { !it.isFinite() || it !in 0.0..8.0 } }
            ) {
                return Resolved.Unusable("KFLDHBN in this definition is not a table of pressure ratios")
            }
            val rpmInColumns = map.xAxis.max() > map.yAxis.max()
            val rpm = (if (rpmInColumns) map.xAxis else map.yAxis).toList()
            val intake = (if (rpmInColumns) map.yAxis else map.xAxis).toList()
            if (!isAscending(rpm) || !isAscending(intake)) {
                return Resolved.Unusable("KFLDHBN in this definition has no usable axes")
            }
            val ratios = intake.indices.map { t ->
                rpm.indices.map { r -> if (rpmInColumns) map.zAxis[t][r] else map.zAxis[r][t] }
            }
            return Resolved.Found(CeilingTable(definition, map, rpm, intake, ratios, rpmInColumns, others))
        }
    }
}

/** What the conversion between boost and load uses; an entry that cannot be read is NaN. */
data class RequestConditions(
    val baroMbar: Double,
    val intakeC: Double,
    /** The page's KFURL, used where the file has none or the tuner has typed their own. */
    val kfurl: Double,
    val useTableKfurl: Boolean,
) {
    val valid: Boolean
        get() = baroMbar.isFinite() && baroMbar > 0.0 && intakeC.isFinite() && intakeC > -273.0 &&
            kfurl.isFinite() && kfurl > 0.0
}

/** Boost and load at one engine speed, without the display clamps. */
class LoadConversion(private val file: LoadRequestFile, private val conditions: RequestConditions) {
    fun kfurlAt(rpm: Double): Double {
        val table = file.tableKfurl?.takeIf { conditions.useTableKfurl }?.invoke(rpm)
        return table?.takeIf { it.isFinite() && it in 0.04..0.30 } ?: conditions.kfurl
    }

    fun loadAt(absoluteMbar: Double, rpm: Double): Double = Rlsol.rlsol(
        conditions.baroMbar, conditions.baroMbar, conditions.intakeC, COOLANT_C, kfurlAt(rpm), absoluteMbar,
        kfprg = file.kfprg(rpm)
    )

    /** The inverse of [loadAt], which is linear in pressure. */
    fun absoluteMbarAt(load: Double, rpm: Double): Double {
        val none = loadAt(0.0, rpm)
        return (load - none) / (loadAt(1.0, rpm) - none)
    }

    fun gaugeMbarAt(load: Double, rpm: Double): Double = absoluteMbarAt(load, rpm) - conditions.baroMbar
}

/** What the tuner last entered for one LDRXN cell: the boost asked for, or the load itself. */
sealed interface PrimaryEdit {
    data class Boost(val gaugeMbar: Double) : PrimaryEdit
    data class Load(val pct: Double) : PrimaryEdit
}

/** The tuner's entries, keyed by engine speed (and intake temperature), not by cell position. */
data class LoadRequestEdits(
    val ldrxn: Map<Double, PrimaryEdit> = emptyMap(),
    val knock: Map<Double, Double> = emptyMap(),
    /** Keyed by intake temperature and engine speed. */
    val ceiling: Map<Pair<Double, Double>, Double> = emptyMap(),
) {
    val isEmpty: Boolean get() = ldrxn.isEmpty() && knock.isEmpty() && ceiling.isEmpty()
}

/** One curve as it would be written: [values] is what the file would read back. */
data class CurveProposal(
    val curve: RpmCurve,
    val values: List<Double>,
    val changed: Set<Int>,
    /** Boost over ambient for each proposed value; the typed boost where boost was typed. */
    val boostGaugeMbar: List<Double>,
    val fileBoostGaugeMbar: List<Double>,
)

data class CeilingProposal(
    val table: CeilingTable,
    val ratios: List<List<Double>>,
    /** (intake row, rpm column) */
    val changed: Set<Pair<Int, Int>>,
)

data class LoadRequestProposal(
    val ldrxn: CurveProposal?,
    val knock: CurveProposal?,
    val ceiling: CeilingProposal?,
    /** Every changed map, for one batch. */
    val writes: List<MapWrite>,
    /** Engine speeds whose request KFLDHBN holds back at this ambient pressure and intake temperature. */
    val cappedRpm: List<Double>,
    /** Why nothing can be written, or null. */
    val refusal: String?,
)

object LoadRequestCalculator {

    fun propose(
        file: LoadRequestFile,
        edits: LoadRequestEdits,
        conditions: RequestConditions,
        storage: ValueStorage,
    ): LoadRequestProposal {
        val conversion = LoadConversion(file, conditions)
        var refusal: String? = null
        fun refuse(reason: String) {
            if (refusal == null) refusal = reason
        }
        if (edits.ldrxn.values.any { it is PrimaryEdit.Boost } && !conditions.valid) {
            refuse("Enter the ambient pressure, intake temperature and KFURL as numbers")
        }

        val primary = file.ldrxn.valueOrNull()
        val primaryRaw: List<Double>? = primary?.let { curve ->
            curve.rpm.indices.map { i ->
                when (val edit = edits.ldrxn[curve.rpm[i]]) {
                    null -> curve.values[i]
                    is PrimaryEdit.Load -> edit.pct
                    is PrimaryEdit.Boost ->
                        conversion.loadAt(conditions.baroMbar + edit.gaugeMbar, curve.rpm[i])
                }
            }
        }
        val primaryProposal = if (primary != null && primaryRaw != null) {
            curveProposal(primary, primaryRaw, storage, conversion) { i ->
                (edits.ldrxn[primary.rpm[i]] as? PrimaryEdit.Boost)?.gaugeMbar
            }
        } else null

        val knock = file.knock.valueOrNull()
        val primaryChanged = primaryProposal?.changed?.isNotEmpty() == true
        val knockProposal = knock?.let { curve ->
            val raw = curve.rpm.indices.map { i ->
                val rpm = curve.rpm[i]
                edits.knock[rpm] ?: if (primaryProposal == null) curve.values[i] else knockBeside(
                    curve.values[i],
                    before = interpolate(primaryProposal.curve.rpm, primaryProposal.curve.values, rpm),
                    after = interpolate(primaryProposal.curve.rpm, primaryProposal.values, rpm),
                )
            }
            curveProposal(curve, raw, storage, conversion) { null }
        }
        val knockChanged = knockProposal?.changed?.isNotEmpty() == true

        primaryProposal?.let { checkLoads(it, file.loadAxisEnd, storage, ::refuse) }
        knockProposal?.let { checkLoads(it, file.loadAxisEnd, storage, ::refuse) }
        if (primaryChanged) (file.knock as? Resolved.Unusable)?.let { refuse(it.reason) }

        val ceiling = file.ceiling.valueOrNull()
        val lifts = if (ceiling != null && primaryProposal != null && conditions.valid) {
            ceilingNeeds(ceiling, primaryProposal, LoadConversion(file, conditions.copy(baroMbar = SEA_LEVEL_MBAR)))
        } else emptyMap()
        val ceilingProposal = ceiling?.let { table -> ceilingProposal(table, edits, lifts, storage, ::refuse) }

        val writes = buildList {
            if (primaryChanged) add(primaryProposal!!.curve.definition to primaryProposal.curve.withValues(primaryProposal.values))
            if (knockProposal != null && knockChanged) {
                add(knockProposal.curve.definition to knockProposal.curve.withValues(knockProposal.values))
            }
            if (ceilingProposal != null && ceilingProposal.changed.isNotEmpty()) {
                add(ceilingProposal.table.definition to ceilingProposal.table.withRatios(ceilingProposal.ratios))
            }
        }

        val capped = if (primaryProposal != null && ceilingProposal != null && conditions.valid) {
            primaryProposal.curve.rpm.indices.filter { i ->
                val rpm = primaryProposal.curve.rpm[i]
                val allowed = ceilingProposal.table.ratioAt(ceilingProposal.ratios, rpm, conditions.intakeC) *
                    conditions.baroMbar
                conditions.baroMbar + primaryProposal.boostGaugeMbar[i] > allowed + CEILING_SLACK_MBAR
            }.map { primaryProposal.curve.rpm[it] }
        } else emptyList()

        return LoadRequestProposal(primaryProposal, knockProposal, ceilingProposal, writes, capped, refusal)
    }

    /**
     * The knock limit at an engine speed where LDRXN goes from [before] to [after] as stored: 15 % below a raised
     * request. A lowered request never raises it, and an untouched one leaves the file's value.
     */
    private fun knockBeside(file: Double, before: Double, after: Double): Double = when {
        !differs(after, before) -> file
        after > before -> KNOCK_OF_PRIMARY * after
        else -> minOf(file, KNOCK_OF_PRIMARY * after)
    }

    private fun curveProposal(
        curve: RpmCurve,
        raw: List<Double>,
        storage: ValueStorage,
        conversion: LoadConversion,
        typedBoost: (Int) -> Double?,
    ): CurveProposal {
        val z = curve.definition.zAxis
        val changed = mutableSetOf<Int>()
        val values = raw.mapIndexed { i, value ->
            val stored = if (value.isFinite()) storage.stored(z, value) else value
            if (value.isFinite() && !differs(stored, curve.values[i])) curve.values[i]
            else stored.also { changed += i }
        }
        return CurveProposal(
            curve = curve,
            values = values,
            changed = changed,
            boostGaugeMbar = curve.rpm.indices.map { i -> typedBoost(i) ?: conversion.gaugeMbarAt(values[i], curve.rpm[i]) },
            fileBoostGaugeMbar = curve.rpm.indices.map { i -> conversion.gaugeMbarAt(curve.values[i], curve.rpm[i]) },
        )
    }

    /** A changed load the file cannot hold, or above where the torque structure ends, is refused with that number. */
    private fun checkLoads(
        proposal: CurveProposal,
        loadAxisEnd: Double?,
        storage: ValueStorage,
        refuse: (String) -> Unit,
    ) {
        val name = proposal.curve.definition.tableName
        val range = storage.range(proposal.curve.definition.zAxis)
        for (i in proposal.changed.sorted()) {
            val value = proposal.values[i]
            val at = "$name at ${whole(proposal.curve.rpm[i])} rpm"
            when {
                !value.isFinite() -> refuse("$at is not a number")
                loadAxisEnd != null && value > loadAxisEnd + 1e-6 && value > proposal.curve.values[i] ->
                    refuse("$at: ${tenth(value)} % load is past ${tenth(loadAxisEnd)} %, where KFMIOP's load axis ends")
                range != null && value > range.endInclusive + 1e-6 ->
                    refuse("$at: ${tenth(value)} % load is more than the ${tenth(range.endInclusive)} % it stores")
                range != null && value < range.start - 1e-6 ->
                    refuse("$at: ${tenth(value)} % load is less than the ${tenth(range.start)} % it stores")
            }
        }
    }

    /**
     * The pressure ratio a changed request needs at sea level, by KFLDHBN column; none where the stored LDRXN reads
     * as the file's at that engine speed.
     */
    private fun ceilingNeeds(table: CeilingTable, primary: CurveProposal, seaLevel: LoadConversion): Map<Int, Double> =
        table.rpm.indices.mapNotNull { r ->
            val rpm = table.rpm[r]
            val before = interpolate(primary.curve.rpm, primary.curve.values, rpm)
            val after = interpolate(primary.curve.rpm, primary.values, rpm)
            if (!differs(after, before)) null else r to seaLevel.absoluteMbarAt(after, rpm) / SEA_LEVEL_MBAR
        }.toMap()

    private fun ceilingProposal(
        table: CeilingTable,
        edits: LoadRequestEdits,
        needs: Map<Int, Double>,
        storage: ValueStorage,
        refuse: (String) -> Unit,
    ): CeilingProposal {
        val z = table.definition.zAxis
        val range = storage.range(z)
        val changed = mutableSetOf<Pair<Int, Int>>()
        val ratios = table.ratios.mapIndexed { t, row ->
            row.mapIndexed { r, original ->
                val typed = edits.ceiling[table.intakeC[t] to table.rpm[r]]
                if (typed == null) {
                    // A cell that holds less than the request needs is lifted to it; a higher one stays.
                    val need = needs[r]?.takeIf { it.isFinite() && it > original + 1e-9 } ?: return@mapIndexed original
                    val lifted = storedAtOrAbove(z, need) { storage.stored(z, it) }
                    if (range != null && need > range.endInclusive + 1e-9) {
                        refuse(
                            "KFLDHBN at ${whole(table.rpm[r])} rpm stores up to ${hundredth(range.endInclusive)}, " +
                                "the request needs ${hundredth(need)}"
                        )
                    }
                    if (differs(lifted, original)) changed += t to r
                    return@mapIndexed lifted
                }
                if (!typed.isFinite() || (range != null && (typed < range.start - 1e-6 || typed > range.endInclusive + 1e-6))) {
                    refuse(
                        "KFLDHBN at ${whole(table.rpm[r])} rpm stores ${hundredth(range?.start ?: 0.0)} " +
                            "to ${hundredth(range?.endInclusive ?: 0.0)}"
                    )
                }
                val stored = storage.stored(z, typed)
                if (differs(stored, original)) {
                    changed += t to r
                    stored
                } else original
            }
        }
        return CeilingProposal(table, ratios, changed)
    }

    private fun whole(value: Double) = String.format(Locale.ROOT, "%.0f", value)
    private fun tenth(value: Double) = String.format(Locale.ROOT, "%.1f", value)
    private fun hundredth(value: Double) = String.format(Locale.ROOT, "%.2f", value)
}

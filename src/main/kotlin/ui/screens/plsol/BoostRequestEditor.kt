package ui.screens.plsol

import data.project.draft.FirstDraftWrite
import data.project.draft.WriteTarget
import data.project.revLabel
import domain.math.map.Map3d
import domain.model.boostrequest.Ds1Conditions
import domain.model.boostrequest.Ds1Fuel
import domain.model.boostrequest.Ds1LimitCalculator
import domain.model.boostrequest.Ds1LimitFile
import domain.model.boostrequest.Ds1Proposal
import domain.model.boostrequest.Ds1SwitchEdits
import domain.model.boostrequest.LoadRequestCalculator
import domain.model.boostrequest.LoadRequestEdits
import domain.model.boostrequest.LoadRequestFile
import domain.model.boostrequest.LoadRequestProposal
import domain.model.boostrequest.MapWrite
import domain.model.boostrequest.PrimaryEdit
import domain.model.boostrequest.RequestConditions
import domain.model.boostrequest.Resolved
import domain.model.boostrequest.ValueStorage
import domain.model.boostrequest.valueOrNull
import domain.model.ldrpid.BaseBoostRatio
import domain.model.med17.highestSensorReadingMbar
import domain.port.BinWriteOutcome
import domain.port.CalibrationState
import domain.session.CarSession
import ui.components.BinWriteStatus
import ui.components.MapCellCommit
import ui.components.isWritable
import ui.components.parseDecimalOrNull
import ui.components.writeQuestion
import java.io.File
import java.math.BigDecimal
import java.math.RoundingMode
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor

internal const val PSI_PER_MBAR = 0.0145038
private const val LOAD_DECIMALS = 1
private const val TABLE_LOAD_DECIMALS = 2
private const val RATIO_DECIMALS = 3
/** How far below the highest reading a requested boost has to stay. */
private const val SENSOR_MARGIN_MBAR = 100.0

/** A confirmation waiting for its answer: what it showed is what is written, or nothing is. */
data class PendingBoostWrite(
    val title: String,
    val message: String,
    val writes: List<MapWrite>,
    val file: File,
    val target: WriteTarget,
)

/** The ME7 and MED9 request: LDRXN, its knock companion and the KFLDHBN ceiling. */
data class LoadRequestView(
    val file: LoadRequestFile,
    val proposal: LoadRequestProposal,
    val conditions: RequestConditions,
    /** The highest boost over ambient any full-load sample reached, by LDRXN column (mbar). */
    val mostLogged: Map<Int, Double>,
)

/** The DS1 request of one map switch. */
data class Ds1RequestView(
    val file: Ds1LimitFile,
    val mapSwitch: Int,
    val allSwitches: Boolean,
    val proposal: Ds1Proposal,
    val conditions: Ds1Conditions,
    val ceilingText: String,
)

/** What Boost Request would write, as of the open file, the page's inputs and the tuner's entries. */
data class BoostRequestWrite(
    val load: LoadRequestView? = null,
    val ds1: Ds1RequestView? = null,
    /** The revision the values were read from: "Rev. 8", or "file" for a file that is none. */
    val readLabel: String = "file",
    /** The file is being read, or read again after a write. */
    val reading: Boolean = false,
    val writes: List<MapWrite> = emptyList(),
    val refusal: String? = null,
    /** Limits that hold the request back. */
    val warnings: List<String> = emptyList(),
    /** A changed boost cell is past what the pressure sensors read, so the page links to them. */
    val pastSensors: Boolean = false,
) {
    val canWrite: Boolean get() = !reading && refusal == null && writes.isNotEmpty()
}

/** Where an entry was typed: the open BIN and everything else that gives its map a meaning. */
internal data class EntrySource(val bin: File?, val context: String, val identity: String?) {
    /** The first write copies the open BIN into the draft: the same file under its new path. */
    fun isStill(now: EntrySource, firstDraftWrite: FirstDraftWrite?): Boolean =
        context == now.context && identity == now.identity &&
            (bin == now.bin || firstDraftWrite?.moves(bin, now.bin) == true)
}

/** The entries kept while the car is open, each with the source of the map it was typed over. */
class BoostRequestEdits {
    internal var load = LoadRequestEdits()
    internal val loadSources = mutableMapOf<String, EntrySource>()
    internal val switches = mutableMapOf<Int, Ds1SwitchEdits>()
    internal val switchSources = mutableMapOf<Int, EntrySource>()
    internal var ceiling: Double? = null
    internal var ceilingText: String? = null
    internal var ceilingSource: EntrySource? = null
    var mapSwitch: Int = 0
    var allSwitches: Boolean = false
}

/**
 * Works out what Boost Request would write and writes it, through the car's session ports only. The page's
 * inputs and the entries are all it works from, so what a confirmation showed can be worked out again.
 */
class BoostRequestEditor(
    private val session: CarSession,
    private val edits: BoostRequestEdits,
    /** The profile version the page has observed: a new one drops what was typed. */
    private val profileVersion: () -> Int,
) {

    private val ds1 = session.ecuModule.workflow.capabilities.hasDs1FlexMapSwitch &&
        session.ecuModule.writeTargetPolicy.supportsMapSwitching
    private val staticVe = !session.ecuModule.physics.usesAdaptiveVeModel

    private val storage = ValueStorage(
        range = session.binWriter::encodableRange,
        stored = session.binWriter::storedValue,
        decodeRaw = session.binWriter::decodeRaw,
    )

    private var cachedFiles: Triple<Any, LoadRequestFile?, Ds1LimitFile?>? = null
    private var cachedSensors: Pair<Any, Double?>? = null

    /** What the file's pressure sensors read up to; worked out again when the tables change. */
    private fun sensorMaxMbar(calibration: CalibrationState): Double? {
        val tables = calibration.tables
        cachedSensors?.takeIf { it.first === tables }?.let { return it.second }
        return highestSensorReadingMbar(tables).also { cachedSensors = tables to it }
    }

    fun evaluate(state: PlsolUiState): BoostRequestWrite? {
        if (!ds1 && !staticVe) return null
        val calibration = session.calibration.state.value
        if (calibration.tables.isEmpty()) return null
        val reading = calibration.isReading || calibration.isRereadPending
        val readLabel = session.workspace.openBinRevision()?.let(::revLabel)
            ?: session.workspace.state.value.openDraft?.number?.let(::revLabel)
            ?: "file"
        val result = if (ds1) evaluateDs1(state, calibration, reading) else evaluateLoad(state, calibration, reading)
        val baseBoost = BaseBoostRatio.refusal(calibration.tables, calibration.allTableDefinitions)
        return result.copy(readLabel = readLabel, reading = reading, refusal = baseBoost ?: result.refusal)
    }

    private fun source(calibration: CalibrationState, identity: String?) =
        EntrySource(calibration.binFile, context(), identity)

    private fun context(): String = listOf(
        session.settings.hack5120.value,
        profileVersion(),
        session.ecuModule.platform,
        session.calibration.selectedMapAssignments(),
    ).joinToString("#")

    private fun files(calibration: CalibrationState): Pair<LoadRequestFile?, Ds1LimitFile?> {
        val key: Any = listOf(
            System.identityHashCode(calibration.tables),
            session.settings.hack5120.value,
            session.calibration.selectedMapAssignments(),
        )
        cachedFiles?.takeIf { it.first == key }?.let { return it.second to it.third }
        val load = if (ds1) null else LoadRequestFile.resolve(
            session.context.family, calibration.tables, session.calibration.selectedMapAssignments(),
            session.settings.hack5120.value,
        )
        val switched = if (ds1) Ds1LimitFile.resolve(calibration.tables) else null
        cachedFiles = Triple(key, load, switched)
        return load to switched
    }

    // ── ME7 / MED9 ────────────────────────────────────────────────────────

    private fun evaluateLoad(state: PlsolUiState, calibration: CalibrationState, reading: Boolean): BoostRequestWrite {
        val file = files(calibration).first!!
        if (!reading) dropStaleLoadEdits(file, calibration)
        val baro = state.barometricPressure.parseDecimalOrNull()?.takeIf { it > 0.0 }
        val iat = state.intakeAirTemp.parseDecimalOrNull()?.takeIf { it > -273.0 }
        val kfurl = state.kfurl.parseDecimalOrNull()?.takeIf { it > 0.0 }
        val saved = session.settings.plsolSettings.value
        val conditions = RequestConditions(
            baroMbar = baro ?: saved.barometricPressure,
            intakeC = iat ?: saved.intakeAirTemperature,
            kfurl = kfurl ?: saved.kfurl,
            useTableKfurl = !state.kfurlEditedByUser,
        )
        val proposal = LoadRequestCalculator.propose(file, edits.load, conditions, storage)
        val invalidInput = if (edits.load.isEmpty || (baro != null && iat != null && kfurl != null)) null
        else "Enter the ambient pressure, intake temperature and KFURL as numbers"
        val missing = when (val primary = file.ldrxn) {
            is Resolved.Absent -> "LDRXN is not in this definition"
            is Resolved.Unusable -> primary.reason
            else -> null
        }
        val warnings = buildList {
            if (proposal.writes.isNotEmpty() && proposal.cappedRpm.isNotEmpty()) {
                add("KFLDHBN caps the request at ${proposal.cappedRpm.joinToString { whole(it) }} rpm")
            }
            val ceiling = proposal.ceiling
            if (ceiling != null && ceiling.changed.isNotEmpty() && ceiling.table.others.isNotEmpty()) {
                add("This writes ${ceiling.table.definition.tableName}, not ${ceiling.table.others.joinToString()}")
            }
        }
        return BoostRequestWrite(
            load = LoadRequestView(file, proposal, conditions, mostLogged(state, file)),
            writes = proposal.writes,
            refusal = missing ?: proposal.refusal ?: invalidInput,
            warnings = warnings,
        )
    }

    /** The maximum boost of the full-load samples nearest each LDRXN breakpoint; none past its ends. */
    private fun mostLogged(state: PlsolUiState, file: LoadRequestFile): Map<Int, Double> {
        val rpm = file.ldrxn.valueOrNull()?.rpm ?: return emptyMap()
        val most = mutableMapOf<Int, Double>()
        for (point in state.loggedWotRpmPoints) {
            if (point.rpm < rpm.first() || point.rpm > rpm.last()) continue
            val column = rpm.indices.minBy { abs(rpm[it] - point.rpm) }
            val boost = point.boostMbarOverAmbient
            if (boost.isFinite()) most[column] = maxOf(most[column] ?: boost, boost)
        }
        return most
    }

    private fun dropStaleLoadEdits(file: LoadRequestFile, calibration: CalibrationState) {
        fun keep(name: String, identity: String?, drop: () -> Unit) {
            val current = source(calibration, identity)
            val before = edits.loadSources.put(name, current)
            if (before != null && !before.isStill(current, calibration.firstDraftWrite)) drop()
        }
        keep("ldrxn", file.ldrxn.valueOrNull()?.identity) { edits.load = edits.load.copy(ldrxn = emptyMap()) }
        keep("knock", file.knock.valueOrNull()?.identity) { edits.load = edits.load.copy(knock = emptyMap()) }
        keep("ceiling", file.ceiling.valueOrNull()?.identity) { edits.load = edits.load.copy(ceiling = emptyMap()) }
    }

    /** Boost over ambient, in mbar or psi as the page shows it; [shown] is the proposal it was typed over. */
    fun enterBoost(cells: List<MapCellCommit>, showMbar: Boolean, shown: LoadRequestView) {
        val proposal = shown.proposal.ldrxn ?: return
        val decimals = if (showMbar) 0 else 1
        fun asShown(gaugeMbar: Double) = if (showMbar) gaugeMbar else gaugeMbar * PSI_PER_MBAR
        var entries = edits.load.ldrxn
        for (cell in cells) {
            val rpm = proposal.curve.rpm.getOrNull(cell.column) ?: continue
            // What the cell already shows, typed again, is what it already asks for.
            if (readsAs(cell.value, asShown(proposal.boostGaugeMbar[cell.column]), decimals)) continue
            entries = entries + (rpm to
                // The boost the file gives, typed back, is the file's own load again.
                if (readsAs(cell.value, asShown(proposal.fileBoostGaugeMbar[cell.column]), decimals)) {
                    PrimaryEdit.Load(proposal.curve.values[cell.column])
                } else PrimaryEdit.Boost(if (showMbar) cell.value else cell.value / PSI_PER_MBAR))
        }
        edits.load = edits.load.copy(ldrxn = entries)
    }

    /** [shown] is the proposal the loads were typed over. */
    fun enterLoad(cells: List<MapCellCommit>, shown: LoadRequestView) {
        val proposal = shown.proposal.ldrxn ?: return
        val entries = cells.mapNotNull { cell ->
            val rpm = proposal.curve.rpm.getOrNull(cell.column) ?: return@mapNotNull null
            val load = kept(cell.value, proposal.values[cell.column], proposal.curve.values[cell.column], LOAD_DECIMALS)
            rpm to PrimaryEdit.Load(load)
        }
        edits.load = edits.load.copy(ldrxn = edits.load.ldrxn + entries)
    }

    /** A typed knock limit stays, also one equal to 15 % below LDRXN, whatever LDRXN does afterwards. */
    fun enterKnockLoad(cells: List<MapCellCommit>, shown: LoadRequestView) {
        val proposal = shown.proposal.knock ?: return
        val entries = cells.mapNotNull { cell ->
            val rpm = proposal.curve.rpm.getOrNull(cell.column) ?: return@mapNotNull null
            rpm to kept(cell.value, proposal.values[cell.column], proposal.curve.values[cell.column], LOAD_DECIMALS)
        }
        edits.load = edits.load.copy(knock = edits.load.knock + entries)
    }

    /** Cells of the ceiling table as the page shows it: intake temperatures down, engine speeds across. */
    fun enterCeiling(cells: List<MapCellCommit>, shown: LoadRequestView) {
        val ceiling = shown.proposal.ceiling ?: return
        val table = ceiling.table
        val shownRatios = ceiling.ratios
        val entered = cells.mapNotNull { cell ->
            val intake = table.intakeC.getOrNull(cell.row) ?: return@mapNotNull null
            val rpm = table.rpm.getOrNull(cell.column) ?: return@mapNotNull null
            (intake to rpm) to kept(
                cell.value, shownRatios[cell.row][cell.column], table.ratios[cell.row][cell.column], RATIO_DECIMALS
            )
        }
        edits.load = edits.load.copy(ceiling = edits.load.ceiling + entered)
    }

    fun reset() {
        edits.load = LoadRequestEdits()
        edits.switches.remove(edits.mapSwitch)
        edits.ceiling = null
        edits.ceilingText = null
    }

    // ── DS1 ───────────────────────────────────────────────────────────────

    private fun evaluateDs1(state: PlsolUiState, calibration: CalibrationState, reading: Boolean): BoostRequestWrite {
        val file = files(calibration).second!!
        val picked = edits.mapSwitch.takeIf { it in file.switches } ?: file.switches.firstOrNull() ?: 0
        edits.mapSwitch = picked
        if (!reading) dropStaleSwitchEdits(file, calibration)
        val saved = session.settings.plsolSettings.value
        val baro = state.barometricPressure.parseDecimalOrNull()?.takeIf { it > 0.0 }
        val conditions = Ds1Conditions(
            baroMbar = baro ?: saved.barometricPressure,
            fupsrls = state.kfurl.parseDecimalOrNull()?.takeIf { it > 0.0 } ?: saved.kfurl,
            pbrintsMbar = if (state.pbrintsSource == PbrintsSource.MISSING) null
            else state.pbrints.parseDecimalOrNull() ?: saved.pbrints,
        )
        val switchEdits = edits.switches[picked] ?: Ds1SwitchEdits()
        val proposal = Ds1LimitCalculator.propose(
            file, picked, switchEdits, edits.ceiling, edits.allSwitches, conditions, storage
        )
        val missing = if (file.switches.isEmpty()) "${Ds1LimitFile.BOOST} is not in this definition" else null
        val invalidInput = if (switchEdits.boost.isNotEmpty() && baro == null) "Enter the ambient pressure as a number"
        else edits.ceilingText?.takeIf { edits.ceiling == null && it.isNotBlank() }?.let { "Enter the ceiling as a number" }
        // Only what the tuner changes is judged: the file's own limits may already lie above the sensors.
        val pastSensors = sensorMaxMbar(calibration)?.let { max ->
            val limit = max - SENSOR_MARGIN_MBAR
            proposal.changedBoostMbar?.takeIf { it > limit + 1e-6 }?.let {
                // Rounded apart, so a fraction cannot print the same number twice.
                "Boost ${whole(ceil(it - 1e-6))} mbar is above the ${whole(floor(limit + 1e-6))} mbar sensor limit"
            }
        }
        val warnings = buildList {
            pastSensors?.let(::add)
            val fileCeiling = file.ceiling.valueOrNull()?.mbar
            val ceilingMbar = proposal.ceilingMbar
            // One value for the whole engine: raising it also lifts every limit it was holding back.
            if (fileCeiling != null && ceilingMbar != null && ceilingMbar > fileCeiling) {
                add(
                    "${Ds1LimitFile.CEILING} rises from ${whole(fileCeiling)} to ${whole(ceilingMbar)} mbar " +
                        "for every map switch and engine speed"
                )
            }
            val capped = proposal.cappedByCeiling
            if (capped != null) {
                add("${Ds1LimitFile.CEILING} ${whole(proposal.ceilingMbar!!)} mbar caps the ${whole(capped)} mbar asked for")
            }
            proposal.fuels.forEach { view ->
                val load = view.load ?: return@forEach
                val columns = view.cappingLoads.map { it.second }.distinct().sorted()
                if (columns.isNotEmpty()) {
                    add(
                        "${view.fuel.label} load limit is below the request at " +
                            "${columns.joinToString { whole(load.rpm[it]) }} rpm"
                    )
                }
            }
        }
        return BoostRequestWrite(
            ds1 = Ds1RequestView(
                file, picked, edits.allSwitches, proposal, conditions,
                edits.ceilingText ?: proposal.ceilingMbar?.let(::whole).orEmpty(),
            ),
            writes = proposal.writes,
            refusal = missing ?: proposal.refusal ?: invalidInput,
            warnings = warnings,
            pastSensors = pastSensors != null,
        )
    }

    private fun dropStaleSwitchEdits(file: Ds1LimitFile, calibration: CalibrationState) {
        fun stale(before: EntrySource?, now: EntrySource) =
            before != null && !before.isStill(now, calibration.firstDraftWrite)
        for (switch in file.switches) {
            val current = source(calibration, Ds1Fuel.entries.joinToString("#") { fuel ->
                "${file.boost[fuel to switch]?.identity}#${file.load[fuel to switch]?.identity}"
            })
            if (stale(edits.switchSources.put(switch, current), current)) edits.switches.remove(switch)
        }
        val ceiling = source(calibration, file.ceiling.valueOrNull()?.identity)
        if (stale(edits.ceilingSource, ceiling)) {
            edits.ceiling = null
            edits.ceilingText = null
        }
        edits.ceilingSource = ceiling
    }

    /** Boost in mbar absolute; [shown] is the view it was typed over. Each typed cell goes to both fuels. */
    fun enterSwitchBoost(cells: List<MapCellCommit>, shown: Ds1RequestView) {
        val table = shown.proposal.fuels.first { it.fuel == Ds1Fuel.GASOLINE }.boost ?: return
        val before = edits.switches[shown.mapSwitch] ?: Ds1SwitchEdits()
        var boost = before.boost
        for (cell in cells) {
            val rpm = table.rpm.getOrNull(cell.column) ?: continue
            val changes = Ds1LimitCalculator.changesBoost(
                shown.file, shown.mapSwitch, rpm, cell.value, shown.conditions.baroMbar, storage
            )
            // Typed back to what the file asks, the engine speed stays unchanged at any later ambient pressure.
            boost = if (changes) boost + (rpm to cell.value) else boost - rpm
        }
        edits.switches[shown.mapSwitch] = before.copy(boost = boost)
    }

    /** Rows are intake temperatures, columns engine speeds; each typed cell goes to both fuels. */
    fun enterSwitchLoad(cells: List<MapCellCommit>, shown: Ds1RequestView) {
        val gasoline = shown.proposal.fuels.first { it.fuel == Ds1Fuel.GASOLINE }
        val table = gasoline.load ?: return
        val before = edits.switches[shown.mapSwitch] ?: Ds1SwitchEdits()
        val entries = cells.mapNotNull { cell ->
            val intake = table.intakeC.getOrNull(cell.row) ?: return@mapNotNull null
            val rpm = table.rpm.getOrNull(cell.column) ?: return@mapNotNull null
            (intake to rpm) to kept(
                cell.value, gasoline.loads[cell.row][cell.column], table.loads[cell.row][cell.column],
                TABLE_LOAD_DECIMALS
            )
        }
        edits.switches[shown.mapSwitch] = before.copy(load = before.load + entries)
    }

    fun enterCeilingPressure(text: String) {
        // Blank stays blank while it is retyped, and leaves the ceiling to the request.
        edits.ceilingText = text
        edits.ceiling = text.parseDecimalOrNull()?.takeIf { it.isFinite() }
    }

    // ── Writing ───────────────────────────────────────────────────────────

    /** The confirmation for [write], or why the writer would refuse it. */
    fun confirmation(write: BoostRequestWrite, target: WriteTarget): Pair<PendingBoostWrite?, BinWriteStatus> {
        val file = session.calibration.state.value.binFile
        if (!write.canWrite || file == null || !target.isWritable) return null to BinWriteStatus.Idle
        val refused = runCatching { session.binWriter.checkBatch(file, write.writes) }.exceptionOrNull()
        if (refused != null) return null to BinWriteStatus.Blocked(refused.message ?: "The writer refused these maps")
        return PendingBoostWrite(
            title = target.writeQuestion(titleOf(write)),
            message = messageOf(write),
            writes = write.writes.map { (definition, map) -> definition to Map3d(map) },
            file = file,
            target = target,
        ) to BinWriteStatus.Idle
    }

    /** What the question says of [write]: its scope, what holds it back and the maps it writes. */
    private fun messageOf(write: BoostRequestWrite): String = buildList {
        write.ds1?.let { add(if (it.allSwitches) "All 10 map switches" else "Map switch ${it.mapSwitch}") }
        addAll(write.warnings)
        add(write.writes.joinToString("\n") { it.first.tableName })
    }.joinToString("\n")

    /** Writes what [pending] showed, only if it is still what the page would write to the same draft. */
    fun write(pending: PendingBoostWrite, now: BoostRequestWrite?): BinWriteStatus {
        val target = session.binWriter.resolveWriteTarget()
        if (target !is WriteTarget.Refused && target != pending.target) {
            return BinWriteStatus.Error(WriteTarget.DRAFT_CHANGED)
        }
        // A warning that came or went with late data is a change too, also where the bytes are the same.
        val unchanged = now != null && now.canWrite &&
            session.calibration.state.value.binFile == pending.file &&
            now.writes == pending.writes &&
            messageOf(now) == pending.message
        if (!unchanged) return BinWriteStatus.Blocked("The request or the file changed. Check it and write again.")
        baseBoostRefusal(target)?.let { return BinWriteStatus.Blocked(it) }
        return when (val outcome = session.binWriter.writeBatchToDraft(pending.writes, asked = pending.target)) {
            BinWriteOutcome.Success -> BinWriteStatus.Success
            is BinWriteOutcome.Error -> BinWriteStatus.Error(outcome.message)
        }
    }

    /** KFVPLGU as the file the write would land in holds it: it may have changed since the page read the open one. */
    private fun baseBoostRefusal(target: WriteTarget): String? {
        val calibration = session.calibration.state.value
        val definition = BaseBoostRatio.definitionIn(calibration.allTableDefinitions) ?: return null
        val file = when (target) {
            is WriteTarget.ToDraft -> target.draft.binFile
            is WriteTarget.ToNewDraft -> session.workspace.state.value.revisions
                .firstOrNull { it.number == target.parent }?.file ?: calibration.binFile
            is WriteTarget.Refused -> null
        } ?: calibration.binFile
        return BaseBoostRatio.refusalForFile(file, listOf(definition)) { bin, definitions ->
            session.calibration.readTablesFromBin(bin, definitions).getOrNull()
        }
    }

    /** "Write 2 maps", or the one map by name. */
    fun titleOf(write: BoostRequestWrite): String =
        write.writes.singleOrNull()?.first?.tableName
            ?: if (write.writes.isEmpty()) bandTitle(write) else "${write.writes.size} maps"

    /** What a write would change; before there is anything to write, what the page writes. */
    fun bandTitle(write: BoostRequestWrite): String {
        val load = write.load ?: return "Boost limit · Load limit"
        val written = write.writes.map { it.first }.toSet()
        val curves = listOfNotNull(
            "LDRXN".takeIf { load.file.ldrxn.valueOrNull()?.definition in written },
            "LDRXNZK".takeIf { load.file.knock.valueOrNull()?.definition in written },
            "KFLDHBN".takeIf { load.file.ceiling.valueOrNull()?.definition in written },
        )
        return when {
            curves.isNotEmpty() -> curves.joinToString(" · ")
            load.file.knock.valueOrNull() != null -> "LDRXN · LDRXNZK"
            else -> "LDRXN"
        }
    }

    private fun whole(value: Double) = String.format(Locale.ROOT, "%.0f", value)

    /** Whether [typed] is what a cell showing [value] to [decimals] places reads; the grids and tables round halves apart. */
    private fun readsAs(typed: Double, value: Double, decimals: Int): Boolean =
        String.format(Locale.ROOT, "%.${decimals}f", value).toDouble() == typed ||
            BigDecimal(value).setScale(decimals, RoundingMode.HALF_EVEN).toDouble() == typed

    /**
     * The exact value a cell [shown] or [file] already holds where [typed] only repeats it as written on screen:
     * the writer would store the rounded figure one count lower.
     */
    private fun kept(typed: Double, shown: Double, file: Double, decimals: Int): Double = when {
        readsAs(typed, shown, decimals) -> shown
        readsAs(typed, file, decimals) -> file
        else -> typed
    }
}

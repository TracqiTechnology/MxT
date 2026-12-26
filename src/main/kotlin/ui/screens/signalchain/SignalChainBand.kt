package ui.screens.signalchain

import data.parser.xdf.TableDefinition
import data.project.draft.Draft
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.port.BinWriteOutcome
import domain.session.CarSession
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import ui.screens.kfmiop.KfmiopHandoff
import ui.screens.kfmiop.keptRowsText
import ui.screens.ldrpid.LdrpidViewModel
import ui.screens.torquetiming.TorqueTimingViewModel
import ui.screens.vemodel.VeModelViewModel

/** The steps Signal Chain writes, in the chain's order. */
enum class ChainStep { TORQUE, VE, BOOST }

/** One step as the band offers it: the maps it would write, or why it cannot. */
data class BandStep(
    val step: ChainStep,
    val maps: List<String>,
    val reason: String? = null,
    val ticked: Boolean = true,
    /** Why the page left a map out of a row it can still write, in its own words. */
    val notes: List<String> = emptyList(),
) {
    val writable: Boolean get() = reason == null && maps.isNotEmpty()
}

/** The one question about the ticked steps, with the draft and the batch it was asked about. */
class PendingChainWrite(
    val draft: Draft,
    val names: List<String>,
    val warnings: List<String>,
    val batch: List<Pair<TableDefinition, Map3d>>,
    internal val steps: List<ChainStep>,
    internal val handedNow: Boolean,
)

data class ChainBandState(
    val steps: List<BandStep> = emptyList(),
    val pending: PendingChainWrite? = null,
    val outcome: BinWriteOutcome? = null,
    /** Why the last press asked nothing, or why the yes to it wrote nothing. */
    val refusal: String? = null,
) {
    /** The maps of the ticked steps, each once. */
    val names: List<String> get() = steps.filter { it.ticked && it.writable }.flatMap { it.maps }.distinct()
}

/**
 * The write of the ticked steps: each step's own page view model says what it would write, and all of it goes into the
 * draft in one batch. Nothing here calculates a map.
 */
class SignalChainBand(
    private val session: CarSession,
    private val torque: TorqueTimingViewModel,
    private val veModel: VeModelViewModel,
    private val boost: LdrpidViewModel,
) {
    private val _state = MutableStateFlow(ChainBandState())
    val state: StateFlow<ChainBandState> = _state.asStateFlow()

    /** Each boost control strategy keeps its own boost tick, as Boost Control keeps its maps' ticks. */
    private val unticked = mutableSetOf<Pair<ChainStep, Boolean>>()
    private var kfmiop: KfmiopHandoff? = null
    private var offersVeModel = false
    private var writesNothing = false
    private var asked = emptySet<ChainStep>()

    fun offer(kfmiop: KfmiopHandoff?, offersVeModel: Boolean, hasRows: Boolean, asked: Set<ChainStep> = emptySet()) {
        writesNothing = !hasRows
        this.kfmiop = kfmiop
        this.offersVeModel = offersVeModel
        this.asked = asked
        refresh()
    }

    /** Reads the pages again: what they would write moves with their logs, the file and what was typed on them. */
    fun refresh() {
        val torqueState = torque.uiState.value.kfmiopState
        val veState = veModel.uiState.value
        val boostState = boost.uiState.value
        val steps = buildList {
            val own = torqueState.userActedOnKfmiop && torqueState.kfmiopWrite != null
            // A map handed over earlier counts only while these logs and settings still ask for it.
            val handedOver = !torqueState.userActedOnKfmiop && !torqueState.keepKfmiop &&
                kfmiop?.let { it.map != it.source } == true
            // The rows the logs' KFMIOP cannot raise, in Torque & Timing's words. Nothing where the page's own values win.
            val kept = kfmiop?.takeIf { !torqueState.userActedOnKfmiop && !torqueState.keepKfmiop }
                ?.let { keptRowsText(it, torqueState.mapLabel) }
            if (own || handedOver) {
                val inverse = torque.kfmirlGoesAlong(kfmiop.takeIf { handedOver })
                val labels = session.ecuModule.workflow.nomenclature
                val maps = listOfNotNull(
                    labels.kfmiopLabel.takeIf { !torqueState.keepKfmiop }, labels.kfmirlLabel.takeIf { inverse }
                ) + torque.timingMapsWritten()
                add(BandStep(ChainStep.TORQUE, maps, notes = listOfNotNull(kept)))
            } else if (kept != null) {
                add(BandStep(ChainStep.TORQUE, emptyList(), kept))
            }
            // A step the chain asks for keeps its row, with its page's reason, when the page has nothing to write.
            // A missing map is named at the top instead, and logs still being read give no reason yet.
            if (offersVeModel && veState.writeBatch.isNotEmpty()) {
                add(BandStep(ChainStep.VE, veState.writeBatch.map { it.first }, veState.handoffReason, notes = veState.leftOut))
            } else if (offersVeModel && ChainStep.VE in asked && veState.hasLogs && !veState.logsLoading &&
                veState.kfurlSelection.table != null && veState.kfpbrkPair != null
            ) {
                veState.handoffReason?.let { add(BandStep(ChainStep.VE, emptyList(), it)) }
            }
            if (boostState.nothingToWrite) {
                // A refused Feed-forward is the tuner's own choice failing: said whatever the chain asks for.
                if (ChainStep.BOOST in asked || boostState.feedForwardRefused) {
                    add(BandStep(ChainStep.BOOST, emptyList(), boostState.nothingToWriteReason))
                }
            } else {
                val maps = listOfNotNull("KFLDRL".takeIf { boostState.writesKfldrl }, "KFLDIMX".takeIf { boostState.writesKfldimx })
                if (maps.isNotEmpty()) add(BandStep(ChainStep.BOOST, maps, boostState.writeBlockReason))
            }
        }
        val offered = if (writesNothing) emptyList() else steps
        _state.update { state -> state.copy(steps = offered.map { it.copy(ticked = tickKey(it.step) !in unticked) }) }
    }

    private fun tickKey(step: ChainStep) = step to (step == ChainStep.BOOST && boost.uiState.value.feedForward)

    fun tick(step: ChainStep, ticked: Boolean) {
        if (ticked) unticked -= tickKey(step) else unticked += tickKey(step)
        _state.update { it.copy(outcome = null, refusal = null) }
        refresh()
    }

    /** Asks about the ticked steps. A KFMIOP the logs ask for goes to Torque & Timing here, as following its link does. */
    fun requestWrite(writeTarget: WriteTarget) {
        _state.update { it.copy(pending = null, outcome = null, refusal = null) }
        val draft = (writeTarget as? WriteTarget.ToDraft)?.draft ?: return
        refresh()
        val steps = _state.value.steps.filter { it.ticked && it.writable }.map { it.step }
        if (steps.isEmpty()) return

        val torqueState = torque.uiState.value.kfmiopState
        var handedNow = false
        if (ChainStep.TORQUE in steps && !torqueState.userActedOnKfmiop && torqueState.handoff?.map != kfmiop?.map) {
            kfmiop?.let {
                torque.takeSignalChainKfmiop(it)
                handedNow = true
            }
        }
        when (val prepared = prepare(steps, writeTarget)) {
            is Prepared.Refused -> {
                if (handedNow) torque.takeBackSignalChainKfmiop()
                _state.update { it.copy(refusal = prepared.reason) }
            }
            is Prepared.Batch -> _state.update {
                it.copy(
                    pending = PendingChainWrite(draft, prepared.names, prepared.warnings, prepared.batch, steps, handedNow)
                )
            }
        }
        refresh()
    }

    fun dismissWrite() {
        val pending = _state.value.pending ?: return
        _state.update { it.copy(pending = null) }
        if (pending.handedNow) torque.takeBackSignalChainKfmiop()
        refresh()
    }

    fun confirmWrite(writeTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val pending = _state.value.pending ?: return
        _state.update { it.copy(pending = null) }
        // The yes is for the draft it was asked about; the gateway writes to whatever draft is open now.
        if ((writeTarget as? WriteTarget.ToDraft)?.draft != pending.draft) {
            if (pending.handedNow) torque.takeBackSignalChainKfmiop()
            _state.update { it.copy(refusal = "The draft changed while the question was open. Nothing was written.") }
            refresh()
            return
        }
        // Asked again: a page, the file or the logs may have moved while the question was open.
        val now = prepare(pending.steps, writeTarget)
        val outcome = when {
            now is Prepared.Refused -> BinWriteOutcome.Error(now.reason)
            now is Prepared.Batch && !sameBatch(now.batch, pending.batch) ->
                BinWriteOutcome.Error("The pages changed while the question was open. Nothing was written.")
            else -> {
                val batch = (now as Prepared.Batch).batch
                val written = try {
                    session.binWriter.writeBatchToDraft(batch)
                } catch (e: Exception) {
                    BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
                }
                now.written.forEach { it(written) }
                written
            }
        }
        if (outcome !is BinWriteOutcome.Success && pending.handedNow) torque.takeBackSignalChainKfmiop()
        _state.update { it.copy(outcome = outcome) }
        refresh()
    }

    fun clearOutcome() {
        _state.update { it.copy(outcome = null) }
    }

    private sealed interface Prepared {
        data class Refused(val reason: String) : Prepared
        class Batch(
            val names: List<String>,
            val warnings: List<String>,
            val batch: List<Pair<TableDefinition, Map3d>>,
            val written: List<(BinWriteOutcome) -> Unit>,
        ) : Prepared
    }

    private fun prepare(steps: List<ChainStep>, writeTarget: WriteTarget): Prepared {
        val writes = steps.map { step ->
            step to when (step) {
                ChainStep.TORQUE -> torque.kfmiopStepWrite(writeTarget)
                ChainStep.VE -> veModel.stepWrite()
                ChainStep.BOOST -> boost.stepWrite()
            }
        }
        val names = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val written = mutableListOf<(BinWriteOutcome) -> Unit>()
        val batch = LinkedHashMap<Int, Pair<TableDefinition, Map3d>>()
        for ((step, write) in writes) {
            when (write) {
                is StepWrite.Refused -> return Prepared.Refused(write.reason)
                // A ticked step that no longer writes is said, never dropped in silence.
                is StepWrite.Nothing -> return Prepared.Refused(write.reason ?: "${stepName(step)} has nothing to write now")
                is StepWrite.Ready -> {
                    names += write.names
                    warnings += write.warnings
                    written += write.written
                    for (entry in write.batch) {
                        val address = entry.first.zAxis.address
                        val other = batch[address]
                        if (other != null && other.second != entry.second) {
                            return Prepared.Refused(
                                "${other.first.tableName} and ${entry.first.tableName} would write different values at " +
                                    "0x${address.toString(16).uppercase()}"
                            )
                        }
                        batch[address] = entry
                    }
                }
            }
        }
        val whole = batch.values.toList()
        session.calibration.state.value.binFile?.let { file ->
            try {
                session.binWriter.checkBatch(file, whole)
            } catch (e: Exception) {
                return Prepared.Refused(e.message ?: e.javaClass.simpleName)
            }
        }
        return Prepared.Batch(names.distinct(), warnings.distinct(), whole, written)
    }

    private fun stepName(step: ChainStep) = when (step) {
        ChainStep.TORQUE -> "Torque & Timing"
        ChainStep.VE -> "VE Model"
        ChainStep.BOOST -> "Boost Control"
    }

    private fun sameBatch(a: List<Pair<TableDefinition, Map3d>>, b: List<Pair<TableDefinition, Map3d>>): Boolean =
        a.size == b.size && a.indices.all { a[it].first == b[it].first && a[it].second == b[it].second }
}

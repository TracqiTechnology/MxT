package ui.screens.displacement

import data.parser.xdf.TableDefinition
import data.project.CarHardware
import data.project.draft.WriteTarget
import domain.model.displacement.DisplacementCalculation
import domain.model.displacement.DisplacementCalculation.Constant
import domain.model.wdkugdn.WdkugdnInputs
import domain.port.BinWriteOutcome
import domain.port.CalibrationState
import domain.session.CarSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import ui.screens.enginespeed.SettingsUiState
import java.io.Closeable
import java.io.File

internal data class DisplacementView(val litres: Double, val constants: List<Constant>)

internal class DisplacementViewModel(private val session: CarSession) : Closeable {
    private val scope = CoroutineScope(SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default)
    private val writer = session.binWriter
    private val settings = session.settings
    private val calibration = session.calibration.state
    private val writeLock = Mutex()

    private data class Source(
        val bin: File?,
        val readCommit: Long,
        val selection: Int,
        val definitions: List<TableDefinition>,
    )
    private data class Edits(val source: Source? = null, val values: Map<String, Double> = emptyMap())
    private data class WriteState(val busy: Boolean = false, val outcome: BinWriteOutcome? = null, val commit: Long? = null)
    private data class Inputs(val cal: CalibrationState, val hardware: CarHardware, val litres: Double, val edits: Map<String, Double>)

    private val edits = MutableStateFlow(Edits())
    private val writeState = MutableStateFlow(WriteState())

    val state = combine(calibration, settings.hardware, settings.primaryFuelingSettings, edits) { cal, hardware, engine, manual ->
        Inputs(cal, hardware, engine.displacement, manual.values.takeIf { manual.source == cal.source() }.orEmpty())
    }.combine(combine(writer.writeTargetFlow, writeState, ::Pair)) { inputs, (target, write) ->
        val cal = inputs.cal
        val tables = DisplacementCalculation.resolve(cal.tables)
        val constants = DisplacementCalculation.propose(tables, inputs.hardware, inputs.litres, writer, inputs.edits)
        val missing = DisplacementCalculation.names.filterNot(tables::containsKey).map { name ->
            val withheld = cal.withheldDefinitions.firstOrNull { WdkugdnInputs.isNamed(it.name.trim(), name) }
            if (withheld == null) name else "$name (${withheld.reason})"
        }
        val loading = cal.isReading || cal.isRereadPending || cal.readCommit < (write.commit ?: 0L)
        val result = runCatching {
            if (loading || write.busy) emptyList()
            else DisplacementCalculation.changedBatch(cal, constants, writer)
        }
        val batch = result.getOrDefault(emptyList())
        val names = constants.filter { constant -> batch.any { it.first == constant.table.first } }.map { it.name }
        SettingsUiState(
            loading = loading,
            target = target,
            edits = inputs.edits,
            view = DisplacementView(inputs.litres, constants),
            missing = missing,
            changes = names,
            canWrite = names.isNotEmpty() && target !is WriteTarget.Refused,
            busy = write.busy,
            reason = result.exceptionOrNull()?.message,
            outcome = write.outcome.takeUnless { it == BinWriteOutcome.Success && names.isNotEmpty() },
        )
    }.stateIn(scope, SharingStarted.Eagerly, SettingsUiState(edits = emptyMap()))

    fun updateDisplacement(litres: Double?) {
        if (litres == null || !litres.isFinite() || litres <= 0.0) return
        val previous = settings.loadPrimaryFuelingSettings()
        if (litres == previous.displacement) return
        try {
            DisplacementCalculation.rememberBeforeChange(calibration.value, settings, litres, writer)
            settings.savePrimaryFuelingSettings(previous.copy(displacement = litres))
            clearOutcome()
        } catch (failure: Exception) {
            writeState.update { it.copy(outcome = BinWriteOutcome.Error(failure.message ?: "Could not save displacement")) }
        }
    }

    fun edit(name: String, value: Double?) {
        val source = calibration.value.source()
        edits.update { manual ->
            val values = manual.values.takeIf { manual.source == source }.orEmpty()
            Edits(source, if (value == null) values - name else values + (name to value))
        }
        clearOutcome()
    }

    fun reset() {
        edits.value = Edits()
        clearOutcome()
    }

    suspend fun write(asked: WriteTarget) {
        if (!writeLock.tryLock()) return
        try {
            val ui = state.value
            if (!ui.canWrite || ui.target != asked) return
            writeState.update { it.copy(busy = true, outcome = null) }
            withContext(session.dispatchers.io) {
                val cal = calibration.value
                val source = cal.source()
                val hardware = settings.hardware.value
                val litres = settings.loadPrimaryFuelingSettings().displacement
                val manual = edits.value
                if (cal.isReading || cal.isRereadPending) return@withContext
                val tables = DisplacementCalculation.resolve(cal.tables)
                val overrides = manual.values.takeIf { manual.source == source }.orEmpty()
                val constants = DisplacementCalculation.propose(tables, hardware, litres, writer, overrides)
                val batch = DisplacementCalculation.changedBatch(cal, constants, writer)
                if (DisplacementView(litres, constants) != ui.view || batch.isEmpty() || source != calibration.value.source()) {
                    return@withContext
                }
                val outcome = writer.writeBatchToDraft(batch, asked = asked)
                if (outcome == BinWriteOutcome.Success) {
                    edits.compareAndSet(manual, Edits())
                    writeState.update { it.copy(commit = writer.commitCount.value, outcome = outcome) }
                    if (DisplacementCalculation.KUMSRL in tables) {
                        try {
                            val written = when (asked) {
                                is WriteTarget.ToDraft -> asked.draft.binFile
                                is WriteTarget.ToNewDraft -> writer.lastFirstDraftWrite?.draft?.takeIf {
                                    it.carId == asked.carId && it.number == asked.number && it.parent == asked.parent
                                }?.binFile
                                is WriteTarget.Refused -> null
                            } ?: error("Could not locate the written draft")
                            val readback = session.calibration.readTablesFromBin(written, tables.values.map { it.first }).getOrThrow()
                            settings.updateHardware { DisplacementCalculation.writtenBaseline(it, readback, litres) }
                        } catch (failure: Exception) {
                            val message = failure.message ?: "Could not save file displacement"
                            writeState.update { it.copy(outcome = BinWriteOutcome.Error("Draft written. $message")) }
                        }
                    }
                } else writeState.update { it.copy(outcome = outcome) }
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Exception) {
            writeState.update { it.copy(outcome = BinWriteOutcome.Error(failure.message ?: "Could not write displacement")) }
        } finally {
            writeState.update { it.copy(busy = false) }
            writeLock.unlock()
        }
    }

    private fun clearOutcome() = writeState.update { it.copy(outcome = null) }

    private fun CalibrationState.source() = Source(mapSource, readCommit, mapSelectionVersion, tableDefinitions)

    override fun close() = scope.cancel()
}

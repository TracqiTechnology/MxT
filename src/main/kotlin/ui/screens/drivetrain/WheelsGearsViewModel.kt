package ui.screens.drivetrain

import data.logs.RevisionLogStore
import data.logs.StoredLog
import data.parser.xdf.TableDefinition
import domain.model.drivetrain.GearLogInput
import domain.model.drivetrain.WheelsGears
import domain.model.drivetrain.WheelsGearsEdits
import domain.model.drivetrain.WheelsGearsPlan
import domain.model.me7settings.SettingsSnapshot
import domain.port.BinWriteOutcome
import domain.port.CalibrationState
import domain.session.CarSession
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import data.project.draft.WriteTarget
import ui.screens.enginespeed.SettingsPlan
import ui.screens.enginespeed.SettingsViewModel
import java.io.File
import kotlin.math.abs

internal class WheelsGearsView(
    val plan: WheelsGearsPlan,
    val present: Set<String>,
    val logsLoading: Boolean,
    val logErrorCount: Int,
    val unscaledHistoryCount: Int,
    val metadataError: String?,
)

internal class WheelsGearsViewModel(
    session: CarSession,
) : SettingsViewModel<WheelsGearsEdits, WheelsGearsView>(
    session = session,
    step = CalibrationStepId.WHEELS_GEARS,
    noEdits = WheelsGearsEdits(),
) {
    private data class PendingTyrePromotion(
        val expectedAimvm: Double,
        val tyre: String,
        val fromCommit: Long,
        val binFile: File?,
    )

    private var currentAimvm: Double? = null
    private var currentAimvmDef: TableDefinition? = null
    private var currentOpenBin: File? = null
    private var lastSignature: String? = null
    private var lastLogs: List<StoredLog> = emptyList()
    private var logInputs: List<GearLogInput> = emptyList()
    private var logsLoading: Boolean = false
    private var logErrorCount: Int = 0
    private var unscaledHistoryCount: Int = 0
    private var logGeneration: Long = 0L
    private var logJob: Job? = null
    private var pendingPromotion: PendingTyrePromotion? = null
    /** The write asked for moves AIMVM, so it uses up the two tyres typed for it; any other write leaves them typed. */
    private var writesTyres: Boolean = true
    private var lastHardwareTyres: Map<String, String> = session.settings.hardware.value.fileTyreByAimvm
    private val _metadataError = MutableStateFlow<String?>(null)
    val metadataError = _metadataError.asStateFlow()

    init {
        start()
        session.scope.launch(session.dispatchers.main) {
            session.settings.hardware.collect { hw ->
                val next = hw.fileTyreByAimvm
                if (next != lastHardwareTyres) {
                    lastHardwareTyres = next
                    replan()
                }
            }
        }
        session.scope.launch(session.dispatchers.main) {
            state.collect { ui ->
                if (ui.outcome is BinWriteOutcome.Error) {
                    pendingPromotion = null
                }
            }
        }
    }

    fun fileTyre(text: String) {
        edit { it.copy(fileTyre = text) }
        val aimvm = currentAimvm ?: return
        val trimmed = text.trim()
        if (WheelsGears.tyreCircumferenceMm(trimmed) == null) return
        val key = WheelsGears.aimvmKey(aimvm)
        if (session.settings.hardware.value.fileTyreByAimvm[key] == trimmed) return
        saveFileTyre(key, trimmed, afterBinWrite = false)
    }

    fun fittedTyre(text: String) = edit { it.copy(fittedTyre = text) }

    fun threshold(name: String, value: Double) =
        edit { it.copy(thresholds = it.thresholds + (name to value)) }

    fun resetThresholds() = edit { it.copy(thresholds = emptyMap()) }

    fun setLogs(signature: String, logs: List<StoredLog>) {
        if (signature == lastSignature) return
        lastSignature = signature
        lastLogs = logs
        reloadLogs(logs)
    }

    fun submitWrite(asked: WriteTarget) {
        val plan = state.value.view?.plan
        val targetAimvm = plan?.finalStoredAimvm
        val fileAimvm = plan?.fileAimvm
        val fitted = plan?.fittedTyreText?.trim().orEmpty()
        pendingPromotion = if (
            targetAimvm != null &&
            fileAimvm != null &&
            abs(targetAimvm - fileAimvm) > 1e-9 &&
            WheelsGears.tyreCircumferenceMm(fitted) != null
        ) {
            PendingTyrePromotion(
                expectedAimvm = targetAimvm,
                tyre = fitted,
                fromCommit = gateway.commitCount.value,
                binFile = currentOpenBin,
            )
        } else {
            null
        }
        writesTyres = pendingPromotion != null
        _metadataError.value = null
        write(asked)
    }

    override suspend fun load(calibration: CalibrationState, snapshot: SettingsSnapshot) {
        val newAimvm = snapshot.value(WheelsGears.AIMVM)
        val newDef = snapshot.definition(WheelsGears.AIMVM)
        val newOpen = calibration.binFile?.absoluteFile
        val defChanged = newDef != currentAimvmDef || newOpen?.length() != currentOpenBin?.length()
        currentAimvm = newAimvm
        currentAimvmDef = newDef
        currentOpenBin = newOpen

        val pending = pendingPromotion
        if (pending != null) {
            val committed = gateway.commitCount.value > pending.fromCommit
            if (committed && newAimvm != null && abs(newAimvm - pending.expectedAimvm) <= 1e-6) {
                pendingPromotion = null
                saveFileTyre(WheelsGears.aimvmKey(newAimvm), pending.tyre, afterBinWrite = true)
            } else if (!committed && newOpen != pending.binFile &&
                calibration.firstDraftWrite?.moves(pending.binFile, newOpen) != true
            ) {
                // Switched car/revision without completing the write. A first write opens its new draft before it is
                // counted, so that draft is no switch.
                pendingPromotion = null
            }
        }

        if (defChanged && lastLogs.isNotEmpty()) {
            reloadLogs(lastLogs)
        }
    }

    override fun plan(snapshot: SettingsSnapshot, edits: WheelsGearsEdits): SettingsPlan<WheelsGearsView> {
        val savedTyre = snapshot.value(WheelsGears.AIMVM)?.let { aimvm ->
            session.settings.hardware.value.fileTyreByAimvm[WheelsGears.aimvmKey(aimvm)]
        }
        val plan = WheelsGears.plan(
            snapshot = snapshot,
            edits = edits,
            savedFileTyre = savedTyre,
            logInputs = logInputs,
            gateway = gateway,
        )
        val view = WheelsGearsView(
            plan = plan,
            present = snapshot.tables.keys,
            logsLoading = logsLoading,
            logErrorCount = logErrorCount,
            unscaledHistoryCount = unscaledHistoryCount,
            metadataError = _metadataError.value,
        )
        return SettingsPlan(view, plan.values, plan.refusal)
    }

    override fun WheelsGearsEdits.without(written: WheelsGearsEdits) = WheelsGearsEdits(
        fileTyre = fileTyre.takeIf { !writesTyres || it != written.fileTyre },
        fittedTyre = fittedTyre.takeIf { !writesTyres || it != written.fittedTyre },
        thresholds = thresholds.filter { written.thresholds[it.key] != it.value },
    )

    private fun saveFileTyre(key: String, tyre: String, afterBinWrite: Boolean) {
        val result = runCatching {
            session.settings.updateHardware { hw ->
                hw.copy(fileTyreByAimvm = hw.fileTyreByAimvm + (key to tyre))
            }
        }
        result.fold(
            onSuccess = {
                lastHardwareTyres = session.settings.hardware.value.fileTyreByAimvm
                val hadError = _metadataError.value != null
                _metadataError.value = null
                if (!afterBinWrite && hadError) edit { it }
            },
            onFailure = { error ->
                val detail = error.message ?: error.javaClass.simpleName
                _metadataError.value = if (afterBinWrite) {
                    "BIN write succeeded, but tyre size could not be saved: $detail"
                } else {
                    "Could not save tyre size: $detail"
                }
                if (!afterBinWrite) edit { it }
            },
        )
    }

    private fun reloadLogs(logs: List<StoredLog>) {
        logJob?.cancel()
        val gen = ++logGeneration
        if (logs.isEmpty()) {
            logInputs = emptyList()
            logErrorCount = 0
            unscaledHistoryCount = 0
            logsLoading = false
            replan()
            return
        }
        logsLoading = true
        logErrorCount = 0
        unscaledHistoryCount = 0
        logInputs = emptyList()
        replan()

        val aimvmDef = currentAimvmDef
        val openBinLength = currentOpenBin?.length()
        val carId = session.context.carId
        val workspace = session.workspace.state.value

        logJob = session.scope.launch(session.dispatchers.main) {
            val loaded = ArrayList<GearLogInput>(logs.size)
            var errors = 0
            var fallbackCount = 0
            val revAimvmCache = HashMap<Int, Double?>()
            val revFallbackCounted = HashSet<Int>()

            for (log in logs) {
                val rowsResult = try {
                    session.logs.loadGearRows(log.file)
                } catch (e: CancellationException) {
                    throw e
                }
                if (gen != logGeneration) return@launch
                val rows = rowsResult.getOrElse {
                    errors++
                    continue
                }
                val revAimvm = resolveRevisionAimvm(
                    revision = log.revision,
                    carId = carId,
                    aimvmDef = aimvmDef,
                    openBinLength = openBinLength,
                    compatibleRevisions = workspace.revisions.filter { it.hasOpenDefinition }.map { it.number }.toSet(),
                    cache = revAimvmCache,
                )
                if (gen != logGeneration) return@launch
                if (revAimvm == null && aimvmDef != null) {
                    if (log.revision == RevisionLogStore.UNASSIGNED_REVISION || revFallbackCounted.add(log.revision)) {
                        fallbackCount++
                    }
                }
                loaded.add(GearLogInput(rows = rows, revisionAimvm = revAimvm))
            }

            if (gen != logGeneration) return@launch
            logInputs = loaded
            logErrorCount = errors
            unscaledHistoryCount = fallbackCount
            logsLoading = false
            replan()
        }
    }

    private suspend fun resolveRevisionAimvm(
        revision: Int,
        carId: String?,
        aimvmDef: TableDefinition?,
        openBinLength: Long?,
        compatibleRevisions: Set<Int>,
        cache: MutableMap<Int, Double?>,
    ): Double? {
        if (carId == null || aimvmDef == null || revision == RevisionLogStore.UNASSIGNED_REVISION) return null
        if (revision in cache) return cache[revision]
        if (revision !in compatibleRevisions) {
            cache[revision] = null
            return null
        }
        val value = withContext(session.dispatchers.io) {
            val bin = session.calibration.findRevisionBin(carId, revision)
                ?.takeIf { it.isFile && (openBinLength == null || it.length() == openBinLength) }
                ?: return@withContext null
            session.calibration.readTablesFromBin(bin, listOf(aimvmDef))
                .getOrNull()
                ?.firstOrNull()
                ?.second
                ?.zAxis
                ?.firstOrNull()
                ?.firstOrNull()
                ?.takeIf { it.isFinite() && it > 0.0 }
        }
        cache[revision] = value
        return value
    }

    override fun close() {
        logJob?.cancel()
        super.close()
    }
}

package ui.screens.lambdatarget

import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.CalibrationDefaults
import domain.model.boostrequest.Ds1Fuel
import domain.model.lambdatarget.LambdaTargetCalculator
import domain.model.lambdatarget.LambdaTargetFile
import domain.model.lambdatarget.LambdaTargetKey
import domain.model.lambdatarget.LambdaTargetLogDot
import domain.model.lambdatarget.LambdaTargetLogs
import domain.model.lambdatarget.LambdaTargetMode
import domain.model.med17.rows.BlendCurve
import domain.model.med17.rows.BlendKind
import domain.model.med17.rows.Ds1BlendCurves
import domain.model.med17.rows.mixedFuelWithoutCurveWarning
import domain.port.BinWriteOutcome
import domain.port.CalibrationState
import domain.session.CarSession
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import ui.components.MapCellCommit
import ui.components.WriteBandValue
import ui.components.parseDecimalOrNull
import java.io.Closeable
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

/** Display model for one editable lambda-target table on the screen. */
data class LambdaTargetTableUi(
    val key: LambdaTargetKey,
    val title: String,
    val subtitle: String,
    val map: Map3d,
    val decimals: Int,
    val changedCells: Set<Pair<Int, Int>>,
    val typedCells: Set<Pair<Int, Int>>,
    val fileTrace: List<Pair<Double, Double>>,
    val proposedTrace: List<Pair<Double, Double>>,
)

/** Display model for the MED17 exhaust-temperature activation curve (`KLTAIKRBTS`). */
data class LambdaTargetThresholdUi(
    val title: String,
    val currentMinC: Double,
    val currentMaxC: Double,
    val fileRangeLabel: String,
    val proposedC: Double,
    val inputText: String,
    val placeholderC: String,
    val includedInWrite: Boolean,
)

/** Display model for a MED17 rich-limit advisory (`CoEng_ratLamHomMin_Crv` / `KFLBTSBG`). */
data class LambdaTargetRichLimitUi(
    val message: String,
)

data class LambdaTargetUiState(
    val loading: Boolean = true,
    val mode: LambdaTargetMode = LambdaTargetMode.ME7_LAMFA,
    val hasAnyWritable: Boolean = false,
    val missingMessage: String? = null,
    val warnings: List<String> = emptyList(),
    val targetInputText: String = "",
    val targetPlaceholder: String = "",
    val fileFullLoadLabel: String = "unavailable",
    val targetEnabled: Boolean = true,
    val targetUnavailableReason: String? = null,
    val selectedFuel: Ds1Fuel = Ds1Fuel.GASOLINE,
    val selectedSwitch: Int = 0,
    val availableSwitches: List<Int> = emptyList(),
    val allSwitches: Boolean = false,
    val visibleTables: List<LambdaTargetTableUi> = emptyList(),
    val loggedDots: List<Pair<Double, Double>> = emptyList(),
    val readingLogs: Boolean = false,
    val threshold: LambdaTargetThresholdUi? = null,
    val richLimit: LambdaTargetRichLimitUi? = null,
    val writeTitle: String = "Lambda target",
    val writeWhat: String = "LAMFA",
    val writeValues: List<WriteBandValue> = emptyList(),
    val hasChangesToWrite: Boolean = false,
    val refusalReason: String? = null,
    val isWriting: Boolean = false,
    val writeOutcome: BinWriteOutcome? = null,
)

class LambdaTargetViewModel(
    private val session: CarSession,
) : Closeable {

    private val scope = CoroutineScope(SupervisorJob(session.scope.coroutineContext[Job]) + session.dispatchers.default)
    private val stateLock = Any()

    private val _uiState = MutableStateFlow(LambdaTargetUiState())
    val uiState: StateFlow<LambdaTargetUiState> = _uiState.asStateFlow()

    // All mutable fields below are guarded by stateLock.
    private var generation: Long = 0L
    private var calibration: CalibrationState = session.calibration.state.value
    private var resolvedFile: LambdaTargetFile? = null
    private var lastMapSource: File? = null
    private var lastTablesByKey: Map<LambdaTargetKey, Map3d> = emptyMap()
    private var lastThresholdMap: Map3d? = null

    private var selectedFuel: Ds1Fuel = Ds1Fuel.GASOLINE
    private var selectedSwitch: Int = 0
    private var allSwitches: Boolean = false

    private var singleTargetText: String? = null
    private var ds1SwitchTargetTexts: MutableMap<Pair<Ds1Fuel, Int>, String> = linkedMapOf()
    private var ds1AllSwitchTargetTexts: MutableMap<Ds1Fuel, String> = linkedMapOf()
    private var handEdits: MutableMap<LambdaTargetKey, MutableMap<Pair<Int, Int>, Double>> = linkedMapOf()
    private var thresholdText: String? = null
    private var lastWrittenThresholdC: Double? = null

    private data class SubmittedWriteSnapshot(
        val changedTableKeys: Set<LambdaTargetKey>,
        val singleTargetText: String?,
        val ds1SwitchTargetTexts: Map<Pair<Ds1Fuel, Int>, String?>,
        val ds1AllSwitchTargetTexts: Map<Ds1Fuel, String?>,
        val handEdits: Map<LambdaTargetKey, Map<Pair<Int, Int>, Double>>,
        val thresholdIncluded: Boolean,
        val thresholdText: String?,
    )

    private var latestEvaluation: LambdaTargetCalculator.Evaluation? = null
    private var pendingSubmittedWrite: SubmittedWriteSnapshot? = null
    private var isWriting: Boolean = false
    private var writeOutcome: BinWriteOutcome? = null

    private data class LogRead(val signature: String?, val files: List<File>, val fuelCurve: BlendCurve?)

    private var logRead: LogRead? = null
    private var logJob: Job? = null
    private var rawLogDots: List<LambdaTargetLogDot> = emptyList()
    private var readingLogs: Boolean = false

    init {
        scope.launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            session.calibration.state.collect(::onCalibration)
        }
    }

    private fun onCalibration(newCal: CalibrationState) {
        synchronized(stateLock) {
            calibration = newCal
            val parseError = newCal.xdfParseError ?: newCal.a2lParseError ?: newCal.binParseError
            if (newCal.tables.isEmpty() && parseError == null && (newCal.isReading || newCal.binFile != null)) {
                publishLocked()
                return
            }

            val resolver = session.ecuModule.workflow.lambdaTarget
            val newFile = if (resolver != null && parseError == null && newCal.binFile != null) {
                resolver.resolve(newCal, session.context.hack5120)
            } else {
                null
            }

            val previousSource = lastMapSource
            val sameSource = previousSource != null && previousSource == newCal.mapSource
            val firstDraftMoved = previousSource != null &&
                newCal.firstDraftWrite?.moves(previousSource, newCal.mapSource) == true
            val unrelatedFile = previousSource != null && newCal.mapSource != null && !sameSource && !firstDraftMoved

            if (unrelatedFile || newFile == null) {
                generation++
                clearAllUserStateLocked()
                writeOutcome = null
                isWriting = false
            } else if (newFile.tables.isNotEmpty() || newFile.threshold != null) {
                val previousTables = lastTablesByKey
                val changedOnDisk = mutableSetOf<LambdaTargetKey>()
                if (previousTables.isNotEmpty()) {
                    for ((key, newTable) in newFile.tables) {
                        val oldMap = previousTables[key]
                        if (oldMap != null && oldMap != newTable.map) {
                            changedOnDisk.add(key)
                        }
                    }
                }
                val newThresholdMap = newFile.threshold?.map
                val thresholdChangedOnDisk = lastThresholdMap != null && newThresholdMap != lastThresholdMap
                val submitted = pendingSubmittedWrite
                if (changedOnDisk.isNotEmpty() || thresholdChangedOnDisk) {
                    if (submitted != null) {
                        for (key in changedOnDisk) {
                            val submittedCells = submitted.handEdits[key] ?: continue
                            val currentCells = handEdits[key] ?: continue
                            for ((coord, submittedVal) in submittedCells) {
                                if (currentCells[coord] == submittedVal) {
                                    currentCells.remove(coord)
                                }
                            }
                            if (currentCells.isEmpty()) handEdits.remove(key)
                        }
                        if (changedOnDisk.isNotEmpty()) {
                            when (newFile.mode) {
                                LambdaTargetMode.ME7_LAMFA, LambdaTargetMode.MED17_STOCK -> {
                                    if (singleTargetText == submitted.singleTargetText) {
                                        singleTargetText = null
                                    }
                                }
                                LambdaTargetMode.MED17_DS1 -> {
                                    for (key in changedOnDisk) {
                                        if (key is LambdaTargetKey.Med17Switch) {
                                            val swKey = key.fuel to key.mapSwitch
                                            if (ds1SwitchTargetTexts[swKey] == submitted.ds1SwitchTargetTexts[swKey]) {
                                                ds1SwitchTargetTexts.remove(swKey)
                                            }
                                            if (ds1AllSwitchTargetTexts[key.fuel] == submitted.ds1AllSwitchTargetTexts[key.fuel]) {
                                                ds1AllSwitchTargetTexts.remove(key.fuel)
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        if (thresholdChangedOnDisk && thresholdText == submitted.thresholdText) {
                            thresholdText = null
                        }
                        pendingSubmittedWrite = null
                    } else {
                        for (key in changedOnDisk) {
                            handEdits.remove(key)
                        }
                        if (changedOnDisk.isNotEmpty()) {
                            when (newFile.mode) {
                                LambdaTargetMode.ME7_LAMFA, LambdaTargetMode.MED17_STOCK -> {
                                    singleTargetText = null
                                }
                                LambdaTargetMode.MED17_DS1 -> {
                                    for (key in changedOnDisk) {
                                        if (key is LambdaTargetKey.Med17Switch) {
                                            ds1SwitchTargetTexts.remove(key.fuel to key.mapSwitch)
                                            ds1AllSwitchTargetTexts.remove(key.fuel)
                                        }
                                    }
                                }
                            }
                        }
                        if (thresholdChangedOnDisk) {
                            thresholdText = null
                        }
                    }
                }
            }

            val fileAppeared = resolvedFile == null && newFile != null
            resolvedFile = newFile
            if (newCal.mapSource != null && (newCal.tables.isNotEmpty() || parseError != null)) {
                lastMapSource = newCal.mapSource
            }
            lastTablesByKey = newFile?.tables?.mapValues { it.value.map }.orEmpty()
            lastThresholdMap = newFile?.threshold?.map

            // Ensure selectedSwitch points at an available switch on DS1.
            if (newFile?.mode == LambdaTargetMode.MED17_DS1) {
                val switches = availableSwitchesOf(newFile)
                if (switches.isNotEmpty() && selectedSwitch !in switches) {
                    selectedSwitch = switches.first()
                }
            }

            val request = logRead
            val fuelCurve = if (request != null) Ds1BlendCurves.from(newCal.tables)[BlendKind.FUEL] else null
            if (request != null && request.files.isNotEmpty() && newFile != null &&
                (fileAppeared || unrelatedFile || request.fuelCurve != fuelCurve)
            ) {
                readLogsLocked(request.copy(fuelCurve = fuelCurve))
            } else {
                publishLocked()
            }
        }
    }

    fun selectFuel(fuel: Ds1Fuel) = synchronized(stateLock) {
        if (selectedFuel == fuel) return
        selectedFuel = fuel
        writeOutcome = null
        publishLocked()
    }

    fun selectSwitch(mapSwitch: Int) = synchronized(stateLock) {
        if (selectedSwitch == mapSwitch) return
        selectedSwitch = mapSwitch
        writeOutcome = null
        publishLocked()
    }

    fun setAllSwitches(enabled: Boolean) = synchronized(stateLock) {
        if (allSwitches == enabled) return
        if (enabled) {
            for (fuel in Ds1Fuel.entries) {
                val current = ds1SwitchTargetTexts[fuel to selectedSwitch]
                if (!current.isNullOrBlank()) {
                    ds1AllSwitchTargetTexts[fuel] = current
                }
            }
        } else {
            for (fuel in Ds1Fuel.entries) {
                val allText = ds1AllSwitchTargetTexts[fuel]
                if (!allText.isNullOrBlank()) {
                    ds1SwitchTargetTexts[fuel to selectedSwitch] = allText
                }
            }
        }
        allSwitches = enabled
        writeOutcome = null
        publishLocked()
    }

    fun setTargetText(text: String) = synchronized(stateLock) {
        val file = resolvedFile ?: return
        when (file.mode) {
            LambdaTargetMode.ME7_LAMFA, LambdaTargetMode.MED17_STOCK -> {
                singleTargetText = text.ifEmpty { null }
            }
            LambdaTargetMode.MED17_DS1 -> {
                if (text.isBlank()) {
                    // Clearing applies to the affected fuel in both scopes so toggling cannot resurrect it.
                    ds1AllSwitchTargetTexts.remove(selectedFuel)
                    if (allSwitches) {
                        ds1SwitchTargetTexts.keys.removeAll { it.first == selectedFuel }
                    } else {
                        ds1SwitchTargetTexts.remove(selectedFuel to selectedSwitch)
                    }
                } else if (allSwitches) {
                    ds1AllSwitchTargetTexts[selectedFuel] = text
                } else {
                    ds1SwitchTargetTexts[selectedFuel to selectedSwitch] = text
                }
            }
        }
        writeOutcome = null
        publishLocked()
    }

    fun setThresholdText(text: String) = synchronized(stateLock) {
        thresholdText = text.ifEmpty { null }
        writeOutcome = null
        publishLocked()
    }

    fun commitCells(key: LambdaTargetKey, commits: List<MapCellCommit>) = synchronized(stateLock) {
        if (commits.isEmpty()) return
        val tableEdits = handEdits.getOrPut(key) { linkedMapOf() }
        for (commit in commits) {
            tableEdits[commit.row to commit.column] = commit.value
        }
        writeOutcome = null
        publishLocked()
    }

    fun resetTable(key: LambdaTargetKey) = synchronized(stateLock) {
        handEdits.remove(key)
        writeOutcome = null
        publishLocked()
    }

    fun clearSuccess() = synchronized(stateLock) {
        if (writeOutcome is BinWriteOutcome.Success) {
            writeOutcome = null
            publishLocked()
        }
    }

    fun syncLogs(signature: String?, files: List<File>) = synchronized(stateLock) {
        val curve = Ds1BlendCurves.from(calibration.tables)[BlendKind.FUEL]
        val request = LogRead(signature, files, curve)
        if (request != logRead) readLogsLocked(request)
    }

    private fun readLogsLocked(request: LogRead) {
        logRead = request
        logJob?.cancel()
        rawLogDots = emptyList()
        readingLogs = request.files.isNotEmpty()
        publishLocked()
        if (!readingLogs) return

        val gen = generation
        logJob = scope.launch {
            val dots = try {
                withContext(session.dispatchers.io) {
                    val ws = session.workspace.state.value
                    LambdaTargetLogs.readFullThrottleDots(
                        platform = session.context.family,
                        files = request.files,
                        me7Headers = ws.logHeaders,
                        med17Headers = ws.med17LogHeaders,
                        fuelBlendCurve = request.fuelCurve,
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                emptyList()
            }
            synchronized(stateLock) {
                if (generation != gen || logRead !== request) return@synchronized
                rawLogDots = dots
                readingLogs = false
                publishLocked()
            }
        }
    }

    fun write(askedTarget: WriteTarget = session.binWriter.resolveWriteTarget()) {
        val writes: List<Pair<TableDefinition, Map3d>>
        val gen: Long
        val thresholdWrittenC: Double?
        synchronized(stateLock) {
            if (isWriting) return
            val currentTarget = session.binWriter.resolveWriteTarget()
            val targetError = when {
                askedTarget is WriteTarget.Refused -> askedTarget.reason
                currentTarget is WriteTarget.Refused -> currentTarget.reason
                askedTarget != currentTarget -> WriteTarget.DRAFT_CHANGED
                else -> null
            }
            if (targetError != null) {
                writeOutcome = BinWriteOutcome.Error(targetError)
                publishLocked()
                return
            }
            if (calibration.isReading || calibration.isRereadPending) {
                writeOutcome = BinWriteOutcome.Error("Waiting for the BIN to re-read")
                publishLocked()
                return
            }
            val evaluation = latestEvaluation
            val validationError = computeRefusalLocked(evaluation)
            if (validationError != null) {
                writeOutcome = BinWriteOutcome.Error(validationError)
                publishLocked()
                return
            }
            if (evaluation == null || evaluation.writes.isEmpty()) return
            writes = evaluation.writes
            thresholdWrittenC = evaluation.threshold?.takeIf { it.includedInWrite }?.proposedValueC
            val changedKeys = evaluation.changedTableKeys.toSet()
            pendingSubmittedWrite = SubmittedWriteSnapshot(
                changedTableKeys = changedKeys,
                singleTargetText = singleTargetText,
                ds1SwitchTargetTexts = changedKeys
                    .filterIsInstance<LambdaTargetKey.Med17Switch>()
                    .associate { (it.fuel to it.mapSwitch) to ds1SwitchTargetTexts[it.fuel to it.mapSwitch] },
                ds1AllSwitchTargetTexts = changedKeys
                    .filterIsInstance<LambdaTargetKey.Med17Switch>()
                    .map { it.fuel }
                    .distinct()
                    .associateWith { ds1AllSwitchTargetTexts[it] },
                handEdits = changedKeys.associateWith { key -> handEdits[key]?.toMap().orEmpty() },
                thresholdIncluded = thresholdWrittenC != null,
                thresholdText = thresholdText,
            )
            gen = generation
            isWriting = true
            writeOutcome = null
            publishLocked()
        }

        scope.launch {
            val outcome = try {
                withContext(session.dispatchers.io) {
                    session.binWriter.writeBatchToDraft(writes, asked = askedTarget)
                }
            } catch (e: CancellationException) {
                synchronized(stateLock) {
                    if (generation == gen) {
                        isWriting = false
                        pendingSubmittedWrite = null
                        publishLocked()
                    }
                }
                throw e
            } catch (e: Exception) {
                BinWriteOutcome.Error(e.message ?: e.javaClass.simpleName)
            }

            synchronized(stateLock) {
                if (generation != gen) return@synchronized
                isWriting = false
                if (outcome is BinWriteOutcome.Success && thresholdWrittenC != null) {
                    lastWrittenThresholdC = thresholdWrittenC
                } else if (outcome !is BinWriteOutcome.Success) {
                    pendingSubmittedWrite = null
                }
                writeOutcome = outcome
                publishLocked()
            }
        }
    }

    override fun close() {
        logJob?.cancel()
        scope.cancel()
    }

    private fun clearAllUserStateLocked() {
        selectedFuel = Ds1Fuel.GASOLINE
        selectedSwitch = 0
        allSwitches = false
        singleTargetText = null
        ds1SwitchTargetTexts.clear()
        ds1AllSwitchTargetTexts.clear()
        handEdits.clear()
        thresholdText = null
        lastWrittenThresholdC = null
        latestEvaluation = null
        pendingSubmittedWrite = null
    }

    private fun publishLocked() {
        val cal = calibration
        val parseError = cal.xdfParseError ?: cal.a2lParseError ?: cal.binParseError
        if (cal.tables.isEmpty() && parseError == null && (cal.isReading || cal.binFile != null)) {
            _uiState.value = _uiState.value.copy(loading = true)
            return
        }
        val file = resolvedFile
        if (file == null || !file.hasAnyWritable) {
            latestEvaluation = null
            val message = parseError ?: when {
                cal.binFile == null -> "Open a BIN to edit lambda targets."
                session.ecuModule.workflow.lambdaTarget == null -> "Lambda Target is not available for this ECU."
                else -> "No lambda target maps were found in this definition."
            }
            _uiState.value = LambdaTargetUiState(
                loading = false,
                hasAnyWritable = false,
                missingMessage = message,
                warnings = file?.warnings.orEmpty(),
                writeOutcome = writeOutcome,
            )
            return
        }

        val parsedTargets = parseExplicitTargetsLocked(file.mode)
        val parsedThreshold = thresholdText?.trim()?.takeIf { it.isNotEmpty() }?.parseDecimalOrNull()

        val evaluation = LambdaTargetCalculator.evaluate(
            file = file,
            selectedFuel = selectedFuel,
            selectedSwitch = selectedSwitch,
            allSwitches = allSwitches,
            explicitTargets = parsedTargets,
            handEdits = handEdits,
            explicitThresholdC = parsedThreshold,
            lastWrittenThresholdC = lastWrittenThresholdC,
            storedValue = session.binWriter::storedValue,
        )
        latestEvaluation = evaluation

        val visibleKeys: List<LambdaTargetKey> = when (file.mode) {
            LambdaTargetMode.ME7_LAMFA -> file.tables.keys.toList()
            LambdaTargetMode.MED17_STOCK -> file.tables.keys.toList()
            LambdaTargetMode.MED17_DS1 -> listOfNotNull(
                LambdaTargetKey.Med17Switch(selectedFuel, selectedSwitch).takeIf { it in file.tables }
            )
        }

        val visibleTables = visibleKeys.mapNotNull { key ->
            val proposal = evaluation.tables[key] ?: return@mapNotNull null
            val (fileTrace, propTrace) = LambdaTargetCalculator.fullThrottleTraces(proposal.table, proposal.proposed)
            val decimals = proposal.table.definition.zAxis.decimalPl.coerceIn(2, 4)
            LambdaTargetTableUi(
                key = key,
                title = proposal.table.title,
                subtitle = proposal.table.definition.tableName,
                map = proposal.proposed,
                decimals = decimals,
                changedCells = proposal.changedCells,
                typedCells = proposal.typedCells,
                fileTrace = fileTrace.map { it.rpm to it.lambda },
                proposedTrace = propTrace.map { it.rpm to it.lambda },
            )
        }

        val dots = LambdaTargetLogs.dotsForSelection(rawLogDots, file.mode, selectedFuel, selectedSwitch)
        val mixedWithoutCurve = file.mode == LambdaTargetMode.MED17_DS1 &&
            LambdaTargetLogs.hasMixedRowsWithoutCurve(rawLogDots, selectedSwitch)
        val warnings = if (mixedWithoutCurve) file.warnings + mixedFuelWithoutCurveWarning(BlendKind.FUEL) else file.warnings

        val currentTargetText = when (file.mode) {
            LambdaTargetMode.ME7_LAMFA, LambdaTargetMode.MED17_STOCK -> singleTargetText.orEmpty()
            LambdaTargetMode.MED17_DS1 -> if (allSwitches) {
                ds1AllSwitchTargetTexts[selectedFuel].orEmpty()
            } else {
                ds1SwitchTargetTexts[selectedFuel to selectedSwitch].orEmpty()
            }
        }
        val targetPlaceholder = evaluation.fileFullLoadLambda?.let(::formatLambda).orEmpty()
        val fileFullLoadLabel = evaluation.fileFullLoadLambda?.let { "${formatLambda(it)} λ" } ?: "unavailable"

        val thresholdUi = evaluation.threshold?.takeIf { it.visible }?.let { th ->
            LambdaTargetThresholdUi(
                title = th.curve.definition.tableName,
                currentMinC = th.curve.minC,
                currentMaxC = th.curve.maxC,
                fileRangeLabel = "${formatTempRange(th.curve.minC, th.curve.maxC)} °C",
                proposedC = th.proposedValueC,
                inputText = thresholdText.orEmpty(),
                placeholderC = formatTemp(th.proposedValueC),
                includedInWrite = th.includedInWrite,
            )
        }

        val richLimitUi = evaluation.richLimitAdvisory?.let { adv ->
            val source = when {
                adv.fromHomMinCurve && adv.fromKflbtsbg -> "CoEng_ratLamHomMin_Crv / KFLBTSBG"
                adv.fromHomMinCurve -> "CoEng_ratLamHomMin_Crv"
                else -> "KFLBTSBG"
            }
            LambdaTargetRichLimitUi(
                message = "$source ${formatLambda(adv.highestFloorLambda)} λ",
            )
        }

        val tableWriteCount = evaluation.changedTableKeys.size
        val batchCount = evaluation.writes.size
        val thresholdIncluded = evaluation.threshold?.includedInWrite == true
        val (writeTitle, writeWhat) = when {
            file.mode == LambdaTargetMode.ME7_LAMFA -> "Lambda target" to "LAMFA"
            tableWriteCount > 0 && thresholdIncluded ->
                "Lambda target · Threshold" to mapCountLabel(batchCount)
            tableWriteCount == 0 && thresholdIncluded ->
                "Lambda target threshold" to mapCountLabel(batchCount)
            else ->
                "Lambda target" to mapCountLabel(batchCount.coerceAtLeast(1))
        }

        val writeValues = buildWriteValues(file, evaluation)
        val refusal = computeRefusalLocked(evaluation)

        _uiState.value = LambdaTargetUiState(
            loading = false,
            mode = file.mode,
            hasAnyWritable = true,
            missingMessage = null,
            warnings = warnings,
            targetInputText = currentTargetText,
            targetPlaceholder = targetPlaceholder,
            fileFullLoadLabel = fileFullLoadLabel,
            targetEnabled = evaluation.targetUnavailableReason == null,
            targetUnavailableReason = evaluation.targetUnavailableReason,
            selectedFuel = selectedFuel,
            selectedSwitch = selectedSwitch,
            availableSwitches = if (file.mode == LambdaTargetMode.MED17_DS1) availableSwitchesOf(file) else emptyList(),
            allSwitches = allSwitches,
            visibleTables = visibleTables,
            loggedDots = dots,
            readingLogs = readingLogs,
            threshold = thresholdUi,
            richLimit = richLimitUi,
            writeTitle = writeTitle,
            writeWhat = writeWhat,
            writeValues = writeValues,
            hasChangesToWrite = evaluation.writes.isNotEmpty(),
            refusalReason = refusal,
            isWriting = isWriting,
            writeOutcome = writeOutcome,
        )
    }

    private fun parseExplicitTargetsLocked(mode: LambdaTargetMode): Map<Ds1Fuel?, Double> {
        val result = linkedMapOf<Ds1Fuel?, Double>()
        when (mode) {
            LambdaTargetMode.ME7_LAMFA, LambdaTargetMode.MED17_STOCK -> {
                val parsed = singleTargetText?.trim()?.takeIf { it.isNotEmpty() }?.parseDecimalOrNull()
                if (parsed != null) result[null] = parsed
            }
            LambdaTargetMode.MED17_DS1 -> {
                if (allSwitches) {
                    for ((fuel, text) in ds1AllSwitchTargetTexts) {
                        val parsed = text.trim().takeIf { it.isNotEmpty() }?.parseDecimalOrNull()
                        if (parsed != null) result[fuel] = parsed
                    }
                } else {
                    for ((key, text) in ds1SwitchTargetTexts) {
                        if (key.second == selectedSwitch) {
                            val parsed = text.trim().takeIf { it.isNotEmpty() }?.parseDecimalOrNull()
                            if (parsed != null) result[key.first] = parsed
                        }
                    }
                }
            }
        }
        return result
    }

    private fun computeRefusalLocked(evaluation: LambdaTargetCalculator.Evaluation?): String? {
        if (calibration.isRereadPending) return "Waiting for the BIN to re-read"
        val file = resolvedFile ?: return null

        // Check unparsable target text
        val activeTargetText = when (file.mode) {
            LambdaTargetMode.ME7_LAMFA, LambdaTargetMode.MED17_STOCK -> singleTargetText
            LambdaTargetMode.MED17_DS1 -> if (allSwitches) {
                ds1AllSwitchTargetTexts[selectedFuel]
            } else {
                ds1SwitchTargetTexts[selectedFuel to selectedSwitch]
            }
        }
        if (!activeTargetText.isNullOrBlank() && activeTargetText.trim().parseDecimalOrNull() == null) {
            return "Enter a numeric lambda target"
        }
        if (!thresholdText.isNullOrBlank() && thresholdText!!.trim().parseDecimalOrNull() == null) {
            return "Enter a numeric exhaust temperature in °C"
        }

        // W5 / W6: check every cell in every table and threshold in the write batch. Never clamp.
        val writes = evaluation?.writes.orEmpty()
        for ((def, map) in writes) {
            val range = session.binWriter.encodableRange(def.zAxis)
            for (row in map.zAxis) {
                for (value in row) {
                    if (!value.isFinite()) {
                        return "Refusing to write '${def.tableName}': cell value is not a finite number"
                    }
                    if (range != null && (value < range.start - RANGE_EPS || value > range.endInclusive + RANGE_EPS)) {
                        return "Refusing to write '${def.tableName}': ${formatLambda(value)} is outside the encodable range " +
                            "(${formatLambda(range.start)}–${formatLambda(range.endInclusive)})"
                    }
                }
            }
        }
        return null
    }

    private fun buildWriteValues(
        file: LambdaTargetFile,
        evaluation: LambdaTargetCalculator.Evaluation,
    ): List<WriteBandValue> = buildList {
        when (file.mode) {
            LambdaTargetMode.ME7_LAMFA -> {
                val proposal = evaluation.tables[LambdaTargetKey.Me7Lamfa]
                if (proposal != null && LambdaTargetKey.Me7Lamfa in evaluation.changedTableKeys) {
                    val beforeLam = LambdaTargetCalculator.fullLoadMedian(file, listOf(proposal.table))
                    val afterLam = proposedFullLoadMedian(file, listOf(proposal))
                    if (beforeLam != null && afterLam != null) {
                        add(
                            WriteBandValue(
                                label = "LAMFA",
                                before = formatLambda(beforeLam),
                                after = formatLambda(afterLam),
                                unit = "λ",
                            )
                        )
                    } else {
                        val n = proposal.changedCells.size
                        add(
                            WriteBandValue(
                                label = "LAMFA",
                                before = "",
                                after = "$n ${if (n == 1) "cell" else "cells"}",
                                unit = "",
                            )
                        )
                    }
                }
            }
            LambdaTargetMode.MED17_STOCK -> {
                for (key in evaluation.changedTableKeys) {
                    val proposal = evaluation.tables[key] ?: continue
                    val beforeLam = LambdaTargetCalculator.fullLoadMedian(file, listOf(proposal.table))
                    val afterLam = proposedFullLoadMedian(file, listOf(proposal))
                    if (beforeLam != null && afterLam != null) {
                        add(
                            WriteBandValue(
                                label = proposal.table.title,
                                before = formatLambda(beforeLam),
                                after = formatLambda(afterLam),
                                unit = "λ",
                            )
                        )
                    } else {
                        val n = proposal.changedCells.size
                        add(
                            WriteBandValue(
                                label = proposal.table.title,
                                before = "",
                                after = "$n ${if (n == 1) "cell" else "cells"}",
                                unit = "",
                            )
                        )
                    }
                }
            }
            LambdaTargetMode.MED17_DS1 -> {
                val changedByFuel = evaluation.changedTableKeys
                    .filterIsInstance<LambdaTargetKey.Med17Switch>()
                    .groupBy { it.fuel }
                for (fuel in Ds1Fuel.entries) {
                    val keys = changedByFuel[fuel].orEmpty()
                    if (keys.isEmpty()) continue
                    val switches = keys.map { it.mapSwitch }.sorted()
                    val proposals = keys.mapNotNull { evaluation.tables[it] }
                    val tables = proposals.map { it.table }
                    val switchText = when {
                        switches.size == 1 -> "Sw ${switches.single()}"
                        switches.size == 10 -> "All 10 switches"
                        else -> "Sw ${switches.joinToString(",")}"
                    }
                    val label = "KFLBTS ${fuel.label} · $switchText"
                    val beforeLam = LambdaTargetCalculator.fullLoadMedian(file, tables)
                    val afterLam = proposedFullLoadMedian(file, proposals)
                    if (beforeLam != null && afterLam != null) {
                        add(
                            WriteBandValue(
                                label = label,
                                before = formatLambda(beforeLam),
                                after = formatLambda(afterLam),
                                unit = "λ",
                            )
                        )
                    } else {
                        val n = proposals.sumOf { it.changedCells.size }
                        add(
                            WriteBandValue(
                                label = label,
                                before = "",
                                after = "$n ${if (n == 1) "cell" else "cells"}",
                                unit = "",
                            )
                        )
                    }
                }
            }
        }
        val th = evaluation.threshold
        if (th != null && th.includedInWrite) {
            add(
                WriteBandValue(
                    label = "Applies above exhaust",
                    before = formatTempRange(th.curve.minC, th.curve.maxC),
                    after = formatTemp(th.proposedValueC),
                    unit = "°C",
                )
            )
        }
    }

    private fun proposedFullLoadMedian(
        file: LambdaTargetFile,
        proposals: Collection<LambdaTargetCalculator.TableProposal>,
    ): Double? {
        val values = mutableListOf<Double>()
        for (proposal in proposals) {
            val weights = LambdaTargetCalculator.cellWeights(file, proposal.table) ?: continue
            for (r in 0 until proposal.table.rowCount) {
                for (c in 0 until proposal.table.colCount) {
                    if (weights[r][c] >= 1.0 - 1e-9) {
                        val v = session.binWriter.storedValue(proposal.table.definition.zAxis, proposal.proposed.zAxis[r][c])
                        if (v.isFinite()) values.add(v)
                    }
                }
            }
        }
        if (values.isEmpty()) return null
        values.sort()
        return values[(values.size - 1) / 2]
    }

    private fun availableSwitchesOf(file: LambdaTargetFile): List<Int> =
        file.tables.keys
            .filterIsInstance<LambdaTargetKey.Med17Switch>()
            .map { it.mapSwitch }
            .distinct()
            .sorted()

    private fun mapCountLabel(count: Int): String = if (count == 1) "1 map" else "$count maps"

    private fun formatLambda(value: Double): String = String.format(Locale.ROOT, "%.3f", value)

    private fun formatTemp(value: Double): String = value.roundToInt().toString()

    private fun formatTempRange(minC: Double, maxC: Double): String {
        val minInt = minC.roundToInt()
        val maxInt = maxC.roundToInt()
        return if (minInt == maxInt) minInt.toString() else "$minInt–$maxInt"
    }

    companion object {
        private const val RANGE_EPS = 1e-9
    }
}

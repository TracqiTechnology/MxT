package domain.session

import data.model.EcuPlatform
import domain.model.optimizer.KfurlSolver
import domain.model.optimizer.SignalChain
import domain.port.CalibrationMapSlot.*
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.SIGNAL_CHAIN
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.VE_MODEL
import java.io.File

internal fun signalChainProbe(): StepProbe {
    val mapSwitch = LoggedMapSwitch(::readLoggedMapSwitch)
    return StepProbe(
        stop = FlowStop(SIGNAL_CHAIN),
        maps = { inputs -> listOf(KFMIOP, KFMIRL, KFURL, KFPRG, KFPBRK, KFLDRL, KFLDIMX).mapNotNull { inputs.map(it)?.first } },
        prepare = { inputs -> prepareSignalChain(inputs, mapSwitch) },
    )
}

/** The last answer of [read], kept while the logs stay as they are: a write changes no log, and reading them is slow. */
class LoggedMapSwitch(private val read: (List<File>, EcuPlatform, Boolean) -> String) {
    private var last: Pair<List<Any>, String>? = null

    fun of(logs: List<FlowLog>, platform: EcuPlatform, hack5120: Boolean): String {
        val key = listOf(logs.map(FlowLog::cacheKey), platform, hack5120)
        last?.let { (known, slot) -> if (known == key) return slot }
        val files = logs.map(FlowLog::file)
        return holdingOpen(files) { allOpened ->
            read(files, platform, hack5120).also { slot -> last = (key to slot).takeIf { allOpened } }
        }
    }
}

private fun prepareSignalChain(inputs: StepInputs, mapSwitch: LoggedMapSwitch): StepProposal? {
    val session = inputs.session
    val module = session.ecuModule
    if (!module.optimizer.supported) return null
    val logs = inputs.logs("optimizer")
    if (logs.pending || logs.logs.isEmpty()) return null
    val workflow = module.workflow
    val hasVe = workflow.calibrationGroups.any { VE_MODEL in it.steps } && workflow.offersStep(VE_MODEL, inputs.tables)
    val ve = if (hasVe) prepareVe(inputs) else null
    val boost = prepareBoostLinearization(inputs, runWorkflow = false)
    if (ve == null && boost == null) return null
    val settings = session.settings.optimizerSettings.value
    val hack5120 = session.settings.hack5120.value || inputs.workspace.openCarHack5120
    val binaryPlatform = inputs.calibration.platformPair.binary
    val directFlow = session.settings.dualInjectionSettings.value.directInjectorFlowRateCcMin
    val profiles = inputs.workspace.defaultProfiles + inputs.workspace.userProfiles
    val assignments = session.calibration.selectedMapAssignments()
    val profileName = inputs.workspace.openCarProfileName
    return StepProposal(listOf(
        logs.logs.map(FlowLog::cacheKey), settings, hack5120, binaryPlatform, directFlow, profileName, profiles, assignments,
        inputs.workspace.logHeaders, inputs.workspace.med17LogHeaders, inputs.tables, ve?.inputs, boost?.inputs,
    )) {
        val files = logs.logs.map(FlowLog::file)
        val parsed = inputs.logReader.parseOptimizerLogs(module, files, "Signal Chain", settings.minThrottleAngle)
        if (parsed.fatalError != null) return@StepProposal null
        val analysis = analyzeSignalChain(
            module, inputs.tables, files, settings, hack5120, binaryPlatform, directFlow, profileName, profiles,
            assignments, parsed, inputs::map, session.binWriter,
            loggedMapSwitch = { _, hack -> mapSwitch.of(logs.logs, module.platform, hack) },
        ) ?: return@StepProposal null
        val duplicateKfurl = !module.physics.usesAdaptiveVeModel &&
            KfurlSolver.selectKfurl(inputs.tables, inputs.map(KFURL)).definedTwice
        if (SignalChain.build(analysis, module.platform, kfurlDefinedTwice = duplicateKfurl) !is SignalChain.Outcome.Ready) {
            return@StepProposal null
        }
        // The KFMIOP handoff has its own follower batch in Torque & Timing. Only the VE and
        // boost batches can supply a Signal Chain proposal here, even when a handoff is offered too.
        val current = inputs.tables.toMap()
        val proposals = ve?.calculate().orEmpty().filter { (definition, map) ->
            current[definition]?.let { changesStoredCells(session.binWriter, definition, it, map) } == true
        } + boost?.calculate().orEmpty()
        val byAddress = proposals.groupBy { it.first.zAxis.address }
        if (byAddress.values.any { entries -> entries.map { it.second }.distinct().size > 1 }) return@StepProposal null
        byAddress.values.map { it.first() }
    }
}

package domain.session

import data.project.draft.WriteTarget
import domain.model.optimizer.KfprgSolver
import domain.model.optimizer.KfurlSolver
import domain.model.platform.CalibrationPlatformService
import domain.port.CalibrationMapSlot.KFPBRK
import domain.port.CalibrationMapSlot.KFPRG
import domain.port.CalibrationMapSlot.KFURL
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.VE_MODEL
import kotlinx.coroutines.withContext

internal fun veModelProbe() = StepProbe(
    stop = FlowStop(VE_MODEL),
    maps = { inputs ->
        listOfNotNull(
            KfurlSolver.selectKfurl(inputs.tables, inputs.map(KFURL)).table?.first,
            KfprgSolver.selectKfprg(inputs.tables, inputs.map(KFPRG)).table?.first,
            inputs.map(KFPBRK)?.first,
        )
    },
    prepare = ::prepareVe,
)

internal fun prepareVe(inputs: StepInputs): StepProposal? {
    val url = KfurlSolver.selectKfurl(inputs.tables, inputs.map(KFURL)).table ?: return null
    val prgSelection = KfprgSolver.selectKfprg(inputs.tables, inputs.map(KFPRG))
    val prg = prgSelection.table
    val brk = inputs.map(KFPBRK)
    val logs = inputs.logs("ve-model")
    if (logs.pending || logs.logs.isEmpty()) return null
    val session = inputs.session
    val module = session.ecuModule
    val hack = session.settings.hack5120.value
    val binaryPlatform = inputs.calibration.platformPair.binary
    val displacement = session.settings.loadPrimaryFuelingSettings().displacement
    val parent = when (val target = inputs.target) {
        is WriteTarget.ToDraft -> target.draft.parent
        is WriteTarget.ToNewDraft -> target.parent
        is WriteTarget.Refused -> return null
    }
    val source = inputs.revisionBin(parent) ?: return null
    return StepProposal(listOf(
        logs.logs.map(FlowLog::cacheKey), source, source.lastModified(), source.length(),
        hack, binaryPlatform, displacement, prgSelection.definedTwice, inputs.workspace.logHeaders, inputs.workspace.med17LogHeaders,
    )) {
        val selected = listOfNotNull(url, prg, brk)
        val base = withContext(session.dispatchers.io) {
            session.calibration.readTablesFromBin(source, selected.map { it.first }).getOrNull()?.toMap()
        } ?: return@StepProposal null
        fun fromRevision(pair: FlowTable): FlowTable? = base[pair.first]?.takeIf {
            it.xAxis.contentEquals(pair.second.xAxis) && it.yAxis.contentEquals(pair.second.yAxis)
        }?.let { pair.first to it }
        val urlBase = fromRevision(url) ?: return@StepProposal null
        val prgBase = prg?.let { fromRevision(it) ?: return@StepProposal null }
        val brkBase = brk?.let { fromRevision(it) ?: return@StepProposal null }
        val parsed = parseVeSamples(
            inputs.logReader, module, logs.logs.map(FlowLog::file), "VE Model", displacement,
            module.workflow.capabilities.has5120Hack,
        )
        val in5120 = CalibrationPlatformService.effectiveHack5120(binaryPlatform, car = hack || parsed.from5120)
        val norm = module.mapCatalog.normalizeOptimizerMaps(
            inputs.tables, kfldimxPair = null, kfurlPair = urlBase, hack5120 = in5120,
            preferExplicitPairs = true,
        )
        val currentUrl = firstNonZeroRowAverage(urlBase.second).takeIf { it > 0.0 }
            ?.let { norm.normalizeKfurlScalar(it, it) } ?: return@StepProposal null
        val prgScale = prgBase?.let { KfprgSolver.physicalToTableScale(it.first, urlBase, in5120) } ?: 1.0
        val currentPrg = prgBase?.let { firstNonZeroRowAverage(it.second) / prgScale } ?: KfprgSolver.DEFAULT_KFPRG
        val samples = veSolverSamples(parsed.allSamples)
        val fit = fitVeModel(
            null, parsed.allSamples, samples, urlBase, prgBase, brkBase, prgSelection.definedTwice,
            currentUrl, currentPrg, norm.kfurlZScale, prgScale,
        )
        buildList {
            fit.kfurlCalculated?.let { add(url.first to it) }
            if (prgBase != null && fit.kfprgRefusal == null) fit.kfprgCalculated?.let { add(prgBase.first to it) }
            if (fit.kfurl != null && brkBase != null && fit.kfpbrkRefusal == null) {
                val newUrl = fit.kfurlCalculated?.let { storedVeMap(session.binWriter, urlBase.first, it) } ?: urlBase.second
                val newPrg = prgBase?.let { (definition, original) ->
                    val fitted = fit.kfprgCalculated?.takeIf { fit.kfprgRefusal == null }
                    fitted?.let { storedVeMap(session.binWriter, definition, it) } ?: original
                }
                add(brkBase.first to solveKfpbrk(
                    samples, brkBase.second,
                    { lookupRpmRow0(newUrl, it)?.times(norm.kfurlZScale) ?: currentUrl },
                    { lookupRpmRow0(newPrg, it)?.div(prgScale) ?: currentPrg },
                ))
            }
        }
    }
}

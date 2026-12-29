package domain.session

import domain.model.wdkugdn.AlphaNCalculation
import domain.model.wdkugdn.Wdkugdn
import domain.model.wdkugdn.WdkugdnCam
import domain.model.wdkugdn.WdkugdnSetup
import domain.port.CalibrationMapSlot.KFPRG
import domain.port.CalibrationMapSlot.KFURL
import domain.port.CalibrationMapSlot.KFWDKMSN
import domain.port.CalibrationMapSlot.WDKUGDN
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId.ALPHA_N

internal fun alphaNProbe() = StepProbe(
    stop = FlowStop(ALPHA_N),
    maps = { listOfNotNull(it.map(WDKUGDN)?.first) },
    prepare = prepare@{ inputs ->
        val target = inputs.map(WDKUGDN) ?: return@prepare null
        val throttle = inputs.map(KFWDKMSN) ?: return@prepare null
        val setup = WdkugdnSetup.resolve(inputs.tables, inputs.map(KFURL), inputs.map(KFPRG))
        val hack = inputs.session.settings.hack5120.value
        val calculation = setup.inputs(target.second, throttle.second, hack) ?: return@prepare null
        val logs = inputs.logs("wdkugdn")
        if (logs.pending) return@prepare null
        val headers = inputs.session.settings.wdkugdnLogHeaders.value
        StepProposal(listOf(
            calculation.kfwdkmsn, calculation.kfurl, calculation.kfprg, calculation.kumsrl,
            calculation.klaf, calculation.referencePvdkHpa, headers,
            inputs.workspace.logHeaders, logs.logs.map(FlowLog::cacheKey),
        )) {
            val camLogs = if (logs.logs.isEmpty()) emptyList() else {
                val parsed = inputs.logReader.parseWdkugdnLogs(logs.logs.map { it.file }, headers.intakeCamAngle)
                if (parsed.refusal != null) return@StepProposal null
                parsed.logs
            }
            val cam = WdkugdnCam.binDomain(target.second.xAxis.toList(), camLogs, headers.intakeCamAngle)
            val proposal = AlphaNCalculation.chokeBoundary(setup, target.second, throttle.second, hack, cam)
                as? Wdkugdn.Calculation.Done
            proposal?.let { listOf(target.first to it.map) }
        }
    },
)

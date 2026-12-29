package domain.session

import ecu.api.EcuWorkflowDescriptor
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

/**
 * Quiet probe for [CalibrationStepId.LAMBDA_TARGET].
 *
 * Owns only the writable lambda-target tables and identified threshold curve (including when
 * hidden) from [EcuWorkflowDescriptor.lambdaTarget]. Has no `prepare` proposal, so edits or logs
 * never turn the step amber (`READY`); only draft byte differences in owned maps give `DONE`.
 */
internal fun lambdaTargetProbe(workflow: EcuWorkflowDescriptor): StepProbe? {
    val resolver = workflow.lambdaTarget ?: return null
    return StepProbe(
        stop = FlowStop(CalibrationStepId.LAMBDA_TARGET),
        maps = { inputs ->
            resolver.resolve(inputs.calibration, inputs.workspace.openCarHack5120).ownedDefinitions
        },
    )
}

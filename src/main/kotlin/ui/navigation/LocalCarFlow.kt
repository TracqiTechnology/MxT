package ui.navigation

import androidx.compose.runtime.compositionLocalOf
import domain.session.CarFlow
import domain.session.StepStatus
import ui.components.tq.TqStepStatus

val LocalCarFlow = compositionLocalOf { CarFlow() }

internal fun StepStatus.toDot(): TqStepStatus = when (this) {
    StepStatus.NONE -> TqStepStatus.NONE
    StepStatus.READY -> TqStepStatus.READY
    StepStatus.DONE -> TqStepStatus.DONE
}

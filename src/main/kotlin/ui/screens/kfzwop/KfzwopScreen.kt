package ui.screens.kfzwop

import domain.port.BinWriteOutcome
import ui.components.BinWriteStatus

internal fun BinWriteOutcome?.toWriteStatus(): BinWriteStatus = when (this) {
    null -> BinWriteStatus.Idle
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}

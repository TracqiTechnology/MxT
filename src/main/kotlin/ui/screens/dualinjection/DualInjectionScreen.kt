package ui.screens.dualinjection

import androidx.compose.runtime.Composable
import domain.port.BinWriteOutcome
import ui.components.BinWriteStatus
import java.io.File

/**
 * Compatibility entrypoint delegating to [Med17InjectorsScreen] (tabs 0/1) and
 * [Med17PfiShareScreen] (tab 2).
 */
@Composable
fun DualInjectionScreen(
    initialTab: Int = 0,
    initialKrktePfi: String? = null,
    initialKrkteGdi: String? = null,
    preloadedPfiLogFile: File? = null,
    onOpenSetup: (() -> Unit)? = null,
    viewModel: DualInjectionViewModel? = null,
) {
    when (initialTab) {
        2 -> Med17PfiShareScreen(
            initialKrktePfi = initialKrktePfi,
            initialKrkteGdi = initialKrkteGdi,
            preloadedPfiLogFile = preloadedPfiLogFile,
            onOpenSetup = onOpenSetup,
            viewModel = viewModel,
        )
        1 -> Med17InjectorsScreen(
            initialView = Med17InjectorsView.DIRECT_INJECTOR,
            onOpenSetup = onOpenSetup,
            viewModel = viewModel,
        )
        else -> Med17InjectorsScreen(
            initialView = Med17InjectorsView.PORT_INJECTOR,
            onOpenSetup = onOpenSetup,
            viewModel = viewModel,
        )
    }
}

internal fun BinWriteOutcome?.toWriteStatus(): BinWriteStatus = when (this) {
    null -> BinWriteStatus.Idle
    is BinWriteOutcome.Success -> BinWriteStatus.Success
    is BinWriteOutcome.Error -> BinWriteStatus.Error(message)
}

package ui.screens.kfzwop

import androidx.compose.runtime.Composable
import ui.screens.kfzw.AxisSyncBanner
import ui.screens.kfzw.PageNotice
import ui.screens.kfzw.extrapolationText

/** What KFZWOP's tables need said above them: cells past the file's axes, and KFMIOP's axes waiting to be taken over. */
@Composable
internal fun KfzwopNotices(
    state: KfzwopUiState,
    mapLabel: String,
    onApplyXAxis: (Array<Double>) -> Unit,
    onApplyYAxis: (Array<Double>) -> Unit,
) {
    state.loadAxisNote?.let { PageNotice(it, "kfzwop-load-axis-left") }
    val extrapolated = state.loadExtrapolationNotice
    if (extrapolated != null) {
        PageNotice(extrapolated, "kfzwop-extrapolated")
    } else if (state.extrapolatedCount > 0) {
        PageNotice(extrapolationText(state.extrapolatedCount, state.totalCells), "kfzwop-extrapolated")
    }
    AxisSyncBanner(
        label = "KFMIOP RPM axis was edited.",
        mapLabel = mapLabel,
        syncAxis = state.kfmiopSyncYAxis,
        editedAxis = state.editedYAxis,
        onApply = onApplyYAxis,
        testTagPrefix = "kfzwop-sync-y",
        refusal = state.syncRefusal,
    )
    AxisSyncBanner(
        label = "KFMIOP load axis was recalculated.",
        mapLabel = mapLabel,
        syncAxis = state.kfmiopSyncXAxis,
        editedAxis = state.editedXAxis,
        onApply = onApplyXAxis,
        testTagPrefix = "kfzwop-sync-x",
        stretchWhenSizesDiffer = state.stretchLoadAxis,
        refusal = state.syncRefusal,
    )
}

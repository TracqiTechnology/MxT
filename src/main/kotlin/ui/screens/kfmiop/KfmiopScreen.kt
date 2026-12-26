package ui.screens.kfmiop

import androidx.compose.runtime.Composable
import ui.screens.kfzw.AxisSyncBanner
import ui.screens.kfzw.PageNotice
import ui.screens.kfzw.extrapolationText

/** What KFMIOP's tables need said above them. */
@Composable
internal fun KfmiopNotices(state: KfmiopUiState, onApplyRpmAxis: (Array<Double>) -> Unit) {
    if (state.keepKfmiop) return
    if (state.extrapolatedCount > 0) {
        PageNotice(extrapolationText(state.extrapolatedCount, state.totalCells), "kfmiop-extrapolated")
    }
    state.atMaximumNotice?.let { PageNotice(it, "kfmiop-at-maximum") }
    AxisSyncBanner(
        label = "${state.kfmirl.label} RPM axis was edited.",
        mapLabel = state.mapLabel,
        syncAxis = state.kfmirl.ownRpmAxis,
        editedAxis = state.editedYAxis,
        onApply = onApplyRpmAxis,
        testTagPrefix = "kfmiop-sync-y",
    )
}

package ui.screens.kfzw

import androidx.compose.runtime.Composable
import ui.components.tq.StatusKind

/** What KFZW's tables need said above them: what was extrapolated, and KFMIOP's axes waiting to be taken over. */
@Composable
internal fun KfzwNotices(
    state: KfzwUiState,
    switched: Boolean,
    onApplyXAxis: (Array<Double>) -> Unit,
    onApplyYAxis: (Array<Double>) -> Unit,
) {
    val multi = !switched && state.useMultiSwitchMode
    // With the switch maps in use, or in the file, a change to the native KFZW does nothing.
    if (!switched && (multi || (state.isDs1MapSwitch && !state.kfmiopIsScalar))) {
        PageNotice("DS1 reads its switch maps, not native KFZW.", "kfzw-ds1-notice")
    }
    state.loadAxisNote?.let { PageNotice(it, "kfzw-load-axis-left") }
    if (!multi) state.pastAxisNotice?.let { PageNotice(it, "kfzw-past-axis-notice") }
    val warning = if (multi) state.switchUpwardExtrapolationWarning else state.singleUpwardExtrapolationWarning
    warning?.let {
        PageNotice(it, if (multi) "kfzw-switch-upward-extrap-warning" else "kfzw-upward-extrap-warning", StatusKind.Bad)
    }
    val prefix = if (multi) "kfzw-switch-sync" else "kfzw-sync"
    // Apply is a direct copy on the rpm axis, so it is only offered when the breakpoint counts match (bug #15).
    AxisSyncBanner(
        label = "KFMIOP RPM axis was edited.",
        mapLabel = "KFZW",
        syncAxis = state.kfmiopSyncYAxis,
        editedAxis = if (multi) state.editedSwitchYAxis else state.editedYAxis,
        onApply = onApplyYAxis,
        testTagPrefix = "$prefix-y",
        refusal = state.syncRefusal,
    )
    // On MED17 the counts differ (KFMIOP 14 vs KFZW 16) and KFZW's load axis is shared by dozens of other maps, so the
    // banner is reference-only there (bug #15). Elsewhere KFZW's own axis is stretched (ME7 551M: 11 vs 12).
    AxisSyncBanner(
        label = "KFMIOP load axis was recalculated.",
        mapLabel = "KFZW",
        syncAxis = state.kfmiopSyncXAxis,
        editedAxis = if (multi) state.editedSwitchXAxis else state.editedXAxis,
        onApply = onApplyXAxis,
        testTagPrefix = "$prefix-x",
        stretchWhenSizesDiffer = !state.isDs1MapSwitch,
        refusal = state.syncRefusal,
    )
}

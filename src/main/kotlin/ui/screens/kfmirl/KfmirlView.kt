package ui.screens.kfmirl

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ui.components.LabelledCheckbox
import ui.components.tq.TqPillField
import ui.screens.kfzw.PageNotice
import ui.theme.TqTheme
import java.util.Locale

/**
 * What KFMIRL needs beside its tables: the max load it is scaled to where KFMIOP is a single value, the cells past its
 * old rpm axis, and why it is left as it is.
 */
@Composable
internal fun KfmirlNotices(
    state: KfmirlUiState,
    onTargetMaxLoadChange: (String) -> Unit,
    onScaleLoadZValuesChange: (Boolean) -> Unit,
) {
    if (state.isScalar && state.pair != null) ScalarRow(state, onTargetMaxLoadChange, onScaleLoadZValuesChange)
    state.rpmRescale?.takeIf { it.extrapolatedCount > 0 }?.let {
        PageNotice(
            "${it.extrapolatedCount} of ${it.totalCells} cells lie past the old rpm axis: they keep its edge values.",
            "kfmirl-extrapolated",
        )
    }
    state.leftOut?.let { PageNotice("${state.label} stays as it is: $it", "kfmirl-left-out") }
}

/** The max load KFMIRL is scaled to where KFMIOP is a single value. */
@Composable
private fun ScalarRow(
    state: KfmirlUiState,
    onTargetMaxLoadChange: (String) -> Unit,
    onScaleLoadZValuesChange: (Boolean) -> Unit,
) {
    val colors = TqTheme.colors
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            "Max load in the file: ${"%.2f".format(Locale.ROOT, state.maxLoad)} %",
            style = TqTheme.typography.bodySmall,
            color = colors.text2,
            modifier = Modifier.weight(1f),
        )
        LabelledCheckbox(
            "Scale the loads, keep the torque axis",
            state.scaleLoadZValues,
            onScaleLoadZValuesChange,
            Modifier.testTag("kfmirl-scalar-scale-z"),
        )
        TqPillField(
            value = state.targetMaxLoad,
            onValueChange = onTargetMaxLoadChange,
            modifier = Modifier.width(130.dp).testTag("kfmirl-target-max-load"),
        )
        Text("%", style = TqTheme.typography.bodySmall, color = colors.text3)
    }
}

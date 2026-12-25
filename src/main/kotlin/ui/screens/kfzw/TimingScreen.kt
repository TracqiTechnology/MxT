package ui.screens.kfzw

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.theme.TqTheme

/** A warning beside a map on the Torque & Timing page. */
@Composable
internal fun PageNotice(text: String, tag: String, kind: StatusKind = StatusKind.Warn) {
    val colors = TqTheme.colors
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        StatusDot(kind, size = 8.dp)
        Text(
            text = text,
            style = TqTheme.typography.bodySmall,
            color = if (kind == StatusKind.Bad) colors.bad else colors.text2,
            modifier = Modifier.testTag(tag),
        )
    }
}

/** How many cells of a resampled map lie past the breakpoints it was calculated from. */
internal fun extrapolationText(extrapolated: Int, total: Int): String =
    "$extrapolated of $total cells were extrapolated beyond the original axis range — edge values were held constant"

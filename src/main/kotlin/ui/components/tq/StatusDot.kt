package ui.components.tq

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import ui.theme.TqTheme

/** Status dot meaning: lime ok, amber warn, coral bad, violet recording. */
enum class StatusKind { Ok, Warn, Bad, Recording }

/** Status dot (design-system.md, "Status dots"): an 8-10 px circle. Decorative: no semantics. */
@Composable
fun StatusDot(kind: StatusKind, modifier: Modifier = Modifier, size: Dp = 8.dp) {
    val colors = TqTheme.colors
    val color = when (kind) {
        StatusKind.Ok -> colors.lime
        StatusKind.Warn -> colors.amber
        StatusKind.Bad -> colors.coral
        StatusKind.Recording -> colors.violet
    }
    Box(modifier = modifier.size(size).background(color, CircleShape))
}

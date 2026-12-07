package ui.components.tq

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import ui.theme.TqTheme

/** Chip meaning: success ("Stable"), warning ("Beta"), error ("Alpha"), info, or neutral. */
enum class ChipKind { Ok, Warn, Bad, Info, Neutral }

/**
 * Chip / tag (design-system.md, "Chip / tag"): 24 px high (small: 18 px), mono 10.5 px 700 uppercase with
 * 1.2 px tracking (small: 9.5 px), top-left/bottom-right chamfer 5 px (small: 4 px), fill and text
 * from the tq-ok/warn/bad/info tokens. The semantics text stays [text].
 */
@Composable
fun TqChip(text: String, kind: ChipKind, modifier: Modifier = Modifier, small: Boolean = false) {
    val colors = TqTheme.colors
    val (fill, content) = when (kind) {
        ChipKind.Ok -> colors.okFill to colors.ok
        ChipKind.Warn -> colors.warnFill to colors.warn
        ChipKind.Bad -> colors.badFill to colors.bad
        ChipKind.Info -> colors.infoFill to colors.info
        ChipKind.Neutral -> colors.ink.copy(alpha = 0.07f) to colors.text2
    }
    val style: TextStyle = TqTheme.typography.labelSmall.copy(
        fontSize = if (small) 9.5.sp else 10.5.sp,
        lineHeight = if (small) 11.sp else 12.6.sp,
        letterSpacing = 1.2.sp,
    )
    Box(
        modifier = modifier
            .height(if (small) 18.dp else 24.dp)
            .background(fill, if (small) TqShapes.ChipSmall else TqShapes.Chip)
            .padding(horizontal = if (small) 8.dp else 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        UppercaseLabel(label = text, style = style, color = content)
    }
}

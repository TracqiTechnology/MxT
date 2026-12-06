package ui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import data.model.StabilityLevel
import ui.components.tq.ChipKind
import ui.components.tq.TqChip

/** Tier tag: BETA is the warn (amber) chip, ALPHA the bad (coral) chip; [compact] is the small tag. */
@Composable
fun StabilityBadge(level: StabilityLevel, modifier: Modifier = Modifier, compact: Boolean = false) {
    when (level) {
        StabilityLevel.STABLE -> {} // No badge for stable features
        StabilityLevel.BETA -> TqChip(text = "BETA", kind = ChipKind.Warn, modifier = modifier, small = compact)
        StabilityLevel.ALPHA -> TqChip(text = "ALPHA", kind = ChipKind.Bad, modifier = modifier, small = compact)
    }
}

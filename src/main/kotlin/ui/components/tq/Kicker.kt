package ui.components.tq

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import ui.theme.TqTheme

/**
 * Kicker (design-system.md, label-small): mono 10.5 px 700, uppercase, 2 px tracking, in
 * tq-text-3 by default. [trailing] sits after the text (for example a tier chip). The semantics
 * text stays [text].
 */
@Composable
fun Kicker(
    text: String,
    modifier: Modifier = Modifier,
    color: Color = TqTheme.colors.text3,
    trailing: (@Composable RowScope.() -> Unit)? = null,
) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        UppercaseLabel(label = text, style = TqTheme.typography.labelSmall, color = color)
        trailing?.invoke(this)
    }
}

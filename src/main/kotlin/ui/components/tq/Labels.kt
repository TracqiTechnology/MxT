package ui.components.tq

import androidx.compose.foundation.layout.Box
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.style.TextOverflow
import java.util.Locale

/**
 * Text rendered in upper case (design-system.md: buttons, kickers and chips are uppercase;
 * Compose has no text-transform) whose accessibility text stays the source [label], so
 * `hasText("Write KFZW")` still finds a button that draws "WRITE KFZW".
 */
@Composable
internal fun UppercaseLabel(
    label: String,
    style: TextStyle,
    color: Color,
    modifier: Modifier = Modifier,
    maxLines: Int = 1,
) {
    Box(modifier = modifier.clearAndSetSemantics { text = AnnotatedString(label) }) {
        Text(
            text = inUppercase(label),
            style = style,
            color = color,
            maxLines = maxLines,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** λ is a symbol and not a letter of the label: it keeps its case. */
internal fun inUppercase(label: String): String = label.uppercase(Locale.ROOT).replace('Λ', 'λ')

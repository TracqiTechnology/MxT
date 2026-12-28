package ui.components.tq

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import ui.theme.MxtDimens
import ui.theme.TqTheme

/** A plate naming what a step needs, with one optional action to resolve it. */
@Composable
fun TqEmptyState(
    title: String,
    modifier: Modifier = Modifier,
    sentence: String? = null,
    actionLabel: String? = null,
    onAction: (() -> Unit)? = null,
) {
    val colors = TqTheme.colors
    val typography = TqTheme.typography
    Plate(modifier = modifier.fillMaxWidth()) {
        Text(title, style = typography.titleCard, color = colors.text)
        if (!sentence.isNullOrBlank()) {
            Spacer(Modifier.height(MxtDimens.space2))
            Text(
                sentence,
                style = typography.bodyMedium,
                color = colors.text2,
                modifier = Modifier.widthIn(max = MxtDimens.sizeContentForm),
            )
        }
        if (!actionLabel.isNullOrBlank() && onAction != null) {
            Spacer(Modifier.height(MxtDimens.space3))
            TqPrimaryButton(text = actionLabel, onClick = onAction, size = TqButtonSize.SMALL)
        }
    }
}

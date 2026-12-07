package ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.Button
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * The one place the draft bar's look is chosen. Today it maps the banner's roles to Material
 * components; when the theme's components land (Plate Amber, TqOutlineButton, TqPrimaryButton)
 * only this file changes.
 */

/**
 * The bar's actions are 28 dp tall, not the 40 dp of a form button, and the bar 32 dp: it sits above
 * every Calibration and Optimizer screen, and at 1100x800 the 56 dp it took with form buttons
 * pushed the KFZW table's first row out of view.
 */
internal val BAR_ACTION_HEIGHT = 28.dp
internal val BAR_ACTION_PADDING = PaddingValues(horizontal = 12.dp, vertical = 0.dp)

/** The amber bar of an open draft. */
@Composable
internal fun DraftBannerPlate(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.tertiary),
        modifier = modifier.fillMaxWidth(),
        content = { CompactActions(content) }
    )
}

/** The slim bar shown while there is no draft to write into. */
@Composable
internal fun DraftBarPlate(modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceVariant,
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.fillMaxWidth(),
        content = { CompactActions(content) }
    )
}

@Composable
private fun CompactActions(content: @Composable () -> Unit) =
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides Dp.Unspecified, content = content)

/** The bar's main action (Create draft / Continue / Finish). */
@Composable
internal fun DraftPrimaryAction(text: String, tag: String, onClick: () -> Unit) {
    Button(onClick = onClick, modifier = Modifier.height(BAR_ACTION_HEIGHT).testTag(tag), contentPadding = BAR_ACTION_PADDING) { Text(text) }
}

/** The bar's secondary action (Mark flashed). */
@Composable
internal fun DraftSecondaryAction(text: String, tag: String, onClick: () -> Unit) {
    OutlinedButton(onClick = onClick, modifier = Modifier.height(BAR_ACTION_HEIGHT).testTag(tag), contentPadding = BAR_ACTION_PADDING) { Text(text) }
}

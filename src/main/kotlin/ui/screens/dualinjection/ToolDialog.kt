package ui.screens.dualinjection

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import ui.components.tq.Plate
import ui.components.tq.TqPillField
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqShapes
import ui.theme.TqTheme

/** A page's secondary inputs, in one scrolling dialog behind a button. */
@Composable
internal fun ToolDialog(
    title: String,
    onDismiss: () -> Unit,
    tag: String,
    maxWidth: Dp = 880.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    val colors = TqTheme.colors
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Box(modifier = Modifier.padding(24.dp).widthIn(max = maxWidth).background(colors.bg, TqShapes.Plate)) {
            Plate(modifier = Modifier.fillMaxWidth().testTag(tag), contentPadding = PaddingValues(20.dp)) {
                Text(title, style = TqTheme.typography.titleMedium, color = colors.text)
                Column(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .verticalScroll(rememberScrollState())
                        .padding(vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    content = content,
                )
                Row(modifier = Modifier.align(Alignment.End)) {
                    TqPrimaryButton(
                        text = "Done",
                        onClick = onDismiss,
                        small = true,
                        modifier = Modifier.testTag("$tag-done"),
                    )
                }
            }
        }
    }
}

/** A field under its label. The label is part of the field for screen readers, not a separate text. */
@Composable
internal fun DialogField(
    label: String,
    value: String,
    onValueChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    tag: String? = null,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            label,
            style = TqTheme.typography.labelMedium,
            color = TqTheme.colors.text2,
            modifier = Modifier.clearAndSetSemantics {},
        )
        TqPillField(
            value = value,
            onValueChange = onValueChange,
            modifier = Modifier
                .fillMaxWidth()
                .then(if (tag != null) Modifier.testTag(tag) else Modifier)
                .semantics { text = AnnotatedString(label) },
        )
    }
}

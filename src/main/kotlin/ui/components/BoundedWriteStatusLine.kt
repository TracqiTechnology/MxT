package ui.components

import androidx.compose.foundation.LocalScrollbarStyle
import androidx.compose.foundation.VerticalScrollbar
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.rememberScrollbarAdapter
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * [WriteStatusLine] for reasons that can run to many lines (a refusal naming
 * dozens of cells): bounded in height so it cannot squeeze the screen out, and
 * scrollable, never truncated.
 */
@Composable
fun BoundedWriteStatusLine(
    status: BinWriteStatus,
    modifier: Modifier = Modifier,
    maxHeight: Dp = 80.dp,
    successText: String = "Written successfully"
) {
    val scroll = rememberScrollState()
    Box(modifier = Modifier.heightIn(max = maxHeight)) {
        WriteStatusLine(status, modifier.verticalScroll(scroll).padding(end = 12.dp), successText)
        if (scroll.maxValue > 0 && scroll.maxValue < Int.MAX_VALUE) {
            VerticalScrollbar(
                adapter = rememberScrollbarAdapter(scroll),
                modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                style = LocalScrollbarStyle.current.copy(
                    unhoverColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f),
                    hoverColor = MaterialTheme.colorScheme.onSurfaceVariant
                )
            )
        }
    }
}

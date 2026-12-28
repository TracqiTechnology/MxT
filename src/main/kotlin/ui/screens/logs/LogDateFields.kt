package ui.screens.logs

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.error
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import data.logs.LogDateRange
import data.logs.LogRange
import ui.components.tq.TqPillField
import ui.components.tq.TqQuietLink
import ui.components.tq.tqFocusRing
import ui.theme.TqTheme
import java.time.LocalDate

@Composable
internal fun LogDateFields(
    defaults: ClosedRange<LocalDate>,
    savedRange: LogDateRange?,
    onChange: (LogDateRange?) -> Unit,
    onInvalid: () -> Unit,
) {
    var from by remember(savedRange) { mutableStateOf(savedRange?.from) }
    var to by remember(savedRange) { mutableStateOf(savedRange?.to) }
    val startText = from ?: defaults.start.toString()
    val endText = to ?: defaults.endInclusive.toString()

    fun edit(raw: String, start: Boolean) {
        if (start) from = raw else to = raw
        val first = LogRange.parse(from ?: defaults.start.toString())
        val last = LogRange.parse(to ?: defaults.endInclusive.toString())
        if (first == null || last == null) {
            onInvalid()
            return
        }
        if (last < first) {
            if (start) to = first.toString() else from = last.toString()
        }
        val range = LogRange.overrideFor(if (!start && last < first) last else first, if (start && last < first) first else last, defaults)
        from = range?.from
        to = range?.to
        onChange(range)
    }

    Column(Modifier.fillMaxWidth().padding(bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            LogDateField("From", startText, { edit(it, start = true) }, Modifier.weight(1f))
            LogDateField("To", endText, { edit(it, start = false) }, Modifier.weight(1f))
        }
        if (from != null || to != null) {
            TqQuietLink("All logs", onClick = {
                from = null
                to = null
                onChange(null)
            }, modifier = Modifier.testTag("change-logs-all-dates"))
        }
    }
}

@Composable
private fun LogDateField(label: String, value: String, edit: (String) -> Unit, modifier: Modifier) {
    val invalid = LogRange.parse(value) == null
    val colors = TqTheme.colors
    var focused by remember { mutableStateOf(false) }
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(label, color = colors.text2, style = TqTheme.typography.labelMedium)
        TqPillField(
            value, edit,
            modifier = Modifier
                .testTag("change-logs-date-${label.lowercase()}")
                .onFocusChanged { focused = it.isFocused }
                .tqFocusRing(focused, colors.text)
                .semantics {
                    contentDescription = label
                    if (invalid) error("Use YYYY-MM-DD")
                },
            placeholder = "YYYY-MM-DD",
        )
        if (invalid) Text("Use YYYY-MM-DD", color = colors.warn, style = TqTheme.typography.bodySmall)
    }
}

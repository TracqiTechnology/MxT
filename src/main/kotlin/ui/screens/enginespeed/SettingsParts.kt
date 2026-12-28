package ui.screens.enginespeed

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import domain.port.BinWriteOutcome
import ui.components.BinWriteStatus
import ui.components.PageWithWriteBand
import ui.components.WriteBand
import ui.components.WriteBandValue
import ui.components.parseDecimalOrNull
import ui.components.tq.Plate
import ui.components.tq.TqPillField
import ui.components.tq.TqShapes
import ui.components.tq.TqTableRowDivider
import ui.navigation.LocalCarFlow
import ui.theme.TqTheme
import java.text.DecimalFormat
import java.text.DecimalFormatSymbols
import java.util.Locale

/** A value as a field shows it: no grouping, no trailing zeros. */
internal fun fieldNumber(value: Double?): String =
    if (value == null || !value.isFinite()) ""
    else DecimalFormat("0.##", DecimalFormatSymbols(Locale.ROOT)).format(value)

/** Two plates side by side where there is room for both. */
@Composable
internal fun PlatePair(first: @Composable (Modifier) -> Unit, second: (@Composable (Modifier) -> Unit)?) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val wide = maxWidth >= 760.dp
        when {
            wide -> Row(horizontalArrangement = Arrangement.spacedBy(20.dp)) {
                first(Modifier.weight(1f))
                if (second != null) second(Modifier.weight(1f)) else Box(Modifier.weight(1f))
            }
            else -> Column(verticalArrangement = Arrangement.spacedBy(20.dp)) {
                first(Modifier.fillMaxWidth())
                second?.invoke(Modifier.fillMaxWidth())
            }
        }
    }
}

@Composable
internal fun SettingsPlate(title: String, modifier: Modifier, content: @Composable ColumnScope.() -> Unit) {
    Plate(modifier) {
        Text(title, style = TqTheme.typography.titleMedium, color = TqTheme.colors.text)
        content()
    }
}

@Composable
internal fun SettingsRow(label: String, unit: String = "", control: @Composable () -> Unit) {
    TqTableRowDivider()
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(label, style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text, modifier = Modifier.weight(1f))
        control()
        Text(unit, style = TqTheme.typography.monoNumbers, color = TqTheme.colors.text3, modifier = Modifier.width(36.dp))
    }
}

/**
 * A typed value. While it has focus it keeps what was typed; after that it shows [value]. Text that is no number
 * is reported as NaN, so that the write refuses it by name.
 */
@Composable
internal fun NumberRow(
    label: String,
    unit: String,
    value: Double?,
    typed: Boolean,
    tag: String,
    onTyped: (Double?) -> Unit,
) {
    var text by remember { mutableStateOf<String?>(null) }
    SettingsRow(label, unit) {
        TqPillField(
            value = text ?: fieldNumber(value),
            onValueChange = { next ->
                text = next
                onTyped(if (next.isBlank()) null else next.parseDecimalOrNull() ?: Double.NaN)
            },
            modifier = Modifier.width(120.dp)
                .then(if (typed) Modifier.border(1.5.dp, TqTheme.colors.amber, TqShapes.Pill) else Modifier)
                .onFocusChanged { if (!it.isFocused) text = null }
                .testTag(tag),
        )
    }
}

/** The names of the page's constants the definition lacks, counted. */
@Composable
internal fun NotFound(names: List<String>) {
    if (names.isEmpty()) return
    Text(
        "${names.size} not found: ${names.joinToString(", ")}",
        style = TqTheme.typography.bodySmall,
        color = TqTheme.colors.text2,
        modifier = Modifier.testTag("settings-not-found"),
    )
}

/** The page over its write band. With nothing to write the band names the page's maps and has no button. */
@Composable
internal fun <E : Any, V : Any> SettingsPageScaffold(
    state: SettingsUiState<E, V>,
    names: List<String>,
    tag: String,
    onWrite: () -> Unit,
    values: List<WriteBandValue> = emptyList(),
    warning: @Composable () -> Unit = {},
    content: @Composable ColumnScope.() -> Unit,
) {
    val pageModifier = Modifier.padding(20.dp).testTag(tag)
    if (state.view == null) {
        Column(pageModifier.fillMaxSize().verticalScroll(rememberScrollState())) {
            Text(
                if (state.loading) "Loading…" else state.reason.orEmpty(),
                color = TqTheme.colors.text2,
            )
        }
        return
    }
    val status = when (val outcome = state.outcome) {
        BinWriteOutcome.Success -> BinWriteStatus.Success
        is BinWriteOutcome.Error -> BinWriteStatus.Error(outcome.message)
        null -> null
    }
    PageWithWriteBand(
        modifier = pageModifier,
        band = {
            val changes = state.changes
            val idle = changes.isEmpty() && state.reason == null
            val pending = state.loading || state.busy
            if (idle && status == null && (pending || LocalCarFlow.current.closing == null)) {
                RestBand(names.joinToString(" · "), Modifier.testTag("$tag-write-band"))
            } else {
                WriteBand(
                    title = changes.ifEmpty { names }.joinToString(" · "),
                    modifier = Modifier.testTag("$tag-write-band"),
                    what = when (changes.size) {
                        0 -> "maps"
                        1 -> changes.single()
                        else -> "${changes.size} maps"
                    },
                    target = state.target,
                    onWrite = onWrite,
                    enabled = state.canWrite,
                    idle = idle,
                    pending = pending,
                    reason = state.reason,
                    status = status,
                    values = values,
                    controls = { warning() },
                )
            }
        },
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(20.dp)) { content() }
    }
}

@Composable
private fun RestBand(names: String, modifier: Modifier) {
    val colors = TqTheme.colors
    Box(
        modifier = modifier
            .fillMaxWidth()
            .background(Brush.verticalGradient(listOf(colors.band1, colors.band2)), TqShapes.Plate)
            .border(1.dp, colors.bandEdge, TqShapes.Plate)
            .clip(TqShapes.Plate)
            .padding(horizontal = 24.dp, vertical = 18.dp),
    ) {
        Text(names, style = TqTheme.typography.titleMedium, color = colors.text)
    }
}

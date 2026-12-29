package ui.screens.pressuresensors

import androidx.compose.foundation.border
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import di.rememberPressureSensorsViewModel
import domain.model.med17.PressureSensorConstant
import domain.model.med17.PressureSensorDefinition
import domain.model.med17.PressureSensorInterface
import domain.model.med17.PressureSensorPosition
import domain.port.BinWriteOutcome
import ui.components.BinWriteStatus
import ui.components.PageWithWriteBand
import ui.components.WriteBand
import ui.components.WriteBandValue
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.StatusDot
import ui.components.tq.StatusKind
import ui.components.tq.TqButtonSize
import ui.components.tq.TqPillField
import ui.components.tq.TqShapes
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqTableRowDivider
import ui.components.writeQuestion
import ui.theme.TqTheme
import java.util.Locale

private val PressureSensorPosition.tag: String
    get() = if (this == PressureSensorPosition.Manifold) "manifold" else "throttle"

private val PressureSensorConstant.tag: String
    get() = when (this) {
        PressureSensorConstant.Factor -> "factor"
        PressureSensorConstant.Offset -> "offset"
        PressureSensorConstant.SensorType -> "type"
        PressureSensorConstant.UpperVoltage -> "upper"
        PressureSensorConstant.LowerVoltage -> "lower"
    }

private fun unit(constant: PressureSensorConstant, type: PressureSensorInterface?): String = when (constant) {
    PressureSensorConstant.Factor -> type?.factorUnit.orEmpty()
    PressureSensorConstant.Offset -> "hPa"
    PressureSensorConstant.SensorType -> ""
    PressureSensorConstant.UpperVoltage, PressureSensorConstant.LowerVoltage -> "V"
}

@Composable
fun PressureSensorsScreen(onOpenSetup: () -> Unit) {
    val viewModel = rememberPressureSensorsViewModel()
    val state by viewModel.state.collectAsState()
    val definition = state.definition
    val count = if (state.changeCount > 0) state.changeCount else definition?.definitions?.size ?: 0
    val what = when (count) {
        0 -> "pressure sensor values"
        1 -> "1 value"
        else -> "$count values"
    }
    val status = when (val outcome = state.outcome) {
        BinWriteOutcome.Success -> BinWriteStatus.Success
        is BinWriteOutcome.Error -> BinWriteStatus.Error(outcome.message)
        null -> if (state.nothingToWrite) BinWriteStatus.Blocked("Nothing changed") else null
    }
    val pageModifier = Modifier.padding(20.dp).testTag("pressure-sensors-page")
    val content: @Composable ColumnScope.() -> Unit = {
        when {
            state.loading -> {
                Kicker("Sensors")
                Text("Loading pressure sensors…", color = TqTheme.colors.text2)
            }
            state.openSetup || definition == null -> {
                Kicker("Sensors")
                Text(state.reason.orEmpty(), color = TqTheme.colors.warn, modifier = Modifier.testTag("pressure-sensors-refusal"))
                if (state.openSetup) TqOutlineButton("Open Setup", onClick = onOpenSetup)
            }
            else -> BoxWithConstraints(Modifier.fillMaxWidth()) {
                if (maxWidth < 760.dp) {
                    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        PressureSensorPosition.entries.forEach {
                            SensorCard(it, definition, state, viewModel, Modifier.fillMaxWidth())
                        }
                    }
                } else {
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        PressureSensorPosition.entries.forEach {
                            SensorCard(it, definition, state, viewModel, Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
    // The button stays where nothing can be written, greyed, with the reason.
    val readable = definition != null && definition.issue == null && !state.openSetup
    if (!state.loading) {
        PageWithWriteBand(
            modifier = pageModifier,
            band = {
                WriteBand(
                    title = "Pressure Sensors",
                    modifier = Modifier.testTag("pressure-sensors-write-band"),
                    what = what,
                    target = state.target,
                    onWrite = { viewModel.requestWrite(state.target) },
                    enabled = state.canWrite,
                    alwaysWrite = true,
                    pending = state.busy,
                    // Several missing constants are listed on the page; the band says it in a few words.
                    reason = state.reason?.let {
                        if (state.openSetup && '\n' in it) "No pressure sensor constant can be read" else it
                    },
                    status = status,
                    values = if (readable) bandValues(checkNotNull(definition), state) else emptyList(),
                    controls = { if (readable) BandWarnings(checkNotNull(definition), state) },
                )
            },
            content = content,
        )
    } else {
        Column(
            modifier = pageModifier.fillMaxSize().verticalScroll(rememberScrollState()),
            content = content,
        )
    }
    state.confirmation?.let { target ->
        AlertDialog(
            onDismissRequest = viewModel::dismissWrite,
            title = { Text(target.writeQuestion(what)) },
            confirmButton = {
                TqPrimaryButton("Yes", onClick = viewModel::confirmWrite, modifier = Modifier.testTag("write-confirm-yes"))
            },
            dismissButton = { TqOutlineButton("No", onClick = viewModel::dismissWrite) },
        )
    }
}

/** Counted in the band too, where it stays in view; neither blocks the write. */
@Composable
private fun BandWarnings(definition: PressureSensorDefinition, state: PressureSensorsUiState) {
    val below = PressureSensorPosition.entries.count { definition.reading(it, state.values)?.limitBelowTop == true }
    if (below > 0) {
        Warning(if (below == 1) "1 limit below the sensor's top" else "$below limits below the sensor's top",
            Modifier.testTag("pressure-sensors-band-limits"))
    }
    val missing = definition.missing.size
    if (missing > 0) {
        Warning(if (missing == 1) "1 constant missing" else "$missing constants missing",
            Modifier.testTag("pressure-sensors-band-missing"))
    }
}

@Composable
private fun Warning(text: String, modifier: Modifier = Modifier) {
    Row(
        modifier = modifier,
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        StatusDot(StatusKind.Warn, size = 8.dp)
        Text(text, style = TqTheme.typography.bodySmall, color = TqTheme.colors.warn)
    }
}

@Composable
private fun SensorCard(
    position: PressureSensorPosition,
    definition: PressureSensorDefinition,
    state: PressureSensorsUiState,
    viewModel: PressureSensorsViewModel,
    modifier: Modifier,
) {
    val fields = definition.fields(position)
    val reading = definition.reading(position, state.values)
    Plate(modifier.testTag("pressure-sensors-card-${position.tag}")) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(position.title, Modifier.weight(1f), style = TqTheme.typography.titleMedium, color = TqTheme.colors.text)
            if (state.typed.keys.any { it.position == position }) {
                TqOutlineButton(
                    "Reset",
                    onClick = { viewModel.reset(position) },
                    size = TqButtonSize.SMALL,
                    modifier = Modifier.testTag("pressure-sensors-reset-${position.tag}"),
                )
            }
        }
        fields.forEach { field ->
            val constant = field.key.constant
            val label = if (field.symbols.size > 1) "${constant.label} × ${field.symbols.size}" else constant.label
            val fileText = sensorFieldText(field.value, constant, definition.interfaceType)
            FieldRow(label, unit(constant, definition.interfaceType)) {
                val amber = field.key in state.typed
                TqPillField(
                    value = state.typed[field.key] ?: fileText,
                    onValueChange = { viewModel.type(field.key, it) },
                    enabled = state.confirmation == null && !state.busy,
                    modifier = Modifier.width(FIELD_WIDTH)
                        .then(if (amber) Modifier.border(1.5.dp, TqTheme.colors.amber, TqShapes.Pill) else Modifier)
                        .semantics { contentDescription = "${position.title}, ${constant.label}" }
                        .testTag("pressure-sensors-${position.tag}-${constant.tag}"),
                )
            }
            if (field.differs && field.key !in state.typed) Warning("The two values differ")
        }
        val limitSymbol = definition.limitSymbol(position)
        reading?.limit?.let { limit ->
            FieldRow("Limit · $limitSymbol", "mbar abs") { PlainValue(whole(limit)) }
        }
        FieldRow("Highest reading", "mbar abs") {
            PlainValue(reading?.highest?.let(::whole) ?: "–", "pressure-sensors-${position.tag}-highest")
        }
        if (reading?.limitBelowTop == true) {
            Warning("$limitSymbol is below the top of ${whole(reading.top!!)}",
                Modifier.testTag("pressure-sensors-${position.tag}-limit-warning"))
        }
        definition.missingAt(position).forEach { Warning(it) }
    }
}

private val FIELD_WIDTH = 132.dp
private val UNIT_WIDTH = 96.dp

@Composable
private fun FieldRow(label: String, unit: String, value: @Composable () -> Unit) {
    TqTableRowDivider()
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(label, Modifier.weight(1f), style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text)
        value()
        Text(unit, Modifier.width(UNIT_WIDTH), style = TqTheme.typography.monoNumbers, color = TqTheme.colors.text3)
    }
}

@Composable
private fun PlainValue(text: String, tag: String? = null) {
    Text(
        text,
        Modifier.width(FIELD_WIDTH).padding(end = 18.dp).then(if (tag != null) Modifier.testTag(tag) else Modifier),
        style = TqTheme.typography.monoNumbers,
        color = TqTheme.colors.text,
        textAlign = TextAlign.End,
    )
}

private fun whole(value: Double): String = String.format(Locale.US, "%,.0f", value)

/** The most decimals the band shows. */
private const val MAX_DECIMALS = 6

private fun bandValues(definition: PressureSensorDefinition, state: PressureSensorsUiState): List<WriteBandValue> {
    // What the write takes, by name: each as the file will hold it, to at least as many decimals as were typed, and
    // to more where the file's value and the new one would read alike.
    val changes = state.changes.mapNotNull { key ->
        val field = definition.fields(key.position).firstOrNull { it.key == key } ?: return@mapNotNull null
        val stored = definition.stored(key, state.values) ?: return@mapNotNull null
        fun text(value: Double, decimals: Int) =
            sensorFieldText(value, key.constant, definition.interfaceType, decimals)
        val typed = state.typed[key].orEmpty().replace(',', '.').substringAfterLast('.', "")
            .takeWhile(Char::isDigit).length.coerceAtMost(MAX_DECIMALS)
        val decimals = (typed..MAX_DECIMALS).firstOrNull { text(field.value, it) != text(stored, it) } ?: typed
        val after = text(stored, decimals)
        WriteBandValue(
            label = "${key.position.title} ${key.constant.label.lowercase()}",
            // Alike still where only the second of a doubled constant changes.
            before = text(field.value, decimals).takeIf { it != after },
            after = after,
            unit = unit(key.constant, definition.interfaceType),
        )
    }
    val readings = PressureSensorPosition.entries.mapNotNull { position ->
        val file = definition.reading(position)?.highest
        val shown = definition.reading(position, state.values)?.highest ?: return@mapNotNull null
        WriteBandValue(
            label = "${position.title} · highest reading",
            before = file?.takeIf { it != shown }?.let(::whole),
            after = whole(shown),
            unit = "mbar abs",
        )
    }
    return changes + readings
}

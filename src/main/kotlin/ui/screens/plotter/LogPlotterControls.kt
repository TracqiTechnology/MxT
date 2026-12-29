package ui.screens.plotter

import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import data.logs.RevisionLogStore
import data.logs.StoredLog
import data.project.Car
import domain.model.logplotter.*
import domain.model.optimizer.PullSegmenter.PullQuality
import ui.components.parseDecimalOrNull
import ui.components.tq.Kicker
import ui.components.tq.Plate
import ui.components.tq.PlateVariant
import ui.theme.TqColors
import ui.theme.TqFonts
import ui.theme.TqTheme
import java.io.File
import java.text.NumberFormat
import java.util.Locale

// ─────────────────────────────────────────────────────────────────────────────
// Shared TracQi Micro-Controls matching the Claude Design Spec
// ─────────────────────────────────────────────────────────────────────────────

@Composable
internal fun <T> PlotterSegmentedPill(
    options: List<T>,
    selected: T,
    label: (T) -> String,
    testTagFor: (T) -> String,
    onSelect: (T) -> Unit,
    tq: TqColors,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(999.dp))
            .border(1.dp, tq.outlineBorder, RoundedCornerShape(999.dp))
            .padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        options.forEach { option ->
            val on = option == selected
            Box(
                modifier = Modifier
                    .weight(1f)
                    .height(29.dp)
                    .clip(RoundedCornerShape(999.dp))
                    .background(if (on) tq.violetFill else Color.Transparent)
                    .border(
                        width = 1.dp,
                        color = if (on) tq.violet.copy(alpha = 0.60f) else Color.Transparent,
                        shape = RoundedCornerShape(999.dp),
                    )
                    .clickable { onSelect(option) }
                    .padding(horizontal = 4.dp)
                    .testTag(testTagFor(option)),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = label(option).uppercase(Locale.ROOT),
                    fontSize = 10.5.sp,
                    fontFamily = TqFonts.Mono,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.0.sp,
                    color = if (on) tq.text else tq.text2,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
internal fun GearFilterPill(
    label: String,
    selected: Boolean,
    testTag: String,
    tq: TqColors,
    onClick: () -> Unit,
) {
    Box(
        modifier = Modifier
            .height(26.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(if (selected) tq.violetFill else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 8.dp)
            .testTag(testTag),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            fontSize = 11.5.sp,
            fontFamily = TqFonts.Mono,
            fontWeight = FontWeight.SemiBold,
            color = if (selected) tq.text else tq.text2,
            maxLines = 1,
        )
    }
}

@Composable
internal fun AmberLink(
    label: String,
    testTag: String,
    tq: TqColors,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    Text(
        text = label,
        fontSize = 12.sp,
        fontFamily = TqFonts.Mono,
        fontWeight = FontWeight.SemiBold,
        color = if (enabled) tq.amber else tq.amber.copy(alpha = 0.45f),
        maxLines = 1,
        modifier = Modifier
            .then(if (enabled) Modifier.clickable(onClick = onClick) else Modifier)
            .testTag(testTag),
    )
}

@Composable
internal fun PlotterLoadingRow(
    label: String,
    testTag: String,
    tq: TqColors,
    modifier: Modifier = Modifier,
    spinnerSize: Dp = 14.dp,
) {
    Row(
        modifier = modifier
            .semantics(mergeDescendants = true) { liveRegion = LiveRegionMode.Polite }
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        CircularProgressIndicator(
            modifier = Modifier.size(spinnerSize),
            strokeWidth = 2.dp,
            color = if (tq.isDark) tq.amber else tq.warn,
        )
        Text(
            text = label,
            style = TqTheme.typography.bodySmall,
            color = tq.text2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun MutedLink(
    label: String,
    testTag: String,
    tq: TqColors,
    onClick: () -> Unit,
) {
    Text(
        text = label,
        fontSize = 12.sp,
        fontFamily = TqFonts.Mono,
        fontWeight = FontWeight.SemiBold,
        color = tq.text2,
        maxLines = 1,
        modifier = Modifier
            .clickable(onClick = onClick)
            .testTag(testTag),
    )
}

@Composable
internal fun DrawerSectionKicker(title: String, tq: TqColors) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 12.dp, bottom = 2.dp)
            .drawBehind {
                drawLine(tq.line, Offset(0f, 0f), Offset(size.width, 0f), strokeWidth = 1f)
            }
            .padding(top = 12.dp),
    ) {
        Kicker(title)
    }
}

@Composable
internal fun SetupFormRow(
    label: String,
    tq: TqColors,
    content: @Composable BoxScope.() -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().heightIn(min = 42.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Text(
            text = label,
            fontSize = 13.sp,
            color = tq.text2,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.width(114.dp),
        )
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart, content = content)
    }
}

@Composable
internal fun PillTextInput(
    value: String,
    onValueChange: (String) -> Unit,
    testTag: String,
    tq: TqColors,
    placeholder: String = "",
    modifier: Modifier = Modifier,
    onEditingDone: () -> Unit = {},
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(35.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(tq.ink.copy(alpha = 0.02f))
            .border(1.dp, tq.outlineBorder, RoundedCornerShape(999.dp))
            .padding(horizontal = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (value.isEmpty() && placeholder.isNotEmpty()) {
                Text(placeholder, fontSize = 12.5.sp, fontFamily = TqFonts.Mono, color = tq.text3, maxLines = 1)
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = true,
                textStyle = TextStyle(fontSize = 12.5.sp, fontFamily = TqFonts.Mono, fontWeight = FontWeight.Medium, color = tq.text),
                cursorBrush = SolidColor(tq.violet),
                modifier = Modifier.fillMaxWidth().onEditingDone(onEditingDone).testTag(testTag),
            )
        }
    }
}

/** Calls [done] when the field loses the focus or Enter is pressed in it. */
@Composable
private fun Modifier.onEditingDone(done: () -> Unit): Modifier {
    var focused by remember { mutableStateOf(false) }
    return onFocusChanged {
        if (focused && !it.isFocused) done()
        focused = it.isFocused
    }.onPreviewKeyEvent {
        val enter = it.type == KeyEventType.KeyDown && (it.key == Key.Enter || it.key == Key.NumPadEnter)
        if (enter) done()
        enter
    }
}

@Composable
internal fun PillNumericField(
    value: String,
    suffix: String,
    testTag: String,
    tq: TqColors,
    placeholder: String = "",
    allowBlank: Boolean = false,
    onClear: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    /** Whether [onCommit] gets NaN for text that is no number, so that it can be refused. */
    commitUnreadable: Boolean = false,
    onEditingDone: () -> Unit = {},
    onCommit: (Double) -> Unit,
) {
    // What is being typed stays in the field until it is left, whatever the value becomes meanwhile.
    var typed by remember { mutableStateOf<String?>(null) }
    val text = typed ?: value
    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(35.dp)
            .clip(RoundedCornerShape(999.dp))
            .background(tq.ink.copy(alpha = 0.02f))
            .border(1.dp, tq.outlineBorder, RoundedCornerShape(999.dp))
            .padding(horizontal = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(modifier = Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (text.isEmpty() && placeholder.isNotEmpty()) {
                Text(placeholder, fontSize = 12.5.sp, fontFamily = TqFonts.Mono, color = tq.text3, maxLines = 1)
            }
            BasicTextField(
                value = text,
                onValueChange = { raw ->
                    typed = raw
                    if (raw.isBlank() && allowBlank) {
                        onClear?.invoke()
                    } else {
                        val number = raw.parseDecimalOrNull() ?: Double.NaN.takeIf { commitUnreadable }
                        number?.let(onCommit)
                    }
                },
                singleLine = true,
                textStyle = TextStyle(fontSize = 12.5.sp, fontFamily = TqFonts.Mono, fontWeight = FontWeight.Medium, color = tq.text),
                cursorBrush = SolidColor(tq.violet),
                modifier = Modifier.fillMaxWidth().onEditingDone { typed = null; onEditingDone() }.testTag(testTag),
            )
        }
        if (suffix.isNotBlank()) {
            Text(suffix, fontSize = 11.5.sp, fontFamily = TqFonts.Mono, color = tq.text3, maxLines = 1)
        }
    }
}

@Composable
internal fun CompactLabeledPillNumber(
    label: String,
    value: String,
    testTag: String,
    tq: TqColors,
    modifier: Modifier = Modifier,
    onEditingDone: () -> Unit = {},
    onCommit: (Double) -> Unit,
) {
    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(label, fontSize = 10.sp, fontFamily = TqFonts.Mono, color = tq.text3, maxLines = 1)
        PillNumericField(
            value = value, suffix = "", testTag = testTag, tq = tq,
            commitUnreadable = true, onEditingDone = onEditingDone, onCommit = onCommit,
        )
    }
}

@Composable
internal fun CompactPill(
    label: String,
    selected: Boolean,
    accent: Color,
    testTag: String? = null,
    onClick: () -> Unit,
) {
    val tq = TqTheme.colors
    val mod = Modifier
        .clip(RoundedCornerShape(999.dp))
        .background(if (selected) accent.copy(alpha = 0.20f) else Color.Transparent)
        .border(1.dp, if (selected) accent.copy(alpha = 0.7f) else tq.outlineBorder, RoundedCornerShape(999.dp))
        .clickable(onClick = onClick)
        .padding(horizontal = 9.dp, vertical = 4.dp)
        .let { if (testTag != null) it.testTag(testTag) else it }
    Text(
        text = label,
        fontSize = 11.sp,
        fontFamily = TqFonts.Mono,
        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
        color = if (selected) tq.text else tq.text2,
        maxLines = 1,
        modifier = mod,
    )
}

internal fun ordinalGear(gear: Int): String = when (gear) {
    1 -> "1st"
    2 -> "2nd"
    3 -> "3rd"
    else -> "${gear}th"
}

internal fun fmtComma(v: Double): String = NumberFormat.getIntegerInstance(Locale.US).format(v.toLong())
internal fun fmt0(v: Double): String = String.format(Locale.US, "%.0f", v)
internal fun fmt1(v: Double): String = String.format(Locale.US, "%.1f", v)
internal fun fmt2(v: Double): String = String.format(Locale.US, "%.2f", v)
internal fun fmt3(v: Double): String = String.format(Locale.US, "%.3f", v)

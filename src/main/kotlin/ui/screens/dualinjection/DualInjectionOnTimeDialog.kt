package ui.screens.dualinjection

import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import domain.math.map.Map3d
import domain.model.pfi.InjectorStatus
import ui.components.MapTable
import ui.components.tq.Kicker
import ui.components.tq.TqButtonSize
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqSegmented
import ui.theme.TqTheme
import java.util.Locale

/**
 * PFI Share's "On-time..." dialog: the injection on-time at one operating point, the RPM sweep, the reverse
 * calculation, and the inputs the suggested table is worked out with. Its settings drive that table.
 */
@Composable
internal fun PfiOnTimeDialog(
    split: SplitCalculatorTabState,
    vm: DualInjectionViewModel,
    onDismiss: () -> Unit,
) {
    ToolDialog(title = "On-time", onDismiss = onDismiss, tag = "pfi-on-time-dialog") {
        KrkateInputs(split, vm)
        PointInputs(split, vm)
        PressureInputs(split, vm)
        CalculateAtPoint(split, vm)
        RpmSweep(split, vm)
        ReverseCalculation(split, vm)
        LogDetails(split, vm)
    }
}

@Composable
private fun KrkateInputs(split: SplitCalculatorTabState, vm: DualInjectionViewModel) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        DialogField("KRKATE_PFI (ms/%)", split.portKrkte, vm::updateSplitPortKrkte, Modifier.weight(1f), "pfi-krkte-port")
        DialogField("KRKATE_GDI (ms/%)", split.diKrkte, vm::updateSplitDiKrkte, Modifier.weight(1f), "pfi-krkte-direct")
    }
    split.binKrkateContext?.let { context ->
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            MonoText(
                text = buildString {
                    append("BIN: ${context.sourceDescription}")
                    context.blendedPfiKrkate?.let { append(" · PFI %.5f".format(Locale.ROOT, it)) }
                    context.blendedGdiKrkate?.let { append(" · GDI %.5f".format(Locale.ROOT, it)) }
                },
                modifier = Modifier.weight(1f).testTag("pfi-bin-krkate-context"),
            )
            TqOutlineButton(
                text = "Load BIN KRKATE",
                onClick = vm::loadBinKrkateIntoSplit,
                size = TqButtonSize.SMALL,
                modifier = Modifier.testTag("pfi-load-bin-krkate"),
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun PointInputs(split: SplitCalculatorTabState, vm: DualInjectionViewModel) {
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        DialogField("Target Load (%)", split.targetLoad, vm::updateSplitTargetLoad, Modifier.weight(1f), "pfi-target-load")
        DialogField("RPM", split.targetRpm, vm::updateSplitTargetRpm, Modifier.weight(1f), "pfi-target-rpm")
    }
    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        DialogField("Target Lambda", split.targetLambdaText, vm::updateSplitTargetLambda, Modifier.weight(1f), "pfi-target-lambda")
        DialogField("PFI Dead Time TVUB (ms)", split.portDeadTimeText, vm::updateSplitPortDeadTime, Modifier.weight(1f), "pfi-dead-time")
        DialogField("DI Window (° CA, blank = 6 ms)", split.diWindowCrankDegText, vm::updateSplitDiWindowCrankDeg, Modifier.weight(1f), "pfi-di-crank-deg")
    }
    Kicker("PFI SHARE SOURCE")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Choice("Manual", split.pfiShareSource == PfiShareSource.MANUAL) { vm.setSplitPfiShareSource(PfiShareSource.MANUAL) }
        Choice("Default RPM", split.pfiShareSource == PfiShareSource.DEFAULT_CURVE) {
            vm.setSplitPfiShareSource(PfiShareSource.DEFAULT_CURVE)
        }
        Choice("Logged RPM", split.pfiShareSource == PfiShareSource.LOGGED_CURVE, enabled = split.pfiResult.loggedRpmAxis != null) {
            vm.setSplitPfiShareSource(PfiShareSource.LOGGED_CURVE)
        }
        Choice("Logged RPM × load", split.pfiShareSource == PfiShareSource.LOGGED_SURFACE, enabled = split.hasMeasured2dSurface) {
            vm.setSplitPfiShareSource(PfiShareSource.LOGGED_SURFACE)
        }
    }
    if (split.pfiShareSource == PfiShareSource.MANUAL) {
        DialogField("Manual PFI share (%)", split.manualPfiShare, vm::updateSplitManualPfiShare, Modifier.width(240.dp), "pfi-manual-share")
    }
}

@Composable
private fun PressureInputs(split: SplitCalculatorTabState, vm: DualInjectionViewModel) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.toggleable(split.pressureAlreadyCompensated, role = Role.Checkbox, onValueChange = vm::setPressureAlreadyCompensated)
            .testTag("pfi-pressure-compensated"),
    ) {
        Checkbox(checked = split.pressureAlreadyCompensated, onCheckedChange = null, modifier = Modifier.padding(12.dp))
        Text("KRKATE already pressure-compensated", style = TqTheme.typography.bodyMedium, color = TqTheme.colors.text)
    }
    if (split.pressureAlreadyCompensated) return

    val absolute = split.useAbsolutePfiPressures
    TqSegmented(
        options = listOf(false, true),
        selected = absolute,
        onSelect = vm::setUseAbsolutePfiPressures,
        label = { if (it) "All Bar Abs" else "PFI Gauge / GDI Abs" },
        optionTag = { if (it) "pfi-pressure-mode-abs" else "pfi-pressure-mode-gauge" },
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DialogField("PFI reference ΔP (bar)", split.referencePfiPressure, vm::updateSplitReferencePfiPressure, Modifier.weight(1f))
        DialogField(
            if (absolute) "PFI rail abs (bar)" else "PFI rail gauge (bar)",
            split.operatingPfiRailPressure, vm::updateSplitOperatingPfiRailPressure, Modifier.weight(1f),
        )
        DialogField(
            if (absolute) "Manifold abs (bar)" else "Manifold gauge (bar)",
            split.operatingManifoldPressure, vm::updateSplitOperatingManifoldPressure, Modifier.weight(1f),
        )
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        DialogField("GDI reference rail abs (bar)", split.referenceGdiPressure, vm::updateSplitReferenceGdiPressure, Modifier.weight(1f))
        DialogField("GDI operating rail abs (bar)", split.operatingGdiPressure, vm::updateSplitOperatingGdiPressure, Modifier.weight(1f))
    }
}

@Composable
private fun CalculateAtPoint(split: SplitCalculatorTabState, vm: DualInjectionViewModel) {
    val colors = TqTheme.colors
    // Outline: the dialog's one primary button is Done.
    TqOutlineButton(
        text = "Calculate at RPM",
        onClick = vm::calculateAtRpm,
        size = TqButtonSize.SMALL,
        modifier = Modifier.testTag("pfi-calculate"),
    )
    (split.calculatorError ?: split.errorMessage)?.let {
        Text(it, color = colors.bad, style = TqTheme.typography.bodySmall, modifier = Modifier.testTag("pfi-calculator-error"))
    }
    split.logStatus?.takeIf { "on-time:" in it }?.let { result ->
        Column(modifier = Modifier.testTag("pfi-calculation-result").semantics(mergeDescendants = true) {}) {
            for (line in result.lines()) {
                MonoText(line, color = if (line.startsWith("⚠")) colors.bad else colors.text)
            }
        }
    }
}

@Composable
private fun RpmSweep(split: SplitCalculatorTabState, vm: DualInjectionViewModel) {
    val colors = TqTheme.colors
    Kicker("RPM Sweep Timing Table")
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        DialogField("Sweep Load (%)", split.sweepLoad, vm::updateSplitSweepLoad, Modifier.width(180.dp))
        TqOutlineButton(text = "Calculate Sweep", onClick = vm::calculateRpmSweep)
    }
    if (split.sweepRows.isEmpty()) return

    val weights = listOf(0.9f, 0.8f, 1f, 1f, 1f, 1f, 1.1f)
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row {
            listOf("RPM", "PFI%", "Port ms", "PFI Duty%", "DI ms", "DI Win%", "Status").forEachIndexed { i, header ->
                MonoText(header, color = colors.text2, modifier = Modifier.weight(weights[i]))
            }
        }
        HorizontalDivider(color = colors.rowLine)
        for (row in split.sweepRows) {
            val statusColor = statusColor(row.status)
            val pfiColor = if (row.status == InjectorStatus.PFI_NEAR_LIMIT) statusColor else colors.text
            val diColor = if (row.status == InjectorStatus.DI_OVER_LIMIT || row.status == InjectorStatus.DI_NEAR_LIMIT) {
                statusColor
            } else {
                colors.text
            }
            val cycleMs = if (row.rpm > 0.0) 120_000.0 / row.rpm else Double.MAX_VALUE
            val diLimitMs = DualInjectionUiMapper.effectiveDiLimitMs(row.rpm, split.activeDiWindowCrankDeg)
            val diPercent = if (diLimitMs > 0.0) row.directOnTimeMs / diLimitMs * 100.0 else 0.0
            val cells = listOf(
                "%.0f".format(Locale.ROOT, row.rpm) to colors.text,
                "%.1f".format(Locale.ROOT, row.pfiSharePercent) to colors.text,
                "%.3f".format(Locale.ROOT, row.portOnTimeMs) to colors.text,
                "%.1f%%".format(Locale.ROOT, row.portOnTimeMs / cycleMs * 100.0) to pfiColor,
                "%.3f".format(Locale.ROOT, row.directOnTimeMs) to diColor,
                "%.1f%%".format(Locale.ROOT, diPercent) to diColor,
                when (row.status) {
                    InjectorStatus.OK -> "OK"
                    InjectorStatus.DI_NEAR_LIMIT -> "DI Near"
                    InjectorStatus.DI_OVER_LIMIT -> "DI Over"
                    InjectorStatus.PFI_NEAR_LIMIT -> "PFI Near"
                } to statusColor,
            )
            Row {
                cells.forEachIndexed { i, (text, color) ->
                    MonoText(text, color = color, modifier = Modifier.weight(weights[i]))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ReverseCalculation(split: SplitCalculatorTabState, vm: DualInjectionViewModel) {
    val colors = TqTheme.colors
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Kicker("REVERSE PFI SHARE")
        FilterChip(
            selected = split.showReverseCalc,
            onClick = vm::toggleReverseCalc,
            label = { Text(if (split.showReverseCalc) "Hide" else "Show") },
            modifier = Modifier.testTag("pfi-reverse-toggle"),
        )
    }
    if (!split.showReverseCalc) return

    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Choice("DAZA (6.0 ms)", split.targetDiOnTimeMs == "6.0", tag = "pfi-reverse-preset-daza") { vm.updateTargetDiOnTime("6.0") }
        Choice("DNWA (5.0 ms)", split.targetDiOnTimeMs == "5.0", tag = "pfi-reverse-preset-dnwa") { vm.updateTargetDiOnTime("5.0") }
        Choice(
            "From Log (DI On-Time)",
            split.reverseCalcMode == ReverseCalcMode.LOG_DRIVEN && split.hasLogDiTime,
            enabled = split.hasLogDiTime,
            tag = "pfi-reverse-mode-log",
        ) { vm.setReverseCalcMode(ReverseCalcMode.LOG_DRIVEN) }
        Choice(
            "Analytical (KRKATE)",
            split.reverseCalcMode == ReverseCalcMode.ANALYTICAL || !split.hasLogDiTime,
            tag = "pfi-reverse-mode-analytical",
        ) { vm.setReverseCalcMode(ReverseCalcMode.ANALYTICAL) }
        Choice("20–200% Load", !split.useExtendedLoadBins, tag = "pfi-reverse-bins-standard") { vm.setUseExtendedLoadBins(false) }
        Choice("20–360% High-Boost", split.useExtendedLoadBins, tag = "pfi-reverse-bins-extended") { vm.setUseExtendedLoadBins(true) }
    }
    TqOutlineButton(text = "Calculate", onClick = vm::calculateReversePfi, modifier = Modifier.testTag("pfi-reverse-calculate"))

    split.logDrivenResult?.let { tuned ->
        MonoText(
            text = buildString {
                append("Log-Driven DI On-Time Auto-Tune: ")
                append("${tuned.measuredCells} measured cells")
                append(" · max logged DI %.2f ms".format(Locale.ROOT, tuned.maxLoggedDiMs))
                append(" · ${tuned.overTargetCells} cell(s) raised to hold target DI")
                tuned.ethanolPercent?.let { append(" · E%.1f%%".format(Locale.ROOT, it)) }
                tuned.mapSwitch?.let { append(" · Map $it") }
            },
            modifier = Modifier.testTag("pfi-reverse-log-summary"),
        )
    }
    split.reverseResult?.let { reverse ->
        Kicker("Suggested PFI Share (%) — RPM × Load")
        val map = Map3d(
            reverse.loadAxis.toTypedArray(),
            reverse.rpmAxis.toTypedArray(),
            reverse.suggestedPfiShare.map { it.toTypedArray() }.toTypedArray(),
        )
        Box(modifier = Modifier.fillMaxWidth().height(tableHeight(map))) {
            MapTable(
                map = map,
                editable = false,
                testTagPrefix = "pfi-reverse",
                cellColorProvider = { r, c ->
                    val status = reverse.constraintFlags[r][c]
                    statusColor(status, colors.ok, colors.warn, colors.bad, colors.amber)
                        .copy(alpha = if (status == InjectorStatus.OK) 0.125f else 0.25f)
                },
            )
        }
    }
}

/** What the loaded logs hold: the status line, the fuel rails, the PFI share curve and surface. */
@Composable
private fun LogDetails(split: SplitCalculatorTabState, vm: DualInjectionViewModel) {
    val colors = TqTheme.colors
    Kicker("LOG")
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        Box(modifier = Modifier.weight(1f)) {
            split.logStatus?.let { MonoText(it, color = colors.text2, modifier = Modifier.testTag("pfi-log-status")) }
        }
        TqOutlineButton(text = "Reset to Default", onClick = { vm.resetSplitToDefault(silent = false) }, size = TqButtonSize.SMALL)
    }
    split.railDiagnostics?.let { rail ->
        Column(modifier = Modifier.testTag("pfi-rail-diagnostics"), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            if (rail.hpfpSampleCount > 0 && rail.hpfpMinBar != null && rail.hpfpMaxBar != null) {
                MonoText(
                    String.format(
                        Locale.ROOT,
                        "HPFP (GDI rail): %.1f – %.1f bar (droop %.1f%% across %d samples)",
                        rail.hpfpMinBar, rail.hpfpMaxBar, rail.hpfpDroopPct ?: 0.0, rail.hpfpSampleCount,
                    ),
                )
            }
            if (rail.lpfpSampleCount > 0 && rail.lpfpMinBar != null && rail.lpfpMaxBar != null) {
                val difference = rail.lpfpMinDifferentialBar?.let { String.format(Locale.ROOT, " · min ΔP %.2f bar", it) } ?: ""
                MonoText(
                    String.format(
                        Locale.ROOT,
                        "LPFP (PFI rail): %.2f – %.2f bar (droop %.1f%%%s)",
                        rail.lpfpMinBar, rail.lpfpMaxBar, rail.lpfpDroopPct ?: 0.0, difference,
                    ),
                )
            }
            rail.hpfpWarning?.let { MonoText("⚠ $it", color = colors.bad) }
            rail.lpfpWarning?.let { MonoText("⚠ $it", color = colors.bad) }
        }
    }
    val curve = split.pfiResult
    CurveRows("Default PFI Share Curve", curve.rpmAxis, curve.pfiSharePercent, "%.0f")
    val loggedRpm = curve.loggedRpmAxis
    val loggedShare = curve.loggedPfiPercent
    if (loggedRpm != null && loggedShare != null) {
        CurveRows("Logged PFI Share (from log)", loggedRpm, loggedShare, "%.1f")
    }
    split.pfi2dResult?.let { surface ->
        Kicker("PFI Share Surface (RPM × Load %)")
        val map = Map3d(
            surface.loadAxis.toTypedArray(),
            surface.rpmAxis.toTypedArray(),
            surface.pfiSharePercent2d.map { it.toTypedArray() }.toTypedArray(),
        )
        Box(modifier = Modifier.fillMaxWidth().height(tableHeight(map))) {
            MapTable(
                map = map,
                editable = false,
                testTagPrefix = "pfi-logged-surface",
                cellColorProvider = { r, c ->
                    when (surface.sampleCounts[r][c]) {
                        0 -> null
                        in 1..4 -> colors.warn.copy(alpha = 0.125f)
                        else -> colors.ok.copy(alpha = 0.125f)
                    }
                },
            )
        }
    }
}

@Composable
private fun CurveRows(title: String, rpm: DoubleArray, share: DoubleArray, format: String) {
    Kicker(title)
    Column {
        Row {
            MonoText("RPM", color = TqTheme.colors.text2, modifier = Modifier.width(50.dp))
            rpm.forEach { MonoText("%.0f".format(Locale.ROOT, it), color = TqTheme.colors.text2, modifier = Modifier.weight(1f)) }
        }
        Row {
            MonoText("PFI%", modifier = Modifier.width(50.dp))
            share.forEach { MonoText(format.format(Locale.ROOT, it), modifier = Modifier.weight(1f)) }
        }
    }
}

@Composable
private fun Choice(label: String, selected: Boolean, enabled: Boolean = true, tag: String? = null, onClick: () -> Unit) {
    FilterChip(
        selected = selected,
        enabled = enabled,
        onClick = onClick,
        label = { Text(label) },
        modifier = if (tag != null) Modifier.testTag(tag) else Modifier,
    )
}

@Composable
private fun MonoText(text: String, modifier: Modifier = Modifier, color: Color = TqTheme.colors.text) {
    Text(text, style = TqTheme.typography.monoNumbers, color = color, modifier = modifier.padding(vertical = 1.dp))
}

@Composable
private fun statusColor(status: InjectorStatus): Color {
    val colors = TqTheme.colors
    return statusColor(status, colors.ok, colors.warn, colors.bad, colors.amber)
}

private fun statusColor(status: InjectorStatus, ok: Color, near: Color, over: Color, port: Color): Color = when (status) {
    InjectorStatus.OK -> ok
    InjectorStatus.DI_NEAR_LIMIT -> near
    InjectorStatus.DI_OVER_LIMIT -> over
    InjectorStatus.PFI_NEAR_LIMIT -> port
}

private fun tableHeight(map: Map3d) = ((map.yAxis.size + 1) * 28 + 12).coerceIn(220, 400).dp

package ui.screens.dualinjection

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.pfi.InjectorStatus
import domain.model.pfi.PfiShareCalculator
import kotlinx.coroutines.delay
import ui.components.BinWriteStatus
import ui.components.MapTable
import ui.components.WriteStatusLine
import ui.components.WriteTargetNote
import ui.components.isWritable
import ui.components.writeLabel
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.TqTheme
import java.io.File
import java.util.Locale

// ── Split Calculator Tab ──────────────────────────────────────────────

@Composable
internal fun SplitCalculatorTab(
    state: DualInjectionUiState,
    writeTarget: WriteTarget,
    initialKrktePfi: String?,
    initialKrkteGdi: String?,
    preloadedPfiLogFile: File?,
    vm: DualInjectionViewModel
) {
    val tq = TqTheme.colors
    val scrollState = rememberScrollState()
    val split = state.split
    val toolLogs = rememberToolLogs(LogTool.DUAL_INJECTION)

    LaunchedEffect(vm, initialKrktePfi, initialKrkteGdi) {
        vm.seedInitialSplitKrkate(initialKrktePfi, initialKrkteGdi)
    }
    LaunchedEffect(vm, preloadedPfiLogFile) {
        preloadedPfiLogFile?.let { vm.loadPfiLog(it) }
    }
    LaunchedEffect(vm, toolLogs?.signature, preloadedPfiLogFile) {
        if (preloadedPfiLogFile != null) return@LaunchedEffect
        val logs = toolLogs ?: return@LaunchedEffect
        val log = logs.logs.singleOrNull()
        if (log == null) {
            vm.resetSplitToDefault(silent = true)
        } else {
            vm.loadPfiLog(log.file)
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(scrollState)
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(16.dp)
    ) {
        // Description
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("RPM-Dependent PFI Split Calculator", style = MaterialTheme.typography.titleMedium)
            }
        }

        // Log Loading
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Log-Based Refinement", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    toolLogs?.let { ToolLogsBar(it, modifier = Modifier.weight(1f)) }
                    Button(
                        onClick = { vm.resetSplitToDefault(silent = false) },
                        colors = ButtonDefaults.outlinedButtonColors()
                    ) {
                        Text("Reset to Default")
                    }
                }
                if (split.showProgress) {
                    Spacer(modifier = Modifier.height(4.dp))
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
                split.logStatus?.let {
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        it,
                        modifier = Modifier.testTag("pfi-log-status"),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // HPFP / LPFP Rail Pressure Droop Diagnostics
        split.railDiagnostics?.let { rail ->
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 1.dp,
                color = if (rail.hpfpWarning != null || rail.lpfpWarning != null) {
                    MaterialTheme.colorScheme.errorContainer
                } else MaterialTheme.colorScheme.secondaryContainer,
                modifier = Modifier.fillMaxWidth().testTag("pfi-rail-diagnostics")
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("Fuel Rail Pressure Health (HPFP / LPFP)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    if (rail.hpfpSampleCount > 0 && rail.hpfpMinBar != null && rail.hpfpMaxBar != null) {
                        Text(
                            String.format(
                                Locale.ROOT,
                                "HPFP (GDI rail): %.1f – %.1f bar (droop %.1f%% across %d samples)",
                                rail.hpfpMinBar, rail.hpfpMaxBar, rail.hpfpDroopPct ?: 0.0, rail.hpfpSampleCount
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    if (rail.lpfpSampleCount > 0 && rail.lpfpMinBar != null && rail.lpfpMaxBar != null) {
                        val diffNote = rail.lpfpMinDifferentialBar?.let {
                            String.format(Locale.ROOT, " · min ΔP %.2f bar", it)
                        } ?: ""
                        Text(
                            String.format(
                                Locale.ROOT,
                                "LPFP (PFI rail): %.2f – %.2f bar (droop %.1f%%%s)",
                                rail.lpfpMinBar, rail.lpfpMaxBar, rail.lpfpDroopPct ?: 0.0, diffNote
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    rail.hpfpWarning?.let { Text("⚠ $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                    rail.lpfpWarning?.let { Text("⚠ $it", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error) }
                }
            }
        }

        // RPM-Dependent PFI Curve Table
        val result = split.pfiResult
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Default PFI Share Curve", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(8.dp))
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("RPM", modifier = Modifier.width(50.dp), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
                    for (rpm in result.rpmAxis) {
                        Text("%.0f".format(Locale.ROOT, rpm), modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
                    }
                }
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("PFI%", modifier = Modifier.width(50.dp), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                    for (pfi in result.pfiSharePercent) {
                        Text("%.0f".format(Locale.ROOT, pfi), modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
                    }
                }

                if (result.loggedRpmAxis != null && result.loggedPfiPercent != null) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Text("Logged PFI Share (from log)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                    Spacer(modifier = Modifier.height(4.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("RPM", modifier = Modifier.width(50.dp), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
                        for (rpm in result.loggedRpmAxis!!) {
                            Text("%.0f".format(Locale.ROOT, rpm), modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace)
                        }
                    }
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("PFI%", modifier = Modifier.width(50.dp), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                        for (pfi in result.loggedPfiPercent!!) {
                            Text("%.1f".format(Locale.ROOT, pfi), modifier = Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.primary)
                        }
                    }
                }
            }
        }

        // 1D / 2D View Toggle
        if (split.pfi2dResult != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("View:", style = MaterialTheme.typography.labelMedium)
                FilterChip(
                    selected = !split.show2dView,
                    onClick = { vm.setSplitShow2dView(false) },
                    label = { Text("1D (RPM)") }
                )
                FilterChip(
                    selected = split.show2dView,
                    onClick = { vm.setSplitShow2dView(true) },
                    label = { Text("2D (RPM × Load)") }
                )
            }
        }

        // 2D PFI Share Surface
        if (split.show2dView && split.pfi2dResult != null) {
            val result2d = split.pfi2dResult
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 1.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("PFI Share Surface (RPM × Load %)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Spacer(modifier = Modifier.height(4.dp))
                    Text(
                        "Rows = RPM, Columns = Load %. Green = ≥5 samples, Yellow = 1–4 samples, Default = interpolated.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Spacer(modifier = Modifier.height(8.dp))
                    val map3d = Map3d(
                        result2d.loadAxis.map { it }.toTypedArray(),
                        result2d.rpmAxis.map { it }.toTypedArray(),
                        result2d.pfiSharePercent2d.map { row -> row.map { it }.toTypedArray() }.toTypedArray()
                    )
                    MapTable(
                        map = map3d,
                        editable = false,
                        testTagPrefix = "pfi-logged-surface",
                        cellColorProvider = { r, c ->
                            val count = result2d.sampleCounts[r][c]
                            when {
                                count >= 5 -> tq.lime.copy(alpha = 0.125f)
                                count in 1..4 -> tq.chart[8].copy(alpha = 0.125f)
                                else -> null
                            }
                        }
                    )
                }
            }
        }

        // On-Time Calculator
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Injection On-Time Calculator", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(4.dp))
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(value = split.portKrkte, onValueChange = { vm.updateSplitPortKrkte(it) }, label = { Text("KRKATE_PFI (ms/%)") }, modifier = Modifier.weight(1f).testTag("pfi-krkte-port"), singleLine = true)
                    OutlinedTextField(value = split.diKrkte, onValueChange = { vm.updateSplitDiKrkte(it) }, label = { Text("KRKATE_GDI (ms/%)") }, modifier = Modifier.weight(1f).testTag("pfi-krkte-direct"), singleLine = true)
                }
                split.binKrkateContext?.let { ctx ->
                    Spacer(modifier = Modifier.height(6.dp))
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            buildString {
                                append("BIN: ${ctx.sourceDescription}")
                                ctx.blendedPfiKrkate?.let { append(" · PFI %.5f".format(Locale.ROOT, it)) }
                                ctx.blendedGdiKrkate?.let { append(" · GDI %.5f".format(Locale.ROOT, it)) }
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.primary,
                            fontFamily = FontFamily.Monospace,
                            modifier = Modifier.weight(1f).testTag("pfi-bin-krkate-context")
                        )
                        OutlinedButton(
                            modifier = Modifier.testTag("pfi-load-bin-krkate"),
                            onClick = { vm.loadBinKrkateIntoSplit() }
                        ) {
                            Text("Load BIN KRKATE")
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(value = split.targetLoad, onValueChange = { vm.updateSplitTargetLoad(it) }, label = { Text("Target Load (%)") }, modifier = Modifier.weight(1f).testTag("pfi-target-load"), singleLine = true)
                    OutlinedTextField(value = split.targetRpm, onValueChange = { vm.updateSplitTargetRpm(it) }, label = { Text("RPM") }, modifier = Modifier.weight(1f).testTag("pfi-target-rpm"), singleLine = true)
                }
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    OutlinedTextField(value = split.targetLambdaText, onValueChange = { vm.updateSplitTargetLambda(it) }, label = { Text("Target Lambda (1.0 stoich, ~0.80 WOT)") }, modifier = Modifier.weight(1f).testTag("pfi-target-lambda"), singleLine = true)
                    OutlinedTextField(value = split.portDeadTimeText, onValueChange = { vm.updateSplitPortDeadTime(it) }, label = { Text("PFI Dead Time TVUB (ms)") }, modifier = Modifier.weight(1f).testTag("pfi-dead-time"), singleLine = true)
                    OutlinedTextField(value = split.diWindowCrankDegText, onValueChange = { vm.updateSplitDiWindowCrankDeg(it) }, label = { Text("DI Window (° CA, blank = 6 ms)") }, modifier = Modifier.weight(1f).testTag("pfi-di-crank-deg"), singleLine = true)
                }
                Spacer(modifier = Modifier.height(8.dp))
                Text("PFI share source", style = MaterialTheme.typography.labelMedium)
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(
                        selected = split.pfiShareSource == PfiShareSource.MANUAL,
                        onClick = { vm.setSplitPfiShareSource(PfiShareSource.MANUAL) },
                        label = { Text("Manual") }
                    )
                    FilterChip(
                        selected = split.pfiShareSource == PfiShareSource.DEFAULT_CURVE,
                        onClick = { vm.setSplitPfiShareSource(PfiShareSource.DEFAULT_CURVE) },
                        label = { Text("Default RPM") }
                    )
                    FilterChip(
                        selected = split.pfiShareSource == PfiShareSource.LOGGED_CURVE,
                        onClick = { vm.setSplitPfiShareSource(PfiShareSource.LOGGED_CURVE) },
                        enabled = split.pfiResult.loggedRpmAxis != null,
                        label = { Text("Logged RPM") }
                    )
                    FilterChip(
                        selected = split.pfiShareSource == PfiShareSource.LOGGED_SURFACE,
                        onClick = { vm.setSplitPfiShareSource(PfiShareSource.LOGGED_SURFACE) },
                        enabled = split.hasMeasured2dSurface,
                        label = { Text("Logged RPM × load") }
                    )
                }
                if (split.pfiShareSource == PfiShareSource.MANUAL) {
                    OutlinedTextField(
                        value = split.manualPfiShare,
                        onValueChange = { vm.updateSplitManualPfiShare(it) },
                        label = { Text("Manual PFI share (%)") },
                        modifier = Modifier.width(220.dp).testTag("pfi-manual-share"),
                        singleLine = true
                    )
                }

                Spacer(modifier = Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(
                        checked = split.pressureAlreadyCompensated,
                        modifier = Modifier.testTag("pfi-pressure-compensated"),
                        onCheckedChange = { vm.setPressureAlreadyCompensated(it) }
                    )
                    Text("Entered KRKATE values are already compensated for operating pressure")
                }
                AnimatedVisibility(!split.pressureAlreadyCompensated) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(
                                "Pressure correction: effective KRKATE = entered KRKATE × √(reference / operating)",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.weight(1f)
                            )
                            FilterChip(
                                selected = !split.useAbsolutePfiPressures,
                                onClick = { vm.setUseAbsolutePfiPressures(false) },
                                label = { Text("PFI Gauge / GDI Abs") },
                                modifier = Modifier.testTag("pfi-pressure-mode-gauge")
                            )
                            FilterChip(
                                selected = split.useAbsolutePfiPressures,
                                onClick = { vm.setUseAbsolutePfiPressures(true) },
                                label = { Text("All Bar Abs") },
                                modifier = Modifier.testTag("pfi-pressure-mode-abs")
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(split.referencePfiPressure, { vm.updateSplitReferencePfiPressure(it) }, label = { Text("PFI reference ΔP (bar)") }, modifier = Modifier.weight(1f), singleLine = true)
                            OutlinedTextField(split.operatingPfiRailPressure, { vm.updateSplitOperatingPfiRailPressure(it) }, label = { Text(if (split.useAbsolutePfiPressures) "PFI rail abs (bar)" else "PFI rail gauge (bar)") }, modifier = Modifier.weight(1f), singleLine = true)
                            OutlinedTextField(split.operatingManifoldPressure, { vm.updateSplitOperatingManifoldPressure(it) }, label = { Text(if (split.useAbsolutePfiPressures) "Manifold abs (bar)" else "Manifold gauge (bar)") }, modifier = Modifier.weight(1f), singleLine = true)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            OutlinedTextField(split.referenceGdiPressure, { vm.updateSplitReferenceGdiPressure(it) }, label = { Text("GDI reference rail abs (bar)") }, modifier = Modifier.weight(1f), singleLine = true)
                            OutlinedTextField(split.operatingGdiPressure, { vm.updateSplitOperatingGdiPressure(it) }, label = { Text("GDI operating rail abs (bar)") }, modifier = Modifier.weight(1f), singleLine = true)
                        }
                    }
                }
            }
        }

        // Calculate at RPM
        Button(
            modifier = Modifier.testTag("pfi-calculate"),
            onClick = { vm.calculateAtRpm() }
        ) {
            Text("Calculate at RPM")
        }

        split.errorMessage?.let {
            Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
        }

        split.logStatus?.let { status ->
            if (status.contains("on-time:")) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    tonalElevation = 2.dp,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier
                            .padding(16.dp)
                            .testTag("pfi-calculation-result")
                            .semantics(mergeDescendants = true) {}
                    ) {
                        Text("Result", style = MaterialTheme.typography.titleSmall)
                        Spacer(modifier = Modifier.height(8.dp))
                        for (line in status.lines()) {
                            if (line.startsWith("⚠")) {
                                Text(line, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                            } else {
                                Text(line, style = MaterialTheme.typography.bodyMedium, fontFamily = FontFamily.Monospace)
                            }
                        }
                    }
                }
            }
        }

        // ── RPM Sweep Timing Table ──────────────────────────────────────
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("RPM Sweep Timing Table", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                Spacer(modifier = Modifier.height(4.dp))
                Spacer(modifier = Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = split.sweepLoad,
                        onValueChange = { vm.updateSplitSweepLoad(it) },
                        label = { Text("Sweep Load (%)") },
                        modifier = Modifier.width(160.dp),
                        singleLine = true
                    )
                    Button(onClick = { vm.calculateRpmSweep() }) {
                        Text("Calculate Sweep")
                    }
                }

                if (split.sweepRows.isNotEmpty()) {
                    Spacer(modifier = Modifier.height(12.dp))
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        val headerStyle = MaterialTheme.typography.labelSmall.copy(
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace
                        )
                        Text("RPM", modifier = Modifier.weight(0.9f), style = headerStyle)
                        Text("PFI%", modifier = Modifier.weight(0.8f), style = headerStyle)
                        Text("Port ms", modifier = Modifier.weight(1f), style = headerStyle)
                        Text("PFI Duty%", modifier = Modifier.weight(1f), style = headerStyle)
                        Text("DI ms", modifier = Modifier.weight(1f), style = headerStyle)
                        Text("DI Win%", modifier = Modifier.weight(1f), style = headerStyle)
                        Text("Status", modifier = Modifier.weight(1.1f), style = headerStyle)
                    }
                    HorizontalDivider()
                    val activeDiDeg = split.activeDiWindowCrankDeg
                    for (row in split.sweepRows) {
                        val rowColor = when (row.status) {
                            InjectorStatus.OK -> TqTheme.colors.ok
                            InjectorStatus.DI_NEAR_LIMIT -> TqTheme.colors.chart[8]
                            InjectorStatus.DI_OVER_LIMIT -> TqTheme.colors.bad
                            InjectorStatus.PFI_NEAR_LIMIT -> Color(0xFFFF9800.toInt())
                        }
                        val cellStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                        val cycleMs = if (row.rpm > 0.0) 120_000.0 / row.rpm else Double.MAX_VALUE
                        val pfiDuty = (row.portOnTimeMs / cycleMs) * 100.0
                        val diLim = DualInjectionUiMapper.effectiveDiLimitMs(row.rpm, activeDiDeg)
                        val diPct = if (diLim > 0.0) (row.directOnTimeMs / diLim) * 100.0 else 0.0
                        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Text("%.0f".format(Locale.ROOT, row.rpm), modifier = Modifier.weight(0.9f), style = cellStyle)
                            Text("%.1f".format(Locale.ROOT, row.pfiSharePercent), modifier = Modifier.weight(0.8f), style = cellStyle)
                            Text("%.3f".format(Locale.ROOT, row.portOnTimeMs), modifier = Modifier.weight(1f), style = cellStyle)
                            Text("%.1f%%".format(Locale.ROOT, pfiDuty), modifier = Modifier.weight(1f), style = cellStyle, color = if (row.status == InjectorStatus.PFI_NEAR_LIMIT) rowColor else Color.Unspecified)
                            Text("%.3f".format(Locale.ROOT, row.directOnTimeMs), modifier = Modifier.weight(1f), style = cellStyle, color = if (row.status == InjectorStatus.DI_OVER_LIMIT || row.status == InjectorStatus.DI_NEAR_LIMIT) rowColor else Color.Unspecified)
                            Text("%.1f%%".format(Locale.ROOT, diPct), modifier = Modifier.weight(1f), style = cellStyle, color = if (row.status == InjectorStatus.DI_OVER_LIMIT || row.status == InjectorStatus.DI_NEAR_LIMIT) rowColor else Color.Unspecified)
                            Text(
                                when (row.status) {
                                    InjectorStatus.OK -> "OK"
                                    InjectorStatus.DI_NEAR_LIMIT -> "DI Near"
                                    InjectorStatus.DI_OVER_LIMIT -> "DI Over"
                                    InjectorStatus.PFI_NEAR_LIMIT -> "PFI Near"
                                },
                                modifier = Modifier.weight(1.1f),
                                style = cellStyle.copy(fontWeight = FontWeight.Bold),
                                color = rowColor
                            )
                        }
                    }
                }
            }
        }

        // ── Reverse PFI Share Calculator ────────────────────────────────
        Surface(
            shape = MaterialTheme.shapes.medium,
            tonalElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Reverse PFI Share Calculator", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    FilterChip(
                        selected = split.showReverseCalc,
                        modifier = Modifier.testTag("pfi-reverse-toggle"),
                        onClick = { vm.toggleReverseCalc() },
                        label = { Text(if (split.showReverseCalc) "Hide" else "Show") }
                    )
                }

                AnimatedVisibility(visible = split.showReverseCalc) {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Spacer(modifier = Modifier.height(4.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            FilterChip(
                                selected = split.reverseTargetDi == "6.0",
                                onClick = { vm.updateReverseTargetDi("6.0") },
                                label = { Text("DAZA (6.0 ms)") },
                                modifier = Modifier.testTag("pfi-reverse-preset-daza")
                            )
                            FilterChip(
                                selected = split.reverseTargetDi == "5.0",
                                onClick = { vm.updateReverseTargetDi("5.0") },
                                label = { Text("DNWA (5.0 ms)") },
                                modifier = Modifier.testTag("pfi-reverse-preset-dnwa")
                            )
                            FilterChip(
                                selected = split.reverseCalcMode == ReverseCalcMode.LOG_DRIVEN && split.hasLogDiTime,
                                enabled = split.hasLogDiTime,
                                onClick = { vm.setReverseCalcMode(ReverseCalcMode.LOG_DRIVEN) },
                                label = { Text("From Log (DI On-Time)") },
                                modifier = Modifier.testTag("pfi-reverse-mode-log")
                            )
                            FilterChip(
                                selected = split.reverseCalcMode == ReverseCalcMode.ANALYTICAL || !split.hasLogDiTime,
                                onClick = { vm.setReverseCalcMode(ReverseCalcMode.ANALYTICAL) },
                                label = { Text("Analytical (KRKATE)") },
                                modifier = Modifier.testTag("pfi-reverse-mode-analytical")
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
                            OutlinedTextField(
                                value = split.reverseTargetDi,
                                onValueChange = { vm.updateReverseTargetDi(it) },
                                label = { Text("Target DI On-Time (ms)") },
                                modifier = Modifier.width(200.dp).testTag("pfi-reverse-target-di"),
                                singleLine = true
                            )
                            FilterChip(
                                selected = !split.useExtendedLoadBins,
                                onClick = { vm.setUseExtendedLoadBins(false) },
                                label = { Text("20–200% Load") },
                                modifier = Modifier.testTag("pfi-reverse-bins-standard")
                            )
                            FilterChip(
                                selected = split.useExtendedLoadBins,
                                onClick = { vm.setUseExtendedLoadBins(true) },
                                label = { Text("20–360% High-Boost") },
                                modifier = Modifier.testTag("pfi-reverse-bins-extended")
                            )
                            Button(
                                modifier = Modifier.testTag("pfi-reverse-calculate"),
                                onClick = { vm.calculateReversePfi() }
                            ) {
                                Text("Calculate")
                            }
                        }

                        split.logDrivenResult?.let { tuned ->
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                buildString {
                                    append("Log-Driven DI On-Time Auto-Tune: ")
                                    append("${tuned.measuredCells} measured cells")
                                    append(" · max logged DI %.2f ms".format(Locale.ROOT, tuned.maxLoggedDiMs))
                                    append(" · ${tuned.overTargetCells} cell(s) raised to hold target DI")
                                    tuned.ethanolPercent?.let { append(" · E%.1f%%".format(Locale.ROOT, it)) }
                                    tuned.mapSwitch?.let { append(" · Map $it") }
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.primary,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.testTag("pfi-reverse-log-summary")
                            )
                        }

                        split.reverseResult?.let { revResult ->
                            Spacer(modifier = Modifier.height(8.dp))
                            Text("Suggested PFI Share (%) — RPM × Load", style = MaterialTheme.typography.titleSmall)
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                "Green = OK, Yellow = DI near limit, Red = DI over limit, Orange = PFI near limit.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            val map3d = Map3d(
                                revResult.loadAxis.map { it }.toTypedArray(),
                                revResult.rpmAxis.map { it }.toTypedArray(),
                                revResult.suggestedPfiShare.map { row -> row.map { it }.toTypedArray() }.toTypedArray()
                            )
                            MapTable(
                                map = map3d,
                                modifier = Modifier.heightIn(max = 400.dp),
                                editable = false,
                                testTagPrefix = "pfi-reverse",
                                cellColorProvider = { r, c ->
                                    when (revResult.constraintFlags[r][c]) {
                                        InjectorStatus.OK -> tq.lime.copy(alpha = 0.125f)
                                        InjectorStatus.DI_NEAR_LIMIT -> tq.chart[8].copy(alpha = 0.25f)
                                        InjectorStatus.DI_OVER_LIMIT -> tq.coral.copy(alpha = 0.25f)
                                        InjectorStatus.PFI_NEAR_LIMIT -> Color(0x40FF9800.toInt())
                                    }
                                }
                            )
                            Spacer(modifier = Modifier.height(10.dp))
                            val catalog = split.pfiSplitCatalog
                            if (catalog.hasDs1Slots || split.pfiSplitWarmMap != null) {
                                if (catalog.hasDs1Slots) {
                                    val activeSw = split.logDrivenResult?.mapSwitch ?: split.binKrkateContext?.mapSwitchIndex ?: 0
                                    val activeEth = split.logDrivenResult?.ethanolPercent ?: split.binKrkateContext?.ethanolPercent
                                    val activeLabel = when {
                                        activeEth != null && activeEth >= 60.0 -> "Active: Map $activeSw Ethanol"
                                        activeEth != null && activeEth <= 20.0 -> "Active: Map $activeSw Gasoline"
                                        else -> "Active: Map $activeSw Gas+Eth"
                                    }
                                    Text(
                                        "Write Target (${catalog.warmSwitchCount} DS1 warm switch maps):",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.Bold
                                    )
                                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                        FilterChip(
                                            selected = split.pfiWriteScope == PfiShareCalculator.PfiWriteScope.ACTIVE_SWITCH,
                                            onClick = { vm.setPfiWriteScope(PfiShareCalculator.PfiWriteScope.ACTIVE_SWITCH) },
                                            label = { Text(activeLabel) },
                                            modifier = Modifier.testTag("pfi-write-scope-active")
                                        )
                                        FilterChip(
                                            selected = split.pfiWriteScope == PfiShareCalculator.PfiWriteScope.ALL_ETHANOL,
                                            onClick = { vm.setPfiWriteScope(PfiShareCalculator.PfiWriteScope.ALL_ETHANOL) },
                                            label = { Text("All Ethanol (${catalog.warmEthanol.size})") },
                                            modifier = Modifier.testTag("pfi-write-scope-ethanol")
                                        )
                                        FilterChip(
                                            selected = split.pfiWriteScope == PfiShareCalculator.PfiWriteScope.ALL_GASOLINE,
                                            onClick = { vm.setPfiWriteScope(PfiShareCalculator.PfiWriteScope.ALL_GASOLINE) },
                                            label = { Text("All Gasoline (${catalog.warmGasoline.size})") },
                                            modifier = Modifier.testTag("pfi-write-scope-gasoline")
                                        )
                                        FilterChip(
                                            selected = split.pfiWriteScope == PfiShareCalculator.PfiWriteScope.ALL_WARM_SWITCHES,
                                            onClick = { vm.setPfiWriteScope(PfiShareCalculator.PfiWriteScope.ALL_WARM_SWITCHES) },
                                            label = { Text("All Warm (${catalog.warmSwitchCount})") },
                                            modifier = Modifier.testTag("pfi-write-scope-all-warm")
                                        )
                                        if (catalog.avgTempSwitchCount > 0) {
                                            FilterChip(
                                                selected = split.pfiWriteScope == PfiShareCalculator.PfiWriteScope.ALL_WARM_AND_AVG_TEMP,
                                                onClick = { vm.setPfiWriteScope(PfiShareCalculator.PfiWriteScope.ALL_WARM_AND_AVG_TEMP) },
                                                label = { Text("Warm + Avg (${catalog.warmSwitchCount + catalog.avgTempSwitchCount})") },
                                                modifier = Modifier.testTag("pfi-write-scope-all-warm-avg")
                                            )
                                        }
                                        if (split.pfiSplitWarmMap != null) {
                                            FilterChip(
                                                selected = split.pfiWriteScope == PfiShareCalculator.PfiWriteScope.NATIVE_ONLY,
                                                onClick = { vm.setPfiWriteScope(PfiShareCalculator.PfiWriteScope.NATIVE_ONLY) },
                                                label = { Text("Native Only") },
                                                modifier = Modifier.testTag("pfi-write-scope-native")
                                            )
                                        }
                                    }
                                    if (split.pfiWriteScope == PfiShareCalculator.PfiWriteScope.NATIVE_ONLY) {
                                        Text(
                                            "DS1 reads its ${catalog.warmSwitchCount} map-switch PFI share tables, not native PFI_SPLIT_WARM.",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.testTag("pfi-native-overwrite-warning")
                                        )
                                    } else if (split.pfiSplitWarmMap != null) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Checkbox(
                                                checked = split.includeNativePfiWithDs1,
                                                onCheckedChange = { vm.setIncludeNativePfiWithDs1(it) },
                                                modifier = Modifier.testTag("pfi-include-native")
                                            )
                                            Text("Also update native PFI_SPLIT_WARM", style = MaterialTheme.typography.bodySmall)
                                        }
                                    }
                                }
                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    val targetsCount = split.resolvedPfiTargets.size
                                    val writeBtnSubject = if (catalog.hasDs1Slots && split.pfiWriteScope != PfiShareCalculator.PfiWriteScope.NATIVE_ONLY) {
                                        "PFI Share ($targetsCount ${if (targetsCount == 1) "map" else "maps"})"
                                    } else {
                                        "PFI_SPLIT_WARM"
                                    }
                                    Button(
                                        onClick = { vm.requestSplitWrite(writeTarget) },
                                        enabled = state.binLoaded && targetsCount > 0 && writeTarget.isWritable,
                                        modifier = Modifier.testTag("pfi-write-split-warm")
                                    ) {
                                        Text(writeTarget.writeLabel(writeBtnSubject))
                                    }
                                    WriteStatusLine(
                                        status = split.splitWriteOutcome.toWriteStatus(),
                                        modifier = Modifier.testTag("pfi-write-split-status")
                                    )
                                }
                                WriteTargetNote(writeTarget)
                            } else {
                                Text(
                                    "PFI_SPLIT_WARM (InjSys_facPrtnPfiGdiHomNrmWrm_GM) not found in active BIN/XDF.",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

package ui.screens.optimizer

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.TrendingUp
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.parser.xdf.TableDefinition
import di.rememberOptimizerViewModel
import domain.math.map.Map3d
import domain.model.ldrpid.KfldimxAxisConflict
import domain.model.ldrpid.scaledKfldimx
import domain.model.optimizer.*
import domain.model.simulator.Me7Simulator
import domain.port.BinWriteOutcome
import ui.components.BinWriteStatus
import ui.components.ChartSeries
import ui.components.LineChart
import ui.components.LocalFileChooser
import ui.components.MapTable
import ui.components.ParameterField
import ui.components.PidGainOptimizationCard
import ui.components.WriteStatusLine
import ui.components.WriteTargetNote
import ui.components.isWritable
import ui.components.rememberWriteTarget
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPrimaryButton
import ui.components.tq.TqSegmented
import ui.components.writeLabel
import ui.screens.logs.LogTool
import ui.screens.logs.ToolLogsBar
import ui.screens.logs.rememberToolLogs
import ui.theme.TqTheme
import ui.theme.*
import java.io.File

// ── Tab: Overview (Dashboard) ──────────────────────────────────────────

@Composable
internal fun OverviewTab(result: OptimizerCalculator.OptimizerResult, usesAdaptiveVe: Boolean = false) {
    Column(modifier = Modifier.fillMaxWidth()) {
        val diag = result.chainDiagnosis
        val entries = result.wotEntries

        // ── Dominant issue ───────────────────────────────────────
        // The per-link counts and the order to fix are on the Signal chain tab.
        Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Diagnosis", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                val (dominantIcon, dominantTint, dominantLabel) = when (diag.dominantError) {
                    Me7Simulator.ErrorSource.TORQUE_CAPPED ->
                        Triple(Icons.Filled.Warning, MaterialTheme.colorScheme.error, "TORQUE_CAPPED — increase KFMIOP/KFMIRL")
                    Me7Simulator.ErrorSource.PSSOL_WRONG ->
                        Triple(Icons.Filled.Warning, MaterialTheme.colorScheme.error, "PSSOL_WRONG — check KFURL value")
                    Me7Simulator.ErrorSource.BOOST_SHORTFALL ->
                        Triple(Icons.Filled.Warning, MaterialTheme.colorScheme.error, if (result.suggestedMaps.kfldrl != null) "BOOST_SHORTFALL — apply KFLDRL corrections"
                            else "BOOST_SHORTFALL — check boost control and hardware")
                    Me7Simulator.ErrorSource.VE_MISMATCH ->
                        Triple(Icons.Filled.Warning, MaterialTheme.colorScheme.error, "VE_MISMATCH — apply KFPBRK corrections")
                    Me7Simulator.ErrorSource.ON_TARGET ->
                        Triple(Icons.Filled.CheckCircle, TqTheme.colors.ok, "ON TARGET")
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(imageVector = dominantIcon, contentDescription = null, tint = dominantTint,
                        modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Dominant Issue: $dominantLabel",
                        style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
                }

                // DS1 torque bypass info note for adaptive-VE / MED17
                if (usesAdaptiveVe && diag.torqueCappedPercent < 5.0) {
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Filled.Info,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(Modifier.width(4.dp))
                        Text(
                            "DS1 typically reduces KFMIOP/KFMIRL to scalar values, bypassing the torque model. " +
                                "Low torque capping is expected when using DS1.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        // ── Mechanical Limits ────────────────────────────────────
        Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Mechanical Limits", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                val limits = result.mechanicalLimits
                if (!usesAdaptiveVe) {
                    MechLimitRow("MAF Sensor", !limits.mafMaxed, if (limits.mafMaxValue > 0) "${String.format(java.util.Locale.ROOT, "%.0f", limits.mafMaxValue)} g/s peak" else "N/A")
                    MechLimitRow("MAF Voltage", !limits.mafVoltageMaxed,
                        if (limits.mafMaxVoltage > 0) "${String.format(java.util.Locale.ROOT, "%.2f", limits.mafMaxVoltage)} V peak (5V = clipped)" else "N/A (log uhfm_w)")
                }
                MechLimitRow("Injectors", !limits.injectorMaxed, if (limits.injectorMaxDutyCycle > 0) "${String.format(java.util.Locale.ROOT, "%.0f", limits.injectorMaxDutyCycle * 100)}% max DC" else "N/A")
                MechLimitRow("Turbo", !limits.turboMaxed, if (limits.turboMaxWgdc > 0) "${String.format(java.util.Locale.ROOT, "%.0f", limits.turboMaxWgdc)}% max WGDC" else "N/A")
                MechLimitRow("MAP Sensor", !limits.mapSensorMaxed,
                    if (limits.mapSensorMaxValue > 0) "${String.format(java.util.Locale.ROOT, "%.0f", limits.mapSensorMaxValue)} mbar peak (${limits.mapSensorType})" else "N/A")
                // v4: Throttle body check
                result.throttleCheck?.let { tc ->
                    MechLimitRow("Throttle Body", !tc.restricted,
                        if (tc.restricted) "${String.format(java.util.Locale.ROOT, "%.0f", tc.avgPressureDeficit)} mbar deficit" else "OK")
                }

                // Sensor saturation details
                if (limits.sensorSaturationWarnings.isNotEmpty()) {
                    Spacer(Modifier.height(12.dp))
                    IconSubTitle(
                        Icons.Filled.Bolt,
                        "Sensor Saturation",
                        tint = MaterialTheme.colorScheme.error
                    )
                    Spacer(Modifier.height(4.dp))
                    for (sat in limits.sensorSaturationWarnings) {
                        val rpmDetail = if (sat.affectedRpmRanges.isNotEmpty()) {
                            " (${sat.affectedRpmRanges.joinToString(", ") {
                                "${it.first.toInt()}–${it.second.toInt()} RPM"
                            }})"
                        } else ""
                        Text(
                            "• ${sat.sensorName}: ${String.format(java.util.Locale.ROOT, "%.1f", sat.maxValue)} ${sat.unit} — " +
                                "${String.format(java.util.Locale.ROOT, "%.0f", sat.plateauPercent)}% at ceiling$rpmDetail",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Text(
                            "  → ${sat.recommendation}",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                // Data reliability warning
                if (limits.dataReliabilityCompromised) {
                    Spacer(Modifier.height(12.dp))
                    Text(limits.dataReliabilityDetail,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.error)
                }
            }
        }

        // ── MED17 Unified Fueling, PFI & Rail Health ─────────────
        if (usesAdaptiveVe) {
            result.med17FuelingHealth?.let { fh ->
                Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp).testTag("opt-med17-fueling-health")) {
                    Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        IconSectionTitle(Icons.Filled.LocalGasStation, "MED17 Fueling, PFI & Rail Health")
                        val chips = buildList {
                            fh.activeMapSwitch?.let { add("Map Switch $it") }
                            fh.ethanolPercent?.let { add("E%.1f%%".format(java.util.Locale.ROOT, it)) }
                            fh.maxDiOnTimeMs?.let { add("Max DI %.2f ms".format(java.util.Locale.ROOT, it)) }
                            fh.meanWotPfiSharePct?.let { add("Mean WOT PFI %.1f%%".format(java.util.Locale.ROOT, it)) }
                            fh.meanWotStftPct?.let { add("WOT STFT %+.1f%%".format(java.util.Locale.ROOT, it)) }
                            fh.meanWotLambdaError?.let { add("Δλ %+.3f".format(java.util.Locale.ROOT, it)) }
                            fh.minHpfpBar?.let { minBar ->
                                val droopTxt = fh.hpfpDroopPct?.let { " (%.1f%% droop)".format(java.util.Locale.ROOT, it) } ?: ""
                                add("Min HPFP %.0f bar%s".format(java.util.Locale.ROOT, minBar, droopTxt))
                            }
                        }
                        if (chips.isNotEmpty()) {
                            Text(
                                chips.joinToString("  ·  "),
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = FontFamily.Monospace,
                                modifier = Modifier.testTag("opt-med17-fueling-metrics")
                            )
                        }
                        if (fh.alerts.isEmpty()) {
                            Text(
                                "DI on-time, HPFP rail pressure, and WOT fuel trims look healthy.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            fh.alerts.forEach { alert ->
                                Text(
                                    "⚠ $alert",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                        }
                    }
                }
            }
        }

        // ── v4: Environmental Conditions ─────────────────────────
        result.environmental?.let { env ->
            if (env.altitudeDeviation || env.tempDeviation) {
                Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        IconSectionTitle(Icons.Filled.Public, "Environmental Conditions")
                        Spacer(Modifier.height(8.dp))
                        Text("Avg Barometric Pressure: ${String.format(java.util.Locale.ROOT, "%.0f", env.avgBaroPressure)} mbar")
                        Text("Estimated Altitude: ${String.format(java.util.Locale.ROOT, "%.0f", env.estimatedAltitudeM)}m / ${String.format(java.util.Locale.ROOT, "%.0f", env.estimatedAltitudeM * 3.281)}ft")
                    }
                }
            }
        }

        // ── v4: Transient Events ─────────────────────────────────
        result.transients?.let { trans ->
            if (trans.events.isNotEmpty()) {
                Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        IconSectionTitle(Icons.Filled.Bolt, "Transient Events")
                        Spacer(Modifier.height(8.dp))
                        if (trans.overboostEvents > 0) {
                            Text("Overboost: ${trans.overboostEvents} event(s), ${trans.overboostSampleCount} samples")
                        }
                        if (trans.knockEvents > 0) {
                            Text("Knock Reduction: ${trans.knockEvents} event(s), ${trans.knockSampleCount} samples",
                                color = MaterialTheme.colorScheme.error)
                        }
                        for (rec in trans.recommendations) {
                            Spacer(Modifier.height(4.dp))
                            IconTextRow(Icons.Filled.Lightbulb, rec,
                                tint = MaterialTheme.colorScheme.secondary)
                        }
                    }
                }
            }
        }

        // ── v4: Safety Mode Summary ──────────────────────────────
        result.safetyModes?.let { safety ->
            if (safety.excludedSamples.isNotEmpty()) {
                Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        IconSectionTitle(Icons.Filled.Security, "Safety Mode Events")
                        Spacer(Modifier.height(8.dp))
                        Text("${safety.excludedSamples.size} samples excluded from calibration:")
                        if (safety.overloadCount > 0) Text("  • Overload (DPUPS): ${safety.overloadCount} samples")
                        if (safety.fallbackCount > 0) Text("  • Fallback (B_lds): ${safety.fallbackCount} samples")
                        if (safety.regulationErrorCount > 0) Text("  • Regulation Error: ${safety.regulationErrorCount} samples")
                    }
                }
            }
        }

        // ── v4: KFURL Solver ─────────────────────────────────────
        result.kfurlSolverResult?.let { solver ->
            if (solver.errorReductionPercent > 5) {
                Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        IconSectionTitle(Icons.Filled.Build, "KFURL Solver")
                        Spacer(Modifier.height(8.dp))
                        Text("Optimal KFURL (scalar): ${String.format(java.util.Locale.ROOT, "%.4f", solver.optimalKfurl)}")
                        Text("pssol RMSE: ${String.format(java.util.Locale.ROOT, "%.1f", solver.rmse)} mbar")
                        Text("Error reduction vs current: ${String.format(java.util.Locale.ROOT, "%.0f", solver.errorReductionPercent)}%")

                        // Finding 2: Show per-RPM KFURL values if available
                        solver.perRpmKfurl?.let { perRpm ->
                            if (perRpm.improvementPercent > 2) {
                                Spacer(Modifier.height(12.dp))
                                IconSubTitle(Icons.Filled.BarChart, "RPM-Dependent KFURL (Kennlinie)",
                                    modifier = Modifier.padding(top = 12.dp))
                                Text(
                                    "Per-RPM solving improves RMSE by additional ${String.format(java.util.Locale.ROOT, "%.1f", perRpm.improvementPercent)}% " +
                                        "(${String.format(java.util.Locale.ROOT, "%.1f", perRpm.scalarRmse)} → ${String.format(java.util.Locale.ROOT, "%.1f", perRpm.perRpmRmse)} mbar)",
                                    style = MaterialTheme.typography.bodySmall
                                )
                                Spacer(Modifier.height(4.dp))
                                for ((rpm, kfurl) in perRpm.rpmValues) {
                                    Text(
                                        "  ${rpm.toInt()} RPM → ${String.format(java.util.Locale.ROOT, "%.4f", kfurl)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        // ── v4: Convergence Summary ──────────────────────────────
        result.convergenceHistory?.let { conv ->
            Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    IconSectionTitle(Icons.Filled.Refresh, "Iterative Convergence")
                    Spacer(Modifier.height(8.dp))
                    val (convOk, convLabel) = when {
                        conv.converged -> true to "Converged in ${conv.iterationsToConverge} iterations"
                        conv.diverged -> false to "Diverged after ${conv.iterationsToConverge} iterations"
                        else -> false to "Did not converge (${conv.steps.size} iterations)"
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        StatusDot(convOk, size = 18.dp)
                        Spacer(Modifier.width(6.dp))
                        Text(convLabel, fontWeight = FontWeight.Bold)
                    }
                    Text("Final error: ${String.format(java.util.Locale.ROOT, "%.2f", conv.finalError)}")
                    if (conv.steps.size >= 2) {
                        val firstError = conv.steps.first().totalError
                        val improvement = firstError - conv.steps.last().totalError
                        val pctText = if (firstError > 0.0 && improvement.isFinite()) {
                            " (${String.format(java.util.Locale.ROOT, "%.0f", improvement / firstError * 100)}%)"
                        } else ""
                        Text("Total improvement: ${String.format(java.util.Locale.ROOT, "%.2f", improvement)}$pctText")
                    }
                }
            }
        }

        // ── Recommendations ──────────────────────────────────────
        if (diag.recommendations.isNotEmpty()) {
            Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    IconSectionTitle(Icons.Filled.Lightbulb, "Recommended Actions")
                    Spacer(Modifier.height(8.dp))
                    diag.recommendations.forEachIndexed { _, rec ->
                        if (rec.isBlank()) {
                            Spacer(Modifier.height(4.dp))
                        } else {
                            TaggedMessageRow(rec, modifier = Modifier.padding(bottom = 6.dp))
                        }
                    }
                }
            }
        }

        // ── Log Summary ──────────────────────────────────────────
        if (entries.isNotEmpty()) {
            Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Log Summary", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))
                    val rpmRange = "${entries.minOf { it.rpm }.toInt()} – ${entries.maxOf { it.rpm }.toInt()}"
                    val avgPressureError = entries.map { it.requestedMap - it.actualMap }.average()
                    Text("WOT Samples: ${entries.size}")
                    Text("RPM Range: $rpmRange")
                    Text("Avg Pressure Error: ${String.format(java.util.Locale.ROOT, "%+.0f", avgPressureError)} mbar")
                    Text("Avg WGDC: ${String.format(java.util.Locale.ROOT, "%.1f", entries.map { it.wgdc }.average())}%")

                    // Show suggested map summary
                    val sm = result.suggestedMaps
                    Spacer(Modifier.height(8.dp))
                    Text("Suggested Corrections:", style = MaterialTheme.typography.titleSmall)
                    sm.kfmiop?.let { Text("  KFMIOP: ${it.cellsModified} cells modified (torque cap fix)") }
                    sm.kfmirl?.let { Text("  KFMIRL: ${it.cellsModified} cells modified (inverse of KFMIOP)") }
                    sm.kfpbrk?.let { Text("  KFPBRK: ${it.cellsModified} cells modified (avg Δ ${String.format(java.util.Locale.ROOT, "%+.1f", it.avgAbsoluteDelta)})") }
                    sm.kfldrl?.let { Text("  KFLDRL: ${it.cellsModified} cells modified (avg Δ ${String.format(java.util.Locale.ROOT, "%+.1f", it.avgAbsoluteDelta)}% WGDC)") }
                    sm.kfldimx?.let { Text("  KFLDIMX: ${it.cellsModified} cells modified") }

                    // Per-log summary table (when loading a directory)
                    if (result.logSummaries.isNotEmpty()) {
                        Spacer(Modifier.height(12.dp))
                        Text("Per-Log Breakdown (${result.logSummaries.size} files):", style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.height(4.dp))
                        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                            Text("File", fontWeight = FontWeight.Bold, modifier = Modifier.weight(2f), style = MaterialTheme.typography.bodySmall)
                            Text("WOT", fontWeight = FontWeight.Bold, modifier = Modifier.width(50.dp), style = MaterialTheme.typography.bodySmall)
                            Text("RPM Range", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            Text("Avg ΔP", fontWeight = FontWeight.Bold, modifier = Modifier.width(70.dp), style = MaterialTheme.typography.bodySmall)
                        }
                        HorizontalDivider()
                        for (ls in result.logSummaries) {
                            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                                Text(ls.fileName, modifier = Modifier.weight(2f), style = MaterialTheme.typography.bodySmall)
                                Text(ls.wotSampleCount.toString(), modifier = Modifier.width(50.dp), style = MaterialTheme.typography.bodySmall)
                                Text(ls.rpmRange, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                Text("${String.format(java.util.Locale.ROOT, "%+.0f", ls.avgPressureError)} mbar", modifier = Modifier.width(70.dp), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }

        // ── Warnings ─────────────────────────────────────────────
        // The fueling health card above already lists its own alerts. They stay in result.warnings for the
        // HTML report and the agent, which have no such card.
        val shownInHealthCard = if (usesAdaptiveVe) result.med17FuelingHealth?.alerts.orEmpty() else emptyList()
        val warnings = result.warnings.filterNot { it in shownInHealthCard }
        if (warnings.isNotEmpty()) {
            warnings.forEachIndexed { index, warning ->
                Card(
                    modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text("Warning ${index + 1}", style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onErrorContainer)
                        Spacer(Modifier.height(4.dp))
                        TaggedMessageRow(warning,
                            style = MaterialTheme.typography.bodyMedium,
                            textColor = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.testTag("opt-warning-$index"))
                    }
                }
            }
        }
    }
}

@Composable
private fun MechLimitRow(name: String, ok: Boolean, detail: String) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        StatusDot(ok, size = 14.dp)
        Spacer(Modifier.width(8.dp))
        Text("$name:", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
            modifier = Modifier.width(116.dp))
        Text(
            if (ok) "OK" else "MAXED",
            style = MaterialTheme.typography.bodyMedium,
            fontWeight = FontWeight.Bold,
            color = if (ok) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
            modifier = Modifier.width(60.dp)
        )
        Text(detail, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun PidIndicator(label: String, triggered: Boolean, detail: String) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        StatusDot(!triggered, size = 20.dp)
        Spacer(Modifier.height(2.dp))
        Text(label, style = MaterialTheme.typography.labelSmall)
        Text(detail, style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

// ── Tab: Per-Link Analysis ────────────────────────────────────────────

/**
 * What sits under a selected link's chart on the Signal chain tab: the per-RPM breakpoint table and
 * the link's secondary charts (what the Per-Link tab showed besides the requested-vs-actual chart).
 */
@Composable
internal fun LinkDetails(link: SignalChain.LinkId, result: OptimizerCalculator.OptimizerResult) {
    when (link) {
        SignalChain.LinkId.BOOST -> PerLinkBoostContent(result)
        SignalChain.LinkId.VE -> PerLinkVeContent(result)
        SignalChain.LinkId.TORQUE -> PerLinkTorqueContent(result)
        SignalChain.LinkId.PLSOL -> PerLinkPlsolContent(result)
    }
}

@Composable
private fun PerLinkBoostContent(result: OptimizerCalculator.OptimizerResult) {
    Column(modifier = Modifier.fillMaxWidth()) {
        // Boost error chart
        Box(modifier = Modifier.fillMaxWidth().height(250.dp)) {
            LineChart(
                series = listOf(ChartSeries("Boost Error (mbar)", result.pressureErrors, ChartOrange, showPoints = true, showLine = false)),
                title = "Boost Error vs RPM", xAxisLabel = "RPM", yAxisLabel = "Error (mbar)"
            )
        }
        Spacer(Modifier.height(12.dp))

        // RPM breakpoint table
        PerRpmTable(
            result.perRpmAnalysis["Link 3"], "RPM", "Avg Deficit (mbar)", "Max Deficit",
            "WGDC Correction".takeIf { result.kfldrlRefusal == null }, "%"
        )

        // ── v4: PID Dynamics ──────────────────────────────────
        result.pidSimulation?.let { pidSim ->
            Spacer(Modifier.height(16.dp))
            Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                        IconSectionTitle(Icons.Filled.Tune, "PID Dynamics Analysis")
                    Spacer(Modifier.height(8.dp))

                    val diag = pidSim.diagnosis
                    // Status indicators
                    Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                        PidIndicator("Oscillation", diag.oscillationDetected, "${diag.oscillationCount} reversals")
                        PidIndicator("I-Term Windup", diag.windupDetected, "${String.format(java.util.Locale.ROOT, "%.0f", diag.windupDurationMs)}ms")
                        PidIndicator("Slow Convergence", diag.slowConvergence, "${String.format(java.util.Locale.ROOT, "%.0f", diag.convergenceTimeMs)}ms")
                        PidIndicator("Overshoot", diag.overshootDetected, "${String.format(java.util.Locale.ROOT, "%.0f", diag.overshootMagnitude)} mbar")
                    }

                    Text("Avg |lde|: ${String.format(java.util.Locale.ROOT, "%.0f", diag.avgAbsLde)} mbar",
                        style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 4.dp))

                    // PID recommendations
                    if (diag.recommendations.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text("Recommendations:", style = MaterialTheme.typography.titleSmall)
                        for (rec in diag.recommendations) {
                            Text("• $rec", style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(start = 8.dp, top = 2.dp))
                        }
                    }

                    // P/I/D contribution chart
                    if (pidSim.states.isNotEmpty()) {
                        Spacer(Modifier.height(12.dp))
                        val pSeries = pidSim.states.map { Pair(it.timeMs, it.ldptv) }
                        val iSeries = pidSim.states.map { Pair(it.timeMs, it.lditv) }
                        val dSeries = pidSim.states.map { Pair(it.timeMs, it.ldrdtv) }
                        Box(modifier = Modifier.fillMaxWidth().height(200.dp)) {
                            LineChart(
                                series = listOf(
                                    ChartSeries("P-Term", pSeries, ChartRed),
                                    ChartSeries("I-Term", iSeries, ChartGreen),
                                    ChartSeries("D-Term", dSeries, ChartBlue)
                                ),
                                title = "PID Contributions (% duty)",
                                xAxisLabel = "Time (ms)", yAxisLabel = "Duty %"
                            )
                        }

                        // Control deviation chart
                        Spacer(Modifier.height(12.dp))
                        val ldeSeries = pidSim.states.map { Pair(it.timeMs, it.lde) }
                        Box(modifier = Modifier.fillMaxWidth().height(200.dp)) {
                            LineChart(
                                series = listOf(ChartSeries("Control Deviation (lde)", ldeSeries, ChartOrange)),
                                title = "Control Deviation (plsol − pvdks)",
                                xAxisLabel = "Time (ms)", yAxisLabel = "lde (mbar)"
                            )
                        }

                        // Actual vs PID WGDC chart
                        Spacer(Modifier.height(12.dp))
                        val pidWgdc = pidSim.states.map { Pair(it.timeMs, it.ldtv) }
                        val actualWgdc = pidSim.states.map { Pair(it.timeMs, it.actualWgdc) }
                        Box(modifier = Modifier.fillMaxWidth().height(200.dp)) {
                            LineChart(
                                series = listOf(
                                    ChartSeries("PID Simulated", pidWgdc, ChartBlue),
                                    ChartSeries("Actual WGDC", actualWgdc, ChartRed, showPoints = true, showLine = false)
                                ),
                                title = "Simulated vs Actual WGDC",
                                xAxisLabel = "Time (ms)", yAxisLabel = "WGDC %"
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PerLinkVeContent(result: OptimizerCalculator.OptimizerResult) {
    Column(modifier = Modifier.fillMaxWidth()) {
        // KFPBRK correction factor chart
        val corrPoints = result.simulationResults
            .filter { it.kfpbrkCorrectionFactor.isFinite() && it.kfpbrkCorrectionFactor > 0 }
            .map { Pair(it.rpm, it.kfpbrkCorrectionFactor) }
        if (corrPoints.isNotEmpty()) {
            Box(modifier = Modifier.fillMaxWidth().height(300.dp)) {
                LineChart(
                    series = listOf(ChartSeries("KFPBRK Correction", corrPoints, ChartMagenta, showPoints = true, showLine = false)),
                    title = "VE Correction Factor by RPM (1.0 = perfect)", xAxisLabel = "RPM", yAxisLabel = "Correction Factor"
                )
            }
        }
        Spacer(Modifier.height(12.dp))

        PerRpmTable(result.perRpmAnalysis["Link 4"], "RPM", "Avg VE Error (%)", "Max Error", "Correction Factor", "×")
    }
}

@Composable
private fun PerLinkTorqueContent(result: OptimizerCalculator.OptimizerResult) {
    Column(modifier = Modifier.fillMaxWidth()) {
        PerRpmTable(result.perRpmAnalysis["Link 1"], "RPM", "Avg Headroom (%)", "Max Headroom", "% Capped", "%")
    }
}

@Composable
private fun PerLinkPlsolContent(result: OptimizerCalculator.OptimizerResult) {
    Column(modifier = Modifier.fillMaxWidth()) {
        PerRpmTable(result.perRpmAnalysis["Link 2"], "RPM", "Avg pssol Error (mbar)", "Max Error", "Correction (mbar)", "mbar")
    }
}

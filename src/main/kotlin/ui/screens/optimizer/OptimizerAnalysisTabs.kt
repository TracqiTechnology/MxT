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

// ── Tab: Calibration (Before / After / Delta) ─────────────────────────

@Composable
internal fun CalibrationTab(
    result: OptimizerCalculator.OptimizerResult,
    kfpbrkPair: Pair<data.parser.xdf.TableDefinition, domain.math.map.Map3d>? = null,
    kfmirlPair: Pair<data.parser.xdf.TableDefinition, domain.math.map.Map3d>? = null
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        val sm = result.suggestedMaps

        if (sm.kfldrl == null && sm.kfpbrk == null && sm.kfldimx == null && sm.kfmiop == null) {
            Card(modifier = Modifier.fillMaxWidth().padding(8.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("No map corrections available.", style = MaterialTheme.typography.titleMedium)
                    Text("Assign the boost control maps in Setup.", style = MaterialTheme.typography.bodyMedium)
                }
            }
            return
        }

        sm.kfmiop?.let { MapDeltaCard(it, "Link 1: Torque Structure") }
        sm.kfmiop?.let { Spacer(Modifier.height(16.dp)) }
        sm.kfmirl?.let { MapDeltaCard(it, "Link 1: Torque Structure (Inverse)") }
        sm.kfmirl?.let { Spacer(Modifier.height(16.dp)) }
        sm.kfpbrk?.let { MapDeltaCard(it, "Link 2+4: VE Correction") }
        Spacer(Modifier.height(16.dp))
        sm.kfldrl?.let { MapDeltaCard(it, "Link 3: Boost Feedforward") }
        Spacer(Modifier.height(16.dp))
        sm.kfldimx?.let { MapDeltaCard(it, "Link 3: PID I-Term Limiter") }
    }
}

@Composable
private fun MapDeltaCard(delta: MapDelta, chainLink: String) {
    val tag = "opt-cal-${delta.mapName.lowercase()}"
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(modifier = Modifier.padding(16.dp)) {
            Text("${delta.mapName} — $chainLink", style = MaterialTheme.typography.titleMedium)

            // Confidence summary
            Row(modifier = Modifier.padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                Text("Cells modified: ${delta.cellsModified}/${delta.totalCells}", style = MaterialTheme.typography.bodySmall)
                Text("Coverage: ${String.format(java.util.Locale.ROOT, "%.0f", delta.coverage * 100)}%", style = MaterialTheme.typography.bodySmall)
                Text("Avg samples/cell: ${String.format(java.util.Locale.ROOT, "%.1f", delta.avgSamplesPerModifiedCell)}", style = MaterialTheme.typography.bodySmall)
            }

            // Current map
            Text("Current ${delta.mapName}", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 8.dp, bottom = 4.dp))
            Box(modifier = Modifier.heightIn(max = 350.dp)) {
                MapTable(map = delta.current, editable = false, testTagPrefix = "$tag-current")
            }

            // Suggested map
            Text("Suggested ${delta.mapName}", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
            Box(modifier = Modifier.heightIn(max = 350.dp)) {
                MapTable(map = delta.suggested, editable = false, testTagPrefix = "$tag-suggested")
            }

            // Delta map
            Text("Delta (Suggested − Current)", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
            Box(modifier = Modifier.heightIn(max = 350.dp)) {
                MapTable(map = delta.delta, editable = false, testTagPrefix = "$tag-delta")
            }

            // Delta percent map
            Text("Delta % Change", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(top = 12.dp, bottom = 4.dp))
            Box(modifier = Modifier.heightIn(max = 350.dp)) {
                MapTable(map = delta.deltaPercent, editable = false, testTagPrefix = "$tag-deltapct")
            }
        }
    }
}

// ── Tab: Prediction ───────────────────────────────────────────────────

@Composable
internal fun PredictionTab(result: OptimizerCalculator.OptimizerResult, usesAdaptiveVe: Boolean = false) {
    Column(modifier = Modifier.fillMaxWidth()) {
        val pred = result.prediction

        if (pred == null) {
            Card(modifier = Modifier.fillMaxWidth().padding(8.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("No prediction data available.", style = MaterialTheme.typography.titleMedium)
                    Text(
                        if (result.kfldrlRefusal != null && usesAdaptiveVe)
                            "Boost is predicted only from a KFLDRL correction, and none is offered (see Boost Control)."
                        else if (usesAdaptiveVe) "Ensure KFLDRL is configured and WOT log data has been loaded."
                        else "Ensure map corrections have been computed (KFLDRL and/or KFPBRK configured).",
                        style = MaterialTheme.typography.bodyMedium
                    )
                }
            }
            return
        }

        // ── Convergence Summary ─────────────────────────────────
        Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
            Column(modifier = Modifier.padding(16.dp)) {
                    IconSectionTitle(Icons.AutoMirrored.Filled.TrendingUp, "Predicted Convergence")
                Text(
                    "Estimated ${String.format(java.util.Locale.ROOT, "%.0f", pred.convergenceImprovement)}% improvement in overall error",
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.padding(vertical = 8.dp)
                )

                // Comparison table
                Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
                    Text("", modifier = Modifier.weight(1.5f), style = MaterialTheme.typography.bodySmall)
                    Text("Current", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    Text("Predicted", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                    Text("Change", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                }
                HorizontalDivider()
                if (!usesAdaptiveVe) {
                    PredictionRow("Avg Load Deficit", pred.currentAvgLoadDeficit, pred.predictedAvgLoadDeficit, "%")
                }
                PredictionRow("Avg Pressure Error", pred.currentAvgPressureError, pred.predictedAvgPressureError, " mbar")
            }
        }

        // ── Predicted Chain Health ───────────────────────────────
        Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("Predicted Chain Health (after corrections)", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                val predDiag = pred.predictedChainHealth
                ChainLinkBar("Link 1: LDRXN → rlsol", 100.0 - predDiag.torqueCappedPercent)
                if (!usesAdaptiveVe) {
                    ChainLinkBar("Link 2: rlsol → pssol", 100.0 - predDiag.pssolErrorPercent)
                }
                ChainLinkBar("Link 3: pssol → pvdks", 100.0 - predDiag.boostShortfallPercent)
                if (!usesAdaptiveVe) {
                    ChainLinkBar("Link 4: pvdks → rl_w", 100.0 - predDiag.veMismatchPercent)
                }
            }
        }

        // ── Pressure overlay chart ──────────────────────────────
        if (pred.predictedPressureSeries.isNotEmpty()) {
            Text("Pressure: Current vs Predicted vs Target", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 4.dp))
            val requestedP = result.wotEntries.map { Pair(it.rpm, it.requestedMap) }
            val actualP = result.wotEntries.map { Pair(it.rpm, it.actualMap) }

            Box(modifier = Modifier.fillMaxWidth().height(300.dp)) {
                LineChart(
                    series = listOf(
                        ChartSeries("pssol Target", requestedP, Primary, showPoints = false, showLine = true, strokeWidth = 1.5f),
                        ChartSeries("Current pvdks", actualP, ChartRed, showPoints = true, showLine = false),
                        ChartSeries("Predicted pvdks", pred.predictedPressureSeries, ChartCyan, showPoints = true, showLine = false)
                    ),
                    title = "Boost Pressure: Current → Predicted",
                    xAxisLabel = "RPM", yAxisLabel = "Pressure (mbar)"
                )
            }
            Spacer(Modifier.height(16.dp))
        }

        // ── Load overlay chart ──────────────────────────────────
        if (pred.predictedLoadSeries.isNotEmpty()) {
            Text("Load: Current vs Predicted vs LDRXN", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 4.dp))
            val ldrxn = if (result.simulationResults.isNotEmpty()) result.simulationResults[0].ldrxnTarget else 191.0
            val ldrxnLine = result.wotEntries.map { Pair(it.rpm, ldrxn) }
            val actualL = result.wotEntries.map { Pair(it.rpm, it.actualLoad) }

            Box(modifier = Modifier.fillMaxWidth().height(300.dp)) {
                LineChart(
                    series = listOf(
                        ChartSeries("LDRXN Target", ldrxnLine, ChartOrange, showPoints = false, showLine = true, strokeWidth = 1.5f),
                        ChartSeries("Current rl_w", actualL, ChartRed, showPoints = true, showLine = false),
                        ChartSeries("Predicted rl_w", pred.predictedLoadSeries, ChartCyan, showPoints = true, showLine = false)
                    ),
                    title = "Engine Load: Current → Predicted",
                    xAxisLabel = "RPM", yAxisLabel = "Load (%)"
                )
            }
        }
    }
}

@Composable
private fun PredictionRow(label: String, current: Double, predicted: Double, unit: String) {
    val change = predicted - current
    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(label, modifier = Modifier.weight(1.5f), style = MaterialTheme.typography.bodySmall)
        Text("${String.format(java.util.Locale.ROOT, "%.1f", current)}$unit", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        Text("${String.format(java.util.Locale.ROOT, "%.1f", predicted)}$unit", modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
        Text(
            "${String.format(java.util.Locale.ROOT, "%+.1f", change)}$unit",
            modifier = Modifier.weight(1f),
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Bold
        )
    }
}

// ── Tab: Export ────────────────────────────────────────────────────────

// ── Tab: Pulls (v4) ───────────────────────────────────────────────────

@Composable
internal fun PullsTab(result: OptimizerCalculator.OptimizerResult) {
    Column(modifier = Modifier.fillMaxWidth()) {
        val pulls = result.pulls
        val consistency = result.pullConsistency

        if (pulls.isEmpty()) {
            Card(modifier = Modifier.fillMaxWidth().padding(8.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("No WOT pulls detected.", style = MaterialTheme.typography.titleMedium)
                    Text("WOT pulls require ≥10 samples with RPM span >800.", style = MaterialTheme.typography.bodyMedium)
                }
            }
            return
        }

        // ── Pull summary ──────────────────────────────────────
        Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("${pulls.size} WOT Pull(s) Detected", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))

                val good = pulls.count { it.quality == PullSegmenter.PullQuality.GOOD }
                val noisy = pulls.count { it.quality == PullSegmenter.PullQuality.NOISY }
                val short = pulls.count { it.quality == PullSegmenter.PullQuality.SHORT }
                val incomplete = pulls.count { it.quality == PullSegmenter.PullQuality.INCOMPLETE }
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    QualityDot(0); Text("Good: $good", style = MaterialTheme.typography.bodySmall)
                    QualityDot(1); Text("Noisy: $noisy", style = MaterialTheme.typography.bodySmall)
                    QualityDot(2); Text("Short: $short", style = MaterialTheme.typography.bodySmall)
                    QualityDot(3); Text("Incomplete: $incomplete", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        // ── Per-pull cards ────────────────────────────────────
        for (pull in pulls) {
            val qualityLevel = when (pull.quality) {
                PullSegmenter.PullQuality.GOOD -> 0
                PullSegmenter.PullQuality.NOISY -> 1
                PullSegmenter.PullQuality.SHORT -> 2
                PullSegmenter.PullQuality.INCOMPLETE -> 3
            }

            Card(modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            QualityDot(qualityLevel)
                            Spacer(Modifier.width(6.dp))
                            Text("Pull ${pull.pullIndex + 1}", style = MaterialTheme.typography.titleSmall)
                        }
                        Text("${pull.sampleCount} samples",
                            style = MaterialTheme.typography.bodySmall)
                    }
                    Spacer(Modifier.height(4.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(24.dp)
                    ) {
                        Column {
                            Text("RPM: ${String.format(java.util.Locale.ROOT, "%.0f", pull.rpmStart)} → ${String.format(java.util.Locale.ROOT, "%.0f", pull.rpmEnd)}",
                                style = MaterialTheme.typography.bodySmall)
                        }
                        Column {
                            Text("Avg ΔP: ${String.format(java.util.Locale.ROOT, "%+.0f", pull.avgPressureError)} mbar",
                                style = MaterialTheme.typography.bodySmall)
                        }
                        Column {
                            Text("Avg Load Deficit: ${String.format(java.util.Locale.ROOT, "%+.1f", pull.avgLoadDeficit)}%",
                                style = MaterialTheme.typography.bodySmall)
                        }
                    }

                    // Dominant error breakdown
                    Spacer(Modifier.height(4.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        pull.dominantErrors.forEach { (source, pct) ->
                            if (pct > 5.0) {
                                Text("${source.take(12)}: ${String.format(java.util.Locale.ROOT, "%.0f", pct)}%",
                                    style = MaterialTheme.typography.labelSmall)
                            }
                        }
                    }

                    // Consistency warning if any
                    consistency[pull.pullIndex]?.let { note ->
                        Spacer(Modifier.height(4.dp))
                        IconTextRow(Icons.Filled.Warning, note,
                            tint = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }

        // ── Convergence chart ─────────────────────────────────
        result.convergenceHistory?.let { conv ->
            Spacer(Modifier.height(16.dp))
            Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                Column(modifier = Modifier.padding(16.dp)) {
                    Text("Iterative Convergence History", style = MaterialTheme.typography.titleMedium)
                    Spacer(Modifier.height(8.dp))

                    if (conv.steps.isNotEmpty()) {
                        val convergenceSeries = conv.steps.map { Pair(it.iteration.toDouble(), it.totalError) }
                        LineChart(
                            series = listOf(ChartSeries("Total Error", convergenceSeries, ChartRed)),
                            xAxisLabel = "Iteration",
                            yAxisLabel = "Error",
                            modifier = Modifier.fillMaxWidth().height(200.dp)
                        )

                        Spacer(Modifier.height(8.dp))
                        // Convergence table
                        Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                            Text("Iter", fontWeight = FontWeight.Bold, modifier = Modifier.width(40.dp), style = MaterialTheme.typography.bodySmall)
                            Text("Total Error", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            Text("ΔP Error", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            Text("Load Deficit", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                            Text("Cells", fontWeight = FontWeight.Bold, modifier = Modifier.width(50.dp), style = MaterialTheme.typography.bodySmall)
                        }
                        HorizontalDivider()
                        for (step in conv.steps) {
                            Row(modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                                Text("${step.iteration}", modifier = Modifier.width(40.dp), style = MaterialTheme.typography.bodySmall)
                                Text(String.format(java.util.Locale.ROOT, "%.2f", step.totalError), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                Text(String.format(java.util.Locale.ROOT, "%.1f", step.avgPressureError), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                Text(String.format(java.util.Locale.ROOT, "%.1f", step.avgLoadDeficit), modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                Text("${step.cellsModified}", modifier = Modifier.width(50.dp), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }

        // ── KFURL Sensitivity ─────────────────────────────────
        result.kfurlSolverResult?.let { solver ->
            if (solver.sensitivityCurve.isNotEmpty()) {
                Spacer(Modifier.height(16.dp))
                Card(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        Text("KFURL Sensitivity", style = MaterialTheme.typography.titleMedium)
                        Spacer(Modifier.height(8.dp))
                        Text("Optimal: ${String.format(java.util.Locale.ROOT, "%.4f", solver.optimalKfurl)} (RMSE: ${String.format(java.util.Locale.ROOT, "%.1f", solver.rmse)} mbar)")
                        Spacer(Modifier.height(8.dp))
                        LineChart(
                            series = listOf(ChartSeries("RMSE vs KFURL", solver.sensitivityCurve, ChartBlue)),
                            xAxisLabel = "KFURL",
                            yAxisLabel = "RMSE (mbar)",
                            modifier = Modifier.fillMaxWidth().height(200.dp)
                        )
                    }
                }
            }
        }
    }
}

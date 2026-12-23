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

@Composable
internal fun BoostControlTab(
    result: OptimizerCalculator.OptimizerResult,
    kfldrlPair: Pair<TableDefinition, Map3d>?,
    kfldimxPair: Pair<TableDefinition, Map3d>?,
    kfldimxConflicts: List<KfldimxAxisConflict> = emptyList(),
    kfldimxAxisChoice: Int = 0,
    onKfldimxAxisChoice: (Int) -> Unit = {},
    boostControlMode: OptimizerCalculator.BoostControlMode = OptimizerCalculator.BoostControlMode.AUTO,
    onBoostControlModeChange: (OptimizerCalculator.BoostControlMode) -> Unit = {},
    kfldrq0Pair: Pair<TableDefinition, Map3d>? = null,
    kfldrq1Pair: Pair<TableDefinition, Map3d>? = null,
    kfldrq2Pair: Pair<TableDefinition, Map3d>? = null,
    importedKfldrl: Map3d? = null,
    kfldrlWriteStatus: BinWriteStatus = BinWriteStatus.Idle,
    kfldimxWriteStatus: BinWriteStatus = BinWriteStatus.Idle,
    onImportFromLdrpid: () -> Unit = {},
    onWriteKfldrl: (Map3d) -> Unit = {},
    onWriteKfldimx: (Map3d) -> Unit = {},
    onWritePidGains: (List<Pair<TableDefinition, Map3d>>) -> BinWriteOutcome = { BinWriteOutcome.Error("Not wired") }
) {
    val tq = TqTheme.colors
    // #317: KFLDIMX on the scale this result was binned on, which is the scale it is written on
    val kfldimxScaled = kfldimxPair?.let { scaledKfldimx(it, result.kfldimxAxis) }
    val writeTarget = rememberWriteTarget()
    val kfldrlDelta = result.suggestedMaps.kfldrl
    val kfldimxDelta = result.suggestedMaps.kfldimx

    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        BoostControlModeBar(
            selected = boostControlMode,
            detected = result.detectedBoostControlMode,
            effective = result.boostControlMode,
            onSelect = onBoostControlModeChange
        )
        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Current KFLDRL
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Current KFLDRL", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 8.dp))
                if (kfldrlPair != null) {
                    Box(modifier = Modifier.heightIn(max = 400.dp)) {
                        MapTable(map = kfldrlPair.second, editable = false, testTagPrefix = "opt-kfldrl-current")
                    }
                } else {
                    Text("KFLDRL not configured", style = MaterialTheme.typography.bodySmall)
                }
            }

            // Suggested KFLDRL
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                val refusal = result.kfldrlRefusal
                if (refusal == null) {
                    Text("Suggested KFLDRL", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 8.dp))
                }
                val suggestedKfldrl = result.suggestedKfldrl
                if (refusal != null) {
                    Text(refusal, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.testTag("opt-kfldrl-refusal"))
                    Spacer(Modifier.height(8.dp))
                    TqOutlineButton(text = "Import from LDRPID", onClick = onImportFromLdrpid)
                } else if (suggestedKfldrl != null) {
                    Box(modifier = Modifier.heightIn(max = 400.dp)) {
                        MapTable(
                            map = suggestedKfldrl,
                            editable = false,
                            cellColorProvider = confidenceColorProvider(kfldrlDelta, tq),
                            testTagPrefix = "opt-kfldrl-suggested"
                        )
                    }
                    if (kfldrlDelta != null) {
                        Text(
                            coverageSummary(kfldrlDelta),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TqPrimaryButton(
                            text = writeTarget.writeLabel("KFLDRL"),
                            modifier = Modifier.testTag("opt-kfldrl-write"),
                            enabled = writeTarget.isWritable,
                            onClick = { onWriteKfldrl(suggestedKfldrl) }
                        )
                        TqOutlineButton(text = "Import from LDRPID", onClick = onImportFromLdrpid)
                    }
                    WriteStatusLine(kfldrlWriteStatus, Modifier.testTag("opt-kfldrl-write-status"))
                    WriteTargetNote(writeTarget)
                } else {
                    Text("No suggestion (KFLDRL not configured)", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        // Imported LDRPID comparison
        if (importedKfldrl != null) {
            Spacer(Modifier.height(8.dp))
            Surface(
                shape = MaterialTheme.shapes.small,
                tonalElevation = 1.dp,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(
                        "LDRPID-Computed KFLDRL (comparison baseline)",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.padding(bottom = 8.dp)
                    )
                    Box(modifier = Modifier.heightIn(max = 300.dp)) {
                        MapTable(map = importedKfldrl!!, editable = false)
                    }
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        if (kfldimxConflicts.isNotEmpty()) {
            KfldimxAxisChoice(kfldimxConflicts, kfldimxAxisChoice, onKfldimxAxisChoice)
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Current KFLDIMX
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Current KFLDIMX", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 8.dp))
                if (kfldimxScaled != null) {
                    Box(modifier = Modifier.heightIn(max = 400.dp)) {
                        MapTable(map = kfldimxScaled.second, editable = false, testTagPrefix = "opt-kfldimx-current")
                    }
                } else {
                    Text("KFLDIMX not configured", style = MaterialTheme.typography.bodySmall)
                }
            }

            // Suggested KFLDIMX
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Suggested KFLDIMX", style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(bottom = 8.dp))
                val suggestedKfldimx = result.suggestedKfldimx
                val kfldimxNote = result.kfldimxNote
                if (suggestedKfldimx != null) {
                    Box(modifier = Modifier.heightIn(max = 400.dp)) {
                        MapTable(
                            map = suggestedKfldimx,
                            editable = false,
                            cellColorProvider = confidenceColorProvider(kfldimxDelta, tq),
                            testTagPrefix = "opt-kfldimx-suggested"
                        )
                    }
                    if (kfldimxDelta != null) {
                        Text(
                            coverageSummary(kfldimxDelta),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    Spacer(Modifier.height(8.dp))
                    TqPrimaryButton(
                        text = writeTarget.writeLabel("KFLDIMX"),
                        modifier = Modifier.testTag("opt-kfldimx-write"),
                        enabled = writeTarget.isWritable,
                        onClick = { onWriteKfldimx(suggestedKfldimx) }
                    )
                    kfldimxConflicts.forEach { conflict ->
                        Text(
                            conflict.writeWarning(writesOther = result.kfldimxAxis == conflict),
                            style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.padding(top = 4.dp).testTag("opt-kfldimx-axis-warning")
                        )
                    }
                    WriteStatusLine(kfldimxWriteStatus, Modifier.testTag("opt-kfldimx-write-status"))
                    WriteTargetNote(writeTarget)
                } else if (kfldimxNote != null) {
                    Text(
                        kfldimxNote,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.testTag("opt-kfldimx-note")
                    )
                } else {
                    Text("No suggestion (KFLDIMX not configured)", style = MaterialTheme.typography.bodySmall)
                }
            }
        }

        // Confidence legend
        ConfidenceLegend()

        // Closed-loop PID gain optimization (KFLDRQ0 P / KFLDRQ1 I / KFLDRQ2 D)
        PidGainOptimizationCard(
            pidOpt = result.pidOptimization,
            kfldrq0Pair = kfldrq0Pair,
            kfldrq1Pair = kfldrq1Pair,
            kfldrq2Pair = kfldrq2Pair,
            writeTarget = writeTarget,
            onWriteBatch = onWritePidGains,
            testTagPrefix = "opt-pid-opt"
        )
    }
}

@Composable
private fun BoostControlModeBar(
    selected: OptimizerCalculator.BoostControlMode,
    detected: OptimizerCalculator.BoostControlMode,
    effective: OptimizerCalculator.BoostControlMode,
    onSelect: (OptimizerCalculator.BoostControlMode) -> Unit
) {
    val modes = listOf(
        OptimizerCalculator.BoostControlMode.AUTO,
        OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL,
        OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID
    )
    val detectedLabel = if (detected == OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL) {
        "Feed-Forward"
    } else {
        "Bosch PID"
    }
    Surface(
        shape = MaterialTheme.shapes.small,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth().testTag("opt-boost-mode-bar")
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Boost Control Strategy", style = MaterialTheme.typography.labelMedium)
                TqSegmented(
                    options = modes,
                    selected = selected,
                    onSelect = onSelect,
                    label = { mode ->
                        when (mode) {
                            OptimizerCalculator.BoostControlMode.AUTO -> "Auto ($detectedLabel)"
                            OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL -> "Feed-Forward (KFLDRL)"
                            OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID -> "Bosch PID (KFLDIMX)"
                        }
                    },
                    optionTag = { mode -> "opt-boost-mode-${mode.name.lowercase(java.util.Locale.ROOT)}" },
                    modifier = Modifier.testTag("opt-boost-mode")
                )
            }
        }
    }
}

/**
 * #317: what the definitions say about KFLDIMX's load axis when another definition reads its words at another
 * scale, and the tuner's choice of the reading the analysis bins by and the write stores the breakpoints on.
 */
@Composable
private fun KfldimxAxisChoice(
    conflicts: List<KfldimxAxisConflict>,
    choice: Int,
    onChoice: (Int) -> Unit
) {
    val options = listOf("KFLDIMX's own axis") + conflicts.map { "'${it.other.tableName}'" }
    Surface(
        shape = MaterialTheme.shapes.small,
        color = MaterialTheme.colorScheme.errorContainer,
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).testTag("opt-kfldimx-axis-notice")
    ) {
        Column(modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            for (conflict in conflicts) {
                Text(
                    conflict.notice,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer
                )
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "Read the load axis as",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onErrorContainer
            )
            TqSegmented(
                options = options.indices.toList(),
                selected = choice,
                onSelect = onChoice,
                label = { options[it] },
                optionTag = { "opt-kfldimx-axis-choice-$it" },
                modifier = Modifier.testTag("opt-kfldimx-axis-choice")
            )
        }
    }
}

// ── Tab: VE Model ─────────────────────────────────────────────────────

@Composable
internal fun VeModelTab(
    result: OptimizerCalculator.OptimizerResult,
    kfpbrkPair: Pair<TableDefinition, Map3d>?,
    kfpbrknwPair: Pair<TableDefinition, Map3d>?,
    kfurlDefinedTwice: Boolean = false,
    kfpbrkWriteStatus: BinWriteStatus = BinWriteStatus.Idle,
    onWriteKfpbrk: (Map3d) -> Unit = {}
) {
    val writeTarget = rememberWriteTarget()
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Text(
            "VE Model Corrections (KFPBRK)",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(bottom = 4.dp)
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            // Current KFPBRK
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Current KFPBRK", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(bottom = 8.dp))
                if (kfpbrkPair != null) {
                    Box(modifier = Modifier.heightIn(max = 400.dp)) {
                        MapTable(map = kfpbrkPair.second, editable = false, testTagPrefix = "opt-kfpbrk-current")
                    }
                } else {
                    Text("KFPBRK is not assigned in Setup", style = MaterialTheme.typography.bodySmall)
                }
            }

            // Suggested KFPBRK
            Column(
                modifier = Modifier.weight(1f),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text("Suggested KFPBRK", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(bottom = 8.dp))
                val suggestedKfpbrk = result.kfpbrkMultipliers
                if (suggestedKfpbrk != null) {
                    Box(modifier = Modifier.heightIn(max = 400.dp)) {
                        MapTable(map = suggestedKfpbrk, editable = false, testTagPrefix = "opt-kfpbrk-suggested")
                    }
                    Spacer(Modifier.height(8.dp))
                    TqPrimaryButton(
                        text = writeTarget.writeLabel("KFPBRK"),
                        modifier = Modifier.testTag("opt-kfpbrk-write"),
                        enabled = writeTarget.isWritable,
                        onClick = { onWriteKfpbrk(suggestedKfpbrk) }
                    )
                    WriteStatusLine(kfpbrkWriteStatus, Modifier.testTag("opt-kfpbrk-write-status"))
                    WriteTargetNote(writeTarget)
                } else if (kfurlDefinedTwice) {
                    Text(
                        "No VE corrections: $KFURL_MUST_BE_ASSIGNED",
                        style = MaterialTheme.typography.bodySmall,
                        modifier = Modifier.testTag("opt-kfpbrk-suggested-reason")
                    )
                } else {
                    Text(
                        "No VE corrections available. Either KFPBRK is not assigned in Setup " +
                            "or there is insufficient data where boost was on-target.",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        }

        Spacer(Modifier.height(16.dp))

        // KFPBRKNW section (informational)
        if (kfpbrknwPair != null) {
            Text(
                "KFPBRKNW (Variable Cam Timing Active)",
                style = MaterialTheme.typography.titleSmall,
                modifier = Modifier.padding(bottom = 4.dp)
            )
            Text(
                "Not corrected: the Optimizer corrects KFPBRK only.",
                style = MaterialTheme.typography.bodySmall,
                modifier = Modifier.padding(bottom = 8.dp)
            )
            Box(modifier = Modifier.heightIn(max = 400.dp)) {
                MapTable(map = kfpbrknwPair.second, editable = false)
            }
        }
    }
}

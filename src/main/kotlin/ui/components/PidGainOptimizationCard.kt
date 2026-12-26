package ui.components

import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import data.parser.xdf.TableDefinition
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.optimizer.PidGainOptimizer
import domain.port.BinWriteOutcome
import ui.components.tq.TqOutlineButton
import ui.components.tq.TqPrimaryButton
import ui.theme.TqTheme

/**
 * Shared Boost PID Gain Optimization panel (`KFLDRQ0` P, `KFLDRQ1` I, `KFLDRQ2` D)
 * rendered in both `OptimizerScreen` (Boost Control tab) and `LdrpidScreen` (PID Analysis tab).
 *
 * Writes strictly Z-only bytes (`Map3d(emptyArray(), emptyArray(), z)`) so shared `lde`/`nmot`
 * axes remain untouched.
 */
@Composable
fun PidGainOptimizationCard(
    pidOpt: PidGainOptimizer.PidOptimizationResult?,
    kfldrq0Pair: Pair<TableDefinition, Map3d>?,
    kfldrq1Pair: Pair<TableDefinition, Map3d>?,
    kfldrq2Pair: Pair<TableDefinition, Map3d>?,
    writeTarget: WriteTarget,
    onWriteBatch: (List<Pair<TableDefinition, Map3d>>) -> BinWriteOutcome,
    testTagPrefix: String = "pid-opt"
) {
    val tq = TqTheme.colors
    if (pidOpt == null) {
        if (kfldrq0Pair == null && kfldrq1Pair == null && kfldrq2Pair == null) {
            Surface(
                shape = MaterialTheme.shapes.medium,
                tonalElevation = 1.dp,
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp).testTag("$testTagPrefix-unconfigured")
            ) {
                Column(modifier = Modifier.padding(14.dp)) {
                    Text("Boost PID Gain Optimization (KFLDRQ0 / KFLDRQ1 / KFLDRQ2)", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "Configure KFLDRQ0 (P), KFLDRQ1 (I), and KFLDRQ2 (D) in Setup to enable closed-loop PID gain optimization from logged WOT boost dynamics.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        return
    }

    var selectedGain by remember {
        mutableStateOf(
            when {
                pidOpt.suggestedKfldrq2 != null -> 2
                pidOpt.suggestedKfldrq0 != null -> 0
                pidOpt.suggestedKfldrq1 != null -> 1
                kfldrq0Pair != null -> 0
                kfldrq1Pair != null -> 1
                else -> 2
            }
        )
    }
    var writeStatus by rememberBinWriteStatus()
    var pendingConfirm by remember { mutableStateOf<Pair<String, List<Pair<TableDefinition, Map3d>>>?>(null) }

    Surface(
        shape = MaterialTheme.shapes.medium,
        tonalElevation = 1.dp,
        modifier = Modifier.fillMaxWidth().padding(top = 12.dp).testTag("$testTagPrefix-card")
    ) {
        Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        "Boost PID Gain Optimization (KFLDRQ0 / Q1 / Q2)",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold
                    )
                    val baseDiag = pidOpt.baselineSimulation.diagnosis
                    Text(
                        String.format(
                            java.util.Locale.ROOT,
                            "Analyzed %d WOT samples · avg |lde| %.0f mbar · peak overshoot %.0f mbar · %d reversals · settle %.0f ms",
                            pidOpt.measuredSamples,
                            baseDiag.avgAbsLde,
                            baseDiag.overshootMagnitude,
                            baseDiag.oscillationCount,
                            baseDiag.convergenceTimeMs
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.testTag("$testTagPrefix-metrics")
                    )
                }
                val allWrites = buildList<Pair<TableDefinition, Map3d>> {
                    pidOpt.suggestedKfldrq0?.let { sug ->
                        if (kfldrq0Pair != null) {
                            add(kfldrq0Pair.first to Map3d(emptyArray(), emptyArray(), sug.zAxis))
                        }
                    }
                    pidOpt.suggestedKfldrq1?.let { sug ->
                        if (kfldrq1Pair != null) {
                            add(kfldrq1Pair.first to Map3d(emptyArray(), emptyArray(), sug.zAxis))
                        }
                    }
                    pidOpt.suggestedKfldrq2?.let { sug ->
                        if (kfldrq2Pair != null) {
                            add(kfldrq2Pair.first to Map3d(emptyArray(), emptyArray(), sug.zAxis))
                        }
                    }
                }
                if (allWrites.isNotEmpty()) {
                    TqPrimaryButton(
                        text = writeTarget.writeLabel("All PID (${allWrites.size})"),
                        enabled = writeTarget.isWritable,
                        modifier = Modifier.testTag("$testTagPrefix-write-all"),
                        onClick = {
                            val names = allWrites.joinToString(", ") { it.first.tableName }
                            pendingConfirm = "PID Gains (${allWrites.size} maps: $names)" to allWrites
                        }
                    )
                }
            }

            // Rationale bullets
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                pidOpt.summaryLines.forEach { line ->
                    Text(
                        "• $line",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Selector chips for P / I / D
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                FilterChip(
                    selected = selectedGain == 0,
                    enabled = kfldrq0Pair != null,
                    onClick = { selectedGain = 0 },
                    label = {
                        Text(
                            if (pidOpt.changedCellsQ0 > 0) "KFLDRQ0 P (${pidOpt.changedCellsQ0})" else "KFLDRQ0 P"
                        )
                    },
                    modifier = Modifier.testTag("$testTagPrefix-tab-q0")
                )
                FilterChip(
                    selected = selectedGain == 1,
                    enabled = kfldrq1Pair != null,
                    onClick = { selectedGain = 1 },
                    label = {
                        Text(
                            if (pidOpt.changedCellsQ1 > 0) "KFLDRQ1 I (${pidOpt.changedCellsQ1})" else "KFLDRQ1 I"
                        )
                    },
                    modifier = Modifier.testTag("$testTagPrefix-tab-q1")
                )
                FilterChip(
                    selected = selectedGain == 2,
                    enabled = kfldrq2Pair != null,
                    onClick = { selectedGain = 2 },
                    label = {
                        Text(
                            if (pidOpt.changedCellsQ2 > 0) "KFLDRQ2 D (${pidOpt.changedCellsQ2})" else "KFLDRQ2 D"
                        )
                    },
                    modifier = Modifier.testTag("$testTagPrefix-tab-q2")
                )
            }

            val activeName = when (selectedGain) {
                0 -> "KFLDRQ0"
                1 -> "KFLDRQ1"
                else -> "KFLDRQ2"
            }
            val activePair = when (selectedGain) {
                0 -> kfldrq0Pair
                1 -> kfldrq1Pair
                else -> kfldrq2Pair
            }
            val activeSuggested = when (selectedGain) {
                0 -> pidOpt.suggestedKfldrq0
                1 -> pidOpt.suggestedKfldrq1
                else -> pidOpt.suggestedKfldrq2
            }
            val activeDelta = when (selectedGain) {
                0 -> pidOpt.kfldrq0Delta
                1 -> pidOpt.kfldrq1Delta
                else -> pidOpt.kfldrq2Delta
            }

            if (activePair != null) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(modifier = Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Current $activeName", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(bottom = 4.dp))
                        Box(modifier = Modifier.heightIn(max = 360.dp)) {
                            MapTable(
                                map = activePair.second,
                                editable = false,
                                testTagPrefix = "$testTagPrefix-${activeName.lowercase()}-current"
                            )
                        }
                    }
                    Column(modifier = Modifier.weight(1f), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Suggested $activeName", style = MaterialTheme.typography.titleSmall, modifier = Modifier.padding(bottom = 4.dp))
                        if (activeSuggested != null) {
                            Box(modifier = Modifier.heightIn(max = 360.dp)) {
                                MapTable(
                                    map = activeSuggested,
                                    editable = false,
                                    testTagPrefix = "$testTagPrefix-${activeName.lowercase()}-suggested",
                                    cellColorProvider = { r, c ->
                                        val d = activeDelta?.delta?.zAxis?.getOrNull(r)?.getOrNull(c) ?: 0.0
                                        when {
                                            d > 1e-4 -> tq.lime.copy(alpha = 0.16f)
                                            d < -1e-4 -> tq.coral.copy(alpha = 0.16f)
                                            else -> null
                                        }
                                    }
                                )
                            }
                            Spacer(Modifier.height(8.dp))
                            TqOutlineButton(
                                text = writeTarget.writeLabel(activeName),
                                enabled = writeTarget.isWritable,
                                modifier = Modifier.testTag("$testTagPrefix-${activeName.lowercase()}-write"),
                                onClick = {
                                    pendingConfirm = activeName to listOf(
                                        activePair.first to Map3d(emptyArray(), emptyArray(), activeSuggested.zAxis)
                                    )
                                }
                            )
                        } else {
                            Text(
                                "No $activeName changes needed from these logs.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(top = 12.dp).testTag("$testTagPrefix-${activeName.lowercase()}-unchanged")
                            )
                        }
                    }
                }
            }

            WriteStatusLine(writeStatus, Modifier.testTag("$testTagPrefix-write-status"))
            WriteTargetNote(writeTarget)
        }
    }

    pendingConfirm?.let { (label, writes) ->
        AlertDialog(
            onDismissRequest = { pendingConfirm = null },
            title = { Text(writeTarget.writeQuestion(label)) },
            text = {
                Text(
                    "Write Z-only PID gain updates atomically to ${writes.size} map(s) " +
                        "(${writes.joinToString(", ") { it.first.tableName }})? Shared lde/RPM axes remain untouched."
                )
            },
            confirmButton = {
                TextButton(
                    modifier = Modifier.testTag("write-confirm-yes"),
                    onClick = {
                        pendingConfirm = null
                        writeStatus = when (val outcome = onWriteBatch(writes)) {
                            is BinWriteOutcome.Success -> BinWriteStatus.Success
                            is BinWriteOutcome.Error -> BinWriteStatus.Error(outcome.message)
                        }
                    }
                ) { Text("Yes") }
            },
            dismissButton = {
                TextButton(onClick = { pendingConfirm = null }) { Text("No") }
            }
        )
    }
}

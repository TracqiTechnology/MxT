package ui.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import data.model.StabilityLevel
import di.rememberCalibrationRepository
import ecu.api.EcuWorkflowDescriptor
import ecu.api.EcuWorkflowDescriptor.CalibrationGroupId
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ui.components.StabilityBadge
import ui.components.tq.TqSegmented
import ui.components.tq.TqTab
import ui.components.tq.TqTabStrip
import ui.theme.TqTheme
import ui.screens.closedloop.ClosedLoopScreen
import ui.screens.dualinjection.DualInjectionScreen
import ui.screens.fueling.FuelingScreen
import ui.screens.fueltrim.FuelTrimScreen
import ui.screens.intaketemp.IntakeTempScreen
import ui.screens.kfmiop.KfmiopScreen
import ui.screens.kfvpdksd.KfvpdksdScreen
import ui.screens.kfzw.TimingScreen
import ui.screens.ldrpid.LdrpidScreen
import ui.screens.logs.LocalCalibrationStep
import ui.screens.me7maps.Me7ProtectionScreen
import ui.screens.openloop.OpenLoopScreen
import ui.screens.optimizer.OptimizerScreen
import ui.screens.plsol.PlsolScreen
import ui.screens.wdkugdn.WdkugdnScreen

@Composable
fun CalibrationContent(navState: NavigationState, group: CalibrationGroupId) {
    val workflow = currentEcuModule().workflow
    val calState by rememberCalibrationRepository().state.collectAsState()
    val steps = remember(workflow, group, calState.tables) {
        workflow.offeredSteps(group, calState.tables)
    }
    val selectedStep = navState.stepOf(group, calState.tables)

    val lineColor = TqTheme.colors.line
    val torqueLabel = workflow.torquePillLabel()
    val timingLabel = workflow.timingPillLabel()
    val torqueTimingSelected =
        if (navState.shownView(CalibrationStepId.TORQUE_TIMING) == torqueLabel) torqueLabel else timingLabel

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .drawBehind {
                    drawRect(lineColor, topLeft = Offset(0f, size.height - density), size = Size(size.width, density))
                },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TqTabStrip(modifier = Modifier.weight(1f)) {
                steps.forEach { step ->
                    TqTab(
                        label = step.label,
                        selected = selectedStep == step,
                        onClick = { navState.selectStep(group, step) },
                        modifier = Modifier.testTag("step-${step.name}"),
                        trailing = if (step.stability != StabilityLevel.STABLE) {
                            { StabilityBadge(step.stability, compact = true) }
                        } else null,
                    )
                }
            }
            if (selectedStep == CalibrationStepId.TORQUE_TIMING) {
                Box(modifier = Modifier.padding(end = 12.dp).testTag("step-views")) {
                    TqSegmented(
                        options = listOf(torqueLabel, timingLabel),
                        selected = torqueTimingSelected,
                        onSelect = { navState.selectStepView(CalibrationStepId.TORQUE_TIMING, it) },
                        label = { it },
                        optionTag = { if (it == torqueLabel) "torque-timing-view-torque" else "torque-timing-view-timing" },
                    )
                }
            }
        }

        Box(modifier = Modifier.fillMaxSize().weight(1f).testTag("step-content")) {
            CompositionLocalProvider(LocalCalibrationStep provides selectedStep) {
                key(selectedStep) {
                    when (selectedStep) {
                        CalibrationStepId.INJECTORS -> InjectorsStep(navState, workflow)
                        CalibrationStepId.PFI_SHARE -> DualInjectionScreen(
                            initialTab = 2,
                            initialKrktePfi = navState.dualInjectionKrktePfi,
                            initialKrkteGdi = navState.dualInjectionKrkteGdi,
                        )
                        CalibrationStepId.FUEL_TRIM -> FuelTrimScreen()
                        CalibrationStepId.CLOSED_LOOP -> ClosedLoopScreen(
                            initialTab = navState.closedLoopTab,
                            initialCorrectionSubTab = navState.closedLoopCorrectionSubTab,
                            autoFitDegree = navState.autoFitDegree,
                        )
                        CalibrationStepId.OPEN_LOOP -> OpenLoopScreen(
                            initialTab = navState.openLoopTab,
                            initialLogSubTab = navState.openLoopLogSubTab,
                            initialCorrectionSubTab = navState.openLoopCorrectionSubTab,
                            autoFitDegree = navState.autoFitDegree,
                        )
                        CalibrationStepId.MAP_SENSOR -> Me7ProtectionScreen()
                        CalibrationStepId.VE_MODEL -> OptimizerScreen(initialTab = "VE Model")
                        CalibrationStepId.ALPHA_N -> WdkugdnScreen()
                        CalibrationStepId.TORQUE_TIMING -> if (torqueTimingSelected == timingLabel) {
                            TimingScreen(
                                kfzwopLabel = workflow.nomenclature.kfzwopLabel,
                                optimalShown = navState.optimalTimingShown,
                                onShow = { navState.optimalTimingShown = it },
                            )
                        } else {
                            KfmiopScreen()
                        }
                        CalibrationStepId.SIGNAL_CHAIN -> OptimizerScreen(initialTab = "Signal chain")
                        CalibrationStepId.BOOST_REQUEST -> PlsolScreen(initialTab = navState.plsolTab)
                        CalibrationStepId.THROTTLE_HANDOFF -> KfvpdksdScreen()
                        CalibrationStepId.BOOST_CONTROL -> LdrpidScreen()
                        CalibrationStepId.INTAKE_TEMP -> IntakeTempScreen()
                        CalibrationStepId.RANGE, CalibrationStepId.PRESSURE_SENSORS -> Unit
                    }
                }
            }
        }
    }
}

@Composable
private fun InjectorsStep(navState: NavigationState, workflow: EcuWorkflowDescriptor) {
    if (!workflow.capabilities.hasDualInjection) {
        FuelingScreen()
        return
    }
    val pills = listOf(FUELING_VIEW, DUAL_INJECTION_VIEW)
    val selected = navState.shownView(CalibrationStepId.INJECTORS) ?: FUELING_VIEW
    Column(modifier = Modifier.fillMaxSize()) {
        TqSegmented(
            options = pills,
            selected = selected,
            onSelect = { navState.selectStepView(CalibrationStepId.INJECTORS, it) },
            label = { it },
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp),
            optionTag = { "injectors-view-${it.lowercase().replace(' ', '-')}" },
        )
        Box(modifier = Modifier.fillMaxSize().weight(1f)) {
            if (selected == DUAL_INJECTION_VIEW) {
                DualInjectionScreen(
                    initialTab = navState.dualInjectionTab,
                    initialKrktePfi = navState.dualInjectionKrktePfi,
                    initialKrkteGdi = navState.dualInjectionKrkteGdi,
                )
            } else {
                FuelingScreen()
            }
        }
    }
}

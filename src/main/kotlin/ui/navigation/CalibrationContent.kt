package ui.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.testTag
import di.rememberCalibrationRepository
import ui.components.BinWriteStatus
import ui.components.BoundedWriteStatusLine
import ui.theme.MxtDimens
import domain.session.CarFlow
import ecu.api.EcuWorkflowDescriptor.CalibrationGroupId
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ui.components.tq.LocalViewStepStatus
import ui.components.tq.TqTab
import ui.components.tq.TqTabStrip
import ui.theme.TqTheme
import ui.screens.displacement.DisplacementScreen
import ui.screens.maf.MafScreen
import ui.screens.drivetrain.SpeedLimitScreen
import ui.screens.drivetrain.TractionScreen
import ui.screens.drivetrain.WheelsGearsScreen
import ui.screens.dualinjection.Med17InjectorsScreen
import ui.screens.dualinjection.Med17InjectorsView
import ui.screens.dualinjection.Med17PfiShareScreen
import ui.screens.enginespeed.IdleScreen
import ui.screens.enginespeed.RevLimitScreen
import ui.screens.fueling.FuelingScreen
import ui.screens.fueltrim.FuelTrimScreen
import ui.screens.intaketemp.IntakeTempScreen
import ui.screens.intaketemp.Med17IntakeTempScreen
import ui.screens.kfvpdksd.KfvpdksdScreen
import ui.screens.lambdatarget.LambdaTargetScreen
import ui.screens.ldrpid.LdrpidScreen
import ui.screens.me7maps.Me7ProtectionScreen
import ui.screens.plsol.PlsolScreen
import ui.screens.pressuresensors.PressureSensorsScreen
import ui.screens.torquetiming.TorqueTimingScreen
import ui.screens.vemodel.VeModelScreen
import ui.screens.wdkugdn.WdkugdnScreen

@Composable
fun CalibrationContent(navState: NavigationState, group: CalibrationGroupId) {
    val workflow = currentEcuModule().workflow
    val flow = LocalCarFlow.current
    val calState by rememberCalibrationRepository().state.collectAsState()
    val check = LocalCarCheck.current
    val byDefinition = remember(workflow, group, calState.tables, check.missingSteps) {
        workflow.offeredSteps(group, calState.tables, check.missingSteps)
    }
    val steps = byDefinition.filterNot { it in check.failedSteps }
    val preferred = navState.stepOfOffered(group, byDefinition)
    var displayed by remember(group, preferred) { mutableStateOf<CalibrationStepId?>(null) }
    val selectedStep = displayed?.takeIf { it in byDefinition } ?: navState.stepOfOffered(group, steps)
    LaunchedEffect(group, byDefinition.isEmpty(), steps.isEmpty(), displayed) {
        if (byDefinition.isEmpty() || steps.isEmpty() && displayed == null) {
            navState.openCarSection(CarSection.Revisions)
        }
    }
    if (byDefinition.isEmpty() || steps.isEmpty() && displayed == null) return
    DisposableEffect(navState, group) {
        onDispose { navState.clearDisplayedStep(group) }
    }
    SideEffect {
        displayed = selectedStep
        navState.recordDisplayedStep(group, selectedStep)
    }

    val lineColor = TqTheme.colors.line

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
                        status = flow.status(step).toDot(),
                        selected = selectedStep == step,
                        onClick = { navState.selectStep(group, step) },
                        modifier = Modifier.testTag("step-${step.name}"),
                    )
                }
            }
        }

        val failures = check.failuresFor(selectedStep)
        if (failures.isNotEmpty()) {
            val message = failures.joinToString("\n") { (definition, reason) ->
                if (definition.tableName in reason) reason else "${definition.tableName}: $reason"
            }
            BoundedWriteStatusLine(
                BinWriteStatus.Error(message),
                modifier = Modifier.fillMaxWidth().padding(horizontal = MxtDimens.space4)
                    .testTag("step-map-check-reason"),
            )
        }
        Box(modifier = Modifier.fillMaxSize().weight(1f).testTag("step-content")) {
            val viewStatuses = remember(flow, selectedStep) { flow.stops.filterKeys { it.step == selectedStep } }
            CompositionLocalProvider(LocalViewStepStatus provides { label ->
                CarFlow.aggregate(viewStatuses.filterKeys { it.view?.let { view -> matchesPillLabel(label, view) } == true }.values).toDot()
            }) {
                key(selectedStep) {
                    when (selectedStep) {
                        CalibrationStepId.INJECTORS -> if (workflow.capabilities.hasDualInjection) {
                            Med17InjectorsScreen(
                                initialView = when (navState.dualInjectionTab) {
                                    1 -> Med17InjectorsView.PORT_INJECTOR
                                    2 -> Med17InjectorsView.DEAD_TIME
                                    else -> Med17InjectorsView.DIRECT_INJECTOR
                                },
                                onOpenSetup = { navState.openCarSection(CarSection.Setup) },
                            )
                        } else {
                            FuelingScreen()
                        }
                        CalibrationStepId.PFI_SHARE -> Med17PfiShareScreen(
                            initialKrktePfi = navState.dualInjectionKrktePfi,
                            initialKrkteGdi = navState.dualInjectionKrkteGdi,
                            onOpenSetup = { navState.openCarSection(CarSection.Setup) },
                        )
                        CalibrationStepId.FUEL_TRIM -> FuelTrimScreen(
                            onOpenSetup = { navState.openCarSection(CarSection.Setup) },
                        )
                        CalibrationStepId.MAF -> MafScreen(
                            initialTab = navState.mafTab,
                            initialCorrectionSubTab = navState.mafCorrectionSubTab,
                            initialLogSubTab = navState.mafLogSubTab,
                            autoFitDegree = navState.autoFitDegree,
                        )
                        CalibrationStepId.LAMBDA_TARGET -> LambdaTargetScreen(
                            onOpenSetup = { navState.openCarSection(CarSection.Setup) },
                        )
                        CalibrationStepId.MAP_SENSOR -> Me7ProtectionScreen()
                        CalibrationStepId.VE_MODEL -> VeModelScreen()
                        CalibrationStepId.ALPHA_N -> WdkugdnScreen()
                        CalibrationStepId.DISPLACEMENT -> DisplacementScreen()
                        CalibrationStepId.TORQUE_TIMING -> TorqueTimingScreen(navState = navState)
                        CalibrationStepId.BOOST_REQUEST -> PlsolScreen(initialTab = navState.plsolTab)
                        CalibrationStepId.THROTTLE_HANDOFF -> KfvpdksdScreen()
                        CalibrationStepId.BOOST_CONTROL -> LdrpidScreen()
                        CalibrationStepId.INTAKE_TEMP ->
                            if (workflow.capabilities.hasDs1FlexMapSwitch) Med17IntakeTempScreen() else IntakeTempScreen()
                        CalibrationStepId.REV_LIMIT -> RevLimitScreen()
                        CalibrationStepId.IDLE -> IdleScreen()
                        CalibrationStepId.SPEED_LIMIT -> SpeedLimitScreen()
                        CalibrationStepId.WHEELS_GEARS -> WheelsGearsScreen(
                            onOpenSetup = { navState.openCarSection(CarSection.Setup) },
                        )
                        CalibrationStepId.TRACTION -> TractionScreen()
                        CalibrationStepId.PRESSURE_SENSORS -> PressureSensorsScreen(
                            onOpenSetup = { navState.openCarSection(CarSection.Setup) },
                        )
                    }
                }
            }
        }
    }
}

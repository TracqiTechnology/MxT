package ui.navigation

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import di.rememberCalibrationRepository
import domain.session.CarFlow
import ecu.api.EcuWorkflowDescriptor.CalibrationGroupId
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ui.components.tq.LocalViewStepStatus
import ui.components.tq.TqTab
import ui.components.tq.TqTabStrip
import ui.theme.TqTheme
import ui.screens.closedloop.ClosedLoopScreen
import ui.screens.displacement.DisplacementScreen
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
import ui.screens.kfvpdksd.KfvpdksdScreen
import ui.screens.lambdatarget.LambdaTargetScreen
import ui.screens.ldrpid.LdrpidScreen
import ui.screens.me7maps.Me7ProtectionScreen
import ui.screens.openloop.OpenLoopScreen
import ui.screens.signalchain.SignalChainScreen
import ui.screens.plsol.PlsolScreen
import ui.screens.pressuresensors.PressureSensorsScreen
import ui.screens.range.RangeScreen
import ui.screens.torquetiming.TorqueTimingScreen
import ui.screens.vemodel.VeModelScreen
import ui.screens.wdkugdn.WdkugdnScreen

@Composable
fun CalibrationContent(navState: NavigationState, group: CalibrationGroupId) {
    val workflow = currentEcuModule().workflow
    val flow = LocalCarFlow.current
    val calState by rememberCalibrationRepository().state.collectAsState()
    val steps = remember(workflow, group, calState.tables) {
        workflow.offeredSteps(group, calState.tables)
    }
    val selectedStep = navState.stepOf(group, calState.tables)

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
                            onOpenRange = { navState.openStep(CalibrationStepId.RANGE); Unit }
                                .takeIf { workflow.calibrationGroups.any { CalibrationStepId.RANGE in it.steps } },
                        )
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
                        CalibrationStepId.LAMBDA_TARGET -> LambdaTargetScreen(
                            onOpenSetup = { navState.openCarSection(CarSection.Setup) },
                        )
                        CalibrationStepId.MAP_SENSOR -> Me7ProtectionScreen()
                        CalibrationStepId.VE_MODEL -> VeModelScreen()
                        CalibrationStepId.ALPHA_N -> WdkugdnScreen()
                        CalibrationStepId.DISPLACEMENT -> DisplacementScreen()
                        CalibrationStepId.TORQUE_TIMING -> TorqueTimingScreen(navState = navState)
                        CalibrationStepId.SIGNAL_CHAIN -> SignalChainScreen()
                        CalibrationStepId.BOOST_REQUEST -> PlsolScreen(
                            initialTab = navState.plsolTab,
                            onOpenSetup = { navState.openCarSection(CarSection.Setup) },
                            onOpenPressureSensors = { navState.openStep(CalibrationStepId.PRESSURE_SENSORS); Unit }
                                .takeIf { workflow.groupOf(CalibrationStepId.PRESSURE_SENSORS) != null },
                        )
                        CalibrationStepId.THROTTLE_HANDOFF -> KfvpdksdScreen()
                        CalibrationStepId.BOOST_CONTROL -> LdrpidScreen()
                        CalibrationStepId.INTAKE_TEMP -> IntakeTempScreen()
                        CalibrationStepId.REV_LIMIT -> RevLimitScreen()
                        CalibrationStepId.IDLE -> IdleScreen()
                        CalibrationStepId.SPEED_LIMIT -> SpeedLimitScreen()
                        CalibrationStepId.WHEELS_GEARS -> WheelsGearsScreen(
                            onOpenSetup = { navState.openCarSection(CarSection.Setup) },
                        )
                        CalibrationStepId.TRACTION -> TractionScreen()
                        CalibrationStepId.RANGE -> RangeScreen(
                            onOpenSetup = { navState.openCarSection(CarSection.Setup) },
                        )
                        CalibrationStepId.PRESSURE_SENSORS -> PressureSensorsScreen(
                            onOpenSetup = { navState.openCarSection(CarSection.Setup) },
                        )
                    }
                }
            }
        }
    }
}

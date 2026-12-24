package ui.navigation

import androidx.compose.foundation.layout.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.TabRowDefaults.tabIndicatorOffset
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import ecu.registry.EcuModules
import ui.components.HowToUseLink
import ui.components.StabilityBadge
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
import ui.screens.me7maps.Me7ProtectionScreen
import ui.screens.openloop.OpenLoopScreen
import ui.screens.plsol.PlsolScreen
import ui.screens.wdkugdn.WdkugdnScreen

@Composable
fun CalibrationContent(navState: NavigationState) {
    val selectedTab = navState.calibrationTab
    val platform = navState.ecuPlatform

    // Filter calibration tabs to those available on the active platform
    val visibleTabs = remember(platform) {
        CalibrationTab.entries.filter { platform in it.platforms }
    }

    Column(modifier = Modifier.fillMaxSize()) {
        val selectedIndex = visibleTabs.indexOf(selectedTab).coerceAtLeast(0)
        Row(verticalAlignment = Alignment.CenterVertically) {
            SecondaryScrollableTabRow(
                selectedTabIndex = selectedIndex,
                containerColor = Color.Transparent,
                contentColor = TqTheme.colors.text,
                indicator = {
                    TabRowDefaults.SecondaryIndicator(Modifier.tabIndicatorOffset(selectedIndex), color = TqTheme.colors.violet)
                },
                divider = {},
                modifier = Modifier.weight(1f)
            ) {
                visibleTabs.forEach { tab ->
                    Tab(
                        selected = selectedTab == tab,
                        onClick = { navState.selectCalibrationTab(tab) },
                        selectedContentColor = TqTheme.colors.text,
                        unselectedContentColor = TqTheme.colors.text2,
                        text = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(tab.labelFor(platform), style = TqTheme.typography.labelMedium)
                                StabilityBadge(tab.stability)
                            }
                        }
                    )
                }
            }
            HowToUseLink(EcuModules.forPlatform(platform).workflow.calibrationGuide(selectedTab.workflowId), Modifier.padding(horizontal = 8.dp))
        }
        HorizontalDivider(color = TqTheme.colors.line)

        Box(modifier = Modifier.fillMaxSize().weight(1f)) {
            when (selectedTab) {
                CalibrationTab.FUELING -> FuelingScreen()
                CalibrationTab.CLOSED_LOOP -> ClosedLoopScreen(
                    initialTab = navState.closedLoopTab,
                    initialCorrectionSubTab = navState.closedLoopCorrectionSubTab,
                    autoFitDegree = navState.autoFitDegree
                )
                CalibrationTab.OPEN_LOOP -> OpenLoopScreen(
                    initialTab = navState.openLoopTab,
                    initialLogSubTab = navState.openLoopLogSubTab,
                    initialCorrectionSubTab = navState.openLoopCorrectionSubTab,
                    autoFitDegree = navState.autoFitDegree
                )
                CalibrationTab.DUAL_INJECTION -> DualInjectionScreen(
                    initialTab = navState.dualInjectionTab,
                    initialKrktePfi = navState.dualInjectionKrktePfi,
                    initialKrkteGdi = navState.dualInjectionKrkteGdi
                )
                CalibrationTab.FUEL_TRIM -> FuelTrimScreen()
                CalibrationTab.PLSOL -> PlsolScreen(initialTab = navState.plsolTab)
                CalibrationTab.TORQUE -> KfmiopScreen()
                CalibrationTab.TIMING -> TimingScreen(
                    kfzwopLabel = EcuModules.forPlatform(platform).workflow.nomenclature.kfzwopLabel,
                    optimalShown = navState.optimalTimingShown,
                    onShow = { navState.optimalTimingShown = it }
                )
                CalibrationTab.KFVPDKSD -> KfvpdksdScreen()
                CalibrationTab.WDKUGDN -> WdkugdnScreen()
                CalibrationTab.LDRPID -> LdrpidScreen()
                CalibrationTab.INTAKE_TEMP -> IntakeTempScreen()
                CalibrationTab.ME7_MAPS -> Me7ProtectionScreen()
            }
        }
    }
}

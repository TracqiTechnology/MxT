package ui.navigation

import androidx.compose.foundation.layout.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.SecondaryScrollableTabRow
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRowDefaults
import androidx.compose.material3.TabRowDefaults.tabIndicatorOffset
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import ui.components.HowToUseLink
import ui.components.StabilityBadge
import ui.theme.TqTheme
import ui.screens.a2lecu.A2lToEcuScreen
import ui.screens.a2ltoxdf.A2lToXdfScreen
import ui.screens.axisrescaler.AxisRescalerScreen
import ui.screens.sniffer.RamSnifferScreen

@Composable
fun ToolsContent(navState: NavigationState) {
    val ecuPlatform = navState.ecuPlatform
    val selectedTab = navState.toolsTab

    val visibleTabs = remember(ecuPlatform) {
        ToolsTab.entries.filter { ecuPlatform in it.platforms }
    }

    // Auto-select first visible tab if current selection is hidden
    LaunchedEffect(visibleTabs, selectedTab) {
        if (selectedTab !in visibleTabs && visibleTabs.isNotEmpty()) {
            navState.selectToolsTab(visibleTabs.first())
        }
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
                        onClick = { navState.selectToolsTab(tab) },
                        selectedContentColor = TqTheme.colors.text,
                        unselectedContentColor = TqTheme.colors.text2,
                        text = {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(tab.label, style = TqTheme.typography.labelMedium)
                                StabilityBadge(tab.stability)
                            }
                        }
                    )
                }
            }
            HowToUseLink(selectedTab.guide, Modifier.padding(horizontal = 8.dp))
        }
        HorizontalDivider(color = TqTheme.colors.line)

        Box(modifier = Modifier.fillMaxSize().weight(1f)) {
            when (selectedTab) {
                ToolsTab.A2L_GENERATOR -> A2lToEcuScreen()
                ToolsTab.XDF_GENERATOR -> A2lToXdfScreen()
                ToolsTab.RAM_SNIFFER -> RamSnifferScreen()
                ToolsTab.AXIS_RESCALER -> AxisRescalerScreen(preloadedMap = navState.axisRescalerPreloadMap)
            }
        }
    }
}

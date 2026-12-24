package ui.screens.kfzw

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import di.rememberKfzwViewModel
import di.rememberKfzwopViewModel
import ui.components.rememberWriteTarget
import ui.components.tq.TqSegmented
import ui.screens.kfzwop.KfzwopScreen
import ui.screens.kfzwop.KfzwopWrite

/** The maps on the timing page. The ones ending in 2 are read while an ME7's intake cam is switched. */
private enum class TimingMap(val optimal: Boolean, val switched: Boolean, val tag: String) {
    KFZWOP(true, false, "kfzwop-map-at-rest"),
    KFZWOP2(true, true, "kfzwop-map-switched"),
    KFZW(false, false, "kfzw-map-at-rest"),
    KFZW2(false, true, "kfzw-map-switched")
}

/**
 * Ignition timing on one page: KFZWOP, the best timing the torque model knows, and KFZW, the timing the engine runs.
 * Each keeps its own write. [optimalShown] says which of the two is open.
 */
@Composable
fun TimingScreen(kfzwopLabel: String, optimalShown: Boolean, onShow: (optimal: Boolean) -> Unit) {
    val optimal = rememberKfzwopViewModel()
    val base = rememberKfzwViewModel()
    val optimalState by optimal.uiState.collectAsState()
    val baseState by base.uiState.collectAsState()
    val writeTarget = rememberWriteTarget()

    // In the same places whichever map is open.
    val writes: @Composable () -> Unit = {
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.weight(1f)) { KfzwopWrite(optimal, writeTarget) }
            Box(Modifier.weight(1f)) { KfzwWrite(base, writeTarget) }
        }
    }

    Column(Modifier.fillMaxSize()) {
        TqSegmented(
            options = TimingMap.entries.filter { !it.switched || (if (it.optimal) optimalState.switched else baseState.switched) != null },
            selected = TimingMap.entries.first {
                it.optimal == optimalShown && it.switched == if (it.optimal) optimalState.showSwitched else baseState.showSwitched
            },
            onSelect = {
                if (it.optimal) optimal.showSwitched(it.switched) else base.showSwitched(it.switched)
                onShow(it.optimal)
            },
            label = { if (it == TimingMap.KFZWOP) kfzwopLabel else it.name },
            modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 8.dp),
            optionTag = { it.tag }
        )
        Box(Modifier.weight(1f)) {
            if (optimalShown) KfzwopScreen(optimal, writes) else KfzwScreen(base, writes)
        }
    }
}

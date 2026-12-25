package ui.screens.kfzw

import ui.screens.torquetiming.TorqueTimingPill

/** Maps legacy optimal/switched flags to the unified [TorqueTimingPill]. */
internal fun timingPillFor(optimal: Boolean, switched: Boolean): TorqueTimingPill = when {
    optimal && switched -> TorqueTimingPill.KFZWOP2
    optimal -> TorqueTimingPill.KFZWOP
    switched -> TorqueTimingPill.KFZW2
    else -> TorqueTimingPill.KFZW
}

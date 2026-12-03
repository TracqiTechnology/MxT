package ui.screens.fueling

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp

/** Why the closed and open loop screens offer no MAF correction on MED9: it has no MLHFM to correct. */
private const val MED9_REASON = "MLHFM correction is not available on MED9. This ECU linearises its air mass " +
    "meter with MSHFMTPH, a mass flow curve over the sensor's signal period, not an MLHFM curve over voltage, " +
    "so MxT cannot calculate or write a correction here."

@Composable
fun Med9MlhfmUnavailable(tag: String) {
    Text(
        MED9_REASON,
        modifier = Modifier.padding(16.dp).testTag(tag),
        style = MaterialTheme.typography.bodyMedium
    )
}

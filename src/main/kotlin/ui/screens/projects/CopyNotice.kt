package ui.screens.projects

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import data.project.Car
import di.rememberAppProjectRepository
import ui.components.tq.Plate
import ui.components.tq.PlateVariant
import ui.components.tq.TqOutlineButton

/** The one-time note on a car started from a BIN: MxT worked on a copy and left the user's file alone. */
@Composable
fun CopyNotice(car: Car, modifier: Modifier = Modifier) {
    if (!car.copyNoticePending) return
    val projectRepo = rememberAppProjectRepository()
    val c = projectColors()
    val fileName = car.revisions.firstOrNull { it.number == 0 }?.sourceFileName ?: car.name
    Plate(
        modifier = modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp).testTag("copy-notice"),
        variant = PlateVariant.Amber,
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                "MxT copied $fileName into this car as Rev. 0. Your file is unchanged.",
                style = ProjectType.body(), color = c.text, maxLines = 2, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).testTag("copy-notice-text"),
            )
            TqOutlineButton("Got it", onClick = { projectRepo.dismissCopyNotice(car.id) }, small = true, modifier = Modifier.testTag("copy-notice-dismiss"))
        }
    }
}

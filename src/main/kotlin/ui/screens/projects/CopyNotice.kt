package ui.screens.projects

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import data.project.Car
import di.rememberAppProjectRepository
import ui.components.tq.TqQuietLink
import ui.components.tq.TqShapes
import ui.theme.TqTheme

/**
 * The quiet neutral one-time banner (`QuickLanding`) shown directly below [ui.components.DraftBanner]
 * on a car started from a BIN: MxT worked on a copy and left the user's file alone.
 */
@Composable
fun CopyNotice(car: Car, modifier: Modifier = Modifier) {
    if (!car.copyNoticePending) return
    val projectRepo = rememberAppProjectRepository()
    val tq = TqTheme.colors
    val fileName = car.revisions.firstOrNull { it.number == 0 }?.sourceFileName ?: car.name
    val noticeText = buildAnnotatedString {
        withStyle(SpanStyle(color = tq.text, fontWeight = FontWeight.SemiBold)) {
            append("MxT copied $fileName into this car as Rev. 0.")
        }
        withStyle(SpanStyle(color = tq.text2)) {
            append(" Your file is unchanged.")
        }
    }
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 8.dp)
            .clip(TqShapes.Plate)
            .background(tq.quietFill, TqShapes.Plate)
            .border(1.dp, tq.bandEdge, TqShapes.Plate)
            .padding(horizontal = 16.dp, vertical = 10.dp)
            .testTag("copy-notice"),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = noticeText,
            style = ProjectType.body(),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).testTag("copy-notice-text"),
        )
        TqQuietLink(
            text = "Got it",
            onClick = { projectRepo.dismissCopyNotice(car.id) },
            modifier = Modifier.testTag("copy-notice-dismiss"),
        )
    }
}

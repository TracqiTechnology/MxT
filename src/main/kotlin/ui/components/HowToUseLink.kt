package ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.NorthEast
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import ui.components.tq.Kicker
import ui.theme.TqTheme

/** The repository's files on GitHub, as the released app documents them. */
const val DOCS_URL = "https://github.com/TracqiTechnology/MxT/blob/master/"

/**
 * Rail footer link: "HOW TO USE" over [pageLabel] with an arrow, opening [guide] on GitHub.
 * The screens carry no instructions of their own.
 */
@Composable
fun HowToUseFooter(pageLabel: String, guide: String, modifier: Modifier = Modifier) {
    val browser = LocalUriHandler.current
    Column(modifier = modifier.fillMaxWidth()) {
        HorizontalDivider(color = TqTheme.colors.line)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 44.dp)
                .clickable(role = Role.Button) { browser.openUri(DOCS_URL + guide) }
                .padding(horizontal = 16.dp, vertical = 12.dp)
                .testTag("how-to-use"),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp),
            ) {
                Kicker("How to use")
                Text(
                    text = pageLabel,
                    style = TqTheme.typography.bodyMedium,
                    color = TqTheme.colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Icon(
                imageVector = Icons.Default.NorthEast,
                contentDescription = null,
                tint = TqTheme.colors.text2,
                modifier = Modifier.size(16.dp),
            )
        }
    }
}

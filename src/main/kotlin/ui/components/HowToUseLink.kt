package ui.components

import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.testTag

/** The repository's files on GitHub, as the released app documents them. */
const val DOCS_URL = "https://github.com/TracqiTechnology/MxT/blob/master/"

/** Opens [guide], a path and section in the repository, on GitHub. The screens carry no instructions of their own. */
@Composable
fun HowToUseLink(guide: String, modifier: Modifier = Modifier) {
    val browser = LocalUriHandler.current
    TextButton(onClick = { browser.openUri(DOCS_URL + guide) }, modifier = modifier.testTag("how-to-use")) { Text("How to use") }
}

package ui.screens.axisrescaler

import androidx.compose.ui.platform.ClipboardManager
import androidx.compose.ui.text.AnnotatedString

/**
 * Per-test clipboard, provided through LocalClipboardManager. The OS clipboard
 * is shared by every process on the machine: concurrent test JVMs overwrite it
 * between a test's setText and its paste, so these E2Es must not use it.
 */
class InMemoryClipboard : ClipboardManager {
    private var text: AnnotatedString? = null
    override fun getText(): AnnotatedString? = text
    override fun setText(annotatedString: AnnotatedString) {
        text = annotatedString
    }
}

package ui.components

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import data.project.draft.Draft
import data.project.draft.WriteTarget
import ui.theme.MxTTheme
import java.io.File
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class FirstWriteBandLabelTest {
    @Test
    fun `first write offers the same revision label and can be clicked`() = runDesktopComposeUiTest(
        width = 1100,
        height = 200,
    ) {
        var writes = 0
        val target = WriteTarget.ToNewDraft("car-1", 327, 326)
        val draft = WriteTarget.ToDraft(Draft("car-1", 327, 326, File("R327.bin"), Instant.EPOCH))
        assertEquals(draft.writeLabel("KRKTE"), target.writeLabel("KRKTE"))
        assertEquals("Write KRKTE to Rev. 327?", target.writeQuestion("KRKTE"))
        setContent { MxTTheme { WriteBand(title = "KRKTE", what = "KRKTE", target = target, onWrite = { writes++ }) } }
        onNode(hasText("Write KRKTE to Rev. 327") and hasClickAction()).assertIsEnabled().performClick()
        assertEquals(1, writes)
    }
}

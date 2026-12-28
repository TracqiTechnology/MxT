package ui.components

import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import data.model.EcuPlatform
import org.junit.jupiter.api.io.TempDir
import support.TestCarFixture
import ui.theme.MxTTheme
import ui.theme.TqTheme
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
class DraftDefinitionContextTest {
    @Test
    fun `the picker makes room for long definition context at both text sizes`(@TempDir root: File) {
        val name = "8D0907551M-20170411-16bit-kfzw-extra-long-definition-name.xdf"
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(root, name))
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(root, "stock.bin"))
        TestCarFixture.unconfined().use { fixture ->
            fixture.openCar(family = EcuPlatform.ME7, bin = bin, xdf = xdf, openDraft = true)
            for (fontScale in listOf(1f, 1.5f)) for (dark in listOf(true, false)) {
                runDesktopComposeUiTest(width = 867, height = 180) {
                    setContent {
                        CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
                            MxTTheme(darkTheme = dark) {
                                fixture.ProvideKoin {
                                    DraftBanner(besideDefinition = {
                                        Text(
                                            "Stock definition · DS1 binary",
                                            modifier = Modifier.testTag("definition-platform"),
                                            style = TqTheme.typography.labelMedium,
                                            color = TqTheme.colors.text2,
                                        )
                                    })
                                }
                            }
                        }
                    }
                    val sizes = listOf(
                        "draft-banner-summary", "draft-context-bin", "draft-context-def",
                        "draft-checksum-status", "draft-export", "draft-finish", "definition-platform",
                    ).map { tag -> tag to onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot }
                    for ((i, tagged) in sizes.withIndex()) {
                        val (tag, rect) = tagged
                        assertTrue(rect.left >= 0 && rect.right <= 867 && rect.width > 0, "$tag: $rect")
                        for ((other, bounds) in sizes.drop(i + 1)) {
                            assertFalse(rect.overlaps(bounds), "$tag overlaps $other at $fontScale")
                        }
                    }
                    assertDefinitionPrefix(name)
                    val layout = mutableListOf<TextLayoutResult>()
                    onNodeWithTag("definition-platform").performSemanticsAction(SemanticsActions.GetTextLayoutResult) {
                        it(layout)
                    }
                    val text = layout.single()
                    assertEquals(1, text.lineCount)
                    assertEquals("Stock definition · DS1 binary".length, text.getLineEnd(0, visibleEnd = true))
                    assertTrue(text.multiParagraph.maxIntrinsicWidth <= text.size.width + 1f)
                    assertTrue(text.multiParagraph.height <= text.size.height + 1f)
                }
            }
        }
    }
}

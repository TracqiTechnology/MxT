package ui.components.tq

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performMouseInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.unit.dp
import ui.theme.MxTTheme
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
class TqButtonsAndControlsTest {

    private fun hasRole(role: Role) = SemanticsMatcher("role $role") {
        it.config.getOrNull(SemanticsProperties.Role) == role
    }

    private fun assertColorNear(expected: Color, actual: Color, tolerance: Float = 0.04f, label: String = "") {
        assertTrue(
            abs(expected.red - actual.red) <= tolerance &&
                abs(expected.green - actual.green) <= tolerance &&
                abs(expected.blue - actual.blue) <= tolerance,
            "$label expected rgb(${expected.red}, ${expected.green}, ${expected.blue}) ± $tolerance, got rgb(${actual.red}, ${actual.green}, ${actual.blue})",
        )
    }

    @Test
    fun `button sizes render at 48 38 and 28 dp and keep legacy small flag working`() = runDesktopComposeUiTest(
        width = 480,
        height = 420,
    ) {
        setContent {
            MxTTheme {
                Column {
                    TqPrimaryButton("Primary Large", onClick = {}, size = TqButtonSize.LARGE, modifier = Modifier.testTag("p-large"))
                    TqPrimaryButton("Primary Medium", onClick = {}, size = TqButtonSize.MEDIUM, modifier = Modifier.testTag("p-medium"))
                    TqPrimaryButton("Primary Small", onClick = {}, size = TqButtonSize.SMALL, modifier = Modifier.testTag("p-small"))
                    TqPrimaryButton("Primary Legacy Default", onClick = {}, modifier = Modifier.testTag("p-legacy-default"))
                    TqPrimaryButton("Primary Legacy Small", onClick = {}, small = true, modifier = Modifier.testTag("p-legacy-small"))
                    TqOutlineButton("Outline Large", onClick = {}, size = TqButtonSize.LARGE, modifier = Modifier.testTag("o-large"))
                    TqOutlineButton("Outline Medium", onClick = {}, size = TqButtonSize.MEDIUM, modifier = Modifier.testTag("o-medium"))
                    TqOutlineButton("Outline Small", onClick = {}, size = TqButtonSize.SMALL, modifier = Modifier.testTag("o-small"))
                    TqOutlineButton("Outline Legacy Default", onClick = {}, modifier = Modifier.testTag("o-legacy-default"))
                    TqOutlineButton("Outline Legacy Small", onClick = {}, small = true, modifier = Modifier.testTag("o-legacy-small"))
                }
            }
        }
        assertEquals(48, onNodeWithTag("p-large").fetchSemanticsNode().size.height)
        assertEquals(38, onNodeWithTag("p-medium").fetchSemanticsNode().size.height)
        assertEquals(28, onNodeWithTag("p-small").fetchSemanticsNode().size.height)
        assertEquals(48, onNodeWithTag("p-legacy-default").fetchSemanticsNode().size.height)
        assertEquals(38, onNodeWithTag("p-legacy-small").fetchSemanticsNode().size.height)
        assertEquals(48, onNodeWithTag("o-large").fetchSemanticsNode().size.height)
        assertEquals(38, onNodeWithTag("o-medium").fetchSemanticsNode().size.height)
        assertEquals(28, onNodeWithTag("o-small").fetchSemanticsNode().size.height)
        assertEquals(48, onNodeWithTag("o-legacy-default").fetchSemanticsNode().size.height)
        assertEquals(38, onNodeWithTag("o-legacy-small").fetchSemanticsNode().size.height)
    }

    @Test
    fun `primary button is a transparent pill with amber outline and no filled background or outer glow`() {
        for (dark in listOf(true, false)) {
            val expectedBg = if (dark) Color(0xFF0E0B18) else Color(0xFFFFFFFF)
            val frame = renderFrame(340, 100, darkTheme = dark) {
                Box(Modifier.fillMaxSize().background(expectedBg).padding(20.dp)) {
                    TqPrimaryButton("Write KFLDRL to Rev. 327", onClick = {})
                }
            }
            // Pill starts at (20, 20), height 48 -> y in [20, 68], horizontal padding 22 -> x in [24, 38] is empty interior.
            val interior = Color(frame.argb(30, 44))
            assertColorNear(expectedBg, interior, tolerance = 0.02f, label = "dark=$dark interior must be transparent")

            // 8 px outside top edge of pill must match background (no amber pillGlow halo).
            val outside = Color(frame.argb(140, 12))
            assertColorNear(expectedBg, outside, tolerance = 0.02f, label = "dark=$dark outside must have no glow")

            // Top border pixel at center of pill must be amber-tinted (distinct from background, warm red > blue).
            val topBorder = Color(frame.argb(140, 20))
            assertTrue(
                abs(topBorder.red - expectedBg.red) > 0.15f || abs(topBorder.blue - expectedBg.blue) > 0.15f,
                "dark=$dark top border pixel should draw amber outline, got $topBorder vs bg $expectedBg",
            )
            assertTrue(
                topBorder.red > topBorder.blue,
                "dark=$dark top border pixel should be warm amber (R > B), got $topBorder",
            )
        }
    }

    @Test
    fun `primary button transitions through hover pressed and unclipped keyboard focus states`() = runDesktopComposeUiTest(
        width = 360,
        height = 120,
    ) {
        val requester = FocusRequester()
        val plate = Color(0xFF0E0B18)
        setContent {
            MxTTheme(darkTheme = true) {
                Box(Modifier.fillMaxSize().background(plate).padding(24.dp)) {
                    TqPrimaryButton(
                        text = "Write KFLDRL to Rev. 327",
                        onClick = {},
                        modifier = Modifier.testTag("btn").focusRequester(requester),
                    )
                }
            }
        }
        val bounds = onNodeWithTag("btn").fetchSemanticsNode().boundsInRoot
        val interiorX = (bounds.left + 10f).roundToInt()
        val interiorY = ((bounds.top + bounds.bottom) / 2f).roundToInt()
        val ringX = ((bounds.left + bounds.right) / 2f).roundToInt()
        val ringY = (bounds.top - 3f).roundToInt()

        // Default state: transparent interior and no focus ring outside bounds.
        val defaultMap = onRoot().captureToImage().toPixelMap()
        assertColorNear(plate, defaultMap[interiorX, interiorY], tolerance = 0.02f, label = "default interior")
        assertColorNear(plate, defaultMap[ringX, ringY], tolerance = 0.02f, label = "default outside")

        // Hover state: interior receives warm amber tint (primaryHover).
        onNodeWithTag("btn").performMouseInput { enter(center) }
        waitForIdle()
        val hoverMap = onRoot().captureToImage().toPixelMap()
        val hoverColor = hoverMap[interiorX, interiorY]
        assertTrue(
            hoverColor.red > defaultMap[interiorX, interiorY].red + 0.04f,
            "hover should warm-tint interior; default=${defaultMap[interiorX, interiorY]}, hover=$hoverColor",
        )

        // Pressed state: interior deepens beyond hover (primaryPressed).
        onNodeWithTag("btn").performMouseInput { press() }
        waitForIdle()
        val pressedMap = onRoot().captureToImage().toPixelMap()
        val pressedColor = pressedMap[interiorX, interiorY]
        assertTrue(
            pressedColor.red > hoverColor.red + 0.03f,
            "pressed should deepen tint beyond hover; hover=$hoverColor, pressed=$pressedColor",
        )

        // Keyboard focus state: unclipped 2 dp ring in TqColors.text (#F7F3FF) at 2 dp outside bounds.
        onNodeWithTag("btn").performMouseInput { release(); exit() }
        runOnUiThread { requester.requestFocus() }
        waitForIdle()
        val focusMap = onRoot().captureToImage().toPixelMap()
        assertColorNear(Color(0xFFF7F3FF), focusMap[ringX, ringY], tolerance = 0.05f, label = "focus ring outside top edge")
    }

    @Test
    fun `outline button transitions through hover pressed and unclipped keyboard focus states`() = runDesktopComposeUiTest(
        width = 320,
        height = 120,
    ) {
        val requester = FocusRequester()
        val plate = Color(0xFF0E0B18)
        setContent {
            MxTTheme(darkTheme = true) {
                Box(Modifier.fillMaxSize().background(plate).padding(24.dp)) {
                    TqOutlineButton(
                        text = "Import BIN",
                        onClick = {},
                        modifier = Modifier.testTag("btn").focusRequester(requester),
                    )
                }
            }
        }
        val bounds = onNodeWithTag("btn").fetchSemanticsNode().boundsInRoot
        val interiorX = (bounds.left + 10f).roundToInt()
        val interiorY = ((bounds.top + bounds.bottom) / 2f).roundToInt()
        val ringX = ((bounds.left + bounds.right) / 2f).roundToInt()
        val ringY = (bounds.top - 3f).roundToInt()

        val defaultMap = onRoot().captureToImage().toPixelMap()
        assertColorNear(plate, defaultMap[interiorX, interiorY], tolerance = 0.02f, label = "default interior")

        onNodeWithTag("btn").performMouseInput { enter(center) }
        waitForIdle()
        val hoverColor = onRoot().captureToImage().toPixelMap()[interiorX, interiorY]
        assertTrue(
            hoverColor.green > defaultMap[interiorX, interiorY].green + 0.02f,
            "outline hover should brighten interior; default=${defaultMap[interiorX, interiorY]}, hover=$hoverColor",
        )

        onNodeWithTag("btn").performMouseInput { press() }
        waitForIdle()
        val pressedColor = onRoot().captureToImage().toPixelMap()[interiorX, interiorY]
        assertTrue(
            pressedColor.green > hoverColor.green + 0.02f,
            "outline pressed should brighten further; hover=$hoverColor, pressed=$pressedColor",
        )

        onNodeWithTag("btn").performMouseInput { release(); exit() }
        runOnUiThread { requester.requestFocus() }
        waitForIdle()
        val focusMap = onRoot().captureToImage().toPixelMap()
        assertColorNear(Color(0xFFF7F3FF), focusMap[ringX, ringY], tolerance = 0.05f, label = "outline focus ring")
    }

    @Test
    fun `disabled primary and outline buttons block clicks and stay transparent`() = runDesktopComposeUiTest(
        width = 360,
        height = 160,
    ) {
        var primaryClicks = 0
        var outlineClicks = 0
        val plate = Color(0xFF0E0B18)
        setContent {
            MxTTheme(darkTheme = true) {
                Column(Modifier.fillMaxSize().background(plate).padding(16.dp)) {
                    TqPrimaryButton("Write KRKTE", onClick = { primaryClicks++ }, enabled = false, modifier = Modifier.testTag("p-dis"))
                    TqOutlineButton("Import BIN", onClick = { outlineClicks++ }, enabled = false, modifier = Modifier.testTag("o-dis"))
                }
            }
        }
        onNode(hasText("Write KRKTE") and hasClickAction() and hasRole(Role.Button)).assertIsNotEnabled().performClick()
        onNode(hasText("Import BIN") and hasClickAction() and hasRole(Role.Button)).assertIsNotEnabled().performClick()
        assertEquals(0, primaryClicks)
        assertEquals(0, outlineClicks)

        val map = onRoot().captureToImage().toPixelMap()
        val pBounds = onNodeWithTag("p-dis").fetchSemanticsNode().boundsInRoot
        assertColorNear(plate, map[(pBounds.left + 10f).roundToInt(), ((pBounds.top + pBounds.bottom) / 2f).roundToInt()], tolerance = 0.02f)
    }

    @Test
    fun `leading icon button preserves source case label and Role Button`() = runDesktopComposeUiTest {
        var clicks = 0
        setContent {
            MxTTheme {
                TqPrimaryButton(
                    text = "Create car",
                    onClick = { clicks++ },
                    size = TqButtonSize.SMALL,
                    leadingIcon = Icons.Default.Add,
                )
            }
        }
        onNode(hasText("Create car") and hasClickAction() and hasRole(Role.Button)).assertIsEnabled().performClick()
        assertEquals(1, clicks)
    }

    @Test
    fun `quiet link underline and link focus ring render on hover and keyboard focus`() = runDesktopComposeUiTest(
        width = 360,
        height = 120,
    ) {
        val linkRequester = FocusRequester()
        val plate = Color(0xFF0E0B18)
        setContent {
            MxTTheme(darkTheme = true) {
                Row(Modifier.fillMaxSize().background(plate).padding(24.dp)) {
                    TqLink("Change logs", onClick = {}, modifier = Modifier.testTag("link").focusRequester(linkRequester))
                    TqQuietLink("Rev. 323", onClick = {}, underline = true, modifier = Modifier.testTag("quiet"))
                }
            }
        }
        val linkBounds = onNodeWithTag("link").fetchSemanticsNode().boundsInRoot
        val ringX = ((linkBounds.left + linkBounds.right) / 2f).roundToInt()
        val ringY = (linkBounds.top - 3f).roundToInt()

        assertColorNear(plate, onRoot().captureToImage().toPixelMap()[ringX, ringY], tolerance = 0.02f, label = "no focus ring initially")
        runOnUiThread { linkRequester.requestFocus() }
        waitForIdle()
        assertColorNear(Color(0xFFF7F3FF), onRoot().captureToImage().toPixelMap()[ringX, ringY], tolerance = 0.05f, label = "link focus ring")

        val quietBounds = onNodeWithTag("quiet").fetchSemanticsNode().boundsInRoot
        val map = onRoot().captureToImage().toPixelMap()
        var foundUnderlinePixel = false
        for (y in (quietBounds.bottom - 5f).roundToInt()..(quietBounds.bottom + 2f).roundToInt()) {
            val c = map[((quietBounds.left + quietBounds.right) / 2f).roundToInt(), y]
            if (c.red > plate.red + 0.08f && c.green > plate.green + 0.08f && c.blue > plate.blue + 0.08f) {
                foundUnderlinePixel = true
            }
        }
        assertTrue(foundUnderlinePixel, "quiet link with underline=true must draw a bottom underline")
    }

    @Test
    fun `picker matches button sizes opens menu selects choice and dismisses on escape`() = runDesktopComposeUiTest(
        width = 420,
        height = 260,
    ) {
        val options = listOf("Map switch 1", "Map switch 2", "Map switch 3")
        var selected by mutableStateOf("Map switch 2")
        setContent {
            MxTTheme {
                Column(Modifier.padding(16.dp)) {
                    TqPicker(
                        options = options,
                        selected = selected,
                        onSelect = { selected = it },
                        size = TqButtonSize.LARGE,
                        modifier = Modifier.testTag("picker-large"),
                    )
                    TqPicker(
                        options = options,
                        selected = selected,
                        onSelect = { selected = it },
                        size = TqButtonSize.MEDIUM,
                        modifier = Modifier.testTag("picker-medium"),
                        optionTag = { "opt-$it" },
                    )
                    TqPicker(
                        options = options,
                        selected = selected,
                        onSelect = { selected = it },
                        size = TqButtonSize.SMALL,
                        modifier = Modifier.testTag("picker-small"),
                    )
                }
            }
        }
        assertEquals(48, onNodeWithTag("picker-large").fetchSemanticsNode().size.height)
        assertEquals(38, onNodeWithTag("picker-medium").fetchSemanticsNode().size.height)
        assertEquals(28, onNodeWithTag("picker-small").fetchSemanticsNode().size.height)

        // Open, verify selected item is marked selected, dismiss with Escape without changing selection.
        onNodeWithTag("picker-medium").performClick()
        waitForIdle()
        onNodeWithTag("opt-Map switch 2").assertIsSelected()
        onNodeWithTag("opt-Map switch 3").performKeyInput { pressKey(Key.Escape) }
        waitForIdle()
        onNodeWithTag("opt-Map switch 3").assertDoesNotExist()
        assertEquals("Map switch 2", selected)

        // Re-open, select choice, verify callback and close.
        onNodeWithTag("picker-medium").performClick()
        waitForIdle()
        onNodeWithTag("opt-Map switch 3").performClick()
        waitForIdle()
        assertEquals("Map switch 3", selected)
        onNodeWithTag("opt-Map switch 3").assertDoesNotExist()
    }

    @Test
    fun `picker menu shows which option the keyboard is on and picks it with Enter`() = runDesktopComposeUiTest(
        width = 420,
        height = 260,
    ) {
        val options = listOf("Map switch 1", "Map switch 2", "Map switch 3")
        var selected by mutableStateOf("Map switch 1")
        setContent {
            MxTTheme {
                TqPicker(
                    options = options,
                    selected = selected,
                    onSelect = { selected = it },
                    modifier = Modifier.testTag("picker"),
                    optionTag = { "opt-$it" },
                )
            }
        }
        fun pixels(option: String) = onNodeWithTag("opt-$option").captureToImage().toPixelMap().buffer.toList()

        onNodeWithTag("picker").performClick()
        waitForIdle()
        val resting = pixels("Map switch 2")

        onNodeWithTag("opt-Map switch 2").requestFocus()
        waitForIdle()
        onNodeWithTag("opt-Map switch 2").assertIsFocused()
        assertNotEquals(resting, pixels("Map switch 2"), "the option the keyboard is on must look different")

        onNodeWithTag("opt-Map switch 2").performKeyInput { pressKey(Key.Enter) }
        waitForIdle()
        assertEquals("Map switch 2", selected)
        onNodeWithTag("opt-Map switch 2").assertDoesNotExist()
    }

    @Test
    fun `squeezed picker ellipsizes label while keeping chevron visible and leaves unconstrained picker unchanged`() = runDesktopComposeUiTest(
        width = 520,
        height = 160,
    ) {
        val longLabel = "8D0907551M-20170411-16bit-kfzw-extra-long-definition.xdf"
        val shortLabel = "551M.xdf"
        setContent {
            MxTTheme(darkTheme = true) {
                Column(Modifier.fillMaxSize().background(Color(0xFF0E0B18)).padding(16.dp)) {
                    Box(Modifier.width(120.dp)) {
                        TqPicker(
                            options = listOf(longLabel),
                            selected = longLabel,
                            onSelect = {},
                            size = TqButtonSize.SMALL,
                            modifier = Modifier.testTag("picker-squeezed"),
                        )
                    }
                    TqPicker(
                        options = listOf(shortLabel),
                        selected = shortLabel,
                        onSelect = {},
                        size = TqButtonSize.SMALL,
                        modifier = Modifier.testTag("picker-roomy"),
                    )
                }
            }
        }
        val squeezedBounds = onNodeWithTag("picker-squeezed").fetchSemanticsNode().boundsInRoot
        assertTrue(squeezedBounds.width <= 120.5f, "squeezed picker must stay within 120 dp, got ${squeezedBounds.width}")
        val labelRight = onNodeWithText(longLabel, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.right
        assertTrue(
            labelRight <= squeezedBounds.right - 12f - 14f + 0.5f,
            "the label must leave the 14 dp chevron its room inside the 12 dp padding, ends at $labelRight of ${squeezedBounds.right}",
        )
        // Chevron occupies the rightmost ~14 dp inside the 12 dp right padding; verify non-background pixels appear there.
        val pixels = onRoot().captureToImage().toPixelMap()
        val chevronLeft = (squeezedBounds.right - 26f).roundToInt()
        val chevronRight = (squeezedBounds.right - 12f).roundToInt()
        val topY = (squeezedBounds.top + 6f).roundToInt()
        val bottomY = (squeezedBounds.bottom - 6f).roundToInt()
        var chevronInkPixels = 0
        for (y in topY..bottomY) for (x in chevronLeft..chevronRight) {
            val c = pixels[x, y]
            if (c.red > 0.25f || c.green > 0.25f || c.blue > 0.25f) chevronInkPixels++
        }
        assertTrue(chevronInkPixels >= 8, "squeezed picker must keep its trailing chevron visible (ink=$chevronInkPixels)")

        val roomyBounds = onNodeWithTag("picker-roomy").fetchSemanticsNode().boundsInRoot
        assertTrue(roomyBounds.width in 70f..140f, "roomy picker should size to its label without stretching, got ${roomyBounds.width}")
    }

    @Test
    fun `view pills draw group divider 44 dp targets and amber or lime status dots on tabs and pills`() {
        val plate = Color(0xFF0E0B18)
        // Verify divider pixel and status dots in rendered frames.
        val frame = renderFrame(560, 140, darkTheme = true) {
            Column(Modifier.fillMaxSize().background(plate).padding(16.dp)) {
                TqTabStrip {
                    TqTab("Injectors", selected = true, onClick = {}, status = TqStepStatus.DONE)
                    TqTab("Closed Loop", selected = false, onClick = {}, status = TqStepStatus.READY)
                    TqTab("Open Loop", selected = false, onClick = {}, status = TqStepStatus.NONE)
                }
                TqViewPills(
                    views = listOf("KFMIOP", "KFMIRL", "Torque Monitor"),
                    selected = "KFMIOP",
                    onSelect = {},
                    dividerBefore = { it == "Torque Monitor" },
                    status = {
                        when (it) {
                            "KFMIOP" -> TqStepStatus.DONE
                            "KFMIRL" -> TqStepStatus.READY
                            else -> TqStepStatus.NONE
                        }
                    },
                )
            }
        }
        var tabLimePixels = 0
        var tabAmberPixels = 0
        for (y in 16 until 60) for (x in 16 until 540) {
            val r = frame.red(x, y)
            val g = frame.green(x, y)
            val b = frame.blue(x, y)
            if (g > 200 && r in 140..210 && b < 60) tabLimePixels++
            if (r > 210 && g in 150..210 && b < 70) tabAmberPixels++
        }
        assertTrue(tabLimePixels >= 12, "TqTab with DONE status must draw a 6 dp lime dot (pixels=$tabLimePixels)")
        assertTrue(tabAmberPixels >= 12, "TqTab with READY status must draw a 6 dp amber dot (pixels=$tabAmberPixels)")

        var pillLimePixels = 0
        var pillAmberPixels = 0
        for (y in 60 until 124) for (x in 16 until 540) {
            val r = frame.red(x, y)
            val g = frame.green(x, y)
            val b = frame.blue(x, y)
            if (g > 200 && r in 140..210 && b < 60) pillLimePixels++
            if (r > 210 && g in 150..210 && b < 70) pillAmberPixels++
        }
        assertTrue(pillLimePixels >= 12, "TqViewPills with DONE status must draw a 6 dp lime dot (pixels=$pillLimePixels)")
        assertTrue(pillAmberPixels >= 12, "TqViewPills with READY status must draw a 6 dp amber dot (pixels=$pillAmberPixels)")

        // Verify 44 dp touch target height and divider spacing in layout tree.
        runDesktopComposeUiTest(width = 560, height = 100) {
            setContent {
                MxTTheme {
                    TqViewPills(
                        views = listOf("KFMIOP", "KFMIRL", "Torque Monitor"),
                        selected = "KFMIOP",
                        onSelect = {},
                        dividerBefore = { it == "Torque Monitor" },
                        optionTag = { "pill-$it" },
                    )
                }
            }
            val p1 = onNodeWithTag("pill-KFMIOP").fetchSemanticsNode()
            val p2 = onNodeWithTag("pill-KFMIRL").fetchSemanticsNode()
            val p3 = onNodeWithTag("pill-Torque Monitor").fetchSemanticsNode()
            assertEquals(44, p1.size.height)
            assertEquals(44, p3.size.height)
            val regularGap = p2.boundsInRoot.left - p1.boundsInRoot.right
            val dividerGap = p3.boundsInRoot.left - p2.boundsInRoot.right
            assertTrue(
                dividerGap >= regularGap + 12f,
                "dividerBefore must insert a vertical divider between groups (regularGap=$regularGap, dividerGap=$dividerGap)",
            )
        }
    }

    @Test
    fun `tabs and view pills draw no status dots when status is default NONE`() {
        val frame = renderFrame(440, 120, darkTheme = true) {
            Column(Modifier.fillMaxSize().background(Color(0xFF0E0B18)).padding(16.dp)) {
                TqTabStrip {
                    TqTab("Injectors", selected = true, onClick = {})
                    TqTab("Closed Loop", selected = false, onClick = {})
                }
                TqViewPills(
                    views = listOf("KRKTE", "FKKVS"),
                    selected = "KRKTE",
                    onSelect = {},
                )
            }
        }
        var dotPixels = 0
        for (y in 16 until 110) for (x in 16 until 420) {
            val r = frame.red(x, y)
            val g = frame.green(x, y)
            val b = frame.blue(x, y)
            if ((g > 200 && r in 140..210 && b < 60) || (r > 210 && g in 150..210 && b < 70)) {
                dotPixels++
            }
        }
        assertEquals(0, dotPixels, "default TqStepStatus.NONE must draw no amber or lime status dots")
    }
}

package ui.components

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.assertIsFocused
import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.draft.DraftCar
import data.project.draft.DraftState
import data.project.draft.ParentLogs
import data.project.draft.WriteTarget
import domain.math.map.Map3d
import domain.model.me7.Me7Checksum
import domain.port.BinWriteOutcome
import domain.port.DispatcherProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import replay.FakeFileChooser
import support.TestCarFixture
import support.GatedDispatchers
import support.WorkGate
import support.runComposeUiTest
import support.runDesktopComposeUiTest
import ui.screens.draft.FinishDraftDialog
import support.onAllNodesWithTagExists
import ui.theme.MxTTheme
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.assertDefinitionPrefix(name: String) {
    val picker = onNodeWithTag("draft-context-def", useUnmergedTree = true).fetchSemanticsNode()
    val layouts = mutableListOf<TextLayoutResult>()
    runOnIdle {
        fun collect(node: SemanticsNode) {
            node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
            node.children.forEach(::collect)
        }
        collect(picker)
    }
    val label = layouts.single { it.layoutInput.text.text == name }
    assertTrue(label.getLineEnd(0, visibleEnd = true) >= 10, "The definition part number must be visible")
}

@OptIn(ExperimentalTestApi::class)
class DraftBannerTest {
    private lateinit var fixture: TestCarFixture
    private lateinit var root: File
    private lateinit var car: DraftCar

    @BeforeTest
    fun setUp() {
        root = Files.createTempDirectory("draft_banner_").toFile()
        val source = File(root, "stock.bin").also { it.writeBytes(ByteArray(64) { i -> i.toByte() }) }
        fixture = TestCarFixture.unconfined()
        fixture.controller.draftService.parentLogs = ParentLogs.Unavailable
        val opened = fixture.openCar(
            family = EcuPlatform.MED17,
            bin = source,
            carName = "car-a",
            openDraft = false,
        )
        car = DraftCar(opened.car.id, fixture.store.carDir(opened.car.id))
        fixture.controller.openRevision(0)
    }

    @AfterTest
    fun tearDown() {
        if (::fixture.isInitialized) {
            fixture.controller.draftService.parentLogs = ParentLogs.Unavailable
            fixture.close()
        }
        if (::root.isInitialized) root.deleteRecursively()
    }

    private fun ComposeUiTest.awaitTag(tag: String, present: Boolean = true) =
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTagExists(tag) == present }

    private fun ComposeUiTest.awaitText(tag: String, text: String) =
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTagExists(tag) && collectedText(tag) == text }

    private fun ComposeUiTest.collectedText(tag: String): String {
        fun own(n: SemanticsNode): String =
            n.config.getOrNull(SemanticsProperties.Text)?.joinToString(" ") { it.text }.orEmpty()
        fun walk(n: SemanticsNode): String =
            (listOf(own(n)) + n.children.map(::walk)).filter { it.isNotBlank() }.joinToString(" ")
        return walk(onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode())
    }

    @Test
    fun `no car shows no bar`() = runComposeUiTest {
        fixture.controller.closeCar()
        setContent { fixture.ProvideKoin { DraftBanner() } }
        waitForIdle()
        assertFalse(onAllNodesWithTagExists("draft-banner") || onAllNodesWithTagExists("draft-bar"))
    }

    @Test
    fun `platform mismatch and the definition name show whole and the picker keeps keyboard focus`() {
        val stock = File("binaries/me7/8D0907551M-0002.bin")
        val scaled = File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.xdf")
            .copyTo(File(root, "551M-5120.xdf"))
        val native = File("binaries/me7/8D0907551M-0002.xdf").copyTo(File(root, "551M.xdf"))
        val opened = fixture.openCar(EcuPlatform.ME7, stock, scaled, openDraft = true, profileName = Car.NO_PROFILE)
        fixture.controller.addDefinition(opened.car.id, CarDefinitions(xdf = native.absolutePath))

        for (width in listOf(1100, 1440, 2000)) for (dark in listOf(false, true)) {
            val fontScale = if (width == 1100) 1.5f else 1f
            runDesktopComposeUiTest(width = width - 233, height = 220) {
                setContent {
                    CompositionLocalProvider(LocalDensity provides Density(1f, fontScale)) {
                        MxTTheme(darkTheme = dark) { fixture.ProvideKoin { DraftBanner() } }
                    }
                }
                val mismatch = onNodeWithTag("draft-platform-mismatch", useUnmergedTree = true)
                awaitTag("draft-platform-mismatch")
                mismatch.assertTextContains("5120 definition · stock binary")
                assertDrawnWhole("draft-context-def", "platform mismatch at $width")
                val layouts = mutableListOf<TextLayoutResult>()
                mismatch.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                val warningLayout = layouts.single()
                assertFalse(
                    warningLayout.isLineEllipsized(0) || warningLayout.multiParagraph.didExceedMaxLines ||
                        warningLayout.multiParagraph.maxIntrinsicWidth > warningLayout.size.width + 1f,
                    "width=$width dark=$dark warning renders at ${warningLayout.size.width}px with " +
                        "${warningLayout.multiParagraph.maxIntrinsicWidth}px of text",
                )
                val picker = onNodeWithTag("draft-context-def")
                picker.performSemanticsAction(SemanticsActions.RequestFocus) { assertTrue(it()) }
                picker.assertIsFocused()

                System.getenv("MXT_PLATFORM_SHOTS")?.let { directory ->
                    val folder = File(directory).apply { mkdirs() }
                    val state = if (dark) "dark" else "light"
                    val image = onAllNodes(isRoot())[0].captureToImage().toAwtImage()
                    javax.imageio.ImageIO.write(image, "png", File(folder, "mismatch-$width-$state.png"))
                }
                picker.performClick()
                assertTrue(collectedText("draft-def-option-0").endsWith("5120"))
                assertTrue(collectedText("draft-def-option-1").endsWith("Stock"))
            }
        }
    }

    @Test
    fun `an aligned or dual-scale definition has no mismatch`() = runComposeUiTest {
        val bin = File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.bin")
        val stock = File("binaries/me7/8D0907551M-0002.xdf")
        val dual = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val scaled = File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.xdf")
        val opened = fixture.openCar(EcuPlatform.ME7, bin, stock, profileName = Car.NO_PROFILE)
        val dualEntry = fixture.controller.addDefinition(opened.car.id, CarDefinitions(xdf = dual.absolutePath))
        val scaledEntry = fixture.controller.addDefinition(opened.car.id, CarDefinitions(xdf = scaled.absolutePath))
        setContent { fixture.ProvideKoin { DraftBanner() } }
        awaitTag("draft-platform-mismatch")
        onNodeWithTag("draft-platform-mismatch").assertTextContains("Stock definition · 5120 binary")
        fixture.controller.useDefinition(dualEntry.id)
        awaitTag("draft-platform-mismatch", present = false)
        fixture.controller.useDefinition(scaledEntry.id)
        waitForIdle()
        assertFalse(onAllNodesWithTagExists("draft-platform-mismatch"))
    }

    @Test
    fun `without a draft the bar only offers to create one from the latest revision`() = runComposeUiTest {
        setContent { fixture.ProvideKoin { DraftBanner() } }
        awaitTag("draft-bar")
        assertFalse(onAllNodesWithTagExists("draft-bar-reason"), "the button says it")
        onNodeWithText("Create draft from Rev. 0").performClick()
        awaitTag("draft-banner")
        onNodeWithTag("draft-banner-summary").assertExists()
        assertEquals("Rev. 1 DRAFT from Rev. 0", collectedText("draft-banner-summary"))
        assertFalse(onAllNodesWithTagExists("draft-bar"))
        val target = fixture.drafts.resolveWriteTarget()
        assertIs<WriteTarget.ToDraft>(target)
        assertEquals(target.draft.binFile.canonicalFile, fixture.controller.openBinFlow.value.canonicalFile)
        assertEquals(0, onLogCountNodes(), "no log count while the logs feature is not bound")
    }

    private fun ComposeUiTest.onLogCountNodes(): Int =
        onAllNodes(androidx.compose.ui.test.hasText("loaded", substring = true)).fetchSemanticsNodes().size

    @Test
    fun `the parent's logs are counted when the logs feature can read them`() = runComposeUiTest {
        fixture.controller.draftService.parentLogs = object : ParentLogs {
            override fun logsOf(car: DraftCar, revision: Int): List<File>? =
                if (revision == 0) listOf(File("a.csv"), File("b.csv")) else null
        }
        fixture.drafts.create(car); fixture.drafts.open(car)
        setContent { fixture.ProvideKoin { DraftBanner() } }
        awaitTag("draft-banner")
        assertEquals("Rev. 1 DRAFT from Rev. 0 · Rev. 0's 2 logs loaded", collectedText("draft-banner-summary"))
    }

    @Test
    fun `view parent shows only when a revisions screen can take it and passes the parent`() = runComposeUiTest {
        fixture.drafts.create(car); fixture.drafts.open(car)
        var viewed: Int? = null
        setContent { fixture.ProvideKoin { DraftBanner(onViewRevision = { viewed = it }) } }
        awaitTag("draft-banner")
        onNodeWithTag("draft-view-parent").performClick()
        assertEquals(0, viewed)
    }

    @Test
    fun `finish needs a name, closes the draft into the next revision and asks for no mark`() = runComposeUiTest {
        fixture.drafts.create(car); fixture.drafts.open(car)
        setContent { fixture.ProvideKoin { DraftBanner() } }
        awaitTag("draft-banner")
        onNodeWithText("Finish Rev. 1").performClick()
        onNodeWithTag("draft-finish-confirm").assertIsNotEnabled()
        onNodeWithTag("draft-finish-name").performTextInput("   ")
        onNodeWithTag("draft-finish-confirm").assertIsNotEnabled()
        onNodeWithTag("draft-finish-name").performTextInput("Stage one")
        onNodeWithTag("draft-finish-confirm").assertIsEnabled()
        onNodeWithTag("draft-finish-confirm").performClick()
        awaitTag("draft-bar")
        assertFalse(onAllNodesWithTagExists("draft-banner"))
        onNodeWithText("Create draft from Rev. 1").assertExists()
        val r1 = fixture.openCar!!.revisions.single { it.number == 1 }
        assertEquals("Stage one", r1.name)
        assertEquals(
            fixture.store.revisionBin(car.id, 1).canonicalFile,
            fixture.controller.openBinFlow.value.canonicalFile
        )

        assertFalse(onAllNodesWithTagExists("draft-mark-flashed"), "logs mark the revision, not a button")
        onNodeWithText("Create draft from Rev. 1").performClick()
        awaitTag("draft-banner")
        assertEquals("Rev. 2 DRAFT from Rev. 1", collectedText("draft-banner-summary"))
    }

    @Test
    fun `an existing draft that is not the open file is continued from the bar`() = runComposeUiTest {
        fixture.drafts.create(car)
        fixture.controller.openRevision(0)
        setContent { fixture.ProvideKoin { DraftBanner() } }
        awaitTag("draft-bar")
        onNodeWithText("Open the draft Rev. 1 to write").assertExists()
        onNodeWithText("Continue Rev. 1").performClick()
        awaitTag("draft-banner")
        assertTrue(fixture.drafts.resolveWriteTarget() is WriteTarget.ToDraft)
    }

    @Test
    fun `an unreadable draft is reported and offers discard instead of create`() = runComposeUiTest {
        fixture.drafts.create(car)
        File(File(car.dir, "draft"), "draft.json").writeText("{ broken")
        setContent { fixture.ProvideKoin { DraftBanner() } }
        awaitTag("draft-bar")
        onNodeWithTag("draft-bar-reason").assertExists()
        assertFalse(onAllNodesWithTagExists("draft-create"))
        assertFalse(onAllNodesWithTagExists("draft-continue"))
        assertTrue(onAllNodesWithTagExists("draft-discard-lost"))
    }

    @Test
    fun `non-ME7 draft hides ME7 checksum pill and finish dialog warning`() = runComposeUiTest {
        fixture.drafts.create(car); fixture.drafts.open(car)
        setContent { fixture.ProvideKoin { DraftBanner() } }
        awaitTag("draft-banner")
        assertFalse(onAllNodesWithTagExists("draft-checksum-status"))
        assertFalse(onAllNodesWithTagExists("draft-checksum-fix"))
        onNodeWithText("Finish Rev. 1").performClick()
        awaitTag("draft-finish-name")
        assertFalse(onAllNodesWithTagExists("finish-checksum-status"))
    }

    @Test
    fun `the bar's checksum fix has written the draft when the click returns, leaving no time for a map write`() {
        val hold = AtomicBoolean(false)
        val held = ConcurrentLinkedQueue<Runnable>()
        val io = object : CoroutineDispatcher() {
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                if (hold.get()) held.add(block) else block.run()
            }
        }
        val dispatchers = object : DispatcherProvider {
            override val main: CoroutineDispatcher = Dispatchers.Unconfined
            override val io: CoroutineDispatcher = io
            override val default: CoroutineDispatcher = Dispatchers.Default
        }
        val gated = TestCarFixture(dispatchers = dispatchers)
        try {
            val stock = File(gated.root, "stock.bin")
            File("example/me7/bin/8D0907551M-0002.bin").copyTo(stock)
            gated.openCar(family = EcuPlatform.ME7, bin = stock, carName = "me7-fix", openDraft = true)
            val draftBin = (gated.drafts.resolveWriteTarget() as WriteTarget.ToDraft).draft.binFile
            draftBin.writeBytes(draftBin.readBytes().also { it[0x14500] = (it[0x14500].toInt() xor 0x33).toByte() })
            assertFalse(Me7Checksum.verifyFile(draftBin).allValid)

            runComposeUiTest {
                setContent { gated.ProvideKoin { DraftBanner() } }
                awaitTag("draft-checksum-fix")
                hold.set(true)
                onNodeWithTag("draft-checksum-fix").performClick()
                waitForIdle()

                assertTrue(Me7Checksum.verifyFile(draftBin).allValid, "the fix must not still be pending")
                hold.set(false)
                while (true) (held.poll() ?: break).run()
            }
        } finally {
            gated.close()
        }
    }

    @Test
    fun `ME7 draft shows valid checksum status, detects corruption, and fixes via banner and finish dialog`() = runComposeUiTest {
        val stockMe7 = File("example/me7/bin/8D0907551M-0002.bin")
        assertTrue(stockMe7.isFile, "Missing ME7 stock fixture")
        fixture.openCar(family = EcuPlatform.ME7, bin = stockMe7, carName = "me7-s4", openDraft = true)
        val draftBin = (fixture.drafts.resolveWriteTarget() as WriteTarget.ToDraft).draft.binFile

        setContent { fixture.ProvideKoin { DraftBanner() } }
        awaitTag("draft-banner")
        awaitTag("draft-checksum-status")
        assertEquals("Checksums OK", collectedText("draft-checksum-status"))
        assertFalse(onAllNodesWithTagExists("draft-checksum-fix"))

        // Finish dialog confirms 73/73 valid
        onNodeWithText("Finish Rev. 1").performClick()
        awaitTag("finish-checksum-status")
        onNodeWithTag("finish-checksum-status").assertTextContains("ME7 checksums valid (73/73", substring = true)
        assertFalse(onAllNodesWithTagExists("finish-checksum-fix"))
        onNodeWithText("Cancel").performClick()
        awaitTag("finish-checksum-status", present = false)

        // Corrupt a calibration byte externally & open a fresh session to observe bad checksums in the banner
        val mutated = draftBin.readBytes().also { it[0x14500] = (it[0x14500].toInt() xor 0x33).toByte() }
        draftBin.writeBytes(mutated)
        assertFalse(Me7Checksum.verifyFile(draftBin).allValid)
        fixture.openCar(family = EcuPlatform.ME7, bin = draftBin, carName = "me7-bad", openDraft = true)
        val badDraftBin = (fixture.drafts.resolveWriteTarget() as WriteTarget.ToDraft).draft.binFile
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTagExists("draft-checksum-fix") }
        assertEquals("2 of 73 checksums to fix", collectedText("draft-checksum-status"))

        // Fix via FinishDraftDialog button, then Cancel and verify banner updates to Checksums OK!
        onNodeWithText("Finish Rev. 1").performClick()
        awaitTag("finish-checksum-fix")
        onNodeWithTag("finish-checksum-status").assertTextContains("ME7 checksums invalid (2/73", substring = true)
        onNodeWithTag("finish-checksum-fix").performClick()
        awaitTag("finish-checksum-fix", present = false)
        onNodeWithTag("finish-checksum-status").assertTextContains("ME7 checksums valid (73/73", substring = true)
        assertTrue(Me7Checksum.verifyFile(badDraftBin).allValid)
        onNodeWithText("Cancel").performClick()
        awaitTag("finish-checksum-status", present = false)
        waitUntil(timeoutMillis = 5_000) { collectedText("draft-checksum-status") == "Checksums OK" }
        assertFalse(onAllNodesWithTagExists("draft-checksum-fix"))

        // Also test direct 1-click Fix link in the banner itself
        val badBin2 = File(root, "me7-bad2.bin").also { it.writeBytes(mutated) }
        fixture.openCar(family = EcuPlatform.ME7, bin = badBin2, carName = "me7-bad2", openDraft = true)
        val badDraftBin2 = (fixture.drafts.resolveWriteTarget() as WriteTarget.ToDraft).draft.binFile
        awaitTag("draft-checksum-fix")
        onNodeWithTag("draft-checksum-fix").performClick()
        awaitTag("draft-checksum-fix", present = false)
        waitUntil(timeoutMillis = 5_000) { collectedText("draft-checksum-status") == "Checksums OK" }
        assertTrue(Me7Checksum.verifyFile(badDraftBin2).allValid)
    }

    @Test
    fun `RSA-signed ME7 draft shows manual checksum warning in banner and finish dialog without Fix button`() = runComposeUiTest {
        val stockMe7 = File("example/me7/bin/8D0907551M-0002.bin")
        val rsaBytes = stockMe7.readBytes().also { b ->
            for (i in 0x1F800 until 0x1F880) b[i] = ((i * 37) and 0x7F).toByte()
        }
        val rsaFile = File(root, "rsa-me7.bin").also { it.writeBytes(rsaBytes) }
        fixture.openCar(family = EcuPlatform.ME7, bin = rsaFile, carName = "me7-rsa", openDraft = true)

        setContent { fixture.ProvideKoin { DraftBanner() } }
        awaitTag("draft-checksum-status")
        assertEquals("Checksums not updated · run ME7Sum before flashing", collectedText("draft-checksum-status"))
        assertFalse(onAllNodesWithTagExists("draft-checksum-fix"))

        onNodeWithText("Finish Rev. 1").performClick()
        awaitTag("finish-checksum-status")
        onNodeWithTag("finish-checksum-status").assertTextContains("ME7 checksums NOT auto-updated", substring = true)
        onNodeWithTag("finish-checksum-status").assertTextContains("RSA", substring = true)
        assertFalse(onAllNodesWithTagExists("finish-checksum-fix"))
    }

    @Test
    fun `an unreadable monitoring block is named in the bar and finish dialog, not OK`() {
        // Stock holds 0x00824000 at 0x14224, the first start of its Multipoint #1 table.
        val bin = File(root, "monitoring.bin").apply {
            writeBytes(File("example/me7/bin/8D0907551M-0002.bin").readBytes().also { it[0x14224] = 0x02 })
        }
        fixture.openCar(family = EcuPlatform.ME7, bin = bin, carName = "me7-monitoring", openDraft = true)
        val draftBin = (fixture.drafts.resolveWriteTarget() as WriteTarget.ToDraft).draft.binFile
        val sentence = "Monitoring block unreadable · checksum skipped"

        for (dark in listOf(true, false)) {
            draftBin.writeBytes(bin.readBytes())
            runDesktopComposeUiTest(width = 867, height = 480) {
                setContent { MxTTheme(darkTheme = dark) { fixture.ProvideKoin { DraftBanner(onViewRevision = {}) } } }
                val theme = if (dark) "dark" else "light"

                // The changed word also fails one full-ROM block, which Fix can repair.
                awaitTag("draft-checksum-fix")
                assertEquals("1 of 71 checksums to fix", collectedText("draft-checksum-status"))
                onNodeWithTag("draft-checksum-fix").performClick()
                awaitTag("draft-checksum-fix", present = false)
                awaitText("draft-checksum-status", sentence)
                assertTrue(Me7Checksum.verifyFile(draftBin).allValid)
                assertBarFits("monitoring, $theme", 867, 120f, openBarTags - "draft-context-def")
                capture("draft-monitoring-bar-867-$theme")

                onNodeWithText("Finish Rev. 1").performClick()
                awaitTag("finish-checksum-status")
                onNodeWithTag("finish-checksum-status")
                    .assertTextContains("monitoring block unreadable, checksum skipped", substring = true, ignoreCase = true)
                assertFalse(onAllNodesWithTagExists("finish-checksum-fix"))
                val layouts = mutableListOf<TextLayoutResult>()
                onNodeWithTag("finish-checksum-status")
                    .performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
                // tq-warn of the design tokens, not the green of a file that is all valid.
                assertEquals(if (dark) Color(0xFFF9B925) else Color(0xFF7A5000), layouts.single().layoutInput.style.color, theme)
                assertDrawnWhole("finish-checksum-status", "monitoring finish, $theme")
                capture("draft-monitoring-finish-867-$theme")
            }
        }
    }

    /** The text of every label under [tag] is drawn in full: nothing clipped or ellipsized. */
    private fun ComposeUiTest.assertDrawnWhole(tag: String, state: String, expectedLineCount: Int? = null) {
        val layouts = mutableListOf<TextLayoutResult>()
        fun walk(n: SemanticsNode) {
            n.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
            n.children.forEach(::walk)
        }
        val node = onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode()
        runOnIdle { walk(node) }
        assertTrue(layouts.isNotEmpty(), "$state: $tag has no text")
        layouts.forEach { layout ->
            val paragraph = layout.multiParagraph
            val cut = paragraph.didExceedMaxLines ||
                (0 until layout.lineCount).any { layout.isLineEllipsized(it) } ||
                (layout.lineCount == 1 && paragraph.maxIntrinsicWidth > layout.size.width + 1f) ||
                paragraph.height > layout.size.height + 1f
            assertFalse(
                cut,
                "$state: $tag cuts off \"${layout.layoutInput.text}\" (needs ${paragraph.maxIntrinsicWidth} px, " +
                    "has ${layout.size.width})",
            )
            expectedLineCount?.let { assertEquals(it, layout.lineCount, "$state: $tag line count") }
        }
    }

    private fun ComposeUiTest.capture(name: String) {
        val folder = System.getenv("MXT_SCREENSHOT_DIR")?.let(::File) ?: return
        folder.mkdirs()
        onAllNodes(isRoot()).fetchSemanticsNodes().indices.forEach { index ->
            val image = onAllNodes(isRoot())[index].captureToImage().toAwtImage()
            javax.imageio.ImageIO.write(image, "png", File(folder, "$name-$index.png"))
        }
    }

    private fun ComposeUiTest.boundsOf(tag: String) =
        onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot

    private fun ComposeUiTest.widthOf(tag: String): Float = boundsOf(tag).width

    /** Every one of [tags] that is shown is inside the bar, apart from the others and drawn in full. */
    private fun ComposeUiTest.assertBarFits(
        state: String,
        barWidth: Int,
        definitionAtLeast: Float,
        tags: List<String>,
        textFitExceptions: Set<String> = emptySet(),
    ) {
        val shown = tags.filter { onAllNodesWithTagExists(it) }
        val boxes = shown.map { it to onNodeWithTag(it, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot }
        boxes.forEachIndexed { i, (tag, rect) ->
            assertTrue(rect.width > 1f && rect.height > 1f, "$state: $tag collapsed to $rect")
            assertTrue(rect.left >= 0f && rect.right <= barWidth + 0.5f, "$state: $tag leaves the $barWidth px bar: $rect")
            boxes.drop(i + 1).forEach { (other, otherRect) ->
                assertFalse(rect.overlaps(otherRect), "$state: $tag ($rect) overlaps $other ($otherRect)")
            }
        }
        if ("draft-context-def" in tags) {
            val width = widthOf("draft-context-def")
            assertTrue(width >= definitionAtLeast, "$state: the definition has only $width px")
        }
        shown.filterNot { it == "draft-context-def" || it in textFitExceptions }.forEach { assertDrawnWhole(it, state) }
    }

    private val openBarTags = listOf(
        "draft-banner-summary",
        "draft-context-bin",
        "draft-discard",
        "draft-context-def",
        "draft-checksum-status",
        "draft-checksum-fix",
        "draft-error",
        "export-status",
        "draft-export",
        "draft-finish",
    )

    /** A 1100 px window leaves the bar 867 px beside the rail and its divider. */
    @Test
    fun `beside the rail at 1100 px the open draft bar keeps every control and message whole`() {
        val stockMe7 = File("example/me7/bin/8D0907551M-0002.bin")
        val longXdf = File(root, "8D0907551M-20170411-16bit-kfzw-extra-long-definition-name.xdf").apply {
            File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(this, overwrite = true)
        }
        val variant: (String, (ByteArray) -> Unit) -> File = { name, change ->
            File(root, "$name.bin").apply { writeBytes(stockMe7.readBytes().also(change)) }
        }
        val variants = listOf(
            "checksums OK" to variant("ok") {},
            "checksums to fix" to variant("bad") { it[0x14500] = (it[0x14500].toInt() xor 0x33).toByte() },
            "RSA" to variant("rsa") { b -> for (i in 0x1F800 until 0x1F880) b[i] = ((i * 37) and 0x7F).toByte() },
        )

        variants.forEachIndexed { index, (kind, userBin) ->
            fixture.openCar(family = EcuPlatform.ME7, bin = userBin, xdf = longXdf, carName = "s4-$index", openDraft = true)
            var exportWidth = 0f
            var finishWidth = 0f
            runDesktopComposeUiTest(width = 1600, height = 160) {
                setContent { MxTTheme { fixture.ProvideKoin { DraftBanner(onViewRevision = {}) } } }
                awaitTag("draft-checksum-status")
                exportWidth = widthOf("draft-export")
                finishWidth = widthOf("draft-finish")
            }

            for (dark in listOf(true, false)) {
                val chooser = FakeFileChooser(saveAnswers = listOf(File(root, "out-$index-$dark.bin"), userBin))
                runDesktopComposeUiTest(width = 867, height = 160) {
                    setContent {
                        MxTTheme(darkTheme = dark) {
                            CompositionLocalProvider(LocalFileChooser provides chooser) {
                                fixture.ProvideKoin { DraftBanner(onViewRevision = {}) }
                            }
                        }
                    }
                    awaitTag("draft-checksum-status")
                    assertTrue(onAllNodesWithTagExists("draft-discard"))
                    val check = { step: String ->
                        val state = "$kind, $step, dark=$dark"
                        assertBarFits(state, 867, definitionAtLeast = 120f, openBarTags)
                        val definition = onNodeWithTag("draft-context-def").fetchSemanticsNode().boundsInRoot
                        val finish = onNodeWithTag("draft-finish").fetchSemanticsNode().boundsInRoot
                        assertEquals(finish.center.y, definition.center.y, 1f, "$state: the picker fits on the controls' line")
                        assertEquals(exportWidth, widthOf("draft-export"), "$state: Export…")
                        assertEquals(finishWidth, widthOf("draft-finish"), "$state: Finish")
                        val checksum = boundsOf("draft-checksum-status")
                        assertTrue(checksum.bottom > finish.top && checksum.top < finish.bottom, "$state: checksum on the controls' line")
                    }
                    check("no message")

                    onNodeWithTag("draft-export").performClick()
                    awaitTag("export-status")
                    assertTrue(collectedText("export-status").startsWith("Exported Rev. 1"), collectedText("export-status"))
                    check("after an export")

                    onNodeWithTag("draft-export").performClick()
                    waitUntil(timeoutMillis = 5_000) { "your own files" in collectedText("export-status") }
                    check("after a refused export")
                }
            }
        }
    }

    @Test
    fun `manual checksum sentence moves below full width actions at 150 percent`() {
        val bin = File(root, "signed.bin").apply {
            writeBytes(File("example/me7/bin/8D0907551M-0002.bin").readBytes().also { bytes ->
                for (i in 0x1F800 until 0x1F880) bytes[i] = ((i * 37) and 0x7F).toByte()
            })
        }
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
            .copyTo(File(root, "8D0907551M-20170411-16bit-kfzw-extra-long-definition-name.xdf"))
        fixture.openCar(family = EcuPlatform.ME7, bin = bin, xdf = xdf, openDraft = true)
        val warning = "Checksums not updated · run ME7Sum before flashing"
        for (dark in listOf(true, false)) {
            fun ComposeUiTest.showBar(scale: Float) {
                setContent {
                    CompositionLocalProvider(LocalDensity provides Density(1f, fontScale = scale)) {
                        MxTTheme(darkTheme = dark) { fixture.ProvideKoin { DraftBanner(onViewRevision = {}) } }
                    }
                }
                awaitText("draft-checksum-status", warning)
            }

            var exportWidth = 0f
            var finishWidth = 0f
            runDesktopComposeUiTest(width = 1600, height = 160) {
                showBar(1.5f)
                assertDrawnWhole("draft-export", "wide")
                assertDrawnWhole("draft-finish", "wide")
                val wideChecksum = boundsOf("draft-checksum-status")
                val wideFinish = boundsOf("draft-finish")
                assertTrue(wideChecksum.bottom > wideFinish.top && wideChecksum.top < wideFinish.bottom)
                exportWidth = widthOf("draft-export")
                finishWidth = widthOf("draft-finish")
            }

            runDesktopComposeUiTest(width = 867, height = 180) {
                showBar(1.5f)
                val state = "manual checksum, 150% text, dark=$dark"
                assertDrawnWhole("draft-checksum-status", state, expectedLineCount = 1)
                assertDrawnWhole("draft-finish", state)
                onNodeWithText("Finish Rev. 1").assertExists()
                assertBarFits(state, 867, 180f, openBarTags)
                val discard = boundsOf("draft-discard")
                val export = boundsOf("draft-export")
                val finish = boundsOf("draft-finish")
                assertEquals(exportWidth, export.width, "$state: Export…")
                assertEquals(finishWidth, finish.width, "$state: Finish")
                assertTrue(discard.right < export.left && export.right < finish.left, "$state: action order")
                assertEquals(finish.center.y, export.center.y, 1f, "$state: Export on the controls' line")
                assertEquals(finish.center.y, discard.center.y, 1f, "$state: Discard on the controls' line")
                assertTrue(boundsOf("draft-checksum-status").top >= finish.bottom, "$state: warning below the controls")
                capture("draft-manual-checksum-1100-150-${if (dark) "dark" else "light"}")
            }

            runDesktopComposeUiTest(width = 867, height = 160) {
                showBar(1f)
                capture("draft-manual-checksum-1100-100-${if (dark) "dark" else "light"}")
            }
        }
    }

    @Test
    fun `definition prefix stays visible at text size 150 percent beside the rail`() {
        val name = "8D0907551M-20170411-16bit-kfzw-extra-long-definition-name.xdf"
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(root, name))
        val stock = File("example/me7/bin/8D0907551M-0002.bin")
        val variants = listOf(
            "stock" to stock.readBytes(),
            "bad-checksums" to stock.readBytes().also { it[0x14500] = (it[0x14500].toInt() xor 0x33).toByte() },
            "signed" to stock.readBytes().also { bytes ->
                for (i in 0x1F800 until 0x1F880) bytes[i] = ((i * 37) and 0x7F).toByte()
            },
        )

        val check = { state: String, required: List<String> ->
            for (dark in listOf(true, false)) {
                runDesktopComposeUiTest(width = 867, height = 180) {
                    setContent {
                        CompositionLocalProvider(LocalDensity provides Density(1f, fontScale = 1.5f)) {
                            MxTTheme(darkTheme = dark) {
                                fixture.ProvideKoin { DraftBanner(onViewRevision = {}) }
                            }
                        }
                    }
                    required.forEach { awaitTag(it) }
                    assertBarFits("$state, 150% text, dark=$dark", 867, 120f, required)
                    assertDefinitionPrefix(name)
                    capture("draft-bar-150-$state-${if (dark) "dark" else "light"}")
                    if ("draft-checksum-fix" in required) {
                        val status = boundsOf("draft-checksum-status")
                        val fix = boundsOf("draft-checksum-fix")
                        assertEquals(status.center.y, fix.center.y, 1f, "Fix shares the checksum sentence's line")
                        assertTrue(fix.left > status.right, "Fix follows the checksum sentence")
                    }
                    if ("draft-finish" in required) {
                        onNodeWithTag("draft-finish").performClick()
                        awaitTag("draft-finish-name")
                    }
                    if ("draft-create" in required && !dark) {
                        onNodeWithTag("draft-create").performClick()
                        awaitTag("draft-banner")
                    }
                }
            }
        }
        // The file name makes room for Discard in a draft without a write.
        val draftControls = openBarTags - listOf("draft-context-bin", "draft-checksum-fix", "draft-error", "export-status")
        for ((kind, bytes) in variants) {
            val bin = File(root, "$kind.bin").apply { writeBytes(bytes) }
            val opened = fixture.openCar(family = EcuPlatform.ME7, bin = bin, xdf = xdf, carName = kind, openDraft = true)
            check(kind, if (kind == "bad-checksums") draftControls + "draft-checksum-fix" else draftControls)
            if (kind == "signed") {
                val signed = DraftCar(opened.car.id, fixture.store.carDir(opened.car.id))
                fixture.drafts.finish(signed, "First tune")
                val readOnly = listOf("draft-bar-state", "draft-context-bin", "draft-context-def")
                // The light run presses Create draft, so Rev. 2 is left to continue from Rev. 1.
                check("finished", readOnly + "draft-create")
                fixture.controller.openRevision(1)
                check("draft-left", readOnly + listOf("draft-continue", "draft-bar-reason"))
            }
        }
    }

    @Test
    fun `beside the rail at 1100 px the read-only bar keeps every control and reason whole`() {
        val xdf = File(root, "8D0907551M-20170411-16bit-kfzw.xdf").apply { writeText("<XDFFORMAT/>") }
        fixture.controller.addDefinition(car.id, CarDefinitions(xdf = xdf.absolutePath))
        fixture.controller.selectActiveDefinition(fixture.openCar!!.definitionLibrary.single().id)
        val tags = listOf(
            "draft-bar-state",
            "draft-context-bin",
            "draft-context-def",
            "draft-bar-reason",
            "draft-create",
            "draft-continue",
            "draft-discard-lost",
        )
        fun check(state: String, expected: String) {
            for (dark in listOf(true, false)) runDesktopComposeUiTest(width = 867, height = 160) {
                setContent { MxTTheme(darkTheme = dark) { fixture.ProvideKoin { DraftBanner() } } }
                awaitTag(expected)
                val at = "$state, dark=$dark"
                assertBarFits(at, 867, definitionAtLeast = 80f, tags.filter { it != "draft-context-def" || onAllNodesWithTagExists(it) })
                val line = boundsOf("draft-bar-state").center.y
                tags.filter { it != "draft-bar-reason" && onAllNodesWithTagExists(it) }.forEach {
                    assertEquals(line, boundsOf(it).center.y, 1f, "$at: $it on the one line of controls")
                }
                capture("draft-bar-100-${state.replace(' ', '-')}-${if (dark) "dark" else "light"}")
            }
        }

        check("no draft", "draft-create")

        fixture.drafts.create(car)
        fixture.controller.openRevision(0)
        check("a draft left to continue", "draft-continue")

        val draftBin = File(File(car.dir, "draft"), "R1.bin")
        draftBin.setWritable(true)
        assertTrue(draftBin.delete())
        check("an unreadable draft", "draft-discard-lost")
    }

    @Test
    fun `changed maps are named and discard asks before returning to stock`() {
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(root, "551m.bin"))
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(root, "551m.xdf"))
        val opened = fixture.openCar(family = EcuPlatform.ME7, bin = bin, xdf = xdf, openDraft = true)
        val draft = requireNotNull(opened.draft)
        val stock = requireNotNull(opened.r0Bin)
        val before = stock.readBytes()
        fun write(name: String, unit: String, value: Double) {
            val definition = fixture.defs.first { it.tableName == name && it.zAxis.unit == unit }
            assertEquals(BinWriteOutcome.Success, fixture.binWriter.writeToDraft(
                definition, Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(value)))
            ))
        }

        runDesktopComposeUiTest(width = 1207, height = 280) {
            setContent { MxTTheme { fixture.ProvideKoin { DraftBanner() } } }
            awaitTag("draft-discard")
            assertFalse(onAllNodesWithTagExists("draft-changes"))
            write("KRKTE", "ms/%", 0.0666)
            awaitText("draft-changes", "1 change")
            onNodeWithTag("draft-changes").performClick()
            onNodeWithText("KRKTE").assertExists()
            onNodeWithTag("draft-discard").performClick()
            onNodeWithText("1 change is removed. Rev. 0 stays.").assertExists()
            onNodeWithTag("draft-discard-cancel").performClick()
            assertTrue(draft.binFile.isFile)
        }

        write("TEMIN", "ms", 0.8)
        for (width in listOf(1440, 1100)) for (dark in listOf(true, false)) {
            runDesktopComposeUiTest(width = width - 233, height = 280) {
                setContent { MxTTheme(darkTheme = dark) { fixture.ProvideKoin { DraftBanner() } } }
                awaitText("draft-changes", "2 changes")
                assertBarFits(
                    "changed draft, width $width, dark $dark", width - 233, definitionAtLeast = 0f,
                    tags = listOf("draft-changes", "draft-context-bin", "draft-export", "draft-finish"),
                )
                val state = "${width}-${if (dark) "dark" else "light"}"
                capture("draft-bar-$state")
                onNodeWithTag("draft-changes").performClick()
                onNodeWithText("KRKTE").assertExists()
                onNodeWithText("TEMIN").assertExists()
                capture("draft-changes-$state")
                onNodeWithTag("draft-discard").performClick()
                onNodeWithText("Discard Rev. 1?").assertExists()
                onNodeWithText("2 changes are removed. Rev. 0 stays.").assertExists()
                capture("draft-discard-$state")
                if (width == 1100 && !dark) {
                    onNodeWithTag("draft-discard-confirm").performClick()
                    awaitTag("draft-bar")
                    assertFalse(draft.binFile.exists())
                    assertContentEquals(before, stock.readBytes())
                    assertEquals(stock, fixture.controller.openBinFlow.value)
                } else {
                    onNodeWithTag("draft-discard-cancel").performClick()
                }
            }
        }
    }

    /** Rev. 1 finished from stock with one byte changed, then an open draft of Rev. 2 that [change] was made to. */
    private fun openSecondDraft(change: (ByteArray) -> Unit): Pair<File, List<File>> {
        val first = fixture.drafts.create(car)
        first.binFile.writeBytes(first.binFile.readBytes().also { it[3] = 0x55 })
        fixture.drafts.finish(car, "First")
        val second = fixture.drafts.create(car)
        second.binFile.writeBytes(second.binFile.readBytes().also(change))
        return second.binFile to listOf(0, 1).map { fixture.store.revisionBin(car.id, it) }
    }

    private fun ComposeUiTest.discardFromTheBar(sentence: String) {
        setContent { MxTTheme { fixture.ProvideKoin { DraftBanner() } } }
        awaitTag("draft-discard")
        onNodeWithTag("draft-discard").performClick()
        awaitTag("draft-discard-confirm")
        onNodeWithText("Discard Rev. 2?").assertExists()
        onNodeWithText(sentence).assertExists()
        onNodeWithTag("draft-discard-confirm").performClick()
        awaitTag("draft-bar")
    }

    @Test
    fun `a new draft without a write can be discarded and every finished revision keeps its bytes`() = runComposeUiTest {
        val (draftBin, finished) = openSecondDraft {}
        val before = finished.map { it.readBytes() }

        discardFromTheBar("Rev. 1 stays.")

        assertFalse(draftBin.exists())
        assertEquals(DraftState.None, fixture.drafts.stateOf(car))
        finished.zip(before).forEach { (file, bytes) -> assertContentEquals(bytes, file.readBytes()) }
    }

    @Test
    fun `a draft whose changed bytes no definition names can be discarded and is not called unchanged`() = runComposeUiTest {
        val (draftBin, finished) = openSecondDraft { it[9] = 0x66 }
        val before = finished.map { it.readBytes() }

        discardFromTheBar("Its changes are removed. Rev. 1 stays.")

        assertFalse(draftBin.exists())
        assertEquals(DraftState.None, fixture.drafts.stateOf(car))
        finished.zip(before).forEach { (file, bytes) -> assertContentEquals(bytes, file.readBytes()) }
    }

    @Test
    fun `Finish stays enabled when the draft's definition changes while its name is asked`() {
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(root, "551m.xdf"))
        val other = File("example/me7/kp/8D0907551M-20190711.kp").copyTo(File(root, "551m.kp"))
        val bin = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(root, "551m.bin"))
        val opened = fixture.openCar(family = EcuPlatform.ME7, bin = bin, xdf = xdf, openDraft = true)
        val draftCar = requireNotNull(opened.draftCar)
        val definition = fixture.controller.addDefinition(opened.car.id, CarDefinitions(kp = other.absolutePath))

        runComposeUiTest {
            setContent {
                MxTTheme { fixture.ProvideKoin { FinishDraftDialog(draftCar, onFinished = {}, onDismiss = {}) } }
            }
            awaitTag("finish-checksum-status")
            onNodeWithTag("draft-finish-name").performTextInput("Named")
            onNodeWithTag("draft-finish-confirm").assertIsEnabled()

            fixture.controller.useDefinition(definition.id)
            assertEquals(definition.id, fixture.drafts.draftOf(draftCar)?.definitionId)
            waitForIdle()
            awaitTag("finish-checksum-status")
            onNodeWithTag("draft-finish-confirm").assertIsEnabled()
        }
    }

    @Test
    fun `a definition picked in the bar before the first draft is the one the draft opens with`() = runComposeUiTest {
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf")
        val kp = File(root, "added-damos.kp").apply { File("example/me7/kp/8D0907551M-20190711.kp").copyTo(this) }
        val userBin = File(root, "new-car.bin").apply { File("example/me7/bin/8D0907551M-0002.bin").copyTo(this) }
        // As New car leaves it: the open BIN is still the picked file, not Rev. 0's copy.
        val carId = fixture.openCar(family = EcuPlatform.ME7, bin = userBin, xdf = xdf, carName = "new").car.id
        setContent {
            CompositionLocalProvider(LocalFileChooser provides FakeFileChooser(openAnswers = listOf(kp))) {
                fixture.ProvideKoin { DraftBanner() }
            }
        }
        awaitTag("draft-create")
        onNodeWithTag("draft-context-def").performClick()
        awaitTag("draft-def-add")
        onNodeWithTag("draft-def-add").performClick()
        waitForIdle()
        onNodeWithTag("draft-create").performClick()
        awaitTag("draft-banner")

        val car = fixture.controller.cars.value.first { it.id == carId }
        assertEquals(CarDefinitions(kp = kp.absolutePath).normalized(), car.definitions.normalized())
    }

    @Test
    fun `issue 272 - create draft runs on io dispatcher, disables button while in flight, and completes cleanly if disposed`() {
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        val executor = Executors.newSingleThreadExecutor()
        val gatedIo = object : CoroutineDispatcher() {
            private val delegate = executor.asCoroutineDispatcher()
            override fun dispatch(context: kotlin.coroutines.CoroutineContext, block: Runnable) {
                delegate.dispatch(context, Runnable {
                    started.countDown()
                    release.await(10, TimeUnit.SECONDS)
                    block.run()
                })
            }
        }
        val gatedDispatchers = object : DispatcherProvider {
            override val main: CoroutineDispatcher = Dispatchers.Unconfined
            override val io: CoroutineDispatcher = gatedIo
            override val default: CoroutineDispatcher = Dispatchers.Default
        }
        val gatedFixture = TestCarFixture(dispatchers = gatedDispatchers)
        try {
            val stockBytes = ByteArray(128) { (it * 5).toByte() }
            val stock = File(gatedFixture.root, "stock.bin").apply { writeBytes(stockBytes) }
            val opened = gatedFixture.openCar(
                family = EcuPlatform.MED17,
                bin = stock,
                carName = "async-car",
                openDraft = false,
                awaitParse = false,
            )
            val draftCar = DraftCar(opened.car.id, gatedFixture.store.carDir(opened.car.id))
            gatedFixture.controller.openRevision(0)

            var showBanner by mutableStateOf(true)
            runComposeUiTest {
                setContent {
                    if (showBanner) {
                        gatedFixture.ProvideKoin { DraftBanner() }
                    }
                }
                awaitTag("draft-create")
                onNodeWithTag("draft-create").performClick()
                assertTrue(started.await(5, TimeUnit.SECONDS), "draft creation must be dispatched to dispatchers.io")
                waitForIdle()
                onNodeWithTag("draft-create").assertIsNotEnabled()

                // Dispose the composable mid-copy, then release the IO gate: NonCancellable finishes atomically.
                showBanner = false
                waitForIdle()
                release.countDown()

                // The draft reads as open before the copy's last step, pointing the car at it, has run.
                waitUntil(timeoutMillis = 30_000) {
                    gatedFixture.drafts.stateOf(draftCar) is DraftState.Open &&
                        gatedFixture.store.cars.value.first { it.id == draftCar.id }.workingBin?.endsWith("R1.bin") == true
                }
            }

            val draft = assertIs<DraftState.Open>(gatedFixture.drafts.stateOf(draftCar)).draft
            assertEquals(1, draft.number)
            assertContentEquals(stockBytes, draft.binFile.readBytes())
            assertEquals(
                draft.binFile.canonicalFile,
                gatedFixture.store.cars.value.first { it.id == draftCar.id }.workingBin?.let(::File)?.canonicalFile,
            )
        } finally {
            release.countDown()
            gatedFixture.close()
            executor.shutdownNow()
        }
    }

    @Test
    fun `Finish is disabled until the checksum result can be shown`() {
        val gate = WorkGate()
        TestCarFixture(dispatchers = GatedDispatchers(gate, gateDefault = false)).use { checkedFixture ->
            val source = File(checkedFixture.root, "stock.bin").apply { writeBytes(ByteArray(64)) }
            val opened = checkedFixture.openCar(family = EcuPlatform.ME7, bin = source, openDraft = true)
            val draftCar = requireNotNull(opened.draftCar)
            try {
                gate.hold()
                runComposeUiTest {
                    setContent {
                        MxTTheme {
                            checkedFixture.ProvideKoin {
                                FinishDraftDialog(draftCar, onFinished = {}, onDismiss = {})
                            }
                        }
                    }
                    awaitTag("draft-finish-name")
                    onNodeWithTag("draft-finish-name").performTextInput("Verified revision")
                    onNodeWithTag("draft-finish-confirm").assertIsNotEnabled()
                    assertFalse(onAllNodesWithTagExists("finish-checksum-status"))
                    assertTrue(gate.heldCount > 0)
                    gate.release()
                    awaitTag("finish-checksum-status")
                    onNodeWithTag("draft-finish-confirm").assertIsEnabled()
                }
            } finally {
                gate.release()
            }
        }
    }

    @Test
    fun `a car with no BIN shows no draft refusal, having no revision to draft from`() = runComposeUiTest {
        val noBin = fixture.controller.createCarWithoutBin(
            customerId = fixture.openCar!!.customerId,
            name = "Log only car",
            family = EcuPlatform.ME7,
            workingBin = null,
            definitions = CarDefinitions(),
            profileName = Car.NO_PROFILE,
            partNumber = null,
        )
        fixture.controller.openCar(noBin.id)
        setContent { fixture.ProvideKoin { DraftBanner() } }
        awaitTag("draft-bar")
        assertFalse(onAllNodesWithTagExists("draft-bar-reason"), "there is no Rev. 0 to create a draft from")
        assertFalse(onAllNodesWithTagExists("draft-create"))
    }

    @Test
    fun `the refusal for a draft whose BIN is gone is shown whole beside a narrow window's rail`() =
        // 1100 px less the 233 dp rail.
        runDesktopComposeUiTest(width = 867, height = 200) {
            val xdf = File(root, "8D0907551M-20170411-16bit-kfzw.xdf").apply { writeText("<XDFFORMAT/>") }
            fixture.controller.addDefinition(car.id, CarDefinitions(xdf = xdf.absolutePath))
            fixture.controller.selectActiveDefinition(fixture.openCar!!.definitionLibrary.single().id)
            fixture.drafts.create(car)
            val draftBin = File(File(car.dir, "draft"), "R1.bin")
            draftBin.setWritable(true)
            assertTrue(draftBin.delete())
            fixture.controller.openRevision(0)

            setContent { MxTTheme { fixture.ProvideKoin { DraftBanner() } } }
            awaitTag("draft-bar")
            onNodeWithTag("draft-bar-reason").assertTextContains("its BIN is missing", substring = true)
            val layouts = mutableListOf<TextLayoutResult>()
            onNodeWithTag("draft-bar-reason").performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
            val layout = layouts.single()
            assertTrue(
                layout.multiParagraph.maxIntrinsicWidth <= layout.size.width + 1f,
                "the whole refusal is readable: it needs ${layout.multiParagraph.maxIntrinsicWidth} px and has ${layout.size.width}",
            )
        }

    @Test
    fun `full-flash MED17 draft shows checksum status and fixes preserving parent CVN in both banner and FinishDraftDialog while DS1 slice hides it`() = runComposeUiTest {
        val fullFlashBytes = domain.model.med17.Med17ChecksumTest.buildSyntheticFullFlashMed17()
        val stockCvn = domain.model.med17.Med17ChecksumTest().zipCrc32CvnOracle(
            fullFlashBytes,
            listOf(0x020000 to 0x0FFF6F, 0x180000 to 0x1FBF6F),
        )

        // 1. ~508 KB DS1 calibration slice must continue hiding the checksum status pill
        val ds1SliceFile = File(root, "ds1-slice.bin").also {
            it.writeBytes(fullFlashBytes.copyOfRange(0x180000, 0x1FC000))
        }
        fixture.openCar(family = EcuPlatform.MED17, bin = ds1SliceFile, carName = "rs3-ds1", openDraft = true)
        setContent { fixture.ProvideKoin { DraftBanner() } }
        awaitTag("draft-banner")
        assertFalse(onAllNodesWithTagExists("draft-checksum-status"))

        // 2. Full-flash MED17 image shows Checksums OK
        val fullFile = File(root, "s6-4mb.bin").also { it.writeBytes(fullFlashBytes) }
        fixture.openCar(family = EcuPlatform.MED17, bin = fullFile, carName = "s6-oem", openDraft = true)
        awaitTag("draft-checksum-status")
        assertEquals("Checksums OK", collectedText("draft-checksum-status"))

        // 3. Corrupt Dataset #0, fix via banner Fix link, and verify independent CRC32 CVN + BinWriteGateway commitCount
        val draftBin = (fixture.drafts.resolveWriteTarget() as WriteTarget.ToDraft).draft.binFile
        val commitsBeforeBannerFix = fixture.binWriter.commitCount.value
        draftBin.writeBytes(draftBin.readBytes().also { it[0x1A5000] = (it[0x1A5000].toInt() xor 0x55).toByte() })
        fixture.controller.openRevision(0)
        awaitTag("draft-continue")
        onNodeWithTag("draft-continue").performClick()
        waitUntil(timeoutMillis = 5_000) { onAllNodesWithTagExists("draft-checksum-fix") }
        onNodeWithTag("draft-checksum-fix").performClick()
        awaitTag("draft-checksum-fix", present = false)
        waitUntil(timeoutMillis = 5_000) { collectedText("draft-checksum-status") == "Checksums OK" }
        assertTrue(fixture.binWriter.commitCount.value > commitsBeforeBannerFix, "Banner Fix must route through BinWriteGateway")
        assertEquals(
            stockCvn,
            domain.model.med17.Med17ChecksumTest().zipCrc32CvnOracle(
                draftBin.readBytes(),
                listOf(0x020000 to 0x0FFF6F, 0x180000 to 0x1FBF6F),
            ),
            "Banner Fix must preserve parent revision Mode 09 CVN",
        )

        // 4. Corrupt Dataset #0 again and open FinishDraftDialog directly while dirty: exercise finishInvalidSentence + finish-checksum-fix
        draftBin.writeBytes(draftBin.readBytes().also { it[0x1A5010] = (it[0x1A5010].toInt() xor 0x33).toByte() })
        onNodeWithText("Finish Rev. 1").performClick()
        awaitTag("finish-checksum-status")
        onNodeWithTag("finish-checksum-status").assertTextContains("MED17 checksums invalid", substring = true)
        awaitTag("finish-checksum-fix")
        onNodeWithTag("finish-checksum-fix").performClick()
        awaitTag("finish-checksum-fix", present = false)
        waitUntil(timeoutMillis = 5_000) {
            collectedText("finish-checksum-status").contains("MED17 checksums valid (12/12 blocks verified · CVN $stockCvn)")
        }
        assertEquals(
            stockCvn,
            domain.model.med17.Med17ChecksumTest().zipCrc32CvnOracle(
                draftBin.readBytes(),
                listOf(0x020000 to 0x0FFF6F, 0x180000 to 0x1FBF6F),
            ),
            "FinishDraftDialog Fix checksums must preserve parent revision Mode 09 CVN",
        )
    }
}

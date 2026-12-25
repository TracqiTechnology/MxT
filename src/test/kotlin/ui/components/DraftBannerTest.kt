package ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.runComposeUiTest
import androidx.compose.ui.test.runDesktopComposeUiTest
import androidx.compose.ui.text.TextLayoutResult
import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.draft.DraftCar
import data.project.draft.DraftState
import data.project.draft.ParentLogs
import data.project.draft.WriteTarget
import domain.model.me7.Me7Checksum
import domain.port.DispatcherProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import support.TestCarFixture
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
    fun `finish needs a name, closes the draft into the next revision and offers mark flashed`() = runComposeUiTest {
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

        onNodeWithText("Mark Rev. 1 flashed").performClick()
        awaitTag("draft-mark-flashed", present = false)
        assertEquals(1, fixture.controller.draftProjects.onTheCar(car.id))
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

        // Finish dialog confirms 68/68 valid
        onNodeWithText("Finish Rev. 1").performClick()
        awaitTag("finish-checksum-status")
        onNodeWithTag("finish-checksum-status").assertTextContains("ME7 checksums valid (68/68", substring = true)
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
        assertEquals("2 of 68 checksums to fix", collectedText("draft-checksum-status"))

        // Fix via FinishDraftDialog button, then Cancel and verify banner updates to Checksums OK!
        onNodeWithText("Finish Rev. 1").performClick()
        awaitTag("finish-checksum-fix")
        onNodeWithTag("finish-checksum-status").assertTextContains("ME7 checksums invalid (2/68", substring = true)
        onNodeWithTag("finish-checksum-fix").performClick()
        awaitTag("finish-checksum-fix", present = false)
        onNodeWithTag("finish-checksum-status").assertTextContains("ME7 checksums valid (68/68", substring = true)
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
    fun `narrow 1100 px draft bar keeps all controls non-overlapping in dark and light themes`() {
        val stockMe7 = File("example/me7/bin/8D0907551M-0002.bin")
        val longXdf = File(root, "8D0907551M-20170411-16bit-kfzw-extra-long-definition-name.xdf").apply {
            File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(this, overwrite = true)
        }
        val badMe7 = File(root, "8D0907551M-bad.bin").apply {
            val bytes = stockMe7.readBytes()
            bytes[0x14500] = (bytes[0x14500].toInt() xor 0x33).toByte()
            writeBytes(bytes)
        }
        fixture.openCar(family = EcuPlatform.ME7, bin = badMe7, xdf = longXdf, carName = "2001 Audi S4", openDraft = true)

        for (dark in listOf(true, false)) {
            runDesktopComposeUiTest(width = 1100, height = 120) {
                setContent {
                    MxTTheme(darkTheme = dark) {
                        fixture.ProvideKoin { DraftBanner(onViewRevision = {}) }
                    }
                }
                awaitTag("draft-banner")
                awaitTag("draft-checksum-fix")
                val orderedTags = listOf(
                    "draft-banner-summary",
                    "draft-context-bin",
                    "draft-context-def",
                    "draft-checksum-status",
                    "draft-checksum-fix",
                    "draft-export",
                    "draft-finish",
                )
                val boxes = orderedTags.map { tag ->
                    tag to onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                }
                boxes.forEach { (tag, rect) ->
                    assertTrue(rect.width > 12f, "dark=$dark $tag width collapsed to ${rect.width}")
                    assertTrue(rect.left >= 0f && rect.right <= 1100.5f, "dark=$dark $tag out of 1100 px bounds: $rect")
                }
                for (i in 1 until boxes.size) {
                    val (prevTag, prev) = boxes[i - 1]
                    val (currTag, curr) = boxes[i]
                    assertTrue(
                        curr.left >= prev.right - 0.5f,
                        "dark=$dark $currTag ($curr) overlaps $prevTag ($prev)",
                    )
                }
            }
        }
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
}

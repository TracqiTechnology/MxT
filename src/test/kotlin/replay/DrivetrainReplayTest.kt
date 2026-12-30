package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import data.model.EcuPlatform
import data.logs.ImportResult
import data.project.draft.DraftCar
import di.CarScopeOwner
import di.FakeLogSessionRepository
import domain.model.drivetrain.GearRow
import domain.port.LogSessionRepository
import domain.port.CarLogLibraryRepository.ToolLogChoice
import domain.session.CarFlowClosing
import domain.session.CarFlowHistory
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import kotlinx.coroutines.CompletableDeferred
import org.junit.jupiter.api.Tag
import org.koin.dsl.module
import support.runReplayUiTest
import ui.components.LocalFileChooser
import ui.navigation.MxTApp
import ui.navigation.NavigationState
import ui.screens.logs.LogTool
import ui.theme.MxTTheme
import java.io.File
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes

/** Speed Limit, Wheels & Gears, and Traction in the running app: drafts, green dots, Setup, layouts, and keyboard focus. */
@OptIn(ExperimentalTestApi::class)
@Tag("replay")
class DrivetrainReplayTest : ReplayTestBase() {

    private val bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val xdf2017 = File("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")
    private val xdf2019 = File("example/me7/xdf/8D0907551M-20190711.xdf")
    private val realLog = File("example/me7/logs/me7/log_typical_20180722_131032.csv")

    private fun SkikoComposeUiTest.type(tag: String, text: String) {
        onNode(hasSetTextAction() and (hasTestTag(tag) or hasAnyAncestor(hasTestTag(tag))))
            .performScrollTo().performTextReplacement(text)
        waitForIdle()
    }

    private fun SkikoComposeUiTest.click(tag: String) {
        onNodeWithTag(tag).performScrollTo().performClick()
        waitForIdle()
    }

    private fun SkikoComposeUiTest.await(what: String, text: String) {
        waitUntil(what, timeoutMillis = REPARSE_TIMEOUT_MS) {
            onAllNodes(hasText(text, substring = true), useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun SkikoComposeUiTest.button(text: String) = hasText(text) and hasClickAction()

    private fun SkikoComposeUiTest.stepStatus(tag: String): String? =
        onNodeWithTag(tag, useUnmergedTree = true).fetchSemanticsNode().config
            .getOrNull(SemanticsProperties.StateDescription)

    private fun SkikoComposeUiTest.save(name: String) {
        val folder = File("build/reports/drivetrain").apply { mkdirs() }
        val image = onAllNodes(isRoot()).let { it[it.fetchSemanticsNodes().lastIndex] }.captureToImage()
        ImageIO.write(image.toAwtImage(), "png", File(folder, "$name.png"))
    }

    private fun SkikoComposeUiTest.assertInside(width: Int, vararg tags: String) {
        tags.forEach { tag ->
            val bounds = onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
            assertTrue(bounds.width > 0 && bounds.right <= width, "$tag at $width: $bounds")
        }
    }

    @Test
    fun `Speed Limit and Traction write to draft, show green dots, group draft entries, and clear dots on discard`() {
        LogsCar.install(EcuPlatform.ME7, bin, xdf2017).use { car ->
            val original = bin.readBytes()
            val draftCar = DraftCar(car.id, car.fixture.store.carDir(car.id))
            runReplayUiTest(size = Size(1440f, 1000f), testTimeout = 5.minutes, paint = true) {
                showCarApp(FakeFileChooser(), NavigationState())
                openStep(CalibrationStepId.SPEED_LIMIT)
                await("Speed limit card", "Speed limiter")

                // At rest: no Write button, no draft, no green dots.
                assertTrue(
                    onAllNodes(button("Write") and hasAnyAncestor(hasTestTag("speed-limit-page-write-band")))
                        .fetchSemanticsNodes().isEmpty(),
                )
                assertTrue(stepStatus("rail-sub-Drivetrain") == null)
                assertTrue(stepStatus("step-SPEED_LIMIT") == null)
                assertNull(car.fixture.drafts.draftOf(draftCar))

                // Toggle Speed limiter Off -> Limit field hides -> Write VMAXNB to Rev. 1
                click("speed-limiter-switch")
                assertTrue(onAllNodesWithTag("speed-limit-field").fetchSemanticsNodes().isEmpty())
                val writeVmax = button("Write VMAXNB to Rev. 1")
                waitUntil("VMAXNB write button", timeoutMillis = REPARSE_TIMEOUT_MS) {
                    onAllNodes(writeVmax and isEnabled()).fetchSemanticsNodes().size == 1
                }
                onNode(writeVmax).performClick()
                await("VMAXNB written", "Written successfully")

                val draft = requireNotNull(car.fixture.drafts.draftOf(draftCar))
                assertEquals(1, draft.number)
                val afterVmax = draft.binFile.readBytes()
                assertEquals(
                    listOf(0x1E4C4, 0x1E4C5),
                    SweepOracles.nonChecksumChangedOffsets(original, afterVmax),
                )
                assertEquals(0xFF, afterVmax[0x1E4C4].toInt() and 0xFF)
                assertEquals(0xFF, afterVmax[0x1E4C5].toInt() and 0xFF)
                assertContentEquals(original, car.fixture.store.revisionBin(car.id, 0).readBytes())

                // Green dots appear on the tab and rail!
                waitUntil("green dots after Speed Limit write", timeoutMillis = REPARSE_TIMEOUT_MS) {
                    stepStatus("step-SPEED_LIMIT") == "Written" &&
                        stepStatus("rail-sub-Drivetrain") == "Written"
                }
                assertTrue(stepStatus("step-TRACTION") == null)

                // Switch to Traction: Ignition only + MSR off + LFB on writes 4 maps.
                openStep(CalibrationStepId.TRACTION)
                await("Traction card", "Traction control (ASR)")
                onNodeWithTag("asr-OFF").assertIsDisplayed()
                click("asr-IGNITION_ONLY")
                click("msr-switch")
                click("lfb-switch")
                val writeTraction = button("Write 4 maps to Rev. 1")
                waitUntil("Traction write button", timeoutMillis = REPARSE_TIMEOUT_MS) {
                    onAllNodes(writeTraction and isEnabled()).fetchSemanticsNodes().size == 1
                }
                onNode(writeTraction).performClick()
                await("Traction written", "Written successfully")

                val afterTraction = draft.binFile.readBytes()
                assertEquals(
                    listOf(0x109D3, 0x109EB, 0x11585, 0x1158E, 0x1158F, 0x11590, 0x11591, 0x11592, 0x1E4C4, 0x1E4C5),
                    SweepOracles.nonChecksumChangedOffsets(original, afterTraction),
                )
                assertEquals(0x07, afterTraction[0x11585].toInt() and 0xFF)

                waitUntil("Traction green dot", timeoutMillis = REPARSE_TIMEOUT_MS) {
                    stepStatus("step-TRACTION") == "Written"
                }
                await("2 changes in draft", "2 changes")
                onNodeWithTag("draft-changes").performClick()
                await("Speed limit entry", "Speed limit: VMAXNB")
                await("Traction entry", "Traction: CWMSRCAN, KLDMASRL, NWPMBBR, VWPMBBR")
                save("drivetrain-draft-entries")

                // Discard the draft and confirm green dots clear.
                car.fixture.drafts.discard(draftCar)
                car.fixture.controller.openRevision(0)
                waitUntil("green dots cleared on discard", timeoutMillis = REPARSE_TIMEOUT_MS) {
                    stepStatus("rail-sub-Drivetrain") == null &&
                        stepStatus("step-TRACTION") == null
                }
            }
        }
    }

    @Test
    fun `Wheels and Gears without thresholds names missing maps, opens Setup, and still writes AIMVM`() {
        LogsCar.install(EcuPlatform.ME7, bin, xdf2019).use { car ->
            val original = bin.readBytes()
            val draftCar = DraftCar(car.id, car.fixture.store.carDir(car.id))
            runReplayUiTest(size = Size(1440f, 1000f), testTimeout = 5.minutes) {
                showCarApp(FakeFileChooser(), NavigationState())
                openStep(CalibrationStepId.WHEELS_GEARS)
                await("missing gear thresholds", "NVQUOT1O … NVQUOT6U are not in this definition")
                onNodeWithTag("gears-missing-plate").assertIsDisplayed()

                // Wheels still writes AIMVM cleanly.
                type("wheels-file-tyre", "225/45 R17")
                type("wheels-fitted-tyre", "245/40 R18")
                val writeAimvm = button("Write AIMVM to Rev. 1")
                waitUntil("AIMVM write button", timeoutMillis = REPARSE_TIMEOUT_MS) {
                    onAllNodes(writeAimvm and isEnabled()).fetchSemanticsNodes().size == 1
                }
                onNode(writeAimvm).performClick()
                await("AIMVM written", "Written successfully")

                val draft = requireNotNull(car.fixture.drafts.draftOf(draftCar))
                val after = draft.binFile.readBytes()
                assertEquals(listOf(0x12A56, 0x12A57), SweepOracles.nonChecksumChangedOffsets(original, after))
                assertEquals(0xAB, after[0x12A56].toInt() and 0xFF)
                assertEquals(0x0F, after[0x12A57].toInt() and 0xFF)

                // Open Setup from the missing-thresholds plate and verify NVQUOT1O is listed as not found.
                click("gears-open-setup")
                waitUntil("Setup lists missing NVQUOT1O", timeoutMillis = REPARSE_TIMEOUT_MS) {
                    onAllNodes(hasText("NVQUOT1O") and hasAnyAncestor(hasTestTag("config-settings-not-found")))
                        .fetchSemanticsNodes().isNotEmpty()
                }
            }
        }
    }

    @Test
    fun `Wheels and Gears offers Finish after writing and holds it while gear logs are read`() {
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        try {
            LogsCar.install(EcuPlatform.ME7, bin, xdf2017).use { car ->
                val logs = object : LogSessionRepository by FakeLogSessionRepository() {
                    override suspend fun loadGearRows(file: File): Result<List<GearRow>> {
                        reading.complete(Unit)
                        release.await()
                        return Result.success(emptyList())
                    }
                }
                car.fixture.koin.loadModules(listOf(module {
                    scope<CarScopeOwner> { scoped<LogSessionRepository> { logs } }
                }))
                val history = car.fixture.koin.get<CarFlowHistory>()
                runReplayUiTest(size = Size(1100f, 1080f), testTimeout = 5.minutes, paint = true) {
                    showCarApp(FakeFileChooser(), NavigationState())
                    openStep(CalibrationStepId.WHEELS_GEARS)
                    await("Wheels card", "File is set for")
                    type("wheels-file-tyre", "225/45 R17")
                    type("wheels-fitted-tyre", "245/40 R18")
                    val band = hasAnyAncestor(hasTestTag("wheels-gears-page-write-band"))
                    val write = button("Write AIMVM to Rev. 1") and isEnabled() and band
                    waitUntil("AIMVM can write", timeoutMillis = REPARSE_TIMEOUT_MS) {
                        onAllNodes(write).fetchSemanticsNodes().size == 1
                    }
                    onNode(write).performClick()
                    await("AIMVM written", "Written successfully")
                    waitUntil("Wheels & Gears can finish", timeoutMillis = REPARSE_TIMEOUT_MS) {
                        history.scans.value[car.id]?.closing == CarFlowClosing.Finish(1)
                    }
                    openStep(CalibrationStepId.SPEED_LIMIT)
                    openStep(CalibrationStepId.WHEELS_GEARS)
                    val finish = button("Finish Rev. 1") and isEnabled() and band
                    waitUntil("Finish is on the idle Wheels & Gears band", timeoutMillis = REPARSE_TIMEOUT_MS) {
                        onAllNodes(finish).fetchSemanticsNodes().size == 1
                    }
                    onNode(finish).assertIsDisplayed()
                    save("wheels-gears-finish-1100")

                    val projectCar = requireNotNull(car.fixture.openCar)
                    val library = car.fixture.logLibrary
                    val imported = library.import(projectCar, 0, listOf(realLog)).single() as ImportResult.Imported
                    for (tool in LogTool.entries.filter { it.appliesTo(projectCar.family) }) {
                        val selected = if (tool == LogTool.GEARS) setOf(imported.log.id) else emptySet()
                        library.setChoice(car.id, tool.key, ToolLogChoice(0, selected))
                    }
                    waitUntil("the selected gear log read is held", timeoutMillis = REPARSE_TIMEOUT_MS) { reading.isCompleted }
                    waitUntil("the car scan still offers Finish", timeoutMillis = REPARSE_TIMEOUT_MS) {
                        history.scans.value[car.id]?.closing == CarFlowClosing.Finish(1)
                    }
                    await("gear log progress", "Reading gear ratios…")
                    onNode(finish).assertDoesNotExist()
                    type("wheels-fitted-tyre", "225/45 R17")
                    waitUntil("a new tyre change is writable while logs read", timeoutMillis = REPARSE_TIMEOUT_MS) {
                        onAllNodes(write).fetchSemanticsNodes().size == 1
                    }
                }
            }
        } finally {
            release.complete(Unit)
        }
    }

    @Test
    fun `Wheels and Gears recalculates from logs outside bands ignoring wrong gangi and settles after write`() {
        val logWithWrongGangi = File.createTempFile("gears-outside-", ".csv").apply {
            deleteOnExit()
            val rows = buildList {
                // 6 gears with 3rd outside stock [38, 50] at 54.0, and deliberately wrong gangi = 6 on every row.
                val quotients = listOf(130.0, 72.0, 54.0, 36.0, 29.0, 24.0)
                var t = 0.0
                for (q in quotients) {
                    repeat(25) {
                        add("${"%.2f".format(java.util.Locale.ROOT, t)},${q * 60.0},60.0,6")
                        t += 0.05
                    }
                    // Break consecutive run between gears with a zero-speed row.
                    add("${"%.2f".format(java.util.Locale.ROOT, t)},800.0,0.0,0")
                    t += 0.05
                }
            }
            writeText("TimeStamp,nmot,vfzg_w,gangi\n" + rows.joinToString("\n") + "\n")
        }
        LogsCar.install(EcuPlatform.ME7, bin, xdf2017).use { car ->
            car.fixture.logLibrary.import(car.fixture.openCar!!, 0, listOf(logWithWrongGangi))
            runReplayUiTest(size = Size(1440f, 1000f), testTimeout = 5.minutes) {
                showCarApp(FakeFileChooser(), NavigationState())
                openStep(CalibrationStepId.WHEELS_GEARS)
                await("outside gear badge", "1 gear outside their band")
                await("grouped NVQUOT band", "NVQUOT × 10")
                val writeGears = button("Write 10 maps to Rev. 1")
                waitUntil("NVQUOT write button", timeoutMillis = REPARSE_TIMEOUT_MS) {
                    onAllNodes(writeGears and isEnabled()).fetchSemanticsNodes().size == 1
                }
                onNode(writeGears).performClick()
                await("NVQUOT written", "Written successfully")
                waitUntil("settled after write", timeoutMillis = REPARSE_TIMEOUT_MS) {
                    onAllNodesWithTag("gears-outside-count").fetchSemanticsNodes().isEmpty()
                }
            }
        }
    }

    @Test
    fun `Traction Off names the gearbox effect and three maps, writes one entry, and reverses to On`() {
        LogsCar.install(EcuPlatform.ME7, bin, xdf2017).use { car ->
            val stock = bin.readBytes()
            val draftCar = DraftCar(car.id, car.fixture.store.carDir(car.id))
            runReplayUiTest(size = Size(1100f, 1080f), testTimeout = 5.minutes, paint = true) {
                showCarApp(FakeFileChooser(), NavigationState())
                openStep(CalibrationStepId.TRACTION)
                await("Traction card", "Traction control (ASR)")
                onNodeWithTag("asr-ON").assertIsSelected()

                val band = hasAnyAncestor(hasTestTag("traction-page-write-band"))
                val warning = hasText("Automatic gearbox loses shift torque reduction") and band
                val offWrite = button("Write 3 maps to Rev. 1") and band
                click("asr-OFF")
                waitUntil("three-map Off write available", timeoutMillis = REPARSE_TIMEOUT_MS) {
                    onAllNodes(offWrite and isEnabled()).fetchSemanticsNodes().size == 1
                }
                onNode(warning, useUnmergedTree = true).assertIsDisplayed()
                onNode(hasText("CWMSRCAN · KLDMASRL · NASNOTKL") and band, useUnmergedTree = true).assertIsDisplayed()
                save("traction-off-write-1100-dark")

                click("asr-ON")
                onNode(warning, useUnmergedTree = true).assertDoesNotExist()
                onNode(offWrite).assertDoesNotExist()
                assertNull(car.fixture.drafts.draftOf(draftCar))

                click("asr-OFF")
                waitUntil("Off write available again", timeoutMillis = REPARSE_TIMEOUT_MS) {
                    onAllNodes(offWrite and isEnabled()).fetchSemanticsNodes().size == 1
                }
                onNode(offWrite).performClick()
                await("Traction Off written", "Written successfully")
                onNodeWithTag("asr-off-warning").assertIsDisplayed()
                onNodeWithTag("asr-OFF").assertIsSelected()
                onNode(warning, useUnmergedTree = true).assertDoesNotExist()
                onNode(offWrite).assertDoesNotExist()
                val draft = requireNotNull(car.fixture.drafts.draftOf(draftCar))
                assertEquals(listOf("Traction: CWMSRCAN, KLDMASRL, NASNOTKL"), car.fixture.drafts.changedMaps(
                    draftCar, car.fixture.calibration.state.value.allTableDefinitions,
                ))
                val expected = stock.copyOf().apply {
                    this[0x11585] = 0x06.toByte()
                    fill(0xFF.toByte(), 0x1158E, 0x11593)
                    fill(0xFF.toByte(), 0x19C14, 0x19C18)
                }
                val applied = draft.binFile.readBytes()
                assertEquals(
                    listOf(0x11585) + (0x1158E..0x11592) + (0x19C14..0x19C17),
                    SweepOracles.nonChecksumChangedOffsets(stock, applied),
                )
                assertTrue(SweepOracles.nonChecksumChangedOffsets(expected, applied).isEmpty())

                click("asr-ON")
                waitUntil("the On reversal will restore three maps", timeoutMillis = REPARSE_TIMEOUT_MS) {
                    onAllNodes(offWrite and isEnabled()).fetchSemanticsNodes().size == 1
                }
                onNode(warning, useUnmergedTree = true).assertDoesNotExist()
                onNode(offWrite).performClick()
                await("Traction On written", "Written successfully")
                onNodeWithTag("asr-off-warning").assertDoesNotExist()
                onNodeWithTag("asr-ON").assertIsSelected()
                assertContentEquals(stock, draft.binFile.readBytes())
            }
        }
    }

    @Test
    fun `Traction without KLDMASRL in the definition offers no Ignition only and still writes MSR off`() {
        val title = "<title>KLDMASRL</title>"
        val text = xdf2017.readText(Charsets.ISO_8859_1)
        assertEquals(2, text.split(title).size, "KLDMASRL must be in the definition exactly once")
        val withoutCurve = File.createTempFile("no-kldmasrl-", ".xdf").apply {
            deleteOnExit()
            writeText(text.replace(title, "<title>UNUSED</title>"), Charsets.ISO_8859_1)
        }
        val original = bin.readBytes()
        LogsCar.install(EcuPlatform.ME7, bin, withoutCurve).use { car ->
            runReplayUiTest(size = Size(1440f, 1000f), testTimeout = 5.minutes) {
                showCarApp(FakeFileChooser(), NavigationState())
                openStep(CalibrationStepId.TRACTION)
                await("Traction card", "Traction control (ASR)")
                await("the missing map is named", "KLDMASRL")
                onNodeWithTag("asr-ON").assertIsDisplayed()
                assertTrue(
                    onAllNodesWithTag("asr-IGNITION_ONLY").fetchSemanticsNodes().isEmpty(),
                    "Ignition only needs KLDMASRL",
                )
                onNodeWithTag("asr-OFF").assertDoesNotExist()
                click("msr-switch")
                val write = button("Write CWMSRCAN to Rev. 1")
                waitUntil("MSR write button", timeoutMillis = REPARSE_TIMEOUT_MS) {
                    onAllNodes(write and isEnabled()).fetchSemanticsNodes().size == 1
                }
                onNode(write).performClick()
                await("MSR written", "Written successfully")
                val draftCar = DraftCar(car.id, car.fixture.store.carDir(car.id))
                val written = requireNotNull(car.fixture.drafts.draftOf(draftCar)).binFile.readBytes()
                // Bit 0 on the stock 0x02; nothing else moves.
                assertEquals(listOf(0x11585), SweepOracles.nonChecksumChangedOffsets(original, written))
                assertEquals(0x03, written[0x11585].toInt() and 0xFF)
            }
        }
    }

    @Test
    fun `Traction with NASNOTKL missing still offers Ignition only and drops Off`() {
        val title = "<title>NASNOTKL</title>"
        val text = xdf2017.readText(Charsets.ISO_8859_1)
        assertEquals(2, text.split(title).size, "NASNOTKL must be in the definition exactly once")
        val withoutCurve = File.createTempFile("no-nasnotkl-", ".xdf").apply {
            deleteOnExit()
            writeText(text.replace(title, "<title>UNUSED</title>"), Charsets.ISO_8859_1)
        }
        // Compare the complete definition first so absence cannot pass vacuously on a build with no Off option.
        LogsCar.install(EcuPlatform.ME7, bin, xdf2017).use {
            runReplayUiTest(size = Size(1100f, 1080f), testTimeout = 5.minutes) {
                showCarApp(FakeFileChooser(), NavigationState())
                openStep(CalibrationStepId.TRACTION)
                await("Traction card", "Traction control (ASR)")
                onNodeWithTag("asr-OFF").assertIsDisplayed()
            }
        }
        LogsCar.install(EcuPlatform.ME7, bin, withoutCurve).use {
            runReplayUiTest(size = Size(1100f, 1080f), testTimeout = 5.minutes) {
                showCarApp(FakeFileChooser(), NavigationState())
                openStep(CalibrationStepId.TRACTION)
                await("the missing map is named", "NASNOTKL")
                onNodeWithTag("asr-ON").assertIsSelected()
                onNodeWithTag("asr-IGNITION_ONLY").assertIsDisplayed()
                onNodeWithTag("asr-OFF").assertDoesNotExist()
            }
        }
    }

    @Test
    fun `Traction detects existing ASR Off with gearbox warning and offers manual stall-guard entry`() {
        val offBin = File.createTempFile("asr-off-", ".bin").apply {
            deleteOnExit()
            writeBytes(
                bin.readBytes().apply {
                    this[0x11585] = 0x06.toByte()
                    fill(0xFF.toByte(), 0x1158E, 0x11593)
                    fill(0xFF.toByte(), 0x19C14, 0x19C18)
                },
            )
        }
        LogsCar.install(EcuPlatform.ME7, offBin, xdf2017).use {
            runReplayUiTest(size = Size(1440f, 1000f), testTimeout = 5.minutes) {
                showCarApp(FakeFileChooser(), NavigationState())
                openStep(CalibrationStepId.TRACTION)
                await("existing ASR Off warning", "gearbox asking for less torque")
                onNodeWithTag("asr-off-warning").assertIsDisplayed()
                click("asr-ON")
                await("manual NASNOTKL table", "NASNOTKL")
                await("missing restore refusal", "No earlier revision to restore")
            }
        }
    }

    @Test
    fun `all three Drivetrain pages lay out at 1100, 1440 and 2000 in both themes`() {
        for (dark in listOf(true, false)) for (width in listOf(1100, 1440, 2000)) {
            LogsCar.install(EcuPlatform.ME7, bin, xdf2017).use { car ->
                car.fixture.logLibrary.import(car.fixture.openCar!!, 0, listOf(realLog))
                runReplayUiTest(size = Size(width.toFloat(), 1080f), testTimeout = 5.minutes, paint = true) {
                    val theme = if (dark) "dark" else "light"
                    val fixture = ReplayHarness.currentFixture()
                    setContent {
                        fixture.ProvideKoin {
                            MxTTheme(darkTheme = dark) {
                                CompositionLocalProvider(LocalFileChooser provides FakeFileChooser()) {
                                    MxTApp(remember { NavigationState() })
                                }
                            }
                        }
                    }
                    waitForIdle()

                    openStep(CalibrationStepId.SPEED_LIMIT)
                    await("Speed limit", "Speed limiter")
                    assertInside(width, "speed-limiter-switch", "speed-limit-field", "speed-limit-page-write-band")
                    save("speed-limit-$width-$theme")

                    openStep(CalibrationStepId.WHEELS_GEARS)
                    await("logged gears", "69.2")
                    await("gear column label", "1st")
                    await("logged row label", "Logged")
                    type("wheels-file-tyre", "225/45 R17")
                    type("wheels-fitted-tyre", "245/40 R18")
                    assertInside(width, "wheels-file-tyre", "wheels-fitted-tyre", "wheels-speed-source", "nvquot-root", "nvquot-x-0", "nvquot-y-0", "nvquot-y-2", "wheels-gears-page-write-band")
                    save("wheels-gears-$width-$theme")

                    openStep(CalibrationStepId.TRACTION)
                    await("Traction", "Traction control (ASR)")
                    click("asr-IGNITION_ONLY")
                    assertInside(width, "asr-IGNITION_ONLY", "msr-switch", "lfb-switch", "traction-page-write-band")
                    save("traction-$width-$theme")
                    click("asr-OFF")
                    val warning = hasText("Automatic gearbox loses shift torque reduction") and
                        hasAnyAncestor(hasTestTag("traction-page-write-band"))
                    onNode(warning, useUnmergedTree = true).assertIsDisplayed()
                    assertInside(width, "asr-OFF", "traction-page-write-band")
                    save("traction-off-pending-$width-$theme")
                }
            }
        }
    }

    @Test
    fun `the keyboard reaches Drivetrain fields, switches, and write buttons`() {
        LogsCar.install(EcuPlatform.ME7, bin, xdf2017).use {
            runReplayUiTest(size = Size(1440f, 1000f), testTimeout = 5.minutes) {
                showCarApp(FakeFileChooser(), NavigationState())
                openStep(CalibrationStepId.SPEED_LIMIT)
                await("Speed limit", "Speed limiter")
                type("speed-limit-field", "280")
                waitUntil("VMAXNB write button", timeoutMillis = REPARSE_TIMEOUT_MS) {
                    onAllNodes(button("Write VMAXNB to Rev. 1") and isEnabled()).fetchSemanticsNodes().size == 1
                }
                onNode(hasSetTextAction() and hasTestTag("speed-limit-field")).performClick()
                val reached = mutableSetOf<String>()
                repeat(8) {
                    onNode(isFocused()).performKeyInput { pressKey(Key.Tab) }
                    waitForIdle()
                    onAllNodes(isFocused()).fetchSemanticsNodes().forEach { node ->
                        node.config.getOrNull(SemanticsProperties.TestTag)?.let(reached::add)
                        node.config.getOrNull(SemanticsProperties.Text)?.forEach { reached += it.text }
                    }
                }
                assertTrue("Write VMAXNB to Rev. 1" in reached, "Tab never reached Speed Limit write button, only $reached")

                openStep(CalibrationStepId.WHEELS_GEARS)
                await("Wheels card", "File is set for")
                type("wheels-file-tyre", "225/45 R17")
                type("wheels-fitted-tyre", "245/40 R18")
                waitUntil("AIMVM write button", timeoutMillis = REPARSE_TIMEOUT_MS) {
                    onAllNodes(button("Write AIMVM to Rev. 1") and isEnabled()).fetchSemanticsNodes().size == 1
                }
                onNode(hasSetTextAction() and hasTestTag("wheels-file-tyre")).performClick()
                val wheelsReached = mutableSetOf<String>()
                repeat(12) {
                    onNode(isFocused()).performKeyInput { pressKey(Key.Tab) }
                    waitForIdle()
                    onAllNodes(isFocused()).fetchSemanticsNodes().forEach { node ->
                        node.config.getOrNull(SemanticsProperties.TestTag)?.let(wheelsReached::add)
                        node.config.getOrNull(SemanticsProperties.Text)?.forEach { wheelsReached += it.text }
                    }
                }
                assertTrue("wheels-fitted-tyre" in wheelsReached, "Tab never reached fitted tyre field, only $wheelsReached")

                openStep(CalibrationStepId.TRACTION)
                await("Traction card", "Traction control (ASR)")
                click("msr-switch")
                waitUntil("CWMSRCAN write button", timeoutMillis = REPARSE_TIMEOUT_MS) {
                    onAllNodes(button("Write CWMSRCAN to Rev. 1") and isEnabled()).fetchSemanticsNodes().size == 1
                }
                onNodeWithTag("asr-ON").requestFocus()
                waitForIdle()
                val tractionReached = mutableSetOf<String>()
                repeat(12) {
                    onNode(isFocused()).performKeyInput { pressKey(Key.Tab) }
                    waitForIdle()
                    onAllNodes(isFocused()).fetchSemanticsNodes().forEach { node ->
                        node.config.getOrNull(SemanticsProperties.TestTag)?.let(tractionReached::add)
                        node.config.getOrNull(SemanticsProperties.Text)?.forEach { tractionReached += it.text }
                    }
                }
                assertTrue("msr-switch" in tractionReached && "lfb-switch" in tractionReached, "Tab missed traction switches: $tractionReached")
            }
        }
    }

    @Test
    fun `other families have no Drivetrain rail entry`() {
        LogsCar.install(
            EcuPlatform.MOTRONIC,
            File("example/motronic/06A906018CG.bin"),
            File("example/motronic/06A906018CG.xdf"),
        ).use {
            runReplayUiTest(size = Size(1440f, 1000f), testTimeout = 5.minutes) {
                showCarApp(FakeFileChooser(), NavigationState())
                assertTrue(
                    onAllNodes(SemanticsMatcher.expectValue(SemanticsProperties.TestTag, "rail-sub-Drivetrain"))
                        .fetchSemanticsNodes().isEmpty(),
                )
            }
        }
    }
}

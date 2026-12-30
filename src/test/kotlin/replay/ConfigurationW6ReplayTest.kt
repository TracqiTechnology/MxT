package replay

import ecu.api.EcuWorkflowDescriptor.CalibrationStepId

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.isEnabled
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.text.TextLayoutResult
import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.project.CarContext
import di.FakeBinWriteGateway
import di.FakeCalibrationExportGateway
import di.FakeCalibrationRepository
import di.FakeCarSettingsRepository
import di.FakeLogPlotterRepository
import di.FakeLogSessionRepository
import di.FakeLoggerGateway
import di.FakeProjectWorkspaceRepository
import di.FakeSharedAxisWorkspace
import di.FakeSimulationGateway
import domain.math.map.Map3d
import domain.port.CalibrationState
import domain.port.DispatcherProvider
import domain.port.ProjectWorkspaceState
import domain.session.CarSession
import ecu.registry.EcuModules
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.StateFlow
import ui.screens.configuration.ConfigurationViewModel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import domain.port.CalibrationMapSlot
import org.junit.jupiter.api.Tag
import replay.AxisRescalerKfzwSession.openRail
import replay.AxisRescalerKfzwSession.tagText
import replay.AxisRescalerKfzwSession.textsByTag
import replay.ComposeInteractions.editCell
import support.PrivateTestData
import support.RequiresPrivateTestData
import ui.components.LocalFileChooser
import ui.navigation.NavigationState
import ui.screens.axisrescaler.InMemoryClipboard
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * W6, the Configuration screen: every real definition and BIN pair is opened from its file cards (a WinOLS KP with
 * no XDF included), the profile the app applies and the map list are checked, KFZW is read, edited, written,
 * re-read, reopened in a fresh app, put back and reopened again. The only seam is the file dialog's answer.
 *
 * Pairs and expected values, with their derivations, are in [ConfigurationW6].
 */
@Tag("replay")
@RequiresPrivateTestData
@OptIn(ExperimentalTestApi::class)
class ConfigurationW6ReplayTest : ReplayTestBase() {

    private companion object {
        val WINDOW = Size(1800f, 2000f)
        const val ME7_XDF = "example/me7/xdf/8D0907551M-20190711.xdf"
        const val ME7_BIN = "example/me7/bin/8D0907551M-0002.bin"
        const val ME7_BIN_16BIT = "example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin"
        const val ME7_KP_16BIT = "example/me7/s4/8D0907551M-0002 (16Bit KFZW).kp"
        const val DAMOS = "example/me7/damos/C22mb31g.dam"

        const val ITEM = "map-picker-item-"
        const val ROW_NAME = "config-map-row-name-"
        const val KFZW_REASON = "config-map-row-reason-KFZW"
        const val SWITCH_REASON = "config-map-switch-reason"
    }

    /** A definition file and a BIN, copied under their own names, and the session that watches them. */
    private class Opened(val def: File, val bin: File, val session: ReplaySession) {
        val kind = def.extension.lowercase()
    }

    /**
     * #368: on Windows every row of a reopened car stayed Undefined for good. The screen's state is recomputed from the
     * workspace and the calibration by collectors on whatever thread publishes; one that took its inputs and was then
     * overtaken by a newer recomputation used to write last, leaving the older (empty) rows with nothing to correct them.
     * Here the workspace's recomputation reads the still-empty calibration and is held; the BIN's tables are then
     * published and shown; the held recomputation is let go. The rows must stay the tables' rows.
     */
    @Test
    fun `a recomputation overtaken by newer data does not put the older rows back on the screen`() {
        fun axis(address: Int, count: Int) = AxisDefinition(
            id = "0", type = 0, address = address, indexCount = count, sizeBits = 16, rowCount = 1, columnCount = count,
            unit = "grad KW", equation = "X", varId = "X", axisValues = emptyList()
        )
        val kfzw = TableDefinition("KFZW", "ignition", axis(0x2000, 3), axis(0x3000, 3), axis(0x4000, 9))
        val slot = EcuModules.forPlatform(EcuPlatform.ME7).mapCatalog.setupSlots
            .single { it.slot == CalibrationMapSlot.KFZW }.slot.storageKey
        val tables = listOf(kfzw to Map3d(arrayOf(1.0, 2.0, 3.0), arrayOf(1.0), arrayOf(arrayOf(1.0, 2.0, 3.0))))

        val workspace = FakeProjectWorkspaceRepository(ProjectWorkspaceState(openCarId = "car", openCarFamily = EcuPlatform.ME7))
        workspace.assignedSetupMaps[slot] = kfzw
        val inner = FakeCalibrationRepository(CalibrationState())

        val reading = CountDownLatch(1)
        val letGo = CountDownLatch(1)
        val held = java.util.concurrent.atomic.AtomicReference<Thread?>(null)
        val gated = object : StateFlow<CalibrationState> by inner.state {
            override val value: CalibrationState
                get() {
                    val v = inner.state.value
                    if (Thread.currentThread() === held.get()) {
                        held.set(null)
                        reading.countDown()
                        letGo.await(20, TimeUnit.SECONDS)
                    }
                    return v
                }
        }
        val calibration = object : domain.port.CalibrationRepository by inner {
            override val state: StateFlow<CalibrationState> get() = gated
        }
        val dispatchers = object : DispatcherProvider {
            override val main: CoroutineDispatcher = Dispatchers.Unconfined
            override val io: CoroutineDispatcher = Dispatchers.Unconfined
            override val default: CoroutineDispatcher = Dispatchers.Unconfined
        }
        val session = CarSession(
            context = CarContext.forPlatform(EcuPlatform.ME7), calibration = calibration, binWriter = FakeBinWriteGateway(),
            settings = FakeCarSettingsRepository(), logs = FakeLogSessionRepository(), sharedAxes = FakeSharedAxisWorkspace(),
            workspace = workspace, simulator = FakeSimulationGateway(), plotter = FakeLogPlotterRepository(),
            loggerGateway = FakeLoggerGateway(), exporter = FakeCalibrationExportGateway(), dispatchers = dispatchers
        )
        val vm = ConfigurationViewModel(session)
        try {
            fun kfzwRow() = vm.uiState.value.mapRows.single { it.slotId == slot }
            assertEquals("Not found", kfzwRow().selectedName, "nothing is read yet")

            val workspaceUpdate = Thread { workspace.updateState { it.copy(openCarVin = "WAUZZZ8D01A000001") } }
            held.set(workspaceUpdate)
            workspaceUpdate.start()
            assertTrue(reading.await(10, TimeUnit.SECONDS), "the workspace's recomputation never read the calibration")

            val publish = Thread { inner.updateState { it.copy(tables = tables, tableDefinitions = listOf(kfzw), readCommit = 1L) } }
            publish.start()
            val shown = System.currentTimeMillis() + 2_000
            while (kfzwRow().selectedName != "KFZW" && System.currentTimeMillis() < shown) Thread.sleep(10)

            letGo.countDown()
            workspaceUpdate.join(10_000)
            publish.join(10_000)
            assertEquals(listOf(kfzw), vm.uiState.value.tableDefinitions, "the tables the BIN was read into")
            assertEquals("KFZW", kfzwRow().selectedName, "the assigned map, found in those tables")
            assertEquals(1, vm.uiState.value.configuredMapCount)
        } finally {
            letGo.countDown()
            vm.close()
        }
    }

    // ── every pair ────────────────────────────────────────────────────────

    // One plain test over the pairs in scope (not a factory): scripts/verify-test-catches-bug matches by method name.
    @Test
    fun `open every pair from the Configuration screen, check map list and known values, write, reopen`() =
        pairSessions(ConfigurationW6.inScope)

    /** Neither is in the pull-request scope above. */
    @Test
    fun `404H and 404L - the bundled profile leaves KFZW Undefined with a reason, the tuner picks the GDI+-PFI MAIN map, writes and reopens`() =
        pairSessions(listOf("404H stock", "404L stock").map { label -> BinSweepPairs.all.single { it.label == label } })

    private fun pairSessions(pairs: List<BinPair>) {
        val failures = pairs.mapNotNull { pair ->
            val started = System.currentTimeMillis()
            val failure = runCatching { pairSession(pair) }.exceptionOrNull()
            println("W6: $pair: ${if (failure == null) "passed" else "FAILED"} in ${(System.currentTimeMillis() - started) / 1000} s")
            failure?.let { pair to it }
        }
        println("W6: ${pairs.size} pairs, ${failures.size} failed")
        if (failures.isNotEmpty()) {
            throw AssertionError(
                "${failures.size} of ${pairs.size} pairs failed:\n" +
                    failures.joinToString("\n") { (pair, cause) -> "$pair: ${cause.message?.take(600)}" },
                failures.first().second
            )
        }
    }

    private fun pairSession(pair: BinPair) = ConfigurationW6.withOwnPreferences {
        val plan = ConfigurationW6.plan(pair)
        open(pair.xdf, pair.bin, plan.platform) { opened ->
            val s = opened.session
            val stock = s.bytes()
            val kfzw = plan.kfzw
            kfzw?.let {
                assertEquals(it.cell.stored, stock.u8(it.cell.offset), "the BIN is not the one the expected values are derived from")
            }
            // The cell the user edits and puts back; none where the pair has no KFZW or its screen refuses to write.
            val write = kfzw?.cell?.takeIf { plan.refusal == null }
            // The app is opened again after each write (once where there is none), and only the BIN is chosen again.
            val reopenings = if (write != null) 2 else 1
            val chooser = FakeFileChooser(openAnswers = listOf(opened.def, opened.bin) + List(reopenings) { opened.bin })
            var configured = emptyMap<String, String>()
            app(chooser) {
                openFiles(plan.platform, opened)
                assertEquals(2, chooser.openTitles.size)
                if (plan.platform == EcuPlatform.MOTRONIC) {
                    onNodeWithTag("config-map-row-KFZW").assertDoesNotExist()
                    onNodeWithTag("${ROW_NAME}MLHFM").assertExists()
                } else {
                    assertKfzwRow(plan.row, plan.unit)
                    assertUnresolvedReasons(plan.reason, plan.missingSwitchMaps)
                }
                assertCheckedCount(pair.publicSetupCount())
                assertMapList(pair, plan)
                plan.pick?.let {
                    pickKfzw(it, unitOf(plan))
                    // The switch maps are still not set.
                    assertUnresolvedReasons(null, plan.missingSwitchMaps)
                    assertCheckedCount(pair.publicSetupCount())
                }
                configured = textsByTag(ROW_NAME)
                assertReadings(pair, plan, opened, kfzw)
                write?.let { writeCell(plan, opened, it, it.newShown, it.newStored, stock) }
            }

            val edited = if (write != null) kfzw?.copy(cell = write.copy(shown = write.newShown)) else kfzw
            reopen(chooser, opened, configured) {
                assertReadings(pair, plan, opened, edited)
                write?.let { writeCell(plan, opened, it, it.shown, it.stored, stock) }
            }
            if (write != null) reopen(chooser, opened, configured) { assertReadings(pair, plan, opened, kfzw) }
            assertEquals(2 + reopenings, chooser.openTitles.size, "file dialogs")
            val expectedFinal = if (write != null) SweepOracles.expectedChecksummedImage(stock) else stock
            assertContentEquals(expectedFinal, s.bytes(), if (write != null) "the BIN after the cell was put back" else "nothing was written")
            if (write != null) {
                assertEquals(emptyList(), SweepOracles.nonChecksumChangedOffsets(stock, s.bytes()), "non-checksum bytes after the cell was put back")
            }
        }
    }

    private fun unitOf(plan: ConfigurationW6.Plan) = when (plan.platform) {
        EcuPlatform.MED17 -> "Grad KW"
        else -> "grad KW"
    }

    // ── a KP after an XDF session ─────────────────────────────────────────

    @Test
    fun `KP with no XDF after an XDF session - Configuration shows the KP's maps only`() = ConfigurationW6.withOwnPreferences {
        open(PrivateTestData.file(ME7_KP_16BIT), PrivateTestData.file(ME7_BIN_16BIT)) { second ->
            copyFilesForActiveCar(PrivateTestData.file(ME7_XDF), PrivateTestData.file(ME7_BIN)) { first ->
                val chooser = FakeFileChooser(openAnswers = listOf(first.def, first.bin, second.def, second.bin))
                app(chooser) {
                    openFiles(EcuPlatform.ME7, first)
                    assertKfzwRow("KFZW", "grad KW")

                    // "Reset Preferences" in the window menu, then the KP on its own.
                    ConfigurationW6.resetPreferences()
                    waitForIdle()
                    openFiles(EcuPlatform.ME7, second)
                    assertEquals(second.def.name, tagText(setupFileNameTag("kp")), "no XDF is open")
                    openPicker("KFZW")
                    val listed = pickerNames()
                    closePicker()
                    assertKpList(second.def, listed)
                    // "KVNPZ" is a table of the XDF just closed.
                    assertTrue("KVNPZ" !in listed, "the closed XDF's tables are still offered")
                    assertKfzwRow("KFZW 16", "grad KW")
                    assertCheckedCount()
                    openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
                    assertEquals("191.23", tagText("kfzw-calculated-x-11"), "KFZW 16's last load breakpoint")
                    assertEquals("-10.5", tagText("kfzw-calculated-cell-0-8"), "KFZW z[0][8]")
                }
            }
        }
    }

    // ── the same files again after Reset Preferences ──────────────────────

    @Test
    fun `Reset Preferences then the same files again - Configuration shows the applied profile`() =
        ConfigurationW6.withOwnPreferences {
            open(PrivateTestData.file(ME7_XDF), PrivateTestData.file(ME7_BIN)) { files ->
                app(FakeFileChooser(openAnswers = listOf(files.def, files.bin, files.def, files.bin))) {
                    openFiles(EcuPlatform.ME7, files)
                    assertKfzwRow("KFZW", "grad KW")

                    // "Reset Preferences" in the window menu, then the same two files from the cards.
                    ConfigurationW6.resetPreferences()
                    waitForIdle()
                    openFiles(EcuPlatform.ME7, files)
                    assertKfzwRow("KFZW", "grad KW")
                    assertCheckedCount()
                }
            }
        }

    // ── an XDF alone ──────────────────────────────────────────────────────

    @Test
    fun `XDF alone - the Configuration picker lists the XDF's tables and nothing else`() = ConfigurationW6.withOwnPreferences {
        val xdf = PrivateTestData.file(ME7_XDF)
        val titles = ConfigurationW6.xdfTitles(xdf)
        DraftSessions.open(xdf, PrivateTestData.file(ME7_BIN), family = EcuPlatform.ME7).use { s ->
            assertTrue(s.xdfLoaded, "the app never finished loading ${xdf.name}")
            app(FakeFileChooser()) {
                openRail("Setup")
                onNodeWithTag("config-map-select-KFZW").performScrollTo().performClick()
                waitForIdle()
                onNodeWithText("Select KFZW").assertExists()
                onNode(hasSetTextAction() and hasText("Filter")).performTextReplacement("")
                waitForIdle()
                val listed = scrollThrough(onNode(hasScrollToIndexAction())) {
                    onNode(hasScrollToIndexAction()).fetchSemanticsNode().children.mapNotNull { it.firstText() }
                }
                val foreign = listed.filter { item ->
                    val text = item.lowercase()
                    text !in titles && titles.none { text.startsWith("$it: ") }
                }
                assertEquals(emptyList(), foreign.take(5), "entries that are not tables of ${xdf.name}")
                val missing = titles.filter { title ->
                    listed.none { it.lowercase() == title || it.lowercase().startsWith("$title: ") }
                }
                assertEquals(emptyList(), missing.take(5), "tables of ${xdf.name} the picker does not offer")
            }
        }
    }

    // ── opening ───────────────────────────────────────────────────────────

    private fun open(def: File, bin: File, family: EcuPlatform = EcuPlatform.ME7, block: (Opened) -> Unit) {
        ReplayFixtures.require(def)
        ReplayFixtures.require(bin)
        val dir = Files.createTempDirectory("mxt-w6").toFile()
        val defCopy = def.copyTo(File(dir, def.name))
        val binCopy = bin.copyTo(File(dir, bin.name))
        // MxT's own table names are only used to know when its load has finished.
        val loaded = if (def.extension.equals("kp", ignoreCase = true)) {
            ConfigurationW6.kpNames(def).present
        } else {
            XdfParser.parseToList(ByteArrayInputStream(def.readBytes())).second.map { it.tableName }
        }
        // The BIN is the source of a car: the session works on its draft, as the user does.
        val origin = DraftSessions.startCar(dir, binCopy, data.project.CarDefinitions(), family)
        val draftBin = origin.draft.binFile
        try {
            DraftSessions.adopt(
                ReplaySession(dir, defCopy, draftBin, loaded, ReplayHarness.DEFAULT_TIMEOUT_MS), origin
            ).use { session ->
                block(Opened(defCopy, draftBin, session))
            }
        } finally {
            if (ReplayHarness.activeFixture === origin.fixture) ReplayHarness.setActiveFixture(null)
            origin.fixture.close()
        }
    }

    /** Private copies of [def] and [bin] watched against the already-active fixture (no second car created). */
    private fun copyFilesForActiveCar(def: File, bin: File, block: (Opened) -> Unit) {
        ReplayFixtures.require(def)
        ReplayFixtures.require(bin)
        val dir = Files.createTempDirectory("mxt-w6-copy").toFile()
        val defCopy = def.copyTo(File(dir, def.name))
        val binCopy = bin.copyTo(File(dir, bin.name))
        val loaded = if (def.extension.equals("kp", ignoreCase = true)) {
            ConfigurationW6.kpNames(def).present
        } else {
            XdfParser.parseToList(ByteArrayInputStream(def.readBytes())).second.map { it.tableName }
        }
        ReplaySession(dir, defCopy, binCopy, loaded, ReplayHarness.DEFAULT_TIMEOUT_MS).use { session ->
            block(Opened(defCopy, binCopy, session))
        }
    }

    private fun app(chooser: FakeFileChooser, test: SkikoComposeUiTest.() -> Unit) {
        val navState = NavigationState()
        runReplayUiTest(size = WINDOW, testTimeout = 10.minutes) {
            setContent {
                CompositionLocalProvider(
                    LocalClipboardManager provides InMemoryClipboard(),
                    LocalFileChooser provides chooser
                ) { MxTAppWithCar(navState) }
            }
            waitForIdle()
            test()
        }
    }

    /**
     * The app closed and opened again over what the user configured: nothing is reset, and no platform, definition
     * file or map is chosen again; only the BIN is opened again from its card.
     */
    private fun reopen(
        chooser: FakeFileChooser, opened: Opened, configured: Map<String, String>, test: SkikoComposeUiTest.() -> Unit
    ) {
        val s = opened.session
        val onDisk = s.bytes()
        forgetBin(s)
        app(chooser) {
            openRail("Setup")
            assertEquals(opened.def.name, tagText(setupFileNameTag(opened.kind)), "the ${opened.kind} card after reopening")
            assertEquals("Not loaded", tagText(setupFileNameTag("bin")), "the BIN card before the BIN is opened again")
            openCard("bin", opened.bin)
            s.awaitShownMatchesDisk()
            waitFor(10_000) { textsByTag(ROW_NAME) == configured }
            assertEquals(configured, textsByTag(ROW_NAME), "the map definitions as the user left them")
            assertCheckedCount()
            assertContentEquals(onDisk, s.bytes(), "opening the BIN again must not change it")
            test()
        }
    }

    /**
     * A closed app holds nothing of the BIN, but the parsers here live as long as the test JVM, and to them the same
     * path chosen twice is no change. So they are given a blank file of the same size and then no BIN: what the
     * screens show after the BIN card is used again can only have been read from disk again.
     */
    private fun forgetBin(s: ReplaySession) {
        val blank = File(s.binFile.parentFile, "blank.bin")
        blank.writeBytes(ByteArray(s.bytes().size))
        val held = s.shown
        // Since the fix for another pair's map list passing the load barrier, choosing a BIN empties the list at
        // once, so a changed list no longer shows that the blank BIN was read; the list's source does.
        val source = ReplayHarness.mapSource()
        fun blankRead() = if (source == null) s.shown !== held else source.value?.canonicalFile == blank.canonicalFile
        s.fixture.controller.setWorkingBin(blank)
        val deadline = System.currentTimeMillis() + ReplayHarness.DEFAULT_TIMEOUT_MS
        while (!blankRead()) {
            assertTrue(System.currentTimeMillis() < deadline, "the app never read the blank BIN")
            Thread.sleep(50)
        }
        s.fixture.openCar?.let { car ->
            s.fixture.store.updateCar(car.id) { it.copy(workingBin = null) }
        }
    }

    /** The user's way in: the platform in the rail, then the definition card and the BIN card on Configuration. */
    private fun ComposeUiTest.openFiles(platform: EcuPlatform, opened: Opened) {
        useOpenCar(platform)
        openRail("Setup")
        openCard(opened.kind, opened.def)
        if (opened.kind == "kp") {
            ConfigurationW6.awaitKpDefinitions(opened.def)
        } else {
            val names = XdfParser.parseToList(ByteArrayInputStream(opened.def.readBytes())).second.map { it.tableName }
            await("the app to parse ${opened.def.name}") {
                opened.session.fixture.calibration.state.value.xdfDefinitions.map { it.tableName } == names
            }
        }
        openCard("bin", opened.bin)
        opened.session.awaitShownMatchesDisk()
        waitForIdle()
        // The platform's default profile applies itself once both files are in.
        val applied = waitFor(60_000) {
            if (platform == EcuPlatform.MOTRONIC) opened.session.fixture.findMap(CalibrationMapSlot.MLHFM) != null
            else rowNames().any { it != "Not found" }
        }
        if (!applied) {
            val row = if (platform == EcuPlatform.MOTRONIC) "MLHFM" else "KFZW"
            throw AssertionError(
                "The default profile did not appear in Setup: ${tagText("config-map-count")}; " +
                    "$row row ${tagText("$ROW_NAME$row")}; ${opened.session.shown.size} maps in the BIN list",
            )
        }
    }

    private fun ComposeUiTest.openCard(kind: String, file: File) {
        onNodeWithTag(setupOpenTag(kind)).performScrollTo().performClick()
        waitForIdle()
        assertEquals(file.name, tagText(setupFileNameTag(kind)), "the $kind card after opening")
    }

    // ── the map definitions and the picker ────────────────────────────────

    private fun ComposeUiTest.rowNames(): List<String> =
        textsByTag(ROW_NAME).filterKeys { it != "${ROW_NAME}KFURL" }.values.toList()

    private fun ComposeUiTest.assertKfzwRow(name: String, unit: String) {
        waitFor(10_000) { tagText("${ROW_NAME}KFZW") == name }
        assertEquals(name, tagText("${ROW_NAME}KFZW"), "the KFZW row's definition")
        assertEquals(unit, tagText("config-map-row-unit-KFZW"), "the KFZW row's unit")
    }

    private fun BinPair.publicSetupCount(): String? = when (xdfPath) {
        "example/motronic/06A906018CG.xdf" -> "1 of 6 read and written back"
        "example/med9/1K090711S.xdf" -> "11 of 20 read and written back"
        else -> null
    }

    private fun ComposeUiTest.assertCheckedCount(expected: String? = null) {
        fun unavailable() = onAllNodes(hasTestTag("config-map-check-unavailable")).fetchSemanticsNodes().isNotEmpty()
        assertTrue(waitFor(30_000) {
            tagText("config-map-count").endsWith(" read and written back") || unavailable()
        }, "Setup did not show the write-back result")
        val text = tagText("config-map-count")
        if (expected != null) assertEquals(expected, text)
        if (!unavailable()) assertSetupCountMatchesRows()
    }

    /**
     * Under the KFZW row, why the profile left it Undefined ([reason]), and under the rows the profile's switch
     * maps the definition file does not have; neither line where there is nothing to say. Both wrap, not clip.
     */
    private fun ComposeUiTest.assertUnresolvedReasons(reason: String?, missingSwitchMaps: List<String>) {
        if (reason == null) {
            onNodeWithTag(KFZW_REASON).assertDoesNotExist()
        } else {
            onNodeWithTag(KFZW_REASON).performScrollTo().assertIsDisplayed()
            assertEquals(reason, tagText(KFZW_REASON), "why the KFZW row is Undefined")
            assertNotClipped(KFZW_REASON)
        }
        if (missingSwitchMaps.isEmpty()) {
            onNodeWithTag(SWITCH_REASON).assertDoesNotExist()
        } else {
            onNodeWithTag(SWITCH_REASON).performScrollTo().assertIsDisplayed()
            val said = tagText(SWITCH_REASON)
            assertTrue(said.startsWith("This definition file has no table for these KFZW switch maps"), said)
            assertEquals(
                missingSwitchMaps, Regex("\"([^\"]*)\"").findAll(said).map { it.groupValues[1] }.toList(),
                "the switch-map tables named"
            )
            assertNotClipped(SWITCH_REASON)
        }
    }

    private fun ComposeUiTest.assertNotClipped(tag: String) {
        val layouts = mutableListOf<TextLayoutResult>()
        onNodeWithTag(tag).performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(layouts) }
        assertTrue(!layouts.single().hasVisualOverflow, "the text of $tag is clipped")
    }

    private fun ComposeUiTest.openPicker(row: String) {
        onNodeWithTag("config-map-select-$row").performScrollTo().performClick()
        waitForIdle()
        onNodeWithText("Select $row").assertExists()
    }

    private fun ComposeUiTest.closePicker() {
        onNode(hasText("Cancel") and hasClickAction()).performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.filterPicker(text: String) {
        onNode(hasSetTextAction() and hasText("Filter")).performTextReplacement(text)
        waitForIdle()
    }

    /** Every table name the open picker offers with an empty filter. */
    private fun ComposeUiTest.pickerNames(): Set<String> {
        filterPicker("")
        val items = SemanticsMatcher("a picker item") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith(ITEM) == true
        }
        return scrollThrough(onNodeWithTag("map-picker-list")) {
            onAllNodes(items).fetchSemanticsNodes().map { it.config[SemanticsProperties.TestTag].removePrefix(ITEM) }
        }.toSet()
    }

    /** Scrolls a lazy list from top to end, collecting what [visible] reads at each stop. */
    private fun ComposeUiTest.scrollThrough(
        list: androidx.compose.ui.test.SemanticsNodeInteraction,
        visible: () -> List<String>
    ): List<String> {
        val all = LinkedHashSet<String>()
        var index = 0
        while (index < 20_000 && runCatching { list.performScrollToIndex(index) }.isSuccess) {
            waitForIdle()
            val now = visible()
            all += now
            // Overlap one entry, so none is skipped between stops.
            index += maxOf(1, now.size - 1)
        }
        assertTrue(index < 20_000, "the list never ended")
        return all.toList()
    }

    private fun assertKpList(kp: File, listed: Set<String>) {
        val names = ConfigurationW6.kpNames(kp)
        assertEquals(emptyList(), names.present.filter { it !in listed }, "maps of ${kp.name} the picker does not offer")
        assertEquals(emptyList(), names.absent.filter { it in listed }, "maps ${kp.name} does not hold")
        val export = ConfigurationW6.winOlsExport(kp)
        if (export == null) {
            val text = ConfigurationW6.kpText(kp)
            assertEquals(emptyList(), listed.filter { it !in text }.take(5), "picker entries that are nowhere in ${kp.name}")
        } else {
            assertEquals(emptyList(), (export.required - listed).take(10), "WinOLS-exported maps the picker does not offer")
            assertEquals(emptyList(), (listed - export.all).take(10), "picker entries that WinOLS does not export")
        }
    }

    private fun ComposeUiTest.assertMapList(pair: BinPair, plan: ConfigurationW6.Plan) {
        openPicker(if (plan.platform == EcuPlatform.MOTRONIC) "MLHFM" else "KFZW")
        if (plan.nyet) onNodeWithText("No matching definitions.").assertExists()
        val listed = pickerNames()
        closePicker()
        if (pair.isKp) {
            assertKpList(pair.xdf, listed)
        } else {
            val titles = ConfigurationW6.xdfTitles(pair.xdf)
            val offered = listed.mapTo(HashSet()) { it.trim().lowercase() }
            assertEquals(emptyList(), (titles - offered).take(5), "tables of ${pair.xdf.name} the picker does not offer")
            assertEquals(emptyList(), (offered - titles).take(5), "picker entries that are not tables of ${pair.xdf.name}")
        }
    }

    private fun ComposeUiTest.pickKfzw(table: String, unit: String) {
        openPicker("KFZW")
        filterPicker(table)
        onAllNodes(hasTestTag("$ITEM$table"))[0].performClick()
        onNodeWithTag("map-picker-set").performClick()
        waitForIdle()
        assertKfzwRow(table, unit)
    }

    // ── reading ───────────────────────────────────────────────────────────

    private fun ComposeUiTest.assertReadings(pair: BinPair, plan: ConfigurationW6.Plan, opened: Opened, kfzw: ConfigurationW6.Kfzw?) {
        if (plan.platform == EcuPlatform.MOTRONIC) {
            assertMotronicMlhfm(opened.session)
            onNodeWithTag("rail-sub-Torque & Timing").assertDoesNotExist()
            return
        }
        openStep(CalibrationStepId.TORQUE_TIMING, "KFZW")
        if (kfzw != null) {
            assertEquals(kfzw.x0, tagText("kfzw-calculated-x-0"), "KFZW first load breakpoint")
            kfzw.xLast?.let { assertEquals(it, tagText("kfzw-calculated-x-11"), "KFZW last load breakpoint") }
            assertEquals(kfzw.y0, tagText("kfzw-calculated-y-0"), "KFZW first rpm breakpoint")
            assertEquals(kfzw.z00, tagText("kfzw-calculated-cell-0-0"), "KFZW z[0][0]")
            val cell = kfzw.cell
            assertEquals(cell.shown, tagText("kfzw-calculated-cell-${cell.row}-${cell.col}"), "KFZW z[${cell.row}][${cell.col}]")
            if (pair.binPath == ME7_BIN) assertAgainstDamos(opened.session.bytes())
        }
        plan.refusal?.let {
            onNodeWithText(it).assertExists()
            onNode(pageWriteMatcher and isEnabled()).assertDoesNotExist()
        }
        if (plan.nyet) assertNyetKfmirl(plan)
    }

    /** On the 0002 BIN the screen's KFZW is also read with Bosch's own addresses and scales. */
    private fun ComposeUiTest.assertAgainstDamos(bin: ByteArray) {
        val (offset, perCount) = ConfigurationW6.damosSignedMap(PrivateTestData.file(DAMOS), "KFZW")
        assertEquals(0x11C72, offset, "KFZW address in DAMOS")
        fun near(what: String, expected: Double, tag: String) {
            val shown = tagText(tag).toDouble()
            // The XDF rounds the DAMOS load scale 191.3/255 to 0.75.
            assertTrue(abs(shown - expected) <= abs(expected) * 5e-4 + 1e-9, "$what: DAMOS $expected, screen $shown")
        }
        near("z[0][0]", bin[offset].toInt() * perCount, "kfzw-calculated-cell-0-0")
        near("z[0][8]", bin[offset + 8].toInt() * perCount, "kfzw-calculated-cell-0-8")
        // SNM16ZUUB 0x100C1 and SRL12ZUUB 0x100FE: a count byte, then the breakpoints.
        near("rpm[0]", bin.u8(0x100C2) * 10200.0 / 255, "kfzw-calculated-y-0")
        near("load[0]", bin.u8(0x100FF) * 191.3 / 255, "kfzw-calculated-x-0")
        near("load[11]", bin.u8(0x100FF + 11) * 191.3 / 255, "kfzw-calculated-x-11")
    }

    private fun ComposeUiTest.assertNyetKfmirl(plan: ConfigurationW6.Plan) {
        openStep(CalibrationStepId.TORQUE_TIMING, "KFMIRL")
        for ((r, c, shown) in ConfigurationW6.NYET_KFMIRL_CELLS) {
            assertEquals(shown, tagText("kfmirl-calculated-cell-$r-$c"), "KFMIRL z[$r][$c]")
        }
        if (plan.kfmirlAxes) {
            assertEquals(ConfigurationW6.NYET_KFMIRL_X0, tagText("kfmirl-calculated-x-0"), "KFMIRL x[0]")
            assertEquals(ConfigurationW6.NYET_KFMIRL_X11, tagText("kfmirl-calculated-x-11"), "KFMIRL x[11]")
            assertEquals(ConfigurationW6.NYET_KFMIRL_Y0, tagText("kfmirl-calculated-y-0"), "KFMIRL y[0]")
        }
        onNodeWithText(ConfigurationW6.NO_KFMIOP).assertExists()
        onNode(pageWriteMatcher and isEnabled()).assertDoesNotExist()
    }

    /** No Motronic screen shows MLHFM without logs, so its values are read from the map list the screens use. */
    private fun assertMotronicMlhfm(s: ReplaySession) {
        val def: TableDefinition = s.fixture.findMap(CalibrationMapSlot.MLHFM)!!.first
        assertEquals("MLHFM", def.tableName)
        val z = s.shown(def).zAxis
        assertEquals(256, z.size, "MLHFM rows")
        for ((row, kgh) in ConfigurationW6.MOTRONIC_MLHFM) assertEquals(kgh, z[row][0], 1e-9, "MLHFM[$row]")
    }

    // ── writing ───────────────────────────────────────────────────────────

    /** Types [text] into the cell on the KFZW screen, writes, and checks status, bytes and the re-read screen. */
    private fun ComposeUiTest.writeCell(
        plan: ConfigurationW6.Plan, opened: Opened, cell: ConfigurationW6.Cell, text: String, stored: Int, stock: ByteArray
    ) {
        val s = opened.session
        val before = s.bytes()
        val switchScreen = plan.keepAxisMaxLoad != null
        plan.keepAxisMaxLoad?.let {
            onNodeWithTag("kfzw-switch-target-max-load").performTextReplacement(it)
            waitForIdle()
        }
        val tag = "kfzw-calculated-cell-${cell.row}-${cell.col}"
        editCell(tag, text)
        assertEquals(text, tagText(tag), "the typed value")
        pageWriteButton().assertIsEnabled().performClick()
        waitForIdle()
        onNodeWithTag("write-confirm-yes").performClick()
        waitForIdle()
        assertEquals("Written successfully", pageStatus(), "write status")

        val after = s.bytes()
        assertEquals(stored, after.u8(cell.offset), "byte at 0x${cell.offset.toString(16)}")
        assertEquals(listOf(cell.offset), SweepOracles.nonChecksumChangedOffsets(before, after), "only that cell's byte changes")
        assertEquals(
            if (stored == cell.stored) emptyList() else listOf(cell.offset),
            SweepOracles.nonChecksumChangedOffsets(stock, after), "bytes that differ from the original BIN"
        )

        val def = if (plan.kfzw != null) s.fixture.findMap(CalibrationMapSlot.KFZW)!!.first else error("no KFZW")
        s.awaitShownMatchesDisk(listOf(def))
        waitForIdle()
        assertEquals(text, tagText("kfzw-calculated-cell-${cell.row}-${cell.col}"), "the re-read KFZW")
    }

    // ── small helpers ─────────────────────────────────────────────────────

    private fun ByteArray.u8(at: Int) = this[at].toInt() and 0xFF

    private fun SemanticsNode.firstText(): String? = config.getOrNull(SemanticsProperties.Text)?.firstOrNull()?.text

    /** Waits for work on the app's background threads to reach the screen. */
    private fun ComposeUiTest.waitFor(timeoutMs: Long, condition: ComposeUiTest.() -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            waitForIdle()
            if (condition()) return true
            Thread.sleep(50)
        }
        return false
    }

    private fun ComposeUiTest.await(what: String, condition: ComposeUiTest.() -> Boolean) {
        assertTrue(waitFor(120_000, condition), "timed out waiting for $what")
    }
}

@OptIn(ExperimentalTestApi::class)
internal fun ComposeUiTest.assertSetupCountMatchesRows() {
    val count = tagText("config-map-count")
    val values = assertNotNull(Regex("""(\d+) of (\d+) read and written back""").matchEntire(count),
        "Setup must show a completed write-back count")
    val (written, total) = values.destructured
    val inPlate = hasAnyAncestor(hasTestTag("config-maps-in-definition"))
    val missing = onAllNodes(hasText("Not found") and inPlate, useUnmergedTree = true).fetchSemanticsNodes().size
    val failed = onAllNodes(hasTestTag("config-map-check-failed") and inPlate, useUnmergedTree = true)
        .fetchSemanticsNodes().size
    assertTrue(total.toInt() - written.toInt() == missing + failed, "Setup's count must agree with its missing and failed rows")
}

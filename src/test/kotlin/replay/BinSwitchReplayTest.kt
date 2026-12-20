package replay

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SkikoComposeUiTest
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import data.model.EcuPlatform
import data.parser.xdf.XdfParser
import domain.port.CalibrationMapSlot
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assumptions
import replay.AxisRescalerKfzwSession.openRail
import replay.AxisRescalerKfzwSession.openTab
import replay.AxisRescalerKfzwSession.tagText
import replay.ComposeInteractions.editCell
import ui.components.LocalFileChooser
import ui.navigation.NavigationState
import ui.screens.axisrescaler.InMemoryClipboard
import java.io.ByteArrayInputStream
import java.io.File
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.Duration.Companion.minutes
import support.runReplayUiTest

/**
 * Switching from one BIN to another with the app open, from the BIN card on Configuration and from File > Open Bin.
 * Until the new file has been read, the screens must not show the previous file's maps under the new file's name:
 * a write from them would go to the new file with values and definitions read from the old one.
 *
 * The 551M 0002 BIN with the 2019 XDF. KFZW z[0][8] is the signed byte at 0x11C7A x 0.75 (derivation in
 * [ConfigurationW6]): `f2` = -14 -> -10.5. The second BIN is a copy with that one byte set by hand to `f3` = -13 ->
 * -9.75.
 */
@OptIn(ExperimentalTestApi::class)
class BinSwitchReplayTest : ReplayTestBase() {

    private companion object {
        val WINDOW = Size(1800f, 2000f)
        const val XDF = "example/me7/xdf/8D0907551M-20190711.xdf"
        const val BIN = "example/me7/bin/8D0907551M-0002.bin"
        const val OFFSET = 0x11C7A
        const val CELL = "kfzw-input-cell-0-8"

        // 1K090711S.xdf "Ignition Timing KFZW_0_A": z 0x1C8724, signed byte x 0.75; z[0][4] = `fd` = -3 -> -2.25.
        // The second BIN has `fc` = -4 -> -3 there (derivation in [ConfigurationW6]).
        const val MED9_XDF = "example/med9/1K090711S.xdf"
        const val MED9_BIN = "example/med9/MED9_STOCK.bin"
        const val MED9_OFFSET = 0x1C8728
        const val MED9_CELL = "kfzw-input-cell-0-4"
    }

    /** The XDF, the BIN as shipped and the second BIN, as private copies. */
    private class Files3(val dir: File, val xdf: File, val first: File, val second: File) {
        val names = XdfParser.parseToList(ByteArrayInputStream(xdf.readBytes())).second.map { it.tableName }
        fun session(bin: File) = ReplaySession(dir, xdf, bin, names, ReplayHarness.DEFAULT_TIMEOUT_MS)
    }

    @Test
    fun `another BIN chosen from the BIN card does not show the previous file's maps while it is read`() =
        withFiles(draftIsSecond = true) { files ->
            val original = files.first.readBytes()
            val chooser = FakeFileChooser(openAnswers = listOf(files.xdf, files.first, files.second, files.second))
            val second = files.session(files.second)
            val asChosen = files.second.readBytes()

            app(chooser) {
                openFirst(files)
                openKfzw()
                assertEquals("-10.5", tagText(CELL), "KFZW z[0][8] of ${files.first.name}")

                // A slow read: the app's parser is held off while the user picks the other file.
                val mutex = assertNotNull(ReplayHarness.parseMutex(), "BinParser's parse lock")
                runBlocking { mutex.lock() }
                try {
                    openRail("Setup")
                    openCard("bin", files.second)
                    openKfzw()
                    assertNoPreviousMaps(files.second)
                } finally {
                    mutex.unlock()
                }

                second.awaitShownMatchesDisk()
                await("KFZW of ${files.second.name}") { onAllNodesWithTag(CELL).fetchSemanticsNodes().isNotEmpty() }
                assertEquals("-9.75", tagText(CELL), "KFZW z[0][8] of ${files.second.name}")

                // Typed back to the first file's value and written: it goes to the second file.
                editCell(CELL, "-10.5")
                onNodeWithTag("kfzw-write-button").assertIsEnabled().performClick()
                waitForIdle()
                onNodeWithTag("write-confirm-yes").performClick()
                waitForIdle()
                assertEquals("Written successfully", tagText("kfzw-write-status"), "write status")
                val written = files.second.readBytes()
                assertEquals(0xF2, written[OFFSET].toInt() and 0xFF, "byte at 0x11C7A")
                assertEquals(listOf(OFFSET), SweepOracles.nonChecksumChangedOffsets(asChosen, written), "only that cell's byte")
                assertContentEquals(original, files.first.readBytes(), "the first file")
                second.awaitShownMatchesDisk(listOf(assertNotNull(ReplayHarness.currentFixture().findMap(CalibrationMapSlot.KFZW)).first))
                waitForIdle()
                openTab("KFZW (Comparison)")
                assertEquals("-10.5", tagText("kfzw-original-cell-0-8"), "the re-read KFZW")
            }

            // The app closed and opened again, and the second file chosen from its card.
            val active = ReplayHarness.currentFixture()
            active.openCar?.let { car -> active.store.updateCar(car.id) { it.copy(workingBin = null) } }
            app(chooser) {
                openRail("Setup")
                openCard("bin", files.second)
                second.awaitShownMatchesDisk()
                openKfzw()
                await("KFZW after reopening") { onAllNodesWithTag(CELL).fetchSemanticsNodes().isNotEmpty() }
                assertEquals("-10.5", tagText(CELL), "KFZW z[0][8] after reopening")
                assertContentEquals(original, files.second.readBytes(), "the second file, with its byte put back")
            }
        }

    @Test
    fun `File Open Bin with a file that cannot be read does not leave the previous file's maps up`() =
        withFiles { files ->
            val untouched = files.second.readBytes()
            val original = files.first.readBytes()
            app(FakeFileChooser(openAnswers = listOf(files.xdf, files.first))) {
                openFirst(files)
                openKfzw()
                assertEquals("-10.5", tagText(CELL), "KFZW z[0][8] of ${files.first.name}")
                var unreadable: support.UnreadableFile.Unreadable? = null
                try {
                    unreadable = support.UnreadableFile.make(files.second)
                    Assumptions.assumeFalse(unreadable!!.skipped, "this user can read any file")
                    // File > Open Bin (Main.kt), a menu outside MxTApp: the KFZW screen stays open.
                    ReplayHarness.currentFixture().controller.setWorkingBin(files.second)
                    waitFor(10_000) { onAllNodesWithTag(CELL).fetchSemanticsNodes().isEmpty() }
                    assertNoPreviousMaps(files.second)
                } finally {
                    unreadable?.close()
                }
            }
            assertContentEquals(original, files.first.readBytes(), "the first file")
            assertContentEquals(untouched, files.second.readBytes(), "the file that could not be read")
        }

    /**
     * A re-read of the first file that is still in progress when another BIN is chosen (here: the re-read after a
     * write, held at the parser) must not put the first file's maps back under the new file's name.
     */
    @Test
    fun `a read of the previous BIN still in progress does not put its maps back under the file chosen since`() =
        withFiles { files ->
            app(FakeFileChooser(openAnswers = listOf(files.xdf, files.first))) {
                openFirst(files)
                openKfzw()
                assertEquals("-10.5", tagText(CELL), "KFZW z[0][8] of ${files.first.name}")

                val mutex = assertNotNull(ReplayHarness.parseMutex(), "BinParser's parse lock")
                runBlocking { mutex.lock() }
                var held = true
                var unreadable: support.UnreadableFile.Unreadable? = null
                try {
                    // A write to the first file: the app's re-read of it starts and is held at the parser.
                    editCell(CELL, "-9.75")
                    onNodeWithTag("kfzw-write-button").assertIsEnabled().performClick()
                    waitForIdle()
                    onNodeWithTag("write-confirm-yes").performClick()
                    waitForIdle()
                    assertEquals("Written successfully", tagText("kfzw-write-status"), "write status")
                    assertEquals(0xF3, files.first.readBytes()[OFFSET].toInt() and 0xFF, "byte at 0x11C7A")
                    Thread.sleep(1_000)

                    unreadable = support.UnreadableFile.make(files.second)
                    Assumptions.assumeFalse(unreadable!!.skipped, "this user can read any file")
                    // File > Open Bin (Main.kt), a menu outside MxTApp: the KFZW screen stays open.
                    ReplayHarness.currentFixture().controller.setWorkingBin(files.second)
                    waitFor(10_000) { onAllNodesWithTag(CELL).fetchSemanticsNodes().isEmpty() }
                    assertNoPreviousMaps(files.second)

                    // The held re-read of the first file ends. The parse lock is fair, so taking it twice more
                    // returns only after every read that was waiting has run.
                    mutex.unlock()
                    held = false
                    repeat(2) { runBlocking { mutex.lock() }; mutex.unlock() }
                    waitFor(2_000) { onAllNodesWithTag(CELL).fetchSemanticsNodes().isNotEmpty() }
                    assertNoPreviousMaps(files.second)
                } finally {
                    if (held) mutex.unlock()
                    unreadable?.close()
                }
            }
        }

    /** MED9's switch-map KFZW screen keeps its own editable copy of each switch map. */
    @Test
    fun `File Open Bin on the open switch-map KFZW screen replaces the previous file's switch maps`() =
        withFiles(MED9_XDF, MED9_BIN, MED9_OFFSET, 0xFD, 0xFC, family = EcuPlatform.MED9) { files ->
            val original = files.first.readBytes()
            val chosen = files.second.readBytes()
            app(FakeFileChooser(openAnswers = listOf(files.xdf, files.first))) {
                openFirst(files, EcuPlatform.MED9) {
                    ReplayHarness.currentFixture().calibration.kfzwSwitchMaps().any { it.second != null }
                }
                openKfzw()
                assertEquals("-2.25", tagText(MED9_CELL), "KFZW z[0][4] of ${files.first.name}")

                val mutex = assertNotNull(ReplayHarness.parseMutex(), "BinParser's parse lock")
                runBlocking { mutex.lock() }
                try {
                    // File > Open Bin (Main.kt), a menu outside MxTApp: the KFZW screen stays open.
                    ReplayHarness.currentFixture().controller.setWorkingBin(files.second)
                    waitFor(10_000) { onAllNodesWithTag(MED9_CELL).fetchSemanticsNodes().isEmpty() }
                    assertNoPreviousMaps(files.second, MED9_CELL, "kfzw-switch-write-button")
                } finally {
                    mutex.unlock()
                }

                files.session(files.second).awaitShownMatchesDisk()
                await("KFZW of ${files.second.name}") { onAllNodesWithTag(MED9_CELL).fetchSemanticsNodes().isNotEmpty() }
                assertEquals("-3", tagText(MED9_CELL), "KFZW z[0][4] of ${files.second.name}")
            }
            assertContentEquals(original, files.first.readBytes(), "the first file")
            assertContentEquals(chosen, files.second.readBytes(), "nothing was written")
        }

    /**
     * #199: the switch-map screen keeps its own editable copy of each switch map. When the new file's maps are
     * published before any frame has seen the emptied list, the copies must still be dropped: they belong to the file
     * they were made from. The UI clock is held while the file is read, so the empty list is never composed.
     */
    @Test
    fun `a switch-map list replaced before a frame saw it empty replaces the previous file's switch maps`() =
        withFiles(MED9_XDF, MED9_BIN, MED9_OFFSET, 0xFD, 0xFC, family = EcuPlatform.MED9) { files ->
            val original = files.first.readBytes()
            val chosen = files.second.readBytes()
            app(FakeFileChooser(openAnswers = listOf(files.xdf, files.first))) {
                openFirst(files, EcuPlatform.MED9) {
                    ReplayHarness.currentFixture().calibration.kfzwSwitchMaps().any { it.second != null }
                }
                openKfzw()
                assertEquals("-2.25", tagText(MED9_CELL), "KFZW z[0][4] of ${files.first.name}")

                mainClock.autoAdvance = false
                try {
                    ReplayHarness.currentFixture().controller.setWorkingBin(files.second)
                    // The app's parser reads the file on its own threads; no frame is composed meanwhile.
                    val deadline = System.currentTimeMillis() + 120_000
                    while (true) {
                        val calState = ReplayHarness.currentFixture().calibration.state.value
                        if (calState.mapSource == files.second &&
                            calState.tables.any { it.second.zAxis.getOrNull(0)?.getOrNull(4) == -3.0 }
                        ) break
                        assertTrue(System.currentTimeMillis() < deadline, "the app never published ${files.second.name}'s maps")
                        Thread.sleep(20)
                    }
                } finally {
                    mainClock.autoAdvance = true
                }
                waitForIdle()
                files.session(files.second).awaitShownMatchesDisk()
                await("KFZW of ${files.second.name}") { onAllNodesWithTag(MED9_CELL).fetchSemanticsNodes().isNotEmpty() }
                assertEquals("-3", tagText(MED9_CELL), "KFZW z[0][4] of ${files.second.name}, not the previous file's copy")
            }
            assertContentEquals(original, files.first.readBytes(), "the first file")
            assertContentEquals(chosen, files.second.readBytes(), "nothing was written")
        }

    // ── helpers ───────────────────────────────────────────────────────────

    private fun withFiles(
        xdfPath: String = XDF,
        binPath: String = BIN,
        offset: Int = OFFSET,
        shipped: Int = 0xF2,
        changed: Int = 0xF3,
        family: EcuPlatform = EcuPlatform.ME7,
        draftIsSecond: Boolean = false,
        block: (Files3) -> Unit
    ) = ConfigurationW6.withOwnPreferences {
        val xdf = ReplayFixtures.file(xdfPath)
        val bin = ReplayFixtures.file(binPath)
        ReplayFixtures.require(xdf)
        ReplayFixtures.require(bin)
        val dir = Files.createTempDirectory("mxt-bin-switch").toFile()
        try {
            val first = bin.copyTo(dir.resolve(bin.name))
            val second = bin.copyTo(dir.resolve("${bin.nameWithoutExtension} second.bin"))
            val bytes = second.readBytes()
            assertEquals(shipped, bytes[offset].toInt() and 0xFF, "the BIN is not the one the expected values are derived from")
            bytes[offset] = changed.toByte()
            second.writeBytes(bytes)
            // The file the user writes to is the draft of a car made from a copy of it (see DraftSessions);
            // the other is a plain file the BIN card can open and the write target refuses.
            val source = (if (draftIsSecond) second else first).let { it.copyTo(dir.resolve("r0-${it.name}")) }
            val origin = DraftSessions.startCar(dir, source, data.project.CarDefinitions(), family)
            val draftBin = origin.draft.binFile
            block(
                Files3(
                    dir, xdf.copyTo(dir.resolve(xdf.name)),
                    if (draftIsSecond) first else draftBin, if (draftIsSecond) draftBin else second
                )
            )
            assertEquals(origin.sourceSha256, DraftSessions.sha256(origin.r0), "R0 keeps the bytes the car was made from")
        } finally {
            dir.deleteRecursively()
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

    /** The platform, then the XDF and the first BIN from their cards; the default profile applies itself. */
    private fun ComposeUiTest.openFirst(
        files: Files3,
        platform: EcuPlatform = EcuPlatform.ME7,
        profileApplied: () -> Boolean = { ReplayHarness.currentFixture().findMap(CalibrationMapSlot.KFZW) != null }
    ) {
        useOpenCar(platform)
        openRail("Setup")
        openCard("xdf", files.xdf)
        await("the app to parse ${files.xdf.name}") {
            ReplayHarness.currentFixture().calibration.state.value.xdfDefinitions.map { it.tableName } == files.names
        }
        openCard("bin", files.first)
        files.session(files.first).awaitShownMatchesDisk()
        await("the default profile") { profileApplied() }
    }

    private fun ComposeUiTest.openCard(kind: String, file: File) {
        onNodeWithTag("config-file-open-$kind").performScrollTo().performClick()
        waitForIdle()
        assertEquals(file.name, tagText("config-file-name-$kind"), "the $kind card after opening")
    }

    private fun ComposeUiTest.openKfzw() {
        openRail("Calibration")
        openTab("KFZW")
    }

    /** The KFZW screen while [chosen] has not been read: its own "no map" state, and nothing to write. */
    private fun ComposeUiTest.assertNoPreviousMaps(
        chosen: File, cell: String = CELL, writeButton: String = "kfzw-write-button"
    ) {
        waitForIdle()
        if (onAllNodesWithTag(cell).fetchSemanticsNodes().isNotEmpty()) {
            fail("'${chosen.name}' is the chosen BIN, but the KFZW tab still shows the previous file's $cell: ${tagText(cell)}")
        }
        onNodeWithText("No map loaded").assertExists()
        onNodeWithTag(writeButton).assertIsNotEnabled()
    }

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

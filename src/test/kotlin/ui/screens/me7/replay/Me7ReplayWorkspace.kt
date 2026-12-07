package ui.screens.me7.replay

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.preferences.platform.EcuPlatformPreference
import data.profile.ConfigurationProfile
import data.profile.ProfileManager
import domain.math.map.Map3d
import kotlinx.serialization.json.Json
import java.io.File
import kotlin.test.assertTrue
import kotlin.test.fail
import replay.ReplayFixtures
import replay.DraftSessions
import replay.ReplayHarness
import replay.ReplaySession
import support.GlobalTestStateSnapshot

/**
 * ME7 551M (and 404E) fixture and profile helpers for real-wiring tests that extend
 * [replay.ReplayTestBase]. Not a base class: ReplayTestBase owns the wiring lifecycle
 * (parser collectors started before and stopped after every test); a test loads a
 * workspace here and calls [close] from its own @AfterTest.
 *
 * The XDF and BIN are loaded the way the app loads them: [ReplayHarness.open] sets
 * XdfFilePreferences/BinFilePreferences to private copies and waits until the app's
 * map list equals a decode of the copy. No setMapListForTesting /
 * setTableDefinitionsForTesting.
 */
class Me7ReplayWorkspace(private val platform: EcuPlatform = EcuPlatform.ME7) {

    companion object {
        const val STOCK_XDF = "example/me7/xdf/8D0907551M-20190711.xdf"
        const val XDF_16BIT = "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf"
        const val STOCK_BIN = "example/me7/bin/8D0907551M-0002.bin"
        const val BIN_16BIT = "example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin"

        private val profileJson = Json { ignoreUnknownKeys = true }
    }

    private var state: GlobalTestStateSnapshot? = null
    private var session: ReplaySession? = null

    /** The BIN the app has open: the harness's private copy (originals are never written). */
    val tempBin: File
        get() = session?.binFile ?: fail("no workspace loaded")

    /** Loads [xdfRel] + a private copy of [binRel] through the app's preferences. */
    fun load(xdfRel: String, binRel: String) =
        load(ReplayFixtures.file(xdfRel), ReplayFixtures.file(binRel))

    /**
     * Loads [xdf] + a private copy of [bin] (already-resolved fixture files) with the
     * app switched to this workspace's platform. The first load snapshots the global
     * state the screens touch; [close] restores it.
     */
    fun load(xdf: File, bin: File) {
        if (state == null) state = GlobalTestStateSnapshot.capture()
        EcuPlatformPreference.platform = platform
        session?.close()
        val opened = DraftSessions.open(xdf.absoluteFile, bin.absoluteFile)
        session = opened
        assertTrue(opened.xdfLoaded, "the app never parsed ${xdf.name}")
    }

    /**
     * Deletes the open workspace's private copies. The app's file preferences still name
     * them, so a later XDF change re-runs BinParser's collector on a missing BIN file,
     * which parses nothing.
     */
    fun closeFiles() {
        session?.close()
        session = null
    }

    /** Deletes the private copies and restores the global state the first [load] captured. */
    fun close() {
        closeFiles()
        state?.restore()
        state = null
    }

    fun applyMBoxProfile() = applyBundledProfile("/profiles/MBox.mxtprofile.json")

    fun applyBundledProfile(resource: String) {
        val stream = ProfileManager::class.java.getResourceAsStream(resource)
            ?: fail("bundled profile resource missing: $resource")
        val profile = profileJson.decodeFromString(
            ConfigurationProfile.serializer(), stream.bufferedReader().readText()
        )
        ProfileManager.applyProfile(profile)
    }

    /** Polls the production mapList until [predicate] holds (background parse). */
    fun awaitMapList(
        timeoutMs: Long = 60_000,
        what: String = "mapList condition",
        predicate: (List<Pair<TableDefinition, Map3d>>) -> Boolean
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (predicate(BinParser.mapList.value)) return
            Thread.sleep(50)
        }
        fail("Timed out after ${timeoutMs}ms waiting for $what")
    }
}

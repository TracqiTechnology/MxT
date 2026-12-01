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
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.assertTrue
import kotlin.test.fail
import org.junit.jupiter.api.Tag
import replay.ReplayFixtures
import replay.ReplayHarness
import replay.ReplaySession
import support.GlobalTestStateSnapshot

/**
 * Base for real-wiring screen replay tests: the XDF and BIN are loaded exactly the way
 * the app loads them — XdfParser/BinParser collectors running, files set through
 * XdfFilePreferences/BinFilePreferences, background re-parse after every BinWriter
 * write. No setMapListForTesting / setTableDefinitionsForTesting.
 *
 * The wiring is #125's: [ReplayHarness] starts the collectors once per JVM and never
 * stops them, and [ReplayHarness.open] loads a private copy of the files and waits
 * until the app's map list equals a decode of that copy. These tests share the
 * replayTest JVM with the bug zoo, so they must never stop the collectors
 * (BinParser.stopCollectorsForTesting cancels the harness's too, and every later
 * zoo session then waits forever for a re-parse).
 */
@Tag("replay")
abstract class Me7ReplayTestBase {

    companion object {
        const val STOCK_XDF = "example/me7/xdf/8D0907551M-20190711.xdf"
        const val XDF_16BIT = "example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf"
        const val STOCK_BIN = "example/me7/bin/8D0907551M-0002.bin"
        const val BIN_16BIT = "example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin"

        val profileJson = Json { ignoreUnknownKeys = true }
    }

    private lateinit var state: GlobalTestStateSnapshot
    private var session: ReplaySession? = null

    /** The BIN the app has open: the harness's private copy (originals are never written). */
    protected val tempBin: File
        get() = session?.binFile ?: fail("no workspace loaded")

    /** The ECU platform the app is switched to before the workspace loads. */
    protected open val platform: EcuPlatform = EcuPlatform.ME7

    @BeforeTest
    open fun setUp() {
        ReplayHarness.ensureStarted()
        state = GlobalTestStateSnapshot.capture()
        EcuPlatformPreference.platform = platform
    }

    @AfterTest
    open fun tearDown() {
        session?.close()
        session = null
        state.restore()
    }

    /** Loads [xdfRel] + a private copy of [binRel] through the app's preferences. */
    protected fun loadWorkspace(xdfRel: String, binRel: String) =
        loadWorkspace(ReplayFixtures.file(xdfRel), ReplayFixtures.file(binRel))

    /** Loads [xdf] + a private copy of [bin] (already-resolved fixture files). */
    protected fun loadWorkspace(xdf: File, bin: File) {
        session?.close()
        val opened = ReplayHarness.open(xdf.absoluteFile, bin.absoluteFile)
        session = opened
        assertTrue(opened.xdfLoaded, "the app never parsed ${xdf.name}")
    }

    /**
     * Deletes the open workspace's private copies. The app's file preferences still name
     * them, so a later XDF change re-runs BinParser's collector on a missing BIN file,
     * which parses nothing.
     */
    protected fun closeWorkspace() {
        session?.close()
        session = null
    }

    protected fun applyMBoxProfile() = applyBundledProfile("/profiles/MBox.mxtprofile.json")

    protected fun applyBundledProfile(resource: String) {
        val stream = ProfileManager::class.java.getResourceAsStream(resource)
            ?: fail("bundled profile resource missing: $resource")
        val profile = profileJson.decodeFromString(
            ConfigurationProfile.serializer(), stream.bufferedReader().readText()
        )
        ProfileManager.applyProfile(profile)
    }

    /** Polls the production mapList until [predicate] holds (background parse). */
    protected fun awaitMapList(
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

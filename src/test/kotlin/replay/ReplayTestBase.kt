package replay

import data.model.EcuPlatform
import data.parser.a2l.A2lCalibrationParser
import data.parser.bin.BinParser
import data.parser.kp.KpHintParser
import data.parser.csv.WinOlsCsvParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.preferences.bin.BinFilePreferences
import data.preferences.platform.EcuPlatformPreference
import data.preferences.xdf.XdfFilePreferences
import data.profile.ConfigurationProfile
import data.profile.ProfileManager
import domain.math.map.Map3d
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Tag
import java.io.File
import java.io.RandomAccessFile
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Base class for real-wiring end-to-end tests (`./gradlew replayTest`, JUnit tag "replay").
 *
 * Unlike the injected-state screen test bases ([ui.screens.med17.Med17ScreenTestBase] and
 * friends, which call `setMapListForTesting` / `setTableDefinitionsForTesting`), this base
 * runs the app's own wiring from `Main.main()`:
 *
 *  - the five parser collectors are started (`XdfParser.init()`, `A2lCalibrationParser.init()`,
 *    `BinParser.init()`, `KpHintParser.init()`, `WinOlsCsvParser.init()`);
 *  - files are loaded by setting [XdfFilePreferences] / [BinFilePreferences], exactly as the
 *    file pickers do, and the test waits for the real background parse to publish;
 *  - a committed write ([data.writer.BinWriter]) emits a write event that makes
 *    `BinParser.init()`'s collector re-parse the file from disk and publish to
 *    [BinParser.mapList], which the screens collect — so the full
 *    edit → write → re-parse → screen-refresh loop is observable.
 *
 * Isolation: the A2L/KP/WinOls definition parsers have no stop hook, so replay tests run in
 * their own Gradle task/JVM (`replayTest`, excluded from `test`). [XdfParser] and [BinParser]
 * DO have stop hooks — their `stopCollectorsForTesting()` is called in teardown; each joins
 * any in-flight parse so a slow parse cannot publish into the next test's state.
 *
 * State: each test establishes its own state through [loadTune]. `GlobalTestStateSnapshot`
 * is deliberately not used here — a second capture/restore in one JVM corrupts the shared
 * ME7/MED17 log-header preference keys (see BinParserCollectorShutdownTest's comment).
 */
@Tag("replay")
abstract class ReplayTestBase {

    companion object {
        val PROJECT_ROOT: File = File(System.getProperty("user.dir"))
        const val AWAIT_TIMEOUT_MS = 60_000L

        /**
         * Timeout for waiting on the post-write re-parse inside a `runComposeUiTest` body.
         * Kept below the compose test body's own 60 s limit so a missing re-parse fails as
         * a ComposeTimeoutException at the wait, not as an opaque body timeout.
         */
        const val REPARSE_TIMEOUT_MS = 30_000L

        private val profileJson = Json { ignoreUnknownKeys = true }

        /** The collectors without a stop hook are started once per JVM and never stopped. */
        private var unstoppableCollectorsStarted = false

        @Synchronized
        internal fun startUnstoppableCollectorsOnce() {
            if (unstoppableCollectorsStarted) return
            A2lCalibrationParser.init()
            KpHintParser.init()
            WinOlsCsvParser.init()
            unstoppableCollectorsStarted = true
        }
    }

    /** Handle to a tune loaded through the app wiring. */
    class LoadedTune(
        /** The car's draft BIN, which the app wiring points at; writes land here. */
        val binFile: File,
        /** Temp copy of the XDF. */
        val xdfFile: File,
        /** The map list published by the real parse that satisfied the load predicate. */
        val mapList: List<Pair<TableDefinition, Map3d>>
    ) {
        fun findMap(title: String): Pair<TableDefinition, Map3d>? =
            mapList.find { it.first.tableName == title }
    }

    private val tempFiles = mutableListOf<File>()

    /** The car [loadTune] made from the BIN; its draft BIN is [LoadedTune.binFile]. */
    protected var draftCar: support.DraftTestCar? = null
        private set

    @BeforeTest
    fun startWiring() {
        startUnstoppableCollectorsOnce()
        // Start XdfParser/BinParser through the shared harness so its started flag
        // stays truthful for ReplayHarness/zoo tests running in the same JVM.
        // stopCollectorsForTesting() clears each parser's job list, so init() is
        // restartable; teardown tells the harness so its next ensureStarted() restarts.
        ReplayHarness.ensureStarted()
    }

    @AfterTest
    fun stopWiring() {
        // Joins in-flight (re-)parses so nothing publishes into the next test's state.
        BinParser.stopCollectorsForTesting()
        XdfParser.stopCollectorsForTesting()
        ReplayHarness.notifyCollectorsStopped()
        tempFiles.forEach { it.delete() }
        tempFiles.clear()
        draftCar?.close()
        draftCar = null
        // No car stays open (and recording) into the next test.
        data.project.CurrentProject.resetForTesting()
    }

    /**
     * Loads an XDF+BIN pair through the app wiring, exactly as a user would:
     * temp copies of both files (never the committed fixtures), platform preference,
     * [XdfFilePreferences] / [BinFilePreferences], then waits for the real parses.
     *
     * [xdfReady] / [mapsReady] must assert content unique to this file (a known map with a
     * known value), never mere non-emptiness, so a stale emission from a previous test
     * cannot satisfy them.
     */
    protected fun loadTune(
        platform: EcuPlatform,
        xdfSource: File,
        binSource: File,
        profileResource: String,
        xdfReady: (List<TableDefinition>) -> Boolean,
        mapsReady: (List<Pair<TableDefinition, Map3d>>) -> Boolean
    ): LoadedTune {
        assertTrue(xdfSource.exists(), "XDF fixture missing: ${xdfSource.absolutePath}")
        assertTrue(binSource.exists(), "BIN fixture missing: ${binSource.absolutePath}")

        val tempXdf = File.createTempFile("mxt-replay-", ".xdf").also { tempFiles += it }
        val tempBin = File.createTempFile("mxt-replay-", ".bin").also { tempFiles += it }
        xdfSource.copyTo(tempXdf, overwrite = true)
        binSource.copyTo(tempBin, overwrite = true)

        EcuPlatformPreference.platform = platform

        XdfFilePreferences.setFile(tempXdf)
        awaitFlow(
            XdfParser.tableDefinitions,
            "XdfParser.tableDefinitions for ${xdfSource.name}",
            xdfReady
        )

        // The BIN becomes a car's R0 and the session works on the car's draft: Drafts.open points
        // BinFilePreferences at the draft BIN, so every write of the test lands there.
        draftCar?.close()
        val car = support.DraftTestCar.start(tempBin, platform).also { draftCar = it }
        val draftBin = car.draftBin
        val maps = awaitFlow(
            BinParser.mapList,
            "BinParser.mapList for ${binSource.name}",
            mapsReady
        )

        // Apply the profile the same way the app's profile picker does; it resolves map
        // preferences against the table definitions the real parse just published.
        val stream = ProfileManager::class.java.getResourceAsStream(profileResource)
            ?: error("Profile not found on classpath: $profileResource")
        val profile = profileJson.decodeFromString(
            ConfigurationProfile.serializer(), stream.bufferedReader().readText()
        )
        ProfileManager.applyProfile(profile)

        return LoadedTune(draftBin, tempXdf, maps)
    }

    /** Waits (up to [timeoutMs]) for [flow] to emit a value satisfying [predicate]. */
    protected fun <T> awaitFlow(
        flow: StateFlow<T>,
        description: String,
        timeoutMs: Long = AWAIT_TIMEOUT_MS,
        predicate: (T) -> Boolean
    ): T = runBlocking {
        withTimeoutOrNull(timeoutMs) { flow.first { predicate(it) } }
            ?: fail("Timed out after ${timeoutMs}ms waiting for $description to satisfy its predicate")
    }

    private fun <T> awaitFlow(
        flow: StateFlow<T>,
        description: String,
        predicate: (T) -> Boolean
    ): T = awaitFlow(flow, description, AWAIT_TIMEOUT_MS, predicate)

    /**
     * Waits for the background re-parse that a committed write triggers
     * (BinWriter.writeEvents → BinParser.init() collector → [BinParser.mapList]).
     */
    protected fun awaitReparse(
        description: String,
        predicate: (List<Pair<TableDefinition, Map3d>>) -> Boolean
    ): List<Pair<TableDefinition, Map3d>> =
        awaitFlow(BinParser.mapList, "post-write re-parse: $description", predicate)

    /** Reads raw bytes from [file] at [address]. */
    protected fun readBinBytes(file: File, address: Long, length: Int): ByteArray {
        val bytes = ByteArray(length)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(address)
            raf.readFully(bytes)
        }
        return bytes
    }
}

package support

import data.model.EcuPlatform
import data.parser.xdf.TableDefinition
import data.preferences.SharedAxisPreferences
import data.preferences.platform.EcuPlatformPreference
import data.profile.ConfigurationProfile
import data.profile.ProfileManager
import domain.math.map.Map3d
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Tag
import replay.ReplayHarness
import replay.ReplaySession
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest

/**
 * Base for real-wiring end-to-end workflow tests (bug #13 operator requirement):
 * the XDF and BIN are loaded exactly the way the app does — through the file
 * preferences with XdfParser.init() and BinParser.init() collectors running
 * (via the #125 [ReplayHarness]). No setMapListForTesting /
 * setTableDefinitionsForTesting.
 *
 * On top of the harness this base sets the ECU platform, applies the fixture's
 * configuration profile (so the screens resolve their map preferences), and
 * snapshots/restores the process-wide state the screens touch.
 *
 * These tests run only under the `replayTest` Gradle task (@Tag("replay")):
 * the harness's parser collectors stay live for the rest of the JVM and must
 * never leak into the plain `test` task.
 */
@Tag("replay")
abstract class ReplaySessionTestBase {

    protected abstract val platform: EcuPlatform
    protected abstract val xdfFixture: File
    protected abstract val binFixture: File
    protected abstract val profileResource: String

    /** A table title that proves the fixture's defs + BIN were parsed. */
    protected abstract val kfmiopTitle: String

    companion object {
        private val profileJson = Json { ignoreUnknownKeys = true }
    }

    private lateinit var globalState: GlobalTestStateSnapshot
    protected lateinit var session: ReplaySession

    /** The private working copy of the BIN the app is editing. */
    protected val tempBinFile: File get() = session.binFile

    /** The untouched source BIN (never written by the harness or the tests). */
    protected val stockBinFile: File get() = binFixture

    @BeforeTest
    open fun setUp() {
        globalState = GlobalTestStateSnapshot.capture()
        // Bug #13: clear() keeps tombstones; start each test Empty.
        SharedAxisPreferences.setKfmiopEditedYAxis(null)
        SharedAxisPreferences.setKfmirlEditedYAxis(null)
        SharedAxisPreferences.setKfmiopEditedXAxis(null)
        SharedAxisPreferences.setKfmiopCalculatedMap(null)
        EcuPlatformPreference.platform = platform

        // Loads private copies through the production wiring and waits until
        // what the screens would show matches the bytes on disk.
        session = ReplayHarness.open(xdfFixture, binFixture)

        val stream = ProfileManager::class.java.getResourceAsStream(profileResource)
            ?: error("Profile not found on classpath: $profileResource")
        val profile = profileJson.decodeFromString(
            ConfigurationProfile.serializer(), stream.bufferedReader().readText()
        )
        ProfileManager.applyProfile(profile)
    }

    @AfterTest
    open fun tearDown() {
        if (::session.isInitialized) session.close()
        if (::globalState.isInitialized) globalState.restore()
    }

    protected fun mapListEntry(title: String): Pair<TableDefinition, Map3d> =
        session.shown(title)
}

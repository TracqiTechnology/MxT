package ui.screens.kfmirl

import data.model.EcuPlatform
import data.preferences.platform.EcuPlatformPreference
import data.profile.ConfigurationProfile
import data.profile.ProfileManager
import kotlinx.serialization.json.Json
import java.io.File
import java.io.RandomAccessFile
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import replay.DraftSessions
import replay.ReplayHarness
import replay.ReplaySession

/**
 * Real-wiring base for the KFMIRL E2E tests, built on the session replay
 * harness (PR #125): the XDF and BIN load through the file preferences with
 * XdfParser.init() / BinParser.init() collecting, exactly like Main.kt — no
 * setMapListForTesting / setTableDefinitionsForTesting. The screen under test
 * reads the parsed maps and writes to the session's private BIN copy; the
 * harness's own re-parse wait is available via [session].
 */
abstract class KfmirlRealWiringTestBase(
    private val platform: EcuPlatform,
    private val xdfProvider: () -> File,
    private val binProvider: () -> File,
    private val profileResource: String
) {
    companion object {
        private val profileJson = Json { ignoreUnknownKeys = true }
    }

    protected lateinit var session: ReplaySession
    protected val tempBinFile: File get() = session.binFile
    protected lateinit var stockBinFile: File

    @BeforeTest
    fun setUpRealWiring() {
        EcuPlatformPreference.platform = platform
        stockBinFile = binProvider()
        session = DraftSessions.open(xdfProvider(), stockBinFile)

        // The app's own map selection mechanism: apply the bundled profile
        // (session.load already waited for the XDF definitions).
        val stream = ProfileManager::class.java.getResourceAsStream(profileResource)
            ?: error("Profile not found on classpath: $profileResource")
        val profile = profileJson.decodeFromString(
            ConfigurationProfile.serializer(), stream.bufferedReader().readText()
        )
        ProfileManager.applyProfile(profile)
    }

    @AfterTest
    fun tearDownRealWiring() {
        if (::session.isInitialized) session.close()
    }

    /** Raw little-endian u16s read from [file] at [offset]. */
    protected fun readU16s(file: File, offset: Long, count: Int): IntArray {
        val bytes = ByteArray(count * 2)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            raf.readFully(bytes)
        }
        return IntArray(count) { i ->
            (bytes[2 * i].toInt() and 0xFF) or ((bytes[2 * i + 1].toInt() and 0xFF) shl 8)
        }
    }
}

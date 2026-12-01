package support

import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.preferences.SharedAxisPreferences
import data.preferences.bin.BinFilePreferences
import data.preferences.platform.EcuPlatformPreference
import data.preferences.xdf.XdfFilePreferences
import data.profile.ConfigurationProfile
import data.profile.ProfileManager
import domain.math.map.Map3d
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Tag
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * Base for real-wiring end-to-end workflow tests (bug #13 operator requirement):
 * the XDF and BIN are loaded exactly the way the app does — through
 * XdfFilePreferences/BinFilePreferences with XdfParser.init() and
 * BinParser.init() collectors running. No setMapListForTesting /
 * setTableDefinitionsForTesting.
 *
 * These tests run only under the `replayTest` Gradle task (@Tag("replay")):
 * XdfParser.init() has no stop API, so its collectors cannot be undone
 * in-process and must never leak into the plain `test` task.
 */
@Tag("replay")
abstract class RealWiringTestBase {

    protected abstract val platform: EcuPlatform
    protected abstract val xdfRelPath: String
    protected abstract val binRelPath: String
    protected abstract val profileResource: String

    /** A table title that proves the fixture's defs + BIN were parsed. */
    protected abstract val kfmiopTitle: String

    companion object {
        val PROJECT_ROOT: File = File(System.getProperty("user.dir"))
        private val profileJson = Json { ignoreUnknownKeys = true }

        // XdfParser.init() has no stop API; start its collector once per JVM.
        private var xdfParserStarted = false
        private fun startXdfParserOnce() {
            if (!xdfParserStarted) {
                XdfParser.init()
                xdfParserStarted = true
            }
        }
    }

    private lateinit var globalState: GlobalTestStateSnapshot
    protected lateinit var tempBinFile: File
    protected lateinit var stockBinCopy: File

    @BeforeTest
    open fun setUp() {
        globalState = GlobalTestStateSnapshot.capture()
        SharedAxisPreferences.clear()
        EcuPlatformPreference.platform = platform

        val xdfFile = File(PROJECT_ROOT, xdfRelPath)
        val binFile = File(PROJECT_ROOT, binRelPath)
        assertTrue(xdfFile.exists(), "XDF not found: ${xdfFile.absolutePath}")
        assertTrue(binFile.exists(), "BIN not found: ${binFile.absolutePath}")

        tempBinFile = File.createTempFile("replay_bin_", ".bin")
        binFile.copyTo(tempBinFile, overwrite = true)
        stockBinCopy = File.createTempFile("replay_stock_", ".bin")
        binFile.copyTo(stockBinCopy, overwrite = true)

        // The app's wiring order (Main.kt): parsers react to the preference flows.
        startXdfParserOnce()
        BinParser.init()
        XdfFilePreferences.setFile(xdfFile)
        BinFilePreferences.setFile(tempBinFile)

        awaitMapList("initial real-wiring parse of $binRelPath with $xdfRelPath") { list ->
            list.any { it.first.tableName == kfmiopTitle && it.second.zAxis.isNotEmpty() }
        }

        val stream = ProfileManager::class.java.getResourceAsStream(profileResource)
            ?: error("Profile not found on classpath: $profileResource")
        val profile = profileJson.decodeFromString(
            ConfigurationProfile.serializer(), stream.bufferedReader().readText()
        )
        ProfileManager.applyProfile(profile)
    }

    @AfterTest
    open fun tearDown() {
        BinParser.stopCollectorsForTesting()
        if (::tempBinFile.isInitialized) tempBinFile.delete()
        if (::stockBinCopy.isInitialized) stockBinCopy.delete()
        if (::globalState.isInitialized) globalState.restore()
    }

    /** Awaits the app's own (asynchronous) BIN parse. Fails loudly, never skips. */
    protected fun awaitMapList(
        what: String,
        timeoutMillis: Long = 180_000,
        predicate: (List<Pair<TableDefinition, Map3d>>) -> Boolean
    ) {
        try {
            runBlocking { withTimeout(timeoutMillis) { BinParser.mapList.first(predicate) } }
        } catch (e: TimeoutCancellationException) {
            fail("Timed out after ${timeoutMillis / 1000}s waiting for $what")
        }
    }

    protected fun mapListEntry(title: String): Pair<TableDefinition, Map3d> =
        BinParser.mapList.value.firstOrNull { it.first.tableName == title }
            ?: fail("Table '$title' not found in BinParser.mapList")
}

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
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.assertTrue

/**
 * Starts the app's real parser wiring exactly once per JVM. Replay tests run
 * in their own Gradle test task (`replayTest`), so these collectors never
 * leak into the default `./gradlew test` JVM.
 */
object RealWiringInit {
    @Volatile
    private var initialized = false

    fun ensureInitialized() = synchronized(this) {
        if (!initialized) {
            XdfParser.init()
            BinParser.init()
            initialized = true
        }
    }
}

/**
 * Base for real-wiring end-to-end tests (bug #15 TESTS requirement): the XDF
 * and BIN are loaded the way the app loads them — through
 * [XdfFilePreferences]/[BinFilePreferences] with [XdfParser.init] and
 * [BinParser.init] collectors running. No `set*ForTesting` anywhere.
 *
 * Subclasses must be tagged `@Tag("replay")`.
 */
abstract class RealWiringTestBase(
    private val platform: EcuPlatform,
    private val xdfRelPath: String,
    private val binRelPath: String,
    private val profileResource: String
) {
    companion object {
        val PROJECT_ROOT: File = File(System.getProperty("user.dir"))

        // MED17 404E
        const val MED17_XDF = "example/med17/404E/404E_normal.xdf"
        const val MED17_BIN = "example/med17/404E/MED17_1_62_STOCK.bin"
        const val MED17_PROFILE = "/profiles/MED17_162_RS3_TTRS_2_5T.mxtprofile.json"
        const val KFMIOP_TITLE = "Opt eng tq"
        const val KFMIRL_TITLE = "Tgt filling"
        const val KFZWOP_TITLE = "Opt model ref ignition"
        const val KFZW_TITLE = "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 0"

        // ME7 551M
        const val ME7_XDF = "example/me7/xdf/8D0907551M-20190711.xdf"
        const val ME7_BIN = "example/me7/bin/8D0907551M-0002.bin"
        const val ME7_PROFILE = "/profiles/MBox.mxtprofile.json"

        private val profileJson = Json { ignoreUnknownKeys = true }

        const val DEFAULT_TIMEOUT_MS = 120_000L
    }

    private lateinit var globalState: GlobalTestStateSnapshot
    protected lateinit var tempBinFile: File
    protected lateinit var stockBinCopy: File
    protected lateinit var profile: ConfigurationProfile

    protected val xdfFile get() = File(PROJECT_ROOT, xdfRelPath)
    protected val stockBinFile get() = File(PROJECT_ROOT, binRelPath)

    @BeforeTest
    open fun setUp() {
        globalState = GlobalTestStateSnapshot.capture()
        SharedAxisPreferences.clear()
        EcuPlatformPreference.platform = platform

        assertTrue(xdfFile.exists(), "XDF not found: ${xdfFile.absolutePath}")
        assertTrue(stockBinFile.exists(), "BIN not found: ${stockBinFile.absolutePath}")

        tempBinFile = File.createTempFile("replay_test_", ".bin")
        stockBinFile.copyTo(tempBinFile, overwrite = true)
        stockBinCopy = File.createTempFile("replay_stock_", ".bin")
        stockBinFile.copyTo(stockBinCopy, overwrite = true)

        // Drive the app's own wiring: file preferences + init() collectors.
        XdfFilePreferences.setFile(xdfFile)
        BinFilePreferences.setFile(tempBinFile)
        RealWiringInit.ensureInitialized()

        // Await the XDF parse, then apply the profile so map preferences
        // resolve against the parsed definitions.
        awaitTableDefinitions { defs -> defs.isNotEmpty() }
        val stream = ProfileManager::class.java.getResourceAsStream(profileResource)
            ?: error("Profile not found on classpath: $profileResource")
        profile = profileJson.decodeFromString(
            ConfigurationProfile.serializer(), stream.bufferedReader().readText()
        )
        ProfileManager.applyProfile(profile)

        // Await the async BIN parse before any screen is composed.
        awaitMapList { maps -> maps.isNotEmpty() && maps.any { it.second.zAxis.isNotEmpty() } }
    }

    @AfterTest
    open fun tearDown() {
        if (::tempBinFile.isInitialized && tempBinFile.exists()) tempBinFile.delete()
        if (::stockBinCopy.isInitialized && stockBinCopy.exists()) stockBinCopy.delete()
        if (::globalState.isInitialized) globalState.restore()
    }

    protected fun awaitTableDefinitions(
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        predicate: (List<TableDefinition>) -> Boolean
    ): List<TableDefinition> = runBlocking {
        withTimeout(timeoutMs) { XdfParser.tableDefinitions.first { predicate(it) } }
    }

    protected fun awaitMapList(
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        predicate: (List<Pair<TableDefinition, Map3d>>) -> Boolean
    ): List<Pair<TableDefinition, Map3d>> = runBlocking {
        withTimeout(timeoutMs) { BinParser.mapList.first { predicate(it) } }
    }

    /** The currently parsed map for an exact table title, or null. */
    protected fun parsedMap(title: String): Pair<TableDefinition, Map3d>? =
        BinParser.mapList.value.find { it.first.tableName == title }

    /** Await the app's own re-parse after a write until [predicate] holds for [title]. */
    protected fun awaitParsedMap(
        title: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        predicate: (Map3d) -> Boolean
    ): Map3d = runBlocking {
        withTimeout(timeoutMs) {
            BinParser.mapList
                .first { list -> list.find { it.first.tableName == title }?.second?.let(predicate) == true }
                .find { it.first.tableName == title }!!.second
        }
    }

    protected fun readBinBytes(file: File, address: Long, length: Int): ByteArray {
        val bytes = ByteArray(length)
        java.io.RandomAccessFile(file, "r").use { raf ->
            raf.seek(address)
            raf.readFully(bytes)
        }
        return bytes
    }

    protected fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes())
            .joinToString("") { "%02x".format(it) }
}

/** MED17 404E stock-BIN real-wiring base. */
abstract class Med17RealWiringTestBase : RealWiringTestBase(
    EcuPlatform.MED17,
    RealWiringTestBase.MED17_XDF,
    RealWiringTestBase.MED17_BIN,
    RealWiringTestBase.MED17_PROFILE
)

/** ME7 551M stock-BIN real-wiring base. */
abstract class Me7RealWiringTestBase : RealWiringTestBase(
    EcuPlatform.ME7,
    RealWiringTestBase.ME7_XDF,
    RealWiringTestBase.ME7_BIN,
    RealWiringTestBase.ME7_PROFILE
)

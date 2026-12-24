package support

import androidx.compose.runtime.Composable
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.profile.ConfigurationProfile
import domain.math.map.Map3d
import domain.port.CalibrationMapSlot
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout
import replay.ReplayHarness
import java.io.ByteArrayInputStream
import java.io.File
import java.security.MessageDigest
import kotlin.test.AfterTest
import kotlin.test.BeforeTest

/**
 * Base for real-wiring end-to-end tests (bug #15 TESTS requirement): the XDF and BIN are loaded
 * the way the app loads them — through [di.mxTStoreAppModule] (`AppProjectController` +
 * `StoreCalibrationRepository` + `FileBinWriteGateway`) on real async IO dispatchers.
 *
 * Subclasses must be tagged `@Tag("replay")`.
 */
abstract class RealWiringTestBase(
    private val platform: EcuPlatform,
    private val xdfRelPath: String,
    private val binRelPath: String,
    private val profileResource: String,
    /** A table title that must be present once THIS platform's parse lands. */
    private val probeTable: String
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

        const val DEFAULT_TIMEOUT_MS = 120_000L

        private val expectedNamesByXdf = mutableMapOf<String, List<String>>()

        private fun expectedTableNames(xdf: File): List<String> = synchronized(expectedNamesByXdf) {
            expectedNamesByXdf.getOrPut(xdf.canonicalPath) {
                XdfParser.parseToList(ByteArrayInputStream(xdf.readBytes())).second.map { it.tableName }
            }
        }
    }

    protected lateinit var fixture: TestCarFixture
    /** The open car's draft BIN: every write of the session lands here; R0 stays at [stockBinCopy]'s bytes. */
    protected lateinit var tempBinFile: File
    protected var draftCar: DraftTestCar? = null
        private set
    protected lateinit var stockBinCopy: File
    protected lateinit var profile: ConfigurationProfile

    protected val xdfFile get() = File(PROJECT_ROOT, xdfRelPath)
    protected val stockBinFile get() = File(PROJECT_ROOT, binRelPath)

    private fun awaitParseQuiescence() {
        if (!::fixture.isInitialized) return
        val mutex = fixture.storeCalibration.parseMutex
        runBlocking { mutex.withLock { } }
    }

    /** Changes the copy of the BIN before the app opens it. */
    protected open fun change(bin: ByteArray) {}

    @BeforeTest
    open fun setUp() {
        val resolvedXdf = if (xdfRelPath.startsWith("example/med17/")) PrivateTestData.file(xdfRelPath)
            else xdfFile.also { replay.ReplayFixtures.require(it) }
        val med17BinOverride = System.getenv("MXT_REPLAY_MED17_BIN")?.takeIf { it.isNotBlank() }
        val resolvedBin = when {
            binRelPath.startsWith("example/med17/") && med17BinOverride != null ->
                File(med17BinOverride).also { replay.ReplayFixtures.require(it) }
            binRelPath.startsWith("example/med17/") -> PrivateTestData.file(binRelPath)
            else -> stockBinFile.also { replay.ReplayFixtures.require(it) }
        }

        val source = File.createTempFile("replay_test_", ".bin")
        source.writeBytes(resolvedBin.readBytes().also(::change))
        stockBinCopy = File.createTempFile("replay_stock_", ".bin")
        source.copyTo(stockBinCopy, overwrite = true)

        fixture = TestCarFixture()
        ReplayHarness.setActiveFixture(fixture)

        val opened = fixture.openCar(
            family = platform,
            bin = source,
            xdf = resolvedXdf,
            openDraft = true,
            awaitParse = false,
            awaitDefinitions = false,
            timeoutMs = DEFAULT_TIMEOUT_MS,
        )
        source.delete()
        draftCar = DraftTestCar.fromFixture(fixture, opened)
        tempBinFile = opened.draft!!.binFile

        val expectedNames = expectedTableNames(resolvedXdf)
        fixture.awaitCalibrationState(DEFAULT_TIMEOUT_MS) { state ->
            state.xdfDefinitions.map { it.tableName } == expectedNames && state.tableDefinitions.isNotEmpty()
        }
        profile = fixture.applyBundledProfile(profileResource)

        val probeDef = fixture.calibration.state.value.tableDefinitions.first { it.tableName == probeTable }
        val probeOnDisk = decodeFromDisk(tempBinFile, probeDef)
        awaitMapList { maps ->
            TestCarFixture.sameFile(fixture.calibration.state.value.mapSource, tempBinFile) &&
                maps.any { it.first == probeDef && it.second == probeOnDisk && it.second.zAxis.isNotEmpty() }
        }
    }

    private fun decodeFromDisk(file: File, def: TableDefinition): Map3d {
        val bytes = file.readBytes()
        val mutex = fixture.storeCalibration.parseMutex
        return runBlocking {
            mutex.withLock {
                BinParser.parseToList(ByteArrayInputStream(bytes), listOf(def)).single().second
            }
        }
    }

    @AfterTest
    open fun tearDown() {
        awaitParseQuiescence()
        draftCar = null
        if (::fixture.isInitialized) {
            if (ReplayHarness.activeFixture === fixture) {
                ReplayHarness.setActiveFixture(null)
            }
            fixture.close()
        }
        if (::stockBinCopy.isInitialized && stockBinCopy.exists()) stockBinCopy.delete()
    }

    @OptIn(ExperimentalTestApi::class)
    protected fun ComposeUiTest.setFixtureContent(content: @Composable () -> Unit) {
        setContent { fixture.ProvideKoin(content) }
    }

    protected fun selectedMap(slot: CalibrationMapSlot): Pair<TableDefinition, Map3d>? =
        fixture.findMap(slot)

    protected fun selectMap(slot: CalibrationMapSlot, def: TableDefinition) =
        fixture.selectMap(slot, def)

    protected fun clearMap(slot: CalibrationMapSlot) =
        fixture.clearMap(slot)

    protected fun awaitTableDefinitions(
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        predicate: (List<TableDefinition>) -> Boolean
    ): List<TableDefinition> = runBlocking {
        withTimeout(timeoutMs) {
            fixture.calibration.state.first { predicate(it.tableDefinitions) }.tableDefinitions
        }
    }

    protected fun awaitMapList(
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        predicate: (List<Pair<TableDefinition, Map3d>>) -> Boolean
    ): List<Pair<TableDefinition, Map3d>> = try {
        runBlocking {
            withTimeout(timeoutMs) {
                fixture.calibration.state.first { predicate(it.tables) }.tables
            }
        }
    } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
        val state = fixture.calibration.state.value
        val bin = fixture.controller.openBinFlow.value
        val xdf = fixture.openCar?.definitions?.xdf
        throw AssertionError(
            "awaitMapList timed out after ${timeoutMs}ms. mapList=${state.tables.size} tables " +
                "(first: ${state.tables.take(2).map { it.first.tableName }}), " +
                "bin=${bin.path} exists=${bin.exists()}, xdf=$xdf, " +
                "xdfDefs=${state.tableDefinitions.size}, " +
                "xdfParseError=${state.xdfParseError}",
            e
        )
    }

    /** The currently parsed map for an exact table title, or null. */
    protected fun parsedMap(title: String): Pair<TableDefinition, Map3d>? =
        fixture.tables.find { it.first.tableName == title }

    /** Await the app's own re-parse after a write until [predicate] holds for [title]. */
    protected fun awaitParsedMap(
        title: String,
        timeoutMs: Long = DEFAULT_TIMEOUT_MS,
        predicate: (Map3d) -> Boolean
    ): Map3d = runBlocking {
        withTimeout(timeoutMs) {
            fixture.calibration.state
                .first { state ->
                    state.tables.find { it.first.tableName == title }?.second?.let(predicate) == true
                }
                .tables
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

/** MED17 404E stock-BIN real-wiring base (private fixtures, #122). */
@RequiresPrivateTestData
abstract class Med17RealWiringTestBase : RealWiringTestBase(
    EcuPlatform.MED17,
    RealWiringTestBase.MED17_XDF,
    RealWiringTestBase.MED17_BIN,
    RealWiringTestBase.MED17_PROFILE,
    probeTable = RealWiringTestBase.KFZW_TITLE
)

/** ME7 551M stock-BIN real-wiring base. */
abstract class Me7RealWiringTestBase : RealWiringTestBase(
    EcuPlatform.ME7,
    RealWiringTestBase.ME7_XDF,
    RealWiringTestBase.ME7_BIN,
    RealWiringTestBase.ME7_PROFILE,
    probeTable = "KFZWOP"
)

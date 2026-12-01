package data.parser.bin

import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.preferences.bin.BinFilePreferences
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.fueltrim.FuelTrimBulkApply
import support.RequiresPrivateTestData
import java.io.File
import java.io.FileInputStream
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * [BinParser.stopCollectorsForTesting] is the teardown for tests that run the
 * production wiring ([BinParser.init]). BinParser is a process-wide singleton, so
 * a re-parse still running when it returns can publish its result to
 * [BinParser.mapList] after the test's global state was restored — replacing the
 * maps the next test class just installed. That made unrelated tests fail with
 * e.g. "MLHFM preference not resolved", but only when the re-parse was slow enough
 * to outlive the teardown (macOS CI).
 *
 * Both tests catch a re-parse in flight on BinParser's IO scope, stop the
 * collectors and require that nothing is left running or able to publish.
 */
@RequiresPrivateTestData
class BinParserCollectorShutdownTest {

    companion object {
        private val PROJECT_ROOT = File(System.getProperty("user.dir"))
        private val XDF_FILE = File(PROJECT_ROOT, "example/med17/404E/404E_normal.xdf")
        private val BIN_FILE = File(PROJECT_ROOT, "example/med17/404E/MED17_1_62_STOCK.bin")
        private const val WAIT_LIMIT_MS = 60_000L
    }

    // Only the three singletons these tests touch are saved and restored by hand.
    // GlobalTestStateSnapshot is deliberately not used: restoring it re-applies the
    // whole profile, and the ME7 and MED17 log-header preferences share preference
    // keys, so a second capture/restore in one JVM leaves the ME7 log headers at MED17
    // values. This class sorts before Me7LogParserTest, which then fails to parse.
    private lateinit var savedBinFile: File
    private lateinit var savedTableDefs: List<TableDefinition>
    private lateinit var savedMaps: List<Pair<TableDefinition, Map3d>>

    private lateinit var tableDefs: List<TableDefinition>
    private lateinit var tmpBin: File

    @BeforeTest
    fun setUp() {
        savedBinFile = BinFilePreferences.getStoredFile()
        savedTableDefs = XdfParser.tableDefinitions.value
        savedMaps = BinParser.mapList.value
        assertTrue(XDF_FILE.exists(), "404E XDF fixture missing: ${XDF_FILE.absolutePath}")
        assertTrue(BIN_FILE.exists(), "404E stock bin fixture missing: ${BIN_FILE.absolutePath}")

        tableDefs = XdfParser.parseToList(FileInputStream(XDF_FILE)).second
        tmpBin = File.createTempFile("mxt-collector-shutdown", ".bin")
        BIN_FILE.copyTo(tmpBin, overwrite = true)
    }

    @AfterTest
    fun tearDown() {
        BinParser.stopCollectorsForTesting()
        if (::savedBinFile.isInitialized) {
            if (savedBinFile.path.isEmpty()) BinFilePreferences.clear() else BinFilePreferences.setFile(savedBinFile)
            XdfParser.setTableDefinitionsForTesting(savedTableDefs)
            BinParser.setMapListForTesting(savedMaps)
        }
        if (::tmpBin.isInitialized) tmpBin.delete()
    }

    @Test
    fun `stop waits for the re-parse started by a BIN or definition change`() {
        XdfParser.setTableDefinitionsForTesting(tableDefs)
        BinFilePreferences.setFile(tmpBin)

        // The definitions/BIN collector parses the whole BIN as soon as it is launched.
        BinParser.init()
        awaitBackgroundParse(inFlight = true)

        assertStopLeavesNothingRunning()
    }

    @Test
    fun `stop waits for the re-parse started by a committed write`() {
        XdfParser.setTableDefinitionsForTesting(tableDefs)
        BinFilePreferences.setFile(tmpBin)
        val rkwTable = FuelTrimBulkApply.enumerateRkwTables(
            BinParser.parseToList(FileInputStream(BIN_FILE), tableDefs)
        ).first()

        BinParser.init()
        awaitBackgroundParse(inFlight = true)
        awaitBackgroundParse(inFlight = false)  // initial parse done; only a write can start the next one

        // Rewriting a table with its own values commits the BIN and emits the write
        // event that makes the write-event collector re-parse the whole file.
        BinWriter.write(tmpBin, rkwTable.tableDefinition, Map3d(emptyArray(), emptyArray(), rkwTable.map.zAxis))
        awaitBackgroundParse(inFlight = true)

        assertStopLeavesNothingRunning()
    }

    /**
     * Stops the collectors while a re-parse is running, then behaves like the next
     * test: installs its own map list and expects it to stay.
     */
    private fun assertStopLeavesNothingRunning() {
        BinParser.stopCollectorsForTesting()
        val runningAtReturn = backgroundParseInFlight()

        val nextTestMaps = listOf(tableDefs.first() to Map3d(emptyArray(), emptyArray(), emptyArray()))
        BinParser.setMapListForTesting(nextTestMaps)
        awaitBackgroundParse(inFlight = false)  // a parse that outlived the stop publishes when it ends

        val replaced = BinParser.mapList.value !== nextTestMaps
        assertTrue(
            !runningAtReturn && !replaced,
            "stopCollectorsForTesting() returned with a background re-parse still running " +
                "(running at return: $runningAtReturn) and the parse replaced the map list " +
                "installed after it returned (replaced: $replaced)"
        )
    }

    /** True while an IO-pool thread is inside [BinParser.parseToList] — i.e. a collector re-parse is running. */
    private fun backgroundParseInFlight(): Boolean =
        Thread.getAllStackTraces().any { (thread, frames) ->
            thread !== Thread.currentThread() && frames.any {
                it.className == BinParser::class.java.name && it.methodName.startsWith("parseToList")
            }
        }

    private fun awaitBackgroundParse(inFlight: Boolean) {
        val deadline = System.nanoTime() + WAIT_LIMIT_MS * 1_000_000
        while (backgroundParseInFlight() != inFlight) {
            check(System.nanoTime() < deadline) {
                "No background re-parse ${if (inFlight) "started" else "finished"} within $WAIT_LIMIT_MS ms"
            }
            Thread.sleep(1)
        }
    }
}

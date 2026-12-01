package data.parser.xdf

import data.preferences.xdf.XdfFilePreferences
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * [XdfParser.stopCollectorsForTesting] is the teardown for tests that run the production
 * wiring ([XdfParser.init]), mirroring [data.parser.bin.BinParserCollectorShutdownTest].
 * XdfParser is a process-wide singleton, so a parse still running when stop returns could
 * publish to [XdfParser.tableDefinitions] after the test restored its state — replacing
 * the definitions the next test class installed. And a collector that survives the stop
 * would keep re-parsing every XDF file a later test loads.
 *
 * Only the two singletons these tests touch are saved and restored by hand;
 * GlobalTestStateSnapshot is deliberately not used (see the Bin test's comment on the
 * shared log-header preference keys).
 */
class XdfParserCollectorShutdownTest {

    companion object {
        private val PROJECT_ROOT = File(System.getProperty("user.dir"))
        // Public ME7 fixture — this test must run without the private MED17 data.
        private val XDF_FILE = File(PROJECT_ROOT, "example/me7/xdf/8D0907551M-20190711.xdf")
        private const val WAIT_LIMIT_MS = 60_000L
        /** How long a stopped collector gets to (wrongly) start a parse before we believe it is gone. */
        private const val QUIET_MS = 500L
    }

    private lateinit var savedXdfFile: File
    private lateinit var savedDefs: List<TableDefinition>

    private lateinit var tmpXdf: File

    @BeforeTest
    fun setUp() {
        savedXdfFile = XdfFilePreferences.getStoredFile()
        savedDefs = XdfParser.tableDefinitions.value
        assertTrue(XDF_FILE.exists(), "ME7 XDF fixture missing: ${XDF_FILE.absolutePath}")
        tmpXdf = File.createTempFile("mxt-xdf-shutdown", ".xdf")
        XDF_FILE.copyTo(tmpXdf, overwrite = true)
    }

    @AfterTest
    fun tearDown() {
        XdfParser.stopCollectorsForTesting()
        if (::savedXdfFile.isInitialized) {
            if (savedXdfFile.path.isEmpty()) XdfFilePreferences.clear() else XdfFilePreferences.setFile(savedXdfFile)
            XdfParser.setTableDefinitionsForTesting(savedDefs)
        }
        if (::tmpXdf.isInitialized) tmpXdf.delete()
    }

    @Test
    fun `stop waits for the parse started by an XDF file change`() {
        XdfParser.init()
        // The collector parses as soon as the file preference emits.
        XdfFilePreferences.setFile(tmpXdf)
        awaitBackgroundParse(inFlight = true)

        XdfParser.stopCollectorsForTesting()
        val runningAtReturn = backgroundParseInFlight()

        // Behave like the next test: install definitions and expect them to stay.
        val nextTestDefs = emptyList<TableDefinition>()
        XdfParser.setTableDefinitionsForTesting(nextTestDefs)
        awaitBackgroundParse(inFlight = false)  // a parse that outlived the stop publishes when it ends

        val replaced = XdfParser.tableDefinitions.value !== nextTestDefs
        assertTrue(
            !runningAtReturn && !replaced,
            "stopCollectorsForTesting() returned with a parse still running " +
                "(running at return: $runningAtReturn) or the parse replaced the definitions " +
                "installed after it returned (replaced: $replaced)"
        )
    }

    @Test
    fun `a file set after stop does not re-parse, and init() restarts the collector`() {
        XdfParser.init()
        XdfFilePreferences.setFile(tmpXdf)
        awaitBackgroundParse(inFlight = true)
        awaitBackgroundParse(inFlight = false)
        assertTrue(XdfParser.tableDefinitions.value.isNotEmpty(), "initial parse published no definitions")

        XdfParser.stopCollectorsForTesting()

        // A new file after the stop must not be parsed by a surviving collector.
        val sentinel = emptyList<TableDefinition>()
        XdfParser.setTableDefinitionsForTesting(sentinel)
        val secondXdf = File.createTempFile("mxt-xdf-shutdown-2", ".xdf")
        try {
            XDF_FILE.copyTo(secondXdf, overwrite = true)
            XdfFilePreferences.setFile(secondXdf)
            Thread.sleep(QUIET_MS)
            awaitBackgroundParse(inFlight = false)
            assertTrue(
                XdfParser.tableDefinitions.value === sentinel,
                "a stopped collector re-parsed the XDF set after the stop"
            )

            // init() must be restartable: the relaunched collector sees the current
            // preference value and parses it.
            XdfParser.init()
            val deadline = System.nanoTime() + WAIT_LIMIT_MS * 1_000_000
            while (XdfParser.tableDefinitions.value === sentinel) {
                check(System.nanoTime() < deadline) {
                    "init() after stopCollectorsForTesting() never re-parsed ${secondXdf.name}"
                }
                Thread.sleep(1)
            }
            assertTrue(
                XdfParser.tableDefinitions.value.isNotEmpty(),
                "restarted collector published no definitions"
            )
        } finally {
            secondXdf.delete()
        }
    }

    /** True while another thread is inside [XdfParser.parseToList] — i.e. a collector parse is running. */
    private fun backgroundParseInFlight(): Boolean =
        Thread.getAllStackTraces().any { (thread, frames) ->
            thread !== Thread.currentThread() && frames.any {
                it.className == XdfParser::class.java.name && it.methodName.startsWith("parseToList")
            }
        }

    private fun awaitBackgroundParse(inFlight: Boolean) {
        val deadline = System.nanoTime() + WAIT_LIMIT_MS * 1_000_000
        while (backgroundParseInFlight() != inFlight) {
            check(System.nanoTime() < deadline) {
                "No background parse ${if (inFlight) "started" else "finished"} within $WAIT_LIMIT_MS ms"
            }
            Thread.sleep(1)
        }
    }
}

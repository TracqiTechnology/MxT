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
 * "A parse published" is detected by content, not identity: [XdfParser.tableDefinitions]
 * is a StateFlow, which keeps the old reference when it is set to an equal list, so an
 * installed marker list may never be the stored object. Every step below first installs
 * an empty list, and only a real parse of the fixture publishes a non-empty one.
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
        /** Fresh copies to try before giving up on catching a parse in flight. */
        private const val IN_FLIGHT_ATTEMPTS = 20
    }

    private lateinit var savedXdfFile: File
    private lateinit var savedDefs: List<TableDefinition>

    private lateinit var tmpXdf: File
    private val extraCopies = mutableListOf<File>()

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
        extraCopies.forEach { it.delete() }
    }

    @Test
    fun `stop waits for the parse started by an XDF file change`() {
        XdfParser.init()
        // The collector parses as soon as the file preference emits.
        setFileAndCatchItsParseInFlight()

        XdfParser.stopCollectorsForTesting()
        val runningAtReturn = backgroundParseInFlight()

        // Behave like the next test: install (empty) definitions and expect them to stay.
        XdfParser.setTableDefinitionsForTesting(emptyList())
        awaitBackgroundParse(inFlight = false)  // a parse that outlived the stop publishes when it ends

        val replaced = XdfParser.tableDefinitions.value.isNotEmpty()
        assertTrue(
            !runningAtReturn && !replaced,
            "stopCollectorsForTesting() returned with a parse still running " +
                "(running at return: $runningAtReturn) or the parse replaced the definitions " +
                "installed after it returned (replaced: $replaced)"
        )
    }

    @Test
    fun `a file set after stop does not re-parse, and init() restarts the collector`() {
        // Start from no file, so the only parse is the one of tmpXdf; then wait for its
        // publication rather than sampling for it in flight (an ME7 parse can start and
        // finish between two samples on a fast runner).
        XdfFilePreferences.clear()
        XdfParser.setTableDefinitionsForTesting(emptyList())
        XdfParser.init()
        XdfFilePreferences.setFile(tmpXdf)
        awaitDefinitionsPublished()
        awaitBackgroundParse(inFlight = false)
        assertTrue(XdfParser.tableDefinitions.value.isNotEmpty(), "initial parse published no definitions")

        XdfParser.stopCollectorsForTesting()

        // A new file after the stop must not be parsed by a surviving collector.
        XdfParser.setTableDefinitionsForTesting(emptyList())
        val secondXdf = File.createTempFile("mxt-xdf-shutdown-2", ".xdf")
        try {
            XDF_FILE.copyTo(secondXdf, overwrite = true)
            XdfFilePreferences.setFile(secondXdf)
            Thread.sleep(QUIET_MS)
            awaitBackgroundParse(inFlight = false)
            assertTrue(
                XdfParser.tableDefinitions.value.isEmpty(),
                "a stopped collector re-parsed the XDF set after the stop"
            )

            // init() must be restartable: the relaunched collector sees the current
            // preference value and parses it.
            XdfParser.init()
            val deadline = System.nanoTime() + WAIT_LIMIT_MS * 1_000_000
            while (XdfParser.tableDefinitions.value.isEmpty()) {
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

    /**
     * Sets a fresh copy of the fixture as the XDF file and returns while its parse is in
     * flight. A parse that starts and finishes between two samples is retried with a new
     * copy, so a fast runner cannot make the test miss the window.
     */
    private fun setFileAndCatchItsParseInFlight() {
        repeat(IN_FLIGHT_ATTEMPTS) { attempt ->
            XdfParser.setTableDefinitionsForTesting(emptyList())
            val copy = if (attempt == 0) tmpXdf else
                File.createTempFile("mxt-xdf-shutdown", ".xdf").also {
                    XDF_FILE.copyTo(it, overwrite = true)
                    extraCopies += it
                }
            XdfFilePreferences.setFile(copy)
            val deadline = System.nanoTime() + WAIT_LIMIT_MS * 1_000_000
            while (!backgroundParseInFlight()) {
                if (XdfParser.tableDefinitions.value.isNotEmpty()) return@repeat  // missed it: retry
                check(System.nanoTime() < deadline) { "No background parse started within $WAIT_LIMIT_MS ms" }
                Thread.onSpinWait()
            }
            return
        }
        error("Never caught an XDF parse in flight in $IN_FLIGHT_ATTEMPTS attempts")
    }

    private fun awaitDefinitionsPublished() {
        val deadline = System.nanoTime() + WAIT_LIMIT_MS * 1_000_000
        while (XdfParser.tableDefinitions.value.isEmpty()) {
            check(System.nanoTime() < deadline) { "No XDF parse published within $WAIT_LIMIT_MS ms" }
            Thread.sleep(1)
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

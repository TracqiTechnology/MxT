package data.parser.xdf

import data.preferences.xdf.XdfFilePreferences
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * "Reset Preferences" clears the XDF preference (Main.kt). The app's collector must then
 * publish no definitions: otherwise the previous XDF's tables stay in
 * [XdfParser.tableDefinitions], and so in the map list, and a WinOLS KP opened next is
 * hidden behind them (the XDF wins the merge by name).
 *
 * Same save and restore rules as [XdfParserCollectorShutdownTest].
 */
class XdfParserCollectorClearTest {

    private companion object {
        // Public ME7 fixture: this test must run without the private test data.
        val XDF_FILE = File(System.getProperty("user.dir"), "example/me7/xdf/8D0907551M-20190711.xdf")
        const val WAIT_LIMIT_MS = 30_000L
    }

    private lateinit var savedXdfFile: File
    private lateinit var savedDefs: List<TableDefinition>
    private lateinit var tmpXdf: File

    @BeforeTest
    fun setUp() {
        savedXdfFile = XdfFilePreferences.getStoredFile()
        savedDefs = XdfParser.tableDefinitions.value
        assertTrue(XDF_FILE.exists(), "ME7 XDF fixture missing: ${XDF_FILE.absolutePath}")
        tmpXdf = File.createTempFile("mxt-xdf-clear", ".xdf")
        XDF_FILE.copyTo(tmpXdf, overwrite = true)
        XdfFilePreferences.clear()
        XdfParser.setTableDefinitionsForTesting(emptyList())
    }

    @AfterTest
    fun tearDown() {
        XdfParser.stopCollectorsForTesting()
        if (savedXdfFile.path.isEmpty()) XdfFilePreferences.clear() else XdfFilePreferences.setFile(savedXdfFile)
        XdfParser.setTableDefinitionsForTesting(savedDefs)
        tmpXdf.delete()
    }

    @Test
    fun `clearing the XDF preference publishes no definitions`() {
        XdfParser.init()
        XdfFilePreferences.setFile(tmpXdf)
        // `<title>KFMIRL</title>` is in the fixture, so this is the fixture's own parse.
        await("the XDF's definitions") { defs -> defs.any { it.tableName == "KFMIRL" } }

        XdfFilePreferences.clear()

        await("no definitions after the preference was cleared") { it.isEmpty() }
    }

    private fun await(what: String, predicate: (List<TableDefinition>) -> Boolean) {
        val deadline = System.currentTimeMillis() + WAIT_LIMIT_MS
        while (!predicate(XdfParser.tableDefinitions.value)) {
            val now = XdfParser.tableDefinitions.value
            assertTrue(
                System.currentTimeMillis() < deadline,
                "timed out waiting for $what: ${now.size} definitions are still published, first ${now.take(3).map { it.tableName }}"
            )
            Thread.sleep(5)
        }
    }
}

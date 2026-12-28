package domain.session

import data.model.EcuPlatform
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

/** The Signal Chain dot asks for the map switch after every write; only a changed log may cost a read of the logs. */
class LoggedMapSwitchTest {

    @TempDir
    lateinit var folder: File

    private val reads = mutableListOf<List<String>>()
    private val mapSwitch = LoggedMapSwitch { files, _, hack5120 ->
        reads += files.map { it.name }
        "slot ${files.filter(File::exists).joinToString { it.readText() }} $hack5120"
    }

    private fun log(name: String, text: String) =
        FlowLog(name, revision = 0, file = File(folder, name).apply { writeText(text) })

    @Test
    fun `the logs are read once while they stay as they are`() {
        val logs = listOf(log("pull 1.csv", "1"), log("pull 2.csv", "2"))
        repeat(3) { assertEquals("slot 1, 2 false", mapSwitch.of(logs.toList(), EcuPlatform.MED17, false)) }
        assertEquals(listOf(listOf("pull 1.csv", "pull 2.csv")), reads)
    }

    @Test
    fun `a changed log, another selection or the other pressure scale is read again`() {
        val first = log("pull 1.csv", "1")
        val second = log("pull 2.csv", "2")
        assertEquals("slot 1 false", mapSwitch.of(listOf(first), EcuPlatform.MED17, false))
        assertEquals("slot 1, 2 false", mapSwitch.of(listOf(first, second), EcuPlatform.MED17, false))
        assertEquals("slot 1, 2 true", mapSwitch.of(listOf(first, second), EcuPlatform.MED17, true))
        first.file.writeText("changed")
        assertEquals("slot changed, 2 true", mapSwitch.of(listOf(first, second), EcuPlatform.MED17, true))
        assertEquals(4, reads.size)
    }

    @Test
    fun `an answer without a log that could not be opened is not kept`() {
        val logs = listOf(log("pull 1.csv", "1"), FlowLog("locked.csv", revision = 0, file = File(folder, "locked.csv")))
        repeat(2) { assertEquals("slot 1 false", mapSwitch.of(logs, EcuPlatform.MED17, false)) }
        assertEquals(2, reads.size)
    }
}

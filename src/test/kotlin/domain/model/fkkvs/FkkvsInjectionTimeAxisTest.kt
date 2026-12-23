package domain.model.fkkvs

import agent.MxTAgentEngine
import data.parser.bin.BinParser
import data.parser.kp.KpHintParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.model.EcuPlatform
import domain.model.simulator.plant.EcuCalibrationSnapshot
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.io.TempDir
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * FKKVS's injection-time breakpoints are counts of 1/375 ms: Bosch's DAMOS gives 174.76 ms for the full 16 bits, and
 * ME7Logger's ti_b1 moves in the same steps (1.98667, 1.95467). The 2017 XDF, the newest 2019 XDF and the 2019 KP say
 * 0.004, half as much again. `xxd -s 0x1C06E -l 32 8D0907551M-0002.bin`: 376, 563, 750, 1126 ... 5250, 6000, so the
 * breakpoints are 1.0027, 1.5013, 2.0 ... 14.0, 16.0 ms.
 */
class FkkvsInjectionTimeAxisTest {
    private val bin = File("example/me7/bin/8D0907551M-0002.bin")
    private val counts = listOf(376, 563, 750, 1126, 1500, 1876, 2250, 2626, 3000, 3376, 3750, 4126, 4500, 4876, 5250, 6000)

    private fun definitions(file: File): List<TableDefinition> =
        if (file.extension == "kp") KpHintParser.parseFileDefinitions(file).mapNotNull { it.tableDefinition }
        else file.inputStream().use { XdfParser.parseToList(it) }.second

    @Test
    fun `the simulator looks FKKVS up at the ECU's injection times, whatever the definition says`() {
        for (path in listOf("kp/8D0907551M-20190711.kp", "xdf/8D0907551M-20190711.xdf")) simulatorUsesEcuTimes(File("example/me7/$path"))
    }

    @Test
    @RequiresPrivateTestData
    fun `so it does with the S4's own XDFs`() {
        for (name in listOf("8D0907551M-20170411.xdf", "8D0907551M-20190711-kfldhbn16.xdf")) simulatorUsesEcuTimes(PrivateTestData.file("example/me7/s4/$name"))
    }

    private fun simulatorUsesEcuTimes(definition: File) {
        val maps = BinParser.parseToList(bin.inputStream(), definitions(definition))
        val fkkvs = assertNotNull(EcuCalibrationSnapshot.fromMapList(maps, EcuPlatform.ME7, "stock").fkkvs, "${definition.name} has FKKVS")
        assertEquals(counts.map { it / 375.0 }, fkkvs.xAxis.toList(), 2e-3, definition.name)
    }

    /**
     * The table is at 0x1C08E, 16 injection times per engine speed, two bytes each and 0x8000 (1.0) throughout:
     * 720 rpm and 2.0 ms are the word at 0x1C092, and 10 % more is 0x8000 x 1.1 = 36045.
     */
    @Test
    fun `the agent corrects the cell the engine idled in and leaves the breakpoints alone`(@TempDir dir: File) {
        val car = bin.copyTo(File(dir, "car.bin")); val draft = File(dir, "draft.bin")
        val kp = File("example/me7/kp/8D0907551M-20190711.kp").copyTo(File(dir, "car.kp"))
        val log = File(dir, "idle.csv").apply {
            writeText("TimeStamp,nmot,ti_b1,fr_w,fra_w,B_lr,lamsbg_w,tmot\ns,rpm,ms,-,-,-,-,C\n" + (0 until 20).joinToString("") { "${it * 0.05},760,2.01,1.10,1.00,1,1.00,90\n" })
        }
        MxTAgentEngine(File(dir, "store")).use { engine ->
            fun call(tool: String, arguments: JsonObjectBuilder.() -> Unit) =
                engine.callTool(tool, buildJsonObject(arguments)).also { assertTrue(it["ok"]!!.jsonPrimitive.boolean, "$tool: $it") }
            call("mxt_load_ecu") {
                put("definition_path", kp.absolutePath); put("bin_path", car.absolutePath); put("platform", "ME7")
                put("create_draft", true); put("draft_path", draft.absolutePath)
            }
            call("mxt_logs") { put("action", "load"); put("path", log.absolutePath) }
            call("mxt_calibrate_me7") { put("calculator", "fkkvs"); put("apply_to_draft", true) }
        }
        fun words(file: File, from: Int, count: Int) = file.readBytes().let { b -> List(count) { (b[from + 2 * it].toInt() and 0xFF) or (b[from + 2 * it + 1].toInt() and 0xFF shl 8) } }
        val table = words(draft, 0x1C08E, 256)
        assertEquals(listOf(2), table.indices.filter { table[it] != 0x8000 }, "the corrected cells")
        assertTrue(table[2] in 36044..36045, "0x8000 x 1.1, not ${table[2]}")
        assertEquals(counts, words(draft, 0x1C06E, 16), "injection times")
    }

    private fun assertEquals(want: List<Double>, got: List<Double>, tolerance: Double, what: String) {
        assertEquals(want.size, got.size, what)
        for (i in want.indices) assertEquals(want[i], got[i], tolerance, "$what, breakpoint $i of $got")
    }
}

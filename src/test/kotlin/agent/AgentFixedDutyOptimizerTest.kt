package agent

import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.ProjectStore
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.writer.BinWriter
import domain.math.map.Map3d
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentFixedDutyOptimizerTest {
    @Test
    fun `proposal and apply both keep the boost maps of a held run`(@TempDir dir: File) {
        val root = File(dir, "store")
        val store = ProjectStore(root)
        val stock = File("binaries/me7/8D0907551M-0002.bin")
        val definition = File("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")
        val car = store.createCar(
            store.addCustomer("Shop").id, "S4", EcuPlatform.ME7, stock,
            CarDefinitions(xdf = definition.absolutePath), Car.NO_PROFILE, null
        )
        val run = File(dir, "run.bin")
        // Stock 551M KFLDRL stores 160 little-endian 0.005%-steps. 10% is 2000 (0x07d0).
        run.writeBytes(stock.readBytes().also { bytes ->
            repeat(160) { cell ->
                bytes[0x1D7AE + 2 * cell] = 0xd0.toByte()
                bytes[0x1D7AE + 2 * cell + 1] = 0x07
            }
        })
        store.importRevision(car.id, run, "Held at 10%", null, onTheCar = false, parent = 0)
        MxTAgentEngine(storeRoot = root).use { engine ->
            fun project(action: String, configure: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
                engine.callTool("mxt_project", buildJsonObject { put("action", action); configure() })
                    .also { assertTrue(it["ok"]!!.jsonPrimitive.boolean, "$it") }
            project("open_car") { put("car_id", car.id); put("revision", 1) }
            project("create_draft") { put("from_revision", 1) }
            val draft = requireNotNull(engine.activeBinFile)
            val before = draft.readBytes()
            AgentLogAndDynoService.setLogFiles(
                engine, listOf(File("example/me7/logs/me7/log_typical_20180722_131032.csv")), replace = true
            )
            for (dryRun in listOf(true, false)) {
                val response = engine.callTool("mxt_optimize", buildJsonObject {
                    put("apply_to_draft", !dryRun)
                    put("dry_run", dryRun)
                    put("targets", kotlinx.serialization.json.JsonArray(listOf(
                        kotlinx.serialization.json.JsonPrimitive("KFLDRL"),
                        kotlinx.serialization.json.JsonPrimitive("KFLDIMX")
                    )))
                })
                assertTrue(response["ok"]!!.jsonPrimitive.boolean, "$response")
                assertTrue(response["warnings"]!!.jsonArray.any { "holds a 10 % run" in it.jsonPrimitive.content })
                assertFalse(response["suggested_maps"]!!.jsonArray.any {
                    it.jsonObject["map"]?.jsonPrimitive?.content in setOf("KFLDRL", "KFLDIMX")
                })
                assertContentEquals(before, draft.readBytes())
            }
        }
    }

    @Test
    fun `proposal and apply both keep all boost and PID maps of an oscillation run`(@TempDir dir: File) {
        val root = File(dir, "store")
        val store = ProjectStore(root)
        val stock = File("binaries/me7/8D0907551M-0002.bin")
        val definition = File("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf")
        val car = store.createCar(
            store.addCustomer("Shop").id, "S4-Osc", EcuPlatform.ME7, stock,
            CarDefinitions(xdf = definition.absolutePath), Car.NO_PROFILE, null
        )
        val run = File(dir, "osc-run.bin")
        // Stock 551M offsets from 8D0907551M-20170411-16bit-kfzw.xdf:
        // UMDYLDR at 0x197A9 (8-bit, 10*X -> max 0xFF = 2550 hPa)
        // LDRQ0S at 0x1D978 (16-bit LE, 0.05*X -> 10.0 %/100hPa = 200 = 0x00C8)
        // LDRQ1ST at 0x1D99A (16x16-bit LE -> 0.0 in all 16 cells)
        run.writeBytes(stock.readBytes().also { bytes ->
            bytes[0x197A9] = 0xFF.toByte()
            bytes[0x1D978] = 0xC8.toByte()
            bytes[0x1D979] = 0x00
            repeat(32) { offset -> bytes[0x1D99A + offset] = 0x00 }
        })
        store.importRevision(car.id, run, "Oscillation run", null, onTheCar = false, parent = 0)
        MxTAgentEngine(storeRoot = root).use { engine ->
            fun project(action: String, configure: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
                engine.callTool("mxt_project", buildJsonObject { put("action", action); configure() })
                    .also { assertTrue(it["ok"]!!.jsonPrimitive.boolean, "$it") }
            project("open_car") { put("car_id", car.id); put("revision", 1) }
            project("create_draft") { put("from_revision", 1) }
            val draft = requireNotNull(engine.activeBinFile)
            val before = draft.readBytes()
            AgentLogAndDynoService.setLogFiles(
                engine, listOf(File("example/me7/logs/me7/log_typical_20180722_131032.csv")), replace = true
            )
            val allFive = listOf("KFLDRL", "KFLDIMX", "KFLDRQ0", "KFLDRQ1", "KFLDRQ2")
            for (dryRun in listOf(true, false)) {
                val response = engine.callTool("mxt_optimize", buildJsonObject {
                    put("apply_to_draft", !dryRun)
                    put("dry_run", dryRun)
                    put("targets", kotlinx.serialization.json.JsonArray(allFive.map {
                        kotlinx.serialization.json.JsonPrimitive(it)
                    }))
                })
                assertTrue(response["ok"]!!.jsonPrimitive.boolean, "$response")
                assertTrue(response["warnings"]!!.jsonArray.any { "holds an oscillation run" in it.jsonPrimitive.content })
                assertFalse(response["suggested_maps"]!!.jsonArray.any {
                    it.jsonObject["map"]?.jsonPrimitive?.content in allFive.toSet()
                })
                for (name in allFive) {
                    assertFalse(name in engine.pendingProposals, "Expected no pending proposal for $name")
                }
                assertContentEquals(before, draft.readBytes())
            }
        }
    }

    @Test
    fun `an optimizer D gain held at 0,6 of the P gain is proposed at or below it`(@TempDir dir: File) {
        val root = File(dir, "store")
        val store = ProjectStore(root)
        // The example XDF declares KFLDRQ2 twice and no KFLDRQ0, so here the second entry is made a P gain map
        // of its own: the 64 bytes at 0x1D92E of this copy, which no table of the XDF reads.
        val xdf = File("example/me7/xdf/8D0907551M-20170411-16bit-kfzw.xdf").readText()
        val second = xdf.lastIndexOf("<title>KFLDRQ2</title>")
        val gain = xdf.substring(second, xdf.indexOf("</XDFTABLE>", second))
        val definition = File(dir, "with-kfldrq0.xdf").apply {
            writeText(xdf.replace(gain, gain.replace("<title>KFLDRQ2</title>", "<title>KFLDRQ0</title>")
                .replace("0x1D8EE", "0x1D92E").replace("0.025000 * X", "0.050000 * X")))
        }
        val definitions = definition.inputStream().use { XdfParser.parseToList(it) }.second
        fun maps(bin: File) = bin.inputStream().use { BinParser.parseToList(it, definitions) }
        fun named(maps: List<Pair<TableDefinition, Map3d>>, name: String) = maps.first { it.first.tableName.substringBefore(" ") == name }
        // A D gain far above the P gain, so that the limit sets every cell the optimizer changes.
        val bin = File(dir, "high-d.bin").also { File("binaries/me7/8D0907551M-0002.bin").copyTo(it) }
        val (dDefinition, dStock) = named(maps(bin), "KFLDRQ2")
        val high = Map3d(dStock).apply { zAxis.forEach { it.fill(10.0) } }
        BinWriter.write(bin, dDefinition, high)
        // The P gain the optimizer proposes from 0,2 leaves a cap whose nearest count is above it.
        val (pDefinition, pStock) = named(maps(bin), "KFLDRQ0")
        BinWriter.write(bin, pDefinition, Map3d(pStock).apply { zAxis.forEach { it.fill(0.2) } })
        val car = store.createCar(
            store.addCustomer("Shop").id, "S4", EcuPlatform.ME7, bin,
            CarDefinitions(xdf = definition.absolutePath), Car.NO_PROFILE, null
        )
        MxTAgentEngine(storeRoot = root).use { engine ->
            fun call(tool: String, configure: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit) =
                engine.callTool(tool, buildJsonObject(configure))
                    .also { assertTrue(it["ok"]!!.jsonPrimitive.boolean, "$it") }
            call("mxt_project") { put("action", "open_car"); put("car_id", car.id) }
            AgentLogAndDynoService.setLogFiles(
                engine, listOf(File("example/me7/logs/me7/log_typical_20180722_131032.csv")), replace = true
            )
            call("mxt_optimize") { put("dry_run", true) }

            val (proposedDefinition, d) = engine.pendingProposals.getValue("KFLDRQ2")
            val p = engine.pendingProposals["KFLDRQ0"]?.second ?: named(maps(bin), "KFLDRQ0").second
            val held = d.yAxis.indices.flatMap { r -> d.xAxis.indices.map { c -> r to c } }
                .filter { (r, c) -> d.zAxis[r][c] < 9.0 && d.yAxis[r] >= 2500.0 }
            assertTrue(held.isNotEmpty(), "the logs change no D gain")
            for ((r, c) in held) {
                val cap = 0.6 * p.lookup(d.xAxis[c], d.yAxis[r])
                val stored = BinWriter.storedValue(proposedDefinition.zAxis, d.zAxis[r][c])
                assertTrue(stored <= cap + 1e-9, "${d.yAxis[r]} rpm, ${d.xAxis[c]}: $stored is above $cap")
            }
        }
    }
}

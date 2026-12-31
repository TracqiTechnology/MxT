package agent

import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.MapAssignment
import data.project.ProjectStore
import domain.port.CalibrationMapSlot
import domain.model.intaketemp.ColdLogs
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import replay.RawXdf
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentPickedTableWritesTest {
    @Test
    fun `KFMIOP proposes and writes the picked map`(@TempDir dir: File) =
        verifyWrite(dir, CalibrationMapSlot.KFMIOP) { engine, apply ->
            engine.calibrate("kfmiop", apply) {
                put("target_map_mbar", 3400.0)
                put("target_boost_mbar", 3100.0)
            }
        }

    @Test
    fun `KFMIRL proposes and writes the picked map`(@TempDir dir: File) =
        verifyWrite(dir, CalibrationMapSlot.KFMIRL) { engine, apply ->
            engine.calibrate("kfmirl", apply) { put("use_pending_kfmiop", false) }
        }

    @Test
    fun `KFZW proposes and writes the picked map`(@TempDir dir: File) =
        verifyWrite(dir, CalibrationMapSlot.KFZW) { engine, apply ->
            engine.calibrate("kfzw", apply) { put("target_max_load", 174.0) }
        }

    @Test
    fun `KFZWOP proposes and writes the picked map`(@TempDir dir: File) =
        verifyWrite(dir, CalibrationMapSlot.KFZWOP) { engine, apply ->
            engine.calibrate("kfzwop", apply) { put("target_max_load", 210.0) }
        }

    @Test
    fun `MLHFM proposes and writes the picked curve`(@TempDir dir: File) =
        verifyWrite(dir, CalibrationMapSlot.MLHFM, "log_typical_20190623_172212.csv") { engine, apply ->
            engine.calibrate("mlhfm", apply) { put("poly_degree", 6) }
        }

    @Test
    fun `Throttle Handoff proposes and writes the picked KFVPDKSD`(@TempDir dir: File) =
        verifyWrite(dir, CalibrationMapSlot.KFVPDKSD, "me7logger.csv") { engine, apply ->
            engine.calibrate("kfvpdksd", apply) {}
        }

    @Test
    fun `WDKUGDN proposes and writes the picked curve`(@TempDir dir: File) =
        verifyWrite(dir, CalibrationMapSlot.WDKUGDN) { engine, apply ->
            engine.calibrate("wdkugdn", apply) { put("reference_pvdk_hpa", 1400.0) }
        }

    @Test
    fun `Optimizer proposes and writes the picked KFPBRK`(@TempDir dir: File) {
        val log = File(dir, "steady.csv").apply {
            writeText(buildString {
                appendLine("TIME,nmot,wdkba,ldtvm,pus_w,pvdks_w,gangi,pssol_w,plsol_w,rlsol_w,rl_w,tans")
                repeat(60) { row ->
                    val rpm = 2000 + row % 20 * 200
                    appendLine("${row * 0.05},$rpm,95,45,1000,1800,3,1800,1800,168,150,20")
                }
            })
        }
        verifyWrite(dir, CalibrationMapSlot.KFPBRK, log = log) { engine, apply ->
            engine.callTool("mxt_optimize", buildJsonObject {
                put("apply_to_draft", apply)
                put("targets", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive("KFPBRK"))))
                put("tolerance_mbar", 10.0)
            })
        }
    }

    @Test
    fun `Torque monitor uses the picked KFMIOP as its reference and writes only the monitor`(@TempDir dir: File) {
        val fixture = PickedTable(dir, CalibrationMapSlot.KFMIOP) { bytes, pick ->
            val range = requireNotNull(pick.z.bytes)
            bytes.fill(0, range.first, range.last + 1)
        }
        fixture.open().use { engine ->
            val before = engine.draft().readBytes()
            val answer = engine.calibrate("torque_monitor", true) {}
            assertTrue(answer.getValue("ok").jsonPrimitive.boolean, "$answer")
            val monitor = answer.getValue("tables").jsonArray.map { it.jsonObject }
                .single { it.getValue("map").jsonPrimitive.content == "KFMI_UM" }
            assertTrue(monitor.getValue("changed_cells").jsonPrimitive.content.toInt() > 0, "$answer")
            assertTrue(answer.getValue("write_result").jsonObject.getValue("ok").jsonPrimitive.boolean, "$answer")
            val bytes = engine.draft().readBytes()
            val monitorRange = RawXdf(fixture.definition).tables.first { it.name == "KFMI_UM" }.z.bytes!!
            assertFalse(before.inRange(monitorRange).contentEquals(bytes.inRange(monitorRange)))
            assertContentEquals(before.inRange(fixture.symbolRange), bytes.inRange(fixture.symbolRange))
            assertContentEquals(before.inRange(fixture.pickedRange), bytes.inRange(fixture.pickedRange))
        }
    }

    @Test
    fun `Protection audit uses the picked KFMIOP`(@TempDir dir: File) {
        val fixture = PickedTable(dir, CalibrationMapSlot.KFMIOP) { bytes, pick ->
            val zeroed = RawXdf(File("example/me7/xdf/8D0907551M-20190711.xdf"))
                .tables.first { it.name == "KFMIZUFIL" }
            listOf(pick, zeroed).forEach { table ->
                val range = requireNotNull(table.z.bytes)
                bytes.fill(0, range.first, range.last + 1)
            }
        }
        fixture.open().use { engine ->
            val before = engine.draft().readBytes()
            val override = engine.calibrate("kfmiop", false) {
                put("map_name", "KFMIOP")
                put("target_map_mbar", 3600.0)
                put("target_boost_mbar", 3300.0)
            }
            assertTrue(override.getValue("ok").jsonPrimitive.boolean, "$override")
            assertEquals("KFMIOP", override.getValue("map").jsonPrimitive.content)
            val answer = engine.calibrate("protection", true) {}
            assertTrue(answer.getValue("ok").jsonPrimitive.boolean, "$answer")
            val audit = answer.getValue("kfmizufil_audit").jsonObject
            // Both the selected torque reference and the monitor contain zero, so no cell exceeds the monitor.
            assertEquals(0, audit.getValue("exceeded_cells").jsonPrimitive.content.toInt())
            assertContentEquals(before, engine.draft().readBytes())
        }
    }

    @Test
    fun `KFZWOP refuses the picked map's decreasing load axis`(@TempDir dir: File) {
        val fixture = PickedTable(dir, CalibrationMapSlot.KFZWOP) { bytes, pick ->
            val x = pick.x!!.address!!
            bytes[x] = bytes[x + 2]
            bytes[x + 1] = bytes[x + 3]
        }
        fixture.open().use { engine ->
            val before = engine.draft().readBytes()
            val result = engine.calibrate("kfzwop", true) { put("target_max_load", 210.0) }
            assertFalse(result.getValue("ok").jsonPrimitive.boolean, "$result")
            assertEquals("Nothing can be calculated: this KFZWOP map's axes are not strictly increasing.",
                result.getValue("error").jsonPrimitive.content)
            assertContentEquals(before, engine.draft().readBytes())
        }
    }

    @Test
    fun `KFMIRL refuses the picked KP map when its layout is guessed`(@TempDir dir: File) {
        val fixture = PickedTable(dir, CalibrationMapSlot.KFMIRL)
        fixture.open().use { engine ->
            val before = engine.draft().readBytes()
            // The XDF fixture supplies the storage, and the KP reader's metadata marks that view as guessed.
            engine.mapList = engine.mapList.map { (definition, map) ->
                val marked = if (definition.zAxis.address == fixture.pickedRange.first) definition.copy(kpAddressNote = true)
                    else definition
                marked to map
            }
            val result = engine.calibrate("kfmirl", true) {}
            assertFalse(result.getValue("ok").jsonPrimitive.boolean, "$result")
            assertEquals(
                "MxT reads this KP's KFMIRL only by guessing its layout (the KP stores no counted record for it), " +
                    "so its axes can't be trusted, and the KFMIRL it would write is calculated from them",
                result.getValue("error").jsonPrimitive.content,
            )
            assertContentEquals(before, engine.draft().readBytes())
        }
    }

    @Test
    fun `Throttle Handoff refuses a picked map with the wrong pressure ratio step`(@TempDir dir: File) {
        val fixture = PickedTable(dir, CalibrationMapSlot.KFMIOP, role = CalibrationMapSlot.KFVPDKSD)
        fixture.open().use { engine ->
            val before = engine.draft().readBytes()
            val result = engine.calibrate("kfvpdksd", true) {}
            assertFalse(result.getValue("ok").jsonPrimitive.boolean, "$result")
            assertEquals("'Selected calibration table' is not a KFVPDKSD layout: one count is 0.001526 here, " +
                "KFVPDKSD stores 2/65536 (a ratio) or 200/65536 (percent) per count. " +
                "No suggestion is calculated and nothing is written.", result.getValue("error").jsonPrimitive.content)
            assertContentEquals(before, engine.draft().readBytes())
        }
    }

    @Test
    fun `WDKUGDN asks for a choice when two physical KFURLs are left unassigned`(@TempDir dir: File) {
        val fixture = PickedTable(dir, CalibrationMapSlot.KFURL, label = "KFURL alternate", assign = false)
        fixture.open().use { engine ->
            val before = engine.draft().readBytes()
            val result = engine.calibrate("wdkugdn", true) {}
            assertFalse(result.getValue("ok").jsonPrimitive.boolean, "$result")
            assertEquals("KFURL is defined twice — select one in Setup", result.getValue("error").jsonPrimitive.content)
            assertContentEquals(before, engine.draft().readBytes())
        }
    }

    @Test
    fun `Intake Temp's ignition write uses the picked KFZW breakpoints`(@TempDir dir: File) {
        val fixture = PickedTable(dir, CalibrationMapSlot.KFZW) { bytes, pick ->
            val x = pick.x!!.address!!
            // 171–187.5% load at 0.75% per count. Both samples below use the first cell of this
            // reference map, but land in different cells on the symbol map's stock breakpoints.
            repeat(12) { bytes[x + it] = (228 + it * 2).toByte() }
        }
        val log = File(dir, "warm.csv")
        ColdLogs.csv(log, ColdLogs.pull(4000.0, 25.0, load = 120.0, knock = 1.5) +
            ColdLogs.pull(4000.0, 45.0, load = 150.0, knock = 4.5))
        fixture.open().use { engine ->
            engine.call("mxt_logs") { put("action", "load"); put("path", log.absolutePath) }
            val draft = engine.draft()
            val before = draft.readBytes()
            val answer = engine.calibrate("intake_temp", true) {}
            assertTrue(answer.getValue("ok").jsonPrimitive.boolean, "$answer")
            val offset = RawXdf(fixture.definition).tables.first { it.name.startsWith("KFZWWLNM") }.z
            val changes = offset.values(before).flatten().zip(offset.values(draft.readBytes()).flatten()) { old, new -> old - new }
            // The reference logged 1.5°, the warm row logged 4.5° and has full warm-up weight.
            assertTrue(changes.any { kotlin.math.abs(it - 3.0) < 0.01 }, "$answer")
            assertContentEquals(before.inRange(fixture.symbolRange), draft.readBytes().inRange(fixture.symbolRange))
            assertContentEquals(before.inRange(fixture.pickedRange), draft.readBytes().inRange(fixture.pickedRange))
        }
    }

    @Test
    fun `MED17 torque follows the picked KFMIRL when it changes KFMIOP`(@TempDir dir: File) {
        val fixture = PickedTable(dir, CalibrationMapSlot.KFMIRL, family = EcuPlatform.MED17)
        fixture.open().use { engine ->
            val draft = engine.draft()
            val before = draft.readBytes()
            fun callTorque(apply: Boolean) = engine.call("mxt_calibrate_med17") {
                put("calculator", "kfmiop")
                put("target_max_load", 220.0)
                put("include_monitor", false)
                put("include_ignition", false)
                put("apply_to_draft", apply)
            }
            val answer = callTorque(false)
            assertEquals(fixture.assignment.title, engine.pendingProposals["KFMIRL"]?.first?.tableName, "$answer")
            assertContentEquals(before, draft.readBytes())
            val applied = callTorque(true)
            assertTrue(applied.getValue("write_result").jsonObject.getValue("ok").jsonPrimitive.boolean, "$applied")
            val after = draft.readBytes()
            assertContentEquals(before.inRange(fixture.symbolRange), after.inRange(fixture.symbolRange))
            assertFalse(before.inRange(fixture.pickedRange).contentEquals(after.inRange(fixture.pickedRange)))
        }
    }

    @Test
    fun `PID simulation refuses a picked duty map in ms per rev`(@TempDir dir: File) {
        val fixture = PickedTable(dir, CalibrationMapSlot.KFLDRL, zUnits = "ms/rev")
        fixture.open().use { engine ->
            val result = engine.callTool("mxt_simulate", buildJsonObject {
                put("mode", "pid")
                put("target_mbar", 2300.0)
            })
            assertFalse(result.getValue("ok").jsonPrimitive.boolean, "$result")
            assertEquals("Selected calibration table uses ms/rev units instead of % / mbar. " +
                "Writing mbar-derived LDRPID values is blocked to protect your BIN.", result.getValue("error").jsonPrimitive.content)
        }
    }

    private fun verifyWrite(
        dir: File,
        slot: CalibrationMapSlot,
        logName: String? = null,
        log: File? = null,
        run: (MxTAgentEngine, Boolean) -> JsonObject,
    ) {
        val fixture = PickedTable(dir, slot)
        fixture.open().use { engine ->
            val draft = engine.draft()
            val before = draft.readBytes()
            val loadedLog = log ?: logName?.let { File("example/me7/logs/me7", it).copyTo(File(dir, it)) }
            if (loadedLog != null) {
                engine.call("mxt_logs") { put("action", "load"); put("path", loadedLog.absolutePath) }
            }
            val proposal = run(engine, false)
            assertTrue(proposal.getValue("ok").jsonPrimitive.boolean, "$proposal")
            val target = engine.pendingProposals[slot.name]?.first
            assertEquals(fixture.assignment.title, target?.tableName, "$proposal")
            assertEquals(fixture.pickedRange.first, target?.zAxis?.address)
            assertContentEquals(before, draft.readBytes())
            val applied = run(engine, true)
            assertTrue(applied.getValue("ok").jsonPrimitive.boolean, "$applied")
            assertTrue(applied["write_result"]?.jsonObject?.getValue("ok")?.jsonPrimitive?.boolean == true, "$applied")
            val after = draft.readBytes()
            assertContentEquals(before.inRange(fixture.symbolRange), after.inRange(fixture.symbolRange))
            assertFalse(before.inRange(fixture.pickedRange).contentEquals(after.inRange(fixture.pickedRange)), "$applied")
        }
    }

    /** Duplicates one public table into three unoccupied regions, with physically independent axes. */
    private class PickedTable(
        dir: File,
        slot: CalibrationMapSlot,
        family: EcuPlatform = EcuPlatform.ME7,
        zUnits: String? = null,
        role: CalibrationMapSlot = slot,
        label: String = "Selected calibration table",
        assign: Boolean = true,
        alter: (ByteArray, RawXdf.Table) -> Unit = { _, _ -> },
    ) {
        val assignment: MapAssignment
        val symbolRange: IntRange
        val pickedRange: IntRange
        val definition: File
        private val store = ProjectStore(File(dir, "project"))
        private val car: Car

        init {
            val template = File("example/me7/xdf/8D0907551M-20190711.xdf")
            val raw = RawXdf(template)
            val symbol = raw.tables.first { it.name == slot.name }
            symbolRange = requireNotNull(symbol.z.bytes)
            val xml = template.readText()
            fun tableWithTitle(title: String) = requireNotNull(
                Regex("""<XDFTABLE\b(?:(?!</XDFTABLE>).)*?<title>$title</title>.*?</XDFTABLE>""", RegexOption.DOT_MATCHES_ALL)
                    .find(xml)
            ).value
            val table = tableWithTitle(slot.name)
            val source = File("example/me7/bin/8D0907551M-0002.bin").readBytes()
            val bytes = source.copyOf()
            val occupied = raw.tables.flatMap { listOfNotNull(it.x, it.y, it.z) }.mapNotNull { it.bytes }
            val addressPattern = Regex("""mmedaddress="0x([0-9A-Fa-f]+)"""")
            var next = 0x70000
            fun relocate(text: String) = text.replace(addressPattern) { entry ->
                val address = entry.groupValues[1].toInt(16)
                val dest = next
                next += 0x1000
                require(occupied.none { it.first < dest + 2048 && it.last >= dest - 2 })
                // Also carry the count inline immediately before a stored axis.
                source.copyInto(bytes, dest - 2, address - 2, address + 2048)
                "mmedaddress=\"0x${dest.toString(16)}\""
            }
            val alternate = relocate(table).replaceFirst("<title>${slot.name}</title>", "<title>$label</title>")
            val pickedTable = if (zUnits == null) alternate else {
                val split = alternate.lastIndexOf("<units>")
                alternate.substring(0, split) + alternate.substring(split)
                    .replaceFirst("<units>${symbol.z.units}</units>", "<units>$zUnits</units>")
            }
            var fixtureXml = xml.replaceFirst(table, table + "\n" + pickedTable)
            if (slot == CalibrationMapSlot.KFVPDKSD) {
                // The public steady map shares the symbol table's axis. Give it its own storage here
                // so the paired write cannot resample the symbol table as an axis sibling.
                val steady = tableWithTitle("KFVPDKSE")
                fixtureXml = fixtureXml.replaceFirst(steady, relocate(steady))
            }
            definition = File(dir, "picked.xdf").apply { writeText(fixtureXml) }
            val pick = RawXdf(definition).tables.single { it.name == label }
            pickedRange = requireNotNull(pick.z.bytes)
            assignment = MapAssignment(label, pick.description, pick.z.units)
            alter(bytes, pick)
            val bin = File(dir, "stock.bin").apply { writeBytes(bytes) }
            car = store.createCar(
                store.addCustomer("Shop").id, "Picked calibration", family, bin,
                CarDefinitions(xdf = definition.absolutePath), Car.NO_PROFILE, null,
                setup = CarSetup(maps = if (assign) mapOf(role.storageKey to assignment) else emptyMap()),
            )
        }

        fun open() = MxTAgentEngine(storeRoot = store.root).apply {
            call("mxt_project") { put("action", "open_car"); put("car_id", car.id) }
            call("mxt_project") { put("action", "create_draft"); put("from_revision", 0) }
        }
    }

    companion object {
        private fun ByteArray.inRange(range: IntRange) = copyOfRange(range.first, range.last + 1)

        private fun MxTAgentEngine.draft() = checkNotNull(writableDraftBin())

        private fun MxTAgentEngine.calibrate(calc: String, apply: Boolean, args: JsonObjectBuilder.() -> Unit) =
            callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", calc)
                put("apply_to_draft", apply)
                args()
            })

        private fun MxTAgentEngine.call(tool: String, args: JsonObjectBuilder.() -> Unit) =
            callTool(tool, buildJsonObject(args)).also { assertTrue(it.getValue("ok").jsonPrimitive.boolean, "$it") }
    }
}

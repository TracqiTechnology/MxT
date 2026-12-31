package agent

import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.MapAssignment
import data.project.ProjectStore
import domain.port.CalibrationMapSlot
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.RecordedProfileLogCar
import java.io.File
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AgentSetupTargetsTest {
    @Test
    fun `KRKTE proposes and writes to the selected scalar unless a call names another`(@TempDir dir: File) {
        val fixture = Scalars(dir)
        fixture.engine().use { engine ->
            val draft = engine.openDraft(fixture.car.id)
            val before = draft.readBytes()
            val proposal = engine.calibrate("krkte") { put("injector_cc", 650.0) }
            assertTrue(proposal.getValue("ok").jsonPrimitive.boolean, "$proposal")
            assertEquals("Shop injector constant", proposal["map"]?.jsonPrimitive?.content)
            assertEquals(0x120, engine.pendingProposals.getValue("KRKTE").first.zAxis.address)
            assertContentEquals(before, draft.readBytes())

            val applied = engine.calibrate("krkte") {
                put("injector_cc", 650.0)
                put("apply_to_draft", true)
            }
            assertTrue(applied.getValue("write_result").jsonObject.getValue("ok").jsonPrimitive.boolean, "$applied")
            val after = draft.readBytes()
            assertContentEquals(before.copyOfRange(0x100, 0x102), after.copyOfRange(0x100, 0x102))
            assertFalse(before.copyOfRange(0x120, 0x122).contentEquals(after.copyOfRange(0x120, 0x122)))

            val explicit = engine.calibrate("krkte") {
                put("map_name", "KRKTE")
                put("injector_cc", 650.0)
                put("apply_to_draft", true)
            }
            assertEquals("KRKTE", explicit["map"]?.jsonPrimitive?.content)
            assertTrue(explicit.getValue("write_result").jsonObject.getValue("ok").jsonPrimitive.boolean, "$explicit")
            val named = draft.readBytes()
            assertFalse(after.copyOfRange(0x100, 0x102).contentEquals(named.copyOfRange(0x100, 0x102)))
            assertContentEquals(after.copyOfRange(0x120, 0x122), named.copyOfRange(0x120, 0x122))

            val address = engine.calibrate("krkte") {
                put("address_hex", "0x100")
                put("injector_cc", 550.0)
                put("apply_to_draft", true)
            }
            assertEquals("KRKTE", address["map"]?.jsonPrimitive?.content)
            assertTrue(address.getValue("write_result").jsonObject.getValue("ok").jsonPrimitive.boolean, "$address")
            val addressed = draft.readBytes()
            assertFalse(named.copyOfRange(0x100, 0x102).contentEquals(addressed.copyOfRange(0x100, 0x102)))
            assertContentEquals(named.copyOfRange(0x120, 0x122), addressed.copyOfRange(0x120, 0x122))
        }
    }

    @Test
    fun `KRKTE proposes for the opened revision's pick`(@TempDir dir: File) {
        val fixture = Scalars(dir)
        val older = fixture.xdf.copyTo(File(dir, "previous.xdf"))
        val entry = fixture.store.addDefinition(
            fixture.car.id, CarDefinitions(xdf = older.absolutePath),
            maps = mapOf(CalibrationMapSlot.KRKTE.storageKey to MapAssignment("Shop injector constant", "", "ms/%")),
        )
        fixture.store.setRevisionDefinition(fixture.car.id, 0, entry.id)
        fixture.store.updateCar(fixture.car.id) {
            it.copy(setup = it.setup.copy(maps = mapOf(
                CalibrationMapSlot.KRKTE.storageKey to MapAssignment("KRKTE", "", "ms/%"),
            )))
        }
        fixture.engine().use { engine ->
            engine.call("mxt_project") {
                put("action", "open_car")
                put("car_id", fixture.car.id)
                put("revision", 0)
            }
            val proposal = engine.calibrate("krkte") {}
            assertEquals("Shop injector constant", proposal["map"]?.jsonPrimitive?.content)
            assertEquals(0x120, engine.pendingProposals.getValue("KRKTE").first.zAxis.address)
        }
    }

    @Test
    fun `a missing Boost Control pick refuses apply and leaves the draft intact`(@TempDir dir: File) {
        val fixture = RecordedProfileLogCar(dir, EcuPlatform.ME7)
        fixture.store.updateCar(fixture.car.id) {
            it.copy(setup = it.setup.copy(maps = mapOf(
                CalibrationMapSlot.KFLDRL.storageKey to MapAssignment("Missing duty table", "", "%"),
            )))
        }
        MxTAgentEngine(storeRoot = fixture.root).use { engine ->
            val draft = engine.openDraft(fixture.car.id)
            val before = draft.readBytes()
            engine.call("mxt_logs") { put("action", "load"); put("path", fixture.customLog.absolutePath) }
            val result = engine.calibrate("ldrpid") {
                put("apply_to_draft", true)
                put("min_throttle_pct", 60.0)
                put("filter_transients", false)
            }
            assertFalse(result.getValue("ok").jsonPrimitive.boolean, "$result")
            assertTrue(result.getValue("error").jsonPrimitive.content.contains("Missing duty table"), "$result")
            assertContentEquals(before, draft.readBytes())
        }
    }

    @Test
    fun `MLHFM refuses the two dimensional Setup pick before loading a log`(@TempDir dir: File) {
        val fixture = RecordedProfileLogCar(dir, EcuPlatform.ME7)
        fixture.store.updateCar(fixture.car.id) {
            it.copy(setup = it.setup.copy(maps = mapOf(
                CalibrationMapSlot.MLHFM.storageKey to MapAssignment("KFMIOP", "Optimal engine torque map", "%"),
            )))
        }
        MxTAgentEngine(storeRoot = fixture.root).use { engine ->
            val draft = engine.openDraft(fixture.car.id)
            val before = draft.readBytes()
            val result = engine.calibrate("mlhfm") { put("apply_to_draft", true) }
            assertFalse(result.getValue("ok").jsonPrimitive.boolean, "$result")
            assertEquals("MLHFM must be a one-dimensional curve.", result.getValue("error").jsonPrimitive.content)
            assertContentEquals(before, draft.readBytes())
        }
    }

    @Test
    fun `MED17 KRKATE and injector scaling use the Setup native constant`(@TempDir dir: File) {
        val fixture = Scalars(dir, EcuPlatform.MED17)
        fixture.engine().use { engine ->
            val draft = engine.openDraft(fixture.car.id)
            val before = draft.readBytes()
            fun run(calculator: String, args: JsonObjectBuilder.() -> Unit) =
                engine.callTool("mxt_calibrate_med17", buildJsonObject {
                    put("calculator", calculator)
                    put("target", "GDI")
                    args()
                })
            val proposal = run("krkate") { put("injector_cc", 700.0) }
            assertTrue(proposal.getValue("ok").jsonPrimitive.boolean, "$proposal")
            assertEquals("Shop injector constant", proposal.getValue("target_maps").jsonArray.single().jsonPrimitive.content)
            val applied = run("krkate") { put("injector_cc", 700.0); put("apply_to_draft", true) }
            assertTrue(applied.getValue("write_result").jsonObject.getValue("ok").jsonPrimitive.boolean, "$applied")
            val after = draft.readBytes()
            assertContentEquals(before.copyOfRange(0x100, 0x102), after.copyOfRange(0x100, 0x102))
            assertFalse(before.copyOfRange(0x120, 0x122).contentEquals(after.copyOfRange(0x120, 0x122)))

            val scaled = run("dual_injection") {
                put("sub_action", "scale_injector")
                put("old_flow_cc", 700.0)
                put("new_flow_cc", 1050.0)
                put("apply_to_draft", true)
            }
            assertTrue(scaled.getValue("write_result").jsonObject.getValue("ok").jsonPrimitive.boolean, "$scaled")
            val bytes = draft.readBytes()
            assertContentEquals(after.copyOfRange(0x100, 0x102), bytes.copyOfRange(0x100, 0x102))
            assertFalse(after.copyOfRange(0x120, 0x122).contentEquals(bytes.copyOfRange(0x120, 0x122)))
        }
    }

    @Test
    fun `MCP advertises an optional address and writes the addressed ME7 scalar`(@TempDir dir: File) =
        checkMcpAddress(dir, EcuPlatform.ME7, "mxt_calibrate_me7", "krkte")

    @Test
    fun `MCP advertises an optional address and writes the addressed MED17 scalar`(@TempDir dir: File) =
        checkMcpAddress(dir, EcuPlatform.MED17, "mxt_calibrate_med17", "krkate")

    private fun checkMcpAddress(dir: File, family: EcuPlatform, tool: String, calculator: String) {
        val fixture = Scalars(dir, family)
        fixture.engine().use { engine ->
            val draft = engine.openDraft(fixture.car.id)
            val before = draft.readBytes()
            val server = MxTMcpServer(engine)
            val result = server.request("tools/call") {
                put("name", tool)
                putJsonObject("arguments") {
                    put("calculator", calculator)
                    put("target", "GDI")
                    put("address_hex", "0x140")
                    put("injector_cc", 750.0)
                    put("apply_to_draft", true)
                }
            }
            val answer = Json.parseToJsonElement(
                result.getValue("content").jsonArray.single().jsonObject.getValue("text").jsonPrimitive.content,
            ).jsonObject
            assertTrue(answer.getValue("ok").jsonPrimitive.boolean, "$answer")
            assertTrue(answer.getValue("write_result").jsonObject.getValue("ok").jsonPrimitive.boolean, "$answer")
            val bytes = draft.readBytes()
            assertFalse(before.copyOfRange(0x140, 0x142).contentEquals(bytes.copyOfRange(0x140, 0x142)))
            assertContentEquals(before.copyOfRange(0x100, 0x102), bytes.copyOfRange(0x100, 0x102))
            assertContentEquals(before.copyOfRange(0x120, 0x122), bytes.copyOfRange(0x120, 0x122))

            val schema = server.request("tools/list").getValue("tools").jsonArray.map { it.jsonObject }
                .single { it.getValue("name").jsonPrimitive.content == tool }.getValue("inputSchema").jsonObject
            val properties = schema.getValue("properties").jsonObject
            val required = schema.getValue("required").jsonArray.map { it.jsonPrimitive.content }
            for (field in listOf("address_hex", "map_name")) {
                assertEquals("string", properties.getValue(field).jsonObject.getValue("type").jsonPrimitive.content)
                assertFalse(field in required)
            }
        }
    }

    private fun MxTMcpServer.request(method: String, params: JsonObjectBuilder.() -> Unit = {}): JsonObject {
        val request = buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put("method", method)
            putJsonObject("params", params)
        }
        val reply = Json.parseToJsonElement(checkNotNull(handleMessage(request.toString()))).jsonObject
        return reply.getValue("result").jsonObject
    }

    private class Scalars(dir: File, family: EcuPlatform = EcuPlatform.ME7) {
        private val slot = if (family == EcuPlatform.ME7) CalibrationMapSlot.KRKTE else CalibrationMapSlot.KRKTE_GDI
        private val symbol = if (family == EcuPlatform.ME7) "KRKTE" else "KRKATE"
        val store = ProjectStore(File(dir, "store"))
        val xdf = File(dir, "scalar.xdf").apply {
            writeText("""
                <XDFFORMAT version="1.60">
                  <XDFHEADER><deftitle>Injector constants</deftitle></XDFHEADER>
                  ${constant(symbol, "0x100")}
                  ${constant("Shop injector constant", "0x120")}
                  ${constant("Addressed injector constant", "0x140")}
                </XDFFORMAT>
            """.trimIndent())
        }
        private val bin = File(dir, "source.bin").apply {
            writeBytes(ByteArray(512).also { it[0x100] = 60; it[0x120] = 70; it[0x140] = 80 })
        }
        val car = store.createCar(
            store.addCustomer("Shop").id, "Scalar test car", family, bin,
            CarDefinitions(xdf = xdf.absolutePath), Car.NO_PROFILE, null,
            setup = CarSetup(maps = mapOf(
                slot.storageKey to MapAssignment("Shop injector constant", "", "ms/%"),
            )),
        )

        fun engine() = MxTAgentEngine(storeRoot = store.root)

        private fun constant(title: String, address: String) = """
            <XDFCONSTANT uniqueid="$address" flags="0x0">
              <title>$title</title>
              <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="$address" mmedelementsizebits="16" />
              <units>ms/%</units>
              <MATH equation="0.001 * X"><VAR id="X"/></MATH>
            </XDFCONSTANT>
        """.trimIndent()
    }

    private fun MxTAgentEngine.openDraft(carId: String): File {
        call("mxt_project") { put("action", "open_car"); put("car_id", carId) }
        val draft = call("mxt_project") { put("action", "create_draft"); put("from_revision", 0) }
        return File(draft.getValue("draft_bin").jsonPrimitive.content)
    }

    private fun MxTAgentEngine.calibrate(calculator: String, args: JsonObjectBuilder.() -> Unit) =
        callTool("mxt_calibrate_me7", buildJsonObject { put("calculator", calculator); args() })

    private fun MxTAgentEngine.call(tool: String, args: JsonObjectBuilder.() -> Unit) =
        callTool(tool, buildJsonObject(args)).also { assertTrue(it.getValue("ok").jsonPrimitive.boolean, "$it") }
}

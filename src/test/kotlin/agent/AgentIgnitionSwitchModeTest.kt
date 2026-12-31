package agent

import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.profile.MapDefinitionRef
import data.project.Car
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.MapAssignment
import data.project.ProjectStore
import domain.port.CalibrationMapSlot
import ecu.api.CalibrationStrategy
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AgentIgnitionSwitchModeTest {
    @Test
    fun `MED17 torque stretches picked ignition with 2D KFMIOP and saved switch maps`(@TempDir dir: File) {
        withDraft(dir, EcuPlatform.MED17, ds1 = true) { engine, draft ->
            val before = draft.readBytes()
            val answer = engine.call("mxt_calibrate_med17") {
                put("calculator", "kfmiop")
                put("target_max_load", 225.0)
                put("include_ignition", true)
                put("apply_to_draft", true)
            }
            assertTrue(answer.getValue("write_result").jsonObject.getValue("ok").jsonPrimitive.boolean, "$answer")
            val after = draft.readBytes()
            // At 0.0234375% per count, 225% = 9600 counts. Both axes belong to the batch.
            assertEquals(9600, countAt(after, 0x104), "DS1 switch load axis")
            assertEquals(9600, countAt(after, 0x204), "Setup-picked KFZW load axis")
            assertContentEquals(before.copyOfRange(0x280, 0x2C6), after.copyOfRange(0x280, 0x2C6))
        }
        val ignitionDir = File(dir, "family-targets").apply { mkdir() }
        withDraft(ignitionDir, EcuPlatform.MED17, ds1 = true) { engine, draft ->
            val before = draft.readBytes()
            val answer = engine.call("mxt_calibrate_med17") {
                put("calculator", "kfzw")
                put("target_max_load", 225.0)
                put("apply_to_draft", true)
            }
            assertEquals(listOf(gasoline, ethanol), answer.getValue("kfzw_targets").jsonArray.map { it.jsonPrimitive.content })
            assertTrue(answer.getValue("write_result").jsonObject.getValue("ok").jsonPrimitive.boolean, "$answer")
            val after = draft.readBytes()
            assertEquals(9600, countAt(after, 0x104))
            assertContentEquals(before.copyOfRange(0x200, 0x246), after.copyOfRange(0x200, 0x246))
            assertContentEquals(before.copyOfRange(0x280, 0x2C6), after.copyOfRange(0x280, 0x2C6))
        }
    }

    @Test
    fun `MED17 ignition without DS1 targets uses picked KFZW with 2D KFMIOP`(@TempDir dir: File) {
        verifySingleIgnition(dir, EcuPlatform.MED17, "Selected ignition table", 0x204, 0x104)
    }

    @Test
    fun `MED9 ignition uses its configured switch map by default`(@TempDir dir: File) {
        verifySingleIgnition(dir, EcuPlatform.MED9, "Configured switch table", 0x104, 0x204)
    }

    @Test
    fun `ME7 agent finds knock in the RPM column Setup names`(@TempDir dir: File) =
        verifyNamedKnock(dir, EcuPlatform.ME7)

    @Test
    fun `MED17 agent finds knock in the RPM column Setup names`(@TempDir dir: File) =
        verifyNamedKnock(dir, EcuPlatform.MED17)

    private fun verifyNamedKnock(dir: File, family: EcuPlatform) {
        val names = mapOf(
            "RPM_COLUMN_HEADER" to "CustomRpm",
            "THROTTLE_PLATE_ANGLE_HEADER" to "PlateAngle",
            "INTAKE_TEMPERATURE_HEADER" to "ChargeTemp",
        )
        val settings = ConfigurationProfile(name = "Custom logging", ecuPlatform = family.name, logHeaders = names, med17LogHeaders = names)
        val med17 = family == EcuPlatform.MED17
        val log = File(dir, "knock.csv").apply {
            writeText(if (med17) "DS1 firmware:test,TESTCAR,MED17\nTime(s),CustomRpm,PlateAngle,ChargeTemp,rl_w,wkrv_1\n"
                else "TIME,CustomRpm,PlateAngle,ChargeTemp,rl_w,dwkrz_1\n")
            appendText((0 until 8).joinToString("") { "${it / 10.0},4000,100,13,135,3\n" })
        }
        withDraft(dir, family, settings = settings) { engine, _ ->
            engine.call("mxt_logs") { put("action", "load"); put("path", log.absolutePath) }
            val answer = engine.call(if (med17) "mxt_calibrate_med17" else "mxt_calibrate_me7") {
                put("calculator", "kfzw")
                put("map_name", "Selected ignition table")
                put("apply_knock_retard", true)
            }
            assertEquals(1, answer.getValue("knock_cells_pulled").jsonPrimitive.int)
            assertEquals(-3.0, answer.getValue("min_delta_deg").jsonPrimitive.double)
        }
    }

    private fun verifySingleIgnition(dir: File, family: EcuPlatform, title: String, changed: Int, unchanged: Int) {
        withDraft(dir, family) { engine, draft ->
            val before = draft.readBytes()
            val answer = engine.call(if (family == EcuPlatform.MED17) "mxt_calibrate_med17" else "mxt_calibrate_me7") {
                put("calculator", "kfzw")
                put("target_max_load", 225.0)
                put("apply_to_draft", true)
            }
            assertEquals(listOf(title), answer.getValue("kfzw_targets").jsonArray.map { it.jsonPrimitive.content })
            assertTrue(answer.getValue("write_result").jsonObject.getValue("ok").jsonPrimitive.boolean, "$answer")
            val after = draft.readBytes()
            assertEquals(9600, countAt(after, changed))
            assertEquals(7680, countAt(after, unchanged))
            assertContentEquals(before.copyOfRange(0x280, 0x2C6), after.copyOfRange(0x280, 0x2C6))
        }
    }

    private fun withDraft(
        dir: File,
        family: EcuPlatform,
        ds1: Boolean = false,
        settings: ConfigurationProfile? = null,
        run: (MxTAgentEngine, File) -> Unit,
    ) {
        fun table(title: String, address: Int, unit: String, cellStep: String) = """
            <XDFTABLE flags="0x0">
              <title>$title</title>
              <XDFAXIS id="x"><EMBEDDEDDATA mmedaddress="${hex(address)}" mmedelementsizebits="16" mmedcolcount="3"/><indexcount>3</indexcount><units>%</units><MATH equation="0.0234375 * X"><VAR id="X"/></MATH></XDFAXIS>
              <XDFAXIS id="y"><EMBEDDEDDATA mmedaddress="${hex(address + 0x20)}" mmedelementsizebits="16" mmedcolcount="2"/><indexcount>2</indexcount><units>RPM</units><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
              <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="${hex(address + 0x40)}" mmedelementsizebits="8" mmedrowcount="2" mmedcolcount="3"/><units>$unit</units><MATH equation="$cellStep * X"><VAR id="X"/></MATH></XDFAXIS>
            </XDFTABLE>
        """.trimIndent()
        val switchTitle = if (ds1) gasoline else "Configured switch table"
        val definition = File(dir, "ignition.xdf").apply {
            writeText("""
                <XDFFORMAT version="1.60">
                <XDFHEADER><deftitle>Ignition fixture</deftitle><DEFAULTS lsbfirst="1"/></XDFHEADER>
                ${table("KFMIOP", 0x40, "%", "0.5")}
                ${table(switchTitle, 0x100, "Grad KW", "0.75")}
                ${if (ds1) table(ethanol, 0x180, "Grad KW", "0.75") else ""}
                ${table("Selected ignition table", 0x200, "Grad KW", "0.75")}
                ${table("KFZW", 0x280, "Grad KW", "0.75")}
                </XDFFORMAT>
            """.trimIndent())
        }
        val counts = ByteBuffer.allocate(1024).order(ByteOrder.LITTLE_ENDIAN)
        for (address in listOf(0x40, 0x100, 0x180, 0x200, 0x280)) {
            counts.putShort(address, 3840)
            counts.putShort(address + 2, 5760)
            counts.putShort(address + 4, if (address == 0x280) 10240 else 7680)
            counts.putShort(address + 0x20, 2000)
            counts.putShort(address + 0x22, 4000)
            counts.put(address + 0x40, 20)
            counts.put(address + 0x41, 60)
            counts.put(address + 0x42, 100)
            counts.put(address + 0x43, 30)
            counts.put(address + 0x44, 70)
            counts.put(address + 0x45, 110)
        }
        val bin = File(dir, "ignition.bin").apply { writeBytes(counts.array()) }
        val store = ProjectStore(File(dir, "store"))
        val car = store.createCar(
            store.addCustomer("Shop").id, "Ignition fixture", family, bin,
            CarDefinitions(xdf = definition.absolutePath), Car.NO_PROFILE, null,
            setup = CarSetup(
                maps = mapOf(CalibrationMapSlot.KFZW.storageKey to MapAssignment("Selected ignition table", "", "Grad KW")),
                kfzwSwitchMaps = listOf(MapDefinitionRef(switchTitle, "", "Grad KW")),
                calibrationStrategy = CalibrationStrategy.DS1.takeIf { ds1 },
                settings = settings,
            ),
        )
        MxTAgentEngine(storeRoot = store.root).use { engine ->
            engine.call("mxt_project") { put("action", "open_car"); put("car_id", car.id) }
            val draft = engine.call("mxt_project") { put("action", "create_draft"); put("from_revision", 0) }
            run(engine, File(draft.getValue("draft_bin").jsonPrimitive.content))
        }
    }

    private fun MxTAgentEngine.call(tool: String, args: JsonObjectBuilder.() -> Unit) =
        callTool(tool, buildJsonObject(args)).also { assertTrue(it.getValue("ok").jsonPrimitive.boolean, "$it") }

    private fun hex(address: Int) = "0x${address.toString(16)}"
    private fun countAt(bytes: ByteArray, address: Int) =
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getShort(address).toInt()

    private val gasoline = "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 0"
    private val ethanol = "Ignition GDI ex cam control/std valve lift (MAIN) Ethanol 0"
}

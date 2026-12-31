package agent

import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.CarSetup
import data.project.MapAssignment
import data.project.ProjectStore
import domain.port.CalibrationMapSlot
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AgentSetupSensitivityTest {
    @Test
    fun `explicit KFMIOP override proposal does not leak into subsequent Setup-backed KFMIRL or KFZW sync`(@TempDir dir: File) {
        fun table(title: String, address: Int, xUnit: String, xEq: String, zUnit: String, zEq: String, zBits: Int = 16) = """
            <XDFTABLE flags="0x0">
              <title>$title</title>
              <XDFAXIS id="x"><EMBEDDEDDATA mmedaddress="0x${address.toString(16)}" mmedelementsizebits="16" mmedcolcount="3"/><indexcount>3</indexcount><units>$xUnit</units><MATH equation="$xEq"><VAR id="X"/></MATH></XDFAXIS>
              <XDFAXIS id="y"><EMBEDDEDDATA mmedaddress="0x${(address + 0x20).toString(16)}" mmedelementsizebits="16" mmedcolcount="2"/><indexcount>2</indexcount><units>RPM</units><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
              <XDFAXIS id="z"><EMBEDDEDDATA mmedaddress="0x${(address + 0x40).toString(16)}" mmedelementsizebits="$zBits" mmedrowcount="2" mmedcolcount="3"/><units>$zUnit</units><MATH equation="$zEq"><VAR id="X"/></MATH></XDFAXIS>
            </XDFTABLE>
        """.trimIndent()

        val xdf = File(dir, "chaining.xdf").apply {
            writeText("""
                <XDFFORMAT version="1.60">
                <XDFHEADER><deftitle>Proposal chaining sensitivity fixture</deftitle><DEFAULTS lsbfirst="1"/></XDFHEADER>
                ${table("KFMIOP", 0x100, "%", "0.0234375 * X", "%", "0.01 * X")}
                ${table("Shop torque table", 0x200, "%", "0.0234375 * X", "%", "0.01 * X")}
                ${table("KFMIRL", 0x300, "%", "0.01 * X", "%", "0.0234375 * X")}
                ${table("KFZW", 0x400, "%", "0.0234375 * X", "Grad KW", "0.75 * X", zBits = 8)}
                </XDFFORMAT>
            """.trimIndent())
        }

        val buf = ByteBuffer.allocate(1536).order(ByteOrder.LITTLE_ENDIAN)
        fun writeRpm(base: Int) {
            buf.putShort(base + 0x20, 2000)
            buf.putShort(base + 0x22, 4000)
        }
        // Canonical KFMIOP at 0x100: load [75%, 127.5%, 180%] = [3200, 5440, 7680] counts; torque [30%, 60%, 95%] = [3000, 6000, 9500].
        buf.putShort(0x100, 3200); buf.putShort(0x102, 5440); buf.putShort(0x104, 7680)
        writeRpm(0x100)
        for (row in 0..1) {
            buf.putShort(0x140 + row * 6, 3000)
            buf.putShort(0x142 + row * 6, 6000)
            buf.putShort(0x144 + row * 6, 9500)
        }
        // Setup-picked Shop torque table at 0x200: load [75%, 112.5%, 150%] = [3200, 4800, 6400] counts; torque [25%, 55%, 90%].
        buf.putShort(0x200, 3200); buf.putShort(0x202, 4800); buf.putShort(0x204, 6400)
        writeRpm(0x200)
        for (row in 0..1) {
            buf.putShort(0x240 + row * 6, 2500)
            buf.putShort(0x242 + row * 6, 5500)
            buf.putShort(0x244 + row * 6, 9000)
        }
        // KFMIRL at 0x300: torque [25%, 55%, 90%] = [2500, 5500, 9000]; load [75%, 112.5%, 150%] = [3200, 4800, 6400].
        buf.putShort(0x300, 2500); buf.putShort(0x302, 5500); buf.putShort(0x304, 9000)
        writeRpm(0x300)
        for (row in 0..1) {
            buf.putShort(0x340 + row * 6, 3200)
            buf.putShort(0x342 + row * 6, 4800)
            buf.putShort(0x344 + row * 6, 6400)
        }
        // KFZW at 0x400: load [60%, 90%, 120%] = [2560, 3840, 5120] counts; timing [32, 24, 16] counts.
        buf.putShort(0x400, 2560); buf.putShort(0x402, 3840); buf.putShort(0x404, 5120)
        writeRpm(0x400)
        for (row in 0..1) {
            buf.put(0x440 + row * 3, 32)
            buf.put(0x441 + row * 3, 24)
            buf.put(0x442 + row * 3, 16)
        }

        val bin = File(dir, "chaining.bin").apply { writeBytes(buf.array()) }
        val store = ProjectStore(File(dir, "store"))
        val car = store.createCar(
            store.addCustomer("Shop").id,
            "Proposal chaining car",
            EcuPlatform.ME7,
            bin,
            CarDefinitions(xdf = xdf.absolutePath),
            Car.NO_PROFILE,
            null,
            setup = CarSetup(
                maps = mapOf(
                    CalibrationMapSlot.KFMIOP.storageKey to MapAssignment("Shop torque table", "", "%"),
                ),
            ),
        )

        MxTAgentEngine(storeRoot = store.root).use { engine ->
            engine.call("mxt_project") { put("action", "open_car"); put("car_id", car.id) }
            val created = engine.call("mxt_project") { put("action", "create_draft"); put("from_revision", 0) }
            val draft = File(created.getValue("draft_bin").jsonPrimitive.content)

            // 1. Explicit map_name override stages a high-load proposal (> 230%) for canonical KFMIOP.
            val overrideProposal = engine.call("mxt_calibrate_me7") {
                put("calculator", "kfmiop")
                put("map_name", "KFMIOP")
                put("target_map_mbar", 3200.0)
                put("target_boost_mbar", 3000.0)
            }
            assertEquals("KFMIOP", overrideProposal.getValue("map").jsonPrimitive.content)
            assertTrue(overrideProposal.getValue("max_map_load_pct").jsonPrimitive.double > 230.0, "$overrideProposal")

            // 2. Subsequent KFMIRL call with default use_pending_kfmiop=true must ignore the mismatched
            // override proposal and invert Setup's Shop torque table (top load = 6400 * 0.0234375 = 150.0%).
            val kfmirl = engine.call("mxt_calibrate_me7") {
                put("calculator", "kfmirl")
            }
            assertEquals(150.0, kfmirl.getValue("source_kfmiop_top_load").jsonPrimitive.double, "$kfmirl")

            // 3. Subsequent KFZW sync_x_from_kfmiop=true must sync KFZW's load axis to Setup's Shop torque table
            // ([3200, 4800, 6400] counts = [75%, 112.5%, 150%]), not the staged canonical KFMIOP override.
            val kfzw = engine.call("mxt_calibrate_me7") {
                put("calculator", "kfzw")
                put("sync_x_from_kfmiop", true)
                put("apply_to_draft", true)
            }
            assertTrue(kfzw.getValue("write_result").jsonObject.getValue("ok").jsonPrimitive.boolean, "$kfzw")
            val after = ByteBuffer.wrap(draft.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(3200, after.getShort(0x400).toInt())
            assertEquals(4800, after.getShort(0x402).toInt())
            assertEquals(6400, after.getShort(0x404).toInt())
        }
    }

    private fun MxTAgentEngine.call(tool: String, args: JsonObjectBuilder.() -> Unit) =
        callTool(tool, buildJsonObject(args)).also { assertTrue(it.getValue("ok").jsonPrimitive.boolean, "$it") }
}

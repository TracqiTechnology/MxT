package agent

import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.draft.DraftCar
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.addJsonObject
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class MotronicTimingWriteProofTest {
    @Test
    fun `Motronic agent writes only the edited timing cells and refuses pressure derived writes`(@TempDir tmp: File) {
        val baseBin = File("example/motronic/06A906018CG.bin")
        assertTrue(baseBin.isFile)
        val input = File(tmp, "motronic_proof.bin").apply { baseBin.copyTo(this, overwrite = true) }
        val xdf = File(tmp, "motronic_m383.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.60">
                  <XDFHEADER>
                    <BASEOFFSET offset="0" subtract="0"/>
                  </XDFHEADER>
                  <XDFTABLE uniqueid="0x1">
                    <title>KFMDOPT</title>
                    <XDFAXIS id="x" uniqueid="0x10">
                      <units>ms/rev</units>
                      <indexcount>2</indexcount>
                      <EMBEDDEDDATA mmedaddress="0x100" mmedelementsizebits="8" mmedcolcount="2" mmedrowcount="1"/>
                      <MATH equation="X*0.05"><VAR id="X"/></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y" uniqueid="0x11">
                      <units>rpm</units>
                      <indexcount>2</indexcount>
                      <EMBEDDEDDATA mmedaddress="0x104" mmedelementsizebits="8" mmedcolcount="2" mmedrowcount="1"/>
                      <MATH equation="X*40"><VAR id="X"/></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <units>%</units>
                      <EMBEDDEDDATA mmedaddress="0x110" mmedelementsizebits="8" mmedcolcount="2" mmedrowcount="2"/>
                      <MATH equation="X*0.5"><VAR id="X"/></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x2">
                    <title>KFZWOPT</title>
                    <XDFAXIS id="x" uniqueid="0x20">
                      <units>ms/rev</units>
                      <indexcount>2</indexcount>
                      <EMBEDDEDDATA mmedaddress="0x120" mmedelementsizebits="8" mmedcolcount="2" mmedrowcount="1"/>
                      <MATH equation="X*0.05"><VAR id="X"/></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y" uniqueid="0x21">
                      <units>rpm</units>
                      <indexcount>2</indexcount>
                      <EMBEDDEDDATA mmedaddress="0x124" mmedelementsizebits="8" mmedcolcount="2" mmedrowcount="1"/>
                      <MATH equation="X*40"><VAR id="X"/></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <units>deg</units>
                      <EMBEDDEDDATA mmedaddress="0x130" mmedelementsizebits="8" mmedcolcount="2" mmedrowcount="2"/>
                      <MATH equation="0.75*X-22.5"><VAR id="X"/></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x3">
                    <title>KFZW</title>
                    <XDFAXIS id="x" uniqueid="0x30">
                      <units>ms/rev</units>
                      <indexcount>2</indexcount>
                      <EMBEDDEDDATA mmedaddress="0x140" mmedelementsizebits="8" mmedcolcount="2" mmedrowcount="1"/>
                      <MATH equation="X*0.05"><VAR id="X"/></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="y" uniqueid="0x31">
                      <units>rpm</units>
                      <indexcount>2</indexcount>
                      <EMBEDDEDDATA mmedaddress="0x144" mmedelementsizebits="8" mmedcolcount="2" mmedrowcount="1"/>
                      <MATH equation="X*40"><VAR id="X"/></MATH>
                    </XDFAXIS>
                    <XDFAXIS id="z">
                      <units>deg</units>
                      <EMBEDDEDDATA mmedaddress="0x150" mmedelementsizebits="8" mmedcolcount="2" mmedrowcount="2"/>
                      <MATH equation="0.75*X-22.5"><VAR id="X"/></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x4">
                    <title>KFLDRL</title>
                    <XDFAXIS id="z">
                      <units>ms/rev</units>
                      <EMBEDDEDDATA mmedaddress="0x160" mmedelementsizebits="8" mmedcolcount="1" mmedrowcount="1"/>
                      <MATH equation="X*0.05"><VAR id="X"/></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x5">
                    <title>KFLDIMX</title>
                    <XDFAXIS id="z">
                      <units>ms/rev</units>
                      <EMBEDDEDDATA mmedaddress="0x170" mmedelementsizebits="8" mmedcolcount="1" mmedrowcount="1"/>
                      <MATH equation="X*0.05"><VAR id="X"/></MATH>
                    </XDFAXIS>
                  </XDFTABLE>
                </XDFFORMAT>
                """.trimIndent()
            )
        }
        // Seed strictly increasing axes in the temp BIN copy
        val bytes = input.readBytes()
        for (base in listOf(0x100, 0x120, 0x140)) {
            bytes[base] = 20; bytes[base + 1] = 80
            bytes[base + 4] = 25; bytes[base + 5] = 100
        }
        for (base in listOf(0x130, 0x150)) {
            bytes[base] = 60; bytes[base + 1] = 56
            bytes[base + 2] = 54; bytes[base + 3] = 50
        }
        input.writeBytes(bytes)
        val before = input.readBytes()

        MxTAgentEngine(storeRoot = File(tmp, "store")).use { agent ->
            val store = agent.store
            val customer = store.addCustomer("Tuner")
            val car = store.createCar(customer.id, "AGU", EcuPlatform.MOTRONIC, input, CarDefinitions(xdf = xdf.path), Car.NO_PROFILE, null)
            fun call(tool: String, arguments: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit): JsonObject =
                agent.callTool(tool, buildJsonObject(arguments))

            fun JsonObject.assertOk() = assertEquals("true", get("ok")?.jsonPrimitive?.content, toString())

            call("mxt_project") { put("action", "open_car"); put("car_id", car.id); put("load_logs", false) }.assertOk()
            call("mxt_project") { put("action", "create_draft"); put("from_revision", 0) }.assertOk()
            val draft = requireNotNull(agent.draftService.draftOf(DraftCar(car.id, store.carDir(car.id)))).binFile

            val torque = call("mxt_calibrate_me7") {
                put("calculator", "kfmiop")
                put("map_name", "KFMDOPT")
                put("target_map_mbar", 2500)
                put("apply_to_draft", true)
            }
            assertEquals("false", torque["ok"]?.jsonPrimitive?.content, torque.toString())
            assertTrue(torque.toString().contains("writing is blocked to protect your BIN"), torque.toString())
            assertContentEquals(before, draft.readBytes())

            val boost = call("mxt_calibrate_me7") {
                put("calculator", "ldrpid")
                put("apply_to_draft", true)
            }
            assertEquals("false", boost["ok"]?.jsonPrimitive?.content, boost.toString())
            assertTrue(boost.toString().contains("writing is blocked to protect your BIN"), boost.toString())
            assertContentEquals(before, draft.readBytes())

            fun edit(map: String, row: Int, column: Int, value: Double) {
                call("mxt_write_map") {
                    put("map_name", map)
                    putJsonArray("edits") {
                        addJsonObject {
                            put("row", row)
                            put("col", column)
                            put("value", value)
                        }
                    }
                }.assertOk()
            }

            edit("KFZWOPT", 0, 0, 21.0)
            val optimumWritten = draft.readBytes()
            assertEquals(listOf(0x130), before.indices.filter { before[it] != optimumWritten[it] })
            assertEquals(58, optimumWritten[0x130].toInt() and 0xff) // (21 + 22.5) / 0.75

            edit("KFZW", 1, 1, 13.5)
            val after = draft.readBytes()
            assertEquals(listOf(0x130, 0x153), before.indices.filter { before[it] != after[it] })
            assertEquals(48, after[0x153].toInt() and 0xff) // (13.5 + 22.5) / 0.75
            assertContentEquals(before, store.revisionBin(car.id, 0).readBytes())
        }
    }
}

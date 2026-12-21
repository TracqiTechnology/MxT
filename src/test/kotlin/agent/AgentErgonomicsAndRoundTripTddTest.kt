package agent

import data.model.EcuPlatform
import data.project.Car
import data.project.CarDefinitions
import data.project.ProjectStore
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class AgentErgonomicsAndRoundTripTddTest {

    private val me7Bin = File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.bin")
    private val me7Xdf = File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.xdf")

    private fun setupProjectCar(dir: File): Pair<MxTAgentEngine, String> {
        assertTrue(me7Bin.isFile && me7Xdf.isFile, "Missing canonical ME7 5120+16bit fixtures")
        val store = ProjectStore(dir)
        val customer = store.addCustomer("Test Customer")
        val car = store.createCar(
            customerId = customer.id,
            name = "Test B5 S4",
            family = EcuPlatform.ME7,
            stockBin = me7Bin,
            definitions = CarDefinitions(xdf = me7Xdf.absolutePath),
            profileName = Car.NO_PROFILE,
            partNumber = "8D0907551M"
        )
        store.setHack5120(car.id, true)
        val eng = MxTAgentEngine(storeRoot = dir)
        return eng to car.id
    }

    @Test
    fun `open_car with explicit revision loads that revision even when a draft exists`(@TempDir dir: File) {
        val (eng, carId) = setupProjectCar(dir)
        try {
            // Open R0, create draft R1, and mutate NMAX in draft R1 (6800 -> 7500)
            val open0 = eng.callTool("mxt_project", buildJsonObject {
                put("action", "open_car"); put("car_id", carId); put("load_logs", false)
            })
            assertTrue(open0["ok"]!!.jsonPrimitive.boolean)
            val baseNmax = eng.callTool("mxt_inspect_map", buildJsonObject {
                put("action", "get"); put("map_name", "NMAX")
            })["z_values"]!!.jsonArray[0].jsonArray[0].jsonPrimitive.double

            val draft = eng.callTool("mxt_project", buildJsonObject {
                put("action", "create_draft"); put("from_revision", 0)
            })
            assertTrue(draft["ok"]!!.jsonPrimitive.boolean)
            val wr = eng.callTool("mxt_write_map", buildJsonObject {
                put("map_name", "NMAX"); put("scalar_value", 7500.0); put("dry_run", false)
            })
            assertTrue(wr["ok"]!!.jsonPrimitive.boolean && wr["written"]!!.jsonPrimitive.boolean)

            // Explicitly opening revision=0 must read R0 (6800), NOT silently serve draft R1 (7500)!
            val reopenR0 = eng.callTool("mxt_project", buildJsonObject {
                put("action", "open_car"); put("car_id", carId); put("revision", 0); put("load_logs", false)
            })
            assertTrue(reopenR0["ok"]!!.jsonPrimitive.boolean)
            assertNull(reopenR0["open_draft"]?.takeIf { it !is kotlinx.serialization.json.JsonNull }, "Explicit revision=0 must not attach draft")
            val r0Nmax = eng.callTool("mxt_inspect_map", buildJsonObject {
                put("action", "get"); put("map_name", "NMAX")
            })["z_values"]!!.jsonArray[0].jsonArray[0].jsonPrimitive.double
            assertEquals(baseNmax, r0Nmax, 1.0, "Explicit revision=0 must read base R0 NMAX, not draft's 7500")

            // Omitting revision still auto-attaches the open draft R1 (7500)
            val reopenDraft = eng.callTool("mxt_project", buildJsonObject {
                put("action", "open_car"); put("car_id", carId); put("load_logs", false)
            })
            assertTrue(reopenDraft["ok"]!!.jsonPrimitive.boolean)
            assertEquals("R1", reopenDraft["open_draft"]!!.jsonPrimitive.content)
            val draftNmax = eng.callTool("mxt_inspect_map", buildJsonObject {
                put("action", "get"); put("map_name", "NMAX")
            })["z_values"]!!.jsonArray[0].jsonArray[0].jsonPrimitive.double
            assertEquals(7500.0, draftNmax, 1.0)
        } finally {
            eng.close()
        }
    }

    @Test
    fun `diff_draft reports all modified XDF tables including non-snapshot maps without duplicates`(@TempDir dir: File) {
        val (eng, carId) = setupProjectCar(dir)
        try {
            eng.callTool("mxt_project", buildJsonObject {
                put("action", "open_car"); put("car_id", carId); put("load_logs", false)
            })
            eng.callTool("mxt_project", buildJsonObject {
                put("action", "create_draft"); put("from_revision", 0)
            })

            // Modify three maps outside the core simulator snapshot (NMAX, KFSZT, FKKVS)
            assertTrue(eng.callTool("mxt_write_map", buildJsonObject {
                put("map_name", "NMAX"); put("scalar_value", 7500.0)
            })["written"]!!.jsonPrimitive.boolean)
            assertTrue(eng.callTool("mxt_write_map", buildJsonObject {
                put("map_name", "FKKVS"); put("scale_factor", 0.95)
            })["written"]!!.jsonPrimitive.boolean)
            assertTrue(eng.callTool("mxt_write_map", buildJsonObject {
                put("map_name", "KFSZT"); put("add_offset", 0.2)
            })["written"]!!.jsonPrimitive.boolean)

            val diff = eng.callTool("mxt_project", buildJsonObject { put("action", "diff_draft") })
            assertTrue(diff["ok"]!!.jsonPrimitive.boolean, "diff_draft failed: $diff")
            val mapChanges = diff["map_changes"]!!.jsonArray.map { it.jsonObject }
            val names = mapChanges.map { it["map"]!!.jsonPrimitive.content }
            assertTrue(names.any { it.equals("NMAX", ignoreCase = true) }, "diff_draft must include NMAX; got $names")
            assertTrue(names.any { it.equals("FKKVS", ignoreCase = true) }, "diff_draft must include FKKVS; got $names")
            assertTrue(names.any { it.equals("KFSZT", ignoreCase = true) }, "diff_draft must include KFSZT; got $names")

            // Ensure duplicate XDF alias entries sharing the exact same storage address are not double-counted
            val addrs = mapChanges.mapNotNull { it["address_hex"]?.jsonPrimitive?.content }
            assertEquals(addrs.distinct().size, addrs.size, "diff_draft must not emit duplicate storage addresses: $addrs")
        } finally {
            eng.close()
        }
    }

    @Test
    fun `findMap resolves canonical percent load LDRXN_1_A over PSI display alias`(@TempDir dir: File) {
        val (eng, carId) = setupProjectCar(dir)
        try {
            eng.callTool("mxt_project", buildJsonObject {
                put("action", "open_car"); put("car_id", carId); put("load_logs", false)
            })
            val res = eng.callTool("mxt_inspect_map", buildJsonObject {
                put("action", "get"); put("map_name", "LDRXN_1_A")
            })
            assertTrue(res["ok"]!!.jsonPrimitive.boolean, "inspect failed: $res")
            val desc = res["description"]!!.jsonPrimitive.content
            val zVals = res["z_values"]!!.jsonArray[0].jsonArray.map { it.jsonPrimitive.double }
            assertFalse(desc.contains("PSI", ignoreCase = true), "LDRXN_1_A must resolve % load table, not PSI alias: desc=$desc")
            assertTrue(zVals.max() > 100.0, "Stock LDRXN_1_A peak load should be ~145%, not ~13 PSI: max=${zVals.max()}")
        } finally {
            eng.close()
        }
    }

    @Test
    fun `mxt_inspect_map values at 8-bit max KFMIZUFIL round-trip through mxt_write_map without W5 overflow`(@TempDir dir: File) {
        val (eng, carId) = setupProjectCar(dir)
        try {
            eng.callTool("mxt_project", buildJsonObject {
                put("action", "open_car"); put("car_id", carId); put("load_logs", false)
            })
            eng.callTool("mxt_project", buildJsonObject {
                put("action", "create_draft"); put("from_revision", 0)
            })
            // Stock KFMIZUFIL row 7 (60% pedal) is 0xFF = 255 * 100/256 = 99.609375.
            // Previously inspect_map rounded it to 99.6094, causing mxt_write_map to fail W5!
            val inspected = eng.callTool("mxt_inspect_map", buildJsonObject {
                put("action", "get"); put("map_name", "KFMIZUFIL")
            })
            assertTrue(inspected["ok"]!!.jsonPrimitive.boolean)
            val zMatrix = inspected["z_values"]!!.jsonArray

            val writeBack = eng.callTool("mxt_write_map", buildJsonObject {
                put("map_name", "KFMIZUFIL")
                put("z_values", zMatrix)
                put("dry_run", true)
            })
            assertTrue(writeBack["ok"]!!.jsonPrimitive.boolean, "Round-trip write of inspected KFMIZUFIL must succeed: $writeBack")
            assertTrue(writeBack["round_trip_valid"]!!.jsonPrimitive.boolean)
            assertEquals(0, writeBack["changed_cells"]!!.jsonPrimitive.int, "Unchanged inspected matrix must decode to 0 changed cells")

            // BinWriter W5 must still strictly refuse genuine out-of-range values!
            val bad = eng.callTool("mxt_write_map", buildJsonObject {
                put("map_name", "KFMIZUFIL")
                put("edits", kotlinx.serialization.json.buildJsonArray {
                    add(buildJsonObject { put("row", 0); put("col", 0); put("value", 105.0) })
                })
                put("dry_run", true)
            })
            assertFalse(bad["ok"]!!.jsonPrimitive.boolean, "Genuine overflow 105% must still be refused by W5")
            assertNotEquals("ok", bad["code"]?.jsonPrimitive?.content)
        } finally {
            eng.close()
        }
    }
}

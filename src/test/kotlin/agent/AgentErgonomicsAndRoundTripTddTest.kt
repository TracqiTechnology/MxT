package agent

import data.model.EcuPlatform
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.project.Car
import data.project.CarDefinitions
import data.project.ProjectStore
import domain.math.map.Map3d
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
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
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class AgentErgonomicsAndRoundTripTddTest {

    private val me7Bin = File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.bin")
    private val me7Xdf = File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.xdf")

    private fun setupProjectCar(dir: File): Pair<MxTAgentEngine, String> {
        assertTrue(me7Bin.isFile && me7Xdf.isFile, "Missing canonical ME7 5120+16bit fixtures")
        val fixturesDir = File(dir, "fixtures").apply { mkdirs() }
        val tmpBin = File(fixturesDir, me7Bin.name)
        val tmpXdf = File(fixturesDir, me7Xdf.name)
        Files.copy(me7Bin.toPath(), tmpBin.toPath(), StandardCopyOption.REPLACE_EXISTING)
        Files.copy(me7Xdf.toPath(), tmpXdf.toPath(), StandardCopyOption.REPLACE_EXISTING)
        tmpBin.setWritable(true)

        val store = ProjectStore(File(dir, "store"))
        val customer = store.addCustomer("Test Customer")
        val car = store.createCar(
            customerId = customer.id,
            name = "Test B5 S4",
            family = EcuPlatform.ME7,
            stockBin = tmpBin,
            definitions = CarDefinitions(xdf = tmpXdf.absolutePath),
            profileName = Car.NO_PROFILE,
            partNumber = "8D0907551M"
        )
        store.setHack5120(car.id, true)
        val eng = MxTAgentEngine(storeRoot = File(dir, "store"))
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

            // Explicitly opening revision=0 must read R0 (baseNmax), NOT silently attach draft R1 (7500),
            // and must report existing_draft="Rev. 1" while refusing finish_draft while detached.
            val reopenR0 = eng.callTool("mxt_project", buildJsonObject {
                put("action", "open_car"); put("car_id", carId); put("revision", 0); put("load_logs", false)
            })
            assertTrue(reopenR0["ok"]!!.jsonPrimitive.boolean)
            assertNull(reopenR0["open_draft"]?.takeIf { it !is JsonNull }, "Explicit revision=0 must not attach draft")
            assertEquals("Rev. 1", reopenR0["existing_draft"]!!.jsonPrimitive.content, "existing_draft must report R1 on disk")
            val r0Nmax = eng.callTool("mxt_inspect_map", buildJsonObject {
                put("action", "get"); put("map_name", "NMAX")
            })["z_values"]!!.jsonArray[0].jsonArray[0].jsonPrimitive.double
            assertEquals(baseNmax, r0Nmax, 1.0, "Explicit revision=0 must read base R0 NMAX, not draft's 7500")

            val detachedFinish = eng.callTool("mxt_project", buildJsonObject {
                put("action", "finish_draft"); put("name", "Detached Finish Attempt")
            })
            assertFalse(detachedFinish["ok"]!!.jsonPrimitive.boolean, "finish_draft must refuse when draft is detached")
            assertEquals("no_draft", detachedFinish["code"]!!.jsonPrimitive.content)

            // Explicit open_draft=true alongside revision=0 attaches draft R1
            val explicitAttach = eng.callTool("mxt_project", buildJsonObject {
                put("action", "open_car"); put("car_id", carId); put("revision", 0); put("open_draft", true); put("load_logs", false)
            })
            assertTrue(explicitAttach["ok"]!!.jsonPrimitive.boolean)
            assertEquals("Rev. 1", explicitAttach["open_draft"]!!.jsonPrimitive.content)
            val attachedNmax = eng.callTool("mxt_inspect_map", buildJsonObject {
                put("action", "get"); put("map_name", "NMAX")
            })["z_values"]!!.jsonArray[0].jsonArray[0].jsonPrimitive.double
            assertEquals(7500.0, attachedNmax, 1.0)

            // Explicit open_draft=false with omitted revision loads R0 instead of auto-attaching draft
            val explicitNoDraft = eng.callTool("mxt_project", buildJsonObject {
                put("action", "open_car"); put("car_id", carId); put("open_draft", false); put("load_logs", false)
            })
            assertTrue(explicitNoDraft["ok"]!!.jsonPrimitive.boolean)
            assertNull(explicitNoDraft["open_draft"]?.takeIf { it !is JsonNull })
            assertEquals("Rev. 1", explicitNoDraft["existing_draft"]!!.jsonPrimitive.content)
            val noDraftNmax = eng.callTool("mxt_inspect_map", buildJsonObject {
                put("action", "get"); put("map_name", "NMAX")
            })["z_values"]!!.jsonArray[0].jsonArray[0].jsonPrimitive.double
            assertEquals(baseNmax, noDraftNmax, 1.0)

            // Omitting revision and open_draft still auto-attaches open draft R1 (7500)
            val reopenDraft = eng.callTool("mxt_project", buildJsonObject {
                put("action", "open_car"); put("car_id", carId); put("load_logs", false)
            })
            assertTrue(reopenDraft["ok"]!!.jsonPrimitive.boolean)
            assertEquals("Rev. 1", reopenDraft["open_draft"]!!.jsonPrimitive.content)
            val draftNmax = eng.callTool("mxt_inspect_map", buildJsonObject {
                put("action", "get"); put("map_name", "NMAX")
            })["z_values"]!!.jsonArray[0].jsonArray[0].jsonPrimitive.double
            assertEquals(7500.0, draftNmax, 1.0)
        } finally {
            eng.close()
        }
    }

    @Test
    fun `diff_draft reports all modified XDF tables including aliases, fine-LSB KFURL, and axis-only edits without duplicates`(@TempDir dir: File) {
        val (eng, carId) = setupProjectCar(dir)
        try {
            eng.callTool("mxt_project", buildJsonObject {
                put("action", "open_car"); put("car_id", carId); put("load_logs", false)
            })
            eng.callTool("mxt_project", buildJsonObject {
                put("action", "create_draft"); put("from_revision", 0)
            })

            // Modify maps outside the simulator snapshot (NMAX, KFSZT, FKKVS), duplicate-alias maps
            // (LAMFA @ 0x1c38e, LDRXN_1_A @ 0x1dcf4), a fine-LSB 1-count edit on KFURL (~2.29e-6),
            // and an axis-only edit on LAMFA's X axis.
            assertTrue(eng.callTool("mxt_write_map", buildJsonObject {
                put("map_name", "NMAX"); put("scalar_value", 7500.0)
            })["written"]!!.jsonPrimitive.boolean)
            assertTrue(eng.callTool("mxt_write_map", buildJsonObject {
                put("map_name", "FKKVS"); put("scale_factor", 0.95)
            })["written"]!!.jsonPrimitive.boolean)
            assertTrue(eng.callTool("mxt_write_map", buildJsonObject {
                put("map_name", "KFSZT"); put("add_offset", 0.2)
            })["written"]!!.jsonPrimitive.boolean)
            assertTrue(eng.callTool("mxt_write_map", buildJsonObject {
                put("map_name", "LAMFA")
                put("edits", buildJsonArray { add(buildJsonObject { put("row", 0); put("col", 5); put("value", 0.82) }) })
            })["written"]!!.jsonPrimitive.boolean)
            assertTrue(eng.callTool("mxt_write_map", buildJsonObject {
                put("map_name", "LDRXN_1_A")
                put("edits", buildJsonArray { add(buildJsonObject { put("row", 0); put("col", 8); put("value", 180.0) }) })
            })["written"]!!.jsonPrimitive.boolean)
            val kfurl00 = eng.callTool("mxt_inspect_map", buildJsonObject {
                put("action", "get"); put("map_name", "KFURL")
            })["z_values"]!!.jsonArray[0].jsonArray[0].jsonPrimitive.double
            assertTrue(eng.callTool("mxt_write_map", buildJsonObject {
                put("map_name", "KFURL")
                put("edits", buildJsonArray { add(buildJsonObject { put("row", 0); put("col", 0); put("value", kfurl00 + 2.5e-6) }) })
            })["written"]!!.jsonPrimitive.boolean)

            // Axis-only edit on KFKHFM (0 changed Z cells, axis_changed = true)
            val kfkhfmX = eng.callTool("mxt_inspect_map", buildJsonObject {
                put("action", "axis"); put("map_name", "KFKHFM")
            })["x_axis"]!!.jsonArray.map { it.jsonPrimitive.double }.toMutableList()
            kfkhfmX[0] = kfkhfmX[0] + 0.75
            assertTrue(eng.callTool("mxt_write_map", buildJsonObject {
                put("map_name", "KFKHFM")
                put("x_axis", buildJsonArray { kfkhfmX.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
            })["written"]!!.jsonPrimitive.boolean)

            val diff = eng.callTool("mxt_project", buildJsonObject { put("action", "diff_draft") })
            assertTrue(diff["ok"]!!.jsonPrimitive.boolean, "diff_draft failed: $diff")
            val mapChanges = diff["map_changes"]!!.jsonArray.map { it.jsonObject }
            val byName = mapChanges.associateBy { it["map"]!!.jsonPrimitive.content.uppercase() }

            assertTrue("NMAX" in byName, "diff_draft must include NMAX; got ${byName.keys}")
            assertEquals(1, byName["NMAX"]!!["changed_cells"]!!.jsonPrimitive.int)
            assertFalse(byName["NMAX"]!!["axis_changed"]!!.jsonPrimitive.boolean, "Unchanged scalar axis must report axis_changed=false")
            assertTrue("FKKVS" in byName, "diff_draft must include FKKVS; got ${byName.keys}")
            assertTrue(byName["FKKVS"]!!["changed_cells"]!!.jsonPrimitive.int >= 200)
            assertFalse(byName["FKKVS"]!!["axis_changed"]!!.jsonPrimitive.boolean, "Unchanged FKKVS axes must report axis_changed=false")
            assertTrue("KFSZT" in byName, "diff_draft must include KFSZT; got ${byName.keys}")
            assertTrue("KFURL" in byName, "diff_draft must include 1-count KFURL edit (~2.29e-6); got ${byName.keys}")
            assertEquals(1, byName["KFURL"]!!["changed_cells"]!!.jsonPrimitive.int)
            val kfkhfmDiff = byName["KFKHFM"] ?: error("diff_draft must report axis-only edit on KFKHFM; got ${byName.keys}")
            assertTrue(kfkhfmDiff["axis_changed"]!!.jsonPrimitive.boolean, "KFKHFM must flag axis_changed=true: $kfkhfmDiff")
            assertEquals(0, kfkhfmDiff["changed_cells"]!!.jsonPrimitive.int, "KFKHFM Z cells were untouched: $kfkhfmDiff")

            // Canonical non-alias views must be chosen for duplicate-address LAMFA and LDRXN_1_A
            val lamfaDiff = byName["LAMFA"] ?: error("diff_draft missing LAMFA; got ${byName.keys}")
            assertEquals(1, lamfaDiff["changed_cells"]!!.jsonPrimitive.int)
            val lamfaAbsDelta = kotlin.math.abs(lamfaDiff["max_signed_delta"]!!.jsonPrimitive.double)
            assertTrue(
                lamfaAbsDelta in 0.05..0.5,
                "LAMFA diff must report non-zero Lambda delta (~0.18), not 0 or AFR (~2.6): $lamfaDiff"
            )
            val ldrxnDiff = byName["LDRXN_1_A"] ?: error("diff_draft missing LDRXN_1_A; got ${byName.keys}")
            assertEquals("%", ldrxnDiff["unit"]!!.jsonPrimitive.content)
            assertEquals(1, ldrxnDiff["changed_cells"]!!.jsonPrimitive.int)
            assertTrue(
                ldrxnDiff["max_signed_delta"]!!.jsonPrimitive.double > 15.0,
                "LDRXN_1_A diff must report % load delta (~+35%), not PSI alias (~+5 PSI): $ldrxnDiff"
            )

            // Zero duplicate storage addresses across all diff entries (and every entry has address_hex)
            val addrs = mapChanges.mapNotNull { it["address_hex"]?.jsonPrimitive?.content }
            assertEquals(mapChanges.size, addrs.size, "Every diff_draft entry must include address_hex")
            assertEquals(addrs.distinct().size, addrs.size, "diff_draft must not emit duplicate storage addresses: $addrs")
        } finally {
            eng.close()
        }
    }

    @Test
    fun `findMap prefers canonical native views over display aliases, refuses missing coding variants, and honors address_hex`(@TempDir dir: File) {
        val (eng, carId) = setupProjectCar(dir)
        try {
            eng.callTool("mxt_project", buildJsonObject {
                put("action", "open_car"); put("car_id", carId); put("load_logs", false)
            })
            eng.callTool("mxt_project", buildJsonObject {
                put("action", "create_draft"); put("from_revision", 0)
            })

            // 1) Duplicate-title catalog prefix variants resolve canonical non-alias views
            val ldrxn = eng.callTool("mxt_inspect_map", buildJsonObject {
                put("action", "get"); put("map_name", "LDRXN_1_A")
            })
            assertTrue(ldrxn["ok"]!!.jsonPrimitive.boolean)
            assertFalse(ldrxn["description"]!!.jsonPrimitive.content.contains("PSI", ignoreCase = true))
            assertTrue(ldrxn["z_values"]!!.jsonArray[0].jsonArray.maxOf { it.jsonPrimitive.double } > 100.0)

            val kflbts = eng.callTool("mxt_inspect_map", buildJsonObject {
                put("action", "get"); put("map_name", "KFLBTS_0_A")
            })
            assertTrue(kflbts["ok"]!!.jsonPrimitive.boolean)
            assertFalse(kflbts["description"]!!.jsonPrimitive.content.contains("AFR", ignoreCase = true))
            assertTrue(kflbts["z_values"]!!.jsonArray[0].jsonArray.maxOf { it.jsonPrimitive.double } < 2.0)

            // 2) Non-catalog duplicate title where (AFR) sorts FIRST in 551M XDF must resolve native Lambda view
            val kflamkrl = eng.callTool("mxt_inspect_map", buildJsonObject {
                put("action", "get"); put("map_name", "KFLAMKRL")
            })
            assertTrue(kflamkrl["ok"]!!.jsonPrimitive.boolean)
            assertFalse(
                kflamkrl["description"]!!.jsonPrimitive.content.contains("AFR", ignoreCase = true),
                "KFLAMKRL must prefer non-(AFR) native Lambda view: $kflamkrl"
            )
            assertTrue(kflamkrl["z_values"]!!.jsonArray[0].jsonArray.maxOf { it.jsonPrimitive.double } < 2.0)

            // 3) Missing coding variant LDRXN_0_A must NOT silently hijack/overwrite LDRXN_1_A!
            val missingRead = eng.callTool("mxt_inspect_map", buildJsonObject {
                put("action", "get"); put("map_name", "LDRXN_0_A")
            })
            assertFalse(missingRead["ok"]!!.jsonPrimitive.boolean, "Missing LDRXN_0_A must not hijack LDRXN_1_A: $missingRead")
            val missingWrite = eng.callTool("mxt_write_map", buildJsonObject {
                put("map_name", "LDRXN_0_A"); put("scale_factor", 1.05); put("dry_run", false)
            })
            assertFalse(missingWrite["ok"]!!.jsonPrimitive.boolean, "mxt_write_map('LDRXN_0_A') must fail, never overwrite LDRXN_1_A")

            // 4) Explicit alias opt-in still resolves the requested display alias
            val hbnPsi = eng.callTool("mxt_inspect_map", buildJsonObject {
                put("action", "get"); put("map_name", "KFLDHBN_PSI")
            })
            assertTrue(hbnPsi["ok"]!!.jsonPrimitive.boolean)
            assertTrue(hbnPsi["unit"]!!.jsonPrimitive.content.contains("PSI", ignoreCase = true))

            val hbnMbar = eng.callTool("mxt_inspect_map", buildJsonObject {
                put("action", "get"); put("map_name", "KFLDHBN_mBar")
            })
            assertTrue(hbnMbar["ok"]!!.jsonPrimitive.boolean)
            assertTrue(hbnMbar["unit"]!!.jsonPrimitive.content.contains("mBar", ignoreCase = true))

            // 5) Explicit address_hex override selecting a DIFFERENT table than name-only resolution
            //    across get, cell, lookup, axis, and write_map (+ invalid hex refusal)
            val kfsztInfo = eng.callTool("mxt_inspect_map", buildJsonObject {
                put("action", "get"); put("map_name", "KFSZT")
            })
            val kfsztAddr = kfsztInfo["address_hex"]!!.jsonPrimitive.content
            assertNotEquals("0x1dcf4", kfsztAddr)

            val byAddrOverride = eng.callTool("mxt_inspect_map", buildJsonObject {
                put("action", "get"); put("map_name", "LDRXN_1_A"); put("address_hex", kfsztAddr)
            })
            assertTrue(byAddrOverride["ok"]!!.jsonPrimitive.boolean)
            assertEquals("KFSZT", byAddrOverride["name"]!!.jsonPrimitive.content, "address_hex must override name-only lookup")

            val cellByAddr = eng.callTool("mxt_inspect_map", buildJsonObject {
                put("action", "cell"); put("map_name", "LDRXN_1_A"); put("address_hex", kfsztAddr); put("x", 10.0)
            })
            assertTrue(cellByAddr["ok"]!!.jsonPrimitive.boolean)
            assertEquals("KFSZT", cellByAddr["map"]!!.jsonPrimitive.content)

            val lookupByAddr = eng.callTool("mxt_inspect_map", buildJsonObject {
                put("action", "lookup"); put("map_name", "LDRXN_1_A"); put("address_hex", kfsztAddr); put("x", 10.0)
            })
            assertTrue(lookupByAddr["ok"]!!.jsonPrimitive.boolean)
            assertEquals("KFSZT", lookupByAddr["map"]!!.jsonPrimitive.content)

            val axisByAddr = eng.callTool("mxt_inspect_map", buildJsonObject {
                put("action", "axis"); put("map_name", "LDRXN_1_A"); put("address_hex", kfsztAddr)
            })
            assertTrue(axisByAddr["ok"]!!.jsonPrimitive.boolean)
            assertEquals("KFSZT", axisByAddr["map"]!!.jsonPrimitive.content)

            val writeByAddr = eng.callTool("mxt_write_map", buildJsonObject {
                put("map_name", "LDRXN_1_A")
                put("address_hex", kfsztAddr)
                put("add_offset", 0.1)
                put("dry_run", true)
            })
            assertTrue(writeByAddr["ok"]!!.jsonPrimitive.boolean)
            assertEquals("KFSZT", writeByAddr["primary_map"]!!.jsonPrimitive.content)

            val badHex = eng.callTool("mxt_inspect_map", buildJsonObject {
                put("action", "get"); put("map_name", "LDRXN_1_A"); put("address_hex", "not_hex")
            })
            assertFalse(badHex["ok"]!!.jsonPrimitive.boolean)
            assertTrue(badHex["error"]!!.jsonPrimitive.content.contains("Invalid address_hex"))

            // 6) Multi-candidate alias tie-breaking & word-boundary guard ("baro"/"barometric" != "bar")
            val baroPsiAlias = TableDefinition(
                tableName = "SYNTH_BARO_TEST",
                tableDescription = "Boost ceiling (PSI)",
                xAxis = null,
                yAxis = null,
                zAxis = AxisDefinition("z", 0, 0x7000, 1, 8, 1, 1, "PSI", "X", "X", emptyList())
            )
            val baroNative = TableDefinition(
                tableName = "SYNTH_BARO_TEST",
                tableDescription = "Barometric boost ratio",
                xAxis = null,
                yAxis = null,
                zAxis = AxisDefinition("z", 0, 0x7000, 1, 8, 1, 1, "-", "X", "X", emptyList())
            )
            val optInPsiFirst = TableDefinition(
                tableName = "SYNTH_PSI_TEST",
                tableDescription = "Boost ceiling (PSI)",
                xAxis = null,
                yAxis = null,
                zAxis = AxisDefinition("z", 0, 0x7004, 1, 8, 1, 1, "PSI", "X", "X", emptyList())
            )
            val optInNativeSecond = TableDefinition(
                tableName = "SYNTH_PSI_TEST",
                tableDescription = "Native boost ratio",
                xAxis = null,
                yAxis = null,
                zAxis = AxisDefinition("z", 0, 0x7004, 1, 8, 1, 1, "-", "X", "X", emptyList())
            )
            val origMaps = eng.mapList
            eng.mapList = origMaps + listOf(
                baroPsiAlias to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(22.0))),
                baroNative to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(2.5))),
                optInPsiFirst to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(22.0))),
                optInNativeSecond to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(2.5))),
            )
            // Plain query with "BARO" must NOT trigger "bar" alias -> skips (PSI) and picks "Barometric boost ratio"
            assertEquals("Barometric boost ratio", eng.findMap("SYNTH_BARO_TEST")!!.first.tableDescription)
            // Query naming "PSI" with >1 candidates opts into the PSI alias instead of skipping to native
            assertEquals("Boost ceiling (PSI)", eng.findMap("SYNTH_PSI_TEST")!!.first.tableDescription)
            eng.mapList = origMaps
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
            val row7Col0 = zMatrix[7].jsonArray[0].jsonPrimitive.double
            assertEquals(99.609375, row7Col0, 1e-9, "inspect_map(get) must emit exact 99.609375, not rounded 99.6094")

            // Verify action='cell' and action='axis' also emit exact unrounded values
            val cellRes = eng.callTool("mxt_inspect_map", buildJsonObject {
                put("action", "cell"); put("map_name", "KFMIZUFIL"); put("x", 1000.0); put("y", 60.0)
            })
            assertTrue(cellRes["ok"]!!.jsonPrimitive.boolean)
            assertEquals(99.609375, cellRes["value"]!!.jsonPrimitive.double, 1e-9)

            val axisRes = eng.callTool("mxt_inspect_map", buildJsonObject {
                put("action", "axis"); put("map_name", "KFZW")
            })
            assertTrue(axisRes["ok"]!!.jsonPrimitive.boolean)
            val xAxisVals = axisRes["x_axis"]!!.jsonArray.map { it.jsonPrimitive.double }
            assertTrue(
                xAxisVals.any { kotlin.math.abs(it - kotlin.math.round(it * 10000.0) / 10000.0) > 1e-6 },
                "inspect_map(axis) must preserve >4 decimal places on 16-bit KFZW load breakpoints (not pre-fix 4dp): $xAxisVals"
            )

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
                put("edits", buildJsonArray {
                    add(buildJsonObject { put("row", 0); put("col", 0); put("value", 105.0) })
                })
                put("dry_run", true)
            })
            assertFalse(bad["ok"]!!.jsonPrimitive.boolean, "Genuine overflow 105% must still be refused by W5")
            assertNotEquals("ok", bad["code"]?.jsonPrimitive?.content)
            assertTrue(
                bad["error"]!!.jsonPrimitive.content.contains("outside", ignoreCase = true),
                "W5 refusal must explain out-of-range encoding error: $bad"
            )
        } finally {
            eng.close()
        }
    }

    @Test
    fun `calcKfzw clamps upward-sloping tail past oldTop, bypasses KFZWOP, syncs mismatched Y, and refuses kpAddressNote KFMIOP`(@TempDir dir: File) {
        val eng = MxTAgentEngine(storeRoot = dir)
        try {
            fun makeDef(name: String, rows: Int, cols: Int, kpNote: Boolean = false) = TableDefinition(
                tableName = name,
                tableDescription = name,
                xAxis = AxisDefinition("x", 0, 0x1000, cols, 16, 1, cols, "%", "0.0234375 * X", "X", emptyList()),
                yAxis = AxisDefinition("y", 0, 0x1100, rows, 16, rows, 1, "RPM", "0.25 * X", "X", emptyList()),
                zAxis = AxisDefinition("z", 1, 0x2000, rows * cols, 8, rows, cols, "Grad KW", "0.75 * X", "X", emptyList()),
                kpAddressNote = kpNote,
            )

            // Upward-sloping tail with distinct RPM rows so Y-axis rescaling exercises real row interpolation
            val kfzwDef = makeDef("KFZW", rows = 3, cols = 6)
            val kfzwMap = Map3d(
                xAxis = arrayOf(20.0, 40.0, 60.0, 80.0, 100.0, 120.0),
                yAxis = arrayOf(2000.0, 4000.0, 6000.0),
                zAxis = arrayOf(
                    arrayOf(27.0, 22.5, 18.0, 12.0, 6.0, 9.0),
                    arrayOf(30.0, 25.5, 21.0, 15.0, 9.0, 12.0),
                    arrayOf(33.0, 28.5, 24.0, 18.0, 12.0, 15.0),
                )
            )
            val kfzwopDef = makeDef("KFZWOP", rows = 3, cols = 6)
            val kfzwopMap = Map3d(kfzwMap)
            // Mismatched KFMIOP: 2 rows (max 7500 RPM) x 3 cols (max 200% load)
            val kfmiopDef = makeDef("KFMIOP", rows = 2, cols = 3, kpNote = false)
            val kfmiopMap = Map3d(
                xAxis = arrayOf(20.0, 100.0, 200.0),
                yAxis = arrayOf(2000.0, 7500.0),
                zAxis = arrayOf(arrayOf(20.0, 60.0, 90.0), arrayOf(20.0, 60.0, 90.0))
            )
            eng.platform = EcuPlatform.ME7
            eng.tableDefs = listOf(kfzwDef, kfzwopDef, kfmiopDef)
            eng.mapList = listOf(kfzwDef to kfzwMap, kfzwopDef to kfzwopMap, kfmiopDef to kfmiopMap)

            // 1) KFZW sync_x + sync_y across mismatched dimensions: rescales X -> 200%, Y -> 7500,
            //    and clamps upward-sloping tail past 120% flat to <= 12.0° (instead of +24° linear extrapolation!)
            val zwRes = eng.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "kfzw")
                put("sync_x_from_kfmiop", true)
                put("sync_y_from_kfmiop", true)
            })
            assertTrue(zwRes["ok"]!!.jsonPrimitive.boolean, "calcKfzw failed: $zwRes")
            val stagedZw = eng.pendingProposals["KFZW"]!!.second
            assertEquals(200.0, stagedZw.xAxis.last(), 0.1, "Mismatched sync_x must rescale top load to 200%")
            assertEquals(7500.0, stagedZw.yAxis.last(), 1.0, "Mismatched sync_y must rescale top RPM to 7500")
            assertEquals(27.0, stagedZw.zAxis[0][0], 0.01, "Cruise column below 80% load (2000 RPM @ 20%) must stay preserved")
            assertEquals(31.125, stagedZw.zAxis[1][0], 0.05, "Y-rescaled row 1 (4750 RPM @ 20%) must interpolate between 4000 (30°) and 6000 (33°)")
            assertTrue(
                stagedZw.zAxis[1].last() <= 13.125 + 1e-6,
                "Upward-sloping tail past oldTop (120% -> 200%) at 4750 RPM must clamp <= 13.125°, got ${stagedZw.zAxis[1].last()}"
            )

            // 2) KFZWOP bypasses clampNoAdvanceOverBase (preserves linear extrapolation > 15°)
            val zwopRes = eng.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "kfzwop")
                put("sync_x_from_kfmiop", true)
            })
            assertTrue(zwopRes["ok"]!!.jsonPrimitive.boolean, "calcKfzwop failed: $zwopRes")
            val stagedZwop = eng.pendingProposals["KFZWOP"]!!.second
            assertTrue(
                stagedZwop.zAxis[1].last() > 15.0,
                "KFZWOP must bypass no-advance clamp and preserve linear extrapolation (>15°), got ${stagedZwop.zAxis[1].last()}"
            )

            // 3) ADR 0003 / 0004: kpAddressNote=true on KFMIOP must refuse sync_x_from_kfmiop / sync_y_from_kfmiop
            val guessedIopDef = makeDef("KFMIOP", rows = 2, cols = 3, kpNote = true)
            eng.tableDefs = listOf(kfzwDef, guessedIopDef)
            eng.mapList = listOf(kfzwDef to kfzwMap, guessedIopDef to kfmiopMap)
            eng.pendingProposals.clear()
            val refused = eng.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "kfzw")
                put("sync_x_from_kfmiop", true)
            })
            assertFalse(refused["ok"]!!.jsonPrimitive.boolean, "kpAddressNote=true KFMIOP must refuse axis sync: $refused")
            assertTrue(
                refused["error"]!!.jsonPrimitive.content.contains("guessing its layout", ignoreCase = true),
                "Refusal must cite guessed KP layout (ADR 0003/0004): $refused"
            )
        } finally {
            eng.close()
        }
    }
}

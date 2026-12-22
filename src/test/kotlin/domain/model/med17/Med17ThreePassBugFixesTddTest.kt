package domain.model.med17

import agent.MxTAgentEngine
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.project.CarContext
import data.project.CarDefinitions
import data.project.ProjectStore
import di.MxTKoin
import domain.math.map.Map3d
import domain.model.ldrpid.LdrpidCalculator
import domain.model.optimizer.MapDelta
import domain.model.optimizer.OptimizerCalculator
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
import org.koin.core.parameter.parametersOf
import support.PrivateTestData
import support.RequiresPrivateTestData
import support.TestCarFixture
import ui.screens.dualinjection.DualInjectionViewModel
import ui.screens.fueltrim.FuelTrimViewModel
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Reproduce-first TDD suite for MED17 3-pass bug-hunt findings:
 *  1. Canonical MED17 XDF trailing-`]` hex addresses (`404A/G/J/L`) and `404E/H` `1×N` standalone axis views.
 *  2. DNWA (`404H/L`) DS1 OTS repeated `KFLDIMX`/`KFLDRL` breakpoints in `LdrpidCalculator` & `mxt_calibrate_med17(ldrpid)`.
 *  3. `mxt_calibrate_med17` `krkate` dual-fuel E0+E100 DS1 multi-slot writes & DS1 `1×1` scalar `KFMIOP -> KFMIRL / KFZW`.
 *  4. `med17FuelTrim` `targetMapSwitch` log isolation + erased-flash `0xFFFF` slot skip, `dual_injection` `auto_tune_from_log`,
 *     `DualInjectionViewModel.loadPfiLog` BIN `KRKATE` refresh, and `OptimizerMapSuggesters` fallback 100% duty clamp.
 */
@RequiresPrivateTestData
class Med17ThreePassBugFixesTddTest {

    private fun canonicalXdf(variant: String): File =
        PrivateTestData.file("binaries/med17/$variant/${variant}_normal.xdf")

    private fun canonicalBin(variant: String): File =
        if (variant == "404L") PrivateTestData.file("binaries/med17/404L/MED17_1_62_8S0907404L__0001_STOCK.bin")
        else PrivateTestData.file("binaries/med17/$variant/MED17_1_62_STOCK.bin")

    private fun putLeU16(bytes: ByteArray, addr: Int, values: IntArray) {
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        values.forEachIndexed { idx, v -> buf.putShort(addr + idx * 2, v.toShort()) }
    }

    @Test
    fun `XdfParser resolves trailing-bracket hex addresses across 404A G J L and clamps 404E 404H 1D x-axis views to 1 row`(
        @TempDir tmp: File
    ) {
        // 1. Direct XdfParser test for external DS1 XDFs containing trailing ']' in mmedaddress="0x9E5358]",
        //    plus canonical 404A/G/J/L XDF verification after BASEOFFSET (-0x980000):
        val malformedXml = """
            <XDFFORMAT version="1.70">
              <XDFHEADER><BASEOFFSET offset="9961472" subtract="1"/></XDFHEADER>
              <XDFCONSTANT uniqueid="0x1">
                <title>Mask of map switches able to switch to temp map</title>
                <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x9E5358]" mmedelementsizebits="16"/>
                <MATH equation="X"><VAR id="X"/></MATH>
              </XDFCONSTANT>
            </XDFFORMAT>
        """.trimIndent()
        val parsedMalformed = XdfParser.parseToList(malformedXml.byteInputStream()).second.single()
        assertEquals(0x65358, parsedMalformed.zAxis.address, "XdfParser must strip trailing ']' on external DS1 XDF hex addresses")

        val expectedMaskAddrs = mapOf(
            "404A" to 0x65358,
            "404G" to 0x65358,
            "404J" to 0x64438,
            "404L" to 0x6A6E8,
        )
        for ((variant, expectedAddr) in expectedMaskAddrs) {
            val defs = FileInputStream(canonicalXdf(variant)).use { XdfParser.parseToList(it).second }
            val maskDef = defs.firstOrNull { it.tableName == "Mask of map switches able to switch to temp map" }
            assertNotNull(maskDef, "$variant must define 'Mask of map switches able to switch to temp map'")
            assertEquals(
                expectedAddr,
                maskDef.zAxis.address,
                "$variant mask constant address must resolve cleanly without trailing ']' corruption"
            )
            val binCopy = canonicalBin(variant).copyTo(File(tmp, "${variant}_stock.bin"), overwrite = true)
            val parsedMask = FileInputStream(binCopy).use { BinParser.parseToList(it, listOf(maskDef)) }.single().second
            assertEquals(1, parsedMask.zAxis.size, "$variant mask constant must decode 1x1 scalar from stock BIN")
        }

        // 2. 404E & 404H standalone 1D 'x axis' tables declare y.indexcount=1, x.indexcount=16, z.mmedrowcount=16, z.mmedcolcount=16.
        //    They MUST parse as 1x16 (32 bytes), NEVER 16x16 (512 bytes bleeding 480 bytes into adjacent 2D maps)!
        for (variant in listOf("404E", "404H")) {
            val defs = FileInputStream(canonicalXdf(variant)).use { XdfParser.parseToList(it).second }
            val axisViewDef = defs.first { it.tableName == "Rel fuel mass fac inj type corr HO1 x rl_w(%)" }
            val mainRkwDef = defs.first { it.tableName == "Rel fuel mass fac inj type corr HO1" }

            assertEquals(1, axisViewDef.zAxis.rowCount, "$variant x-axis view must clamp zAxis.rowCount to y.indexCount=1")
            assertEquals(16, axisViewDef.zAxis.columnCount, "$variant x-axis view must preserve 16 columns")

            val binCopy = canonicalBin(variant).copyTo(File(tmp, "${variant}_axis_test.bin"), overwrite = true)
            val parsed = FileInputStream(binCopy).use {
                BinParser.parseToList(it, listOf(axisViewDef, mainRkwDef))
            }
            val axisMap = parsed[0].second
            val mainRkwBefore = parsed[1].second
            assertEquals(1, axisMap.zAxis.size, "$variant x-axis view Map3d must have 1 row, got ${axisMap.zAxis.size}")
            assertEquals(16, axisMap.zAxis[0].size, "$variant x-axis view Map3d must have 16 cols")
            assertEquals(16, mainRkwBefore.xAxis.size, "$variant linked main rk_w xAxis must still resolve all 16 breakpoints")
        }
    }

    @Test
    fun `DNWA 404H repeated KFLDIMX and KFLDRL breakpoints succeed through LdrpidCalculator and mxt_calibrate_med17 ldrpid`(
        @TempDir tmp: File
    ) {
        val xdfCopy = canonicalXdf("404H").copyTo(File(tmp, "404H_normal.xdf"), overwrite = true)
        val binCopy = canonicalBin("404H").copyTo(File(tmp, "404H_ots_sim.bin"), overwrite = true)

        // Seed exact raw breakpoints from real 404H OTS Stage 2X (0x5667a KFLDIMX X, 0x56698 KFLDRL X):
        // KFLDIMX X eq = X * 0.0390625 -> 53760 * 0.0390625 = 2100.0 hPa repeated 5 times
        // KFLDRL  X eq = X * 0.005     -> 20000 * 0.005     = 100.0% (or 0.01 -> 200) repeated twice
        val rawBytes = binCopy.readBytes()
        putLeU16(rawBytes, 0x5667a, intArrayOf(0, 7680, 15360, 23040, 30720, 38400, 46080, 53760, 53760, 53760, 53760, 53760))
        putLeU16(rawBytes, 0x56698, intArrayOf(0, 3000, 4500, 6000, 8000, 10000, 12000, 14000, 16000, 18000, 18000, 19000))
        binCopy.writeBytes(rawBytes)

        // Direct unit check on keptKfldimxRow when native X has repeated breakpoints:
        val syntheticDrl = Map3d(
            arrayOf(0.0, 20.0, 40.0, 60.0, 80.0, 80.0, 95.0),
            arrayOf(2000.0, 3500.0),
            arrayOf(
                arrayOf(0.0, 20.0, 40.0, 60.0, 80.0, 80.0, 95.0),
                arrayOf(0.0, 20.0, 40.0, 60.0, 80.0, 80.0, 95.0),
            )
        )
        val syntheticImx = Map3d(
            arrayOf(0.0, 500.0, 1000.0, 1500.0, 2000.0, 2000.0, 2000.0),
            arrayOf(2000.0, 3500.0),
            arrayOf(
                arrayOf(10.0, 25.0, 40.0, 55.0, 70.0, 70.0, 70.0),
                arrayOf(12.0, 28.0, 44.0, 60.0, 76.0, 76.0, 76.0),
            )
        )
        val nonLin = arrayOf(
            arrayOf(1.0, 4.0, 9.0, 15.0, 22.0, 22.0, 28.0),
            Array(7) { 0.0 }, // Row 1 unsampled -> exercises keptKfldimxRow
        )
        val lin = arrayOf(
            arrayOf(2.0, 6.0, 10.0, 14.0, 18.0, 22.0, 26.0),
            Array(7) { 0.0 },
        )
        val imxOut = LdrpidCalculator.calculateKfldimx(
            nonLinearTable = nonLin,
            linearTable = lin,
            kfldrlMap = syntheticDrl,
            kfldimxMap = syntheticImx,
            allowExpandPastNative = true,
        )
        assertEquals(
            syntheticImx.xAxis.toList(),
            imxOut.xAxis.toList(),
            "Repeated native KFLDIMX X-axis must be preserved unchanged so BinWriter accepts Z-only edits"
        )

        // Full Agent + BinWriter disk-readback workflow on 404H with repeated KFLDIMX/KFLDRL breakpoints:
        val ldrLog = File(tmp, "dnwa_ldrpid_sweep.csv").apply {
            val sb = StringBuilder()
            sb.appendLine("TIME,nmot_w,wdkba,pu_w,pvdg1_w,psrg_w,ldtvm_w")
            var t = 0.0
            for ((duty, boostOffset) in listOf(35.0 to 700.0, 65.0 to 1350.0, 85.0 to 1850.0)) {
                for (step in 0 until 25) {
                    val rpm = 2500.0 + step * 160.0
                    val pAct = 1000.0 + boostOffset + step * 12.0
                    sb.appendLine(String.format(Locale.ROOT, "%.2f,%.0f,95.0,1000.0,%.1f,%.1f,%.1f", t, rpm, pAct, pAct, duty))
                    t += 0.08
                }
            }
            writeText(sb.toString())
        }

        val storeDir = File(tmp, "dnwa_store")
        val store = ProjectStore(storeDir)
        val customer = store.addCustomer("DNWA RS3 Customer")
        val car = store.createCar(
            customerId = customer.id,
            name = "2020 Audi RS3 DNWA 404H",
            family = EcuPlatform.MED17,
            stockBin = binCopy,
            definitions = CarDefinitions(xdf = xdfCopy.absolutePath),
            profileName = "Audi RS3 / TTRS 2.5 TFSI (DNWA OPF) — MED17.1.62",
            partNumber = "8V0907404H",
        )

        val draftFile: File
        MxTAgentEngine(storeDir).use { engine ->
            assertTrue(engine.callTool("mxt_project", buildJsonObject {
                put("action", "open_car")
                put("car_id", car.id)
            })["ok"]!!.jsonPrimitive.boolean)
            val draftRes = engine.callTool("mxt_project", buildJsonObject { put("action", "create_draft") })
            assertTrue(draftRes["ok"]!!.jsonPrimitive.boolean)
            draftFile = File(draftRes["draft_bin"]!!.jsonPrimitive.content)

            assertTrue(engine.callTool("mxt_logs", buildJsonObject {
                put("action", "load")
                put("path", ldrLog.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)

            val ldrRes = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "ldrpid")
                put("apply_to_draft", true)
            })
            assertTrue(ldrRes["ok"]!!.jsonPrimitive.boolean, "mxt_calibrate_med17(ldrpid) must succeed on 404H: $ldrRes")
            assertTrue(
                ldrRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean,
                "404H repeated-breakpoint KFLDIMX/KFLDRL write must pass BinWriter: $ldrRes"
            )
        }

        val defs = FileInputStream(xdfCopy).use { XdfParser.parseToList(it).second }
        val imxDef = defs.first { it.tableDescription.contains("KFLDIMX") && it.zAxis.rowCount > 1 }
        val imxDisk = FileInputStream(draftFile).use { BinParser.parseToList(it, listOf(imxDef)) }.single().second
        // 53760 * 0.0390625 = 2100.0 hPa across the last 5 columns
        for (col in 7..11) {
            assertEquals(2100.0, imxDisk.xAxis[col], 0.5, "Preserved repeated KFLDIMX col $col must remain 2100.0 hPa on disk")
        }
    }

    @Test
    fun `mxt_calibrate_med17 krkate writes dual-fuel E0 and E100 DS1 slots and scalar KFMIOP scales KFMIRL and KFZW`(
        @TempDir tmp: File
    ) {
        // 1. Real 404A XDF + BIN copied to @TempDir: batch write all 20 PFI KRKATE DS1 slots (+ native = 21)
        val xdf404A = canonicalXdf("404A").copyTo(File(tmp, "404A_normal.xdf"), overwrite = true)
        val bin404A = canonicalBin("404A").copyTo(File(tmp, "404A_stock.bin"), overwrite = true)
        val storeDir = File(tmp, "krkate_store")
        val store = ProjectStore(storeDir)
        val cust = store.addCustomer("DAZA Flex Customer")
        val car = store.createCar(
            customerId = cust.id,
            name = "RS3 404A 980cc PFI",
            family = EcuPlatform.MED17,
            stockBin = bin404A,
            definitions = CarDefinitions(xdf = xdf404A.absolutePath),
            profileName = "Audi RS3 / TTRS 2.5 TFSI (DAZA) — MED17.1.62",
            partNumber = "8V0907404A",
        )

        val draft404A: File
        MxTAgentEngine(storeDir).use { engine ->
            assertTrue(engine.callTool("mxt_project", buildJsonObject {
                put("action", "open_car")
                put("car_id", car.id)
            })["ok"]!!.jsonPrimitive.boolean)
            draft404A = File(engine.callTool("mxt_project", buildJsonObject { put("action", "create_draft") })["draft_bin"]!!.jsonPrimitive.content)

            val krkRes = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "krkate")
                put("target", "PFI")
                put("injector_cc", 980.0)
                put("dual_fuel", true)
                put("write_ds1_slots", true)
                put("include_native", true)
                put("apply_to_draft", true)
            })
            assertTrue(krkRes["ok"]!!.jsonPrimitive.boolean, "mxt_calibrate_med17(krkate) failed: $krkRes")
            assertTrue(krkRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "krkate write failed: $krkRes")
            assertEquals(21, krkRes["slots_written"]!!.jsonPrimitive.int, "Expected 10 Gas + 10 Eth + 1 Native = 21 PFI slots")
        }

        // Hand-derived independent Rule T3 constants (2480cc / 5 = 0.496 dm^3, airDensity = 1.2929, 980 cc/min):
        // E0   (density=0.755, afr=14.7): 0.6412784 / (100 * 1.6667e-5 * 14.7 * 980 * 0.755) = 0.035375 ms/%
        // E100 (density=0.789, afr=9.0):  0.6412784 / (100 * 1.6667e-5 * 9.0  * 980 * 0.789) = 0.055290 ms/%
        val defs404A = FileInputStream(xdf404A).use { XdfParser.parseToList(it).second }
        val reparsed404A = FileInputStream(draft404A).use { BinParser.parseToList(it, defs404A) }.associateBy { it.first.tableName }
        for (slot in 0..9) {
            val gasVal = reparsed404A.getValue("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Gasoline $slot").second.zAxis[0][0]
            val ethVal = reparsed404A.getValue("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Ethanol $slot").second.zAxis[0][0]
            assertEquals(0.035375, gasVal, 0.00003, "PFI Gasoline $slot disk readback mismatch")
            assertEquals(0.055290, ethVal, 0.00003, "PFI Ethanol $slot disk readback mismatch")
        }
        val nativeVal = reparsed404A.getValue("Conv rel fuel mass rk to effective inj time te or intake man inj PFI").second.zAxis[0][0]
        assertEquals(0.035375, nativeVal, 0.00003, "Native PFI KRKATE disk readback mismatch")

        // 2. DS1 1x1 scalar KFMIOP (400% -> 460%) chained into calcKfmirl and calcKfzw(sync_x_from_kfmiop=true)
        val scalarXdf = File(tmp, "ds1_scalar_chain.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.70">
                  <XDFHEADER><DEFAULTS datasizeinbits="16" sigdigits="2" lsbfirst="1" signed="0" float="0"/></XDFHEADER>
                  <XDFCONSTANT uniqueid="0x100">
                    <title>Opt eng tq</title>
                    <description>KFMIOP DS1 1x1 load ceiling</description>
                    <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x100" mmedelementsizebits="16"/>
                    <MATH equation="X*0.0234375"><VAR id="X"/></MATH>
                  </XDFCONSTANT>
                  <XDFTABLE uniqueid="0x200">
                    <title>Tgt filling</title>
                    <description>KFMIRL</description>
                    <XDFAXIS id="x"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x110" mmedelementsizebits="16"/><indexcount>4</indexcount><MATH equation="X*0.01"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x120" mmedelementsizebits="16"/><indexcount>3</indexcount><MATH equation="X*0.25"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x130" mmedelementsizebits="16" mmedrowcount="3" mmedcolcount="4"/><units>%</units><MATH equation="X*0.0234375"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x300">
                    <title>Ignition GDI (MAIN) Gasoline 0</title>
                    <description>KFZW switch 0</description>
                    <XDFAXIS id="x"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x200" mmedelementsizebits="16"/><indexcount>4</indexcount><units>%</units><MATH equation="X*0.0234375"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x210" mmedelementsizebits="16"/><indexcount>3</indexcount><units>1/min</units><MATH equation="X*0.25"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedtypeflags="0x03" mmedaddress="0x220" mmedelementsizebits="16" mmedrowcount="3" mmedcolcount="4"/><units>Grad KW</units><MATH equation="X*0.75"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                </XDFFORMAT>
                """.trimIndent()
            )
        }
        val scalarBin = File(tmp, "ds1_scalar_chain.bin").apply {
            val b = ByteArray(1024)
            val buf = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
            buf.putShort(0x100, 17067.toShort()) // 400.0078%
            intArrayOf(2500, 5000, 7500, 10000).forEachIndexed { i, v -> buf.putShort(0x110 + i * 2, v.toShort()) }
            intArrayOf(8000, 16000, 24000).forEachIndexed { i, v -> buf.putShort(0x120 + i * 2, v.toShort()) }
            // KFMIRL Z rows peaking at 400.0% (17067 * 0.0234375)
            for (r in 0 until 3) {
                intArrayOf(4267, 8533, 12800, 17067).forEachIndexed { c, v ->
                    buf.putShort(0x130 + (r * 4 + c) * 2, v.toShort())
                }
            }
            // KFZW X: 100, 200, 300, 400%
            intArrayOf(4267, 8533, 12800, 17067).forEachIndexed { i, v -> buf.putShort(0x200 + i * 2, v.toShort()) }
            intArrayOf(8000, 16000, 24000).forEachIndexed { i, v -> buf.putShort(0x210 + i * 2, v.toShort()) }
            for (r in 0 until 3) {
                intArrayOf(24, 18, 12, 8).forEachIndexed { c, v ->
                    buf.putShort(0x220 + (r * 4 + c) * 2, v.toShort())
                }
            }
            writeBytes(b)
        }

        val scalarDraft: File
        MxTAgentEngine(File(tmp, "scalar_store")).use { engine ->
            val loadRes = engine.callTool("mxt_load_ecu", buildJsonObject {
                put("bin_path", scalarBin.absolutePath)
                put("definition_path", scalarXdf.absolutePath)
                put("platform", "MED17")
                put("create_draft", true)
            })
            assertTrue(loadRes["ok"]!!.jsonPrimitive.boolean, "mxt_load_ecu failed: $loadRes")
            scalarDraft = File(loadRes["draft_bin"]!!.jsonPrimitive.content)

            val iopRes = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfmiop")
                put("target_map_mbar", 4200.0)
                put("target_max_load", 460.0)
                put("apply_to_draft", true)
            })
            assertTrue(iopRes["ok"]!!.jsonPrimitive.boolean, "Scalar kfmiop failed: $iopRes")

            val irlRes = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfmirl")
                put("apply_to_draft", true)
            })
            assertTrue(irlRes["ok"]!!.jsonPrimitive.boolean, "Scalar->KFMIRL failed: $irlRes")
            assertTrue(irlRes["changed_cells"]!!.jsonPrimitive.int > 0, "Scalar KFMIOP must scale KFMIRL cells, got: $irlRes")

            val zwRes = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfzw")
                put("sync_x_from_kfmiop", true)
                put("apply_to_draft", true)
            })
            assertTrue(zwRes["ok"]!!.jsonPrimitive.boolean, "Scalar->KFZW sync failed: $zwRes")
        }

        val scalarDefs = FileInputStream(scalarXdf).use { XdfParser.parseToList(it).second }
        val scalarDisk = FileInputStream(scalarDraft).use { BinParser.parseToList(it, scalarDefs) }.associateBy { it.first.tableName }
        assertEquals(460.0, scalarDisk.getValue("Tgt filling").second.zAxis[2][3], 0.1, "KFMIRL peak Z must scale to 460% on disk")
        assertEquals(460.0, scalarDisk.getValue("Ignition GDI (MAIN) Gasoline 0").second.xAxis.last(), 0.1, "KFZW X top load must sync to 460% on disk")
    }

    @Test
    fun `med17FuelTrim isolates multi-switch logs and skips erased-flash 0xFFFF slots while DualInjection auto-tunes and refreshes BIN KRKATE`(
        @TempDir tmp: File
    ) {
        val xdf404A = canonicalXdf("404A").copyTo(File(tmp, "404A_normal.xdf"), overwrite = true)
        val bin404A = canonicalBin("404A").copyTo(File(tmp, "404A_erased_slot.bin"), overwrite = true)

        // Seed distinct KRKATE on Gasoline 0 vs Ethanol 1, AND fill unused 'Rel fuel mass fac inj type corr HO3 Ethanol 9' with erased-flash 0xFFFF!
        val defs404A = FileInputStream(xdf404A).use { XdfParser.parseToList(it).second }
        val pfiGas0 = defs404A.first { it.tableName == "Conv rel fuel mass rk to effective inj time te or intake man inj PFI Gasoline 0" }
        val pfiEth1 = defs404A.first { it.tableName == "Conv rel fuel mass rk to effective inj time te or intake man inj PFI Ethanol 1" }
        val gdiGas0 = defs404A.first { it.tableName == "Conv rel fuel mass rk into effective inj time te Gasoline 0" }
        val gdiEth1 = defs404A.first { it.tableName == "Conv rel fuel mass rk into effective inj time te Ethanol 1" }
        val pfiGas1 = defs404A.first { it.tableName == "Conv rel fuel mass rk to effective inj time te or intake man inj PFI Gasoline 1" }
        val gdiGas1 = defs404A.first { it.tableName == "Conv rel fuel mass rk into effective inj time te Gasoline 1" }
        val erasedRkw = defs404A.first { it.tableName == "Rel fuel mass fac inj type corr HO3 Ethanol 0" }

        val seededBytes = bin404A.readBytes()
        // KRKATE eq = X * (1/96000) -> 1728 = 0.018000, 2688 = 0.028000; GDI: 3072 = 0.032000, 4608 = 0.048000
        putLeU16(seededBytes, pfiGas0.zAxis.address, intArrayOf(1728))
        putLeU16(seededBytes, pfiGas1.zAxis.address, intArrayOf(1728))
        putLeU16(seededBytes, pfiEth1.zAxis.address, intArrayOf(2688))
        putLeU16(seededBytes, gdiGas0.zAxis.address, intArrayOf(3072))
        putLeU16(seededBytes, gdiGas1.zAxis.address, intArrayOf(3072))
        putLeU16(seededBytes, gdiEth1.zAxis.address, intArrayOf(4608))
        // Fill all 256 cells (512 bytes) of HO3 Ethanol 9 with 0xFFFF erased NOR flash
        for (off in erasedRkw.zAxis.address until erasedRkw.zAxis.address + 512) {
            seededBytes[off] = 0xFF.toByte()
        }
        bin404A.writeBytes(seededBytes)

        // Multi-switch log: switch 0 has +12% STFT (1.12), switch 1 has -12% STFT (0.88), plus DI pulsewidth 7.6 ms at 5000 RPM / 240% load on switch 1 E80
        val multiSwitchLog = File(tmp, "multiswitch_med17.csv").apply {
            val sb = StringBuilder()
            sb.appendLine("TIME,nmot_w,rl_w,fr_w,fra_w,rk_w,rka_w,wdkba,B_sa,InjSys_facPrtnPfiTar,ti_l,ethanolpercent,mapswitch")
            var t = 0.0
            repeat(20) {
                sb.appendLine(String.format(Locale.ROOT, "%.2f,3000,90.0,1.12,1.00,50.0,0.0,35.0,0,0.20,2.5,5.0,0", t))
                t += 0.05
            }
            repeat(20) {
                sb.appendLine(String.format(Locale.ROOT, "%.2f,3000,90.0,0.88,1.00,50.0,0.0,35.0,0,0.20,2.5,5.0,1", t))
                t += 0.05
            }
            writeText(sb.toString())
        }
        val e80PfiLog = File(tmp, "e80_sw1_pfi.csv").apply {
            val sb = StringBuilder()
            sb.appendLine("TIME,nmot_w,rl_w,wdkba,B_sa,InjSys_facPrtnPfiTar,ti_l,ethanolpercent,mapswitch")
            var t = 0.0
            repeat(25) {
                sb.appendLine(String.format(Locale.ROOT, "%.2f,5000,240.0,98.0,0,0.18,7.6,80.0,1", t))
                t += 0.05
            }
            writeText(sb.toString())
        }

        // A) Agent: map_switch=0 filter isolates +12% rows; map_switch=9 ETHANOL skips erased-flash HO3 Ethanol 9 while writing HO1 & HO2 Ethanol 9;
        //    dual_injection sub_action=auto_tune_from_log tunes PFI split from logged 7.6 ms DI pulsewidth!
        MxTAgentEngine(File(tmp, "agent_ft_pfi_store")).use { engine ->
            val loadRes = engine.callTool("mxt_load_ecu", buildJsonObject {
                put("bin_path", bin404A.absolutePath)
                put("definition_path", xdf404A.absolutePath)
                put("platform", "MED17")
                put("create_draft", true)
            })
            assertTrue(loadRes["ok"]!!.jsonPrimitive.boolean, "mxt_load_ecu failed: $loadRes")
            val draft = File(loadRes["draft_bin"]!!.jsonPrimitive.content)

            assertTrue(engine.callTool("mxt_logs", buildJsonObject {
                put("action", "load")
                put("path", multiSwitchLog.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)

            val sw0Trim = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "fuel_trim")
                put("map_switch", 0)
                put("fuel_type", "GASOLINE")
                put("apply_to_draft", true)
            })
            assertTrue(sw0Trim["ok"]!!.jsonPrimitive.boolean, "sw0 fuel_trim failed: $sw0Trim")
            val modBins = sw0Trim["modified_bins"]!!.jsonArray
            assertTrue(modBins.isNotEmpty(), "map_switch=0 must isolate +12% trim rows instead of cancelling against switch 1 -12% rows: $sw0Trim")
            val maxCorr = modBins.maxOf { it.jsonObject["correction_pct"]!!.jsonPrimitive.double }
            assertTrue(maxCorr > 8.0, "Expected > +8% correction for switch 0, got $maxCorr")

            val sw0EthTrim = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "fuel_trim")
                put("map_switch", 0)
                put("fuel_type", "ETHANOL")
                put("outlier_tolerance_pct", 30.0)
                put("apply_to_draft", true)
            })
            assertTrue(sw0EthTrim["ok"]!!.jsonPrimitive.boolean, "sw0 ETHANOL fuel_trim failed: $sw0EthTrim")
            assertEquals(1, sw0EthTrim["rkw_tables_skipped_uninitialized"]!!.jsonPrimitive.int, "Expected 1 skipped 0xFFFF slot: $sw0EthTrim")
            assertTrue(
                sw0EthTrim["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean,
                "Erased-flash 0xFFFF HO3 Ethanol 0 must be skipped so calibrated HO1/HO2 Ethanol 0 write cleanly: $sw0EthTrim"
            )

            assertTrue(engine.callTool("mxt_logs", buildJsonObject {
                put("action", "load")
                put("path", e80PfiLog.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)
            val autoPfi = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection")
                put("sub_action", "auto_tune_from_log")
                put("target_di_ms", 5.0)
                put("map_switch", 1)
                put("ethanol_pct", 80.0)
                put("apply_to_draft", true)
            })
            assertTrue(autoPfi["ok"]!!.jsonPrimitive.boolean, "auto_tune_from_log failed: $autoPfi")
            assertTrue(autoPfi["measured_cells"]!!.jsonPrimitive.int > 0, "Expected measured DI cells from log: $autoPfi")
            assertTrue(autoPfi["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "auto_tune_from_log write failed: $autoPfi")

            val diskAfter = FileInputStream(draft).use { BinParser.parseToList(it, defs404A) }.associateBy { it.first.tableName }
            val erasedStillUntouched = diskAfter.getValue("Rel fuel mass fac inj type corr HO3 Ethanol 0").second.zAxis[0][0]
            assertTrue(erasedStillUntouched >= 1.9999, "Skipped erased-flash 0xFFFF slot must stay untouched on disk")
        }

        // B) Desktop UI ViewModels: DualInjectionViewModel.loadPfiLog refreshes BIN-derived KRKATE on E80 log load,
        //    and FuelTrimViewModel.executeBulkApply skips erased-flash 0xFFFF HO3 Ethanol 9 while applying the 62 initialized tables!
        TestCarFixture.unconfined(File(tmp, "ui_vm_store")).use { fixture ->
            val opened = fixture.openCar(
                family = EcuPlatform.MED17,
                bin = bin404A,
                xdf = xdf404A,
                profileName = "Audi RS3 / TTRS 2.5 TFSI (DAZA) — MED17.1.62",
                openDraft = true,
            )
            val ctx = CarContext.forPlatform(EcuPlatform.MED17)
            val (scope, _) = MxTKoin.openCarScope(fixture.koin, ctx, "med17-ui-parity")
            val dualVm = scope.get<DualInjectionViewModel> { parametersOf(ctx) }

            // Before log load: auto-populated from Gasoline 0 (0.018000 / 0.032000)
            assertEquals("0.018000", dualVm.uiState.value.split.portKrkte)
            assertEquals("0.032000", dualVm.uiState.value.split.diKrkte)

            // Loading E80 Switch 1 log must auto-refresh BIN-derived KRKATE to 80% blend between Gas 1 (0.018/0.032) and Eth 1 (0.028/0.048):
            // PFI: 0.018 + 0.80 * 0.010 = 0.026000; GDI: 0.032 + 0.80 * 0.016 = 0.044800
            dualVm.loadPfiLog(e80PfiLog)
            assertEquals(0.026000, dualVm.uiState.value.split.portKrkte.toDouble(), 0.0002, "loadPfiLog must refresh BIN-derived portKrkte for E80 switch 1")
            assertEquals(0.044800, dualVm.uiState.value.split.diKrkte.toDouble(), 0.0002, "loadPfiLog must refresh BIN-derived diKrkte for E80 switch 1")

            // FuelTrimViewModel: positive trim across all 63 selected tables with 1 erased-flash 0xFFFF table skips that 1 uninitialized slot and writes 62
            val posLog = File(tmp, "pos_trim_only.csv").apply {
                val sb = StringBuilder()
                sb.appendLine("DS1 firmware:1655,VAG MED17_1_62 8V0907404A")
                sb.appendLine("TIME,nmot_w,rl_w,fr_w,fra_w,rk_w,rka_w,wdkba,B_sa,InjSys_facPrtnPfiTar,ti_l,ethanolpercent,mapswitch")
                var t = 0.0
                repeat(25) {
                    sb.appendLine(String.format(Locale.ROOT, "%.2f,2500,75.0,1.10,1.00,45.0,0.0,25.0,0,0.20,2.5,5.0,0", t))
                    t += 0.05
                }
                writeText(sb.toString())
            }
            replay.CarLogs.open(listOf(posLog), fixture = fixture)
            val ftVm = scope.get<FuelTrimViewModel> { parametersOf(ctx) }
            ftVm.syncToolContext(
                carId = opened.car.id,
                logSignature = "pos-trim-r0",
                logFiles = listOf(posLog),
                logRevisions = setOf(0),
                hasLogs = true,
                writeTarget = fixture.binWriter.resolveWriteTarget(),
            )
            ftVm.loadFiles(listOf(posLog))
            ftVm.setSelectActiveSwitchOnly(false)
            ftVm.executeBulkApply()
            val progress = ftVm.uiState.value.bulkApplyProgress.orEmpty()
            assertTrue(
                progress.contains("Applied corrections to 62 table(s)"),
                "FuelTrimViewModel must apply all 62 initialized tables and skip the 1 erased-flash 0xFFFF slot, got: $progress"
            )
        }

        // C) OptimizerCalculator.suggestKfldimxDelta fallback KFLDIMX duty clamp <= 100.0%
        val dummyImx = Map3d(arrayOf(500.0, 1500.0), arrayOf(3000.0), arrayOf(arrayOf(40.0, 80.0)))
        val highDrl = Map3d(arrayOf(0.0, 95.0), arrayOf(3000.0), arrayOf(arrayOf(0.0, 96.0)))
        val highDrlDelta = MapDelta.build("KFLDRL", highDrl, highDrl, Array(1) { IntArray(2) { 10 } })
        val fallbackImxDelta = OptimizerCalculator.suggestKfldimxDelta(
            wotEntries = emptyList(),
            suggestedKfldrlDelta = highDrlDelta,
            kfldimxMap = dummyImx,
            overheadPercent = 12.0,
        )
        val maxImxDuty = fallbackImxDelta.suggested.zAxis.flatMap { it.toList() }.max()
        assertTrue(maxImxDuty <= 100.0 + 1e-9, "Fallback KFLDIMX suggestion must clamp duty <= 100%, got $maxImxDuty")
    }
}

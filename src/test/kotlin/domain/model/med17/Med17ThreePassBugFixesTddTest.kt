package domain.model.med17

import agent.MxTAgentEngine
import agent.MxTMcpServer
import data.model.EcuPlatform
import data.parser.bin.BinParser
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
import ui.screens.dualinjection.ReverseCalcMode
import ui.screens.fueltrim.FuelTrimViewModel
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
                <title>Mask bracket</title>
                <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x9E5358]" mmedelementsizebits="16"/>
                <MATH equation="X"><VAR id="X"/></MATH>
              </XDFCONSTANT>
              <XDFCONSTANT uniqueid="0x2">
                <title>Mask brace</title>
                <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x9E4438}" mmedelementsizebits="16"/>
                <MATH equation="X"><VAR id="X"/></MATH>
              </XDFCONSTANT>
              <XDFCONSTANT uniqueid="0x3">
                <title>Mask paren</title>
                <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x9EA6E8)" mmedelementsizebits="16"/>
                <MATH equation="X"><VAR id="X"/></MATH>
              </XDFCONSTANT>
              <XDFTABLE uniqueid="0x4">
                <title>Standalone Y axis view</title>
                <XDFAXIS id="x"><indexcount>1</indexcount></XDFAXIS>
                <XDFAXIS id="y"><indexcount>8</indexcount></XDFAXIS>
                <XDFAXIS id="z">
                  <EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x980100" mmedelementsizebits="16" mmedrowcount="8" mmedcolcount="8"/>
                  <MATH equation="X*0.25"><VAR id="X"/></MATH>
                </XDFAXIS>
              </XDFTABLE>
            </XDFFORMAT>
        """.trimIndent()
        val parsedMalformed = XdfParser.parseToList(malformedXml.byteInputStream()).second.associateBy { it.tableName }
        assertEquals(0x65358, parsedMalformed.getValue("Mask bracket").zAxis.address, "XdfParser must strip trailing ']'")
        assertEquals(0x64438, parsedMalformed.getValue("Mask brace").zAxis.address, "XdfParser must strip trailing '}'")
        assertEquals(0x6A6E8, parsedMalformed.getValue("Mask paren").zAxis.address, "XdfParser must strip trailing ')'")
        val yAxisView = parsedMalformed.getValue("Standalone Y axis view")
        assertEquals(8, yAxisView.zAxis.rowCount, "Nx1 Y-axis view must preserve 8 rows")
        assertEquals(1, yAxisView.zAxis.columnCount, "Nx1 Y-axis view must clamp zAxis.columnCount to x.indexCount=1")
        val yViewBytes = ByteArray(1024).also { b ->
            putLeU16(b, 0x100, intArrayOf(4000, 6000, 8000, 10000, 12000, 16000, 20000, 24000))
        }
        val yViewMap = BinParser.parseToList(ByteArrayInputStream(yViewBytes), listOf(yAxisView)).single().second
        assertEquals(8, yViewMap.zAxis.size)
        assertEquals(1, yViewMap.zAxis[0].size)
        assertEquals(6000.0, yViewMap.zAxis[7][0], 0.01)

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

        // Direct unit checks on dutyFractions (non-uniform repeated KFLDRL X-axis) and keptKfldimxRow:
        val repeatedDutyAxis = arrayOf(0.0, 10.0, 20.0, 80.0, 80.0, 100.0)
        val nonUniformNonLin = arrayOf(arrayOf(2.0, 5.0, 8.0, 17.0, 17.0, 22.0))
        val linearWithRepeatedDuty = LdrpidCalculator.calculateLinearTable(
            nonLinearTable = nonUniformNonLin,
            kfldrlMap = Map3d(repeatedDutyAxis, arrayOf(3000.0), nonUniformNonLin),
        )
        // Fractions of [0, 10, 20, 80, 80, 100] over span 100 -> [0.0, 0.1, 0.2, 0.8, 0.8, 1.0];
        // min=2.0, max=22.0 -> [2.0, 4.0, 6.0, 18.0, 18.0, 22.0] (even fallback would yield [2, 6, 10, 14, 18, 22]).
        assertEquals(
            listOf(2.0, 4.0, 6.0, 18.0, 18.0, 22.0),
            linearWithRepeatedDuty.zAxis[0].map { v -> kotlin.math.round(v * 100.0) / 100.0 },
            "dutyFractions must honor non-decreasing KFLDRL X-axis proportions instead of falling back to uniform spacing"
        )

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
            Array(7) { 0.0 }, // Row 1 unsampled -> exercises keptKfldimxRow preservation
        )
        val lin = LdrpidCalculator.calculateLinearTable(nonLin, syntheticDrl).zAxis
        val drlOut = LdrpidCalculator.calculateKfldrl(nonLin, lin, syntheticDrl)
        assertTrue(drlOut.zAxis[0].last() > drlOut.zAxis[0].first(), "Sampled KFLDRL row 0 must increase across duty")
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
        assertTrue(imxOut.zAxis[0][4] > imxOut.zAxis[0][1], "Sampled KFLDIMX row 0 Z values must rise with boost")
        assertEquals(
            listOf(12.0, 28.0, 44.0, 60.0, 76.0, 76.0, 76.0),
            imxOut.zAxis[1].toList(),
            "Unsampled KFLDIMX row 1 must preserve stored duties verbatim on repeated native axis"
        )

        // Strict-increasing rescaled KFLDIMX unsampled row interpolation through keptKfldimxRow:
        val rescaledImx = LdrpidCalculator.calculateKfldimx(
            nonLinearTable = arrayOf(arrayOf(2.0, 10.0, 20.0), arrayOf(0.0, 0.0, 0.0)),
            linearTable = arrayOf(arrayOf(2.0, 11.0, 20.0), arrayOf(0.0, 0.0, 0.0)),
            kfldrlMap = Map3d(arrayOf(0.0, 50.0, 95.0), arrayOf(2000.0, 3500.0), arrayOf(arrayOf(0.0, 50.0, 95.0), arrayOf(0.0, 50.0, 95.0))),
            kfldimxMap = Map3d(arrayOf(0.0, 1000.0, 2000.0), arrayOf(2000.0, 3500.0), arrayOf(arrayOf(10.0, 40.0, 70.0), arrayOf(10.0, 40.0, 70.0))),
        )
        // Flat prefix ends at 0 mbar; observed boost ~ [137.9..1379 mbar] -> floor=100, ceil=1400 -> [0, 100, 1400];
        // row 1 interpolated linearly along 10 + 0.03*x:
        assertEquals(10.0, rescaledImx.zAxis[1][0], 0.01)
        assertEquals(13.0, rescaledImx.zAxis[1][1], 0.01)
        assertEquals(52.0, rescaledImx.zAxis[1][2], 0.01)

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
        val drlDef = defs.first { it.tableDescription.contains("KFLDRL") && it.zAxis.rowCount > 1 }
        val beforeImx = FileInputStream(binCopy).use { BinParser.parseToList(it, listOf(imxDef)) }.single().second
        val afterMaps = FileInputStream(draftFile).use { BinParser.parseToList(it, listOf(imxDef, drlDef)) }
        val imxDisk = afterMaps[0].second
        val drlDisk = afterMaps[1].second
        // 53760 * 0.0390625 = 2100.0 hPa across the last 5 columns, and Z cells actually updated on disk
        for (col in 7..11) {
            assertEquals(2100.0, imxDisk.xAxis[col], 0.5, "Preserved repeated KFLDIMX col $col must remain 2100.0 hPa on disk")
        }
        assertTrue(
            imxDisk.zAxis.indices.any { r -> imxDisk.zAxis[r].indices.any { c -> kotlin.math.abs(imxDisk.zAxis[r][c] - beforeImx.zAxis[r][c]) > 0.1 } },
            "404H KFLDIMX Z cells must be updated on disk from sweep log"
        )
        assertTrue(drlDisk.zAxis.all { row -> row.all { it in 0.0..100.0 } }, "404H KFLDRL Z cells must stay in 0..100% duty")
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
        // E0   (density=0.7135, afr=14.7): 1.2929 * 0.496 / (100 * 1.6667e-5 * 14.7 * 980 * 0.7135) = 0.037433 ms/%
        // E100 (density=0.789,  afr=9.0):  1.2929 * 0.496 / (100 * 1.6667e-5 * 9.0  * 980 * 0.789)  = 0.055290 ms/%
        val defs404A = FileInputStream(xdf404A).use { XdfParser.parseToList(it).second }
        val reparsed404A = FileInputStream(draft404A).use { BinParser.parseToList(it, defs404A) }.associateBy { it.first.tableName }
        for (slot in 0..9) {
            val gasVal = reparsed404A.getValue("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Gasoline $slot").second.zAxis[0][0]
            val ethVal = reparsed404A.getValue("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Ethanol $slot").second.zAxis[0][0]
            assertEquals(0.037433, gasVal, 0.00003, "PFI Gasoline $slot disk readback mismatch")
            assertEquals(0.055290, ethVal, 0.00003, "PFI Ethanol $slot disk readback mismatch")
        }
        val nativeVal = reparsed404A.getValue("Conv rel fuel mass rk to effective inj time te or intake man inj PFI").second.zAxis[0][0]
        assertEquals(0.037433, nativeVal, 0.00003, "Native PFI KRKATE disk readback mismatch")

        // 1b. Bank-filtered DS1 KRKATE (fuel_type=GASOLINE, include_native=false -> ONLY 10 Gasoline slots written; Ethanol 0..9 untouched),
        //     single-slot GDI Ethanol with rail-pressure scaling + offset_pct + dual_fuel=false (must write E100 KRKATE, never E0!),
        //     and invalid non-positive input rejection:
        MxTAgentEngine(storeDir).use { engine ->
            assertTrue(engine.callTool("mxt_project", buildJsonObject {
                put("action", "open_car")
                put("car_id", car.id)
            })["ok"]!!.jsonPrimitive.boolean)

            val badZeroCyl = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "krkate")
                put("cylinders", 0)
            })
            assertFalse(badZeroCyl["ok"]!!.jsonPrimitive.boolean, "cylinders=0 must fail cleanly: $badZeroCyl")

            val badNegOffset = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "krkate")
                put("offset_pct", -100.0)
                put("apply_to_draft", true)
            })
            assertFalse(badNegOffset["ok"]!!.jsonPrimitive.boolean, "offset_pct=-100 must not write 0.0 KRKATE: $badNegOffset")

            val gasOnlyRes = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "krkate")
                put("target", "PFI")
                put("fuel_type", "GASOLINE")
                put("injector_cc", 1300.0)
                put("include_native", false)
                put("apply_to_draft", true)
            })
            assertTrue(gasOnlyRes["ok"]!!.jsonPrimitive.boolean, "fuel_type=GASOLINE krkate failed: $gasOnlyRes")
            assertEquals(10, gasOnlyRes["slots_written"]!!.jsonPrimitive.int, "fuel_type=GASOLINE with include_native=false must write ONLY 10 Gasoline slots: $gasOnlyRes")

            // Single-map GDI Ethanol via 'krkte' alias, dual_fuel=false, write_ds1_slots=false, 1000cc @ 100 bar -> 225 bar (effective 1500cc), +5% offset:
            // E100 independent value: 0.05529038 * (980.0 / 1500.0) * 1.05 = 0.037929 ms/% (E0 would be 0.024267 ms/% — 36% lean!)
            val singleGdiEth = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "krkte")
                put("target", "GDI")
                put("fuel_type", "ETHANOL")
                put("dual_fuel", false)
                put("write_ds1_slots", false)
                put("injector_cc", 1000.0)
                put("rated_pressure_bar", 100.0)
                put("operating_pressure_bar", 225.0)
                put("offset_pct", 5.0)
                put("apply_to_draft", true)
            })
            assertTrue(singleGdiEth["ok"]!!.jsonPrimitive.boolean, "Single GDI ETHANOL krkte failed: $singleGdiEth")
            assertEquals(1, singleGdiEth["slots_written"]!!.jsonPrimitive.int)
            assertEquals(0.037929, singleGdiEth["calculated_krkate"]!!.jsonPrimitive.double, 0.0001, "Single ETHANOL krkte must report E100 KRKATE, not E0")

            // Pump E85 single-fuel KRKATE (FuelPresets.E85: 0.78 g/cc, 9.765 AFR) vs pure E100 (0.789 g/cc, 9.0 AFR):
            // 0.6412784 / (100 * 1.6667e-5 * 9.765 * 980 * 0.78) = 0.051543 ms/%
            val singlePfiE85 = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "krkate")
                put("target", "PFI")
                put("fuel_type", "E85")
                put("dual_fuel", false)
                put("write_ds1_slots", false)
                put("injector_cc", 980.0)
            })
            assertTrue(singlePfiE85["ok"]!!.jsonPrimitive.boolean, "Single PFI E85 krkate failed: $singlePfiE85")
            assertEquals(0.051543, singlePfiE85["calculated_krkate"]!!.jsonPrimitive.double, 0.00008, "fuel_type=E85 must use E85 preset (0.78 g/cc, 9.765 AFR), not pure E100")

            // Explicit fuel_density_g_cc + stoich_afr alongside fuel_type=ETHANOL must honor caller overrides:
            // 0.6412784 / (100 * 1.6667e-5 * 9.80 * 980 * 0.780) = 0.051359 ms/%
            val customEthOverride = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "krkate")
                put("target", "PFI")
                put("fuel_type", "ETHANOL")
                put("dual_fuel", false)
                put("write_ds1_slots", false)
                put("injector_cc", 980.0)
                put("fuel_density_g_cc", 0.780)
                put("stoich_afr", 9.80)
            })
            assertTrue(customEthOverride["ok"]!!.jsonPrimitive.boolean)
            assertEquals(0.051359, customEthOverride["calculated_krkate"]!!.jsonPrimitive.double, 0.00008, "Explicit fuel_density_g_cc and stoich_afr must not be ignored when fuel_type=ETHANOL")
        }

        val reparsedAfterBank = FileInputStream(draft404A).use { BinParser.parseToList(it, defs404A) }.associateBy { it.first.tableName }
        // 1300cc PFI E0 (density=0.7135): 1.2929 * 0.496 / (100 * 1.6667e-5 * 14.7 * 1300 * 0.7135) = 0.028219 ms/%, while Ethanol slots MUST remain 0.055290 ms/%
        assertEquals(0.028219, reparsedAfterBank.getValue("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Gasoline 0").second.zAxis[0][0], 0.00004)
        assertEquals(0.055290, reparsedAfterBank.getValue("Conv rel fuel mass rk to effective inj time te or intake man inj PFI Ethanol 0").second.zAxis[0][0], 0.00004, "Ethanol slots must stay untouched when fuel_type=GASOLINE")
        assertEquals(0.037433, reparsedAfterBank.getValue("Conv rel fuel mass rk to effective inj time te or intake man inj PFI").second.zAxis[0][0], 0.00004, "Native PFI must stay untouched when include_native=false")
        assertEquals(0.037929, reparsedAfterBank.getValue("Conv rel fuel mass rk into effective inj time te").second.zAxis[0][0], 0.00006, "Native GDI KRKATE must receive E100 value when fuel_type=ETHANOL and dual_fuel=false")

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

        // Wide encodable X-axis (X*0.01 -> max 655.35%) permits scale_z_values=false and snaps X to stored counts,
        // whereas real MED17 16-bit torque X-axis (X*0.00152587890625 -> max 99.998%) MUST refuse scale_z_values=false at 460%:
        val wideDraftFile: File
        MxTAgentEngine(File(tmp, "scalar_wide_store")).use { engine ->
            val loadWide = engine.callTool("mxt_load_ecu", buildJsonObject {
                put("bin_path", scalarDraft.absolutePath)
                put("definition_path", scalarXdf.absolutePath)
                put("platform", "MED17")
                put("create_draft", true)
            })
            assertTrue(loadWide["ok"]!!.jsonPrimitive.boolean)
            wideDraftFile = File(loadWide["draft_bin"]!!.jsonPrimitive.content)
            val wideXRes = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfmirl")
                put("target_max_load", 460.0)
                put("scale_z_values", false)
                put("apply_to_draft", true)
            })
            assertTrue(wideXRes["ok"]!!.jsonPrimitive.boolean && wideXRes["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "Wide-axis scale_z_values=false failed: $wideXRes")
            assertTrue(wideXRes["changed_cells"]!!.jsonPrimitive.int > 0, "Wide-axis scale_z_values=false must rescale KFMIRL X/Z cells: $wideXRes")
        }
        val wideDisk = FileInputStream(wideDraftFile).use { BinParser.parseToList(it, scalarDefs) }.associateBy { it.first.tableName }
        assertEquals(460.0, wideDisk.getValue("Tgt filling").second.xAxis.last(), 0.1, "scale_z_values=false must stretch KFMIRL X-axis ceiling to 460.0 on disk")

        val normTorqueXdf = File(tmp, "ds1_scalar_norm_torque.xdf").apply {
            writeText(scalarXdf.readText().replace("X*0.01", "X*0.00152587890625"))
        }
        MxTAgentEngine(File(tmp, "scalar_norm_torque_store")).use { engine ->
            assertTrue(engine.callTool("mxt_load_ecu", buildJsonObject {
                put("bin_path", scalarDraft.absolutePath)
                put("definition_path", normTorqueXdf.absolutePath)
                put("platform", "MED17")
                put("create_draft", true)
            })["ok"]!!.jsonPrimitive.boolean)
            val refuseTorqueStretch = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfmirl")
                put("target_max_load", 460.0)
                put("scale_z_values", false)
                put("apply_to_draft", false)
            })
            assertFalse(
                refuseTorqueStretch["ok"]!!.jsonPrimitive.boolean,
                "calcKfmirl(scale_z_values=false) must refuse stretching 0..100% torque X-axis to 460% past 16-bit 99.998% limit: $refuseTorqueStretch"
            )
        }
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
        val pfiEth0 = defs404A.first { it.tableName == "Conv rel fuel mass rk to effective inj time te or intake man inj PFI Ethanol 0" }
        val pfiEth1 = defs404A.first { it.tableName == "Conv rel fuel mass rk to effective inj time te or intake man inj PFI Ethanol 1" }
        val gdiGas0 = defs404A.first { it.tableName == "Conv rel fuel mass rk into effective inj time te Gasoline 0" }
        val gdiEth0 = defs404A.first { it.tableName == "Conv rel fuel mass rk into effective inj time te Ethanol 0" }
        val gdiEth1 = defs404A.first { it.tableName == "Conv rel fuel mass rk into effective inj time te Ethanol 1" }
        val pfiGas1 = defs404A.first { it.tableName == "Conv rel fuel mass rk to effective inj time te or intake man inj PFI Gasoline 1" }
        val gdiGas1 = defs404A.first { it.tableName == "Conv rel fuel mass rk into effective inj time te Gasoline 1" }
        val erasedRkw = defs404A.first { it.tableName == "Rel fuel mass fac inj type corr HO3 Ethanol 0" }

        val seededBytes = bin404A.readBytes()
        // KRKATE eq = X * (1/96000) -> 1728 = 0.018000, 2688 = 0.028000; GDI: 3072 = 0.032000, 4608 = 0.048000
        putLeU16(seededBytes, pfiGas0.zAxis.address, intArrayOf(1728))
        putLeU16(seededBytes, pfiGas1.zAxis.address, intArrayOf(1728))
        putLeU16(seededBytes, pfiEth0.zAxis.address, intArrayOf(2688))
        putLeU16(seededBytes, pfiEth1.zAxis.address, intArrayOf(2688))
        putLeU16(seededBytes, gdiGas0.zAxis.address, intArrayOf(3072))
        putLeU16(seededBytes, gdiGas1.zAxis.address, intArrayOf(3072))
        putLeU16(seededBytes, gdiEth0.zAxis.address, intArrayOf(4608))
        putLeU16(seededBytes, gdiEth1.zAxis.address, intArrayOf(4608))
        // Fill all 256 cells (512 bytes) of HO3 Ethanol 9 with 0xFFFF erased NOR flash
        for (off in erasedRkw.zAxis.address until erasedRkw.zAxis.address + 512) {
            seededBytes[off] = 0xFF.toByte()
        }
        bin404A.writeBytes(seededBytes)

        // End-to-end boundary verification for erased-flash 0xFFFF detection through mxt_calibrate_med17(fuel_trim)
        // (covers unsigned 0xFFFF -> skip, signed 16-bit 0xFFFF (-1) -> skip, IEEE-754 float -> keep,
        //  near-ceiling 0xFA00 (1.953125) -> keep & refuse overflow, partial 0xFFFF -> keep & refuse overflow):
        val boundaryRkwXdf = File(tmp, "boundary_rkw.xdf").apply {
            writeText(
                """
                <XDFFORMAT version="1.70">
                  <XDFHEADER><DEFAULTS datasizeinbits="16" sigdigits="4" lsbfirst="1" signed="0" float="0"/></XDFHEADER>
                  <XDFTABLE uniqueid="0x10">
                    <title>Rel fuel mass fac inj type corr HO1 Gasoline 0</title>
                    <description>rk_w u16</description>
                    <XDFAXIS id="x"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x10" mmedelementsizebits="16"/><indexcount>2</indexcount><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x20" mmedelementsizebits="16"/><indexcount>2</indexcount><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x100" mmedelementsizebits="16" mmedrowcount="2" mmedcolcount="2"/><MATH equation="X*0.000030517578125"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x20">
                    <title>Rel fuel mass fac inj type corr HO2 Gasoline 0</title>
                    <description>rk_w s16 erased -1</description>
                    <XDFAXIS id="x"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x10" mmedelementsizebits="16"/><indexcount>2</indexcount><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x20" mmedelementsizebits="16"/><indexcount>2</indexcount><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedtypeflags="0x03" mmedaddress="0x120" mmedelementsizebits="16" mmedrowcount="2" mmedcolcount="2"/><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                  <XDFTABLE uniqueid="0x30">
                    <title>Rel fuel mass fac inj type corr HO3 Gasoline 0</title>
                    <description>rk_w f32</description>
                    <XDFAXIS id="x"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x10" mmedelementsizebits="16"/><indexcount>2</indexcount><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="y"><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x20" mmedelementsizebits="16"/><indexcount>2</indexcount><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
                    <XDFAXIS id="z"><EMBEDDEDDATA mmedtypeflags="0x0A" mmedaddress="0x140" mmedelementsizebits="32" mmedrowcount="2" mmedcolcount="2"/><MATH equation="X"><VAR id="X"/></MATH></XDFAXIS>
                  </XDFTABLE>
                </XDFFORMAT>
                """.trimIndent()
            )
        }
        val boundaryTrimLog = File(tmp, "boundary_trim.csv").apply {
            val sb = StringBuilder()
            sb.appendLine("TIME,nmot_w,rl_w,fr_w,fra_w,wdkba,ethanolpercent,mapswitch")
            repeat(15) { i -> sb.appendLine(String.format(Locale.ROOT, "%.2f,3000,90.0,1.12,1.00,35.0,5.0,0", i * 0.05)) }
            writeText(sb.toString())
        }
        fun runBoundaryTrim(ho1Words: IntArray, ho2SignedWords: IntArray): kotlinx.serialization.json.JsonObject {
            val b = ByteArray(512)
            putLeU16(b, 0x10, intArrayOf(50, 90))
            putLeU16(b, 0x20, intArrayOf(2000, 3000))
            putLeU16(b, 0x100, ho1Words)
            putLeU16(b, 0x120, ho2SignedWords)
            val fb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
            for (k in 0 until 4) fb.putFloat(0x140 + k * 4, 1.999969f)
            val binF = File(tmp, "boundary_${System.nanoTime()}.bin").apply { writeBytes(b) }
            return MxTAgentEngine(File(tmp, "bstore_${System.nanoTime()}")).use { eng ->
                eng.callTool("mxt_load_ecu", buildJsonObject {
                    put("bin_path", binF.absolutePath)
                    put("definition_path", boundaryRkwXdf.absolutePath)
                    put("platform", "MED17")
                    put("create_draft", true)
                })
                eng.callTool("mxt_logs", buildJsonObject {
                    put("action", "load")
                    put("path", boundaryTrimLog.absolutePath)
                })
                eng.callTool("mxt_calibrate_med17", buildJsonObject {
                    put("calculator", "fuel_trim")
                    put("map_switch", 0)
                    put("fuel_type", "GASOLINE")
                    put("apply_to_draft", true)
                })
            }
        }
        // Case 1: HO1 neutral 0x8000, HO2 signed all-0xFFFF (-1) -> HO2 skipped (1 skipped), HO1 + float HO3 selected (2 selected) and written cleanly!
        val bCase1 = runBoundaryTrim(intArrayOf(0x8000, 0x8000, 0x8000, 0x8000), intArrayOf(0xFFFF, 0xFFFF, 0xFFFF, 0xFFFF))
        assertEquals(1, bCase1["rkw_tables_skipped_uninitialized"]?.jsonPrimitive?.int, "Signed 16-bit all-0xFFFF (-1) must be skipped, float must not: $bCase1")
        assertEquals(2, bCase1["rkw_tables_selected"]!!.jsonPrimitive.int)
        assertTrue(bCase1["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean)
        // Case 2: Near-ceiling calibrated 0xFA00 (1.953125) -> NOT skipped, BinWriter refuses +12% overflow!
        val bCaseNearCeiling = runBoundaryTrim(intArrayOf(0xFA00, 0xFA00, 0xFA00, 0xFA00), intArrayOf(0xFFFF, 0xFFFF, 0xFFFF, 0xFFFF))
        assertFalse(bCaseNearCeiling["ok"]!!.jsonPrimitive.boolean, "Near-ceiling 0xFA00 +12% overflow must be atomically refused by BinWriter: $bCaseNearCeiling")
        assertTrue(bCaseNearCeiling["error"]!!.jsonPrimitive.content.contains("HO1 Gasoline 0"), "Overflow error must cite HO1 Gasoline 0: $bCaseNearCeiling")
        // Case 3: Partially-0xFFFF (3 cells 0xFFFF + 1 cell 0x8000) and signed [-2, -1, -1, -1] -> NEITHER skipped!
        val bCasePartial = runBoundaryTrim(intArrayOf(0xFFFF, 0x8000, 0xFFFF, 0xFFFF), intArrayOf(0xFFFE, 0xFFFF, 0xFFFF, 0xFFFF))
        assertFalse(bCasePartial["ok"]!!.jsonPrimitive.boolean, "Partial 0xFFFF table must trigger BinWriter overflow refusal: $bCasePartial")
        assertTrue(bCasePartial["error"]!!.jsonPrimitive.content.contains("HO1 Gasoline 0"), "Partial 0xFFFF table must not be skipped: $bCasePartial")

        // Multi-switch log where modal WOT switch is 0 (22 WOT rows @ E5 / 4.2 ms DI), while Switch 1 (20 WOT rows @ E80 / 8.0 ms DI)
        // and Switch 2 (10 WOT rows @ E85 / 8.2 ms DI) total 30 high-ethanol WOT rows (so unfiltered median ethanol would be 80.0% instead of 5.0%!):
        val multiSwitchLog = File(tmp, "multiswitch_med17.csv").apply {
            val sb = StringBuilder()
            sb.appendLine("TIME,nmot_w,rl_w,fr_w,fra_w,rk_w,rka_w,wdkba,B_sa,InjSys_facPrtnPfiTar,ti_l,ethanolpercent,mapswitch")
            var t = 0.0
            repeat(20) {
                sb.appendLine(String.format(Locale.ROOT, "%.2f,3000,90.0,1.12,1.00,50.0,0.0,35.0,0,0.20,2.5,5.0,0", t))
                t += 0.05
            }
            repeat(22) {
                sb.appendLine(String.format(Locale.ROOT, "%.2f,5000,240.0,1.00,1.00,120.0,0.0,96.0,0,0.20,4.2,5.0,0", t))
                t += 0.05
            }
            repeat(20) {
                sb.appendLine(String.format(Locale.ROOT, "%.2f,3000,90.0,0.88,1.00,50.0,0.0,35.0,0,0.20,2.5,80.0,1", t))
                t += 0.05
            }
            repeat(20) {
                sb.appendLine(String.format(Locale.ROOT, "%.2f,5000,240.0,1.00,1.00,120.0,0.0,96.0,0,0.20,8.0,80.0,1", t))
                t += 0.05
            }
            repeat(10) {
                sb.appendLine(String.format(Locale.ROOT, "%.2f,5000,240.0,1.00,1.00,120.0,0.0,96.0,0,0.20,8.2,85.0,2", t))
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
        val noEthPfiLog = File(tmp, "no_eth_pfi.csv").apply {
            val sb = StringBuilder()
            sb.appendLine("TIME,nmot_w,rl_w,wdkba,B_sa,InjSys_facPrtnPfiTar,ti_l,mapswitch")
            var t = 0.0
            repeat(15) {
                sb.appendLine(String.format(Locale.ROOT, "%.2f,5000,240.0,98.0,0,0.18,7.2,0", t))
                t += 0.05
            }
            writeText(sb.toString())
        }

        // Verify MxTMcpServer schema exposes configurable pressure-context parameters for mxt_calibrate_med17:
        MxTAgentEngine(File(tmp, "mcp_schema_store")).use { schemaEngine ->
            val out = ByteArrayOutputStream()
            val req = """{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}""" + "\n"
            MxTMcpServer(schemaEngine).serve(ByteArrayInputStream(req.toByteArray()), out)
            val schemaText = out.toString(Charsets.UTF_8)
            assertTrue(schemaText.contains("operating_manifold_bar"), "MxTMcpServer must advertise pressure-context properties: $schemaText")
        }

        // Seed non-monotonic breakpoint on linked rk_w X-axis in a copy to prove med17FuelTrim writes Z-only Map3d
        // (BinWriter rejects any write carrying non-monotonic X/Y axes, whereas Z-only Map3d leaves axis bytes untouched):
        val ho1Gas0Def = defs404A.first { it.tableName == "Rel fuel mass fac inj type corr HO1 Gasoline 0" }
        val nonMonoBin404A = bin404A.copyTo(File(tmp, "404A_nonmono_axis.bin"), overwrite = true)
        val nonMonoBytes = nonMonoBin404A.readBytes()
        val xAddr = ho1Gas0Def.xAxis!!.address
        putLeU16(nonMonoBytes, xAddr, intArrayOf(4000, 1200)) // Breakpoint 0 > Breakpoint 1 -> non-monotonic!
        nonMonoBin404A.writeBytes(nonMonoBytes)

        // A) Agent: map_switch=0 filter isolates +12% rows & Z-only write succeeds on non-monotonic rk_w X-axis;
        //    erased-flash HO3 Ethanol 0 skipped; auto_tune_from_log filters multi-switch logs by map_switch, refuses
        //    0-measured-cell and dual-bank ambiguous logs, honors InjectionPressureContext, and scale_injector writes to draft!
        MxTAgentEngine(File(tmp, "agent_ft_pfi_store")).use { engine ->
            val loadRes = engine.callTool("mxt_load_ecu", buildJsonObject {
                put("bin_path", nonMonoBin404A.absolutePath)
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
            assertTrue(sw0Trim["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "Z-only fuel_trim write must succeed without touching non-monotonic rk_w X-axis: $sw0Trim")
            val modBins = sw0Trim["modified_bins"]!!.jsonArray
            assertTrue(modBins.isNotEmpty(), "map_switch=0 must isolate +12% trim rows instead of cancelling against switch 1 -12% rows: $sw0Trim")
            val maxCorr = modBins.maxOf { it.jsonObject["correction_pct"]!!.jsonPrimitive.double }
            assertTrue(maxCorr > 8.0, "Expected > +8% correction for switch 0, got $maxCorr")

            // Fuel trim takes each row by its share of the table's fuel, so the ethanol tables need ethanol rows.
            val e100TrimLog = File(tmp, "e100_sw0_trim.csv").apply {
                writeText(multiSwitchLog.readLines().joinToString("\n", postfix = "\n") { it.replace(",5.0,0", ",100.0,0") })
            }
            assertTrue(engine.callTool("mxt_logs", buildJsonObject {
                put("action", "load")
                put("path", e100TrimLog.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)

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
                put("path", multiSwitchLog.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)

            // Multi-switch auto_tune_from_log on map_switch=0 MUST isolate Switch 0's 4.2 ms WOT DI rows (0 over-target cells)
            // instead of contaminating Gasoline 0 with Switch 1's 8.0 ms E80 DI pulsewidths!
            val sw0AutoPfi = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection")
                put("sub_action", "auto_tune_from_log")
                put("target_di_ms", 5.0)
                put("map_switch", 0)
                put("fuel_type", "GASOLINE")
                put("apply_to_draft", true)
            })
            assertTrue(sw0AutoPfi["ok"]!!.jsonPrimitive.boolean, "sw0 auto_tune_from_log failed: $sw0AutoPfi")
            assertEquals(4.2, sw0AutoPfi["max_logged_di_ms"]!!.jsonPrimitive.double, 0.05, "map_switch=0 auto_tune_from_log must not mix Switch 1's 8.0 ms DI rows: $sw0AutoPfi")
            assertEquals(0, sw0AutoPfi["over_target_cells"]!!.jsonPrimitive.int, "Switch 0 (4.2 ms <= 5.0 ms) must report 0 over-target cells: $sw0AutoPfi")

            // Requesting map_switch=7 (0 rows in log -> 0 measured cells) must refuse instead of writing unmeasured baseline:
            val emptySwPfi = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection")
                put("sub_action", "auto_tune_from_log")
                put("map_switch", 7)
                put("fuel_type", "GASOLINE")
                put("apply_to_draft", true)
            })
            assertFalse(emptySwPfi["ok"]!!.jsonPrimitive.boolean, "auto_tune_from_log with 0 measured cells must refuse: $emptySwPfi")

            // Log without ethanolpercent and without explicit fuel_type resolves BOTH Gasoline & Ethanol DS1 banks -> must refuse:
            assertTrue(engine.callTool("mxt_logs", buildJsonObject {
                put("action", "load")
                put("path", noEthPfiLog.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)
            val ambiguousBankPfi = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection")
                put("sub_action", "auto_tune_from_log")
                put("map_switch", 0)
                put("apply_to_draft", true)
            })
            assertFalse(ambiguousBankPfi["ok"]!!.jsonPrimitive.boolean, "auto_tune_from_log across mixed Gas+Ethanol DS1 banks must refuse without fuel_type: $ambiguousBankPfi")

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

            // fuel_type="E0" / "E85" aliases and invalid fuel_type rejection across dual_injection & fuel_trim:
            val e0OverrideOnE80Log = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection")
                put("sub_action", "reverse_pfi_split")
                put("fuel_type", "E0")
                put("map_switch", 1)
            })
            assertTrue(e0OverrideOnE80Log["ok"]!!.jsonPrimitive.boolean)
            assertEquals(
                listOf("PFI share normal op HOM warm Gasoline 1"),
                e0OverrideOnE80Log["pfi_warm_targets"]!!.jsonArray.map { it.jsonPrimitive.content },
                "fuel_type=E0 in dual_injection must select Gasoline 1, never fall through to Ethanol: $e0OverrideOnE80Log"
            )
            val invalidDualFuelType = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection")
                put("fuel_type", "DIESEL")
            })
            assertFalse(invalidDualFuelType["ok"]!!.jsonPrimitive.boolean, "Invalid fuel_type must fail in dual_injection: $invalidDualFuelType")
            val invalidTrimFuelType = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "fuel_trim")
                put("fuel_type", "DIESEL")
            })
            assertFalse(invalidTrimFuelType["ok"]!!.jsonPrimitive.boolean, "Invalid fuel_type must fail in fuel_trim: $invalidTrimFuelType")

            // Configurable InjectionPressureContext (2.5 bar boost against 4.5 bar PFI rail -> 2.0 bar differential vs 4.0 bar ref -> lower PFI flow -> higher required PFI%):
            val compTrue = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection")
                put("sub_action", "reverse_pfi_split")
                put("pressure_compensated", true)
                put("target_di_ms", 5.0)
            })["required_pfi_pct"]!!.jsonArray.last().jsonArray.last().jsonPrimitive.double
            val compBoostDrop = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection")
                put("sub_action", "reverse_pfi_split")
                put("pressure_compensated", false)
                put("reference_pfi_bar", 4.0)
                put("operating_pfi_rail_bar", 4.5)
                put("operating_manifold_bar", 2.5)
                put("reference_gdi_bar", 240.0)
                put("operating_gdi_bar", 180.0)
                put("target_di_ms", 5.0)
            })["required_pfi_pct"]!!.jsonArray.last().jsonArray.last().jsonPrimitive.double
            assertTrue(compBoostDrop > compTrue + 1.0, "Rail-pressure droop (180 vs 240 bar GDI, 2.0 vs 4.0 bar PFI diff) must raise required PFI% ($compBoostDrop vs $compTrue)")

            // scale_injector draft write: 145cc -> 580cc @ 4.0 bar => exact 0.25 scaleFactor across all 21 PFI KRKATE slots!
            val scaleWrite = engine.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "dual_injection")
                put("sub_action", "scale_injector")
                put("target", "PFI")
                put("old_flow_cc", 145.0)
                put("new_flow_cc", 580.0)
                put("old_pressure_bar", 4.0)
                put("new_pressure_bar", 4.0)
                put("apply_to_draft", true)
            })
            assertTrue(scaleWrite["ok"]!!.jsonPrimitive.boolean && scaleWrite["write_result"]!!.jsonObject["ok"]!!.jsonPrimitive.boolean, "scale_injector draft write failed: $scaleWrite")
            assertEquals(21, scaleWrite["slots_scaled"]!!.jsonPrimitive.int)

            val diskAfter = FileInputStream(draft).use { BinParser.parseToList(it, defs404A) }.associateBy { it.first.tableName }
            val erasedStillUntouched = diskAfter.getValue("Rel fuel mass fac inj type corr HO3 Ethanol 0").second.zAxis[0][0]
            assertTrue(erasedStillUntouched >= 1.9999, "Skipped erased-flash 0xFFFF slot must stay untouched on disk")
            // 0.018000 * 0.25 = 0.004500 ms/%
            assertEquals(0.004500, diskAfter.getValue(pfiGas0.tableName).second.zAxis[0][0], 0.00003, "scale_injector must scale PFI Gasoline 0 by 0.25 on disk")
            val draftBytesAfter = draft.readBytes()
            val rawX0 = ByteBuffer.wrap(draftBytesAfter).order(ByteOrder.LITTLE_ENDIAN).getShort(xAddr).toInt() and 0xFFFF
            val rawX1 = ByteBuffer.wrap(draftBytesAfter).order(ByteOrder.LITTLE_ENDIAN).getShort(xAddr + 2).toInt() and 0xFFFF
            assertEquals(4000, rawX0, "Z-only fuel_trim write must leave rk_w X-axis word 0 untouched")
            assertEquals(1200, rawX1, "Z-only fuel_trim write must leave rk_w X-axis word 1 untouched")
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

            // User manually edits portKrkte while leaving diKrkte auto-populated; then transition through an intermediate
            // XDF without KRKATE (binKrkateContext == null) and back to 404A + E80 Switch 1 log:
            // - Manual portKrkte ("0.041500") MUST be preserved!
            // - Auto-populated diKrkte ("0.032000") MUST still refresh to E80 Switch 1 (0.044800) across the null transition!
            dualVm.updateSplitPortKrkte("0.041500")
            val noKrkateXdf = File(tmp, "no_krkate.xdf").apply {
                writeText(
                    """
                    <XDFFORMAT version="1.70">
                      <XDFHEADER><DEFAULTS datasizeinbits="16" sigdigits="2" lsbfirst="1" signed="0" float="0"/></XDFHEADER>
                      <XDFCONSTANT uniqueid="0x1"><title>Dummy</title><EMBEDDEDDATA mmedtypeflags="0x02" mmedaddress="0x100" mmedelementsizebits="16"/><MATH equation="X"><VAR id="X"/></MATH></XDFCONSTANT>
                    </XDFFORMAT>
                    """.trimIndent()
                )
            }
            fixture.openCar(
                family = EcuPlatform.MED17,
                bin = bin404A,
                xdf = noKrkateXdf,
                carName = "No KRKATE intermediate",
            )
            assertEquals(null, dualVm.uiState.value.split.binKrkateContext)
            fixture.controller.openCar(opened.car.id)
            fixture.awaitTables { it.size > 100 }

            dualVm.loadPfiLog(e80PfiLog)
            assertEquals("0.041500", dualVm.uiState.value.split.portKrkte, "Manual user portKrkte edit must not be clobbered by loadPfiLog")
            assertEquals(0.044800, dualVm.uiState.value.split.diKrkte.toDouble(), 0.0002, "Auto-populated diKrkte must refresh after intermediate null binKrkateContext")

            // Clicking 'Load from BIN' (loadBinKrkateIntoSplit) restores BIN auto-tracking (0.026000 on E80 Switch 1),
            // AND subsequent multiSwitchLog load pools all picked switches by default; narrowing the switch picker to
            // Switch 0 (E5, 4.2 ms DI) must:
            //   1) refresh portKrkte from 0.026000 -> Switch 0 E5 (0.018500) instead of freezing at 0.026000 or blending E80/E85,
            //   2) isolate Switch 0's 4.2 ms DI rows (0 over-target cells) and target Gasoline 0 in LOG_DRIVEN calculateReversePfi!
            dualVm.loadBinKrkateIntoSplit()
            assertEquals(0.026000, dualVm.uiState.value.split.portKrkte.toDouble(), 0.0002)
            dualVm.loadPfiLog(multiSwitchLog)
            assertEquals(8.2, dualVm.uiState.value.split.logDrivenResult?.maxLoggedDiMs ?: -1.0, 0.05, "Default all-switches pooling must include Switch 1/2 rows")
            dualVm.selectPfiMapSwitches(setOf(0))
            assertEquals(
                0.018500,
                dualVm.uiState.value.split.portKrkte.toDouble(),
                0.0001,
                "portKrkte must refresh from E80 (0.026000) back to Switch 0 E5 (0.018500) after loadBinKrkateIntoSplit + loadPfiLog"
            )
            assertEquals(
                0.032800,
                dualVm.uiState.value.split.diKrkte.toDouble(),
                0.0001,
                "diKrkte must refresh from E80 (0.044800) back to Switch 0 E5 (0.032800)"
            )
            dualVm.setReverseCalcMode(ReverseCalcMode.LOG_DRIVEN)
            dualVm.calculateReversePfi()
            val vmLogDriven = assertNotNull(dualVm.uiState.value.split.logDrivenResult, "Expected logDrivenResult from multiSwitchLog")
            assertEquals(0, vmLogDriven.mapSwitch, "DualInjectionViewModel LOG_DRIVEN must isolate modal Switch 0")
            assertEquals(5.0, vmLogDriven.ethanolPercent ?: -1.0, 0.1, "Switch 0 ethanolPercent must be 5.0%, not contaminated by Switch 1/2 E80/E85 rows")
            assertEquals(4.2, vmLogDriven.maxLoggedDiMs, 0.05, "DualInjectionViewModel LOG_DRIVEN must isolate Switch 0's 4.2 ms DI rows")
            assertEquals(0, vmLogDriven.overTargetCells)
            assertEquals(
                listOf("PFI share normal op HOM warm Gasoline 0"),
                dualVm.uiState.value.split.resolvedPfiTargets.map { it.first.tableName },
                "Switch 0 E5 LOG_DRIVEN PFI target must resolve to Gasoline 0, not Ethanol 0"
            )

            // A balanced fuel log exercises both banks, with one erased slot. The all-erased switch
            // case is covered through the shared picker in FuelTrimAllSwitchesReplayTest.
            val posLog = File(tmp, "pos_trim_only.csv").apply {
                val sb = StringBuilder()
                sb.appendLine("DS1 firmware:1655,VAG MED17_1_62 8V0907404A")
                sb.appendLine("TIME,nmot_w,rl_w,fr_w,fra_w,rk_w,rka_w,wdkba,B_sa,InjSys_facPrtnPfiTar,ti_l,ethanolpercent,mapswitch,blendfuel")
                var t = 0.0
                repeat(200) {
                    sb.appendLine(String.format(Locale.ROOT, "%.2f,2500,75.0,1.10,1.00,45.0,0.0,25.0,0,0.20,2.5,50.0,0,50.0", t))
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
            ftVm.setAllMapSwitches(true)
            ftVm.uiState.value.axisRows.forEach { ftVm.setAxisBreakpoints(it.key, it.key.original) }
            ftVm.executeBulkApply()
            val progress = ftVm.uiState.value.bulkApplyProgress.orEmpty()
            assertTrue(
                progress.startsWith("✓ Applied corrections to 62 table(s)") &&
                    progress.contains("skipped 1 uninitialized 0xFFFF slot(s)"),
                "FuelTrimViewModel must apply all 62 initialized tables and note the 1 skipped 0xFFFF slot, got: $progress"
            )
        }

        // C) OptimizerCalculator.suggestKfldimxDelta fallback KFLDIMX duty clamp <= 100.0% in BOTH branches:
        //    1. Insufficient tracking data (< 10 entries)
        //    2. Sufficient tracking data (>= 10 entries at 500 mbar, leaving 1500 mbar col 1 unmeasured -> per-bin fallback)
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

        val trackingEntriesAtCol0 = List(12) {
            OptimizerCalculator.WotLogEntry(
                rpm = 3000.0,
                requestedLoad = 140.0,
                actualLoad = 140.0,
                requestedMap = 1500.0,
                actualMap = 1500.0,
                barometricPressure = 1000.0,
                wgdc = 45.0,
                throttleAngle = 98.0,
            )
        }
        val steadyWithUnmeasuredCol1 = OptimizerCalculator.suggestKfldimxDelta(
            wotEntries = trackingEntriesAtCol0,
            suggestedKfldrlDelta = highDrlDelta,
            kfldimxMap = dummyImx,
            overheadPercent = 12.0,
        )
        assertEquals(50.4, steadyWithUnmeasuredCol1.suggested.zAxis[0][0], 0.01, "Measured col 0 must scale 45% * 1.12 = 50.4%")
        assertEquals(100.0, steadyWithUnmeasuredCol1.suggested.zAxis[0][1], 1e-9, "Unmeasured col 1 per-bin fallback (96% * 1.12) must clamp to 100.0%")
    }
}

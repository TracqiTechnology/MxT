package domain.model.kfzw

import agent.MxTAgentEngine
import data.parser.bin.BinParser
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import domain.model.simulator.plant.EngineLogSample
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.io.FileInputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

class KfzwSafetyAndSyncTddTest {

    private val me7Bin = File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.bin")
    private val me7Xdf = File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.xdf")
    private val dualAxisBin = File("example/me7/bin/8D0907551M-0002 (16Bit KFZW).bin")
    private val dualAxisXdf = File("example/me7/xdf/8D0907551M-20190711.xdf")

    private fun copyToTemp(src: File, dir: File, name: String = src.name): File {
        val dst = File(dir, name)
        Files.copy(src.toPath(), dst.toPath(), StandardCopyOption.REPLACE_EXISTING)
        dst.setWritable(true)
        return dst
    }

    private fun interp1d(xs: Array<Double>, zs: Array<Double>, xq: Double): Double {
        if (xq <= xs.first()) return zs.first()
        if (xq >= xs.last()) return zs.last()
        for (i in 0 until xs.size - 1) {
            if (xq in xs[i]..xs[i + 1]) {
                val span = xs[i + 1] - xs[i]
                if (span <= 0.0) return zs[i]
                val t = (xq - xs[i]) / span
                return zs[i] + t * (zs[i + 1] - zs[i])
            }
        }
        return zs.last()
    }

    @Test
    fun `ME7 knock retard clamps unlogged higher-load boost columns monotonically`() {
        // Real ME7 layout: load on X (12 cols), RPM on Y (3 rows).
        // Knock at 161.7% and 194.6% pulls timing down to 3.0° / 1.5°; unlogged 226.4% (started at 10.5°)
        // must clamp to exact 1.5°, while 258.2% (already more retarded at 0.75°) must stay exact 0.75°
        // (never advance!). Knock at 81.6% (< 100% monotonicMinLoadPct) on 2000 RPM must NOT cascade.
        val loadAxis = arrayOf(9.75, 21.0, 33.4, 49.8, 65.2, 81.6, 98.0, 129.9, 161.7, 194.6, 226.4, 258.2)
        val rpmAxis = arrayOf(2000.0, 5000.0, 6000.0)
        val z = arrayOf(
            arrayOf(30.0, 28.0, 25.0, 22.0, 19.0, 16.0, 18.0, 17.25, 9.0, 7.5, 7.5, 7.5),
            arrayOf(41.25, 39.75, 36.0, 31.5, 23.25, 18.75, 15.0, 11.25, 10.5, 10.5, 10.5, 0.75),
            arrayOf(41.25, 39.75, 37.5, 32.25, 28.5, 22.5, 18.75, 16.5, 12.0, 12.0, 12.0, 12.0)
        )
        val kfzw = Map3d(loadAxis, rpmAxis, z)

        val samples = listOf(
            EngineLogSample(timeSec = 0.0, rpm = 2010.0, throttlePct = 100.0, actualLoadPct = 82.0, maxKnockRetardDeg = 3.0, timingDeg = 13.0),
            EngineLogSample(timeSec = 0.1, rpm = 5020.0, throttlePct = 100.0, actualLoadPct = 162.0, maxKnockRetardDeg = 7.5, timingDeg = 3.0),
            EngineLogSample(timeSec = 0.2, rpm = 5040.0, throttlePct = 100.0, actualLoadPct = 195.0, maxKnockRetardDeg = 9.0, timingDeg = 1.5)
        )
        val overlay = KfzwKnockOverlay.analyzeSamples(samples, kfzw, safetyMarginFactor = 1.0)
        val updated = KfzwKnockOverlay.applySafeKnockRetard(kfzw, overlay)

        // Pulled boost cells
        assertEquals(3.0, updated.zAxis[1][8], 1e-6, "5000 RPM @ 161.7% should pull by 7.5° to 3.0°")
        assertEquals(1.5, updated.zAxis[1][9], 1e-6, "5000 RPM @ 194.6% should pull by 9.0° to 1.5°")
        // Unlogged higher-load boost column clamps to exact 1.5°, and already-lower 0.75° never advances
        assertEquals(1.5, updated.zAxis[1][10], 1e-6, "Unlogged 226.4% cell must clamp to exact 1.5°")
        assertEquals(0.75, updated.zAxis[1][11], 1e-6, "Already-retarded 258.2% cell (0.75°) must not advance")
        // Knock below 100% load pulls that cell only, without cascading to higher loads
        assertEquals(13.0, updated.zAxis[0][5], 1e-6, "2000 RPM @ 81.6% should pull by 3.0° to 13.0°")
        assertEquals(18.0, updated.zAxis[0][6], 1e-6, "Knock below 100% load must not cascade to 98.0%")
        assertEquals(17.25, updated.zAxis[0][7], 1e-6, "Knock below 100% load must not cascade to 129.9%")
        // Clean RPM rows and lower-load columns remain untouched
        assertEquals(12.0, updated.zAxis[2][11], 1e-6, "Clean 6000 RPM row must remain unchanged")
        assertEquals(11.25, updated.zAxis[1][7], 1e-6, "Lower load 129.9% cell before knock must remain unchanged")
    }

    @Test
    fun `MED17 transposed knock retard clamps unlogged higher-load boost rows monotonically`() {
        // MED17 layout: RPM on X (3 cols), Load on Y (5 rows).
        val rpmAxis = arrayOf(2000.0, 4500.0, 6000.0)
        val loadAxis = arrayOf(40.0, 100.0, 160.0, 220.0, 260.0)
        val z = arrayOf(
            arrayOf(30.0, 32.0, 34.0),
            arrayOf(20.0, 18.0, 21.0),
            arrayOf(12.0, 11.25, 13.5),
            arrayOf(10.5, 11.25, 12.0),
            arrayOf(9.75, 3.75, 11.25)
        )
        val kfzw = Map3d(rpmAxis, loadAxis, z)
        val samples = listOf(
            EngineLogSample(timeSec = 0.0, rpm = 4510.0, throttlePct = 100.0, actualLoadPct = 161.0, maxKnockRetardDeg = 6.75, timingDeg = 4.5)
        )
        val overlay = KfzwKnockOverlay.analyzeSamples(samples, kfzw, safetyMarginFactor = 1.0)
        val updated = KfzwKnockOverlay.applySafeKnockRetard(kfzw, overlay)

        assertEquals(4.5, updated.zAxis[2][1], 1e-6, "4500 RPM @ 160% should pull to exact 4.5°")
        assertEquals(4.5, updated.zAxis[3][1], 1e-6, "4500 RPM @ 220% must clamp to exact 4.5°")
        assertEquals(3.75, updated.zAxis[4][1], 1e-6, "Already-retarded 260% row (3.75°) must not advance")
        assertEquals(18.0, updated.zAxis[1][1], 1e-6, "Lower 100% load row before knock must stay unchanged")
        assertEquals(11.25, updated.zAxis[4][2], 1e-6, "Clean 6000 RPM column must remain unchanged")
    }

    @Test
    fun `MCP calcKfzw sync_x_from_kfmiop writes quantized KFZW and shared-axis KFZW2 without boost advance`(@TempDir dir: File) {
        assertTrue(me7Bin.isFile && me7Xdf.isFile, "Missing canonical ME7 5120+16bit fixtures")
        val tmpBin = copyToTemp(me7Bin, dir)
        val tmpXdf = copyToTemp(me7Xdf, dir)
        val draftBin = File(dir, "draft.bin")
        val eng = MxTAgentEngine(storeRoot = File(dir, "store"))
        try {
            val loaded = eng.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", tmpXdf.absolutePath)
                put("bin_path", tmpBin.absolutePath)
                put("platform", "ME7")
                put("hack_5120", true)
                put("create_draft", true)
                put("draft_path", draftBin.absolutePath)
            })
            assertTrue(loaded["ok"]!!.jsonPrimitive.boolean, "load failed: $loaded")

            val baseKfzw = eng.findMap("KFZW")!!.second
            val baseKfzw2 = eng.findMap("KFZW2")!!.second
            val baseX = baseKfzw.xAxis.copyOf()
            val baseZ = Array(baseKfzw.zAxis.size) { r -> baseKfzw.zAxis[r].copyOf() }
            val baseZ2 = Array(baseKfzw2.zAxis.size) { r -> baseKfzw2.zAxis[r].copyOf() }

            // Stage & write 11-column KFMIOP rescale to ~258.24% load
            val iopRes = eng.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "kfmiop")
                put("target_map_mbar", 3200.0)
                put("target_boost_mbar", 2650.0)
                put("apply_to_draft", true)
            })
            assertTrue(iopRes["ok"]!!.jsonPrimitive.boolean, "kfmiop failed: $iopRes")
            val iopTopLoad = iopRes["rescaled_load_axis"]!!.jsonArray.last().jsonPrimitive.double
            assertTrue(iopTopLoad > 240.0, "Expected rescaled KFMIOP top load > 240%, got $iopTopLoad")

            // Sync 12-col KFZW from 11-col KFMIOP and ACTUALLY write to draft BIN (including shared-axis KFZW2)
            val zwRes = eng.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "kfzw")
                put("sync_x_from_kfmiop", true)
                put("apply_to_draft", true)
            })
            assertTrue(zwRes["ok"]!!.jsonPrimitive.boolean, "kfzw failed: $zwRes")
            assertTrue(zwRes["write_result"]!!.jsonObject["written"]!!.jsonPrimitive.boolean, "kfzw write_result: $zwRes")
            val zwX = zwRes["x_axis"]!!.jsonArray.map { it.jsonPrimitive.double }.toTypedArray()
            assertEquals(12, zwX.size, "ME7 KFZW must keep 12 load columns")
            assertEquals(iopTopLoad, zwX.last(), 0.25, "12-col KFZW top load must sync to 11-col KFMIOP top load")

            // Re-parse the written draft BIN from disk to verify BinWriter quantization AND shared-axis KFZW2!
            val defs = FileInputStream(tmpXdf).use { XdfParser.parseToList(it).second }
            val writtenMaps = FileInputStream(draftBin).use { BinParser.parseToList(it, defs) }
            val writtenKfzw = writtenMaps.first { it.first.tableName == "KFZW" }.second
            val writtenKfzw2 = writtenMaps.first { it.first.tableName == "KFZW2" }.second

            for (r in writtenKfzw.zAxis.indices) {
                var load = 80.0
                while (load <= writtenKfzw.xAxis.last() + 1e-6) {
                    val baseVal = interp1d(baseX, baseZ[r], load)
                    val newVal = interp1d(writtenKfzw.xAxis, writtenKfzw.zAxis[r], load)
                    assertTrue(
                        newVal <= baseVal + 0.05,
                        "Disk KFZW row $r @ load=$load%: written ($newVal°) must not advance over base ($baseVal°)"
                    )
                    val baseVal2 = interp1d(baseX, baseZ2[r], load)
                    val newVal2 = interp1d(writtenKfzw2.xAxis, writtenKfzw2.zAxis[r], load)
                    assertTrue(
                        newVal2 <= baseVal2 + 0.05,
                        "Disk KFZW2 row $r @ load=$load%: written ($newVal2°) must not advance over base ($baseVal2°)"
                    )
                    load += 2.0
                }
            }

            // Kill trivial "-13.5° everywhere" mutant: cruise columns (< 65%) and mid-boost timing stay realistic
            assertEquals(baseZ[10][0], writtenKfzw.zAxis[10][0], 0.05, "Low-load cruise col 0 must stay untouched")
            assertTrue(
                interp1d(writtenKfzw.xAxis, writtenKfzw.zAxis[12], 120.0) > 5.0,
                "5000 RPM @ 120% load timing must stay realistic (> 5°), not collapsed to floor"
            )

            // Direct rescale on KFZW2 (stock row 0 ends at -17.25°/-18.0° < -13.5°) must never raise cells up to -13.5°
            val zw2DirectRes = eng.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "kfzw")
                put("map_name", "KFZW2")
                put("target_max_load", 250.0)
                put("apply_to_draft", true)
            })
            assertTrue(zw2DirectRes["ok"]!!.jsonPrimitive.boolean, "Direct KFZW2 rescale failed: $zw2DirectRes")
            val writtenAfterZw2 = FileInputStream(draftBin).use { BinParser.parseToList(it, defs) }
            val writtenZw2Direct = writtenAfterZw2.first { it.first.tableName == "KFZW2" }.second
            assertTrue(
                writtenZw2Direct.zAxis[0].last() <= -17.25 + 1e-6,
                "Stock KFZW2 row 0 (-17.25°/-18.0°) must never be raised up to -13.5°, got ${writtenZw2Direct.zAxis[0].last()}"
            )
        } finally {
            eng.close()
        }
    }

    @Test
    fun `MCP calcKfzw snaps 8-bit RPM axis before clamping and preserves 16-bit KFZW2 on dual-axis XDF with diff_draft axis_changed`(@TempDir dir: File) {
        assertTrue(me7Bin.isFile && me7Xdf.isFile, "Missing canonical ME7 fixtures")
        assertTrue(dualAxisBin.isFile && dualAxisXdf.isFile, "Missing dual-axis ME7 example fixtures")

        // Part A: 8-bit 40-RPM axis truncation guard on 551M (target_max_load=250, target_max_rpm=7200)
        val tmpBin = copyToTemp(me7Bin, dir, "rpm_base.bin")
        val tmpXdf = copyToTemp(me7Xdf, dir, "rpm_def.xdf")
        val rpmDraft = File(dir, "rpm_draft.bin")
        val eng1 = MxTAgentEngine(storeRoot = File(dir, "store1"))
        try {
            assertTrue(eng1.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", tmpXdf.absolutePath)
                put("bin_path", tmpBin.absolutePath)
                put("platform", "ME7")
                put("hack_5120", true)
                put("create_draft", true)
                put("draft_path", rpmDraft.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)

            val baseKfzw = eng1.findMap("KFZW")!!.second
            val baseKfzw2 = eng1.findMap("KFZW2")!!.second
            val res = eng1.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "kfzw")
                put("target_max_load", 250.0)
                put("target_max_rpm", 7200.0)
                put("apply_to_draft", true)
            })
            assertTrue(res["ok"]!!.jsonPrimitive.boolean, "calcKfzw with target_max_rpm failed: $res")

            val defs = FileInputStream(tmpXdf).use { XdfParser.parseToList(it).second }
            val writtenMaps = FileInputStream(rpmDraft).use { BinParser.parseToList(it, defs) }
            val wKfzw = writtenMaps.first { it.first.tableName == "KFZW" }.second
            val wKfzw2 = writtenMaps.first { it.first.tableName == "KFZW2" }.second

            fun checkExactWrittenRows(label: String, base: Map3d, written: Map3d) {
                for (r in written.yAxis.indices) {
                    val rpm = written.yAxis[r]
                    var load = 80.0
                    while (load <= written.xAxis.last() + 1e-6) {
                        val baseVal = base.lookup(load.coerceAtMost(base.xAxis.last()), rpm)
                        val newVal = interp1d(written.xAxis, written.zAxis[r], load)
                        assertTrue(
                            newVal <= baseVal + 0.05,
                            "$label row $r (rpm=$rpm) @ load=$load%: written ($newVal°) must not advance over base ($baseVal°)"
                        )
                        load += 5.0
                    }
                }
            }
            checkExactWrittenRows("KFZW", baseKfzw, wKfzw)
            checkExactWrittenRows("KFZW2", baseKfzw2, wKfzw2)
        } finally {
            eng1.close()
        }

        // Part B: Dual 8-bit/16-bit XDF — sibling orig lookup must match exact TableDefinition (0x10032, not 0x100FF)
        // and diff_draft must report axis_changed=true with zero duplicate storage addresses.
        val dBin = copyToTemp(dualAxisBin, dir, "dual_base.bin")
        val dXdf = copyToTemp(dualAxisXdf, dir, "dual_def.xdf")
        val dDraft = File(dir, "dual_draft.bin")
        val eng2 = MxTAgentEngine(storeRoot = File(dir, "store2"))
        try {
            assertTrue(eng2.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", dXdf.absolutePath)
                put("bin_path", dBin.absolutePath)
                put("platform", "ME7")
                put("create_draft", true)
                put("draft_path", dDraft.absolutePath)
            })["ok"]!!.jsonPrimitive.boolean)

            // First rescale 16-bit KFZW to 240%, then rescale again to 260%
            assertTrue(eng2.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "kfzw")
                put("map_name", "Ignition angle map, 16 bit load")
                put("target_max_load", 240.0)
                put("apply_to_draft", true)
            })["ok"]!!.jsonPrimitive.boolean)

            val r260 = eng2.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "kfzw")
                put("map_name", "Ignition angle map, 16 bit load")
                put("target_max_load", 260.0)
                put("apply_to_draft", true)
            })
            assertTrue(r260["ok"]!!.jsonPrimitive.boolean, "Second 16-bit KFZW rescale failed: $r260")

            val dDefs = FileInputStream(dXdf).use { XdfParser.parseToList(it).second }
            val dWritten = FileInputStream(dDraft).use { BinParser.parseToList(it, dDefs) }
            val kfzw2_16 = dWritten.first { (def, _) ->
                def.tableName == "KFZW2" && def.xAxis?.address == 0x10032
            }.second
            // Previously Bug #1 grabbed 8-bit KFZW2 (191% axis) as orig and collapsed row 15 col 7 from +20.25° to -1.5°!
            assertTrue(
                kfzw2_16.zAxis[15][7] > 10.0,
                "16-bit KFZW2 row 15 col 7 must stay > +10° (not collapsed to -1.5° by 8-bit orig mismatch), got ${kfzw2_16.zAxis[15][7]}"
            )

            // diff_draft on dual-axis XDF must dedupe 8-bit/16-bit KFZW & KFZW2 AND report axis_changed=true!
            val diff = eng2.callTool("mxt_project", buildJsonObject { put("action", "diff_draft") })
            assertTrue(diff["ok"]!!.jsonPrimitive.boolean, "diff_draft failed: $diff")
            val changes = diff["map_changes"]!!.jsonArray.map { it.jsonObject }
            val addrs = changes.map { it["address_hex"]!!.jsonPrimitive.content }
            assertEquals(addrs.distinct().size, addrs.size, "Dual-axis diff_draft must not duplicate addresses: $addrs")
            val kfzwDiff = changes.first { it["address_hex"]!!.jsonPrimitive.content.equals("0x11c72", ignoreCase = true) }
            val kfzw2Diff = changes.first { it["address_hex"]!!.jsonPrimitive.content.equals("0x11d32", ignoreCase = true) }
            assertTrue(kfzwDiff["axis_changed"]!!.jsonPrimitive.boolean, "16-bit KFZW diff must report axis_changed=true: $kfzwDiff")
            assertTrue(kfzw2Diff["axis_changed"]!!.jsonPrimitive.boolean, "16-bit KFZW2 diff must report axis_changed=true: $kfzw2Diff")
        } finally {
            eng2.close()
        }
    }

    @Test
    fun `MCP calcKfzw clamps MED17 boundary chords just below 80pct load without creating timing craters`(@TempDir dir: File) {
        // Self-contained MED17 16-col KFZW geometry matching real 404E rescale to target_max_load=357%:
        // RescaleAxis stretches oldX[5]=66.8% -> newX[5]=79.42% (just below minLoadPct=80.0%)
        // and oldX[6]=89.1% -> newX[6]=107.15%, straddling the steep concave knee at 80%..107%.
        val oldX = arrayOf(
            15.0, 22.0, 30.0, 40.0, 52.0, 66.8, 80.0, 89.1,
            112.0, 136.0, 160.0, 185.0, 210.0, 235.0, 260.0, 290.0
        )
        val oldY = arrayOf(1000.0, 1500.0, 1750.0, 3000.0, 5000.0)
        val concaveRow = arrayOf(
            30.0, 28.5, 26.25, 24.0, 21.0, 16.5, 11.25, 10.5,
            6.75, 5.25, 4.5, 3.75, 3.0, 2.25, 1.5, 0.75
        )
        val baseZ = Array(oldY.size) { concaveRow.copyOf() }
        val baseMap = Map3d(oldX, oldY, baseZ)
        val kfzwDef = data.parser.xdf.TableDefinition(
            tableName = "Ignition GDI ex cam control/std valve lift (MAIN) Gasoline 0",
            tableDescription = "IgCtl_agGDIout_GM_0_ Gasoline 0 rlzwgru_w(%) vs nmot_w(1/min) = Grad KW",
            xAxis = data.parser.xdf.AxisDefinition("x", 0, 0x1000, oldX.size, 16, 1, oldX.size, "%", "0.0234375 * X", "X", emptyList()),
            yAxis = data.parser.xdf.AxisDefinition("y", 0, 0x1100, oldY.size, 16, oldY.size, 1, "1/min", "0.25 * X", "X", emptyList()),
            zAxis = data.parser.xdf.AxisDefinition("z", 1, 0x2000, oldX.size * oldY.size, 8, oldY.size, oldX.size, "Grad KW", "0.75 * X", "X", emptyList())
        )

        val eng = MxTAgentEngine(storeRoot = File(dir, "store"))
        try {
            eng.platform = data.model.EcuPlatform.MED17
            eng.tableDefs = listOf(kfzwDef)
            eng.mapList = listOf(kfzwDef to baseMap)

            val zwRes = eng.callTool("mxt_calibrate_med17", buildJsonObject {
                put("calculator", "kfzw")
                put("map_name", kfzwDef.tableName)
                put("target_max_load", 357.0)
            })
            assertTrue(zwRes["ok"]!!.jsonPrimitive.boolean, "MED17 kfzw failed: $zwRes")

            val staged = eng.pendingProposals["KFZW"]!!.second
            assertTrue(staged.xAxis[5] in 79.0..79.9, "Expected boundary col 5 just below 80%, got ${staged.xAxis[5]}")
            assertTrue(staged.xAxis[6] > 90.0, "Expected col 6 in boost, got ${staged.xAxis[6]}")

            for (r in staged.zAxis.indices) {
                var load = 80.0
                while (load <= staged.xAxis.last() + 1e-6) {
                    val baseVal = interp1d(oldX, baseZ[r], load)
                    val newVal = interp1d(staged.xAxis, staged.zAxis[r], load)
                    assertTrue(
                        newVal <= baseVal + 0.05,
                        "MED17 row $r @ load=$load%: staged ($newVal°) must not advance over base ($baseVal°)"
                    )
                    load += 2.0
                }
            }
            // Boundary breakpoint at 79.42% must NOT carve a severe inverted crater at col 6 (next boost col)
            assertTrue(
                staged.zAxis[1][6] >= staged.zAxis[1][7] - 0.75,
                "Row 1 (1500 RPM) col 6 (${staged.zAxis[1][6]}°) must not crater below col 7 (${staged.zAxis[1][7]}°)"
            )
            // Low-load cruise columns strictly below the boundary segment match pure Kfzw.generateKfzw untouched
            assertEquals(30.0, staged.zAxis[1][0], 1e-6, "Cruise col 0 (15%) must remain unchanged")
            assertEquals(
                interp1d(oldX, baseZ[1], staged.xAxis[4]),
                staged.zAxis[1][4],
                1e-6,
                "Part-load col 4 (${staged.xAxis[4]}%) must stay untouched by boost clamping"
            )
        } finally {
            eng.close()
        }
    }
}

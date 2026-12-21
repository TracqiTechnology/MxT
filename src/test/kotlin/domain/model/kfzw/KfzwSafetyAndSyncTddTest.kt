package domain.model.kfzw

import agent.MxTAgentEngine
import domain.math.map.Map3d
import domain.model.simulator.plant.EngineLogSample
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class KfzwSafetyAndSyncTddTest {

    private val me7Bin = File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.bin")
    private val me7Xdf = File("binaries/me7/8D0907551M-0002-5120-16bit-kfzw.xdf")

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
        // Knock at 161.7% and 194.6% pulls timing down to 3.0° / 1.5°; unlogged 226.4% and 258.2%
        // started at 10.5° and must NEVER remain more advanced than the knocked 194.6% column.
        val loadAxis = arrayOf(9.75, 21.0, 33.4, 49.8, 65.2, 81.6, 98.0, 129.9, 161.7, 194.6, 226.4, 258.2)
        val rpmAxis = arrayOf(2000.0, 5000.0, 6000.0)
        val z = arrayOf(
            arrayOf(30.0, 28.0, 25.0, 22.0, 19.0, 16.0, 13.5, 11.25, 9.0, 7.5, 7.5, 7.5),
            arrayOf(41.25, 39.75, 36.0, 31.5, 23.25, 18.75, 15.0, 11.25, 10.5, 10.5, 10.5, 10.5),
            arrayOf(41.25, 39.75, 37.5, 32.25, 28.5, 22.5, 18.75, 16.5, 12.0, 12.0, 12.0, 12.0)
        )
        val kfzw = Map3d(loadAxis, rpmAxis, z)

        val samples = listOf(
            EngineLogSample(timeSec = 0.0, rpm = 5020.0, throttlePct = 100.0, actualLoadPct = 162.0, maxKnockRetardDeg = 7.5, timingDeg = 3.0),
            EngineLogSample(timeSec = 0.1, rpm = 5040.0, throttlePct = 100.0, actualLoadPct = 195.0, maxKnockRetardDeg = 9.0, timingDeg = 1.5)
        )
        val overlay = KfzwKnockOverlay.analyzeSamples(samples, kfzw, safetyMarginFactor = 1.0)
        val updated = KfzwKnockOverlay.applySafeKnockRetard(kfzw, overlay)

        // Pulled cells
        assertEquals(3.0, updated.zAxis[1][8], 1e-6, "5000 RPM @ 161.7% should pull by 7.5° to 3.0°")
        assertEquals(1.5, updated.zAxis[1][9], 1e-6, "5000 RPM @ 194.6% should pull by 9.0° to 1.5°")
        // Unlogged higher-load boost columns must NOT jump back up to 10.5°!
        assertTrue(updated.zAxis[1][10] <= 1.5 + 1e-6, "Unlogged 226.4% cell must be <= 1.5°, got ${updated.zAxis[1][10]}")
        assertTrue(updated.zAxis[1][11] <= updated.zAxis[1][10] + 1e-6, "Unlogged 258.2% cell must stay monotonic, got ${updated.zAxis[1][11]}")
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
            arrayOf(9.75, 11.25, 11.25)
        )
        val kfzw = Map3d(rpmAxis, loadAxis, z)
        val samples = listOf(
            EngineLogSample(timeSec = 0.0, rpm = 4510.0, throttlePct = 100.0, actualLoadPct = 161.0, maxKnockRetardDeg = 6.75, timingDeg = 4.5)
        )
        val overlay = KfzwKnockOverlay.analyzeSamples(samples, kfzw, safetyMarginFactor = 1.0)
        val updated = KfzwKnockOverlay.applySafeKnockRetard(kfzw, overlay)

        assertEquals(4.5, updated.zAxis[2][1], 1e-6, "4500 RPM @ 160% should pull to 4.5°")
        assertTrue(updated.zAxis[3][1] <= 4.5 + 1e-6, "4500 RPM @ 220% must be <= 4.5°, got ${updated.zAxis[3][1]}")
        assertTrue(updated.zAxis[4][1] <= 4.5 + 1e-6, "4500 RPM @ 260% must be <= 4.5°, got ${updated.zAxis[4][1]}")
        assertEquals(11.25, updated.zAxis[4][2], 1e-6, "Clean 6000 RPM column must remain unchanged")
    }

    @Test
    fun `MCP calcKfzw sync_x_from_kfmiop rescales 12-col ME7 KFZW from 11-col KFMIOP without advancing boost chords`(@TempDir dir: File) {
        assertTrue(me7Bin.isFile && me7Xdf.isFile, "Missing canonical ME7 5120+16bit fixtures")
        val eng = MxTAgentEngine(storeRoot = dir)
        try {
            val loaded = eng.callTool("mxt_load_ecu", buildJsonObject {
                put("definition_path", me7Xdf.absolutePath)
                put("bin_path", me7Bin.absolutePath)
                put("platform", "ME7")
                put("hack_5120", true)
            })
            assertTrue(loaded["ok"]!!.jsonPrimitive.boolean, "load failed: $loaded")

            val baseKfzw = eng.findMap("KFZW")!!.second
            val baseX = baseKfzw.xAxis.copyOf()
            val baseZ = Array(baseKfzw.zAxis.size) { r -> baseKfzw.zAxis[r].copyOf() }

            // Stage 11-column KFMIOP rescale to ~258.24% load
            val iopRes = eng.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "kfmiop")
                put("target_map_mbar", 3200.0)
                put("target_boost_mbar", 2650.0)
                put("dry_run", true)
            })
            assertTrue(iopRes["ok"]!!.jsonPrimitive.boolean, "kfmiop failed: $iopRes")
            val iopTopLoad = iopRes["rescaled_load_axis"]!!.jsonArray.last().jsonPrimitive.double
            assertTrue(iopTopLoad > 240.0, "Expected rescaled KFMIOP top load > 240%, got $iopTopLoad")

            // Now sync 12-col KFZW from 11-col pending KFMIOP
            val zwRes = eng.callTool("mxt_calibrate_me7", buildJsonObject {
                put("calculator", "kfzw")
                put("sync_x_from_kfmiop", true)
                put("dry_run", true)
                put("include_map", true)
            })
            assertTrue(zwRes["ok"]!!.jsonPrimitive.boolean, "kfzw failed: $zwRes")
            val zwX = zwRes["x_axis"]!!.jsonArray.map { it.jsonPrimitive.double }.toTypedArray()
            assertEquals(12, zwX.size, "ME7 KFZW must keep 12 load columns")
            assertEquals(iopTopLoad, zwX.last(), 0.25, "12-col KFZW top load must sync to 11-col KFMIOP top load")

            // Verify continuous interpolated KFZW curve NEVER advances over base R0 KFZW anywhere in 80%..258% load
            // (specifically catching the concave 3000 RPM chord between 98% and 130% that caused 46 high-knock steps!)
            val staged = eng.pendingProposals["KFZW"]!!.second
            for (r in staged.zAxis.indices) {
                var load = 80.0
                while (load <= staged.xAxis.last() + 1e-6) {
                    val baseVal = interp1d(baseX, baseZ[r], load)
                    val newVal = interp1d(staged.xAxis, staged.zAxis[r], load)
                    assertTrue(
                        newVal <= baseVal + 0.05,
                        "Row $r @ load=$load%: rescaled KFZW ($newVal°) must not advance over base ($baseVal°)"
                    )
                    load += 2.0
                }
            }
        } finally {
            eng.close()
        }
    }
}

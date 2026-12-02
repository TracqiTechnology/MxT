package domain.model.kfmirl

import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import domain.math.map.Map3d
import java.io.File
import java.io.FileInputStream
import support.PrivateTestData
import support.RequiresPrivateTestData
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Oracle tests against stock Bosch data.
 *
 * Bug: KFMIRL was computed as a cubic, index-paired, clamped inverse of KFMIOP
 * (domain.math.Inverse). ECU stock data is a LINEAR, rpm-paired inverse that
 * preserves KFMIRL wherever KFMIOP has no data (torque above the row's KFMIOP
 * max; rpm rows outside KFMIOP's span). The old code was off by up to 1.6 points
 * in range (cubic), +0.26..+7 past each row's top torque (clamp to the load-axis
 * top instead of Bosch's preserved values), and +5..16 on 551M's 7000 rpm row
 * (index pairing against KFMIOP's 6520 row).
 *
 * Expected values are decoded straight from the stock BIN bytes (Bosch data),
 * never from running MxT's own inverse.
 */
class KfmirlInverseOracleTest {

    private fun parse(xdfFile: File, binFile: File): List<Pair<TableDefinition, Map3d>> {
        assertTrue(xdfFile.exists(), "XDF not found: ${xdfFile.absolutePath}")
        assertTrue(binFile.exists(), "BIN not found: ${binFile.absolutePath}")
        val (_, defs) = XdfParser.parseToList(FileInputStream(xdfFile))
        return BinParser.parseToList(FileInputStream(binFile), defs)
    }

    private fun repoFile(path: String): File = File(System.getProperty("user.dir"), path)

    private fun map(maps: List<Pair<TableDefinition, Map3d>>, title: String): Map3d {
        val m = maps.find { it.first.tableName == title }?.second
        assertNotNull(m, "Map '$title' not found")
        return m
    }

    @Test
    fun `551M - inverting stock KFMIOP reproduces stock KFMIRL within 0,05 load everywhere`() {
        val maps = parse(
            repoFile("example/me7/xdf/8D0907551M-20190711.xdf"),
            repoFile("example/me7/bin/8D0907551M-0002.bin")
        )
        val kfmiop = map(maps, "KFMIOP")
        val kfmirl = map(maps, "KFMIRL")

        val result = KfmirlInverse.calculate(kfmiop, kfmirl)

        // No excluded cells: column 0, the 7000 rpm row and past-top cells are
        // preserved from stock, so they match exactly; in-range cells match the
        // linear inverse to +-0.0125 (measured worst cell (1240 rpm, 40.0 %)).
        for (r in kfmirl.zAxis.indices) {
            for (c in kfmirl.zAxis[r].indices) {
                val diff = abs(result.zAxis[r][c] - kfmirl.zAxis[r][c])
                assertTrue(
                    diff <= 0.05,
                    "551M (${kfmirl.yAxis[r]} rpm, ${kfmirl.xAxis[c]} %): got ${result.zAxis[r][c]}, stock ${kfmirl.zAxis[r][c]}, diff $diff"
                )
            }
        }

        // Spot cells (stock bytes: raw u16 LE * 0.023438):
        // (440 rpm, 60.01 %) raw 8149 -> 190.996..., past the row's KFMIOP max
        // torque 55.76 -> preserved, NOT the clamped load-axis top 191.25.
        assertEquals(kfmirl.zAxis[0][7], result.zAxis[0][7], 1e-9)
        assertTrue(abs(result.zAxis[0][7] - 190.996) < 0.05, "past-top (440, 60%) should be ~190.99, got ${result.zAxis[0][7]}")
        // (1000 rpm, 70.01 %) = hand-shaped Bosch ramp cell 184.88 -> preserved.
        assertTrue(abs(result.zAxis[2][8] - 184.88) < 0.05, "past-top (1000, 70%) should be ~184.88, got ${result.zAxis[2][8]}")
        // 7000 rpm row is outside KFMIOP's span (ends 6520) -> whole row preserved.
        // (7000 rpm, 20 %) stock = 30.38.
        assertEquals(kfmirl.zAxis[15][3], result.zAxis[15][3], 1e-9)
        assertTrue(abs(result.zAxis[15][3] - 30.38) < 0.05, "(7000, 20%) should be ~30.38, got ${result.zAxis[15][3]}")
    }

    @Test
    @RequiresPrivateTestData
    fun `404E - inverting stock KFMIOP reproduces stock KFMIRL`() {
        val maps = parse(
            PrivateTestData.file("example/med17/404E/404E_normal.xdf"),
            PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")
        )
        val kfmiop = map(maps, "Opt eng tq")
        val kfmirl = map(maps, "Tgt filling")

        val result = KfmirlInverse.calculate(kfmiop, kfmirl)

        // Tolerance derivation: Bosch bedated both 404E maps from a finer-grained
        // torque model, so a cell-exact linear reproduction is impossible. Measured
        // against stock bytes: worst in-range cell (1750 rpm, 80.0 %) differs by
        // 3.12 % load; mean |diff| over the 153 in-range cells is 0.46. Hence
        // +-3.5 per cell plus a mean guard of 0.6 (catches a wrong algorithm that
        // would hide inside the loose per-cell bound). Past-top and column-0 cells
        // are preserved, therefore exact.
        var sum = 0.0
        var count = 0
        for (r in kfmirl.zAxis.indices) {
            val rpm = kfmirl.yAxis[r]
            val iopRow = kfmiop.yAxis.indexOfFirst { it == rpm }
            val maxTorque = if (iopRow >= 0) kfmiop.zAxis[iopRow].max() else Double.MAX_VALUE
            for (c in kfmirl.zAxis[r].indices) {
                val t = kfmirl.xAxis[c]
                val diff = abs(result.zAxis[r][c] - kfmirl.zAxis[r][c])
                if (c == 0 || t > maxTorque) {
                    assertEquals(
                        kfmirl.zAxis[r][c], result.zAxis[r][c], 1e-9,
                        "404E preserved cell ($rpm rpm, $t %) must equal stock"
                    )
                } else {
                    sum += diff; count++
                    assertTrue(
                        diff <= 3.5,
                        "404E ($rpm rpm, $t %): got ${result.zAxis[r][c]}, stock ${kfmirl.zAxis[r][c]}, diff $diff"
                    )
                }
            }
        }
        assertTrue(count > 100, "expected >100 in-range cells, got $count")
        assertTrue(sum / count <= 0.6, "404E mean in-range |diff| ${sum / count} > 0.6")

        // Spot past-top cells, row 750 rpm (KFMIOP max torque there 68.379 at
        // load 259.992): stock KFMIRL keeps RISING past KFMIOP's 260 % top —
        // raw 12949/14989/17468 * 0.0234375. Old code clamped these to 259.99.
        assertEquals(303.492188, result.zAxis[0][9], 1e-4, "(750, 80%)")
        assertEquals(351.304688, result.zAxis[0][10], 1e-4, "(750, 90%)")
        assertEquals(409.40625, result.zAxis[0][13], 1e-4, "(750, 100%)")
    }

    @Test
    fun `rpm interpolation between KFMIOP rows and preservation outside the span`() {
        // Synthetic: KFMIOP rows 2000 -> torques [10,20], 3000 -> [20,40] over
        // loads [50,150]. A KFMIRL row at 2500 sees the interpolated torque row
        // [15,30]; by hand f(20) = 50 + (20-15)/(30-15)*100 = 83.33.
        val kfmiop = Map3d(
            arrayOf(50.0, 150.0),
            arrayOf(2000.0, 3000.0),
            arrayOf(arrayOf(10.0, 20.0), arrayOf(20.0, 40.0))
        )
        val base = Map3d(
            arrayOf(0.0, 20.0),
            arrayOf(1500.0, 2500.0, 3500.0),
            arrayOf(arrayOf(1.0, 2.0), arrayOf(3.0, 4.0), arrayOf(5.0, 6.0))
        )
        val result = KfmirlInverse.calculate(kfmiop, base)

        assertEquals(83.33, result.zAxis[1][1], 0.01, "rpm-interpolated inverse at 2500 rpm")
        // Rows outside [2000, 3000] keep the base row.
        assertEquals(1.0, result.zAxis[0][0], 1e-9)
        assertEquals(2.0, result.zAxis[0][1], 1e-9)
        assertEquals(5.0, result.zAxis[2][0], 1e-9)
        assertEquals(6.0, result.zAxis[2][1], 1e-9)
        // Column 0 preserved on the computed row too.
        assertEquals(3.0, result.zAxis[1][0], 1e-9)
    }

    @Test
    fun `tuned KFMIOP - preserved past-top cells are floored to the computed running max`() {
        // Tuned case: the user raises KFMIOP so the in-range inverse exceeds the
        // stock past-top cells. Those cells must not drop below the last in-range
        // value — each row stays monotonic non-decreasing in torque, and KFMIRL
        // never caps requested load below the tuned KFMIOP top (KFMIRL feeds
        // MDRLMX max filling, FR 1847936/1846455).
        val kfmiop = Map3d(
            arrayOf(50.0, 150.0, 250.0),           // load
            arrayOf(2000.0),                        // rpm
            arrayOf(arrayOf(10.0, 20.0, 30.0))      // torque (tuned up)
        )
        val base = Map3d(
            arrayOf(0.0, 15.0, 25.0, 40.0, 50.0),   // torque breakpoints
            arrayOf(2000.0),
            // Past-top cells (40, 50) hold stale stock loads BELOW the tuned inverse.
            arrayOf(arrayOf(5.0, 60.0, 100.0, 90.0, 80.0))
        )
        val result = KfmirlInverse.calculate(kfmiop, base)

        // Hand-derived: f(15) = 50 + (15-10)/10*100 = 100; f(25) = 150 + (25-20)/10*100 = 200.
        assertEquals(5.0, result.zAxis[0][0], 1e-9, "column 0 preserved")
        assertEquals(100.0, result.zAxis[0][1], 1e-9)
        assertEquals(200.0, result.zAxis[0][2], 1e-9)
        assertEquals(200.0, result.zAxis[0][3], 1e-9, "past-top floored to running max 200")
        assertEquals(200.0, result.zAxis[0][4], 1e-9, "past-top floored to running max 200")
        for (c in 1 until result.zAxis[0].size) {
            assertTrue(
                result.zAxis[0][c] >= result.zAxis[0][c - 1] || c == 1,
                "row must be monotonic non-decreasing at col $c"
            )
        }
    }

    @Test
    fun `tuned KFMIOP - past-top cells above the computed max stay preserved`() {
        // The floor is a floor, not a replacement: stock-style past-top cells that
        // already exceed every computed value (551M 190.99, 404E 409.4) are untouched.
        val kfmiop = Map3d(
            arrayOf(50.0, 150.0, 250.0),
            arrayOf(2000.0),
            arrayOf(arrayOf(10.0, 20.0, 30.0))
        )
        val base = Map3d(
            arrayOf(0.0, 15.0, 25.0, 40.0, 50.0),
            arrayOf(2000.0),
            arrayOf(arrayOf(5.0, 60.0, 100.0, 300.0, 400.0))
        )
        val result = KfmirlInverse.calculate(kfmiop, base)
        assertEquals(300.0, result.zAxis[0][3], 1e-9, "past-top above computed max preserved")
        assertEquals(400.0, result.zAxis[0][4], 1e-9, "past-top above computed max preserved")
    }

    @Test
    fun `computed loads are bounded to the encodable range 1535,98`() {
        // Inverse of torque 15 on segment (10 -> load 100, 20 -> load 10000)
        // would be 5050... use values that exceed 1535.98: here f(19) = 9010.
        val kfmiop = Map3d(
            arrayOf(100.0, 10000.0),
            arrayOf(2000.0),
            arrayOf(arrayOf(10.0, 20.0))
        )
        val base = Map3d(
            arrayOf(0.0, 19.0),
            arrayOf(2000.0),
            arrayOf(arrayOf(1.0, 2.0))
        )
        val result = KfmirlInverse.calculate(kfmiop, base)
        assertEquals(1535.98, result.zAxis[0][1], 1e-9, "load must clamp to the encodable max")
    }
}

package domain.model.ldrpid

import data.contract.Me7LogFileContract
import domain.math.map.Map3d
import kotlin.test.*

/**
 * Tests for [LdrpidCalculator] — feed-forward PID linearization for boost control.
 *
 * All tests use constructed log data so no external files are needed.
 */
class LdrpidCalculatorTest {

    // ── Axis definitions (4 RPM rows × 5 duty-cycle columns) ────────
    private val rpmAxis  = arrayOf(2000.0, 3000.0, 4000.0, 5000.0)
    private val dutyAxis = arrayOf(20.0, 40.0, 60.0, 80.0, 95.0)

    /** Skeleton KFLDRL map filled with placeholder duty-cycle values. */
    private fun buildKfldrlMap(): Map3d {
        val z = Array(rpmAxis.size) { Array(dutyAxis.size) { 0.0 } }
        return Map3d(dutyAxis, rpmAxis, z)
    }

    /** Skeleton KFLDIMX map (6 pressure columns × 4 RPM rows). */
    private fun buildKfldimxMap(): Map3d {
        val pressureAxis = arrayOf(200.0, 400.0, 600.0, 800.0, 1000.0, 1200.0)
        val z = Array(rpmAxis.size) { Array(pressureAxis.size) { 0.0 } }
        return Map3d(pressureAxis, rpmAxis, z)
    }

    /** Build a log-data map from parallel lists (one entry per log row). */
    private fun buildLogData(
        rpms: List<Double>,
        throttles: List<Double>,
        dutyCycles: List<Double>,
        baroPressures: List<Double>,
        boostPressures: List<Double>
    ): Map<Me7LogFileContract.Header, List<Double>> = mapOf(
        Me7LogFileContract.Header.RPM_COLUMN_HEADER            to rpms,
        Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER  to throttles,
        Me7LogFileContract.Header.WASTEGATE_DUTY_CYCLE_HEADER  to dutyCycles,
        Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER   to baroPressures,
        Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to boostPressures
    )

    // ── 1. Throttle filter ──────────────────────────────────────────

    @Test
    fun `calculateNonLinearTable filters rows with throttle below 80`() {
        // Two sub-80 rows should be ignored; two ≥80 rows contribute.
        val data = buildLogData(
            rpms           = listOf(3000.0, 3000.0, 3000.0, 3000.0),
            throttles      = listOf(50.0,   60.0,   80.0,   90.0),
            dutyCycles     = listOf(40.0,   40.0,   40.0,   40.0),
            baroPressures  = listOf(1013.0, 1013.0, 1013.0, 1013.0),
            boostPressures = listOf(1500.0, 1600.0, 1700.0, 1800.0)
        )

        val result = LdrpidCalculator.calculateNonLinearTable(data, buildKfldrlMap())

        // The two WOT rows have relative boost 687 and 787 mbar → average 737 mbar → 10.69 PSI
        // Verify the table isn't all zeros (i.e. the WOT rows were counted)
        val allZero = result.zAxis.all { row -> row.all { it == 0.0 } }
        assertFalse(allZero, "Table should contain non-zero values from WOT rows")
    }

    // ── 2. Binning by RPM and duty cycle ────────────────────────────

    @Test
    fun `calculateNonLinearTable bins boost by RPM and duty cycle`() {
        // Two WOT samples at same RPM+duty → averaged, then converted to PSI
        val data = buildLogData(
            rpms           = listOf(3000.0, 3000.0),
            throttles      = listOf(85.0,   90.0),
            dutyCycles     = listOf(60.0,   60.0),
            baroPressures  = listOf(1013.0, 1013.0),
            boostPressures = listOf(1513.0, 1713.0)     // relative: 500, 700
        )

        val kfldrl = buildKfldrlMap()
        val result = LdrpidCalculator.calculateNonLinearTable(data, kfldrl)

        // Average relative boost = 600 mbar → 600 * 0.0145038 = 8.70 PSI
        // The exact cell depends on Index.getInsertIndex; just verify a non-zero
        // value close to 8.70 PSI exists somewhere in the table.
        val flatValues = result.zAxis.flatMap { it.toList() }.filter { it > 1.0 }
        assertTrue(flatValues.isNotEmpty(),
            "Should have at least one cell with meaningful boost value")

        val expectedPsi = 600.0 * 0.0145038
        val closest = flatValues.minByOrNull { kotlin.math.abs(it - expectedPsi) }!!
        assertEquals(expectedPsi, closest, 2.0,
            "Averaged boost should be near ${expectedPsi} PSI")
    }

    // ── 3. Rows are sorted ascending ────────────────────────────────

    @Test
    fun `calculateNonLinearTable rows are sorted ascending`() {
        val data = buildLogData(
            rpms           = listOf(2000.0, 3000.0, 4000.0, 5000.0,
                                    2000.0, 3000.0, 4000.0, 5000.0),
            throttles      = listOf(85.0, 85.0, 85.0, 85.0,
                                    90.0, 90.0, 90.0, 90.0),
            dutyCycles     = listOf(40.0, 60.0, 80.0, 95.0,
                                    20.0, 40.0, 60.0, 80.0),
            baroPressures  = List(8) { 1013.0 },
            boostPressures = listOf(1200.0, 1400.0, 1600.0, 1800.0,
                                    1100.0, 1300.0, 1500.0, 1700.0)
        )

        val result = LdrpidCalculator.calculateNonLinearTable(data, buildKfldrlMap())

        for (row in result.zAxis) {
            val finite = row.filter { it.isFinite() }
            for (i in 1 until finite.size) {
                assertTrue(finite[i] >= finite[i - 1],
                    "Finite row values should be sorted ascending: ${row.contentToString()}")
            }
        }
    }

    // ── 4. Linear table interpolation ───────────────────────────────

    @Test
    fun `calculateLinearTable produces linear boost targets within each RPM row`() {
        // Build a non-linear table with known values
        val nonLinear = arrayOf(
            arrayOf(1.0, 2.0, 3.0, 4.0, 5.0),   // row 0 (min per column)
            arrayOf(2.0, 3.0, 4.0, 5.0, 6.0),
            arrayOf(5.0, 6.0, 7.0, 8.0, 9.0),
            arrayOf(10.0, 12.0, 14.0, 16.0, 18.0) // row 3 (max per column)
        )

        val kfldrl = buildKfldrlMap()
        val result = LdrpidCalculator.calculateLinearTable(nonLinear, kfldrl)

        // Each row spans its own observed boost range. This keeps RPM behavior
        // independent instead of using the first/last RPM rows for every row.
        for (row in nonLinear.indices) {
            assertEquals(nonLinear[row].first(), result.zAxis[row].first(), 0.01)
            assertEquals(nonLinear[row].last(), result.zAxis[row].last(), 0.01)
            // A straight line over duty (FR LDRPID, APP 1.): the same boost per % of duty on
            // every step of the axis 20 40 60 80 95, whose last step is 15 % rather than 20 %.
            val slope = (nonLinear[row].last() - nonLinear[row].first()) / (95.0 - 20.0)
            for (column in 1 until nonLinear[row].size) {
                val actual = result.zAxis[row][column] - result.zAxis[row][column - 1]
                assertEquals(slope * (dutyAxis[column] - dutyAxis[column - 1]), actual, 0.01,
                    "RPM row $row should rise linearly with duty")
            }
        }
    }

    // FR MED17 LDRPID 5.3.0, APP 1. (ME7 APP LDRPID the same): in pvd = f(ldtvm) a straight line is
    // laid through the 0 % and the last (95 %) measuring point, and its pressure is read at each
    // KFLDRL duty breakpoint. 404E_normal.xdf KFLDRL x axis, file 0x4EBD2, 10 words x 0.005:
    // 0 30 40 45 50 55 60 70 80 95 %. With 8 psi at 0 % and 27 psi at 95 % the line is
    // 8 + 19 * TV / 95 = 8 + TV / 5.
    @Test
    fun `calculateLinearTable reads the line at the KFLDRL duty breakpoints`() {
        val tv = arrayOf(0.0, 30.0, 40.0, 45.0, 50.0, 55.0, 60.0, 70.0, 80.0, 95.0)
        val measured = arrayOf(arrayOf(8.0, 15.0, 17.5, 19.0, 20.5, 21.5, 22.5, 24.0, 25.5, 27.0))
        val kfldrl = Map3d(tv, arrayOf(6000.0), arrayOf(Array(10) { 0.0 }))

        val line = LdrpidCalculator.calculateLinearTable(measured, kfldrl).zAxis[0]

        val expected = listOf(8.0, 14.0, 16.0, 17.0, 18.0, 19.0, 20.0, 22.0, 24.0, 27.0)
        expected.forEachIndexed { column, psi -> assertEquals(psi, line[column], 1e-9, "at ${tv[column]} % TV") }
    }

    // LDRPID writes a new KFLDIMX load axis, so a row it keeps from the BIN has to be read at the
    // new breakpoints the way the ECU looks the map up (linear between breakpoints). Stock 404E
    // (404E_normal.xdf): x file 0x4EBBC, words x 0.0390625 = 0 100 400 600 800 1000 1300 1600 hPa;
    // 2000 rpm row of z (file 0x4D3E2, row 3), words 0 6280 8094 9304 10514 11724 13538 15353
    // x 0.005 = 0 31.4 40.47 46.52 52.57 58.62 67.69 76.765 %.
    // The log has WOT samples at 5000 and 5500 rpm only, 520 .. 1380 hPa relative, so the new axis
    // is 500 .. 1400 hPa in 7 steps and 2000 rpm, below the measured range, keeps the BIN's row:
    // 500 hPa: 40.47 + 100/200 * 6.05 = 43.495
    // 628.571: 46.52 + 28.571/200 * 6.05 = 47.384286
    // 757.143: 46.52 + 157.143/200 * 6.05 = 51.273571
    // 885.714: 52.57 + 85.714/200 * 6.05 = 55.162857
    // 1014.286: 58.62 + 14.286/300 * 9.07 = 59.051905
    // 1142.857: 58.62 + 142.857/300 * 9.07 = 62.939048
    // 1271.429: 58.62 + 271.429/300 * 9.07 = 66.826190
    // 1400: 67.69 + 100/300 * 9.075 = 70.715
    @Test
    fun `a KFLDIMX row kept from the BIN is read at the new load axis`() {
        val tv = arrayOf(0.0, 30.0, 40.0, 45.0, 50.0, 55.0, 60.0, 70.0, 80.0, 95.0)
        val rpm = arrayOf(2000.0, 5000.0, 5500.0)
        val kfldrl = Map3d(tv, rpm, Array(3) { Array(10) { 50.0 } })
        val stockX = arrayOf(0.0, 100.0, 400.0, 600.0, 800.0, 1000.0, 1300.0, 1600.0)
        val stockRow = arrayOf(0.0, 31.4, 40.47, 46.52, 52.57, 58.62, 67.69, 76.765)
        val kfldimx = Map3d(stockX, rpm, Array(3) { stockRow.copyOf() })
        val log = buildLogData(
            rpms = listOf(5000.0, 5000.0, 5500.0, 5500.0),
            throttles = List(4) { 98.8 },
            dutyCycles = listOf(0.0, 95.0, 0.0, 95.0),
            baroPressures = List(4) { 1000.0 },
            boostPressures = listOf(1520.0, 2300.0, 1600.0, 2380.0)
        )

        val result = LdrpidCalculator.calculateWithCounts(log, kfldrl, kfldimx).kfldimx

        // Flat prefix ends at 0 hPa (col 1 differs from col 0), logs span 500..1400 hPa, 8 columns.
        // Anchors: 0, 500, 1400; greedy picks 100 (file bend), 600 (row 2 line start), 1300 (row 1 line end),
        // 520 (row 1 line start), 1380 (row 2 line end) -> [0, 100, 500, 520, 600, 1300, 1380, 1400].
        // 2000 rpm keeps the BIN's row read at each breakpoint:
        val axis = listOf(0.0, 100.0, 500.0, 520.0, 600.0, 1300.0, 1380.0, 1400.0)
        axis.forEachIndexed { column, hpa -> assertEquals(hpa, result.xAxis[column], 1e-2, "x[$column]") }
        val kept = listOf(0.0, 31.4, 43.495, 44.10, 46.52, 67.69, 70.11, 70.715)
        kept.forEachIndexed { column, duty ->
            assertEquals(duty, result.zAxis[0][column], 1e-3, "2000 rpm at ${axis[column]} hPa")
        }
    }

    // The ECU looks KFLDIMX up at the breakpoints stored in the BIN. On the 551M the axis word is
    // 0.039063 hPa per count (8D0907551M-20190711.xdf, 0x12B26) and a write drops the fraction:
    // anchors are 3200 (125.0016 hPa) and 12800 (500.0064 hPa), greedy picks row 0's line start at
    // 137.8952 hPa = word 3530, then halves (3530, 12800) -> 8165 and (3530, 8165) -> 5847.5 -> word
    // 5847 = 228.401361 hPa at column 2. The line from 137.8952 hPa (2 psi) at 0 % to 2068.428 hPa
    // (30 psi) at 95 % needs 95 * (228.401361 - 137.8952) / 1930.5328 = 4.453738 % there. The kept
    // row, read between words 5120 (15 %) and 7040 (30 %), is 15 + 15 * 727/1920 = 20.6796875 %.
    @Test
    fun `KFLDIMX values belong to the load breakpoints as the BIN stores them`() {
        val tv = arrayOf(0.0, 95.0)
        val rpm = arrayOf(3500.0, 4000.0)
        val kfldrl = Map3d(tv, rpm, Array(2) { arrayOf(0.0, 95.0) })
        val stockX = arrayOf(3200, 3840, 4480, 5120, 7040, 8960, 10880, 12800).map { it * 0.039063 }.toTypedArray()
        val stockRow = arrayOf(0.0, 5.0, 10.0, 15.0, 30.0, 45.0, 60.0, 75.0)
        val kfldimx = Map3d(stockX, rpm, Array(2) { stockRow.copyOf() })
        val curves = arrayOf(arrayOf(2.0, 30.0), arrayOf(0.0, 0.0))

        val result = LdrpidCalculator.calculateKfldimx(
            curves, curves, kfldrl, kfldimx, tv, rpm,
            storedLoad = { kotlin.math.floor(it / 0.039063 + 1e-6) * 0.039063 }
        )

        assertEquals(5847 * 0.039063, result.xAxis[2], 1e-9, "third load breakpoint")
        assertEquals(4.453738, result.zAxis[0][2], 1e-5, "computed row")
        assertEquals(20.6796875, result.zAxis[1][2], 1e-5, "row kept from the BIN")
    }

    // A KFLDRL row linearizes pvd = f(ldtvm) (FR LDRPID, APP 1.), which is only defined while boost
    // rises with duty. Closed-loop pulls often do not: the tuner's 404E logs read 1670 hPa at 80 % and
    // 1657 hPa at 95 % at 6000 rpm, and 1892 hPa at 45 % against 1591 hPa at 95 % at 5500 rpm.
    // Inverting such a row asks for the most duty at the least boost, so the row keeps the BIN's.
    private val tv404e = arrayOf(0.0, 30.0, 40.0, 45.0, 50.0, 55.0, 60.0, 70.0, 80.0, 95.0)
    private val stockX404e = arrayOf(0.0, 100.0, 400.0, 600.0, 800.0, 1000.0, 1300.0, 1600.0)
    private val stockImxRow = arrayOf(0.0, 31.4, 40.47, 46.52, 52.57, 58.62, 67.69, 76.765)

    private fun stockDrlRow(row: Int) = Array(tv404e.size) { 20.0 + row + it }

    private fun wotLog(vararg samples: Triple<Double, Double, Double>) = buildLogData(
        rpms = samples.map { it.first },
        throttles = List(samples.size) { 99.0 },
        dutyCycles = samples.map { it.second },
        baroPressures = List(samples.size) { 1000.0 },
        boostPressures = samples.map { 1000.0 + it.third }
    )

    @Test
    fun `a row whose boost falls as duty rises keeps the BIN rows`() {
        val rpm = arrayOf(5000.0, 5500.0, 6000.0, 6500.0)
        val kfldrl = Map3d(tv404e, rpm, Array(4) { stockDrlRow(it) })
        val kfldimx = Map3d(stockX404e, rpm, Array(4) { stockImxRow.copyOf() })
        val log = wotLog(
            Triple(5000.0, 45.0, 700.0), Triple(5000.0, 95.0, 1180.0),
            Triple(5500.0, 45.0, 1892.0), Triple(5500.0, 95.0, 1591.0),
            Triple(6000.0, 80.0, 1670.0), Triple(6000.0, 95.0, 1657.0),
            // one measured cell gives no curve either
            Triple(6500.0, 95.0, 1500.0)
        )

        val result = LdrpidCalculator.calculateWithCounts(log, kfldrl, kfldimx)

        for (row in 1..3) {
            assertContentEquals(stockDrlRow(row), result.kfldrl.zAxis[row], "KFLDRL ${rpm[row]} rpm")
        }
        // The rising 5000 rpm row is linearized over its logged span [45 % .. 95 %] and passes duty through outside.
        assertEquals(0.0, result.kfldrl.zAxis[0].first(), 1e-6)
        assertEquals(95.0, result.kfldrl.zAxis[0].last(), 1e-6)
        // Only that row sets the new KFLDIMX load axis (anchors 0, 700, 1200 hPa; 100 hPa placed for the kept rows' bend);
        // the kept rows' 1892 hPa must not stretch it to the 1600 hPa end of the BIN's axis.
        assertEquals(0.0, result.kfldimx.xAxis.first(), 1e-6)
        assertEquals(100.0, result.kfldimx.xAxis[1], 1e-6)
        assertTrue(result.kfldimx.xAxis.any { kotlin.math.abs(it - 700.0) < 1e-6 }, "700 hPa loggedLow anchor kept")
        assertEquals(1200.0, result.kfldimx.xAxis.last(), 1e-6)
        // 6000 rpm keeps the BIN's KFLDIMX row, read at 1200 hPa: 58.62 + 200/300 * 9.07 = 64.666667
        assertEquals(64.666667, result.kfldimx.zAxis[2].last(), 1e-6)
    }

    @Test
    fun `logs without a single rising row leave both maps as the BIN has them`() {
        val rpm = arrayOf(5500.0, 6000.0)
        val kfldrl = Map3d(tv404e, rpm, Array(2) { stockDrlRow(it) })
        val kfldimx = Map3d(stockX404e, rpm, Array(2) { stockImxRow.copyOf() })
        val log = wotLog(
            Triple(5500.0, 45.0, 1892.0), Triple(5500.0, 95.0, 1591.0),
            Triple(6000.0, 80.0, 1670.0), Triple(6000.0, 95.0, 1657.0)
        )

        val result = LdrpidCalculator.calculateWithCounts(log, kfldrl, kfldimx)

        for (row in 0..1) {
            assertContentEquals(stockDrlRow(row), result.kfldrl.zAxis[row], "KFLDRL ${rpm[row]} rpm")
            assertContentEquals(stockImxRow, result.kfldimx.zAxis[row], "KFLDIMX ${rpm[row]} rpm")
        }
        assertContentEquals(stockX404e, result.kfldimx.xAxis)
    }

    @Test
    fun `correcting an outlier makes its row linearizable and the filled cells follow`() {
        val rpm = arrayOf(5000.0, 5500.0)
        val kfldrl = Map3d(tv404e, rpm, Array(2) { stockDrlRow(it) })
        val kfldimx = Map3d(stockX404e, rpm, Array(2) { stockImxRow.copyOf() })
        val log = wotLog(
            Triple(5000.0, 45.0, 700.0), Triple(5000.0, 95.0, 1180.0),
            // the 70 % pull reads below the 45 % one
            Triple(5500.0, 45.0, 1000.0), Triple(5500.0, 70.0, 950.0), Triple(5500.0, 95.0, 1600.0)
        )
        val loaded = LdrpidCalculator.calculateWithCounts(log, kfldrl, kfldimx)
        assertEquals(LdrpidCalculator.RowOutcome.KEPT_NOT_RISING, loaded.rowOutcomes[1])
        assertContentEquals(stockDrlRow(1), loaded.kfldrl.zAxis[1])
        assertTrue(loaded.linearOutput.zAxis[1].all { it.isNaN() })

        // 1300 hPa = 1300 * 0.0145038 = 18.85494 psi in the 70 % column
        val edited = Array(2) { loaded.nonLinearOutput.zAxis[it].copyOf() }
        edited[1][7] = 18.85494
        val result = LdrpidCalculator.recompute(
            loaded.nonLinearOutput,
            Map3d(tv404e, rpm, edited),
            loaded.nonLinearSampleCounts,
            kfldrl,
            kfldimx
        )

        assertEquals(LdrpidCalculator.RowOutcome.COMPUTED, result.rowOutcomes[1])
        val shown = result.nonLinearOutput.zAxis[1]
        val finiteShown = shown.filter { it.isFinite() }
        for (column in 1 until finiteShown.size) {
            assertTrue(finiteShown[column] >= finiteShown[column - 1], "filled cells follow: ${shown.contentToString()}")
        }
        // The linear line runs from the lowest logged duty (45 % -> 1000 hPa) to the highest (95 % -> 1600 hPa);
        // columns outside [45 % .. 95 %] stay empty (NaN).
        val low = 1000.0 * 0.0145038
        val high = 1600.0 * 0.0145038
        for (column in tv404e.indices) {
            if (tv404e[column] < 45.0 || tv404e[column] > 95.0) {
                assertTrue(result.linearOutput.zAxis[1][column].isNaN(), "outside-span col $column is NaN")
            } else {
                val t = (tv404e[column] - 45.0) / (95.0 - 45.0)
                assertEquals(low + (high - low) * t, result.linearOutput.zAxis[1][column], 1e-9)
            }
        }
        assertEquals(0.0, result.kfldrl.zAxis[1].first(), 1e-6)
        assertEquals(95.0, result.kfldrl.zAxis[1].last(), 1e-6)
    }

    @Test
    fun `a row without data between two rising rows is interpolated, beside a falling one it is not`() {
        val rpm = arrayOf(3000.0, 3500.0, 4000.0, 4500.0, 5000.0)
        val kfldrl = Map3d(tv404e, rpm, Array(5) { stockDrlRow(it) })
        val kfldimx = Map3d(stockX404e, rpm, Array(5) { stockImxRow.copyOf() })
        val log = wotLog(
            Triple(3000.0, 45.0, 700.0), Triple(3000.0, 95.0, 1100.0),
            Triple(4000.0, 45.0, 900.0), Triple(4000.0, 95.0, 1300.0),
            Triple(5000.0, 45.0, 1500.0), Triple(5000.0, 95.0, 1400.0)
        )

        val result = LdrpidCalculator.calculateWithCounts(log, kfldrl, kfldimx)

        assertEquals(LdrpidCalculator.RowOutcome.INTERPOLATED, result.rowOutcomes[1])
        assertEquals(800.0 * 0.0145038, result.nonLinearOutput.zAxis[1][3], 1e-9)
        assertEquals(LdrpidCalculator.RowOutcome.KEPT_NO_DATA, result.rowOutcomes[3])
        assertContentEquals(stockDrlRow(3), result.kfldrl.zAxis[3])
        assertTrue(result.nonLinearOutput.zAxis[3].all { it.isNaN() })
    }

    // ── 5. Full pipeline returns all four maps ──────────────────────

    @Test
    fun `calculateLdrpid returns all four maps with correct axes`() {
        // Provide enough WOT data to produce non-trivial output
        val rpms           = mutableListOf<Double>()
        val throttles      = mutableListOf<Double>()
        val dutyCycles     = mutableListOf<Double>()
        val baroPressures  = mutableListOf<Double>()
        val boostPressures = mutableListOf<Double>()

        // Generate WOT rows across RPM / duty combinations
        for (rpm in listOf(2000.0, 3000.0, 4000.0, 5000.0)) {
            for (duty in listOf(20.0, 40.0, 60.0, 80.0, 95.0)) {
                rpms.add(rpm)
                throttles.add(85.0)
                dutyCycles.add(duty)
                baroPressures.add(1013.0)
                // Boost rises with both RPM and duty
                boostPressures.add(1013.0 + rpm * 0.05 + duty * 3.0)
            }
        }

        val data    = buildLogData(rpms, throttles, dutyCycles, baroPressures, boostPressures)
        val kfldrl  = buildKfldrlMap()
        val kfldimx = buildKfldimxMap()

        val result = LdrpidCalculator.calculateLdrpid(data, kfldrl, kfldimx)

        // Verify all four outputs are present and sized correctly
        assertEquals(rpmAxis.size, result.nonLinearOutput.yAxis.size,
            "Non-linear output should have ${rpmAxis.size} RPM rows")
        assertEquals(dutyAxis.size, result.nonLinearOutput.xAxis.size,
            "Non-linear output should have ${dutyAxis.size} duty columns")

        assertEquals(rpmAxis.size, result.linearOutput.yAxis.size,
            "Linear output should have ${rpmAxis.size} RPM rows")

        assertEquals(rpmAxis.size, result.kfldrl.yAxis.size,
            "KFLDRL should have ${rpmAxis.size} RPM rows")

        assertEquals(rpmAxis.size, result.kfldimx.yAxis.size,
            "KFLDIMX should have ${rpmAxis.size} RPM rows")
    }

    // ── 6. Boost values stay in correct duty-column positions ──────

    @Test
    fun `calculateNonLinearTable preserves boost at correct duty columns`() {
        // Bug: sort() was reordering boost values within each row, destroying
        // the mapping between duty-cycle columns and measured boost.
        // Seed two data points at known duty positions:
        //   duty=40% → boost=500 mbar relative → 7.25 PSI
        //   duty=80% → boost=1000 mbar relative → 14.50 PSI
        val data = buildLogData(
            rpms           = listOf(3000.0, 3000.0),
            throttles      = listOf(85.0, 90.0),
            dutyCycles     = listOf(40.0, 80.0),
            baroPressures  = listOf(1013.0, 1013.0),
            boostPressures = listOf(1513.0, 2013.0) // relative: 500, 1000
        )

        val result = LdrpidCalculator.calculateNonLinearTable(data, buildKfldrlMap())

        // duty=40 maps to column index 1, duty=80 maps to column index 3
        val dutyCol40 = 1  // dutyAxis=[20,40,60,80,95], index 1=40
        val dutyCol80 = 3  // index 3=80

        val row = result.zAxis[1] // RPM=3000 is index 1

        val expectedPsi40 = 500.0 * 0.0145038  // ~7.25
        val expectedPsi80 = 1000.0 * 0.0145038 // ~14.50

        // The boost at the 40% duty column should be close to 7.25 PSI
        assertEquals(expectedPsi40, row[dutyCol40], 1.0,
            "Boost at 40% duty column should be ~${expectedPsi40} PSI, got ${row[dutyCol40]}")
        // The boost at the 80% duty column should be close to 14.50 PSI
        assertEquals(expectedPsi80, row[dutyCol80], 1.0,
            "Boost at 80% duty column should be ~${expectedPsi80} PSI, got ${row[dutyCol80]}")
        // The 40% column should have LESS boost than the 80% column (physical constraint)
        assertTrue(row[dutyCol40] < row[dutyCol80],
            "40% duty should produce less boost than 80% duty")
    }

    // ── 7. KFLDRL does NOT echo the duty axis ──────────────────────

    @Test
    fun `KFLDRL output is not a simple echo of duty axis`() {
        // Bug: When nonLinear table was all ~0.12 due to sort pushing real data right,
        // KFLDRL just echoed the duty axis values [20, 40, 60, 80, 95] because
        // interpolating through near-identical x values maps 1:1 to the y axis.
        // Generate realistic WOT data at 2 RPM points with distinct boost levels
        val data = buildLogData(
            rpms           = listOf(3000.0, 3000.0, 3000.0, 5000.0, 5000.0, 5000.0),
            throttles      = listOf(85.0, 85.0, 85.0, 90.0, 90.0, 90.0),
            dutyCycles     = listOf(40.0, 60.0, 80.0, 40.0, 60.0, 80.0),
            baroPressures  = listOf(1013.0, 1013.0, 1013.0, 1013.0, 1013.0, 1013.0),
            boostPressures = listOf(1213.0, 1613.0, 1813.0, 1313.0, 1713.0, 2013.0)
        )

        val kfldrl = buildKfldrlMap()
        val result = LdrpidCalculator.calculateLdrpid(data, kfldrl, buildKfldimxMap())

        // Check RPM=3000 row (index 1). KFLDRL should NOT be [20, 40, 60, 80, 95]
        val kfldrlRow = result.kfldrl.zAxis[1]
        val isEchoingAxis = kfldrlRow.zip(dutyAxis).all { (v, d) ->
            kotlin.math.abs(v - d) < 1.0
        }
        assertFalse(isEchoingAxis,
            "KFLDRL row should NOT just echo the duty axis. Got: ${kfldrlRow.contentToString()}")
    }

    // ── 8. KFLDIMX values are spread across range ──────────────────

    @Test
    fun `KFLDIMX has varied values not all clamped to maximum`() {
        // Bug: When nonLinear was degenerate (~0.12 everywhere), linearBoostMax
        // was tiny (~10 mbar), kfldimxXAxis was all ~100, and interpolation
        // clamped every output to max duty (~95 or 100).
        val data = buildLogData(
            rpms           = listOf(3000.0, 3000.0, 5000.0, 5000.0),
            throttles      = listOf(85.0, 90.0, 85.0, 90.0),
            dutyCycles     = listOf(40.0, 80.0, 40.0, 80.0),
            baroPressures  = listOf(1013.0, 1013.0, 1013.0, 1013.0),
            boostPressures = listOf(1313.0, 1813.0, 1413.0, 2013.0)
        )

        val result = LdrpidCalculator.calculateLdrpid(data, buildKfldrlMap(), buildKfldimxMap())

        val kfldimxFlat = result.kfldimx.zAxis.flatMap { it.toList() }
        // Not all values should be the same (clamped to max)
        val distinctValues = kfldimxFlat.map { "%.1f".format(it) }.distinct()
        assertTrue(distinctValues.size >= 2,
            "KFLDIMX should have varied values, not all clamped. Distinct: $distinctValues")
    }

    // ── 9. No WOT data ─────────────────────────────────────────────

    @Test
    fun `calculateNonLinearTable with no WOT data produces valid output`() {
        // All throttle values below 80 → nothing passes the filter
        val data = buildLogData(
            rpms           = listOf(3000.0, 4000.0),
            throttles      = listOf(50.0,   70.0),
            dutyCycles     = listOf(40.0,   60.0),
            baroPressures  = listOf(1013.0, 1013.0),
            boostPressures = listOf(1200.0, 1400.0)
        )

        val result = LdrpidCalculator.calculateNonLinearTable(data, buildKfldrlMap())

        // Table should still be well-formed (correct dimensions)
        assertEquals(rpmAxis.size, result.zAxis.size,
            "Should still have ${rpmAxis.size} rows")
        assertEquals(dutyAxis.size, result.zAxis[0].size,
            "Should still have ${dutyAxis.size} columns")

        // With no WOT data, every cell stays empty (NaN) rather than synthetic placeholder values.
        for (row in result.zAxis) {
            for (value in row) {
                assertTrue(value.isNaN(),
                    "Cells without WOT data should stay empty (NaN), got $value")
            }
        }
    }

    // ── 10. Log consistency detection ───────────────────────────────

    @Test
    fun `checkLogConsistency returns no warning for single file`() {
        val fileData = listOf(
            buildLogData(
                rpms           = listOf(4000.0, 5000.0, 6000.0),
                throttles      = listOf(95.0,   95.0,   95.0),
                dutyCycles     = listOf(60.0,   55.0,   50.0),
                baroPressures  = listOf(1013.0, 1013.0, 1013.0),
                boostPressures = listOf(2500.0, 2600.0, 2700.0)
            )
        )
        val warning = LdrpidCalculator.checkLogConsistency(fileData)
        assertNull(warning, "Single file should never produce a consistency warning")
    }

    @Test
    fun `checkLogConsistency returns no warning for consistent files`() {
        // Two logs from the same tune stage — similar boost at similar duty
        val fileData = listOf(
            buildLogData(
                rpms           = listOf(4000.0, 5000.0, 6000.0),
                throttles      = listOf(95.0,   95.0,   95.0),
                dutyCycles     = listOf(60.0,   55.0,   50.0),
                baroPressures  = listOf(1013.0, 1013.0, 1013.0),
                boostPressures = listOf(2500.0, 2600.0, 2700.0)
            ),
            buildLogData(
                rpms           = listOf(4500.0, 5500.0),
                throttles      = listOf(90.0,   90.0),
                dutyCycles     = listOf(58.0,   52.0),
                baroPressures  = listOf(1013.0, 1013.0),
                boostPressures = listOf(2550.0, 2650.0)
            )
        )
        val warning = LdrpidCalculator.checkLogConsistency(fileData)
        assertNull(warning, "Consistent logs should not produce a warning")
    }

    @Test
    fun `checkLogConsistency returns warning for conflicting tune stages`() {
        // Log 1: high boost at moderate duty (aggressive tune)
        // Log 2: low boost at low duty (stock/detuned)
        val fileData = listOf(
            buildLogData(
                rpms           = listOf(5000.0, 5000.0, 6000.0, 6000.0),
                throttles      = listOf(95.0,   95.0,   95.0,   95.0),
                dutyCycles     = listOf(50.0,   60.0,   50.0,   60.0),
                baroPressures  = listOf(1013.0, 1013.0, 1013.0, 1013.0),
                boostPressures = listOf(2800.0, 3000.0, 2900.0, 3100.0)
            ),
            buildLogData(
                rpms           = listOf(5000.0, 5000.0, 6000.0, 6000.0),
                throttles      = listOf(95.0,   95.0,   95.0,   95.0),
                dutyCycles     = listOf(20.0,   20.0,   20.0,   20.0),
                baroPressures  = listOf(1013.0, 1013.0, 1013.0, 1013.0),
                boostPressures = listOf(1300.0, 1400.0, 1350.0, 1450.0)
            )
        )
        val warning = LdrpidCalculator.checkLogConsistency(fileData)
        assertNotNull(warning, "Conflicting tune stages should produce a warning")
    }
}

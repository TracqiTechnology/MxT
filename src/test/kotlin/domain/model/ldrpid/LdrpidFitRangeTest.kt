package domain.model.ldrpid

import data.contract.Me7LogFileContract.Header
import domain.math.map.Map3d
import ui.screens.ldrpid.LDRPID_NOTHING_TO_WRITE
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LdrpidFitRangeTest {
    private val dutyAxis = arrayOf(0.0, 20.0, 30.0, 50.0, 70.0, 80.0, 95.0)
    private val rpmAxis = arrayOf(3000.0, 4000.0)
    private val stockDrl = Array(2) { row -> Array(dutyAxis.size) { col -> 10.0 + row * 5.0 + col } }
    private val stockImxX = arrayOf(0.0, 400.0, 800.0, 1200.0, 1600.0, 2000.0)
    private val stockImx = Array(2) { row -> Array(stockImxX.size) { col -> 20.0 + col * 10.0 + row * 5.0 } }
    private val psiPerMbar = 0.0145038

    private fun log(vararg samples: Triple<Double, Double, Double>): Map<Header, List<Double>> = mapOf(
        Header.RPM_COLUMN_HEADER to samples.map { it.first },
        Header.THROTTLE_PLATE_ANGLE_HEADER to List(samples.size) { 95.0 },
        Header.WASTEGATE_DUTY_CYCLE_HEADER to samples.map { it.second },
        Header.BAROMETRIC_PRESSURE_HEADER to List(samples.size) { 1000.0 },
        Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER to samples.map { 1000.0 + it.third },
        Header.REQUESTED_PRESSURE_HEADER to samples.map { 1000.0 + it.third },
    )

    @Test
    fun `two logged duties anchor the linear line between them and pass KFLDRL through outside the span`() {
        val kfldrl = Map3d(dutyAxis, rpmAxis, Array(2) { stockDrl[it].copyOf() })
        val kfldimx = Map3d(stockImxX, rpmAxis, Array(2) { stockImx[it].copyOf() })
        // 4000 rpm: 30% -> 800 mbar, 70% -> 1600 mbar (hand-derived straight line: 20 mbar per % duty).
        val data = log(
            Triple(4000.0, 30.0, 800.0),
            Triple(4000.0, 70.0, 1600.0),
        )

        val result = LdrpidCalculator.calculateWithCounts(data, kfldrl, kfldimx)

        assertEquals(LdrpidCalculator.RowOutcome.KEPT_NO_DATA, result.rowOutcomes[0])
        assertEquals(LdrpidCalculator.RowOutcome.COMPUTED, result.rowOutcomes[1])

        // Boost tables leave cells outside the logged span empty (NaN).
        val maxBoostPsi = 1600.0 * psiPerMbar
        val minBoostPsi = 800.0 * psiPerMbar
        val nonLinearRow = result.nonLinearOutput.zAxis[1]
        assertTrue(nonLinearRow[0].isNaN(), "0% outside span must be empty (NaN), got ${nonLinearRow[0]}")
        assertTrue(nonLinearRow[1].isNaN(), "20% outside span must be empty (NaN), got ${nonLinearRow[1]}")
        assertEquals(minBoostPsi, nonLinearRow[2], 1e-9, "30% measured boost")
        assertEquals(1200.0 * psiPerMbar, nonLinearRow[3], 1e-9, "50% interior interpolation")
        assertEquals(maxBoostPsi, nonLinearRow[4], 1e-9, "70% measured boost")
        assertTrue(nonLinearRow[5].isNaN(), "80% outside span must be empty (NaN), got ${nonLinearRow[5]}")
        assertTrue(nonLinearRow[6].isNaN(), "95% outside span must be empty (NaN), got ${nonLinearRow[6]}")

        // Linear table spans [30%..70%], empty (NaN) outside.
        val linearRow = result.linearOutput.zAxis[1]
        assertTrue(linearRow[0].isNaN(), "Linear 0% outside span must be NaN")
        assertTrue(linearRow[1].isNaN(), "Linear 20% outside span must be NaN")
        assertEquals(minBoostPsi, linearRow[2], 1e-9)
        assertEquals(1200.0 * psiPerMbar, linearRow[3], 1e-9)
        assertEquals(maxBoostPsi, linearRow[4], 1e-9)
        assertTrue(linearRow[5].isNaN(), "Linear 80% outside span must be NaN")
        assertTrue(linearRow[6].isNaN(), "Linear 95% outside span must be NaN")

        // KFLDRL passes duty through outside the span (cell = its own duty breakpoint), joins at 30% and 70%.
        val drlRow = result.kfldrl.zAxis[1]
        assertEquals(0.0, drlRow[0], 1e-6)
        assertEquals(20.0, drlRow[1], 1e-6)
        assertEquals(30.0, drlRow[2], 1e-6)
        assertEquals(50.0, drlRow[3], 1e-6)
        assertEquals(70.0, drlRow[4], 1e-6)
        assertEquals(80.0, drlRow[5], 1e-6)
        assertEquals(95.0, drlRow[6], 1e-6)

        // KFLDIMX starts at 0 mbar (stockImx varies at col 1); 1600 mbar -> 1600 * 0.0145038 * 68.9476 = 1600.0005 -> ceil 1700.
        // At 0 mbar (< 800 mbar), stockImx[1][0] = 25% < lineStart 30% -> takes file's 25%.
        assertEquals(listOf(0.0, 800.0, 1025.0, 1250.0, 1475.0, 1700.0), result.kfldimx.xAxis.toList())
        assertEquals(25.0, result.kfldimx.zAxis[1][0], 1e-5)
        assertEquals(30.0, result.kfldimx.zAxis[1][1], 1e-5)
        assertEquals(70.0, result.kfldimx.zAxis[1].last(), 1e-5)
        assertEquals(50.0, result.kfldimx.lookup(1200.0, 4000.0), 1e-3)
    }

    @Test
    fun `logs at 70 and 80 percent only pass KFLDRL through at 0, 70 and 95 with every row rising`() {
        val kfldrl = Map3d(dutyAxis, rpmAxis, Array(2) { stockDrl[it].copyOf() })
        val kfldimx = Map3d(stockImxX, rpmAxis, Array(2) { stockImx[it].copyOf() })
        val data = log(
            Triple(3000.0, 70.0, 1100.0),
            Triple(3000.0, 80.0, 1300.0),
            Triple(4000.0, 70.0, 1200.0),
            Triple(4000.0, 80.0, 1500.0),
        )

        val result = LdrpidCalculator.calculateWithCounts(data, kfldrl, kfldimx)
        for (row in rpmAxis.indices) {
            assertEquals(LdrpidCalculator.RowOutcome.COMPUTED, result.rowOutcomes[row])
            val drlRow = result.kfldrl.zAxis[row]
            assertEquals(0.0, drlRow[0], 1e-6, "row $row at 0% duty")
            assertEquals(20.0, drlRow[1], 1e-6, "row $row at 20% duty")
            assertEquals(30.0, drlRow[2], 1e-6, "row $row at 30% duty")
            assertEquals(50.0, drlRow[3], 1e-6, "row $row at 50% duty")
            assertEquals(70.0, drlRow[4], 1e-6, "row $row at 70% duty")
            assertEquals(80.0, drlRow[5], 1e-6, "row $row at 80% duty")
            assertEquals(95.0, drlRow[6], 1e-6, "row $row at 95% duty")
            for (c in 1 until drlRow.size) {
                assertTrue(drlRow[c] >= drlRow[c - 1], "row $row must never fall at col $c: ${drlRow.contentToString()}")
            }
        }
    }

    @Test
    fun `nonlinear three-duty curve linearizes strictly within the logged span and passes through outside`() {
        val kfldrl = Map3d(dutyAxis, rpmAxis, Array(2) { stockDrl[it].copyOf() })
        val kfldimx = Map3d(stockImxX, rpmAxis, Array(2) { stockImx[it].copyOf() })
        // 30% -> 800 mbar, 50% -> 1000 mbar (lags the straight line's 1200 mbar), 70% -> 1600 mbar.
        val data = log(
            Triple(4000.0, 30.0, 800.0),
            Triple(4000.0, 50.0, 1000.0),
            Triple(4000.0, 70.0, 1600.0),
        )

        val result = LdrpidCalculator.calculateWithCounts(data, kfldrl, kfldimx)
        val drlRow = result.kfldrl.zAxis[1]

        // At 50% linear duty, linear target is 1200 mbar which sits above the 1000 mbar measured at 50% duty,
        // so KFLDRL must ask for more than 50% duty and less than 70% duty, while passing through outside 30..70%.
        assertEquals(0.0, drlRow[0], 1e-6)
        assertEquals(20.0, drlRow[1], 1e-6)
        assertEquals(30.0, drlRow[2], 1e-6)
        assertTrue(drlRow[3] in 55.0..65.0, "Expected KFLDRL[50%] between 55 and 65, got ${drlRow[3]}")
        assertEquals(70.0, drlRow[4], 1e-6)
        assertEquals(80.0, drlRow[5], 1e-6)
        assertEquals(95.0, drlRow[6], 1e-6)
    }

    @Test
    fun `one logged duty keeps the file maps and reports nothing to write naming 2 duties`() {
        val kfldrl = Map3d(dutyAxis, rpmAxis, Array(2) { stockDrl[it].copyOf() })
        val kfldimx = Map3d(stockImxX, rpmAxis, Array(2) { stockImx[it].copyOf() })
        val data = log(
            Triple(3000.0, 50.0, 1100.0),
            Triple(4000.0, 50.0, 1200.0),
        )

        val result = LdrpidCalculator.calculateWithCounts(data, kfldrl, kfldimx)

        assertEquals(LdrpidCalculator.RowOutcome.KEPT_NOT_RISING, result.rowOutcomes[0])
        assertEquals(LdrpidCalculator.RowOutcome.KEPT_NOT_RISING, result.rowOutcomes[1])
        assertContentEquals(stockDrl[0], result.kfldrl.zAxis[0])
        assertContentEquals(stockDrl[1], result.kfldrl.zAxis[1])
        assertContentEquals(stockImx[0], result.kfldimx.zAxis[0])
        assertContentEquals(stockImx[1], result.kfldimx.zAxis[1])

        val proposal = BoostControlProposal.propose(
            BoostControlProposal.Inputs(
                values = data,
                kfldrl = kfldrl,
                kfldimx = kfldimx,
                options = BoostControlProposal.Options(correctTo20C = false),
            )
        )
        assertTrue(proposal.nothingToWrite)
        assertFalse(proposal.proposesKfldrl)
        assertFalse(proposal.proposesKfldimx)
        assertTrue(LDRPID_NOTHING_TO_WRITE.contains("2 duties"), LDRPID_NOTHING_TO_WRITE)
    }

    @Test
    fun `wastegate spring anchors below the lowest logged duty while still never extrapolating above the highest`() {
        val kfldrl = Map3d(dutyAxis, rpmAxis, Array(2) { stockDrl[it].copyOf() })
        val kfldimx = Map3d(stockImxX, rpmAxis, Array(2) { stockImx[it].copyOf() })
        // 30% -> 800 mbar (11.603 psi), 70% -> 1600 mbar (23.206 psi), spring = 7.0 psi at 0%.
        val data = log(
            Triple(4000.0, 30.0, 800.0),
            Triple(4000.0, 70.0, 1600.0),
        )

        val result = LdrpidCalculator.calculateWithCounts(data, kfldrl, kfldimx, wastegateSpringPsi = 7.0)

        assertEquals(7.0, result.nonLinearOutput.zAxis[1][0], 1e-6, "0% anchored at spring pressure")
        assertTrue(result.nonLinearOutput.zAxis[1][6].isNaN(), "95% outside logged span stays empty (NaN)")
        assertEquals(0.0, result.kfldrl.zAxis[1][0], 1e-6, "KFLDRL starts at 0% with spring anchor")
        assertEquals(95.0, result.kfldrl.zAxis[1][6], 1e-6, "KFLDRL passes through above highest logged duty")
    }

    @Test
    fun `KFLDIMX pressure axis is idempotent when storedLoad rounds the low endpoint up`() {
        // 551M stock XDF uses factor 0.039063 (10240 * 0.039063 = 400.00512 > 400.0).
        // Col 0 (250 hPa) is the last breakpoint where every row holds its first value, so the axis
        // starts at 250 hPa (word 6400), puts 400 hPa (word 10240) at col 1, then spreads evenly to 1000 hPa.
        // Recalculating on the written map with the same logs must produce the exact same 8 stored breakpoints.
        val factor = 0.039063
        val storedLoad: (Double) -> Double = { (it / factor).roundToInt() * factor }
        val stockWords = listOf(6400, 7680, 8960, 10240, 14080, 17920, 21760, 25600)
        val stockX = stockWords.map { it * factor }.toTypedArray()
        val stockZ = Array(2) { row -> Array(8) { col -> if (col == 0) 0.0 else 10.0 + col * 10.0 + row * 5.0 } }
        val kfldrl = Map3d(dutyAxis, rpmAxis, Array(2) { stockDrl[it].copyOf() })
        val kfldimx = Map3d(stockX, rpmAxis, stockZ)
        val data = log(
            Triple(4000.0, 30.0, 412.1),
            Triple(4000.0, 70.0, 1364.3),
        )

        val first = LdrpidCalculator.calculateWithCounts(data, kfldrl, kfldimx, storedLoad = storedLoad)
        val second = LdrpidCalculator.calculateWithCounts(data, kfldrl, first.kfldimx, storedLoad = storedLoad)

        val firstWords = first.kfldimx.xAxis.map { (it / factor).roundToInt() }
        val secondWords = second.kfldimx.xAxis.map { (it / factor).roundToInt() }
        assertEquals(firstWords, secondWords, "re-running on the written KFLDIMX axis must not drift")
        assertEquals(listOf(6400, 10240, 12800, 15360, 17920, 20480, 23040, 25600), firstWords)
    }

    @Test
    fun `KFLDIMX below the line takes the file value capped at the line start and applies I-limit offset to the line only`() {
        val kfldrl = Map3d(dutyAxis, rpmAxis, Array(2) { stockDrl[it].copyOf() })
        // Row 0 (3000 rpm): file below 1000 hPa is [15, 25] — UNDER the line's start (70 - 10 = 60 %).
        // Row 1 (4000 rpm): file below 1000 hPa is [65, 80] — OVER the line's start (70 - 10 = 60 %).
        val fileImxX = arrayOf(0.0, 400.0, 800.0, 1200.0, 1600.0, 2000.0)
        val fileImxZ = arrayOf(
            arrayOf(15.0, 25.0, 45.0, 65.0, 85.0, 95.0),
            arrayOf(65.0, 80.0, 85.0, 90.0, 92.0, 95.0),
        )
        val kfldimx = Map3d(fileImxX, rpmAxis, fileImxZ)
        // Both rows logged at 70% -> 1050 mbar and 80% -> 1500 mbar.
        // Observed min = 1000 mbar, observed max = 1500 mbar; axis starts at 0 mbar (col 1 differs from col 0).
        // Breakpoints: [0, 1000, 1125, 1250, 1375, 1500]. Both 0 and 1000 are strictly below 1050 mbar!
        val data = log(
            Triple(3000.0, 70.0, 1050.0),
            Triple(3000.0, 80.0, 1500.0),
            Triple(4000.0, 70.0, 1050.0),
            Triple(4000.0, 80.0, 1500.0),
        ) + mapOf(Header.INTAKE_TEMPERATURE_HEADER to List(4) { 20.0 })

        // Non-zero I-limit correction: LDIATA = +10% across intake temperatures.
        // Line start = 70 - 10 = 60%, line end = 80 - 10 = 70%.
        val ilimitMaps = IlimitMaps(
            ldiata = Map3d(arrayOf(0.0, 40.0), emptyArray(), arrayOf(arrayOf(10.0, 10.0))),
        )
        val proposal = BoostControlProposal.propose(
            BoostControlProposal.Inputs(
                values = data,
                kfldrl = kfldrl,
                kfldimx = kfldimx,
                options = BoostControlProposal.Options(correctTo20C = false),
                ilimitMaps = ilimitMaps,
            )
        )

        assertEquals(listOf(0.0, 1000.0, 1150.0, 1300.0, 1450.0, 1600.0), proposal.kfldimx.xAxis.toList())

        // Row 0 (file UNDER line start): file at 0 mbar = 15.0 (NOT 5.0!), file at 1000 mbar = 55.0 (NOT 45.0!).
        assertEquals(15.0, proposal.kfldimx.zAxis[0][0], 1e-6, "row 0 col 0 keeps file value without offset")
        assertEquals(55.0, proposal.kfldimx.zAxis[0][1], 1e-6, "row 0 col 1 interpolates file value (55%) without offset")
        // On the line (1150..1500 mbar, held at 1600 mbar): offset 10% IS subtracted.
        assertEquals(70.0 + (1150.0 - 1050.0) / 450.0 * 10.0 - 10.0, proposal.kfldimx.zAxis[0][2], 1e-4)
        assertEquals(70.0, proposal.kfldimx.zAxis[0][5], 1e-4, "row 0 line end has 10% offset subtracted")

        // Row 1 (file OVER line start): file at 0 mbar = 65% and at 1000 mbar = 87.5% — both capped at line start 60.0%.
        assertEquals(60.0, proposal.kfldimx.zAxis[1][0], 1e-6, "row 1 col 0 capped at post-offset line start 60%")
        assertEquals(60.0, proposal.kfldimx.zAxis[1][1], 1e-6, "row 1 col 1 capped at post-offset line start 60%")
        assertEquals(70.0, proposal.kfldimx.zAxis[1][5], 1e-4, "row 1 line end has 10% offset subtracted")
    }

    @Test
    fun `KFLDIMX axis starts at last flat file breakpoint across 0, 250, 400 hPa and respects too-few-columns priority`() {
        val kfldrl = Map3d(dutyAxis, rpmAxis, Array(2) { stockDrl[it].copyOf() })
        val data = log(
            Triple(4000.0, 50.0, 800.0),
            Triple(4000.0, 80.0, 1400.0),
        )

        // Case 1: 404E-like file (x[0]=0, col 1 differs) + maxRequestMbar=2000 > observedMax=1400
        // Anchors: 0 (start), 800 (loggedLow), 1400 (loggedHigh), 2000 (top); 4 leftover cols spread evenly over (800, 1400).
        val imx404e = Map3d(
            arrayOf(0.0, 100.0, 400.0, 600.0, 800.0, 1000.0, 1300.0, 1600.0),
            rpmAxis,
            Array(2) { r -> arrayOf(0.0, 10.0 + r, 20.0, 30.0, 40.0, 50.0, 60.0, 70.0) },
        )
        val res404e = LdrpidCalculator.calculateWithCounts(data, kfldrl, imx404e, maxRequestMbar = 2000.0)
        assertEquals(
            listOf(0.0, 800.0, 940.0, 1080.0, 1220.0, 1360.0, 1500.0, 2000.0),
            res404e.kfldimx.xAxis.toList(),
            "404E-like axis must place start=0, loggedLow=800, 4 even steps to loggedHigh=1500, top=2000",
        )
        // Above loggedHigh (2000 > 1400): held at line end 80%.
        assertEquals(80.0, res404e.kfldimx.zAxis[1][6], 1e-5)
        assertEquals(80.0, res404e.kfldimx.zAxis[1][7], 1e-5)

        // Case 2: file flat through 400 hPa in EVERY row (cols 0..3 all equal col 0, col 4 differs).
        val imxFlat400 = Map3d(
            arrayOf(250.0, 300.0, 350.0, 400.0, 550.0, 700.0, 850.0, 1000.0),
            rpmAxis,
            Array(2) { arrayOf(0.0, 0.0, 0.0, 0.0, 20.0, 40.0, 60.0, 80.0) },
        )
        val resFlat400 = LdrpidCalculator.calculateWithCounts(data, kfldrl, imxFlat400, maxRequestMbar = 1400.0)
        assertEquals(
            listOf(400.0, 800.0, 900.0, 1000.0, 1100.0, 1200.0, 1300.0, 1400.0),
            resFlat400.kfldimx.xAxis.toList(),
            "file flat through 400 hPa in every row must start axis at 400 hPa",
        )

        // Case 3: too few columns (3 columns for 4 distinct anchors: start=0, loggedLow=800, loggedHigh=1400, top=2000).
        // Start, lowest logged boost, and top win.
        val imxNarrow = Map3d(
            arrayOf(0.0, 800.0, 1600.0),
            rpmAxis,
            Array(2) { arrayOf(0.0, 40.0, 80.0) },
        )
        val resNarrow = LdrpidCalculator.calculateWithCounts(data, kfldrl, imxNarrow, maxRequestMbar = 2000.0)
        assertEquals(
            listOf(0.0, 800.0, 2000.0),
            resNarrow.kfldimx.xAxis.toList(),
            "with only 3 columns, start, lowest logged boost, and top must win",
        )

        // Case 4: logs start AT or BELOW flatEnd (0% run -> 300 mbar <= flatEnd 400 mbar): no extra start anchor below loggedLow.
        val dataLow = log(
            Triple(4000.0, 0.0, 300.0),
            Triple(4000.0, 80.0, 1400.0),
        )
        val resLow = LdrpidCalculator.calculateWithCounts(dataLow, kfldrl, imxFlat400, maxRequestMbar = 1400.0)
        assertEquals(300.0, resLow.kfldimx.xAxis.first(), 1e-6, "0% run below flatEnd starts at loggedLow")
        assertEquals(0.0, resLow.kfldrl.zAxis[1][0], 1e-6, "0% run starts KFLDRL line at 0%")
        assertTrue(resLow.kfldimx.xAxis.toList().zipWithNext().all { (a, b) -> b > a }, "axis must always rise")
    }

    @Test
    fun `outside-span cells are not marked as logged in KFLDRL or KFLDIMX and typing into an empty Non-Linear cell extends the line`() {
        val kfldrl = Map3d(dutyAxis, rpmAxis, Array(2) { stockDrl[it].copyOf() })
        val kfldimx = Map3d(stockImxX, rpmAxis, Array(2) { stockImx[it].copyOf() })
        // 4000 rpm logged only at 50% (1000 mbar) and 70% (1400 mbar), maxRequestMbar = 2000.
        val data = log(
            Triple(4000.0, 50.0, 1000.0),
            Triple(4000.0, 70.0, 1400.0),
        )
        val proposal = BoostControlProposal.propose(
            BoostControlProposal.Inputs(
                values = data,
                kfldrl = kfldrl,
                kfldimx = kfldimx,
                options = BoostControlProposal.Options(correctTo20C = false),
                maxFileRequestMbar = 2000.0,
            )
        )

        // KFLDRL sample counts: cols 0..2 (0, 20, 30%) and cols 5..6 (80, 95%) are outside [50..70%] -> must be 0.
        val drlCounts = proposal.kfldrlSampleCounts[1]
        for (c in listOf(0, 1, 2, 5, 6)) {
            assertEquals(0, drlCounts[c], "KFLDRL outside-span col $c must have sample count 0")
        }
        assertTrue(drlCounts[3] > 0 && drlCounts[4] > 0, "KFLDRL inside-span cols must carry sample counts")

        // KFLDIMX sample counts: col 0 (0 mbar < 1000) and last col (2000 mbar > 1400) are outside logged boost -> must be 0.
        val imxCounts = proposal.kfldimxSampleCounts[1]
        assertEquals(0, imxCounts.first(), "KFLDIMX cell below line must have sample count 0")
        assertEquals(0, imxCounts.last(), "KFLDIMX cell above line must have sample count 0")
        assertTrue(imxCounts.slice(1 until imxCounts.lastIndex).any { it > 0 }, "KFLDIMX logged cells carry sample counts")

        // Type 600 mbar (in psi) into the empty 20% Non-Linear cell (col 1): counts as a duty of row 1, line runs to 20%!
        val edited = Map3d(proposal.measured.nonLinearOutput)
        assertTrue(edited.zAxis[1][1].isNaN(), "20% cell starts empty (NaN)")
        edited.zAxis[1][1] = 600.0 * psiPerMbar

        val afterEdit = BoostControlProposal.repropose(
            previous = proposal,
            edited = edited,
            kfldrl = kfldrl,
            kfldimx = kfldimx,
            options = BoostControlProposal.Options(correctTo20C = false),
        )
        assertTrue(afterEdit.measured.nonLinearSampleCounts[1][1] > 0, "typed cell counts as a duty of row 1")
        assertTrue(afterEdit.measured.linearOutput.zAxis[1][0].isNaN(), "0% still outside span -> NaN")
        assertEquals(600.0 * psiPerMbar, afterEdit.measured.linearOutput.zAxis[1][1], 1e-6, "linear line runs to typed 20% cell")
        // Interior col 2 (30%) is now filled between 20% (600 mbar) and 50% (1000 mbar).
        assertTrue(afterEdit.measured.nonLinearOutput.zAxis[1][2].isFinite(), "interior gap at 30% filled")
        assertEquals(0.0, afterEdit.kfldrl.zAxis[1][0], 1e-6, "0% still passes through")
        assertEquals(20.0, afterEdit.kfldrl.zAxis[1][1], 1e-6, "20% joins line start")
    }
}

package domain.model.fueltrim

import data.contract.Med17LogFileContract.Header as H
import support.TestCarFixture
import java.util.UUID
import java.util.prefs.Preferences
import kotlin.test.*

/**
 * Bug #6 unit tests: product-of-trims (incl. the additive rka_w term),
 * robust outlier down-weighting replacing the std-dev reject, contamination
 * filters (no proxies), settle windows, ORA marking, map-switch detection and
 * selection, merge carrying, and settings migration.
 *
 * Every expected value is hand-derived (FR fuel chain: factor =
 * ((rk + rka)/rk) × stft × ltft; robust estimator: weighted median M,
 * robust weight r = min(1, δ/|x − M|), mean = Σwrx/Σwr).
 *
 * DERIVED: all non-zero rka_w values in this file are hand-picked synthetic
 * values (the real logs carry rka_w = 0 everywhere), not raw data from the tuner.
 */
class FuelTrimBug6Test {

    private fun constant(value: Double, n: Int): List<Double> = List(n) { value }

    private fun buildLogData(
        rpm: List<Double>,
        load: List<Double>,
        time: List<Double>? = null,
        stft: List<Double>? = null,
        ltft: List<Double>? = null,
        longft: List<Double>? = null,
        extras: Map<H, List<Double>> = emptyMap()
    ): Map<H, List<Double>> {
        val map = mutableMapOf<H, List<Double>>()
        map[H.RPM_COLUMN_HEADER] = rpm
        map[H.ENGINE_LOAD_HEADER] = load
        time?.let { map[H.TIME_STAMP_COLUMN_HEADER] = it }
        stft?.let { map[H.STFT_MIXED_COLUMN_HEADER] = it }
        ltft?.let { map[H.LTFT_COLUMN_HEADER] = it }
        longft?.let { map[H.LONG_TERM_FT_HEADER] = it }
        map.putAll(extras)
        return map
    }

    private val oneBinRpm = doubleArrayOf(2000.0)
    private val oneBinLoad = doubleArrayOf(50.0)

    private fun analyzeOneBin(
        data: Map<H, List<Double>>,
        settings: FuelTrimSettings = FuelTrimSettings()
    ) = FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(
        data, oneBinRpm, oneBinLoad, settings = settings
    )

    // ── 1. product vs sum ────────────────────────────────────────────

    @Test
    fun `product of STFT and LTFT - 1_05 and 1_06 give 11_3 percent not 11_0`() {
        val n = 20
        val result = analyzeOneBin(
            buildLogData(
                rpm = constant(2000.0, n), load = constant(50.0, n),
                stft = constant(1.05, n), ltft = constant(1.06, n)
            )
        )
        // 1.05 × 1.06 = 1.113 → +11.3% (the old sum gave +11.0%)
        assertEquals(11.3, result.diagnostics[0][0].meanTrimPercent, 0.0001)
        assertEquals(11.3, result.corrections[0][0], 0.0001)
    }

    @Test
    fun `missing factor contributes 1_0 - remaining factor stands alone`() {
        val n = 20
        val stftOnly = analyzeOneBin(
            buildLogData(rpm = constant(2000.0, n), load = constant(50.0, n), stft = constant(1.04, n))
        )
        assertEquals(4.0, stftOnly.diagnostics[0][0].meanTrimPercent, 0.0001)

        val ltftOnly = analyzeOneBin(
            buildLogData(rpm = constant(2000.0, n), load = constant(50.0, n), ltft = constant(0.96, n))
        )
        assertEquals(-4.0, ltftOnly.diagnostics[0][0].meanTrimPercent, 0.0001)
    }

    // ── 2-4. robust outlier rule ─────────────────────────────────────

    @Test
    fun `large consistent trim with outliers keeps its full correction`() {
        // bug #6 carrier: 16×(+19%) + 4×(−5%), δ=5.
        // M=+19; outliers r=5/24; mean=(16·19+4·(5/24)·(−5))/(16+4·(5/24))=+17.8119;
        // effective weight 16.8333. On master the σ-reject zeroed this cell.
        val stft = constant(1.19, 16) + constant(0.95, 4)
        val result = analyzeOneBin(
            buildLogData(rpm = constant(2000.0, 20), load = constant(50.0, 20), stft = stft)
        )
        val cell = result.diagnostics[0][0]
        assertFalse(cell.rejected)
        assertEquals(17.8119, cell.meanTrimPercent, 0.001)
        assertEquals(17.8119, cell.correctionApplied, 0.001)
        assertEquals(16.8333, cell.effectiveSampleWeight, 0.001)
        assertEquals(4, cell.outlierDownweightedCount)
    }

    @Test
    fun `exact median tie gives zero correction without rejecting the cell`() {
        val stft = constant(1.20, 10) + constant(0.80, 10)
        val result = analyzeOneBin(
            buildLogData(rpm = constant(2000.0, 20), load = constant(50.0, 20), stft = stft)
        )
        val cell = result.diagnostics[0][0]
        assertFalse(cell.rejected)
        assertEquals(0.0, cell.meanTrimPercent, 1e-9)
        assertEquals(0.0, cell.correctionApplied, 1e-9)
    }

    @Test
    fun `too little effective evidence after down-weighting rejects the cell`() {
        // +30/−30/+30, δ=5: M=+30, r(−30)=5/60=1/12 → effective weight 2.083 < 3
        val stft = listOf(1.30, 0.70, 1.30)
        val result = analyzeOneBin(
            buildLogData(rpm = constant(2000.0, 3), load = constant(50.0, 3), stft = stft)
        )
        val cell = result.diagnostics[0][0]
        assertTrue(cell.rejected)
        assertTrue(cell.rejectReason!!.contains("insufficient effective samples"))
        assertEquals(2.0833, cell.effectiveSampleWeight, 0.001)
        assertEquals(0.0, cell.correctionApplied, 1e-9)
    }

    // ── 5. rka math (DERIVED hand values) ────────────────────────────

    @Test
    fun `DERIVED rka term multiplies additively normalised by rk - hand-derived factor`() {
        // rk=18.6, rka=1.5, stft=1.002, ltft(fra)=0.99942:
        // factor = (20.1/18.6)·1.002·0.99942 = 1.0821784 → +8.21784%
        val n = 10
        val result = analyzeOneBin(
            buildLogData(
                rpm = constant(2000.0, n), load = constant(50.0, n),
                stft = constant(1.002, n), ltft = constant(0.99942, n),
                extras = mapOf(
                    H.FUEL_MASS_REL_HEADER to constant(18.6, n),
                    H.ADDITIVE_ADAPTATION_HEADER to constant(1.5, n)
                )
            ),
            FuelTrimSettings(trimThresholdPercent = 1.0)
        )
        val cell = result.diagnostics[0][0]
        assertEquals(8.21784, cell.meanTrimPercent, 0.0005)
        assertFalse(cell.additiveAdaptationSuspect, "rka logged ⇒ no suspect mark")
    }

    @Test
    fun `rka zero gives exactly the plain product`() {
        val n = 10
        val result = analyzeOneBin(
            buildLogData(
                rpm = constant(2000.0, n), load = constant(50.0, n),
                stft = constant(1.002, n), ltft = constant(0.99942, n),
                extras = mapOf(
                    H.FUEL_MASS_REL_HEADER to constant(18.6, n),
                    H.ADDITIVE_ADAPTATION_HEADER to constant(0.0, n)
                )
            ),
            FuelTrimSettings(trimThresholdPercent = 0.01)
        )
        // 1.002 × 0.99942 = 1.00141884 → +0.141884%
        assertEquals(0.141884, result.diagnostics[0][0].meanTrimPercent, 1e-5)
        assertFalse(result.diagnostics[0][0].additiveAdaptationSuspect)
    }

    @Test
    fun `DERIVED rka is never applied on top of longft1 fallback LTFT - no double count`() {
        // longft1_w already contains rka (FR %LRA2SV 1119481-1119483).
        val n = 10
        val result = analyzeOneBin(
            buildLogData(
                rpm = constant(2000.0, n), load = constant(50.0, n),
                stft = constant(1.002, n), longft = constant(0.99942, n),
                extras = mapOf(
                    H.FUEL_MASS_REL_HEADER to constant(18.6, n),
                    H.ADDITIVE_ADAPTATION_HEADER to constant(1.5, n)
                )
            ),
            FuelTrimSettings(trimThresholdPercent = 0.01)
        )
        val cell = result.diagnostics[0][0]
        // rkaTerm forced to 1: factor = 1.002 × 0.99942 only
        assertEquals(0.141884, cell.meanTrimPercent, 1e-5)
        assertFalse(cell.additiveAdaptationSuspect, "longft1 already contains rka ⇒ no mark")
    }

    @Test
    fun `DERIVED invalid rk disables the rka term and marks the idle cell`() {
        val n = 10
        val result = FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(
            buildLogData(
                rpm = constant(900.0, n), load = constant(20.0, n),
                stft = constant(1.002, n), ltft = constant(0.99942, n),
                extras = mapOf(
                    H.FUEL_MASS_REL_HEADER to constant(0.5, n), // < RKA_MIN_RK
                    H.ADDITIVE_ADAPTATION_HEADER to constant(1.5, n)
                )
            ),
            doubleArrayOf(900.0), doubleArrayOf(20.0),
            settings = FuelTrimSettings(trimThresholdPercent = 0.01)
        )
        val cell = result.diagnostics[0][0]
        assertEquals(0.141884, cell.meanTrimPercent, 1e-5)
        assertTrue(cell.additiveAdaptationSuspect, "rk below RKA_MIN_RK ⇒ rka unknown ⇒ marked")
    }

    // ── 6. ORA marking ───────────────────────────────────────────────

    @Test
    fun `rka channel absent with fra LTFT marks idle cells but not high-load cells`() {
        val rpmBins = doubleArrayOf(900.0, 4000.0)
        val loadBins = doubleArrayOf(20.0, 120.0)
        val n = 10
        val rpm = constant(900.0, n) + constant(4000.0, n)
        val load = constant(20.0, n) + constant(120.0, n)
        val result = FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(
            buildLogData(rpm = rpm, load = load, ltft = constant(1.05, 2 * n)),
            rpmBins, loadBins, settings = FuelTrimSettings()
        )
        assertTrue(result.diagnostics[0][0].additiveAdaptationSuspect, "idle cell inside ORA range")
        assertFalse(result.diagnostics[1][1].additiveAdaptationSuspect, "high-load cell outside ORA range")
        assertTrue(result.missingChannels.contains("rka_w"))
    }

    @Test
    fun `rka channel absent with longft1 LTFT makes no mark`() {
        val n = 10
        val result = FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(
            buildLogData(
                rpm = constant(900.0, n), load = constant(20.0, n),
                longft = constant(1.05, n)
            ),
            doubleArrayOf(900.0), doubleArrayOf(20.0), settings = FuelTrimSettings()
        )
        assertFalse(result.diagnostics[0][0].additiveAdaptationSuspect)
    }

    @Test
    fun `rka logged all zero makes no mark`() {
        val n = 10
        val result = FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(
            buildLogData(
                rpm = constant(900.0, n), load = constant(20.0, n),
                ltft = constant(1.05, n),
                extras = mapOf(
                    H.FUEL_MASS_REL_HEADER to constant(18.6, n),
                    H.ADDITIVE_ADAPTATION_HEADER to constant(0.0, n)
                )
            ),
            doubleArrayOf(900.0), doubleArrayOf(20.0), settings = FuelTrimSettings()
        )
        assertFalse(result.diagnostics[0][0].additiveAdaptationSuspect)
        assertFalse(result.missingChannels.contains("rka_w"))
    }

    // ── 7. contamination filters: present+active / present+inactive / absent ──

    private fun filterCase(
        header: H,
        activeValue: Double,
        inactiveValue: Double,
        label: String
    ) {
        val n = 20
        // 10 clean samples at +6%, 10 "contaminated" at +20%
        val stft = constant(1.06, 10) + constant(1.20, 10)
        val channel = constant(inactiveValue, 10) + constant(activeValue, 10)

        val withChannel = analyzeOneBin(
            buildLogData(
                rpm = constant(2000.0, n), load = constant(50.0, n), stft = stft,
                extras = mapOf(header to channel)
            )
        )
        val stat = withChannel.filterStats.first { it.label.startsWith(label) }
        assertTrue(stat.channelPresent, "$label channel present")
        assertEquals(10, stat.samplesRemoved, "$label removes the active samples")
        assertEquals(10, withChannel.diagnostics[0][0].sampleCount, "inactive samples kept")
        assertEquals(6.0, withChannel.diagnostics[0][0].meanTrimPercent, 0.01)

        // No proxies: the same data WITHOUT the channel must not be filtered.
        val withoutChannel = analyzeOneBin(
            buildLogData(rpm = constant(2000.0, n), load = constant(50.0, n), stft = stft)
        )
        val absentStat = withoutChannel.filterStats.first { it.label.startsWith(label) }
        assertFalse(absentStat.channelPresent, "$label channel absent")
        assertEquals(0, absentStat.samplesRemoved)
        assertEquals(20, withoutChannel.diagnostics[0][0].sampleCount, "no proxy filtering")
    }

    @Test
    fun `fuel cut filter drops only B_sa-active samples and only when logged`() =
        filterCase(H.FUEL_CUT_HEADER, 1.0, 0.0, "Fuel cut")

    @Test
    fun `canister purge filter drops only B_te-active samples and only when logged`() =
        filterCase(H.PURGE_ACTIVE_HEADER, 1.0, 0.0, "Canister purge")

    @Test
    fun `purge falls back to tateout_w then ftead_w`() {
        val n = 20
        val stft = constant(1.06, 10) + constant(1.20, 10)
        val tateout = constant(0.0, 10) + constant(5.0, 10)
        val byTateout = analyzeOneBin(
            buildLogData(
                rpm = constant(2000.0, n), load = constant(50.0, n), stft = stft,
                extras = mapOf(H.PURGE_RATE_HEADER to tateout)
            )
        )
        assertEquals(10, byTateout.filterStats.first { it.label == "Canister purge" }.samplesRemoved)
        assertEquals("tateout_w", byTateout.filterStats.first { it.label == "Canister purge" }.channelUsed)

        val ftead = constant(0.0, 10) + constant(0.05, 10) // > FTEAD_MAX = 0.02
        val byFtead = analyzeOneBin(
            buildLogData(
                rpm = constant(2000.0, n), load = constant(50.0, n), stft = stft,
                extras = mapOf(H.PURGE_FUEL_SHARE_HEADER to ftead)
            )
        )
        assertEquals(10, byFtead.filterStats.first { it.label == "Canister purge" }.samplesRemoved)
        assertEquals("ftead_w", byFtead.filterStats.first { it.label == "Canister purge" }.channelUsed)
    }

    @Test
    fun `full load enrichment filter`() =
        filterCase(H.FULL_LOAD_ENRICHMENT_HEADER, 1.0, 0.0, "Full-load enrichment")

    @Test
    fun `catalyst heating filter`() =
        filterCase(H.CATALYST_HEATING_HEADER, 1.0, 0.0, "Catalyst heating")

    @Test
    fun `transient compensation filter via B_ukg`() =
        filterCase(H.TRANSIENT_COMP_ACTIVE_HEADER, 1.0, 0.0, "Transient compensation")

    @Test
    fun `transient compensation falls back to rkukg_w magnitude`() {
        val n = 20
        val stft = constant(1.06, 10) + constant(1.20, 10)
        val rkukg = constant(0.2, 10) + constant(3.0, 10) // |3.0| > 1.0
        val result = analyzeOneBin(
            buildLogData(
                rpm = constant(2000.0, n), load = constant(50.0, n), stft = stft,
                extras = mapOf(H.TRANSIENT_COMP_MASS_HEADER to rkukg)
            )
        )
        val stat = result.filterStats.first { it.label == "Transient compensation" }
        assertEquals(10, stat.samplesRemoved)
        assertEquals("rkukg_w", stat.channelUsed)
    }

    @Test
    fun `controller held filter via B_lamsmn`() =
        filterCase(H.CONTROLLER_HELD_MIN_HEADER, 1.0, 0.0, "Controller held")

    @Test
    fun `controller held filter via B_lrmsbs`() =
        filterCase(H.CONTROLLER_HELD_STRATEGY_HEADER, 1.0, 0.0, "Controller held")

    // ── 8. settle windows ────────────────────────────────────────────

    @Test
    fun `fuel cut settle window drops samples shortly after B_sa falls`() {
        // 1 Hz samples: B_sa active t=2..4; falls at t=5. Settle window 2 s:
        // t=5,6 dropped (settle); t=7+ kept.
        val time = (0..9).map { it.toDouble() }
        val bSa = listOf(0.0, 0.0, 1.0, 1.0, 1.0, 0.0, 0.0, 0.0, 0.0, 0.0)
        val result = analyzeOneBin(
            buildLogData(
                rpm = constant(2000.0, 10), load = constant(50.0, 10),
                time = time, stft = constant(1.06, 10),
                extras = mapOf(H.FUEL_CUT_HEADER to bSa)
            ),
            FuelTrimSettings(minimumSamples = 1)
        )
        assertEquals(
            3,
            result.filterStats.first { it.label == "Fuel cut" }.samplesRemoved,
            "t=2,3,4 under fuel cut"
        )
        assertEquals(
            2,
            result.filterStats.first { it.label.startsWith("Fuel cut settle") }.samplesRemoved,
            "t=5,6 inside the ${FuelTrimAnalyzer.SA_SETTLE_SECONDS}s settle window"
        )
        assertEquals(5, result.diagnostics[0][0].sampleCount, "t=0,1,7,8,9 kept")
    }

    @Test
    fun `lambda control settle window drops samples shortly after B_lr rises`() {
        // B_lr rises at t=3: t=3,4 dropped (settle, 2 s), t=5+ kept; t=0..2 open loop.
        val time = (0..9).map { it.toDouble() }
        val bLr = listOf(0.0, 0.0, 0.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0, 1.0)
        val result = analyzeOneBin(
            buildLogData(
                rpm = constant(2000.0, 10), load = constant(50.0, 10),
                time = time, stft = constant(1.06, 10),
                extras = mapOf(H.LAMBDA_CONTROL_ACTIVE_HEADER to bLr)
            ),
            FuelTrimSettings(minimumSamples = 1)
        )
        assertEquals(3, result.filterStats.first { it.label == "Closed loop" }.samplesRemoved)
        assertEquals(
            2,
            result.filterStats.first { it.label.startsWith("Lambda control settle") }.samplesRemoved
        )
        assertEquals(5, result.diagnostics[0][0].sampleCount)
    }

    @Test
    fun `settle windows do not bleed across merged file boundaries`() {
        // File A ends during fuel cut; file B starts clean at t=0. Without the
        // per-file segmentation, B's early samples would fall into A's window.
        fun fileA(): Map<H, List<Double>> = buildLogData(
            rpm = constant(2000.0, 4), load = constant(50.0, 4),
            time = listOf(0.0, 1.0, 2.0, 3.0), stft = constant(1.06, 4),
            extras = mapOf(H.FUEL_CUT_HEADER to listOf(0.0, 1.0, 1.0, 1.0))
        )
        fun fileB(): Map<H, List<Double>> = buildLogData(
            rpm = constant(2000.0, 4), load = constant(50.0, 4),
            time = listOf(0.0, 1.0, 2.0, 3.0), stft = constant(1.06, 4),
            extras = mapOf(H.FUEL_CUT_HEADER to constant(0.0, 4))
        )
        val merged = FuelTrimAnalyzer.mergeAlignedLogs(listOf(fileA(), fileB()))
        val result = analyzeOneBin(merged, FuelTrimSettings(minimumSamples = 1))
        // A: t0 kept, t1-3 fuel cut. B: all 4 kept (no falling edge in B, no bleed).
        assertEquals(5, result.diagnostics[0][0].sampleCount)
        assertEquals(0, result.filterStats.first { it.label.startsWith("Fuel cut settle") }.samplesRemoved)
    }

    // ── 9. filter attribution: first drop wins ───────────────────────

    @Test
    fun `sample failing both closed loop and fuel cut counts once under closed loop`() {
        val n = 10
        val stft = constant(1.06, 5) + constant(1.20, 5)
        val bLr = constant(1.0, 5) + constant(0.0, 5)
        val bSa = constant(0.0, 5) + constant(1.0, 5)
        val result = analyzeOneBin(
            buildLogData(
                rpm = constant(2000.0, n), load = constant(50.0, n), stft = stft,
                extras = mapOf(H.LAMBDA_CONTROL_ACTIVE_HEADER to bLr, H.FUEL_CUT_HEADER to bSa)
            )
        )
        assertEquals(5, result.filterStats.first { it.label == "Closed loop" }.samplesRemoved)
        assertEquals(0, result.filterStats.first { it.label == "Fuel cut" }.samplesRemoved)
        assertEquals(5, result.samplesFilteredOut)
    }

    // ── 10-11. map switch detection and selection ────────────────────

    @Test
    fun `detectActiveMapSwitch returns the mode of finite values`() {
        val data = buildLogData(
            rpm = constant(2000.0, 6), load = constant(50.0, 6),
            extras = mapOf(
                H.MAP_SWITCH_HEADER to listOf(2.0, Double.NaN, 2.0, 2.0, Double.NaN, 2.0)
            )
        )
        assertEquals(2, FuelTrimAnalyzer.detectActiveMapSwitch(data))
        val detail = FuelTrimAnalyzer.detectActiveMapSwitchDetailed(data)!!
        assertEquals(setOf(2), detail.distinctIndices)
    }

    @Test
    fun `detectActiveMapSwitch returns null when the channel is absent`() {
        val data = buildLogData(rpm = constant(2000.0, 3), load = constant(50.0, 3))
        assertNull(FuelTrimAnalyzer.detectActiveMapSwitch(data))
    }

    @Test
    fun `detectActiveMapSwitch flags a mid-log switch change`() {
        val data = buildLogData(
            rpm = constant(2000.0, 5), load = constant(50.0, 5),
            extras = mapOf(H.MAP_SWITCH_HEADER to listOf(1.0, 1.0, 1.0, 2.0, 2.0))
        )
        val detail = FuelTrimAnalyzer.detectActiveMapSwitchDetailed(data)!!
        assertEquals(1, detail.index)
        assertEquals(setOf(1, 2), detail.distinctIndices)
    }

    // ── 12. mergeAlignedLogs carries the new channels ────────────────

    @Test
    fun `mergeAlignedLogs carries rk rka mapswitch and filter channels with NaN alignment`() {
        val withChannels = buildLogData(
            rpm = listOf(1000.0, 1100.0), load = listOf(20.0, 21.0),
            time = listOf(0.0, 1.0), stft = listOf(1.01, 1.02), ltft = listOf(1.0, 1.0),
            extras = mapOf(
                H.FUEL_MASS_REL_HEADER to listOf(18.6, 18.7),
                H.ADDITIVE_ADAPTATION_HEADER to listOf(0.0, 0.0),
                H.MAP_SWITCH_HEADER to listOf(2.0, 2.0),
                H.FUEL_CUT_HEADER to listOf(0.0, 1.0)
            )
        )
        val withoutChannels = buildLogData(
            rpm = listOf(2000.0), load = listOf(40.0),
            time = listOf(0.0), stft = listOf(1.03), longft = listOf(0.99)
        )
        val merged = FuelTrimAnalyzer.mergeAlignedLogs(listOf(withChannels, withoutChannels))

        assertEquals(listOf(18.6, 18.7), merged[H.FUEL_MASS_REL_HEADER]!!.take(2))
        assertTrue(merged[H.FUEL_MASS_REL_HEADER]!![2].isNaN(), "NaN-padded for file 2")
        assertEquals(listOf(2.0, 2.0), merged[H.MAP_SWITCH_HEADER]!!.take(2))
        assertTrue(merged[H.MAP_SWITCH_HEADER]!![2].isNaN())
        assertEquals(listOf(0.0, 1.0), merged[H.FUEL_CUT_HEADER]!!.take(2))
        assertTrue(merged[H.ADDITIVE_ADAPTATION_HEADER]!![2].isNaN())

        // per-file provenance channels
        assertEquals(listOf(0.0, 0.0, 1.0), merged[H.SOURCE_FILE_INDEX_HEADER])
        // rka logged in file 1, not in file 2 (per-file fact, sparse-safe)
        assertEquals(listOf(1.0, 1.0, 0.0), merged[H.RKA_LOGGED_HEADER])
        // file 1 LTFT = fra_w (flag 0); file 2 LTFT = longft1_w fallback (flag 1)
        assertEquals(listOf(0.0, 0.0, 1.0), merged[H.LTFT_FROM_LONGFT_HEADER])
        // canonical LTFT carries the resolved value from either source
        assertEquals(0.99, merged[H.LTFT_COLUMN_HEADER]!![2], 1e-12)
    }

    @Test
    fun `mergeAlignedLogs retains blend data and preserves the second file's unweighted row`() {
        val withBlend = buildLogData(
            rpm = listOf(2000.0, 2050.0), load = listOf(50.0, 51.0),
            extras = mapOf(
                H.ETHANOL_CONTENT_HEADER to listOf(25.0, 35.0),
                H.ROW_FUEL_BLEND_HEADER to listOf(30.0, 40.0),
                H.ROW_INTAKE_CAM_FACTOR_HEADER to listOf(0.0, 0.5),
            ),
        )
        val withoutBlend = buildLogData(rpm = listOf(2100.0), load = listOf(52.0))

        val merged = FuelTrimAnalyzer.mergeAlignedLogs(listOf(withBlend, withoutBlend))

        assertEquals(listOf(2000.0, 2050.0, 2100.0), merged[H.RPM_COLUMN_HEADER])
        assertEquals(listOf(25.0, 35.0, Double.NaN), merged[H.ETHANOL_CONTENT_HEADER])
        assertEquals(listOf(30.0, 40.0, Double.NaN), merged[H.ROW_FUEL_BLEND_HEADER])
        assertEquals(listOf(0.0, 0.5, Double.NaN), merged[H.ROW_INTAKE_CAM_FACTOR_HEADER])
    }

    // ── 13. settings migration ───────────────────────────────────────

    @Test
    fun `stored std_dev_limit_percent loads into outlierTolerancePercent and the carrier still corrects`() {
        assertEquals("support.InMemoryPreferencesFactory", System.getProperty("java.util.prefs.PreferencesFactory"))
        val rootPath = "com/tracqi/mxt/test_ft_bug6_${UUID.randomUUID().toString().replace("-", "")}"
        val rootNode = Preferences.userRoot().node(rootPath)
        try {
            rootNode.node("data/preferences/bin").put("file_path_key", "legacy.bin")
            rootNode.node("data/preferences/fueltrim").putDouble("std_dev_limit_percent", 25.0)
            rootNode.flush()

            TestCarFixture.unconfined().use { fixture ->
                fixture.controller.startup(legacyPrefsRoot = rootNode)
                val loaded = fixture.settings.loadFuelTrimSettings()
                assertEquals(25.0, loaded.outlierTolerancePercent)

                // The carrier cell corrects under the migrated settings too.
                val stft = constant(1.19, 16) + constant(0.95, 4)
                val result = analyzeOneBin(
                    buildLogData(rpm = constant(2000.0, 20), load = constant(50.0, 20), stft = stft),
                    loaded
                )
                assertFalse(result.diagnostics[0][0].rejected)
                assertTrue(result.diagnostics[0][0].correctionApplied > 10.0)
            }
        } finally {
            runCatching { rootNode.removeNode(); Preferences.userRoot().flush() }
        }
    }

    // ── bulk selection by map-switch index ───────────────────────────

    @Test
    fun `selectByMapSwitchIndex picks both fuels and all HO variants of one index`() {
        val metadata = listOf(
            "Rel fuel mass fac inj type corr HO1 Gasoline 2" to
                "InjSys_RelMCorHom1_MAP Gasoline 2 rl_w(%) vs nmot_w(1/min) = --",
            "Rel fuel mass fac inj type corr HO1 Ethanol 2" to
                "InjSys_RelMCorHom1_MAP Ethanol 2 rl_w(%) vs nmot_w(1/min) = --",
            "Rel fuel mass fac inj type corr HO2 Gasoline 2" to
                "InjSys_RelMCorHom2_MAP Gasoline 2 rl_w(%) vs nmot_w(1/min) = --",
            "Rel fuel mass fac inj type corr HO1 Gasoline 0" to
                "InjSys_RelMCorHom1_MAP Gasoline 0 rl_w(%) vs nmot_w(1/min) = --",
            "Rel fuel mass fac inj type corr HO2" to
                "InjSys_RelMCorHom2 rl_w(%) vs nmot_w(1/min) = --" // native, index -1
        ).map { (name, desc) -> RkwTableMetadata.parse(name, desc)!! }
        fun axis() = data.parser.xdf.AxisDefinition(
            id = "0", type = 0, address = 0x1000, indexCount = 1, sizeBits = 16,
            rowCount = 1, columnCount = 1, unit = "%", equation = "X", varId = "X",
            axisValues = emptyList()
        )
        val tables = metadata.map {
            RkwTableWithData(
                it,
                data.parser.xdf.TableDefinition(
                    tableName = it.tableName,
                    tableDescription = it.tableDescription,
                    xAxis = axis(), yAxis = axis(), zAxis = axis()
                ),
                domain.math.map.Map3d(arrayOf(1.0), arrayOf(1.0), arrayOf(arrayOf(1.0)))
            )
        }
        val selected = FuelTrimBulkApply.selectByMapSwitchIndex(tables, 2)
        assertEquals(
            setOf(
                "Rel fuel mass fac inj type corr HO1 Gasoline 2",
                "Rel fuel mass fac inj type corr HO1 Ethanol 2",
                "Rel fuel mass fac inj type corr HO2 Gasoline 2"
            ),
            selected
        )
        assertTrue(FuelTrimBulkApply.selectByMapSwitchIndex(tables, -1).isEmpty())
    }

    // ── sample-and-hold for sparse DS1 channels (Admiral ruling 4) ────

    @Test
    fun `DERIVED sparse rka is held between samples and pre-first-sample rows stay unknown`() {
        // DERIVED hand-picked rka: rows 0-4 (900 rpm) precede the file's first
        // rka sample → UNKNOWN; row 5 (1100 rpm) carries rka=1.5, rows 6-9 are
        // empty and must HOLD 1.5 (not fall back to a term of 1).
        // Held cell hand value: factor = ((18.6+1.5)/18.6)·1.002·0.99942
        //                              = 1.0821784 → +8.21784% on all 5 rows.
        // A skip/zero implementation would give (8.21784 + 4×0.141884)/5 ≈ +1.757%.
        val n = 10
        val rka = constant(Double.NaN, 5) + listOf(1.5) + constant(Double.NaN, 4)
        val result = FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(
            buildLogData(
                rpm = constant(900.0, 5) + constant(1100.0, 5),
                load = constant(20.0, n),
                stft = constant(1.002, n), ltft = constant(0.99942, n),
                extras = mapOf(
                    H.FUEL_MASS_REL_HEADER to constant(18.6, n),
                    H.ADDITIVE_ADAPTATION_HEADER to rka
                )
            ),
            doubleArrayOf(900.0, 1100.0), doubleArrayOf(20.0),
            settings = FuelTrimSettings(trimThresholdPercent = 1.0)
        )
        val heldCell = result.diagnostics[1][0]
        assertEquals(8.21784, heldCell.meanTrimPercent, 0.0005, "held rows use the last rka sample")
        assertFalse(heldCell.additiveAdaptationSuspect, "cell has known-rka contributions")
        // Pre-first-sample rows are UNKNOWN: a cell built only from them is marked.
        val unknownCell = result.diagnostics[0][0]
        assertEquals(0.141884, unknownCell.meanTrimPercent, 0.0005, "unknown rka contributes no term")
        assertTrue(unknownCell.additiveAdaptationSuspect, "only unknown-rka rows ⇒ marked")
    }

    @Test
    fun `sparse filter bits are held between samples but never across merged files`() {
        // File A: B_sa sampled 1.0 at t=0, then empty rows — held active, all
        // 4 rows dropped by the fuel-cut filter. File B never samples B_sa:
        // its rows stay unknown (no hold across the boundary) and are kept.
        fun fileA(): Map<H, List<Double>> = buildLogData(
            rpm = constant(2000.0, 4), load = constant(50.0, 4),
            time = listOf(0.0, 1.0, 2.0, 3.0), stft = constant(1.20, 4),
            extras = mapOf(H.FUEL_CUT_HEADER to listOf(1.0, Double.NaN, Double.NaN, Double.NaN))
        )
        fun fileB(): Map<H, List<Double>> = buildLogData(
            rpm = constant(2000.0, 4), load = constant(50.0, 4),
            time = listOf(0.0, 1.0, 2.0, 3.0), stft = constant(1.06, 4),
            extras = mapOf(H.FUEL_CUT_HEADER to constant(Double.NaN, 4))
        )
        val merged = FuelTrimAnalyzer.mergeAlignedLogs(listOf(fileA(), fileB()))
        val result = analyzeOneBin(merged, FuelTrimSettings(minimumSamples = 1))
        assertEquals(4, result.filterStats.first { it.label == "Fuel cut" }.samplesRemoved)
        assertEquals(4, result.diagnostics[0][0].sampleCount, "file B rows kept — no cross-file hold")
        assertEquals(6.0, result.diagnostics[0][0].meanTrimPercent, 0.01)
    }
}

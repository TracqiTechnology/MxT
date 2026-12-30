package domain.model.simulator.plant

import data.model.EcuPlatform
import domain.math.map.Map3d
import org.junit.jupiter.api.Test
import kotlin.math.abs
import kotlin.math.max
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pulls of an engine that takes 10° at 200 % load and 25 °C and loses 1° to knock for every degree over it, on every cylinder. */
class KnockHistoryTest {

    private fun pull(
        asked: Double,
        load: Double = 200.0,
        iat: Double = 25.0,
        lambda: Double = Double.NaN,
        ethanolPct: Double = Double.NaN,
        retardOverride: Double? = null
    ): LoggedWotPull {
        val retard = retardOverride ?: max(0.0, asked - 10.0)
        val rows = (0..90).map { i ->
            EngineLogSample(
                timeSec = i * 0.05, rpm = 2500.0 + 45.0 * i, throttlePct = 100.0, iatC = iat, actualLoadPct = load,
                actualLambda = lambda, ethanolPct = ethanolPct,
                timingDeg = asked - retard, maxKnockRetardDeg = retard, meanKnockRetardDeg = retard, gear = 3
            )
        }
        return LoggedWotPull(rows, 3, rows.first().rpm, rows.last().rpm, rows.last().timeSec, "p.csv")
    }

    /** This revision asked for 12°, the ones before it for 8 to 16°. */
    private val history = KnockHistory.of(listOf(listOf(pull(12.0), pull(12.0))) + listOf(16.0, 8.0, 14.0, 10.0, 15.0, 11.0).map { listOf(pull(it)) })

    @Test
    fun `a change of timing moves the retard as the car's own pulls did`() {
        fun expected(change: Double) = assertNotNull(history.expectedRetard(5000.0, 200.0, change, 25.0)).retardDeg
        assertEquals(2.0, expected(0.0), 0.7)
        assertEquals(5.0, expected(3.0), 1.0)
        assertEquals(0.0, expected(-3.0), 0.7)
        assertTrue(expected(3.0) > expected(1.0) + 1.0)
    }

    @Test
    fun `where the car has not been there is no expectation`() {
        assertNull(history.expectedRetard(5000.0, 300.0, 0.0, 25.0), "300 % load")
        assertNull(history.expectedRetard(1500.0, 200.0, 0.0, 25.0), "1500 rpm")
        assertNull(KnockHistory.of(listOf(listOf(pull(12.0)))).expectedRetard(5000.0, 200.0, 0.0, 25.0), "one pull")
        val unlogged = pull(12.0).let { p -> p.copy(samples = p.samples.map { it.copy(knockLogged = false, maxKnockRetardDeg = 0.0) }) }
        assertNull(KnockHistory.of(List(9) { listOf(unlogged) }).expectedRetard(5000.0, 200.0, 0.0, 25.0), "logs without knock channels")
    }

    @Test
    fun `the risk of a cell follows the expected retard`() {
        val cells = Array(2) { r -> Array(2) { l -> KnockCellStats(4000.0 + 1000 * r, 150.0 + 50 * l, 0, 0, 0.0, Double.NaN) } }
        val model = KnockEnvelopeModel(doubleArrayOf(4000.0, 5000.0), doubleArrayOf(150.0, 200.0), cells, doubleArrayOf(0.0, 0.0), history)
        fun level(change: Double) = model.assess(5000.0, 200.0, 12.0, 12.0 + change).level
        assertEquals(KnockRiskLevel.LOW, level(0.0), "2° expected")
        assertEquals(KnockRiskLevel.HIGH, level(3.0), "5° expected")
        assertEquals(KnockRiskLevel.LOW, level(-3.0))
        val cell = model.assess(5000.0, 200.0, 12.0, 15.0)
        assertTrue(cell.reason.startsWith("About ") && cell.reason.contains("with +3.0° timing"), cell.reason)
        assertEquals(assertNotNull(history.expectedRetard(5000.0, 200.0, 3.0, 25.0)).retardDeg, cell.expectedRetardDeg)
        assertNull(model.assess(5000.0, 300.0, 12.0, 15.0).expectedRetardDeg)
        assertEquals(KnockRiskLevel.HIGH, model.assess(5000.0, 300.0, 12.0, 15.0).level, "3° more at a load without logs keeps the old rule")
    }

    /** The same 12° at 45 °C took 4° more retard than at 5 °C: 0 and 4°. */
    @Test
    fun `hot air brings the knock that hot pulls had`() {
        val byAir = KnockHistory.of(
            List(8) { listOf(pull(10.0, iat = 5.0), pull(14.0, iat = 45.0).let { p -> p.copy(samples = p.samples.map { it.copy(timingDeg = 6.0) }) }) }
        )
        val cold = assertNotNull(byAir.expectedRetard(5000.0, 200.0, 0.0, 5.0)).retardDeg
        val hot = assertNotNull(byAir.expectedRetard(5000.0, 200.0, 0.0, 45.0)).retardDeg
        assertEquals(0.0, cold, 0.6)
        assertEquals(4.0, hot, 0.6)
    }

    /** From logs to the table: the pulls of this and earlier revisions, at the intake temperature the run is given. */
    @Test
    fun `the simulator's knock table comes from the pulls of the car's revisions`() {
        fun map(z: Double) = Map3d(arrayOf(50.0, 200.0), arrayOf(3000.0, 5000.0), Array(2) { arrayOf(z, z) })
        fun tune(timing: Double) = EcuCalibrationSnapshot(label = "$timing", platform = EcuPlatform.ME7, kfzw = map(timing), displacementLiters = 2.7, cylinders = 6)
        fun file(p: LoggedWotPull, n: Int) = p.samples.map { it.copy(sourceFile = "$n.csv", actualMapMbar = 2000.0, wgdcPct = 40.0, pedalPct = 100.0) }
        val earlier = listOf(16.0, 8.0, 14.0, 10.0, 15.0, 11.0).mapIndexed { i, asked ->
            val cold = 20.0 + i
            val warm = 30.0 - i
            RevisionPulls(
                5 - i,
                listOf(
                    pull(asked, iat = cold, retardOverride = max(0.0, asked - 10.0 + (cold - 25.0) * 0.1)),
                    pull(asked, iat = warm, retardOverride = max(0.0, asked - 10.0 + (warm - 25.0) * 0.1))
                )
            )
        }
        val plant = EnginePlantCalibrator.calibrate(file(pull(12.0), 1) + file(pull(12.0), 2), tune(12.0), earlier)
        fun cell(change: Double, iat: Double = 25.0) = ClosedLoopEngineSimulator.compareBins(plant, tune(12.0), tune(12.0 + change), SimulationConditions(iatC = iat))
            .knockAudit.singleOrNull { it.rpm == 5000.0 && it.loadPct == 200.0 }
        val more = assertNotNull(cell(3.0))
        assertEquals(KnockRiskLevel.HIGH, more.level)
        assertEquals(5.0, assertNotNull(more.expectedRetardDeg), 1.0)
        assertNull(cell(0.0), "2° expected")
        assertTrue(assertNotNull(cell(3.0, iat = 60.0)?.expectedRetardDeg) > assertNotNull(more.expectedRetardDeg) + 0.1, "hotter air")
        val alone = EnginePlantCalibrator.calibrate(file(pull(12.0), 1) + file(pull(12.0), 2), tune(12.0))
        assertNull(alone.knock.assess(5000.0, 200.0, 12.0, 15.0).expectedRetardDeg, "two pulls are too few")
    }

    /**
     * MBT is 6° over the base's 12°. Where the car knocks, the base keeps 10° (12° less 2°) and 3° more asked keeps 10° too
     * (15° less 5°): no more torque. Where it does not, 15° of 18° beats 12° by e^(0.00044 x (6² - 3²)) = 1.012.
     */
    @Test
    fun `timing the engine would knock away adds no torque`() {
        fun map(z: Double) = Map3d(arrayOf(50.0, 200.0), arrayOf(3000.0, 5000.0), Array(2) { arrayOf(z, z) })
        fun tune(timing: Double) = EcuCalibrationSnapshot(label = "$timing", platform = EcuPlatform.ME7, kfzw = map(timing), displacementLiters = 2.7, cylinders = 6)
        fun file(p: LoggedWotPull, n: Int) = p.samples.map { it.copy(sourceFile = "$n.csv", actualMapMbar = 2000.0, wgdcPct = 40.0, pedalPct = 100.0) }
        fun quietPull(asked: Double) = pull(asked).let { p ->
            p.copy(samples = p.samples.map { it.copy(timingDeg = asked, maxKnockRetardDeg = 0.0, meanKnockRetardDeg = 0.0) })
        }
        val plant = EnginePlantCalibrator.calibrate(file(pull(12.0), 1) + file(pull(12.0), 2), tune(12.0))
        val knocking = plant.copy(knock = plant.knock.copy(history = history))
        val quiet = plant.copy(
            knock = plant.knock.copy(
                history = KnockHistory.of(
                    listOf(listOf(quietPull(12.0), quietPull(12.0))) + listOf(16.0, 8.0, 14.0, 10.0, 15.0, 11.0).map { listOf(quietPull(it)) }
                )
            )
        )
        val conditions = SimulationConditions(iatC = 25.0)
        fun runs(on: EnginePlantModel, timing: Double) = ClosedLoopEngineSimulator.compareBins(on, tune(12.0), tune(timing), conditions)
        fun at5000(result: PullSimulationResult) = result.steps.first { it.rpm >= 5000.0 }
        fun gain(on: EnginePlantModel) = runs(on, 15.0).let { r ->
            val (base, more) = at5000(r.baseResult) to at5000(r.candidateResult)
            (more.torqueNm / more.rlTruePct) / (base.torqueNm / base.rlTruePct)
        }

        assertEquals(1.012, gain(quiet), 0.003)
        assertEquals(1.0, gain(knocking), 0.005)
        val knocked = runs(knocking, 15.0)
        assertEquals(2.0, at5000(knocked.baseResult).expectedKnockRetardDeg, 0.7)
        assertEquals(5.0, at5000(knocked.candidateResult).expectedKnockRetardDeg, 1.0)
        assertEquals(15.0, at5000(knocked.candidateResult).timingDeg, 1e-9, "the angle asked for, before the retard")

        // The torque fit already holds the base's knock: the base loses nothing more to it.
        val same = runs(knocking, 12.0)
        val without = runs(plant.copy(knock = plant.knock.copy(history = KnockHistory.of(emptyList()))), 12.0)
        assertEquals(same.baseResult.steps.map { it.torqueNm }, same.candidateResult.steps.map { it.torqueNm })
        assertEquals(without.baseResult.steps.map { it.torqueNm }, same.baseResult.steps.map { it.torqueNm })
    }

    /** Eight pulls at 8° and none with knock, at 160 % and no more. */
    @Test
    fun `pulls without knock do not vouch for a load or a timing none of them ran`() {
        val quiet = KnockHistory.of(List(8) { listOf(pull(8.0, load = 160.0)) })
        val cells = Array(2) { r -> Array(3) { l -> KnockCellStats(4000.0 + 1000 * r, 120.0 + 40 * l, if (l < 2) 20 else 0, 0, 0.0, 8.0) } }
        val model = KnockEnvelopeModel(doubleArrayOf(4000.0, 5000.0), doubleArrayOf(120.0, 160.0, 200.0), cells, doubleArrayOf(160.0, 160.0), quiet)
        assertEquals(KnockRiskLevel.LOW, model.assess(5000.0, 160.0, 8.0, 9.0).level, "1° more where eight pulls had none")
        val untriedTiming = model.assess(5000.0, 160.0, 8.0, 12.0)
        assertEquals(KnockRiskLevel.HIGH, untriedTiming.level, "4° more than any pull had")
        assertTrue("no knock-free precedent" in untriedTiming.reason, untriedTiming.reason)
        val untriedLoad = model.assess(5000.0, 190.0, 8.0, 10.0)
        assertEquals(KnockRiskLevel.HIGH, untriedLoad.level, "2° more at 30 % over the highest load logged")
        assertTrue("above max logged load" in untriedLoad.reason, untriedLoad.reason)
    }

    /** The tune was turned down to 160 % for the base revision; the eight before it ran 8° at 200 % without knock. */
    @Test
    fun `a load that earlier revisions ran without knock is not an untried one`() {
        val history = KnockHistory.of(List(2) { listOf(pull(8.0, load = 160.0)) } + List(8) { listOf(pull(8.0)) })
        val cells = Array(2) { r -> Array(3) { l -> KnockCellStats(4000.0 + 1000 * r, 120.0 + 40 * l, if (l < 2) 20 else 0, 0, 0.0, 8.0) } }
        val model = KnockEnvelopeModel(doubleArrayOf(4000.0, 5000.0), doubleArrayOf(120.0, 160.0, 200.0), cells, doubleArrayOf(160.0, 160.0), history)
        assertEquals(KnockRiskLevel.LOW, model.assess(5000.0, 200.0, 8.0, 8.0).level)
        assertEquals(KnockRiskLevel.MODERATE, model.assess(5000.0, 230.0, 8.0, 8.0).level, "30 % over what any of them ran")
    }

    /** 12° at 125 % says nothing about 12° at 160 %, where no pull had more than 8°. */
    @Test
    fun `timing that only a lower load ran is untried`() {
        val history = KnockHistory.of(List(8) { listOf(pull(8.0, load = 160.0), pull(12.0, load = 125.0).let { p -> p.copy(samples = p.samples.map { it.copy(timingDeg = 12.0, maxKnockRetardDeg = 0.0, meanKnockRetardDeg = 0.0) }) }) })
        val cells = Array(2) { r -> Array(2) { l -> KnockCellStats(4000.0 + 1000 * r, 120.0 + 40 * l, 20, 0, 0.0, 8.0) } }
        val model = KnockEnvelopeModel(doubleArrayOf(4000.0, 5000.0), doubleArrayOf(120.0, 160.0), cells, doubleArrayOf(160.0, 160.0), history)
        assertEquals(KnockRiskLevel.HIGH, model.assess(5000.0, 160.0, 8.0, 12.0).level)
    }

    @Test
    fun `no measured lambda still flags a lambda shift over threshold without changing the retard`() {
        val baseline = assertNotNull(history.expectedRetard(5000.0, 200.0, 0.0, 25.0))
        val leaner = assertNotNull(history.expectedRetard(5000.0, 200.0, 0.0, 25.0, lambdaChange = 0.05))
        assertEquals(baseline.retardDeg, leaner.retardDeg, 0.0)
        assertEquals(setOf(KnockInput.LAMBDA), leaner.heldAsLogged)
        val richer = assertNotNull(history.expectedRetard(5000.0, 200.0, 0.0, 25.0, lambdaChange = -0.05))
        assertEquals(baseline.retardDeg, richer.retardDeg, 0.0)
        assertEquals(setOf(KnockInput.LAMBDA), richer.heldAsLogged)
        val atThreshold = assertNotNull(history.expectedRetard(5000.0, 200.0, 0.0, 25.0, lambdaChange = KnockHistory.LAMBDA_THRESHOLD))
        assertEquals(baseline.retardDeg, atThreshold.retardDeg, 0.0)
        assertEquals(emptySet(), atThreshold.heldAsLogged)
    }

    @Test
    fun `ethanol what-if compares against logged ethanol or reference ethanol and stays silent without override`() {
        val e50History = KnockHistory.of(List(8) { listOf(pull(12.0, ethanolPct = 50.0)) })
        val e50Base = assertNotNull(e50History.expectedRetard(5000.0, 200.0, 0.0, 25.0))
        assertEquals(emptySet(), e50Base.heldAsLogged)
        val e54 = assertNotNull(e50History.expectedRetard(5000.0, 200.0, 0.0, 25.0, ethanolPct = 54.0, refEthanolPct = 10.0))
        assertEquals(e50Base.retardDeg, e54.retardDeg, 0.0)
        assertEquals(emptySet(), e54.heldAsLogged, "within 5 % of logged E50 even though >5 % off ref E10")
        val e85OnE50 = assertNotNull(e50History.expectedRetard(5000.0, 200.0, 0.0, 25.0, ethanolPct = 85.0, refEthanolPct = 10.0))
        assertEquals(e50Base.retardDeg, e85OnE50.retardDeg, 0.0)
        assertEquals(setOf(KnockInput.ETHANOL), e85OnE50.heldAsLogged)

        val unloggedBase = assertNotNull(history.expectedRetard(5000.0, 200.0, 0.0, 25.0))
        val e85 = assertNotNull(history.expectedRetard(5000.0, 200.0, 0.0, 25.0, ethanolPct = 85.0, refEthanolPct = 10.0))
        assertEquals(unloggedBase.retardDeg, e85.retardDeg, 0.0)
        assertEquals(setOf(KnockInput.ETHANOL), e85.heldAsLogged)
        val e12 = assertNotNull(history.expectedRetard(5000.0, 200.0, 0.0, 25.0, ethanolPct = 12.0, refEthanolPct = 10.0))
        assertEquals(unloggedBase.retardDeg, e12.retardDeg, 0.0)
        assertEquals(emptySet(), e12.heldAsLogged)
        val both = assertNotNull(history.expectedRetard(5000.0, 200.0, 0.0, 25.0, lambdaChange = 0.05, ethanolPct = 85.0, refEthanolPct = 10.0))
        assertEquals(unloggedBase.retardDeg, both.retardDeg, 0.0)
        assertEquals(setOf(KnockInput.LAMBDA, KnockInput.ETHANOL), both.heldAsLogged)
    }

    /** Same BIN on both sides, no what-if, on a plant whose modelled lambda is >0.02 off the logs: nothing flagged. */
    @Test
    fun `same BIN with modelled lambda off the logs reports nothing held as logged`() {
        fun map(z: Double) = Map3d(arrayOf(50.0, 200.0), arrayOf(3000.0, 5000.0), Array(2) { arrayOf(z, z) })
        fun tune(krkte: Double = 0.08) = EcuCalibrationSnapshot(
            label = "base", platform = EcuPlatform.ME7, kfzw = map(12.0), krkte = krkte, displacementLiters = 2.7, cylinders = 6
        )
        fun file(p: LoggedWotPull, n: Int) = p.samples.map {
            it.copy(sourceFile = "$n.csv", actualMapMbar = 2000.0, wgdcPct = 40.0, pedalPct = 100.0, targetLambda = 0.80)
        }
        val base = tune()
        val earlier = listOf(16.0, 8.0, 14.0, 10.0, 15.0, 11.0).mapIndexed { i, asked ->
            RevisionPulls(5 - i, listOf(pull(asked, lambda = 0.80), pull(asked, lambda = 0.80)))
        }
        val rawPlant = EnginePlantCalibrator.calibrate(file(pull(12.0, lambda = 0.80), 1) + file(pull(12.0, lambda = 0.80), 2), base, earlier)
        // Skew baseTrimFactorGrid so open-loop predictedLambda is 0.80 * 1.15 = 0.92 (+0.12 off logged 0.80).
        val skewedTrim = Array(rawPlant.fueling.baseTrimFactorGrid.size) { row ->
            DoubleArray(rawPlant.fueling.baseTrimFactorGrid[row].size) { 1.15 }
        }
        val plant = rawPlant.copy(
            fueling = rawPlant.fueling.copy(baseTrimFactorGrid = skewedTrim, hasWidebandClosedLoopWot = false)
        )

        val same = ClosedLoopEngineSimulator.compareBins(plant, base, base, SimulationConditions(iatC = 25.0))
        assertTrue(same.candidateResult.steps.any { abs(it.predictedLambda - 0.80) > KnockHistory.LAMBDA_THRESHOLD * 3 })
        assertTrue(same.candidateResult.steps.any { it.expectedKnockRetardDeg > 0.0 })
        assertEquals(emptySet(), same.candidateResult.knockHeldAsLogged)
        assertEquals(emptySet(), same.baseResult.knockHeldAsLogged)

        // Car with no measured lambda whose candidate runs leaner than threshold flags LAMBDA with unchanged retard.
        val noLambdaPlant = EnginePlantCalibrator.calibrate(
            file(pull(12.0), 1) + file(pull(12.0), 2), base,
            listOf(16.0, 8.0, 14.0, 10.0, 15.0, 11.0).mapIndexed { i, asked -> RevisionPulls(5 - i, listOf(pull(asked), pull(asked))) }
        ).let { p -> p.copy(fueling = p.fueling.copy(hasWidebandClosedLoopWot = false)) }
        val leaner = ClosedLoopEngineSimulator.compareBins(noLambdaPlant, base, tune(krkte = 0.07), SimulationConditions(iatC = 25.0))
        assertEquals(setOf(KnockInput.LAMBDA), leaner.candidateResult.knockHeldAsLogged)
        assertEquals(
            leaner.baseResult.steps.map { it.expectedKnockRetardDeg },
            leaner.candidateResult.steps.map { it.expectedKnockRetardDeg }
        )
    }

    @Test
    fun `quiet, flat-input and confounded histories return the last revision retard without guessing a slope`() {
        val quiet = KnockHistory.of(List(8) { listOf(pull(12.0, load = 200.0, iat = 25.0, retardOverride = 0.0)) })
        assertEquals(0.0, assertNotNull(quiet.expectedRetard(5000.0, 200.0, 3.0, 25.0)).retardDeg, 1e-9)
        assertEquals(0.0, assertNotNull(quiet.expectedRetard(5000.0, 220.0, 0.0, 45.0)).retardDeg, 1e-9)

        val flat = KnockHistory.of(List(8) { listOf(pull(12.0, load = 200.0, iat = 25.0, retardOverride = 2.5)) })
        assertEquals(2.5, assertNotNull(flat.expectedRetard(5000.0, 200.0, 3.0, 45.0)).retardDeg, 1e-9)

        // Flat inputs across revisions where the newest revision logged a different retard than earlier ones:
        // identical timing, load and IAT supply no slope, so the prediction must equal the newest revision's retard.
        val flatNewestKnocked = KnockHistory.of(
            listOf(listOf(pull(12.0, load = 200.0, iat = 25.0, retardOverride = 4.0))) +
                List(7) { listOf(pull(12.0, load = 200.0, iat = 25.0, retardOverride = 0.0)) }
        )
        assertEquals(4.0, assertNotNull(flatNewestKnocked.expectedRetard(5000.0, 200.0, 0.0, 25.0)).retardDeg, 1e-9)
        assertEquals(4.0, assertNotNull(flatNewestKnocked.expectedRetard(5000.0, 200.0, 3.0, 45.0)).retardDeg, 1e-9)

        val flatNewestQuiet = KnockHistory.of(
            listOf(listOf(pull(12.0, load = 200.0, iat = 25.0, retardOverride = 0.0))) +
                List(7) { listOf(pull(12.0, load = 200.0, iat = 25.0, retardOverride = 4.0)) }
        )
        assertEquals(0.0, assertNotNull(flatNewestQuiet.expectedRetard(5000.0, 200.0, 0.0, 25.0)).retardDeg, 1e-9)
        assertEquals(0.0, assertNotNull(flatNewestQuiet.expectedRetard(5000.0, 200.0, 3.0, 45.0)).retardDeg, 1e-9)

        // Real-log scatter within flat-input tolerance (<= 0.75 deg timing, <= 5 % load, <= 5 deg C IAT) still
        // returns the newest revision's retard directly rather than fitting a slope or blending older revisions.
        val flatWithinScatter = KnockHistory.of(
            listOf(listOf(pull(12.5, load = 203.0, iat = 28.0, retardOverride = 4.0))) +
                List(7) { listOf(pull(12.0, load = 200.0, iat = 25.0, retardOverride = 0.0)) }
        )
        assertEquals(4.0, assertNotNull(flatWithinScatter.expectedRetard(5000.0, 203.0, 0.0, 28.0)).retardDeg, 1e-9)
        assertEquals(4.0, assertNotNull(flatWithinScatter.expectedRetard(5000.0, 203.0, 3.0, 45.0)).retardDeg, 1e-9)

        // Older revisions knocked more at lower timing (e.g. before a fuel change): negative slope is clamped to 0,
        // so advancing timing does not predict less retard and the level stays close to the newest revision.
        val confounded = KnockHistory.of(
            listOf(listOf(pull(14.0, retardOverride = 1.0), pull(14.0, retardOverride = 1.0))) +
                List(6) { listOf(pull(10.0, retardOverride = 4.0)) }
        )
        val atZero = assertNotNull(confounded.expectedRetard(5000.0, 200.0, 0.0, 25.0)).retardDeg
        val atPlusTwo = assertNotNull(confounded.expectedRetard(5000.0, 200.0, 2.0, 25.0)).retardDeg
        assertEquals(atZero, atPlusTwo, 1e-6)
        assertTrue(atZero < 2.0, "expected newest revision to outweigh older revisions, got $atZero")
    }

    /**
     * Eight quiet 12 deg pulls (0 deg retard, 18 deg MBT) and a 15 deg candidate (+3 deg > 2.5 deg untried):
     * expected retard stays 0 deg, HIGH/untried risk is kept, and torque/load gains e^(0.00044 * (6^2 - 3^2)) = 1.012.
     */
    @Test
    fun `quiet history keeps expected retard zero and torque gain intact on an untried timing advance`() {
        fun map(z: Double) = Map3d(arrayOf(50.0, 200.0), arrayOf(3000.0, 5000.0), Array(2) { arrayOf(z, z) })
        fun tune(timing: Double) = EcuCalibrationSnapshot(label = "$timing", platform = EcuPlatform.ME7, kfzw = map(timing), displacementLiters = 2.7, cylinders = 6)
        fun file(p: LoggedWotPull, n: Int) = p.samples.map { it.copy(sourceFile = "$n.csv", actualMapMbar = 2000.0, wgdcPct = 40.0, pedalPct = 100.0) }
        val quietPull = pull(12.0, load = 200.0, iat = 25.0, retardOverride = 0.0)
        val plant = EnginePlantCalibrator.calibrate(file(quietPull, 1) + file(quietPull, 2), tune(12.0)).let { p ->
            p.copy(knock = p.knock.copy(history = KnockHistory.of(List(8) { listOf(quietPull) })))
        }
        val comparison = ClosedLoopEngineSimulator.compareBins(plant, tune(12.0), tune(15.0), SimulationConditions(iatC = 25.0))
        val baseAt5000 = comparison.baseResult.steps.first { it.rpm >= 5000.0 }
        val candAt5000 = comparison.candidateResult.steps.first { it.rpm >= 5000.0 }
        assertEquals(0.0, candAt5000.expectedKnockRetardDeg, 1e-9)
        assertEquals(KnockRiskLevel.HIGH, candAt5000.knockRisk)
        assertTrue(assertNotNull(plant.knock.history.expectedRetard(5000.0, 200.0, 3.0, 25.0)).untried)
        val gain = (candAt5000.torqueNm / candAt5000.rlTruePct) / (baseAt5000.torqueNm / baseAt5000.rlTruePct)
        assertEquals(1.012, gain, 0.003)
    }

    @Test
    fun `cautious rating lifts borderline advance to HIGH with short margin copy and keeps expected retard`() {
        val flatBorderline = KnockHistory.of(List(8) { listOf(pull(12.0, load = 200.0, iat = 25.0, retardOverride = 2.5)) })
        val cells = Array(2) { r -> Array(2) { l -> KnockCellStats(4000.0 + 1000 * r, 150.0 + 50 * l, 20, 0, 0.0, 12.0) } }
        val model = KnockEnvelopeModel(doubleArrayOf(4000.0, 5000.0), doubleArrayOf(150.0, 200.0), cells, doubleArrayOf(200.0, 200.0), flatBorderline)

        // +2.0 deg on flat 2.5 deg history keeps expectedRetardDeg = 2.5 deg while the cautious rating lifts level to HIGH
        // with the short margin sentence (no second retard figure and no slope explanation).
        val lifted = model.assess(5000.0, 200.0, 12.0, 14.0)
        assertEquals(2.5, assertNotNull(lifted.expectedRetardDeg), 1e-9)
        assertEquals(KnockRiskLevel.HIGH, lifted.level)
        assertEquals("Little knock margin in this car's pulls near this speed and load", lifted.reason)

        // With no timing change it stays LOW with the original sentence.
        val unchanged = model.assess(5000.0, 200.0, 12.0, 12.0)
        assertEquals(2.5, assertNotNull(unchanged.expectedRetardDeg), 1e-9)
        assertEquals(KnockRiskLevel.LOW, unchanged.level)
        assertEquals("About 2.5° retard expected, from this car's pulls near this speed and load", unchanged.reason)

        // End-to-end through ClosedLoopEngineSimulator.compareBins: the Simulate knock audit reports HIGH with the short
        // margin sentence and 2.5 deg expected retard, and stays clear with no timing change.
        fun map(z: Double) = Map3d(arrayOf(50.0, 200.0), arrayOf(3000.0, 5000.0), Array(2) { arrayOf(z, z) })
        fun tune(timing: Double) = EcuCalibrationSnapshot(label = "$timing", platform = EcuPlatform.ME7, kfzw = map(timing), displacementLiters = 2.7, cylinders = 6)
        fun file(p: LoggedWotPull, n: Int) = p.samples.map { it.copy(sourceFile = "$n.csv", actualMapMbar = 2000.0, wgdcPct = 40.0, pedalPct = 100.0) }
        val borderlinePull = pull(12.0, load = 200.0, iat = 25.0, retardOverride = 2.5)
        val plant = EnginePlantCalibrator.calibrate(file(borderlinePull, 1) + file(borderlinePull, 2), tune(12.0)).let { p ->
            p.copy(knock = p.knock.copy(history = flatBorderline))
        }
        val advanced = ClosedLoopEngineSimulator.compareBins(plant, tune(12.0), tune(14.0), SimulationConditions(iatC = 25.0))
        val auditCell = assertNotNull(advanced.knockAudit.singleOrNull { it.rpm == 5000.0 && it.loadPct == 200.0 })
        assertEquals(KnockRiskLevel.HIGH, auditCell.level)
        assertEquals(2.5, assertNotNull(auditCell.expectedRetardDeg), 1e-9)
        assertEquals("Little knock margin in this car's pulls near this speed and load", auditCell.reason)

        val same = ClosedLoopEngineSimulator.compareBins(plant, tune(12.0), tune(12.0), SimulationConditions(iatC = 25.0))
        assertNull(same.knockAudit.singleOrNull { it.rpm == 5000.0 && it.loadPct == 200.0 })
    }
}

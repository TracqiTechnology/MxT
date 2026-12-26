package domain.model.optimizer

import data.model.EcuPlatform
import data.parser.med17log.Med17LogParser
import domain.model.optimizer.OptimizerCalculator.WotLogEntry
import domain.model.simulator.Me7Simulator
import domain.model.simulator.Me7Simulator.ErrorSource
import domain.model.simulator.Me7Simulator.SimulationResult
import domain.model.simulator.MechanicalLimitDetector
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The signal chain's counts and kickers on small hand-built WOT sets. Every expected count is
 * the number of rows built to fail the check, not a call of the check.
 */
class SignalChainTest {

    private val ldrxn = 100.0   // 0.95 * 100 = 95: easy boundaries
    private val tolerance = 30.0

    private fun row(
        rpm: Double = 4000.0, rlsol: Double = 100.0, rl: Double = 100.0, pvds: Double = 2000.0, actual: Double = 2000.0
    ) = WotLogEntry(
        rpm = rpm, requestedLoad = rlsol, actualLoad = rl, requestedMap = pvds, actualMap = actual,
        barometricPressure = 1000.0, wgdc = 50.0, throttleAngle = 90.0
    )

    private fun result(
        entries: List<WotLogEntry>,
        sims: List<SimulationResult> = emptyList(),
        boostChannel: String? = null,
        diagnosis: OptimizerCalculator.ChainDiagnosis = OptimizerCalculator.ChainDiagnosis(),
        refusal: String? = null,
        limits: MechanicalLimitDetector.MechanicalLimits = MechanicalLimitDetector.MechanicalLimits()
    ) = OptimizerCalculator.OptimizerResult(
        suggestedKfldrl = null, suggestedKfldimx = null, kfpbrkMultipliers = null,
        pressureErrors = emptyList(), loadErrors = emptyList(), warnings = emptyList(),
        wotEntries = entries, simulationResults = sims, boostChannel = boostChannel,
        chainDiagnosis = diagnosis, kfldrlRefusal = refusal, mechanicalLimits = limits,
        ldrxnTarget = ldrxn, toleranceMbar = tolerance
    )

    private fun chain(r: OptimizerCalculator.OptimizerResult, platform: EcuPlatform): SignalChain.Chain {
        val outcome = SignalChain.build(r, platform)
        assertIs<SignalChain.Outcome.Ready>(outcome)
        return outcome.chain
    }

    private fun SignalChain.Chain.link(id: SignalChain.LinkId) = links.single { it.id == id }

    @Test
    fun `a row both capped and short on boost counts against both MED17 links`() {
        val entries = listOf(
            row(rlsol = 90.0, actual = 1900.0),   // capped (90 < 95) and 100 mbar off
            row(),                                // fine
            row(),                                // fine
            row()                                 // fine
        )
        val chain = chain(result(entries), EcuPlatform.MED17)
        assertEquals(3, chain.link(SignalChain.LinkId.TORQUE).okRows)
        assertEquals(3, chain.link(SignalChain.LinkId.BOOST).okRows)
        assertEquals(4, chain.link(SignalChain.LinkId.BOOST).totalRows)
    }

    @Test
    fun `MED17 torque check is judged from 3500 rpm and strictly below 95 percent of LDRXN`() {
        val entries = listOf(
            row(rpm = 3500.0, rlsol = 94.99),   // capped: at the ramp rpm, just under
            row(rpm = 3499.9, rlsol = 10.0),    // below the ramp: not judged
            row(rpm = 5000.0, rlsol = 95.0),    // exactly 95 %: not below
            row(rpm = 5000.0, rlsol = 95.01)    // above
        )
        val torque = chain(result(entries), EcuPlatform.MED17).link(SignalChain.LinkId.TORQUE)
        // The row below 3500 rpm is not checked: it is neither OK nor failing, so it is not counted.
        assertEquals(2, torque.okRows)
        assertEquals(3, torque.totalRows)
    }

    @Test
    fun `MED17 boost check is two-sided and inclusive at the tolerance`() {
        val entries = listOf(
            row(pvds = 2000.0, actual = 1970.0),  // 30 below: at the tolerance, OK
            row(pvds = 2000.0, actual = 2030.0),  // 30 above: OK
            row(pvds = 2000.0, actual = 1969.9),  // 30.1 below: off
            row(pvds = 2000.0, actual = 2030.1)   // 30.1 above: off (overshoot is judged on MED17)
        )
        val boost = chain(result(entries), EcuPlatform.MED17).link(SignalChain.LinkId.BOOST)
        assertEquals(2, boost.okRows)
    }

    @Test
    fun `MED17 names the measured boost channel the logs had`() {
        val entries = listOf(row())
        val pvdg1 = chain(result(entries, boostChannel = Med17LogParser.BOOST_FROM_PVDG1), EcuPlatform.MED17)
        val psrg = chain(result(entries, boostChannel = Med17LogParser.BOOST_FROM_PSRG), EcuPlatform.MED17)
        assertEquals(listOf("LDRXN", "rlsol", "pvds_w", "pvdg1_w", "rl_w"), pvdg1.nodes.map { it.signal })
        assertEquals(listOf("LDRXN", "rlsol", "pvds_w", "psrg_w", "rl_w"), psrg.nodes.map { it.signal })
        assertEquals("psrg_w", psrg.link(SignalChain.LinkId.BOOST).to)
        assertTrue(psrg.link(SignalChain.LinkId.BOOST).series.any { it.name.startsWith("psrg_w") })
    }

    @Test
    fun `MED17 chain has two checked links and two adapted steps`() {
        val chain = chain(result(listOf(row())), EcuPlatform.MED17)
        assertEquals(listOf(true, false, true, false), chain.steps.map { it is SignalChain.Step.Checked })
        assertEquals(listOf(SignalChain.LinkId.TORQUE, SignalChain.LinkId.BOOST), chain.links.map { it.id })
        assertEquals(SignalChain.MED17_ADAPTED_NOTE, chain.adaptedNote)
    }

    @Test
    fun `no WOT rows is an explicit empty state and Motronic is unsupported`() {
        assertEquals(SignalChain.Outcome.NoData, SignalChain.build(result(emptyList()), EcuPlatform.MED17))
        assertEquals(SignalChain.Outcome.NoData, SignalChain.build(result(emptyList()), EcuPlatform.ME7))
        val motronic = SignalChain.build(result(listOf(row())), EcuPlatform.MOTRONIC)
        assertEquals(SignalChain.Outcome.Unsupported(SignalChain.MOTRONIC_UNSUPPORTED), motronic)
    }

    @Test
    fun `the structure before any log has the links and maps but no counts, and none for Motronic`() {
        val me7 = SignalChain.structure(EcuPlatform.ME7)!!
        assertEquals(listOf("LDRXN", "rlsol", "pssol", "pvdks_w", "rl_w"), me7.nodes.map { it.signal })
        assertEquals(listOf("KFMIOP", "KFMIRL"), me7.link(SignalChain.LinkId.TORQUE).maps)
        assertEquals(listOf(0), me7.links.map { it.totalRows }.distinct())
        assertNull(me7.headline)
        val med17 = SignalChain.structure(EcuPlatform.MED17) { if (it == SignalChain.MapKey.KFMIOP) "KFLMIOP" else it.name }!!
        assertEquals(listOf("KFLMIOP", "KFMIRL"), med17.link(SignalChain.LinkId.TORQUE).maps)
        assertEquals(2, med17.links.size)
        assertNull(SignalChain.structure(EcuPlatform.MOTRONIC))
    }

    @Test
    fun `headline is the mean rl_w against LDRXN`() {
        val entries = listOf(row(rl = 90.0), row(rl = 100.0), row(rl = 95.0))
        val headline = chain(result(entries), EcuPlatform.MED17).headline!!
        assertEquals(95.0, headline.averageLoad, 1e-9)
        assertEquals("Average load reached 95.0 % of the 100 % target", headline.text)
    }

    @Test
    fun `headline averages rl_w even where the log also has rl`() {
        // An ME7 log with rl: actualLoad is rl (the other checks use it), the headline still reads rl_w.
        val entries = listOf(row(rl = 50.0).copy(engineLoadRlW = 90.0), row(rl = 50.0).copy(engineLoadRlW = 110.0))
        assertEquals(100.0, chain(result(entries), EcuPlatform.ME7).headline!!.averageLoad, 1e-9)
    }

    @Test
    fun `a link with no applicable row has no percent, no fix and no kicker even when others fail`() {
        // All rows below 3500 rpm: Torque applies to none. Boost fails on every row.
        val entries = List(5) { row(rpm = 3000.0, actual = 1000.0) }
        val chain = chain(result(entries), EcuPlatform.MED17)
        val torque = chain.link(SignalChain.LinkId.TORQUE)
        assertEquals(0, torque.totalRows)
        assertFalse(torque.needsFix)
        assertNull(torque.kicker)
        assertEquals(SignalChain.Kicker.FIX_FIRST, chain.link(SignalChain.LinkId.BOOST).kicker)
        assertTrue(torque.finding.startsWith("No WOT row is at or above 3500 rpm"))
    }

    @Test
    fun `kickers - a link at 80 percent has none, below it the dominant link is Fix first and the other Then`() {
        // torque: 4 of 10 capped = 60 % OK; boost: 2 of 10 off = 80 % OK (not below 80)
        val torqueBad = List(4) { row(rlsol = 50.0) }
        val boostBad = List(2) { row(actual = 1000.0) }
        val good = List(4) { row() }
        val atEighty = chain(result(torqueBad + boostBad + good), EcuPlatform.MED17)
        assertEquals(60.0, atEighty.link(SignalChain.LinkId.TORQUE).okPercent, 1e-9)
        assertEquals(80.0, atEighty.link(SignalChain.LinkId.BOOST).okPercent, 1e-9)
        assertEquals(SignalChain.Kicker.FIX_FIRST, atEighty.link(SignalChain.LinkId.TORQUE).kicker)
        assertNull(atEighty.link(SignalChain.LinkId.BOOST).kicker)

        // torque: 3 of 10 capped = 70 %; boost: 5 of 10 off = 50 %: boost first, torque then
        val both = chain(
            result(List(3) { row(rlsol = 50.0) } + List(5) { row(actual = 1000.0) } + List(2) { row() }),
            EcuPlatform.MED17
        )
        assertEquals(SignalChain.Kicker.FIX_FIRST, both.link(SignalChain.LinkId.BOOST).kicker)
        assertEquals(SignalChain.Kicker.THEN, both.link(SignalChain.LinkId.TORQUE).kicker)
    }

    @Test
    fun `Fix first follows the diagnosis' dominant link when it needs a fix`() {
        // torque 60 % OK, boost 50 % OK; the diagnosis (masked counts) calls torque dominant.
        val entries = List(4) { row(rlsol = 50.0) } + List(2) { row(actual = 1000.0) } + List(4) { row() }
        val boostWorse = entries + List(3) { row(actual = 1000.0) }
        val r = result(boostWorse, diagnosis = OptimizerCalculator.ChainDiagnosis(dominantError = ErrorSource.TORQUE_CAPPED))
        val chain = chain(r, EcuPlatform.MED17)
        assertTrue(chain.link(SignalChain.LinkId.BOOST).okPercent < chain.link(SignalChain.LinkId.TORQUE).okPercent)
        assertEquals(SignalChain.Kicker.FIX_FIRST, chain.link(SignalChain.LinkId.TORQUE).kicker)
        assertEquals(SignalChain.Kicker.THEN, chain.link(SignalChain.LinkId.BOOST).kicker)
    }

    @Test
    fun `percent is never shown as 100 while a row fails nor 0 while one passes`() {
        val failing = SignalChain.Link(
            SignalChain.LinkId.BOOST, "Boost", emptyList(), "a", "b", "mbar", 999, 1000, null, "", "", emptyList(), emptyList(), null
        )
        assertEquals(99, failing.okPercentShown)
        assertEquals(1, failing.copy(okRows = 1, totalRows = 1000).okPercentShown)
        assertEquals(100, failing.copy(okRows = 1000).okPercentShown)
        assertEquals(0, failing.copy(okRows = 0).okPercentShown)
    }

    // ── ME7 / MED9: per-row checks independent of each other ─────────

    private fun sim(
        rpm: Double = 4000.0,
        torqueLimited: Boolean = false,
        pssolError: Double = 0.0,
        boostError: Double = 0.0,
        ve: Double = 1.0,
        simulatedRl: Double = 100.0,
        actualRl: Double = 100.0,
        dominant: ErrorSource = ErrorSource.ON_TARGET
    ) = SimulationResult(
        rpm = rpm, ldrxnTarget = ldrxn, rlsol = 100.0, torqueLimited = torqueLimited, torqueHeadroom = 0.0,
        simulatedPssol = 2000.0, actualPssol = 2000.0, pssolError = pssolError, simulatedPlsol = 0.0,
        actualPvdks = 2000.0, boostError = boostError, predictedWgdc = 0.0, actualWgdc = 0.0, kfldrlCorrection = 0.0,
        simulatedRlFromPressure = simulatedRl, actualRl = actualRl, kfpbrkCorrectionFactor = ve,
        dominantError = dominant, totalLoadDeficit = 0.0
    )

    @Test
    fun `ME7 counts a row against every link it fails, not only the first`() {
        // One row fails all four checks; its dominantError is only TORQUE_CAPPED.
        val sims = listOf(
            sim(torqueLimited = true, pssolError = 100.0, boostError = 200.0, ve = 1.5, dominant = ErrorSource.TORQUE_CAPPED),
            sim(), sim(), sim()
        )
        val chain = chain(result(List(4) { row() }, sims), EcuPlatform.ME7)
        assertEquals(
            listOf(SignalChain.LinkId.TORQUE, SignalChain.LinkId.PLSOL, SignalChain.LinkId.BOOST, SignalChain.LinkId.VE),
            chain.links.map { it.id }
        )
        assertEquals(listOf(3, 3, 3, 3), chain.links.map { it.okRows })
    }

    @Test
    fun `ME7 check boundaries are the simulator's thresholds`() {
        val sims = listOf(
            sim(pssolError = 30.0), sim(pssolError = -30.0),            // at 30 mbar: OK
            sim(pssolError = 30.1), sim(pssolError = -30.1),            // off
            sim(boostError = 50.0), sim(boostError = -500.0),           // 50 short is OK, overshoot is not judged
            sim(boostError = 50.1),                                     // short
            sim(ve = 1.029), sim(ve = 0.971),                           // within 3 %: OK
            sim(ve = 1.031), sim(ve = 0.969)                            // off
        )
        val chain = chain(result(List(sims.size) { row() }, sims), EcuPlatform.ME7)
        val n = sims.size
        assertEquals(n - 2, chain.link(SignalChain.LinkId.PLSOL).okRows)
        assertEquals(n - 1, chain.link(SignalChain.LinkId.BOOST).okRows)
        assertEquals(n - 2, chain.link(SignalChain.LinkId.VE).okRows)
    }

    @Test
    fun `VE names the load column the simulator read - rl when the log has it, else rl_w`() {
        val sims = listOf(sim(ve = 1.2), sim())
        val withRl = List(2) { row().copy(actualLoadSource = "rl") }
        val ve = chain(result(withRl, sims), EcuPlatform.ME7).link(SignalChain.LinkId.VE)
        assertEquals("1 of 2 WOT rows have a logged rl more than 3 % off the VE model's load.", ve.finding)
        assertTrue(ve.series.any { it.name == "rl (logged)" }, ve.series.map { it.name }.toString())
        assertTrue(ve.series.none { it.name.startsWith("rl_w") })

        val rlW = chain(result(List(2) { row() }, sims), EcuPlatform.ME7).link(SignalChain.LinkId.VE)
        assertEquals("1 of 2 WOT rows have a logged rl_w more than 3 % off the VE model's load.", rlW.finding)
        assertTrue(rlW.series.any { it.name == "rl_w (logged)" })
    }

    @Test
    fun `a row a check does not apply to is neither OK nor failing for that link`() {
        val sims = listOf(
            sim(rpm = 3000.0, torqueLimited = false),                       // below 3500 rpm: Torque does not apply
            sim(rpm = 2000.0, torqueLimited = false),
            sim(rpm = 4000.0, torqueLimited = true),                        // applies, fails
            sim(rpm = 4000.0),                                              // applies, OK
            sim(pssolError = Double.NaN),                                   // no simulated pssol: PLSOL does not apply
            sim(boostError = Double.NaN),                                   // no boost error: Boost does not apply
            sim(simulatedRl = 0.0, ve = 1.0),                               // VE model gave no load: VE does not apply
            sim(actualRl = 0.0, ve = 1.0),                                  // no logged load: VE does not apply
            sim(ve = 1.2)                                                   // applies, fails
        )
        val chain = chain(result(List(sims.size) { row() }, sims), EcuPlatform.ME7)
        val n = sims.size
        val torque = chain.link(SignalChain.LinkId.TORQUE)
        assertEquals(n - 2, torque.totalRows)
        assertEquals(n - 3, torque.okRows)
        assertEquals(n - 1, chain.link(SignalChain.LinkId.PLSOL).totalRows)
        assertEquals(n - 1, chain.link(SignalChain.LinkId.PLSOL).okRows)
        assertEquals(n - 1, chain.link(SignalChain.LinkId.BOOST).totalRows)
        assertEquals(n - 1, chain.link(SignalChain.LinkId.BOOST).okRows)
        assertEquals(n - 2, chain.link(SignalChain.LinkId.VE).totalRows)
        assertEquals(n - 3, chain.link(SignalChain.LinkId.VE).okRows)
        assertTrue(torque.finding.startsWith("1 of ${n - 2} WOT rows at or above 3500 rpm"))
    }

    @Test
    fun `MED9 has the ME7 chain and the mechanical limits the detector finds`() {
        val limits = MechanicalLimitDetector.MechanicalLimits(
            mafMaxed = true, mafMaxValue = 312.0, mafVoltageMaxed = false, mafMaxVoltage = 4.2
        )
        val chain = chain(result(listOf(row()), listOf(sim()), limits = limits), EcuPlatform.MED9)
        assertEquals(4, chain.links.size)
        val maf = chain.limits.first { it.name == "MAF Sensor" }
        assertEquals(false, maf.ok)
        assertEquals("312 g/s peak", maf.detail)
        val voltage = chain.limits.first { it.name == "MAF Voltage" }
        assertEquals(true, voltage.ok)
        assertEquals("4.20 V peak (5V = clipped)", voltage.detail)
        assertEquals(listOf("MAF Sensor", "MAF Voltage", "Injectors", "Turbo", "MAP Sensor"), chain.limits.map { it.name })
        assertTrue(chain(result(listOf(row())), EcuPlatform.MED17).limits.isEmpty())
        assertNull(chain.adaptedNote)
    }

    @Test
    fun `a KFLDRL refusal is carried on the boost link`() {
        val r = result(listOf(row()), listOf(sim()), refusal = "No KFLDRL suggestion: because")
        assertEquals("No KFLDRL suggestion: because", chain(r, EcuPlatform.ME7).link(SignalChain.LinkId.BOOST).fixNote)
    }

    @Test
    fun `shared predicates agree with the diagnosis the simulator makes`() {
        assertEquals(ErrorSource.PSSOL_WRONG, Me7Simulator.diagnoseChain(false, 31.0, 0.0, 1.0))
        assertFalse(Me7Simulator.isPssolWrong(30.0))
        assertEquals(ErrorSource.BOOST_SHORTFALL, Me7Simulator.diagnoseChain(false, 0.0, 51.0, 1.0))
        assertFalse(Me7Simulator.isBoostShort(50.0))
        assertEquals(ErrorSource.VE_MISMATCH, Me7Simulator.diagnoseChain(false, 0.0, 0.0, 1.04))
        assertFalse(Me7Simulator.isVeMismatch(1.029))
    }

    // ── KFURL defined twice and none assigned: PLSOL and VE are not judged ──

    private val twice = "Can't check: KFURL is defined twice in the definition file"

    @Test
    fun `PLSOL and VE read Can't check when KFURL is defined twice and none is assigned`() {
        // Every row fails PLSOL and VE, so a judged chain would show 0 % on both and Fix first on one of them.
        val sims = List(10) { sim(pssolError = 200.0, ve = 1.3, dominant = ErrorSource.PSSOL_WRONG) }
        val r = result(List(10) { row() }, sims)
        val outcome = SignalChain.build(r, EcuPlatform.ME7, kfurlDefinedTwice = true)
        assertIs<SignalChain.Outcome.Ready>(outcome)
        for (id in listOf(SignalChain.LinkId.PLSOL, SignalChain.LinkId.VE)) {
            val link = outcome.chain.link(id)
            assertEquals(twice, link.finding, "$id finding")
            assertEquals(twice, link.unavailable, "$id unavailable")
            assertEquals(0, link.totalRows, "$id counts no rows: no %")
            assertNull(link.kicker, "$id carries no kicker")
            assertFalse(link.needsFix)
            assertTrue(link.fixes.isEmpty() && link.fixNote == null, "$id gives no KFURL advice")
            assertTrue(link.series.isEmpty(), "$id draws no chart")
        }
        // the checks that do not read KFURL are judged as before
        assertEquals(10, outcome.chain.link(SignalChain.LinkId.TORQUE).totalRows)
        assertEquals(10, outcome.chain.link(SignalChain.LinkId.BOOST).okRows)
    }

    @Test
    fun `with KFURL defined twice Fix first falls to a link that can be judged`() {
        // the diagnosis blames PLSOL (judged on a guessed KFURL); torque is the only judgeable link that needs a fix
        val sims = List(10) { i -> sim(torqueLimited = i < 6, pssolError = 200.0, dominant = ErrorSource.PSSOL_WRONG) }
        val outcome = SignalChain.build(
            result(List(10) { row() }, sims, diagnosis = OptimizerCalculator.ChainDiagnosis(dominantError = ErrorSource.PSSOL_WRONG)),
            EcuPlatform.ME7, kfurlDefinedTwice = true
        )
        assertIs<SignalChain.Outcome.Ready>(outcome)
        assertEquals(SignalChain.Kicker.FIX_FIRST, outcome.chain.link(SignalChain.LinkId.TORQUE).kicker)
    }

    @Test
    fun `a KFURL that is assigned or defined once is judged as before`() {
        val sims = List(10) { sim(pssolError = 200.0) }
        val outcome = SignalChain.build(result(List(10) { row() }, sims), EcuPlatform.ME7, kfurlDefinedTwice = false)
        assertIs<SignalChain.Outcome.Ready>(outcome)
        assertEquals(0, outcome.chain.link(SignalChain.LinkId.PLSOL).okRows)
        assertEquals(10, outcome.chain.link(SignalChain.LinkId.PLSOL).totalRows)
        assertNull(outcome.chain.link(SignalChain.LinkId.PLSOL).unavailable)
    }

    @Test
    fun `KFURL selection uses an assignment, never guesses between two definitions`() {
        assertEquals(KfurlSelection.Assigned("b"), KfurlSelection.of(listOf("a", "b"), assigned = "b"))
        assertEquals(KfurlSelection.Single("a"), KfurlSelection.of(listOf("a"), assigned = null))
        assertEquals(KfurlSelection.NoneDefined, KfurlSelection.of(emptyList<String>(), assigned = null))
        assertEquals(KfurlSelection.DefinedTwice(2), KfurlSelection.of(listOf("a", "b"), assigned = null))
        // an assignment that is not one of the definitions (another definition file) counts as none
        assertEquals(KfurlSelection.DefinedTwice(2), KfurlSelection.of(listOf("a", "b"), assigned = "c"))
    }

    private fun health(over: Int, ceilingMs: Double) = OptimizerCalculator.Med17FuelingHealthSummary(
        activeMapSwitch = null, ethanolPercent = null, maxDiOnTimeMs = null, diOverSixMsCount = over,
        meanWotPfiSharePct = null, meanWotStftPct = null, meanWotLambdaError = null, minHpfpBar = null,
        hpfpDroopPct = null, alerts = emptyList(), diHpfpCeilingMs = ceilingMs
    )

    @Test
    fun `direct injectors past the HPFP's on-time are one limit, at 6 ms or DNWA's 5 ms`() {
        // The detector's injector duty reads the same direct on-time: it must not say it again.
        val detector = MechanicalLimitDetector.MechanicalLimits(injectorMaxed = true, injectorMaxDutyCycle = 0.93)
        fun messages(over: Int, ceilingMs: Double) = chain(
            result(listOf(row()), limits = detector).copy(med17FuelingHealth = health(over, ceilingMs)), EcuPlatform.MED17
        ).limits.map { it.message }

        assertEquals(listOf("Direct injectors past 6 ms in 14 rows"), messages(14, 6.0))
        assertEquals(listOf("Direct injectors past 5 ms in 1 row"), messages(1, 5.0))
        assertEquals(listOf("Injectors at 93 % duty"), messages(0, 6.0))
    }

    @Test
    fun `a row the file names no target for is in neither torque's count nor the headline's target`() {
        fun row(rlsol: Double, target: Double?) = row(rlsol = rlsol).copy(fileTarget = OptimizerCalculator.FileTarget(target))
        val chain = chain(result(listOf(row(90.0, 100.0), row(90.0, 90.0), row(10.0, null))), EcuPlatform.MED17)

        val torque = chain.link(SignalChain.LinkId.TORQUE)
        assertEquals(2 to 1, torque.totalRows to torque.okRows)
        assertNull(chain.headline?.target)
        assertEquals("Target", chain.nodes.first().signal)
    }

    @Test
    fun `a MED17 row below a target another limit sets is counted apart, named, and blamed on no one`() {
        fun row(rlsol: Double, lowerLimit: String?) =
            row(rlsol = rlsol).copy(fileTarget = OptimizerCalculator.FileTarget(200.0, lowerLimit))
        // Held by torque, below a lower limit (apart), and on target under a lower limit (OK).
        val rows = listOf(row(180.0, null), row(180.0, "KFRLXTSRN"), row(195.0, "KFRLXTSRN"))
        val torque = chain(result(rows), EcuPlatform.MED17).link(SignalChain.LinkId.TORQUE)

        assertEquals(2 to 1, torque.totalRows to torque.okRows)
        assertEquals("1 of 3 WOT rows ask for less than KFRLXTSRN allows", torque.besides)
        assertEquals(
            "1 of the other 2 WOT rows at or above 3500 rpm have rlsol below 95 % of the target load (200 %).",
            torque.finding
        )

        val none = chain(result(listOf(row(180.0, "KFRLXTSRN"))), EcuPlatform.MED17).link(SignalChain.LinkId.TORQUE)
        assertEquals(0 to 0, none.totalRows to none.okRows)
        assertNull(none.kicker)
        assertEquals("1 of 1 WOT rows ask for less than KFRLXTSRN allows", none.finding)
    }
}

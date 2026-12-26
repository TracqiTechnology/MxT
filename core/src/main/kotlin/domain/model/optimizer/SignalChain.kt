package domain.model.optimizer

import data.model.EcuPlatform
import data.parser.med17log.Med17LogParser
import domain.model.simulator.Me7Simulator
import ecu.registry.EcuModules
import java.util.Locale

/**
 * The Optimizer's signal chain for one ECU family, built from an [OptimizerCalculator.OptimizerResult].
 *
 * Every number comes from the logs and the checks the Optimizer already has:
 *
 * - **% of rows OK of a link** = 100 · okRows / totalRows. totalRows is the WOT rows the link's check
 *   APPLIES to; a row where it does not apply is neither OK nor failing for that link. A link with no
 *   applicable row shows "No rows to check", never 100 %, and carries no kicker. Links are judged
 *   independently: a row that fails two checks counts against both. For each link the rule and the
 *   formula (thresholds are the code's own):
 *   - Torque (LDRXN → rlsol). Applies: rpm ≥ 3500 (the torque ramp limits rlsol below that by design).
 *     Not OK: rlsol < 0.95 · LDRXN.
 *   - PLSOL (rlsol → pssol), ME7/MED9. Applies: the simulated pssol is a number. Not OK:
 *     |simulated pssol − logged pssol| > 30 mbar.
 *   - Boost (pssol → pvdks). Applies: both pressures are numbers. ME7/MED9 not OK: pssol_w − pvdks_w
 *     > 50 mbar. MED17 not OK: |pvds_w − actual boost| > the MAP tolerance; actual boost is pvdg1_w when
 *     the logs have it and psrg_w otherwise.
 *   - VE (pvdks → rl_w), ME7/MED9. Applies: the VE model's load and the logged load are above 0 (the
 *     code's own guard for the correction factor). Not OK: |logged load / simulated load − 1| > 0.03.
 * - A link **needs a fix** below 80 % OK. The one with the most to fix is "Fix first": the link of
 *   the diagnosis' dominant error when it needs a fix, else the one with the lowest % OK; the other
 *   links that need a fix are "Then", in chain order. Links at 80 % or more carry no kicker.
 * - The headline compares the mean rl_w of all WOT rows with the mean target load of the same rows: the file's
 *   where the analysis reads it ([OptimizerCalculator.WotLogEntry.fileTarget]), else the one typed target.
 *   Torque judges each row against its own target and leaves out a row the file names none for.
 * - The limits are the existing detectors' findings (MAF saturation among them).
 */
object SignalChain {

    enum class LinkId { TORQUE, PLSOL, BOOST, VE }

    enum class Kicker { FIX_FIRST, THEN }

    /** The maps the Optimizer can suggest a change for. */
    enum class MapKey { KFMIOP, KFMIRL, KFPBRK, KFLDRL, KFLDIMX }

    /** A signal of the chain: its name and the role the chain gives it. */
    data class Node(val signal: String, val role: String)

    /**
     * One series of a link's chart. A [reference] series is what the ECU should reach; [line] says
     * it is a curve to draw as a line (the LDRXN target), not one point per log row.
     */
    data class Series(
        val name: String,
        val points: List<Pair<Double, Double>>,
        val reference: Boolean,
        val line: Boolean = false
    )

    /** A map the Optimizer suggests changing for a link, and the average of the change in its modified cells. */
    data class Fix(
        val key: MapKey,
        val name: String,
        val cells: Int,
        /** Mean signed change over the modified cells, in the map's own unit. */
        val averageChange: Double,
        val unit: String
    )

    data class Link(
        val id: LinkId,
        val title: String,
        /** Display names of the maps this link is calibrated with, e.g. "KFLDRL", "KFLDIMX". */
        val maps: List<String>,
        val from: String,
        val to: String,
        val unit: String,
        val okRows: Int,
        val totalRows: Int,
        val kicker: Kicker?,
        val finding: String,
        val chartTitle: String,
        val series: List<Series>,
        val fixes: List<Fix>,
        /** What to read instead of a fix: a refusal, or advice for a link without a writable map. */
        val fixNote: String?,
        /** Why the link is not judged at all (KFURL defined twice); null when it is. */
        val unavailable: String? = null,
        /** The rows left out of [totalRows] because neither passing nor this link explains them, named. */
        val besides: String? = null
    ) {
        val okPercent: Double get() = if (totalRows == 0) 0.0 else 100.0 * okRows / totalRows
        val needsFix: Boolean get() = totalRows > 0 && okPercent < NEEDS_FIX_BELOW_PERCENT

        /** Whole percent as shown: never 100 while a row fails, never 0 while a row passes. */
        val okPercentShown: Int
            get() {
                val rounded = Math.round(okPercent).toInt()
                return when {
                    okRows < totalRows && rounded >= 100 -> 99
                    okRows > 0 && rounded <= 0 -> 1
                    else -> rounded
                }
            }
    }

    /** A step between two nodes: a checked [Link], or one the ECU adapts itself and MxT does not check. */
    sealed interface Step {
        data class Checked(val link: Link) : Step
        data object Adapted : Step
    }

    /** [target] is null where the file names no target load for one of the rows in [averageLoad]. */
    data class Headline(val averageLoad: Double, val target: Double?) {
        val text: String get() = "Average load reached ${one(averageLoad)} %" +
            (target?.let { " of the ${trimmed(it)} % target" } ?: "")
    }

    /** A map offered for writing, with the link whose finding it answers. */
    data class Change(val key: MapKey, val name: String, val delta: MapDelta, val reason: String, val link: LinkId)

    /** What a limit is about, which decides the calibration step that deals with it. */
    enum class LimitKind { MAF, MAF_VOLTAGE, INJECTORS, TURBO, MAP_SENSOR, THROTTLE, BOOST_CEILING, DIRECT_INJECTORS, LEAN }

    /** One finding of a detector; [message] is what to say of one the logs hit ([ok] false). */
    data class Limit(val name: String, val ok: Boolean, val detail: String, val kind: LimitKind, val message: String = detail)

    data class Chain(
        val platform: EcuPlatform,
        /** Null for a [structure]: no logs, so no load reached. */
        val headline: Headline?,
        /** n nodes with n - 1 [steps] between them. */
        val nodes: List<Node>,
        val steps: List<Step>,
        /** ME7/MED9: every mechanical limit checked. MED17: only the ones the logs hit. */
        val limits: List<Limit>,
        val adaptedNote: String?,
        val wotRows: Int,
        /** The lowest and highest engine speed of those rows. */
        val wotRpm: IntRange? = null
    ) {
        val links: List<Link> get() = steps.filterIsInstance<Step.Checked>().map { it.link }
    }

    sealed interface Outcome {
        /** No WOT row: nothing to judge. */
        data object NoData : Outcome
        data class Unsupported(val reason: String) : Outcome
        data class Ready(val chain: Chain) : Outcome
    }

    const val NEEDS_FIX_BELOW_PERCENT = 80.0

    /** As the MED17 fueling health alert has it. */
    private const val MEAN_LEAN_LAMBDA = 0.03

    const val MOTRONIC_UNSUPPORTED =
        "MxT has no Motronic optimizer chain yet (no MAP sensor; load in ms/rev)."

    const val MED17_ADAPTED_NOTE =
        "Dashed steps are adapted by MED17 itself (no KFURL or KFPBRK), so only torque and boost are checked."

    const val KFURL_DEFINED_TWICE = "Can't check: KFURL is defined twice in the definition file"

    private fun rpmRange(entries: List<OptimizerCalculator.WotLogEntry>) =
        entries.minOf { it.rpm }.toInt()..entries.maxOf { it.rpm }.toInt()

    /**
     * [kfurlDefinedTwice]: the definition file holds KFURL twice and the car's setup assigns none
     * ([KfurlSelection.DefinedTwice]). The PLSOL and VE links, which read KFURL, are then not judged: no
     * rows, no kicker, no advice.
     */
    fun build(
        result: OptimizerCalculator.OptimizerResult,
        platform: EcuPlatform,
        mapLabel: (MapKey) -> String = { it.name },
        kfurlDefinedTwice: Boolean = false
    ): Outcome {
        val ecuModule = EcuModules.forPlatform(platform)
        if (!ecuModule.optimizer.supported) return Outcome.Unsupported(MOTRONIC_UNSUPPORTED)
        val entries = result.wotEntries
        if (entries.isEmpty()) return Outcome.NoData

        val adaptedVe = ecuModule.physics.usesAdaptiveVeModel
        // The average target over exactly the rows of the average load, never a different set of them.
        val targets = entries.map { it.targetLoad(result.ldrxnTarget) }
        val target = if (targets.all { it != null }) targets.filterNotNull().average() else null
        val headline = Headline(entries.map { it.engineLoadRlW }.average(), target)

        val torque = torqueLink(result, adaptedVe, mapLabel)
        val boost = boostLink(result, adaptedVe, mapLabel)

        val chain = if (adaptedVe) {
            val actualSignal = when (result.boostChannel) {
                Med17LogParser.BOOST_FROM_PSRG -> "psrg_w"
                Med17LogParser.BOOST_FROM_PVDG1 -> "pvdg1_w"
                else -> "boost"
            }
            // Where the rows' targets come from the file, MED17's is the lowest of several maps, not LDRXN alone.
            val targetNode = if (entries.any { it.fileTarget != null }) Node("Target", "load") else Node("LDRXN", "target")
            Chain(
                platform, headline,
                nodes = listOf(
                    targetNode, Node("rlsol", "load req."), Node("pvds_w", "boost req."),
                    Node(actualSignal, "boost"), Node("rl_w", "load")
                ),
                steps = listOf(Step.Checked(torque), Step.Adapted, Step.Checked(boost), Step.Adapted),
                limits = limits(result, adaptedVe).filterNot { it.ok }, adaptedNote = MED17_ADAPTED_NOTE,
                wotRows = entries.size, wotRpm = rpmRange(entries)
            )
        } else {
            Chain(
                platform, headline,
                nodes = listOf(
                    Node("LDRXN", "target"), Node("rlsol", "load req."), Node("pssol", "boost req."),
                    Node("pvdks_w", "boost"), Node("rl_w", "load")
                ),
                steps = listOf(
                    Step.Checked(torque),
                    Step.Checked(if (kfurlDefinedTwice) notJudged(plsolLink(result, mapLabel)) else plsolLink(result, mapLabel)),
                    Step.Checked(boost),
                    Step.Checked(if (kfurlDefinedTwice) notJudged(veLink(result, mapLabel)) else veLink(result, mapLabel))
                ),
                limits = limits(result, adaptedVe), adaptedNote = null, wotRows = entries.size, wotRpm = rpmRange(entries)
            )
        }
        return Outcome.Ready(withKickers(chain, result.chainDiagnosis.dominantError))
    }

    /**
     * The chain's shape before any log is loaded: nodes, links and their maps, no counts.
     * Null for Motronic, which has no chain.
     */
    fun structure(platform: EcuPlatform, mapLabel: (MapKey) -> String = { it.name }): Chain? {
        val ecuModule = EcuModules.forPlatform(platform)
        if (!ecuModule.optimizer.supported) return null
        val adaptedVe = ecuModule.physics.usesAdaptiveVeModel
        fun link(id: LinkId, title: String, maps: List<String>, from: String, to: String, unit: String) = Link(
            id, title, maps, from, to, unit, okRows = 0, totalRows = 0, kicker = null, finding = "",
            chartTitle = "$title · requested vs actual", series = emptyList(), fixes = emptyList(), fixNote = null
        )
        val torque = link(
            LinkId.TORQUE, "Torque", listOf(mapLabel(MapKey.KFMIOP), mapLabel(MapKey.KFMIRL)), "LDRXN", "rlsol", "%"
        )
        val boostMaps = listOf(mapLabel(MapKey.KFLDRL), mapLabel(MapKey.KFLDIMX))
        return if (adaptedVe) {
            Chain(
                platform, null,
                nodes = listOf(
                    Node("LDRXN", "target"), Node("rlsol", "load req."), Node("pvds_w", "boost req."),
                    Node("pvdg1_w", "boost"), Node("rl_w", "load")
                ),
                steps = listOf(
                    Step.Checked(torque), Step.Adapted,
                    Step.Checked(link(LinkId.BOOST, "Boost", boostMaps, "pvds_w", "pvdg1_w", "mbar")), Step.Adapted
                ),
                limits = emptyList(), adaptedNote = MED17_ADAPTED_NOTE, wotRows = 0
            )
        } else {
            Chain(
                platform, null,
                nodes = listOf(
                    Node("LDRXN", "target"), Node("rlsol", "load req."), Node("pssol", "boost req."),
                    Node("pvdks_w", "boost"), Node("rl_w", "load")
                ),
                steps = listOf(
                    Step.Checked(torque),
                    Step.Checked(link(LinkId.PLSOL, "PLSOL", listOf("KFURL"), "rlsol", "pssol", "mbar")),
                    Step.Checked(link(LinkId.BOOST, "Boost", boostMaps, "pssol_w", "pvdks_w", "mbar")),
                    Step.Checked(link(LinkId.VE, "VE", listOf(mapLabel(MapKey.KFPBRK)), "pvdks_w", "rl_w", "%"))
                ),
                limits = emptyList(), adaptedNote = null, wotRows = 0
            )
        }
    }

    /** A link whose check reads a KFURL MxT cannot pick: no rows, no chart, no advice. */
    private fun notJudged(link: Link): Link = link.copy(
        okRows = 0, totalRows = 0, kicker = null, finding = KFURL_DEFINED_TWICE, series = emptyList(),
        fixes = emptyList(), fixNote = null, unavailable = KFURL_DEFINED_TWICE
    )

    // ── Kickers ───────────────────────────────────────────────────────

    private fun withKickers(chain: Chain, dominant: Me7Simulator.ErrorSource): Chain {
        val needing = chain.links.filter { it.needsFix }
        if (needing.isEmpty()) return chain
        val dominantId = when (dominant) {
            Me7Simulator.ErrorSource.TORQUE_CAPPED -> LinkId.TORQUE
            Me7Simulator.ErrorSource.PSSOL_WRONG -> LinkId.PLSOL
            Me7Simulator.ErrorSource.BOOST_SHORTFALL -> LinkId.BOOST
            Me7Simulator.ErrorSource.VE_MISMATCH -> LinkId.VE
            Me7Simulator.ErrorSource.ON_TARGET -> null
        }
        val first = needing.firstOrNull { it.id == dominantId } ?: needing.minBy { it.okPercent }
        return chain.copy(steps = chain.steps.map { step ->
            if (step !is Step.Checked) step
            else if (!step.link.needsFix) step
            else Step.Checked(step.link.copy(kicker = if (step.link.id == first.id) Kicker.FIX_FIRST else Kicker.THEN))
        })
    }

    // ── Links ─────────────────────────────────────────────────────────

    private fun torqueLink(
        result: OptimizerCalculator.OptimizerResult, med17: Boolean, label: (MapKey) -> String
    ): Link {
        val entries = result.wotEntries
        val typed = result.ldrxnTarget
        val rampRpm = Me7Simulator.TORQUE_RAMP_RPM_THRESHOLD
        // A row whose target the file does not name is not judged.
        val judged = entries.filter { it.targetLoad(typed) != null }
        val highRpm = judged.filter { it.rpm >= rampRpm }
        // MED17: a row below a target that another limit than torque's sets is neither OK nor held back by torque.
        val apart = if (!med17) emptyList() else highRpm.filter {
            it.lowerLimit != null && it.requestedLoad < it.targetLoad(typed)!! * Me7Simulator.TORQUE_CAP_THRESHOLD
        }
        val besides = apart.takeIf { it.isNotEmpty() }?.let { rows ->
            "${rows.size} of ${highRpm.size} WOT rows ask for less than " +
                "${rows.mapNotNull { it.lowerLimit }.distinct().joinToString(" and ")} allows"
        }
        val total = if (med17) highRpm.size - apart.size
        else result.simulationResults.count { it.rpm >= rampRpm && !it.ldrxnTarget.isNaN() }
        val capped = if (med17) judged.count { OptimizerCalculator.isMed17TorqueCapped(it, typed) }
        else result.simulationResults.count { it.torqueLimited }
        val ok = total - capped
        val targets = judged.mapNotNull { it.targetLoad(typed) }.distinct()
        // One figure where every row has the same target; rows with their own are not summed up in one.
        val targetText = targets.singleOrNull()?.let { " (${trimmed(it)} %)" }.orEmpty()
        val fromFile = entries.any { it.fileTarget != null }
        val targetName = if (fromFile && med17) "the target load" else "LDRXN"
        val ramp = rampRpm.toInt()
        // Where rows are counted apart, the sentences speak of the others.
        val finding = when {
            total == 0 -> besides
                ?: "No WOT row is at or above $ramp rpm, so there is no rlsol to check against $targetName."
            capped == 0 -> "No ${if (besides == null) "" else "other "}WOT row at or above $ramp rpm has rlsol below " +
                "95 % of $targetName$targetText."
            else -> "$capped of ${if (besides == null) "" else "the other "}$total WOT rows at or above $ramp rpm have " +
                "rlsol below 95 % of $targetName$targetText."
        }
        val targetSeries = if (fromFile) {
            judged.sortedBy { it.rpm }.map { it.rpm to it.targetLoad(typed)!! }
        } else {
            listOf(entries.minOf { it.rpm } to typed, entries.maxOf { it.rpm } to typed)
        }
        return Link(
            id = LinkId.TORQUE, title = "Torque",
            maps = listOf(label(MapKey.KFMIOP), label(MapKey.KFMIRL)),
            from = if (fromFile && med17) "Target" else "LDRXN", to = "rlsol", unit = "%",
            okRows = ok, totalRows = total, kicker = null, finding = finding,
            chartTitle = "Torque · requested vs actual",
            series = listOfNotNull(
                targetSeries.takeIf { it.isNotEmpty() }?.let {
                    Series(if (fromFile && med17) "Target load" else "LDRXN target", it, reference = true, line = true)
                },
                Series("rlsol", entries.map { it.rpm to it.requestedLoad }, reference = false)
            ),
            fixes = fixes(result, label, MapKey.KFMIOP, MapKey.KFMIRL),
            fixNote = null,
            besides = besides
        )
    }

    private fun plsolLink(result: OptimizerCalculator.OptimizerResult, label: (MapKey) -> String): Link {
        val sims = result.simulationResults
        val applicable = sims.filter { it.pssolError.isFinite() }
        val total = applicable.size
        val wrong = applicable.count { it.pssolWrong }
        val threshold = Me7Simulator.PSSOL_ERROR_THRESHOLD_MBAR.toInt()
        val finding = when {
            total == 0 -> "No WOT row has a simulated pssol to compare with the logged one."
            wrong == 0 -> "No WOT row has a simulated pssol more than $threshold mbar from the logged one."
            else -> "$wrong of $total WOT rows have a simulated pssol more than $threshold mbar from the logged one."
        }
        val solver = result.kfurlSolverResult
        val note = solver?.takeIf { it.errorReductionPercent > 5 }?.let {
            "KFURL ${String.format(Locale.ROOT, "%.4f", it.optimalKfurl)} would cut the pssol error by " +
                "${String.format(Locale.ROOT, "%.0f", it.errorReductionPercent)} %. KFURL is a scalar or curve: change it by hand."
        } ?: "KFURL is a scalar or curve: MxT suggests no map for this link."
        return Link(
            id = LinkId.PLSOL, title = "PLSOL", maps = listOf("KFURL"),
            from = "rlsol", to = "pssol", unit = "mbar",
            okRows = total - wrong, totalRows = total, kicker = null, finding = finding,
            chartTitle = "PLSOL · requested vs actual",
            series = listOf(
                Series("Simulated pssol", sims.map { it.rpm to it.simulatedPssol }, reference = true),
                Series("pssol_w (logged)", sims.map { it.rpm to it.actualPssol }, reference = false)
            ),
            fixes = emptyList(), fixNote = note
        )
    }

    private fun boostLink(
        result: OptimizerCalculator.OptimizerResult, med17: Boolean, label: (MapKey) -> String
    ): Link {
        val entries = result.wotEntries
        val actualName = if (med17) when (result.boostChannel) {
            Med17LogParser.BOOST_FROM_PSRG -> "psrg_w"
            Med17LogParser.BOOST_FROM_PVDG1 -> "pvdg1_w"
            else -> "actual boost"
        } else "pvdks_w"
        val requestedName = if (med17) "pvds_w" else "pssol_w"
        val applicable = if (med17) entries.count { (it.requestedMap - it.actualMap).isFinite() }
        else result.simulationResults.count { it.boostError.isFinite() }
        val total = applicable
        val off = if (med17) entries.count { (it.requestedMap - it.actualMap).isFinite() && OptimizerCalculator.isMed17BoostOff(it, result.toleranceMbar) }
        else result.simulationResults.count { it.boostError.isFinite() && it.boostShort }
        val finding = if (med17) {
            val tol = trimmed(result.toleranceMbar)
            when {
                total == 0 -> "No WOT row has both $requestedName and $actualName."
                off == 0 -> "No WOT row has $actualName more than $tol mbar from $requestedName."
                else -> "$off of $total WOT rows have $actualName more than $tol mbar from $requestedName."
            }
        } else {
            val tol = Me7Simulator.BOOST_ERROR_THRESHOLD_MBAR.toInt()
            when {
                total == 0 -> "No WOT row has both $requestedName and $actualName."
                off == 0 -> "No WOT row has $actualName more than $tol mbar below $requestedName."
                else -> "$off of $total WOT rows have $actualName more than $tol mbar below $requestedName."
            }
        }
        val refusal = result.kfldrlRefusal ?: result.kfldimxNote
        return Link(
            id = LinkId.BOOST, title = "Boost",
            maps = listOf(label(MapKey.KFLDRL), label(MapKey.KFLDIMX)),
            from = requestedName, to = actualName, unit = "mbar",
            okRows = total - off, totalRows = total, kicker = null, finding = finding,
            chartTitle = "Boost · requested vs actual",
            series = listOf(
                Series("$requestedName (requested)", entries.map { it.rpm to it.requestedMap }, reference = true),
                Series("$actualName (actual)", entries.map { it.rpm to it.actualMap }, reference = false)
            ),
            fixes = fixes(result, label, MapKey.KFLDRL, MapKey.KFLDIMX),
            fixNote = refusal
        )
    }

    private fun veLink(result: OptimizerCalculator.OptimizerResult, label: (MapKey) -> String): Link {
        val sims = result.simulationResults
        // The simulator's own guard: the correction factor is only computed where both loads are above 0.
        val applicable = sims.filter { it.simulatedRlFromPressure > 0 && it.actualRl > 0 }
        val total = applicable.size
        val bad = applicable.count { it.veMismatch }
        // The simulator reads rl when the log has it, else rl_w (OptimizerCalculator.actualLoad): name that column.
        val loadName = result.wotEntries.firstOrNull()?.actualLoadSource ?: "rl_w"
        val finding = when {
            total == 0 -> "No WOT row has a VE model load and a logged $loadName to compare."
            bad == 0 -> "No WOT row has a logged $loadName more than 3 % off the VE model's load."
            else -> "$bad of $total WOT rows have a logged $loadName more than 3 % off the VE model's load."
        }
        return Link(
            id = LinkId.VE, title = "VE", maps = listOf(label(MapKey.KFPBRK)),
            from = "pvdks_w", to = "rl_w", unit = "%",
            okRows = total - bad, totalRows = total, kicker = null, finding = finding,
            chartTitle = "VE · requested vs actual",
            series = listOf(
                Series("Simulated rl", sims.filter { it.simulatedRlFromPressure > 0 }.map { it.rpm to it.simulatedRlFromPressure }, reference = true),
                Series("$loadName (logged)", sims.map { it.rpm to it.actualRl }, reference = false)
            ),
            fixes = fixes(result, label, MapKey.KFPBRK), fixNote = null
        )
    }

    /** The mechanical limits of the existing detectors, and the ones only the logs' rows can show. */
    private fun limits(result: OptimizerCalculator.OptimizerResult, med17: Boolean): List<Limit> {
        val l = result.mechanicalLimits
        val health = result.med17FuelingHealth
        fun f(format: String, v: Double) = String.format(Locale.ROOT, format, v)
        fun rows(n: Int) = if (n == 1) "1 row" else "$n rows"

        // MED17's direct injectors are judged by on-time against the HPFP's, which says it once.
        val directInjectors = health?.takeIf { it.diOverSixMsCount > 0 }?.let {
            val message = "Direct injectors past ${trimmed(it.diHpfpCeilingMs)} ms in ${rows(it.diOverSixMsCount)}"
            Limit("Direct injectors", false, message, LimitKind.DIRECT_INJECTORS)
        }
        val capped = result.wotEntries.filter { e ->
            e.targetLoad(result.ldrxnTarget)?.let { e.requestedLoad < it * Me7Simulator.TORQUE_CAP_THRESHOLD } == true
        }
        val atCeiling = capped.count { it.boostCeilingLimiting }
        val ceiling = if (capped.isNotEmpty() && atCeiling * 2 > capped.size) {
            val message = "Boost request at its ceiling in ${rows(atCeiling)}"
            Limit("Boost ceiling", false, message, LimitKind.BOOST_CEILING)
        } else null
        val lean = health?.meanWotLambdaError?.takeIf { it > MEAN_LEAN_LAMBDA }?.let {
            val message = "Wideband averaged ${f("%+.3f", it)} \u03BB leaner than requested"
            Limit("Lambda", false, message, LimitKind.LEAN)
        }

        val maf = if (l.mafMaxValue > 0) "${f("%.0f", l.mafMaxValue)} g/s peak" else "N/A"
        val mafVolts = if (l.mafMaxVoltage > 0) "${f("%.2f", l.mafMaxVoltage)} V peak (5V = clipped)" else "N/A (log uhfm_w)"
        val duty = if (l.injectorMaxDutyCycle > 0) "${f("%.0f", l.injectorMaxDutyCycle * 100)}% max DC" else "N/A"
        val wgdc = if (l.turboMaxWgdc > 0) "${f("%.0f", l.turboMaxWgdc)}% max WGDC" else "N/A"
        val map = if (l.mapSensorMaxValue > 0) "${f("%.0f", l.mapSensorMaxValue)} mbar peak (${l.mapSensorType})" else "N/A"
        return listOfNotNull(
            Limit("MAF Sensor", !l.mafMaxed, maf, LimitKind.MAF, "MAF sensor at its limit, $maf"),
            Limit("MAF Voltage", !l.mafVoltageMaxed, mafVolts, LimitKind.MAF_VOLTAGE,
                "MAF voltage clipped, ${f("%.2f", l.mafMaxVoltage)} V peak"),
            Limit("Injectors", !l.injectorMaxed, duty, LimitKind.INJECTORS,
                "Injectors at ${f("%.0f", l.injectorMaxDutyCycle * 100)} % duty").takeUnless { med17 && directInjectors != null },
            Limit("Turbo", !l.turboMaxed, wgdc, LimitKind.TURBO, "Turbo short at ${f("%.0f", l.turboMaxWgdc)} % wastegate duty"),
            Limit("MAP Sensor", !l.mapSensorMaxed, map, LimitKind.MAP_SENSOR, "MAP sensor at its limit, $map"),
            result.throttleCheck?.let {
                val deficit = "${f("%.0f", it.avgPressureDeficit)} mbar deficit"
                Limit("Throttle Body", !it.restricted, if (it.restricted) deficit else "OK", LimitKind.THROTTLE,
                    "Throttle body restricting, $deficit")
            },
            directInjectors, ceiling, lean
        )
    }

    // ── Maps ──────────────────────────────────────────────────────────

    private fun delta(result: OptimizerCalculator.OptimizerResult, key: MapKey): MapDelta? = when (key) {
        MapKey.KFMIOP -> result.suggestedMaps.kfmiop
        MapKey.KFMIRL -> result.suggestedMaps.kfmirl
        MapKey.KFPBRK -> result.suggestedMaps.kfpbrk
        MapKey.KFLDRL -> result.suggestedMaps.kfldrl
        MapKey.KFLDIMX -> result.suggestedMaps.kfldimx
    }

    private fun unit(key: MapKey) = when (key) {
        MapKey.KFLDRL, MapKey.KFLDIMX -> "% duty"
        else -> ""
    }

    private fun fixes(result: OptimizerCalculator.OptimizerResult, label: (MapKey) -> String, vararg keys: MapKey): List<Fix> =
        keys.mapNotNull { key ->
            delta(result, key)?.let { Fix(key, label(key), it.cellsModified, averageChange(it), unit(key)) }
        }

    /** Mean signed change over the cells [MapDelta.cellsModified] counts. */
    private fun averageChange(delta: MapDelta): Double {
        val changes = delta.delta.zAxis.flatMap { row -> row.filter { kotlin.math.abs(it) > 0.001 } }
        return if (changes.isEmpty()) 0.0 else changes.average()
    }

    /** The maps the analysis offers to write, in chain order, each with the link it answers; a map with no changed cell is never offered. */
    fun changes(
        result: OptimizerCalculator.OptimizerResult,
        label: (MapKey) -> String = { it.name },
        kfurlDefinedTwice: Boolean = false
    ): List<Change> {
        fun change(key: MapKey, link: LinkId, reason: String) =
            delta(result, key)?.takeIf { it.cellsModified > 0 }?.let { Change(key, label(key), it, reason, link) }
        return listOfNotNull(
            change(MapKey.KFMIOP, LinkId.TORQUE, "torque cap"),
            change(MapKey.KFMIRL, LinkId.TORQUE, "inverse of ${label(MapKey.KFMIOP)}"),
            // KFPBRK is fitted through the VE model, which reads KFURL: not offered while KFURL is not known.
            if (kfurlDefinedTwice) null else change(MapKey.KFPBRK, LinkId.VE, "VE model"),
            change(MapKey.KFLDRL, LinkId.BOOST, "boost feed-forward"),
            change(MapKey.KFLDIMX, LinkId.BOOST, "PID I-limiter")
        )
    }

    // ── Number text ───────────────────────────────────────────────────

    private fun one(v: Double) = String.format(Locale.ROOT, "%.1f", v)

    /** 191.0 as "191", 191.5 as "191.5". */
    private fun trimmed(v: Double) = if (v == Math.rint(v)) String.format(Locale.ROOT, "%.0f", v) else one(v)
}

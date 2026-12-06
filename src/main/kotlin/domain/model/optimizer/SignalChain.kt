package domain.model.optimizer

import data.model.EcuPlatform
import data.parser.med17log.Med17LogParser
import domain.model.simulator.Me7Simulator
import java.util.Locale

/**
 * The Optimizer's signal chain for one ECU family, built from an [OptimizerCalculator.OptimizerResult].
 *
 * Every number comes from the logs and the checks the Optimizer already has:
 *
 * - **% of rows OK of a link** = 100 · okRows / totalRows, where totalRows is every WOT row of the
 *   analysis and a row is OK for a link when that link's own check passes. Links are judged
 *   independently: a row that fails two checks counts against both.
 *   - Torque (LDRXN → rlsol): not OK iff rpm ≥ 3500 and rlsol < 0.95 · LDRXN. Rows below 3500 rpm
 *     are not judged (the torque ramp limits rlsol there by design) and count as OK.
 *   - PLSOL (rlsol → pssol), ME7/MED9: not OK iff |simulated pssol − logged pssol| > 30 mbar.
 *   - Boost (pssol → pvdks): ME7/MED9 not OK iff pssol − pvdks_w > 50 mbar; MED17 not OK iff
 *     |pvds_w − actual boost| > the MAP tolerance. MED17's actual boost is pvdg1_w when the logs
 *     have it and psrg_w otherwise.
 *   - VE (pvdks → rl_w), ME7/MED9: not OK iff |logged rl_w / simulated rl − 1| > 0.03.
 * - A link **needs a fix** below 80 % OK. The one with the most to fix is "Fix first": the link of
 *   the diagnosis' dominant error when it needs a fix, else the one with the lowest % OK; the other
 *   links that need a fix are "Then", in chain order. Links at 80 % or more carry no kicker.
 * - The headline compares the mean actual load of the WOT rows (rl where the log has it, else rl_w, the
 *   same value every other check uses) with LDRXN.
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
        val fixNote: String?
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

    data class Headline(val averageLoad: Double, val target: Double) {
        val text: String get() = "Average load reached ${one(averageLoad)} % of the ${trimmed(target)} % target"
    }

    /** A map offered for writing, with the link whose finding it answers. */
    data class Change(val key: MapKey, val name: String, val delta: MapDelta, val reason: String, val link: LinkId)

    /** The MAF saturation check of the ME7/MED9 paths. */
    data class MafCheck(val ok: Boolean, val detail: String)

    data class Chain(
        val platform: EcuPlatform,
        /** Null for a [structure]: no logs, so no load reached. */
        val headline: Headline?,
        /** n nodes with n - 1 [steps] between them. */
        val nodes: List<Node>,
        val steps: List<Step>,
        val maf: MafCheck?,
        val adaptedNote: String?,
        val wotRows: Int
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

    const val MOTRONIC_UNSUPPORTED =
        "MxT has no Motronic optimizer chain yet (no MAP sensor; load in ms/rev)."

    const val MED17_ADAPTED_NOTE =
        "Dashed steps are adapted by MED17 itself (no KFURL or KFPBRK), so only torque and boost are checked."

    fun build(
        result: OptimizerCalculator.OptimizerResult,
        platform: EcuPlatform,
        mapLabel: (MapKey) -> String = { it.name }
    ): Outcome {
        if (platform == EcuPlatform.MOTRONIC) return Outcome.Unsupported(MOTRONIC_UNSUPPORTED)
        val entries = result.wotEntries
        if (entries.isEmpty()) return Outcome.NoData

        val med17 = platform == EcuPlatform.MED17
        val ldrxn = result.ldrxnTarget
        val headline = Headline(entries.map { it.actualLoad }.average(), ldrxn)

        val torque = torqueLink(result, med17, mapLabel)
        val boost = boostLink(result, med17, mapLabel)

        val chain = if (med17) {
            val actualSignal = when (result.boostChannel) {
                Med17LogParser.BOOST_FROM_PSRG -> "psrg_w"
                Med17LogParser.BOOST_FROM_PVDG1 -> "pvdg1_w"
                else -> "boost"
            }
            Chain(
                platform, headline,
                nodes = listOf(
                    Node("LDRXN", "target"), Node("rlsol", "load req."), Node("pvds_w", "boost req."),
                    Node(actualSignal, "boost"), Node("rl_w", "load")
                ),
                steps = listOf(Step.Checked(torque), Step.Adapted, Step.Checked(boost), Step.Adapted),
                maf = null, adaptedNote = MED17_ADAPTED_NOTE, wotRows = entries.size
            )
        } else {
            Chain(
                platform, headline,
                nodes = listOf(
                    Node("LDRXN", "target"), Node("rlsol", "load req."), Node("pssol", "boost req."),
                    Node("pvdks_w", "boost"), Node("rl_w", "load")
                ),
                steps = listOf(
                    Step.Checked(torque), Step.Checked(plsolLink(result, mapLabel)),
                    Step.Checked(boost), Step.Checked(veLink(result, mapLabel))
                ),
                maf = mafCheck(result), adaptedNote = null, wotRows = entries.size
            )
        }
        return Outcome.Ready(withKickers(chain, result.chainDiagnosis.dominantError))
    }

    /**
     * The chain's shape before any log is loaded: nodes, links and their maps, no counts.
     * Null for Motronic, which has no chain.
     */
    fun structure(platform: EcuPlatform, mapLabel: (MapKey) -> String = { it.name }): Chain? {
        if (platform == EcuPlatform.MOTRONIC) return null
        val med17 = platform == EcuPlatform.MED17
        fun link(id: LinkId, title: String, maps: List<String>, from: String, to: String, unit: String) = Link(
            id, title, maps, from, to, unit, okRows = 0, totalRows = 0, kicker = null, finding = "",
            chartTitle = "$title · requested vs actual", series = emptyList(), fixes = emptyList(), fixNote = null
        )
        val torque = link(
            LinkId.TORQUE, "Torque", listOf(mapLabel(MapKey.KFMIOP), mapLabel(MapKey.KFMIRL)), "LDRXN", "rlsol", "%"
        )
        val boostMaps = listOf(mapLabel(MapKey.KFLDRL), mapLabel(MapKey.KFLDIMX))
        return if (med17) {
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
                maf = null, adaptedNote = MED17_ADAPTED_NOTE, wotRows = 0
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
                maf = null, adaptedNote = null, wotRows = 0
            )
        }
    }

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
        val total = entries.size
        val capped = if (med17) entries.count { OptimizerCalculator.isMed17TorqueCapped(it, result.ldrxnTarget) }
        else result.simulationResults.count { it.torqueLimited }
        val ok = total - capped
        val ldrxn = result.ldrxnTarget
        val ramp = Me7Simulator.TORQUE_RAMP_RPM_THRESHOLD.toInt()
        val finding = if (capped == 0) {
            "No WOT row at or above $ramp rpm has rlsol below 95 % of LDRXN (${trimmed(ldrxn)} %)."
        } else {
            "$capped of $total WOT rows at or above $ramp rpm have rlsol below 95 % of LDRXN (${trimmed(ldrxn)} %)."
        }
        return Link(
            id = LinkId.TORQUE, title = "Torque",
            maps = listOf(label(MapKey.KFMIOP), label(MapKey.KFMIRL)),
            from = "LDRXN", to = "rlsol", unit = "%",
            okRows = ok, totalRows = total, kicker = null, finding = finding,
            chartTitle = "Torque · requested vs actual",
            series = listOf(
                Series(
                    "LDRXN target",
                    listOf(entries.minOf { it.rpm } to ldrxn, entries.maxOf { it.rpm } to ldrxn),
                    reference = true, line = true
                ),
                Series("rlsol", entries.map { it.rpm to it.requestedLoad }, reference = false)
            ),
            fixes = fixes(result, label, MapKey.KFMIOP, MapKey.KFMIRL),
            fixNote = null
        )
    }

    private fun plsolLink(result: OptimizerCalculator.OptimizerResult, label: (MapKey) -> String): Link {
        val sims = result.simulationResults
        val total = sims.size
        val wrong = sims.count { it.pssolWrong }
        val threshold = Me7Simulator.PSSOL_ERROR_THRESHOLD_MBAR.toInt()
        val finding = if (wrong == 0) "No WOT row has a simulated pssol more than $threshold mbar from the logged one."
        else "$wrong of $total WOT rows have a simulated pssol more than $threshold mbar from the logged one."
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
        val total = entries.size
        val actualName = if (med17) when (result.boostChannel) {
            Med17LogParser.BOOST_FROM_PSRG -> "psrg_w"
            Med17LogParser.BOOST_FROM_PVDG1 -> "pvdg1_w"
            else -> "actual boost"
        } else "pvdks_w"
        val requestedName = if (med17) "pvds_w" else "pssol_w"
        val off = if (med17) entries.count { OptimizerCalculator.isMed17BoostOff(it, result.toleranceMbar) }
        else result.simulationResults.count { it.boostShort }
        val finding = if (med17) {
            val tol = trimmed(result.toleranceMbar)
            if (off == 0) "No WOT row has $actualName more than $tol mbar from $requestedName."
            else "$off of $total WOT rows have $actualName more than $tol mbar from $requestedName."
        } else {
            val tol = Me7Simulator.BOOST_ERROR_THRESHOLD_MBAR.toInt()
            if (off == 0) "No WOT row has $actualName more than $tol mbar below $requestedName."
            else "$off of $total WOT rows have $actualName more than $tol mbar below $requestedName."
        }
        val refusal = result.kfldrlRefusal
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
        val total = sims.size
        val bad = sims.count { it.veMismatch }
        val finding = if (bad == 0) "No WOT row has a logged rl_w more than 3 % off the VE model's load."
        else "$bad of $total WOT rows have a logged rl_w more than 3 % off the VE model's load."
        return Link(
            id = LinkId.VE, title = "VE", maps = listOf(label(MapKey.KFPBRK)),
            from = "pvdks_w", to = "rl_w", unit = "%",
            okRows = total - bad, totalRows = total, kicker = null, finding = finding,
            chartTitle = "VE · requested vs actual",
            series = listOf(
                Series("Simulated rl", sims.filter { it.simulatedRlFromPressure > 0 }.map { it.rpm to it.simulatedRlFromPressure }, reference = true),
                Series("rl_w (logged)", sims.map { it.rpm to it.actualRl }, reference = false)
            ),
            fixes = fixes(result, label, MapKey.KFPBRK), fixNote = null
        )
    }

    private fun mafCheck(result: OptimizerCalculator.OptimizerResult): MafCheck {
        val limits = result.mechanicalLimits
        val ok = !limits.mafMaxed && !limits.mafVoltageMaxed
        val flow = if (limits.mafMaxValue > 0) "${String.format(Locale.ROOT, "%.0f", limits.mafMaxValue)} g/s peak" else "no MAF flow logged"
        val volts = if (limits.mafMaxVoltage > 0) "${String.format(Locale.ROOT, "%.2f", limits.mafMaxVoltage)} V peak" else "no MAF voltage logged"
        return MafCheck(ok, "$flow · $volts")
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

    /** The maps the analysis offers to write, in chain order, each with the link it answers. */
    fun changes(result: OptimizerCalculator.OptimizerResult, label: (MapKey) -> String = { it.name }): List<Change> {
        fun change(key: MapKey, link: LinkId, reason: String) =
            delta(result, key)?.let { Change(key, label(key), it, reason, link) }
        return listOfNotNull(
            change(MapKey.KFMIOP, LinkId.TORQUE, "torque cap"),
            change(MapKey.KFMIRL, LinkId.TORQUE, "inverse of ${label(MapKey.KFMIOP)}"),
            change(MapKey.KFPBRK, LinkId.VE, "VE model"),
            change(MapKey.KFLDRL, LinkId.BOOST, "boost feed-forward"),
            change(MapKey.KFLDIMX, LinkId.BOOST, "PID I-limiter")
        )
    }

    // ── Number text ───────────────────────────────────────────────────

    private fun one(v: Double) = String.format(Locale.ROOT, "%.1f", v)

    /** 191.0 as "191", 191.5 as "191.5". */
    private fun trimmed(v: Double) = if (v == Math.rint(v)) String.format(Locale.ROOT, "%.0f", v) else one(v)
}

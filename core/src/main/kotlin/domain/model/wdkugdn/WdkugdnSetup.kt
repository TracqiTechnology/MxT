package domain.model.wdkugdn

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.me7.Hack5120Mode
import domain.model.optimizer.KfurlSelection

/**
 * The maps beside WDKUGDN and KFWDKMSN that the calculation needs, as the loaded definitions and the car's setup give them:
 *  - KFURL and KFPRG: the table the car's setup assigns, the only one there is, or a choice for the user when the file holds
 *    several (the 551M XDF and KP hold both twice, at one address, scaled differently). Nothing is guessed.
 *  - KUMSRL: read from the BIN ([WdkugdnInputs.kumsrl]).
 *  - KLAF: the definition's curve, else the isentropic curve ([Klaf]).
 */
class WdkugdnSetup(
    val kfurl: KfurlSelection<WdkTable>,
    val kfurlCandidates: List<WdkTable>,
    val kfprg: KfurlSelection<WdkTable>,
    val kfprgCandidates: List<WdkTable>,
    val kumsrl: WdkugdnInputs.Kumsrl,
    val klaf: Klaf.Resolution,
) {
    val kfurlNeedsChoice: Boolean get() = kfurl is KfurlSelection.DefinedTwice
    val kfprgNeedsChoice: Boolean get() = kfprg is KfurlSelection.DefinedTwice

    /** Where KLAF at 0.95 comes from; null when the definition's curve was refused. */
    val klafUse: Klaf.Use?
        get() = when (klaf) {
            is Klaf.Resolution.Defined -> klaf.use
            Klaf.Resolution.Absent -> Klaf.isentropicUse()
            is Klaf.Resolution.Refused -> null
        }

    /**
     * Why the calculation cannot run, whatever the user picks. Empty when only a choice is missing.
     */
    val refusals: List<String>
        get() = buildList {
            if (kfurl is KfurlSelection.NoneDefined) add("KFURL is not defined in the loaded definitions.")
            if (kfprg is KfurlSelection.NoneDefined) add("KFPRG is not defined in the loaded definitions.")
            (kumsrl as? WdkugdnInputs.Kumsrl.Refused)?.let { add(it.reason) }
            (klaf as? Klaf.Resolution.Refused)?.let { add(it.reason) }
            scaleMismatchRefusal()?.let { add(it) }
        }

    private fun scaleMismatchRefusal(): String? {
        val urlDef = kfurl.table?.first ?: return null
        val prgDef = kfprg.table?.first ?: return null
        val urlIs5120Phys = Hack5120Mode.is5120ScaledKfurl(urlDef)
        val prgIs5120Phys = Hack5120Mode.is5120ScaledKfprg(prgDef)
        if (urlIs5120Phys != prgIs5120Phys) {
            return "KFURL and KFPRG use mismatched XDF pressure scales (one stock ECU scale, one 5120 physical scale). Pick both from the same scale."
        }
        return null
    }

    /** Reference `pvdk` (hPa) used for the selected `KFURL`/`KFPRG` definitions and 5120 mode. */
    fun referencePvdkHpa(hack5120: Boolean): Double {
        val urlTable = kfurl.table ?: return Wdkugdn.REFERENCE_PVDK_HPA
        val urlDef = urlTable.first
        // A 5120-physical XDF (e.g. 5120-nyet.xdf, slope ~3e-6) ALREADY maps KFURL/KFPRG into
        // physical 1013 hPa space, so never halve pvdk even if maxKfurl slightly exceeds 0.16!
        if (Hack5120Mode.is5120ScaledKfurl(urlDef)) return Wdkugdn.REFERENCE_PVDK_HPA
        val maxKfurl = urlTable.second.zAxis.flatMap { it.asList() }.filter { it.isFinite() }.maxOrNull() ?: 0.0
        val nativeEcu5120 = (hack5120 && maxKfurl > 0.16) || maxKfurl > 0.175
        return if (nativeEcu5120) Wdkugdn.REFERENCE_PVDK_HPA * 0.5 else Wdkugdn.REFERENCE_PVDK_HPA
    }

    /** The inputs of [Wdkugdn.calculate], or null while a choice or a definition is missing. */
    fun inputs(wdkugdn: Map3d, kfwdkmsn: Map3d, hack5120: Boolean = false): Wdkugdn.Inputs? {
        val urlWdkTable = kfurl.table ?: return null
        val prgWdkTable = kfprg.table ?: return null
        if (scaleMismatchRefusal() != null) return null
        val kumsrlValue = (kumsrl as? WdkugdnInputs.Kumsrl.Found)?.value ?: return null
        val klafValue = klafUse?.value ?: return null
        val refPvdk = referencePvdkHpa(hack5120)
        val stockSensor = Hack5120Mode.isStockSensorBehind5120View(urlWdkTable, hack5120)
        val url = if (stockSensor) scaled(urlWdkTable.second, 2.0) else urlWdkTable.second
        val prg = if (stockSensor) scaled(prgWdkTable.second, 0.5) else prgWdkTable.second
        return Wdkugdn.Inputs(wdkugdn, kfwdkmsn, url, prg, kumsrlValue, klafValue, refPvdk)
    }

    private fun scaled(map: Map3d, factor: Double): Map3d =
        Map3d(map.xAxis.copyOf(), map.yAxis.copyOf(), Array(map.zAxis.size) { r -> Array(map.zAxis[r].size) { c -> map.zAxis[r][c] * factor } })

    companion object {
        fun resolve(mapList: List<WdkTable>, assignedKfurl: WdkTable?, assignedKfprg: WdkTable?): WdkugdnSetup {
            val urls = domain.model.optimizer.KfurlSolver.kfurlCandidates(mapList)
            val prgs = WdkugdnInputs.kfprgCandidates(mapList)
            return WdkugdnSetup(
                KfurlSelection.of(urls, assignedKfurl), urls,
                KfurlSelection.of(prgs, assignedKfprg), prgs,
                WdkugdnInputs.kumsrl(mapList), Klaf.resolve(mapList),
            )
        }
    }
}

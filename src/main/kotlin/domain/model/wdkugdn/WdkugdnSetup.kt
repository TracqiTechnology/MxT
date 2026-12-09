package domain.model.wdkugdn

import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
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

    /** Why the calculation cannot run, whatever the user picks. Empty when only a choice is missing. */
    val refusals: List<String>
        get() = buildList {
            if (kfurl is KfurlSelection.NoneDefined) add("KFURL is not defined in the loaded definitions.")
            if (kfprg is KfurlSelection.NoneDefined) add("KFPRG is not defined in the loaded definitions.")
            (kumsrl as? WdkugdnInputs.Kumsrl.Refused)?.let { add(it.reason) }
            (klaf as? Klaf.Resolution.Refused)?.let { add(it.reason) }
        }

    /** The inputs of [Wdkugdn.calculate], or null while a choice or a definition is missing. */
    fun inputs(wdkugdn: Map3d, kfwdkmsn: Map3d): Wdkugdn.Inputs? {
        val urlWdkTable = kfurl.table ?: return null
        val prgWdkTable = kfprg.table ?: return null
        val kumsrlValue = (kumsrl as? WdkugdnInputs.Kumsrl.Found)?.value ?: return null
        val klafValue = klafUse?.value ?: return null
        return Wdkugdn.Inputs(wdkugdn, kfwdkmsn, urlWdkTable.second, prgWdkTable.second, kumsrlValue, klafValue)
    }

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

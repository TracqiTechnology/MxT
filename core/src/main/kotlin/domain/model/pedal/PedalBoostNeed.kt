package domain.model.pedal

import domain.math.map.Map3d

/**
 * What a pedal map has to ask for at an engine speed before boost comes in: the torque at which KFMIRL asks for more
 * load than the engine reaches at ambient pressure.
 *
 * ME7 reads KFPED as a share between the lowest and the highest torque the engine has (%MDFAW, me7-raw.txt l.106925 on),
 * the highest being KFMIOP at the maximum load (%MDMAX, l.107261 on). The lowest is the losses, left out here.
 * MED17's pedal maps are in Nm, and the request in percent is their torque over MDNORM.
 */
object PedalBoostNeed {

    /** The torque, on KFMIRL's torque axis, at which it asks for [load] at [rpm]; null where it never does. */
    fun torqueForLoad(kfmirl: Map3d, load: Double, rpm: Double): Double? {
        val torque = kfmirl.otherAxis()
        if (torque.size < 2) return null
        val loads = DoubleArray(torque.size) { kfmirl.bySpeed(rpm, torque[it]) }
        return PedalShape.crossing(torque, loads, load)
    }

    /**
     * In KFPED's percent. [maximumLoad] is the boost request's load over engine speed (LDRXN) and [ambientLoad] the
     * load with the manifold at ambient pressure.
     */
    fun me7(
        kfmiop: Map3d,
        kfmirl: Map3d,
        maximumLoad: (Double) -> Double,
        ambientLoad: (Double) -> Double,
    ): (Double) -> Double? = need@{ rpm ->
        val most = maximumLoad(rpm)
        val ambient = ambientLoad(rpm)
        if (!(most > ambient)) return@need null
        val highest = kfmiop.bySpeed(rpm, most)
        val torque = torqueForLoad(kfmirl, ambient, rpm) ?: return@need null
        if (highest > 0.0) torque / highest * 100.0 else null
    }

    /** In Nm. [boostAllowed] says whether the boost request lets boost be asked for at all at that engine speed. */
    fun med17(
        kfmirl: Map3d,
        mdnorm: Double,
        ambientLoad: Double,
        boostAllowed: (Double) -> Boolean,
    ): (Double) -> Double? = need@{ rpm ->
        if (!boostAllowed(rpm)) return@need null
        torqueForLoad(kfmirl, ambientLoad, rpm)?.let { it / 100.0 * mdnorm }
    }
}

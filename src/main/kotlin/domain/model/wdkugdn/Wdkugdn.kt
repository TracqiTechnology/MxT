package domain.model.wdkugdn

import domain.math.map.Map3d

/**
 * WDKUGDN as the ME7 Funktionsrahmen defines it (private me7-internal `me7/me7-raw.txt`, #161).
 *
 *  - l.52965-52966: "Oberhalb des Druckverhältnisses pspvdk=0.95 ... wdkugd (Drosselklappenwinkel bei pspvdk=0.95)".
 *  - l.52932-52935: KLAF is the normalised outflow curve over pspvdk, 1 below 0.528.
 *  - l.52943-52944: rl = ms / umsrln_w, umsrln_w = KUMSRL x nmot.
 *  - l.52995-53010: MSNWDK = mshfm / (fpvdk x ftvdk x KLAF(pspu)); fpvdk = pvdk / 1013 hPa; ftvdk = sqrt(273 / (tans + 273)).
 *  - l.130380-130418 (FUEDK): KLAF at min(psspvdk, PSPVDKUG); up to wdkugd_w the angle comes from KFWDKMSN;
 *    PSPVDKUG = 0.95.
 *
 * At the FR's reference state (pvdk = 1013 hPa, tans = 0 °C, so fpvdk = ftvdk = 1), for each rpm breakpoint n of WDKUGDN:
 * ```
 * rl     = KFURL(cam, n) x (0.95 x 1013 - KFPRG(cam, n))      [%]
 * msdk   = rl x KUMSRL x n                                     [kg/h]
 * msndk  = msdk / KLAF(0.95)                                   [kg/h, normalised]
 * wdkugd = KFWDKMSN(n, msndk)                                  [%]
 * ```
 * KFURL, KFPRG and KFWDKMSN are read bilinearly and clamped at their axis ends. The result depends on these inputs and
 * on WDKUGDN's own rpm axis only, never on the values WDKUGDN holds, so writing it twice changes nothing the second time.
 */
object Wdkugdn {
    /** PSPVDKUG: the pressure ratio at which wdkugd is defined (FR l.130412-130418). */
    const val PSPVDKUG = 0.95

    /** The FR's reference barometric pressure: fpvdk = pvdk / 1013 hPa = 1 (FR l.52995-53010). */
    const val REFERENCE_PVDK_HPA = 1013.0

    /** The FR's reference intake temperature: ftvdk = sqrt(273 / (tans + 273)) = 1 at 0 °C. */
    const val REFERENCE_TANS_C = 0.0

    /**
     * Everything the formula needs. [kfurl] and [kfprg] have rpm on x and the cam angle (°KW) on y; [kfwdkmsn] has rpm on x
     * and kg/h on y; [kumsrl] is in (kg/h)/(1/min)(%); [klaf] is KLAF at [PSPVDKUG].
     */
    class Inputs(
        val wdkugdn: Map3d,
        val kfwdkmsn: Map3d,
        val kfurl: Map3d,
        val kfprg: Map3d,
        val kumsrl: Double,
        val klaf: Double,
    )

    sealed interface Calculation {
        /** [map] is WDKUGDN's map with the calculated values; [cam] is the angle used at each breakpoint. */
        class Done(val map: Map3d, val cam: List<Double>) : Calculation

        /** Nothing is calculated, so nothing can be written. */
        class Refused(val reason: String) : Calculation
    }

    /**
     * [camAngles] holds one angle (°KW) per WDKUGDN breakpoint, null where no log gave one: KFURL's and KFPRG's first cam
     * row is used there.
     */
    fun calculate(inputs: Inputs, camAngles: List<Double?>): Calculation {
        refusal(inputs)?.let { return Calculation.Refused(it) }
        val rpm = inputs.wdkugdn.xAxis
        val output = Map3d(inputs.wdkugdn)
        val used = ArrayList<Double>(rpm.size)
        for (i in rpm.indices) {
            val n = rpm[i]
            val cam = camAngles.getOrNull(i)
            val camUrl = cam ?: inputs.kfurl.yAxis.first()
            val camPrg = cam ?: inputs.kfprg.yAxis.first()
            val rl = inputs.kfurl.lookup(n, camUrl) * (PSPVDKUG * REFERENCE_PVDK_HPA - inputs.kfprg.lookup(n, camPrg))
            if (!rl.isFinite() || rl < 0.0) {
                return Calculation.Refused("rl is $rl % at ${n.toInt()} rpm (KFURL x (0.95 x 1013 hPa - KFPRG)): KFURL or KFPRG does not describe this engine.")
            }
            val msndk = rl * inputs.kumsrl * n / inputs.klaf
            val angle = inputs.kfwdkmsn.lookup(n, msndk)
            if (!angle.isFinite()) return Calculation.Refused("KFWDKMSN gives no throttle angle at ${n.toInt()} rpm and $msndk kg/h.")
            output.zAxis[0][i] = angle
            used.add(cam ?: camUrl)
        }
        return Calculation.Done(output, used)
    }

    private fun refusal(i: Inputs): String? {
        axisProblem("WDKUGDN", "rpm", i.wdkugdn.xAxis, needTwo = false)?.let { return it }
        if (i.wdkugdn.zAxis.size != 1 || i.wdkugdn.zAxis[0].size != i.wdkugdn.xAxis.size) {
            return "WDKUGDN is not a single row of ${i.wdkugdn.xAxis.size} values."
        }
        axisProblem("KFWDKMSN", "rpm", i.kfwdkmsn.xAxis, false)?.let { return it }
        axisProblem("KFWDKMSN", "kg/h", i.kfwdkmsn.yAxis, false)?.let { return it }
        axisProblem("KFURL", "rpm", i.kfurl.xAxis, false)?.let { return it }
        axisProblem("KFURL", "cam angle", i.kfurl.yAxis, false)?.let { return it }
        axisProblem("KFPRG", "rpm", i.kfprg.xAxis, false)?.let { return it }
        axisProblem("KFPRG", "cam angle", i.kfprg.yAxis, false)?.let { return it }
        shapeProblem("KFWDKMSN", i.kfwdkmsn)?.let { return it }
        shapeProblem("KFURL", i.kfurl)?.let { return it }
        shapeProblem("KFPRG", i.kfprg)?.let { return it }
        if (!i.kumsrl.isFinite() || i.kumsrl <= 0.0) return "KUMSRL is ${i.kumsrl}: it must be above zero."
        if (!i.klaf.isFinite() || i.klaf <= 0.0 || i.klaf > 1.0) return "KLAF at 0.95 is ${i.klaf}: it must be above 0 and at most 1."
        return null
    }

    private fun axisProblem(map: String, axis: String, values: Array<Double>, needTwo: Boolean): String? {
        if (values.isEmpty() || (needTwo && values.size < 2)) return "$map has no $axis axis."
        if (values.any { !it.isFinite() }) return "$map's $axis axis holds a value that is not a number."
        if ((1 until values.size).any { values[it] <= values[it - 1] }) {
            return "$map's $axis axis does not increase (${values.joinToString(", ") { trim(it) }}): nothing is calculated."
        }
        return null
    }

    private fun shapeProblem(name: String, map: Map3d): String? {
        if (map.zAxis.size != map.yAxis.size || map.zAxis.any { it.size != map.xAxis.size }) {
            return "$name holds ${map.zAxis.size} rows of values for ${map.yAxis.size} y and ${map.xAxis.size} x breakpoints."
        }
        if (map.zAxis.any { row -> row.any { !it.isFinite() } }) return "$name holds a value that is not a number."
        return null
    }

    private fun trim(v: Double) = if (v == Math.rint(v)) v.toLong().toString() else v.toString()
}

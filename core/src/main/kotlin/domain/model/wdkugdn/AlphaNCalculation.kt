package domain.model.wdkugdn

import domain.math.map.Map3d

/**
 * Builds the choke boundary using the file's throttle-body characteristic (FR l.53016-53025).
 * Driving logs leave the high-throttle and high-RPM cells uncovered, and estimates vary between
 * pulls in the cells they do reach. KFMSNWDK and its inverse therefore stay as stored.
 */
object AlphaNCalculation {
    fun chokeBoundary(
        setup: WdkugdnSetup,
        wdkugdn: Map3d,
        kfwdkmsn: Map3d,
        hack5120: Boolean,
        cam: WdkugdnCam.Result,
    ): Wdkugdn.Calculation? {
        val inputs = setup.inputs(wdkugdn, kfwdkmsn, hack5120) ?: return null
        return Wdkugdn.calculate(inputs, cam.angles)
    }
}

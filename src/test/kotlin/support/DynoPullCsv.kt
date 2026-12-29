package support

import java.io.File
import java.util.Locale

/** A made-up ME7 log holding one 3rd-gear full-throttle pull at a constant 3.5 m/s². */
fun writeConstantAccelMe7Csv(target: File): File {
    val rows = (0..100).joinToString("\n") { i ->
        val t = i * 0.04
        val rpm = 3500.0 + (5950.0 - 3500.0) * (i / 100.0)
        val kmh = (20.0 + 3.50 * t) * 3.6
        String.format(Locale.US, "%.2f,%.1f,190.0,190.0,2350.0,2350.0,831.6,17.0,100.0,100.0,42.0,%.2f,3", t, rpm, kmh)
    }
    target.writeText(
        "TimeStamp,nmot,rl_w,rlsol_w,pvdks_w,pssol_w,pus_w,tans,wdkba,wped_w,ldtvm,vfil_w,gangi\n" +
            "s,U/min,%,%,mbar,mbar,mbar,Grad C,%,%,%,km/h,-\n" + rows + "\n"
    )
    return target
}

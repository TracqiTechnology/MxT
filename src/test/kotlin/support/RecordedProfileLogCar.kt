package support

import data.model.EcuPlatform
import data.profile.ConfigurationProfile
import data.profile.OptimizerConfig
import data.project.Car
import data.project.CarDefinitions
import data.project.ProjectStore
import java.io.File
import kotlin.test.assertNull

/** A legacy car whose linked profile has been saved but whose own settings have never been saved. */
internal class RecordedProfileLogCar(dir: File, val family: EcuPlatform) {
    val root = File(dir, "store")
    val store = ProjectStore(root)
    val profile = ConfigurationProfile(
        name = "Custom logging",
        ecuPlatform = family.name,
        logHeaders = mapOf("RPM_COLUMN_HEADER" to "custom_rpm"),
        med17LogHeaders = mapOf("RPM_COLUMN_HEADER" to "custom_rpm"),
        optimizer = OptimizerConfig(minThrottleAngle = 60.0, mapToleranceMbar = 50.0),
    )
    val car: Car
    val carJson: File

    init {
        store.saveUserProfile(profile)
        val stock = File("example/me7/bin/8D0907551M-0002.bin").copyTo(File(dir, "stock.bin"))
        val xdf = File("example/me7/xdf/8D0907551M-20190711.xdf").copyTo(File(dir, "definition.xdf"))
        val created = store.createCar(
            store.addCustomer("Shop").id, "Profile car", family, stock,
            CarDefinitions(xdf = xdf.absolutePath), profile.name, null, profileSource = Car.USER_PROFILE,
        )
        car = store.updateCar(created.id) { it.copy(setup = it.setup.copy(settings = null)) }
        carJson = File(store.carDir(car.id), "car.json")
        assertNull(car.setup.settings)
    }

    val customLog = log(dir, "profile.csv", "custom_rpm")
    val defaultLog = log(dir, "default.csv", if (family == EcuPlatform.ME7) "nmot" else "nmot_w")

    private fun log(dir: File, name: String, rpmColumn: String): File = File(dir, name).apply {
        writeText(buildString {
            if (family == EcuPlatform.ME7) {
                appendLine("TIME,$rpmColumn,wdkba,ldtvm,pus_w,pvdks_w,gangi,pssol_w,plsol_w,rlsol_w,rl_w,tans")
            } else {
                appendLine("DS1 firmware:test,MED17")
                appendLine("Time(s),Eng spd($rpmColumn) (1/min),Throttle(wdkba) (%),WGDC(tvldste_w) (%)," +
                    "Pres atmo(pu_w) (hPa),Pres before throttle(pvdg1_w) (hPa),Pres tgt before throt(pvds_w) (hPa)," +
                    "Requested load(rlsol_w),Load(rl_w),Charge temp(tanslin)")
            }
            var sample = 0
            for (rpm in listOf(2200, 3200, 4200)) {
                for ((duty, boost) in listOf(0 to 200, 30 to 450, 60 to 700, 90 to 1000)) {
                    repeat(10) {
                        val time = sample++ * 0.05
                        val preThrottle = 1000 + boost
                        appendLine(if (family == EcuPlatform.ME7) {
                            "$time,$rpm,70,$duty,1000,$preThrottle,3,1700,1700,160,158,20"
                        } else {
                            "$time,$rpm,70,$duty,1000,$preThrottle,1700,160,158,20"
                        })
                    }
                }
            }
        })
    }
}

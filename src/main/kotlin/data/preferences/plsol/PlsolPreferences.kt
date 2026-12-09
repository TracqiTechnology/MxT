package data.preferences.plsol

import java.util.prefs.Preferences

object PlsolPreferences {
    private val prefs = Preferences.userNodeForPackage(PlsolPreferences::class.java)

    var barometricPressure: Double
        get() = prefs.get("barometric_pressure_preference", "1013").toDouble()
        set(value) = prefs.put("barometric_pressure_preference", value.toString())

    var intakeAirTemperature: Double
        get() = prefs.get("intake_air_temperature_preference", "20").toDouble()
        set(value) = prefs.put("intake_air_temperature_preference", value.toString())

    var kfurl: Double
        get() = prefs.get("kfurl_preference", "0.1037").toDouble()
        set(value) = prefs.put("kfurl_preference", value.toString())

    /** MED17 pbrints_w (hPa) when no log carried it. One line to change if the default becomes 70 hPa. */
    const val DEFAULT_PBRINTS_HPA = 0.0

    /** MED17: pbrints_w (hPa), the target residual-gas partial pressure the curve adds (psrs_w). */
    var pbrints: Double
        get() = prefs.get("pbrints_preference", DEFAULT_PBRINTS_HPA.toString()).toDouble()
        set(value) = prefs.put("pbrints_preference", value.toString())

    var displacement: Double
        get() = prefs.get("displacement_preference", "2.7").toDouble()
        set(value) = prefs.put("displacement_preference", value.toString())

    var rpm: Int
        get() = prefs.get("rpm_preference", "6000").toInt()
        set(value) = prefs.put("rpm_preference", value.toString())

    var lastDirectory: String
        get() = prefs.get("last_directory", "")
        set(value) = prefs.put("last_directory", value)
}

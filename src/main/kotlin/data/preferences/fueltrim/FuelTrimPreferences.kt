package data.preferences.fueltrim

import domain.model.fueltrim.FuelTrimSettings
import java.util.prefs.Preferences

object FuelTrimPreferences {
    private val prefs = Preferences.userNodeForPackage(FuelTrimPreferences::class.java)

    /** Raised when a stored value changes meaning; [migrate] brings older profiles up to it. */
    private const val SCHEMA_VERSION = 1
    private const val SCHEMA_VERSION_KEY = "schema_version"
    private const val LAMBDA_DEVIATION_KEY = "maximum_lambda_deviation"

    /** The lambda deviation default before schema version 1, which "Apply Settings" stored for everyone. */
    private const val FORMER_DEFAULT_LAMBDA_DEVIATION = 0.05

    fun load(): FuelTrimSettings {
        migrate()
        return FuelTrimSettings(
            trimThresholdPercent = prefs.getDouble("trim_threshold_percent", 3.0),
            minimumSamples = prefs.getInt("minimum_samples", 3),
            // Bug #6: the historical "Max std deviation" key now feeds the outlier
            // tolerance δ so stored user values carry over.
            outlierTolerancePercent = prefs.getDouble("std_dev_limit_percent", 5.0),
            maximumRpmChangePerSecond = prefs.getDouble("maximum_rpm_change_per_second", 1000.0),
            requireClosedLoopWhenAvailable = prefs.getBoolean("require_closed_loop", true),
            maximumLambdaDeviation = prefs.getDouble(LAMBDA_DEVIATION_KEY, FuelTrimSettings().maximumLambdaDeviation)
        )
    }

    fun save(settings: FuelTrimSettings) {
        prefs.putDouble("trim_threshold_percent", settings.trimThresholdPercent)
        prefs.putInt("minimum_samples", settings.minimumSamples)
        prefs.putDouble("std_dev_limit_percent", settings.outlierTolerancePercent)
        prefs.putDouble("maximum_rpm_change_per_second", settings.maximumRpmChangePerSecond)
        prefs.putBoolean("require_closed_loop", settings.requireClosedLoopWhenAvailable)
        prefs.putDouble(LAMBDA_DEVIATION_KEY, settings.maximumLambdaDeviation)
        prefs.putInt(SCHEMA_VERSION_KEY, SCHEMA_VERSION)
    }

    /**
     * Runs once per profile. Version 1: the lambda deviation default became the
     * FR range, so a stored former default is dropped; any other value is kept.
     */
    private fun migrate() {
        if (prefs.getInt(SCHEMA_VERSION_KEY, 0) >= SCHEMA_VERSION) return
        if (prefs.getDouble(LAMBDA_DEVIATION_KEY, Double.NaN) == FORMER_DEFAULT_LAMBDA_DEVIATION) {
            prefs.remove(LAMBDA_DEVIATION_KEY)
        }
        prefs.putInt(SCHEMA_VERSION_KEY, SCHEMA_VERSION)
    }
}

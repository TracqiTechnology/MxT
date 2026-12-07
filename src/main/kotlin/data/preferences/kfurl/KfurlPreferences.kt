package data.preferences.kfurl

import data.preferences.MapPreference

/**
 * The KFURL table the car's setup names. A definition file can hold KFURL twice (the 551M XDF does); the
 * Optimizer judges PLSOL and VE only with the table assigned here or with the only one there is.
 */
object KfurlPreferences : MapPreference("kfurl_title_preference", "kfurl_description_preference", "kfurl_unit_preference")

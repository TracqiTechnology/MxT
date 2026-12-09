package data.preferences.wdkugdn

import data.preferences.MapPreference
import java.util.prefs.Preferences

object WdkugdnPreferences : MapPreference("wdkugdn_title_preference", "wdkugdn_description_preference", "wdkugdn_unit_preference") {
    private val prefs = Preferences.userNodeForPackage(WdkugdnPreferences::class.java)

    /**
     * The engine displacement (litres) a profile stores. The WDKUGDN calculator no longer reads it (#161): the FR's rl
     * is turned back into a mass flow with the BIN's KUMSRL, not with a displacement. Kept because profiles read and write it.
     */
    var displacement: Double
        get() = prefs.get("displacement_preference", "2.7").toDouble()
        set(value) = prefs.put("displacement_preference", value.toString())
}

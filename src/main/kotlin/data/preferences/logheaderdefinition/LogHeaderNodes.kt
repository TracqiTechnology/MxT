package data.preferences.logheaderdefinition

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import java.util.prefs.Preferences

/**
 * Where the log column names are stored: one preferences node per ECU family.
 *
 * ME7 and MED17 both name a column RPM, STFT, LTFT, ... and both enums use the constant's name as the
 * preference key. They used to share one node, so applying a profile that carries both (ME7 first, then
 * MED17) left the MED17 names under the shared keys, and the next export read them back as ME7 names:
 * an ME7 car's log columns turned into the MED17 ones and its logs parsed to no rows. [me7] stays the
 * node the app has always used, [med17] is its own child node, and [migrate] sorts out what an install
 * already stored in the shared node.
 */
internal object LogHeaderNodes {
    val me7: Preferences = Preferences.userNodeForPackage(LogHeaderPreference::class.java)
    val med17: Preferences = me7.node("med17")

    init {
        migrate(me7, med17)
    }

    private const val MIGRATED_KEY = "splitFromSharedNode"

    /**
     * Moves what the shared node holds for MED17 into [med17]. Runs once per install (a marker in [med17]).
     *  - a key both families use: a value that is the OTHER family's default name was written by the other
     *    family, so this family falls back to its own default; any other value was read by both families
     *    until now and is kept for both;
     *  - a key only MED17 uses moves to [med17].
     */
    internal fun migrate(shared: Preferences, med17: Preferences) {
        if (med17.getBoolean(MIGRATED_KEY, false)) return
        val me7Defaults = Me7LogFileContract.Header.entries.associate { it.name to it.defaultHeader }
        val med17Defaults = Med17LogFileContract.Header.entries.associate { it.name to it.defaultHeader }
        for (key in shared.keys()) {
            val value = shared.get(key, null) ?: continue
            val me7Default = me7Defaults[key]
            val med17Default = med17Defaults[key]
            when {
                med17Default == null -> Unit                        // ME7 only (or unknown): stays
                me7Default == null -> {                              // MED17 only: moves
                    med17.put(key, value)
                    shared.remove(key)
                }
                value == med17Default && value != me7Default -> shared.remove(key)   // MED17's name in ME7's slot
                value == me7Default && value != med17Default -> Unit                 // ME7's name in MED17's slot
                else -> med17.put(key, value)                       // a user's own name: both keep it
            }
        }
        med17.putBoolean(MIGRATED_KEY, true)
    }
}

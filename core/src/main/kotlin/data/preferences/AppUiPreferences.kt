package data.preferences

import java.util.prefs.Preferences

/**
 * App-wide (non-car) UI preferences: EULA acceptance, Alpha/Beta disclaimer acknowledgment,
 * and file-chooser last directories.
 *
 * This is the ONLY runtime `java.util.prefs` touchpoint retained in MxT. All per-car calibration
 * files, map assignments, numeric settings, and log headers live exclusively in `ProjectStore`
 * (`car.json`).
 */
interface UiPreferencesStore {
    var eulaAccepted: Boolean
    var disclaimerAccepted: Boolean

    fun lastDirectory(pickerId: String): String
    fun setLastDirectory(pickerId: String, directory: String)
    fun clearLastDirectories()
}

/** Standard picker identifiers for [UiPreferencesStore.lastDirectory]. */
object PickerIds {
    const val BIN = "bin"
    const val XDF = "xdf"
    const val KP = "kp"
    const val WINOLS_CSV = "winols_csv"
    const val GENERIC = "generic"
    const val AFR = "afr"
    const val OPEN_LOOP = "open_loop"
    const val CLOSED_LOOP = "closed_loop"
    const val KFVPDKSD = "kfvpdksd"
    const val LDRPID = "ldrpid"
    const val PLSOL = "plsol"
    const val OPTIMIZER = "optimizer"
    /** The folder "Export R<n>…" last saved to. */
    const val EXPORT_BIN = "export_bin"
}

/**
 * JVM [Preferences]-backed implementation of [UiPreferencesStore].
 *
 * On first read of EULA / disclaimer flags, checks legacy v1/v2 preference nodes read-only so
 * upgrading desktop users are not re-prompted for already-accepted legal dialogs.
 */
class AppUiPreferences(
    private val node: Preferences = Preferences.userRoot().node("com/tracqi/mxt/ui"),
    private val legacyRoot: Preferences? = Preferences.userRoot().node("data/preferences"),
    private val legacyUserRoot: Preferences? = runCatching { legacyRoot?.parent()?.parent() }.getOrNull(),
) : UiPreferencesStore {

    companion object {
        private const val EULA_KEY = "eula_accepted"
        private const val DISCLAIMER_KEY = "alpha_beta_disclaimer_accepted"
        private const val DIR_PREFIX = "last_dir_"
    }

    override var eulaAccepted: Boolean
        get() {
            if (node.getBoolean(EULA_KEY, false)) return true
            val legacy = runCatching {
                legacyRoot?.takeIf { it.nodeExists("eula") }
                    ?.node("eula")?.getBoolean("eula_accepted", false) ?: false
            }.getOrDefault(false)
            if (legacy) node.putBoolean(EULA_KEY, true)
            return legacy
        }
        set(value) {
            node.putBoolean(EULA_KEY, value)
        }

    override var disclaimerAccepted: Boolean
        get() {
            if (node.getBoolean(DISCLAIMER_KEY, false)) return true
            val legacy = runCatching {
                legacyRoot?.takeIf { it.nodeExists("disclaimer") }
                    ?.node("disclaimer")?.getBoolean("alpha_beta_disclaimer_accepted", false) ?: false
            }.getOrDefault(false)
            if (legacy) node.putBoolean(DISCLAIMER_KEY, true)
            return legacy
        }
        set(value) {
            node.putBoolean(DISCLAIMER_KEY, value)
        }

    override fun lastDirectory(pickerId: String): String {
        val current = node.get(DIR_PREFIX + pickerId, "")
        if (current.isNotEmpty()) return current
        return readLegacyDirectory(pickerId)
    }

    override fun setLastDirectory(pickerId: String, directory: String) {
        node.put(DIR_PREFIX + pickerId, directory)
    }

    override fun clearLastDirectories() {
        runCatching {
            node.keys().filter { it.startsWith(DIR_PREFIX) }.forEach { node.remove(it) }
        }
    }

    private fun readLegacyDirectory(pickerId: String): String {
        val root = legacyRoot
        val userRoot = legacyUserRoot
        if (root == null && userRoot == null) return ""
        return runCatching {
            when (pickerId) {
                PickerIds.BIN, PickerIds.XDF, PickerIds.GENERIC, PickerIds.AFR, PickerIds.OPEN_LOOP ->
                    if (root != null && root.nodeExists("filechooser")) root.node("filechooser").get("last_directory", "") else ""
                PickerIds.KP -> {
                    val dotted = if (userRoot != null && userRoot.nodeExists("data.preferences.kp.KpFileChooserPreferences")) {
                        userRoot.node("data.preferences.kp.KpFileChooserPreferences").get("kp_last_dir", "")
                    } else ""
                    dotted.ifEmpty {
                        if (root != null && root.nodeExists("kp")) root.node("kp").get("kp_last_dir", "") else ""
                    }
                }
                PickerIds.WINOLS_CSV -> {
                    val dotted = if (userRoot != null && userRoot.nodeExists("data.preferences.csv.WinOlsCsvFileChooserPreferences")) {
                        userRoot.node("data.preferences.csv.WinOlsCsvFileChooserPreferences").get("winols_csv_last_dir", "")
                    } else ""
                    dotted.ifEmpty {
                        if (root != null && root.nodeExists("csv")) root.node("csv").get("winols_csv_last_dir", "") else ""
                    }
                }
                PickerIds.CLOSED_LOOP ->
                    if (root != null && root.nodeExists("closedloopfueling")) root.node("closedloopfueling").get("last_directory_preference", "") else ""
                PickerIds.KFVPDKSD ->
                    if (root != null && root.nodeExists("kfvpdksd")) root.node("kfvpdksd").get("last_directory_preference", "") else ""
                PickerIds.LDRPID ->
                    if (root != null && root.nodeExists("ldrpid")) root.node("ldrpid").get("last_directory", "") else ""
                PickerIds.PLSOL ->
                    if (root != null && root.nodeExists("plsol")) root.node("plsol").get("last_directory", "") else ""
                PickerIds.OPTIMIZER ->
                    if (root != null && root.nodeExists("optimizer")) root.node("optimizer").get("optimizer_last_directory", "") else ""
                else -> ""
            }
        }.getOrDefault("")
    }
}

/** Pure in-memory [UiPreferencesStore] for isolated tests and headless runs. */
class InMemoryUiPreferencesStore(
    override var eulaAccepted: Boolean = true,
    override var disclaimerAccepted: Boolean = true,
) : UiPreferencesStore {
    private val dirs = mutableMapOf<String, String>()

    override fun lastDirectory(pickerId: String): String = dirs[pickerId].orEmpty()
    override fun setLastDirectory(pickerId: String, directory: String) { dirs[pickerId] = directory }
    override fun clearLastDirectories() { dirs.clear() }
}

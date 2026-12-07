package data.project

import data.preferences.bin.BinFilePreferences
import data.preferences.csv.WinOlsCsvFilePreferences
import data.preferences.a2l.A2lFilePreferences
import data.preferences.kp.KpFilePreferences
import data.preferences.platform.EcuPlatformPreference
import data.preferences.xdf.XdfFilePreferences
import java.io.File

/**
 * First start after the upgrade: today's loaded files and settings become the customer "You" with
 * one car whose BIN is copied in as R0. The user's original files and the preferences are never
 * modified. The `migratedFromPreferences` flag is set only after everything is persisted, so a
 * failure (a copy error) leaves it unset and the next start retries from scratch.
 */
object ProjectMigration {

    const val CUSTOMER_NAME = "You"

    /** True when any stored file path (BIN, XDF, KP, A2L, WinOLS CSV) is set. */
    fun hasOldState(): Boolean = listOf(
        BinFilePreferences.getStoredFile(), XdfFilePreferences.getStoredFile(), KpFilePreferences.getStoredFile(),
        A2lFilePreferences.getStoredFile(), WinOlsCsvFilePreferences.getStoredFile(),
    ).any { it.path.isNotEmpty() }

    /** Returns null when done (or nothing to do), otherwise why it could not finish. */
    fun migrateIfNeeded(store: ProjectStore): String? {
        if (store.migratedFromPreferences) return null
        if (!hasOldState()) {
            store.markMigratedFromPreferences()
            return null
        }
        var customer: Customer? = null
        var car: Car? = null
        return try {
            customer = store.addCustomer(CUSTOMER_NAME)
            car = adoptPreferences(store, customer)
            store.markMigratedFromPreferences()
            null
        } catch (e: Exception) {
            car?.let { store.deleteCar(it.id) }
            customer?.let { store.deleteCustomer(it.id) }
            "Could not move your files and settings into MxT's project store: ${e.message}. MxT will try again at the next start."
        }
    }

    /**
     * Makes a car of [customer] from the stored preferences: the BIN as R0 (named after its file),
     * the definitions, the working BIN, the ECU family and the setup. Returns null when no path is set.
     */
    fun adoptPreferences(store: ProjectStore, customer: Customer): Car? {
        if (!hasOldState()) return null
        val files = PrefsBridge.captureFiles()
        val bin = BinFilePreferences.getStoredFile().takeIf { it.path.isNotEmpty() }
        val firstDefinition = listOfNotNull(files.definitions.xdf, files.definitions.kp, files.definitions.a2l, files.definitions.winOlsCsv)
            .firstOrNull()?.let { File(it) }
        val name = (bin ?: firstDefinition)?.nameWithoutExtension?.ifBlank { null } ?: "My car"
        val family = EcuPlatformPreference.platform
        val setup = PrefsBridge.captureSetup(name)
        return if (bin != null && bin.isFile) {
            store.createCar(
                customerId = customer.id, name = name, family = family, stockBin = bin,
                definitions = files.definitions, profileName = null, partNumber = null,
                workingBin = bin, r0Name = bin.name, setup = setup,
            )
        } else {
            store.createCarWithoutBin(
                customerId = customer.id, name = name, family = family, workingBin = files.workingBin,
                definitions = files.definitions, profileName = null, partNumber = null, setup = setup,
            )
        }
    }
}

package data.preferences.logheaderdefinition

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.profile.ProfileManager
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * A test (or a screen) may set a column name on the enum for a while without saving it, as the MED9
 * log tests do. Exporting the settings (what every capture into a car record does) must record what
 * is saved, or the default, never that passing value; otherwise the next car open applies it for good.
 */
class LogHeaderTransientValueTest {
    private val rpm = Me7LogFileContract.Header.RPM_COLUMN_HEADER
    private val med17Rpm = Med17LogFileContract.Header.RPM_COLUMN_HEADER
    private val before = rpm.header to med17Rpm.header

    @AfterTest
    fun restore() {
        rpm.header = before.first
        med17Rpm.header = before.second
    }

    @Test
    fun `an unsaved column name on the enum is not exported`() {
        rpm.header = "nmot_w"
        med17Rpm.header = "nmot_transient"

        val settings = ProfileManager.exportSettings("car")

        assertEquals("nmot", settings.logHeaders.getValue(rpm.name))
        assertEquals("nmot_w", settings.med17LogHeaders.getValue(med17Rpm.name))
    }

    @Test
    fun `reloading the saved headers drops an unsaved column name`() {
        rpm.header = "nmot_w"
        LogHeaderPreference.loadHeaders()
        assertEquals("nmot", rpm.header)
    }
}

package data.preferences.logheaderdefinition

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import java.util.UUID
import java.util.prefs.Preferences
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** What an install that stored both families in one node keeps when the nodes are split. */
class LogHeaderNodeMigrationTest {
    private val root = Preferences.userRoot().node("test-log-header-migration-${UUID.randomUUID()}")
    private val shared = root.node("shared")
    private val med17 = shared.node("med17")

    @AfterTest
    fun cleanUp() = root.removeNode()

    private val me7Rpm = Me7LogFileContract.Header.RPM_COLUMN_HEADER
    private val med17Rpm = Med17LogFileContract.Header.RPM_COLUMN_HEADER

    @Test
    fun `a value that is the other family's default is dropped, the family falls back to its own default`() {
        // Written by MED17 into the ME7 slot (rpm), and by ME7 into the MED17 slot (boost pressure)
        val boostMe7 = Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER
        val boostMed17 = Med17LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER
        assertEquals(false, boostMe7.defaultHeader == boostMed17.defaultHeader, "the two families name it differently")
        shared.put(me7Rpm.name, med17Rpm.defaultHeader)
        shared.put(boostMed17.name, boostMe7.defaultHeader)

        LogHeaderNodes.migrate(shared, med17)

        assertNull(shared.get(me7Rpm.name, null), "ME7 rpm falls back to nmot")
        assertNull(med17.get(med17Rpm.name, null), "MED17 rpm is not stored: its default")
        assertEquals(boostMe7.defaultHeader, shared.get(boostMe7.name, null), "ME7 keeps its own name")
        assertNull(med17.get(boostMed17.name, null), "MED17 boost pressure falls back to its default")
    }

    @Test
    fun `a user's own name in a key both families use is kept for both`() {
        shared.put(me7Rpm.name, "rpm_user")

        LogHeaderNodes.migrate(shared, med17)

        assertEquals("rpm_user", shared.get(me7Rpm.name, null))
        assertEquals("rpm_user", med17.get(med17Rpm.name, null))
    }

    @Test
    fun `a key only MED17 uses moves to the MED17 node`() {
        val med17Only = Med17LogFileContract.Header.entries.map { it.name }
            .first { name -> Me7LogFileContract.Header.entries.none { it.name == name } }
        shared.put(med17Only, "custom_name")

        LogHeaderNodes.migrate(shared, med17)

        assertNull(shared.get(med17Only, null))
        assertEquals("custom_name", med17.get(med17Only, null))
    }

    @Test
    fun `a key only ME7 uses stays and is not copied`() {
        val me7Only = Me7LogFileContract.Header.entries.map { it.name }
            .first { name -> Med17LogFileContract.Header.entries.none { it.name == name } }
        shared.put(me7Only, "custom_name")

        LogHeaderNodes.migrate(shared, med17)

        assertEquals("custom_name", shared.get(me7Only, null))
        assertNull(med17.get(me7Only, null))
    }

    @Test
    fun `it runs once, a later value in either node is not touched`() {
        LogHeaderNodes.migrate(shared, med17)
        shared.put(me7Rpm.name, med17Rpm.defaultHeader)   // after the split this is the user's own choice

        LogHeaderNodes.migrate(shared, med17)

        assertEquals(med17Rpm.defaultHeader, shared.get(me7Rpm.name, null))
    }
}

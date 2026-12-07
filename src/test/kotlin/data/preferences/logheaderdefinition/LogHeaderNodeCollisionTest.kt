package data.preferences.logheaderdefinition

import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import support.GlobalTestStateSnapshot
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The ME7 and MED17 log header preferences are two families with two sets of column names. Some names
 * are the same key in both (RPM, STFT, LTFT, ...); applying a profile that carries both must leave each
 * family with its own names.
 */
class LogHeaderNodeCollisionTest {
    private val me7Before = Me7LogFileContract.Header.entries.associateWith { it.header }
    private val med17Before = Med17LogFileContract.Header.entries.associateWith { it.header }

    @BeforeTest
    fun startFromDefaults() {
        me7Before.forEach { (h, v) -> h.header = v }
    }

    @AfterTest
    fun restoreHeaders() {
        me7Before.forEach { (h, v) -> h.header = v }
        med17Before.forEach { (h, v) -> h.header = v }
    }

    @Test
    fun `ME7 rpm column keeps its name after two snapshot capture and restore cycles`() {
        assertEquals("nmot", Me7LogFileContract.Header.RPM_COLUMN_HEADER.header, "the ME7 default")
        assertEquals("nmot_w", Med17LogFileContract.Header.RPM_COLUMN_HEADER.header, "the MED17 default")

        GlobalTestStateSnapshot.capture().restore()
        GlobalTestStateSnapshot.capture().restore()

        assertEquals("nmot", Me7LogFileContract.Header.RPM_COLUMN_HEADER.header)
        assertEquals("nmot", LogHeaderPreference.getHeader(Me7LogFileContract.Header.RPM_COLUMN_HEADER))
        assertEquals("nmot_w", Med17LogHeaderPreference.getHeader(Med17LogFileContract.Header.RPM_COLUMN_HEADER))
    }

    @Test
    fun `every header present in both families keeps its own default through an export and apply round trip`() {
        val shared = Me7LogFileContract.Header.entries.map { it.name }
            .intersect(Med17LogFileContract.Header.entries.map { it.name }.toSet())
        assertEquals(true, shared.isNotEmpty())

        repeat(2) { GlobalTestStateSnapshot.capture().restore() }

        for (name in shared) {
            val me7 = Me7LogFileContract.Header.valueOf(name)
            val med17 = Med17LogFileContract.Header.valueOf(name)
            assertEquals(me7Before.getValue(me7), me7.header, "ME7 $name")
            assertEquals(med17Before.getValue(med17), med17.header, "MED17 $name")
        }
    }
}

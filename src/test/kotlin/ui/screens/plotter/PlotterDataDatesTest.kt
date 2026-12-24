package ui.screens.plotter

import data.logs.LogFacts
import data.logs.LogKind
import data.logs.LogOrigin
import data.logs.RevisionLogStore
import data.logs.StoredLog
import data.model.EcuPlatform
import data.project.Car
import data.project.Revision
import ui.components.LocalizedDates
import java.io.File
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PlotterDataDatesTest {
    private val usa = LocalizedDates(Locale.forLanguageTag("en-US"))
    private val britain = LocalizedDates(Locale.forLanguageTag("en-GB"))
    private val germany = LocalizedDates(Locale.forLanguageTag("de"))

    private fun log(startedAt: String?, addedAt: String? = "2026-01-02T03:04:05Z") = StoredLog(
        carId = "car-1", revision = 238, file = File("pull.csv"), origin = LogOrigin.IMPORTED, originalName = "pull.csv",
        addedAt = addedAt, sha256 = "sha", facts = LogFacts(kind = LogKind.ME7LOGGER_CSV, startedAt = startedAt),
    )

    // ── Revision header date ────────────────────────────────────────────────────────────────────

    @Test
    fun `header date is the day the revision was created, in each locale`() {
        val createdAt = "2025-10-14T19:42:00Z"
        assertEquals("10/14/2025", revisionHeaderDate(238, createdAt, usa, ZoneOffset.UTC))
        assertEquals("14/10/2025", revisionHeaderDate(238, createdAt, britain, ZoneOffset.UTC))
        assertEquals("14.10.2025", revisionHeaderDate(238, createdAt, germany, ZoneOffset.UTC))
    }

    @Test
    fun `header date is the user's calendar day, not the UTC day`() {
        // 02:30 UTC on the 15th is still the evening of the 14th in Los Angeles (UTC-7 in October).
        val createdAt = "2025-10-15T02:30:00Z"
        assertEquals("10/15/2025", revisionHeaderDate(1, createdAt, usa, ZoneOffset.UTC))
        assertEquals("10/14/2025", revisionHeaderDate(1, createdAt, usa, ZoneId.of("America/Los_Angeles")))
    }

    @Test
    fun `car logs has no header date`() {
        assertNull(revisionHeaderDate(RevisionLogStore.UNASSIGNED_REVISION, "2025-10-14T19:42:00Z", usa, ZoneOffset.UTC))
    }

    @Test
    fun `an unreadable or missing creation time has no header date`() {
        assertNull(revisionHeaderDate(3, "last Tuesday", usa, ZoneOffset.UTC))
        assertNull(revisionHeaderDate(3, "", usa, ZoneOffset.UTC))
        assertNull(revisionHeaderDate(3, null, usa, ZoneOffset.UTC))
    }

    @Test
    fun `header text is the label, a dot and the date`() {
        assertEquals("Rev. 238 · 10/14/2025", groupTitleText("Rev. 238", "10/14/2025"))
        assertEquals("Rev. 0 · 14.10.2025", groupTitleText("Rev. 0", "14.10.2025"))
        assertEquals("Rev. 5", groupTitleText("Rev. 5", null))
        assertEquals("Car logs", groupTitleText(RevisionLogStore.revisionLabel(RevisionLogStore.UNASSIGNED_REVISION), null))
    }

    @Test
    fun `creation times come from the car's revisions by number`() {
        fun rev(n: Int, created: String) =
            Revision(number = n, name = "R$n", binFileName = "R$n.bin", sourceFileName = "x.bin", createdAt = created)
        val car = Car(
            id = "car-1", customerId = "c", name = "S4", family = EcuPlatform.ME7, createdAt = "2025-01-01T00:00:00Z",
            revisions = listOf(rev(0, "2025-01-01T00:00:00Z"), rev(238, "2025-10-14T19:42:00Z")),
        )
        assertEquals(mapOf(0 to "2025-01-01T00:00:00Z", 238 to "2025-10-14T19:42:00Z"), LogPlotterUiState(car = car).revisionCreatedAt)
        assertEquals(emptyMap(), LogPlotterUiState(car = null).revisionCreatedAt)
    }

    // ── Log row date and time ───────────────────────────────────────────────────────────────────

    @Test
    fun `log time is the recording start the file states, in each locale`() {
        val l = log(startedAt = "2025-10-14T15:42:07")
        assertEquals("10/14/2025 3:42 PM", logRecordedAt(l, usa))
        assertEquals("14/10/2025 15:42", logRecordedAt(l, britain))
        assertEquals("14.10.2025 15:42", logRecordedAt(l, germany))
    }

    @Test
    fun `log time is the wall clock the file states, whatever the machine's zone`() {
        // ME7Logger and MxT write the laptop's local clock with no zone; it is shown as written.
        assertEquals("10/14/2025 11:59 PM", logRecordedAt(log("2025-10-14T23:59:30"), usa))
    }

    @Test
    fun `a log whose file states no start time shows no time, not the import time`() {
        assertNull(logRecordedAt(log(startedAt = null, addedAt = "2026-01-02T03:04:05Z"), usa))
    }

    @Test
    fun `an unreadable start time shows no time`() {
        assertNull(logRecordedAt(log(startedAt = "14 Oct"), usa))
    }
}

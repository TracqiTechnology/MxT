package data.logs

import data.model.EcuPlatform
import data.project.Car
import data.project.Revision
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** The checks of a log against its car, with made-up values (the screens run them on real logs in the replay tests). */
class LogVerdictsTest {
    private fun rev(n: Int, source: String, bin: String = "R$n.bin") =
        Revision(number = n, name = "Rev $n", binFileName = bin, sourceFileName = source, createdAt = "2026-01-01T00:00:00Z")

    private fun car(vin: String? = null, part: String? = null, revisions: List<Revision> = emptyList()) = Car(
        id = "c", customerId = "u", name = "Test", family = EcuPlatform.MED17, partNumber = part, vin = vin,
        revisions = revisions, createdAt = "2026-01-01T00:00:00Z",
    )

    private fun ds1(vin: String? = "TESTVIN0000000001", flash: String? = "E:\\flash\\stage1_final.bin") =
        LogFacts(kind = LogKind.DS1_CSV, vin = vin, lastFlash = flash)

    @Test
    fun `the last-flashed name is the base name of a card path, matched on the source name or the stored name, any case`() {
        val revisions = listOf(rev(0, "stock.bin"), rev(1, "tuned.bin"), rev(2, "Stage1_Final.BIN"))
        assertEquals(FlashVerdict.Named(2), LogVerdicts.lastFlash(car(revisions = revisions), ds1()))
        // The stored name R1.bin counts too.
        assertEquals(FlashVerdict.Named(1), LogVerdicts.lastFlash(car(revisions = revisions), ds1(flash = "/media/card/R1.bin")))
        assertEquals(FlashVerdict.Unknown, LogVerdicts.lastFlash(car(revisions = revisions), ds1(flash = "other.bin")))
        assertEquals(
            FlashVerdict.Several(listOf(0, 2)),
            LogVerdicts.lastFlash(car(revisions = listOf(rev(0, "stage1_final.bin"), rev(1, "x.bin"), rev(2, "STAGE1_FINAL.bin"))), ds1()),
        )
    }

    @Test
    fun `a log with no last-flash field, and a log that is not a DS1, have no flash verdict`() {
        val c = car(revisions = listOf(rev(0, "stock.bin")))
        assertNull(LogVerdicts.lastFlash(c, ds1(flash = null)))
        assertNull(LogVerdicts.lastFlash(c, LogFacts(kind = LogKind.ME7LOGGER_CSV, partNumber = "8D0907551M")))
        assertNull(LogVerdicts.lastFlash(c, LogFacts(kind = LogKind.MXT_LOGGER_CSV)))
    }

    @Test
    fun `the VIN match is exact and ignores case, and a car without a VIN is not checked`() {
        assertEquals(Verdict(Tone.OK, "VIN in the log is this car's"), LogVerdicts.vin(car(vin = "testvin0000000001"), ds1()))
        assertEquals(Verdict(Tone.BAD, "VIN in the log is not this car's"), LogVerdicts.vin(car(vin = "TESTVIN0000000002"), ds1()))
        assertEquals(Verdict(Tone.BAD, "VIN in the log is not this car's"), LogVerdicts.vin(car(vin = "TESTVIN000000000"), ds1()))
        assertEquals(Verdict(Tone.WARN, "VIN not checked: this car has no VIN on record"), LogVerdicts.vin(car(vin = null), ds1()))
        assertNull(LogVerdicts.vin(car(vin = "X"), ds1(vin = null)))
    }

    @Test
    fun `the ECU check compares part numbers and only an ME7Logger log with a part number has one`() {
        val log = LogFacts(kind = LogKind.ME7LOGGER_CSV, partNumber = "1K0907115S")
        assertEquals(Tone.OK, LogVerdicts.ecu(car(part = "1k0907115s"), log)?.tone)
        assertEquals(Tone.BAD, LogVerdicts.ecu(car(part = "8D0907551M"), log)?.tone)
        assertEquals(Tone.WARN, LogVerdicts.ecu(car(part = null), log)?.tone)
        assertEquals(true, LogVerdicts.otherEcu(car(part = "8D0907551M"), log))
        assertEquals(false, LogVerdicts.otherEcu(car(part = null), log))
        assertNull(LogVerdicts.ecu(car(part = "8D0907551M"), LogFacts(kind = LogKind.ME7LOGGER_CSV)))
        assertNull(LogVerdicts.ecu(car(part = "8D0907551M"), LogFacts(kind = LogKind.WIDEBAND_CSV, partNumber = "X")))
    }

    @Test
    fun `a car recorded without the index letter is not told its own log is another ECU's`() {
        // Cars made from a MED9 BIN before the detector read the letter hold "1K0907115"; the logger header has "1K0907115S".
        val log = LogFacts(kind = LogKind.ME7LOGGER_CSV, partNumber = "1K0907115S")
        assertEquals(
            Verdict(Tone.WARN, "Not checked: this car's part number has no index letter (1K0907115)"),
            LogVerdicts.ecu(car(part = "1K0907115"), log),
        )
        assertEquals(false, LogVerdicts.otherEcu(car(part = "1K0907115"), log))
        // Another number, another letter, and a longer number that only starts the same are still other ECUs.
        for (other in listOf("1K0907116", "1K0907115J", "1K090711")) {
            assertEquals(Tone.BAD, LogVerdicts.ecu(car(part = other), log)?.tone, other)
        }
    }

    @Test
    fun `revisions are listed the way the screen says them`() {
        assertEquals("Rev. 1", LogVerdicts.revisionList(listOf(1)))
        assertEquals("Rev. 1 and Rev. 2", LogVerdicts.revisionList(listOf(1, 2)))
        assertEquals("Rev. 1, Rev. 2 and Rev. 4", LogVerdicts.revisionList(listOf(1, 2, 4)))
    }
}

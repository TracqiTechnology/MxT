package domain.model.me7settings

import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import domain.model.me7settings.Me7SettingsFixture.REV_LIMIT
import java.io.File
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Expected bytes are derived by hand from the public 8D0907551M-0002 BIN: engine speeds are u16 little-endian at
 * 0.25 rpm, KFTSRL is 9 x 10 bytes at 0x1A474 (0.1 ms) under an rpm axis at 0x1A461 (40 rpm).
 */
class Me7SettingsRevLimitTest {
    private val definitions = Me7SettingsFixture.xdf

    private class Written(val plan: RevLimitPlan, val before: ByteArray, val bin: File, val names: List<String>) {
        fun changes() = Me7SettingsFixture.changes(before, bin.readBytes())
        fun expect(vararg regions: Pair<Int, String>) = Me7SettingsFixture.expect(before, *regions)
    }

    private fun write(
        edits: RevLimitEdits,
        bin: File = Me7SettingsFixture.copy(),
        definitions: List<TableDefinition> = this.definitions,
        restore: DwellRestore? = null,
    ): Written {
        val gateway = Me7SettingsFixture.gateway(definitions)
        val snapshot = Me7Settings.read(Me7SettingsFixture.state(definitions, bin), REV_LIMIT)
        val plan = RevLimit.plan(snapshot, edits, restore, gateway)
        assertNull(plan.refusal)
        val before = bin.readBytes()
        val batch = snapshot.prepare(plan.values, bin, gateway).getOrThrow()
        if (batch.isNotEmpty()) gateway.writeBatchToFile(bin, batch)
        return Written(plan, before, bin, batch.map { it.first.tableName.substringBefore(" (") })
    }

    private fun read(bin: File, definitions: List<TableDefinition> = this.definitions) =
        RevLimitState.of(Me7Settings.read(Me7SettingsFixture.state(definitions, bin), REV_LIMIT))

    @Test
    fun `the stock file reads 6800 rpm with torque and no launch, and opening it changes nothing`() {
        val state = read(Me7SettingsFixture.copy())
        assertEquals(6800.0, state.rev)
        assertEquals(CutBy.TORQUE, state.cutBy)
        assertFalse(state.launch)
        val written = write(RevLimitEdits())
        assertTrue(written.names.isEmpty())
        // Typing back what the file holds, or a toggle without a speed, writes nothing either.
        assertTrue(write(RevLimitEdits(rev = 6800.0)).names.isEmpty())
        assertTrue(write(RevLimitEdits(launch = true)).names.isEmpty())
        assertTrue(write(RevLimitEdits(launch = true, releasedAbove = 5.0)).names.isEmpty())
    }

    @Test
    fun `a new rev limit moves both limits and the overspeed fault`() {
        val written = write(RevLimitEdits(rev = 6960.0))
        assertEquals(written.expect(0x1630A to "C0 6C", 0x16312 to "C0 6C", 0x13B52 to "70 71"), written.changes())
        assertEquals(listOf("NMAX", "NMAXOG", "NMAXF"), written.names)
        assertEquals(6960.0, read(written.bin).rev)
        assertTrue(write(RevLimitEdits(rev = 6960.0), written.bin).names.isEmpty())
    }

    @Test
    fun `preparing a write refuses a partial definition overlap by name and leaves the BIN unchanged`() {
        // NMAX occupies 0x1630A and 0x1630B. This definition claims only its high byte.
        val overlapping = TableDefinition(
            "OverlappingByte", "", null, null,
            AxisDefinition("z", 0, 0x1630B, 1, 8, 1, 1, "", "X", "X", emptyList()),
        )
        val all = definitions + overlapping
        val bin = Me7SettingsFixture.copy()
        val before = bin.readBytes()
        val gateway = Me7SettingsFixture.gateway(all)
        val snapshot = Me7Settings.read(Me7SettingsFixture.state(all, bin), REV_LIMIT)
        val plan = RevLimit.plan(snapshot, RevLimitEdits(rev = 6960.0), null, gateway)
        assertNull(plan.refusal)

        val prepared = snapshot.prepare(plan.values, bin, gateway)

        assertEquals("NMAX overlaps OverlappingByte", prepared.exceptionOrNull()?.message)
        assertContentEquals(before, bin.readBytes())
    }

    @Test
    fun `a launch toggle without a speed leaves other edits as with launch off`() {
        val written = write(RevLimitEdits(rev = 6960.0, launch = true))
        assertEquals(written.expect(0x1630A to "C0 6C", 0x16312 to "C0 6C", 0x13B52 to "70 71"), written.changes())
    }

    private fun launchRegions() = arrayOf(
        0x1630A to "00 41", 0x16304 to "C8 00", 0x1157E to "01", 0x16308 to "00 00", 0x1631A to "FF FF",
        0x16316 to "00",
    )

    @Test
    fun `launch control turns the two limits around`() {
        val written = write(RevLimitEdits(launch = true, launchAt = 4160.0))
        assertEquals(written.expect(*launchRegions()), written.changes())
        assertEquals(-48.0, written.plan.values.getValue("TMOTNMX").zAxis[0][0])
        val state = read(written.bin)
        assertTrue(state.launch)
        assertEquals(4160.0, state.launchAt)
        assertEquals(6800.0, state.rev)
        assertTrue(write(RevLimitEdits(launch = true, launchAt = 4160.0), written.bin).names.isEmpty())

        val off = write(RevLimitEdits(launch = false), written.bin)
        assertEquals(off.expect(0x1630A to "40 6A"), off.changes())
        assertEquals(listOf("NMAX"), off.names)
    }

    @Test
    fun `the WinOLS export writes the first word of NMAXOG and leaves the second`() {
        val csv = Me7SettingsFixture.csv
        val launch = write(RevLimitEdits(launch = true, launchAt = 4160.0), definitions = csv)
        assertEquals(launch.expect(*launchRegions()), launch.changes())
        val raised = write(RevLimitEdits(rev = 6960.0), definitions = csv)
        assertEquals(raised.expect(0x1630A to "C0 6C", 0x16312 to "C0 6C", 0x13B52 to "70 71"), raised.changes())
        assertEquals("C0 12", "%02X %02X".format(raised.bin.readBytes()[0x16314], raised.bin.readBytes()[0x16315]))
    }

    @Test
    fun `the KP alone offers NMAXOG's first word for launch and rev limit, leaving NMXDKPU untouched`() {
        val kp = Me7SettingsFixture.kp
        val snapshot = Me7Settings.read(Me7SettingsFixture.state(kp, Me7SettingsFixture.copy()), REV_LIMIT)
        assertFalse("NMAXOG" in snapshot.missing)
        val launch = write(RevLimitEdits(launch = true, launchAt = 4160.0), definitions = kp)
        assertEquals(launch.expect(*launchRegions()), launch.changes())
        assertEquals("C0 12", "%02X %02X".format(launch.bin.readBytes()[0x16314], launch.bin.readBytes()[0x16315]))
        val raised = write(RevLimitEdits(rev = 6960.0), definitions = kp)
        assertEquals(raised.expect(0x1630A to "C0 6C", 0x16312 to "C0 6C", 0x13B52 to "70 71"), raised.changes())
        assertEquals("C0 12", "%02X %02X".format(raised.bin.readBytes()[0x16314], raised.bin.readBytes()[0x16315]))
    }

    private fun ignitionRegions() = arrayOf(
        0x1A468 to "A9 AA", 0x1A4BA to "0E 0E 0E 0F 10 11 13 15 18 19", 0x1A4C4 to "00 00 00 00 00 00 00 00 00 00",
        0x1A34B to "00", 0x1630A to "D0 6B", 0x16312 to "D0 6B", 0x16304 to "C8 00",
    )

    private fun ignition(rev: Double = 6800.0) = write(RevLimitEdits(cutBy = CutBy.IGNITION, rev = rev))

    @Test
    fun `the ignition cut ends the dwell map in zero and backs it with the limits`() {
        val written = write(RevLimitEdits(cutBy = CutBy.IGNITION))
        assertEquals(written.expect(*ignitionRegions()), written.changes())
        assertEquals(listOf("NMAX", "NMAXOG", "DNMAXH", "KFTSRL", "FTOMN"), written.names)
        val state = read(written.bin)
        assertEquals(CutBy.IGNITION, state.cutBy)
        assertEquals(6800.0, state.rev)
        assertTrue(write(RevLimitEdits(cutBy = CutBy.IGNITION), written.bin).names.isEmpty())
    }

    @Test
    fun `lowering a cut takes the dwell the map had just below it`() {
        val bin = ignition().bin
        val lowered = write(RevLimitEdits(rev = 5800.0), bin)
        // Between the 4000 rpm row and the 6760 rpm row, 1760/2760 of the way, to the nearest 0.1 ms.
        assertEquals(
            lowered.expect(
                0x1A468 to "90 91", 0x1A4BA to "0E 0E 0F 10 11 12 14 16 1A 1B",
                0x1630A to "30 5C", 0x16312 to "30 5C",
            ),
            lowered.changes(),
        )
        assertEquals(5800.0, read(bin).rev)
    }

    @Test
    fun `raising a cut keeps the dwell row`() {
        val bin = ignition().bin
        val raised = write(RevLimitEdits(rev = 7000.0), bin)
        assertEquals(
            raised.expect(0x1A468 to "AE AF", 0x1630A to "F0 6E", 0x16312 to "F0 6E", 0x13B52 to "A0 73"),
            raised.changes(),
        )
        assertEquals(7000.0, read(bin).rev)
    }

    @Test
    fun `a typed cell wins over the sampled dwell and combines with launch`() {
        val written = write(
            RevLimitEdits(cutBy = CutBy.IGNITION, launch = true, launchAt = 4160.0, dwell = mapOf((7 to 0) to 2.0)),
        )
        val bytes = written.bin.readBytes()
        assertEquals(0x14, bytes[0x1A4BA].toInt())
        assertEquals("00 41", "%02X %02X".format(bytes[0x1630A], bytes[0x1630B]))
        assertEquals("D0 6B", "%02X %02X".format(bytes[0x16312], bytes[0x16313]))
        val state = read(written.bin)
        assertTrue(state.launch)
        assertEquals(CutBy.IGNITION, state.cutBy)
    }

    private fun patched(vararg regions: Pair<Int, String>): File {
        val bytes = Me7SettingsFixture.STOCK.readBytes()
        regions.forEach { (offset, hex) ->
            hex.split(" ").forEachIndexed { index, byte -> bytes[offset + index] = byte.toInt(16).toByte() }
        }
        return Me7SettingsFixture.copy(bytes)
    }

    @Test
    fun `a zero row with a floor reads torque, and choosing ignition keeps the cut where the map has it`() {
        // Cut at 6800: rpm axis 6760 and 6800, last row zero, backstop 6900, floor still 0.5 ms.
        val bin = patched(
            0x1A468 to "A9 AA", 0x1A4C4 to "00 00 00 00 00 00 00 00 00 00",
            0x1630A to "D0 6B", 0x16312 to "D0 6B", 0x16304 to "C8 00",
        )
        val state = read(bin)
        assertEquals(CutBy.TORQUE, state.cutBy)
        assertEquals(6900.0, state.rev)
        val written = write(RevLimitEdits(cutBy = CutBy.IGNITION), bin)
        assertEquals(written.expect(0x1A34B to "00"), written.changes())
    }

    @Test
    fun `a zero floor without a zero row reads torque and ignition zeroes the row`() {
        val bin = patched(0x1A34B to "00")
        assertEquals(CutBy.TORQUE, read(bin).cutBy)
        val written = write(RevLimitEdits(cutBy = CutBy.IGNITION), bin)
        assertEquals(CutBy.IGNITION, read(written.bin).cutBy)
        assertEquals("KFTSRL", written.names.last())
    }

    @Test
    fun `without FTOMN the other changes are written and the file still reads torque`() {
        val without = definitions.filterNot { it.tableName.startsWith("FTOMN") }
        val written = write(RevLimitEdits(cutBy = CutBy.IGNITION), definitions = without)
        assertEquals(written.expect(*ignitionRegions().filterNot { it.first == 0x1A34B }.toTypedArray()), written.changes())
        assertEquals(CutBy.TORQUE, read(written.bin, without).cutBy)
    }

    @Test
    fun `torque again restores the dwell map, its axis and the floor together`() {
        val bin = ignition().bin
        val snapshot = Me7Settings.read(Me7SettingsFixture.state(definitions, Me7SettingsFixture.copy()), REV_LIMIT)
        val restore = DwellRestore(snapshot.tables.getValue("KFTSRL").second, 0.5)
        val written = write(RevLimitEdits(cutBy = CutBy.TORQUE), bin, restore = restore)
        val stock = Me7SettingsFixture.STOCK.readBytes()
        val after = written.bin.readBytes()
        assertTrue((0x1A461..0x1A4CD).all { after[it] == stock[it] }, "KFTSRL and its axes are the stock file's")
        assertEquals(0x05, after[0x1A34B].toInt())
        // The limits follow the torque rules again: both at the cut.
        assertEquals("40 6A 40 6A", "%02X %02X %02X %02X".format(after[0x1630A], after[0x1630B], after[0x16312], after[0x16313]))
    }

    @Test
    fun `torque again with nothing to restore writes the typed row and leaves the floor`() {
        val bin = ignition().bin
        val typed = (0..9).associate { (8 to it) to 2.5 }
        val written = write(RevLimitEdits(cutBy = CutBy.TORQUE, dwell = typed), bin)
        assertEquals(
            written.expect(0x1A4C4 to "19 19 19 19 19 19 19 19 19 19", 0x1630A to "40 6A", 0x16312 to "40 6A"),
            written.changes(),
        )
    }

    @Test
    fun `a codeword bit is written as the whole byte with the other bits unchanged`() {
        assertEquals(0xA5, Me7Settings.withBit(0xA4, 0, true))
        assertEquals(0xA4, Me7Settings.withBit(0xA5, 0, false))
        // The M-box has no CWNMAXMD, so the test gives it one in an erased part of the file.
        val address = 0xF0000
        val word = TableDefinition(
            "CWNMAXMD", "", null, null,
            AxisDefinition("z", 0, address, 1, 8, 1, 1, "", "X", "X", emptyList()),
        )
        val all = definitions + word
        val bin = patched(address to "A4")
        val written = write(RevLimitEdits(launch = true, launchAt = 4160.0), bin, all)
        assertEquals("A5", written.changes().getValue(address))
    }

    @Test
    fun `values the file cannot hold are refused by name and nothing is clamped`() {
        val gateway = Me7SettingsFixture.gateway(definitions)
        val bin = Me7SettingsFixture.copy()
        val snapshot = Me7Settings.read(Me7SettingsFixture.state(definitions, bin), REV_LIMIT)
        fun refusal(edits: RevLimitEdits): String? {
            val plan = RevLimit.plan(snapshot, edits, null, gateway)
            return plan.refusal ?: snapshot.prepare(plan.values, bin, gateway).exceptionOrNull()?.message
        }
        assertTrue(assertNotNull(refusal(RevLimitEdits(rev = 17000.0))).startsWith("NMAX"))
        assertTrue(assertNotNull(refusal(RevLimitEdits(fuelCutAbove = Double.NaN))).startsWith("DNMAXH"))
        assertEquals("Launch at must be below the rev limit", refusal(RevLimitEdits(launch = true, launchAt = 6800.0)))
        // Below the limit as typed, at it once stored in 0.25 rpm steps (both round to 6800.0).
        assertEquals(
            "Launch at must be below the rev limit",
            refusal(RevLimitEdits(rev = 6800.1, launch = true, launchAt = 6800.05)),
        )
        assertNotNull(refusal(RevLimitEdits(cutBy = CutBy.IGNITION, rev = 3000.0)))
        assertTrue(Me7SettingsFixture.STOCK.readBytes().contentEquals(bin.readBytes()))
    }
}

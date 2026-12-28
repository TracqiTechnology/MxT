package domain.model.me7settings

import data.parser.xdf.TableDefinition
import domain.model.me7settings.Me7SettingsFixture.IDLE
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** NLLM at 0x19A7C and NFSM at 0x19A58 of the public 8D0907551M-0002 BIN: six bytes each, 10 rpm. */
class Me7SettingsIdleTest {
    private val definitions = Me7SettingsFixture.xdf2017

    private fun snapshot(definitions: List<TableDefinition> = this.definitions) =
        Me7Settings.read(Me7SettingsFixture.state(definitions, Me7SettingsFixture.copy()), IDLE)

    private fun written(edits: IdleEdits, definitions: List<TableDefinition> = this.definitions): Map<Int, String> {
        val bin = Me7SettingsFixture.copy()
        val before = bin.readBytes()
        val gateway = Me7SettingsFixture.gateway(definitions)
        val snapshot = Me7Settings.read(Me7SettingsFixture.state(definitions, bin), IDLE)
        val batch = snapshot.prepare(Idle.plan(snapshot, edits), bin, gateway).getOrThrow()
        if (batch.isNotEmpty()) gateway.writeBatchToFile(bin, batch)
        return Me7SettingsFixture.changes(before, bin.readBytes())
    }

    @Test
    fun `both curves read the temperatures the ECU reads`() {
        val curves = Idle.curves(snapshot())
        assertEquals(listOf("NLLM", "NFSM"), curves.map { it.name })
        // Axis bytes 18 40 5B 6D 90 B8 at 0x18303, 0.75 per count from -48.
        assertEquals(listOf(-30.0, 0.0, 20.25, 33.75, 60.0, 90.0), curves[0].temperatures)
        assertEquals(curves[0].temperatures, curves[1].temperatures)
        assertEquals(listOf(1100.0, 940.0, 840.0, 780.0, 700.0, 700.0), curves[1].values)
    }

    @Test
    fun `the WinOLS export alone withholds both idle curves because their temperature axis has no offset`() {
        val snapshot = snapshot(Me7SettingsFixture.csv)
        assertTrue(Idle.curves(snapshot).isEmpty())
        assertEquals(listOf("NLLM", "NFSM"), snapshot.missing)
    }

    @Test
    fun `a typed value writes that byte only`() {
        assertEquals(mapOf(0x19A5D to "4F"), written(IdleEdits(typed = mapOf("NFSM" to mapOf(5 to 790.0)))))
        assertTrue(written(IdleEdits()).isEmpty())
        assertTrue(written(IdleEdits(typed = mapOf("NFSM" to mapOf(5 to 700.0)))).isEmpty())
    }

    @Test
    fun `raising both adds to the file's rows and a typed cell wins, also at the file's value`() {
        val before = Me7SettingsFixture.STOCK.readBytes()
        assertEquals(
            Me7SettingsFixture.expect(before, 0x19A7C to "78 68 5E 5E 55 4B", 0x19A58 to "73 63 59 53 4B 46"),
            written(IdleEdits(typed = mapOf("NFSM" to mapOf(5 to 700.0)), raise = 50.0)),
        )
    }

    @Test
    fun `a missing curve leaves the other`() {
        val without = definitions.filterNot { it.tableName.startsWith("NLLM") }
        val snapshot = snapshot(without)
        assertEquals(listOf("NLLM"), snapshot.missing)
        assertEquals(listOf("NFSM"), Idle.curves(snapshot).map { it.name })
        assertEquals(mapOf(0x19A5D to "4F"), written(IdleEdits(typed = mapOf("NFSM" to mapOf(5 to 790.0))), without))
    }
}

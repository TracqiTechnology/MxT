package domain.model.logplotter

import data.logs.LogKind
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class PlotterRunTest {
    private fun table(id: String, vararg channels: LogChannel) = UniversalLogLoader.assemble(
        id, id, revision = 8, sourceFile = null, kind = LogKind.DS1_CSV,
        timeSec = doubleArrayOf(0.0, 0.1), rawChannels = channels.toList()
    )

    private fun channel(name: String, unit: String, vararg values: Double, id: String = name) =
        LogChannel(id = id, name = name, unit = unit, values = values)

    @Test
    fun `a simulated channel takes the id and unit the real log has for that signal`() {
        val real = table(
            "real",
            channel("Ignition angle(zwist) (grad KW)", "grad KW", 11.0, 12.0),
            channel("Air mass flow(mshfm_w) (kg/h)", "kg/h", 500.0, 600.0)
        )
        val simulated = table(
            PlotterRun.BASE_ID,
            channel("zwist", "°KW", 9.0, 10.0),
            channel("mshfm_w", "g/s", 100.0, 200.0),
            channel("sim_torque", "Nm", 300.0, 310.0)
        )

        val named = PlotterRun.namedAs(simulated, listOf(real))

        assertContentEquals(doubleArrayOf(9.0, 10.0), named.channel("Ignition angle(zwist) (grad KW)")?.values)
        val air = named.channel("Air mass flow(mshfm_w) (kg/h)")!!
        assertEquals("kg/h", air.unit)
        assertContentEquals(doubleArrayOf(360.0, 720.0), air.values)
        assertContentEquals(doubleArrayOf(300.0, 310.0), named.channel("sim_torque")?.values)
        assertEquals(PlotterRun.BASE_ID, named.id)
    }
}

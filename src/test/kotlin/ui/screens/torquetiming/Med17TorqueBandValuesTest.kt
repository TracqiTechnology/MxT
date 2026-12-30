package ui.screens.torquetiming

import domain.model.med17.torque.Med17TorqueFollowers
import domain.model.med17.torque.TorqueChange
import domain.model.range.RangeSyntheticBin
import org.junit.jupiter.api.Test
import ui.components.WriteBandValue
import ui.screens.torquetiming.med17.Med17TorqueEdits
import ui.screens.torquetiming.med17.bandValues
import kotlin.test.assertEquals

/** The write band beside a MED17 Max Load write: full pedal, the unticked monitor's maximum and the lowest lifted limit. */
class Med17TorqueBandValuesTest {
    private val bin = RangeSyntheticBin()
    private val load = bin.axis("x", 0x30, listOf(20, 40, 60))
    private val rpm = bin.axis("y", 0x50, listOf(1000, 2000))
    private val lowLimit = bin.map("KLMDMXNMOT", 0x200, load, rpm, List(2) { List(3) { 60 } })
    private val highLimit = bin.map("KFMDMAXNMOTS", 0x240, load, rpm, List(2) { List(3) { 80 } })

    private fun band(monitor: Boolean?) = Med17TorqueEdits()
        .controls(bin.calibration(), null, 120.0, 160.0, false, null, bin.gateway())
        .copy(
            monitor = monitor,
            followers = Med17TorqueFollowers(
                normalization = emptyList(), pedals = emptyList(), limits = emptyList(), monitor = emptyList(),
                fullPedal = TorqueChange(420.0, 496.0),
                limitChanges = listOf(highLimit to TorqueChange(80.0, 100.0), lowLimit to TorqueChange(60.0, 100.0)),
                monitorMaximum = TorqueChange(430.0, 430.0),
                missing = emptyList(), monitorOffsetHeldCells = 0,
            ),
        ).bandValues()

    @Test
    fun `an unticked monitor shows its unchanged maximum beside full pedal and the lowest lifted limit`() {
        assertEquals(
            listOf(
                WriteBandValue("Full pedal", "420", "496", "Nm"),
                WriteBandValue("Monitor maximum", "430", "430", "Nm"),
                WriteBandValue("Torque limit", "60", "100", "%"),
            ),
            band(monitor = false),
        )
    }

    @Test
    fun `a ticked monitor leaves its maximum out of the band`() {
        assertEquals(listOf("Full pedal", "Torque limit"), band(monitor = true).map { it.label })
    }
}

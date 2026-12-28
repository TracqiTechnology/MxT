package domain.model.drivetrain

import data.model.EcuPlatform
import domain.model.me7settings.Me7Settings
import domain.model.me7settings.Me7SettingsFixture
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ecu.registry.EcuModules
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SpeedLimitTest {

    private val page = EcuModules.forPlatform(EcuPlatform.ME7).workflow.settingsPages
        .first { it.step == CalibrationStepId.SPEED_LIMIT }

    @Test
    fun `stock VMAXNB reads On at 230 kmh and opening untouched writes nothing`() {
        val bin = Me7SettingsFixture.copy()
        val gw = Me7SettingsFixture.gateway(Me7SettingsFixture.xdf2017)
        val snap = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, bin), page)

        val plan = SpeedLimit.plan(snap, SpeedLimitEdits(), gw)
        assertTrue(plan.file.present)
        assertTrue(plan.file.on)
        assertEquals(230.01472, plan.file.speedKmh!!, 1e-4)
        assertNull(plan.refusal)

        val batch = snap.prepare(plan.values, bin, gw).getOrThrow()
        assertTrue(batch.isEmpty(), "Untouched page must prepare an empty batch")
    }

    @Test
    fun `Off writes only VMAXNB as FF FF at 0x1E4C4 and reopens as Off while top minus one reads On`() {
        val before = Me7SettingsFixture.STOCK.readBytes()
        val bin = Me7SettingsFixture.copy(before)
        val gw = Me7SettingsFixture.gateway(Me7SettingsFixture.xdf2017)
        val snap = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, bin), page)

        val offPlan = SpeedLimit.plan(snap, SpeedLimitEdits(on = false), gw)
        assertFalse(offPlan.on)
        assertNull(offPlan.speedKmh)
        assertNull(offPlan.refusal)

        val batch = snap.prepare(offPlan.values, bin, gw).getOrThrow()
        assertEquals(listOf("VMAXNB"), batch.map { it.first.tableName })
        gw.writeBatchToFile(bin, batch)

        val after = bin.readBytes()
        // 0x1E4C4: stock 00 73 -> FF FF (highest u16 count). Thermal/ride-height limits untouched.
        assertEquals(
            Me7SettingsFixture.expect(before, 0x1E4C4 to "FF FF"),
            Me7SettingsFixture.changes(before, after),
        )

        val reopened = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, bin), page)
        val reopenedState = SpeedLimit.state(reopened, gw)
        assertFalse(reopenedState.on, "FF FF must reopen as Off")
        assertNull(reopenedState.speedKmh)

        // Top minus one (FE FF = 65534 * 0.007813 = 512.017142 km/h) must read On.
        val topMinusOne = before.copyOf().apply {
            this[0x1E4C4] = 0xFE.toByte()
            this[0x1E4C5] = 0xFF.toByte()
        }
        val binTopMinusOne = Me7SettingsFixture.copy(topMinusOne)
        val snapTopMinusOne = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, binTopMinusOne), page)
        val topMinusOneState = SpeedLimit.state(snapTopMinusOne, gw)
        assertTrue(topMinusOneState.on, "FE FF (top minus one) must read On")
        assertEquals(65534 * 0.007813, topMinusOneState.speedKmh!!, 1e-4)
    }

    @Test
    fun `turning On from Off defaults to 250 kmh and typed 280 kmh writes FD 8B`() {
        val offBytes = Me7SettingsFixture.STOCK.readBytes().apply {
            this[0x1E4C4] = 0xFF.toByte()
            this[0x1E4C5] = 0xFF.toByte()
        }
        val bin = Me7SettingsFixture.copy(offBytes)
        val gw = Me7SettingsFixture.gateway(Me7SettingsFixture.xdf2017)
        val snap = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, bin), page)

        val defaultOn = SpeedLimit.plan(snap, SpeedLimitEdits(on = true), gw)
        assertTrue(defaultOn.on)
        assertEquals(250.0, defaultOn.speedKmh)
        assertNull(defaultOn.refusal)

        val typed = SpeedLimit.plan(snap, SpeedLimitEdits(on = true, speedKmh = 280.0), gw)
        assertNull(typed.refusal)
        val batch = snap.prepare(typed.values, bin, gw).getOrThrow()
        gw.writeBatchToFile(bin, batch)

        val after = bin.readBytes()
        // floor(280.0 / 0.007813) = 35837 = 0x8BFD -> little-endian FD 8B (BinWriter truncates fractional raw counts)
        assertEquals(
            Me7SettingsFixture.expect(offBytes, 0x1E4C4 to "FD 8B"),
            Me7SettingsFixture.changes(offBytes, after),
        )
        val readback = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, bin), page)
        assertEquals(35837 * 0.007813, assertNotNull(SpeedLimit.state(readback, gw).speedKmh), 1e-4)
    }

    @Test
    fun `unencodable, non-finite, or max-count On speed is refused by name without writing bytes`() {
        val before = Me7SettingsFixture.STOCK.readBytes()
        val bin = Me7SettingsFixture.copy(before)
        val gw = Me7SettingsFixture.gateway(Me7SettingsFixture.xdf2017)
        val snap = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, bin), page)

        for (bad in listOf(Double.NaN, -1.0, 600.0, 512.024955)) {
            val plan = SpeedLimit.plan(snap, SpeedLimitEdits(on = true, speedKmh = bad), gw)
            assertNotNull(plan.refusal, "Expected refusal for speed=$bad")
            assertTrue("VMAXNB" in plan.refusal!!, "Refusal must name VMAXNB: ${plan.refusal}")
        }
        assertContentEquals(before, bin.readBytes())
    }
}

package domain.model.drivetrain

import data.model.EcuPlatform
import domain.math.map.Map3d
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

class TractionTest {

    private val page = EcuModules.forPlatform(EcuPlatform.ME7).workflow.settingsPages
        .first { it.step == CalibrationStepId.TRACTION }

    @Test
    fun `stock file reads ASR On, MSR On, left-foot braking Off, and isolated or combined edits preserve bit 1 and high bits`() {
        val before = Me7SettingsFixture.STOCK.readBytes()
        val gw = Me7SettingsFixture.gateway(Me7SettingsFixture.xdf2017)

        // 1. Stock untouched is a no-op.
        val bin0 = Me7SettingsFixture.copy(before)
        val snap0 = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, bin0), page)
        val file0 = Traction.state(snap0, gw)
        assertEquals(0x02, file0.cwmsrcan)
        assertEquals(AsrMode.ON, file0.asr)
        assertTrue(file0.msrOn)
        assertFalse(file0.leftFootBraking)
        assertTrue(snap0.prepare(Traction.plan(snap0, TractionEdits(), TractionRestore(), gw).values, bin0, gw).getOrThrow().isEmpty())

        // 2. MSR Off alone: CWMSRCAN 0x02 -> 0x03 (only bit 0 set, bit 1 preserved).
        val binMsr = Me7SettingsFixture.copy(before)
        val snapMsr = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, binMsr), page)
        val msrBatch = snapMsr.prepare(Traction.plan(snapMsr, TractionEdits(msrOn = false), TractionRestore(), gw).values, binMsr, gw).getOrThrow()
        assertEquals(listOf("CWMSRCAN"), msrBatch.map { it.first.tableName })
        gw.writeBatchToFile(binMsr, msrBatch)
        assertEquals(Me7SettingsFixture.expect(before, 0x11585 to "03"), Me7SettingsFixture.changes(before, binMsr.readBytes()))

        // 3. ASR Ignition only: CWMSRCAN 0x02 -> 0x06 and KLDMASRL topped to FF FF FF FF FF; NASNOTKL untouched.
        val binIgn = Me7SettingsFixture.copy(before)
        val snapIgn = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, binIgn), page)
        val ignBatch = snapIgn.prepare(Traction.plan(snapIgn, TractionEdits(asr = AsrMode.IGNITION_ONLY), TractionRestore(), gw).values, binIgn, gw).getOrThrow()
        assertEquals(listOf("CWMSRCAN", "KLDMASRL"), ignBatch.map { it.first.tableName })
        gw.writeBatchToFile(binIgn, ignBatch)
        assertEquals(
            Me7SettingsFixture.expect(before, 0x11585 to "06", 0x1158E to "FF FF FF FF FF"),
            Me7SettingsFixture.changes(before, binIgn.readBytes()),
        )

        // 4. Both bit-1 states (0x00 and 0x02) and unrelated high bits (0xA8) are preserved!
        for ((startByte, expectedByte) in listOf(0x00 to "05", 0x02 to "07", 0xA8 to "AD", 0xAA to "AF")) {
            val custom = before.copyOf().apply { this[0x11585] = startByte.toByte() }
            val binCustom = Me7SettingsFixture.copy(custom)
            val snapCustom = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, binCustom), page)
            val planCustom = Traction.plan(snapCustom, TractionEdits(asr = AsrMode.IGNITION_ONLY, msrOn = false), TractionRestore(), gw)
            assertEquals(expectedByte.toInt(16), planCustom.proposedCwmsrcan)
            val batch = snapCustom.prepare(planCustom.values, binCustom, gw).getOrThrow()
            gw.writeBatchToFile(binCustom, batch)
            assertEquals(
                Me7SettingsFixture.expect(custom, 0x11585 to expectedByte, 0x1158E to "FF FF FF FF FF"),
                Me7SettingsFixture.changes(custom, binCustom.readBytes()),
            )
        }

        // 5. Left-foot braking alone writes NWPMBBR (0x109D3) and VWPMBBR (0x109EB) to FF.
        val binLfb = Me7SettingsFixture.copy(before)
        val snapLfb = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, binLfb), page)
        val lfbBatch = snapLfb.prepare(Traction.plan(snapLfb, TractionEdits(leftFootBraking = true), TractionRestore(), gw).values, binLfb, gw).getOrThrow()
        assertEquals(listOf("NWPMBBR", "VWPMBBR"), lfbBatch.map { it.first.tableName })
        gw.writeBatchToFile(binLfb, lfbBatch)
        assertEquals(
            Me7SettingsFixture.expect(before, 0x109D3 to "FF", 0x109EB to "FF"),
            Me7SettingsFixture.changes(before, binLfb.readBytes()),
        )
    }

    @Test
    fun `requesting ASR Off is refused and never writes NASNOTKL`() {
        val before = Me7SettingsFixture.STOCK.readBytes()
        val bin = Me7SettingsFixture.copy(before)
        val gw = Me7SettingsFixture.gateway(Me7SettingsFixture.xdf2017)
        val snap = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, bin), page)

        val plan = Traction.plan(snap, TractionEdits(asr = AsrMode.OFF), TractionRestore(), gw)
        assertNotNull(plan.refusal)
        assertTrue(plan.values.isEmpty())
        assertContentEquals(before, bin.readBytes())
    }

    @Test
    fun `existing ASR Off is detected and restored via ancestor or manual entry while rejecting NASNOTKL above 2550 rpm`() {
        val stockBytes = Me7SettingsFixture.STOCK.readBytes()
        val offBytes = stockBytes.copyOf().apply {
            this[0x11585] = 0x06.toByte() // bit 2 set, bit 1 preserved
            fill(0xFF.toByte(), 0x1158E, 0x11593) // KLDMASRL topped
            fill(0xFF.toByte(), 0x19C14, 0x19C18) // NASNOTKL topped (10200 rpm > 2550 rpm)
        }
        val gw = Me7SettingsFixture.gateway(Me7SettingsFixture.xdf2017)
        val stockSnap = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, Me7SettingsFixture.copy(stockBytes)), page)

        // 1. Existing Off detected and restored using stock ancestor.
        val binOff = Me7SettingsFixture.copy(offBytes)
        val snapOff = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, binOff), page)
        assertEquals(AsrMode.OFF, Traction.state(snapOff, gw).asr)

        val restore = TractionRestore(
            kldmasrl = stockSnap.tables.getValue("KLDMASRL").second,
            nasnotkl = stockSnap.tables.getValue("NASNOTKL").second,
        )
        val planOn = Traction.plan(snapOff, TractionEdits(asr = AsrMode.ON), restore, gw)
        assertNull(planOn.refusal)
        val batchOn = snapOff.prepare(planOn.values, binOff, gw).getOrThrow()
        assertEquals(listOf("CWMSRCAN", "KLDMASRL", "NASNOTKL"), batchOn.map { it.first.tableName })
        gw.writeBatchToFile(binOff, batchOn)
        assertEquals(
            Me7SettingsFixture.expect(offBytes, 0x11585 to "02", 0x1158E to "00 00 00 00 00", 0x19C14 to "1C 1A 18 17"),
            Me7SettingsFixture.changes(offBytes, binOff.readBytes()),
        )

        // 2. Without ancestor, missing curves are named and partial restoration is refused.
        val binManual = Me7SettingsFixture.copy(offBytes)
        val snapManual = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, binManual), page)
        val noAncestor = Traction.plan(snapManual, TractionEdits(asr = AsrMode.ON), TractionRestore(), gw)
        assertNotNull(noAncestor.refusal)
        assertTrue("KLDMASRL" in noAncestor.missingRestores && "NASNOTKL" in noAncestor.missingRestores)
        assertTrue(noAncestor.needsManualKldmasrl && noAncestor.needsManualNasnotkl)
        assertTrue(noAncestor.values.isEmpty(), "Must not partially restore when a source is missing")

        // 3. Manual NASNOTKL above 2550 before encoding (2560, 2600) is refused!
        val manualKld = (0..4).associateWith { 0.0 }
        for (badRpm in listOf(2560.0, 2600.0)) {
            val badPlan = Traction.plan(
                snapManual,
                TractionEdits(asr = AsrMode.ON, kldmasrl = manualKld, nasnotkl = mapOf(0 to badRpm, 1 to 1000.0, 2 to 960.0, 3 to 920.0)),
                TractionRestore(),
                gw,
            )
            assertNotNull(badPlan.refusal, "Expected refusal for NASNOTKL=$badRpm")
            assertTrue("NASNOTKL" in badPlan.refusal!! && "2550" in badPlan.refusal!!, badPlan.refusal)
            assertTrue(badPlan.values.isEmpty())
        }
        // Post-encoding check: a value <= 2550 that encodes above 2550 (e.g. 2540 on a decreasing axis 2560 - 40*X -> 2560) is also refused!
        val decreasingAxis = snapManual.definition("NASNOTKL")!!.zAxis.copy(equation = "2560 - 40 * X")
        val postEncodeErr = Traction.validateNasnotklCells(listOf(2540.0), decreasingAxis, gw)
        assertNotNull(postEncodeErr, "Expected post-encoding refusal when stored value exceeds 2550 rpm")
        assertTrue("encodes to 2560" in postEncodeErr && "2550" in postEncodeErr, postEncodeErr)

        // 4. Manual NASNOTKL at 2520 rpm (0x3F = 63*40 = 2520 <= 2550) succeeds!
        val okPlan = Traction.plan(
            snapManual,
            TractionEdits(asr = AsrMode.ON, kldmasrl = manualKld, nasnotkl = mapOf(0 to 2520.0, 1 to 1040.0, 2 to 960.0, 3 to 920.0)),
            TractionRestore(),
            gw,
        )
        assertNull(okPlan.refusal)
        val okBatch = snapManual.prepare(okPlan.values, binManual, gw).getOrThrow()
        gw.writeBatchToFile(binManual, okBatch)
        assertEquals(
            Me7SettingsFixture.expect(offBytes, 0x11585 to "02", 0x1158E to "00 00 00 00 00", 0x19C14 to "3F 1A 18 17"),
            Me7SettingsFixture.changes(offBytes, binManual.readBytes()),
        )
    }

    @Test
    fun `undoing left-foot braking rejects partial restoration and restores cleanly with ancestor or manual entry`() {
        val stockBytes = Me7SettingsFixture.STOCK.readBytes()
        val lfbBytes = stockBytes.copyOf().apply {
            this[0x109D3] = 0xFF.toByte()
            this[0x109EB] = 0xFF.toByte()
        }
        val gw = Me7SettingsFixture.gateway(Me7SettingsFixture.xdf2017)
        val bin = Me7SettingsFixture.copy(lfbBytes)
        val snap = Me7Settings.read(Me7SettingsFixture.state(Me7SettingsFixture.xdf2017, bin), page)
        assertTrue(Traction.state(snap, gw).leftFootBraking)

        // Only NWPMBBR provided, VWPMBBR missing -> refused, no partial write!
        val partial = Traction.plan(snap, TractionEdits(leftFootBraking = false, nwpmbbr = 1200.0), TractionRestore(), gw)
        assertNotNull(partial.refusal)
        assertEquals(listOf("VWPMBBR"), partial.missingRestores)
        assertTrue(partial.values.isEmpty())

        // Both provided via manual entry -> writes both cleanly!
        val manual = Traction.plan(
            snap,
            TractionEdits(leftFootBraking = false, nwpmbbr = 1200.0, vwpmbbr = 3.75),
            TractionRestore(),
            gw,
        )
        assertNull(manual.refusal)
        val batch = snap.prepare(manual.values, bin, gw).getOrThrow()
        gw.writeBatchToFile(bin, batch)
        assertEquals(
            Me7SettingsFixture.expect(lfbBytes, 0x109D3 to "1E", 0x109EB to "03"),
            Me7SettingsFixture.changes(lfbBytes, bin.readBytes()),
        )
    }

    @Test
    fun `partial definitions allow remaining controls without blocking`() {
        val before = Me7SettingsFixture.STOCK.readBytes()
        val bin = Me7SettingsFixture.copy(before)
        val withoutCwmsrcan = Me7SettingsFixture.xdf2017.filterNot { it.tableName == "CWMSRCAN" }
        val gw = Me7SettingsFixture.gateway(withoutCwmsrcan)
        val snap = Me7Settings.read(Me7SettingsFixture.state(withoutCwmsrcan, bin), page)

        assertTrue("CWMSRCAN" in snap.missing)
        val lfbPlan = Traction.plan(snap, TractionEdits(leftFootBraking = true), TractionRestore(), gw)
        assertNull(lfbPlan.refusal)
        val batch = snap.prepare(lfbPlan.values, bin, gw).getOrThrow()
        assertEquals(listOf("NWPMBBR", "VWPMBBR"), batch.map { it.first.tableName })
    }
}

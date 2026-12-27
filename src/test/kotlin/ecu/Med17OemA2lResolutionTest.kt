package ecu

import data.model.EcuPlatform
import data.parser.a2l.A2lParser
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import domain.math.map.Map3d
import domain.model.simulator.plant.EcuCalibrationSnapshot
import ecu.api.CalibrationStrategy
import ecu.api.EcuWorkflowDescriptor.CalibrationStepId
import ecu.api.MapWriteTargetPolicy.CalibrationMapFamily
import ecu.registry.EcuModules
import org.junit.jupiter.api.Test
import ui.screens.kfzwop.KfzwopUiMapper
import java.io.ByteArrayInputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Reproduction & regression coverage for OEM Bosch MED17.1.1 (GDI-only 4.0T V8, raw Bosch A2L
 * ASAP2 identifiers with German descriptions and no DS1 `Gasoline N` / `Ethanol N` switch slots).
 */
class Med17OemA2lResolutionTest {

    private fun buildGdiOnlyOemMed17Tables(): List<Pair<TableDefinition, Map3d>> {
        val a2l = """
            ASAP2_VERSION 1 60
            /begin PROJECT D1711A05C000_MY16B0 ""
              /begin MODULE DIM ""
                /begin MOD_PAR "MED17.1.1"
                  CPU_TYPE "TriCore"
                /end MOD_PAR
                /begin MOD_COMMON ""
                  BYTE_ORDER MSB_LAST
                  ALIGNMENT_WORD 2
                /end MOD_COMMON
                /begin COMPU_METHOD CM_KRKATE "" RAT_FUNC "%6.4" "ms/%" COEFFS 0 10000 0 0 0 1 /end COMPU_METHOD
                /begin COMPU_METHOD CM_PCT "" RAT_FUNC "%5.1" "%" COEFFS 0 10 0 0 0 1 /end COMPU_METHOD
                /begin COMPU_METHOD CM_RPM "" RAT_FUNC "%5.0" "1/min" COEFFS 0 4 0 0 0 1 /end COMPU_METHOD
                /begin COMPU_METHOD CM_DEG "" RAT_FUNC "%5.2" "Grad KW" COEFFS 0 10 0 0 0 1 /end COMPU_METHOD
                /begin COMPU_METHOD CM_FAC "" RAT_FUNC "%5.3" "-" COEFFS 0 1000 0 0 0 1 /end COMPU_METHOD
                /begin RECORD_LAYOUT KwU16 FNC_VALUES 1 UWORD ROW_DIR /end RECORD_LAYOUT
                /begin RECORD_LAYOUT Kf2x2
                  NO_AXIS_PTS_X 1 UWORD
                  NO_AXIS_PTS_Y 2 UWORD
                  AXIS_PTS_X 3 UWORD INDEX_INCR DIRECT
                  AXIS_PTS_Y 4 UWORD INDEX_INCR DIRECT
                  FNC_VALUES 5 UWORD ROW_DIR
                /end RECORD_LAYOUT
                /begin CHARACTERISTIC KRKATE "Umrechnung relative Kraftstoffmasse rk in effektive Einspritzzeit te" VALUE 0x80384000 KwU16 0 CM_KRKATE 0 1 /end CHARACTERISTIC
                /begin CHARACTERISTIC KFMIOP "Kennfeld optimales Motormoment" MAP 0x80384100 Kf2x2 0 CM_PCT 0 100
                  /begin AXIS_DESCR STD_AXIS rl_w CM_PCT 2 0 200 /end AXIS_DESCR
                  /begin AXIS_DESCR STD_AXIS nmot_w CM_RPM 2 0 7000 /end AXIS_DESCR
                /end CHARACTERISTIC
                /begin CHARACTERISTIC KFMIRL "Kennfeld Sollfuellung" MAP 0x80384200 Kf2x2 0 CM_PCT 0 250
                  /begin AXIS_DESCR STD_AXIS nmot_w CM_RPM 2 0 7000 /end AXIS_DESCR
                  /begin AXIS_DESCR STD_AXIS mifa_w CM_PCT 2 0 100 /end AXIS_DESCR
                /end CHARACTERISTIC
                /begin CHARACTERISTIC IgCtl_agGDIout_GM[0] "Basiskennfeld Zuendwinkel BDE Betrieb" MAP 0x80384300 Kf2x2 0 CM_DEG -20 50
                  /begin AXIS_DESCR STD_AXIS rl_w CM_PCT 2 0 200 /end AXIS_DESCR
                  /begin AXIS_DESCR STD_AXIS nmot_w CM_RPM 2 0 7000 /end AXIS_DESCR
                /end CHARACTERISTIC
                /begin CHARACTERISTIC ZWOPTL1_CL.TrqMod_agOpt.TrqMod_agOptGDI_GM "Klasseninstanz / Optimierter Modellreferenzzuendwinkel BDE Betrieb" MAP 0x80384400 Kf2x2 0 CM_DEG -20 50
                  /begin AXIS_DESCR STD_AXIS rlmdzs_w CM_PCT 2 0 200 /end AXIS_DESCR
                  /begin AXIS_DESCR STD_AXIS nmot_w CM_RPM 2 0 7000 /end AXIS_DESCR
                /end CHARACTERISTIC
                /begin CHARACTERISTIC InjSys_RelMCorHom1_MAP "Korrekturfaktor relative Kraftstoffmasse Homogen 1" MAP 0x80384500 Kf2x2 0 CM_FAC 0 2
                  /begin AXIS_DESCR STD_AXIS rl_w CM_PCT 2 0 200 /end AXIS_DESCR
                  /begin AXIS_DESCR STD_AXIS nmot_w CM_RPM 2 0 7000 /end AXIS_DESCR
                /end CHARACTERISTIC
                /begin CHARACTERISTIC KFLDRL "Kennfeld Linearisierung Ladedrucksteller" MAP 0x80384600 Kf2x2 0 CM_PCT 0 100
                  /begin AXIS_DESCR STD_AXIS tvldste_w CM_PCT 2 0 100 /end AXIS_DESCR
                  /begin AXIS_DESCR STD_AXIS nmot_w CM_RPM 2 0 7000 /end AXIS_DESCR
                /end CHARACTERISTIC
                /begin CHARACTERISTIC KFLDIMX "Kennfeld Begrenzung Ladedruckregler I-Anteil" MAP 0x80384700 Kf2x2 0 CM_PCT 0 100
                  /begin AXIS_DESCR STD_AXIS plsol_w CM_PCT 2 0 300 /end AXIS_DESCR
                  /begin AXIS_DESCR STD_AXIS nmot_w CM_RPM 2 0 7000 /end AXIS_DESCR
                /end CHARACTERISTIC
              /end MODULE
            /end PROJECT
        """.trimIndent()

        val defs = A2lParser.parse(a2l).toTableDefinitions()
        val bin = ByteArray(0x390000)
        fun putU16(off: Int, v: Int) {
            bin[off] = (v and 0xFF).toByte()
            bin[off + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        // KRKATE @ 0x384000 = 0.0315 ms/% (raw 315)
        putU16(0x384000, 315)
        // Populate 2x2 maps: [nx=2, ny=2, x0, x1, y0, y1, z00, z01, z10, z11]
        for ((base, zBaseRaw) in listOf(
            0x384100 to 650,   // KFMIOP: 65.0..68.0 %
            0x384200 to 1500,  // KFMIRL: 150.0..153.0 %
            0x384300 to 140,   // IgCtl_agGDIout_GM[0]: 14.0..17.0 deg
            0x384400 to 260,   // TrqMod_agOptGDI_GM: 26.0..29.0 deg
            0x384500 to 1000,  // InjSys_RelMCorHom1_MAP: 1.000..1.003
            0x384600 to 550,   // KFLDRL: 55.0..58.0 %
            0x384700 to 700,   // KFLDIMX: 70.0..73.0 %
        )) {
            putU16(base, 2)
            putU16(base + 2, 2)
            putU16(base + 4, 800)
            putU16(base + 6, 1800)
            putU16(base + 8, 8000)
            putU16(base + 10, 24000)
            for (k in 0 until 4) putU16(base + 12 + k * 2, zBaseRaw + k * 10)
        }
        return BinParser.parseToList(ByteArrayInputStream(bin), defs)
    }

    @Test
    fun `raw Bosch MED17 GDI-only A2L recommends OEM strategy, resolves native maps, and hides PFI Share`() {
        val tables = buildGdiOnlyOemMed17Tables()
        val defs = tables.map { it.first }
        val med17 = EcuModules.forPlatform(EcuPlatform.MED17)
        val strategies = assertNotNull(med17.calibrationStrategies)
        val oemModule = strategies.moduleFor(CalibrationStrategy.OEM)
        assertFalse(oemModule.writeTargetPolicy.supportsMapSwitching)
        val policy = oemModule.writeTargetPolicy
        val catalog = oemModule.mapCatalog

        // 1. Auto-recommends CalibrationStrategy.OEM even when KRKATE is absent (e.g. partial map pack of KFMIOP/KFLDRL/IgCtl)
        assertEquals(CalibrationStrategy.OEM, strategies.recommend(defs))
        assertEquals(
            CalibrationStrategy.OEM,
            strategies.recommend(defs.filter { it.tableName in setOf("KFMIOP", "KFLDRL", "IgCtl_agGDIout_GM[0]") }),
        )

        // 2. Native GDI KRKATE resolves when tableName="KRKATE" and tableDescription is German, while PFI is absent
        val gdiKrkte = policy.discoverTargets(CalibrationMapFamily.KRKATE_GDI, tables)
        assertFalse(gdiKrkte.hasSwitchSlots)
        assertEquals(1, gdiKrkte.nativeTables.size, "KRKATE must resolve from tableName when description is German")
        assertEquals(0.0315, gdiKrkte.nativeTables.single().second.zAxis[0][0], 1e-6)

        val pfiKrkte = policy.discoverTargets(CalibrationMapFamily.KRKATE_PFI, tables)
        assertEquals(0, pfiKrkte.nativeTables.size)
        assertFalse(pfiKrkte.hasSwitchSlots)

        // 3. GDI-only 4.0T hides PFI_SHARE step in workflow
        assertFalse(med17.workflow.offersStep(CalibrationStepId.PFI_SHARE, tables))

        // 4. Main ignition IgCtl_agGDIout_GM[0], optimal ignition TrqMod_agOptGDI_GM, and fuel trim InjSys_RelMCorHom1_MAP resolve
        val kfzwTargets = policy.resolveActiveTargets(CalibrationMapFamily.KFZW_MAIN, tables, mapSwitch = null, ethanolPercent = null)
        assertEquals(1, kfzwTargets.size, "IgCtl_agGDIout_GM[0] must resolve as native KFZW_MAIN target")
        assertEquals("IgCtl_agGDIout_GM[0]", kfzwTargets.single().first.tableName)

        val canonicalKfzw = assertNotNull(catalog.resolveCanonicalMap("KFZW", tables), "Canonical KFZW must resolve IgCtl_agGDIout_GM[0]")
        assertEquals("IgCtl_agGDIout_GM[0]", canonicalKfzw.first.tableName)

        val canonicalKfzwop = assertNotNull(catalog.resolveCanonicalMap("KFZWOP", tables), "Canonical KFZWOP must resolve ASCET dot-qualified TrqMod_agOptGDI_GM")
        assertEquals("ZWOPTL1_CL.TrqMod_agOpt.TrqMod_agOptGDI_GM", canonicalKfzwop.first.tableName)

        // When both ASCET TrqMod_agOptGDI_GM (earlier in file) and primary ASCET TrqMod_agOpt_GM (later in file, as in D17162A01C000)
        // exist, primary TrqMod_agOpt_GM must still win over the GDI-only BDE variant.
        val dualTables = tables + listOf(
            canonicalKfzwop.first.copy(
                tableName = "ZWOPTL1_CL.TrqMod_agOpt.TrqMod_agOpt_GM",
                tableDescription = "Klasseninstanz / Optimierter Modellreferenzzuendwinkel",
            ) to canonicalKfzwop.second,
            canonicalKfzwop.first.copy(
                tableName = "InjSys_facPrtnPfiGdiHomNrmWrm_GM",
                tableDescription = "Aufteilungsfaktor SRE/BDE im Homogenbetrieb warm",
                zAxis = canonicalKfzwop.first.zAxis.copy(address = 0x384800),
            ) to canonicalKfzwop.second,
            canonicalKfzwop.first.copy(
                tableName = "InjSys_facPrtnPfiGdiHomNrmMid_GM",
                tableDescription = "Aufteilungsfaktor SRE/BDE im Homogenbetrieb mittelwarm",
                zAxis = canonicalKfzwop.first.zAxis.copy(address = 0x384900),
            ) to canonicalKfzwop.second,
        )
        assertEquals(
            "ZWOPTL1_CL.TrqMod_agOpt.TrqMod_agOpt_GM",
            assertNotNull(catalog.resolveCanonicalMap("KFZWOP", dualTables)).first.tableName,
        )
        assertEquals(
            "InjSys_facPrtnPfiGdiHomNrmWrm_GM",
            policy.discoverTargets(CalibrationMapFamily.PFI_SHARE_WARM, dualTables).nativeTables.single().first.tableName,
        )
        assertEquals(
            "InjSys_facPrtnPfiGdiHomNrmMid_GM",
            policy.discoverTargets(CalibrationMapFamily.PFI_SHARE_AVG_TEMP, dualTables).nativeTables.single().first.tableName,
        )

        val canonicalKrkte = assertNotNull(catalog.resolveCanonicalMap("KRKATE", tables), "Canonical KRKATE must resolve native GDI KRKATE")
        assertEquals("KRKATE", canonicalKrkte.first.tableName)

        val canonicalRkw = assertNotNull(catalog.resolveCanonicalMap("RKW", tables), "Canonical RKW must resolve InjSys_RelMCorHom1_MAP")
        assertEquals("InjSys_RelMCorHom1_MAP", canonicalRkw.first.tableName)

        // 5. KfzwopViewModel variant picker and EcuCalibrationSnapshot resolve raw Bosch A2L symbols
        val variants = KfzwopUiMapper.resolveMed17Variants(tables, hasDualInjection = true).toMap()
        assertNotNull(variants["GDI"], "KfzwopViewModel GDI variant must resolve tableName TrqMod_agOptGDI_GM")
        assertNull(variants["PFI"], "GDI-only 4.0T has no PFI KFZWOP variant")

        val snapshot = EcuCalibrationSnapshot.fromMapList(
            mapList = tables,
            platform = EcuPlatform.MED17,
            label = "s6-oem-40t",
            profile = null,
        )
        assertEquals(0.0315, assertNotNull(snapshot.krkteGdi), 1e-6)
        assertNull(snapshot.krktePfi)
        assertNotNull(snapshot.kfmiop)
        assertNotNull(snapshot.kfmirl)
        assertNotNull(snapshot.kfzw, "Snapshot kfzw must resolve IgCtl_agGDIout_GM[0]")
        assertNotNull(snapshot.kfzwop, "Snapshot kfzwop must resolve TrqMod_agOptGDI_GM")
        assertNotNull(snapshot.rkw, "Snapshot rkw must resolve InjSys_RelMCorHom1_MAP")
        assertNotNull(snapshot.kfldrl)
        assertNotNull(snapshot.kfldimx)
    }
}

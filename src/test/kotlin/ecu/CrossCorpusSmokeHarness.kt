package ecu

import agent.MxTAgentEngine
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.me7.Hack5120Mode
import domain.model.me7.Me7ProtectionMaps
import domain.model.simulator.plant.ClosedLoopEngineSimulator
import domain.model.simulator.plant.EcuCalibrationSnapshot
import domain.model.simulator.plant.EngineLogSample
import domain.model.simulator.plant.EnginePlantCalibrator
import ecu.api.MapWriteTargetPolicy.CalibrationMapFamily
import ecu.registry.EcuModules
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.File
import java.io.FileInputStream
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Shared real-corpus smoke matrix verifier exercised across every public, contributed, and
 * private XDF/BIN corpus (`551M`, `5120-nyet`, `2350WRHJ`/`VVT16`, `06A906018CG`, `1K090711S`,
 * and MED17 DAZA/DNWA `404A/E/G/H/J/L`).
 *
 * Verifies:
 * 1. XDF + BIN parsing and `mxt_load_ecu` standalone draft lifecycle on a temp copy.
 * 2. `Hack5120Mode.detectHintFromBin` polarity (no false positives on stock BINs, detected on 5120 BINs).
 * 3. Canonical map resolution (`MxTAgentEngine.findMap` + `EcuCalibrationSnapshot.fromBin`) with
 *    independent physical range invariants (no axis views, no AFR/PSI/g-per-sec display aliases,
 *    no `- ADV` or unpatched `%MapSwitching` flash garbage).
 * 4. `EcuModule.writeTargetPolicy` DS1 switch discovery and active E10/E40/E85 routing vs native policy.
 * 5. Identity `BinWriter.write` round-trip on the resolved canonical sample table.
 * 6. `EnginePlantCalibrator` + `ClosedLoopEngineSimulator.compareBins` zero-delta dry-run with finite,
 *    physically bounded outputs on every simulator-supported platform.
 */
internal object CrossCorpusSmokeHarness {

    data class CorpusSpec(
        val label: String,
        val platform: EcuPlatform,
        val xdfFile: File,
        val binFile: File,
        val expectHack5120: Boolean,
        val requiredAgentMaps: List<String>,
        val expectedSnapshotMaps: Set<String>,
        val expectedDs1Families: Set<CalibrationMapFamily> = emptySet(),
        val sampleWriteMapName: String,
        val expectSimulatorSupported: Boolean = true,
        val ds1SwitchLabel: String = "Gasoline 0",
        val minExpectedKfldimxXMax: Double? = null,
    )

    fun verify(spec: CorpusSpec, tempDir: File) {
        val tag = spec.label
        assertTrue(spec.xdfFile.isFile, "[$tag] XDF not found: ${spec.xdfFile.path}")
        assertTrue(spec.binFile.isFile, "[$tag] BIN not found: ${spec.binFile.path}")

        val workDir = File(tempDir, tag.replace(Regex("[^A-Za-z0-9._-]"), "_")).apply { mkdirs() }
        val baseCopy = File(workDir, "base.bin")
        val draftCopy = File(workDir, "draft.bin")
        spec.binFile.copyTo(baseCopy, overwrite = true)

        val ecuModule = EcuModules.forPlatform(spec.platform)
        val (_, defs) = FileInputStream(spec.xdfFile).use { XdfParser.parseToList(it) }
        val mapList = FileInputStream(baseCopy).use { BinParser.parseToList(it, defs) }
        assertTrue(mapList.isNotEmpty(), "[$tag] Parsed zero tables from ${spec.xdfFile.name}")

        // 1. 5120 detection polarity (only meaningful on platforms supporting 5120 hack; must stay null on stock BINs)
        val detected5120 = ecuModule.workflow.capabilities.has5120Hack &&
            Hack5120Mode.detectHintFromBin(mapList) != null
        assertEquals(
            spec.expectHack5120,
            detected5120,
            "[$tag] Hack5120Mode.detectHintFromBin mismatch (expected=${spec.expectHack5120}, actual=$detected5120)"
        )

        // 2. Real MxTAgentEngine load + canonical findMap physical checks + identity BIN write round-trip
        MxTAgentEngine(File(workDir, "agent-store")).use { engine ->
            val loadRes = engine.callTool(
                "mxt_load_ecu",
                buildJsonObject {
                    put("definition_path", spec.xdfFile.absolutePath)
                    put("bin_path", baseCopy.absolutePath)
                    put("platform", spec.platform.name)
                    put("hack_5120", spec.expectHack5120)
                    put("create_draft", true)
                    put("draft_path", draftCopy.absolutePath)
                }
            )
            assertTrue(loadRes["ok"]?.jsonPrimitive?.boolean == true, "[$tag] mxt_load_ecu failed: $loadRes")
            assertTrue(draftCopy.isFile, "[$tag] Draft BIN was not created at ${draftCopy.path}")

            for (mapName in spec.requiredAgentMaps) {
                val resolved = assertNotNull(
                    engine.findMap(mapName),
                    "[$tag] MxTAgentEngine.findMap('$mapName') returned null"
                )
                assertFalse(
                    Me7ProtectionMaps.isAxisOrPointerTable(resolved.first),
                    "[$tag] findMap('$mapName') resolved an axis/pointer table: '${resolved.first.tableName}'"
                )
                assertCanonicalMapPhysicallyValid(tag, mapName, resolved, spec.expectHack5120)
            }

            // Identity BIN write round-trip on the resolved canonical sample table
            val (sampleDef, sampleMap) = assertNotNull(
                engine.findMap(spec.sampleWriteMapName),
                "[$tag] Sample write map '${spec.sampleWriteMapName}' not found"
            )
            val beforeBytes = draftCopy.readBytes()
            BinWriter.write(draftCopy, sampleDef, sampleMap)
            val afterBytes = draftCopy.readBytes()
            assertTrue(
                beforeBytes.contentEquals(afterBytes),
                "[$tag] Identity BinWriter.write('${sampleDef.tableName}') altered BIN bytes"
            )
        }

        // 3. EcuCalibrationSnapshot resolution + physical invariants
        val snap = EcuCalibrationSnapshot.fromBin(
            binFile = baseCopy,
            definitions = defs,
            platform = spec.platform,
            label = tag,
            ds1MapSwitchLabel = spec.ds1SwitchLabel,
            hack5120 = spec.expectHack5120,
        )
        assertSnapshotPhysicallyValid(tag, snap, spec)

        // 4. Write-target policy verification (DS1 switch routing vs native single-table)
        val policy = ecuModule.writeTargetPolicy
        assertEquals(
            spec.expectedDs1Families.isNotEmpty(),
            policy.supportsMapSwitching,
            "[$tag] writeTargetPolicy.supportsMapSwitching mismatch"
        )
        if (spec.expectedDs1Families.isNotEmpty()) {
            for (family in spec.expectedDs1Families) {
                val catalog = policy.discoverTargets(family, mapList)
                assertTrue(
                    catalog.hasSwitchSlots && catalog.totalSwitchSlots >= 18,
                    "[$tag] Expected >=18 DS1 switch slots for $family, got ${catalog.totalSwitchSlots}"
                )
                val e10 = policy.resolveActiveTargets(family, mapList, mapSwitch = 2, ethanolPercent = 0.0)
                assertTrue(
                    e10.isNotEmpty() && e10.all { it.first.tableName.contains("Gasoline 2", ignoreCase = true) },
                    "[$tag] E0 switch 2 for $family must route to Gasoline 2, got ${e10.map { it.first.tableName }}"
                )
                val e85 = policy.resolveActiveTargets(family, mapList, mapSwitch = 2, ethanolPercent = 100.0)
                assertTrue(
                    e85.isNotEmpty() && e85.all { it.first.tableName.contains("Ethanol 2", ignoreCase = true) },
                    "[$tag] E100 switch 2 for $family must route to Ethanol 2, got ${e85.map { it.first.tableName }}"
                )
                val flex = policy.resolveActiveTargets(family, mapList, mapSwitch = 2, ethanolPercent = 40.0)
                assertTrue(
                    flex.any { it.first.tableName.contains("Gasoline 2", ignoreCase = true) } &&
                        flex.any { it.first.tableName.contains("Ethanol 2", ignoreCase = true) },
                    "[$tag] E40 switch 2 for $family must target both Gasoline 2 and Ethanol 2, got ${flex.map { it.first.tableName }}"
                )
                assertNotNull(
                    policy.nativeWriteOverwriteWarning(family, mapList),
                    "[$tag] DS1 corpus must emit nativeWriteOverwriteWarning for $family"
                )
            }
        } else {
            assertNull(
                policy.nativeWriteOverwriteWarning(CalibrationMapFamily.KFZW_MAIN, mapList),
                "[$tag] Non-DS1 platform must not emit a DS1 native overwrite warning"
            )
        }

        // 5. Closed-loop engine simulator dry-run (zero-delta identity check + finite physics)
        assertEquals(
            spec.expectSimulatorSupported,
            ecuModule.simulator.supported,
            "[$tag] simulator.supported mismatch"
        )
        if (spec.expectSimulatorSupported) {
            val samples = syntheticBaselineWotPull(spec.platform)
            val plant = EnginePlantCalibrator.calibrate(samples, snap)
            val cmp = ClosedLoopEngineSimulator.compareBins(plant, snap, snap)
            assertTrue(cmp.baseResult.steps.size >= 15, "[$tag] Simulator produced too few steps: ${cmp.baseResult.steps.size}")
            val m = cmp.baseResult.metrics
            assertTrue(m.peakBoostMbar.isFinite() && m.peakBoostMbar > 100.0, "[$tag] Invalid peakBoostMbar=${m.peakBoostMbar}")
            assertTrue(m.peakLoadPct.isFinite() && m.peakLoadPct in 40.0..480.0, "[$tag] Invalid peakLoadPct=${m.peakLoadPct}")
            assertTrue(m.peakTorqueNm.isFinite() && m.peakTorqueNm > 50.0, "[$tag] Invalid peakTorqueNm=${m.peakTorqueNm}")
            assertTrue(m.peakPowerHp.isFinite() && m.peakPowerHp > 40.0, "[$tag] Invalid peakPowerHp=${m.peakPowerHp}")
            for (step in cmp.baseResult.steps) {
                assertTrue(step.pvdksMbar.isFinite(), "[$tag] Non-finite pvdksMbar at ${step.rpm} rpm")
                assertTrue(step.rlTruePct.isFinite(), "[$tag] Non-finite rlTruePct at ${step.rpm} rpm")
                assertTrue(step.wgdcPct.isFinite() && step.wgdcPct in 0.0..100.0, "[$tag] Invalid wgdcPct=${step.wgdcPct}")
                assertTrue(step.timingDeg.isFinite(), "[$tag] Non-finite timingDeg at ${step.rpm} rpm")
                assertTrue(step.predictedLambda.isFinite() && step.predictedLambda in 0.55..1.35, "[$tag] Invalid lambda=${step.predictedLambda}")
                assertTrue(step.torqueNm.isFinite(), "[$tag] Non-finite torqueNm at ${step.rpm} rpm")
            }
            assertTrue(
                abs(cmp.candidateResult.metrics.peakBoostMbar - m.peakBoostMbar) < 1e-6 &&
                    abs(cmp.candidateResult.metrics.peakTorqueNm - m.peakTorqueNm) < 1e-6,
                "[$tag] Identical Base vs Candidate BINs must yield zero simulated delta"
            )
        }
    }

    private fun finiteZ(m: Map3d): List<Double> = m.zAxis.flatMap { it.asList() }.filter { it.isFinite() }

    private fun assertCanonicalMapPhysicallyValid(
        tag: String,
        key: String,
        pair: Pair<TableDefinition, Map3d>,
        expectHack5120: Boolean,
    ) {
        val (def, map) = pair
        val vals = finiteZ(map)
        assertTrue(vals.isNotEmpty(), "[$tag] $key ('${def.tableName}') has no finite Z cells")
        val minZ = vals.min()
        val maxZ = vals.max()
        when (key.uppercase()) {
            "KFLDRL" -> {
                assertTrue(map.zAxis.size >= 2 && map.zAxis[0].size >= 2, "[$tag] KFLDRL must be 2D")
                assertFalse(def.tableName.trim().endsWith("- ADV", ignoreCase = true), "[$tag] KFLDRL must not resolve - ADV")
                assertTrue(minZ >= -5.0 && maxZ <= 105.0, "[$tag] KFLDRL ('${def.tableName}') Z out of 0..105%: $minZ..$maxZ")
            }
            "KFZW" -> {
                assertTrue(map.zAxis.size >= 2 && map.zAxis[0].size >= 2, "[$tag] KFZW must be 2D")
                assertFalse(def.tableName.trim().endsWith("- ADV", ignoreCase = true), "[$tag] KFZW must not resolve - ADV")
                assertTrue(minZ >= -35.0 && maxZ <= 70.0, "[$tag] KFZW ('${def.tableName}') Z out of -35..70°: $minZ..$maxZ")
            }
            "KFMIOP", "KFLMIOP" -> {
                assertTrue(map.zAxis.size >= 2 && map.zAxis[0].size >= 2, "[$tag] $key must be 2D")
                assertTrue(maxZ in 30.0..105.0, "[$tag] $key ('${def.tableName}') maxZ out of 30..105%: $maxZ")
            }
            "KFMIRL", "KFLMIRL" -> {
                assertTrue(map.zAxis.size >= 2 && map.zAxis[0].size >= 2, "[$tag] $key must be 2D")
                assertTrue(maxZ in 80.0..450.0, "[$tag] $key ('${def.tableName}') maxZ out of 80..450%: $maxZ")
            }
            "KFLDIMX" -> {
                assertTrue(map.zAxis.size >= 2 && map.zAxis[0].size >= 2, "[$tag] KFLDIMX must be 2D")
                val xMax = map.xAxis.maxOrNull() ?: 0.0
                val yMax = map.yAxis.maxOrNull() ?: 0.0
                val pressMax = if (xMax > yMax && yMax > 0.0) yMax else xMax
                assertTrue(pressMax >= 100.0, "[$tag] KFLDIMX ('${def.tableName}') pressure axis looks like PSI/bar ($pressMax)")
                assertTrue(minZ >= -5.0 && maxZ <= 105.0, "[$tag] KFLDIMX ('${def.tableName}') Z out of 0..105%: $minZ..$maxZ")
            }
            "KFLDHBN" -> {
                assertTrue(maxZ in 1.1..6.0, "[$tag] KFLDHBN ('${def.tableName}') maxZ out of 1.1..6.0 PR: $maxZ")
            }
            "LAMFA", "KFLBTS" -> {
                assertTrue(map.zAxis.size >= 2 && map.zAxis[0].size >= 2, "[$tag] $key must be 2D")
                assertTrue(minZ >= 0.55 && maxZ <= 1.35, "[$tag] $key ('${def.tableName}') must be lambda (0.55..1.35), not AFR: $minZ..$maxZ")
            }
            "MLHFM" -> {
                assertTrue(maxZ > 250.0, "[$tag] MLHFM ('${def.tableName}') maxZ ($maxZ) looks like g/s instead of kg/h")
            }
            "KRKTE", "KRKATE", "KRKTE_PFI", "KRKTE_GDI", "KRKATE_PFI", "KRKATE_GDI" -> {
                assertTrue(minZ in 0.005..0.5 && maxZ in 0.005..0.5, "[$tag] $key ('${def.tableName}') out of 0.005..0.5 ms/%: $minZ..$maxZ")
            }
            "LDRXN" -> {
                assertTrue(maxZ in 80.0..400.0, "[$tag] LDRXN ('${def.tableName}') must be % load (80..400), not PSI: $maxZ")
            }
            "KFURL" -> {
                val upper = if (expectHack5120) 0.45 else 0.20
                assertTrue(maxZ in 0.02..upper, "[$tag] KFURL ('${def.tableName}') maxZ out of 0.02..$upper: $maxZ")
            }
            "KFPRG" -> {
                assertTrue(maxZ in 10.0..500.0, "[$tag] KFPRG ('${def.tableName}') maxZ out of 10..500 hPa: $maxZ")
            }
            "KFDLULS" -> {
                assertTrue(maxZ in 50.0..2500.0, "[$tag] KFDLULS ('${def.tableName}') maxZ out of 50..2500 hPa: $maxZ")
            }
            "KFLDRQ2" -> {
                assertTrue(map.zAxis.size >= 2 && map.zAxis[0].size >= 2, "[$tag] KFLDRQ2 must be 2D")
                assertTrue(minZ >= -5.0 && maxZ <= 100.0, "[$tag] KFLDRQ2 ('${def.tableName}') Z out of -5..100: $minZ..$maxZ")
            }
            "PFI_SPLIT_WARM" -> {
                assertTrue(map.zAxis.size >= 2 && map.zAxis[0].size >= 2, "[$tag] PFI_SPLIT_WARM must be 2D")
                assertTrue(minZ >= 0.0 && maxZ <= 100.0, "[$tag] PFI_SPLIT_WARM ('${def.tableName}') out of 0..100: $minZ..$maxZ")
            }
            "RKW" -> {
                assertTrue(map.zAxis.size >= 2 && map.zAxis[0].size >= 2, "[$tag] RKW must be 2D")
                assertTrue(minZ in 0.5..1.5 && maxZ in 0.5..1.5, "[$tag] RKW ('${def.tableName}') out of 0.5..1.5: $minZ..$maxZ")
            }
            else -> error("[$tag] Unhandled canonical map check '$key' — add physical bounds in CrossCorpusSmokeHarness")
        }
    }

    private fun assertSnapshotPhysicallyValid(
        tag: String,
        snap: EcuCalibrationSnapshot,
        spec: CorpusSpec,
    ) {
        if (spec.platform == EcuPlatform.ME7) {
            assertTrue(snap.kfldimxIsRelativePressure, "[$tag] ME7 snapshot must mark KFLDIMX as relative pressure")
        }
        fun requireMap(name: String, m: Map3d?): Map3d =
            assertNotNull(m, "[$tag] EcuCalibrationSnapshot.$name was null")

        for (expected in spec.expectedSnapshotMaps) {
            when (expected.uppercase()) {
                "KFLDRL" -> {
                    val vals = finiteZ(requireMap("kfldrl", snap.kfldrl))
                    assertTrue(vals.min() >= -5.0 && vals.max() <= 105.0, "[$tag] snapshot.kfldrl out of 0..105%: ${vals.min()}..${vals.max()}")
                }
                "KFZW" -> {
                    val vals = finiteZ(requireMap("kfzw", snap.kfzw))
                    assertTrue(vals.min() >= -35.0 && vals.max() <= 70.0, "[$tag] snapshot.kfzw out of -35..70°: ${vals.min()}..${vals.max()}")
                }
                "KFMIOP" -> {
                    val vals = finiteZ(requireMap("kfmiop", snap.kfmiop))
                    assertTrue(vals.max() in 30.0..105.0, "[$tag] snapshot.kfmiop max=${vals.max()}")
                }
                "KFMIRL" -> {
                    val vals = finiteZ(requireMap("kfmirl", snap.kfmirl))
                    assertTrue(vals.max() in 80.0..450.0, "[$tag] snapshot.kfmirl max=${vals.max()}")
                }
                "KFLDIMX" -> {
                    val imx = requireMap("kfldimx", snap.kfldimx)
                    val vals = finiteZ(imx)
                    assertTrue(vals.min() >= -5.0 && vals.max() <= 105.0, "[$tag] snapshot.kfldimx Z out of 0..105%")
                    if (spec.expectHack5120) {
                        val xMax = imx.xAxis.maxOrNull() ?: 0.0
                        val minRequired = spec.minExpectedKfldimxXMax ?: 900.0
                        assertTrue(xMax >= minRequired, "[$tag] 5120 snapshot.kfldimx X axis must be un-halved to physical mbar (>=$minRequired), got $xMax")
                    }
                }
                "KFLDHBN" -> {
                    val vals = finiteZ(requireMap("kfldhbn", snap.kfldhbn))
                    assertTrue(vals.max() in 1.1..6.0, "[$tag] snapshot.kfldhbn max=${vals.max()}")
                }
                "LAMFA" -> {
                    val vals = finiteZ(requireMap("lamfa", snap.lamfa))
                    assertTrue(vals.min() >= 0.55 && vals.max() <= 1.35, "[$tag] snapshot.lamfa out of lambda range")
                }
                "KFLBTS" -> {
                    val vals = finiteZ(requireMap("kflbts", snap.kflbts))
                    assertTrue(vals.min() >= 0.55 && vals.max() <= 1.35, "[$tag] snapshot.kflbts out of lambda range")
                }
                "MLHFM" -> {
                    val vals = finiteZ(requireMap("mlhfm", snap.mlhfm))
                    assertTrue(vals.max() > 250.0, "[$tag] snapshot.mlhfm max=${vals.max()} looks like g/s")
                }
                "LDRXN" -> {
                    val vals = finiteZ(requireMap("ldrxn", snap.ldrxn))
                    assertTrue(vals.max() in 80.0..400.0, "[$tag] snapshot.ldrxn max=${vals.max()}")
                }
                "KFURL" -> {
                    val vals = finiteZ(requireMap("kfurl", snap.kfurl))
                    assertTrue(vals.max() in 0.02..0.18, "[$tag] Normalized snapshot.kfurl max must be physical 0.02..0.18, got ${vals.max()}")
                }
                "KFPRG" -> {
                    val vals = finiteZ(requireMap("kfprg", snap.kfprg))
                    assertTrue(vals.max() in 10.0..500.0, "[$tag] snapshot.kfprg max=${vals.max()} out of 10..500 hPa")
                }
                "KRKTE" -> {
                    val k = assertNotNull(snap.krkte, "[$tag] snapshot.krkte was null")
                    assertTrue(k in 0.005..0.5, "[$tag] snapshot.krkte=$k out of range")
                }
                "KRKTE_PFI" -> {
                    val k = assertNotNull(snap.krktePfi, "[$tag] snapshot.krktePfi was null")
                    assertTrue(k in 0.005..0.5, "[$tag] snapshot.krktePfi=$k out of range")
                }
                "KRKTE_GDI" -> {
                    val k = assertNotNull(snap.krkteGdi, "[$tag] snapshot.krkteGdi was null")
                    assertTrue(k in 0.005..0.5, "[$tag] snapshot.krkteGdi=$k out of range")
                }
                "PFI_SPLIT_WARM" -> {
                    val vals = finiteZ(requireMap("pfiSplitWarm", snap.pfiSplitWarm))
                    assertTrue(vals.min() >= 0.0 && vals.max() <= 100.0, "[$tag] snapshot.pfiSplitWarm out of 0..100")
                }
                "RKW" -> {
                    val vals = finiteZ(requireMap("rkw", snap.rkw))
                    assertTrue(vals.min() in 0.5..1.5 && vals.max() in 0.5..1.5, "[$tag] snapshot.rkw out of 0.5..1.5")
                }
                "KLMDMXNMOT" -> {
                    val vals = finiteZ(requireMap("klmdmxnmot", snap.klmdmxnmot))
                    assertTrue(vals.max() in 30.0..120.0, "[$tag] snapshot.klmdmxnmot max=${vals.max()}")
                }
                "KFRLXTSRN" -> {
                    val vals = finiteZ(requireMap("kfrlxtsrn", snap.kfrlxtsrn))
                    assertTrue(vals.max() in 80.0..450.0, "[$tag] snapshot.kfrlxtsrn max=${vals.max()}")
                }
                else -> error("Unknown expectedSnapshotMaps key '$expected'")
            }
        }
    }

    private fun syntheticBaselineWotPull(platform: EcuPlatform): List<EngineLogSample> {
        val peakRelBoost = if (platform == EcuPlatform.MED17) 1400.0 else 900.0
        val peakLoad = if (platform == EcuPlatform.MED17) 210.0 else 170.0
        return (0 until 40).map { i ->
            val rpm = 2400.0 + i * 105.0
            val spool = ((rpm - 2000.0) / 1800.0).coerceIn(0.30, 1.0)
            val relBoost = peakRelBoost * spool
            val absMap = 1000.0 + relBoost
            EngineLogSample(
                timeSec = i * 0.06,
                rpm = rpm,
                throttlePct = 100.0,
                baroMbar = 1000.0,
                iatC = 25.0,
                coolantC = 90.0,
                requestedLoadPct = peakLoad * spool,
                actualLoadPct = peakLoad * spool,
                requestedMapMbar = absMap,
                actualMapMbar = absMap,
                wgdcPct = (35.0 + 40.0 * spool).coerceIn(0.0, 95.0),
                timingDeg = (18.0 - 8.0 * spool),
                targetLambda = 0.82,
                actualLambda = 0.82,
                gear = 3,
                sourceFile = "smoke_pull.csv",
            )
        }
    }
}

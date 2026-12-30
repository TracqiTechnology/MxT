package domain.model.med17

import data.contract.LogHeaderConfig
import data.contract.Med17LogFileContract.Header
import data.model.EcuPlatform
import data.parser.bin.BinParser
import data.parser.med17log.Med17LogParser
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.profile.ProfileCatalog
import data.project.EcuDetector
import data.writer.BinWriter
import domain.math.map.Map3d
import domain.model.fueltrim.FuelTrimAnalyzer
import domain.model.fueltrim.FuelTrimBulkApply
import domain.model.fueltrim.FuelTrimSettings
import domain.model.kfmiop.Kfmiop
import domain.model.kfmirl.KfmirlInverse
import domain.model.kfzw.Kfzw
import domain.model.krkte.KrkteCalculator
import domain.model.ldrpid.LdrpidCalculator
import domain.model.optimizer.OptimizerCalculator
import domain.model.pfi.PfiShareCalculator
import domain.model.rlsol.Rlsol
import domain.model.sharedaxis.SharedAxisWritePlanner
import ecu.api.EcuPhysicsModel
import ecu.registry.EcuModules
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.File
import java.io.FileInputStream
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Full real-file corpus matrix covering every MED17.1.62 DS1 tuning workflow
 * across ALL 22 real BINs (404A, 404E, 404G, 404H, 404J, 404L — stock + OTS
 * Stage 1 / 2 / 2X / 3 / 4) and ALL 6 real DS1 CSV logs.
 */
@RequiresPrivateTestData
class Med17EmailWorkflowCorpusTest {

    private val corpus: List<Triple<String, String, String>> = listOf(
        Triple("404A-stock", "example/med17/404A/404A_normal.xdf", "example/med17/404A/MED17_1_62_STOCK.bin"),
        Triple("404A-st2-850", "example/med17/404A/404A_normal.xdf", "example/med17/404A/ots/ots-stage-2-850cc.bin"),
        Triple("404A-st2-980", "example/med17/404A/404A_normal.xdf", "example/med17/404A/ots/ots-stage-2-980cc.bin"),
        Triple("404A-st2x-980", "example/med17/404A/404A_normal.xdf", "example/med17/404A/ots/ots-stage-2x-980cc.bin"),
        Triple("404E-stock", "example/med17/404E/404E_normal.xdf", "example/med17/404E/MED17_1_62_STOCK.bin"),
        Triple("404E-st1", "example/med17/404E/404E_normal.xdf", "example/med17/404E/ots/ots-stage-1.bin"),
        Triple("404E-st2", "example/med17/404E/404E_normal.xdf", "example/med17/404E/ots/ots-stage-2.bin"),
        Triple("404E-st2-850", "example/med17/404E/404E_normal.xdf", "example/med17/404E/ots/ots-stage-2-850cc.bin"),
        Triple("404E-st2-980", "example/med17/404E/404E_normal.xdf", "example/med17/404E/ots/ots-stage-2-980cc.bin"),
        Triple("404E-st2x-850", "example/med17/404E/404E_normal.xdf", "example/med17/404E/ots/ots-stage-2x-850cc.bin"),
        Triple("404E-st2x-980", "example/med17/404E/404E_normal.xdf", "example/med17/404E/ots/ots-stage-2x-980cc.bin"),
        Triple("404E-st3", "example/med17/404E/404E_normal.xdf", "example/med17/404E/ots/ots-stage-3-alpha.bin"),
        Triple("404E-st4", "example/med17/404E/404E_normal.xdf", "example/med17/404E/ots/ots-stage-4-alpha.bin"),
        Triple("404G-stock", "example/med17/404G/404G_normal.xdf", "example/med17/404G/MED17_1_62_STOCK.bin"),
        Triple("404H-stock", "example/med17/404H/404H_normal.xdf", "example/med17/404H/MED17_1_62_STOCK.bin"),
        Triple("404H-st2x-980", "example/med17/404H/404H_normal.xdf", "example/med17/404H/ots/ots-stage-2x-980cc.bin"),
        Triple("404J-stock", "example/med17/404J/404J_normal.xdf", "example/med17/404J/MED17_1_62_STOCK.bin"),
        Triple("404J-st2-980", "example/med17/404J/404J_normal.xdf", "example/med17/404J/ots/ots-stage-2-980cc.bin"),
        Triple("404J-st2x-980", "example/med17/404J/404J_normal.xdf", "example/med17/404J/ots/ots-stage-2x-980cc.bin"),
        Triple("404L-stock", "example/med17/404L/404L_normal.xdf", "example/med17/404L/MED17_1_62_8S0907404L__0001_STOCK.bin"),
        Triple("404L-st2", "example/med17/404L/404L_normal.xdf", "example/med17/404L/ots/ots-stage-2.bin"),
        Triple("404L-st2x-980", "example/med17/404L/404L_normal.xdf", "example/med17/404L/ots/ots-stage-2x-980cc.bin"),
    )

    private val allLogPaths = listOf(
        "example/med17/logs/2023-05-19_21.08.33_log.csv",
        "example/med17/logs/2023-05-19_21.31.12_log.csv",
        "example/med17/logs/2024-05-19_00.38.06_log.csv",
        "example/med17/logs/2024-10-25_17.50.39_log.csv",
        "example/med17/logs/2025-01-21_16.24.32_log(1).csv",
        "example/med17/logs/2026-03-22_18.13.11_log.csv",
    )

    private val xdfCache = mutableMapOf<String, List<TableDefinition>>()

    private fun defsOf(rel: String): List<TableDefinition> =
        xdfCache.getOrPut(rel) { XdfParser.parseToList(FileInputStream(PrivateTestData.file(rel))).second }

    @Test
    fun `auto-detection and DAZA vs DNWA profile map resolution cover all 6 MED17 box codes cleanly`(@TempDir dir: File) {
        val profiles = ProfileCatalog.loadBundledProfiles()
        val daza = profiles.first { it.name.contains("DAZA") }
        val dnwa = profiles.first { it.name.contains("DNWA") }

        for (variant in listOf("404A", "404E", "404G", "404H", "404J", "404L")) {
            val entry = corpus.first { it.first == "$variant-stock" }
            val sub = File(dir, variant).apply { mkdirs() }
            PrivateTestData.file(entry.second).copyTo(File(sub, File(entry.second).name))
            val bin = PrivateTestData.file(entry.third).copyTo(File(sub, File(entry.third).name))
            val det = EcuDetector.detect(bin, profiles)
            assertEquals(EcuPlatform.MED17, det.family, "$variant must detect MED17")
            if (variant == "404H" || variant == "404L") {
                assertEquals(dnwa.name, det.preselectedProfile?.name, "$variant must uniquely preselect DNWA profile")
            } else {
                assertTrue(det.profiles.any { it.name == daza.name }, "$variant must offer DAZA profile")
            }
            val expectedProfile = if (variant == "404H" || variant == "404L") dnwa else daza
            val resolved = ProfileCatalog.resolveProfileMaps(expectedProfile, defsOf(entry.second))
            assertTrue(resolved.unresolvedMapsBySlotId.isEmpty(), "$variant unresolved: ${resolved.unresolvedMapsBySlotId.keys}")
            assertEquals(20, resolved.resolvedKfzwSwitch.size, "$variant must resolve all 20 KFZW_SWITCH maps")
        }
    }

    @Test
    fun `real 6-log merged Fuel Trim corrections bulk-apply atomically to 100 percent of rk_w tables across all 22 MED17 BINs`(@TempDir dir: File) {
        val logFiles = allLogPaths.map { PrivateTestData.file(it) }
        val parsedDirect = Med17LogParser().parseLogFiles(Med17LogParser.LogType.FUEL_TRIM, logFiles) { _, _ -> }
        val parsedPerFile = logFiles.map { Med17LogParser().parseLogFile(Med17LogParser.LogType.FUEL_TRIM, it) }
        val merged = FuelTrimAnalyzer.mergeAlignedLogs(parsedPerFile)

        assertEquals(merged[Header.RPM_COLUMN_HEADER]!!.size, parsedDirect[Header.RPM_COLUMN_HEADER]!!.size)
        assertEquals(merged[Header.RPM_COLUMN_HEADER]!!.size, parsedDirect[Header.LTFT_COLUMN_HEADER]!!.size)
        assertEquals(merged[Header.RPM_COLUMN_HEADER]!!.size, parsedDirect[Header.ADDITIVE_ADAPTATION_HEADER]!!.size)
        assertEquals(merged[Header.RPM_COLUMN_HEADER]!!.size, parsedDirect[Header.PFI_SPLIT_FACTOR_HEADER]!!.size)

        // Default 5% outlier tolerance must deliver full >15% real pulls on 2024-10-25 (~-21%) and >8% on merged 6 logs without capping at 5%
        val diagOct = FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(parsedPerFile[3], settings = FuelTrimSettings())
        val octCorrs = diagOct.corrections.flatMap { it.toList() }.filter { it != 0.0 }
        assertTrue(octCorrs.any { it <= -15.0 }, "2024-10-25 at default 5% tolerance must preserve -15..-21% pull, got min=${octCorrs.minOrNull()}")

        val diagDefault = FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(parsedDirect, settings = FuelTrimSettings())
        val defaultCorrs = diagDefault.corrections.flatMap { it.toList() }.filter { it != 0.0 }
        assertTrue(defaultCorrs.size >= 25, "Merged 6 real logs must populate >=25 correction bins, got ${defaultCorrs.size}")
        assertTrue(defaultCorrs.any { it <= -8.0 }, "Default 5% tolerance must preserve large negative pulls, got min=${defaultCorrs.minOrNull()}")
        assertTrue(defaultCorrs.any { it >= 8.0 }, "Default 5% tolerance must preserve large positive pulls, got max=${defaultCorrs.maxOrNull()}")

        val diagWot = FuelTrimAnalyzer.analyzeMed17TrimsWithDiagnostics(
            parsedDirect,
            settings = FuelTrimSettings(includeWotWideband = true)
        )
        assertTrue(diagWot.corrections.flatMap { it.toList() }.count { it != 0.0 } >= 40)

        for ((idx, entry) in corpus.withIndex()) {
            val (label, xdfRel, binRel) = entry
            val defs = defsOf(xdfRel)
            val tmpBin = PrivateTestData.file(binRel).copyTo(File(dir, "ft_${idx}_$label.bin"))
            val before = tmpBin.readBytes()
            val parsed = BinParser.parseToList(FileInputStream(tmpBin), defs)
            val rkwTables = FuelTrimBulkApply.enumerateRkwTables(parsed)
            val expectedCount = if (label.startsWith("404H") || label.startsWith("404L")) 3 else 63
            assertEquals(expectedCount, rkwTables.size, "$label rk_w count")

            val batch = rkwTables.map { t ->
                val corrected = FuelTrimBulkApply.applyCorrections(t.map, diagWot.corrections, diagWot.rpmBins, diagWot.loadBins)
                t.tableDefinition to Map3d(emptyArray(), emptyArray(), corrected.zAxis)
            }
            BinWriter.writeBatch(tmpBin, batch)

            val after = tmpBin.readBytes()
            val zRanges = rkwTables.map { t ->
                val z = t.tableDefinition.zAxis
                val nBytes = maxOf(z.rowCount, 1) * maxOf(z.columnCount, 1) * (z.sizeBits / 8)
                z.address until z.address + nBytes
            }
            assertTrue(
                after.indices.none { off -> after[off] != before[off] && zRanges.none { off in it } },
                "$label: bulk apply modified bytes outside rk_w z-regions"
            )
            assertTrue(
                rkwTables.all { t ->
                    val z = t.tableDefinition.zAxis
                    val nBytes = maxOf(z.rowCount, 1) * maxOf(z.columnCount, 1) * (z.sizeBits / 8)
                    (z.address until z.address + nBytes).any { after[it] != before[it] }
                },
                "$label: every rk_w table must receive real-log updates"
            )
        }
    }

    @Test
    fun `KFLMIOP 5200 mbar standard plus MDNORM scaling, KFLMIRL, KFZW, and KFZWOP write cleanly across all 22 real MED17 BINs`(@TempDir dir: File) {
        val profiles = ProfileCatalog.loadBundledProfiles()
        val daza = profiles.first { it.name.contains("DAZA") }
        val dnwa = profiles.first { it.name.contains("DNWA") }
        val load5200 = Rlsol.rlsol(Kfmiop.AMBIENT_PRESSURE_MBAR, 5200.0, 0.0, 96.0, 0.106, 5200.0)
        val load3500 = Rlsol.rlsol(Kfmiop.AMBIENT_PRESSURE_MBAR, 3500.0, 0.0, 96.0, 0.106, 3500.0)

        for ((idx, entry) in corpus.withIndex()) {
            val (label, xdfRel, binRel) = entry
            val defs = defsOf(xdfRel)
            val profile = if (label.startsWith("404H") || label.startsWith("404L")) dnwa else daza
            val tmpBin = PrivateTestData.file(binRel).copyTo(File(dir, "trq_${idx}_$label.bin"))
            val parsed = BinParser.parseToList(FileInputStream(tmpBin), defs)
            fun slot(key: String): Pair<TableDefinition, Map3d> {
                val d = ProfileCatalog.resolveMapRef(profile.mapDefinitions.getValue(key), defs)
                    ?: error("$label: unresolved $key")
                return parsed.first { it.first.tableName == d.tableName && it.first.zAxis.address == d.zAxis.address }
            }

            val kfmiop = slot("KFMIOP")
            val kfmirl = slot("KFMIRL")
            val kfzw = slot("KFZW")
            val kfzwop = slot("KFZWOP")
            val mdnorm = Kfmiop.findMdnormMap(parsed) ?: error("$label: MDNORM missing")

            // 5200/5200 standard model must reach 5200.0 mbar (no 5186 offset)
            val calc5200 = Kfmiop.calculateKfmiop(kfmiop.second, load5200, load5200)!!
            val peakMbar = calc5200.outputBoost.zAxis.maxOf { r -> r.max() } / 0.0145038 + 1013.0
            assertEquals(5200.0, peakMbar, 0.5, "$label: 5200 mbar boost peak")
            val zEncMax = BinWriter.encodableRange(kfmiop.first.zAxis)!!.endInclusive
            val clampedZ = Map3d(
                calc5200.outputKfmiop.xAxis,
                calc5200.outputKfmiop.yAxis,
                Array(calc5200.outputKfmiop.zAxis.size) { r ->
                    Array(calc5200.outputKfmiop.zAxis[r].size) { c ->
                        minOf(calc5200.outputKfmiop.zAxis[r][c], zEncMax)
                    }
                }
            )
            val iopBefore = tmpBin.readBytes()
            val iopPlan = SharedAxisWritePlanner.planSingleWithSiblings(
                defs, parsed, tmpBin, kfmiop.first to clampedZ, kfmiop.second, checkBatch = BinWriter::checkBatch
            )
            BinWriter.writeBatch(tmpBin, iopPlan.buildBatch())
            assertTrue(!tmpBin.readBytes().contentEquals(iopBefore), "$label: KFLMIOP 5200 write must update BIN bytes")

            val afterIop = BinParser.parseToList(FileInputStream(tmpBin), defs)
            val irlNow = afterIop.first { it.first.tableName == kfmirl.first.tableName && it.first.zAxis.address == kfmirl.first.zAxis.address }
            val calcIrl = KfmirlInverse.calculate(clampedZ, irlNow.second)
            val irlBefore = tmpBin.readBytes()
            val irlPlan = SharedAxisWritePlanner.planSingleWithSiblings(
                defs, afterIop, tmpBin, irlNow.first to calcIrl, irlNow.second, checkBatch = BinWriter::checkBatch
            )
            BinWriter.writeBatch(tmpBin, irlPlan.buildBatch())
            assertTrue(!tmpBin.readBytes().contentEquals(irlBefore), "$label: KFLMIRL write must update BIN bytes")

            val afterIrl = BinParser.parseToList(FileInputStream(tmpBin), defs)
            val zwNow = afterIrl.first { it.first.tableName == kfzw.first.tableName && it.first.zAxis.address == kfzw.first.zAxis.address }
            val newZwX = zwNow.second.xAxis.copyOf().also { it[it.lastIndex] = 475.0 }
            val zwMap = Map3d(newZwX, zwNow.second.yAxis, Kfzw.generateKfzw(zwNow.second.xAxis, zwNow.second.zAxis, newZwX))
            val zwBefore = tmpBin.readBytes()
            val zwPlan = SharedAxisWritePlanner.planSingleWithSiblings(
                defs, afterIrl, tmpBin, zwNow.first to zwMap, zwNow.second, checkBatch = BinWriter::checkBatch
            )
            BinWriter.writeBatch(tmpBin, zwPlan.buildBatch())
            assertTrue(!tmpBin.readBytes().contentEquals(zwBefore), "$label: KFZW write must update BIN bytes")

            val afterZw = BinParser.parseToList(FileInputStream(tmpBin), defs)
            val zwopNow = afterZw.first { it.first.tableName == kfzwop.first.tableName && it.first.zAxis.address == kfzwop.first.zAxis.address }
            val newZwopX = zwopNow.second.xAxis.copyOf().also { it[it.lastIndex] = it.last() + 20.0 }
            val zwopMap = Map3d(newZwopX, zwopNow.second.yAxis, Kfzw.generateKfzw(zwopNow.second.xAxis, zwopNow.second.zAxis, newZwopX))
            val zwopBefore = tmpBin.readBytes()
            val zwopPlan = SharedAxisWritePlanner.planSingleWithSiblings(
                defs, afterZw, tmpBin, zwopNow.first to zwopMap, zwopNow.second, checkBatch = BinWriter::checkBatch
            )
            BinWriter.writeBatch(tmpBin, zwopPlan.buildBatch())
            assertTrue(!tmpBin.readBytes().contentEquals(zwopBefore), "$label: KFZWOP write must update BIN bytes")

            // Native MED17 PLSOL model through Med17PhysicsModel 5200 mbar round-trip + atomic KFMIOP + MDNORM write on 3500/5200
            val med17Physics = EcuModules.forPlatform(EcuPlatform.MED17).physics
            val nativeParams = EcuPhysicsModel.LoadPressureParams(
                baroMbar = Kfmiop.AMBIENT_PRESSURE_MBAR,
                intakeTempC = 0.0,
                coolantTempC = 96.0,
                kfurl = 0.106,
                fupsrls = 0.0979,
                pbrintsMbar = 211.3,
                useNativeMed17Model = true
            )
            val nativeLoad5200 = med17Physics.pressureToLoad(5200.0, nativeParams)
            val nativeCalc = Kfmiop.calculateKfmiop(
                kfmiop.second, nativeLoad5200, nativeLoad5200,
                loadToPressureFn = { l -> med17Physics.loadToPressure(l, nativeParams) }
            )!!
            val nativePeakMbar = nativeCalc.outputBoost.zAxis.maxOf { r -> r.max() } / 0.0145038 + 1013.0
            assertEquals(5200.0, nativePeakMbar, 0.5, "$label: native PLSOL 5200 mbar boost peak")

            val tmpMd = PrivateTestData.file(binRel).copyTo(File(dir, "md_${idx}_$label.bin"))
            val mdBeforeBytes = tmpMd.readBytes()
            val unscaled = Kfmiop.calculateKfmiop(kfmiop.second, load3500, load5200)!!
            val curMd = mdnorm.second.zAxis[0][0]
            val recMd = Kfmiop.recommendMdnorm(curMd, unscaled.outputKfmiop.zAxis.maxOf { r -> r.max() })
            val scaled = Kfmiop.calculateKfmiop(kfmiop.second, load3500, load5200, mdnormScale = curMd / recMd)!!
            val mdPlan = SharedAxisWritePlanner.planSingleWithSiblings(
                defs, parsed, tmpMd, kfmiop.first to scaled.outputKfmiop, kfmiop.second,
                extraWrites = listOf(mdnorm.first to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(recMd)))),
                checkBatch = BinWriter::checkBatch
            )
            BinWriter.writeBatch(tmpMd, mdPlan.buildBatch())
            val mdAfterBytes = tmpMd.readBytes()
            val mdAddr = mdnorm.first.zAxis.address
            val mdStoredNm = (mdAfterBytes[mdAddr].toInt() and 0xFF) * 10.0
            assertEquals(recMd, mdStoredNm, 0.001, "$label: raw MDNORM byte at 0x${mdAddr.toString(16)} must equal exact $recMd Nm")
            assertTrue(mdAfterBytes[mdAddr] != mdBeforeBytes[mdAddr], "$label: MDNORM raw byte must change on disk")
        }
    }

    @Test
    fun `Dual Injection PFI auto-tune and DS1 KRKATE dual-fuel E0 plus E100 writes succeed across all 22 MED17 BINs and all 6 real logs`(@TempDir dir: File) {
        val logFiles = allLogPaths.map { PrivateTestData.file(it) }
        val log2025 = Med17LogParser().parseLogFile(Med17LogParser.LogType.PFI_SPLIT, logFiles[4])
        // Merge mixed-schema real DS1 logs (2026-03-22 lacks InjSys_facPrtnPfiTar and uses Unlim fallback; 2025-01-21 has both)
        val single2026 = Med17LogParser().parseLogFile(Med17LogParser.LogType.PFI_SPLIT, logFiles[5])
        val multiPfi = Med17LogParser().parseLogFiles(Med17LogParser.LogType.PFI_SPLIT, listOf(logFiles[5], logFiles[4])) { _, _ -> }
        val rows2026 = single2026[Header.RPM_COLUMN_HEADER]!!.size
        val rows2025 = log2025[Header.RPM_COLUMN_HEADER]!!.size
        assertEquals(rows2026 + rows2025, multiPfi[Header.RPM_COLUMN_HEADER]!!.size)
        assertEquals(multiPfi[Header.RPM_COLUMN_HEADER]!!.size, multiPfi[Header.ENGINE_LOAD_HEADER]!!.size)
        assertEquals(multiPfi[Header.RPM_COLUMN_HEADER]!!.size, multiPfi[Header.FUEL_INJECTOR_ON_TIME_HEADER]!!.size)
        assertEquals(multiPfi[Header.RPM_COLUMN_HEADER]!!.size, multiPfi[Header.ETHANOL_CONTENT_HEADER]!!.size)
        assertTrue(multiPfi[Header.PFI_SPLIT_FACTOR_HEADER]!!.take(rows2026).any { it.isFinite() && it > 0.0 })
        assertTrue(multiPfi[Header.PFI_SPLIT_FACTOR_HEADER]!!.drop(rows2026).any { it.isFinite() && it > 0.0 })

        for ((idx, entry) in corpus.withIndex()) {
            val (label, xdfRel, binRel) = entry
            val defs = defsOf(xdfRel)
            val tmpBin = PrivateTestData.file(binRel).copyTo(File(dir, "pfi_${idx}_$label.bin"))
            val parsed = BinParser.parseToList(FileInputStream(tmpBin), defs)

            val ctx = PfiShareCalculator.resolveBinKrkateContext(parsed, log2025)
            assertNotNull(ctx, "$label: resolveBinKrkateContext")
            val cat = PfiShareCalculator.enumerateDs1PfiShareTables(parsed)
            assertEquals(20, cat.warmSwitchCount, "$label: 20 warm DS1 PFI share tables")
            val tuned = PfiShareCalculator.autoTunePfiFromLog(
                logData = log2025,
                targetDiOnTimeMs = 5.0,
                rpmBins = PfiShareCalculator.DEFAULT_2D_RPM_BINS,
                loadBins = PfiShareCalculator.EXTENDED_2D_LOAD_BINS,
                portKrkte = ctx.blendedPfiKrkate!!,
                directKrkte = ctx.blendedGdiKrkate!!
            )
            assertTrue(tuned.measuredCells > 0 && tuned.overTargetCells > 0, "$label: measured/over-target DI cells")
            val targets = PfiShareCalculator.resolvePfiWriteTargets(
                cat, PfiShareCalculator.PfiWriteScope.ALL_WARM_SWITCHES, includeNative = true
            )
            val beforePfi = tmpBin.readBytes()
            val pfiBatch = targets.map { (d, m) -> d to PfiShareCalculator.resampleForPfiSplitMap(tuned.reverseResult, m, zOnly = true) }
            BinWriter.writeBatch(tmpBin, pfiBatch)
            val afterPfi = tmpBin.readBytes()
            val pfiZRanges = targets.map { (d, _) ->
                val z = d.zAxis
                z.address until (z.address + maxOf(z.rowCount, 1) * maxOf(z.columnCount, 1) * (z.sizeBits / 8))
            }
            assertTrue(pfiZRanges.any { r -> r.any { afterPfi[it] != beforePfi[it] } }, "$label: PFI Z-only write must update Z bytes")
            assertTrue(
                afterPfi.indices.none { off -> afterPfi[off] != beforePfi[off] && pfiZRanges.none { off in it } },
                "$label: PFI Z-only write must leave shared axes and all other bytes untouched"
            )

            val pfiSlots = KrkteCalculator.enumerateDs1Slots(parsed, isGdi = false)
            val gdiSlots = KrkteCalculator.enumerateDs1Slots(parsed, isGdi = true)
            assertEquals(20, pfiSlots.totalCount, "$label: 20 DS1 KRKATEPFI slots")
            assertEquals(20, gdiSlots.totalCount, "$label: 20 DS1 KRKATE GDI slots")
            val krBatch = pfiSlots.gasolineSlots.map { it to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.061))) } +
                pfiSlots.ethanolSlots.map { it to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.082))) } +
                gdiSlots.gasolineSlots.map { it to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.027))) } +
                gdiSlots.ethanolSlots.map { it to Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(0.041))) }
            BinWriter.writeBatch(tmpBin, krBatch)
            val afterKr = tmpBin.readBytes()
            val krRanges = krBatch.map { (d, _) -> d.zAxis.address until (d.zAxis.address + (d.zAxis.sizeBits / 8)) }
            assertTrue(
                afterKr.indices.none { off -> afterKr[off] != afterPfi[off] && krRanges.none { off in it } },
                "$label: DS1 KRKATE write must touch only the 40 scalar addresses"
            )
            val reparsedKr = BinParser.parseToList(FileInputStream(tmpBin), krBatch.map { it.first })
            for ((idxSlot, pair) in reparsedKr.withIndex()) {
                val expectedVal = krBatch[idxSlot].second.zAxis[0][0]
                assertEquals(expectedVal, pair.second.zAxis[0][0], 0.001, "$label: DS1 KRKATE slot ${pair.first.tableName} readback")
            }
        }
    }

    @Test
    fun `PLSOL, LDRPID, PID Gain Optimizer, and Optimizer BoostControlMode work across all 6 real logs and 22 real MED17 BINs`(@TempDir dir: File) {
        val logFiles = allLogPaths.map { PrivateTestData.file(it) }
        val med17Logs = EcuModules.forPlatform(EcuPlatform.MED17).logs
        val defs404e = defsOf("example/med17/404E/404E_normal.xdf")
        val mapsStock = BinParser.parseToList(FileInputStream(PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin")), defs404e)
        val mapsSt4 = BinParser.parseToList(FileInputStream(PrivateTestData.file("example/med17/404E/ots/ots-stage-4-alpha.bin")), defs404e)
        val drlPair = mapsStock.first { it.first.tableDescription.startsWith("KFLDRL ") }
        val imxPair = mapsStock.first { it.first.tableDescription.startsWith("KFLDIMX ") }
        val q0Pair = mapsStock.first { it.first.tableDescription.startsWith("KFLDRQ0 ") }
        val q1Pair = mapsStock.first { it.first.tableDescription.startsWith("KFLDRQ1 ") }
        val q2Pair = mapsStock.first { it.first.tableDescription.startsWith("KFLDRQ2 ") }
        val iopMap = mapsStock.first { it.first.tableName == "Opt eng tq" }.second
        val irlMap = mapsStock.first { it.first.tableName == "Tgt filling" }.second
        val drlSt4 = mapsSt4.first { it.first.tableDescription.startsWith("KFLDRL ") }.second
        val imxSt4 = mapsSt4.first { it.first.tableDescription.startsWith("KFLDIMX ") }.second

        // 1. All 6 real DS1 logs parse across PLSOL, LDRPID, and Optimizer (5 WOT logs produce real pulls + PID gain suggestions)
        for ((idx, f) in logFiles.withIndex()) {
            val plsol = med17Logs.parsePlsolLogs(listOf(f), f.name, false, { _, _ -> }, LogHeaderConfig())
            assertTrue(plsol.loadValues.isNotEmpty(), "${f.name}: PLSOL rows")
            assertTrue(plsol.fupsrlsValues.any { it.isFinite() }, "${f.name}: fupsrls_w")

            val ldr = med17Logs.parseLdrpidLogs(listOf(f), f.name, null, null, false, { _, _ -> }, LogHeaderConfig())
            val maxEncX = imxPair.first.xAxis?.let { BinWriter.encodableRange(it)?.endInclusive }
            val ldrRes = LdrpidCalculator.calculateWithCounts(
                ldr.me7FormatValues, drlPair.second, imxPair.second,
                storedLoad = { v -> imxPair.first.xAxis?.let { BinWriter.storedValue(it, v) } ?: v },
                maxEncodableX = maxEncX
            )
            assertEquals(16, ldrRes.rowOutcomes.size, "${f.name}: LDRPID row outcomes")

            val opt = med17Logs.parseOptimizerLogs(listOf(f), f.name, 80.0, { _, _ -> }, LogHeaderConfig())
            assertEquals(null, opt.fatalError, "${f.name}: Optimizer parse error")
            val optStock = OptimizerCalculator.analyzeMed17(
                values = opt.me7FormatValues,
                kfldrlMap = drlPair.second, kfldimxMap = imxPair.second, kfmiopMap = iopMap, kfmirlMap = irlMap,
                kfldrq0Map = q0Pair.second, kfldrq1Map = q1Pair.second, kfldrq2Map = q2Pair.second,
                fupsrlsValues = opt.rawMed17Values?.get(Header.FUPSRLS_HEADER),
                rawMed17Values = opt.rawMed17Values
            )
            val optSt4 = OptimizerCalculator.analyzeMed17(
                values = opt.me7FormatValues,
                kfldrlMap = drlSt4, kfldimxMap = imxSt4, kfmiopMap = iopMap, kfmirlMap = irlMap,
                kfldrq0Map = q0Pair.second, kfldrq1Map = q1Pair.second, kfldrq2Map = q2Pair.second,
                fupsrlsValues = opt.rawMed17Values?.get(Header.FUPSRLS_HEADER),
                rawMed17Values = opt.rawMed17Values
            )
            assertEquals(OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID, optStock.boostControlMode)
            assertEquals(OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL, optSt4.boostControlMode)
            assertNotNull(optStock.med17FuelingHealth, "${f.name}: fueling health summary")

            if (idx > 0) { // All 5 WOT logs (log 0 is idle-only)
                assertTrue(optStock.wotEntries.size >= 70, "${f.name}: WOT entries")
                assertTrue(optStock.pulls.isNotEmpty(), "${f.name}: segmented pulls")
                val pidOpt = optStock.pidOptimization
                assertNotNull(pidOpt, "log[$idx]: PID gain optimizer result")
                if (idx == 4) {
                    // Duty sits on the I-limit across the pull: limit rows are counted and no gain is raised.
                    assertTrue(pidOpt.atIlimitCount > 0, "log[$idx]: I-limit rows must be counted")
                    assertFalse(pidOpt.hasAnySuggestion, "log[$idx]: I-limit guard withholds gain raises")
                } else {
                    assertTrue(pidOpt.hasAnySuggestion, "log[$idx]: PID gain suggestion")
                }
                // Atomic Z-only write of KFLDRQ0/1/2 + KFLDRL + KFLDIMX onto real 404E BIN
                val tmpBin = PrivateTestData.file("example/med17/404E/MED17_1_62_STOCK.bin").copyTo(File(dir, "boost_$idx.bin"))
                val pidWrites = buildList {
                    pidOpt.suggestedKfldrq0?.let { add(q0Pair.first to Map3d(emptyArray(), emptyArray(), it.zAxis)) }
                    pidOpt.suggestedKfldrq1?.let { add(q1Pair.first to Map3d(emptyArray(), emptyArray(), it.zAxis)) }
                    pidOpt.suggestedKfldrq2?.let { add(q2Pair.first to Map3d(emptyArray(), emptyArray(), it.zAxis)) }
                }
                val beforeBoost = tmpBin.readBytes()
                if (pidWrites.isNotEmpty()) BinWriter.writeBatch(tmpBin, pidWrites)
                BinWriter.write(tmpBin, drlPair.first, ldrRes.kfldrl)
                BinWriter.write(tmpBin, imxPair.first, ldrRes.kfldimx)
                assertTrue(!tmpBin.readBytes().contentEquals(beforeBoost), "${f.name}: PID + LDRPID writes must update BIN bytes")
            }
        }

        // 2. BoostControlMode auto-detection across ALL 22 real BINs
        for ((label, xdfRel, binRel) in corpus) {
            val parsed = BinParser.parseToList(FileInputStream(PrivateTestData.file(binRel)), defsOf(xdfRel))
            val drl = parsed.first { it.first.tableDescription.startsWith("KFLDRL ") }.second
            val imx = parsed.first { it.first.tableDescription.startsWith("KFLDIMX ") }.second
            val expectedMode = if (label == "404E-st4") {
                OptimizerCalculator.BoostControlMode.FEED_FORWARD_PRECONTROL
            } else {
                OptimizerCalculator.BoostControlMode.BOSCH_LINEARIZED_PID
            }
            assertEquals(expectedMode, OptimizerCalculator.detectBoostControlMode(imx, drl), "$label: BoostControlMode")
        }
    }
}

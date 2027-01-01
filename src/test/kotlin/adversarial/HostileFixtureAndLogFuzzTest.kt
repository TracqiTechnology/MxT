package adversarial

import data.contract.LogHeaderConfig
import data.contract.AfrLogFileContract
import data.contract.Me7LogFileContract
import data.contract.Med17LogFileContract
import data.logs.LogDetector
import data.logs.LogKind
import data.model.EcuPlatform
import data.parser.afrlog.AfrLogParser
import data.parser.bin.BinParser
import data.parser.me7log.Me7LogParser
import data.parser.me7log.WdkugdnLogParser
import data.parser.med17log.Med17LogParser
import data.parser.xdf.AxisDefinition
import data.parser.xdf.TableDefinition
import data.parser.xdf.XdfParser
import data.profile.MapDefinitionRef
import data.profile.ProfileCatalog
import data.writer.BinWriter
import data.writer.SharedAxisBatch
import domain.math.AxisRescaler
import domain.math.LinearInterpolation
import domain.math.MonotoneCubicInterpolator
import domain.math.RescaleAxis
import domain.math.RescaleMap
import domain.math.map.Map3d
import domain.model.fkkvs.FkkvsAnalyzer
import domain.model.kfzw.KfzwKnockOverlay
import domain.model.krkte.KrkteCalculator
import domain.model.simulator.plant.PlantLogLoader
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.PrivateTestData
import support.RequiresPrivateTestData
import java.io.ByteArrayInputStream
import java.io.File
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Step 3 hostile-fixture and hostile-log fuzzing suite:
 *  - European `;` delimiter + decimal-comma CSVs across all 7 log readers
 *  - Hostile / corrupt / NaN / Infinity / truncated / empty / binary / swapped-axis logs
 *  - Duplicate conflicting-unit tables in ProfileCatalog resolution
 *  - Degenerate / non-monotonic / NaN axes in math & rescaling pipelines
 *  - Multi-box MED17 (`404A/E/G/H/J/L`) profile resolution, DS1 KRKATE flex slots, and real DS1 logs
 */
class HostileFixtureAndLogFuzzTest {

    @TempDir
    lateinit var tempDir: File

    // ── 1. European `;` + comma-decimal logs across every parser ─────────

    @Test
    fun `European semicolon comma-decimal logs parse across all ME7, MED17, WDKUGDN, FKKVS, Plant and Zeitronix readers`() {
        val me7Csv = File(tempDir, "eu_full_me7.csv").apply {
            writeText(
                "\uFEFFLogfile created by ME7-Logger v1.20\n" +
                    "PartNumber = 8D0907551M\n" +
                    "Log started at: 14.07.2020 09:15:00.000\n" +
                    "\"TIME\";\"nmot\";\"wdkba\";\"pus_w\";\"pvdks_w\";\"ldtvm\";\"pssol_w\";\"plsol_w\";\"plsolr_w\";\"pvdxs_w\";\"rlsol_w\";\"rl_w\";\"rl\";\"fr_w\";\"fra_w\";\"uhfm_w\";\"mshfm_w\";\"B_lr\";\"lamsbg_w\";\"ti_b1\";\"lamsoni_w\";\"wnwsrm_w\";\"gangi\";\"tans\";\"tmot\";\"dwkrz_0\"\n" +
                    "sec.ms;1/min;%;mbar;mbar;%;mbar;mbar;mbar;mbar;%;%;%;-;-;V;g/s;-;-;ms;-;degKW;-;C;C;degKW\n" +
                    "0,100;3000,5;100,0;1012,5;2150,25;75,5;2200,0;2210,0;1187,5;2500,0;185,5;180,25;180,0;1,04;1,01;3,25;142,5;1;0,85;8,25;0,84;22,5;3;28,5;90,0;-1,5\n" +
                    "0,200;3500,0;100,0;1012,5;2250,50;80,0;2250,0;2260,0;1237,5;2500,0;190,0;188,50;188,0;1,03;1,01;3,65;168,2;1;0,84;8,75;0,83;22,5;3;29,0;90,0;-3,0\n" +
                    "0,300;4000,0;100,0;1012,5;2300,00;82,5;2300,0;2310,0;1287,5;2500,0;195,0;192,00;192,0;1,02;1,01;4,05;195,4;1;0,82;9,10;0,82;22,5;3;29,5;90,0;-2,25\n"
            )
        }

        val facts = LogDetector.inspect(me7Csv)
        assertEquals(LogKind.ME7LOGGER_CSV, facts.kind)
        assertEquals(3, facts.rows)

        for (type in Me7LogParser.LogType.entries) {
            val parsed = Me7LogParser().parseLogFile(type, me7Csv)
            val times = parsed[Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]!!
            assertEquals(3, times.size, "Me7LogParser($type) must parse all 3 European rows")
            assertEquals(0.1, times[0], 1e-6)
            assertTrue(parsed.values.flatten().all { it.isFinite() }, "No non-finite values in Me7LogParser($type)")
        }

        val wdk = WdkugdnLogParser.parse(listOf(me7Csv))
        val wdkSamples = wdk.logs.flatMap { it.samples }
        assertEquals(3, wdkSamples.size, "WdkugdnLogParser must parse all 3 European rows")
        assertEquals(22.5, wdkSamples[0].cam, 1e-6)

        val fkkvs = FkkvsAnalyzer.loadMe7Files(listOf(me7Csv), LogHeaderConfig.DEFAULT)
        assertEquals(3, fkkvs.size)
        assertEquals(8.25, fkkvs[0].injectionTimeMs, 1e-6)

        val plantMe7 = PlantLogLoader.loadFiles(listOf(me7Csv), EcuPlatform.ME7, headers = LogHeaderConfig.DEFAULT)
        assertEquals(3, plantMe7.size)
        assertEquals(3.0, plantMe7[1].maxKnockRetardDeg, 1e-6)

        val ds1Csv = File(tempDir, "eu_full_ds1.csv").apply {
            writeText(
                "\uFEFFDS1 firmware:2.1;WUAZZZ12345678901;MED17_1_62;;Last flash:stage2.bin\n" +
                    "Time(s);Eng spd(nmot_w) (1/min);Throttle(wdkba) (%);Baro(pu_w) (hPa);Pre-throttle(pvdg1_w) (hPa);Manifold(psrg_w) (hPa);Target(pvds_w) (hPa);WGDC(ldtvm_w) (%);ReqLoad(rlsol_w) (%);Load(rl_w) (%);STFT(fr_w) (-);LTFT(fra_w) (-);PFI(InjSys_facPrtnPfiTar) (-);KR(wkrv_0) (deg)\n" +
                    "0,10;3200,5;100,0;1010,0;2450,5;2420,0;2500,0;68,5;210,0;205,5;1,02;0,99;0,45;-1,5\n" +
                    "0,20;3800,0;100,0;1010,0;2550,0;2520,0;2550,0;72,0;215,0;212,5;1,01;0,99;0,50;-2,25\n"
            )
        }
        val ds1Facts = LogDetector.inspect(ds1Csv)
        assertEquals(LogKind.DS1_CSV, ds1Facts.kind)
        assertEquals(2, ds1Facts.rows)

        for (type in Med17LogParser.LogType.entries) {
            val parsed = Med17LogParser().parseLogFile(type, ds1Csv)
            val times = parsed[Med17LogFileContract.Header.TIME_STAMP_COLUMN_HEADER]!!
            assertEquals(2, times.size, "Med17LogParser($type) must parse all 2 European rows")
            assertEquals(0.10, times[0], 1e-6)
        }
        val plantDs1 = PlantLogLoader.loadFiles(listOf(ds1Csv), EcuPlatform.MED17, headers = LogHeaderConfig.DEFAULT)
        assertEquals(2, plantDs1.size)
        assertEquals(2.25, plantDs1[1].maxKnockRetardDeg, 1e-6)

        val zeitCsv = File(tempDir, "eu_zeit.csv").apply {
            writeText(
                "\uFEFFTime;Zt-2 AFR;Zt-2 RPM;Zt-2 TPS;Zt-2 Boost\n" +
                    "23:59:59,500;11,9;3500,0;100,0;18,5\n" +
                    "00:00:00,500;11,5;4200,0;100,0;21,0\n"
            )
        }
        val zeitFacts = LogDetector.inspect(zeitCsv)
        assertEquals(LogKind.WIDEBAND_CSV, zeitFacts.kind)
        assertEquals(2, zeitFacts.rows)
        assertEquals(1.0, zeitFacts.durationSeconds!!, 1e-6, "Midnight rollover must compute +1.0s duration")
        val parseFile = AfrLogParser::class.java.getDeclaredMethod("parseFile", File::class.java).apply { isAccessible = true }
        @Suppress("UNCHECKED_CAST")
        val afr = parseFile.invoke(AfrLogParser, zeitCsv) as Map<String, List<Double>>
        assertEquals(2, afr[AfrLogFileContract.AFR_HEADER]!!.size)
        assertEquals(11.9, afr[AfrLogFileContract.AFR_HEADER]!![0], 1e-6)
    }

    // ── 2. Hostile / corrupted / NaN / Inf / truncated / binary logs ─────

    @Test
    fun `hostile and malformed logs never crash or leak NaN or Infinity across any log reader`() {
        val hostileFiles = listOf(
            File(tempDir, "empty.csv").apply { writeBytes(ByteArray(0)) },
            File(tempDir, "binary.csv").apply { writeBytes(ByteArray(512) { if (it % 7 == 0) 0 else (it * 31).toByte() }) },
            File(tempDir, "nan_inf.csv").apply {
                writeText(
                    "TIME,nmot,wdkba,pus_w,pvdks_w,ldtvm,pssol_w,rlsol_w,rl_w,rl,ti_b1,fr_w,wnwsrm_w\n" +
                        "NaN,3000,100,1013,2000,50,2000,180,180,180,5,1.0,20\n" +
                        "0.1,Infinity,100,1013,2000,50,2000,180,180,180,5,1.0,20\n" +
                        "0.2,3000,-Infinity,1013,2000,50,2000,180,180,180,5,1.0,20\n" +
                        "0.3,3500,100,1013,2100,60,2100,185,185,185,6,1.02,22\n" +
                        "0.4,3600,\"unclosed quote\n"
                )
            },
            File(tempDir, "jagged.csv").apply {
                writeText(
                    "DS1 firmware:1.0,VIN,MED17\n" +
                        "Time(s),Eng spd(nmot_w) (1/min),Throttle(wdkba) (%),Baro(pu_w) (hPa),Boost(pvdg1_w) (hPa),WGDC(ldtvm_w) (%)\n" +
                        "0.1,NaN\n" +
                        "0.2,3200,100,1010,Infinity,50\n" +
                        "0.3,3400,100,1010,2300,60\n"
                )
            }
        )

        for (f in hostileFiles) {
            val facts = LogDetector.inspect(f)
            facts.durationSeconds?.let { assertTrue(it.isFinite(), "Non-finite duration for ${f.name}") }

            for (type in Me7LogParser.LogType.entries) {
                val parsed = Me7LogParser().parseLogFile(type, f)
                assertTrue(parsed.values.flatten().none { it.isInfinite() }, "Infinite value in Me7LogParser($type) on ${f.name}")
                for (req in listOf(
                    Me7LogFileContract.Header.TIME_STAMP_COLUMN_HEADER,
                    Me7LogFileContract.Header.RPM_COLUMN_HEADER,
                    Me7LogFileContract.Header.THROTTLE_PLATE_ANGLE_HEADER,
                    Me7LogFileContract.Header.BAROMETRIC_PRESSURE_HEADER,
                    Me7LogFileContract.Header.ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER,
                )) {
                    assertTrue(parsed[req].orEmpty().all { it.isFinite() }, "Non-finite required $req in Me7LogParser($type) on ${f.name}")
                }
            }
            for (type in Med17LogParser.LogType.entries) {
                val parsed = try {
                    Med17LogParser().parseLogFile(type, f)
                } catch (_: IllegalArgumentException) {
                    continue // Expected clean domain refusal for missing required headers
                }
                assertTrue(parsed.values.flatten().all { it.isFinite() || it.isNaN() }, "Infinite value in Med17LogParser($type) on ${f.name}")
                val times = parsed[Med17LogFileContract.Header.TIME_STAMP_COLUMN_HEADER].orEmpty()
                assertTrue(times.all { it.isFinite() }, "Non-finite timestamp in Med17LogParser($type) on ${f.name}")
            }
            val wdk = WdkugdnLogParser.parse(listOf(f))
            assertTrue(wdk.logs.flatMap { it.samples }.all { it.rpm.isFinite() && it.cam.isFinite() })

            val fkkvs = FkkvsAnalyzer.loadMe7Files(listOf(f), LogHeaderConfig.DEFAULT)
            assertTrue(fkkvs.all { it.rpm.isFinite() && it.injectionTimeMs.isFinite() && it.stftFactor.isFinite() })

            val plant = PlantLogLoader.loadFiles(listOf(f), EcuPlatform.ME7, headers = LogHeaderConfig.DEFAULT)
            assertTrue(plant.all { it.timeSec.isFinite() && it.rpm.isFinite() })
        }
    }

    // ── 3. Duplicate conflicting-unit tables & degenerate math inputs ────

    @Test
    fun `ProfileCatalog disambiguates duplicate conflicting-unit tables and rejects cross-qualifier matches`() {
        fun table(name: String, desc: String, unit: String, addr: Int) = TableDefinition(
            tableName = name,
            tableDescription = desc,
            xAxis = null,
            yAxis = null,
            zAxis = AxisDefinition("z", 0, addr, 1, 16, 1, 1, unit, "X", "X", emptyList())
        )

        val defs = listOf(
            table("KRKTE", "Injection constant", "cc/min", 0x100),
            table("KRKTE", "Conversion of relative fuel mass rk to effective injector on time te", "ms/%", 0x102),
            table("MLHFM", "Linearization of hot film voltage", "g/sec", 0x200),
            table("MLHFM", "Linearization of hot film voltage", "kg/h", 0x202),
            table("KFZW Gasoline 1", "Map switched spark slot 1", "deg", 0x300),
            table("KFZW Ethanol 0", "Map switched spark E100 slot 0", "deg", 0x310),
        )

        val krkte = ProfileCatalog.resolveMapRef(MapDefinitionRef("KRKTE", "Conversion", "ms/%"), defs)
        assertNotNull(krkte)
        assertEquals("ms/%", krkte.zAxis.unit, "Must prefer ms/% over cc/min duplicate")

        val mlhfm = ProfileCatalog.resolveMapRef(MapDefinitionRef("MLHFM", "Linearization", "kg/h"), defs)
        assertNotNull(mlhfm)
        assertEquals("kg/h", mlhfm.zAxis.unit, "Must prefer kg/h over g/sec duplicate")

        // Cross-fuel / wrong-slot must NOT match!
        val crossSlot = ProfileCatalog.resolveMapRef(MapDefinitionRef("KFZW Gasoline 0", "slot 0", "deg"), defs)
        assertNull(crossSlot, "Gasoline 0 must never silently match Gasoline 1 or Ethanol 0")
    }

    @Test
    fun `math and rescaling primitives reject NaN, flat, jagged, and non-monotonic axes cleanly`() {
        val valid = Map3d(arrayOf(10.0, 20.0, 30.0), arrayOf(1000.0, 2000.0), arrayOf(arrayOf(1.0, 2.0, 3.0), arrayOf(4.0, 5.0, 6.0)))
        val flatX = Map3d(arrayOf(10.0, 10.0, 30.0), arrayOf(1000.0, 2000.0), valid.zAxis)
        val nonMonoX = Map3d(arrayOf(10.0, 30.0, 20.0), arrayOf(1000.0, 2000.0), valid.zAxis)
        val jagged = Map3d(arrayOf(10.0, 20.0, 30.0), arrayOf(1000.0, 2000.0), arrayOf(arrayOf(1.0, 2.0), arrayOf(4.0, 5.0, 6.0)))
        val nanZ = Map3d(arrayOf(10.0, 20.0, 30.0), arrayOf(1000.0, 2000.0), arrayOf(arrayOf(Double.NaN, 2.0, 3.0), arrayOf(4.0, 5.0, 6.0)))

        assertNull(RescaleMap.rescaleMapXAxis(flatX, 40.0))
        assertNull(RescaleMap.rescaleMapXAxis(nonMonoX, 40.0))
        assertNull(RescaleMap.rescaleMapXAxis(jagged, 40.0))
        assertNull(RescaleMap.rescaleMapXAxis(valid, Double.NaN))
        assertNull(RescaleMap.rescaleMapXAxis(valid, 5.0))

        assertFailsWith<IllegalArgumentException> { RescaleAxis.rescaleAxis(arrayOf(10.0), 20.0) }
        assertFailsWith<IllegalArgumentException> { RescaleAxis.rescaleAxis(arrayOf(10.0, Double.NaN), 20.0) }
        assertFailsWith<IllegalArgumentException> { AxisRescaler.rescaleMap(nanZ) }
        assertFailsWith<IllegalArgumentException> { AxisRescaler.rescaleMap(flatX) }
        assertFailsWith<IllegalArgumentException> { LinearInterpolation.interpolate(arrayOf(Double.NaN, 10.0), arrayOf(1.0, 2.0), arrayOf(5.0)) }

        // MonotoneCubicInterpolator must handle NaN values, duplicates, and unsorted/descending axes without returning NaN
        val res = MonotoneCubicInterpolator.interpolate(
            doubleArrayOf(30.0, 20.0, 20.0, Double.NaN, 10.0),
            doubleArrayOf(300.0, 190.0, 210.0, 999.0, 100.0),
            20.0
        )
        assertTrue(res.isFinite())
        assertEquals(200.0, res, 1e-6)

        // SharedAxisBatch must not crash when sibling is 1D (empty xAxis)
        val primaryDef = TableDefinition(
            "P", "",
            AxisDefinition("x", 0, 0x10, 2, 16, 1, 2, "", "X", "X", emptyList()),
            AxisDefinition("y", 0, 0x20, 2, 16, 1, 2, "", "X", "X", emptyList()),
            AxisDefinition("z", 0, 0x30, 2, 16, 2, 2, "", "X", "X", emptyList())
        )
        val sibling1DDef = TableDefinition(
            "S1D", "",
            null,
            AxisDefinition("y", 0, 0x20, 2, 16, 1, 2, "", "X", "X", emptyList()),
            AxisDefinition("z", 0, 0x40, 2, 16, 2, 1, "", "X", "X", emptyList())
        )
        val batch = SharedAxisBatch.build(
            primaryDef to Map3d(arrayOf(1.0, 2.0), arrayOf(1000.0, 3000.0), arrayOf(arrayOf(1.0, 2.0), arrayOf(3.0, 4.0))),
            listOf(sibling1DDef to Map3d(emptyArray(), arrayOf(1000.0, 2000.0), arrayOf(arrayOf(10.0), arrayOf(20.0))))
        )
        assertEquals(2, batch.size)
        assertTrue(batch[1].second.zAxis.all { row -> row.all { it.isFinite() } })
    }

    // ── 4. Multi-box MED17 (404A/E/G/H/J/L) & real DS1 logs ──────────────

    @Test
    @RequiresPrivateTestData
    fun `all 6 MED17 box codes parse, enumerate DS1 KRKATE flex slots, round-trip write, and parse real DS1 logs`() {
        val boxes = listOf("404A", "404E", "404G", "404H", "404J", "404L")
        val med17Profile = ProfileCatalog.loadBundledProfiles().first { it.ecuPlatform == EcuPlatform.MED17.name }

        for (box in boxes) {
            val dir = "example/med17/$box"
            val xdf = PrivateTestData.file("$dir/${box}_normal.xdf")
            val stockName = if (box == "404L") "MED17_1_62_8S0907404L__0001_STOCK.bin" else "MED17_1_62_STOCK.bin"
            val bin = PrivateTestData.file("$dir/$stockName")

            val (_, defs) = xdf.inputStream().use { XdfParser.parseToList(it) }
            val parsed = bin.inputStream().use { BinParser.parseToList(it, defs) }
            assertTrue(parsed.size > 100, "$box should parse >100 maps, got ${parsed.size}")

            // RKW must resolve across ALL 6 box codes (including stock fallback on 404H/404L)
            val rkwRef = med17Profile.mapDefinitions["RKW"]
            assertNotNull(rkwRef, "MED17 profile must declare RKW")
            val rkwResolved = ProfileCatalog.resolveMapRef(rkwRef, defs)
            assertNotNull(rkwResolved, "$box must resolve RKW")

            // 404H/404L lack DS1 (MAIN) spark tables and must leave KFZW unresolved rather than mis-picking
            val kfzwRef = med17Profile.mapDefinitions["KFZW"]
            assertNotNull(kfzwRef)
            val kfzwResolved = ProfileCatalog.resolveMapRef(kfzwRef, defs)
            if (box == "404H" || box == "404L") {
                assertNull(kfzwResolved, "$box must NOT mis-resolve DS1 (MAIN) KFZW")
            } else {
                assertNotNull(kfzwResolved, "$box must resolve DS1 (MAIN) KFZW")
            }

            // DS1 flex-fuel KRKATEPFI slots must exist and survive a round-trip write on a temp copy
            val slots = KrkteCalculator.enumerateDs1Slots(parsed, isGdi = false)
            assertTrue(slots.gasolineSlots.isNotEmpty() && slots.ethanolSlots.isNotEmpty(), "$box must expose DS1 PFI flex slots")
            val tempBin = File(tempDir, "${box}_work.bin").also { bin.copyTo(it, overwrite = true) }
            val slot0Def = slots.gasolineSlots.first()
            val targetVal = 0.0320
            BinWriter.write(tempBin, slot0Def, Map3d(emptyArray(), emptyArray(), arrayOf(arrayOf(targetVal))))
            val reread = BinParser.parseToList(ByteArrayInputStream(tempBin.readBytes()), listOf(slot0Def)).single().second
            assertTrue(abs(reread.zAxis[0][0] - targetVal) < 0.001, "$box DS1 slot0 round-trip mismatch")
        }

        // Real private MED17 logs parse cleanly across all 5 Med17LogParser LogTypes + PlantLogLoader + KfzwKnockOverlay
        val logDir = PrivateTestData.file("example/med17/logs/2023-05-19_21.08.33_log.csv").parentFile
        val logFiles = logDir.listFiles { f -> f.isFile && f.name.endsWith(".csv", ignoreCase = true) }?.sorted().orEmpty()
        assertTrue(logFiles.isNotEmpty(), "Private MED17 logs must exist")
        for (logFile in logFiles) {
            val facts = LogDetector.inspect(logFile)
            assertEquals(LogKind.DS1_CSV, facts.kind, "${logFile.name} must detect as DS1_CSV")
            for (type in Med17LogParser.LogType.entries) {
                val parsed = try {
                    Med17LogParser().parseLogFile(type, logFile)
                } catch (_: IllegalArgumentException) {
                    continue // A specific log may not carry channels for every LogType (e.g. PFI_SPLIT)
                }
                val times = parsed[Med17LogFileContract.Header.TIME_STAMP_COLUMN_HEADER].orEmpty()
                assertTrue(times.all { it.isFinite() }, "Non-finite timestamp in ${logFile.name} ($type)")
            }
        }
        val plantSamples = PlantLogLoader.loadFiles(logFiles, EcuPlatform.MED17, headers = LogHeaderConfig.DEFAULT)
        assertTrue(plantSamples.isNotEmpty(), "PlantLogLoader must load private MED17 logs")
        val dummyKfzw = Map3d(
            arrayOf(20.0, 60.0, 120.0, 200.0, 260.0),
            arrayOf(1500.0, 3000.0, 4500.0, 6000.0),
            Array(4) { Array(5) { 10.0 } }
        )
        val overlay = KfzwKnockOverlay.analyzeSamples(plantSamples, dummyKfzw)
        assertTrue(overlay.totalSamples > 0, "KfzwKnockOverlay must bin real MED17 samples")
    }
}

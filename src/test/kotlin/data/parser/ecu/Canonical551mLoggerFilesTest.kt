package data.parser.ecu

import data.contract.LogHeaderConfig
import data.contract.Me7LogFileContract
import data.contract.Me7LogFileContract.Header
import data.model.EcuPlatform
import data.parser.me7log.AlphaNLogParser
import data.parser.me7log.Me7LogParser
import data.parser.me7log.WdkugdnLogParser
import domain.model.me7.Hack5120Mode
import domain.model.simulator.plant.PlantLogLoader
import java.io.File
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.junit.jupiter.api.io.TempDir

/**
 * The ME7Logger files that go with `binaries/me7/8D0907551M-0002-5120-16bit-kfzw.{bin,xdf}`: the `.ecu` defines the
 * channels, the `.cfg` picks the ones to log. A log made with them must give every ME7 tool the columns it reads.
 */
class Canonical551mLoggerFilesTest {

    private val base = "binaries/me7/8D0907551M-0002-5120-16bit-kfzw"
    private val ecu by lazy { EcuFileParser.parse(text("$base.ecu")) }
    private val cfg by lazy { CfgFileParser.parse(text("$base.cfg")) }
    private val logged by lazy { cfg.variables.map { it.name } }

    /** ME7Logger reads and writes Latin-1. */
    private fun text(path: String): String {
        val file = File(path)
        assertTrue(file.isFile, "Missing canonical ME7Logger file: $path")
        return file.readText(Charsets.ISO_8859_1)
    }

    @Test
    fun `the cfg logs channels of the ecu file beside it, and the ecu file identifies the BIN`() {
        assertEquals("8D0907551M-0002-5120-16bit-kfzw.ecu", cfg.ecuFilename)
        assertEquals(20, cfg.samplesPerSecond)
        assertEquals(emptyList(), logged.filter { it !in ecu.entries }, "logged but not defined")
        assertEquals(logged.distinct(), logged, "logged twice")

        // ME7Logger refuses to log when these differ from what the ECU answers.
        val bin = File("$base.bin").readBytes().toString(Charsets.ISO_8859_1)
        for (id in listOf(ecu.hwNumber, ecu.swNumber, ecu.partNumber.trim(), ecu.engineId.trim())) {
            assertTrue(id.isNotEmpty() && id in bin, "'$id' is not in the BIN")
        }
    }

    @Test
    fun `every column MxT reads from an ME7 log is logged, but for the two this ECU does not have`() {
        val notInThisEcu = setOf(Header.WIDE_BAND_O2_HEADER, Header.REQUESTED_PRESSURE_MAX_HEADER)
        val writtenByTheLogger = setOf(Header.START_TIME_HEADER, Header.TIME_STAMP_COLUMN_HEADER)
        val contract = (Header.entries - notInThisEcu - writtenByTheLogger).map { it.defaultHeader } + Me7LogFileContract.SETPOINT_WORD_LABEL
        assertEquals(emptyList(), contract.filter { it !in logged }, "read by the calibration tools")
        assertTrue("wnwsrm_w" in logged, "WDKUGDN needs the cam angle KFURL and KFPRG are read at")

        // Read by name, outside the contract: the simulator, Intake Temp, Limits & MAP, FKKVS and the knock overlay.
        val byName = listOf("wped_w", "vfil_w", "tmot", "wub", "frm_w", "tabgm_w", "zwout", "fnwue", "mifa_w") + (0..5).map { "dwkrz_$it" }
        assertEquals(emptyList(), byName.filter { it !in logged }, "read by name")
    }

    @Test
    fun `the logged channels fit ME7Logger's limits`() {
        val channels = logged.map { ecu.entries.getValue(it) }
        assertTrue(channels.size <= 254, "${channels.size} channels")
        assertTrue(channels.sumOf { it.size } <= 254, "${channels.sumOf { it.size }} bytes")
        assertTrue(channels.distinctBy { it.address to it.size }.size <= 127, "memory locations")
    }

    /**
     * Address, bytes, bit mask, sign and scale of each logged channel, from this software's DAMOS. The scale is the
     * range of the DAMOS conversion over the steps of the word: wnwsrm_w runs from 0 to 127.998 °KW in 65535 steps.
     * mbar is twice that, for the 5120-hack halves what the ECU stores; g/s is kg/h over 3.6.
     */
    @Test
    fun `addresses and scales are those of the 551M, with pressures doubled for the 5120-hack`() {
        val expected = """
            nmot     00F878 1 0000 0 40          0
            wdkba    380B13 1 0000 0 0.392157    0
            wped_w   381FA4 2 0000 0 0.0015259   0
            gangi    380AF8 1 0000 0 1           0
            vfil_w   380E40 2 0000 0 0.0078125   0
            tmot     380BCC 1 0000 0 0.75        48
            wub      3809C1 1 0000 0 0.0704      0
            mshfm_w  00F97C 2 0000 0 0.0277778   0
            msdk_w   3821B2 2 0000 0 0.0277778   0
            uhfm_w   38110A 2 0000 0 0.00488281  0
            rl_w     00F990 2 0000 0 0.0234375   0
            rl       00F98B 1 0000 0 0.75        0
            rlsol_w  3822D8 2 0000 0 0.0234375   0
            tans     380BBF 1 0000 0 0.75        48
            wnwsrm_w 38217E 2 0000 0 0.00195313  0
            fnwue    380B45 1 0000 0 0.00390625  0
            pus_w    382206 2 0000 0 0.078125    0
            pvdks_w  38221A 2 0000 0 0.078125    0
            plsol_w  382284 2 0000 0 0.078125    0
            plsolr_w 382758 2 0000 0 0.078125    0
            pssol_w  38228A 2 0000 0 0.078125    0
            ldtvm    380C76 1 0000 0 0.390625    0
            ti_b1    38238E 2 0000 0 0.00266667  0
            fr_w     382E3A 2 0000 0 0.0000305176 0
            frm_w    382E34 2 0000 0 0.0000305176 0
            fra_w    3823E2 2 0000 0 0.0000305176 0
            lamsbg_w 3823C4 2 0000 0 0.000244141 0
            rk_w     382366 2 0000 0 0.046875    0
            rka_w    3823E6 2 0000 1 0.046875    0
            rkukg_w  382462 2 0000 1 0.046875    0
            tabgm_w  381CE8 2 0000 0 0.0195313   50
            B_lr     00FDB6 2 1000 0 1           0
            B_te     00FDB0 2 0008 0 1           0
            B_vl     00FDA2 2 2000 0 1           0
            B_kh     00FD86 2 2000 0 1           0
            B_sa     00FDA4 2 8000 0 1           0
            zwout    00F9FC 1 0000 1 0.75        0
            dwkrz_0  380C2B 1 0000 1 0.75        0
            dwkrz_1  380C2C 1 0000 1 0.75        0
            dwkrz_2  380C2D 1 0000 1 0.75        0
            dwkrz_3  380C2E 1 0000 1 0.75        0
            dwkrz_4  380C2F 1 0000 1 0.75        0
            dwkrz_5  380C30 1 0000 1 0.75        0
            mifa_w   38290A 2 0000 0 0.00152588  0
        """.trimIndent().lines().map { it.trim().split(Regex(" +")) }
        assertEquals(logged.sorted(), expected.map { it[0] }.sorted(), "every logged channel is checked here")
        for ((name, address, size, mask, signed, factor, offset) in expected.map(::Row)) {
            val entry = ecu.entries.getValue(name)
            assertEquals(address.toLong(16), entry.address, "$name address")
            assertEquals(size.toInt(), entry.size, "$name size")
            assertEquals(mask.toInt(16), entry.bitmask, "$name bit mask")
            assertEquals(signed.toInt(), entry.signed, "$name sign")
            assertEquals(0, entry.inverse, "$name conversion")
            assertEquals(1.0, entry.factor / factor.toDouble(), 1e-5, "$name factor")
            assertEquals(offset.toDouble(), entry.offset, "$name offset")
        }
    }

    private class Row(private val c: List<String>) {
        operator fun component1() = c[0]
        operator fun component2() = c[1]
        operator fun component3() = c[2]
        operator fun component4() = c[3]
        operator fun component5() = c[4]
        operator fun component6() = c[5]
        operator fun component7() = c[6]
    }

    /**
     * dwkrz_n is indexed by the software's cylinder counter, which counts firings: 1-4-3-6-2-5 on the 2.7T. The BIN says
     * so itself: SENZZYL0 to SENZZYL5 (0x19436) are the knock sensors by that counter, one per bank, and alternate.
     */
    @Test
    fun `knock channels are named after the cylinders in firing order`() {
        val senzzyl = File("$base.bin").readBytes().copyOfRange(0x19436, 0x19436 + 6).map { it.toInt() }
        val cylinders = (0..5).map { ecu.entries.getValue("dwkrz_$it").alias.removePrefix("IgnitionRetardCyl").toInt() }
        assertEquals(listOf(1, 4, 3, 6, 2, 5), cylinders)
        assertEquals(senzzyl, cylinders.map { if (it <= 3) 0 else 1 }, "cylinders 1 to 3 are bank 1")
        assertEquals(cylinders, (0..5).map { ecu.entries.getValue("rkrn_w_$it").alias.removePrefix("KnockVoltageCyl").toInt() })
    }

    @Test
    fun `a log made with them is read by every ME7 tool, at real pressures`(@TempDir dir: Path) {
        // A wide open pull at 980 mbar ambient, as the car reports it. What is not named here logs 0.
        val values = mapOf(
            "wdkba" to "99.6", "wped_w" to "100", "gangi" to "3", "vfil_w" to "95", "tmot" to "88.5", "wub" to "13.8",
            "mshfm_w" to "210", "msdk_w" to "205", "uhfm_w" to "3.9", "rl_w" to "185.2", "rl" to "185.25", "rlsol_w" to "190.1",
            "tans" to "24", "wnwsrm_w" to "21.5", "fnwue" to "1", "pus_w" to "980", "pvdks_w" to "2150", "plsol_w" to "2200",
            "plsolr_w" to "1220", "pssol_w" to "2180", "ldtvm" to "62.5", "ti_b1" to "11.4", "fr_w" to "1", "frm_w" to "1",
            "fra_w" to "1.01", "lamsbg_w" to "0.82", "rk_w" to "225", "zwout" to "12", "dwkrz_3" to "-1.5",
        )
        val log = dir.resolve("551m.csv").toFile()
        log.writeText(
            "Logfile created by ME7-Logger v1.20\n\nUsed EcuDefinition file: ${cfg.ecuFilename}\n\nLog started at:  25.05.2022 14:24:49.671\n\n" +
                (listOf("TimeStamp") + logged).joinToString(", ") + "\n" +
                (listOf("sec.ms") + logged.map { ecu.entries.getValue(it).unit }).joinToString(", ") + "\n" +
                (listOf("TIME") + logged.map { ecu.entries.getValue(it).alias }).joinToString(",") { "\"$it\"" } + "\n" +
                (0 until 20).joinToString("\n") { i ->
                    (listOf("%.3f".format(java.util.Locale.ROOT, i * 0.05)) + logged.map { if (it == "nmot") "${3000 + 40 * i}" else values[it] ?: "0" }).joinToString(", ")
                } + "\n",
            Charsets.ISO_8859_1,
        )

        for (type in Me7LogParser.LogType.entries) {
            val parser = Me7LogParser()
            val rows = parser.parseLogFile(type, log)
            assertEquals(emptyMap(), parser.filesWithoutColumns, "$type")
            assertEquals(20, rows.getValue(Header.TIME_STAMP_COLUMN_HEADER).size, "$type rows")
        }

        val cam = WdkugdnLogParser.parse(listOf(log))
        assertNull(cam.refusal)
        assertEquals(emptyList(), cam.excluded)
        assertEquals(21.5, cam.logs.single().samples.first().cam)
        assertEquals(20, AlphaNLogParser.parseLogFile(log)[Header.THROTTLE_MODEL_AIRFLOW_HEADER]?.size, "Alpha-N rows")

        assertNull(Hack5120Mode.detectHintFromBaro(listOf(980.0)), "not taken for a log at half pressure")
        val sample = PlantLogLoader.loadFiles(listOf(log), EcuPlatform.ME7, hack5120Fallback = true, headers = LogHeaderConfig.DEFAULT).first()
        assertEquals(listOf(980.0, 2150.0, 2180.0), listOf(sample.baroMbar, sample.actualMapMbar, sample.requestedMapMbar))
        assertEquals(1.5, sample.maxKnockRetardDeg)
        assertNotNull(sample.camFactor)
    }
}

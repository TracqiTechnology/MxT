package domain.model.simulator.plant

import data.adapter.ParserLogSessionRepository
import data.contract.LogHeaderConfig
import data.logs.LogChannelCheck
import data.logs.LogKind
import data.model.EcuPlatform
import domain.port.DefaultDispatcherProvider
import ecu.api.EcuLogAdapter.LogConsumer
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PlantLogHeaderConfigTest {
    @TempDir lateinit var dir: File

    private val names = mapOf(
        "RPM_COLUMN_HEADER" to "  EngineSpeed  ",
        "THROTTLE_PLATE_ANGLE_HEADER" to "PlateAngle",
        "INTAKE_TEMPERATURE_HEADER" to "ChargeTemp",
    )
    private val headers = LogHeaderConfig.fromMaps(names, names)

    @Test
    fun `ME7 reads only the names configured in Setup`() {
        val log = csv("TIME,EngineSpeed,PlateAngle,ChargeTemp,rl_w,dwkrz_1\n0.10,2800,87,13,115,-2")
        assertSample(read(log).single())
    }

    @Test
    fun `DS1 reads only the names configured in Setup`() {
        val log = csv("DS1 firmware\nTime(s),Speed(EngineSpeed)(rpm),Throttle(PlateAngle)(%),Temperature(ChargeTemp)(C),rl_w,wkrv_1\n0.10,2800,87,13,115,2")
        assertSample(read(log).single())
    }

    @Test
    fun `ME7 prefers configured names when default columns also exist`() {
        val log = csv("TIME,nmot,wdkba,tans,EngineSpeed,PlateAngle,ChargeTemp,rl_w,dwkrz_1\n0.10,2200,60,33,2800,87,13,115,-2")
        assertSample(read(log).single())
    }

    @Test
    fun `DS1 prefers configured names when default columns also exist`() {
        val log = csv("DS1 firmware\nTime(s),nmot_w,wdkba,tans,EngineSpeed,PlateAngle,ChargeTemp,rl_w,wkrv_1\n0.10,2200,60,33,2800,87,13,115,2")
        assertSample(read(log).single())
    }

    @Test
    fun `ME7 reads the first data row below the units and converts configured airflow`() {
        val config = LogHeaderConfig.fromMaps(names + mapOf(
            "MAF_GRAMS_PER_SECOND_HEADER" to "AirMass",
            "TIME_STAMP_COLUMN_HEADER" to "Elapsed",
            "ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER" to "UpstreamPressure",
        ))
        val log = csv("""
            TIME,Elapsed,EngineSpeed,PlateAngle,ChargeTemp,AirMass,UpstreamPressure,ps_w
            sec.ms,sec.ms,rpm,%,C,kg/h,hPa,hPa
            0.00,0.25,2800,87,13,360,1370,1340
        """.trimIndent())
        val sample = read(log, config).single()
        assertEquals(0.25, sample.timeSec)
        assertEquals(2800.0, sample.rpm)
        assertEquals(100.0, sample.mafFlowGs)
        assertEquals(100.0, sample.observed.airflowGs)
        assertEquals(1370.0, sample.observed.prePressureMbar)
        assertEquals(1340.0, sample.manifoldMbar)
    }

    @Test
    fun `DS1 detects milliseconds with configured speed and timestamp columns`() {
        val config = LogHeaderConfig.fromMaps(med17Overrides = names + ("TIME_STAMP_COLUMN_HEADER" to "Elapsed"))
        val log = csv("""
            DS1 firmware
            Time,Elapsed,EngineSpeed,PlateAngle,ChargeTemp,pvdg1_w
            0,100,2800,87,13,1240
            1,200,2900,87,13,1240
            2,300,3000,87,13,1240
            3,400,3100,87,13,1240
            4,500,3200,87,13,1240
            5,600,3300,87,13,1240
        """.trimIndent())
        val samples = read(log, config)
        assertEquals(6, samples.size)
        assertEquals(0.1, samples.first().timeSec, 1e-9)
        assertEquals(0.6, samples.last().timeSec, 1e-9)
        assertEquals(3300.0, samples.last().rpm)
    }

    @Test
    fun `Intake Temp reads the MED17 family export with a configured pressure signal`() {
        val config = LogHeaderConfig.fromMaps(med17Overrides = names + ("PRE_THROTTLE_PRESSURE_HEADER" to "BoostActual"))
        val log = csv("; MxT Logger Export\nTIME,EngineSpeed,PlateAngle,ChargeTemp,BoostActual,rl_w,wkrv_1\n0.10,2800,87,13,1240,115,2")
        val sample = read(log, config, EcuPlatform.MED17).single()
        assertSample(sample)
        assertEquals(1240.0, sample.observed.prePressureMbar)
    }

    @Test
    fun `DS1 configured secondary pressure and trim names beat preferred defaults`() {
        val config = LogHeaderConfig.fromMaps(med17Overrides = mapOf(
            "ABSOLUTE_BOOST_PRESSURE_ACTUAL_HEADER" to "Manifold",
            "STFT_COLUMN_HEADER" to "Correction",
            "WASTEGATE_DUTY_CYCLE_HEADER" to "  LDRDuty ",
        ))
        val log = csv("""
            DS1 firmware
            Time(s),nmot_w,pvdg1_w,psrg_w,Manifold,frm_w,fr_w,Correction,ldtvm_w,tvldste_w,LDRDuty
            0.1,2800,1320,1250,1280,0.93,0.94,1.05,42,43,65
        """.trimIndent())
        val sample = read(log, config).single()
        assertEquals(1280.0, sample.actualMapMbar)
        assertEquals(1320.0, sample.observed.prePressureMbar)
        assertEquals(1280.0, sample.observed.manifoldMbar)
        assertEquals(1.05, sample.stftFactor)
        assertEquals(65.0, sample.wgdcPct)
    }

    @Test
    fun `DS1 renamed row channels clear on unreadable cells and flags are sampled`() {
        val config = LogHeaderConfig.fromMaps(med17Overrides = mapOf(
            "MAP_SWITCH_HEADER" to "Slot",
            "LAMBDA_CONTROL_ACTIVE_HEADER" to "LambdaControl",
        ))
        val log = csv("""
            DS1 firmware
            Time(s),nmot_w,Slot,LambdaControl
            0.1,2800,2,0
            0.2,2900,,1
            0.3,3000,invalid,
            0.4,3100,3,1
        """.trimIndent())
        val samples = read(log, config)
        assertEquals(listOf(2, 2, -1, 3), samples.map { it.mapSwitch })
        assertEquals(listOf(false, true, true, true), samples.map { it.closedLoopActive })
    }

    @Test
    fun `ME7 log check and plant reader use the same names`() {
        assertLogCheck(LogKind.ME7LOGGER_CSV, "dwkrz_1")
    }

    @Test
    fun `DS1 log check and plant reader use the same names`() {
        assertLogCheck(LogKind.DS1_CSV, "wkrv_1")
    }

    private fun assertLogCheck(kind: LogKind, knock: String) {
        val otherSignals = listOf("Time", "PlateAngle", "ChargeTemp", "rl_w", knock)
        for (consumer in listOf(LogConsumer.INTAKE_TEMP, LogConsumer.KFZW_KNOCK)) {
            assertEquals(emptyList(), LogChannelCheck.missingChannels(headers, consumer, kind, otherSignals + "EngineSpeed"), consumer.name)
            assertEquals(listOf("EngineSpeed"), LogChannelCheck.missingChannels(headers, consumer, kind, otherSignals), consumer.name)
        }
    }

    private fun assertSample(sample: EngineLogSample) {
        assertEquals(0.10, sample.timeSec)
        assertEquals(2800.0, sample.rpm)
        assertEquals(87.0, sample.throttlePct)
        assertEquals(87.0, sample.observed.platePct)
        assertEquals(13.0, sample.iatC)
        assertTrue(sample.iatLogged)
        assertEquals(115.0, sample.actualLoadPct)
        assertEquals(2.0, sample.maxKnockRetardDeg)
    }

    private fun csv(content: String) = File(dir, "log.csv").apply { writeText(content + "\n") }

    // The production repository reads through IntakeTempLogs into PlantLogLoader on both revisions.
    private fun read(log: File, config: LogHeaderConfig = headers, family: EcuPlatform = EcuPlatform.ME7): List<EngineLogSample> = runBlocking {
        ParserLogSessionRepository(DefaultDispatcherProvider, { config }).use { repo ->
            repo.loadIntakeTempRows(listOf(log), family) { false }.map { it.sample }
        }
    }
}

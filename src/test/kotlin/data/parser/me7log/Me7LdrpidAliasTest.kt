package data.parser.me7log

import data.contract.LogHeaderConfig
import data.contract.Me7LogFileContract.Header as H
import data.model.EcuPlatform
import ecu.registry.EcuModules
import java.io.File
import org.junit.jupiter.api.io.TempDir
import kotlin.test.Test
import kotlin.test.assertEquals

class Me7LdrpidAliasTest {
    // The alias row tests pin binding that a first row of names starting with TIME must not cut short.
    @TempDir
    lateinit var directory: File

    @Test
    fun `Boost Control reads the Setup intake temperature from the ME7Logger alias row`() {
        val log = directory.resolve("boost.csv").apply {
            writeText(
                """
                Logfile created by ME7-Logger
                TimeStamp,nmot,wdkba,ldtvm,pus_w,pvdks_w,gangi,tans
                sec.ms,rpm,%,%,hPa,hPa,,C
                "TIME","EngineSpeed","Throttle","Wastegate","Ambient","Boost","Gear","ChargeAlias"
                0.25,2800,87,62,1010,1530,3,13
                """.trimIndent()
            )
        }
        val values = readBoostControl(log, mapOf(H.INTAKE_TEMPERATURE_HEADER to "ChargeAlias"))

        assertEquals(listOf(0.25), values[H.TIME_STAMP_COLUMN_HEADER])
        assertEquals(listOf(2800.0), values[H.RPM_COLUMN_HEADER])
        assertEquals(listOf(13.0), values[H.INTAKE_TEMPERATURE_HEADER])
    }

    @Test
    fun `Boost Control reads the first sample after a TIME header without aliases`() {
        val log = directory.resolve("boost-no-alias.csv").apply {
            writeText(
                """
                Logfile created by ME7-Logger
                TimeElapsed;nmot;wdkba;ldtvm;pus_w;pvdks_w;gangi;tans
                sec.ms;rpm;%;%;hPa;hPa;;C
                0,25;2800;87;62;1010;1530;3;13
                0,50;2900;88;64;1010;1560;3;14
                """.trimIndent()
            )
        }
        val values = readBoostControl(log, emptyMap())

        assertEquals(listOf(0.25, 0.50), values[H.TIME_STAMP_COLUMN_HEADER])
        assertEquals(listOf(2800.0, 2900.0), values[H.RPM_COLUMN_HEADER])
        assertEquals(listOf(13.0, 14.0), values[H.INTAKE_TEMPERATURE_HEADER])
    }

    @Test
    fun `all ME7 log types bind Setup names from the alias row`() {
        val log = directory.resolve("throttle-alias.csv").apply {
            writeText(
                """
                Logfile created by ME7-Logger
                TimeStamp,nmot,Throttle,wdkba,ldtvm,pus_w,pvdks_w,gangi,fr_w,fra_w,uhfm_w,mshfm_w,B_lr,lamsbg_w,ti_b1,rl_w,pssol_w,rlsol_w
                sec.ms,rpm,%,%,%,hPa,hPa,,ratio,ratio,V,g/s,,lambda,ms,%,hPa,%
                "TIME","RPM","ThrottlePedal","Throttle","Wastegate","Ambient","Boost","Gear","STFT","LTFT","MAFVolts","MAFFlow","LambdaControl","TargetLambda","Pulse","Load","TargetPressure","TargetLoad"
                0.25,2800,100,87,62,1010,1530,3,1.05,1.02,2,100,1,1,2,75,1600,90
                """.trimIndent()
            )
        }
        val parser = Me7LogParser(mapOf(H.THROTTLE_PLATE_ANGLE_HEADER to "Throttle"))
        val throttleByType = Me7LogParser.LogType.entries.associateWith { type ->
            parser.parseLogFile(type, log)[H.THROTTLE_PLATE_ANGLE_HEADER]
        }

        assertEquals(Me7LogParser.LogType.entries.associateWith { listOf(87.0) }, throttleByType)
    }

    private fun readBoostControl(log: File, overrides: Map<H, String>): Map<H, List<Double>> =
        EcuModules.forPlatform(EcuPlatform.ME7).logs.parseLdrpidLogs(
            files = listOf(log),
            label = log.name,
            emptyMessage = null,
            kfldimxXSlope = null,
            carIs5120 = false,
            onProgress = { _, _ -> },
            headers = LogHeaderConfig(me7 = LogHeaderConfig.DEFAULT.me7 + overrides),
        ).me7FormatValues
}

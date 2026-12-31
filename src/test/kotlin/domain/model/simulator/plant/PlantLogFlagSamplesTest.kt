package domain.model.simulator.plant

import data.contract.LogHeaderConfig
import data.model.EcuPlatform
import domain.model.kfzw.Med17StockIgnition
import domain.model.kfzw.StockIgnitionMaps
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals

class PlantLogFlagSamplesTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `Knock reports valve lift missing for an unmasked MED17 log`() {
        val samples = med17Samples("4", "12")
        assertEquals(listOf(2500.0, 2600.0), samples.map { it.rpm })
        val knock = Med17StockIgnition.knock(StockIgnitionMaps(emptyList()), samples)
        assertEquals(listOf("valve lift"), knock.missingShares)
        assertEquals(listOf(-1, -1), samples.map { it.valveLiftState })
    }

    @Test
    fun `Knock keeps a logged zero and a single nonzero valve lift value`() {
        val samples = med17Samples("0", "16")
        assertEquals(listOf(0, 16), samples.map { it.valveLiftState })
        assertEquals(emptyList(), Med17StockIgnition.knock(StockIgnitionMaps(emptyList()), samples).missingShares)
    }

    @Test
    fun `a whole byte B_lr is unknown across its file including a second value on a dropped row`() {
        val wholeByte = me7Log("whole-byte", """
            0.00,2500,95,4,0
            0.05,2600,95,0,16
            0.10,,95,12,16
        """)
        val masked = me7Log("masked", """
            0.00,2700,95,0,0
            0.05,2800,95,8,16
        """)

        val samples = PlantLogLoader.loadFiles(listOf(wholeByte, masked), EcuPlatform.ME7, headers = LogHeaderConfig.DEFAULT)

        assertEquals(listOf(2500.0, 2600.0, 2700.0, 2800.0), samples.map { it.rpm })
        assertEquals(listOf(null, null, false, true), samples.map { it.closedLoopActive })
        assertEquals(listOf(false, true, false, true), samples.map { it.knockFallback })
    }

    @Test
    fun `a whole byte B_kfzk is unknown across its file`() {
        val log = me7Log("whole-byte", """
            0.00,2500,95,4,8
            0.05,2600,95,0,12
        """)

        val samples = PlantLogLoader.loadFiles(listOf(log), EcuPlatform.ME7, headers = LogHeaderConfig.DEFAULT)

        assertEquals(listOf(2500.0, 2600.0), samples.map { it.rpm })
        assertEquals(listOf(null, null), samples.map { it.knockFallback })
        assertEquals(listOf(true, false), samples.map { it.closedLoopActive })
    }

    @Test
    fun `the ME7 reader preserves zero and a single nonzero value for each flag`() {
        val log = me7Log("masked", """
            sec.ms,rpm,%,,
            TIME,Engine speed,Throttle,32,64
            0.00,2500,95,0,16
            0.05,2600,95,4,0
        """)

        val samples = PlantLogLoader.loadFiles(listOf(log), EcuPlatform.ME7, headers = LogHeaderConfig.DEFAULT)

        assertEquals(listOf(false, true), samples.map { it.closedLoopActive })
        assertEquals(listOf(true, false), samples.map { it.knockFallback })
    }

    @Test
    fun `the ME7 reader detects whole byte B_lr when the second nonzero is on a row with blank timestamp`() {
        val log = me7Log("blank-ts-whole", """
            sec.ms,rpm,%,,
            TIME,Engine speed,Throttle,32,64
            0.00,2500,95,4,0
            ,2600,95,12,16
            0.10,2700,95,0,16
        """)

        val samples = PlantLogLoader.loadFiles(listOf(log), EcuPlatform.ME7, headers = LogHeaderConfig.DEFAULT)

        assertEquals(listOf(2500.0, 2700.0), samples.map { it.rpm })
        assertEquals(listOf(null, null), samples.map { it.closedLoopActive })
        assertEquals(listOf(false, true), samples.map { it.knockFallback })
    }

    @Test
    fun `the ME7 reader treats a single nonzero flag value below half as true`() {
        val log = me7Log("small-nonzero", """
            0.00,2500,95,0,0.25
            0.05,2600,95,0.25,0
        """)

        val samples = PlantLogLoader.loadFiles(listOf(log), EcuPlatform.ME7, headers = LogHeaderConfig.DEFAULT)

        assertEquals(listOf(false, true), samples.map { it.closedLoopActive })
        assertEquals(listOf(true, false), samples.map { it.knockFallback })
    }

    private fun med17Samples(firstLift: String, secondLift: String): List<EngineLogSample> {
        val log = directory.resolve("knock.csv").apply {
            writeText("""
                DS1 firmware:test,MED17
                Time(s),nmot_w,wdkba,rl_w,wkrv,fwnwe,fwnwa,flb_w,Ign_bVlvLExNxtIAs
                0.00,2500,95,120,-2,0,1,0,$firstLift
                0.05,2600,95,130,-3,0,1,0,$secondLift
            """.trimIndent())
        }
        return PlantLogLoader.loadFiles(listOf(log), EcuPlatform.MED17, headers = LogHeaderConfig.DEFAULT)
    }

    private fun me7Log(name: String, rows: String): File = directory.resolve("$name.csv").apply {
        writeText("TimeStamp,nmot,wdkba,B_lr,B_kfzk\n" + rows.trimIndent())
    }
}

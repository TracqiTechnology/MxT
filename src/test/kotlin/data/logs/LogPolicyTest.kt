package data.logs

import data.model.EcuPlatform
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class LogPolicyTest {
    @TempDir
    lateinit var dir: File

    private fun ds1(): LogFacts {
        val f = File(dir, "2025-01-21_16.24.32_log.csv")
        f.writeText("DS1 firmware:1.0,TESTVIN0000000001,VAG MED17_1_62,Modified,Last flash:/sd/a.bin\nTime(s),x(-)\n1,2\n")
        return LogDetector.inspect(f)
    }

    private val me7 get() = LogDetector.inspect(File("example/me7/logs/me7/me7logger.csv"))
    private val wideband get() = LogDetector.inspect(File("example/me7/logs/ziet/zeitronix.csv"))

    @Test
    fun `a DS1 log is refused by ME7, MED9 and Motronic cars with what it is and what they read`() {
        for (family in listOf(EcuPlatform.ME7, EcuPlatform.MED9, EcuPlatform.MOTRONIC)) {
            val verdict = LogPolicy.judge("run.csv", ds1(), family)
            val refused = assertIs<LogPolicy.Verdict.Refused>(verdict, family.name)
            assertTrue("Dyno Spectrum DS1" in refused.text, refused.text)
            assertTrue("run.csv" in refused.text, refused.text)
            assertTrue("This car is ${family.shortName}" in refused.text, refused.text)
            assertTrue("ME7Logger CSV" in refused.text, refused.text)
        }
    }

    @Test
    fun `ME7Logger and wideband logs are refused by a MED17 car`() {
        val r1 = assertIs<LogPolicy.Verdict.Refused>(LogPolicy.judge("a.csv", me7, EcuPlatform.MED17))
        assertTrue("ME7Logger CSV" in r1.text && "reads Dyno Spectrum DS1" in r1.text, r1.text)
        assertIs<LogPolicy.Verdict.Refused>(LogPolicy.judge("z.csv", wideband, EcuPlatform.MED17))
    }

    @Test
    fun `ME7Logger CSV is accepted by ME7, MED9 and Motronic cars, DS1 by MED17`() {
        for (family in listOf(EcuPlatform.ME7, EcuPlatform.MED9, EcuPlatform.MOTRONIC)) {
            assertEquals(LogPolicy.Verdict.Accepted, LogPolicy.judge("a.csv", me7, family), family.name)
        }
        assertEquals(LogPolicy.Verdict.Accepted, LogPolicy.judge("d.csv", ds1(), EcuPlatform.MED17))
    }

    @Test
    fun `a wideband log is accepted by the cars that have Open Loop, not by MED17`() {
        for (family in listOf(EcuPlatform.ME7, EcuPlatform.MED9, EcuPlatform.MOTRONIC)) {
            assertEquals(LogPolicy.Verdict.Accepted, LogPolicy.judge("z.csv", wideband, family), family.name)
        }
        assertIs<LogPolicy.Verdict.Refused>(LogPolicy.judge("z.csv", wideband, EcuPlatform.MED17))
    }

    @Test
    fun `an unrecognised file is refused with its reason`() {
        val empty = File(dir, "empty.csv").apply { writeText("") }
        val r = assertIs<LogPolicy.Verdict.Refused>(LogPolicy.judge("empty.csv", LogDetector.inspect(empty), EcuPlatform.ME7))
        assertTrue("isn't a log MxT reads" in r.text && "empty" in r.text, r.text)
    }
}

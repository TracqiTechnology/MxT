package domain.model.ldrpid

import data.adapter.ParserLogSessionRepository
import data.model.EcuPlatform
import di.FakeProjectWorkspaceRepository
import di.TestDispatcherProvider
import domain.port.LogSessionRepository
import domain.session.RememberingLogReader
import ecu.api.EcuLogAdapter
import ecu.api.EcuModule
import ecu.registry.EcuModules
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@OptIn(ExperimentalCoroutinesApi::class)
class LdrpidLogConsistencyMinThrottleTest {

    @Test
    fun `RememberingLogReader reparses MED17 logs when minThrottleAngle changes and consistency warning follows it`(
        @TempDir dir: File
    ) = runTest {
        fun ds1Log(name: String, throttle: Double, boostHpa: Int) = File(dir, name).apply {
            writeText(buildString {
                appendLine("DS1 firmware:test,MED17")
                appendLine(
                    "Time(s),Engine speed(nmot_w) (1/min),Throttle(wdkba) (%),Baro(pu_w) (hPa),WGDC(tvldste_w) (%)," +
                        "Manifold abs press(psrg_w) (hPa),Requested pressure(pvds_w) (hPa)"
                )
                repeat(10) { i ->
                    appendLine("${i * 0.05},4000,$throttle,1000,60,$boostHpa,$boostHpa")
                }
            })
        }
        // Two logs from very different boost levels (300 vs 1200 mbar over ambient) whose rows sit at 70 deg throttle.
        val low = ds1Log("low.csv", throttle = 70.0, boostHpa = 1300)
        val high = ds1Log("high.csv", throttle = 70.0, boostHpa = 2200)
        val files = listOf(low, high)
        val med17 = EcuModules.forPlatform(EcuPlatform.MED17)
        val workspace = FakeProjectWorkspaceRepository()
        val realRepo = ParserLogSessionRepository(TestDispatcherProvider(UnconfinedTestDispatcher()))
        var parseCount = 0
        val countingRepo = object : LogSessionRepository by realRepo {
            override suspend fun parseLdrpidLogs(
                ecuModule: EcuModule,
                files: List<File>,
                label: String,
                emptyMessage: String?,
                kfldimxXSlope: Double?,
                carIs5120: Boolean,
                onProgress: (Int, Int) -> Unit,
            ): EcuLogAdapter.ParsedLdrpidLogs {
                parseCount++
                return realRepo.parseLdrpidLogs(
                    ecuModule, files, label, emptyMessage, kfldimxXSlope, carIs5120, onProgress
                )
            }

            override suspend fun parseLdrpidLogs(
                ecuModule: EcuModule,
                files: List<File>,
                label: String,
                emptyMessage: String?,
                kfldimxXSlope: Double?,
                carIs5120: Boolean,
                onProgress: (Int, Int) -> Unit,
                minThrottleAngle: Double,
            ): EcuLogAdapter.ParsedLdrpidLogs {
                parseCount++
                return realRepo.parseLdrpidLogs(
                    ecuModule, files, label, emptyMessage, kfldimxXSlope, carIs5120, onProgress, minThrottleAngle
                )
            }
        }
        val reader = RememberingLogReader(countingRepo, workspace)

        val at80 = reader.parseLdrpidLogs(med17, files, "MED17", minThrottleAngle = 80.0)
        assertNull(at80.consistencyWarning, "70 deg rows are excluded at 80 deg, so no mismatch warning")
        assertEquals(1, parseCount)

        // Same files, same minThrottleAngle -> cache hit.
        reader.parseLdrpidLogs(med17, files, "MED17", minThrottleAngle = 80.0)
        assertEquals(1, parseCount)

        // Changed minThrottleAngle -> cache miss, parsed again, and warning now fires.
        val at60 = reader.parseLdrpidLogs(med17, files, "MED17", minThrottleAngle = 60.0)
        assertEquals(2, parseCount, "Changing minThrottleAngle must reparse rather than return cached result")
        assertNotNull(at60.consistencyWarning, "70 deg rows qualify at 60 deg, firing the mismatch warning")
    }
}

package domain.session

import data.adapter.ParserLogSessionRepository
import data.model.EcuPlatform
import di.TestDispatcherProvider
import ecu.registry.EcuModules
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * #433: VE Model must read Alpha-N-only logs (lacking pssol_w, ldtvm, rlsol_w, wdkba) alongside
 * Optimizer-format logs in the same selection instead of silently dropping them.
 */
class VeModelMixedLogsTest {

    private fun writeOptimizerCsv(file: File, rpm: Double, rows: Int = 25, scale: Double = 1.0): File {
        val baro = 1013.0 * scale
        val pressure = 1600.0 * scale
        file.writeText(
            buildString {
                appendLine("TIME,nmot,wdkba,ldtvm,pus_w,pvdks_w,pssol_w,rlsol_w,rl_w,tans")
                for (i in 0 until rows) {
                    val t = i * 0.1
                    appendLine("$t,$rpm,95.0,65.0,$baro,$pressure,$pressure,155.0,155.0,20.0")
                }
            }
        )
        return file
    }

    private fun writeAlphaNOnlyCsv(file: File, rpm: Double, rows: Int = 25, scale: Double = 1.0): File {
        val baro = 1013.0 * scale
        val pressure = 1500.0 * scale
        file.writeText(
            buildString {
                // Intentionally omits pssol_w, ldtvm, rlsol_w, and wdkba so Me7LogParser(OPTIMIZER) rejects it.
                appendLine("nmot,mshfm_w,msdk_w,pvdks_w,pus_w,rl_w")
                for (i in 0 until rows) {
                    appendLine("$rpm,180.0,165.0,$pressure,$baro,148.0")
                }
            }
        )
        return file
    }

    @Test
    fun `mixed Optimizer and Alpha-N-only logs include samples from both files`(@TempDir dir: File) = runBlocking {
        val optFile = writeOptimizerCsv(File(dir, "optimizer.csv"), rpm = 3000.0, rows = 25)
        val alphaFile = writeAlphaNOnlyCsv(File(dir, "alphan_only.csv"), rpm = 5500.0, rows = 25)
        val reader = ParserLogSessionRepository(TestDispatcherProvider(Dispatchers.Unconfined))
        try {
            val module = EcuModules.forPlatform(EcuPlatform.ME7)

            val forward = parseVeSamples(reader, module, listOf(optFile, alphaFile), "2 logs", 2.7, supports5120 = true)
            assertNull(forward.error)
            assertEquals(50, forward.allSamples.size, "expected 25 optimizer + 25 alpha-n samples")
            assertEquals(25, forward.allSamples.count { it.rpm in 2900.0..3100.0 }, "optimizer log samples")
            assertEquals(25, forward.allSamples.count { it.rpm in 5400.0..5600.0 }, "alpha-n-only log samples")
            val optimizerOnly = parseVeSamples(reader, module, listOf(optFile), "optimizer", 2.7, supports5120 = true)
            val alphaOnly = parseVeSamples(reader, module, listOf(alphaFile), "alpha-n", 2.7, supports5120 = true)
            assertEquals(optimizerOnly.allSamples + alphaOnly.allSamples, forward.allSamples)

            val reversed = parseVeSamples(reader, module, listOf(alphaFile, optFile), "2 logs", 2.7, supports5120 = true)
            assertNull(reversed.error)
            assertEquals(50, reversed.allSamples.size, "order of files must not drop alpha-n-only samples")
        } finally {
            reader.close()
        }
    }

    @Test
    fun `mixed 5120 Optimizer and Alpha-N-only logs unhalve pressures from both files`(@TempDir dir: File) = runBlocking {
        val optFile = writeOptimizerCsv(File(dir, "opt_5120.csv"), rpm = 3000.0, rows = 25, scale = 0.5)
        val alphaFile = writeAlphaNOnlyCsv(File(dir, "alphan_5120.csv"), rpm = 5500.0, rows = 25, scale = 0.5)
        val reader = ParserLogSessionRepository(TestDispatcherProvider(Dispatchers.Unconfined))
        try {
            val module = EcuModules.forPlatform(EcuPlatform.ME7)
            val parsed = parseVeSamples(reader, module, listOf(optFile, alphaFile), "2 logs", 2.7, supports5120 = true)
            assertNull(parsed.error)
            assertTrue(parsed.from5120, "5120 scale detected")
            assertEquals(50, parsed.allSamples.size, "expected both 5120 files")
            val alphaSamples = parsed.allSamples.filter { it.rpm in 5400.0..5600.0 }
            assertEquals(25, alphaSamples.size, "alpha-n 5120 samples included")
            assertTrue(alphaSamples.all { it.manifoldPressureHpa in 1490.0..1510.0 }, "alpha-n pressures unhalved to physical hPa")
        } finally {
            reader.close()
        }
    }
}

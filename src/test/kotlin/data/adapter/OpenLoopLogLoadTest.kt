package data.adapter

import domain.port.DispatcherProvider
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import support.OpenLoopPair
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** One file that cannot be read is named and does not keep the others from being read. */
class OpenLoopLogLoadTest {

    private fun repository() = ParserLogSessionRepository(
        dispatchers = object : DispatcherProvider {
            override val main: CoroutineDispatcher = Dispatchers.Unconfined
            override val io: CoroutineDispatcher = Dispatchers.Unconfined
            override val default: CoroutineDispatcher = Dispatchers.Unconfined
        }
    )

    @Test
    fun `a file that is no Zeitronix export is named and the export is read`(@TempDir dir: File) {
        val notes = File(dir, "notes.csv").apply { writeText("this,is\nnot,a log\n") }
        assertTrue(OpenLoopPair.WIDEBAND_LOG.isFile, "fixture missing: ${OpenLoopPair.WIDEBAND_LOG.path}")
        repository().use { repo ->
            val read = runBlocking { repo.loadWidebandFiles(listOf(notes, OpenLoopPair.WIDEBAND_LOG)) }
            assertEquals(listOf(OpenLoopPair.WIDEBAND_LOG.name), read.logs.map { it.name })
            assertTrue("notes.csv" in read.problems.single(), read.problems.single())
            assertEquals(read.logs, repo.widebandLogs.value)
        }
    }

    @Test
    fun `an ME7 log without the columns is named and the other one is read`(@TempDir dir: File) {
        val short = File(dir, "short.csv").apply { writeText("TimeStamp,nmot_w\n0.0,1500.0\n0.1,1600.0\n") }
        val good = File("src/test/resources/openloop/log_derived_openloop_rkukg.csv")
        assertTrue(good.isFile, "fixture missing: ${good.path}")
        repository().use { repo ->
            val read = runBlocking { repo.loadOpenLoopFiles(listOf(short, good)) }
            assertEquals(listOf(good.name), read.logs.map { it.name })
            assertTrue("short.csv" in read.problems.single(), read.problems.single())
            assertEquals(read.logs, repo.openLoopLogs.value)
        }
    }
}

package support

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.junit.jupiter.api.Assertions.fail
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Disabled
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * The packaged GUI launcher discards stdout, so the log and results.tsv are the only record
 * of which workflow failed. The fixtures below run through the same launcher code as the 53
 * packaged workflows. Their tag keeps the Gradle test task from running them directly: it only reaches them through the nested launcher.
 */
private const val SECRET = "S3CRET-PAYLOAD"

class PackagedReplayTest {
    @TempDir
    lateinit var dir: Path

    private val log get() = dir.resolve("run.log")

    private fun run(vararg cases: Pair<Class<*>, String>) = PackagedReplay.executeCases(
        cases.map { (type, method) -> "${type.name}\t$method" }, dir, PackagedReplay.RunLog(log),
    )

    private fun logText() = Files.readString(log)

    private fun results() = Files.readAllLines(dir.resolve("results.tsv"))

    @Test
    fun `passing cases are logged with their timing and recorded as passed`() {
        run(Passing::class.java to "first", Passing::class.java to "second")

        val text = logText()
        assertTrue("[START] ${Passing::class.java.name}\tfirst" in text, text)
        assertTrue(Regex("""\[PASSED] ${Regex.escape(Passing::class.java.name)}\tfirst \(\d+ ms\)""").containsMatchIn(text), text)
        assertTrue("[SUMMARY] expected=2 succeeded=2 failed=0" in text, text)
        assertEquals(
            listOf("PASSED\t${Passing::class.java.name}\tfirst", "PASSED\t${Passing::class.java.name}\tsecond"),
            results(),
        )
        assertTrue(Files.exists(dir.resolve("passed.tsv")))
    }

    @Test
    fun `a failing case is logged with its full stack trace and withholds the passed receipt`() {
        assertFailsWith<IllegalStateException> {
            run(Failing::class.java to "breaks", Passing::class.java to "first")
        }

        val text = logText()
        assertTrue("[FAILED] ${Failing::class.java.name}\tbreaks" in text, text)
        assertTrue("java.lang.IllegalStateException\n" in text, text)
        assertTrue("PackagedReplayTest\$Failing.breaks" in text, "stack frame missing:\n$text")
        assertEquals(
            setOf("FAILED\t${Failing::class.java.name}\tbreaks", "PASSED\t${Passing::class.java.name}\tfirst"),
            results().toSet(),
        )
        assertFalse(Files.exists(dir.resolve("passed.tsv")))
    }

    @Test
    fun `skipped and aborted cases are recorded and fail the run`() {
        assertFailsWith<IllegalStateException> {
            run(Skipped::class.java to "off", Aborted::class.java to "gives up")
        }

        val text = logText()
        assertTrue("[SKIPPED] ${Skipped::class.java.name}\toff" in text, text)
        assertTrue("[ABORTED] ${Aborted::class.java.name}\tgives up" in text, text)
        assertEquals(
            setOf("SKIPPED\t${Skipped::class.java.name}\toff", "ABORTED\t${Aborted::class.java.name}\tgives up"),
            results().toSet(),
        )
        assertFalse(Files.exists(dir.resolve("passed.tsv")))
    }

    @Test
    fun `a class that fails before any case starts is logged as a container failure`() {
        assertFailsWith<IllegalStateException> { run(BrokenSetup::class.java to "never runs") }

        val text = logText()
        assertTrue("[CONTAINER_FAILED]" in text, text)
        assertTrue("AssertionFailedError" in text, text)
        assertFalse(Files.exists(dir.resolve("passed.tsv")))
    }

    @Test
    fun `a failed byte array comparison logs the frames but none of the bytes or messages`() {
        assertFailsWith<IllegalStateException> { run(Mismatch::class.java to "stock bytes") }

        val text = logText()
        assertTrue("[FAILED] ${Mismatch::class.java.name}\tstock bytes" in text, text)
        assertTrue("PackagedReplayTest\$Mismatch.stock bytes" in text, "stack frame missing:\n$text")
        assertTrue("Caused by: java.lang.IllegalArgumentException" in text, text)
        assertTrue("Suppressed: java.lang.UnsupportedOperationException" in text, text)
        for (leak in listOf(SECRET, "4d 78 54", "77, 120, 84", "private-customer")) {
            assertFalse(leak in text, "log leaked '$leak':\n$text")
        }
        assertFalse(SECRET in Files.readString(dir.resolve("results.tsv")))
    }

    @Test
    fun `a second process appends to the first process log`() {
        run(Passing::class.java to "first")
        val first = logText()
        Files.delete(dir.resolve("passed.tsv"))
        Files.delete(dir.resolve("results.tsv"))

        run(Passing::class.java to "second")

        assertTrue(logText().startsWith(first), logText())
        assertTrue("[START] ${Passing::class.java.name}\tsecond" in logText())
    }

    @Tag("packaged-fixture") internal class Mismatch {
        @Test fun `stock bytes`() {
            val stock = byteArrayOf(0x4d, 0x78, 0x54, 0x01)
            val finished = byteArrayOf(0x4d, 0x78, 0x54, 0x02)
            try {
                kotlin.test.assertContentEquals(stock, finished, SECRET)
            } catch (mismatch: AssertionError) {
                mismatch.addSuppressed(UnsupportedOperationException("private-customer $SECRET"))
                throw IllegalStateException("private-customer $SECRET", IllegalArgumentException(mismatch.message, mismatch))
            }
        }
    }

    @Tag("packaged-fixture") internal class Passing {
        @Test fun first() = Unit

        @Test fun second() = Unit
    }

    @Tag("packaged-fixture") internal class Failing {
        @Test fun breaks(): Unit = throw IllegalStateException("draft-finish never settled")
    }

    @Tag("packaged-fixture") internal class Skipped {
        @Test @Disabled("fixture") fun off() = Unit
    }

    @Tag("packaged-fixture") internal class Aborted {
        @Test fun `gives up`() = assumeTrue(false)
    }

    @Tag("packaged-fixture") internal class BrokenSetup {
        companion object {
            @JvmStatic @BeforeAll fun setup(): Unit = fail("setup exploded")
        }

        @Test fun `never runs`() = Unit
    }
}

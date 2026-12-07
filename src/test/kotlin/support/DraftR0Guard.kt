package support

import org.junit.jupiter.api.extension.AfterTestExecutionCallback
import org.junit.jupiter.api.extension.BeforeEachCallback
import org.junit.jupiter.api.extension.ExtensionContext
import java.io.File
import java.security.MessageDigest

/**
 * R0 is the stock BIN of a car and never changes. Every test that starts a car with a draft
 * ([replay.DraftSessions.startCar], [DraftTestCar.start], [replay.ReplayCar.install]) registers the car's R0
 * here with the hash of the bytes it was made from; when the test method ends, before any teardown removes
 * the files, each registered R0 must still hash to that value, whatever the test wrote.
 * [DraftR0GuardExtension] is picked up by JUnit's extension auto-detection (src/test/resources/META-INF).
 */
object DraftR0Guard {
    private class Entry(val r0: File, val sha256: String, val cleanup: File?)

    private val entries = mutableListOf<Entry>()

    fun sha256(file: File): String =
        MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }

    /** [cleanup]: a folder nothing else removes (a session's store), deleted after the check. */
    @Synchronized
    fun register(r0: File, cleanup: File? = null) {
        entries += Entry(r0, sha256(r0), cleanup)
    }

    /** The registered R0s hash as they did when registered; forgets them; removes their [cleanup] folders. */
    @Synchronized
    fun checkAndClear() {
        val registered = entries.toList()
        entries.clear()
        try {
            val problems = registered.mapNotNull { e ->
                when {
                    !e.r0.isFile -> "R0 is gone before the test ended: ${e.r0.path}"
                    sha256(e.r0) != e.sha256 -> "R0 changed during the test: ${e.r0.path}"
                    else -> null
                }
            }
            if (problems.isNotEmpty()) throw AssertionError(problems.joinToString("; "))
        } finally {
            registered.mapNotNull { it.cleanup }.forEach { dir -> dir.walkBottomUp().forEach { it.setWritable(true); it.delete() } }
        }
    }
}

class DraftR0GuardExtension : BeforeEachCallback, AfterTestExecutionCallback {
    override fun beforeEach(context: ExtensionContext) = DraftR0Guard.checkAndClear()
    override fun afterTestExecution(context: ExtensionContext) = DraftR0Guard.checkAndClear()
}

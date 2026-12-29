package support

import org.junit.jupiter.api.extension.ConditionEvaluationResult
import org.junit.jupiter.api.extension.ExecutionCondition
import org.junit.jupiter.api.extension.ExtendWith
import org.junit.jupiter.api.extension.ExtensionContext
import java.io.File
import java.lang.annotation.Inherited
import org.opentest4j.TestAbortedException

/**
 * The MED17 XDFs, stock BINs and Dyno Spectrum logs are private: they live in
 * TracqiTechnology/me7-internal and `./gradlew installPrivateTestData` (run by every
 * test task) copies them into `example/med17/` and `src/test/resources/logs/`.
 *
 * Without them (an outside fork, or no me7-internal checkout) the tests that need
 * them are skipped, never silently passed. Same-repo CI passes
 * `-PrequirePrivateTestData=true`, which turns a missing file into a failure.
 */
object PrivateTestData {
    private const val REQUIRE_PROPERTY = "mxt.requirePrivateTestData"
    private const val PROBE_FILE = "example/med17/404E/MED17_1_62_STOCK.bin"
    private const val PROBE_LOG = "logs/2025-01-21_16.24.32_log(1).csv"

    val required: Boolean get() = System.getProperty(REQUIRE_PROPERTY).toBoolean()

    /** True when the installed copies of both the files and the classpath logs are present. */
    val installed: Boolean
        get() = File(System.getProperty("user.dir"), PROBE_FILE).isFile &&
            PrivateTestData::class.java.classLoader.getResource(PROBE_LOG) != null

    const val HOW_TO_INSTALL = "Clone TracqiTechnology/me7-internal next to mxt (or pass " +
        "-PmxtInternalFixtures=/path/to/me7-internal) and run the tests through Gradle."

    /** Skips the current test (or fails it when the data is required) because [what] is missing. */
    fun missing(what: String): Nothing {
        val a2lHint = if (what.startsWith("technical/vag/a2l/")) " Fetch vag/a2l with Git LFS." else ""
        val message = "Private MED17 test data is not installed: $what. $HOW_TO_INSTALL$a2lHint"
        if (required) throw AssertionError(message)
        throw TestAbortedException(message)
    }

    /** A test-classpath log, e.g. `logs/2025-01-21_16.24.32_log(1).csv`. */
    fun resource(path: String): File {
        val url = PrivateTestData::class.java.classLoader.getResource(path.removePrefix("/"))
            ?: missing(path)
        return File(url.toURI())
    }

    /** A file under the project directory, e.g. `example/med17/404E/404E_normal.xdf`. */
    fun file(path: String): File {
        val file = File(System.getProperty("user.dir"), path)
        return if (file.isFile) file else missing(path)
    }
}

/**
 * Marks a test class or method that reads the private MED17 test data. It is
 * skipped when the data is not installed, and fails when CI requires it.
 */
@Target(AnnotationTarget.CLASS, AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@Inherited
@ExtendWith(PrivateTestDataCondition::class)
annotation class RequiresPrivateTestData

class PrivateTestDataCondition : ExecutionCondition {
    override fun evaluateExecutionCondition(context: ExtensionContext): ConditionEvaluationResult {
        if (PrivateTestData.installed) return ConditionEvaluationResult.enabled("private MED17 test data installed")
        val reason = "Private MED17 test data is not installed. ${PrivateTestData.HOW_TO_INSTALL}"
        if (PrivateTestData.required) throw AssertionError(reason)
        return ConditionEvaluationResult.disabled(reason)
    }
}

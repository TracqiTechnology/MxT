package support

import domain.model.platform.CalibrationPlatform
import domain.port.CalibrationMapSlot
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.text.DecimalFormatSymbols
import java.util.Locale
import kotlin.system.exitProcess
import org.junit.platform.engine.TestExecutionResult
import org.junit.platform.engine.discovery.DiscoverySelectors.selectMethod
import org.junit.platform.engine.support.descriptor.MethodSource
import org.junit.platform.launcher.TestExecutionListener
import org.junit.platform.launcher.TestIdentifier
import org.junit.platform.launcher.core.LauncherDiscoveryRequestBuilder
import org.junit.platform.launcher.core.LauncherFactory
import org.junit.platform.launcher.listeners.SummaryGeneratingListener
import replay.TunerSession404e.sha256

/**
 * Invoked only by the acceptance harness in the packaged JVM, before MainKt.
 * The normal launcher smoke runs separately. ProjectReplayTest drives the real
 * Compose shell with temporary stores and scripted file choices.
 */
object PackagedReplay {
    /** Append-only UTF-8 log. Each line is written and closed at once so a crash loses nothing. */
    internal class RunLog(private val file: Path) {
        init {
            file.parent?.let(Files::createDirectories)
        }

        @Synchronized
        fun line(text: String) {
            Files.writeString(
                file, text + "\n", Charsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE,
            )
        }

        /**
         * Logs each throwable's class and stack frames, with its causes and suppressed
         * exceptions, but never its message: an assertion over stock BIN bytes or a log file
         * puts the whole payload in the message, and the job prints and uploads this file.
         */
        fun trace(failure: Throwable) = line(render(failure))

        companion object {
            internal fun render(failure: Throwable): String {
                val out = StringBuilder()
                val seen = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<Throwable, Boolean>())

                fun walk(current: Throwable, label: String, indent: String) {
                    if (!seen.add(current)) {
                        out.append(indent).append(label).append("[CIRCULAR ").append(current.javaClass.name).append("]\n")
                        return
                    }
                    out.append(indent).append(label).append(current.javaClass.name).append('\n')
                    current.stackTrace.forEach { out.append(indent).append("\tat ").append(it).append('\n') }
                    current.suppressed.forEach { walk(it, "Suppressed: ", "$indent\t") }
                    current.cause?.let { walk(it, "Caused by: ", indent) }
                }
                walk(failure, "", "")
                return out.toString().trimEnd()
            }
        }
    }

    // Only a packaged run keeps the two projects alive between processes. The
    // parent owns this temporary directory and deletes it even on failure.
    private var work: Path? = null

    fun storeFor(profile: String) = work?.resolve(profile)?.toFile()

    /** The last step of a session that finished Rev. 1. A packaged run opens [store] in a new process, any other run here. */
    fun checkpoint(profile: String, store: File, stock: ByteArray, finished: ByteArray) {
        val hashes = listOf(sha256(stock), sha256(finished))
        val dir = work ?: return assertReopens(profile, store, hashes)
        Files.write(dir.resolve("$profile.sha256"), hashes, StandardOpenOption.CREATE_NEW)
    }

    /** The next start opens the DS1 car on Rev. 1, and its first write goes to draft Rev. 2 with the same bytes. */
    private fun assertReopens(profile: String, store: File, hashes: List<String>) {
        TestCarFixture(root = store, deleteRootOnClose = false).use { fixture ->
            fixture.controller.startup()
            val car = checkNotNull(fixture.openCar)
            check(profile in car.profileName.orEmpty())
            val r0 = fixture.store.revisionBin(car.id, 0)
            val r1 = fixture.store.revisionBin(car.id, 1)
            val state = fixture.awaitCalibrationState { state ->
                state.mapSource?.canonicalFile == r1.canonicalFile && state.tables.isNotEmpty()
            }
            check(state.platformPair.binary == CalibrationPlatform.MED17_DS1)
            check(fixture.findMap(CalibrationMapSlot.KFZW) != null)
            val r2 = fixture.openDraft()
            check(r2.number == 2 && sha256(r2.binFile.readBytes()) == hashes[1])
            check(listOf(sha256(r0.readBytes()), sha256(r1.readBytes())) == hashes)
        }
    }

    private fun reopen(dir: Path, log: RunLog) {
        for (profile in listOf("DAZA", "DNWA")) {
            log.line("[REOPEN START] $profile")
            assertReopens(profile, dir.resolve(profile).toFile(), Files.readAllLines(dir.resolve("$profile.sha256")))
            log.line("[REOPEN PASS] $profile")
        }
        Files.createFile(dir.resolve("reopened"))
    }

    @JvmStatic
    fun premain(options: String?) {
        // The jpackage launcher is a GUI process on Windows, so stdout and stderr go nowhere.
        // The log file is the only record the job can print and upload.
        var log: RunLog? = null
        try {
            val dir = Path.of(requireNotNull(options))
            log = RunLog(System.getenv("MXT_PACKAGED_LOG")?.let(Path::of) ?: dir.resolve("packaged.log"))
            runCases(dir, log)
            log.line("[EXIT] 0")
            exitProcess(0)
        } catch (failure: Throwable) {
            runCatching { log?.line("[FATAL] ${failure.javaClass.name}"); log?.trace(failure) }
            failure.printStackTrace()
            exitProcess(1)
        }
    }

    private fun runCases(dir: Path, log: RunLog) {
        val locale = Locale.getDefault(Locale.Category.FORMAT).toLanguageTag()
        val reopen = System.getenv("MXT_REOPEN") == "true"
        log.line("[PHASE] ${if (reopen) "reopen" else "run"} locale=$locale")
        val app = Path.of(System.getenv("MXT_PACKAGE_ROOT")).toRealPath()
        check(Path.of(System.getProperty("java.home")).toRealPath().startsWith(app.resolve("runtime")))
        for (name in listOf("MainKt", "data.project.ProjectStore", "domain.math.map.Map3d", "ecu.med17.Med17Module")) {
            val source = Class.forName(name, false, javaClass.classLoader).protectionDomain.codeSource
            check(Path.of(source.location.toURI()).toRealPath().parent == app.resolve("app")) {
                "$name did not load from the package"
            }
        }
        check(locale == System.getenv("MXT_EXPECTED_LOCALE")) { "Unexpected format locale $locale" }
        check(DecimalFormatSymbols.getInstance().decimalSeparator == if (locale == "sv-SE") ',' else '.')
        check(PrivateTestData.required && PrivateTestData.installed)
        check(System.getProperty("mxt.sweep.scope") == "full" && System.getenv("MXT_REPLAY_STRICT") == "true")
        check(System.getProperty("java.util.prefs.PreferencesFactory") == InMemoryPreferencesFactory::class.java.name)

        if (reopen) return reopen(dir, log)
        work = dir
        executeCases(Files.readAllLines(dir.resolve("cases.tsv")), dir, log)
    }

    /**
     * Runs each "class<TAB>method" case through the JUnit launcher. Every start and result is
     * appended to [log] and to `results.tsv` as it happens, so a crash or a timeout leaves the
     * case that was running on disk. Only case ids, statuses, timings and stack traces are
     * logged, never test output. `passed.tsv` exists only when every case passed.
     */
    internal fun executeCases(cases: List<String>, dir: Path, log: RunLog) {
        val request = LauncherDiscoveryRequestBuilder.request().selectors(cases.map { line ->
            selectMethod(line.substringBefore('\t'), line.substringAfter('\t'))
        }).build()
        val summary = SummaryGeneratingListener()
        val started = mutableListOf<String>()
        val results = dir.resolve("results.tsv")
        val recorder = object : TestExecutionListener {
            private val startNanos = mutableMapOf<String, Long>()

            private fun caseOf(id: TestIdentifier): String {
                val source = id.source.orElseThrow() as MethodSource
                return "${source.className}\t${source.methodName}"
            }

            private fun record(status: String, case: String) = Files.writeString(
                results, "$status\t$case\n", Charsets.UTF_8,
                StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE,
            )

            override fun executionStarted(testIdentifier: TestIdentifier) {
                if (!testIdentifier.isTest) return
                val case = caseOf(testIdentifier)
                startNanos[testIdentifier.uniqueId] = System.nanoTime()
                started += case
                log.line("[START] $case")
                println("Running ${case.replace('\t', '.')}")
            }

            override fun executionFinished(testIdentifier: TestIdentifier, result: TestExecutionResult) {
                val outcome = if (result.status == TestExecutionResult.Status.SUCCESSFUL) "PASSED" else result.status.name
                if (testIdentifier.isTest) {
                    val case = caseOf(testIdentifier)
                    val ms = (System.nanoTime() - (startNanos.remove(testIdentifier.uniqueId) ?: System.nanoTime())) / 1_000_000
                    log.line("[$outcome] $case (${ms} ms)")
                    result.throwable.ifPresent(log::trace)
                    record(outcome, case)
                } else if (result.status != TestExecutionResult.Status.SUCCESSFUL) {
                    // A failed @BeforeAll, class initialiser or engine error never reaches a case.
                    log.line("[CONTAINER_$outcome] ${testIdentifier.displayName}")
                    result.throwable.ifPresent(log::trace)
                }
            }

            override fun executionSkipped(testIdentifier: TestIdentifier, reason: String) {
                if (testIdentifier.isTest) {
                    val case = caseOf(testIdentifier)
                    log.line("[SKIPPED] $case")
                    record("SKIPPED", case)
                } else {
                    log.line("[CONTAINER_SKIPPED] ${testIdentifier.displayName}")
                }
            }
        }
        log.line("[RUN] expected=${cases.size}")
        LauncherFactory.create().execute(request, summary, recorder)
        with(summary.summary) {
            log.line(
                "[SUMMARY] expected=${cases.size} succeeded=$testsSucceededCount failed=$testsFailedCount " +
                    "skipped=$testsSkippedCount aborted=$testsAbortedCount containerFailures=$containersFailedCount",
            )
            failures.forEach { it.exception.printStackTrace() }
            check(totalFailureCount == 0L && testsSkippedCount == 0L && testsAbortedCount == 0L &&
                testsSucceededCount == cases.size.toLong() && started.sorted() == cases.sorted()) {
                "$testsSucceededCount of ${cases.size} required workflows passed"
            }
        }
        Files.write(dir.resolve("passed.tsv"), started, StandardOpenOption.CREATE_NEW)
    }
}

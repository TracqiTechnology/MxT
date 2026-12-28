import groovy.json.JsonSlurper
import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import java.security.MessageDigest
import java.util.zip.CRC32

plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.compose")
    id("info.solidsoft.pitest") version "1.19.0"
}

val appVersion = project.property("app.version") as String
val pkgVersion = project.findProperty("pkg.version") as String?
    ?: appVersion.replace(Regex("-.*"), "")

// Windows MSI MajorUpgrade compares only MAJOR.MINOR.BUILD (BUILD <= 65535).
// Encoding betas as patch*500 + beta (1..499) and stables as (patch+1)*500 guarantees every
// beta upgrades cleanly over prior betas & stables, and every stable upgrades over any beta
// (e.g. 2.1.6 -> 2.1.7-beta.1 [2.1.3501] -> 2.1.7-beta.2 [2.1.3502] -> 2.1.7 [2.1.4000]).
fun computeMsiVersion(appVer: String, fallback: String): String {
    val m = Regex("""^(\d+)\.(\d+)\.(\d+)(?:-beta\.(\d+))?$""").matchEntire(appVer.trim())
        ?: return fallback
    val major = m.groupValues[1].toInt()
    val minor = m.groupValues[2].toInt()
    val patch = m.groupValues[3].toInt()
    val beta = m.groupValues[4].takeIf { it.isNotEmpty() }?.toInt()
    val build = if (beta != null) {
        patch * 500 + beta.coerceIn(1, 499)
    } else {
        (patch + 1) * 500
    }.coerceAtMost(65535)
    return "$major.$minor.$build"
}

val msiVersion = project.findProperty("msi.version") as String?
    ?: computeMsiVersion(appVersion, pkgVersion)

repositories {
    mavenCentral()
    google()
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    jvmToolchain(17)
}

val screenshotsSourceSet = sourceSets.create("screenshots") {
    compileClasspath += sourceSets["main"].output + configurations["compileClasspath"]
    runtimeClasspath += output + compileClasspath + configurations["runtimeClasspath"]
}

kotlin.target.compilations["screenshots"].associateWith(kotlin.target.compilations["main"])

@Suppress("DEPRECATION")
dependencies {
    // Core domain/data/SPI + isolated ECU plug-ins loaded via ServiceLoader.
    // Root app (Compose UI, Agent, CLI, Tests) compiles strictly against :core (ecu.api.* & EcuModules)
    // and cannot import concrete :ecu-* classes at compile time.
    implementation(project(":core"))
    runtimeOnly(project(":ecu-me7"))
    runtimeOnly(project(":ecu-med17"))
    runtimeOnly(project(":ecu-med9"))
    runtimeOnly(project(":ecu-motronic"))

    // Compose Desktop — use explicit platform dep on CI so uber JARs bundle skiko natives correctly
    if (System.getenv("CI") != null) {
        val osName = System.getProperty("os.name").lowercase()
        val osArch = System.getProperty("os.arch").lowercase()
        when {
            osName.contains("win") -> implementation(compose.desktop.windows_x64)
            osName.contains("mac") && osArch.contains("aarch64") -> implementation(compose.desktop.macos_arm64)
            osName.contains("mac") -> implementation(compose.desktop.macos_x64)
            else -> implementation(compose.desktop.linux_x64)
        }
    } else {
        implementation(compose.desktop.currentOs)
    }
    implementation(compose.material3)
    implementation(compose.materialIconsExtended)

    // Coroutines Swing dispatcher for Compose Desktop UI
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.10.1")

    // Dependency Injection (composition roots only — :core and :ecu-* remain pure constructor-injected)
    implementation("io.insert-koin:koin-core:4.1.1")

    // Testing
    testImplementation(kotlin("test"))
    testImplementation(kotlin("test-junit5"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
    testImplementation("org.junit.platform:junit-platform-launcher:1.10.2")
    testImplementation("io.insert-koin:koin-test:4.1.1")
    testImplementation("org.jetbrains.kotlinx:kotlinx-coroutines-test:1.10.1")
    @OptIn(org.jetbrains.compose.ExperimentalComposeLibrary::class)
    testImplementation(compose.uiTest)
}

tasks.withType<Test> {
    useJUnitPlatform()
    // Each Gradle test fork is a separate OS JVM with its own singletons,
    // InMemoryPreferencesFactory, and worker-scoped mxt.appDataDir (ProjectStore).
    maxParallelForks = providers.gradleProperty("testForks")
        .map { it.toInt().coerceAtLeast(1) }
        .orElse((Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4))
        .get()
    maxHeapSize = "1536m"
    systemProperty("java.util.prefs.PreferencesFactory", "support.InMemoryPreferencesFactory")
    // Same reason for the project store (customers, cars, revisions): keep tests off the
    // developer's real MxT app data.
    // Optional locale override for testing European decimal-comma locales (e.g. -PmxtTestLocale=sv-SE)
    providers.gradleProperty("mxtTestLocale").orNull?.let { tag ->
        val parts = tag.split("-", "_")
        if (parts.isNotEmpty() && parts[0].isNotBlank()) systemProperty("user.language", parts[0])
        if (parts.size > 1 && parts[1].isNotBlank()) systemProperty("user.country", parts[1])
    }
}

// Mutation testing with PIT, on demand only: not part of `test`, `check` or `build`, because
// every mutant re-runs the tests that cover it. Name both the classes to mutate and the tests
// that cover them, so the coverage pass does not run the whole suite for one class:
//   ./gradlew pitest -Ppitest.classes=domain.model.rlsol.Rlsol -Ppitest.tests=domain.model.rlsol.RlsolTest
// Report: build/reports/pitest/index.html. See TESTING.md, "Mutation testing".
val pitestScopeDefault = "domain.*,data.*,cli.*"
fun pitestScope(property: String, default: String) =
    providers.gradleProperty(property).getOrElse(default).split(",").map { it.trim() }.toSet()

pitest {
    pitestVersion.set("1.22.1")
    junit5PluginVersion.set("1.2.3")
    targetClasses.set(pitestScope("pitest.classes", pitestScopeDefault))
    targetTests.set(pitestScope("pitest.tests", "$pitestScopeDefault,zoo.*"))
    // The same tag exclusions as the `test` task; replay, bin-sweep and fixture tests need their
    // own tasks (own JVM, --add-opens, private data) and would not pass beside the fast suite.
    excludedGroups.set(setOf("internal-fixture", "private-a2l", "contributed-fixture", "replay", "bin-sweep", "packaged-fixture"))
    threads.set(providers.gradleProperty("pitest.threads").map { it.toInt() }.orElse(2))
    verbose.set(providers.gradleProperty("pitest.verbose").map { it.toBoolean() }.orElse(false))
    // Kotlin null-check intrinsics give survivors no test should pin.
    avoidCallsTo.set(setOf("kotlin.jvm.internal"))
    outputFormats.set(setOf("HTML", "XML"))
    timestampedReports.set(false)
    failWhenNoMutations.set(false)
    // PIT forks its own JVMs, so nothing from the `test` task's systemProperty block reaches
    // them. Same settings as `test`: in-memory preferences and an app-data dir under build/.
    jvmArgs.set(
        listOf(
            "-Xmx1536m",
            "-Djava.util.prefs.PreferencesFactory=support.InMemoryPreferencesFactory",
            "-Dmxt.appDataDir=${layout.buildDirectory.dir("pitest-app-data").get().asFile.absolutePath}",
        )
    )
}

tasks.named<Test>("test") {
    useJUnitPlatform {
        excludeTags("internal-fixture", "private-a2l", "contributed-fixture", "replay", "bin-sweep", "packaged-fixture")
    }
}

// Real-wiring end-to-end tests: session-replay harness and bug zoo
// (src/test/kotlin/replay, src/test/kotlin/zoo) plus the guardrails E2E tests.
// They boot an isolated Koin graph (`mxTStoreAppModule`) over a temp `ProjectStore`,
// parse real XDF/BIN files via `StoreCalibrationRepository`, drive the Compose UI,
// and verify bytes on disk and re-parsed values after a write. They run in their own
// JVM with the app's `--add-opens` flags. Set MXT_REPLAY_STRICT=true to fail on
// missing fixtures.
tasks.register<Test>("replayTest") {
    group = "verification"
    description = "Replays real XDF/BIN/log sessions through the app's real wiring"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    // -PreplayTag=replay-windows narrows the run to the tests the Windows CI job needs.
    useJUnitPlatform {
        includeTags(providers.gradleProperty("replayTag").getOrElse("replay"))
        excludeTags("real-tune") // whole tuning sessions: realTuneTest
    }
    // CI hands both shards every picked class with --tests, so a shard may hold none.
    filter.isFailOnNoMatchingTests = !providers.gradleProperty("replayShard").isPresent
    // -PreplayShard=1|2 splits the PR replay job by the checksum of the class name, which deals the classes out
    // evenly and puts a new class in one of the two by itself. tools/acceptance/verify.py splits the same way.
    providers.gradleProperty("replayShard").orNull?.let { shard ->
        if (shard !in setOf("1", "2")) throw GradleException("replayShard must be 1 or 2, not '$shard'")
        include { file ->
            val name = file.name.removeSuffix(".class").substringBefore('$')
            file.isDirectory || CRC32().apply { update(name.toByteArray()) }.value % 2 + 1 == shard.toLong()
        }
    }
    shouldRunAfter(tasks.named("test"))
    // Same module opens the packaged app and the cli task use (GraalVM Truffle).
    jvmArgs(
        "--add-opens", "java.base/java.lang=ALL-UNNAMED",
        "--add-opens", "java.base/java.nio=ALL-UNNAMED",
        "--add-opens", "java.base/java.io=ALL-UNNAMED",
        "--add-opens", "java.base/java.util=ALL-UNNAMED"
    )
}

val isReleaseCheck = gradle.startParameter.taskNames.any {
    it == "releaseCheck" || it.endsWith(":releaseCheck")
}

// Whole-BIN sweep (src/test/kotlin/replay/BinSweepTest.kt): every map of every real
// XDF/BIN pair gets a no-change write and an edit-write-reopen through BinWriter.
// -PsweepScope=quick (default, pull requests) runs one pair per platform;
// -PsweepScope=full (pushes to develop and master, and default for releaseCheck) runs every pair,
// tuned BINs included.
// The real-wiring samples (WiringSampleTest, tag "replay") read the same scope.
val sweepScope = providers.gradleProperty("sweepScope")
    .orElse(if (isReleaseCheck) "full" else "quick")

tasks.register<Test>("binSweepTest") {
    group = "verification"
    description = "Writes every map of every real BIN back unchanged and edited, then reopens it"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform {
        includeTags("bin-sweep")
    }
    systemProperty("mxt.sweep.scope", sweepScope.get())
    testLogging { showStandardStreams = true }
    shouldRunAfter(tasks.named("test"))
}

tasks.named<Test>("replayTest") {
    systemProperty("mxt.sweep.scope", sweepScope.get())
    mustRunAfter("fetchContributedFixtures")
}

val internalFixtureRoot = providers.gradleProperty("mxtInternalFixtures")
    .orElse(layout.projectDirectory.dir("../me7-internal").asFile.absolutePath)

// Whole tuning sessions through the real UI (src/test/kotlin/replay/RealCarTune*): each BIN with each of its
// definitions is opened, read off the screen, tuned up in one session and down in another, optimized, simulated,
// exported and checked byte by byte. -PtuneShard=2/4 runs every fourth session from the second; -PtestForks=3 runs
// a shard in three processes.
// Reads the same -PsweepScope as the sweep: quick on pull requests, full on every push to develop and master.
tasks.register<Test>("realTuneTest") {
    group = "verification"
    description = "Tunes every real BIN with each of its definitions through the real UI, up and down, then simulates it"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags(providers.gradleProperty("tuneTag").getOrElse("real-tune")) }
    systemProperty("mxt.sweep.scope", sweepScope.get())
    systemProperty("mxt.tune.shard", providers.gradleProperty("tuneShard").getOrElse("1/1"))
    systemProperty("mxt.tune.only", providers.gradleProperty("tuneOnly").getOrElse(""))
    // -PtuneCars=corpus: the DTC and big MED17 XDFs of a full me7-internal checkout; bundled (the default) or all.
    systemProperty("mxt.tune.cars", providers.gradleProperty("tuneCars").getOrElse("bundled"))
    internalFixtureRoot.orNull?.let { systemProperty("mxt.internal.fixtures", file(it).absolutePath) }
    testLogging { showStandardStreams = true }
    jvmArgs(
        "--add-opens", "java.base/java.lang=ALL-UNNAMED",
        "--add-opens", "java.base/java.nio=ALL-UNNAMED",
        "--add-opens", "java.base/java.io=ALL-UNNAMED",
        "--add-opens", "java.base/java.util=ALL-UNNAMED"
    )
    shouldRunAfter(tasks.named("test"))
}

// The MED17 XDFs, stock BINs and Dyno Spectrum logs the regular suite reads are
// private (TracqiTechnology/me7-internal, mxt-fixtures/med17-test-data). This task
// checks each file against tools/private-test-data/med17-test-data-v1.json and
// copies it to the path the tests read (all of them are git-ignored). Without the
// private checkout, tests that need the data are skipped; with
// -PrequirePrivateTestData=true (same-repo CI) a missing file fails the build.
val requirePrivateTestData = providers.gradleProperty("requirePrivateTestData")
    .map { it.toBoolean() }
    .orElse(isReleaseCheck)

val installPrivateTestData = tasks.register("installPrivateTestData") {
    group = "verification"
    description = "Copies the private MED17 test data from me7-internal into this checkout (hash-checked)"
    val rootPath = internalFixtureRoot
    val required = requirePrivateTestData
    val a2lRequired = providers.provider { required.get() && gradle.taskGraph.hasTask(":privateA2lTest") }
    val manifestFile = layout.projectDirectory.file("tools/private-test-data/med17-test-data-v1.json").asFile
    val projectRoot = layout.projectDirectory.asFile
    val stampFile = layout.buildDirectory.file("private-test-data-verified.stamp")
    inputs.file(manifestFile)
    inputs.property("root", rootPath)
    inputs.property("required", required)
    inputs.property("a2lRequired", a2lRequired)
    outputs.file(stampFile)
    @Suppress("UNCHECKED_CAST")
    val configuredManifest = if (manifestFile.isFile) {
        JsonSlurper().parse(manifestFile) as Map<String, Any>
    } else null
    val configuredSource = configuredManifest?.let { File(rootPath.get(), it["source"] as String) }
    @Suppress("UNCHECKED_CAST")
    val a2lGroup = configuredManifest?.get("a2l") as Map<String, Any>?
    val a2lSource = a2lGroup?.let { File(rootPath.get(), it["source"] as String) }
    val a2lTarget = a2lGroup?.let { File(projectRoot, it["target"] as String) }
    @Suppress("UNCHECKED_CAST")
    val a2lFiles = (a2lGroup?.get("files") as List<Map<String, Any>>?).orEmpty()
    if (a2lSource != null && a2lTarget != null) {
        inputs.files(a2lFiles.map { File(a2lSource, it["path"] as String) })
        outputs.files(a2lFiles.map { File(a2lTarget, it["path"] as String) })
    }
    fun canonicalMed17Target(manifestPath: String): String? {
        if (!manifestPath.startsWith("example/med17/") || manifestPath.contains("/ots/")) return null
        val name = manifestPath.substringAfterLast('/')
        return if (name.endsWith("_normal.xdf") || name.contains("STOCK", ignoreCase = true)) {
            "binaries/" + manifestPath.removePrefix("example/")
        } else null
    }
    if (configuredSource != null && configuredSource.isDirectory) {
        @Suppress("UNCHECKED_CAST")
        val configuredFiles = configuredManifest["files"] as List<Map<String, Any>>
        inputs.files(configuredFiles.map { File(configuredSource, it["path"] as String) })
        outputs.files(configuredFiles.flatMap { entry ->
            val p = entry["path"] as String
            listOfNotNull(File(projectRoot, p), canonicalMed17Target(p)?.let { File(projectRoot, it) })
        })
    } else {
        outputs.upToDateWhen { false }
    }
    doLast {
        fun sha256(f: File): String {
            val digest = MessageDigest.getInstance("SHA-256")
            f.inputStream().use { input ->
                val buffer = ByteArray(1 shl 16)
                while (true) {
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }

        val manifest = checkNotNull(configuredManifest) { "Private test data manifest is missing: $manifestFile" }
        val source = File(rootPath.get(), manifest["source"] as String)
        fun verify(from: File, path: String, expected: String) {
            val actual = sha256(from)
            if (actual != expected) {
                throw GradleException(
                    "Private test data hash mismatch for $path: expected $expected, found $actual " +
                        "(${from.absolutePath}). Update me7-internal, or review the manifest change."
                )
            }
        }

        var copied = 0
        fun copyVerified(from: File, to: File, expected: String) {
            if (!to.isFile || sha256(to) != expected) {
                to.parentFile.mkdirs()
                from.copyTo(to, overwrite = true)
                copied++
            }
        }

        if (source.isDirectory) {
            @Suppress("UNCHECKED_CAST")
            val files = manifest["files"] as List<Map<String, Any>>
            for (entry in files) {
                val path = entry["path"] as String
                val expected = entry["sha256"] as String
                val from = File(source, path)
                if (!from.isFile) throw GradleException("Private test data file is missing: ${from.absolutePath}")
                verify(from, path, expected)
                copyVerified(from, File(projectRoot, path), expected)
                canonicalMed17Target(path)?.let { canonicalRel ->
                    copyVerified(from, File(projectRoot, canonicalRel), expected)
                }
            }
            stampFile.get().asFile.apply {
                parentFile.mkdirs()
                writeText("${files.size}\n")
            }
            logger.lifecycle("Private MED17 test data: ${files.size} files verified, $copied copied into the checkout.")
        } else {
            val message = "Private MED17 test data not found at ${source.absolutePath}. " +
                "Tests that need it will be skipped. Clone TracqiTechnology/me7-internal next to mxt, " +
                "or pass -PmxtInternalFixtures=/path/to/me7-internal."
            if (required.get()) throw GradleException(message)
            logger.warn("WARNING: $message")
        }

        if (a2lRequired.get() && (a2lSource == null || a2lFiles.isEmpty())) {
            throw GradleException("The private test data manifest has no A2L files.")
        }
        if (a2lSource != null && a2lTarget != null) {
            for (entry in a2lFiles) {
                val path = entry["path"] as String
                val from = File(a2lSource, path)
                val isLfsPointer = from.isFile && from.length() <= 1024 &&
                    from.useLines { it.firstOrNull() == "version https://git-lfs.github.com/spec/v1" }
                if (!from.isFile || isLfsPointer) {
                    if (a2lRequired.get()) {
                        throw GradleException(
                            "Private A2L test data is missing or still a Git LFS pointer: ${from.absolutePath}. " +
                                "Fetch the vag/a2l files with Git LFS in me7-internal."
                        )
                    }
                    continue
                }
                val expected = entry["sha256"] as String
                val to = File(a2lTarget, path)
                verify(from, to.relativeTo(projectRoot).invariantSeparatorsPath, expected)
                copyVerified(from, to, expected)
            }
        }
    }
}

tasks.named("processTestResources") { dependsOn(installPrivateTestData) }

// Local, test-only sidecar for the jpackage launcher. Do not package test resources
// (private logs) or put development copies of production classes on its class path.
tasks.register<Jar>("packagedReplayAgent") {
    group = "verification"
    dependsOn("testClasses")
    archiveFileName.set("replay-agent.jar")
    destinationDirectory.set(layout.buildDirectory.dir("acceptance"))
    val tests = sourceSets["test"].output
    from(tests.classesDirs)
    val extras = configurations["testRuntimeClasspath"] - configurations["runtimeClasspath"]
    inputs.files(extras)
    outputs.upToDateWhen { false } // manifest contains machine-specific absolute file URLs
    doFirst {
        val classPath = extras.files + requireNotNull(tests.resourcesDir)
        manifest.attributes(
            "Premain-Class" to "support.PackagedReplay",
            "Class-Path" to classPath.joinToString(" ") { it.toURI().toASCIIString() },
        )
    }
}
// PIT runs the same fast suite as `test`, so it needs the same private data (skipped when absent).
tasks.named("pitest") { dependsOn(installPrivateTestData) }

tasks.withType<Test>().configureEach {
    dependsOn(installPrivateTestData)
    systemProperty("mxt.requirePrivateTestData", requirePrivateTestData.get().toString())
}

tasks.register<Test>("privateA2lTest") {
    group = "verification"
    description = "Runs the hash-pinned A2L parser, ECU writer and UDS logging tests"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform {
        includeTags("private-a2l")
    }
    shouldRunAfter(tasks.named("test"))
}

tasks.register<Test>("internalFixtureTest") {
    group = "verification"
    description = "Runs the private, hash-pinned MED17 corpus: tuned BINs, DTC and big XDFs"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform {
        includeTags("internal-fixture")
    }
    shouldRunAfter(tasks.named("test"))
    doFirst {
        val root = file(internalFixtureRoot.get())
        check(root.isDirectory) {
            "Private fixture root does not exist: ${root.absolutePath}. " +
                "Pass -PmxtInternalFixtures=/path/to/me7-internal."
        }
        check(file("${root.absolutePath}/mxt-fixtures/med17-corpus-v1.json").isFile) {
            "Private MED17 manifest is missing under ${root.absolutePath}/mxt-fixtures."
        }
        systemProperty("mxt.internal.fixtures", root.absolutePath)
    }
}

val fetchContributedFixtures = tasks.register<Exec>("fetchContributedFixtures") {
    group = "verification"
    description = "Fetches and SHA-256-verifies public contributor fixtures into build/contributed-fixtures"
    commandLine("python3", "tools/fixtures/fetch_contributed.py")
}

tasks.register("releaseCheck") {
    group = "verification"
    description = "Pre-release self-check: unit + Funktionsrahmen E2E tests, contributed fixtures, full UI replay sweep, and private MED17 corpus"
    dependsOn(
        fetchContributedFixtures,
        tasks.named("test"),
        tasks.named("contributedFixtureTest"),
        tasks.named("replayTest")
    )
    if (requirePrivateTestData.get()) {
        dependsOn(tasks.named("internalFixtureTest"))
    }
    val testResultsRoot = layout.buildDirectory.dir("test-results")
    val screenshotsDir = layout.buildDirectory.dir("reports/ui-verification-screenshots")
    val scopeUsed = sweepScope
    val privateRequired = requirePrivateTestData
    doLast {
        data class SuiteSummary(val task: String, val files: Int, val tests: Int, val failures: Int, val errors: Int, val skipped: Int)
        fun summarize(taskName: String): SuiteSummary {
            val dir = testResultsRoot.get().dir(taskName).asFile
            val xmlFiles = dir.listFiles { f -> f.isFile && f.name.startsWith("TEST-") && f.name.endsWith(".xml") }
                ?.sortedBy { it.name }.orEmpty()
            val factory = javax.xml.parsers.DocumentBuilderFactory.newInstance()
            var tests = 0
            var failures = 0
            var errors = 0
            var skipped = 0
            for (xml in xmlFiles) {
                val root = factory.newDocumentBuilder().parse(xml).documentElement
                tests += root.getAttribute("tests").toIntOrNull() ?: 0
                failures += root.getAttribute("failures").toIntOrNull() ?: 0
                errors += root.getAttribute("errors").toIntOrNull() ?: 0
                skipped += root.getAttribute("skipped").toIntOrNull() ?: 0
            }
            return SuiteSummary(taskName, xmlFiles.size, tests, failures, errors, skipped)
        }

        val tiers = buildList {
            add(summarize("test"))
            add(summarize("contributedFixtureTest"))
            add(summarize("replayTest"))
            if (privateRequired.get()) add(summarize("internalFixtureTest"))
        }
        logger.lifecycle("============================================================")
        logger.lifecycle("MxT releaseCheck summary (sweepScope=${scopeUsed.get()}, requirePrivateTestData=${privateRequired.get()})")
        var totalTests = 0
        var totalSkipped = 0
        for (s in tiers) {
            check(s.tests > 0) { "releaseCheck tier '${s.task}' ran 0 tests!" }
            check(s.failures == 0 && s.errors == 0) {
                "releaseCheck tier '${s.task}' had failures=${s.failures}, errors=${s.errors}"
            }
            totalTests += s.tests
            totalSkipped += s.skipped
            logger.lifecycle("  %-24s %3d suites | %4d tests | %2d skipped | 0 failed".format(s.task, s.files, s.tests, s.skipped))
        }
        logger.lifecycle("  %-24s            | %4d tests | %2d skipped | 0 failed".format("TOTAL", totalTests, totalSkipped))
        val shotDir = screenshotsDir.get().asFile
        val shotCount = shotDir.listFiles { f -> f.isFile && f.extension == "png" }?.size ?: 0
        if (shotCount > 0) {
            logger.lifecycle("  UI screenshots: $shotCount PNGs in ${shotDir.absolutePath}")
        }
        logger.lifecycle("  (For exhaustive every-map-of-every-BIN writes, also run: ./gradlew binSweepTest -PsweepScope=full)")
        logger.lifecycle("============================================================")
    }
}

tasks.register<JavaExec>("screenshots") {
    dependsOn(installPrivateTestData)
    mainClass.set("ScreenshotHarnessKt")
    classpath = screenshotsSourceSet.runtimeClasspath
    workingDir = projectDir
    systemProperty("mxt.appDataDir", layout.buildDirectory.dir("screenshot-app-data").get().asFile.absolutePath)
    // -Pscreenshots.out=<dir> and -Pscreenshots.theme=dark|light; defaults write the
    // committed documentation/images in the dark theme.
    providers.gradleProperty("screenshots.out").orNull?.let { systemProperty("screenshots.out", it) }
    providers.gradleProperty("screenshots.theme").orNull?.let { systemProperty("screenshots.theme", it) }
}

tasks.register<JavaExec>("cli") {
    mainClass.set("cli.MxTCliKt")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = projectDir
    standardInput = System.`in`
    // GraalVM Truffle needs module opens for XDF formula evaluation
    jvmArgs = listOf(
        "--add-opens", "java.base/java.lang=ALL-UNNAMED",
        "--add-opens", "java.base/java.nio=ALL-UNNAMED",
        "--add-opens", "java.base/java.io=ALL-UNNAMED",
        "--add-opens", "java.base/java.util=ALL-UNNAMED"
    )
}

tasks.register<JavaExec>("mcp") {
    group = "application"
    description = "Run the TracQi MxT stdio JSON-RPC 2.0 MCP server (use ./gradlew -q --console=plain mcp)"
    mainClass.set("agent.MxTMcpMainKt")
    classpath = sourceSets["main"].runtimeClasspath
    workingDir = projectDir
    standardInput = System.`in`
    systemProperty("java.awt.headless", "true")
    jvmArgs = listOf(
        "--add-opens", "java.base/java.lang=ALL-UNNAMED",
        "--add-opens", "java.base/java.nio=ALL-UNNAMED",
        "--add-opens", "java.base/java.io=ALL-UNNAMED",
        "--add-opens", "java.base/java.util=ALL-UNNAMED"
    )
}

val generatedVersionResources = layout.buildDirectory.dir("generated/versionResources")
sourceSets.main {
    resources.srcDir(generatedVersionResources)
}

tasks.register("generateVersionFile") {
    val outputFile = generatedVersionResources.map { it.file("version.txt") }
    inputs.property("appVersion", appVersion)
    outputs.file(outputFile)
    doLast {
        outputFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText(appVersion)
        }
    }
}

tasks.named("processResources") { dependsOn("generateVersionFile") }

// Compose Desktop's packageUberJar* tasks unpack dependency JARs with DuplicatesStrategy.EXCLUDE,
// which would drop all but the first :ecu-* subproject's META-INF/services/ecu.api.EcuModule.
// Merge every :ecu-* provider descriptor into one file for uber-JAR packaging.
val ecuModuleProjects = listOf(":ecu-me7", ":ecu-med17", ":ecu-med9", ":ecu-motronic")
val mergedEcuServicesDir = layout.buildDirectory.dir("generated/uberJarServices")
val mergeEcuServiceFiles = tasks.register("mergeEcuServiceFiles") {
    val serviceFiles = ecuModuleProjects.map { path ->
        project(path).file("src/main/resources/META-INF/services/ecu.api.EcuModule")
    }
    inputs.files(serviceFiles)
    val outFile = mergedEcuServicesDir.map { it.file("META-INF/services/ecu.api.EcuModule") }
    outputs.file(outFile)
    doLast {
        val lines = serviceFiles
            .filter { it.isFile }
            .flatMap { it.readLines() }
            .map { it.trim() }
            .filter { it.isNotEmpty() && !it.startsWith("#") }
            .distinct()
        check(lines.size == ecuModuleProjects.size) {
            "Expected ${ecuModuleProjects.size} EcuModule ServiceLoader entries, found ${lines.size}: $lines"
        }
        outFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText(lines.joinToString("\n", postfix = "\n"))
        }
    }
}

tasks.matching { it.name.startsWith("packageUberJar") }.configureEach {
    dependsOn(mergeEcuServiceFiles)
    if (this is org.gradle.jvm.tasks.Jar) {
        val mergedRoot = mergedEcuServicesDir.get().asFile.absolutePath
        eachFile {
            if (path == "META-INF/services/ecu.api.EcuModule" &&
                !file.absolutePath.startsWith(mergedRoot)
            ) {
                exclude()
            }
        }
        from(mergedEcuServicesDir)
    }
}

compose.desktop {
    application {
        mainClass = "MainKt"

        // GraalVM Truffle needs module opens on stock Temurin JDK
        jvmArgs += listOf(
            "--add-opens", "java.base/java.lang=ALL-UNNAMED",
            "--add-opens", "java.base/java.nio=ALL-UNNAMED",
            "--add-opens", "java.base/java.io=ALL-UNNAMED",
            "--add-opens", "java.base/java.util=ALL-UNNAMED",
        )

        nativeDistributions {
            targetFormats(TargetFormat.Dmg, TargetFormat.Msi, TargetFormat.Deb)
            packageName = "MxT"
            packageVersion = pkgVersion
            description = "Mx Tuner — Motronic ECU Calibration Tool"

            includeAllModules = true

            macOS {
                bundleID = "com.tracqi.mxt"
                iconFile.set(project.file("src/main/resources/icons/icon.icns"))
            }

            windows {
                upgradeUuid = "e4a5b6c7-d8e9-4f0a-b1c2-d3e4f5a6b7c8"
                msiPackageVersion = msiVersion
                iconFile.set(project.file("src/main/resources/icons/icon.ico"))
                // jpackage creates no launcher shortcuts by default — opt in explicitly.
                menu = true          // Start Menu entry
                menuGroup = "MxT"    // grouped under a MxT folder
                shortcut = true      // Desktop shortcut
                dirChooser = true    // allow choosing install directory
            }

            linux {
                iconFile.set(project.file("src/main/resources/icons/icon.png"))
                // Like Windows, the .deb registers no app-menu entry unless opted in.
                shortcut = true
                menuGroup = "MxT"
                appCategory = "Utility"
            }
        }
    }
}

// Public contributor fixtures are downloaded and hash-verified separately.
tasks.register<Test>("contributedFixtureTest") {
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("contributed-fixture") }
    shouldRunAfter(tasks.named("test"))
    mustRunAfter("fetchContributedFixtures")
}

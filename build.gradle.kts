import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import java.security.MessageDigest

plugins {
    kotlin("jvm")
    kotlin("plugin.serialization")
    id("org.jetbrains.kotlin.plugin.compose")
    id("org.jetbrains.compose")
}

val appVersion = project.property("app.version") as String
val pkgVersion = project.findProperty("pkg.version") as String?
    ?: appVersion.replace(Regex("-.*"), "")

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

@Suppress("DEPRECATION")
dependencies {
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

    // Coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core:1.10.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-swing:1.10.1")

    // Serialization
    implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.8.1")

    // Kept from original project
    implementation("org.apache.commons:commons-math3:3.6.1")
    implementation("org.apache.commons:commons-csv:1.8")
    implementation("org.graalvm.js:js:22.3.4")
    implementation("org.graalvm.js:js-scriptengine:22.3.4")
    implementation("org.jdom:jdom2:2.0.6.1")

    // Serial port communication (native KWP2000/UDS logger)
    implementation("com.fazecast:jSerialComm:2.10.4")

    // Removed: jfreechart, rxjava, flatlaf, flatlaf-intellij-themes

    // Testing
    testImplementation(kotlin("test"))
    testImplementation(kotlin("test-junit5"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.10.2")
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
    systemProperty("mxt.appDataDir", layout.buildDirectory.dir("test-app-data").get().asFile.absolutePath)
}

tasks.named<Test>("test") {
    useJUnitPlatform {
        excludeTags("internal-fixture", "contributed-fixture", "replay", "bin-sweep")
    }
}

// Real-wiring end-to-end tests: session-replay harness and bug zoo
// (src/test/kotlin/replay, src/test/kotlin/zoo) plus the guardrails E2E tests.
// They start the app's real background parsers (XdfParser.init(), BinParser.init(),
// ...), load real XDF/BIN files through the file preferences, drive the Compose UI,
// and verify bytes on disk and re-parsed values after a write. The parsers stay
// live for the rest of the JVM, so they run in their own task instead of beside
// tests that inject parser state directly. Set MXT_REPLAY_STRICT=true to fail on
// missing fixtures.
tasks.register<Test>("replayTest") {
    group = "verification"
    description = "Replays real XDF/BIN/log sessions through the app's real wiring"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    // -PreplayTag=replay-windows narrows the run to the tests the Windows CI job needs.
    useJUnitPlatform { includeTags(providers.gradleProperty("replayTag").getOrElse("replay")) }
    // -PreplayShard=1|2 splits the PR replay job: shard 1 runs the slow classes listed
    // here, shard 2 excludes the same list, so a new class always lands in shard 2.
    providers.gradleProperty("replayShard").orNull?.let { shard ->
        val slow = listOf(
            "replay/ConfigurationW6ReplayTest", "replay/ClosedOpenLoopW8ReplayTest",
            "replay/TunerSession404eTest", "replay/InjectionW7ReplayTest",
            "replay/Me7SessionW5ReplayTest", "replay/LdrpidW4ReplayTest",
        ).flatMap { listOf("$it.class", "$it\$*.class") }
        when (shard) {
            "1" -> include(slow)
            "2" -> exclude(slow)
            else -> throw GradleException("replayShard must be 1 or 2, not '$shard'")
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

// Whole-BIN sweep (src/test/kotlin/replay/BinSweepTest.kt): every map of every real
// XDF/BIN pair gets a no-change write and an edit-write-reopen through BinWriter.
// -PsweepScope=quick (default, pull requests) runs one pair per platform;
// -PsweepScope=full (pushes to master) runs every pair, tuned BINs included.
// The real-wiring samples (WiringSampleTest, tag "replay") read the same scope.
val sweepScope = providers.gradleProperty("sweepScope").orElse("quick")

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
}

val internalFixtureRoot = providers.gradleProperty("mxtInternalFixtures")
    .orElse(layout.projectDirectory.dir("../me7-internal").asFile.absolutePath)

// The MED17 XDFs, stock BINs and Dyno Spectrum logs the regular suite reads are
// private (TracqiTechnology/me7-internal, mxt-fixtures/med17-test-data). This task
// checks each file against tools/private-test-data/med17-test-data-v1.json and
// copies it to the path the tests read (all of them are git-ignored). Without the
// private checkout, tests that need the data are skipped; with
// -PrequirePrivateTestData=true (same-repo CI) a missing file fails the build.
val requirePrivateTestData = providers.gradleProperty("requirePrivateTestData")
    .map { it.toBoolean() }
    .orElse(false)

val installPrivateTestData = tasks.register("installPrivateTestData") {
    group = "verification"
    description = "Copies the private MED17 test data from me7-internal into this checkout (hash-checked)"
    val rootPath = internalFixtureRoot
    val required = requirePrivateTestData
    val manifestFile = layout.projectDirectory.file("tools/private-test-data/med17-test-data-v1.json").asFile
    val projectRoot = layout.projectDirectory.asFile
    val stampFile = layout.buildDirectory.file("private-test-data-verified.stamp")
    inputs.file(manifestFile)
    inputs.property("root", rootPath)
    inputs.property("required", required)
    outputs.file(stampFile)
    @Suppress("UNCHECKED_CAST")
    val configuredManifest = if (manifestFile.isFile) {
        groovy.json.JsonSlurper().parse(manifestFile) as Map<String, Any>
    } else null
    val configuredSource = configuredManifest?.let { File(rootPath.get(), it["source"] as String) }
    if (configuredSource != null && configuredSource.isDirectory) {
        @Suppress("UNCHECKED_CAST")
        val configuredFiles = configuredManifest["files"] as List<Map<String, Any>>
        inputs.files(configuredFiles.map { File(configuredSource, it["path"] as String) })
        outputs.files(configuredFiles.map { File(projectRoot, it["path"] as String) })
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

        @Suppress("UNCHECKED_CAST")
        val manifest = groovy.json.JsonSlurper().parse(manifestFile) as Map<String, Any>
        val source = File(rootPath.get(), manifest["source"] as String)
        if (!source.isDirectory) {
            val message = "Private MED17 test data not found at ${source.absolutePath}. " +
                "Tests that need it will be skipped. Clone TracqiTechnology/me7-internal next to mxt, " +
                "or pass -PmxtInternalFixtures=/path/to/me7-internal."
            if (required.get()) throw GradleException(message)
            logger.warn("WARNING: $message")
            return@doLast
        }

        @Suppress("UNCHECKED_CAST")
        val files = manifest["files"] as List<Map<String, Any>>
        var copied = 0
        for (entry in files) {
            val path = entry["path"] as String
            val expected = entry["sha256"] as String
            val from = File(source, path)
            if (!from.isFile) throw GradleException("Private test data file is missing: ${from.absolutePath}")
            val actual = sha256(from)
            if (actual != expected) {
                throw GradleException(
                    "Private test data hash mismatch for $path: expected $expected, found $actual " +
                        "(${from.absolutePath}). Update me7-internal, or review the manifest change."
                )
            }
            val to = File(projectRoot, path)
            if (!to.isFile || sha256(to) != expected) {
                to.parentFile.mkdirs()
                from.copyTo(to, overwrite = true)
                copied++
            }
        }
        stampFile.get().asFile.apply {
            parentFile.mkdirs()
            writeText("${files.size}\n")
        }
        logger.lifecycle("Private MED17 test data: ${files.size} files verified, $copied copied into the checkout.")
    }
}

tasks.named("processTestResources") { dependsOn(installPrivateTestData) }

tasks.withType<Test>().configureEach {
    dependsOn(installPrivateTestData)
    systemProperty("mxt.requirePrivateTestData", requirePrivateTestData.get().toString())
}

tasks.register<Test>("internalFixtureTest") {
    group = "verification"
    description = "Runs the private, hash-pinned MED17 tuned-BIN corpus"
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

tasks.register<JavaExec>("screenshots") {
    dependsOn(installPrivateTestData)
    mainClass.set("ScreenshotHarnessKt")
    classpath = sourceSets["main"].runtimeClasspath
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
                iconFile.set(project.file("src/main/resources/icons/icon.ico"))
                // jpackage creates no launcher shortcuts by default — opt in explicitly.
                menu = true          // Start Menu entry
                menuGroup = "MxT"    // grouped under a MxT folder
                shortcut = true      // Desktop shortcut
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
}

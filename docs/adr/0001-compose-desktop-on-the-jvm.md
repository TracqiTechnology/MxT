# ADR 0001: Kotlin on the JVM with Compose Desktop

- Status: Accepted (recorded retroactively 2026-12-14)
- Date: 2026-02-12 (commit 458241dd)

## Context

Until 2026-02-12 the application (then ME7Tuner) was Java built with Maven. Commit `458241dd` ("Migrate from Java Swing to Kotlin + Compose Multiplatform Desktop") lists what changed:

- build system: Maven to Gradle with the Compose Multiplatform plugin,
- language: Java to Kotlin in all layers,
- UI: Java Swing and JFreeChart to Compose Desktop and Material 3,
- reactive types: RxJava `BehaviorSubject`/`PublishSubject` to Kotlin `StateFlow`/`SharedFlow`,
- theming: FlatLaf Arc Dark to a Material 3 `darkColorScheme`,
- charts: JFreeChart to custom Compose `Canvas` charts,
- CI: from Maven to Gradle.

The commit message does not say why the rewrite was done.

## Decision

The application is a Kotlin program on JDK 17 that renders with Compose Desktop and Material 3, builds with Gradle, and uses coroutines and `StateFlow` for reactive state.

- Plugins: `kotlin("jvm")`, serialization, the Compose compiler plugin and `org.jetbrains.compose` (`build.gradle.kts:4-9`). Versions are pinned in `gradle.properties` (`kotlin.version=2.2.20`, `compose.version=1.10.1`).
- Java 17 source and target, `jvmToolchain(17)` (`build.gradle.kts:20-27`).
- UI: `compose.material3` (`build.gradle.kts:44`). A TracQi token layer was later mapped onto the Material roles (`2d623c25`, "Apply the TracQi design system to MxT"; see [design-system/overview.md](../design-system/overview.md)).
- State: coroutines and `StateFlow` (`build.gradle.kts:48-49`).
- Libraries kept from the Java code base, including GraalVM JS (`build.gradle.kts:54-59`). The JFreeChart, RxJava and FlatLaf dependencies are gone (`build.gradle.kts:64`).

## Consequences

- The JVM is a hard runtime requirement. `1dc3e6d8` records the failure it produces: a bare JAR started on an old Java 8 JRE shows "A Java Exception has occurred", because the bytecode targets Java 17.
- GraalVM Truffle needs `--add-opens` flags on a stock Temurin JDK. They are set for the packaged app, the `cli` task and `replayTest` (`build.gradle.kts:126-131`, `build.gradle.kts:331-336`). A bare JAR lacks them (`1dc3e6d8`).
- CI builds depend on the platform-specific Compose artifact so the uber JAR bundles the right Skiko natives (`build.gradle.kts:31-43`).
- The core services are Kotlin `object` singletons (`BinParser`, `src/main/kotlin/data/parser/bin/BinParser.kt:29`; `BinWriter`, `src/main/kotlin/data/writer/BinWriter.kt:43`; `ProfileManager`, `src/main/kotlin/data/profile/ProfileManager.kt:61`). Tests therefore run each Gradle fork as its own JVM and replace the preferences factory (`build.gradle.kts:74-87`).
- The Compose UI tests and the real-wiring tests need a display; Linux runs wrap Gradle in `xvfb-run` (`.github/workflows/release.yml:47`, [TESTING.md](../../TESTING.md)).

Rationale not recorded: why Compose Desktop was chosen over the other JVM or native UI options, and why the Java code was rewritten rather than ported in place.

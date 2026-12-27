# MxT

MxT is a Compose Desktop (Kotlin, JDK 17) calibration and log-analysis tool for Bosch ECUs. Platforms:
ME7 (stable), MED17 (beta), Motronic 3.8x-5.9x and MED9 (alpha). It reads TunerPro XDF definitions with
BIN files and WinOLS KP files.

## Doc map

The canonical agent skills read [docs/doc-map.md](docs/doc-map.md) first. It points to the testing guide,
domain documentation, design system and tools.

## Build and test

- `./gradlew test`: fast regression suite
- `./gradlew replayTest`: real-wiring end-to-end tests (on Linux, `xvfb-run -a ./gradlew replayTest`)
- `./gradlew contributedFixtureTest`: public contributor fixtures (fetch with `python3 tools/fixtures/fetch_contributed.py`)
- `./gradlew internalFixtureTest`: private MED17 corpus, maintainers only. `~/.gradle/gradle.properties` says where it is
  (`mxtInternalFixtures`): don't add `-PmxtInternalFixtures=...` to this or any other command
- `./gradlew screenshots`: regenerate `documentation/images/`
- `./gradlew packageUberJarForCurrentOS`: build the uber JAR

## Rules

The rules for coding agents are in [CLAUDE.md](CLAUDE.md); read [TESTING.md](TESTING.md) before writing or
changing any test.

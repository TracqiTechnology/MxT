# ADR 0006: Native installers plus an uber JAR; stable releases are manual, master-only drafts

- Status: Accepted (recorded retroactively 2026-12-14)
- Date: 2026-02-27 (commit 12cf694e, move to GitHub Actions); later rules dated below

## Context

MxT is a desktop application for tuners who are not necessarily developers, on Windows, macOS and Linux ([ADR 0001](0001-compose-desktop-on-the-jvm.md)). `12cf694e` replaced a single-runner CircleCI pipeline with GitHub Actions matrix builds "that produce native installers for macOS (DMG), Windows (MSI), Linux (DEB + tar.gz), and a cross-platform uber JAR".

## Decision

**What is built.**

- Compose's `nativeDistributions` targets `Dmg`, `Msi` and `Deb` with `includeAllModules = true` and per-OS icons and shortcuts (`build.gradle.kts:338-362`). `5e4c6538` records why all modules are included: jlink's minimal module detection missed `java.scripting` (GraalVM JS) and `java.prefs`, which caused "Failed to launch JVM" on Windows.
- Each OS runner builds its own uber JAR, because a JAR built on Linux bundles only the Linux Skiko natives (`5e4c6538`; `release.yml:117`, `:146`, `:183`). On CI the Compose platform artifact is chosen explicitly (`build.gradle.kts:31-43`).
- Windows also ships a portable ZIP and Linux a tar.gz made with `createDistributable` (`release.yml:154-159`, `:185-191`). `1dc3e6d8` records the reason for the ZIP: Windows users ran the bare JAR on a stale Java 8 JRE and hit "A Java Exception has occurred", and a bare JAR lacks the `--add-opens` flags that only the native launchers carry.
- macOS ships arm64 only (`release.yml:122`): "GitHub removed macos-13 runners in Dec 2025. Ship ARM64 DMG only; Intel users can use the cross-platform uber JAR" (`da185497`).
- `build.gradle.kts` has no code-signing or notarization settings; the macOS block sets only `bundleID` and the icon (`build.gradle.kts:346-349`).

**Versions.**

- The release version is the greater of the latest stable tag with its patch incremented and `app.version` in `gradle.properties`, which acts as a manual floor for minor and major bumps (`release.yml:81-101`; `0b96ea49`, `8c804340`). `-beta` tags are ignored when finding the latest stable tag.
- The package version strips any pre-release suffix (`build.gradle.kts:11-13`).

**Channels.**

- A push to `develop` builds a beta and publishes a GitHub pre-release tagged with a `-beta.N` version, replacing earlier betas (`.github/workflows/pre-release.yml:3-5`, `:64-90`, `:207-232`, `:250-257`; introduced with `682167e3`, "beta builds on develop branch pushes").
- A stable release runs only by manual dispatch on `master` (`release.yml:3-4`, `:14-22`). It requires the regression suite and public contributor fixtures (`release.yml:32-63`), and the private MED17 corpus through a read-only deploy key (`release.yml:48-51`, `:65-69`; the private corpus entered the tests in `d0a3d391`). All three platform builds run only after those pass (`release.yml:104`, `:132`, `:170`).
- The result is a **draft** GitHub release pinned to the tested commit (`target_commitish: ${{ github.sha }}`, `draft: true`, `release.yml:217-225`). A person inspects the assets, smoke-tests the package and publishes with `gh release edit <tag> --draft=false --latest` ([release.md](../../release.md)). The draft, the pinned commit and the contributor-fixture gate were added together in `e80501a0`.
- Package jobs prefer an idle self-hosted macOS runner and fall back to GitHub-hosted `macos-latest` (`release.yml:24-30`, `.github/workflows/select-runner.yml`). `659ba082` gives the reason: hosted macOS minutes are billed at ten times the base rate.

## Consequences

- Releases are slow and deliberate: nothing is published without a person reading the draft. A merge to `master` does not release; `12cf694e` described the earlier, automatic design ("Merges that don't bump the version are idempotent no-ops"), which `0b96ea49` replaced with automatic patch bumps and `e80501a0` replaced with drafts.
- Release gating needs secrets the public CI does not have: `ME7_INTERNAL_DEPLOY_KEY` for the private corpus. Secrets never reach fork pull requests, so those tests are skipped there (`.github/workflows/pull-request.yml:38-44`).
- No code signing or notarization is configured in `build.gradle.kts` or in any workflow under `.github/`. `release.md` does not say how users are expected to get past the macOS and Windows unsigned-app warnings.
- Intel macOS users have only the uber JAR, and every JAR user needs Java 17.
- `release.md` and `release.yml` must change together; the release steps are documented only there.

Rationale not recorded: why drafts pinned to a commit and the private-corpus gate were added (`e80501a0` has no message body; [release.md](../../release.md) describes the steps but not the reason), why signing is not configured, and why `develop` and `master` are separate release channels.

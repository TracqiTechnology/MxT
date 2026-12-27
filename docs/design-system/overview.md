# Design system: overview

MxT's look is the TracQi design system, written as Compose Desktop code. There is no separate
stylesheet or token file: the Kotlin sources below are the system, and the other files in this
directory describe them.

| Concern | Source |
|---|---|
| Colour tokens, fonts, type styles | `src/main/kotlin/ui/theme/TqTokens.kt` |
| Shared dimensions | `src/main/kotlin/ui/theme/MxtDimens.kt` |
| Theme entry point, Material role mapping, Material shapes | `src/main/kotlin/ui/theme/MxTTheme.kt` |
| Chart series colours | `src/main/kotlin/ui/theme/ChartColors.kt` |
| Components (`ui.components.tq`) | `src/main/kotlin/ui/components/tq/` |
| Bundled fonts and their OFL texts | `src/main/resources/fonts/` |
| Reference composition of every component | `ComponentGallery` in `src/screenshots/kotlin/ScreenshotHarness.kt` (captured to `documentation/images/components/`) |

## How the theme is applied

- `MxTTheme(darkTheme = true) { ... }` wraps each window the app opens (`src/main/kotlin/Main.kt`: the license dialog, the feature-stability dialog and `MxTApp`). It
  provides `LocalTqColors` and `LocalTqTypography`, sets a Material 3 `MaterialTheme` whose colour
  scheme, typography and shapes are derived from the tokens, and sets
  `LocalMinimumInteractiveComponentSize` to 44 dp.
- The app runs in the dark theme. Light is reachable only through the `darkTheme` parameter: the
  screenshot harness (`-Pscreenshots.theme=light`) and tests use it.
- A composable used without `MxTTheme` reads the dark token set (`LocalTqColors` defaults to
  `TqDarkColors`), so tests that omit the wrapper still render dark.
- Read tokens with `TqTheme.colors` and `TqTheme.typography` inside composables. Inside
  `remember {}` blocks, `DrawScope` lambdas and helpers that cannot call a composable getter, capture
  `val tq = TqTheme.colors` first and use the `TqColors` extension properties in `ChartColors.kt`.

## Look in brief

- Dark ground `tq-bg` with a 32 px engineering grid and a violet glow at the top-right
  (`ScreenGround`).
- Cards are plates: a vertical plate-1 to plate-2 gradient, a 1 px gradient border, and two cut
  corners (top-left and bottom-right, 14 px). Chips use the same cut at 5 px.
- Buttons, inputs, switches, segmented controls and the nav indicator are pills. The navigation rail is 248 dp wide.
- Map cells use tabular mono numerals. Hand edits use bold amber text, an inset outline, a count and Reset.
- Amber (`amber`) is the brand and primary action colour; violet (`violet`) marks selection and
  the active location.
- Three bundled families: Chakra Petch for headings and big numbers, Schibsted Grotesk for body
  text, JetBrains Mono for labels, buttons, table numbers, kickers and chips.
- Feature tiers are drawn as chips: `StabilityBadge` shows BETA (warn) and ALPHA (bad); STABLE shows
  nothing.

## Files in this directory

- [tokens.md](tokens.md): colour, chart, font, type, shape and spacing values.
- [components.md](components.md): the `ui.components.tq` components and shared components built on them.
- [usage-notes.md](usage-notes.md): rules for building screens, themes in tests and screenshots.

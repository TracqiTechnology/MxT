# MxT refresh handoff

This is the public reference bundle for the December 27, 2026 MxT refresh. It contains the prototype, design system and companion documents cleared for the public repository. The private implementation handoff and supporting files flagged in the publication review are omitted.

## Prototype pages and checks

The full-page prototype screenshots are not in the repository. Use these files to inspect the pages:

- Open [Prototype.dc.html](prototype/Prototype.dc.html) in the design canvas runtime for the interactive pages. The HTML requires that runtime.
- Read the page definitions in [prototype/src/](prototype/src/) and the expected behaviors in [prototype/checks/](prototype/checks/). From `prototype/checks/`, run `sh run-all.sh` with Node 18 or newer. Run `node walk.js s4` for a text walkthrough with page names, draft state and write actions. Other car IDs are listed in [walk.js](prototype/checks/walk.js).
- From `prototype/`, run `python3 build.py` to rebuild the Node harness and write the canvas HTML to `prototype/built/`. The prototype uses invented data for examples.

## Design system and companion documents

Start with the [design system README](design-system/README.md). Each component includes a `preview.html` that opens in a regular browser. The design files include [tokens](design-system/tokens.json), [Compose tokens](design-system/compose/MxtTokens.kt) and [brand assets](design-system/assets/files/README.md).

The December 27 design uses one action in the write band. Rail dots show which steps have work waiting. Finishing a draft and importing its logs belong to the same revision workflow.

The [companion documents](docs/) cover the simulator, Throttle Handoff and the documentation refresh. The [documentation snapshot](docs/docs-refresh-2/README.md) records proposals from an earlier version of the app. Use the repository's [doc map](/docs/doc-map.md) for the maintained guides, current workflow and Compose design system.

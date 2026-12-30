# Release

## Beta

A push to `develop` builds a beta, one at a time: merges that land during a build
go into the next beta together. The previous beta stays in place until the
regression suite, private MED17 corpus, three platform builds and Windows
Verification pass on the pushed commit. Windows replay shard 2 requires
results for the ME7 and MED17 workflows, customer feedback and fuel trim
replays. Missing reports, missing cases or skipped tests block publication.
The publisher takes packages only from the three platform builds.

## Stable

1. Merge the release changes into `master` with the required PR checks passing.
2. Run `gh workflow run release.yml --ref master`. The workflow calculates the
   next patch version from the latest stable tag (with `app.version` as a floor).
3. Require the regression suite, public contributor fixtures, private MED17
   corpus, Windows Verification and all three platform package builds to pass.
   The private corpus uses the read-only `ME7_INTERNAL_DEPLOY_KEY` secret to access `me7-internal`.
4. Inspect the draft release assets and smoke-test the packaged application.
   Confirm the release points to the workflow's tested commit and describe any
   remaining platform or fixture limitations in its notes.
5. Publish the checked draft with `gh release edit <tag> --draft=false --latest`.

The workflow creates a draft pinned to its source commit; successful packaging
does not publish it automatically.

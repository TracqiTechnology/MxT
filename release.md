# Release

## Beta

Our release checks start `pre-release.yml` once a night, on the newest commit of
`develop`. To publish a beta at another time, run
`gh workflow run pre-release.yml --ref develop`. The previous beta stays in place
until all of this has passed on that commit:

- the tests that `develop` runs after a merge (`pull-request.yml` and
  `real-files.yml`). The beta waits for them. When one failed there is no beta:
  fix `develop` first. Windows replay shard 2 requires results for the ME7 and
  MED17 workflows, customer feedback and fuel trim replays. Missing reports,
  missing cases or skipped tests fail it;
- the release part of Windows Verification: the installed app, the installer,
  the BIN sweep, the Swedish unit suite and the screenshots;
- the past bugs whose replays can have changed since the last beta;
- the three platform builds.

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

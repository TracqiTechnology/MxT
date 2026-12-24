# ME7 datalogs

Only the 13 logs the tests name are tracked here (92 MB):

- `me7/log_typical_20180722_131032.csv`
- `me7/log_typical_20181230_101420.csv` (recorded with `ziet/zeitronix.csv`: the one real Open Loop pair)
- `me7/log_typical_20190105_094614.csv`
- `me7/log_typical_20190120_150427.csv`
- `me7/log_typical_20190623_172212.csv`
- `me7/log_typical_20190714_085416.csv`
- `me7/log_typical_20200825_141742.csv`
- `me7/log_typical_20200829_210803.csv`
- `me7/log_typical_20200906_111205.csv`
- `me7/log_typical_20200922_105012.csv`
- `me7/log_typical_20201016_211141.csv`
- `me7/me7logger.csv`
- `ziet/zeitronix.csv`

The full corpus (418 logs, 2.1 GB) moved to the private `me7-internal` repository
under `mxt-fixtures/me7-datalogs/` in December 2026. It is still in this
repository's git history; nothing was rewritten. Nothing in the test suite needs
anything beyond the files above. `ScreenshotHarness` loads every log in `me7/`, so
it shows more data with the full set but runs without it.

To work with the full set, sparse-checkout just that folder and copy it over this
checkout (git-ignored, so it won't be committed):

```shell
git clone --filter=blob:none --sparse git@github.com:TracqiTechnology/me7-internal.git
cd me7-internal && git sparse-checkout set mxt-fixtures/me7-datalogs
cp -R mxt-fixtures/me7-datalogs/example/ /path/to/mxt/example/
```

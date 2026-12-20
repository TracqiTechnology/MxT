# Canonical Stock Binaries and ECU Definitions

Canonical stock calibration binaries and tuning-complete ECU definitions for MxT. Only stock binaries (plus the ME7 5120 / 16-bit KFZW base variant) and sufficiently defined XDFs belong here; OTS tunes, superseded definitions, and test-only fixtures remain under `example/`.

## Layout

### `me7/` (tracked in git)

Bosch ME7.1 — Audi B5 S4 2.7T (`8D0907551M-0002`, 1024 KB).

| File | Description | SHA-256 |
|---|---|---|
| `8D0907551M-0002.bin` | Pure stock `8D0907551M-0002` binary (ME7 checksums: 68/68 valid) | `630841ee0f26224d5e7e25e786e5071ba9cd88f063b1c16d74ed50a95fb26c13` |
| `8D0907551M-0002.xdf` | Dedicated DAMOS-verified stock definition (189 tables, 241 constants — exact 1× Bosch conversions, 8-bit `KFZW`/`KFZW2` at `0x100FF`, `KFMDS`/`KFDZK`/`KFSWKFZK`/`KLAF`, zero duplicate 5120/16-bit collisions) | `6e28dc95547651856ce40ee71152cbfceb9d376db29346a7cc0fd889c441906f` |
| `8D0907551M-0002-5120-16bit-kfzw.bin` | Stock MAP 5120 conversion (including `DLUL`, `EDLDRP`, `UMDYLDR`, exact `DSLGRAD`) + 16-bit `KFZW`/`KFZW2` load-axis patch; checksums verified 68/68 valid via `bin/mxt-me7sum` | `caae1ebed68f3736c3788401e1cf6a2190d509778cf1c90a33abfa3c9cbf8ab3` |
| `8D0907551M-0002-5120-16bit-kfzw.xdf` | Dedicated DAMOS-verified 5120 + 16-bit KFZW definition (194 tables, 249 constants — 16-bit `KFZW`/`KFZW2` at `0x10032`, exact power-of-2 5120 equations on every rescaled map & axis including `KFURL` `0.15/65536`, `KFPRG`, `KFLDIMX`, `KFLDIOPU`, `KFLDRQ2`, `KFDLULS`, `FRLFSDP`, `DPUPS`, `KVLAD`, `LADFIL`, `KISRM`, `FHOKH`, `DSLGRAD`/`DSLOFS`, zero duplicates) | `6ae88459ed3cd0afa3bfa18ff70a373fbec6799f68f0b4aa9f48b3814db67fde` |

### `med9/` (tracked in git)

Bosch MED9.1 — VW Golf V GTI 2.0 TFSI EA113 (`1K0907115S` / `0261S02509`, 2048 KB).

| File | Description | SHA-256 |
|---|---|---|
| `1K0907115S_STOCK.bin` | Stock MED9.1 binary (`1K0907115S`, `D915A_44D000`) | `7f2480ddbb0398386d3122192f64736afb9285207f76843c1809a16f0bea818c` |
| `1K0907115S.xdf` | DAMOS-enhanced definition (81 tables covering `KRKATE`, `MSHFMTPH`, `KFKHFM`, `KFMIOP`, `KFMIRL`, `KFZW`/`KFZW2` switch maps, `KFZWOP`/`KFZWOP2`, `KFVPDKLD`, `WDKUGDN`, `KFLDRL`, `KFLDIMX`, `KFLDHBN`, `LAMFA`, `LDXRN`, HPFP/LPFP, and rev limits) | `dd0473789abad7650124a231875e0fdbdb7ca1067360e6e5d1909c54ad4ba845` |

### `med17/` (git-ignored, synced from private `me7-internal`)

Bosch MED17.1.62 — Audi RS3 8V / TTRS 8S 2.5T EA855 EVO (`404A`, `404E`, `404G`, `404H`, `404J`, `404L` stock binaries + `*_normal.xdf` definitions; no OTS tunes or DTC-only XDFs).

These files are private and live in `TracqiTechnology/me7-internal` (`mxt-fixtures/med17-test-data`). Run:

```sh
./gradlew installPrivateTestData
```

(or pass `-PmxtInternalFixtures=/path/to/me7-internal`) to populate `binaries/med17/` with SHA-256 verification against `tools/private-test-data/med17-test-data-v1.json`.

## Excluded Platforms

- **ME7.5**: No sufficiently defined stock VAG ME7.5 BIN + XDF pair is available yet (`me7-internal` has A2Ls and a single raw `.hex` without an XDF; the contributed `VVT16.bin` / `2350WRHJ.xdf` fixture is a modified Volvo ME7.0.1 file).
- **Motronic 3.8.3 (`06A906018CG`)**: Excluded because `06A906018CG.xdf` currently defines only `MLHFM` (1 table).

# WinOLS KP Format Support

> **Status:** Full multi-series KP container parsing (`1xx` V1 inline, `245`-class V2 hybrid, `2xx`/`3xx` V2, and `5xx`/`8xx` WinOLS 5) + legacy heuristic fallback (`KpHintParser`) implemented.
> **References:** `example/me7/kp/8D0907551M-20190711.kp`, `example/me7/kp/8D0907551M-20190711.csv`, and the public format notes at https://github.com/nyetlabs/xdfkit/blob/master/docs/kp-format.md (MxT's Kotlin parser is an independent Apache-2.0 implementation).

---

## Container Structure and Header Versions

A WinOLS `.kp` file is a proprietary EVC/WinOLS binary container (not XML). All multi-byte integers and IEEE-754 doubles are little-endian. Strings are encoded as `int32_le` byte length followed by that many `ISO-8859-15` bytes and a trailing NUL (`0x00`); a zero-length string has no trailing NUL.

At offset `0x10`, a `uint32_le` header ID selects the container layout by hundreds series:

| Header ID (`0x10`) | Series | WinOLS Version | Map Stream | MxT Support |
|---|---|---|---|---|
| `113`, `116` | `1xx` (V1) | Legacy | Inline (no ZIP) | **Full (`KpHintParser` + `KpV2Parser.entriesV1`)** |
| `245` (`headerLen == 0`) | `2xx`/`3xx` hybrid | V1 header + V2 zip | ZIP entry `intern` | **Full (`KpV2Parser.entriesHybrid`)** |
| `292` (`0x124`), `329` (`0x149`), other `2xx`/`3xx` | `2xx`/`3xx` (v2) | `292` = WinOLS 2.24 | ZIP entry `intern` | **Full (`KpV2Parser`)** |
| `503`, `597` | `5xx` (OLS5) | WinOLS 5.x | ZIP entry `intern` | **Full (`KpOls5Parser`)** |
| `839`, `855`, `859` | `8xx` (OLS5) | WinOLS 5.92–5.94 | ZIP entry `intern` | **Full (`KpOls5Parser`)** |

For supported v2 packs (`0x124` / `0x149`), the file consists of:

```text
[WinOLS File Header]  magic "WinOLS File\0", header ID at 0x10, file length at 0x14
[ZIP archive]         local entry named "intern" (DEFLATE)
  └─ intern           1-byte flag + uint32_le record count + sequential variable-length records
```

---

## Counted `intern` Stream Layout (`KpV2Parser`)

`core/src/main/kotlin/data/parser/kp/KpV2Parser.kt` walks the entire `intern` blob sequentially without per-record length prefixes:

1. **Stream header:** `flag` (1 byte, must be `0`) followed by `count` (`int32_le`, `0..100000`).
2. **Sequential records (`count` times):** each record stores every field in fixed order, with variable-length strings and optional free-editable axis value lists inline.
3. **Strict framing:** after reading `count` records, `position` must equal `blob.size` (trailing bytes or truncated streams throw rather than returning partial definitions).

### Map Record Field Order (v2 `0x124` / `0x149`)

| Order | Type | Field / Meaning |
|---|---|---|
| 1 | `flag` + `int32` + `string` + `flag` | Marker flag, `LinkID` (`-1` if none), comment string, comment flag |
| 2 | `string` | Long description (`Name` in WinOLS) |
| 3 | `int32`, `int32` | `Type` / organization (`2` single, `3` 1D, `4` 2D, `5` 2D inverse), display pane (`RWin`) |
| 4 | `int32`, `int32`, `int32`, `int32` | `DataOrg` (`1..7`), element `Width` (bytes), display `Radix` (`10`/`16`/`2`), `FolderID` |
| 5 | `string` | Short map identifier (`ID`, e.g. `KFMIOP` or `KFPBRK (AR 1E3B0)`) |
| 6 | `57 bytes` | ID metadata (`9` bytes) + raw display ranges (`48` bytes: low/high pairs for 8/16/32-bit) |
| 7 | `4 × flag` | `Reciprocal`, **`Signed`** (explicit sign flag), `Difference`, `Percent` |
| 8 | `int32`, `int32` | `Cols`, `Rows` (`0..8192`; `0` permitted only on zero-span stub records) |
| 9 | `12 bytes` | Cursor state and display precision |
| 10 | `Value` | Z-axis `(description: string, unit: string, factor: float64, offset: float64)` |
| 11 | `int32`, `int32`, `int32` | `Start` address, `End` address, `ImageSize` |
| 12 | `28 bytes` | Image padding, secondary address, image metadata |
| 13 | `Axis`, `Axis` | X-axis record, then Y-axis record (both slots are always present on disk) |
| 14 | `6 bytes` | View/axis metadata |
| 15 | `int32`, `int32` | `StoredCols`, `StoredRows` (swapped relative to `Cols`/`Rows` on `Type = 5`) |
| 16 | `63 bytes` + `3 × flag` | 3D view state residue + 3 trailing flags (e.g. `1, 1, 1` or `1, 1, 0`) |

### Axis Sub-Record Field Order (v2 `0x124` / `0x149`)

| Order | Type | Field / Meaning |
|---|---|---|
| 1 | `Value` | `(description: string, unit: string, factor: float64, offset: float64)` |
| 2 | `int32`, `int32`, `int32`, `int32`, `int32` | `DataSrc`, `Addr`, `DataOrg`, `Width`, `Radix` |
| 3 | `flag`, `flag`, `2 bytes` | 4-byte flag word: byte 0 = `Backwards` (mirrored display), byte 1 = `Reciprocal`, bytes 2–3 = `FlagPad` |
| 4 | `9 bytes` + `flag` | `BackwardsPad` (9 bytes) + `ReciprocalPad` (1 byte, `0`) |
| 5 | `int32`, `flag` | Display `Precision`, explicit **`Signed`** flag |
| 6 | `int32` + `N bytes` | Free-editable `Values` byte length (`N % 4 == 0`) + inline bytes |
| 7 | `int32`, `int32` | `DataHeader` (bytes of axis header preceding `Addr`, e.g. `0`/`1`/`2`/`4`), `SignatureByte` (`-1` if none) |

### Enums

| Field | Values |
|---|---|
| `Type` (organization) | `2` = single value, `3` = 1D curve, `4` = 2D map, `5` = 2D inverse |
| `DataOrg` | `1` = 8-bit, `2` = 16-bit HiLo (BE), `3` = 16-bit LoHi (LE), `4` = 32-bit HiLo (BE), `5` = 32-bit LoHi (LE), `6` = IEEE float HiLo, `7` = IEEE float LoHi |
| `DataSrc` | `0` = ordinal (no EEPROM axis), `1` = EEPROM (direct), `2` = EEPROM add, `3` = EEPROM subtract, `4` = free-editable inline values, `5` = EEPROM backwards |

---

## Special Cases Handled by `KpV2Parser`

- **Records without axes / unsupported axis encodings:** Scalars (`cols == 1, rows == 1`) emit no X/Y `AxisDefinition`. Multi-cell maps with `DataSrc == 4` (free-editable inline values) and non-empty packed `Values` bytes (`4 * count` total, `count` consecutive elements of `width` bytes) emit a **virtual/read-only** `AxisDefinition` (`address = 0`, `majorStrideBits = -32`, `axisValues`) so `BinParser` displays exact breakpoints while `BinWriter` only writes Z bytes. Maps whose axis has `DataSrc` in `{0, 2, 3, 5}` (ordinal, add, subtract, backwards), empty `DataSrc == 4`, `Backwards == true`, or `Reciprocal == true` remain **hints only** (`KpMapHint`), never fabricated into writable tables.
- **Framing-skew guards:** Every record requires `Term2[0..1] == {1, 1}`, `width in 1..8`, `cols/rows in 0..4096`, `precision in -1..16`, `abs(factor) <= 1e9`, and cross-map `ImageSize` agreement across the stream. A guard that fails rejects the stream, except on standard `292`/`329` containers, which `KpHintParser` reads with `strict = false`: there the odd record alone stays a hint or is read by its own values, and only a stream that cannot be followed to its end is rejected.
- **Zero-dimension stub records:** A stub record with `cols == 0` or `rows == 0` and `end == address` is skipped as a hint without aborting sibling maps in the file; a zero-dimension record with `end != address` fails validation.
- **2D inverse (`Type = 5`):** Only `StoredCols`/`StoredRows` are swapped (`StoredCols == rows`, `StoredRows == cols`). Cell bytes in the ECU image remain row-major (`cols` contiguous, verified on the ME7 551M `KFZW` and MED9 `KFMIOP` fixtures).
- **Mismatched stored counts (`NMAXOG` scalar pattern):** Some KP exports (e.g. ME7 551M `NMAXOG`) pack a 1×1 scalar next to an adjacent word as `cols = 2, rows = 1`, `StoredCols = 1, StoredRows = 1`, with both axes `DataSrc = 0` and `end - address == 2 * width`. `KpV2Parser` exposes only the first word as a 1×1 scalar so generic writers never modify the adjacent calibration word.
- **Duplicate map names & 5120 MAP-sensor folders:** Unnamed entries are read past and omitted. Identical duplicate definitions are deduplicated; conflicting same-name definitions are withheld except when two copies differ solely by a 2× pressure factor (`forTheStockSensor`, keeping the ECU's stock-sensor scaling).
- **Exact Bosch factors:** `WinOlsScale.exact` restores full Bosch binary-fraction factors where WinOLS truncated stored doubles to six decimals.

---

## Legacy Heuristic Scanner (`KpHintParser`)

`KpHintParser.parseFileFull` still runs its original heuristic scanner (`parseInternBlob`) for historical ME7 fixtures with `(AR HEXADDR)` annotations, then overlays counted v2 layouts from `KpV2Parser` whenever the container is `0x124`/`0x149` (`withCountedArLayouts`, `withPlainNamedMaps`, `withRs4NamedMaps`):

- Maps resolved by `KpV2Parser` use exact counted axes, encodings, and signedness (`addressNote = false`).
- Maps where `KpV2Parser` recognizes the record as an unsupported axis layout remain hints rather than falling back to heuristic guesses.
- Legacy-only containers that `KpV2Parser` does not yet support fall back to the heuristic scanner (`addressNote = true`, read-only/guarded).

---

## WinOLS CSV Export (`WinOlsCsvParser`)

WinOLS can also export its map list as text (**File → Export → Map data as CSV**). `data/parser/csv/WinOlsCsvParser.kt` parses that 21-column CSV (`ID`, `Address`, `Name`, `Size`, `Organization`, `Description`, `Units`, `X/Y Address`, `X/Y Units`, `Scale`, `X/Y Scale`, `Value min/max`).

### How wide an axis is

`Organization` is the width of the values. The export names no width for the X and Y breakpoints, and they often differ:
of the 85 axes the bundled 551M CSV shares with the 2019 XDF, 20 do (`TVUB` holds words over breakpoints of one byte).
`WinOlsCsvAxisWidths` works the width out, in this order:

1. another definition of the car that lists the axis;
2. a row of the CSV at the axis' address (many axes are rows whose ID is `-`);
3. an odd address holds bytes;
4. the next address the CSV names: no room for words means bytes, exactly filled by words means words;
5. the scale: 255 × 0.25 rpm reaches no engine speed, so those are words.

A map with an axis that none of these settles is left out with the reason `no CSV axis width`. In the bundled CSV that
is `KFFLDEO`.

**Definition merge priority (in `BinParser`):**
1. XDF definitions (highest — open format, most complete)
2. WinOLS CSV definitions (fills gaps not in XDF)
3. KP binary definitions (fills remaining gaps)

---

## References

- Public KP format notes: https://github.com/nyetlabs/xdfkit/blob/master/docs/kp-format.md
- Parser implementation: `core/src/main/kotlin/data/parser/kp/KpV2Parser.kt`, `KpOls5Parser.kt`, `KpHintParser.kt`, `KpDefinitionAdapter.kt`
- CSV parser: `core/src/main/kotlin/data/parser/csv/WinOlsCsvParser.kt`, `WinOlsCsvAxisWidths.kt`, `WinOlsCsvDefinitionAdapter.kt`
- Fixtures: `example/me7/kp/8D0907551M-20190711.kp`, `example/me7/kp/8D0907551M-20190711.csv`

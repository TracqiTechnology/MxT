# WinOLS KP Format Support

> **Status:** The counted record stream is parsed; records MxT cannot describe stay name and address hints.
> Reference: `example/me7/kp/8D0907551M-20190711.kp`
> CSV ground truth: `example/me7/kp/8D0907551M-20190711.csv`

---

## What the KP File Actually Is

The WinOLS `.kp` file is **NOT XML**. It is a proprietary closed-source binary container format created by EVC GmbH for WinOLS (https://www.evc.de/en/product/ols/software/). The format is:

```
[WinOLS File Header]   bytes 0–792   — binary header with metadata (ECU name, OLS version, vehicle info)
[ZIP archive]          bytes 793+    — standard DEFLATE-compressed ZIP
  └─ intern            236 KB        — flat binary record database (WinOLS internal format)
```

### The `intern` stream

`intern` is one counted stream. `KpV2Parser.entries` reads it from the first byte to the last:

```
flag      1 byte      must be 0
count     int32_le    number of records
records   count ×     one after another
```

A record has no length field. Its fields are read in order, so the start of a record is known only
after every record before it has been read, and the stream must end exactly after the last one.
`KpV2Parser` reads it for containers whose outer format (`uint32_le` at offset 16 of the `.kp` file)
is `0x124` or `0x149`. The 551M sample is `0x124` and holds 476 records.

### Primitives

| Name | Bytes |
|------|-------|
| int | `int32_le` |
| double | `float64_le` |
| flag | 1 byte, 0 or 1 |
| string | int length, that many Latin-1 bytes, one NUL. A length of 0 has no NUL |
| value | string description, string unit, double factor, double offset |

A physical value is `factor × raw + offset`.

### Record layout

| # | Field | Type |
|---|-------|------|
| 1 | marker | flag |
| 2 | link | int |
| 3 | comment | string |
| 4 | comment flag | flag |
| 5 | description | string |
| 6 | organization | int |
| 7 | display pane | int |
| 8 | cell type | int |
| 9 | cell width in bytes | int |
| 10 | base, folder | 2 ints |
| 11 | name | string |
| 12 | ID state and raw display ranges | 9 + 48 bytes, skipped |
| 13 | reciprocal | flag |
| 14 | **signed** | flag |
| 15 | two further flags | 2 flags |
| 16 | columns, rows (each 1 to 8192) | 2 ints |
| 17 | cursor and precision | 12 bytes, skipped |
| 18 | map value (description, unit, factor, offset) | value |
| 19 | data address, data end address, image size | 3 ints |
| 20 | image padding, secondary address, image metadata | 28 bytes, skipped |
| 21 | X axis | axis block |
| 22 | Y axis | axis block |
| 23 | not named by the parser | 6 bytes, skipped |
| 24 | stored columns, stored rows | 2 ints |
| 25 | not named by the parser | 63 bytes, skipped |
| 26 | trailing flags (the 551M sample has `1, 1, 0` once and `1, 1, 1` otherwise) | 3 flags |

An axis block is:

| # | Field | Type |
|---|-------|------|
| 1 | axis value (description, unit, factor, offset) | value |
| 2 | source | int |
| 3 | address | int |
| 4 | cell type | int |
| 5 | cell width in bytes | int |
| 6 | display base | int |
| 7 | mirrored (0 or 1) | int |
| 8 | not named by the parser | 9 bytes, skipped |
| 9 | reciprocal | flag |
| 10 | precision | int |
| 11 | **signed** | flag |
| 12 | length of the free-editable values (0 to 400000, a multiple of 4) | int |
| 13 | free-editable values, not offered as a writable axis | that many bytes |
| 14 | header length before the data address, signature byte | 2 ints |

### Cell type, byte order and sign

Sign is stored: the map and each axis have their own signed flag. Byte order and floating point follow
from the cell type, and the type has to agree with the width:

| Type | Width | Byte order | Floating point |
|------|-------|------------|----------------|
| 1 | 1 | one byte | no |
| 2 | 2 | high byte first | no |
| 3 | 2 | low byte first | no |
| 4 | 4 | high byte first | no |
| 5 | 4 | low byte first | no |
| 6 | 4 | high byte first | yes |
| 7 | 4 | low byte first | yes |

The stored factor is WinOLS's, with six decimals. `WinOlsScale.exact` puts Bosch's exact factor in its
place where it knows it.

### Records that stay a name and address

Every named record is read. It becomes a definition that can be opened and written only when the parser
can describe all of its bytes:

- A record with a blank name is read past and left out (37 in the 551M sample). WinOLS keeps such
  entries, often a map's axis on its own.
- A record whose image size or data address is not positive, or whose end address is not after the data
  address and inside the image, is a hint when it has a data address and is left out when it has none.
- It is a hint when the organization is not 2 to 5, the map is reciprocal, the type and width do not
  agree, the factor is zero or a number is not finite, or `end − address` is not
  `rows × columns × width`.

### Records without axes

A dimension of 1 has no axis: the parser does not use that axis block. So a single value needs neither.
A dimension above 1 needs its axis block to name an axis stored in the file: source 1, not mirrored, not
reciprocal, an agreeing type and width, a finite non-zero factor, and an address whose values all lie
inside the image. Otherwise, as for an axis WinOLS computes (the source is then not 1), the whole record
stays a hint. The parser never invents breakpoints.

### Stored counts that differ from the size

The stored columns and rows (field 24) have to equal the size. Organization 5, WinOLS's "2D inverse",
stores the two counts swapped. Only the counts are swapped: the cells are still row by row, `columns`
next to each other. A record whose counts differ in any other way stays a hint.

One record is the exception. `NMAXOG` in the 551M sample has size 2×1 and stored counts 1×1, both axis
sources 0, at `0x16312` to `0x16316`. Its first 16-bit word is `NMAXOG`; the second belongs to the next
quantity. The parser offers a record of this shape (one row, two columns, counts 1×1, both sources 0,
two words long) as a single value of its first word, so that no write reaches the second.

### Copies of a map

Some folders repeat a map. Identical definitions count once. When the definitions of one name differ,
the name is withheld, except for two copies that differ only by a factor of two in the map's scale, for
two MAP sensors: the one in the ECU's own units is kept.

---

## What the app reads

`KpHintParser.parseFileFull` first runs an older heuristic scan, described below. For a `0x124` or
`0x149` container whose counted stream reads cleanly:

- if the scan found nothing, the counted reading is the result;
- otherwise a map named like `KFMIOP (AR 167FE)` takes the counted layout of its first record, plain
  names such as `KFZW 16` and maps with an `(RS4 …)` note are added from the counted reading, and the
  rest stays as scanned. A map the counted reading has but cannot describe stays a hint.

### Legacy heuristic scan

This is not a walk of the records. It steps through the blob taking any plausible `uint32_le` as the
size of a window, then looks for a map name in the window and reads fields at offsets from the end of
that name (`ne`):

| Offset | Content |
|--------|---------|
| window + 16 | description, NUL-terminated |
| `ne+61` | columns, rows (`uint32_le` each) |
| `ne+89` | z units, NUL-terminated; its end is `ue` |
| `ue+0` | z scale (`float64_le`) |
| `ue+16`, `ue+20` | z address, z end address |
| about `ue+64` | x units; after it (`xue`) the x scale at `+0` and x address at `+20` |
| about `xue+75` | y units; after it (`yue`) the y scale at `+0` and y address at `+20` |

It derives the cell width from `(end − address) / (columns × rows)` and reads every cell as
little-endian. It reads no signed flag: the map is taken as signed when its scale is negative, and the
axes as unsigned.

Measured against the CSV export, 4 of 21 scanned records have a z scale of 2× (3 records) or 0.5×
(1 record) the CSV's.

---

## What the counted stream does not give

| Field | Why |
|-------|-----|
| Axis breakpoint values | They are in the BIN, at the axis address |
| Axes that are computed or otherwise not stored (source other than 1) | No address to read them from |
| A binary address from the name | Only names with an `(AR HEXADDR)` note have one; the record's data address is used otherwise |

---

## Comparison: KP vs. XDF vs. CSV

| Feature | XDF (TunerPro) | KP (WinOLS binary) | CSV (WinOLS export) |
|---------|---------------|---------------------|---------------------|
| Format | XML (open) | Proprietary binary | Text (open) |
| Addresses | Explicit | int fields in the record (and the name note) | Explicit column |
| Scaling | Explicit equation | factor and offset in the record | Explicit column |
| Dimensions | Explicit | int pair in the record | Explicit column |
| Axis addresses | Explicit | From binary record | Explicit columns |
| Units | Explicit | Counted strings | Explicit column |
| Bit width | Explicit | Cell width field | Explicit column |
| Signed values | Explicit | Signed flag, per map and axis | From the raw min/max columns |
| Map count (this ECU) | ~393 | ~90 with address | ~90 |
| Writeability | Full | Full (via equation inversion) | Full |
| Documentation | Public (TunerPro SDK) | Reverse-engineered | N/A (text format) |

---

## WinOLS CSV Export: The Full-Fidelity Companion

WinOLS can export its project database as a CSV file: **File → Export → Map data as CSV**.
This CSV is a human-readable, complete representation of the KP binary — every field that
the binary format encodes is present here.

### CSV Column Layout (21 columns)

| Col | Header        | Example                             | Notes |
|-----|---------------|-------------------------------------|-------|
| 0   | `ID`          | `"KFPBRK (AR 1E3B0)"`               | Map name + AR address annotation |
| 1   | `Address`     | `"0x1e3b0"`                         | Explicit BIN address |
| 2   | `Name`        | `"Correction factor for..."`        | English or German title |
| 3   | `Size`        | `"10x10"`                           | Columns × rows |
| 4   | `Organization`| `"8 Bit"` / `"16 Bit (LoHi)"`       | Bit width + byte order |
| 5   | `Description` | `"Umrechnung..."` (German desc)     | Long description |
| 6   | `Units`       | `"%/100hPa"`                        | Z-axis physical unit |
| 7   | `X Address`   | `"0x1bb3a"` or `"-"`                | Explicit X-axis breakpoint address |
| 8   | `Y Address`   | `"0x1037a"` or `"-"`                | Explicit Y-axis breakpoint address |
| 9   | `X Units`     | `"%"`                               | X-axis unit |
| 10  | `Y Units`     | `"Upm"`                             | Y-axis unit |
| 11  | `Scale`       | `"0.023438"`                        | Z scaling: physical = raw × scale |
| 12  | `X Scale`     | `"0.75"`                            | X axis scaling |
| 13  | `Y Scale`     | `"40.0"`                            | Y axis scaling |
| 14  | `Value min`   | `"0.0"`                             | Physical minimum |
| 15  | `Value max`   | `"127.0"`                           | Physical maximum |
| 16  | `Value min*1` | `"0x0"`                             | Raw hex minimum |
| 17  | `Value max*1` | `"0x7f"`                            | Raw hex maximum |
| 18+ | `*.kp`        | `"4Z7907551R.kp"` etc               | Cross-refs to other ECU variants |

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

### Implementation

**Parser files:**
- `data/parser/csv/WinOlsCsvMapDefinition.kt` — data class for one CSV row
- `data/parser/csv/WinOlsCsvParser.kt` — CSV parser (state-machine tokeniser)
- `data/parser/csv/WinOlsCsvAxisWidths.kt` — how wide the breakpoints of each axis are
- `data/parser/csv/WinOlsCsvDefinitionAdapter.kt` — CSV → TableDefinition bridge

**KP binary parser files:**
- `data/parser/kp/KpMapHint.kt` — lightweight name + address hint
- `data/parser/kp/KpMapDefinition.kt` — full definition (dimensions, scaling, units, axes)
- `data/parser/kp/KpHintParser.kt` — ZIP extraction, legacy scan, choosing between the two readings
- `data/parser/kp/KpV2Parser.kt` — the counted stream
- `data/parser/kp/KpDefinitionAdapter.kt` — KpMapDefinition → TableDefinition bridge

**Definition merge priority (in BinParser):**
1. XDF definitions (highest — open format, most complete)
2. WinOLS CSV definitions (fills gaps not in XDF)
3. KP binary definitions (fills remaining gaps)

---

## KP Address Format Note

The `(AR HEXADDR)` addresses in KP name strings are raw ECU binary addresses relative to **segment base = 0**. This matches XDF's `EMBEDDEDDATA mmedaddress + BASEOFFSET`. For the 8D0907551M ECU:

- XDF BASEOFFSET = `0x0` for most definitions (the XDF addresses are already absolute)
- KP AR addresses are **identical** to XDF addresses for the same maps

Cross-reference verification:

| Map | XDF address | KP AR address |
|-----|------------|---------------|
| KFPBRK | `0x1E3B0` | `0x1E3B0` |
| MLHFM | `0x13974` | `0x13974` |
| KFMIRL | `0x14A1C` | `0x14A1C` |
| KRKTE | `0x1EB44` | `0x1EB44` |

---

## References

- WinOLS product page: https://www.evc.de/en/product/ols/software/
- KP file sample: `example/me7/kp/8D0907551M-20190711.kp`
- CSV ground truth: `example/me7/kp/8D0907551M-20190711.csv`
- XDF file sample: `example/8D0907551M-20170411-16bit-kfzw.xdf`
- Community KP files: https://files.s4wiki.com/defs/

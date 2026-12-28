# A2L → ECU Generator Pipeline

> **Purpose:** Convert a DAMOS A2L (ASAP2) file into an ME7Logger-compatible `.ecu` characteristics file and two `.cfg` log configurations.
> **Platforms:** the maker is offered for ME7, MED9 and MED17 cars (`EcuFileSource.A2L`), under Logger › Variables › Make from an A2L. It is hidden on Motronic.
> **Source:** `A2lParser`, `A2lModel.kt` (`A2lCompuMethod`, `A2lMeasurement`, `EcuEntry`, `EcuConversion`), `EcuWriter` and `A2lToEcuPage`.
> **Related:** [README](../README.md#a2l--ecu-generator) for the user-level walkthrough; [MED9 Tuning Workflow](med9/med9-tuning-workflow.md) for where the files are used.

---

## Overview

ME7Logger and MxT's native KWP2000 logger need an `.ecu` file that lists every loggable variable: its RAM address, size, scaling and an alias. These files are normally hand-made or passed around by the community. A DAMOS A2L already holds all of that, so the generator reads the A2L and writes the `.ecu` and `.cfg` files for it.

RAM addresses belong to one software version. An `.ecu` generated from one A2L is only valid for binaries of that software version; the file says so in its header.

## Pipeline

```
DAMOS A2L ──▸ A2lParser.parse(file) ──▸ A2lParseResult ──▸ A2lParser.buildEcuEntries ──▸ List<EcuEntry>
                                                                                           │
                                       EcuWriter.writeEcuFile  ──▸ <name>.ecu  ◂───────────┤
                                       EcuWriter.writeCfgFile  ──▸ <name>_basic.cfg        │ (preset lists,
                                       EcuWriter.writeCfgFile  ──▸ <name>_ldrpid.cfg       ┘  not parsed data)
```

`A2lParser` is an `object`; `parse` returns an `A2lParseResult` holding the `COMPU_METHOD` map and the `MEASUREMENT` list. It also parses `CHARACTERISTIC`, `AXIS_PTS` and `RECORD_LAYOUT` blocks, which the A2L → XDF generator uses and this tool ignores.

### 1. Parsing

- The file is read as ISO-8859-1 (Latin-1) and block comments are stripped first.
- A file that starts with the WinOLS KP signature is refused with "This is a WinOLS KP file, not an A2L", even if it is named `.a2l`.
- **`COMPU_METHOD`:** only a six-number `COEFFS a b c d e f` line is used. The conversion type keyword (`RAT_FUNC`, `TAB_VERB`, ...) is never checked. A method with no `COEFFS` line gets the identity coefficients `0 1 0 0 0 1`.
- **Unit:** the unit is the third quoted string of the `COMPU_METHOD` block, not the second (the second is the display format).
- **`MEASUREMENT`:** name, description, data type, `COMPU_METHOD` reference, optional `BIT_MASK`, and address. Address comes from `ECU_ADDRESS`, or in older pre-ASAP2 1.3 files from plain `IF_DATA DIM_X` / `IF_DATA MCMESS` `<0xaddr> EXTERN|INTERN` lines when they agree. A measurement with neither is skipped (if none are readable, the tool reports `"No addresses MxT can read"`), and so is a second measurement with an already-seen name.

```
/begin COMPU_METHOD
  conv_nmot_w  "engine speed"  RAT_FUNC  "%6.1"  "1/min"
  COEFFS 0 1 0 0 0 0.25
/end COMPU_METHOD
```

### 2. Array expansion

Only four array signals are expanded into per-element entries, each to four elements: `dwkrz`, `rkrn_w`, `fzabgzyl_w` and `prista_w`. The elements are named `<name>_0` to `<name>_3`, sit at `base + i × element size`, and their description gets a ` (Zyl N)` suffix. Every other array stays one entry at its base address.

### 3. Conversion

`A2lParser.compuToEcuConversion` turns the A2L rational function into the logger's two-parameter form. A2L states physical to internal, `INT = (a·P² + b·P + c) / (d·P² + e·P + f)`. The logger needs the opposite direction.

| Shape of the coefficients | Factor | Offset | `Inverse` | Logger formula |
|---|---|---|---|---|
| `a = d = e = 0`, `b ≠ 0` (linear) | `f / b` | `c / b` | 0 | `phys = Factor × raw − Offset` |
| `a = b = d = f = 0`, `e ≠ 0` (reciprocal) | `c / e` | 0 | 1 | `phys = Factor / raw` |
| anything else | 1 | 0 | 0 | raw value, unscaled |

Worked examples from the replay test: `tmot` with `COEFFS 0 1 48 0 0 0.75` gives Factor 0.75, Offset 48 (a temperature with a 48 degree offset). `fzdash` with `COEFFS 0 0 128 0 1 0` gives Factor 128, `Inverse` 1.

Quadratic rational functions, `FORM` formulas, `TAB_INTP` and `TAB_VERB` tables fall into the last row without a warning, so those signals appear unscaled. The number of reciprocal signals depends on the A2L (the checked-in MED9 examples hold 25 and 37).

### 4. Entry filtering and order

`buildEcuEntries` drops every measurement that:

- has a data type larger than two bytes (ME7Logger reads one or two bytes), which removes `ULONG`, `SLONG` and `FLOAT32_IEEE`; or
- names a `COMPU_METHOD` the file does not define.

The rest is sorted by address. Each entry's bit mask comes from the measurement's `BIT_MASK` (`0x0000` when absent); matching ASAP2, both native loggers right-shift masked bits down to bit 0 before applying the conversion factor.

| A2L type | Size | Signed | In the `.ecu` |
|---|---|---|---|
| `UBYTE` | 1 | no | yes |
| `SBYTE` | 1 | yes | yes |
| `UWORD` | 2 | no | yes |
| `SWORD` | 2 | yes | yes |
| `ULONG`, `SLONG`, `FLOAT32_IEEE` | 4 | per type | no |

An unrecognised type is read as two bytes, unsigned.

### 5. Aliases

`A2lParser.ALIASES` maps 50 signal names to 44 distinct aliases (six aliases are shared, for example `nmot` and `nmot_w` both become `EngineSpeed`). `rl_w` becomes `EngineLoad`. The array elements have 12 further aliases: `dwkrz_0` to `dwkrz_3` become `IgnitionRetardCyl1` to `IgnitionRetardCyl4`, and in the same way `rkrn_w_0` to `rkrn_w_3` become `KnockVoltageCyl1` to `KnockVoltageCyl4` and `fzabgzyl_w_0` to `fzabgzyl_w_3` become `CountMisfireCyl1` to `CountMisfireCyl4`. `prista_w` is expanded but has no alias. A signal with no alias gets `{}`.

## Output files

### The `.ecu` file

`EcuWriter.writeEcuFile` writes a comment header (part number, SW number, engine, and the note that RAM addresses are software-version specific), then four sections:

```ini
[Version]
Version           = 1.10

[Communication]
Connect      = SLOW-0x01    ; 5-baud init at address 0x01
Communicate  = HM0          ; Headerless mode
LogSpeed     = 56000        ; baud rate

[Identification]
HWNumber          = {1K0907115S}
SWNumber          = {0261S02469}
PartNumber        = {1K0907115S}
SWVersion         = {0001}
EngineId          = {2.0L R4 TFSI}

[Measurements]
; Conversion: Normal: phys = Factor * raw - Offset
;             Inverse: phys = Factor / (raw - Offset)
;
nmot_w          , {EngineSpeed}                       , 0x7FD82C,  2, 0x0000,  {1/min}    , 0, 0,           0.25,       0, {Motordrehzahl}
tmot            , {CoolantTemperature}                , 0x7FD7B0,  1, 0x0000,  {degC}     , 0, 0,           0.75,      48, {Motortemperatur}
```

A measurement line has these fields, in order: name, `{alias}`, address (`0x%06X`), size in bytes, bit mask, `{unit}`, signed (0 or 1), inverse (0 or 1), factor, offset, `{comment}`. The comment is the A2L description, which is German in DAMOS files.

The communication block is the same for every platform, including MED17 output: 5-baud init at address 0x01, headerless mode, 56000 baud. `HWNumber` is a copy of the part number and `SWVersion` is fixed at `0001`. The addresses and names in the sample are illustrative; they come from the checked-in MED9 example `example/med9/MED9_0261S02469.ecu`.

### The `.cfg` files

`EcuWriter.writeCfgFile` writes a `[Configuration]` section (`ECUCharacteristics` naming the `.ecu`, `SamplesPerSecond = 20`) and a `[LogVariables]` section. The screen writes two of them next to the `.ecu`: `<name>_basic.cfg` and `<name>_ldrpid.cfg`. The two presets are fixed lists in `EcuWriter`; they are written whether or not the parsed A2L contains those names.

Both files are available to choose explicitly. When the Logger opens the generated `.ecu` with no existing signal selection or `.cfg`, it selects the channels used by the car's calibration steps.

| Preset | Signals |
|---|---|
| `BASIC_VARIABLES` (18) | `nmot_w`, `rl_w`, `rlsol_w`, `mshfm_w`, `pvdks_w`, `plsol_w`, `ldtvm`, `fr_w`, `fra_w`, `ti_w`, `zwist`, `lamsbg_w`, `lamsoni_w`, `wdkba`, `tmot`, `tans`, `wub`, `vfil_w` |
| `LDRPID_VARIABLES` (13) | `nmot_w`, `rl_w`, `rlsol_w`, `pvdks_w`, `pssol_w`, `plsol_w`, `ldtvm`, `wped_w`, `wdkba`, `zwist`, `lamsoni_w`, `gangi`, `vfil_w` |

### Encoding

Both the A2L input and the output files are Latin-1. A character that Latin-1 cannot hold is written as `?`: the `→` in the writer's own header line ("Generated by MxT A2L→ECU Generator") and any such character typed into the metadata fields.

## The screen

**Logger → Edit signals → Make from an A2L…**, on ME7, MED9 and MED17.

1. The car's A2L definition is read when it has one; **Choose A2L file…** reads another, accepting names that end in `.a2l` (case-insensitive). The page shows the `COMPU_METHOD` and `MEASUREMENT` counts, and the reason when the file cannot be read.
2. **Header fields:** Part number starts as the car's, SW number and Engine ID as those of the Logger's current `.ecu`, empty when there is none.
3. **Signal table:** name, alias, address, size, unit, factor and description, with a filter that matches name, alias, comment and unit. A reciprocal factor is displayed as `1/<factor>`. The number of `.ecu` entries (the 1-2 byte variables) is shown beside the save button.
4. **Save .ecu + .cfg…** suggests `<family>_<SW number>.ecu`. It writes the `.ecu` and the two `.cfg` files beside it, without asking before they replace files of the same name, and hands the `.ecu` to the Logger.

A real MED9 A2L has about 15,270 `MEASUREMENT` blocks; the number of `.ecu` entries depends on the A2L (the replay test's file yields 14,971, the checked-in examples 14,895 and 17,484).

## Where the files are used

- The Data Logger's ME7Logger.exe wrapper and its native KWP2000 mode read an `.ecu` and a `.cfg`. Native KWP2000 needs the `.ecu`.
- Find addresses in a BIN can use an `.ecu` plus a BIN as its reference, and exports in the same format through the same `EcuWriter` (default name `SNIFF_<SW number>.ecu`).
- The A2L → XDF Generator (MED9 only) reads the same A2L for its calibration tables; see the MED9 guide.

## Tests

- `A2lParserTest` (synthetic A2L: `COMPU_METHOD` and `MEASUREMENT` parsing, array expansion, conversion math, unit index) and `EcuWriterTest`, plus `EcuFileValidationTest` for the file format. These run in a clean checkout.
- The tests that parse real DAMOS A2Ls, `DefaultEcuFileGeneratorTest`, `Med17A2lToUdsLoggingE2ETest` and `A2lToEcuReplayTest` need private data and are skipped without it.

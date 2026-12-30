# MxT Agent & MCP Guide

TracQi MxT exposes its full headless ECU calibration, Virtual Dyno, aggregate cohort comparison, and 50 Hz closed-loop engine simulation stack through two shared entrypoints backed by the same `MxTAgentEngine`:

1. **Model Context Protocol (MCP) server** over stdio JSON-RPC 2.0 (`MxT --mcp` / `bin/mxt-mcp` / `./gradlew -q mcp`) — connect Claude Desktop, Cursor, Antigravity (`agy`), VS Code, or any MCP client directly to MxT.
2. **Upgraded Headless CLI & REPL** (`MxT --cli` / `bin/mxtcli` / `./gradlew -q cli`) — scriptable one-shot commands, interactive REPL, `--json` output, and direct access to every MCP tool.

---

## Safety Guarantees (Draft-Only Writes)

Every agent write passes through the exact same safety rails as the MxT desktop UI:

- **Base and flashed revisions are immutable.** Calibration writes require an editable draft. Open one with `mxt_project(action="create_draft")`, or create a standalone draft copy with `mxt_load_ecu(create_draft=true)`. Both direct calibration writes to the draft copy.
- **Dry-run preview before mutation.** Every calibrator (`mxt_calibrate_me7`, `mxt_calibrate_med17`, `mxt_optimize`) and raw map writer (`mxt_write_map`) defaults to read-only calculation (`apply_to_draft=false`) or supports `dry_run=true`, running full `BinWriter.checkBatch` encoding + round-trip verification without touching disk.
- **Atomic shared-axis sibling resampling.** Modifying a shared load or RPM axis (e.g. `KFMIOP` load axis shared with `KFZWOP`, `KFZWOP2`, `KFMDS`) automatically uses `SharedAxisBatch` so sibling maps are resampled and written together in one verified batch. On ME7 a `KFMIOP` rescale also puts `KFMDS` and `MDNORM` on the new torque scale; `torque_reference` in the result names the new values, or what to change by hand when the definition lacks a map.
- **Automatic Bosch ME7 checksum updates.** Every `BinWriter.write` / `BinWriter.writeBatch` that modifies a supported 512 KB / 1 MB Bosch ME7 binary automatically recalculates all calibration IEEE 802.3 CRC32 blocks, the Main ROM 32-bit word-sum + complement, and all 16 KB Multipoint checksums atomically before committing to disk (fail-closed on RSA-signed ME7.5 / ME7.1.1 images).
- **Clean stdio framing.** In `--mcp` mode, `System.out` is redirected to `System.err` before any parser runs so XDF/BIN diagnostic notices never corrupt JSON-RPC 2.0 frames.

---

## Quick Setup

### Option A: Packaged MxT App (Fastest Startup, Recommended)

After installing MxT, point your MCP client at the installed executable with `--mcp`:

- **macOS:** `/Applications/MxT.app/Contents/MacOS/MxT`
- **Windows:** `C:\Program Files\MxT\MxT.exe`
- **Linux:** `/opt/mxt/bin/MxT`

Optional flag: `--store=/custom/path/to/mxt-store` overrides the default local project store, which is the app's own data folder: `~/Library/Application Support/MxT` on macOS, `%APPDATA%\MxT` on Windows and `$XDG_DATA_HOME/mxt` on Linux (`~/.local/share/mxt` by default).

### Option B: From a Source Checkout

Use the repository wrapper script `bin/mxt-mcp` (or `./gradlew -q --console=plain mcp`):

```bash
chmod +x bin/mxt-mcp
```

### Claude Desktop (`claude_desktop_config.json`)

```json
{
  "mcpServers": {
    "mxt": {
      "command": "/Applications/MxT.app/Contents/MacOS/MxT",
      "args": ["--mcp"]
    }
  }
}
```

### Cursor (`.cursor/mcp.json`)

```json
{
  "mcpServers": {
    "mxt": {
      "command": "/path/to/MxT/bin/mxt-mcp",
      "args": []
    }
  }
}
```

### Antigravity (`~/.gemini/antigravity/mcp_config.json`)

```json
{
  "mcpServers": {
    "mxt": {
      "command": "/path/to/MxT/bin/mxt-mcp",
      "args": []
    }
  }
}
```

### VS Code (`.vscode/mcp.json`)

```json
{
  "servers": {
    "mxt": {
      "type": "stdio",
      "command": "/path/to/MxT/bin/mxt-mcp",
      "args": []
    }
  }
}
```

### Bundled ECU Tuner Skill

Copy [`documentation/skills/mxt-ecu-tuner/SKILL.md`](skills/mxt-ecu-tuner/SKILL.md) into your agent's skills directory (e.g. `~/.gemini/antigravity/skills/mxt-ecu-tuner/SKILL.md` or `.claude/skills/mxt-ecu-tuner/SKILL.md`) to give your agent Bosch Funktionsrahmen-grounded ME7 & MED17 workflow discipline out of the box.

---

## MCP Surface Reference

### 14 Tools

| Tool | Purpose |
|------|---------|
| `mxt_status` | Inspect active session: open car, revision, draft state, ECU family, loaded maps, loaded logs, staged map previews. |
| `mxt_project` | Manage local MxT cars, revisions, and drafts (`list_cars`, `open_car`, `create_draft`, `diff_draft`, `finish_draft`, `discard_draft`). |
| `mxt_load_ecu` | Load a standalone BIN + definition (`.xdf`, `.kp`, `.a2l`, or WinOLS `.csv`) directly without modifying the project store. |
| `mxt_inspect_map` | List maps (`list`), dump full table/axes (`get`), read nearest cell (`cell`), bilinear interpolate (`lookup`), or dump axis breakpoints (`axis`). |
| `mxt_logs` | Load single log files, folders, or the active revision's stored logs (auto-detecting ME7Logger, DS1/SimosTools MED17, and Zeitronix wideband logs), inspect channels, or run mechanical-limit + safety checks (`limits`). |
| `mxt_dyno` | Run Virtual Dyno + WOT pull detection with custom vehicle physics (tire size `245/40R18`, weight, `Cd`, frontal area, `Crr`, grade, individual gear ratios + final drive, wheel↔crank loss, SAE J1349 / STD J607 gated on logged baro) and arbitrary ET ranges (e.g. `60-90 mph`, `100-200 km/h`, `4200-6500 rpm`). |
| `mxt_aggregate_sets` | Compare 2+ multi-log cohorts (e.g. 2.7T vs 2.8T, or Tune A vs Tune B) with Mean ± 1σ power/torque/boost/ET curves, Welch's t-test p-values, and optional SAE J1349 / STD J607 normalization. |
| `mxt_calibrate_me7` | Run ME7 calibrators: `krkte`, `mlhfm` (closed-loop, and open-loop with the Zeitronix log of the same drive: other pairs are refused; + polynomial fit), `plsol`, `kfmiop`, `kfmirl`, `kfzw`, `kfzwop`, `kfvpdksd`, `wdkugdn`, `ldrpid`, `map_5120`, `fkkvs`, `torque_monitor` (after `kfmiop` is written: `KFMI_UM`, `KFMIZUFIL`, `KFMIZUOF`), `intake_temp` (load and boost in cold air from the loaded logs; optional `peak_load_pct`), `protection`. Supports `dry_run` and `apply_to_draft`. |
| `mxt_calibrate_med17` | Run MED17 calibrators: `fuel_trim` (closed-loop + WOT wideband; writes the rk_w tables as the Fuel Trim page does, each row by its share of each fuel, a cell the log corrects takes the corrected value from the opened BIN and all other cells keep what the draft holds; moves no axis, and names the injector constants the page would also scale instead of writing them), `dual_injection` (PFI/GDI scaling, rail droop check, `reverse_pfi_split` / `auto_tune_from_log` — omit `map_switch` to pool logs across the car's picked switches and write warm + raised-only average-temperature tables using each table's own file constants, with `krkte_pfi`/`krkte_gdi` as fallback only; pass `map_switch` to target that switch alone with `krkte_pfi`/`krkte_gdi` override; pass `fuel_type`/`ethanol_pct` without `map_switch` to filter which fuel's tables are written), `kfmiop`, `kfmirl`, `kfzw`, `kfzwop`, `plsol`. Supports `dry_run` and `apply_to_draft`. |
| `mxt_optimize` | Run the 6-phase boost & load optimizer (`WOT detection → pressure error → KFLDRL → KFLDIMX → KFPBRK/KFURL/KFPRG → mechanical limits & chain diagnosis`). Supports `dry_run` and `apply_to_draft`. `KFLDRL` and `KFLDIMX` are the Boost Control page's proposal for `boost_control_mode`: `BOSCH` (also `BOSCH_LINEARIZED_PID`, `KFLDIMX`) or `FEED_FORWARD` (also `FEED_FORWARD_PRECONTROL`, `KFLDRL`). The mode is the argument when given, else the open car's saved choice, else Bosch PID; it is never picked from the maps. `AUTO` or an empty value counts as not given; any other unknown value is refused before anything is analysed or written. The result reports `boost_control_mode` and `boost_control_mode_source` (`argument`, `saved_choice` or `default`). `kfldimx_from_steady_duty` (CLI `optimize --kfldimx-from-steady-duty`) is the tick on Boost Control: KFLDIMX is the duty the logs held on request and KFLDRL stays the file's. It is off by default and does nothing under feed-forward. `invert_through_kfldrl` (CLI `optimize --invert-through-kfldrl`) is the tick "Invert through KFLDRL" on Boost Control: the file's KFLDRL is taken as the linearization and KFLDIMX alone is worked out upstream of it. It is off by default and does nothing under feed-forward. Without either, logs from which no rpm row can be linearized propose neither map, and a warning says so. |
| `mxt_simulate` | Run the **50 Hz closed-loop plant simulator** (`mode="plant"`), the **4-link static chain** (`mode="static"`), or the **PID boost transient simulator** (`mode="pid"`). See [`mxt_simulate`](#mxt_simulate). |
| `mxt_write_map` | Write explicit `z_values`, `x_axis`, `y_axis`, or individual cell `edits` to the open draft BIN (or stage a calculated preview). Enforces draft-only safety, shared-axis sibling resampling, automatic ME7 checksum updates, and `BinWriter` round-trip verification. |
| `mxt_checksum` | Verify or fix Bosch ME7.1/ME7.5 flash checksums natively (`verify` or `fix`: calibration CRC32s, Main ROM word-sum + complement, and all 16 KB Multipoint blocks). Refuses in-place overwrite of immutable `revisions/` BINs; fail-closed on RSA-signed images. |
| `mxt_export` | Export any loaded or calculated map to CSV, export a dyno CSV, or generate an XDF patch. |

For MED17 torque calibration, call `mxt_calibrate_med17` with `calculator: "kfmiop"` and `target_max_load` in percent. The batch follows the desktop Max Load rules for KFMIOP, KFMIRL, stored MDNORM and its copies, driver pedal maps, and low torque limits. `include_ignition`, `include_lambda_target`, and `include_monitor` override the desktop tick defaults. Use `dry_run: true` to validate the batch before `apply_to_draft: true`. Requests containing `target_map_mbar`, `target_boost_mbar`, their `max_*_mbar` aliases, or `target_mdnorm_nm` return an error that names `target_max_load`.

### `mxt_simulate`

`mode="plant"` answers as the Simulate page does, from the same run of the simulator:

- **Car:** its applied profile (bundled or your own) gives displacement, cylinders and map names; its saved map assignments, boost control choice and Setup → Log Headers intake cam angle column apply.
- **BINs:** `candidate_bin` defaults to the open draft, else the open BIN. `base_bin` defaults to the draft's parent, else the revision on the car, else the oldest revision. Without a car it is the loaded BIN.
- **Logs:** an open car gives the logs the page picks on its own, including what it learns from the car's other revisions. ECU logs you load with `mxt_logs` replace them, also when what you name holds none; after `open_car` with `load_logs=false` none are read until you load some. A Zeitronix log loaded with `afr_path` or `--afr` is read beside them and gives lambda when it is of the same drive.
- **DS1 slot:** without `map_switch` the slot the logs ran in is used, and `Gasoline 0` where they give none. `map_switch` overrides the logs.

Beside the figures of `base`, `candidate` and `delta`, the answer has:

- `map_changes`: every map the two BINs differ in, also those the simulator does not read, with `unit`, `changed_cells`, `total_cells`, `axis_changed`, `max_signed_delta` and `mean_signed_delta`; a settings block, or a map with nothing to measure, has `map` only. `changed_maps_count` is its length.
- `coverage.base` and `coverage.candidate`: the maps read from the BIN (`from_bin`), those a default stands in for (`defaulted`, with `default_value`) and those left out (`not_modelled`), each with the `figures` that rest on it.
- `defaulted_figures`: the figures that rest on at least one default in either BIN (e.g. `LAMBDA`, `BOOST`).
- `expected_knock_held_as_logged`: inputs (`lambda`, `ethanol`) that differ from the logs without being accounted for in expected knock; empty when none.

### 4 Live Resources

| URI | Description |
|-----|-------------|
| `mxt://cars` | All customers, cars, revisions, and active drafts in the local MxT store. |
| `mxt://session/status` | Live snapshot of the currently loaded car, BIN, definition, draft, and logs. |
| `mxt://session/maps` | Compact index of all parsed map definitions and dimensions in the loaded ECU. |
| `mxt://session/draft-diff` | Byte-level diff summary between the currently open draft BIN and its parent revision. |

### 3 Built-In Prompts

- `tune-me7-workflow` — Structured Bosch ME7.1/ME7.5 log audit, fueling/load/boost/timing calibration order, and 50 Hz plant simulation verification.
- `tune-med17-workflow` — Structured MED17.1.62 (EA855 EVO RS3/TTRS) DS1 fuel trim, dual-injection rail-droop, load scaling, and knock review.
- `compare-log-cohorts` — Multi-log cohort A/B benchmark workflow with SAE J1349 gating, custom ET splits, and Welch's t-test significance checks.

---

## Headless CLI Usage

`MxTCli` is a thin, instance-scoped CLI & REPL frontend backed directly by `MxTAgentEngine` and its 14 MCP tools:

```bash
# Start MCP server directly
bin/mxt-mcp
# or:
./gradlew -q --console=plain mcp
# or via packaged app:
/Applications/MxT.app/Contents/MacOS/MxT --mcp

# Interactive CLI REPL
bin/mxtcli
# or via packaged app:
/Applications/MxT.app/Contents/MacOS/MxT --cli

# One-shot CLI examples
./gradlew -q cli --args='load-ecu example/me7/xdf/8D0907551M-20190711.xdf example/me7/bin/8D0907551M-0002.bin'
./gradlew -q cli --args='dyno example/me7/logs/me7/log_typical_20190105_094614.csv --preset "B5 S4" --et 60-90mph --json'
./gradlew -q cli --args='aggregate --set "2.7T=/path/to/27t_logs" --set "2.8T=/path/to/28t_logs" --sae SAE_J1349 --et 60-90mph --json'
./gradlew -q cli --args='tool mxt_status "{}"'
```

Each one-shot command starts a new session. Use the REPL or `batch` when several commands share a loaded BIN or logs.

### Unified CLI Commands

- `status [--json]` — Calls `mxt_status`.
- `project <action> [--key value ...]` — Calls `mxt_project` (`list_cars`, `open_car`, `create_draft`, `diff_draft`, `finish_draft`, `discard_draft`).
- `draft create|diff|finish|discard [name] [--from <rev>] [--path <bin>]` — Shorthand for draft lifecycle management.
- `load-ecu <def_path> <bin_path> [--platform ME7|MED17|MED9|MOTRONIC] [--5120] [--draft]` calls `mxt_load_ecu`. Use `--5120` as a fallback when the files cannot establish the ME7 binary scale. A conflicting detected scale appears in the result’s warning.
- `inspect <list|get|cell|lookup|axis> [map_name] [--filter <q>] [--x <v>] [--y <v>]` (plus shorthands `maps [filter]`, `map <name>`) — Calls `mxt_inspect_map`.
- `logs <load|list|channels|limits> [paths...] [--afr <file>] [--rev <n>]` — Calls `mxt_logs`.
- `dyno [paths...] [--preset "B5 S4"] [--gear 3] [--sae UNCORRECTED|SAE_J1349|STD_J607] [--loss 20] [--et 60-90mph] [--json]` — Calls `mxt_dyno`.
- `aggregate --set "Name=/path" --set "Name2=/path2" [--sae ...] [--et ...] [--json]` — Calls `mxt_aggregate_sets`.
- `calibrate-me7 <calculator> [--key value ...] [--dry-run] [--apply]` — Calls `mxt_calibrate_me7`.
- `calibrate-med17 <calculator> [--key value ...] [--dry-run] [--apply]` — Calls `mxt_calibrate_med17`.
- `optimize [--ldrxn-target 191] [--targets KFLDRL,KFLDIMX] [--boost-control-mode BOSCH|FEED_FORWARD] [--dry-run] [--apply]` — Calls `mxt_optimize`. Without `--boost-control-mode`: the open car's saved choice, else Bosch PID.
- `simulate [plant|static|pid] [--rpm 5500] [--load 180] [--target 2300] [--gear 3] [--json]` (or `plant-sim`) — Calls `mxt_simulate`.
- `write-map <name> [--scalar <v>] [--scale <f>] [--offset <d>] [--dry-run] [--json]` — Calls `mxt_write_map`.
- `checksum <verify|fix> [in.bin] [out.bin] [--out <out.bin>] [--json]` — Native Bosch ME7.1/ME7.5 checksum verifier & fixer (also callable directly via `bin/mxt-me7sum`).
- `export <map_csv|dyno_csv|xdf_patch> <output_path> [--map <name>] [--units imperial|metric]` — Calls `mxt_export`.
- `tool <mcp_tool_name> '<json_args>'` — Invoke any of the 14 MCP tools directly from the shell or REPL.
- `batch <script_file>` — Execute a file of CLI commands sequentially on one `CliContext`.
- `mcp` — Switch into stdio JSON-RPC 2.0 MCP server mode.

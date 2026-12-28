# ADR 0009: Read the platform from the definition and binary

- Status: Accepted
- Date: 2026-12-27

## Context

A car can change from stock to 5120 pressure scaling on ME7, or from native Bosch to DS1 on MED17. The revision's binary and definition can also disagree. A car-level or manually selected mode can make pressures read at half or double their physical value, hide valid native maps, or permit switch-table writes to unrelated bytes.

## Decision

`CalibrationPlatformService` judges the definition and binary independently for the selected revision or draft. The definition supplies the available map views and MED17 workflow. The binary supplies the ME7 pressure scale and decides whether DS1 targets can be written.

- ME7 definition evidence comes from the KFURL and KFPRG equations. When both views describe the same map, use the view that fits the BIN. Read the stored words in Bosch units for binary evidence and treat a contradictory MAP sensor slope as inconclusive.
- MED17 definition evidence comes from Bosch symbols and DS1 switch tables. Probe the exact switch-table offsets in the BIN before allowing DS1 writes. Only complete, readable tables supply evidence. With no DS1 definition in the car's library, the calibration-slice size can identify DS1. A full read alone is inconclusive.
- Apply stored revision, draft or car settings only when the corresponding binary evidence is inconclusive. Keep the serialized fields for older projects.
- Show concrete mismatches beside the definition and badge concrete definition platforms in the library. A stock MED17 BIN still accepts native maps from its active definition. On a DS1 BIN, a shared-axis edit can include DS1 switch tables from the car's library, from definitions whose own switch tables read as DS1 in the BIN being written. A definition for other software points at other bytes.

This supersedes the stored-strategy selection in [ADR 0007](0007-ecu-modules-and-koin-store-backed-di.md). ECU-family registration and the atomic draft write boundary continue to apply.

## Consequences

Users can open stock and DS1 definitions on the same car and see which workflow and targets are available. A historical revision keeps its own definition and pressure scale. Logs with conclusive barometric readings use their own scale. Setup records the MAP sensor range as hardware, and the MAP Sensor page performs the calibration write.

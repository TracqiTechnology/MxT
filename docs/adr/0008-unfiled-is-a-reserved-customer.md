# ADR 0008: Unfiled is a reserved customer, not a nullable `customerId`

- Status: Accepted
- Date: 2026-12-19

## Context

A user can start from a BIN or a log without naming a customer. `Car.customerId` is a non-null `String` and `ProjectStore.newCarId` requires an existing customer, so a car with no customer needs either a nullable id or a customer record that stands for "none".

## Decision

Cars started without a customer carry `customerId = "unfiled"` (`ProjectStore.UNFILED_CUSTOMER_ID`). The record `customers/unfiled.json` (name "Unfiled") is written by `ProjectStore.ensureUnfiledCustomer()` the first time a quick car is made or Unfiled is opened, never at startup. Filing a car (`ProjectStore.moveCar`) rewrites `car.json` with a new `customerId` and changes nothing else; the reserved id is refused as a target.

| | Nullable `customerId` | Reserved customer (chosen) |
|---|---|---|
| `car.json` schema | type becomes `String?`; unfiled cars write `null` | unchanged |
| Existing `car.json` | reads unchanged | reads unchanged |
| An older MxT reading new data | `null` fails to decode: the car is listed unreadable | reads as a customer named "Unfiled" |
| "A customer is open" state (controller, port, navigation) | a second "Unfiled is open" state through all three | unchanged: Unfiled is the open `Customer` |
| Sites that read the open customer or `car.customerId` | each needs a null branch (rail, customer home, Revisions, Main, log detail, plotter, agent) | only the picker hides the record |
| Test files that pass a `customerId` | 73 compile either way | 73 untouched |

## Consequences

- The customer picker, the agent and any other list of customers must hide or label the reserved record (`Customer.isUnfiled`); a customer a user names "Unfiled" is a different record.
- A customer's rail and home work for Unfiled with few changes (a different title and primary action).
- Deleting `unfiled.json` by hand cannot orphan a car: opening an unfiled car writes the record again.

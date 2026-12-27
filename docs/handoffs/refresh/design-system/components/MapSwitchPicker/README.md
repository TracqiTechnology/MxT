# MapSwitchPicker

On a MED17 car with map switching: which map switches a write goes to.

**You provide** the map switches found in the logs the step reads, the rows logged on each, and what "all" means for this step.

- In the WriteBand: a Picker reading "Map switches 0, 2", and a tick for everything: "All 10 map switches", or what all amounts to here ("All 63 tables").
- By default a write goes to the map switches the logs were driven on, because those are the ones the logs vouch for. Anything wider is opt-in.
- The Picker opens a Dialog of ten check rows, 0 to 9, each with its rows in the logs ("596 rows in the logs"). A switch without rows can still be ticked. The title counts "2 of 10".
- The button counts what will be written: "Write 12 tables to R6" at six tables a switch, "Write PFI share × 4 to R6".
- A step whose value belongs to one map switch (Boost Request) shows the ten as view pills under the kicker "Map switch" instead, and writes the open one unless "All 10 map switches" is ticked.
- Values that must agree on every switch (injector constants) are written to all of them without asking.
- Not shown on ME7, MED9 or Motronic, nor on a MED17 car without map switching.

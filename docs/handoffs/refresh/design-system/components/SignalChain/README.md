# SignalChain

**Not in use.** The Signal Chain step was removed from Boost: it showed what the other steps already show. The component is kept for reference only.

Boost's first step: the path from the load target to the load reached, with each step of the workflow that can close the gap shown as a card.

**You provide** the signals along the path (name and a plain word), the steps between them with their maps and the share of WOT rows within tolerance, which to fix first, the result, and anything else in the logs that holds the car back.

- The plate's title is the result as a sentence: "Average load reached 305.2 % of the 320 % target".
- **Nodes**: the signal name in `type-nav` over a plain word in `type-data-small` `tq-text-3` ("rlsol · load req."). The first node is where the target comes from: "LDRXN · target", or on MED17 "Boost limit · map switch 2".
- **Step cards** (`mx-chain-step`): a kicker ("Fix first" in `tq-bad`, "Then" in `tq-warn`, none when the step is fine), the step's name as its tab has it, its maps in mono, a 6px bar of rows OK, and "75 % of 603 rows OK". The bar takes `tq-ok`, `tq-warn` or `tq-bad` with the share. The fix-first card has a `mxt-bad-edge` border.
- A card is a link to its step. There is no detail panel and no write here: each step writes its own maps.
- Under the chain, one line per thing the logs show outside it: a `tq-warn` StatusDot, the fact with its count, and a link to the step that deals with it: "Direct injectors past 6 ms in 14 rows · PFI Share".
- ME7 and MED9 show Torque & Timing, VE Model (load to pressure and pressure to load) and Boost Control. MED17 shows Torque & Timing and Boost Control. Not on Motronic.
- It reads the logs of the revision on the car; the LogPicker line above it adds the WOT row count.

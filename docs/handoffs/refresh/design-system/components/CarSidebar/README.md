# CarSidebar

The left rail: the customer you're working with, their cars grouped by ECU family, the open car's sections, and the guide for the screen you're on.

**You provide** the customer (initials, name), their cars grouped by family with each family's tier, the open car and its sections, the current section, each section's state, and the name and guide address of the open step.

- Top: the customer switcher (avatar in `mxt-signal` on `mxt-signal-fill`, kicker "Customer", name, chevron). It opens the customer list. "You" holds your own cars; "Unfiled" holds cars without a customer.
- "All cars" goes to the customer's cars. Family headings are kickers.
- Only the open car expands; a `mxt-tree` line ties its sections to it. Sections by family:
  - ME7: Revisions · Logger · Plotter · Fueling · Air Model · Torque & Timing · Boost · Engine Speed · Drivetrain · Simulate · Tools · Setup.
  - MED17 and MED9: the same without Engine Speed and Drivetrain.
  - Motronic: Revisions · Logger · Plotter · Fueling · Air Model · Tools · Setup.
  A section the family can't calibrate is left out, never greyed.
- A section with work in it carries a state dot at its right edge (StatusDot): `is-ready` when one of its steps has something to write, `is-done` when all it had is in the draft. Read top to bottom, the dots are the car's to-do list.
- The current section has `aria-current="page"`: `mxt-signal-fill`, `tq-text`. Cars use body 14px semibold; sections use `type-nav`.
- "+ New car" follows the list and is scoped to this customer.
- At the bottom, above a `tq-line`: kicker "How to use" and the open step's name ("Fuel Trim") with an arrow-out icon. It opens that step's part of the guide in the browser. This is the only help on any screen: screens carry no instructions of their own.
- Width `size-rail`, rows `size-nav-row`, background `tq-nav` with a `tq-line` right edge.
- Compose: `NavRailItem` and `NavRailSubItem` (`ui/components/tq/NavRail.kt`); `HowToUseLink` (`ui/components/HowToUseLink.kt`) moves from each screen into the rail, fed by `EcuWorkflowDescriptor.calibrationGuide`.

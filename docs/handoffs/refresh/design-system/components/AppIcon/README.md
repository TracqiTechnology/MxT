# AppIcon

MxT's app icon: an amber piston crossed over a violet one on the night tile.

**You provide** the size. The size picks the drawing.

- 64px and up: the full drawing, `assets/Logos/mxt-icon.svg`. Two ring grooves, pin holes, slotted rods, a faint glow.
- 32 to 48px: `mxt-icon-32.svg`. Heavier rods, no slot, no glow.
- 16 to 24px: `mxt-icon-16.svg`. One ring groove, no pin hole.
- Never scale the full drawing below 64px. Use the drawing made for that size.
- macOS: `mxt-icon-macos.svg`, the tile at 824 of 1024px with a soft shadow, on Apple's icon grid. Windows and Linux: the tile fills the canvas.
- Colours: the pistons are `tq-amber` over `mxt-signal`. The tile runs #15111F to #08060E top to bottom, with a violet glow (#5B12C9) from the top right and a faint light edge.
- The tile is a superellipse. Don't crop it to a circle or a plain rounded square, and don't put the pistons on another ground: for that, use `mxt-mark.svg`.
- Don't set the icon beside the wordmark; each already carries the pistons.
- Build files are in `assets/AppIcon/`: `icon.ico`, the PNG drawn for each size, the script that assembles them, and `MxT-logo-kit.zip`, which also holds `icon.icns`. In the repo they live in `src/main/resources/icons/` and `scripts/`.

# Logo

MxT's wordmark: M, the crossed pistons, T, with the pistons standing in for the x.

**You provide** the ground it sits on. The ground picks the file; never recolour one.

- Dark grounds (`tq-bg`, `tq-nav`, plates): `assets/Logos/mxt-wordmark.svg`. Letters in `tq-text`, the amber piston (`tq-amber`) over the violet one (`mxt-signal`).
- Light grounds: `mxt-wordmark-light.svg`. Letters #15121D, amber #E8A80E, violet #7A58F0.
- One colour, for print, engraving or a busy ground: `mxt-wordmark-white.svg` on dark, `mxt-wordmark-ink.svg` on light.
- Size: 30px high in the app's header, which makes it 92px wide (it is 3.06 times as wide as it is tall). Never under 20px; smaller than that, use the AppIcon.
- Clear space: half the wordmark's height on every side.
- `mxt-mark.svg` is the pistons alone, for a dark ground where the letters would repeat a title next to it.
- Don't recolour, outline, tilt or stretch it, don't swap which piston is on top, and don't set "MxT" in type beside the icon in its place. In running text write MxT.
- Where SVG can't be used, `assets/Logos/png/` has each wordmark at 240px high.
- Compose: `painterResource(MxtBrand.wordmark)` at `MxtBrand.wordmarkHeight`, no tint.

#!/usr/bin/env python3
"""Draw the hardware reference charts of the ME7 calibration guide.

Writes documentation/images/charts/*.png. Each chart is a short table of thin horizontal bars: one hue,
one axis, the value at the tip of every bar. Colours and fonts are the design system's
(docs/design-system/tokens.md, dark theme); the fonts are the ones bundled with the app.

    python3 scripts/generate_charts.py

Needs matplotlib. The numbers live in CHARTS below; change them there and run the script.
"""

from pathlib import Path

import matplotlib

matplotlib.use("Agg")
import matplotlib.pyplot as plt
from matplotlib import font_manager
from matplotlib.patches import PathPatch, Rectangle
from matplotlib.path import Path as MplPath

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "documentation" / "images" / "charts"
FONTS = ROOT / "src" / "main" / "resources" / "fonts"

# Design tokens, dark theme.
PLATE = "#08060E"        # tq-plate-2: chart plot background
TEXT = "#F7F3FF"         # tq-text
TEXT_2 = "#B4ADC6"       # tq-text-2
TEXT_3 = "#8C85A0"       # tq-text-3, chart-axis
LINE = (1, 1, 1, 0.08)   # tq-line, chart-grid
BAR = "#F9B925"          # chart-1 (amber)


def font(file):
    font_manager.fontManager.addfont(str(FONTS / file))
    return font_manager.FontProperties(fname=str(FONTS / file))


DISPLAY = font("ChakraPetch-Bold.ttf")
BODY = font("SchibstedGrotesk-Regular.ttf")
MONO = font("JetBrainsMono-Medium.ttf")
MONO_BOLD = font("JetBrainsMono-Bold.ttf")

# The canvas is laid out in pixels at twice the size the guide shows it (800 px wide).
W = 1600
DPI = 200
MARGIN = 56
HEAD = 150               # title and subtitle
ROW = 72                 # one bar and the air above it
BAR_H = 36               # 18 px as shown: a thin mark, never a block
RADIUS = 8               # rounded data end; the baseline end stays square
LABELS = 250             # width of the category column
VALUE_GAP = 16
FOOT = 40


def px(size):
    """Font size in points for a height in canvas pixels."""
    return size * 72 / DPI


def bar(ax, x, y, w, h):
    """A bar from the baseline x: square at the baseline, rounded at the data end."""
    r = min(RADIUS, w, h / 2)
    k = 0.5523 * r
    verts = [
        (x, y), (x + w - r, y),
        (x + w - r + k, y), (x + w, y + r - k), (x + w, y + r),
        (x + w, y + h - r),
        (x + w, y + h - r + k), (x + w - r + k, y + h), (x + w - r, y + h),
        (x, y + h), (x, y),
    ]
    codes = [
        MplPath.MOVETO, MplPath.LINETO,
        MplPath.CURVE4, MplPath.CURVE4, MplPath.CURVE4,
        MplPath.LINETO,
        MplPath.CURVE4, MplPath.CURVE4, MplPath.CURVE4,
        MplPath.LINETO, MplPath.CLOSEPOLY,
    ]
    ax.add_patch(PathPatch(MplPath(verts, codes), facecolor=BAR, edgecolor="none", zorder=3))


def canvas(rows):
    h = HEAD + rows * ROW + FOOT
    fig = plt.figure(figsize=(W / DPI, h / DPI), dpi=DPI)
    ax = fig.add_axes([0, 0, 1, 1])
    ax.set_xlim(0, W)
    ax.set_ylim(h, 0)
    ax.axis("off")
    fig.patch.set_facecolor(PLATE)
    ax.add_patch(Rectangle((1, 1), W - 2, h - 2, fill=False, edgecolor=LINE, linewidth=1))
    return fig, ax, h


def heading(ax, title, subtitle):
    ax.text(MARGIN, 70, title, fontproperties=DISPLAY, fontsize=px(40), color=TEXT, va="baseline")
    ax.text(MARGIN, 112, subtitle, fontproperties=BODY, fontsize=px(25), color=TEXT_2, va="baseline")


def panel(ax, x0, x1, labels, values, fmt, kicker=None, reference=None, show_labels=True):
    """One measure: a row per label, bars from the baseline x0, scaled so the longest bar ends before x1."""
    room = 150                                           # for the value at the tip of the longest bar
    scale = (x1 - x0 - room) / max(values)
    top = HEAD
    if kicker:
        ax.text(x0, top - 6, kicker.upper(), fontproperties=MONO_BOLD, fontsize=px(19), color=TEXT_3, va="baseline")
    for i, (label, value) in enumerate(zip(labels, values)):
        y = top + i * ROW + (ROW - BAR_H) / 2
        mid = y + BAR_H / 2
        if show_labels:
            ax.text(MARGIN, mid, label, fontproperties=MONO, fontsize=px(24), color=TEXT_2, va="center")
        bar(ax, x0, y, value * scale, BAR_H)
        ax.text(x0 + value * scale + VALUE_GAP, mid, fmt(value), fontproperties=MONO, fontsize=px(25),
                color=TEXT, va="center", zorder=5,
                bbox=dict(facecolor=PLATE, edgecolor="none", pad=3))   # keeps a reference line off the figures
    bottom = top + len(labels) * ROW
    ax.plot([x0, x0], [top + 8, bottom - 8], color=TEXT_3, alpha=0.55, linewidth=1, zorder=2)   # the baseline
    if reference:
        # A hairline behind the bars, and a notch in the plate colour through every bar that passes it.
        value, text = reference
        x = x0 + value * scale
        ax.plot([x, x], [top + 8, bottom + 4], color=TEXT_3, linewidth=1, zorder=2)
        for i, v in enumerate(values):
            if v > value:
                y = top + i * ROW + (ROW - BAR_H) / 2
                ax.add_patch(Rectangle((x - 2, y), 4, BAR_H, facecolor=PLATE, edgecolor="none", zorder=4))
        ax.text(x, bottom + 26, text, fontproperties=MONO, fontsize=px(19), color=TEXT_2, va="baseline", ha="center")


def number(value):
    return f"{value:,.0f}"


def percent(value):
    return f"{value:.0f}%"


TURBOS = ["K03", "K04", "RS6", "650R", "770R"]

CHARTS = [
    ("turbo_airflow.png", "Turbo airflow", "Maximum airflow of one turbo, g/s",
     [("", TURBOS, [120, 166, 196, 287, 370], number, None)]),
    ("maf_airflow.png", "MAF housing airflow", "Maximum airflow the housing can measure, g/s",
     [("", ["73 mm (stock)", "83 mm (RS4)", "85 mm (Hitachi)", "89 mm (HPX)"], [337, 498, 493, 800], number, None)]),
    ("fuel_demand.png", "Total fuel demand at 10:1 AFR", "2.7 L biturbo, both turbos, cc/min",
     [("", TURBOS, [1000, 1400, 1600, 2200, 3024], number, None)]),
    ("injector_size.png", "Injector size", "V6 biturbo, each of six injectors, cc/min",
     [("", TURBOS, [340, 470, 540, 740, 1000], number, None)]),
    ("load_hp.png", "Theoretical load and horsepower", "2.7 L V6",
     [("Load", TURBOS, [155, 210, 240, 354, 460], percent, (191, "Stock M-box limit 191%")),
      ("Horsepower", TURBOS, [320, 440, 500, 740, 960], number, None)]),
]


def main():
    OUT.mkdir(parents=True, exist_ok=True)
    for file, title, subtitle, panels in CHARTS:
        rows = len(panels[0][1])
        fig, ax, _ = canvas(rows)
        heading(ax, title, subtitle)
        left = MARGIN + LABELS
        width = (W - MARGIN - left) / len(panels)
        for i, (kicker, labels, values, fmt, reference) in enumerate(panels):
            x0 = left + i * width
            panel(ax, x0, x0 + width, labels, values, fmt,
                  kicker=kicker if len(panels) > 1 else None, reference=reference, show_labels=(i == 0))
        fig.savefig(OUT / file, facecolor=PLATE, dpi=DPI)
        plt.close(fig)
        print(f"wrote documentation/images/charts/{file}")


if __name__ == "__main__":
    main()

#!/usr/bin/env python3
"""Assembles the click-through prototype artboard from src/."""
import json, re, subprocess, sys
from pathlib import Path
HERE = Path(__file__).resolve().parent
SRC, OUT = HERE / 'src', HERE / 'built'
FONT = ('<link href="https://fonts.googleapis.com/css2?family=Chakra+Petch:wght@600;700&amp;'
        'family=Schibsted+Grotesk:wght@400;500;600;700&amp;family=JetBrains+Mono:wght@500;600;700&amp;display=swap" rel="stylesheet">')
js = 'class Component extends DCLogic {\n' + '\n'.join((SRC / f).read_text() for f in ('core.js', 'common.js', 'plot.js', 'boost.js', 'me7.js', 'extras.js', 'med17.js')) + '}\n'
chk = HERE / 'checks' / 'proto.js'; chk.write_text('class DCLogic { constructor(p) { this.props = p || {}; } setState(s) { Object.assign(this.state, s); } }\n' + js + '\nmodule.exports = Component;\n')
r = subprocess.run(['node', '--check', str(chk)], capture_output=True, text=True)
if r.returncode: sys.exit(r.stderr)
props = {"accent": {"editor": "color", "default": "#A98BFF", "options": ["#A98BFF", "#52A8FF", "#B8F516", "#FF7A59"]}, "action": {"editor": "color", "default": "#F9B925", "options": ["#F9B925", "#F7F3FF", "#B8F516"]},
         "buttons": {"editor": "enum", "options": ["Outlined", "Filled"], "default": "Outlined"}, "density": {"editor": "enum", "options": ["Comfortable", "Compact"], "default": "Comfortable"}, "$preview": {"width": 1440, "height": 900}}
assert '</script' not in js and "'" not in json.dumps(props)
html = f'''<!doctype html>
<html lang="en">
<head>
<meta charset="utf-8">
<title>MxT click-through prototype</title>
<script src="./support.js"></script>
</head>
<body>
<x-dc>
<helmet>
{FONT}
<style>
{(SRC / 'style.css').read_text().strip()}
</style>
</helmet>
{(SRC / 'template.html').read_text().strip().replace('@@PLOT@@', (SRC / 'plot.html').read_text().strip())}
</x-dc>
<script type="text/x-dc" data-dc-script data-props='{json.dumps(props)}'>
{js}</script>
</body>
</html>
'''
OUT.mkdir(parents=True, exist_ok=True)
(OUT / 'Prototype.dc.html').write_text(html)
(OUT / 'canvas.json').write_text(json.dumps({"v": 3, "createdOnFiles": {"v": 1, "at": "2026-12-24T18:00:00Z"}, "title": "Prototype test", "launch": {"view": "focused", "file": "Prototype.dc.html"}, "pages": [],
    "boards": {"Prototype.dc.html": {"x": 0, "y": 0, "w": 1440, "h": 900, "expand": "fill", "is_interactive": True, "title": "MxT click-through prototype"}}, "order": ["Prototype.dc.html"], "notes": {}, "designSystems": []}))
print('built', len(html), 'bytes; js', len(js))

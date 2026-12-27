(function () {
  // MxT helpers for previews and HTML mock-ups. Colours are read from tokens.css, never hard-coded.
  function tokenValue(name, depth) {
    var v = getComputedStyle(document.documentElement).getPropertyValue('--' + name).trim();
    var a = /^var\(--([A-Za-z0-9_.-]+)\)$/.exec(v);
    return a && (depth || 0) < 8 ? tokenValue(a[1], (depth || 0) + 1) : v;
  }
  function tokenRGB(name) {
    var m = /^#([0-9a-f]{6})$/i.exec(tokenValue(name));
    if (!m) return null;
    var n = parseInt(m[1], 16);
    return [(n >> 16) & 255, (n >> 8) & 255, n & 255];
  }
  function rgba(name, a) {
    var c = tokenRGB(name) || [255, 255, 255];
    return 'rgba(' + c[0] + ',' + c[1] + ',' + c[2] + ',' + a.toFixed(3) + ')';
  }
  function clamp(t) { return Math.max(0, Math.min(1, t)); }
  function el(tag, text, cls) {
    var e = document.createElement(tag);
    if (text != null) e.textContent = text;
    if (cls) e.className = cls;
    return e;
  }

  var MxT = {
    /** Map value fill: mxt-signal from alpha .05 (lowest value) to .55 (highest). t = (v - lo) / (hi - lo). */
    mapFill: function (t) { return rgba('mxt-signal', 0.05 + clamp(t) * 0.5); },
    /** Map change fill: amber up, blue down, alpha .14 to .5 by |pct| / maxAbs. No change: no fill. */
    changeFill: function (pct, maxAbs) {
      if (!pct || !maxAbs) return 'transparent';
      return rgba(pct > 0 ? 'tq-amber' : 'tq-blue', 0.14 + clamp(Math.abs(pct) / maxAbs) * 0.36);
    },
    /** Signed number with a real minus sign: fmt(-7.52, 1) -> "−7.5", fmt(3, 1, true) -> "+3.0". */
    fmt: function (n, digits, plus) {
      var s = Math.abs(n).toLocaleString('en-US', { minimumFractionDigits: digits || 0, maximumFractionDigits: digits || 0 });
      return (n < 0 ? '−' : (plus && n > 0 ? '+' : '')) + s;
    },
    /** SVG path through points [[x, y], ...] scaled into box {x, y, w, h} over domain {x0, x1, y0, y1}. */
    linePath: function (pts, box, dom) {
      return pts.map(function (p, i) {
        var x = box.x + (p[0] - dom.x0) / (dom.x1 - dom.x0) * box.w;
        var y = box.y + box.h - (p[1] - dom.y0) / (dom.y1 - dom.y0) * box.h;
        return (i ? 'L' : 'M') + x.toFixed(1) + ' ' + y.toFixed(1);
      }).join(' ');
    },
    /**
     * Fills a <table class="mx-map"> (MapTable). o = {
     *   corner: 'rpm \\ load', xs: [...], ys: [...],
     *   cell: function (r, c, x, y) -> number, or null for an empty cell,
     *   view: 'value' (violet ramp by value, the default), 'change' (amber up, blue down; cell returns a signed %)
     *         or 'count' (violet ramp by count; an empty cell stays blank),
     *   dp: decimals, ring: function (r, c) -> true for a ringed cell, ringX: an x value whose header is ringed,
     *   rowLabel: function (y) -> text, pick: {row: index, on: function (r)} to make row headers pickable }.
     */
    mapTable: function (table, o) {
      var view = o.view || 'value', dp = o.dp == null ? 2 : o.dp, vals = [], lo = Infinity, hi = -Infinity, mx = 0;
      o.ys.forEach(function (y, r) {
        vals.push(o.xs.map(function (x, c) {
          var v = o.cell(r, c, x, y);
          if (v != null) { lo = Math.min(lo, v); hi = Math.max(hi, v); mx = Math.max(mx, Math.abs(v)); }
          return v;
        }));
      });
      table.textContent = '';
      var head = el('tr'), th0 = el('th', o.corner || '');
      th0.style.textAlign = 'right'; th0.style.paddingRight = '8px';
      head.appendChild(th0);
      o.xs.forEach(function (x) { head.appendChild(el('th', String(x), o.ringX === x ? 'is-ringed' : '')); });
      table.appendChild(el('thead')).appendChild(head);
      var body = table.appendChild(el('tbody'));
      o.ys.forEach(function (y, r) {
        var tr = body.appendChild(el('tr')), th = tr.appendChild(el('th')), label = o.rowLabel ? o.rowLabel(y) : String(y);
        if (o.pick) {
          var b = th.appendChild(el('button', label, 'mx-map-rowpick'));
          b.setAttribute('aria-pressed', String(o.pick.row === r));
          b.addEventListener('click', function () { o.pick.row = r; if (o.pick.on) o.pick.on(r); MxT.mapTable(table, o); });
        } else th.textContent = label;
        o.xs.forEach(function (x, c) {
          var v = vals[r][c], td = tr.appendChild(el('td'));
          if (v == null) { td.textContent = ''; return; }
          if (view === 'change') {
            td.textContent = v ? MxT.fmt(v, dp, true) : '·';
            if (!v) td.className = 'is-zero';
            td.style.background = MxT.changeFill(v, mx);
          } else {
            td.textContent = view === 'count' ? String(v) : v.toFixed(dp);
            td.style.background = MxT.mapFill(hi > lo ? (v - (view === 'count' ? 0 : lo)) / (hi - (view === 'count' ? 0 : lo)) : 0);
          }
          if (o.ring && o.ring(r, c, x, y)) td.classList.add('is-ringed');
        });
      });
      return { lo: lo, hi: hi, maxAbs: mx };
    },
    /** A repeatable 0..1 number for mock data: MxT.hash(row, column, seed). */
    hash: function (a, b, s) {
      var n = Math.sin(a * 127.1 + b * 311.7 + (s || 0) * 74.7) * 43758.5453;
      return n - Math.floor(n);
    }
  };
  window.MxT = MxT;
})();

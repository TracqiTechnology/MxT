  // ───────────── ME7, and the older ECUs that work the same way (MED9, Motronic) ─────────────
  inpF(c, key, label, def, unit, o) { return Object.assign({ label, isInput: true, cls: 'in', t: 'in:' + key, value: c.inp[key] == null ? String(def) : c.inp[key], unit: unit || '', set: this.act((_, e) => { c.inp[key] = e.target.value; }) }, o); }
  // an axis as a row of cells: what the revision holds, or the breakpoints to write, each of which can be typed over
  axisVals(c, id, base) { return base.map((b, i) => { const n = parseFloat(c.inp[id + i]); return c.inp[id + i] != null && isFinite(n) ? n : b; }); }
  axisRow(c, id, label, unit, vals, was, fmt, edit) {
    const lo = Math.min.apply(null, vals), span = (Math.max.apply(null, vals) - lo) || 1;
    return { label, unit, cells: vals.map((x, i) => ({ isInput: !!edit, isPlain: !edit, t: 'ax:' + id + ':' + i, aria: label + ' ' + (i + 1), value: edit && c.inp[id + i] != null ? c.inp[id + i] : fmt(x),
      st: this.heat((x - lo) / span) + (edit && fmt(x) !== fmt(was[i]) ? ';outline:1.5px solid rgba(var(--amr),.85)' : ''), set: edit ? this.act((_, e) => { c.inp[id + i] = e.target.value; }) : null })) };
  }
  axisClear(c, id) { Object.keys(c.inp).forEach(q => { if (q.indexOf(id) === 0 && /^\d+$/.test(q.slice(id.length))) delete c.inp[q]; }); }
  // ── a table of calculated values, each of which can be typed over before the write ──
  edKey(id, r, k) { return 'ed:' + id + ':' + r + ':' + k; }
  edKeys(c, id) { const p = 'ed:' + id + ':'; return Object.keys(c.inp).filter(q => q.indexOf(p) === 0); }
  // what a cell holds: the value typed over it, else one written by hand before, else the calculated one
  edAt(c, id, r, k, calc) { const h = ((c.file.ed || {})[id] || {})[r + ':' + k], t = parseFloat(c.inp[this.edKey(id, r, k)]); return isFinite(t) ? t : h != null ? h : calc; }
  // a write takes the typed values with it: from then on they are what the draft holds
  edHold(c, ids) { const E = c.file.ed = c.file.ed || {}; ids.forEach(id => this.edKeys(c, id).forEach(q => { const t = parseFloat(c.inp[q]); if (isFinite(t)) (E[id] = E[id] || {})[q.split(':').slice(2).join(':')] = t; delete c.inp[q]; })); }
  edClear(c, ids) { ids.forEach(id => this.edKeys(c, id).forEach(q => delete c.inp[q])); }
  // a value set by hand: typed now, or written by hand before
  handAt(c, id, r, k) { const h = ((c.file.ed || {})[id] || {})[r + ':' + k], t = parseFloat(c.inp[this.edKey(id, r, k)]); return isFinite(t) ? t : h != null ? h : null; }
  // where a rising row reaches a value, carried on along its last segment
  invRow(xs, vs, t) { const X = [0].concat(xs), V = [0].concat(vs), n = X.length - 1; for (let i = 1; i <= n; i++) { const a = V[i - 1], b = V[i]; if (b > a && t >= a && t <= b) return X[i - 1] + (X[i] - X[i - 1]) * (t - a) / (b - a); } const d = V[n] - V[n - 1]; return t <= 0 ? 0 : d > 0 ? X[n] + (X[n] - X[n - 1]) * (t - V[n]) / d : X[n]; }
  // the torque map A (torque by load) and its inverse B (load by torque) are written together and have to agree: a cell set by hand in one stays as set, and the other map's row follows it
  pair(c, A, B, ax, tq, ys, fA, fB, s) {
    const has = (id, r, len) => { for (let k = 0; k < len; k++) if (this.handAt(c, id, r, k) != null) return true; return false; }, memo = {};
    const rowA = r => memo['a' + r] || (memo['a' + r] = ax.map((x, k) => { const h = this.handAt(c, A, r, k); return h != null ? h : fA(r, k, x, ys[r]); }));
    const rowB = r => memo['b' + r] || (memo['b' + r] = tq.map((t, j) => { const h = this.handAt(c, B, r, j); return h != null ? h : has(A, r, ax.length) ? this.invRow(ax, rowA(r), s * t) : fB(r, j, t, ys[r]); }));
    return { fA: (r, k, x, y) => (has(B, r, tq.length) ? Math.min(99, s * this.invRow(tq, rowB(r), x)) : fA(r, k, x, y)), fB: (r, j, t, y) => (has(A, r, ax.length) ? this.invRow(ax, rowA(r), s * t) : fB(r, j, t, y)) };
  }
  // rows named by o.ro are worked out from the others and cannot be typed over
  etbl(c, id, o) {
    const dp = o.dp == null ? 2 : o.dp, fx = z => z.toFixed(dp), held = (c.file.ed || {})[id] || {}, ro = o.ro || (() => false), xs = o.xs, ys = o.ys; let lo = Infinity, hi = -Infinity, n = 0;
    const kr = o.kr || (r => r);
    const v = ys.map((y, r) => xs.map((x, k) => { const calc = o.f(r, k, x, y); if (ro(r)) return { z: calc };
      const h = held[kr(r) + ':' + k], base = h != null ? h : calc, raw = c.inp[this.edKey(id, kr(r), k)], t = parseFloat(raw), mine = raw != null && isFinite(t) && fx(t) !== fx(base), z = mine ? t : base; if (mine) n++; lo = Math.min(lo, z); hi = Math.max(hi, z); return { z, raw, mine }; }));
    if (o.lo != null) lo = o.lo; if (o.hi != null) hi = o.hi; const span = hi - lo || 1, fit = o.fit || (o.size === 'wide' && xs.length >= 8), AM = 'outline:1.5px solid rgba(var(--amr),.85)';
    return this.B('ETable', { title: o.title, note: n ? n + ' by hand' : o.note || '', corner: o.corner || '', size: o.size, edits: n, tcls: 'mp ed' + (fit ? ' fit' + (o.tight ? ' f14' : '') : dp >= 3 ? ' w3' : ''),
      actions: n ? [this.btn('Reset', this.act(() => this.edClear(c, [id])), { t: 'reset:' + id })] : [],
      xs: xs.map(x => ({ t: o.xf ? o.xf(x) : x })), rows: ys.map((y, r) => { const plain = ro(r), h = o.yf ? o.yf(y) : y; return { h, ed: !plain, ro: plain, cells: xs.map((x, k) => { const q = v[r][k], key = this.edKey(id, kr(r), k);
        // a value typed by hand is amber; a calculated one that differs from the file keeps the ring it has on pages that mark those
        return plain ? { value: fx(q.z), st: this.heat(0) } : { k: key, value: q.raw != null ? q.raw : fx(q.z), st: this.heat((q.z - lo) / span) + (o.line && o.line(r, k, x, y) ? ';box-shadow:' + (o.lineDir === 'left' ? '-3px 0 0' : '0 -3px 0') + ' #52A8FF' : ''), ist: q.mine ? 'color:var(--am);font-weight:700;' + AM : o.ring && o.ring(r, k, x, y) ? AM : '', aria: id + ' ' + h + ' ' + (o.xf ? o.xf(x) : x),
          set: this.act((_, e) => { if (isFinite(parseFloat(e.target.value))) c.inp[key] = e.target.value; else delete c.inp[key]; }) }; }) }; }) });
  }
  // dead time by battery voltage: the value at 14 V fills the curve by 1/V, and each point can be typed over with the data sheet's
  deadTime(c, S, id) {
    const F = c.file, d14 = Math.max(0.05, this.valF(c, 'dead14', F.tvub14)), fill = this.fx(d14, 2) !== this.fx(F.tvub14, 2), two = fill || this.edKeys(c, id).length > 0, held = (F.ed || {})[id] || {};
    S.blocks.push(this.B('Fields', { size: 'third', title: 'Dead Time', rows: [this.inpF(c, 'dead14', 'Dead time at 14 V', this.fx(F.tvub14, 2), 'ms', { set: this.act((_, e) => { c.inp.dead14 = e.target.value; this.edClear(c, [id]); if (F.ed) delete F.ed[id]; }) })] }));
    const tab = this.etbl(c, id, { size: 'half', title: id + ' · ms by battery voltage', corner: 'V', xs: [8, 9, 10, 11, 12, 13, 14, 15, 16], ys: two ? [this.inRev(c), 'Entered'] : [this.inRev(c)], dp: 2, kr: () => 0, ro: r => two && r === 0,
      f: (r, k, x) => (two && r === 0 ? (held['0:' + k] != null ? held['0:' + k] : F.tvub14 * 14 / x) : d14 * 14 / x), ring: r => fill && r === 1 });
    S.blocks.push(tab);
    return { changed: fill || tab.edits > 0, hold: () => { F.tvub14 = d14; delete c.inp.dead14; this.edHold(c, [id]); } };
  }
  valF(c, key, def) { const v = parseFloat(c.inp[key] == null ? def : c.inp[key]); return isFinite(v) ? v : +def; }
  // a constant shown with the value the file has, and typed over: amber while it differs, as a typed table cell is
  conF(c, key, label, def, unit, o) { const f = this.inpF(c, key, label, def, unit, o), t = parseFloat(c.inp[key]); if (c.inp[key] != null && isFinite(t) && t !== parseFloat(def)) f.cls = 'in ty'; return f; }
  HST() { return 'display:flex;align-items:center;gap:12px;padding-bottom:10px;min-height:38px'; }
  plainF(label, value, unit) { return { label, isPlain: true, value, unit: unit || '' }; }
  mapT(c, title, o) { // a load-by-rpm map with a believable shape
    const xs = o.xs || [9.75, 20.25, 30, 50.25, 69.75, 90, 110.25, 129.75, 150, 170.25, 191.25], ys = o.ys || this.RPM16();
    return this.tbl(Object.assign({ c, title, corner: o.corner || 'rpm \\ load', xs, ys, dp: 2 }, o));
  }
  RPM16() { return [440, 720, 1000, 1240, 1520, 1760, 2000, 2520, 3000, 3520, 4000, 4520, 5000, 5520, 6000, 6520]; }

  pgMe7(c, S, step, key) {
    const R = c.rail;
    if (R === 'Fueling' && step === 'Injectors') return this.me7Injectors(c, S, key);
    if (R === 'Fueling' && step === 'Lambda Target') return this.me7Lambda(c, S, key);
    if (R === 'Fueling') return this.me7Maf(c, S, key);
    if (R === 'Air Model' && step === 'MAP Sensor') return this.me7Map(c, S, key);
    if (R === 'Air Model' && step === 'VE Model') return this.me7Ve(c, S, key);
    if (R === 'Air Model' && step === 'Displacement') return this.me7Displacement(c, S, key);
    if (R === 'Air Model') return this.me7AlphaN(c, S, key);
    if (R === 'Engine Speed') return step === 'Idle' ? this.me7Idle(c, S, key) : this.me7RevLimit(c, S, key);
    if (R === 'Drivetrain') return step === 'Speed Limit' ? this.me7SpeedLimit(c, S, key) : step === 'Traction' ? this.me7Traction(c, S, key) : this.me7Wheels(c, S, key);
    if (R === 'Torque & Timing') return this.me7Torque(c, S, key);
    if (step === 'Boost Request') return this.me7Request(c, S, key);
    if (step === 'Throttle Handoff') return this.me7Handoff(c, S, key);
    if (step === 'Boost Control') return this.pgBoostControl(c, S, key);
    return this.me7Intake(c, S, key);
  }

  // the full-throttle mixture is a choice no log can make: one number, and LAMFA follows the car's own boost onset down to it
  me7Lambda(c, S, key) {
    const F = c.file, cur = F.lam == null ? 0.82 : F.lam, tg = Math.max(0.7, Math.min(1, this.valF(c, 'lam', cur))), changed = this.fx(tg, 2) !== this.fx(cur, 2), wb = !c.lack.wideband && this.logsOf(c, 'car').n > 0;
    const RP = [1000, 1500, 2000, 2500, 3000, 3500, 4000, 4500, 5000, 5500, 6000, 6500], at = (L, r) => 1 - (1 - L) * Math.min(1, this.spool(c, r) * 1.04), cell = (L, r, p) => 1 - (1 - at(L, r)) * Math.max(0, Math.min(1, (p - 60) / 30));
    S.blocks.push(this.top(c, 'car', null, key, { noLogs: !wb }));
    S.blocks.push(this.B('Fields', { size: 'third', title: 'Lambda at full load', rows: [this.plainF(this.inRev(c), this.fx(cur, 2), 'λ'), this.inpF(c, 'lam', 'Target', this.fx(cur, 2), 'λ')] }));
    S.blocks.push(this.chart({ size: 'half', title: 'Full throttle', x: [1000, 6500], y: [0.7, 1.05], xt: [1000, 2000, 3000, 4000, 5000, 6000], yt: [0.7, 0.8, 0.9, 1], xl: 'rpm', yl: 'λ', legend: [[this.inRev(c), '#8C85A0', 1], ['Target', 'var(--ac)']].concat(wb ? [['Logged', '#52A8FF']] : []),
      series: [{ pts: RP.map(r => [r, at(cur, r)]), c: '#8C85A0', dash: '6 6', w: 1.5 }, { pts: RP.map((r, i) => [r, this.edAt(c, 'LAMFA', i, 5, at(tg, r))]), c: 'var(--ac)' }], dots: wb ? RP.filter(r => r >= 2000).map((r, i) => [r, at(cur, r) * (1 + 0.016 * (this.hash(i, 7) - 0.5)), '#52A8FF', 3]) : [] }));
    const tab = this.tbl({ c, ed: 'LAMFA', size: 'wide', title: 'LAMFA · λ', note: changed ? 'Calculated' : this.inRev(c), corner: 'rpm \\ requested torque %', xs: [0, 20, 40, 60, 80, 100], ys: RP, dp: 2, lo: 0.7, hi: 1, f: (r, k, x, y) => cell(changed ? tg : cur, y, x), ring: (r, k, x, y) => changed && this.fx(cell(tg, y, x), 2) !== this.fx(cell(cur, y, x), 2) }); S.blocks.push(tab);
    S.blocks.push(this.band(c, 'lamfa', 'LAMFA', 'Write LAMFA', { changed: changed || tab.edits > 0, change: 'LAMFA', onWrite: () => { if (changed) F.lam = tg; delete c.inp.lam; this.edHold(c, ['LAMFA']); }, vals: [{ k: 'Lambda at full load · ' + this.inRev(c), was: this.fx(cur, 2), now: this.fx(tg, 2), unit: 'λ' }] }));
  }

  // one table to a view, and one write to a table
  me7Injectors(c, S, key) {
    const K = this.cap(c), F = c.file, mot = K.k === 'FGAT0', v = this.viewOf(c, key, K.k), inj = Math.max(50, this.valF(c, 'inj', F.inj0)), di = c.tpl === 'med9';
    if (F.khfmInj == null) F.khfmInj = F.krkteInj; if (F.tvub14 == null) F.tvub14 = 0.8; if (F.temin == null) F.temin = 0.6;
    S.blocks.push(this.top(c, 'car', [K.k].concat(mot ? ['KHFM'] : [], ['TVUB', 'TEMIN'], K.fkkvs ? ['FKKVS'] : []), key, { noLogs: v !== 'FKKVS' }));
    const size = this.B('Fields', { size: 'third', title: 'Fuel Injector', rows: [this.inpF(c, 'inj', di ? 'Injector Size at 100 bar' : 'Injector Size', F.inj0, 'cc/min')].concat(di ? [this.inpF(c, 'railp', 'Rail pressure', 110, 'bar')] : []) });
    if (v === K.k) {
      const disp = this.valF(c, 'disp', F.disp), cyl = this.valF(c, 'cyl', F.cyl), dens = this.valF(c, 'dens', 0.755), afr = this.valF(c, 'afr', 14.7), vc = disp / Math.max(1, cyl), nw = 1.2929 * vc * 0.01 / (afr * (inj * dens / 60000));
      S.blocks.push(size);
      S.blocks.push(this.B('Fields', { size: 'third', title: 'Fuel Properties', rows: [this.inpF(c, 'dens', 'Gasoline Density', 0.755, 'g/cc'), this.inpF(c, 'afr', 'Stoichiometric A/F Ratio', 14.7, '')] }));
      S.blocks.push(this.B('Fields', { size: 'third', title: 'Engine Parameters', rows: [this.plainF('Air Density', '1.2929', 'g/dm³'), this.inpF(c, 'disp', 'Engine Displacement', F.disp, 'dm³'), this.inpF(c, 'cyl', 'Number of Cylinders', F.cyl, ''), this.plainF('Cylinder Displacement', this.fx(vc, 3), 'dm³')] }));
      // Motronic scales the stock constant by the injector ratio; the others get it from first principles
      if (mot) S.blocks.push(this.band(c, 'krkte', 'FGAT0', 'Write FGAT0', { always: true, changed: inj !== F.krkteInj, onWrite: () => { F.krkteInj = inj; }, vals: [{ k: this.inRev(c), was: this.fx(128 * F.inj0 / F.krkteInj, 0), now: this.fx(128 * F.inj0 / inj, 0), unit: '' }] }));
      else { // the consumption display works from the injector's flow, held in KVB: it follows the injector in the same write
        const kvb0 = F.kvb == null ? F.krkteInj : F.kvb, kv = K.kvb && this.fx(inj, 0) !== this.fx(kvb0, 0), ch = this.fx(nw, 4) !== this.fx(F.krkte, 4);
        S.blocks.push(this.band(c, 'krkte', kv ? K.k + ' · KVB' : K.k, kv ? 'Write 2 maps' : 'Write ' + K.k, { always: true, changed: ch || kv, maps: kv ? [K.k, 'KVB'] : [K.k], change: K.k,
          vals: [{ k: this.inRev(c), was: this.fx(F.krkte, 4), now: this.fx(nw, 4), unit: 'ms/%' }, kv && { k: 'Consumption display', was: this.fx(kvb0, 0), now: this.fx(inj, 0), unit: 'cm³/min' }], onWrite: () => { F.krkte = nw; F.krkteInj = inj; if (K.kvb) F.kvb = inj; } })); }
    } else if (v === 'KHFM') {
      S.blocks.push(size);
      S.blocks.push(this.band(c, 'khfm', 'KHFM', 'Write KHFM', { always: true, changed: inj !== F.khfmInj, onWrite: () => { F.khfmInj = inj; }, vals: [{ k: this.inRev(c), was: this.fx(F.khfm * F.khfmInj / F.inj0, 1), now: this.fx(F.khfm * inj / F.inj0, 1), unit: '' }] }));
    } else if (v === 'TVUB') {
      // dead time is the injector's own, from its data sheet: it does not follow the flow rate
      const D = this.deadTime(c, S, 'TVUB');
      S.blocks.push(this.band(c, 'tvub', 'TVUB', 'Write TVUB', { always: true, changed: D.changed, onWrite: () => { D.hold(); F.tvubInj = inj; } }));
    } else if (v === 'TEMIN') {
      // the shortest pulse the ECU will command has to stay under what idle needs with the constant in the draft
      const idle = 1.6 * F.inj0 / F.krkteInj, sug = Math.min(F.temin, Math.round(idle * 37.5) / 100), tgt = Math.max(0.05, this.valF(c, 'temin', sug)), changed = this.fx(tgt, 2) !== this.fx(F.temin, 2);
      S.blocks.push(this.B('Fields', { size: 'third', title: 'Minimum Pulse', rows: [this.plainF('Injection time at idle', this.fx(idle, 2), 'ms'), this.inpF(c, 'temin', 'Target TEMIN', this.fx(sug, 2), 'ms')] }));
      S.blocks.push(this.band(c, 'temin', 'TEMIN', 'Write TEMIN', { always: true, changed, vals: [{ k: this.inRev(c), was: this.fx(F.temin, 2), now: this.fx(tgt, 2), unit: 'ms' }], onWrite: () => { F.temin = tgt; delete c.inp.temin; } }));
    } else {
      const e = this.noLogs(c, 'car'); if (e) { S.blocks.push(e); return; }
      const wr = this.wrote(c, 'fkkvs');
      S.blocks.push(this.mapT(c, 'FKKVS · correction', { corner: 'rpm \\ ms', xs: [1, 1.5, 2, 3, 4, 6, 8, 10, 12, 14, 16, 20], note: wr ? this.inRev(c) : 'Proposed', dp: 3, f: (r, k) => 1 + 0.05 * (this.hash(r, k, 3) - 0.5) * Math.exp(-k / 5), ring: (r, k) => !wr && this.hash(r, k, 8) > 0.8 }));
      S.blocks.push(this.band(c, 'fkkvs', 'FKKVS', 'Write FKKVS', { always: true }));
    }
  }

  // one MAF curve, corrected from every log on the revision: the trims where lambda control ran, the wideband at full load
  me7Maf(c, S, key) {
    const K = this.cap(c), F = c.file, hs = c.inp.maf || F.maf, V = Array.from({ length: 40 }, (_, i) => 0.6 + i * 0.11), cur = x => 6 * Math.exp(x * 1.12) - 6;
    if (hs !== F.maf) { // a housing that was just fitted has no logs: the first curve is the old one scaled by its area
      const mm = x => parseFloat(String(x).replace(/^\D+/, '')), k = Math.pow(mm(hs) / mm(F.maf), 2);
      S.blocks.push(this.chart({ size: 'half', title: 'MLHFM', x: [0.6, 4.9], y: [0, 2000], xt: [1, 2, 3, 4], yt: [0, 500, 1000, 1500, 2000], xl: 'V', yl: 'kg/h', legend: [[this.inRev(c), 'rgba(247,243,255,.6)'], [hs, 'var(--ac)']], series: [{ pts: V.map(x => [x, cur(x)]), c: 'rgba(247,243,255,.6)', w: 1.5 }, { pts: V.map(x => [x, Math.min(2000, cur(x) * k)]), c: 'var(--ac)' }] }));
      S.blocks.push(this.B('Fields', { size: 'third', title: 'MAF housing', rows: [this.plainF('In the file', F.maf, ''), this.plainF('On the car', hs, ''), this.plainF('Area', this.fx(k, 2), '×')] }));
      S.blocks.push(this.band(c, 'mlhfm:housing', 'MLHFM', 'Write MLHFM', { changed: true, change: 'MLHFM · ' + hs, onWrite: dr => { F.maf = hs; delete c.inp.maf; c.wrote.mlhfm = dr.n; c.wgen.mlhfm = c.logGen; } }));
      return;
    }
    const v = this.viewOf(c, key, 'MLHFM'), wr = this.wrote(c, 'mlhfm'), deg = this.valF(c, 'deg', 6), amp = 1 / (1 + (c.round.mlhfm || 0) * 2), wb = !c.lack.wideband, CL = '#52A8FF', OL = '#4FF0C1';
    S.blocks.push(this.top(c, 'car', ['MLHFM', 'Correction', 'Logs'], key));
    const e = this.noLogs(c, 'car'); if (e) { S.blocks.push(e); return; }
    // samples at a voltage: part throttle thins out where full load takes over, and a voltage with under five of a kind gets nothing from it
    const ss = (a, b, x) => { const t = Math.max(0, Math.min(1, (x - a) / (b - a))); return t * t * (3 - 2 * t); }, nC = x => 420 * (1 - ss(3.0, 3.6, x)), nO = x => (wb ? 34 * ss(3.1, 3.6, x) : 0);
    const shape = x => Math.sin((x - 0.8) * 1.3), cl = x => amp * 0.045 * shape(x), ol = x => amp * -0.06 * shape(x), L = this.logsOf(c, 'car');
    // closed loop, then open loop, in one curve: where a voltage has both they are averaged, and five points are smoothed as the app does
    const raw = V.map(x => { const a = nC(x) >= 5, b = nO(x) >= 5; return wr ? 0 : a && b ? (cl(x) + ol(x)) / 2 : a ? cl(x) : b ? ol(x) : 0; });
    const sm = raw.map((_, i) => { let s = 0, n = 0; for (let j = i - 2; j <= i + 2; j++) if (j >= 0 && j < raw.length) { s += raw[j]; n++; } return s / n * (1 + 0.2 * Math.sin(V[i] * deg)); });
    const top = (f, n) => Math.max.apply(null, V.map(x => (!wr && n(x) >= 5 ? Math.abs(f(x)) * 100 : 0)));
    if (v === 'MLHFM') {
      const series = [{ pts: V.map(x => [x, cur(x)]), c: wr ? 'var(--ac)' : 'rgba(247,243,255,.6)', w: wr ? 2 : 1.5 }], legend = [[this.inRev(c), wr ? 'var(--ac)' : 'rgba(247,243,255,.6)']];
      if (!wr) { series.push({ pts: V.map((x, i) => [x, cur(x) * (1 + sm[i])]), c: 'var(--ac)' }); legend.push(['Corrected', 'var(--ac)']); }
      S.blocks.push(this.chart({ size: 'half', title: 'MLHFM', x: [0.6, 4.9], y: [0, 1400], xt: [1, 2, 3, 4], yt: [0, 400, 800, 1200], xl: 'V', yl: 'kg/h', legend, series }));
      S.blocks.push(this.B('Fields', { size: 'third', title: 'Correction', rows: [this.plainF('Closed loop', this.fx(top(cl, nC), 1), '%'), this.plainF('Open loop', wb ? this.fx(top(ol, nO), 1) : 'No wideband', wb ? '%' : ''), this.inpF(c, 'deg', 'Polynomial degree', 6, '')] }));
    } else if (v === 'Correction') {
      const dots = []; V.forEach((x, i) => { if (nC(x) >= 5) dots.push([x, (wr ? 0 : cl(x) * 100) + 3 * amp * (this.hash(i, 4) - 0.5), CL, 3]); if (nO(x) >= 5) dots.push([x, (wr ? 0 : ol(x) * 100) + 4 * amp * (this.hash(i, 9) - 0.5), OL, 3]); });
      S.blocks.push(this.chart({ title: 'Correction by voltage', x: [0.6, 4.9], y: [-10, 10], xt: [1, 2, 3, 4], yt: [-10, -5, 0, 5, 10], xl: 'V', yl: '%', legend: [['Closed loop', CL]].concat(wb ? [['Open loop', OL]] : [], [['Fit', 'var(--ac)']]), series: [{ pts: V.map((x, i) => [x, sm[i] * 100]), c: 'var(--ac)' }], dots }));
    } else {
      const DT = this.plData(c), g = 'grid-template-columns:56px minmax(0,1fr) minmax(0,170px) 100px 100px', cell = (t, cls) => ({ isText: true, cls: cls || 'q', st: '', t });
      S.blocks.push(this.B('Rows', { hasTitle: false, hasHead: true, grid: g, head: ['Rev', 'File', 'Recorded', 'Closed loop', 'Open loop'], rows: L.on.reduce((a, u) => { const grp = DT.groups.find(x => x.id === 'r' + u.r.n), ls = !grp ? [] : /:a$/.test(u.key) ? grp.logs.slice(-u.n) : grp.logs.slice(0, u.n);
        return a.concat(ls.map((lg, i) => ({ st: g, cells: [cell(this.R(u.r.n), 'w'), cell(lg.name), cell(lg.when), cell(this.num(5200 + 4100 * this.hash(i, u.r.n)) + ' rows'), cell(wb ? lg.pulls.length * 99 + ' rows' : '–')] }))); }, []) }));
    }
    // What MLHFM cannot hold goes into KFKHFM. MLHFM corrects by sensor voltage; the trims that are left once it is applied, binned by load and rpm,
    // are the error that depends on where the engine is and not on the airflow alone. A cell with too few rows keeps the file's value.
    // Two limits follow in the same write, lifted where the logs reach them and nowhere lowered: KFMLDMX, above which the ECU reads the sensor
    // as failed, by throttle angle and rpm, and MLMAX, the engine's peak airflow, which the scan-tool load value is worked out from
    if (K.khfm) {
      const LX = [9.75, 20.25, 30, 39.75, 50.25, 60, 69.75, 80.25, 90, 99.75, 110.25, 120, 140.25, 159.75], RY = [720, 1000, 1240, 1520, 2000, 2520, 3000, 3520, 4000, 4520, 5000, 5520, 6000, 6520];
      const f0 = (x, y) => 1.02 + 0.02 * Math.sin(y / 1400 + x / 60), rows = (x, y) => (y >= 1240 && y <= 4520 && x >= 20 && x <= 110 ? 40 + 400 * this.hash(x, y, 3) : 0), res = (x, y) => (wr || rows(x, y) < 60 ? 0 : amp * 0.03 * Math.sin(y / 900 - x / 35));
      const peak = Math.max.apply(null, this.RP().map(r => this.req(c, r) * r / 420 * 3.6)), mx0 = F.mlmax == null ? 750 : F.mlmax, mx1 = Math.max(mx0, Math.ceil(peak / 10) * 10), lift = wr || F.mldmx ? 0 : 3, upM = !wr && mx1 > mx0;
      if (v === 'MLHFM') {
        const kt = this.etbl(c, 'KFKHFM', { fit: true, title: 'KFKHFM · factor', note: wr ? this.inRev(c) : 'Proposed', corner: 'rpm \\ load', xs: LX, xf: x => this.fx(x, x < 100 ? 2 : 1), ys: RY, dp: 3, lo: 0.97, hi: 1.07, f: (r, k, x, y) => f0(x, y) * (1 + res(x, y)), ring: (r, k, x, y) => Math.abs(res(x, y)) > 0.0005 });
        S.blocks.push(this.B('Fields', { size: 'third', title: 'MAF limits', rows: [this.plainF('Highest airflow logged', this.num(peak), 'kg/h'), this.plainF('KFMLDMX', lift ? lift + ' cells lifted' : 'Clear', ''), this.plainF('MLMAX', upM ? this.num(mx0) + ' → ' + this.num(mx1) : this.num(mx0), 'kg/h')] }));
        S.blocks.push(kt);
        const names = ['MLHFM', 'KFKHFM'].concat(lift ? ['KFMLDMX'] : [], upM ? ['MLMAX'] : []);
        S.blocks.push(this.band(c, 'mlhfm', names.join(' · '), 'Write ' + names.length + ' maps', { changed: this.ready(c, 'mlhfm') || kt.edits > 0, change: 'MAF', maps: names, onWrite: () => { if (upM) F.mlmax = mx1; if (lift) F.mldmx = true; this.edHold(c, ['KFKHFM']); } }));
        return;
      }
    }
    S.blocks.push(this.band(c, 'mlhfm', K.khfm ? 'MLHFM · KFKHFM' : 'MLHFM', K.khfm ? 'Write 2 maps' : 'Write MLHFM', K.khfm ? { change: 'MAF' } : {}));
  }

  // a sensor is entered by its range. The two datasheet points follow from the range, and can be typed over when a sensor's sheet says otherwise.
  // The two constants the ECU keeps follow from the points, and can be typed over as well
  mapPts(r) { return { 2500: [0.4, 200, 4.65, 2500], 3000: [0.4, 200, 4.65, 3000], 4000: [0.4, 200, 4.65, 4000], 5000: [0.5, 500, 4.5, 5000] }[r] || [0.4, 200, 4.65, r]; }
  // the sensor's range is also Torque & Timing's MAP Sensor Max: a new range moves the load axis there, and cells typed on the old scale go with it
  mapRange(c, label) { return this.inpF(c, 'mapR', label, c.file.mapR, 'mbar abs', { set: this.act((_, e) => { c.inp.mapR = e.target.value; ['mv1', 'mp1', 'mv2', 'mp2', 'dslg', 'dslo'].forEach(k => { delete c.inp[k]; }); this.axisClear(c, 'lax'); this.edClear(c, ['KFMIOP', 'KFMIRL', 'KFZWOP', 'KFZWOP2', 'KFZW', 'KFZW2', 'KFMIZUOF', 'KFMI_UM']); }) }); }
  // a family with a MAP Sensor page has no second place to type the sensor's top; one without it (MED9) keeps the field on Torque & Timing
  mapTop(c) { const F = c.file; return this.cap(c).map ? Math.max(500, this.valF(c, 'mapR', F.mapR)) : this.valF(c, 'mapMax', F.mapMax); }
  me7Map(c, S, key) {
    const F = c.file, R = Math.max(500, this.valF(c, 'mapR', F.mapR)), f = F.mapPts || this.mapPts(F.mapR), d = R === F.mapR ? f : this.mapPts(R), gr = p => (p[3] - p[1]) / (p[2] - p[0]), of = p => p[1] - gr(p) * p[0];
    const PK = ['mv1', 'mp1', 'mv2', 'mp2'], CK = ['dslg', 'dslo'], t = PK.map((k, n) => this.valF(c, k, d[n])), ok = t[2] > t[0] && t[3] > t[1] && t[1] >= 0, p = ok ? t : f, vf = x => this.fx(x, 2), pf = x => String(Math.round(x));
    const pin = (k, label, def, unit) => this.inpF(c, k, label, def, unit, { set: this.act((_, e) => { c.inp[k] = e.target.value; CK.forEach(q => { delete c.inp[q]; }); }) });
    S.blocks.push(this.B('Fields', { size: 'half', hst: this.HST(), title: 'MAP Sensor', rows: [this.mapRange(c, 'Range'), pin('mv1', 'V1', vf(d[0]), 'V'), pin('mp1', 'P1', pf(d[1]), 'mbar abs'), pin('mv2', 'V2', vf(d[2]), 'V'), pin('mp2', 'P2', pf(d[3]), 'mbar abs')] }));
    // what the file has, until the points or a typed value say otherwise
    const f0 = F.dsl || [gr(f), of(f)], same = p.every((x, n) => x === f[n]), calc = same ? f0 : [gr(p), of(p)], rows = [this.conF(c, 'dslg', 'DSLGRAD', vf(calc[0]), 'hPa/V'), this.conF(c, 'dslo', 'DSLOFS', vf(calc[1]), 'hPa')];
    const G = this.valF(c, 'dslg', calc[0]), O = this.valF(c, 'dslo', calc[1]), good = ok && G > 0;
    S.blocks.push(this.B('Fields', { size: 'half', hst: this.HST(), title: 'DSLGRAD · DSLOFS', actions: rows.some(r => r.cls !== 'in') ? [this.btn('Reset', this.act(() => { CK.forEach(k => { delete c.inp[k]; }); }), { t: 'reset:dsl' })] : [], rows }));
    S.blocks.push(this.band(c, 'map', 'MAP Sensor', 'Write DSLGRAD + DSLOFS', Object.assign({ always: true, changed: good && (vf(G) !== vf(f0[0]) || vf(O) !== vf(f0[1])), change: 'DSLGRAD, DSLOFS', onWrite: () => { F.mapR = R; F.mapPts = p; F.dsl = [G, O]; PK.concat(CK, 'mapR').forEach(k => { delete c.inp[k]; }); } }, good ? {} : { bad: true, note: ok ? 'DSLGRAD above 0' : 'V2 above V1 · P2 above P1' }, {
      vals: [{ k: 'DSLGRAD · ' + this.inRev(c), was: vf(f0[0]), now: vf(good ? G : f0[0]), unit: 'hPa/V' }, { k: 'DSLOFS · ' + this.inRev(c), was: vf(f0[1]), now: vf(good ? O : f0[1]), unit: 'hPa' }] })));
  }

  // tables that are written together are on one page, above the one write that takes them all
  me7Ve(c, S, key) {
    const wr = this.wrote(c, 've'), RP = this.RP(), note = wr ? this.inRev(c) : 'Proposed', P = Array.from({ length: 22 }, (_, i) => 300 + i * 100);
    S.blocks.push(this.top(c, 'car', null, key, { rows: true }));
    const e = this.noLogs(c, 'car'); if (e) { S.blocks.push(e); return; }
    S.blocks.push(this.chart({ size: 'half', title: 'Load against manifold pressure', x: [300, 2500], y: [0, 220], xt: [500, 1000, 1500, 2000, 2500], yt: [0, 50, 100, 150, 200], xl: 'hPa', yl: '% load', legend: [['Logged', '#52A8FF'], ['Model', 'var(--ac)']], series: [{ pts: P.map(x => [x, (x - 110) * 0.092]), c: 'var(--ac)' }], dots: P.map((x, i) => [x, (x - 110) * 0.092 * (1 + (wr ? 0.015 : 0.06) * (this.hash(i, 7) - 0.5)), '#52A8FF', 3]) }));
    S.blocks.push(this.tbl({ size: 'third', title: 'KFURL · % per hPa', note, corner: 'rpm \\ cam', xs: [0, 22], ys: RP, dp: 4, f: (r, k, x, y) => 0.094 + 0.012 * Math.sin(y / 1500) + (k ? 0.004 : 0), ring: (r, k) => !wr && this.hash(r, k, 2) > 0.55 }));
    S.blocks.push(this.tbl({ size: 'third', title: 'KFPRG · hPa', note, corner: 'rpm \\ cam', xs: [0, 22], ys: RP, dp: 0, f: (r, k, x, y) => 95 + 30 * Math.cos(y / 1400) + (k ? 12 : 0), ring: (r, k) => !wr && this.hash(r, k, 3) > 0.6 }));
    S.blocks.push(this.mapT(c, 'KFPBRK · correction', { note, ys: RP, dp: 3, f: (r, k) => 1 + 0.04 * (this.hash(r, k, 1) - 0.5), ring: (r, k) => !wr && this.hash(r, k, 6) > 0.8 }));
    S.blocks.push(this.band(c, 've', 'KFURL · KFPRG · KFPBRK', 'Write 3 maps', { onWrite: () => { c.veGen = (c.veGen || 0) + 1; } }));
  }

  me7AlphaN(c, S, key) {
    const K = this.cap(c), wr = this.wrote(c, 'an'), RP = this.RP(), TH = [1, 2.5, 5, 8, 12, 18, 25, 35, 50, 65, 80, 90], note = wr ? this.inRev(c) : 'Proposed';
    // the flow pair comes from the logs; WDKUGDN is calculated from that pair and from the VE model, so it is stale after either changes
    const veNew = (c.veGen || 0) > (c.anVe || 0), stale = wr && veNew;
    if (K.an === 'KFTLWS') { // Motronic: the load the ECU assumes from throttle angle when the MAF is unplugged
      S.blocks.push(this.top(c, 'car', null, key));
      const e = this.noLogs(c, 'car'); if (e) { S.blocks.push(e); return; }
      S.blocks.push(this.tbl({ title: 'KFTLWS · ms', note, corner: 'rpm \\ ° throttle', xs: TH, ys: RP, dp: 2, f: (r, k, x, y) => Math.min(12.75, (0.9 + x * 0.14) * (0.8 + 0.4 * this.spool(c, y + 600)) * (1 + 0.03 * (this.hash(r, k) - 0.5))), ring: (r, k) => !wr && this.hash(r, k, 4) > 0.75 }));
      S.blocks.push(this.band(c, 'an', 'KFTLWS', 'Write KFTLWS'));
      return;
    }
    const flow = (x, y) => Math.min(1200, x * (3 + y / 420)), pair = wr ? this.inRev(c) : 'Proposed';
    S.blocks.push(this.top(c, 'car', null, key));
    const e = this.noLogs(c, 'car'); if (e) { S.blocks.push(e); return; }
    S.blocks.push(this.tbl({ size: 'wide', title: 'KFMSNWDK · kg/h', note: pair, corner: 'rpm \\ ° throttle', xs: TH, ys: RP, dp: 0, f: (r, k, x, y) => flow(x, y) * (1 + 0.04 * (this.hash(r, k) - 0.5)), ring: (r, k) => !wr && this.hash(r, k, 4) > 0.75 }));
    S.blocks.push(this.tbl({ size: 'wide', title: 'KFWDKMSN · ° throttle', note: pair, corner: 'rpm \\ kg/h', xs: [20, 40, 80, 120, 180, 260, 360, 480, 620, 780, 950, 1150], ys: RP, dp: 1, lo: 0, hi: 90, f: (r, k, x, y) => Math.min(90, x / (3 + y / 420)), ring: (r, k) => !wr && this.hash(k, r, 4) > 0.75 }));
    { const was = r => (stale ? 5 + r / 128 : 6 + r / 140), now = r => (stale ? 6.1 + r / 133 : 5 + r / 128), same = wr && !stale;
      S.blocks.push(this.chart({ size: 'cap', title: 'WDKUGDN', x: [1000, 6500], y: [0, 60], xt: [1000, 2000, 3000, 4000, 5000, 6000], yt: [0, 15, 30, 45, 60], xl: 'rpm', yl: '° throttle', legend: same ? [[this.inRev(c), 'var(--ac)']] : [[this.inRev(c), 'rgba(247,243,255,.6)'], ['Calculated', 'var(--ac)']], series: same ? [{ pts: RP.map(r => [r, now(r)]), c: 'var(--ac)', dots: true }] : [{ pts: RP.map(r => [r, was(r)]), c: 'rgba(247,243,255,.6)', w: 1.5 }, { pts: RP.map(r => [r, now(r)]), c: 'var(--ac)', dots: true }] })); }
    // the flow map and its inverse are one pair: they always go in the same write
    S.blocks.push(this.band(c, 'an', stale ? 'WDKUGDN' : 'KFMSNWDK · KFWDKMSN · WDKUGDN', stale ? 'Write WDKUGDN' : 'Write 3 maps', { changed: this.ready(c, 'an') || veNew, change: stale ? 'WDKUGDN' : 'KFMSNWDK · KFWDKMSN · WDKUGDN', onWrite: () => { c.anVe = c.veGen || 0; } }));
  }

  // timing comes out only where the logs show the engine pulling it back
  pgKnock(c, S, o) {
    const e = this.noLogs(c, o.scope); if (e) { S.blocks.push(e); return; }
    const lvl = c.round[o.id] || 0, wr = this.wrote(c, o.id), k = c.kn === '1.0×' ? 1 : 1.25, nx = o.xs.length, ny = o.ys.length;
    const kr = (r, j) => { if (wr || r < ny - 8 || j < nx - 4) return 0; const h = this.hash(r, j, 11) - 0.2 * lvl; return h > 0.82 ? 3 : h > 0.66 ? 2.25 : h > 0.52 ? 1.5 : h > 0.42 ? 0.75 : 0; };
    let cells = 0, peak = 0; o.ys.forEach((_, r) => o.xs.forEach((__, j) => { const q = kr(r, j); if (q) { cells++; peak = Math.max(peak, q); } }));
    S.blocks.push(this.tbl({ title: 'Knock retard in the logs · ° crank', note: cells ? cells + ' cells · up to ' + this.fx(peak, 2) + '°' : 'None', corner: 'rpm \\ load', xs: o.xs, xf: o.xf, ys: o.ys, signed: true, dp: 2, max: 3, f: (r, j) => -kr(r, j) }));
    S.blocks.push(this.band(c, o.id, o.label, 'Write ' + o.n + (o.n === 1 ? ' map' : ' maps'), Object.assign({ change: 'Knock · ' + o.label, seg: { aria: 'Timing taken out', opts: ['1.0×', '1.25×'], cur: c.kn, set: x => { c.kn = x; } }, ms: o.ms, maps: o.maps, note: o.note || '',
      vals: cells ? [{ k: 'Largest change', was: '0.00', now: '−' + this.fx(peak * k, 2), unit: '° crank' }] : [] }, cells || wr ? {} : { idle: true })));
  }

  me7Torque(c, S, key) {
    const K = this.cap(c), v = this.viewOf(c, key, 'Maps'), F = c.file, mapMax = this.mapTop(c), bMax = this.valF(c, 'bMax', F.bMax), resc = mapMax !== F.mapMax || bMax !== F.bMax;
    const load = p => (p - 300) * 0.1125, top = Math.max(20, load(Math.min(mapMax, bMax))), top0 = load(Math.min(F.mapMax, F.bMax)), A0 = [9.75, 20.25, 30, 50.25, 69.75, 90, 110.25, 129.75, 150, 170.25, 191.25];
    const xf = x => this.fx(x, x < 100 ? 2 : 1), yf = y => String(Math.round(y)), maps = ['KFMIOP', 'KFMIRL', 'KFZWOP', 'KFZWOP2', 'KFZW', 'KFZW2'];
    // the six maps share one load axis and one rpm axis: the two pressures rescale the load axis, and any breakpoint of either can be typed over
    const X0 = F.lax || A0.map(x => x * top0 / 191.25), Y0 = F.rax || this.RPM16(), nx = this.axisVals(c, 'lax', resc ? A0.map(x => x * top / 191.25) : X0), ny = this.axisVals(c, 'rax', Y0);
    const changed = resc || nx.some((x, i) => xf(x) !== xf(X0[i])) || ny.some((y, i) => yf(y) !== yf(Y0[i])), note = changed ? 'Calculated' : this.inRev(c);
    S.blocks.push(this.top(c, 'car', K.ped ? ['Maps', 'Pedal', 'Knock'] : ['Maps', 'Knock'], key, { noLogs: v !== 'Knock', aria: 'Torque & Timing' }));
    if (v === 'Pedal') return this.me7Pedal(c, S);
    if (v === 'Knock') return this.pgKnock(c, S, { xs: X0, xf, ys: Y0, id: 'knock', label: 'KFZW · KFZW2', n: 2, scope: 'car' });
    // a cell typed by hand belongs to the scale it was typed on
    const IDS = maps.concat('KFMIZUOF', 'KFMI_UM'), press = (id, label, def) => this.inpF(c, id, label, def, 'mbar', { set: this.act((_, e) => { c.inp[id] = e.target.value; this.axisClear(c, 'lax'); this.edClear(c, IDS); }) });
    S.blocks.push(this.B('Fields', { size: 'pair', title: this.inRev(c), rows: [this.plainF('MAP Sensor Max', String(F.mapMax), 'mbar'), this.plainF('Boost Pressure Max', String(F.bMax), 'mbar'), this.plainF('Max load', this.fx(top0, 1), '%')],
      axes: [this.axisRow(c, 'lax', 'Load axis', '%', X0, X0, xf), this.axisRow(c, 'rax', 'RPM axis', 'rpm', Y0, Y0, yf)] }));
    S.blocks.push(this.B('Fields', { size: 'pair', title: 'Target', rows: [K.map ? this.plainF('MAP Sensor Max', String(mapMax), 'mbar') : press('mapMax', 'MAP Sensor Max', F.mapMax), press('bMax', 'Boost Pressure Max', F.bMax), this.plainF('Max load', this.fx(top, 1), '%')],
      axes: [this.axisRow(c, 'lax', 'Load axis', '%', nx, X0, xf, true), this.axisRow(c, 'rax', 'RPM axis', 'rpm', ny, Y0, yf, true)] }));
    // one write takes all six, so they share the page: two columns, three rows
    const TQ = [0, 10, 20, 30, 40, 50, 60, 70, 80, 90, 99], gy = y => 0.9 + 0.1 * Math.sin(y / 2200), P = this.pair(c, 'KFMIOP', 'KFMIRL', nx, TQ, ny, (r, k, x, y) => Math.min(99, x / top * 96 * gy(y)), (r, k, x, y) => x / 99 * top / gy(y), 96 / 99);
    S.blocks.push(this.mapT(c, 'KFMIOP · % torque', { ed: 'KFMIOP', size: 'wide', xs: nx, xf, ys: ny, note, dp: 1, f: P.fA }));
    S.blocks.push(this.mapT(c, 'KFMIRL · % load', { ed: 'KFMIRL', size: 'wide', corner: 'rpm \\ torque', xs: TQ, ys: ny, note, dp: 1, f: P.fB }));
    ['KFZWOP', 'KFZWOP2', 'KFZW', 'KFZW2'].forEach(n => { const op = n.indexOf('OP') > 0;
      S.blocks.push(this.mapT(c, n + ' · ° crank', { ed: n, size: 'wide', xs: nx, xf, ys: ny, note, dp: 2, f: (r, k, x, y) => Math.max(-3, (op ? 44 : 34) - x / top * (op ? 38 : 30) + (y / 6520) * 14 - (n.slice(-1) === '2' ? 3 : 0)) })); });
    if (K.tm && c.tick.tm) S.blocks.push(this.mapT(c, 'KFMIZUOF · % torque allowed', { ed: 'KFMIZUOF', size: 'wide', corner: 'rpm \\ pedal', xs: [0, 10, 20, 30, 40, 50, 60, 70, 80, 90, 100], ys: [600, 1000, 1500, 2000, 3000, 4000, 5000, 6000], note, dp: 0, f: (r, k, x) => Math.min(100, 12 + x * 0.95) }));
    // the monitor works out torque from load with a map of its own, KFMI_UM, a coarser copy of KFMIOP. Left on the old load axis it reads too
    // much torque and the ECU cuts fuel at part pedal, so it follows KFMIOP in every write, as the app's TorqueMonitor does: it is not a choice.
    // A file that arrives with it behind is offered the write as it is
    const topN = nx[nx.length - 1], monTop = F.monTop == null ? X0[X0.length - 1] : F.monTop, monBehind = K.tm && Math.abs(topN - monTop) > 0.05;
    if (K.tm && (monBehind || c.tick.tm)) S.blocks.push(this.mapT(c, 'KFMI_UM · % torque', { ed: 'KFMI_UM', size: 'wide', xs: [9.75, 18, 27, 50.25, 84.75, 120, 150, 191.25].map(x => x * topN / 191.25), xf, ys: [1000, 1500, 2000, 2520, 3520, 4520, 5520, 6520], note: monBehind ? 'Calculated' : this.inRev(c), dp: 1, f: (r, k, x, y) => Math.min(99, x / top * 96 * gy(y)) }));
    // these maps can always be written from here
    S.blocks.push(this.band(c, 'tt', maps.concat(monBehind ? ['KFMI_UM'] : []).join(' · '), () => 'Write ' + (6 + (monBehind ? 1 : 0) + (c.tick.tm ? 1 : 0)) + ' maps', { always: true, changed: changed || monBehind || S.blocks.some(b => b.isETable && b.edits > 0), change: 'Torque & Timing', onWrite: () => { F.monTop = topN; F.mapMax = mapMax; F.bMax = bMax; F.lax = nx; F.rax = ny; this.axisClear(c, 'lax'); this.axisClear(c, 'rax'); this.edHold(c, IDS); },
      ticks: K.tm ? [{ t: 'tm', label: 'Torque Monitor', maps: 'KFMIZUOF', on: !!c.tick.tm, go: this.act(() => { c.tick.tm = !c.tick.tm; }) }] : [] }));
  }

  // the pedal map and the torque monitor's pedal map of the public stock M-box file
  PED() { return this._ped || (this._ped = { x: [500,650,800,1000,1250,1500,1750,2100,2500,3500,4500,6000], y: [0.0,3.0,7.0,12.0,18.0,24.0,30.0,36.0,42.0,50.0,60.0,70.0,80.0,86.7,90.5,95.0], z: [[0.0,0.0,0.0,0.0,0.0,0.0,0.0,0.0,0.0,0.0,0.0,0.0],[19.0,13.6,7.7,3.7,1.5,1.4,1.2,1.1,1.0,1.0,0.9,0.9],[35.0,26.3,19.2,10.5,6.0,4.2,3.6,3.1,2.8,2.6,2.4,2.2],[48.7,40.8,32.1,22.5,15.5,11.0,8.7,7.2,6.1,5.3,4.7,3.9],[65.1,57.0,48.6,38.3,28.0,21.5,17.9,15.2,12.5,10.1,8.4,7.1],[77.8,70.0,61.1,52.2,42.5,34.4,29.1,24.7,21.1,17.5,14.7,12.5],[88.2,80.2,71.1,63.6,54.5,46.7,40.3,35.3,30.9,26.7,23.0,20.4],[95.1,89.5,80.6,73.9,65.3,58.0,51.9,46.1,41.4,36.7,32.4,29.1],[98.9,95.7,89.8,83.3,75.7,67.9,61.7,56.3,51.5,46.4,42.0,38.3],[99.8,99.5,96.6,91.2,85.5,78.7,72.9,67.8,63.8,59.0,55.3,51.1],[100.0,100.0,99.4,96.6,93.2,88.7,83.4,78.8,76.0,71.6,69.3,66.3],[100.0,100.0,100.0,99.6,97.6,95.1,90.8,87.5,85.2,82.3,80.5,78.9],[100.0,100.0,100.0,100.0,100.0,98.6,95.7,94.0,92.5,90.8,89.7,88.8],[100.0,100.0,100.0,100.0,100.0,100.0,98.4,97.4,96.4,95.7,94.8,94.0],[100.0,100.0,100.0,100.0,100.0,100.0,99.5,98.8,98.4,98.0,97.5,97.0],[100.0,100.0,100.0,100.0,100.0,100.0,100.0,100.0,100.0,100.0,100.0,100.0]], ux: [1000,1240,1480,1760,2520,3520,5800,6000], uv: [0.8,0.9,1.0,1.2,1.3,1.5,2.1,2.5], um: [[34.8,22.7,8.2,6.6,4.7,3.5,3.1,3.1],[25.4,16.0,9.4,8.6,9.4,9.4,9.0,8.6],[29.3,18.8,11.3,9.8,9.4,9.4,9.0,8.6],[36.7,25.0,16.8,14.1,10.9,9.4,9.0,8.6],[44.9,32.4,23.8,20.7,16.0,13.3,9.8,9.8],[52.0,40.6,32.4,28.5,23.0,19.5,14.5,14.1],[69.5,62.1,57.8,55.1,51.6,48.0,40.6,40.2],[99.6,99.6,99.6,99.6,99.6,99.6,99.6,99.6]] }); }
  // The pedal map is the share of the maximum torque each pedal position asks for. The line is where a column starts asking for boost:
  // the request passes the load the engine reaches at ambient pressure, with the maximum load taken from the boost request.
  // The torque monitor has its own pedal map, by pedal sensor voltage. Behind the tick it is raised by as much as the pedal map was raised
  // at that point, and nowhere lowered. (The volts are lined up with the pedal by a stand-in scale here: the app reads the sensor's own.)
  // A pedal curve read at warped pedal positions, so that its two ends stay where they are. xs: the pedal breakpoints, ys: the curve at them,
  // p0: where it passes into boost (null: it never does), p1: where it is to pass, g: the response exponent for the stretch below that point
  pedWarp(xs, ys, p0, p1, g) {
    const top = xs[xs.length - 1], a = p0 == null ? top : p0, b = p0 == null || p1 == null ? a : p1;
    const lin = v => { let i = 0; while (i < xs.length - 2 && v > xs[i + 1]) i++; const t = Math.max(0, Math.min(1, (v - xs[i]) / (xs[i + 1] - xs[i]))); return ys[i] + (ys[i + 1] - ys[i]) * t; };
    return xs.map(p => { let q = p <= b ? p * a / b : a + (p - b) * (top - a) / (top - b); if (q < a && g !== 1) q = a * Math.pow(q / a, g); return lin(q); });
  }
  // Two knobs reshape the file's table, and any cell can still be typed over afterwards:
  // · Boost from, per rpm: the line itself. A lower number squeezes the torque below the line into less pedal travel
  // · Response: how early the torque below the line comes in. 0 is the file's own shape, above it more comes in early, below it less
  // Neither moves the ends of a curve, and neither touches the columns below 1250 rpm, which are about creep and pulling away.
  // A write puts the whole table in the file, and the knobs go back to rest.
  me7Pedal(c, S) {
    const K = this.cap(c), F = c.file, D = this.PED(), PD = D.y, RX = D.x, Z0 = F.ped || D.z, BL = '#52A8FF', CUT = 1250, nP = PD.length, colOf = k => PD.map((_, r) => Z0[r][k]);
    const need = k => { const L = 97 + this.req(c, RX[k]) * 6.7; return L >= 103 ? 10000 / L : null; };
    const cross = (col, s) => { if (s == null) return null; for (let r = 1; r < nP; r++) if (col[r] >= s - 0.05) return col[r - 1] >= s - 0.05 ? PD[r - 1] : PD[r - 1] + (s - col[r - 1]) / (col[r] - col[r - 1]) * (PD[r] - PD[r - 1]); return null; };
    const p0 = RX.map((_, k) => cross(colOf(k), need(k))), cols = RX.map((_, k) => k).filter(k => RX[k] >= CUT && p0[k] != null);
    const resp = Math.max(-100, Math.min(100, this.valF(c, 'pedResp', 0))), g = Math.pow(2, -resp / 100);
    const lineT = this.etbl(c, 'PEDLINE', { size: 'pair', title: 'Boost from · % pedal', note: this.inRev(c), corner: 'rpm', xs: cols.map(k => RX[k]), ys: [''], dp: 1, f: (r, j) => p0[cols[j]] });
    const p1 = k => { const j = cols.indexOf(k); return j < 0 ? null : Math.max(PD[1], Math.min(PD[nP - 2], this.edAt(c, 'PEDLINE', 0, j, p0[k]))); };
    const shaped = RX.map((n, k) => (n < CUT ? colOf(k) : this.pedWarp(PD, colOf(k), p0[k], p1(k), g).map(z => Math.round(z * 10) / 10))), knobs = resp !== 0 || lineT.edits > 0;
    const held = (r, k) => Z0[r][k], cur = (r, k) => this.edAt(c, 'KFPED', r, k, shaped[k][r]);
    const start = (get, k) => { const s = need(k); if (s == null) return null; for (let r = 1; r < nP; r++) { const a = get(r - 1, k), b = get(r, k); if (b >= s - 0.05) return { r, p: a >= s - 0.05 ? PD[r - 1] : Math.min(PD[r], PD[r - 1] + (s - a) / (b - a) * (PD[r] - PD[r - 1])) }; } return null; };
    const now = RX.map((_, k) => start(cur, k)), was = RX.map((_, k) => start(held, k)), ptsOf = L => L.map((q, k) => q && [RX[k], q.p]).filter(Boolean), f1 = q => (q ? q.p.toFixed(1) : '');
    const tab = this.etbl(c, 'KFPED', { size: 'wide', title: 'KFPED · % of maximum torque', note: knobs ? 'Calculated' : this.inRev(c), corner: 'pedal % \\ rpm', xs: RX, ys: PD, dp: 1, lo: 0, hi: 100, f: (r, k) => shaped[k][r], line: (r, k) => !!now[k] && now[k].r === r });
    const moved = now.some((q, k) => f1(q) !== f1(was[k]));
    S.blocks.push(this.B('Fields', { size: 'third', title: 'Shape', rows: [this.conF(c, 'pedResp', 'Response', 0, '')] }));
    if (cols.length) S.blocks.push(lineT);
    S.blocks.push(this.chart({ size: 'pair', title: 'Boost asked from', yl: '% pedal', x: [500, 6000], y: [0, 100], xt: [1000, 2000, 3000, 4000, 5000, 6000], yt: [0, 25, 50, 75, 100], xl: 'rpm',
      legend: moved ? [[this.inRev(c), '#8C85A0', 1], ['Entered', BL]] : [], series: (moved ? [{ pts: ptsOf(was), c: '#8C85A0', dash: '6 6', w: 1.5 }] : []).concat([{ pts: ptsOf(now), c: BL, dots: true }]) }));
    S.blocks.push(tab);
    // the monitor's map: what it holds, and what it has to hold for the pedal map as it stands. Its raise is measured from the stock map it was laid out for
    const at = (get, p, n) => { const ix = (A, v) => { let i = 0; while (i < A.length - 2 && v > A[i + 1]) i++; return [i, Math.max(0, Math.min(1, (v - A[i]) / (A[i + 1] - A[i])))]; }, a = ix(PD, p), b = ix(RX, n), q = (r, k) => get(r, k);
      return (q(a[0], b[0]) * (1 - b[1]) + q(a[0], b[0] + 1) * b[1]) * (1 - a[1]) + (q(a[0] + 1, b[0]) * (1 - b[1]) + q(a[0] + 1, b[0] + 1) * b[1]) * a[1]; };
    const pedOf = v => (v - 0.8) / 3.7 * 100, umHeld = (r, k) => (F.pedUm ? F.pedUm[r][k] : D.um[r][k]);
    const umNow = (r, k) => Math.max(umHeld(r, k), Math.min(99.6, D.um[r][k] + Math.max(0, at(cur, pedOf(D.uv[r]), D.ux[k]) - at((a, b) => D.z[a][b], pedOf(D.uv[r]), D.ux[k]))));
    const grid = D.uv.map((_, r) => D.ux.map((_, k) => umNow(r, k))), short = grid.reduce((n, row, r) => n + row.filter((z, k) => z - umHeld(r, k) > 0.05).length, 0), mon = K.tm && !!c.tick.tm;
    if (mon) S.blocks.push(this.tbl({ size: 'wide', title: 'KFMPED_UM · % torque allowed', note: short ? 'Calculated' : this.inRev(c), corner: 'pedal V \\ rpm', xs: D.ux, ys: D.uv, yf: v => v.toFixed(1), dp: 1, lo: 0, hi: 100, f: (r, k) => grid[r][k], ring: (r, k) => grid[r][k] - umHeld(r, k) > 0.05 }));
    S.blocks.push(this.band(c, 'kfped', 'KFPED' + (mon ? ' · KFMPED_UM' : ''), () => (mon ? 'Write 2 maps' : 'Write KFPED'), { always: true, changed: tab.edits > 0 || knobs || (mon && short > 0), change: 'Pedal', maps: mon ? ['KFPED', 'KFMPED_UM'] : ['KFPED'],
      note: K.tm && !mon && short ? 'Torque monitor not raised at ' + short + (short === 1 ? ' point' : ' points') : '',
      onWrite: () => { const G = PD.map((_, r) => RX.map((_, k) => cur(r, k))); if (mon) F.pedUm = grid; F.ped = G; this.edClear(c, ['KFPED', 'PEDLINE']); delete c.inp.pedResp; if (F.ed) delete F.ed.KFPED; },
      ticks: K.tm ? [{ t: 'tm', label: 'Torque Monitor', maps: 'KFMPED_UM', on: mon, go: this.act(() => { c.tick.tm = !c.tick.tm; }) }] : [] }));
  }

  me7Request(c, S, key) {
    const v = this.viewOf(c, key, 'Request'), RP = this.RP(), wr = this.wrote(c, 'ldrxn');
    S.blocks.push(this.top(c, 'all', ['Request', 'Airflow', 'Horsepower'], key, { aria: 'Boost Request' }));
    const e = this.noLogs(c, 'all'); if (e) { S.blocks.push(e); return; }
    const f = { Request: [r => this.req(c, r), [0, 24], [0, 6, 12, 18, 24], 'psi over ambient'], Airflow: [r => this.req(c, r) * r / 420, [0, 320], [0, 80, 160, 240, 320], 'g/s'], Horsepower: [r => this.req(c, r) * r / 310, [0, 420], [0, 100, 200, 300, 400], 'hp'] }[v];
    const rq = k => (this.edAt(c, 'LDRXN', 1, k, 97 + this.req(c, RP[k]) * 6.7) - 97) / 6.7, asked = (r, k) => { const b = this.req(c, r); return b ? f[0](r) * rq(k) / b : f[0](r); };
    S.blocks.push(this.chart({ title: v, x: [1000, 6500], y: f[1], xt: [1000, 2000, 3000, 4000, 5000, 6000], yt: f[2], xl: 'rpm', yl: f[3], legend: [['Request', '#F9B925', 1], ['Logged (WOT)', 'var(--ac)']], series: [{ pts: RP.map((r, k) => [r, asked(r, k)]), c: '#F9B925', dash: '6 6', w: 1.5 }, { pts: RP.filter(r => r >= 2000).map(r => [r, f[0](r) * (0.9 + 0.08 * this.hash(r, 3))]), c: 'var(--ac)', dots: true }] }));
    S.blocks.push(this.tbl({ c, ed: 'LDRXN', title: 'LDRXN · % load', note: wr ? this.inRev(c) : 'Calculated', corner: 'rpm', xs: RP, ys: ['Boost psi', 'LDRXN'], dp: 1, lo: 0, ro: r => r === 0, f: (r, k, x) => r ? 97 + this.req(c, x) * 6.7 : rq(k) }));
    // the compressor ratio the file allows caps the request: it is lifted where the new request needs more, and nowhere lowered.
    // At altitude the ECU then holds that same ratio, which is what the map is for
    const hb = c.tpl === 'me7';
    if (hb) { const cur = (x, y) => 1.55 + 0.42 * this.spool(c, y + 300) - Math.max(0, x - 40) * 0.004, need = y => { const k = RP.indexOf(y); return 1 + (k < 0 ? this.req(c, y) : rq(k)) * 68.95 / 1013; }, nw = (x, y) => Math.max(cur(x, y), need(y));
      S.blocks.push(this.tbl({ c, ed: 'KFLDHBN', size: 'wide', title: 'KFLDHBN · compressor pressure ratio', note: wr ? this.inRev(c) : 'Calculated', corner: 'rpm \\ °C', xs: [-20, 0, 20, 40, 60, 80], ys: [1000, 1500, 2000, 2500, 3000, 4000, 5000, 6000], dp: 2, lo: 1.4, hi: 2.4,
        f: (r, k, x, y) => nw(x, y), ring: (r, k, x, y) => !wr && nw(x, y) - cur(x, y) > 0.005 })); }
    S.blocks.push(this.band(c, 'ldrxn', hb ? 'LDRXN · LDRXNZK · KFLDHBN' : 'LDRXN · LDRXNZK', hb ? 'Write 3 maps' : 'Write 2 maps', { changed: this.ready(c, 'ldrxn') || S.blocks.some(b => b.isETable && b.edits > 0), onWrite: () => this.edHold(c, ['LDRXN', 'KFLDHBN']) }));
  }

  // Two maps for two jobs. The steady one follows the boost the turbo holds at each rpm: the highest the logs reached at full throttle, as the
  // app's calculation does, so any full-throttle logs will do. The dynamic one, which the ECU goes to after a quick pedal movement, follows
  // the boost that is there within the window after it is asked for: where the turbo is still spooling the plate is let go at once, and
  // where boost is there at once the two maps agree. A family with one map keeps it on the boost the turbo holds.
  me7Handoff(c, S, key) {
    const K = this.cap(c), two = K.hand !== 'KFVPDKLD', names = two ? ['KFVPDKSD', 'KFVPDKSE'] : ['KFVPDKLD'], wr = this.wrote(c, 'kfvpdksd'), RP = this.RP(), F = c.file, BL = '#52A8FF';
    S.blocks.push(this.top(c, 'all', null, key, { rows: true }));
    const e = this.noLogs(c, 'all'); if (e) { S.blocks.push(e); return; }
    const w0 = F.spoolW == null ? 0.5 : F.spoolW, w = Math.max(0.1, Math.min(3, this.valF(c, 'spoolW', w0))), typed = two && this.fx(w, 2) !== this.fx(w0, 2);
    const maxB = r => this.req(c, r) * (0.93 + 0.05 * this.hash(r, 3)), soonB = r => maxB(r) / (1 + Math.exp(-(r - (2700 + 900 / (0.4 + 1.2 * w))) / 380));
    const ratio = r => 1 + maxB(r) / 14.5, soon = r => 1 + soonB(r) / 14.5, top = Math.max.apply(null, RP.map(ratio));
    // the ratio axis ends at the highest ratio the logs reached
    const X = [1.05, 1.09, 1.14, 1.17, 1.2, 1.25, 1.28, 1.32, 1.36, 1.4, 1.5, 1.6].map(x => 1 + (x - 1) * (top - 1) / 0.6);
    const knob = { t: 'in:spoolW', cls: typed ? 'in ty' : 'in', value: c.inp.spoolW == null ? String(w0) : c.inp.spoolW, after: 's', aria: 'Boost counts within, seconds', set: this.act((_, ev) => { c.inp.spoolW = ev.target.value; }) };
    S.blocks.push(this.chart({ title: 'Boost by rpm', x: [1000, 6500], y: [0, 24], xt: [1000, 2000, 3000, 4000, 5000, 6000], yt: [0, 6, 12, 18, 24], xl: 'rpm', yl: 'psi over ambient',
      legend: two ? [['Holds', 'var(--ac)'], ['Within', BL, 0, null, '', knob]] : [['Logged', 'var(--ac)']], series: [{ pts: RP.map(r => [r, maxB(r)]), c: 'var(--ac)', dots: true }].concat(two ? [{ pts: RP.map(r => [r, soonB(r)]), c: BL, dots: true }] : []) }));
    const say = { KFVPDKSD: 'KFVPDKSD · dynamic · pressure ratio', KFVPDKSE: 'KFVPDKSE · steady · pressure ratio' };
    names.forEach(n => { const at = n === 'KFVPDKSD' ? soon : ratio;
      S.blocks.push(this.tbl({ size: 'wide', title: say[n] || n + ' · pressure ratio', note: wr && !typed ? this.inRev(c) : 'Proposed', corner: 'rpm \\ ratio', xs: X, xf: x => this.fx(x, 2), ys: [800, 1000, 1250, 1500, 1750, 2000, 2500, 3500, 4000, 5000, 6000, 6500], dp: 3, lo: 0.94, hi: 1.02,
        f: (r, k, x, y) => x <= at(y) ? 0.965 : x <= at(y) + 0.06 ? 0.985 : 1.016, ring: (r, k, x, y) => (!wr || typed) && x > at(y) - 0.04 && x <= at(y) + 0.06 })); });
    S.blocks.push(this.band(c, 'kfvpdksd', names.join(' · '), names.length === 1 ? 'Write ' + names[0] : 'Write 2 maps', { changed: this.ready(c, 'kfvpdksd') || typed, onWrite: () => { if (two) { F.spoolW = w; delete c.inp.spoolW; } } }));
  }

  me7Intake(c, S, key) {
    const K = this.cap(c);
    S.blocks.push(this.top(c, 'all', null, key));
    const e = this.noLogs(c, 'all'); if (e) { S.blocks.push(e); return; }
    const T = Array.from({ length: 14 }, (_, i) => 10 + i * 5), wrI = this.wrote(c, 'intake');
    // knock against intake temperature: only what rises above the level at 20 to 30 °C belongs to the temperature. The rest is the Knock page's
    const kn = t => (wrI ? 0 : Math.max(0, (t - 30) * 0.05));
    S.blocks.push(this.chart({ size: K.zwwl ? 'pair' : null, title: 'Boost against intake temperature', x: [10, 75], y: [14, 20], xt: [10, 20, 30, 40, 50, 60, 70], yt: [14, 16, 18, 20], xl: '°C', yl: 'psi over ambient at 4000 rpm', legend: [['Logged', '#52A8FF'], ['√ temperature', 'var(--ac)']], series: [{ pts: T.map(t => [t, 18 * Math.sqrt(293 / (273 + t))]), c: 'var(--ac)' }], dots: T.map((t, i) => [t, 18 * Math.sqrt(293 / (273 + t)) + 0.5 * (this.hash(i, 5) - 0.5), '#52A8FF', 3]) }));
    if (K.zwwl) S.blocks.push(this.chart({ size: 'pair', title: 'Knock against intake temperature', x: [10, 75], y: [0, 4], xt: [10, 20, 30, 40, 50, 60, 70], yt: [0, 1, 2, 3, 4], xl: '°C', yl: '° retard at full load', legend: [['Logged', '#52A8FF'], ['Trend', 'var(--ac)']],
      series: [{ pts: T.map(t => [t, 0.6 + Math.max(0, (t - 30) * 0.05)]), c: 'var(--ac)' }], dots: T.map((t, i) => [t, Math.max(0, 0.6 + Math.max(0, (t - 30) * 0.05) + 0.5 * (this.hash(i, 8) - 0.5)), '#52A8FF', 3]) }));
    // every value below is the calculated one until it is typed over; the write takes what the tables show
    const note = wrI ? this.inRev(c) : 'Calculated', TX = [-10, 0, 10, 20, 30, 40, 50, 60], RX = [1000, 2000, 2500, 3000, 4000, 5000, 6000, 6500], TW = [-40, -30, -20, -10, 0, 10, 20, 30, 40, 50, 60, 70, 80, 90];
    // cold air is asked for the boost the file asks for at 20 °C, from where the turbo sets the load; warm air keeps the file's own
    const tarx = (r, k, t, y) => (t < 20 && y >= 2500 ? Math.min(1.15, 293 / (273 + t)) : t <= 30 ? 1 : 1 - (t - 30) * 0.004);
    const tb = [
      this.etbl(c, 'KFTARX', { size: 'wide', title: 'KFTARX · load factor', note, corner: 'rpm \\ °C', xs: TX, ys: RX, dp: 3, f: tarx }),
      this.etbl(c, 'KFTARXZK', { size: 'wide', title: 'KFTARXZK · load factor', note, corner: 'rpm \\ °C', xs: TX, ys: RX, dp: 3, f: (r, k, t, y) => 0.9 * this.edAt(c, 'KFTARX', r, k, tarx(r, k, t, y)) }),
      this.etbl(c, 'LDIATA', { title: 'LDIATA · % duty', note, corner: '°C', xs: TX, ys: [''], dp: 1, f: (r, k, t) => (t < 20 ? -42 * (Math.sqrt(293 / (273 + t)) - 1) : 0) }),
      this.etbl(c, 'FWFTBRTA', { title: 'FWFTBRTA · weight', note, corner: '°C', xs: TW, ys: [''], dp: 3, f: (r, k, t) => 0.75 + (t - 20) * 0.0009 })];
    // KFZWWLNM is the ignition offset by rpm and intake temperature. Where the logs show more knock in warm air than at 20 to 30 °C, that much more
    // comes out at that temperature, from the rpm the knock was logged at. Nothing is added, and a temperature the logs did not reach keeps the file's
    if (K.zwwl) { const ZT = [-20.25, -9.75, 0, 9.75, 20.25, 30, 39.75, 50.25, 60.75, 69.75, 80.25, 99.75], ZR = [520, 720, 1000, 1520, 2000, 2520, 3000, 3520, 4000, 5000, 6000, 6520], z0 = (t, y) => Math.round((6 - (t + 20) * 0.11 - (y >= 3500 ? 0.4 : 0)) / 0.75) * 0.75, out = (t, y) => (y >= 2520 && t >= 39 && t <= 70 ? Math.round(kn(t) / 0.75) * 0.75 : 0);
      tb.push(this.etbl(c, 'KFZWWLNM', { size: 'wide', title: 'KFZWWLNM · ° crank', note, corner: 'rpm \\ °C', xs: ZT, xf: t => this.fx(t, t % 1 ? 2 : 0), ys: ZR, dp: 2, lo: -9, hi: 6, f: (r, k, t, y) => z0(t, y) - out(t, y), ring: (r, k, t, y) => out(t, y) > 0 })); }
    tb.forEach(b => S.blocks.push(b));
    const ids = ['KFTARX', 'KFTARXZK', 'LDIATA', 'FWFTBRTA'].concat(K.zwwl ? ['KFZWWLNM'] : []);
    S.blocks.push(this.band(c, 'intake', ids.join(' · '), 'Write ' + ids.length + ' maps', { changed: this.ready(c, 'intake') || tb.some(b => b.edits > 0), onWrite: () => this.edHold(c, ids) }));
  }

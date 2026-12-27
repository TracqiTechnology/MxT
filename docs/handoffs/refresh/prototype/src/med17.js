  // ───────────── MED17 (DS1) ─────────────
  pgMed17(c, S, step, key) {
    const R = c.rail;
    if (R === 'Fueling' && step === 'Injectors') return this.m17Injectors(c, S, key);
    if (R === 'Fueling' && step === 'PFI Share') return this.m17Share(c, S, key);
    if (R === 'Fueling' && step === 'Lambda Target') return this.m17Lambda(c, S, key);
    if (R === 'Fueling') return this.m17Trim(c, S, key);
    if (R === 'Air Model') return this.m17Sensors(c, S, key);
    if (R === 'Torque & Timing') return this.m17Torque(c, S, key);
    if (step === 'Boost Request') return this.m17Request(c, S, key);
    if (step === 'Intake Temp') return this.m17Intake(c, S, key);
    return this.pgBoostControl(c, S, key);
  }
  // an axis keeps its lower half, where the car idles and cruises, and stretches the upper half to the new top
  stretch(base, top) { const n = base.length, h = n >> 1, a = base[h - 1], b = base[n - 1]; return base.map((x, i) => i < h || top <= b ? x : Math.round(a + (x - a) * (top - a) / (b - a))); }
  AX16() { return [10, 15, 20, 25, 30, 40, 50, 60, 75, 90, 105, 120, 140, 160, 180, 200]; }
  AX11() { return [20, 40, 60, 80, 100, 120, 140, 170, 200, 225, 250]; }
  LD(c) { return c.file.ax.rkx || this.stretch(this.AX16(), c.file.ax.rk); }
  IGN(c) { return c.file.ax.ignx || this.stretch(this.AX11(), c.file.ax.ign); }
  IGR(c) { return c.file.ax.ignr || this.RM(); }
  RM() { return [750, 1000, 1250, 1500, 1750, 2000, 2400, 2800, 3200, 3500, 4000, 4500, 5000, 5500, 6000, 6500]; }
  RMx(top) { const b = this.RM(); return top <= 6500 ? b : b.slice(0, 12).concat([0, 1, 2, 3].map(i => Math.round((5000 + i * (top - 5000) / 3) / 50) * 50)); }
  LIM(c) { return c.tpl === 'dnwa' ? 5.0 : 6.0; }


  // ───────────── Axes: every load axis reaches the Max Load the car is built for; logs can only push a top further out ─────────────
  axTop(c, id) { const F = c.file, up = (v, s) => Math.ceil(v / s) * s, lg = this.logsOf(c, 'all').n > 0;
    return id === 'rpm' ? Math.max(F.ax.rpm, lg ? up(c.seen.rpm * 1.01, 250) : 0) : Math.max(F.ax[id], Math.max(100, this.valF(c, 'maxLoad', F.maxLoad)), lg ? up(c.seen.load * 1.01, 20) : 0); }
  // the maps stored on the ignition axes and on the lambda-target load axis. Moving a shared axis re-spaces every map on it that MxT can find, whichever definition is in use:
  // the maps any of the car's definitions lists (a DS1 definition lists DS1's own per-switch tables and part of the stock maps, a full one the stock maps), and the unlisted market copies of an ignition map, found in the file.
  // A shared axis can always be moved. The tick says how many maps go with it
  axAll(c, id) { const t = c.tpl, st = this.binPlat(c) === 'Stock'; return { ign: t === 'daza' ? (st ? 68 : 88) : t === 'dnwa' ? (st ? 44 : 64) : 18, lam: t === 'daza' ? (st ? 6 : 26) : t === 'dnwa' ? (st ? 12 : 32) : 6 }[id]; }
  axMaps(c, id) { return this.axAll(c, id); }
  axOk(c, id) { return true; }

  m17Injectors(c, S, key) {
    const K = this.cap(c), F = c.file, ds = this.ds1(c), v = this.viewOf(c, key, 'Direct Injector'), f4 = x => this.fx(x, 4);
    S.blocks.push(this.top(c, 'car', K.pfi ? ['Direct Injector', 'Port Injector', 'Dead Time'] : ['Direct Injector'], key, { noLogs: true, aria: 'Injectors' }));
    // the fuel and engine values are filled in and can be typed over. Each injector's constants keep the values they were last written with
    const FK = ['d0', 'd1', 'a0', 'a1', 'disp', 'cyl'], fu = F.fuel = F.fuel || { d0: 0.7135, d1: 0.789, a0: 14.7, a1: 9, disp: 2.48, cyl: 5 }, FO = F.fuelOf = F.fuelOf || { di: Object.assign({}, fu), pfi: Object.assign({}, fu) };
    const now = {}; FK.forEach(q => { const n = this.valF(c, 'f' + q, fu[q]); now[q] = n > 0 ? n : fu[q]; }); now.cyl = Math.max(1, Math.round(now.cyl));
    const vc = now.disp / now.cyl, fuelCh = set => FK.some(q => now[q] !== FO[set][q]), k = (q, afr, dens) => 1.2929 * vc * 0.01 / (afr * (q * dens / 60000));
    // injectors are hardware: on DS1 one size gives the constant of both fuels, written to every map switch. A stock file has the one constant
    const pair = (set, id, label, q, changed, hold) => { const G = c.krk[set].Gasoline, E = c.krk[set].Ethanol, g = k(q, now.a0, now.d0), e = k(q, now.a1, now.d1);
      return this.band(c, id, label, 'Write ' + label + (ds ? ' × 20' : ''), { always: true, changed: changed || fuelCh(set), change: label, onWrite: () => { for (let s = 0; s < 10; s++) { G[s] = g; E[s] = e; } hold(); FO[set] = Object.assign({}, now); F.fuel = Object.assign({}, now); FK.forEach(q => { delete c.inp['f' + q]; }); },
        vals: ds ? [{ k: 'E0 · ' + this.inRev(c), was: f4(G[c.ms]), now: f4(g), unit: 'ms/%' }, { k: 'E100 · ' + this.inRev(c), was: f4(E[c.ms]), now: f4(e), unit: 'ms/%' }] : [{ k: this.inRev(c), was: f4(G[c.ms]), now: f4(g), unit: 'ms/%' }] }); };
    // both injectors are entered the same way: the flow at the pressure the ECU runs them at
    const cards = (title, rows) => { S.blocks.push(this.B('Fields', { size: 'third', title, rows }));
      S.blocks.push(this.B('Fields', { size: 'third', title: 'Fuel', rows: ds ? [this.inpF(c, 'fd0', 'Density · E0', this.fx(fu.d0, 4), 'g/cc'), this.inpF(c, 'fd1', 'Density · E100', this.fx(fu.d1, 4), 'g/cc'), this.inpF(c, 'fa0', 'Stoichiometric A/F · E0', this.fx(fu.a0, 1), ''), this.inpF(c, 'fa1', 'Stoichiometric A/F · E100', this.fx(fu.a1, 1), '')] : [this.inpF(c, 'fd0', 'Density', this.fx(fu.d0, 4), 'g/cc'), this.inpF(c, 'fa0', 'Stoichiometric A/F', this.fx(fu.a0, 1), '')] }));
      S.blocks.push(this.B('Fields', { size: 'third', title: 'Engine', rows: [this.plainF('Air Density', '1.2929', 'g/dm³'), this.inpF(c, 'fdisp', 'Engine Displacement', this.fx(fu.disp, 2), 'dm³'), this.inpF(c, 'fcyl', 'Number of Cylinders', String(fu.cyl), ''), this.plainF('Cylinder Displacement', this.fx(vc, 3), 'dm³')] })); };
    if (v === 'Port Injector') {
      const inj = Math.max(50, this.valF(c, 'pfi', F.pfiInj));
      cards('Port Injector', [this.inpF(c, 'pfi', 'Injector Size at 3 bar', F.pfiInj, 'cc/min')]);
      S.blocks.push(pair('pfi', 'kpfi', 'KRKATE_PFI', inj, F.pfiInj !== inj, () => { F.pfiInj = inj; }));
    } else if (v === 'Direct Injector') {
      // the size is entered with the rail pressure it was measured at. The ECU's constant is the one at 100 bar, where its rail-pressure correction is 1, so the flow is brought there
      const inj = Math.max(100, this.valF(c, 'di', F.diInj)), bar = Math.max(20, this.valF(c, 'dibar', F.diBar));
      cards('Direct Injector', [this.inpF(c, 'di', 'Injector Size', F.diInj, 'cc/min'), this.inpF(c, 'dibar', 'Rail Pressure', F.diBar, 'bar')]);
      S.blocks.push(pair('di', 'kdi', 'KRKATE', inj * Math.sqrt(100 / bar), F.diInj !== inj || F.diBar !== bar, () => { F.diInj = inj; F.diBar = bar; }));
    } else {
      // as on ME7: dead time is the injector's own, from its data sheet, and does not follow the flow rate
      if (F.tvub14 == null) F.tvub14 = 1.21;
      const D = this.deadTime(c, S, 'TVUB_PFI');
      S.blocks.push(this.band(c, 'dead', 'TVUB_PFI', 'Write TVUB_PFI', { always: true, changed: D.changed, onWrite: D.hold }));
    }
  }

  m17Share(c, S, key) {
    const ds = this.ds1(c), v = this.viewOf(c, key, 'Suggested'), tgt = Math.max(1, this.valF(c, 'diT', this.LIM(c))), sl = this.slots(c, 'trim', 'fuel'), id = 'share:' + tgt + ':' + (ds ? this.msKey(c, 'fuel') : 'stock'), wr = this.wrote(c, id), big = c.tpl === 'dnwa' ? 0.86 : 1;
    S.blocks.push(this.top(c, 'trim', ['Suggested', 'Current=' + this.inRev(c), 'Change'], key));
    const e = this.noLogs(c, 'trim'); if (e) { S.blocks.push(e); return; }
    const RPM = [1500, 2000, 2500, 3000, 3500, 4000, 4500, 5000, 5500, 6000, 6500, 7000], LOAD = [60, 90, 120, 150, 180, 210, 240, 270, 300, 330, 360, 400];
    const T = (rpm, load) => big * (0.9 + load / 400 * (7.6 + 2.6 * (rpm / 7000))), cur = (rpm, load) => load > 240 ? 0.12 : 0, sug = (rpm, load) => Math.max(0, 1 - tgt / T(rpm, load));
    S.blocks.push(this.B('Fields', { size: 'third', title: 'Direct injectors', rows: [this.inpF(c, 'diT', 'Longest on-time', this.fx(this.LIM(c), 1), 'ms'), this.plainF('Longest logged', this.fx(T(7000, 400), 1), 'ms')] }));
    S.blocks.push(this.chart({ size: 'half', title: 'DI on-time at full load', x: [1500, 7000], y: [0, 12], xt: [2000, 3000, 4000, 5000, 6000, 7000], yt: [0, 3, 6, 9, 12], xl: 'rpm', yl: 'ms', legend: [['Logged', '#52A8FF'], ['With this PFI share', 'var(--ac)'], ['Limit', '#F9B925', 1]], series: [{ pts: [[1500, tgt], [7000, tgt]], c: '#F9B925', dash: '6 6', w: 1.5 }, { pts: RPM.map(r => [r, T(r, 400)]), c: '#52A8FF', dots: true }, { pts: RPM.map(r => [r, Math.min(tgt, T(r, 400))]), c: 'var(--ac)', dots: true }] }));
    const t = { title: ds ? 'PFI share · ' + this.msLabel(sl) : 'PFI share', corner: 'rpm \\ load', xs: LOAD, ys: RPM, dp: 2, lo: 0, hi: 0.6 };
    if (v === 'Suggested') S.blocks.push(this.tbl(Object.assign(t, { note: wr ? this.inRev(c) : 'Suggested', f: (r, k, x, y) => sug(y, x), ring: (r, k, x, y) => !wr && Math.abs(sug(y, x) - cur(y, x)) > 0.02 })));
    else if (v === 'Change') S.blocks.push(this.tbl(Object.assign(t, { signed: true, eps: 0.005, max: 0.5, f: (r, k, x, y) => wr ? 0 : sug(y, x) - cur(y, x) })));
    else S.blocks.push(this.tbl(Object.assign(t, { note: this.inRev(c), f: (r, k, x, y) => wr ? sug(y, x) : cur(y, x) })));
    // on DS1 each row counts for the map switch it ran on, and for both fuels by its blend. A stock file has the one table, and on DAZA its average-temperature twin
    if (ds) S.blocks.push(this.band(c, id, 'PFI share', () => 'Write PFI share × ' + sl.length * 2 * (c.tpl === 'daza' ? 2 : 1), { change: 'PFI share', ms: { all: 'All 10 map switches', scope: 'trim', g: 'fuel' } }));
    else S.blocks.push(this.band(c, id, 'PFI share', 'Write PFI share' + (c.tpl === 'daza' ? ' × 2' : ''), { change: 'PFI share' }));
  }

  m17Trim(c, S, key) {
    // a stock file has the three tables and nothing else; DS1 on DAZA keeps a copy for each fuel and map switch
    const K = this.cap(c), ds = this.ds1(c), dn = K.dn && ds, daza = c.tpl === 'daza' && ds, v = this.viewOf(c, key, 'Proposed'), F = dn ? this.fuels(c) : {}, sl = this.slots(c, 'trim', 'fuel'), tagS = ds ? this.msKey(c, 'fuel') : 'stock', allSw = c.sw.fuel.all;
    const id = 'rkw:' + tagS, wr = this.wrote(c, id), A = c.file.ax, xf = x => String(Math.round(x));
    // the fuel tables sit on axes of their own. The load axis reaches the Max Load the car is built for, with or without logs, and any breakpoint can be typed over
    const X0 = this.LD(c), Y0 = A.rpmx || this.RMx(A.rpm), tL = this.axTop(c, 'rk'), tR = this.axTop(c, 'rpm'), LD = this.axisVals(c, 'fax', tL > A.rk ? this.stretch(this.AX16(), tL) : X0), RM = this.axisVals(c, 'fay', tR > A.rpm ? this.RMx(tR) : Y0);
    const last = LD.length - 1, oldL = X0[last], oldR = Y0[Y0.length - 1], moved = LD.some((x, i) => xf(x) !== xf(X0[i])) || RM.some((y, i) => xf(y) !== xf(Y0[i])), past = (x, y) => x > oldL || y > oldR, off = c.seen.load > LD[last];
    const axes = this.B('Fields', { title: 'Axes', axes: [this.axisRow(c, 'fax', 'Load axis', '%', LD, X0, xf, true), this.axisRow(c, 'fay', 'RPM axis', 'rpm', RM, Y0, xf, true)] });
    const done = () => { c.file.trimDone = true; A.rkx = LD; A.rpmx = RM; A.rk = LD[last]; A.rpm = RM[RM.length - 1]; this.axisClear(c, 'fax'); this.axisClear(c, 'fay'); };
    const Z = (r, k) => 1 + 0.045 * Math.sin(r * 0.7 + k * 0.5) + 0.03 * (this.hash(r, k, 1) - 0.5), ch = { changed: this.ready(c, id) || moved };
    S.blocks.push(this.top(c, 'trim', ['Proposed', 'Current=' + this.inRev(c), 'Change', 'Samples'], key));
    const e = this.noLogs(c, 'trim');
    if (e) { // nothing to correct yet, but the axes can already be put where the car is going
      S.blocks.push(axes); if (!moved) { S.blocks.push(e); return; }
      S.blocks.push(this.tbl({ title: 'rk_w · HO1 · HO2 · HO3', note: 'Dashed · extrapolated', corner: 'rpm \\ load', xs: LD, xf, ys: RM, dp: 3, f: Z, mark: (r, k, x, y) => past(x, y) }));
      S.blocks.push(this.band(c, id, 'rk_w', 'Write ' + (daza ? 63 : 3) + ' tables', { changed: true, change: 'rk_w', onWrite: done })); return; }
    S.blocks.push(axes);
    const n = dn && F.ref ? F.by[F.ref] : this.logsOf(c, 'trim').n, amp = 1 / (1 + (c.round[id] || 0) * 2);
    // while the axis stops short of the logs, every row above it lands in the last column
    const cnt = (r, k) => { const h = this.hash(r, k, 9); if (off && k === last && r > 5) return Math.round((6 + h * 8) * n); return h < 0.24 ? 0 : Math.round(h * h * 14 * n); }, K2 = (r, k) => { const nn = cnt(r, k), h = this.hash(r, k, 4); return nn >= 25 && h > 0.86 ? amp * (this.hash(r, k, 6) - 0.45) * 9 : 0; };
    // a new cell the logs reach is corrected like any other; one they do not reach follows the table's own slope
    const t = { corner: 'rpm \\ load', xs: LD, xf, ys: RM, dp: 3, mark: (r, k, x, y) => moved && past(x, y) && !K2(r, k) }, tail = moved && (LD[last] > oldL || RM[RM.length - 1] > oldR) ? ' · dashed cells extrapolated' : '';
    if (v === 'Proposed') S.blocks.push(this.tbl(Object.assign(t, { title: daza ? 'rk_w · HO1 · HO2 · HO3 · ' + (allSw ? 'every map switch' : this.msLabel(sl)) : 'rk_w · HO1 · HO2 · HO3', note: (wr ? this.inRev(c) : 'Proposed') + tail, f: (r, k) => Z(r, k) * (1 + K2(r, k) / 100), ring: (r, k) => !wr && K2(r, k) !== 0 })));
    else if (v === 'Change') S.blocks.push(this.tbl(Object.assign(t, { title: 'Change · %', signed: true, dp: 1, max: 5, f: (r, k) => wr ? 0 : K2(r, k) })));
    else if (v === 'Samples') {
      let a = 0, b = 0, d = 0; RM.forEach((_, r) => LD.forEach((__, k) => { const nn = cnt(r, k); if (K2(r, k) && !wr) a++; else if (nn >= 25) b++; else d++; }));
      S.blocks.push(this.tbl(Object.assign(t, { title: 'Samples', note: 'Corrected ' + a + ' · Within 3 % ' + b + ' · Too few ' + d, kind: 'count', dp: 0, lo: 0, hi: 14 * n * 0.9, f: (r, k) => cnt(r, k), ring: (r, k) => !wr && K2(r, k) !== 0, actions: [this.btn('Filter…', this.act(db => { db.dlg = { kind: 'filter' }; }), { t: 'filter', size: 'x' })] })));
    } else S.blocks.push(this.tbl(Object.assign(t, { xs: X0, ys: Y0, mark: null, title: 'rk_w', note: this.inRev(c), f: (r, k) => Z(r, k) * (wr ? 1 + K2(r, k) / 100 : 1) })));
    if (dn && F.other) { // the other fuel cannot move the shared tables, so its flat error, weighted by its blend, scales its own constants
      const tag = F.other === 'Ethanol' ? 'E100' : 'E0', f = F.other === 'Ethanol' ? 1.031 : 0.982, di = c.krk.di[F.other], pfi = c.krk.pfi[F.other];
      S.blocks.push(this.band(c, id, 'rk_w', () => 'Write ' + (3 + 2 * sl.length) + ' maps', Object.assign({ ms: { all: 'All 10 map switches', scope: 'trim', g: 'fuel' }, noChange: true,
        vals: [{ k: 'KRKATE · ' + tag, was: this.fx(di[sl[0]], 4), now: this.fx(wr ? di[sl[0]] : di[sl[0]] * f, 4), unit: 'ms/%' }, { k: 'KRKATE_PFI · ' + tag, was: this.fx(pfi[sl[0]], 4), now: this.fx(wr ? pfi[sl[0]] : pfi[sl[0]] * f, 4), unit: 'ms/%' }],
        onWrite: d => { done(); sl.forEach(s => { di[s] *= f; pfi[s] *= f; }); ['rk_w', 'KRKATE ' + tag, 'KRKATE_PFI ' + tag].forEach(x => { if (!d.changes.includes(x)) d.changes.push(x); }); } }, ch)));
    } else if (!daza) S.blocks.push(this.band(c, id, 'rk_w', 'Write 3 tables', Object.assign({ change: 'rk_w', onWrite: done }, ch)));
    else S.blocks.push(this.band(c, id, 'rk_w', () => 'Write ' + (allSw || moved ? 63 : 6 * sl.length) + ' tables', Object.assign({ change: 'rk_w', ms: { all: 'All 63 tables', scope: 'trim', g: 'fuel' }, onWrite: done }, ch)));
  }

  // each sensor's own constants, as the file has them, typed over when a sensor is changed. There is no range to enter: a sensor's numbers come from its data.
  // DAZA's sensors are digital (a factor and an offset from the raw value, and the type the sensor reports), DNWA's are analog (a factor per volt, an offset, and the voltage limits of the electrical check)
  sensSpec(c) { return c.tpl === 'dnwa' ? [['fac', 'Factor', 'hPa/V', 1], ['ofs', 'Offset', 'hPa', 1], ['umx', 'Upper voltage limit', 'V', 2], ['umn', 'Lower voltage limit', 'V', 2]] : [['fac', 'Factor', 'hPa/count', 4], ['ofs', 'Offset', 'hPa', 1], ['typ', 'Sensor type', '', 0]]; }
  sensTopOf(c, s) { return c.tpl === 'dnwa' ? s.fac * s.umx + s.ofs : s.fac * 4088 + s.ofs; }
  sensTop(c) { const s = c.file.sens; return Math.min(this.sensTopOf(c, s.m), this.sensTopOf(c, s.t)); }
  m17Sensors(c, S, key) {
    const F = c.file, an = c.tpl === 'dnwa', spec = this.sensSpec(c), sens = [['m', 'Manifold'], ['t', 'Before the throttle']], now = {}; let typed = 0, bad = false;
    sens.forEach(([id, title]) => {
      const cur = F.sens[id], v = now[id] = {}, keys = spec.map(q => 'sn:' + id + ':' + q[0]);
      // DAZA keeps the manifold sensor's factor and offset twice: one typed value goes to both
      const rows = spec.map((q, n) => { v[q[0]] = this.valF(c, keys[n], cur[q[0]]); if (!q[3]) v[q[0]] = Math.round(v[q[0]]); return this.conF(c, keys[n], q[1] + (!an && id === 'm' && q[0] !== 'typ' ? ' × 2' : ''), this.fx(cur[q[0]], q[3]), q[2]); });
      const off = !(v.fac > 0) || (an && !(v.umx > v.umn)); if (off) bad = true; typed += rows.filter(r => r.cls !== 'in').length;
      rows.push(this.plainF('Highest reading', off ? '–' : this.num(this.sensTopOf(c, v)), 'mbar abs'));
      S.blocks.push(this.B('Fields', { size: 'half', hst: this.HST(), title, actions: rows.some(r => r.cls === 'in ty') ? [this.btn('Reset', this.act(() => { keys.forEach(k => { delete c.inp[k]; }); }), { t: 'reset:' + id })] : [], rows }));
    });
    S.blocks.push(this.band(c, 'sens', 'Pressure sensors', 'Write 8 values', Object.assign({ always: true, changed: typed > 0 && !bad, change: 'Pressure sensors', onWrite: () => { sens.forEach(([id]) => { F.sens[id] = now[id]; spec.forEach(q => { delete c.inp['sn:' + id + ':' + q[0]]; }); }); } },
      bad ? { bad: true, note: an ? 'Factor above 0 · upper limit above lower' : 'Factor above 0' } : {},
      { vals: sens.map(([id, title]) => ({ k: title + ' · highest reading', was: this.num(this.sensTopOf(c, F.sens[id])), now: this.num(this.sensTopOf(c, bad ? F.sens[id] : now[id])), unit: 'mbar abs' })) })));
  }

  // The driver's pedal maps, in Nm, laid out as the definition has them: engine speed down, pedal across. There are nine, for different
  // drive situations, in two shapes. (They are numbered here; the app shows each under the definition's own title.) All nine sit on the
  // one tab and go in one write. The line is where a row starts asking for boost: the torque over MDNORM, taken through the torque map,
  // passes the load the engine reaches at ambient pressure. These maps are absolute, so the line sits at one share of MDNORM, on the rows
  // where the boost request lets boost be asked for at all.
  // The torque monitor's two pedal maps follow behind a tick: raised to cover what the nine now ask for, and nowhere lowered. The tick is on
  // while a typed cell asks for more, as it is for a changed MDNORM on Maps, and can be taken off.
  pedMaps(c) {
    const F = c.file, MD = Math.round(1000 * F.maxLoad / 400 / 10) * 10, stock = !this.ds1(c), P16 = [0, 2, 5, 8, 12, 16, 20, 25, 30, 40, 50, 60, 70, 80, 90, 100], R9 = [600, 1000, 1500, 2000, 3000, 4000, 5000, 6000, 7000], P8 = [0, 5, 10, 20, 35, 50, 75, 100];
    return [1.25, 1, 0.9, 0.95, 1.1, 1.05, 0.6, 0.7, 0.55].map((m, i) => { const tall = i === 6 || i === 7, t = (F.pedK0 == null ? (F.pedK0 = F.pedK || 1) : F.pedK0) * (stock ? [1, 0.9, 0.94, 1, 1, 1, 0.88, 0.88, 0.88][i] : 1);
      return { id: 'PED' + (i + 1), n: i + 1, px: tall ? P8 : P16, ry: tall ? this.RM() : R9, base: (p, n) => { const k = m * (4.2 - 2.6 * Math.min(1, Math.max(0, (n - 600) / 4400))); return Math.round(MD * t * (1 - Math.exp(-k * p / 100)) / (1 - Math.exp(-k))); } }; });
  }
  // a changed MDNORM takes the pedal maps written from the Pedal tab with it, as it takes the rest
  pedScale(c, f) { Object.values(c.file.pedG || {}).forEach(G => G.forEach(row => row.forEach((z, k) => { row[k] = Math.round(z * f); }))); }
  // Three knobs reshape the maps they are set to act on, all nine as opened, and any cell can still be typed over afterwards:
  // · Boost from, per rpm: the earliest pedal position at which one of those maps asks for boost. A typed number moves every one of them by the same ratio
  // · Response: how early the torque below the line comes in. 0 is the file's own shape
  // · Full pedal: what the top of the pedal asks for, as a share of MDNORM. It opens on the highest the maps hold, and a typed number sets
  //   every one of them to it by stretching the part of each row above the line. A row that never asks for boost is left alone
  // None of them touches the rows below 1250 rpm. A write puts all nine tables in the file, and the knobs go back to rest.
  m17Pedal(c, S) {
    const F = c.file, MD = Math.round(1000 * F.maxLoad / 400 / 10) * 10, L = this.pedMaps(c), ids = L.map(q => q.id), need = MD * 100 / F.maxLoad, asks = n => (this.req(c, n) - 80) * 0.1037 >= 103, CUT = 1250, on = c.pedOn = c.pedOn || {}, isOn = q => on[q.n] !== false;
    const fileG = q => (F.pedG && F.pedG[q.id]) || q.ry.map(n => q.px.map(p => q.base(p, n))), B = L.map(fileG);
    const cross = (px, row) => { for (let k = 1; k < px.length; k++) if (row[k] >= need - 0.5) return row[k - 1] >= need - 0.5 ? px[k - 1] : Math.min(px[k], px[k - 1] + (need - row[k - 1]) / (row[k] - row[k - 1]) * (px[k] - px[k - 1])); return null; };
    const line0 = L.map((q, i) => q.ry.map((n, r) => (asks(n) ? cross(q.px, B[i][r]) : null)));
    // a value by rpm read between the rows that have one
    const byRpm = (xs, ys, n) => { const P = xs.map((x, i) => [x, ys[i]]).filter(p => p[1] != null); if (!P.length) return null; if (n <= P[0][0]) return P[0][1]; for (let i = 1; i < P.length; i++) if (n <= P[i][0]) return P[i - 1][1] + (P[i][1] - P[i - 1][1]) * (n - P[i - 1][0]) / (P[i][0] - P[i - 1][0]); return P[P.length - 1][1]; };
    const shownAt = n => { const v = L.map((q, i) => (isOn(q) ? byRpm(q.ry, line0[i], n) : null)).filter(x => x != null); return v.length ? Math.min.apply(null, v) : null; };
    const RC = [1500, 2000, 3000, 4000, 5000, 6000, 7000].filter(n => n >= CUT && asks(n) && shownAt(n) != null), shown = RC.map(shownAt);
    const lineT = this.etbl(c, 'PEDLINE', { size: 'half', title: 'Boost from · % pedal', note: this.inRev(c), corner: 'rpm', xs: RC, ys: [''], dp: 1, f: (r, j) => shown[j] });
    const fac = RC.map((_, j) => Math.max(0.2, Math.min(3, this.edAt(c, 'PEDLINE', 0, j, shown[j]) / shown[j]))), facAt = n => (RC.length ? byRpm(RC, fac, n) : 1);
    const resp = Math.max(-100, Math.min(100, this.valF(c, 'pedResp', 0))), g = Math.pow(2, -resp / 100);
    const top0 = Math.round(Math.max.apply(null, B.map(G => Math.max.apply(null, G.map(row => row[row.length - 1])))) / MD * 100), topT = Math.max(50, Math.min(100, this.valF(c, 'pedTop', top0))), topOn = Math.round(topT) !== top0, knobs = resp !== 0 || topOn || lineT.edits > 0;
    const shaped = L.map((q, i) => (!isOn(q) || !knobs ? B[i] : q.ry.map((n, r) => { const row = B[i][r]; if (n < CUT) return row;
      const p0 = line0[i][r], p1 = p0 == null ? null : Math.max(q.px[1], Math.min(q.px[q.px.length - 2], p0 * facAt(n))), w = this.pedWarp(q.px, row, p0, p1, g), old = w[w.length - 1], to = topT / 100 * MD;
      return w.map((z, k) => Math.round(topOn && p0 != null && old > need && q.px[k] > p1 ? need + (z - need) * (to - need) / (old - need) : z)); })));
    const cur = i => (r, k) => this.edAt(c, L[i].id, r, k, shaped[i][r][k]), isCalc = i => knobs && isOn(L[i]) && shaped[i].some((row, r) => row.some((z, k) => z !== B[i][r][k]));
    S.blocks.push(this.B('Fields', { size: 'third', title: 'Shape', rows: [this.conF(c, 'pedResp', 'Response', 0, ''), this.conF(c, 'pedTop', 'Full pedal · % of MDNORM', top0, '')] }));
    if (RC.length) S.blocks.push(lineT);
    S.blocks.push(this.B('Top', { hasPills: true, aria: 'Applies to', hasLabel: true, label: 'Applies to', hasChip: false, logs: '', hasWarn: false, links: [], pills: L.map(q => ({ label: String(q.n), t: 'pedon:' + q.n, sep: false, on: String(isOn(q)), cls: 'sb' + (isOn(q) ? ' a' : ''), go: this.act(() => { on[q.n] = !isOn(q); }) })) }));
    const tabs = L.map((q, i) => { const gq = cur(i), first = q.ry.map((n, r) => (asks(n) ? q.px.findIndex((_, k) => k > 0 && gq(r, k) >= need - 0.5) : -1));
      return this.etbl(c, q.id, { size: 'wider', fit: true, tight: q.px.length > 8, title: 'Pedal map ' + q.n + ' · Nm', note: isCalc(i) ? 'Calculated' : this.inRev(c), corner: 'rpm \\ pedal %', xs: q.px, ys: q.ry, dp: 0, lo: 0, hi: MD, f: (r, k) => shaped[i][r][k], line: (r, k) => first[r] === k, lineDir: 'left' }); });
    tabs.forEach(b => S.blocks.push(b));
    // what the nine ask for at most, on the monitor's own grid, as a share of MDNORM
    const UP = [0, 5, 10, 20, 35, 50, 75, 100], UR = [600, 1000, 1500, 2000, 3000, 4000, 5000, 6500], ix = (A, v) => { let i = 0; while (i < A.length - 2 && v > A[i + 1]) i++; return [i, Math.max(0, Math.min(1, (v - A[i]) / (A[i + 1] - A[i])))]; };
    const at = (q, gq, p, n) => { const a = ix(q.ry, n), b = ix(q.px, p); return (gq(a[0], b[0]) * (1 - b[1]) + gq(a[0], b[0] + 1) * b[1]) * (1 - a[1]) + (gq(a[0] + 1, b[0]) * (1 - b[1]) + gq(a[0] + 1, b[0] + 1) * b[1]) * a[1]; };
    const env = pick => UR.map(n => UP.map(p => Math.max.apply(null, L.map((q, i) => at(q, pick(q, i), p, n))) / MD)), now = env((q, i) => cur(i)), held = env((q, i) => (r, k) => B[i][r][k]), cov = F.pedEnv || env(q => (r, k) => q.base(q.px[k], q.ry[r]));
    const over = (A, Z) => A.reduce((s, row, r) => s + row.filter((z, k) => (z - Z[r][k]) * MD > 0.5).length, 0), short = over(now, cov), edits = tabs.reduce((n, b) => n + b.edits, 0), monOn = short > 0 && !!(c.tick.pm === undefined ? over(now, held) > 0 : c.tick.pm);
    S.blocks.push(this.band(c, 'ped17', 'Pedal maps × 9' + (monOn ? ' · Torque monitor × 2' : ''), 'Write ' + (9 + (monOn ? 2 : 0)) + ' maps', { always: true, changed: edits > 0 || knobs || monOn, change: 'Pedal', maps: ['Pedal maps'].concat(monOn ? ['Torque monitor'] : []),
      note: short && !monOn ? 'Torque monitor not raised at ' + short + (short === 1 ? ' point' : ' points') : '', ticks: short ? [{ t: 'pm', label: 'Torque Monitor', maps: '2 maps', on: monOn, off: false, go: this.act(() => { c.tick.pm = !monOn; }) }] : [],
      onWrite: () => { const G = {}; L.forEach((q, i) => { const gq = cur(i); G[q.id] = q.ry.map((_, r) => q.px.map((_, k) => gq(r, k))); }); if (monOn) F.pedEnv = now.map((row, r) => row.map((z, k) => Math.max(z, cov[r][k]))); delete c.tick.pm;
        F.pedG = G; F.pedK = Math.max.apply(null, Object.values(G).map(M => Math.max.apply(null, M.map(row => row[row.length - 1])))) / MD; this.edClear(c, ids.concat('PEDLINE')); delete c.inp.pedResp; delete c.inp.pedTop; if (F.ed) ids.forEach(id => delete F.ed[id]); } }));
  }

  m17Torque(c, S, key) {
    const v = this.viewOf(c, key, 'Maps'), F = c.file, tl = Math.max(100, this.valF(c, 'maxLoad', F.maxLoad)), resc = tl !== F.maxLoad, p = l => l / 0.1037 + 80, RM = this.RM(), md = l => String(Math.round(1000 * l / 400 / 10) * 10), sl = this.slots(c, 'trim'), ds = this.ds1(c);
    S.blocks.push(this.top(c, v === 'Knock' ? 'trim' : 'car', ['Maps', 'KFZW', 'Pedal', 'Knock'], key, { noLogs: v !== 'Knock', aria: 'Torque & Timing' }));
    if (v === 'Pedal') return this.m17Pedal(c, S);
    // the ignition and lambda-target tables sit on axes of their own, each shared by many maps. A changed Max Load carries onto the ignition load axis unless unticked; a file whose ignition axis already stops short is left alone unless ticked, and so is the lambda-target axis.
    // The ignition tables share a load axis and an rpm axis. Ticking carries Max Load onto the load axis; typing a breakpoint of either axis on the KFZW view ticks it too, without moving the rest. Unticking puts the axes back
    const AXN = { ign: 'Ignition axis', lam: 'Lambda-target axis' }, shortI = this.axTop(c, 'ign') > F.ax.ign, igT = c.tick.ign === undefined ? (resc && shortI ? 'max' : false) : c.tick.ign, ion = this.axOk(c, 'ign') && !!igT, below = ['ign', 'lam'].filter(q => this.axTop(c, q) > F.ax[q] || (q === 'ign' && ion));
    const lamOn = below.includes('lam') && !!c.tick.lam && this.axOk(c, 'lam'), fams = (ion ? ['ign'] : []).concat(lamOn ? ['lam'] : []), riders = fams.reduce((n, q) => n + this.axMaps(c, q), 0), kz = v === 'KFZW';
    const ticks = below.map(q => { const ok = this.axOk(c, q); return { t: 'ax:' + q, label: AXN[q], maps: ok ? this.axMaps(c, q) + ' maps' : this.axMaps(c, q) + ' of ' + this.axAll(c, q) + ' maps in this definition', on: ok && !!(q === 'ign' ? igT : c.tick[q]), off: !ok,
      go: this.act(() => { if (!ok) return; if (q !== 'ign') c.tick[q] = !c.tick[q]; else if (igT) { c.tick.ign = false; this.axisClear(c, 'iax'); this.axisClear(c, 'iay'); } else c.tick.ign = 'max'; }) }; });
    // MDNORM follows Max Load, and what is held in Nm against it follows MDNORM, or the request falls short of the new Max Load:
    // · the monitor keeps two copies of MDNORM, which the function text says have to equal it: they go with it in every write
    // · the driver's pedal maps are in Nm, and the request in percent is their torque over MDNORM: they are scaled with it in the same write, so each pedal position asks for the share it asked for before
    // · the file's torque limits are lifted where they would cap the new Max Load, and nothing is lowered
    // · the torque monitor follows behind a tick, as KFMIZUOF does on ME7: its tables in Nm (its pedal map, the extended monitor's pedal map, offset and maximum) are scaled with MDNORM, and its own
    //   optimum-torque map is re-spaced the way KFMIOP is, so that it works out the same torque for a load as the engine control does. Its percentage tolerance is not touched.
    //   It follows a changed MDNORM by itself, like the ignition axis follows Max Load, and can be unticked; a monitor that a file already has short of MDNORM is offered, off.
    //   Unticked, the monitor's maximum stays where the file has it, and the band shows it beside what full pedal now asks for
    const lim = F.tqLim == null ? 100 : F.tqLim, liftT = resc && lim < 99.5, mdN = l => Math.round(1000 * l / 400 / 10) * 10, r10 = z => Math.round(z / 10) * 10, md0 = mdN(F.maxLoad), md1 = mdN(tl), mdCh = md1 !== md0;
    const ped0 = r10(md0 * (F.pedK || 1)), ped1 = r10(md1 * (F.pedK || 1)), mon1 = F.mon == null ? null : r10(md1 * (F.monK || 1)), monShort = mon1 != null && mon1 > F.mon, monOn = monShort && !!(c.tick.tm === undefined ? mdCh : c.tick.tm);
    if (monShort) ticks.push({ t: 'tm', label: 'Torque Monitor', maps: '5 maps', on: monOn, off: false, go: this.act(() => { c.tick.tm = !monOn; }) });
    const I0 = this.IGN(c), R0 = this.IGR(c), IGN = ion ? this.axisVals(c, 'iax', igT !== 'typed' && shortI ? this.stretch(I0, this.axTop(c, 'ign')) : I0) : I0, IGR = ion ? this.axisVals(c, 'iay', R0) : R0, oldI = I0[I0.length - 1], oldR = R0[R0.length - 1];
    const igRow = (id, label, unit, vals, was) => { const r = this.axisRow(c, id, label, unit, vals, was, x => this.fx(x, 0), true); r.cells.forEach((z, i) => { z.set = this.act((_, e) => { c.inp[id + i] = e.target.value; if (!igT) c.tick.ign = 'typed'; }); }); return r; };
    const xf = x => this.fx(x, 0), A = [20, 40, 60, 80, 105, 130, 160, 190, 225, 260, 295, 330, 365, 400];
    // the load axis follows Max Load, and any breakpoint of it or of the rpm axis can be typed over
    const X0 = F.lax || A.map(x => x * F.maxLoad / 400), Y0 = F.rax || RM, ax = this.axisVals(c, 'lax', resc ? A.map(x => x * tl / 400) : X0), ny = this.axisVals(c, 'rax', Y0);
    const changed = resc || ax.some((x, i) => xf(x) !== xf(X0[i])) || ny.some((y, i) => xf(y) !== xf(Y0[i]));
    // on DS1 the ignition table of each map switch the logs ran on, for both fuels by their blend. A stock file has no single ignition table: the ECU mixes its base maps by cam position, flap and valve lift,
    // and a map takes the knock of the rows it had a share in. At full load that is the map for both cams at target with the flap open: one copy for each injection mode, each with its three market copies
    if (v === 'Knock') return this.pgKnock(c, S, ds ? Object.assign({ xs: I0, xf, ys: R0, id: 'knock:' + this.msKey(c), label: 'Ignition', scope: 'trim', maps: ['KFZW'], ms: { all: 'All 10 map switches', scope: 'trim' } }, this.knockTo(c, sl)) : { xs: I0, xf, ys: R0, id: 'knock', label: 'Ignition', n: c.tpl === 'daza' ? 15 : c.tpl === 'dnwa' ? 9 : 1, scope: 'trim', maps: ['KFZW'] });
    S.blocks.push(this.B('Fields', { size: 'pair', title: this.inRev(c), rows: [this.plainF('Max Load', this.fx(F.maxLoad, 1), '%'), this.plainF('Boost Pressure Max (absolute)', this.num(p(F.maxLoad)), 'mbar'), this.plainF('MDNORM', md(F.maxLoad), 'Nm')],
      axes: kz ? [this.axisRow(c, 'iax', 'Load axis', '%', I0, I0, xf), this.axisRow(c, 'iay', 'RPM axis', 'rpm', R0, R0, xf)] : [this.axisRow(c, 'lax', 'Load axis', '%', X0, X0, xf), this.axisRow(c, 'rax', 'RPM axis', 'rpm', Y0, Y0, xf)] }));
    S.blocks.push(this.B('Fields', { size: 'pair', title: 'Target', rows: [this.inpF(c, 'maxLoad', 'Max Load', F.maxLoad, '%', { set: this.act((_, e) => { c.inp.maxLoad = e.target.value; this.axisClear(c, 'lax'); this.edClear(c, ['KFMIOP', 'KFMIRL']); }) }), this.plainF('Boost Pressure Max (absolute)', this.num(p(tl)), 'mbar'), this.plainF('MDNORM', md(tl), 'Nm')],
      axes: kz ? [igRow('iax', 'Load axis', '%', IGN, I0), igRow('iay', 'RPM axis', 'rpm', IGR, R0)] : [this.axisRow(c, 'lax', 'Load axis', '%', ax, X0, xf, true), this.axisRow(c, 'rax', 'RPM axis', 'rpm', ny, Y0, xf, true)] }));
    const note = changed ? 'Calculated' : this.inRev(c);
    // the two torque maps are inverses of each other, so a cell set by hand in one carries to the other. The optimum-ignition maps are not here: they sit on an axis of their own, which Max Load does not move, and MxT has nothing to calculate them from
    if (v !== 'KFZW') { const TQ = [0, 7, 14, 22, 30, 38, 46, 54, 62, 70, 78, 86, 93, 99], gy = y => 0.9 + 0.1 * Math.sin(y / 2400), P = this.pair(c, 'KFMIOP', 'KFMIRL', ax, TQ, ny, (r, k, x, y) => Math.min(99, x / tl * 96 * gy(y)), (r, k, x, y) => x / 99 * tl / gy(y), 96 / 99);
      S.blocks.push(this.tbl({ c, ed: 'KFMIOP', size: 'wide', tight: true, title: 'KFMIOP · % torque', note, corner: 'rpm \\ load', xs: ax, xf, ys: ny, dp: 1, f: P.fA }));
      S.blocks.push(this.tbl({ c, ed: 'KFMIRL', size: 'wide', tight: true, title: 'KFMIRL · % load', note, corner: 'rpm \\ torque', xs: TQ, ys: ny, dp: 1, f: P.fB })); }
    else { // past the old top of their axis the ignition tables follow their own slope, down to the floor the app uses
      if (ds) { S.blocks.push(this.pick('Fuel', ['Gasoline', 'Ethanol'], c.bank, b => { c.bank = b; }, 'fuel'));
        S.blocks.push(this.pick('Map switch', [0, 1, 2, 3, 4, 5, 6, 7, 8, 9], c.ms, i => { c.ms = i; }, 'slot')); }
      S.blocks.push(this.tbl({ title: ds ? 'KFZW · ' + c.bank + ' ' + c.ms + ' · ° crank' : 'KFZW · ° crank', note: !ion ? this.inRev(c) : IGN.some(x => x > oldI) || IGR.some(y => y > oldR) ? 'Dashed · extrapolated' : 'Rescaled', corner: 'rpm \\ load', xs: IGN, xf, ys: IGR, dp: 2, mark: (r, k, x, y) => x > oldI || y > oldR, f: (r, k, x, y) => Math.max(-13.5, 30 + (ds ? (c.bank === 'Ethanol' ? 4 : 0) + c.ms * 0.3 : 0) - x / 400 * 30 + y / 6500 * 13) }));
    }
    const rode = { ign: 'Ignition', lam: 'Lambda target' };
    S.blocks.push(this.band(c, 'tt17', 'KFMIOP · KFMIRL · MDNORM × 3' + (mdCh ? ' · Pedal maps × 9' : '') + (liftT ? ' · Torque limits × 6' : '') + fams.map(q => ' · ' + rode[q] + ' × ' + this.axMaps(c, q)).join('') + (monOn ? ' · Torque monitor × 5' : ''), 'Write ' + (5 + (mdCh ? 9 : 0) + riders + (liftT ? 6 : 0) + (monOn ? 5 : 0)) + ' maps', { always: true, ticks, changed: changed || fams.length > 0 || monOn || S.blocks.some(b => b.isETable && b.edits > 0), change: 'Torque & Timing',
      maps: ['KFMIOP', 'KFMIRL'].concat(ion || F.ax.ignx ? ['KFZW'] : [], mdCh ? ['Pedal maps'] : [], liftT ? ['Torque limits'] : [], monOn ? ['Torque monitor'] : []),
      vals: [mdCh && { k: 'Full pedal', was: this.num(ped0), now: this.num(ped1), unit: 'Nm' }, liftT && { k: 'Torque limit', was: this.fx(lim, 0), now: '100', unit: '%' }, monShort && { k: 'Monitor maximum', was: this.num(F.mon), now: this.num(monOn ? mon1 : F.mon), unit: 'Nm' }],
      onWrite: () => { if (mdCh) this.pedScale(c, md1 / md0); if (liftT) F.tqLim = 100; if (monOn) F.mon = mon1; delete c.tick.tm; if (lamOn) { F.ax.lam = this.axTop(c, 'lam'); c.tick.lam = false; } if (ion) { F.ax.ignx = IGN; F.ax.ignr = IGR; F.ax.ign = IGN[IGN.length - 1]; this.axisClear(c, 'iax'); this.axisClear(c, 'iay'); } delete c.tick.ign; F.maxLoad = tl; F.lax = ax; F.rax = ny; this.axisClear(c, 'lax'); this.axisClear(c, 'rax'); this.edHold(c, ['KFMIOP', 'KFMIRL']); } }));
  }

  // which tables take a map switch's knock: the fuels whose table had a share in the timing of its rows, by the ignition blend the logs record (0 is the gasoline table alone, 1 the ethanol table alone).
  // A switch the logs did not run on takes the knock of the ones they did, and the band says so. Logs without a blend go to both fuels
  blendIgn(eth) { return Math.max(0, Math.min(1, (eth - 15) / 60)); }
  knockTo(c, sl) {
    const us = this.units(c, 'trim').filter(u => u.on && u.ms), logged = Object.keys(this.msIn(c, 'trim')).map(Number).sort((a, b) => a - b);
    const fuels = list => { let g = 0, e = 0; list.forEach(u => { const b = this.blendIgn(u.eth); if (b < 1) g = 1; if (b > 0) e = 1; }); return g + e || 2; };
    const lent = sl.filter(s => !logged.includes(s)), n = sl.reduce((a, s) => a + fuels(us.filter(u => !logged.includes(s) || u.ms.includes(s))), 0);
    return { n, note: lent.length && logged.length ? (lent.length === 1 ? 'Map switch ' + lent[0] + ' takes' : lent.length + ' map switches take') + ' the knock of ' + this.msLabel(logged) : '' };
  }

  // on DS1 the boost of a map switch is its boost limit: a table of pressure ratio over engine speed and ambient pressure. One number fills it and keeps the shape the file has over engine speed; any cell can be typed over.
  // The load limit, the compressor-outlet limit where the definition holds one, and the absolute ceiling are lifted only where they would cap the new boost, and none is lowered. A stock file has each table once
  BTAP(y) { return 1 - 0.1 * Math.max(0, Math.min(1, (y - 5500) / 1000)); }
  m17Request(c, S, key) {
    const v = this.viewOf(c, key, 'Request'), F = c.file, K = this.cap(c), ms = c.ms, ds = this.ds1(c), was = this.boostOf(c), bk = ds ? 'bt:' + ms : 'bt', id = ds ? 'BLIM' + ms : 'BLIM', q = x => Math.round(x / 1013 / 0.0039) * 0.0039 * 1013;
    const typed = Math.max(1100, this.valF(c, bk, was)), bt = c.inp[bk] == null || Math.round(typed) === was ? was : Math.round(q(typed)), fill = bt !== was, f2 = z => this.fx(z, 2);
    const sl = ds && c.sw.tune.all ? [0, 1, 2, 3, 4, 5, 6, 7, 8, 9] : [ms], ld = p => (p - 80) * 0.1037, RP = this.RP(), sens = this.sensTop(c), inLogs = ds ? !!this.msIn(c, 'trim')[ms] : this.logsOf(c, 'trim').n > 0;
    // the table as the file has it, cells written by hand included, and as the new number fills it
    const NR = [1500, 2500, 3500, 4500, 5500, 6000, 6500, 7000], PU = [600, 700, 800, 900, 1000, 1100], H = (F.bl = F.bl || {})[id] || {}, base = (r, k) => (H[r + ':' + k] != null ? H[r + ':' + k] : was / 1013 * this.BTAP(NR[r])), calc = (r, k) => base(r, k) * bt / was;
    const at = (r, k) => { const t = parseFloat(c.inp[this.edKey(id, r, k)]); return isFinite(t) ? t : calc(r, k); };
    const tab = this.tbl({ c, ed: id, size: 'third', fit: true, title: (ds ? 'Boost limit · map switch ' + ms : 'Boost limit') + ' · pressure ratio', note: fill ? 'Calculated' : this.inRev(c), corner: 'rpm \\ ambient hPa', xs: PU, ys: NR, dp: 2, lo: 1, hi: 3.6, f: (r, k) => calc(r, k), ring: (r, k) => f2(calc(r, k)) !== f2(base(r, k)) });
    const changed = fill || tab.edits > 0, peak = Math.max.apply(null, NR.map((y, r) => Math.max.apply(null, PU.map((x, k) => at(r, k))))) * 1013;
    // what would cap it is lifted, with room to spare: 5 % for the load, 0.2 for the ratio. What does not cap it is left alone
    const need = ld(peak), lim = changed && need > F.loadLim ? Math.ceil(need * 1.05 / 10) * 10 : F.loadLim, cmp = changed && K.cmp && peak / 1013 > F.cmp ? Math.ceil((peak / 1013 + 0.2) * 10) / 10 : F.cmp, ceil = changed ? Math.max(F.ceil, Math.ceil((peak + 150) / 100) * 100) : F.ceil;
    const per = 1 + (lim > F.loadLim ? 1 : 0) + (cmp > F.cmp ? 1 : 0), n = (ds ? 2 * sl.length : 1) * per + (ceil > F.ceil ? 1 : 0), label = ['Boost limit', lim > F.loadLim && 'Load limit', cmp > F.cmp && 'Compressor-outlet limit', ceil > F.ceil && 'Ceiling'].filter(Boolean).join(' · ');
    S.blocks.push(this.top(c, 'trim', ['Request', 'Airflow', 'Horsepower'], key, { aria: 'Boost Request' }));
    if (ds) S.blocks.push(this.pick('Map switch', [0, 1, 2, 3, 4, 5, 6, 7, 8, 9], ms, i => { c.ms = i; }, 'slot'));
    const f = { Request: [x => x, [1000, 3600], [1000, 1500, 2000, 2500, 3000, 3500], 'mbar absolute'], Airflow: [x => ld(x) * 1.52, [0, 640], [0, 160, 320, 480, 640], 'g/s'], Horsepower: [x => ld(x) * 1.86, [0, 800], [0, 200, 400, 600, 800], 'hp'] }[v];
    // the request by engine speed is the table's sea-level column, behind the turbo's own onset
    const pr = r => { let i = 0; while (i < NR.length - 2 && r > NR[i + 1]) i++; const a = at(i, 4), b = at(i + 1, 4), t = Math.max(0, Math.min(1, (r - NR[i]) / (NR[i + 1] - NR[i]))); return a + (b - a) * t; }, want = r => 1000 + (pr(r) * 1013 - 1000) * this.spool(c, r);
    S.blocks.push(this.B('Fields', { size: 'third', title: ds ? 'Map switch ' + ms : 'Boost limit', rows: [this.inpF(c, bk, 'Boost', was, 'mbar abs', { set: this.act((_, e) => { c.inp[bk] = e.target.value; this.edClear(c, [id]); }) })].concat(fill && bt !== Math.round(typed) ? [this.plainF('Stored as', this.num(bt), 'mbar abs')] : [], [this.plainF('Pressure ratio', this.fx(bt / 1013, 2), ''), this.plainF('Load', this.fx(ld(bt), 0), '%')]) }));
    S.blocks.push(this.chart({ size: 'half', title: v, x: [1000, 6500], y: f[1], xt: [1000, 2000, 3000, 4000, 5000, 6000], yt: f[2], xl: 'rpm', yl: f[3], legend: [['Request', '#F9B925', 1]].concat(inLogs ? [['Logged (WOT)', 'var(--ac)']] : []),
      series: [{ pts: RP.map(r => [r, f[0](want(r))]), c: '#F9B925', dash: '6 6', w: 1.5 }].concat(inLogs ? [{ pts: RP.filter(r => r >= 2000).map(r => [r, f[0](this.req(c, r) * (0.95 + 0.04 * this.hash(r, 3)))]), c: 'var(--ac)', dots: true }] : []) }));
    S.blocks.push(tab);
    S.blocks.push(this.band(c, 'breq', label, () => 'Write ' + n + (n === 1 ? ' map' : ' maps'), Object.assign({ changed, change: ds ? 'Boost · ' + this.msLabel(sl) : 'Boost', maps: label.split(' · '), ms: ds ? { all: 'All 10 map switches', only: true } : null,
      onWrite: () => { const M = F.bl[id] = Object.assign({}, H); Object.keys(M).forEach(k => { M[k] *= bt / was; }); this.edKeys(c, id).forEach(k => { const t = parseFloat(c.inp[k]); if (isFinite(t)) M[k.split(':').slice(2).join(':')] = t; delete c.inp[k]; });
        if (ds) sl.forEach(s => { F.boost[s] = bt; }); else F.boostN = bt; F.ceil = ceil; F.loadLim = lim; F.cmp = cmp; F.boostSet = true; delete c.inp[bk]; },
      vals: [{ k: ds ? 'Boost · map switch ' + ms : 'Boost', was: this.num(was), now: this.num(bt), unit: 'mbar abs' }, lim > F.loadLim && { k: 'Load limit', was: this.num(F.loadLim), now: this.num(lim), unit: '%' }, cmp > F.cmp && { k: 'Compressor-outlet limit', was: f2(F.cmp), now: f2(cmp), unit: 'ratio' }, ceil > F.ceil && { k: 'Ceiling', was: this.num(F.ceil), now: this.num(ceil), unit: 'mbar abs' }] },
      peak > sens - 100 ? { note: 'Above the sensors · ' + this.num(sens) + ' mbar', extra: [{ label: 'Pressure Sensors', t: 'tosens', cls: 'lk', go: this.go(c, 'Air Model', 'Pressure Sensors') }] } : {})));
  }

  // the full-throttle mixture of a map switch is a choice no log can make: one number for each fuel, and the table runs from 1 down to it along the car's own boost onset. Any cell can be typed over. A stock file has the one table
  LAX(c) { return this.stretch(c.tpl === 'dnwa' ? [25, 40, 55, 70, 85, 100, 115, 130, 145, 160, 175, 190, 205, 225, 250] : [25, 45, 65, 85, 105, 125, 145, 165, 185, 205, 225, 250], c.file.ax.lam); }
  m17Lambda(c, S, key) {
    const F = c.file, ds = this.ds1(c), ms = c.ms, FU = ds ? ['Gasoline', 'Ethanol'] : ['Gasoline'], fu = ds ? c.bank : 'Gasoline', RM = this.RM(), X = this.LAX(c), last = X.length - 1, f2 = z => this.fx(z, 2), xf = x => this.fx(x, 0);
    const sl = ds && c.sw.tune.all ? [0, 1, 2, 3, 4, 5, 6, 7, 8, 9] : [ms], wb = this.logsOf(c, 'car').n > 0, kOf = q => 'lam:' + q + (ds ? ':' + ms : ''), idOf = q => 'LAMT' + q.charAt(0) + (ds ? ms : '');
    const dflt = q => (q === 'Ethanol' ? 0.78 : 0.8), cur = q => { const z = ds ? F.lamT[q][ms] : F.lamN; return z == null ? dflt(q) : z; }, tg = q => Math.max(0.65, Math.min(1, this.valF(c, kOf(q), cur(q)))), ch = q => f2(tg(q)) !== f2(cur(q)), any = q => ch(q) || this.edKeys(c, idOf(q)).length > 0;
    const at = (L, r) => 1 - (1 - L) * Math.min(1, this.spool(c, r) * 1.04), cell = (L, r, x) => 1 - (1 - at(L, r)) * Math.max(0, Math.min(1, (x - 95) / 80)), id = idOf(fu), T = ch(fu) ? tg(fu) : cur(fu);
    S.blocks.push(this.top(c, 'car', null, key, { noLogs: !wb }));
    if (ds) { S.blocks.push(this.pick('Fuel', FU, fu, b => { c.bank = b; }, 'fuel')); S.blocks.push(this.pick('Map switch', [0, 1, 2, 3, 4, 5, 6, 7, 8, 9], ms, i => { c.ms = i; }, 'slot')); }
    // the table is Bosch's target for component protection, and it applies above an exhaust temperature. Where the file sets that higher than the engine reaches at once under load, the table is not the full-load mixture
    // until the threshold comes down. It is shown as the file has it, with the value the write will set, and goes with a Lambda Target write. A file that already has it down shows nothing
    const THR = 150, thr0 = F.lamThr == null ? THR : F.lamThr, thrShow = thr0 > THR || !!F.lamThrSet, thrT = thrShow ? Math.max(0, Math.round(this.valF(c, 'lamThr', F.lamThrSet ? thr0 : Math.min(thr0, THR)))) : thr0, thrCh = thrT !== thr0;
    S.blocks.push(this.B('Fields', { size: 'third', title: 'Lambda at full load', rows: [this.plainF(this.inRev(c), f2(cur(fu)), 'λ'), this.inpF(c, kOf(fu), 'Target', f2(cur(fu)), 'λ')].concat(thrShow ? [this.plainF('Applies above exhaust · ' + this.inRev(c), this.num(thr0), '°C'), this.inpF(c, 'lamThr', 'Applies above exhaust', F.lamThrSet ? thr0 : Math.min(thr0, THR), '°C')] : []) }));
    S.blocks.push(this.chart({ size: 'half', title: 'Full throttle', x: [1000, 6500], y: [0.7, 1.05], xt: [1000, 2000, 3000, 4000, 5000, 6000], yt: [0.7, 0.8, 0.9, 1], xl: 'rpm', yl: 'λ', legend: [[this.inRev(c), '#8C85A0', 1], ['Target', 'var(--ac)']].concat(wb ? [['Logged', '#52A8FF']] : []),
      series: [{ pts: RM.map(r => [r, at(cur(fu), r)]), c: '#8C85A0', dash: '6 6', w: 1.5 }, { pts: RM.map((r, i) => [r, this.edAt(c, id, i, last, cell(T, r, X[last]))]), c: 'var(--ac)' }], dots: wb ? RM.filter(r => r >= 2000).map((r, i) => [r, at(cur(fu), r) * (1 + 0.016 * (this.hash(i, 7) - 0.5)), '#52A8FF', 3]) : [] }));
    S.blocks.push(this.tbl({ c, ed: id, size: 'wide', title: (ds ? 'Lambda target · ' + fu + ' ' + ms : 'Lambda target') + ' · λ', note: ch(fu) ? 'Calculated' : this.inRev(c), corner: 'rpm \\ load', xs: X, xf, ys: RM, dp: 2, lo: 0.7, hi: 1, f: (r, k, x, y) => cell(T, y, x), ring: (r, k, x, y) => ch(fu) && f2(cell(tg(fu), y, x)) !== f2(cell(cur(fu), y, x)) }));
    // a stock file keeps the table once for each flap and valve-lift state, and all of them take the target. The threshold goes with a write of the table, or by itself once it is typed
    const on = FU.filter(any), thrGo = thrCh && (on.length > 0 || c.inp.lamThr != null), n = (on.length || !thrGo ? Math.max(1, on.length) * sl.length * (ds ? 1 : 4) : 0) + (thrGo ? 1 : 0), lbl = on.length || !thrGo ? 'Lambda target' + (thrGo ? ' · Threshold' : '') : 'Lambda target threshold';
    S.blocks.push(this.band(c, 'lamt', lbl, () => 'Write ' + n + (n === 1 ? ' map' : ' maps'), { changed: on.length > 0 || thrGo, change: ds ? 'Lambda target · ' + this.msLabel(sl) : 'Lambda target', maps: on.length || !thrGo ? lbl.split(' · ') : ['Threshold'], ms: ds ? { all: 'All 10 map switches', only: true } : null,
      onWrite: () => { if (thrGo) { F.lamThr = thrT; F.lamThrSet = true; } delete c.inp.lamThr; FU.forEach(q => { if (ch(q)) { if (ds) sl.forEach(s => { F.lamT[q][s] = tg(q); }); else F.lamN = tg(q); } delete c.inp[kOf(q)]; }); this.edHold(c, FU.map(idOf)); },
      vals: (on.length ? on : [fu]).map(q => ({ k: ds ? q + ' · map switch ' + ms : 'Lambda at full load', was: f2(cur(q)), now: f2(tg(q)), unit: 'λ' })).concat(thrGo ? [{ k: 'Applies above exhaust', was: this.num(thr0), now: this.num(thrT), unit: '°C' }] : []) }));
  }

  // what the ECU does with temperature. The same duty makes more boost in cold air, so the I-limit comes down with it. LDIATA, by intake temperature, is set as on ME7: below 20 °C by what the square-root
  // correction the logs are pooled with says the duty on target is worth. The file's I-limit offset by outside air temperature and its load limit by manifold temperature are shown as the file has them:
  // no log gives either, and both can be typed over
  m17Intake(c, S, key) {
    const F = c.file, ds = this.ds1(c), ms = c.ms, B = this.bc(c), RP = this.RP(), sl = ds && c.sw.tune.all ? [0, 1, 2, 3, 4, 5, 6, 7, 8, 9] : [ms];
    S.blocks.push(this.top(c, 'all', null, key));
    const e = this.noLogs(c, 'all'); if (e) { S.blocks.push(e); return; }
    const T = Array.from({ length: 14 }, (_, i) => 8 + i * 4), sq = t => Math.sqrt(293 / (273 + t));
    S.blocks.push(this.chart({ title: 'Boost against intake temperature', x: [5, 65], y: [1500, 1750], xt: [10, 20, 30, 40, 50, 60], yt: [1500, 1550, 1600, 1650, 1700, 1750], xl: '°C', yl: 'mbar over ambient at 4000 rpm', legend: [['Logged', '#52A8FF'], ['√ temperature', 'var(--ac)']], series: [{ pts: T.map(t => [t, 1650 * sq(t)]), c: 'var(--ac)' }], dots: T.map((t, i) => [t, 1650 * sq(t) + 36 * (this.hash(i, 5) - 0.5), '#52A8FF', 3]) }));
    const wr = this.wrote(c, 'itemp'), TX = [-30, -18, -6, 6, 20, 32, 44, 56], dOn = this.inv(c, 4000, this.req(c, 4000)), ld = t => (!B.fit || t >= 20 || !dOn ? 0 : -Math.min(15, dOn * (sq(t) - 1)));
    const t0 = this.etbl(c, 'LDIATA', { size: 'wide', title: 'LDIATA · % duty', note: B.fit && !wr ? 'Calculated' : this.inRev(c), corner: '°C', xs: TX, ys: [''], dp: 1, f: (r, k, t) => ld(t), ring: (r, k, t) => !wr && Math.abs(ld(t)) > 0.05 });
    const TA = [-25, -15, -5, 5, 20, 30, 40, 50], cur = (t, y) => (t < 20 ? -(20 - t) * 0.06 : (t - 20) * 0.04) * (y >= 2000 ? 1 : 0.5);
    const t1 = this.etbl(c, 'ILIMT', { size: 'wide', title: 'I-limit by outside air temperature · % duty', note: this.inRev(c), corner: 'rpm \\ °C', xs: TA, ys: RP, dp: 1, f: (r, k, t, y) => cur(t, y) });
    const NL = [1500, 2000, 2500, 3000, 3500, 4000, 4500, 5000, 5500, 6000, 6500, 7000], TM = [0, 20, 60, 75, 85, 100, 115], lid = ds ? 'LLIM' + ms : 'LLIM', hot = t => (t <= 60 ? 1 : t <= 75 ? 0.8 : t <= 85 ? 0.76 : t <= 100 ? 0.72 : 0.68);
    const t2 = this.etbl(c, lid, { size: ds ? null : 'wide', fit: true, title: (ds ? 'Load limit · map switch ' + ms : 'Load limit') + ' · %', note: this.inRev(c), corner: 'manifold °C \\ rpm', xs: NL, ys: TM, dp: 0, lo: 150, hi: Math.max(340, F.loadLim), f: (r, k, x, y) => F.loadLim * hot(y) * (y <= 60 ? 1 : (1 + 0.14 * Math.max(0, (2500 - x) / 1000)) * (1 - 0.07 * Math.max(0, (x - 5500) / 1500))) });
    S.blocks.push(t0); S.blocks.push(t1);
    // of the three tables only the load limit is kept per map switch, so the picker sits on it
    if (ds) S.blocks.push(this.pick('Map switch', [0, 1, 2, 3, 4, 5, 6, 7, 8, 9], ms, i => { c.ms = i; }, 'slot'));
    S.blocks.push(t2);
    // only a table that changed is written: LDIATA when the logs give it or it is typed, the other two when typed
    const a = (B.fit && this.ready(c, 'itemp')) || t0.edits > 0, a2 = t1.edits > 0, b = t2.edits > 0, n = (a ? 1 : 0) + (a2 ? 1 : 0) + (b ? (ds ? 2 * sl.length : 1) : 0);
    const label = [(a || !(a2 || b)) && 'LDIATA', a2 && 'I-limit by outside air', b && 'Load limit'].filter(Boolean).join(' · ');
    S.blocks.push(this.band(c, 'itemp', label, () => 'Write ' + n + (n === 1 ? ' map' : ' maps'), Object.assign({ changed: a || a2 || b, change: label, maps: label.split(' · '), ms: ds && b ? { all: 'All 10 map switches', only: true } : null, onWrite: () => this.edHold(c, ['LDIATA', 'ILIMT', lid]) }, B.fit || a2 || b || t0.edits > 0 ? {} : { idle: true })));
  }

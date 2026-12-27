  constructor(p) { super(p); this.state = { t: 0 }; this.db = this.boot(); }

  // ───────────── what each ECU family can do: the steps a car shows come from this ─────────────
  cap(c) {
    const t = c.tpl;
    if (t === 'me7') return { kin: 'me7', k: 'KRKTE', maf: true, map: true, ve: true, an: 'WDKUGDN', inv: true, hand: 'KFVPDKSD', boost: true, chain: true, intake: true, lam: true, sim: true, tm: true, fkkvs: true, cs: true, tt: true, ext: true, ped: true, khfm: true, kvb: true, zwwl: true, ldra: true, guide: 'documentation/me7-calibration-guide.md', off: [] };
    if (t === 'med9') return { kin: 'me7', k: 'KRKATE', maf: false, map: false, ve: true, an: 'WDKUGDN', inv: true, hand: 'KFVPDKLD', boost: true, chain: true, intake: false, sim: true, tm: false, fkkvs: true, cs: false, tt: true, guide: 'technical/med9/med9-tuning-workflow.md', off: ['MAF'] };
    if (t === 'mot') return { kin: 'me7', k: 'FGAT0', maf: true, map: false, ve: false, an: 'KFTLWS', inv: false, hand: null, boost: false, chain: false, intake: false, sim: false, tm: false, fkkvs: false, cs: false, tt: false, guide: 'technical/motronic/motronic-tuning-workflow.md', off: ['Torque & Timing', 'Boost Control'] };
    return { kin: 'med17', pfi: t !== 'v8', dn: t === 'dnwa', cmp: t === 'daza', sim: true, cs: false, guide: 'documentation/med17-calibration-guide.md', off: [] };
  }
  FAMS() { return ['ME7', 'MED17', 'MED9', 'Motronic']; }

  // ───────────── mocked data ─────────────
  mkCar(o) {
    const t = o.tpl, di = t === 'dnwa' ? 2065 : t === 'v8' ? 1627 : 1668, q = di * Math.sqrt(100 / 240), k = (x, afr, dens) => 1.2929 * 0.496 * 0.01 / (afr * (x * dens / 60000)), ten = v => Array.from({ length: 10 }, () => v);
    const eng = { me7: [2.671, 6, 349], med9: [1.984, 4, 780], mot: [1.781, 4, 210] }[t];
    const file = eng ? { disp: eng[0], cyl: eng[1], inj0: eng[2], krkteInj: eng[2], tvubInj: eng[2], maf: t === 'mot' ? 'Stock 62 mm' : 'Stock 73 mm', mapR: 2500, mapMax: 2500, bMax: 2000, axisTop: 191.25, khfm: 96, krkte: 1.2929 * (eng[0] / eng[1]) * 0.01 / (14.7 * (eng[2] * 0.755 / 60000)) }
      : { deadInj: 144.5, maxLoad: 400, axisTop: 400, pfiInj: 144.5, diInj: di, diBar: 240, sens: t === 'dnwa' ? { m: { fac: 660, ofs: -168, umx: 4.8, umn: 0.2 }, t: { fac: 880, ofs: 76, umx: 4.8, umn: 0.2 } } : { m: { fac: 0.75, ofs: -66, typ: 2 }, t: { fac: 0.75, ofs: -66, typ: 2 } }, boost: [2650, 2650, 2650, 2400, 2400, 1500, 2650, 2650, 2650, 2800], ceil: 2900, lamT: { Gasoline: ten(null), Ethanol: ten(null) }, loadLim: 320, cmp: 3.1, tqLim: 100, pedK: 0.96, monK: 1.05, mon: 1050, lamThr: 150, ax: { rk: 200, ign: 250, lam: 250, rpm: 6500 } };
    // ME7: the limiters, the idle targets, and what the file knows about the car it drives
    if (t === 'me7') Object.assign(file, { lim: { nmax: 6800, og: 6800, dnh: 200, nmaxf: 7200, vnmx: 20, itn: 655.35, tnm: 0, tmot: 143.25, hard: null }, idle: { NLLM: [1160, 1000, 900, 880, 800, 720], NFSM: [1100, 950, 850, 790, 720, 700] }, vmax: 230,
      tyre: '225/45 R17', aimvm: 4.13, nvq: [[240, 96], [99, 50], [51, 38.5], [41.5, 31.5], [33.5, 26.5], [28, 19.5]], asr: 'On', msr: true, lfb: false, kumsrl: 0.001047, kisrm: 0.1225 });
    // a binary that never had a base tune: the torque request is capped below the top of the inverse map, the torque monitor is set for stock torque, and component protection only applies once the exhaust is hot
    if (o.stockBin) Object.assign(file, { maxLoad: 240, axisTop: 240, boost: ten(2100), ceil: 2600, loadLim: 212, cmp: 2.86, tqLim: 82, pedK: 0.9, monK: 1.1, mon: 660, lamThr: 870 });
    const c = Object.assign({ rail: 'Revisions', step: {}, view: {}, wrote: {}, wgen: {}, round: {}, once: {}, logGen: 1, pick: {}, range: {}, ms: 2, sw: { fuel: { all: true, on: {} }, tune: { all: false, on: {} } }, bank: 'Gasoline', inp: {}, rpm: 4000, duty: null, tick: {}, rec: false, con: false, varsOn: {}, axOff: {}, axSel: null, kn: '1.25×', miss: {}, lack: {},
      seen: { load: t === 'dnwa' ? 362 : t === 'v8' ? 310 : 334, rpm: 6840 }, file,
      krk: { pfi: { Gasoline: ten(k(144.5, 14.7, 0.7135)), Ethanol: ten(k(144.5, 9, 0.789)) }, di: { Gasoline: ten(k(q, 14.7, 0.7135)), Ethanol: ten(k(q, 9, 0.789)) } } }, o);
    const d = c.revs.find(r => r.state === 'draft'); if (d) d.snap = this.snap(c);
    return c;
  }
  boot() {
    const rev = (n, ver, from, logs, o) => Object.assign({ n, ver, from, state: 'done', logs: logs || 0, duties: logs ? [50, 60, 70] : [], changes: [] }, o);
    const cars = {
      s4: this.mkCar({ id: 's4', cust: 'marco', name: '2001 Audi S4', tpl: 'me7', fam: 'ME7', ecu: 'ME7 (Bosch ME7.x)', def: '8D0907551M-20170411-16bit-kfzw.xdf', defs: ['8D0907551M-20170411-16bit-kfzw.xdf', '8D0907551M-20190711.xdf (8-bit KFZW)', '8D0907551M-20170411-5120.xdf'],
        revs: [rev(326, 'v3.2.3', 325, 5, { car: true, adapt: 2, duties: [50, 60, 70] }), rev(325, 'v3.2.2', 324, 9, { duties: [40, 50, 60] }), rev(324, 'v3.2.1', 323, 6, { duties: [60, 70] }), rev(323, 'v3.2.0', 322, 11, { duties: [50, 60, 70, 80], ecuBad: 3 }),
          rev(322, 'v3.1.4', 321, 8, { duties: [40, 50] }), rev(321, 'v3.1.3', 320, 7, { duties: [60, 70, 80] }), rev(320, 'v3.1.2', 319, 5, { duties: [40, 50, 60] }), rev(319, 'v3.1.1', 318, 9, { differs: true, duties: [50, 60] }), rev(318, 'v3.1.0', 317, 6, { duties: [70, 80] })] }),
      rs3: this.mkCar({ id: 'rs3', cust: 'marco', name: '2018 Audi RS3', tpl: 'daza', fam: 'MED17', ecu: 'MED17.1.62 · DAZA', def: '8S0907404E_0003.xdf', defs: ['8S0907404E_0003.a2l', '8S0907404E_0003.xdf', '8S0907404E_0003-stock.xdf'], rail: 'Boost', step: { Boost: 'Boost Control' },
        revs: [rev(5, 'v1.4', 4, 6, { car: true, run: 20, duties: [20], parts: [[10, [0, 2], 4], [70, [2], 2]] }), rev(4, 'v1.3', 3, 6, { run: 10, duties: [10] }), rev(3, 'v1.2', 2, 6, { run: 0, duties: [0] }), rev(2, 'v1.1', 1, 12, { duties: [], parts: [[10, [2], 8], [70, [3, 4, 5, 6], 4]] }), rev(1, 'v1.0', null, 0)] }),
      tt: this.mkCar({ id: 'tt', cust: 'marco', name: '2020 Audi TT RS', tpl: 'dnwa', fam: 'MED17', ecu: 'MED17.1.62 · DNWA', def: '8S0907404H_0002.xdf', defs: ['8S0907404H_0002.a2l', '8S0907404H_0002.xdf', '8S0907404H_0002-stock.xdf'], rail: 'Fueling', step: { Fueling: 'Fuel Trim' },
        revs: [rev(9, 'v1.8', 8, 12, { car: true, run: 50, duties: [50], parts: [[10, [2], 9], [70, [2, 4], 3]] })].concat([40, 30, 20, 10, 0].map((d, i) => rev(8 - i, 'v1.' + (7 - i), 7 - i, 6, { run: d, duties: [d] })), [rev(3, 'v1.2', 2, 5, { duties: [] }), rev(2, 'v1.1', 1, 4, { duties: [] }), rev(1, 'v1.0', null, 0)]) }),
      rs3o: this.mkCar({ id: 'rs3o', cust: 'dana', name: '2019 Audi RS3', tpl: 'daza', fam: 'MED17', ecu: 'MED17.1.62 · DAZA', def: '8S0907404G_0001-stock.xdf', defs: ['8S0907404G_0001-stock.xdf'], stockBin: true, seen: { load: 196, rpm: 6710 },
        revs: [rev(3, 'v1.2', 2, 7, { car: true, duties: [] }), rev(2, 'v1.1', 1, 5, { duties: [] }), rev(1, 'v1.0', null, 0)] }),
      ar: this.mkCar({ id: 'ar', cust: 'dana', name: '2002 Audi allroad', tpl: 'me7', fam: 'ME7', ecu: 'ME7 (Bosch ME7.x)', def: '4Z7907551R-0003.xdf', defs: ['4Z7907551R-0003.xdf'], csBad: true, miss: { 'Alpha-N': 'KFWDKMSN' }, lack: { wideband: true }, revs: [rev(2, 'v1.1', 1, 4, { car: true, duties: [50, 60] }), rev(1, 'v1.0', null, 0)] }),
      gti: this.mkCar({ id: 'gti', cust: 'you', name: '2007 VW GTI', tpl: 'med9', fam: 'MED9', ecu: 'MED9.1 · 2.0 TFSI', def: '1K0907115S.xdf', defs: ['1K0907115S.xdf', '1K0907115S.a2l'], revs: [rev(3, 'v1.2', 2, 7, { car: true, duties: [40, 50, 60] }), rev(2, 'v1.1', 1, 5, { duties: [50, 60] }), rev(1, 'v1.0', null, 0)] }),
      a3: this.mkCar({ id: 'a3', cust: 'you', name: '1999 Audi A3 1.8T', tpl: 'mot', fam: 'Motronic', ecu: 'Motronic 3.8.3', def: '06A906018CG.kp', defs: ['06A906018CG.kp', '06A906018CG.xdf'], revs: [rev(2, 'v1.1', 1, 6, { car: true, duties: [] }), rev(1, 'v1.0', null, 0)] }),
      uf: this.mkCar({ id: 'uf', cust: 'unfiled', name: '8D0907551M-0002.bin', tpl: 'me7', fam: 'ME7', ecu: 'ME7 (Bosch ME7.x)', def: '8D0907551M-0002.xdf', defs: ['8D0907551M-0002.xdf'], revs: [rev(1, 'v1.0', null, 0)] })
    };
    return { mode: 'customers', cust: 'marco', carId: 's4', dlg: null, seq: 0,
      customers: [{ id: 'marco', name: 'Marco Ruiz', initials: 'MR', last: 'Today' }, { id: 'dana', name: 'Dana Whitfield', initials: 'DW', last: '3 weeks ago' }, { id: 'you', name: 'You', initials: 'YO', last: 'Last week' }, { id: 'unfiled', name: 'Unfiled', initials: '··', last: 'Yesterday' }],
      cars, order: ['s4', 'rs3', 'tt', 'rs3o', 'ar', 'gti', 'a3', 'uf'] };
  }

  // ───────────── small helpers ─────────────
  R(n) { return 'R' + n; }
  draftOf(c) { return c.revs.find(r => r.state === 'draft') || null; }
  maxN(c) { return Math.max.apply(null, c.revs.map(r => r.n)); }
  nf(c) { return c.revs.find(r => r.state === 'done'); }
  carRev(c) { return c.revs.find(r => r.car) || null; }
  base(c) { return this.draftOf(c) || this.nf(c); }
  target(c) { const d = this.draftOf(c); return this.R(d ? d.n : this.maxN(c) + 1); }
  logTarget(c) { const nf = this.nf(c), cr = this.carRev(c); return !cr ? nf : (nf.n > cr.n && !nf.logs ? nf : cr); }
  inRev(c) { return 'In ' + this.R(this.base(c).n); }
  isM(c) { return c.fam === 'MED17'; }
  binName(c, r) { return c.name.replace(/[^A-Za-z0-9]+/g, '-') + '-' + this.R(r.n) + '.bin'; }
  hash(a, b, s) { const x = Math.sin((a + 1) * 12.9898 + (b + 1) * 78.233 + (s || 0) * 37.719) * 43758.5453; return x - Math.floor(x); }
  fx(v, n) { return v.toFixed(n == null ? 1 : n); }
  num(v) { return Math.round(v).toLocaleString('en-US'); }
  box(kind) { return kind === 'wider' ? 'flex:1 1 max(calc(50% - var(--gap) / 2),min(100%,calc((1500px - 100%) * 9999)));min-width:0;max-width:max(calc(50% - var(--gap) / 2),min(100%,calc((1500px - 100%) * 9999)));padding:20px 24px' : kind === 'wide' ? 'flex:1 1 max(calc(50% - var(--gap) / 2),min(100%,calc((1040px - 100%) * 9999)));min-width:0;max-width:max(calc(50% - var(--gap) / 2),min(100%,calc((1040px - 100%) * 9999)));padding:20px 24px' : kind === 'pair' ? 'flex:1 1 calc(50% - var(--gap) / 2);min-width:min(420px,100%);padding:20px 24px' : kind === 'cap' ? 'flex:0 1 640px;min-width:0;padding:20px 24px' : kind === 'half' ? 'flex:1 1 420px;min-width:0;padding:20px 24px' : kind === 'third' ? 'flex:1 1 300px;min-width:0;padding:20px 22px' : kind === 'bare' ? 'flex:1 1 100%;min-width:0' : 'flex:1 1 100%;min-width:0;padding:20px 24px'; }
  btn(label, go, o) { o = o || {}; return { label, go, t: o.t || label, cls: 'bt ' + (o.size || 's') + (o.p ? ' p' : '') }; }
  lnk(label, go, t) { return { label, go, t: t || label }; }

  // every block carries every list the template loops over
  B(kind, o) {
    const base = { isHead: false, isBar: false, isKpis: false, isChips: false, ctl: [], kpis: [], chips: [], isTop: false, isFields: false, isTable: false, isETable: false, isChart: false, noteSt: 'font-size:12px;color:#8C85A0', hst: 'display:flex;align-items:center;gap:12px;padding-bottom:10px', isBand: false, isRows: false, isChain: false, isCards: false, isEmpty: false,
      box: this.box(o && o.size), actions: [], rows: [], links: [], pills: [], xs: [], legend: [], grid: [], series: [], pts: [], labels: [], vals: [], ticks: [], banks: [], extra: [], nodes: [], cards: [], head: [], alerts: [], axes: [], areas: [], btns: [] };
    base['is' + kind] = true;
    return Object.assign(base, o);
  }

  // ───────────── state changes ─────────────
  act(fn) { return (e) => { fn(this.db, e); this.setState({ t: this.state.t + 1 }); }; }
  go(c, rail, step, view, reset) { return this.act(db => { db.mode = 'car'; db.carId = c.id; db.cust = c.cust; c.rail = rail; if (step) c.step[rail] = step; const key = rail + '/' + (step || ''); if (view) c.view[key] = view; else if (reset) delete c.view[key]; }); }
  snap(c) { return JSON.stringify({ file: c.file, krk: c.krk, wrote: c.wrote, wgen: c.wgen, round: c.round, once: c.once }); }
  doCreate(c, from) { const f = from || this.nf(c), top = c.revs[0], v = top.ver.split('.'); v[v.length - 1] = String((+v[v.length - 1] || 0) + 1); c.revs.unshift({ n: this.maxN(c) + 1, ver: v.join('.'), from: f.n, state: 'draft', logs: 0, duties: [], changes: [], snap: this.snap(c) }); c.duty = null; }
  ensureDraft(c) { if (!this.draftOf(c)) this.doCreate(c); return this.draftOf(c); }
  doFinish(c) { const d = this.draftOf(c); if (d) { d.state = 'done'; d.cs = this.cap(c).cs ? (c.csBad ? 'bad' : 'ok') : ''; delete d.snap; } }
  // a BIN whose checksums MxT cannot update is finished only after saying so
  finishGo(c) { return this.act(db => { if (c.csBad && this.cap(c).cs) db.dlg = { kind: 'finish' }; else this.doFinish(c); }); }
  doDiscard(c) { const d = this.draftOf(c); if (!d) return; Object.assign(c, JSON.parse(d.snap)); c.revs = c.revs.filter(r => r !== d); c.duty = null; }
  // logs land on the newest finished revision, which is then the one on the car
  doImport(c, rev, n) { const r = rev || this.logTarget(c); if (!r) return;
    const add = n || 3;
    if (r.run != null && !r.logs) { r.logs = 6; r.duties = [r.run]; }
    else if (r.osc && !r.logs) { r.logs = 2; r.duties = []; c.logGen++; }
    else { r.logs += add; if (r.parts) r.parts[0][2] += add; if (!r.duties.length && r.run == null && !r.osc && this.cap(c).boost !== false) r.duties = [50, 60, 70]; c.logGen++; }
    if (this.isM(c) && !r.parts) r.parts = [[10, [c.ms], r.logs]];
    c.revs.forEach(x => { x.car = x === r; }); }

  // a log-driven result is ready until written, and once more when newer logs arrive
  ready(c, id) { if (c.wrote[id] == null) return true; if (c.once[id]) return false; return c.logGen > c.wgen[id] && (c.round[id] || 0) < 2; }
  wrote(c, id) { return !this.ready(c, id); }

  // ───────────── logs: which revisions a page reads ─────────────
  msLabel(a) { if (!a.length) return 'no map switch'; const run = a.length > 2 && a.every((x, i) => !i || x === a[i - 1] + 1); return (a.length === 1 ? 'map switch ' : 'map switches ') + (run ? a[0] + '–' + a[a.length - 1] : a.join(', ')); }
  // the day each log of a revision was recorded, yyyy-mm-dd, as the Plotter dates them
  logDays(c, r) { const top = Math.max.apply(null, c.revs.map(x => x.n)), age = Math.max(0, top - r.n), half = r.logs > 4 ? Math.ceil(r.logs / 2) : r.logs;
    return Array.from({ length: r.logs }, (_, i) => new Date(Date.UTC(2026, 11, 22 - age * 9 + (i >= half ? 1 : 0))).toISOString().slice(0, 10)); }
  dayFmt(iso) { const d = new Date(iso + 'T00:00:00Z'); return ['Jan', 'Feb', 'Mar', 'Apr', 'May', 'Jun', 'Jul', 'Aug', 'Sep', 'Oct', 'Nov', 'Dec'][d.getUTCMonth()] + ' ' + d.getUTCDate(); }
  daysFmt(a, b) { return a === b ? this.dayFmt(a) : this.dayFmt(a) + ' – ' + (a.slice(0, 7) === b.slice(0, 7) ? +b.slice(8) : this.dayFmt(b)); }
  // pooled pages read every log recorded in a date range: by default from the car's oldest log to its newest
  rangeOf(c, scope) {
    if (scope !== 'all') return null;
    const all = [].concat.apply([], c.revs.filter(r => r.logs).map(r => this.logDays(c, r))).sort(); if (!all.length) return null;
    const min = all[0], max = all[all.length - 1], p = c.range[scope] || {}, lo = p.lo && p.lo > min ? p.lo : min, hi = p.hi && p.hi < max ? p.hi : max;
    return { min, max, lo, hi, narrowed: lo !== min || hi !== max };
  }
  units(c, scope) {
    const cr = this.carRev(c), out = [];
    c.revs.forEach(r => {
      if (!r.logs) return;
      const onCar = !!(cr && cr.n === r.n);
      // a DS1 log is read row by row: each group is one ethanol content and the map switches it ran on
      if (scope === 'trim' && r.parts && this.ds1(c)) { r.parts.forEach(p => out.push({ key: r.n + ':' + p[0] + ':' + p[1].join(''), r, n: p[2], label: 'E' + p[0] + ' · ' + this.msLabel(p[1]), fuel: p[0] >= 50 ? 'Ethanol' : 'Gasoline', eth: p[0], ms: p[1], def: onCar, flag: '' })); return; }
      // the first drive after a fueling change still carries the old learned trims
      // logs recorded with a logger definition of the other platform read their pressures half or double: they are kept apart and left out
      const bad = Math.min(r.ecuBad || 0, r.logs - 1), good = r.logs - bad, wrong = () => { if (bad) out.push({ key: r.n + ':e', r, n: bad, label: '5120 .ecu', def: false, flag: 'Pressures double', quiet: !(scope === 'all' || onCar) }); };
      if (scope === 'car' && r.adapt && good > r.adapt) { out.push({ key: String(r.n), r, n: good - r.adapt, label: r.ver, def: onCar, flag: '' }); out.push({ key: r.n + ':a', r, n: r.adapt, label: r.ver + ' · first drive', def: false, flag: 'Still adapting' }); wrong(); return; }
      const def = scope === 'all' ? !r.differs : onCar;
      out.push({ key: String(r.n), r, n: good, label: r.ver, def, flag: r.differs && scope === 'all' ? 'Boost differs' : '' }); wrong();
    });
    const pk = c.pick[scope] || {}, rg = this.rangeOf(c, scope);
    const kept = !rg ? out : out.filter(u => { const d = this.logDays(c, u.r).filter(x => x >= rg.lo && x <= rg.hi); if (!d.length) return false; u.n = Math.max(1, Math.round(u.n * d.length / u.r.logs)); u.days = this.daysFmt(d[0], d[d.length - 1]); return true; });
    kept.forEach(u => { u.on = pk[u.key] == null ? u.def : pk[u.key]; });
    return kept;
  }
  fuels(c) { const by = {}; this.units(c, 'trim').forEach(u => { if (u.on && u.fuel) by[u.fuel] = (by[u.fuel] || 0) + u.n; }); const fs = Object.keys(by).sort((x, y) => by[y] - by[x]); return { by, ref: fs[0] || null, other: fs[1] || null }; }
  msIn(c, scope) { const s = {}; this.units(c, scope).forEach(u => { if (u.on && u.ms) u.ms.forEach(x => { s[x] = (s[x] || 0) + u.n; }); }); return s; }
  // the map switches a write goes to: the ones the logs ran on, unless picked otherwise
  // PFI share and fuel trim depend on the injectors, the pump and the fuel, not on the map selected: they go to all ten unless narrowed.
  // Ignition and boost are the map switch's own, and go to the ones in the logs.
  slots(c, scope, g) {
    const W = c.sw[g || 'tune'], ten = [0, 1, 2, 3, 4, 5, 6, 7, 8, 9]; if (W.all) return ten;
    const inLogs = scope ? Object.keys(this.msIn(c, scope)).map(Number) : [], def = inLogs.length ? inLogs : [c.ms], out = ten.filter(i => W.on[i] == null ? def.includes(i) : W.on[i]);
    return out.length ? out : def;
  }
  // a write counts as a new one only when the user changes where it goes, not when the logs do
  msKey(c, g) { const W = c.sw[g || 'tune']; return W.all ? 'all' : Object.keys(W.on).filter(k => W.on[k]).join(''); }
  logsOf(c, scope) { const us = this.units(c, scope), on = us.filter(u => u.on); return { us, on, n: on.reduce((a, u) => a + u.n, 0), revs: Array.from(new Set(on.map(u => u.r.n))) }; }
  top(c, scope, pills, key, o) {
    o = o || {};
    const L = this.logsOf(c, scope);
    const rg = this.rangeOf(c, scope);
    let logs = L.n ? (rg ? L.n + ' logs · ' + this.daysFmt(rg.lo, rg.hi) : L.revs.length === 1 ? L.n + ' logs from ' + this.R(L.revs[0]) : L.n + ' logs · ' + L.revs.length + ' revisions') : 'No logs';
    if (o.rows && L.n) logs += ' · ' + this.num(L.n * 99.4) + ' WOT rows';
    if (o.facts && L.n) logs += ' · ' + o.facts(L);
    const out = L.us.filter(u => !u.on && !u.quiet && (u.flag || (u.fuel && u.r.car))), say = u => (u.flag === 'Still adapting' ? u.n + ' still adapting' : /^Pressures/.test(u.flag) ? u.n + ' on the wrong .ecu' : u.fuel ? u.n + ' on ' + u.fuel.toLowerCase() + ' left out' : this.R(u.r.n) + ' left out'), warn = out.slice(0, 2).map(say).join(' · ');
    const cur = c.view[key] || (pills && pills.length ? pills.find(p => p !== '|').split('=')[0] : null);
    const ps = (pills || []).filter(p => p !== '|').map(p => { const raw = pills.indexOf(p), full = p, name = full.split('=')[0], shown = full.split('=')[1] || name; return { label: shown, t: 'view:' + name, sep: raw > 0 && pills[raw - 1] === '|', on: String(cur === name), cls: 'sb' + (cur === name ? ' a' : ''), go: this.act(() => { c.view[key] = name; }) }; });
    return this.B('Top', { hasPills: ps.length > 0, pills: ps, aria: o.aria || 'View', hasLabel: !!o.label, label: o.label || '', hasChip: !o.noLogs, chip: logs, openLogs: this.act(db => { db.dlg = { kind: 'logs', scope }; }), logs: '', hasWarn: !!warn && !o.noLogs, warn, links: [] });
  }
  viewOf(c, key, first) { return c.view[key] || first; }
  // a row of round pills that sets one value
  pick(label, opts, cur, set, t) { return this.B('Top', { hasPills: true, aria: label, hasLabel: true, label, hasChip: false, logs: '', hasWarn: false, links: [], pills: opts.map(b => ({ label: String(b), t: (t || 'opt') + ':' + b, sep: false, on: String(cur === b), cls: 'sb' + (cur === b ? ' a' : ''), go: this.act(() => set(b)) })) }); }

  // ───────────── tables and charts ─────────────
  heat(t, kind) { const a = Math.max(0, Math.min(1, t)); return kind === 'count' ? 'background:rgba(var(--acr),' + (a ? 0.12 + a * 0.5 : 0.04).toFixed(2) + ')' : 'background:rgba(var(--acr),' + (0.05 + a * 0.5).toFixed(2) + ')'; }
  tbl(o) {
    if (o.ed) return this.etbl(o.c, o.ed, o);
    const ys = o.ys, xs = o.xs, f = o.f, dp = o.dp == null ? 1 : o.dp;
    let lo = Infinity, hi = -Infinity; const v = ys.map((y, r) => xs.map((x, k) => { const z = f(r, k, x, y); if (z != null) { lo = Math.min(lo, z); hi = Math.max(hi, z); } return z; }));
    if (o.lo != null) lo = o.lo; if (o.hi != null) hi = o.hi; const span = hi - lo || 1;
    const rows = ys.map((y, r) => ({ h: o.yf ? o.yf(y) : y, plain: !o.pickRow, pick: !!o.pickRow, t: 'row:' + y, cls: 'rh' + (o.sel === y ? ' a' : ''), go: o.pickRow ? o.pickRow(y) : null,
      cells: xs.map((x, k) => { const z = v[r][k]; let st, t;
        if (z == null) { st = 'color:#6B6580;background:rgba(255,255,255,.03)'; t = '·'; }
        else if (o.signed) { const a = Math.min(1, Math.abs(z) / (o.max || Math.max(Math.abs(lo), Math.abs(hi)) || 1)); st = Math.abs(z) < (o.eps || 0.05) ? 'color:#6B6580' : 'background:rgba(' + (z < 0 ? '82,168,255' : 'var(--amr)') + ',' + (0.14 + a * 0.36).toFixed(2) + ')'; t = Math.abs(z) < (o.eps || 0.05) ? '·' : (z > 0 ? '+' : '−') + Math.abs(z).toFixed(dp); }
        else { st = this.heat((z - lo) / span, o.kind); t = o.fmt ? o.fmt(z) : z.toFixed(dp); if (o.kind === 'count' && !z) { t = ''; } }
        if (o.ring && o.ring(r, k, x, y)) st += ';box-shadow:inset 0 0 0 1.5px rgba(var(--amr),.85)';
        if (o.mark && o.mark(r, k, x, y)) st += ';outline:1px dashed rgba(247,243,255,.6);outline-offset:-3px';
        return { t, st }; }) }));
    return this.B('Table', { title: o.title || '', note: o.note || '', corner: o.corner || '', size: o.size, actions: o.actions || [], tcls: 'mp' + (o.kind === 'count' ? ' nar' : '') + (o.size === 'wide' && o.kind !== 'count' && xs.length >= 8 ? ' fit' : ''),
      xs: xs.map(x => ({ t: o.xf ? o.xf(x) : x, st: o.ringX != null && o.ringX === x ? 'color:#F7F3FF;box-shadow:inset 0 0 0 1.5px var(--am);border-radius:4px' : '' })), rows });
  }
  chart(o) {
    const W = o.w || (o.size === 'half' || o.size === 'pair' || o.size === 'cap' ? 540 : o.size === 'third' ? 420 : 1040), H = o.h || (o.size ? 270 : 300), L = 46, Rr = 16, T = 14, Bm = 30, x0 = o.x[0], x1 = o.x[1], y0 = o.y[0], y1 = o.y[1];
    const X = v => L + (v - x0) / (x1 - x0) * (W - L - Rr), Y = v => T + (1 - (v - y0) / (y1 - y0)) * (H - T - Bm), n1 = v => v.toFixed(1);
    const grid = (o.yt || []).map(v => ({ d: 'M' + L + ' ' + n1(Y(v)) + ' H' + (W - Rr) })), labels = [], pts = [], series = [];
    (o.yt || []).forEach(v => labels.push({ x: L - 8, y: n1(Y(v) + 4), a: 'end', t: o.yf ? o.yf(v) : v }));
    (o.xt || []).forEach(v => labels.push({ x: n1(X(v)), y: H - 10, a: 'middle', t: o.xf ? o.xf(v) : v }));
    if (o.xl) labels.push({ x: W - Rr, y: H - 34, a: 'end', t: o.xl });
    (o.series || []).forEach(s => { if (!s.pts.length) return; series.push({ d: s.pts.map((p, i) => (i ? 'L' : 'M') + n1(X(p[0])) + ' ' + n1(Y(p[1]))).join(' '), c: s.c, w: s.w || 2, dash: s.dash || '' });
      if (s.dots) s.pts.forEach((p, i) => { const hollow = s.hollowLast && i === s.pts.length - 1; pts.push({ x: n1(X(p[0])), y: n1(Y(p[1])), r: 4.5, f: hollow ? '#0E0B18' : s.c, s: s.c }); }); });
    (o.dots || []).forEach(p => pts.push({ x: n1(X(p[0])), y: n1(Y(p[1])), r: p[3] || 4.5, f: p[4] ? '#0E0B18' : p[2], s: p[2] }));
    // filled shapes under the lines: the stretch of the x axis the logs do not cover, and the band around a predicted line
    const areas = [], yc = v => Math.max(y0, Math.min(y1, v)), bx = 'display:inline-block;width:22px;height:10px;border-radius:2px;background:';
    if (o.beyond != null && o.beyond < x1) { const xa = n1(X(Math.max(x0, o.beyond))); areas.push({ d: 'M' + xa + ' ' + T + ' H' + (W - Rr) + ' V' + (H - Bm) + ' H' + xa + ' Z', f: 'rgba(255,255,255,.055)', s: 'none', dash: '' });
      if (o.beyond > x0) areas.push({ d: 'M' + xa + ' ' + T + ' V' + (H - Bm), f: 'none', s: 'rgba(255,255,255,.32)', dash: '3 4' }); }
    (o.bands || []).forEach(b => areas.push({ d: b.hi.map((p, i) => (i ? 'L' : 'M') + n1(X(p[0])) + ' ' + n1(Y(yc(p[1])))).join(' ') + ' ' + b.lo.slice().reverse().map(p => 'L' + n1(X(p[0])) + ' ' + n1(Y(yc(p[1])))).join(' ') + ' Z', f: b.c, s: 'none', dash: '' }));
    return this.B('Chart', { title: o.title || '', sub: o.yl || '', size: o.size, vb: '0 0 ' + W + ' ' + H, aria: o.aria || o.title || 'Chart', grid, series, pts, labels, areas,
      legend: (o.legend || []).map(g => Object.assign({ hasIn: false }, g[5] ? Object.assign({ hasIn: true }, g[5]) : null, { label: g[0], tip: g[4] || '', sw: g[3] === 'band' ? bx + 'linear-gradient(to bottom,transparent 4px,' + g[1] + ' 4px,' + g[1] + ' 6px,transparent 6px),rgba(249,185,37,.3)' : g[3] === 'zone' ? bx + 'rgba(255,255,255,.09);border-left:1px dashed rgba(255,255,255,.55)' : 'display:inline-block;width:22px;height:0;border-top:2px ' + (g[2] ? 'dashed' : 'solid') + ' ' + g[1] })) });
  }

  // ───────────── the write band: its button is always the next thing to do ─────────────
  band(c, id, label, cta, o) {
    o = o || {};
    const d = this.draftOf(c), inDraft = !!d && c.wrote[id] === d.n;
    const st = o.custom ? 'ready' : o.idle ? 'none' : ('changed' in o ? (o.changed ? 'ready' : inDraft ? 'done' : 'none') : (this.ready(c, id) ? 'ready' : inDraft ? 'done' : 'none'));
    const b = { label, size: 'bare', status: st, ticks: (o.ticks || []).map(t => Object.assign({ off: false }, t, { lst: 'display:inline-flex;align-items:center;gap:10px;font-size:14px;cursor:' + (t.off ? 'default;opacity:.55' : 'pointer') })), extra: o.extra || [], hasNote: !!o.note, note: o.note || '', noteDot: 'background:' + (o.noteColor || 'var(--am)'), hasStep: false, hasPick: false, hasPickBtn: false, hasBank: false, bankAria: '', hasCta: false,
      vals: (o.vals || []).filter(Boolean).map(v => { const same = st !== 'ready' || v.was === v.now; return { k: v.k, was: v.was, now: v.now, unit: v.unit, same, diff: !same }; }) };
    if (o.ms) { const W = c.sw[o.ms.g || 'tune'], sl = this.slots(c, o.ms.scope, o.ms.g), lab = this.msLabel(sl); Object.assign(b, { hasPick: true, hasPickBtn: !o.ms.only, pickLabel: lab.charAt(0).toUpperCase() + lab.slice(1), all: W.all, allLabel: o.ms.all, pick: this.act(db => { db.dlg = { kind: 'ms', scope: o.ms.scope, g: o.ms.g }; }), toggleAll: this.act(() => { W.all = !W.all; }) }); }
    if (o.seg) { b.hasBank = true; b.bankAria = o.seg.aria; b.banks = o.seg.opts.map(k => ({ label: k, t: 'seg:' + k, on: String(o.seg.cur === k), cls: '', st: 'width:auto;padding:0 14px;font-size:11px;letter-spacing:1px' + (o.seg.cur === k ? ';background:rgba(var(--acr),.18);color:#F7F3FF' : ''), go: this.act(() => o.seg.set(k)) })); }
    if (o.step && st === 'ready' && !o.custom) Object.assign(b, o.step, { hasStep: true });
    if (this._scanning) return this.B('Band', b);
    if (o.custom) Object.assign(b, { hasCta: true, ctaCls: 'bt p', off: false }, o.custom);
    else {
      const wcta = (typeof cta === 'function' ? cta() : cta) + ' to ' + this.target(c), write = this.act(() => {
        const dr = this.ensureDraft(c), lab = o.change || label; c.wrote[id] = dr.n; c.wgen[id] = c.logGen; c.round[id] = (c.round[id] || 0) + 1; if (o.once) c.once[id] = true;
        if (o.maps) (dr.chg = dr.chg || {})[lab] = o.maps;
        if (o.onWrite) o.onWrite(dr); if (!o.noChange && !dr.changes.includes(lab)) dr.changes.push(lab); });
      if (st === 'ready') Object.assign(b, { hasCta: true, cta: wcta, ctaCls: 'bt p', off: false, write });
      else { const nx = this.nextAction(c, this._at);
        // a table that is always there to write keeps its button and nothing else
        if (o.always) Object.assign(b, { hasCta: true, cta: wcta, ctaCls: 'bt', off: !!o.bad, write: o.bad ? this.act(() => {}) : write });
        else if (nx && nx.p) Object.assign(b, { hasCta: true, cta: nx.label, ctaCls: 'bt p', off: false, write: nx.go }); }
    }
    return this.B('Band', b);
  }

  // the calibration steps in the order they are done, and where each one stands
  flow(c) {
    const s = (rail, step, view, o) => Object.assign({ rail, step: step || null, view: view || null, name: view || step || rail, key: rail + '/' + (step || '') + '/' + (view || '') }, o), K = this.cap(c);
    const L = K.kin === 'med17'
      ? [s('Fueling', 'Injectors', 'Direct Injector'), K.pfi && s('Fueling', 'Injectors', 'Port Injector'), K.pfi && s('Fueling', 'Injectors', 'Dead Time'), K.pfi && s('Fueling', 'PFI Share'), s('Fueling', 'Fuel Trim'), s('Fueling', 'Lambda Target', null, { quiet: true }), s('Air Model', 'Pressure Sensors'),
        s('Torque & Timing'), s('Torque & Timing', null, 'Pedal', { quiet: true }), s('Torque & Timing', null, 'Knock'), s('Boost', 'Boost Request'), s('Boost', 'Boost Control', 'Linearization', { name: 'Boost Control' }), s('Boost', 'Boost Control', 'PID gains'), s('Boost', 'Intake Temp', null, { quiet: true })]
      : [s('Fueling', 'Injectors', K.k), K.k === 'FGAT0' && s('Fueling', 'Injectors', 'KHFM'), s('Fueling', 'Injectors', 'TVUB'), s('Fueling', 'Injectors', 'TEMIN'), K.fkkvs && s('Fueling', 'Injectors', 'FKKVS', { quiet: true }), K.maf && s('Fueling', 'MAF'), K.lam && s('Fueling', 'Lambda Target', null, { quiet: true }), K.map && s('Air Model', 'MAP Sensor'), K.ve && s('Air Model', 'VE Model'), s('Air Model', 'Alpha-N', null, { quiet: !((c.veGen || 0) > (c.anVe || 0)) }),
        K.tt && s('Torque & Timing'), K.ped && s('Torque & Timing', null, 'Pedal', { quiet: true }), K.tt && s('Torque & Timing', null, 'Knock'), K.boost && s('Boost', 'Boost Request'), K.hand && s('Boost', 'Throttle Handoff'), K.boost && s('Boost', 'Boost Control', 'Linearization', { name: 'Boost Control' }), K.boost && s('Boost', 'Boost Control', 'PID gains'), K.ldra && s('Boost', 'Boost Control', 'Faults', { quiet: true }), K.intake && s('Boost', 'Intake Temp', null, { quiet: true })]
        .concat(K.ext ? [s('Air Model', 'Displacement', null, { quiet: true }), s('Engine Speed', 'Rev Limit', null, { quiet: true }), s('Engine Speed', 'Idle', null, { quiet: true }), s('Drivetrain', 'Speed Limit', null, { quiet: true }), s('Drivetrain', this.wheelsTab(c), null, { quiet: true }), s('Drivetrain', 'Traction', null, { quiet: true })] : []);
    return L.filter(Boolean).filter(x => !c.miss[x.step || x.rail]);
  }
  // which stop of the flow the open page is
  atOf(c, step, key) { const list = this.flow(c).filter(s => s.rail === c.rail && (s.step || null) === (step || null)); if (!list.length) return null; const v = c.view[key]; return (list.find(s => s.view === v) || list[0]).key; }
  page(c, S, step, key) { if (this.cap(c).kin === 'med17') this.pgMed17(c, S, step, key); else this.pgMe7(c, S, step, key); }
  scan(c) {
    this._scans = this._scans || {};
    if (this._scans[c.id]) return this._scans[c.id];
    if (this._scanning) return [];
    const keep = { rail: c.rail, step: Object.assign({}, c.step), view: Object.assign({}, c.view) }, list = this.flow(c);
    this._scanning = true;
    try {
      list.forEach(s => { c.rail = s.rail; if (s.step) c.step[s.rail] = s.step; const key = s.rail + '/' + (s.step || ''); c.view = Object.assign({}, keep.view); if (s.view) c.view[key] = s.view; else delete c.view[key];
        const S = { blocks: [] }; this.page(c, S, s.step, key);
        const b = S.blocks.find(x => x.isBand); s.st = b ? b.status : 'none'; });
    } finally { this._scanning = false; c.rail = keep.rail; c.step = keep.step; c.view = keep.view; }
    this._scans[c.id] = list; return list;
  }
  dotOf(list) { return list.some(s => s.st === 'ready' && !s.quiet) ? 'background:var(--am)' : list.some(s => s.st === 'done') ? 'background:#B8F516' : ''; }
  nextAction(c, at) {
    const list = this.scan(c), i = list.findIndex(s => s.key === at);
    for (let k = 1; k <= list.length; k++) { const s = list[(i + k + list.length) % list.length]; if (s.st === 'ready' && !s.quiet && s.key !== at) return { label: 'Next · ' + s.name, go: this.go(c, s.rail, s.step, s.view, true), p: false }; }
    const d = this.draftOf(c), nf = this.nf(c);
    if (d && d.changes.length) return { label: 'Finish ' + this.R(d.n), go: this.finishGo(c), p: true };
    if (!d && nf && !nf.logs) return { label: 'Import logs into ' + this.R(nf.n) + '…', go: this.act(() => this.doImport(c)), p: true };
    return null;
  }
  carState(c) { const d = this.draftOf(c), nf = this.nf(c), n = this.scan(c).filter(s => s.st === 'ready' && !s.quiet).length;
    if (!d && nf && !nf.logs) return 'Waiting for logs · ' + this.R(nf.n);
    if (d && d.run != null) return this.R(d.n) + ' · ' + d.run + ' % run to finish';
    if (d && d.osc) return this.R(d.n) + ' · oscillation run to finish';
    if (n) return n + ' to write';
    if (d && d.changes.length) return this.R(d.n) + ' · ' + d.changes.length + (d.changes.length === 1 ? ' change' : ' changes') + ' to finish';
    return 'Up to date'; }

  // pages that read logs show one thing while there are none
  noLogs(c, scope) {
    const L = this.logsOf(c, scope); if (L.n) return null;
    const rg = this.rangeOf(c, scope);
    if (L.us.length || (rg && rg.narrowed)) return this.B('Empty', { title: L.us.length ? 'No logs selected' : 'No logs in ' + this.daysFmt(rg.lo, rg.hi), hasText: false, actions: [this.btn('Choose logs', this.act(db => { db.dlg = { kind: 'logs', scope }; }), { p: true, t: 'chooselogs' })] });
    const t = this.logTarget(c);
    return this.B('Empty', { title: 'No logs yet', hasText: false, actions: [this.btn('Import logs into ' + this.R(t.n) + '…', this.act(() => this.doImport(c)), { p: true, t: 'import' }), this.btn('Open Logger', this.go(c, 'Logger'), { t: 'tologger' })] });
  }
  // and one thing when the logs lack a channel the step reads
  lacks(c, what, name) { if (!c.lack[what]) return null; return this.B('Empty', { title: 'No ' + name + ' in these logs', hasText: false, actions: [this.btn('Open Logger', this.go(c, 'Logger', 'Variables'), { p: true, t: 'tologger2' })] }); }

  // ───────────── the frame around every screen ─────────────
  renderVals() {
    if (this._mv && this._last && this._last.plot.show) { this._mv = false; return (this._last = Object.assign({}, this._last, { plot: this.plVM(this.db.cars[this.db.carId]) })); }
    this._mv = false; this._scans = {};
    const db = this.db, P = this.props, c = db.cars[db.carId];
    { const rail = c && c.rail, step = c && c.step[rail], nav = [db.mode, db.carId, rail, step, c && c.view[rail + '/' + (step || '')]].join('|');
      if (this._nav && this._nav !== nav) { try { requestAnimationFrame(() => window.scrollTo(0, 0)); } catch (e) {} }
      this._nav = nav; }
    const hex = (h, fb) => { const m = /^#?([0-9a-f]{6})$/i.exec(String(h || '')); const s = m ? m[1] : fb; return [0, 2, 4].map(i => parseInt(s.slice(i, i + 2), 16)).join(','); };
    const ac = P.accent || '#A98BFF', am = P.action || '#F9B925';
    const rootSt = 'min-height:100vh;display:flex;flex-wrap:wrap;align-items:stretch;color:#F7F3FF;font-family:\'Schibsted Grotesk\',system-ui,sans-serif;--ac:' + ac + ';--acr:' + hex(ac, 'A98BFF') + ';--am:' + am + ';--amr:' + hex(am, 'F9B925');
    const rootCls = 'scr' + ((P.buttons || 'Outlined') === 'Filled' ? ' fill' : '') + ((P.density || 'Comfortable') === 'Compact' ? ' cmp' : '');
    let S;
    if (db.mode === 'customers') S = this.scCustomers();
    else if (db.mode === 'cars') S = this.scCars();
    else S = this.scCar(c);
    const cu = db.customers.find(x => x.id === db.cust);
    const mine = db.order.map(id => db.cars[id]).filter(x => x.cust === db.cust);
    const groups = this.FAMS().map(f => ({ label: f, cars: mine.filter(x => x.fam === f).map(x => {
      const open = db.mode === 'car' && x.id === db.carId, sc = open ? this.scan(x) : [];
      return { name: x.name, t: 'car:' + x.id, isOpen: open, cls: 'nv c' + (open ? ' o' : ''), go: this.act(d => { d.mode = 'car'; d.carId = x.id; }),
        items: this.railItems(x).map(it => { const dot = this.dotOf(sc.filter(s => s.rail === it)); return { label: it, t: 'rail:' + it, cur: x.rail === it ? 'page' : undefined, cls: 'nv' + (x.rail === it ? ' a' : ''), hasDot: !!dot, dotSt: dot, go: this.act(() => { x.rail = it; }) }; }) }; }) })).filter(g => g.cars.length);
    const rail = { show: db.mode !== 'customers', initials: cu.initials, customer: cu.name, groups, allCls: 'nv c' + (db.mode === 'cars' ? ' a' : ''),
      goCustomers: this.act(d => { d.mode = 'customers'; }), goCars: this.act(d => { d.mode = 'cars'; }), newCar: this.act(d => { d.dlg = { kind: 'newcar', name: '', bin: -1 }; }),
      hasGuide: !!S.guide, guide: S.guide || '', guideHref: 'https://github.com/TracqiTechnology/MxT/blob/master/' + (S.guideHref || 'README.md') };
    const none = { show: false, actions: [], links: [], items: [] };
    return (this._last = { rootCls, rootSt, sid: S.sid, rail, bar: S.bar || none, strip: S.strip || none, tabs: S.tabs || none, head: S.head || none, blocks: S.blocks, body: !S.plot, plot: S.plot || this.plOff(), dlg: this.dialog() });
  }
  railItems(c) { const K = this.cap(c), cal = K.kin === 'med17' ? ['Fueling', 'Air Model', 'Torque & Timing', 'Boost'] : ['Fueling', 'Air Model', K.tt && 'Torque & Timing', K.boost && 'Boost', K.ext && 'Engine Speed', K.ext && 'Drivetrain'].filter(Boolean);
    return ['Revisions', 'Logger', 'Plotter'].concat(cal, K.sim ? ['Simulate'] : [], ['Tools', 'Setup']); }
  stepsOf(c, rail) {
    const K = this.cap(c), lg = ['Connection', 'Variables', 'Live Data', 'Chart'];
    const m = K.kin === 'med17'
      ? { Fueling: ['Injectors'].concat(K.pfi ? ['PFI Share'] : [], ['Fuel Trim', 'Lambda Target']), 'Air Model': ['Pressure Sensors'], Boost: ['Boost Request', 'Boost Control', 'Intake Temp'], Logger: lg }
      : { Fueling: ['Injectors'].concat(K.maf ? ['MAF'] : [], K.lam ? ['Lambda Target'] : []), 'Air Model': [K.map && 'MAP Sensor', K.ve && 'VE Model', 'Alpha-N', K.ext && 'Displacement'].filter(Boolean), Boost: ['Boost Request', K.hand && 'Throttle Handoff', 'Boost Control', K.intake && 'Intake Temp'].filter(Boolean), 'Engine Speed': K.ext ? ['Rev Limit', 'Idle'] : [], Drivetrain: K.ext ? ['Speed Limit', this.wheelsTab(c), 'Traction'] : [], Logger: lg };
    return m[rail] || [];
  }

  // The platform a file is on is read from the file, never set on the car: 5120 or stock on ME7, DS1 or stock on MED17.
  // (Here it is read from the name. The app tells it from the values: a 5120 view over a stock file shows pressures doubled, and a DS1 definition has the map-switch tables.)
  platOf(c, f) { return c.fam === 'ME7' ? (/5120/.test(f) ? '5120' : 'Stock') : c.fam === 'MED17' ? (/stock/i.test(f) ? 'Stock' : 'DS1') : ''; }
  // the MED17 pages follow the definition in use: a DS1 definition has a table for each fuel and map switch, a stock one has each table once
  ds1(c) { return this.isM(c) && this.platOf(c, c.def) === 'DS1'; }
  binPlat(c) { return c.fam === 'ME7' ? 'Stock' : c.fam === 'MED17' ? (c.stockBin ? 'Stock' : 'DS1') : ''; }
  // a definition and a binary on different platforms: every value read or written through the pair would be wrong
  misOf(c) { const d = this.platOf(c, c.def), b = this.binPlat(c); return d && b && d !== b ? d + ' definition · ' + (b === 'Stock' ? 'stock' : b) + ' binary' : ''; }
  // the logger definition is a file of its own, shared between cars, and has a platform like any definition
  ecuFiles(c) { const b = c.defs[0].replace(/\.(xdf|a2l|kp).*$/, ''); return c.fam === 'ME7' ? [b + '.ecu', b + '-5120.ecu'] : [b + '.ecu']; }
  ecuOf(c) { return c.ecuFile || c.def.replace(/\.(xdf|a2l|kp).*$/, '') + '.ecu'; }
  barOf(c) {
    const d = this.draftOf(c), r = this.base(c), id = this.R(r.n), n = d ? d.changes.length : 0, K = this.cap(c), bad = !!c.csBad && (!!d || r.cs === 'bad');
    return { show: true, aria: id + (d ? ' draft' : ''), rev: id, state: d ? 'DRAFT' : r.car ? 'ON THE CAR' : 'FINISHED', stCls: 'st' + (d ? '' : r.car ? ' ok' : ' ro'), after: d ? 'from ' + this.R(d.from) : r.ver + (r.from ? ' · ' + this.binName(c, r) : ''),
      hasChanges: n > 0, changes: n + (n === 1 ? ' change' : ' changes'), showChanges: this.act(db => { db.dlg = { kind: 'changes' }; }),
      def: c.def, pickDef: this.act(db => { db.dlg = { kind: 'def' }; }), hasMis: !!this.misOf(c), mis: this.misOf(c), hasStatus: K.cs && (!!d || bad), status: bad ? 'Checksums not updated' : 'Checksums OK', dot: 'background:' + (bad ? '#EF6157' : '#B8F516'),
      actions: d ? [{ label: 'Finish ' + id, t: 'finish', cls: 'bt x' + (n ? ' p' : ''), go: this.finishGo(c) }] : [] };
  }

  scCar(c) {
    const steps = this.stepsOf(c, c.rail), names = steps;
    const step = names.includes(c.step[c.rail]) ? c.step[c.rail] : names[0], sc = this.scan(c).filter(s => s.rail === c.rail);
    const tabs = steps.length ? { show: true, aria: c.rail, items: steps.map((s, i) => { const dot = this.dotOf(sc.filter(x => x.step === names[i])); return { label: names[i], t: 'step:' + names[i], on: String(names[i] === step), cls: 'tb' + (names[i] === step ? ' a' : ''), hasDot: !!dot, dotSt: dot, go: this.act(() => { c.step[c.rail] = names[i]; }) }; }) } : null;
    const key = c.rail + '/' + (step || '');
    const S = { sid: c.id + '/' + key, bar: this.barOf(c), tabs, blocks: [], guide: step || c.rail, guideHref: this.cap(c).guide };
    this._at = this.atOf(c, step, key);
    const fn = { Revisions: 'pgRevisions', Logger: 'pgLogger', Plotter: 'pgPlotter', Simulate: 'pgSimulate', Tools: 'pgTools', Setup: 'pgSetup' }[c.rail];
    // a step whose maps the definition lacks says so, once, instead of failing at the write
    if (!fn && c.miss[step || c.rail]) S.blocks.push(this.B('Empty', { title: c.miss[step || c.rail] + ' is not in this definition', hasText: false, actions: [this.btn('Open Setup', this.go(c, 'Setup'), { p: true, t: 'tosetup' })] }));
    else if (fn) this[fn](c, S, step, key);
    else this.page(c, S, step, key);
    return S;
  }

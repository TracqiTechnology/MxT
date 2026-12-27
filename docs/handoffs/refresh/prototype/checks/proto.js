class DCLogic { constructor(p) { this.props = p || {}; } setState(s) { Object.assign(this.state, s); } }
class Component extends DCLogic {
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

  // ───────────── customers and cars ─────────────
  scCustomers() {
    const db = this.db;
    const cards = db.customers.map(cu => { const cars = db.order.map(id => db.cars[id]).filter(x => x.cust === cu.id), fams = Array.from(new Set(cars.map(x => x.fam)));
      return { t: 'cust:' + cu.id, k: cu.initials, title: cu.name, sub: cars.length + (cars.length === 1 ? ' car' : ' cars') + (fams.length ? ' · ' + fams.join(', ') : ''), foot: 'Last opened ' + cu.last.toLowerCase(), st: '',
        go: this.act(d => { d.cust = cu.id; if (cars.length === 1) { d.mode = 'car'; d.carId = cars[0].id; } else d.mode = 'cars'; }) }; });
    return { sid: 'customers', blocks: [this.B('Cards', { hasTitle: false, cards })],
      head: { show: true, title: 'Customers', sub: db.customers.length + ' customers · ' + db.order.length + ' cars', actions: [this.btn('New customer', this.act(d => { d.dlg = { kind: 'newcust', name: '' }; }), { p: true, t: 'newcust' })] } };
  }
  scCars() {
    const db = this.db, cu = db.customers.find(x => x.id === db.cust), mine = db.order.map(id => db.cars[id]).filter(x => x.cust === db.cust), add = this.act(d => { d.dlg = { kind: 'newcar', name: '', bin: -1 }; });
    const blocks = this.FAMS().map(f => { const cs = mine.filter(x => x.fam === f); if (!cs.length) return null;
      return this.B('Cards', { hasTitle: true, title: f, cards: cs.map(x => { const logs = x.revs.reduce((a, r) => a + r.logs, 0);
        return { t: 'open:' + x.id, k: x.ecu, title: x.name, sub: this.carState(x), foot: logs + ' logs · ' + x.revs.length + (x.revs.length === 1 ? ' revision' : ' revisions'), st: '', go: this.act(dd => { dd.mode = 'car'; dd.carId = x.id; }) }; }) }); }).filter(Boolean);
    if (!blocks.length) blocks.push(this.B('Empty', { title: 'No cars yet', hasText: false, actions: [this.btn('New car', add, { p: true, t: 'newcar2' })] }));
    return { sid: 'cars', blocks, head: { show: true, title: cu.name, sub: mine.length + (mine.length === 1 ? ' car' : ' cars'), actions: [this.btn('New car', add, { p: true, t: 'newcar3' })] } };
  }

  // ───────────── Revisions ─────────────
  pgRevisions(c, S) {
    const cu = this.db.customers.find(x => x.id === c.cust), g = 'grid-template-columns:56px minmax(0,1fr) 104px minmax(120px,auto)', hasDraft = !!this.draftOf(c), tg = this.logTarget(c);
    S.guide = 'Revisions'; S.guideHref = 'README.md';
    S.head = { show: true, title: c.name, sub: cu.name + ' · ' + c.ecu, actions: [] };
    const rows = c.revs.map(r => { const id = this.R(r.n), draft = r.state === 'draft';
      const sub = (r.from ? 'From ' + this.R(r.from) : 'Imported BIN') + (r.changes.length ? ' · ' + r.changes.join(', ') : '') + (r.cs === 'bad' ? ' · Checksums not updated' : '') + (r.ecuBad ? ' · ' + r.ecuBad + ' logs on a 5120 .ecu' : '');
      let last;
      if (r.car) last = { isDot: true, dot: 'background:#B8F516', t: 'On the car' };
      else if (!draft && !hasDraft) last = { isBtn: true, cls: 'lk qt hv', tt: 'rowdraft:' + r.n, t: 'New draft', go: this.act(() => this.doCreate(c, r)) };
      else last = { isText: true, cls: 'q', st: '', t: '' };
      return { st: g + (draft ? ';background:rgba(var(--amr),.05)' : ''), cells: [{ isText: true, cls: 'n' + (r.car ? ' g' : draft ? ' d' : ''), st: '', t: id }, { isTwo: true, t: r.ver + (draft ? ' · Draft' : ''), sub },
        draft ? { isText: true, cls: 'q', st: '', t: '' } : { isBtn: true, cls: 'lk' + (r === tg ? '' : ' qt'), tt: 'rowimport:' + r.n, t: r.logs + ' logs +', go: this.act(() => this.doImport(c, r)) }, last] }; });
    S.blocks.push(this.B('Rows', { hasTitle: true, title: 'Revisions', note: '', hasHead: true, grid: g, head: ['#', 'Binary', 'Logs', ''],
      actions: [this.btn('Import BIN', this.act(() => { c.revs.unshift({ n: this.maxN(c) + 1, ver: 'imported', from: null, state: 'done', logs: 0, duties: [], changes: [] }); }), { t: 'importbin', size: 'x' })], rows }));
  }

  // ───────────── Logger: the variables are the ones this car's steps read ─────────────
  // a stock MED17 file has no map switch and one fuel, so those three are not there to record
  // a stock file mixes its base ignition maps by cam position, flap and valve lift, so Knock reads those there; DS1 runs one table for a map switch and fuel and reads the switch and the blends instead
  VARS(c) { const v = this.VARS0(c); return !this.isM(c) ? (this.gearsDef(c) ? v : v.map(x => (x[0] === 'vfzg' ? [x[0], x[1], x[2], ''] : x))) : v.filter(x => !(this.ds1(c) ? /^(fwnwe|fwnwa|flb_w|Ign_bVlvLExNxtIAs)$/ : /^(map_switch|ethanol_pct|blend|blend_ign)$/).test(x[0])); }
  VARS0(c) {
    return this.isM(c) ? [['nmot_w', 'Engine speed', '1/min', 'All'], ['rl_w', 'Load', '%', 'All'], ['rlsol_w', 'Load target', '%', 'Boost'], ['pvds_w', 'Pressure target before throttle', 'hPa', 'Boost'], ['pvdg1_w', 'Pressure before throttle', 'hPa', 'Boost'], ['psrg_w', 'Manifold pressure', 'hPa', 'Boost'], ['pu_w', 'Ambient pressure', 'hPa', 'Boost'], ['tvldste_w', 'Wastegate duty', '%', 'Boost Control'], ['tans', 'Charge air temperature', '°C', 'Boost'], ['tumc', 'Outside air temperature', '°C', 'Boost Control'],
      ['frm_w', 'Lambda short-term trim', '–', 'Fuel Trim'], ['fra_w', 'Learned fuel trim', '–', 'Fuel Trim'], ['lamsoni_w', 'Lambda', '–', 'Fuel Trim'], ['lamsbg_w', 'Lambda target', '–', 'Fuel Trim'], ['rk_w', 'Relative fuel mass', '%', 'Fuel Trim'], ['tez_l', 'DI injection time', 'ms', 'PFI Share'], ['te_l', 'PFI injection time', 'ms', 'PFI Share'], ['prail', 'Rail pressure', 'bar', ''],
      ['map_switch', 'Map switch', '–', 'All'], ['ethanol_pct', 'Ethanol content', '%', 'Fuel Trim'], ['blend', 'Fuel blend', '%', 'Fuel Trim'], ['blend_ign', 'Ignition blend', '%', 'Knock'], ['zwsol', 'Ignition target', '°KW', 'Knock'], ['wkr_1…5', 'Knock retard per cylinder', '°KW', 'Knock'], ['fwnwe', 'Intake cam factor', '–', 'Knock'], ['fwnwa', 'Exhaust cam factor', '–', 'Knock'], ['flb_w', 'Charge-motion flap factor', '–', 'Knock'], ['Ign_bVlvLExNxtIAs', 'Exhaust valve lift for the ignition angle', '–', 'Knock'], ['wdkba', 'Throttle', '%', 'All'], ['tmot', 'Coolant temperature', '°C', ''], ['vfzg', 'Speed', 'km/h', '']]
      : [['nmot', 'Engine speed', 'rpm', 'All'], ['rl_w', 'Relative cylinder charge', '%', 'All'], ['rlsol_w', 'Requested relative charge', '%', 'Boost'], ['pvdks_w', 'Pressure before the throttle', 'mbar', 'Boost'], ['plsol_w', 'Requested boost pressure', 'mbar', 'Boost'], ['pus_w', 'Ambient pressure', 'mbar', 'Boost'], ['ldtvm', 'Wastegate duty', '%', 'Boost Control'], ['wdkba', 'Throttle angle', '%', 'All'],
        ['zwout', 'Ignition timing', '°KW', 'Knock'], ['dwkrz_0…5', 'Knock retard per cylinder', '°KW', 'Knock'], ['tans', 'Intake air temperature', '°C', 'Boost'], ['fr_w', 'Lambda control factor', '–', 'MAF'], ['fra_w', 'Learned fuel trim', '–', 'MAF'], ['mshfm_w', 'Air mass from the MAF', 'g/s', 'MAF'], ['lamsoni_w', 'Wideband lambda', '–', 'MAF'], ['lamsbg_w', 'Requested lambda', '–', 'MAF'],
        ['ti_b1', 'Injection time', 'ms', ''], ['tabgbts_w', 'Exhaust temperature', '°C', ''], ['tmot', 'Coolant temperature', '°C', ''], ['vfzg', 'Speed', 'km/h', 'Wheels & Gears']];
  }
  pgLogger(c, S, step) {
    const tg = this.logTarget(c), m = this.isM(c), save = this.act(() => { c.rec = false; this.doImport(c, null, 1); }), fl = this.flow(c);
    S.guide = 'Logger'; S.guideHref = 'README.md';
    S.strip = { show: true, k: 'Logs go to', v: this.R(tg.n), vSt: 'font-size:14px;font-weight:700;color:' + (tg.car ? '#B8F516' : '#F7F3FF'), rest: tg.ver + (tg.car ? ' · On the car' : '') + ' · ' + tg.logs + ' logs', links: [] };
    const used = f => f === 'All' || fl.some(s => s.rail === f || s.step === f || s.view === f), V = this.VARS(c), isOn = v => c.varsOn[v[0]] == null ? used(v[3]) : c.varsOn[v[0]], on = V.filter(isOn);
    if (step === 'Connection') {
      S.blocks.push(this.B('Fields', { size: 'half', title: 'Connection', rows: [
        { label: 'Interface', isPick: true, t: 'iface', value: m ? 'UDS over CAN (0x22)' : 'KKL cable (FTDI)', unit: '', go: this.act(d => { d.dlg = { kind: 'info', title: 'Interface', rows: m ? ['UDS over CAN (0x22)', 'DS1 RAM logging'] : ['KKL cable (FTDI)', 'J2534 pass-thru'] }; }) },
        { label: 'Port', isPlain: true, value: m ? 'can0' : '/dev/cu.usbserial-A50285BI', unit: '' }, { label: m ? 'Bitrate' : 'Baud', isPlain: true, value: m ? '500' : '56000', unit: m ? 'kbit/s' : 'baud' }, { label: 'ECU', isPlain: true, value: c.con ? c.def.replace(/[-_.].*$/, '') : '—', unit: '' }],
        actions: c.con ? [this.btn('Disconnect', this.act(() => { c.con = false; c.rec = false; }), { t: 'disconnect' })] : [] }));
      S.blocks.push(this.B('Fields', { size: 'half', title: 'Recording', rows: [{ label: 'Variables', isPlain: true, value: on.length + ' of ' + V.length, unit: '' }, { label: 'Sample rate', isPlain: true, value: m ? '25' : '20', unit: 'Hz' }, { label: 'State', isPlain: true, value: c.rec ? 'Recording' : c.con ? 'Connected' : 'Not connected', unit: '' }],
        actions: c.rec ? [this.btn('Stop and save to ' + this.R(tg.n), save, { p: true, t: 'stop' })] : [this.btn('Start logging', this.act(() => { c.con = true; c.rec = true; }), { p: true, t: 'start' })] }));
    } else if (step === 'Variables') {
      const g = 'grid-template-columns:24px minmax(0,140px) minmax(0,1fr) minmax(0,120px) 60px';
      // a logger definition on another platform than the binary would log every pressure half or double
      const ef = this.ecuOf(c), ep = m ? '' : this.platOf(c, ef), bp = this.binPlat(c), em = !!ep && ep !== bp;
      S.blocks.push(this.B('Rows', { hasTitle: true, title: m ? 'Standard UDS 0x22' : ef, note: (em ? ep + ' .ecu · ' + (bp === 'Stock' ? 'stock' : bp) + ' binary · ' : '') + on.length + ' of ' + V.length + ' logged', noteSt: 'font-size:12px;color:' + (em ? '#F9B925' : '#8C85A0'), hasHead: true, grid: g, head: ['', 'Name', 'Description', 'Read by', 'Unit'],
        actions: (m ? [] : [this.btn('ECU file', this.act(d => { d.dlg = { kind: 'ecu' }; }), { t: 'ecufile', size: 'x' })]).concat([this.btn('This car\'s steps', this.act(() => { c.varsOn = {}; }), { t: 'vdef', size: 'x' }), this.btn('All', this.act(() => { V.forEach(v => { c.varsOn[v[0]] = true; }); }), { t: 'vall', size: 'x' })]),
        rows: V.map(v => ({ st: g, cells: [{ isCheck: true, tt: 'var:' + v[0], t: v[0], on: isOn(v), go: this.act(() => { c.varsOn[v[0]] = !isOn(v); }) }, { isText: true, cls: 'w', st: '', t: v[0] }, { isText: true, cls: 't', st: '', t: v[1] }, { isText: true, cls: 'q', st: used(v[3]) ? 'color:#B4ADC6' : '', t: v[3] === 'All' ? 'Every step' : used(v[3]) ? v[3] : '' }, { isText: true, cls: 'q', st: '', t: v[2] }] })) }));
    } else if (step === 'Live Data') {
      if (!c.con) S.blocks.push(this.B('Empty', { title: 'Not connected', hasText: false, actions: [this.btn('Connect', this.act(() => { c.con = true; }), { p: true, t: 'connect2' })] }));
      else S.blocks.push(this.B('Rows', { hasTitle: false, hasHead: true, grid: 'grid-template-columns:minmax(0,160px) minmax(0,1fr) 90px 60px', head: ['Name', 'Description', 'Value', 'Unit'],
        rows: on.map((v, i) => ({ st: 'grid-template-columns:minmax(0,160px) minmax(0,1fr) 90px 60px', cells: [{ isText: true, cls: 'w', st: '', t: v[0] }, { isText: true, cls: 't', st: '', t: v[1] }, { isText: true, cls: 'w', st: 'text-align:right', t: this.fx(20 + this.hash(i, 3) * 900, i % 3 ? 1 : 0) }, { isText: true, cls: 'q', st: '', t: v[2] }] })) }));
    } else {
      const xs = Array.from({ length: 60 }, (_, i) => i / 4), a = xs.map(t => [t, 2000 + 4600 / (1 + Math.exp(-(t - 6) / 2.2))]), b = xs.map(t => [t, 1000 + 5200 * (1 / (1 + Math.exp(-(t - 5) / 1.2))) * (0.86 + 0.1 * this.hash(Math.round(t * 4), 2))]);
      S.blocks.push(this.B('Top', { hasPills: false, hasChip: false, logs: c.rec ? 'Recording' : c.con ? 'Connected' : 'Not connected', hasWarn: false, links: [c.rec ? this.lnk('Stop and save to ' + this.R(tg.n), save, 'stop2') : this.lnk('Start logging', this.act(() => { c.con = true; c.rec = true; }), 'start2')] }));
      S.blocks.push(this.chart({ title: 'Live', x: [0, 15], y: [0, 7000], xt: [0, 5, 10, 15], yt: [0, 2000, 4000, 6000], xl: 's', legend: [[m ? 'nmot_w' : 'nmot', 'var(--ac)'], [m ? 'pvdg1_w × 2' : 'pvdks_w × 3', '#52A8FF']], series: [{ pts: a, c: 'var(--ac)' }, { pts: b, c: '#52A8FF' }] }));
    }
  }

  // ───────────── Plotter, Simulate, Tools, Setup ─────────────
  // the app's simulator as it is: base against candidate, the same controls, cards, tabs and series
  pgSimulate(c, S) {
    S.guide = 'Simulate'; S.guideHref = 'README.md';
    const m = this.isM(c), key = 'Simulate/', G = c.sim = c.sim || {}, revs = c.revs.filter(r => r.state !== 'draft' || r.changes.length), lab = r => r.state === 'draft' ? this.R(r.n) + ' DRAFT (from ' + this.R(r.from) + ')' : this.R(r.n) + ' (' + r.ver + ')' + (r.car ? ' · on car' : '');
    const cr = this.carRev(c) || revs[revs.length - 1], d = this.draftOf(c), cand = revs.find(r => r.n === G.cand) || (d && d.changes.length ? d : cr), base = revs.find(r => r.n === G.base) || (cand.state === 'draft' ? revs.find(r => r.n === cand.from) : null) || (cr && cr.n !== cand.n ? cr : revs[revs.length - 1]);
    const gear = G.gear || 3, ord = g => ['1st', '2nd', '3rd', '4th', '5th', '6th'][g - 1], AM = '#F9B925', BL = '#64B5F6', LI = '#B8F516', BAD = '#EF6157', G3 = '#8C85A0';
    S.blocks.push(this.B('Head', { title: 'Engine & ECU Simulator', badge: 'Past revisions: boost ±38 mbar · load ±2.1%', bSt: 'padding:8px 12px;border:1px solid rgba(184,245,22,.5);border-radius:8px;font-size:12.5px;color:#B8F516;cursor:help',
      tip: 'Median over 14 pulls of ' + revs.filter(r => r.state !== 'draft').slice(0, 3).map(r => this.R(r.n)).join(', ') + ', each predicted from the revisions before it. Expecting no change is off by 61 mbar and 3.4%.' }));
    S.blocks.push(this.top(c, 'car', null, key, { facts: L => (L.n * 2) + ' WOT pulls · ' + this.num(L.n * 99.4) + ' WOT pts · ' + this.num(L.n * 613) + ' fuel pts' + (c.lack.wideband ? '' : ' · λ measured on ' + this.num(L.n * 99.4) + ' WOT pts') }));
    const e = this.noLogs(c, 'car'); if (e) { S.blocks.push(e); return; }
    const pick = (k, t, cur, side) => ({ isPick: true, k, t, value: lab(cur), go: this.act(db => { db.dlg = { kind: 'pick', title: k, opts: revs.map(lab), cur: lab(cur), set: v => { const r = revs.find(x => lab(x) === v); if (r) G[side] = r.n; } }; }) });
    const fld = (k, id, def, ph) => ({ isInput: true, k, t: 'in:' + id, value: c.inp[id] == null ? def : c.inp[id], ph: ph || '', set: this.act((_, ev) => { c.inp[id] = ev.target.value; }) });
    const seg = (k, opts, cur, set, t, f, aria) => ({ isSeg: true, k, aria: aria || k, gSt: '', opts: opts.map(o => ({ label: f ? f(o) : String(o), t: t + ':' + o, on: String(cur === o), st: 'width:auto;padding:0 12px;font-size:11px;letter-spacing:1px' + (cur === o ? ';background:rgba(var(--acr),.18);color:#F7F3FF' : ''), go: this.act(() => set(o)) })) });
    // the gears are separate boxes, the chosen one filled amber
    const gears = { isSeg: true, k: 'Gear', aria: 'Gear', gSt: 'border:0;padding:0;gap:6px', opts: [2, 3, 4, 5, 6].map(g => ({ label: ord(g), t: 'sim-gear:' + g, on: String(gear === g), st: 'width:auto;height:30px;padding:0 10px;border-radius:6px;font-size:12px;border:1px solid ' + (gear === g ? 'var(--am);background:var(--am);color:#120E1C' : 'rgba(255,255,255,.16)'), go: this.act(() => { G.gear = g; }) })) };
    S.blocks.push(this.B('Bar', { ctl: [pick('Base BIN (plant reference)', 'sim-base', base, 'base'), { isArrow: true }, pick('Candidate / draft BIN', 'sim-cand', cand, 'cand'), { isBreak: true },
      fld('Baro (mbar)', 'simBaro', '', '1013'), fld('IAT (°C)', 'simIat', '', '25'), fld('Inj Flow Ratio', 'simInj', '1.00', '1.00'), fld('Target Load %', 'simLoad', '', 'From BIN'), gears]
      .concat(m && this.ds1(c) ? [seg('DS1 map switch', ['Gasoline', 'Ethanol'], c.bank, v => { c.bank = v; }, 'sim-fuel', v => v === 'Ethanol' ? 'Eth' : 'Gas'), seg('', [0, 1, 2, 3, 4, 5, 6, 7, 8, 9], c.ms, v => { c.ms = v; }, 'sim-ms', null, 'DS1 map switch slot')] : []) }));
    // mocked plant: the candidate is the base with the draft's changes in it. run(cd) is one pull at one set of conditions
    const same = base.n === cand.n, kc = same ? 0 : Math.min(5, 1 + cand.changes.length + Math.abs(cand.n - base.n) / 3), rp = Array.from({ length: 23 }, (_, i) => 1500 + i * 250), psi = m ? 1 : 68.95, K = this.cap(c);
    const inN = id => { const x = parseFloat(c.inp[id]); return isFinite(x) ? x : null; }, REF = { iat: 25, baro: 1013, gear: 3 }, ix = r => Math.round((r - 1500) / 250);
    const cur = { iat: inN('simIat') == null ? REF.iat : inN('simIat'), baro: inN('simBaro') == null ? REF.baro : inN('simBaro'), gear }, injR = Math.max(0.3, inN('simInj') || 1), loadT = inN('simLoad');
    const mx = f => Math.max.apply(null, rp.map(f)), at = f => rp.reduce((b0, r) => (f(r) > f(b0) ? r : b0), rp[0]), mean = f => rp.reduce((s, r) => s + f(r), 0) / rp.length, n0 = v => this.num(v), sg = (v, dp, u) => (v >= 0 || !+Math.abs(v).toFixed(dp) ? '+' : '−') + Math.abs(v).toFixed(dp) + (u || '');
    const tgt0 = r => (m ? this.req(c, r) - 1000 : this.req(c, r) * psi), rls0 = r => 100 + tgt0(r) / psi * 6.7 / (m ? 14.5 : 1) * (m ? 1 / 68.95 * 14.5 : 1), pkRls = mx(rls0), capL = pkRls * 1.08;
    const lamF = !m ? c.file.lam : this.ds1(c) ? c.file.lamT[c.bank][c.ms] : c.file.lamN, lamM = lamF == null ? 0.88 : Math.min(1, lamF + 0.06), lamK = lamF == null ? 0.12 : 1 - lamM, lam0 = r => (r < 3000 ? 1 - (r - 1500) / 1500 * lamK : lamM - Math.min(0.06, (r - 3000) / 4000 * 0.06)), lamT = r => (lamF == null ? lam0(r) : Math.max(lamF, lam0(r))), bump = r => Math.exp(-Math.pow((r - 5500) / 500, 2)), fill = same ? 0.955 : 0.99;
    const lag3 = r => (r < 2400 + 3 * 90 ? (2400 + 3 * 90 - r) / 5200 : 0), cL00 = r => rls0(r) * (fill - lag3(r) * 0.6), fuel00 = mx(r => cL00(r) * r / lamT(r)), air00 = mx(r => cL00(r) * r);
    const pk = m ? 610 : 520, tq = (r, f) => pk * f * Math.min(1, this.spool(c, r) * 1.04) * (1 - 0.3 * Math.max(0, (r - 5200) / 1800)), hp = (r, f) => f(r) * r / 7127, zop = r => 14 + (r - 1500) / 5500 * 16, CUT = 200, kh = this.hash(c.name.length, c.def.length, 3);
    const run = cd => {
      const dT = cd.iat - REF.iat, hot = Math.max(0, dT), cold = Math.max(0, -dT), g = cd.gear, up = Math.max(0, g - 3);
      // the load asked for: the typed target, less what a hot intake takes off, up to where the torque maps end
      const kL = (loadT == null ? 1 : Math.max(0.2, (loadT - 100) / (pkRls - 100))) * (1 - Math.max(0, dT - 10) * 0.004), asIs = kL === 1;
      const rlsU = r => (asIs ? rls0(r) : 100 + (rls0(r) - 100) * kL), rls = r => Math.min(rlsU(r), capL), kB = r => (asIs ? 1 : (rls(r) - 100) / (rls0(r) - 100)), tgt = r => (asIs ? tgt0(r) : tgt0(r) * kB(r));
      const lag = r => (r < 2400 + g * 90 ? (2400 + g * 90 - r) / 5200 : 0), osK = (1 + cold / 25 * 0.8) * (1 + Math.max(0, 3 - g) * 0.5);
      const act = (r, q) => tgt(r) * (1 + 0.075 * osK * Math.exp(-q * 0.6) * Math.sin((r - 2400) / 520) * Math.exp(-(r - 2400) / 2600) - lag(r));
      // thinner air, heat and a longer pull all ask more of the wastegate; past the I-limit the duty stops and boost falls short
      const add = ((REF.baro - cd.baro) * 0.05 + hot * 0.08 + up) * (1 + kc * 0.12), duty0 = r => Math.max(0, Math.min(95, this.inv(c, r, this.req(c, r)))), lim = r => Math.min(95, duty0(r) + 14);
      const W = rp.map(r => { const want = (asIs ? duty0(r) : Math.max(0, Math.min(95, this.inv(c, r, m ? 1000 + (this.req(c, r) - 1000) * kB(r) : this.req(c, r) * kB(r))))) + add, l = lim(r); return { d: Math.max(0, Math.min(l, want)), pin: Math.max(0, want - l) }; });
      const short = r => W[ix(r)].pin * 0.012, cW = r => W[ix(r)].d, bW = r => cW(r) * 0.93;
      const bB = r => act(r, 0) * 0.965, cB = r => act(r, kc) * (same ? 0.965 : 1) * (1 - short(r));
      const bL = r => rls(r) * (0.955 - lag(r) * 0.6), cL = r => rls(r) * (fill - lag(r) * 0.6) * (1 - short(r));
      // fuel: the injectors' duty follows load and speed; past 100 % the mixture goes lean by what they cannot deliver
      const inj = r => 93 * (cL(r) * r / lamT(r)) / fuel00 / injR, out = r => Math.max(1, inj(r) / 100), maf = r => 4.62 * Math.pow(cL(r) * r / air00, 0.45);
      const bS = r => 4.6 * Math.sin((r - 1800) / 900) + 1.4, cS = r => (same ? bS(r) : 1.1 * Math.sin((r - 1800) / 900) + 0.3) + (out(r) - 1) * 100, bLam = r => lamT(r) * (1 + bS(r) / 100), cLam = r => lamT(r) * (1 + cS(r) / 100);
      const bT = r => tq(r, 0.97), cT = r => tq(r, same ? 0.97 : 1) * (cL(r) / cL00(r));
      const bZ = r => zop(r) - 5.5 - 2 * Math.sin((r - 2500) / 1400) - hot * 0.06, cZ = r => bZ(r) + (same ? 0 : 0.8 - 1.6 * Math.exp(-Math.pow((r - 5600) / 500, 2)));
      const krPk = Math.max(0, (same ? 2.3 : 3.2) + hot * (0.03 + 0.03 * kh) + up * (0.12 + 0.13 * kh) - cold * 0.04), kr = r => krPk * bump(r);
      const over = r => cB(r) - tgt(r), os = mx(over), shut = rp.filter(r => r >= 3250 && over(r) > 0.047 * (tgt(r) + cd.baro)), cap = rp.filter(r => rlsU(r) > capL), held = rp.filter(r => r >= 3250 && tgt(r) * short(r) > 35);
      // the torque monitor: what it works out from load with its own map, against what the pedal permits, at the worst pedal position.
      // It reads the file alone; cold, dense air only adds the load actually reached and the timing actually run
      const FM = c.file, tl = FM.lax ? FM.lax[FM.lax.length - 1] : null, mon = !K.tm ? null : (tl && FM.monTop && tl > FM.monTop + 0.05 ? (tl / FM.monTop - 1) * 55 : -12) + cold * 0.12 + Math.max(0, cd.baro - REF.baro) * 0.02;
      const sumT = f => rp.reduce((s, r) => s + f(r), 0), tPull0 = 3.9 + g * 0.9, tPull = tPull0 * (same ? 1 : 0.975) * (sumT(r => tq(r, same ? 0.97 : 1)) / sumT(cT));
      return { cd, tgt, rls, bB, cB, cW, bW, lim, bL, cL, bS, cS, bLam, cLam, bT, cT, bZ, cZ, kr, os, tPull, tPull0, krPk, krAt: 5500, level: krPk >= 4.5 ? 'HIGH' : krPk >= 3 ? 'MODERATE' : '',
        wind: Math.max(4, held.length / rp.filter(r => r >= 3250).length * 100), shut: shut.length ? [shut[0], shut[shut.length - 1]] : null, cap: cap.length ? cap[0] : null, lean: mx(r => cLam(r) - lamT(r)), inj: mx(inj), maf: mx(maf), mon };
    };
    const M = run(cur), tgt = M.tgt, rls = M.rls, bB = M.bB, cB = M.cB, cW = M.cW, bW = M.bW, lim = M.lim, bL = M.bL, cL = M.cL, bS = M.bS, cS = M.cS, bLam = M.bLam, cLam = M.cLam, bT = M.bT, cT = M.cT, bZ = M.bZ, cZ = M.cZ;
    const pb = mx(cB), pb0 = mx(bB), pl = mx(cL), pl0 = mx(bL), ph = mx(r => hp(r, cT)), ph0 = mx(r => hp(r, bT)), pt = mx(cT), pt0 = mx(bT), tPull = M.tPull, tPull0 = M.tPull0, os = M.os, kn = M.level === 'MODERATE' ? 1 : 0, hi = M.level === 'HIGH' ? 1 : 0;
    const col = v => 'color:' + v, chain = M.cap != null ? (m ? 'Torque capped (KLMDMXNMOT/KFMIOP/KFMIRL)' : 'Torque capped (KFMIOP/KFMIRL)') : same ? 'On target' : m ? 'Boost shortfall (KFLDRL/KFLDIMX)' : 'VE mismatch (KFPBRK)';
    // what differs between the two BINs, each map with its largest change
    if (!same) { const bosch = a => a.filter(x => /^[A-Z0-9_]+( × \d+)?$/.test(x)), named = cand.chg || {};
      // a write that names its maps is listed by them; the others by the map names in their label
      const names = cand.state === 'draft' ? [].concat.apply([], cand.changes.map(x => named[x] || bosch(/run$/.test(x) ? ['KFLDRL'] : x === 'Torque & Timing' ? (m ? ['KFMIOP', 'KFMIRL'].concat(c.file.ax.ignx ? ['KFZW'] : []) : ['KFMIOP', 'KFMIRL', 'KFZWOP', 'KFZW']) : x.replace(/^Knock · /, '').split(/ · |, /)))) : (m ? ['KRKATE', 'KFLDRL', 'KFLDIMX', 'KFZW'] : ['MLHFM', 'KFLDRL', 'KFLDIMX', 'KFZW', 'LDRXN']);
      const uniq = Array.from(new Set(names)).slice(0, 12), dv = (x, i) => x === 'LAMFA' && c.file.lam != null ? sg(c.file.lam - 0.82, 2, ' λ') : x === 'Lambda target' && lamF != null ? sg(lamF - (c.bank === 'Ethanol' && this.ds1(c) ? 0.78 : 0.8), 2, ' λ') : /^KFM|^KFZ/.test(x) && cand.state === 'draft' && cand.changes.includes('Torque & Timing') ? 'axes' : sg((this.hash(i, x.length, 9) - 0.35) * (/^KFZ/.test(x) ? 3 : /^MLHFM/.test(x) ? 40 : 8), 1, /^KFZ/.test(x) ? '°' : /^MLHFM/.test(x) ? 'kg/h' : '%');
      if (uniq.length) S.blocks.push(this.B('Chips', { title: 'Calibration diff (' + uniq.length + ' map' + (uniq.length === 1 ? '' : 's') + ' changed)', chips: uniq.map((x, i) => x + ' (' + dv(x, i) + ')') })); }
    const tabs = ['Boost & Load', 'Fueling & Trims', 'Virtual Dyno', 'Timing & Knock Risk'], v = this.viewOf(c, key, tabs[0]);
    // the candidate over every combination of intake temperature, ambient pressure and gear: each check keeps its worst case
    const LOGS = { iat: [8, 34], baro: [985, 1030], gears: m ? [3, 4, 5] : [3, 4] }, off = cd => cd.iat < LOGS.iat[0] || cd.iat > LOGS.iat[1] || cd.baro < LOGS.baro[0] || cd.baro > LOGS.baro[1] || LOGS.gears.indexOf(cd.gear) < 0;
    const cases = []; [25, 0, -15, 45].forEach(iat => [1013, 850, 1040].forEach(baro => [3, 2, 4, 5, 6].forEach(g => cases.push({ iat, baro, gear: g }))));
    const far = cd => (cd.iat !== REF.iat) + (cd.baro !== REF.baro) + (cd.gear !== REF.gear), where = cd => [cd.iat !== REF.iat && String(cd.iat).replace('-', '−') + ' °C', cd.baro !== REF.baro && cd.baro + ' mbar', cd.gear !== REF.gear && ord(cd.gear)].filter(Boolean).join(' · ');
    const runs = cases.sort((a, b) => far(a) - far(b)).map(run), is = cd => cd.iat === cur.iat && cd.baro === cur.baro && cd.gear === cur.gear;
    const CH = [
      { id: 'over', name: 'Overshoot', tab: 0, of: R => R.os, bad: x => x > 120, say: R => n0(Math.max(0, R.os)) + ' mbar' },
      { id: 'cut', name: 'Overboost cut', tab: 0, of: R => R.os, bad: x => x >= CUT, say: R => (R.os >= CUT ? 'Reached' : n0(CUT - Math.max(0, R.os)) + ' mbar clear') },
      { id: 'thr', name: 'Throttle', tab: 0, of: R => (R.shut ? R.shut[1] - R.shut[0] + 250 : 0), bad: x => x > 0, say: R => (R.shut ? 'Closes ' + n0(R.shut[0]) + '–' + n0(R.shut[1]) + ' RPM' : 'Open') },
      { id: 'iterm', name: 'I-term at its limit', tab: 0, of: R => R.wind, bad: x => x > 35, say: R => n0(R.wind) + '% of pull' },
      { id: 'cap', name: 'Torque cap', tab: 0, of: R => (R.cap == null ? 0 : 8000 - R.cap), bad: x => x > 0, say: R => (R.cap == null ? 'Not reached' : 'From ' + n0(R.cap) + ' RPM') },
      K.tm && { id: 'mon', name: 'Torque monitor', tab: 0, of: R => R.mon, bad: x => x > 0, say: R => (R.mon > 0 ? n0(R.mon) + ' points over at part pedal' : n0(-R.mon) + ' points clear') },
      { id: 'lean', name: 'Lean of target', tab: 1, of: R => R.lean, bad: x => x > 0.04, say: R => '+' + Math.max(0, R.lean).toFixed(3) + ' λ' },
      (m ? K.pfi : c.tpl !== 'med9') && { id: 'inj', name: m ? 'Port injector duty' : 'Injector duty', tab: 1, of: R => R.inj, bad: x => x >= 100, say: R => n0(R.inj) + '%' },
      K.maf && { id: 'maf', name: 'MAF voltage', tab: 1, of: R => R.maf, bad: x => x >= 4.96, say: R => R.maf.toFixed(2) + ' V' },
      { id: 'knock', name: 'Expected knock', tab: 3, of: R => R.krPk, bad: x => x >= 4.5, say: R => R.krPk.toFixed(1) + '° at ' + n0(R.krAt) + ' RPM' }
    ].filter(Boolean).map(k => { const R = runs.reduce((w, r) => (k.of(r) > k.of(w) ? r : w), runs[0]); return Object.assign(k, { R, fail: k.bad(k.of(R)) }); });
    // a check opens the conditions it was worst in, on the tab that shows it; pressed again it goes back to where the user was
    const show = k => this.act(() => { const cd = k.R.cd, back = is(cd) && far(cd) > 0 && v === tabs[k.tab], to = back ? G.was || REF : cd; if (back) G.was = null; else if (!G.was) G.was = { iat: cur.iat, baro: cur.baro, gear: cur.gear };
      c.inp.simIat = to.iat === REF.iat ? '' : String(to.iat); c.inp.simBaro = to.baro === REF.baro ? '' : String(to.baro); G.gear = to.gear; if (!back) c.view[key] = tabs[k.tab]; });
    const chip = k => ({ cls: 'chp ' + (k.fail ? 'bad' : 'ok'), t: 'chk:' + k.id, on: String(is(k.R.cd) && far(k.R.cd) > 0), mark: k.fail ? '✕' : '✓', name: k.name, value: k.say(k.R), where: where(k.R.cd), go: show(k),
      tip: off(k.R.cd) ? 'Beyond the logs: no logged pull ran at these conditions' : '', aria: (k.fail ? 'Fails: ' : 'Passes: ') + k.name + ', ' + k.say(k.R) + (where(k.R.cd) ? ', at ' + where(k.R.cd) : '') });
    const fails = CH.filter(k => k.fail), pass = CH.filter(k => !k.fail), more = { cls: 'chp', t: 'chk-pass', on: String(!!G.all), mark: '', name: pass.length + ' pass', value: '', where: '', tip: '', aria: pass.length + ' checks pass', go: this.act(() => { G.all = !G.all; }) };
    S.blocks.push(this.B('Chips', { title: 'Checks over ' + runs.length + ' conditions', btns: fails.map(chip).concat(pass.length ? [more] : [], G.all ? pass.map(chip) : []) }));
    S.blocks.push(this.B('Kpis', { kpis: [
      { t: 'sim-kpi-boost', k: 'Peak boost', value: n0(pb) + ' mbar', delta: sg(pb - pb0, 0, ' mbar'), dSt: col(Math.abs(pb - pb0) < 15 ? '#B4ADC6' : AM), sub: (pb / 68.95).toFixed(1) + ' PSI (base ' + n0(pb0) + ')' },
      { t: 'sim-kpi-load', k: 'Peak load', value: pl.toFixed(1) + '%', delta: sg(pl - pl0, 1, '%'), dSt: col('#B4ADC6'), sub: 'Base ' + pl0.toFixed(1) + '%' },
      { t: 'sim-kpi-dyno', k: 'Virtual dyno', value: n0(ph) + ' HP', delta: sg(ph - ph0, 0, ' HP'), dSt: col(ph - ph0 >= 3 ? LI : ph - ph0 <= -3 ? BAD : '#B4ADC6'), sub: n0(pt) + ' Nm · ' + tPull.toFixed(2) + 's pull' },
      { t: 'sim-kpi-fuel', k: 'Fueling (STFT)', value: sg(mean(cS), 1, '%'), delta: M.lean > 0.04 ? 'Lean +' + M.lean.toFixed(3) + ' λ' : 'On target', dSt: col(M.lean > 0.04 ? BAD : LI), sub: 'Max |trim| ' + mx(r => Math.abs(cS(r))).toFixed(1) + '% · base ' + sg(mean(bS), 1, '%') },
      { t: 'sim-kpi-safety', k: 'Boost & knock', value: hi ? hi + ' HIGH KR' : n0(Math.max(0, os)) + ' mbar OS', delta: hi ? hi + ' high / ' + kn + ' mod cells' : kn + ' mod KR · 0 osc', dSt: col(hi || os > 150 ? BAD : kn || os > 80 ? AM : LI), sub: 'Chain: ' + chain }] }));
    S.blocks.push(this.B('Top', { hasPills: true, aria: 'Simulator', hasLabel: false, label: '', hasChip: false, logs: '', hasWarn: false, links: [], pills: tabs.map(x => ({ label: x, t: 'view:' + x, sep: false, on: String(v === x), cls: 'tb am' + (v === x ? ' a' : ''), go: this.act(() => { c.view[key] = x; }) })) }));
    const X = { x: [1500, 7000], xt: [2000, 3000, 4000, 5000, 6000, 7000], xl: 'RPM' }, ln = (f, col2, dash, w) => ({ pts: rp.map(r => [r, f(r)]), c: col2, dash: dash ? '6 5' : '', w: w || 1.6 });
    // how far the simulator was off on revisions it had not seen, as a band around the candidate; and where this run leaves what the logs cover
    const ACC = 'How far the simulator was off on revisions it had not seen', band = (f, e, u, i) => ({ f, e, i, c: 'rgba(249,185,37,.17)', say: ' ±' + e + u });
    const edge = f => { if (off(cur)) return 1500; const r0 = rp.find(f); return r0 == null ? null : Math.max(1500, r0 - 125); }, hiB = r => cB(r) > tgt0(r) * 1.06 + 20, hiL = r => cL(r) > cL00(r) * 1.05 + 4;
    const outB = edge(hiB), outF = (() => { const r0 = rp.find(hiL); return r0 == null ? null : Math.max(1500, r0 - 125); })(), outZ = cur.iat < LOGS.iat[0] || cur.iat > LOGS.iat[1] ? 1500 : outF, ZONE = ['Beyond the logs', 'rgba(255,255,255,.16)', 0, 'zone', 'No logged pull ran here: the engine model is extrapolating'];
    const ch = (title, o) => { const bs = o.bands || [], lg = (o.legend || []).map((g, i) => { const b = bs.find(x => x.i === i); return b ? [g[0] + b.say, g[1], g[2], 'band', ACC] : g; }).concat(o.beyond != null ? [ZONE] : []); S.blocks.push(this.chart(Object.assign({ title }, X, o, { legend: lg, bands: (o.bands || []).map(b => ({ c: b.c, lo: rp.map(r => [r, b.f(r) - b.e]), hi: rp.map(r => [r, b.f(r) + b.e]) })) }))); };
    const txt = (t2, cls, st) => ({ isText: true, t: t2, cls: cls || 'w', st: st || '' }), plate = rows => S.blocks.push(this.B('Rows', { hasTitle: false, hasHead: false, rows }));
    if (v === tabs[0]) {
      const top = Math.ceil(mx(tgt) * 1.2 / 500) * 500;
      ch('Relative Boost Pressure vs RPM (mbar)', { y: [0, top], yt: [0, top / 4, top / 2, top * 3 / 4, top], yl: 'Boost (mbar)', beyond: outB, bands: [band(cB, 38, ' mbar', 1)], legend: [['Base Boost (' + this.R(base.n) + ')', BL, 1], ['Candidate Boost (' + this.R(cand.n) + ')', AM], ['Candidate Target (plsol)', LI, 1]], series: [ln(tgt, LI, 1), ln(bB, BL, 1), ln(cB, AM, 0, 2.5)] });
      ch('Wastegate Duty & KFLDIMX Limit (%)', { size: 'pair', y: [0, 100], yt: [0, 25, 50, 75, 100], yl: 'WGDC %', beyond: outB, bands: [band(cW, 4, '%', 1)], legend: [['Base WGDC', BL, 1], ['Candidate WGDC', AM], ['KFLDIMX I-Limit', BAD, 1]], series: [ln(bW, BL, 1), ln(cW, AM, 0, 2.5), ln(lim, BAD, 1)] });
      ch('Engine Load: Requested vs Actual (%)', { size: 'pair', y: [0, 250], yt: [0, 50, 100, 150, 200, 250], yl: 'Load %', beyond: outB, bands: [band(cL, 2.1, '%', 1)], legend: [['Base Actual Load', BL, 1], ['Candidate Actual Load', AM], ['Candidate rlsol', LI, 1]], series: [ln(rls, LI, 1), ln(bL, BL, 1), ln(cL, AM, 0, 2.5)] });
      plate([{ st: 'grid-template-columns:minmax(0,1fr) minmax(0,2fr)', cells: [txt('Dominant Chain Bottleneck: ' + chain), txt('Mean |Boost Error|: ' + n0(mean(r => Math.abs(cB(r) - tgt(r)))) + ' mbar · Max Overshoot: ' + n0(Math.max(0, os)) + ' mbar · I-Term Clamped: ' + n0(M.wind) + '% · Oscillations: 0', 'q')] }]);
    } else if (v === tabs[1]) {
      ch('Predicted Short-Term Fuel Trim (STFT %) vs RPM', { y: [-10, 10], yt: [-10, -5, 0, 5, 10], yl: 'STFT %', beyond: outF, bands: [band(cS, 1.8, '%', 2)], legend: [['0% Target', LI, 1], ['Base STFT %', BL, 1], ['Candidate STFT %', AM]], series: [ln(() => 0, LI, 1), ln(bS, BL, 1), ln(cS, AM, 0, 2.6)] });
      ch('Predicted WOT Lambda (Actual vs Target lamsbg_w)', { y: [0.7, 1.1], yt: [0.7, 0.8, 0.9, 1, 1.1], yl: 'Lambda (λ)', beyond: outF, bands: [band(cLam, 0.018, ' λ', 2)], legend: [['Target Lambda', LI, 1], ['Base Lambda', BL, 1], ['Candidate Lambda', AM]], series: [ln(lamT, LI, 1), ln(bLam, BL, 1), ln(cLam, AM, 0, 2.6)] });
    } else if (v === tabs[2]) {
      const top = Math.ceil(Math.max(pt, ph) * 1.15 / 100) * 100;
      ch('Virtual Dyno — Predicted Power (HP) & Torque (Nm) vs RPM', { y: [0, top], yt: [0, top / 4, top / 2, top * 3 / 4, top], yl: 'HP / Nm', beyond: outB, legend: [['Base HP', BL, 1], ['Candidate HP', AM], ['Base Torque (Nm)', '#81C784', 1], ['Candidate Torque (Nm)', LI]], series: [ln(r => hp(r, bT), BL, 1), ln(bT, '#81C784', 1), ln(cT, LI, 0, 2.4), ln(r => hp(r, cT), AM, 0, 2.8)] });
      const sum = (h, tqv, f, s, extra) => n0(h) + ' HP @ ' + n0(at(r => hp(r, f))) + ' RPM · ' + n0(tqv) + ' Nm @ ' + n0(at(f)) + ' RPM · ' + s.toFixed(2) + ' s' + (extra || '');
      const kick = 'text-transform:uppercase;letter-spacing:1px;font-size:10.5px', two = 'grid-template-columns:minmax(0,1fr) minmax(0,1fr)';
      plate([{ st: two + ';border-top:0', cells: [txt('Base pull (' + ord(gear) + ' gear)', 'q', kick), txt('Candidate pull (' + ord(gear) + ' gear)', 'q', kick + ';text-align:right')] },
        { st: two + ';border-top:0;min-height:0;padding-bottom:10px', cells: [txt(sum(ph0, pt0, bT, tPull0), 'q'), txt(sum(ph, pt, cT, tPull, ' ±0.22 (' + sg(tPull - tPull0, 2, ' s') + ')'), 'w', 'text-align:right')] }]);
    } else {
      ch('Ignition Advance vs RPM (°BTDC)', { y: [0, 36], yt: [0, 9, 18, 27, 36], yl: '°BTDC', beyond: outZ, bands: [band(cZ, 1.1, '°', 2)], legend: [['KFZWOP (MBT Ref)', G3, 1], ['Base KFZW', BL, 1], ['Candidate KFZW', AM]], series: [ln(zop, G3, 1), ln(bZ, BL, 1), ln(cZ, AM, 0, 2.6)] });
      const g = 'grid-template-columns:86px 64px 64px 120px 68px minmax(0,1fr)', lv = M.level;
      S.blocks.push(this.B('Rows', { hasTitle: true, title: 'Expected knock (candidate KFZW)', note: '', hasHead: !!lv, grid: g, head: ['Risk', 'RPM', 'Load', 'Timing', 'Log KR', 'Assessment'],
        rows: lv ? [{ st: g, cells: [txt(lv, 'w', 'color:' + (lv === 'HIGH' ? BAD : AM) + ';font-weight:700'), txt('5500'), txt(n0(cL(5500)) + '%'), txt(bZ(5500).toFixed(1) + '→' + cZ(5500).toFixed(1) + '° (' + sg(cZ(5500) - bZ(5500), 1, '°') + ')'), txt('2.3°'),
          txt(far(cur) || loadT != null ? 'About ' + M.krPk.toFixed(1) + '° retard expected, from this car\'s pulls near this speed and load' : 'The logs pulled timing here on the base BIN', 't')] }]
          : [{ st: 'grid-template-columns:minmax(0,1fr)', cells: [txt('No KFZW cell where these logs lead to expect knock.', 't')] }] }));
    }
  }
  // Tools: a map from the car, or a pasted one, put on new axes. Each breakpoint can be typed over, a breakpoint that is kept keeps its values,
  // and past the old axis the map follows its own slope or holds its last value
  // ───────────── Tools: the Axis Rescaler ─────────────
  // A plain tool, as the app's is: a source map that is pasted or typed in, or filled from any map of this car, and beside it the new axes and what the map holds on them.
  // The maps listed stand for the definition's whole list, which the app searches.
  toolMaps(c) { const t = c.tpl; return this.isM(c) || t === 'med9' ? ['KFZW', 'KFZWOP', 'KFMIOP', 'KFMIRL', 'KFLDRL', 'KFLDIMX'] : t === 'mot' ? ['KFZW', 'KFTLWS'] : ['KFZW', 'KFZW2', 'KFZWOP', 'KFZWOP2', 'KFMIOP', 'KFMIRL', 'KFLDRL', 'KFLDIMX', 'KFTARX', 'LAMFA']; }
  // an axis at another size runs evenly between its ends
  fitAxis(a, n) { if (n === a.length) return a.slice(); const lo = a[0], hi = a[a.length - 1]; return Array.from({ length: n }, (_, i) => (n < 2 || !(hi > lo) ? lo + i : lo + (hi - lo) * i / (n - 1))); }
  // what a grid holds at a point: linear between breakpoints, and past an edge either along the edge's slope or held
  gridAt(xs, ys, Z, x, y, slope) {
    const seg = (a, v) => { const n = a.length; if (n < 2) return [0, 0, 0]; let i = 0; while (i < n - 2 && v > a[i + 1]) i++; const d = a[i + 1] - a[i]; let t = d > 0 ? (v - a[i]) / d : 0; if (!slope) t = Math.max(0, Math.min(1, t)); return [i, i + 1, t]; };
    const X = seg(xs, x), Y = seg(ys, y), a = Z[Y[0]][X[0]] + (Z[Y[0]][X[1]] - Z[Y[0]][X[0]]) * X[2], b = Z[Y[1]][X[0]] + (Z[Y[1]][X[1]] - Z[Y[1]][X[0]]) * X[2];
    return a + (b - a) * Y[2];
  }
  // the load axis Torque & Timing shows, with what is typed there
  ttLoadAxis(c) {
    const F = c.file;
    if (this.isM(c)) { const tl = Math.max(100, this.valF(c, 'maxLoad', F.maxLoad)); return [20, 40, 60, 80, 105, 130, 160, 190, 225, 260, 295, 330, 365, 400].map(x => Math.round(x * tl / 400)); }
    const A0 = [9.75, 20.25, 30, 50.25, 69.75, 90, 110.25, 129.75, 150, 170.25, 191.25], load = q => (q - 300) * 0.1125, mapMax = this.mapTop(c), bMax = this.valF(c, 'bMax', F.bMax), resc = mapMax !== F.mapMax || bMax !== F.bMax;
    return this.axisVals(c, 'lax', resc ? A0.map(x => x * Math.max(20, load(Math.min(mapMax, bMax))) / 191.25) : F.lax || A0.map(x => x * load(Math.min(F.mapMax, F.bMax)) / 191.25));
  }
  pgTools(c, S) {
    S.guide = 'Axis Rescaler'; S.guideHref = 'README.md';
    const m = this.isM(c), K = this.cap(c), F = c.file, T = c.tool = c.tool || {}, LIST = this.toolMaps(c), car = T.src === 'car', name = car ? (LIST.includes(T.map) ? T.map : LIST[0]) : null, me7 = c.tpl === 'me7';
    const g = v => String(+(+v).toFixed(2)), size = (k, d) => Math.max(2, Math.min(32, Math.round(this.valF(c, k, d)) || d));
    const wipe = what => { if (what !== 'out') { this.axisClear(c, 'sx'); this.axisClear(c, 'sy'); this.edClear(c, ['SRC']); delete c.inp.srows; delete c.inp.scols; } delete c.inp.axisTop; this.axisClear(c, 'tlx'); this.axisClear(c, 'tly'); delete c.inp.orows; delete c.inp.ocols; };
    // ── the source: one of the car's maps as the file holds it, or a map that is pasted or typed in
    const kind = !car ? 'any' : name === 'KFLDRL' || name === 'KFLDIMX' ? 'duty' : name === 'KFMIOP' ? 'trq' : name === 'KFMIRL' ? 'irl' : name === 'KFTARX' ? 'fac' : name === 'LAMFA' ? 'lam' : 'ign', op = m && name === 'KFZWOP', fam = m && (name === 'KFZW' || op);
    const xl = !car ? 'X axis' : name === 'KFLDRL' ? 'Duty axis' : name === 'KFLDIMX' ? 'Pressure axis' : kind === 'irl' || kind === 'lam' ? 'Torque axis' : kind === 'fac' ? 'Temperature axis' : 'Load axis', xu = !car ? '' : name === 'KFLDIMX' ? 'mbar' : kind === 'fac' ? '°C' : '%', yl = car ? 'RPM axis' : 'Y axis', yu = car ? 'rpm' : '';
    const held = !car ? {} : op ? { x: F.ax.opx || [10, 20, 35, 50, 70, 90, 110, 135, 160, 185, 210], y: F.ax.opr || this.RM() } : fam ? { x: this.IGN(c), y: this.IGR(c) } : (F.toolAx || {})[name] || {};
    const dx = { duty: [0, 10, 20, 30, 40, 50, 60, 70, 80, 95], irl: [0, 10, 20, 30, 40, 50, 60, 70, 80, 90, 99], lam: [0, 20, 40, 60, 80, 100], fac: [-10, 0, 10, 20, 30, 40, 50, 60] }[kind], PA = [1000, 1500, 2000, 2500, 3000, 3500, 4000, 4500, 5000, 5500, 6000, 6500];
    const rows = car ? 0 : size('srows', 8), cols = car ? 0 : size('scols', 8);
    const X0 = !car ? (T.pasted ? this.fitAxis([10, 20, 30, 45, 60, 80, 100, 120], cols) : Array.from({ length: cols }, (_, i) => i + 1)) : held.x || (name === 'KFLDIMX' ? [200, 400, 600, 800, 1000, 1200, 1400, 1600, 1800, 2000] : dx || Array.from({ length: 11 }, (_, i) => F.axisTop * Math.pow((i + 1) / 11, 1.35)));
    const Y0 = !car ? (T.pasted ? this.fitAxis([1000, 1500, 2000, 3000, 4000, 5000, 6000, 7000], rows) : Array.from({ length: rows }, (_, i) => i + 1)) : held.y || (kind === 'fac' || kind === 'lam' ? PA : m ? this.RM() : this.RPM16());
    const tx = X0[X0.length - 1] || 1, base = { ign: (x, y) => Math.max(-13.5, (op ? 44 : 36) - x / tx * (op ? 22 : 30) + y / 6500 * 12), trq: (x, y) => Math.max(0, Math.min(99, x / tx * 72 * (0.9 + 0.1 * Math.sin(y / 2200)))), irl: (x, y) => Math.max(0, x / 99 * F.axisTop * (1.02 - 0.06 * Math.sin(y / 2200))), duty: (x, y) => Math.min(95, Math.max(0, (name === 'KFLDIMX' ? x / tx * 78 : x * 0.92) + y / 6500 * 6)),
      fac: (x, y) => (x < 20 && y >= 2500 ? Math.min(1.15, 293 / (273 + x)) : x <= 30 ? 1 : 1 - (x - 30) * 0.004), lam: (x, y) => 1 - 0.18 * Math.max(0, Math.min(1, (x - 60) / 30)) * Math.min(1, y / 3000), any: (x, y) => (T.pasted ? 34 - x / 120 * 20 + y / 7000 * 11 : 0) }[kind];
    const sx = car ? X0 : this.axisVals(c, 'sx', X0), sy = car ? Y0 : this.axisVals(c, 'sy', Y0), dp = kind === 'duty' || kind === 'trq' || kind === 'irl' ? 1 : kind === 'fac' ? 3 : 2;
    const Z = sy.map((y, r) => sx.map((x, k) => (car ? base(x, y) : this.edAt(c, 'SRC', r, k, base(X0[k], Y0[r])))));
    const xf = car && kind !== 'fac' && name !== 'KFLDIMX' ? x => this.fx(x, x < 100 ? 2 : 1) : g, yf = car ? y => String(Math.round(y)) : g;
    // ── the new axes: the source's own until typed over, at their own size
    const orows = size('orows', sy.length), ocols = size('ocols', sx.length), bx = this.fitAxis(sx, ocols), by = this.fitAxis(sy, orows), h = bx.length >> 1, old = bx[bx.length - 1];
    const top = Math.max(bx[h] + 1e-6, this.valF(c, 'axisTop', old)), nx = this.axisVals(c, 'tlx', bx.map((v, i) => (i <= h || top === old ? v : bx[h] + (v - bx[h]) * (top - bx[h]) / (old - bx[h])))), ny = this.axisVals(c, 'tly', by);
    const slope = T.edge !== 'Hold the last value', cubic = T.interp === 'Monotone cubic', inX = x => sx.some(q => Math.abs(q - x) < 1e-6), inY = y => sy.some(q => Math.abs(q - y) < 1e-6), past = (x, y) => x > sx[sx.length - 1] || x < sx[0] || y > sy[sy.length - 1] || y < sy[0];
    const sized = ocols !== sx.length || orows !== sy.length, xCh = sized || nx.some((x, i) => xf(x) !== xf(sx[i])), yCh = sized || ny.some((y, i) => yf(y) !== yf(sy[i])), changed = xCh || yCh;
    const nPast = ny.reduce((n, y) => n + nx.filter(x => past(x, y)).length, 0), nKept = ny.reduce((n, y) => n + (inY(y) ? nx.filter(inX).length : 0), 0), sig = [name, nx.map(xf).join(), ny.map(yf).join(), slope, cubic, JSON.stringify(Z)].join('|');
    const flip = (label, key, a, b, t) => ({ label, isPick: true, t, value: T[key] === b ? b : a, unit: '', go: this.act(() => { T[key] = T[key] === b ? a : b; }) });
    const cells = (id, vals, was, fmt) => this.axisRow(c, id, '', '', vals, was, fmt, true);
    S.blocks.push(this.B('Fields', { size: 'pair', title: 'Source', actions: [this.btn('Paste map', this.act(() => { T.src = 'paste'; T.pasted = true; wipe(); }), { t: 'axpaste', size: 'x' })],
      rows: [{ label: 'From this car', isPick: true, t: 'axcar', value: car ? name : 'Choose a map', unit: '', go: this.act(d => { d.dlg = { kind: 'pick', title: 'Map from this car', opts: LIST, cur: name || '', set: v => { T.src = 'car'; T.map = v; T.pasted = false; wipe(); } }; }) }]
        .concat(car ? [this.plainF('Size', sy.length + ' × ' + sx.length, '')] : [this.inpF(c, 'srows', 'Rows', rows, '', { set: this.act((_, e) => { c.inp.srows = e.target.value; wipe('out'); }) }), this.inpF(c, 'scols', 'Columns', cols, '', { set: this.act((_, e) => { c.inp.scols = e.target.value; wipe('out'); }) })]),
      axes: [Object.assign(this.axisRow(c, 'sx', xl, xu, sx, X0, xf, !car), { label: xl, unit: xu }), Object.assign(this.axisRow(c, 'sy', yl, yu, sy, Y0, yf, !car), { label: yl, unit: yu })] }));
    S.blocks.push(this.B('Fields', { size: 'pair', title: 'New axes', actions: K.tt === false ? [] : [this.btn('Torque & Timing load axis', this.act(() => { const L = this.ttLoadAxis(c); c.inp.ocols = String(L.length); delete c.inp.axisTop; this.axisClear(c, 'tlx'); L.forEach((v, i) => { c.inp['tlx' + i] = xf(v); }); }), { t: 'axtt', size: 'x' })],
      rows: [this.inpF(c, 'orows', 'Rows', orows, '', { set: this.act((_, e) => { c.inp.orows = e.target.value; this.axisClear(c, 'tly'); }) }), this.inpF(c, 'ocols', 'Columns', ocols, '', { set: this.act((_, e) => { c.inp.ocols = e.target.value; delete c.inp.axisTop; this.axisClear(c, 'tlx'); }) }),
        this.inpF(c, 'axisTop', car ? 'Top of the ' + xl.toLowerCase() : 'Top of the X axis', xf(old), xu, { set: this.act((_, e) => { c.inp.axisTop = e.target.value; this.axisClear(c, 'tlx'); }) }), flip('Past the old axis', 'edge', 'Follow the slope', 'Hold the last value', 'axedge'), flip('Between breakpoints', 'interp', 'Bilinear', 'Monotone cubic', 'axinterp')],
      axes: [this.axisRow(c, 'tlx', xl, xu, nx, bx, xf, true), this.axisRow(c, 'tly', yl, yu, ny, by, yf, true)] }));
    const corner = car ? 'rpm \\ ' + xl.split(' ')[0].toLowerCase() : 'Y \\ X';
    // the file's map is shown as it is; a pasted one can be typed over cell by cell
    if (car) S.blocks.push(this.tbl({ size: 'wide', title: name, note: this.inRev(c), corner, xs: sx, xf, ys: sy, yf, dp, f: (r, k) => Z[r][k] }));
    else S.blocks.push(this.etbl(c, 'SRC', { size: 'wide', title: 'Source map', note: T.pasted ? 'Pasted' : '', corner, xs: sx, xf, ys: sy, yf, dp, f: (r, k) => base(X0[k], Y0[r]) }));
    S.blocks.push(this.tbl({ size: 'wide', title: (car ? name : 'Map') + ' on the new axes', note: !changed ? (car ? this.inRev(c) : '') : nKept + ' of ' + nx.length * ny.length + ' carried over' + (nPast ? ' · dashed ' + (slope ? 'extrapolated' : 'held') : ''), corner, xs: nx, xf, ys: ny, yf, dp, f: (r, k, x, y) => this.gridAt(sx, sy, Z, x, y, slope), mark: (r, k, x, y) => past(x, y),
      actions: [this.btn(T.copied === sig ? 'Copied' : 'Copy', this.act(() => { T.copied = sig; }), { t: 'axcopy', size: 'x' })] }));
    if (!car) return;
    // A write goes to the car's own map, and takes every map stored on an axis it moves. KFLDIMX is stored on KFLDRL's RPM axis, and where a definition holds low-valve-lift twins they are on their main maps' axes. On the M-box KFZW2 is on both of KFZW's.
    // The torque maps and, on ME7, the optimum-ignition maps on their axes are moved on Torque & Timing, where the inverse map and MDNORM go in the same write.
    if (/^KFMI/.test(name) || (!m && /^KFZWOP/.test(name))) { S.blocks.push(this.band(c, 'axis', name + ' axes', '', { custom: { cta: 'Open Torque & Timing', ctaCls: 'bt', write: this.go(c, 'Torque & Timing') } })); return; }
    const dup = K.dn ? ' × 2' : '', ldr = name === 'KFLDRL' || name === 'KFLDIMX', other = name === 'KFLDRL' ? 'KFLDIMX' : 'KFLDRL';
    const sibs = fam ? [] : ldr && (m || me7) ? [name + dup].concat(yCh ? [other + dup] : []) : /^KFZW2?$/.test(name) && me7 ? ['KFZW', 'KFZW2'] : [name];
    const nMaps = fam ? (op ? (c.tpl === 'dnwa' ? 21 : 18) : this.axAll(c, 'ign')) : sibs.reduce((n, q) => n + (/× 2$/.test(q) ? 2 : 1), 0);
    S.blocks.push(this.band(c, 'axis', (fam ? name : sibs.join(' · ')) + ' axes', nMaps > 1 ? 'Write axes and ' + nMaps + ' maps' : 'Write axes and map', Object.assign({ changed: changed && !sized, onWrite: () => { if (op) { F.ax.opx = nx; F.ax.opr = ny; } else if (fam) { F.ax.ignx = nx; F.ax.ignr = ny; F.ax.ign = nx[nx.length - 1]; c.tick.ign = false; this.axisClear(c, 'iax'); this.axisClear(c, 'iay'); } else (F.toolAx = F.toolAx || {})[name] = { x: nx, y: ny }; wipe('out'); } },
      sized ? { always: true, bad: true, note: 'The file holds ' + name + ' as ' + sy.length + ' × ' + sx.length + ': a write keeps that size' } : {})));
  }
  HOUSINGS(c) { return c.tpl === 'mot' ? ['Stock 62 mm', '70 mm', '76 mm', '83 mm'] : ['Stock 73 mm', '83 mm RS4', '85 mm Hitachi', '89 mm HPX']; }
  MAPS(c) {
    const t = c.tpl;
    if (t === 'me7') return [['KRKTE', 'KRKTE'], ['MLHFM', 'MLHFM'], ['KFMIOP', 'KFMIOP'], ['KFMIRL', 'KFMIRL'], ['KFZWOP', 'KFZWOP'], ['KFZW', 'KFZW'], ['KFLDRL', 'KFLDRL'], ['KFLDIMX', 'KFLDIMX'], ['KFVPDKSD', 'KFVPDKSD'], ['KFPED', 'KFPED'], ['KFKHFM', 'KFKHFM'], ['KFZWWLNM', 'KFZWWLNM'], ['NDLDRAPU', 'NDLDRAPU'], ['LDRXN', 'LDRXN'], ['KFLDHBN', 'KFLDHBN'], ['LAMFA', 'LAMFA'], ['KFMSNWDK', 'KFMSNWDK'], ['KFWDKMSN', 'KFWDKMSN'], ['NVQUOT', 'NVQUOT1O … NVQUOT6U']];
    if (t === 'med9') return [['KRKATE', 'KRKATE'], ['KFMIOP', 'KFMIOP'], ['KFMIRL', 'KFMIRL'], ['KFZWOP', 'KFZWOP'], ['KFZW', 'KFZW'], ['KFURL', 'KFURL'], ['KFPBRK', 'KFPBRK'], ['KFLDRL', 'KFLDRL'], ['KFLDIMX', 'KFLDIMX'], ['KFVPDKLD', 'KFVPDKLD'], ['WDKUGDN', 'WDKUGDN']];
    if (t === 'mot') return [['FGAT0', 'FGAT0'], ['KHFM', 'KHFM'], ['TVUB', 'TVUB'], ['TEMIN', 'TEMIN'], ['MLHFM', 'MLHFM · 256 points'], ['KFTLWS', 'KFTLWS'], ['KFZW', 'KFZW']];
    if (!this.ds1(c)) return (this.cap(c).pfi ? [['KRKATE_PFI', 'KRKATE_PFI'], ['PFI share', t === 'daza' ? 'PFI share · warm, average temperature' : 'PFI share']] : []).concat([['KRKATE', 'KRKATE'], ['rk_w', 'rk_w · HO1–HO3'], ['Lambda target', 'Lambda target'], ['KFMIOP', 'KFMIOP'], ['KFMIRL', 'KFMIRL'], ['Ignition', 'Ignition'], ['Boost limit', 'Boost limit'], ['Load limit', 'Load limit'], ['KFLDRL', 'KFLDRL'], ['KFLDIMX', 'KFLDIMX'], ['Sensors', 'Pressure sensor scaling']]);
    return (this.cap(c).pfi ? [['KRKATE_PFI', 'KRKATE_PFI · Gasoline 0–9, Ethanol 0–9'], ['PFI share', 'PFI share · Gasoline 0–9, Ethanol 0–9']] : []).concat([['KRKATE', 'KRKATE · Gasoline 0–9, Ethanol 0–9'], ['rk_w', c.tpl === 'daza' ? 'rk_w · HO1–HO3 · every map switch' : 'rk_w · HO1–HO3'], ['Lambda target', 'Lambda target · Gasoline 0–9, Ethanol 0–9'], ['KFMIOP', 'KFMIOP'], ['KFMIRL', 'KFMIRL'], ['Ignition', 'Ignition · Gasoline 0–9, Ethanol 0–9'], ['Boost limit', 'Boost limit · Gasoline 0–9, Ethanol 0–9'], ['Load limit', 'Load limit · Gasoline 0–9, Ethanol 0–9'], ['KFLDRL', 'KFLDRL'], ['KFLDIMX', 'KFLDIMX'], ['Sensors', 'Pressure sensor scaling']]);
  }
  pgSetup(c, S) {
    S.guide = 'Setup'; S.guideHref = 'README.md';
    const cu = this.db.customers.find(x => x.id === c.cust), m = this.isM(c), K = this.cap(c), F = c.file;
    const choose = (label, t, value, opts, set) => ({ label, isPick: true, t, value, unit: '', go: this.act(d => { d.dlg = { kind: 'pick', title: label, opts, cur: value, set }; }) });
    S.blocks.push(this.B('Fields', { size: 'half', title: 'Car', rows: [{ label: 'Name', isInput: true, cls: 'in wd', t: 'carname', value: c.name, set: this.act((_, e) => { c.name = e.target.value; }), unit: '' }, { label: 'Customer', isPick: true, t: 'carcust', value: cu.name, unit: '', go: this.act(d => { d.dlg = { kind: 'movecar' }; }) }, { label: 'Workflow', isPlain: true, value: c.ecu, unit: '' }] }));
    // what is bolted to the car: every calculator reads it from here
    const hw = m ? [K.pfi && this.inpF(c, 'pfi', 'Port injectors at 3 bar', F.pfiInj, 'cc/min'), this.inpF(c, 'di', 'Direct injectors', F.diInj, 'cc/min'), this.inpF(c, 'dibar', 'Rail pressure', F.diBar, 'bar')]
      : [this.inpF(c, 'inj', 'Injectors', F.inj0, 'cc/min'), K.maf && choose('MAF housing', 'hwmaf', c.inp.maf || F.maf, this.HOUSINGS(c), v => { c.inp.maf = v; }), K.map && this.mapRange(c, 'MAP sensor')];
    S.blocks.push(this.B('Fields', { size: 'half', title: 'On the car', rows: hw.filter(Boolean) }));
    S.blocks.push(this.B('Rows', { size: 'half', hasTitle: true, title: 'Definitions', note: '', hasHead: false, actions: [this.btn('Add definition', this.act(() => { c.defs.push('definition-' + (c.defs.length + 1) + (K.kin === 'me7' ? '.xdf' : '.a2l')); }), { t: 'adddef', size: 'x' })],
      rows: c.defs.map((f, i) => ({ st: 'grid-template-columns:minmax(0,1fr) auto auto', cells: [{ isText: true, cls: 'w', st: '', t: f }, { isText: true, cls: 'q', st: this.platOf(c, f) !== this.binPlat(c) ? 'color:#F9B925' : '', t: this.platOf(c, f) }, f === c.def ? { isDot: true, dot: 'background:#B8F516', t: 'In use' } : { isBtn: true, cls: 'lk', tt: 'usedef' + i, t: 'Use', go: this.act(() => { c.def = f; }) }] })) }));
    if (K.off.length) S.blocks.push(this.B('Rows', { size: 'half', hasTitle: true, title: 'Not on ' + c.fam + ' yet', note: '', hasHead: false, rows: K.off.map(x => ({ st: 'grid-template-columns:minmax(0,1fr)', cells: [{ isText: true, cls: 't', st: '', t: x }] })) }));
    const lost = Object.keys(c.miss).map(k => c.miss[k]).concat(K.ext && !this.gearsDef(c) ? ['NVQUOT'] : []), maps = this.MAPS(c), g = 'grid-template-columns:110px minmax(0,1fr) auto auto';
    S.blocks.push(this.B('Rows', { hasTitle: true, title: 'Maps in the definition', note: (maps.length - lost.length) + ' of ' + maps.length + ' read and written back', hasHead: false, rows: maps.map((x, i) => { const gone = lost.includes(x[0]);
      return { st: g, cells: [{ isText: true, cls: 'w', st: '', t: x[0] }, { isText: true, cls: 'q', st: '', t: gone ? '' : x[1] }, gone ? { isDot: true, dot: 'background:var(--am)', t: 'Not found' } : { isText: true, cls: 'q', st: '', t: '' }, { isBtn: true, cls: 'lk qt', tt: 'map' + i, t: gone ? 'Choose' : 'Change', go: this.act(d => { d.dlg = { kind: 'info', title: x[0], rows: gone ? ['Not in this definition', x[1] + ' (alt)'] : [x[1], x[1] + ' (alt)', 'Not in this definition'] }; }) }] }; }) }));
  }

  // ───────────── dialogs ─────────────
  BINS() { return [{ bin: '8D0907551M-0002.bin', fam: 'ME7', tpl: 'me7', ecu: 'ME7 (Bosch ME7.x)', def: '8D0907551M-0002.xdf', name: 'Audi S4 2.7T', maps: 64, inj: ['inj', 349] }, { bin: '8S0907404E_0003.bin', fam: 'MED17', tpl: 'daza', ecu: 'MED17.1.62 · DAZA', def: '8S0907404E_0003.a2l', name: 'Audi RS3 2.5 TFSI', maps: 212, inj: ['pfi', 144.5] }, { bin: '8S0907404H_0002.bin', fam: 'MED17', tpl: 'dnwa', ecu: 'MED17.1.62 · DNWA', def: '8S0907404H_0002.a2l', name: 'Audi TT RS 2.5 TFSI', maps: 131, inj: ['pfi', 144.5] },
    { bin: '4G0907589F_0002.bin', fam: 'MED17', tpl: 'v8', ecu: 'MED17.1.1 · direct injection', def: '4G0907589F_0002.a2l', name: 'Audi S6 4.0 TFSI', maps: 58, inj: null }, { bin: '1K0907115S_0010.bin', fam: 'MED9', tpl: 'med9', ecu: 'MED9.1 · 2.0 TFSI', def: '1K0907115S.xdf', name: 'VW GTI 2.0 TFSI', maps: 47, inj: ['inj', 780] }, { bin: '06A906018CG_0002.bin', fam: 'Motronic', tpl: 'mot', ecu: 'Motronic 3.8.3', def: '06A906018CG.kp', name: 'Audi A3 1.8T', maps: 22, inj: ['inj', 210] }]; }
  dialog() {
    const db = this.db, D = db.dlg, c = db.cars[db.carId], close = this.act(d => { d.dlg = null; }), none = { open: false, title: '', note: '', rows: [], actions: [] };
    if (!D) return none;
    const row = o => Object.assign({ isCheck: false, isPick: false, isField: false, isSeg: false, isPlain: false, isRange: false, hasDot: false, opts: [], right: '', b: '', rSt: 'font-size:12px;color:#8C85A0' }, o);
    const cancel = { label: 'Cancel', t: 'cancel', cls: 'bt s', go: close }, done = { label: 'Done', t: 'done', cls: 'bt s p', go: close }, sans = 'font-family:\'Schibsted Grotesk\',sans-serif;font-size:14px';
    if (D.kind === 'logs') {
      const us = this.units(c, D.scope), pk = c.pick[D.scope] || {}, fu = D.scope === 'trim' && this.cap(c).dn && this.ds1(c) ? this.fuels(c) : {}, n = us.filter(u => u.on).reduce((a, u) => a + u.n, 0), all = us.reduce((a, u) => a + u.n, 0), tg = this.logTarget(c);
      // a pooled page takes every log recorded between two days; the revisions in that span follow, each still free to leave out
      const rg = this.rangeOf(c, D.scope), setR = (side) => this.act((_, e) => { const v = e.target.value; if (!/^\d{4}-\d{2}-\d{2}$/.test(v)) return; const p = Object.assign({}, c.range[D.scope]); p[side] = v;
        if (side === 'lo' && v > (p.hi || rg.hi)) p.hi = v; if (side === 'hi' && v < (p.lo || rg.lo)) p.lo = v; if (p.lo && p.lo <= rg.min) delete p.lo; if (p.hi && p.hi >= rg.max) delete p.hi; c.range[D.scope] = p; });
      const span = rg ? [row({ isRange: true, lo: rg.lo, hi: rg.hi, min: rg.min, max: rg.max, setLo: setR('lo'), setHi: setR('hi') })] : [];
      const every = rg && rg.narrowed ? [{ label: 'All logs', t: 'allrange', cls: 'bt s', go: this.act(() => { c.range[D.scope] = {}; }) }] : [];
      return { open: true, title: 'Logs', note: all ? n + ' of ' + all : '', actions: every.concat([{ label: 'Import logs into ' + this.R(tg.n) + '…', t: 'import', cls: 'bt s', go: this.act(() => this.doImport(c)) }, done]),
        rows: span.concat(us.map(u => { const only = u.on && u.fuel && u.fuel === fu.other;
          return row({ isCheck: true, t: 'unit:' + u.key, on: u.on, a: this.R(u.r.n), b: u.label + (u.days ? ' · ' + u.days : '') + (u.r.run != null && !u.fuel ? ' · ' + u.r.run + ' % run' : ''), right: u.n + (u.n === 1 ? ' log' : ' logs'), hasDot: !!(u.flag || u.r.car || only), dot: 'background:' + (u.flag ? 'var(--am)' : only ? 'var(--ac)' : '#B8F516'), dotText: u.flag || (only ? 'KRKATE only' : 'On the car'),
            go: this.act(() => { c.pick[D.scope] = Object.assign({}, pk, { [u.key]: !u.on }); }) }); })) };
    }
    if (D.kind === 'changes') { const d = this.draftOf(c); if (!d) return none;
      return { open: true, title: this.R(d.n), note: 'from ' + this.R(d.from), rows: d.changes.map(x => row({ isPlain: true, a: x, aSt: 'font-weight:600' })), actions: [{ label: 'Discard ' + this.R(d.n), t: 'discard', cls: 'bt s', go: this.act(dd => { this.doDiscard(c); dd.dlg = null; }) }, done] }; }
    if (D.kind === 'finish') { const d = this.draftOf(c); if (!d) return none;
      return { open: true, title: 'Finish ' + this.R(d.n), note: '', rows: [row({ isPlain: true, a: 'Checksums', aSt: 'flex:0 0 150px;color:#B4ADC6', b: 'Not updated for this image' }), row({ isPlain: true, a: 'Before flashing', aSt: 'flex:0 0 150px;color:#B4ADC6', b: 'Run ME7Sum on ' + this.binName(c, d) })],
        actions: [cancel, { label: 'Finish ' + this.R(d.n), t: 'dofinish', cls: 'bt s p', go: this.act(dd => { this.doFinish(c); dd.dlg = null; }) }] }; }
    if (D.kind === 'ms') { const W = c.sw[D.g || 'tune'], inLogs = D.scope ? this.msIn(c, D.scope) : {}, sl = this.slots(c, D.scope, D.g);
      return { open: true, title: 'Map switches', note: sl.length + ' of 10', actions: [done], rows: Array.from({ length: 10 }, (_, i) => row({ isCheck: true, t: 'ms:' + i, on: sl.includes(i), a: String(i), b: inLogs[i] ? this.num(inLogs[i] * 99.4) + ' rows in the logs' : '', right: '', go: this.act(() => { const now = this.slots(c, D.scope, D.g); W.all = false; for (let j = 0; j < 10; j++) W.on[j] = j === i ? !now.includes(j) : now.includes(j); }) })) }; }
    if (D.kind === 'pick') return { open: true, title: D.title, note: '', actions: [cancel], rows: D.opts.map((t, i) => row({ isPick: true, t: 'opt:' + i, a: t, aSt: sans + (t === D.cur ? ';color:var(--ac)' : ''), right: t === D.cur ? 'Selected' : '', go: this.act(d => { D.set(t); d.dlg = null; }) })) };
    if (D.kind === 'def') return { open: true, title: 'Definition', note: '', actions: [cancel], rows: c.defs.map((f, i) => row({ isPick: true, t: 'def:' + i, a: f, aSt: 'min-width:0;overflow:hidden;text-overflow:ellipsis' + (c.def === f ? ';color:var(--ac)' : ''), right: [this.platOf(c, f), c.def === f ? 'In use' : ''].filter(Boolean).join(' · '), go: this.act(d => { c.def = f; d.dlg = null; }) })) };
    if (D.kind === 'ecu') { const cur = this.ecuOf(c);
      return { open: true, title: 'ECU file', note: '', actions: [cancel], rows: this.ecuFiles(c).map((f, i) => row({ isPick: true, t: 'ecuf:' + i, a: f, aSt: 'min-width:0;overflow:hidden;text-overflow:ellipsis' + (cur === f ? ';color:var(--ac)' : ''), right: [this.platOf(c, f), cur === f ? 'In use' : ''].filter(Boolean).join(' · '), go: this.act(d => { c.ecuFile = f; d.dlg = null; }) }))
        .concat(['Choose .ecu file…', 'Make from an A2L…', 'Find addresses in a BIN…'].map((t, i) => row({ isPick: true, t: 'ecu:' + i, a: t, aSt: sans, go: close }))) }; }
    if (D.kind === 'info') return { open: true, title: D.title, note: '', actions: [cancel], rows: D.rows.map((t, i) => row({ isPick: true, t: 'opt:' + i, a: t, aSt: sans + (i === 0 ? ';color:var(--ac)' : ''), right: i === 0 ? 'Selected' : '', go: close })) };
    if (D.kind === 'movecar') return { open: true, title: 'Customer', note: '', actions: [cancel], rows: db.customers.map(cu => row({ isPick: true, t: 'mv:' + cu.id, a: cu.name, aSt: sans + (c.cust === cu.id ? ';color:var(--ac)' : ''), right: c.cust === cu.id ? 'Current' : '', go: this.act(d => { c.cust = cu.id; d.cust = cu.id; d.dlg = null; }) })) };
    if (D.kind === 'filter') return { open: true, title: 'Filter', note: 'Fuel Trim', actions: [done],
      rows: [['Fewest samples in a cell', 'minN', '25', ''], ['Leave cells within', 'dead', '3', '%'], ['Largest spread in a cell', 'sd', '4', '%'], ['Coolant at least', 'tmot', '80', '°C']].map(f => row({ isField: true, t: 'f:' + f[1], a: f[0], cls: 'in', right: f[3], value: c.inp[f[1]] == null ? f[2] : c.inp[f[1]], set: this.act((_, e) => { c.inp[f[1]] = e.target.value; }) })) };
    if (D.kind === 'newcust') return { open: true, title: 'New customer', note: '', rows: [row({ isField: true, t: 'custname', a: 'Name', cls: 'in wd', value: D.name, set: this.act((d, e) => { d.dlg.name = e.target.value; }) })],
      actions: [cancel, { label: 'Create', t: 'docust', cls: 'bt s p', go: this.act(d => { const name = (D.name || '').trim() || 'New customer', id = 'cu' + (++d.seq); d.customers.splice(d.customers.length - 1, 0, { id, name, initials: name.split(/\s+/).map(w => w[0]).join('').slice(0, 2).toUpperCase(), last: 'Today' }); d.cust = id; d.mode = 'cars'; d.dlg = null; }) }] };
    if (D.kind === 'newcar') { // the BIN says which ECU it is: that picks the workflow and the definition, and every map is read and written back once
      const all = this.BINS(), B = D.bin >= 0 ? all[D.bin] : null;
      const rows = [row({ isPick: true, t: 'pickbin', a: 'BIN', aSt: 'min-width:150px;color:#B4ADC6;' + sans, b: B ? B.bin : '', right: B ? 'Change…' : 'Choose…', rSt: 'font-size:12px;color:' + (B ? '#8C85A0' : 'var(--am)'), go: this.act(d => { d.dlg.bin = (D.bin + 1) % all.length; d.dlg.inj = null; if (!D.touched) d.dlg.name = all[d.dlg.bin].name; }) })];
      if (B) { rows.push(row({ isPlain: true, a: 'Workflow', aSt: 'flex:0 0 150px;color:#B4ADC6', b: B.ecu }), row({ isPlain: true, a: 'Definition', aSt: 'flex:0 0 150px;color:#B4ADC6', b: B.def + ' · ' + B.maps + ' maps read and written back' }), row({ isField: true, t: 'newname', a: 'Name', cls: 'in wd', value: D.name, set: this.act((d, e) => { d.dlg.name = e.target.value; d.dlg.touched = true; }) }));
        if (B.inj) rows.push(row({ isField: true, t: 'newinj', a: B.inj[0] === 'pfi' ? 'Port injectors' : 'Injectors', cls: 'in', right: 'cc/min', value: D.inj == null ? String(B.inj[1]) : D.inj, set: this.act((d, e) => { d.dlg.inj = e.target.value; }) })); }
      return { open: true, title: 'New car', note: '', rows, actions: B ? [cancel, { label: 'Create', t: 'docar', cls: 'bt s p', go: this.act(d => { const id = 'car' + (++d.seq);
        const nc = d.cars[id] = this.mkCar({ id, cust: d.cust, name: (D.name || '').trim() || B.name, tpl: B.tpl, fam: B.fam, ecu: B.ecu, def: B.def, defs: [B.def], revs: [{ n: 1, ver: 'v1.0', from: null, state: 'done', logs: 0, duties: [], changes: [] }] });
        if (B.inj && D.inj != null && parseFloat(D.inj) > 0 && parseFloat(D.inj) !== B.inj[1]) nc.inp[B.inj[0]] = D.inj;
        d.order.push(id); d.carId = id; d.mode = 'car'; d.dlg = null; }) }] : [cancel] };
    }
    return none;
  }


  // ═════════════ Plotter ═════════════
  // The app's Log Plotter (ui/screens/plotter): the data on the left, the channels on the panes. Every pull here is invented.
  plSpec(c) {
    const T = {
      me7: { cyl: 6, disp: 2.671, B: 25, sp: 3600, tp: 0.15, red: 6800, ve: 0.97, loss: 20, kg: 1740, kn: 1, kv: [0, 5.4, 9.0, 13.9, 18.1, 22.4, 27.1], preset: 'Audi B5 S4 (2.7T · 01E 6MT)', tire: '225/45R17', od: 'OD 25.0 in (634 mm)', cw: '3,593', cd: '0.31', fa: '21.9' },
      med9: { cyl: 4, disp: 1.984, B: 20, sp: 2750, tp: 0.32, red: 6700, ve: 0.94, loss: 13, kg: 1500, kn: 0.6, kv: [0, 5.2, 8.6, 12.9, 17.0, 21.2, 25.6], preset: 'Custom', tire: '225/45R17', od: 'OD 25.0 in (634 mm)', cw: '3,308', cd: '0.32', fa: '23.8' },
      mot: { cyl: 4, disp: 1.781, B: 12.5, sp: 2600, tp: 0.38, red: 6400, ve: 0.9, loss: 14, kg: 1310, kn: 0.5, kv: [0, 5.0, 8.7, 13.0, 17.4, 21.9], preset: 'Custom', tire: '205/55R16', od: 'OD 24.9 in (632 mm)', cw: '2,888', cd: '0.31', fa: '22.6' },
      daza: { cyl: 5, disp: 2.48, B: 29, sp: 3350, tp: 0.1, red: 7000, ve: 1, loss: 18, kg: 1640, kn: 0.7, kv: [0, 4.9, 7.9, 12.4, 17.5, 22.6, 27.6, 34.1], preset: 'Audi RS3 8V / TTRS 8S (2.5T · DQ500)', tire: '255/30R19', od: 'OD 25.0 in (636 mm)', cw: '3,593', cd: '0.33', fa: '23.1' },
      v8: { cyl: 8, disp: 3.993, B: 22, sp: 2900, tp: 0.12, red: 6600, ve: 0.98, loss: 20, kg: 2010, kn: 0.6, kv: [0, 5.6, 8.9, 13.1, 17.6, 22.5, 27.9, 34.6], preset: 'Audi C7.5 S6 / S7 (4.0T · DL501 7DCT)', tire: '255/35R20', od: 'OD 27.0 in (687 mm)', cw: '4,398', cd: '0.30', fa: '24.9' }
    };
    T.dnwa = Object.assign({}, T.daza, { B: 31, kg: 1560, cw: '3,306' });
    const I = { ar: { B: 14, sp: 2500, tp: 0.36, red: 6500, ve: 0.9, kg: 1930, kn: 0.4, preset: 'Custom', tire: '225/55R17', od: 'OD 26.7 in (679 mm)', cw: '4,233', cd: '0.33', fa: '24.4' } };
    return Object.assign({ tiK: 0.05 }, T[c.tpl] || T.me7, I[c.id] || {});
  }
  PL(c) {
    if (!c.pl) c.pl = { mode: 'pulls', sel: null, lsel: null, view: 'dyno', panes: null, cur: 0.62, picker: null, pq: '', pcat: 'all', popen: {}, chOpen: false, cq: '', target: 'auto', hi: 0, setup: false, menu: null, x: 'rpm',
      basis: 'wheel', loss: this.plSpec(c).loss, corr: 'none', units: 'imperial', smooth: 3, speed: 'Auto', gearsOpen: false, gear: 0, good: false, open: null, band: true, raw: false, panel: true,
      sets: null, edit: null, ren: null, usedOpen: false, sgear: 3, sgood: true, ext: 0, et: ['fats', 'm6090'], etAdd: false, seq: 0 };
    return c.pl;
  }
  plEP() { return ['#F9B925', '#52A8FF', '#B8F516', '#C46BFF', '#4FF0C1', '#FF7AB6']; }
  plCP() { return ['#F9B925', '#52A8FF', '#4FF0C1', '#B8F516', '#C46BFF', '#FF7AB6', '#22D3EE', '#FFE14D']; }
  plFmt(v, dp) {
    if (v == null || !isFinite(v)) return '–';
    const s = Math.abs(v).toLocaleString('en-US', { minimumFractionDigits: dp, maximumFractionDigits: dp });
    return (v < 0 && Number(s.replace(/,/g, '')) !== 0 ? '−' : '') + s;
  }
  plSgn(v, dp) { const t = this.plFmt(v, dp); return v > 0 && t !== this.plFmt(0, dp) ? '+' + t : t; }
  plOrd(g) { return ['', '1st', '2nd', '3rd'][g] || g + 'th'; }
  plCats() { return ['Dyno & calculated', 'Boost & pressure', 'Load & airflow', 'Fueling & lambda', 'Ignition & knock', 'Torque & interventions', 'Engine, RPM & speed', 'Throttle, pedal & cams', 'Temperatures', 'Flags, voltage & diag', 'Other']; }

  // ───────────── the channels a log of this car carries ─────────────
  plCat(c) {
    const K = this.cap(c), wb = !c.lack.wideband, key = c.tpl + (wb ? 'w' : '');
    this._plcat = this._plcat || {}; if (this._plcat[key]) return this._plcat[key];
    const m = K.kin === 'med17', u = (D, i) => D.n > 1 ? i / (D.n - 1) : 0, fam = (base, from, n, alias, unit, dp, gen) => Array.from({ length: n }, (_, j) => [base + '_' + (from + j), alias + ' ' + (from + j), unit, 4, dp, (D, i) => gen(D, i, j), base]);
    let raw, role;
    if (m) {
      raw = [['nmot_w', 'Engine speed', '1/min', 6, 0, (D, i) => D.r[i]], ['vfzg', 'Speed', 'km/h', 6, 1, (D, i) => D.mph[i] * 1.609],
        ['pvdg1_w', 'Pressure before throttle', 'hPa', 1, 0, (D, i) => 1005 + D.act[i] * 68.948], ['pvds_w', 'Pressure target before throttle', 'hPa', 1, 0, (D, i) => 1005 + D.req[i] * 68.948], ['psrg_w', 'Manifold pressure', 'hPa', 1, 0, (D, i) => 970 + D.act[i] * 68.948], ['pu_w', 'Ambient pressure', 'hPa', 1, 1, () => 1005], ['tvldste_w', 'Wastegate duty', '%', 1, 1, (D, i) => D.wg[i]],
        ['rl_w', 'Load', '%', 2, 1, (D, i) => D.rl[i]], ['rlsol_w', 'Load target', '%', 2, 1, (D, i) => D.rls[i]],
        wb && ['lamsoni_w', 'Lambda', '', 3, 3, (D, i) => D.lamA[i]], ['lamsbg_w', 'Lambda target', '', 3, 3, (D, i) => D.lamR[i]], ['frm_w', 'Lambda short-term trim', '', 3, 3, (D, i) => D.fr[i]], ['fra_w', 'Learned fuel trim', '', 3, 3, () => 1.012], ['rk_w', 'Relative fuel mass', '%', 3, 1, (D, i) => D.rl[i] / D.lamR[i]],
        ['tez_l', 'DI injection time', 'ms', 3, 2, (D, i) => D.ti[i] * 0.34], K.pfi && ['te_l', 'PFI injection time', 'ms', 3, 2, (D, i) => D.ti[i] * 0.62 * Math.min(1, Math.max(0, (D.rl[i] - 120) / 90))], ['prail', 'Rail pressure', 'bar', 3, 0, (D, i) => D.rail[i]], ['ethanol_pct', 'Ethanol content', '%', 3, 0, () => 9], ['blend', 'Fuel blend', '%', 3, 0, () => 0],
        ['zwout', 'Ignition timing', '°KW', 4, 2, (D, i) => D.zw[i]], ['zwsol', 'Ignition target', '°KW', 4, 2, (D, i) => D.zb[i]]].concat(fam('wkr', 1, this.plSpec(c).cyl, 'Knock retard, cylinder', '°KW', 2, (D, i, j) => D.kr[j][i]),
        [['wdkba', 'Throttle', '%', 7, 1, (D, i) => 99.2 + 0.4 * Math.sin(i / 9)], ['tans', 'Charge air temperature', '°C', 8, 1, (D, i) => D.iat[i]], ['tmot', 'Coolant temperature', '°C', 8, 1, (D, i) => 91 + 3 * u(D, i)], ['map_switch', 'Map switch', '', 9, 0, D => D.ms]]);
      role = { wg: 'tvldste_w', la: 'rl_w', lr: 'rlsol_w', maf: null, tps: 'wdkba', tim: 'zwout', stft: 'frm_w', inj: 'tez_l', rail: 'prail', req: 'pvds_w', kf: 'wkr', vf: null };
    } else {
      const mot = c.tpl === 'mot', P = (D, i) => 1005 + D.req[i] * 68.948;
      raw = [['nmot', 'Engine speed', 'rpm', 6, 0, (D, i) => D.r[i]], ['nsol', 'Requested idle speed', 'rpm', 6, 0, () => 760], ['vfil_w', 'Vehicle speed', 'km/h', 6, 1, (D, i) => D.mph[i] * 1.609], ['gangi', 'Selected gear', 'gear', 6, 0, D => D.gear],
        ['pvdks_w', 'Boost pressure actual', 'mbar', 1, 0, (D, i) => 1005 + D.act[i] * 68.948], ['pvdk_w', 'Pressure before throttle, raw', 'mbar', 1, 0, (D, i) => 1005 + D.act[i] * 68.948 + 9 * Math.sin(i * 1.7)], !mot && ['plsol_w', 'Boost pressure desired', 'mbar', 1, 0, P], !mot && ['plsol', 'Boost pressure desired, 8-bit', 'mbar', 1, 0, (D, i) => Math.round(P(D, i) / 10) * 10], !mot && ['plsolr_w', 'Boost pressure desired, limited', 'mbar', 1, 0, (D, i) => P(D, i) - 14],
        ['ps_w', 'Manifold pressure', 'mbar', 1, 0, (D, i) => 972 + D.act[i] * 68.948], !mot && ['pssol_w', 'Manifold pressure desired', 'mbar', 1, 0, (D, i) => P(D, i) - 30], ['pus_w', 'Baro pressure', 'mbar', 1, 1, () => 1005], ['ldtvm', 'Wastegate duty cycle', '%', 1, 1, (D, i) => D.wg[i]],
        ['rl_w', 'Engine load', '%', 2, 1, (D, i) => D.rl[i]], ['rl', 'Engine load, 8-bit', '%', 2, 1, (D, i) => Math.round(D.rl[i] / 0.75) * 0.75], !mot && ['rlsol_w', 'Engine load requested', '%', 2, 1, (D, i) => D.rls[i]], !mot && ['rlmax_w', 'Engine load limit', '%', 2, 1, (D, i) => D.rls[i] + 6], !mot && ['rlmx_w', 'Engine load specified', '%', 2, 1, (D, i) => D.rls[i] + 3],
        K.maf && ['mshfm_w', 'Mass air flow', 'g/s', 2, 1, (D, i) => D.maf[i]], ['msdk_w', 'Mass air flow at throttle plate', 'g/s', 2, 1, (D, i) => D.maf[i] * 1.012], K.maf && ['uhfm_w', 'MAF sensor voltage', 'V', 2, 2, (D, i) => 1 + 3.7 * Math.pow(D.maf[i] / D.mafMax, 0.45)], ['fho', 'Altitude correction factor', '', 2, 3, () => 0.992],
        ['lamsbg_w', 'Lambda desired', '', 3, 3, (D, i) => D.lamR[i]], wb && ['lamsoni_w', 'Wideband lambda', '', 3, 3, (D, i) => D.lamA[i]], ['fr_w', 'Lambda control', '', 3, 3, (D, i) => D.fr[i]], ['frm_w', 'Lambda control, averaged', '', 3, 3, (D, i) => 1 + (D.fr[i] - 1) * 0.35], ['fra_w', 'Mixture adaptation, partial load', '', 3, 3, () => 1.016], ['rkat_w', 'Mixture adaptation, idle', '', 3, 3, () => 0.4], ['ti_b1', 'Injector on time', 'ms', 3, 2, (D, i) => D.ti[i]],
        ['zwout', 'Ignition timing angle', '°KW', 4, 2, (D, i) => D.zw[i]]].concat(fam('dwkrz', 0, this.plSpec(c).cyl, 'Ignition retard, cylinder', '°KW', 2, (D, i, j) => D.kr[j][i]), fam('rkrn_w', 0, this.plSpec(c).cyl, 'Knock voltage, cylinder', 'V', 2, (D, i, j) => D.kvo[j][i]),
        mot ? [] : fam('wkrdya', 1, 4, 'Adapted ignition angle, dynamic range', '°KW', 2, (D, i, j) => [0, -0.75, -1.5, 0][j]),
        [['wkrmdy_w', 'Knock retard, dynamic mean', '°KW', 4, 2, (D, i) => D.krm[i] * 0.4], ['wkrmstat_w', 'Knock retard, static mean', '°KW', 4, 2, () => -0.38]],
        mot ? [] : [['mifa_w', 'Torque desired by driver', '%', 5, 1, (D, i) => 96 + 3 * u(D, i)], ['misol_w', 'Torque requested', '%', 5, 1, (D, i) => 52 + 40 * Math.min(1, D.act[i] / D.B)], ['mibas_w', 'Base torque', '%', 5, 1, (D, i) => 56 + 40 * Math.min(1, D.act[i] / D.B)], ['mimax_w', 'Torque limit', '%', 5, 1, () => 99.6], ['mizsolv_w', 'Torque for ignition intervention', '%', 5, 1, (D, i) => 52 + 40 * Math.min(1, D.act[i] / D.B)], ['miszul_w', 'Torque limit for ignition intervention', '%', 5, 1, () => 99.2], ['mrfa_w', 'Driver requested relative torque', '%', 5, 0, () => 100], ['migs_w', 'Torque requested by gearbox', '%', 5, 0, () => 100]],
        [['wdkba', 'Throttle plate angle', '%', 7, 1, (D, i) => 99.2 + 0.4 * Math.sin(i / 9)], ['wped_w', 'Accelerator pedal position', '%', 7, 1, () => 100], ['udkp1_w', 'Throttle sensor 1', 'V', 7, 2, () => 4.41], ['udkp2_w', 'Throttle sensor 2', 'V', 7, 2, () => 0.59], ['upwg1_w', 'Pedal sensor 1', 'V', 7, 2, () => 4.18], ['upwg2_w', 'Pedal sensor 2', 'V', 7, 2, () => 2.09],
          ['tans', 'Intake air temperature', '°C', 8, 1, (D, i) => D.iat[i]], ['tmot', 'Coolant temperature', '°C', 8, 1, (D, i) => 91 + 3 * u(D, i)], ['tabgm_w', 'Exhaust temperature model', '°C', 8, 0, (D, i) => 640 + 290 * u(D, i)],
          ['wub', 'Battery voltage', 'V', 9, 2, (D, i) => 13.9 + 0.06 * Math.sin(i / 5)], ['B_kuppl', 'Clutch pedal switch', '', 9, 0, () => 0], ['B_br', 'Brake pedal switch', '', 9, 0, () => 0], ['B_lr', 'Lambda control active', '', 9, 0, () => 1], ['fzabgs_w', 'Misfire count, total', '#', 9, 0, () => 0]],
        fam('fzabg_w', 0, this.plSpec(c).cyl, 'Misfire count, cylinder', '#', 0, () => 0).map(x => { x[3] = 9; return x; }));
      role = { wg: 'ldtvm', la: 'rl_w', lr: 'rlsol_w', maf: 'mshfm_w', tps: 'wdkba', tim: 'zwout', stft: 'fr_w', inj: 'ti_b1', rail: null, req: 'plsol_w', kf: 'dwkrz', vf: 'rkrn_w' };
    }
    raw = raw.filter(Boolean);
    const has = id => !!id && raw.some(x => x[0] === id), rq = has(role.req), mf = has(role.maf), kr = (D, i) => D.krm[i];
    const der = [['whp', 'Wheel power', 'Virtual dyno, at the wheels', 'whp', 1, (D, i) => D.whp[i]], ['wtq', 'Wheel torque', 'Virtual dyno, at the wheels', 'lb-ft', 1, (D, i) => D.wtq[i]], ['chp', 'Crank power', 'Wheel power with drivetrain loss added back', 'bhp', 1, (D, i) => D.whp[i]], ['ctq', 'Crank torque', 'Wheel torque with drivetrain loss added back', 'lb-ft', 1, (D, i) => D.wtq[i]],
      ['accel', 'Acceleration', 'From speed over time', 'g', 2, (D, i) => D.acc[i]], ['boostA', 'Boost (Act)', 'Relative actual boost', 'psi', 1, (D, i) => D.act[i]], rq && ['boostR', 'Boost (Req)', 'Relative requested boost', 'psi', 1, (D, i) => D.req[i]], rq && ['boostE', 'Boost Error', 'Req − Act boost', 'psi', 1, (D, i) => D.req[i] - D.act[i]],
      ['krmax', 'Max Knock Retard', 'Peak retard across cylinders', '°KW', 2, kr], wb && ['afrA', 'AFR (Act)', 'Actual air/fuel ratio (gas scale)', 'AFR', 2, (D, i) => D.lamA[i] * 14.7], ['afrR', 'AFR (Req)', 'Requested air/fuel ratio', 'AFR', 2, (D, i) => D.lamR[i] * 14.7], wb && ['lamE', 'Lambda Error', 'Act − Req lambda', 'λ', 3, (D, i) => D.lamA[i] - D.lamR[i]],
      mf && ['mafhp', 'Airflow HP (MAF)', 'Crank HP estimate from MAF (g/s × 1.25)', 'HP', 0, (D, i) => D.maf[i] * 1.25], ['idc', 'Injector Duty', '4-stroke sequential IDC%', '%', 1, (D, i) => D.ti[i] * D.r[i] / 1200], ['iat', 'IAT', 'Intake air temperature', '°F', 1, (D, i) => D.iat[i] * 1.8 + 32],
      ['spd', 'Speed (VSS)', 'Logged vehicle speed', 'mph', 1, (D, i) => D.mph[i]], ['drpm', 'dRPM/dt', 'Engine acceleration rate', 'RPM/s', 0, (D, i) => D.drpm[i]]].filter(Boolean);
    const ch = der.map(d => ({ id: d[0], sym: d[1], alias: d[2], unit: d[3], cat: 0, dp: d[4], gen: d[5], fam: null })).concat(raw.map(x => ({ id: x[0], sym: x[0], alias: x[1], unit: x[2], cat: x[3], dp: x[4], gen: x[5], fam: x[6] || null })));
    const ix = {}; ch.forEach(x => { ix[x.id] = x; });
    const famIds = f => f ? ch.filter(x => x.fam === f).map(x => x.id) : [];
    role.kn = famIds(role.kf); role.kvs = famIds(role.vf);
    return (this._plcat[key] = { ch, ix, cats: this.plCats(), role });
  }
  // a channel in the units, the power basis and the correction the Dyno setup asks for
  plConv(c, id) {
    const S = this.PL(c), x = this.plCat(c).ix[id], met = S.units === 'metric', cf = S.corr === 'sae' ? 1.021 : S.corr === 'std' ? 1.043 : 1, cr = 1 / (1 - Math.min(40, Math.max(0, Number(S.loss) || 0)) / 100);
    const M = { whp: [0.7457, 0, 'wkw'], chp: [0.7457, 0, 'kw'], wtq: [1.3558, 0, 'Nm'], ctq: [1.3558, 0, 'Nm'], boostA: [68.948, 0, 'mbar', 0], boostR: [68.948, 0, 'mbar', 0], boostE: [68.948, 0, 'mbar', 0], iat: [5 / 9, -160 / 9, '°C'], spd: [1.609, 0, 'km/h'], mafhp: [0.7457, 0, 'kW'] }[id];
    let f = 1, o = 0, unit = x.unit, dp = x.dp;
    if (met && M) { f = M[0]; o = M[1]; unit = M[2]; if (M[3] != null) dp = M[3]; }
    if (id === 'whp' || id === 'wtq') f *= cf; if (id === 'chp' || id === 'ctq') f *= cf * cr;
    return { f, o, unit, dp };
  }

  // ───────────── logs and pulls, from the revisions the car has ─────────────
  plData(c) {
    const S = this.PL(c), key = c.revs.map(r => r.n + ':' + r.logs + ':' + (r.run == null ? '' : r.run)).join(',') + '|' + S.ext + '|' + (S.sets || []).map(s => s.id + ':' + (s.folders || 0)).join(',');
    this._pl = this._pl || {}; const hit = this._pl[c.id]; if (hit && hit.key === key) return hit;
    const sp = this.plSpec(c), me = this.cap(c).kin !== 'med17', groups = [], pulls = [], logs = [], pad = n => (n < 10 ? '0' : '') + n, top = Math.max.apply(null, c.revs.map(r => r.n));
    const mk = (gid, label, count, age, o) => {
      const g = { id: gid, label, logs: [], set: o.set || null, rev: o.rev || null }, half = count > 4 ? Math.ceil(count / 2) : count;
      for (let i = 0; i < count; i++) {
        const late = i >= half, t = new Date(Date.UTC(2026, 11, 22 - age * 9 + (late ? 1 : 0), late ? 15 : 10, 2 + (late ? i - half : i) * 11)), hh = t.getUTCHours();
        const when = (t.getUTCMonth() + 1) + '/' + t.getUTCDate() + '/' + t.getUTCFullYear() + ' ' + ((hh + 11) % 12 + 1) + ':' + pad(t.getUTCMinutes()) + (hh < 12 ? ' AM' : ' PM');
        const L = { id: gid + '.' + i, g, name: (me ? 'log_' : '') + t.getUTCFullYear() + pad(t.getUTCMonth() + 1) + pad(t.getUTCDate()) + '_' + pad(hh) + pad(t.getUTCMinutes()) + (me ? '12' : '') + '.csv', when, pulls: [] };
        const seed = Math.floor(this.hash(i, age + 3, c.name.length + (o.s || 0)) * 997) + 1, h = k => this.hash(i * 7 + k, seed, 5), n = h(0) < 0.24 ? 1 : h(0) < 0.82 ? 2 : 3;
        for (let k = 0; k < n; k++) {
          const hq = h(10 + k), q = hq < 0.76 ? 'Good' : hq < 0.86 ? 'Incomplete' : hq < 0.95 ? 'Short' : 'Noisy', hg = h(20 + k), gear = hg < 0.72 ? 3 : hg < 0.86 ? 4 : 2;
          let r0 = 1800 + Math.round(h(30 + k) * 11) * 40, r1 = Math.floor((sp.red - 120) / 40) * 40 - Math.round(h(40 + k) * 3) * 40;
          if (q === 'Incomplete') r1 = 4200 + Math.round(h(50 + k) * 24) * 40;
          if (q === 'Short') { r0 = 3000 + Math.round(h(60 + k) * 20) * 40; r1 = r0 + 880 + Math.round(h(70 + k) * 10) * 40; }
          const p = { id: L.id + '.' + k, log: L, g, n: k + 1, gear, q, r0, r1, x0: r0, np: (r1 - r0) / 40 + 1, seed: seed + k * 13, ph: h(80 + k) * 6.28, bf: (1 - Math.min(0.07, age * 0.011)) * (1 + 0.03 * (h(90 + k) - 0.5)) * (o.bf || 1), pf: 1 + 0.02 * (h(95 + k) - 0.5),
            run: o.run == null ? null : o.run, ms: o.rev && o.rev.parts ? o.rev.parts[i % o.rev.parts.length][1][0] : c.ms };
          L.pulls.push(p); pulls.push(p);
        }
        g.logs.push(L); logs.push(L);
      }
      g.date = g.logs.length ? g.logs[0].when.split(' ')[0] : ''; groups.push(g); return g;
    };
    // the revision on the car first, then the newest: the order the app lists them in
    c.revs.filter(r => r.logs > 0).sort((a, b) => (b.car ? 1 : 0) - (a.car ? 1 : 0) || b.n - a.n).forEach(r => mk('r' + r.n, this.R(r.n), r.logs, Math.max(0, top - r.n), { rev: r, run: r.run, bf: r.differs ? 0.8 : 1 }));
    if (S.ext) mk('x', 'External', S.ext, 0, { s: 61, bf: 1.02 });
    (S.sets || []).forEach((s, i) => { if (s.folders) mk('f' + s.id, 'Folder', 3 * s.folders, 1, { s: 71 + i, bf: 1.03, set: s.id }); });
    const pIx = {}, lIx = {}; pulls.forEach(p => { pIx[p.id] = p; }); logs.forEach(L => { lIx[L.id] = L; });
    this._pld = {}; this._pll = {}; this._pst = {};
    return (this._pl[c.id] = { key, groups, pulls, logs, pIx, lIx });
  }
  // one pull's channels against rpm, from a small engine model
  plD(c, p) {
    const S = this.PL(c), key = c.id + '/' + p.id + '/' + S.smooth; this._pld = this._pld || {};
    if (this._pld[key]) return this._pld[key];
    const sp = this.plSpec(c), h = (a, b) => this.hash(a, b, p.seed), sg = z => 1 / (1 + Math.exp(-z)), cl = (v, a, b) => Math.max(a, Math.min(b, v)), n = p.np, red = sp.red, so = sp.sp - (p.gear - 3) * 170, B = sp.B * p.bf, base = sp.B * 0.34;
    const A = () => new Array(n), D = { n, gear: p.gear, ms: p.ms, B: sp.B, r: A(), t: A(), mph: A(), kmh: A(), whp: A(), wtq: A(), acc: A(), act: A(), req: A(), wg: A(), rl: A(), rls: A(), maf: A(), zw: A(), zb: A(), krm: A(), lamR: A(), lamA: A(), fr: A(), ti: A(), rail: A(), iat: A(), drpm: A(), kr: [], kvo: [], a: {}, mafMax: 1 };
    for (let k = 0; k < sp.cyl; k++) { D.kr.push(new Array(n).fill(0)); D.kvo.push(A()); }
    const ne = p.q === 'Noisy' ? 5 : Math.floor(h(1, 2) * 3.7 * sp.kn * (p.run != null && p.run < 40 ? 0.3 : 1));
    for (let e = 0; e < ne; e++) {
      const at = Math.floor(n * (0.38 + 0.56 * h(e, 3))), depth = -0.75 * (2 + Math.floor(h(e, 4) * 5)), nc = 1 + Math.floor(h(e, 5) * 2.7), hold = 10 + Math.floor(h(e, 6) * 14);
      for (let k = 0; k < nc; k++) { const cy = Math.floor(h(e, 7 + k) * sp.cyl) % sp.cyl; for (let i = at; i < n; i++) { const j = i - at, v = j < hold ? depth : Math.min(0, depth + 0.75 * Math.ceil((j - hold) / 5)); if (v >= 0) break; if (v < D.kr[cy][i]) D.kr[cy][i] = v; } }
    }
    const nz = (p.q === 'Noisy' ? 0.05 : 0.016) * (1 - S.smooth / 8.5), mass = sp.kg * 1.08, iat0 = 27 + 7 * h(2, 9), dv = 0.04 * sp.kv[p.gear] * 0.44704; let t = 0, pa = 0;
    for (let i = 0; i < n; i++) {
      const r = p.x0 + i * 40, u = n > 1 ? i / (n - 1) : 0, tap = 1 - sp.tp * cl((r - (so + 900)) / (red - (so + 900)), 0, 1), on = sg((r - so) / 215);
      const req = sp.B * sg((r - (so - 450)) / 230) * tap;
      const act = p.run != null ? (base + (B - base) * Math.pow(p.run / 100, 1.35)) * sg((r - (so - 250)) / 240) * (1 - 0.06 * cl((r - (so + 1500)) / 2500, 0, 1)) + 0.15 * Math.sin(r / 170 + p.ph) * on
        : B * on * tap + B * 0.045 * Math.exp(-Math.pow((r - (so + 480)) / 250, 2)) + 0.22 * Math.sin(r / 170 + p.ph) * on;
      const wg = p.run != null ? p.run : 95 - (95 - (58 + 14 * u + 3.2 * Math.sin(r / 140 + p.ph))) * sg((r - (so + 120)) / 85);
      const ve = sp.ve * (1 - 0.9 * Math.pow((r - 0.74 * red) / red, 2)), rl = (1005 + act * 68.948) / 10.13 * ve * 0.97, maf = sp.disp * 1.2929 * rl / 100 * r / 120;
      let k = 0; for (let cy = 0; cy < sp.cyl; cy++) { if (D.kr[cy][i] < k) k = D.kr[cy][i]; D.kvo[cy][i] = (0.25 + 3.2 * Math.pow(r / red, 2)) * (0.94 + 0.12 * h(i, 20 + cy)); }
      const zb = 6 + 13 * Math.pow(cl((r - 2500) / (red - 2500), 0, 1), 0.9) + (1 - cl(act / sp.B, 0, 1)) * 9;
      const whp = maf * 1.27 * (1 + 0.011 * k) * (1 + nz * (h(i, 11) - 0.5) * 2) * p.pf * (1 - sp.loss / 100), mph = r / 1000 * sp.kv[p.gear], v = mph * 0.44704;
      const a = Math.max(0.2, (whp * 745.7 / v - (0.4 * v * v + 0.012 * sp.kg * 9.81)) / mass);
      if (i) t += dv / ((a + pa) / 2); pa = a;
      const lamR = 0.985 - 0.165 * sg((r - (so + 150)) / 330);
      D.r[i] = r; D.t[i] = t; D.mph[i] = mph; D.kmh[i] = mph * 1.609; D.whp[i] = whp; D.wtq[i] = whp * 5252 / r; D.acc[i] = a / 9.81; D.act[i] = act; D.req[i] = req; D.wg[i] = wg; D.rl[i] = rl;
      D.rls[i] = (1005 + req * 68.948) / 10.13 * ve * 0.97 + 1.5; D.maf[i] = maf; D.zb[i] = zb; D.zw[i] = zb + k; D.krm[i] = k; D.lamR[i] = lamR; D.lamA[i] = lamR + 0.011 * Math.sin(r / 210 + p.ph * 2) + 0.012 * (h(i, 12) - 0.5);
      D.fr[i] = 1 + 0.018 * Math.sin(r / 330 + p.ph) - 0.008 * on; D.ti[i] = rl * sp.tiK / lamR; D.rail[i] = 150 + 50 * on + 2.5 * Math.sin(r / 120 + p.ph); D.iat[i] = iat0 + 9 * Math.pow(u, 1.3) + 2 * on; D.drpm[i] = 40 / (dv / a);
      if (maf > D.mafMax) D.mafMax = maf;
    }
    return (this._pld[key] = D);
  }
  plArr(c, p, id) {
    const D = this.plD(c, p); if (D.a[id] !== undefined) return D.a[id];
    const x = this.plCat(c).ix[id]; let a = null;
    if (x) { a = new Array(D.n); for (let i = 0; i < D.n; i++) a[i] = x.gen(D, i); }
    return (D.a[id] = a);
  }
  // what the pull row, the summary and the comparison tables read off a pull
  plStat(c, p) {
    const D = this.plD(c, p); if (D.st) return D.st;
    let pk = 0, pr = 0, tq = 0, tr = 0, bo = 0, kr = 0, mf = 0; const cyl = {};
    for (let i = 0; i < D.n; i++) { if (D.whp[i] > pk) { pk = D.whp[i]; pr = D.r[i]; } if (D.wtq[i] > tq) { tq = D.wtq[i]; tr = D.r[i]; } if (D.act[i] > bo) bo = D.act[i]; if (D.krm[i] < kr) kr = D.krm[i]; if (D.maf[i] > mf) mf = D.maf[i]; }
    D.kr.forEach((a, k) => { if (a.some(v => v < 0)) cyl[k] = 1; });
    const span = (xs, a, b) => { if (xs[0] > a || xs[D.n - 1] < b) return null; const at = x => { let i = 1; while (i < D.n - 1 && xs[i] < x) i++; const f = (x - xs[i - 1]) / (xs[i] - xs[i - 1]); return D.t[i - 1] + f * (D.t[i] - D.t[i - 1]); }; return at(b) - at(a); };
    return (D.st = { pk, pr, tq, tr, bo, kr: -kr, cyl: Object.keys(cyl).length, maf: mf * 1.25, dur: D.t[D.n - 1], et: { fats: span(D.r, 4200, 6500), m6090: span(D.mph, 60, 90), m60130: span(D.mph, 60, 130), k100200: span(D.kmh, 100, 200) } });
  }
  plEts() { return { fats: 'FATS', m6090: '60–90 mph', m60130: '60–130 mph', k100200: '100–200 km/h' }; }
  // a whole log against time: its pulls, with the lift between them
  plLogD(c, L) {
    const S = this.PL(c), key = c.id + '/' + L.id + '/' + S.smooth; this._pll = this._pll || {};
    if (this._pll[key]) return this._pll[key];
    const LD = { t: [], map: [], a: {}, n: 0 }, dt = 0.2; let t = 0;
    const gap = (a, b, len) => { const m = Math.round(len / dt); for (let j = 0; j < m; j++) { LD.t.push(t); LD.map.push({ a, b, w: (j + 1) / m }); t += dt; } };
    L.pulls.forEach((p, k) => {
      gap(k - 1, k, k ? 4.2 : 3);
      const D = this.plD(c, p); let i = 0;
      for (let s = 0; s <= D.t[D.n - 1]; s += dt) { while (i < D.n - 2 && D.t[i + 1] < s) i++; LD.t.push(t); LD.map.push({ k, f: i + (s - D.t[i]) / (D.t[i + 1] - D.t[i]) }); t += dt; }
    });
    gap(L.pulls.length - 1, -1, 3.4); LD.n = LD.t.length;
    return (this._pll[key] = LD);
  }
  plLogArr(c, L, id) {
    const LD = this.plLogD(c, L); if (LD.a[id] !== undefined) return LD.a[id];
    const src = L.pulls.map(p => this.plArr(c, p, id)); if (src.some(a => !a)) return (LD.a[id] = null);
    const out = new Array(LD.n);
    for (let j = 0; j < LD.n; j++) {
      const m = LD.map[j];
      if (m.k != null) { const a = src[m.k], i = Math.min(a.length - 2, Math.floor(m.f)), f = Math.min(1, m.f - i); out[j] = a[i] + (a[i + 1] - a[i]) * f; }
      else { const rest = src[m.b >= 0 ? m.b : m.a][0]; if (m.a < 0) out[j] = rest; else { const w = Math.min(1, m.w * 2.6), e = w * w * (3 - 2 * w), last = src[m.a][src[m.a].length - 1]; out[j] = last + (rest - last) * e; } }
    }
    return (LD.a[id] = out);
  }

  // ───────────── panes: which channels sit on which axis ─────────────
  // the four views, as LogChannelCatalog.presetPaneConfigs builds them
  plPreset(c, view) {
    const S = this.PL(c), C = this.plCat(c), R = C.role, ok = id => (id && C.ix[id] ? id : null), L = (...a) => a.map(ok).filter(Boolean), imp = S.units !== 'metric';
    const P = S.basis === 'crank' ? 'chp' : 'whp', T = S.basis === 'crank' ? 'ctq' : 'wtq', kn = R.kn.length >= 3 ? R.kn.slice() : L('krmax'), kv = R.kvs;
    const V = S.mode === 'sets'
      ? { dyno: [[[P], ['accel']], [L('boostA'), []], [L(R.tim), []]], boost: [[L('boostA'), []], [L(R.wg), []], [L(R.la), []]], fuel: [[L(ok('afrA') || 'afrR'), []], [L(R.inj || R.rail), []], [L(R.maf), []]], ign: [[L(R.tim), []], [L('krmax'), []], [L('iat'), []]] }
      : { dyno: imp ? [[[P, T], ['accel']], [L('boostA', 'boostR'), L(R.wg)], [L(R.tim), kn]] : [[[P], [T]], [['accel'], []], [L('boostA', 'boostR'), L(R.wg)], [L(R.tim), kn]],
        boost: [[L('boostA', 'boostR'), L(R.wg)], [L(R.la, R.lr), []], [L(R.maf), L(R.tps)]], fuel: [[L('afrA', 'afrR'), L(R.stft)], [L(R.inj || R.rail), L('idc')], [L(R.maf), L('iat')]],
        ign: [[L(R.tim), kv.length ? L('iat') : []], [kn, []], [kv.length ? kv.slice() : L('iat'), []]] };
    const out = V[view].map(p => ({ L: p[0].slice(), R: p[1].slice() })).filter(p => p.L.length + p.R.length);
    return out.length ? out : [{ L: L('boostA'), R: [] }];
  }
  plPanes(c) { const S = this.PL(c); if (!S.panes) S.panes = this.plPreset(c, S.view); return S.panes; }
  plEdited(c) { return JSON.stringify(this.plPanes(c)) !== JSON.stringify(this.plPreset(c, this.PL(c).view)); }
  // a change to the readout keeps a view the user has not edited on its preset
  plRebase(c, fn) { const S = this.PL(c), was = !this.plEdited(c); fn(S); if (was) S.panes = null; else if (S.panes) { const sw = S.basis === 'crank' ? { whp: 'chp', wtq: 'ctq' } : { chp: 'whp', ctq: 'wtq' }; S.panes.forEach(p => { p.L = p.L.map(id => sw[id] || id); p.R = p.R.map(id => sw[id] || id); }); } }
  plToggleCh(c, pi, side, ids, force) {
    const p = this.plPanes(c)[pi]; if (!p) return;
    const other = side === 'L' ? 'R' : 'L', on = force == null ? !ids.every(id => p[side].indexOf(id) >= 0) : force;
    if (on) ids.forEach(id => { if (p[side].indexOf(id) < 0 && p.L.length + p.R.length < 16) { p[other] = p[other].filter(x => x !== id); p[side].push(id); } });
    else p[side] = p[side].filter(x => ids.indexOf(x) < 0);
  }
  plWhere(c, id) { const P = this.plPanes(c); for (let i = 0; i < P.length; i++) { if (P[i].L.indexOf(id) >= 0) return { p: i, s: 'L' }; if (P[i].R.indexOf(id) >= 0) return { p: i, s: 'R' }; } return null; }
  plLoc(w) { return 'P' + (w.p + 1) + ' · ' + (w.s === 'L' ? 'left' : 'right'); }
  plUnit(c, id) { return this.plConv(c, id).unit || ''; }
  plAuto(c, x) {
    const P = this.plPanes(c), u = this.plUnit(c, x.id);
    for (let i = 0; i < P.length; i++) for (const s of ['L', 'R']) { const ids = P[i][s]; if (ids.length && ids.every(id => this.plUnit(c, id) === u)) return { p: i, s }; }
    for (let i = 0; i < P.length; i++) if (!P[i].R.length) return { p: i, s: 'R' };
    return P.length < 4 ? 'new' : { p: P.length - 1, s: 'R' };
  }
  plTarget(c, x) { const S = this.PL(c), P = this.plPanes(c), t = S.target; if (t === 'auto') return this.plAuto(c, x); if (t === 'new') return P.length < 4 ? 'new' : { p: P.length - 1, s: 'R' }; const a = t.split(','); return { p: Math.min(Number(a[0]), P.length - 1), s: a[1] }; }
  plAddFromList(c, x) {
    const w = this.plWhere(c, x.id); if (w) { this.plToggleCh(c, w.p, w.s, [x.id], false); return; }
    const t = this.plTarget(c, x); if (t === 'new') this.plPanes(c).push({ L: [x.id], R: [] }); else this.plToggleCh(c, t.p, t.s, [x.id], true);
  }
  // cylinders of one signal share a key once three of them are on the axis
  plKeys(c, ids) {
    const C = this.plCat(c), n = {}, out = [], seen = {};
    ids.forEach(id => { const m = C.ix[id]; if (m && m.fam) n[m.fam] = (n[m.fam] || 0) + 1; });
    ids.forEach(id => { const m = C.ix[id]; if (!m) return; if (m.fam && n[m.fam] >= 3) { if (!seen[m.fam]) { seen[m.fam] = { fam: m.fam, kid: 'fam:' + m.fam, ids: [] }; out.push(seen[m.fam]); } seen[m.fam].ids.push(id); } else out.push({ fam: null, kid: id, ids: [id] }); });
    return out;
  }
  plFamLabel(c, fam, ids) { const all = this.plCat(c).ch.filter(x => x.fam === fam).map(x => x.id), no = id => id.slice(fam.length + 1); return ids.length === all.length ? fam + '_' + no(all[0]) + '–' + no(all[all.length - 1]) : fam + ' ×' + ids.length; }
  plNice(lo, hi, forceN) {
    if (!(hi > lo)) hi = lo + 1;
    const base = Math.pow(10, Math.floor(Math.log10((hi - lo) / 6))); let pk = null;
    [1, 2, 2.5, 5, 10, 20, 25, 50, 100, 200].some(m => { const st = m * base, y0 = Math.floor(lo / st + 1e-9) * st, y1 = Math.ceil(hi / st - 1e-9) * st, n = Math.round((y1 - y0) / st); if (n <= (forceN || 5)) { pk = { st, y0, y1, n }; return true; } return false; });
    if (forceN && pk.n < forceN) { if (hi <= 0) pk.y0 = pk.y1 - forceN * pk.st; else pk.y1 = pk.y0 + forceN * pk.st; pk.n = forceN; }
    const ticks = []; for (let i = 0; i <= pk.n; i++) { const v = pk.y0 + i * pk.st; ticks.push(Math.abs(v) < pk.st * 1e-6 ? 0 : v); }
    let dp = 0; while (dp < 4 && Math.abs(pk.st * Math.pow(10, dp) - Math.round(pk.st * Math.pow(10, dp))) > 1e-9) dp++;
    return { y0: pk.y0, y1: pk.y1, ticks, dp, n: pk.n };
  }

  // ───────────── sets: the mean of many pulls, and how far they scatter ─────────────
  plSets(c) {
    const S = this.PL(c);
    if (!S.sets) { const revs = c.revs.filter(r => r.logs > 0).map(r => r.n).sort((a, b) => a - b), h = Math.floor(revs.length / 2), a = revs.length >= 2 ? revs.slice(0, h) : revs, b = revs.length >= 2 ? revs.slice(h) : [];
      S.sets = [{ id: 'a', name: a.length === 1 ? this.R(a[0]) : 'Set A', ci: 0, revs: a, folders: 0 }, { id: 'b', name: b.length === 1 ? this.R(b[0]) : 'Set B', ci: 1, revs: b, folders: 0 }]; }
    return S.sets;
  }
  plSetPulls(c, s) { const S = this.PL(c), DT = this.plData(c), gs = {}; s.revs.forEach(n => { gs['r' + n] = 1; }); gs['f' + s.id] = 1; return DT.pulls.filter(p => gs[p.g.id] && (!S.sgear || p.gear === S.sgear) && (!S.sgood || p.q === 'Good')); }
  plSetStat(c, s, id) {
    const S = this.PL(c), ps = this.plSetPulls(c, s), key = c.id + '/' + s.id + '/' + id + '/' + ps.length + '/' + s.revs.join('.') + '/' + S.sgear + S.sgood + S.smooth; this._pst = this._pst || {};
    if (this._pst[key] !== undefined) return this._pst[key];
    const src = ps.map(p => ({ p, a: this.plArr(c, p, id) })).filter(x => x.a); let res = null;
    if (src.length) {
      const x0 = Math.min.apply(null, src.map(x => x.p.x0)), x1 = Math.max.apply(null, src.map(x => x.p.r1)), n = (x1 - x0) / 40 + 1, mean = [], sd = [], need = Math.min(2, src.length);
      for (let i = 0; i < n; i++) {
        const r = x0 + i * 40, vs = []; src.forEach(x => { const j = (r - x.p.x0) / 40; if (j >= 0 && j < x.a.length) vs.push(x.a[j]); });
        if (vs.length >= need) { const m = vs.reduce((a, b) => a + b, 0) / vs.length; mean.push(m); sd.push(vs.length > 1 ? Math.sqrt(vs.reduce((a, b) => a + (b - m) * (b - m), 0) / (vs.length - 1)) : 0); } else { mean.push(null); sd.push(null); }
      }
      res = { x0, n, mean, sd, src };
    }
    return (this._pst[key] = res);
  }
  // two-sided p of Student's t with v degrees of freedom: the regularised incomplete beta, by continued fraction
  plTP(t, v) {
    const x = v / (v + t * t), a = v / 2, b = 0.5; if (!(x > 0)) return 0; if (x >= 1) return 1;
    const lg = z => { const g = [76.18009172947146, -86.50532032941677, 24.01409824083091, -1.231739572450155, 0.001208650973866179, -0.000005395239384953]; let y = z, tmp = z + 5.5, ser = 1.000000000190015; tmp -= (z + 0.5) * Math.log(tmp); for (let j = 0; j < 6; j++) ser += g[j] / ++y; return -tmp + Math.log(2.5066282746310005 * ser / z); };
    const cf = (a, b, x) => { const tiny = 1e-30; let c = 1, d = 1 - (a + b) * x / (a + 1); if (Math.abs(d) < tiny) d = tiny; d = 1 / d; let h = d;
      for (let m = 1; m <= 200; m++) { const m2 = 2 * m; let aa = m * (b - m) * x / ((a + m2 - 1) * (a + m2)); d = 1 + aa * d; if (Math.abs(d) < tiny) d = tiny; c = 1 + aa / c; if (Math.abs(c) < tiny) c = tiny; d = 1 / d; h *= d * c;
        aa = -(a + m) * (a + b + m) * x / ((a + m2) * (a + m2 + 1)); d = 1 + aa * d; if (Math.abs(d) < tiny) d = tiny; c = 1 + aa / c; if (Math.abs(c) < tiny) c = tiny; d = 1 / d; const del = d * c; h *= del; if (Math.abs(del - 1) < 3e-7) break; } return h; };
    const bt = Math.exp(lg(a + b) - lg(a) - lg(b) + a * Math.log(x) + b * Math.log(1 - x));
    return x < (a + 1) / (a + b + 2) ? bt * cf(a, b, x) / a : 1 - bt * cf(b, a, 1 - x) / b;
  }
  plWelch(A, B) { // A, B: { n, m, sd }
    if (A.n < 2 || B.n < 2) return null; const va = A.sd * A.sd / A.n, vb = B.sd * B.sd / B.n; if (!(va + vb > 0)) return null;
    const t = (B.m - A.m) / Math.sqrt(va + vb), df = (va + vb) * (va + vb) / (va * va / (A.n - 1) + vb * vb / (B.n - 1)); return this.plTP(t, df);
  }
  plMS(vs) { const n = vs.length; if (!n) return { n: 0, m: null, sd: null }; const m = vs.reduce((a, b) => a + b, 0) / n; return { n, m, sd: n > 1 ? Math.sqrt(vs.reduce((a, b) => a + (b - m) * (b - m), 0) / (n - 1)) : 0 }; }

  // ───────────── what is drawn: kept between cursor moves ─────────────
  plEt(c, p, sp) {
    const D = this.plD(c, p); D.etc = D.etc || {}; if (D.etc[sp.id] !== undefined) return D.etc[sp.id];
    const xs = sp.kind === 'rpm' ? D.r : sp.kind === 'kmh' ? D.kmh : D.mph, n = D.n; let v = null;
    if (xs[0] <= sp.a && xs[n - 1] >= sp.b && sp.b > sp.a) { const at = x => { let i = 1; while (i < n - 1 && xs[i] < x) i++; return D.t[i - 1] + (x - xs[i - 1]) / (xs[i] - xs[i - 1]) * (D.t[i] - D.t[i - 1]); }; v = at(sp.b) - at(sp.a); }
    return (D.etc[sp.id] = v);
  }
  plEtList(c) { const S = this.PL(c); if (!S.ets) S.ets = [{ id: 'fats', kind: 'rpm', a: 4200, b: 6500, label: 'FATS (4,200–6,500 RPM)' }, { id: 'm6090', kind: 'mph', a: 60, b: 90, label: '60–90 mph' }, { id: 'm60130', kind: 'mph', a: 60, b: 130, label: '60–130 mph' }, { id: 'k100200', kind: 'kmh', a: 100, b: 200, label: '100–200 km/h' }]; return S.ets; }
  plGeom(c) {
    const S = this.PL(c), DT = this.plData(c), C = this.plCat(c), EP = this.plEP(), CP = this.plCP(), panes = this.plPanes(c), sets = S.mode === 'sets', lg = S.mode === 'log', SL = sets ? this.plSets(c) : [];
    const sig = JSON.stringify([c.id, DT.key, S.mode, S.sel, S.lsel, panes, S.x, S.units, S.basis, S.corr, S.loss, S.smooth, S.band, S.raw, S.sgear, S.sgood, SL.map(s => [s.id, s.ci, s.revs, s.folders])]);
    if (this._plg && this._plg.sig === sig) return this._plg;
    let ents;
    if (sets) ents = SL.map(s => ({ set: s, color: EP[s.ci % 6] })).filter(e => this.plSetPulls(c, e.set).length);
    else if (lg) ents = S.lsel.map(id => DT.lIx[id]).filter(Boolean).map((L, i) => ({ log: L, color: EP[i % 6] }));
    else ents = S.sel.map(id => DT.pIx[id]).filter(Boolean).map((p, i) => ({ p, color: EP[i % 6] }));
    const single = ents.length === 1, one = single && !sets && !lg, xk = sets ? 'rpm' : lg ? 'time' : S.x, NONE = 'display:none';
    ents.forEach(e => { if (e.log) e.x = this.plLogD(c, e.log).t; else if (e.p) { const D = this.plD(c, e.p); e.x = xk === 'time' ? D.t : xk === 'speed' ? (S.units === 'metric' ? D.kmh : D.mph) : D.r; } });
    let x0 = Infinity, x1 = -Infinity;
    if (sets) ents.forEach(e => { const st = this.plSetStat(c, e.set, 'whp'); if (!st) return; st.mean.forEach((m, i) => { if (m == null) return; const r = st.x0 + i * 40; if (r < x0) x0 = r; if (r > x1) x1 = r; }); });
    else ents.forEach(e => { if (e.x[0] < x0) x0 = e.x[0]; if (e.x[e.x.length - 1] > x1) x1 = e.x[e.x.length - 1]; });
    if (!(x1 > x0)) { x0 = 2000; x1 = 6500; }
    const X = x => (x - x0) / (x1 - x0) * 1000, XP = x => (X(x) / 10).toFixed(2), DASH = ['', '7 5', '2 5', '10 4 2 4'], arr = (e, id) => (e.log ? this.plLogArr(c, e.log, id) : this.plArr(c, e.p, id));
    const xt = []; let xdp = 0;
    if (xk === 'rpm') { const st = (x1 - x0) > 2600 ? 500 : 250; for (let r = Math.ceil(x0 / st) * st; r <= x1; r += st) xt.push(r); }
    else { const raw = (x1 - x0) / 8, b = Math.pow(10, Math.floor(Math.log10(raw))), st = [1, 2, 5, 10].find(m => m * b >= raw) * b; xdp = st < 1 ? 1 : 0; for (let v = Math.ceil(x0 / st - 1e-9) * st; v <= x1 + 1e-9; v += st) xt.push(Math.abs(v) < 1e-9 ? 0 : v); }
    const mono = "font:500 11px/12px 'JetBrains Mono',monospace;font-variant-numeric:tabular-nums;white-space:nowrap;";
    const G = { sig, ents, single, one, xk, x0, x1, X, XP, xt, xdp, mono };
    G.panes = panes.map((pn, pi) => {
      const all = this.plKeys(c, pn.L).map(k => Object.assign({ side: 'L' }, k)).concat(this.plKeys(c, pn.R).map(k => Object.assign({ side: 'R' }, k)));
      let slot = 0;
      all.forEach((k, i) => { k.knock = k.fam ? k.fam === C.role.kf : k.kid === 'krmax'; k.c1 = k.knock ? '#EF6157' : single ? CP[slot++ % CP.length] : '#B4ADC6'; k.dash = k.fam ? '' : DASH[i % 4]; k.idx = i; k.cv = this.plConv(c, k.ids[0]); });
      const dom = { L: [Infinity, -Infinity], R: [Infinity, -Infinity] }, lines = [], bands = [], peak = { L: false, R: false };
      const grow = (sd, v) => { if (v < dom[sd][0]) dom[sd][0] = v; if (v > dom[sd][1]) dom[sd][1] = v; };
      all.forEach(k => k.ids.forEach((id, mi) => {
        const cv = this.plConv(c, id), w0 = k.fam ? 1.3 : k.idx === 0 && k.side === 'L' ? 2.2 : 1.85;
        if (sets) ents.forEach(e => {
          const st = this.plSetStat(c, e.set, id); if (!st) return;
          if (S.raw) st.src.forEach(s => { const pts = []; for (let i = 0; i < s.a.length; i++) { const r = s.p.x0 + i * 40; if (r < x0 || r > x1) continue; const v = s.a[i] * cv.f + cv.o; pts.push([r, v]); grow(k.side, v); } lines.push({ k, color: k.knock ? '#EF6157' : e.color, pts, w: 1, o: 0.3, dash: '', raw: true }); });
          const pts = [], up = [], dn = [];
          for (let i = 0; i < st.n; i++) { const r = st.x0 + i * 40, m = st.mean[i]; if (m == null || r < x0 || r > x1) { pts.push(null); continue; } const v = m * cv.f + cv.o, s = st.sd[i] * Math.abs(cv.f); pts.push([r, v]); grow(k.side, v); if (S.band && s > 0) { up.push([r, v + s]); dn.push([r, v - s]); grow(k.side, v + s); grow(k.side, v - s); } }
          lines.push({ k, id, e, cv, st, color: k.knock ? '#EF6157' : single ? k.c1 : e.color, pts, w: 2, o: 1, dash: k.dash });
          if (S.band && up.length > 1) bands.push({ k, color: k.knock ? '#EF6157' : single ? k.c1 : e.color, up, dn });
        });
        else ents.forEach(e => {
          const a = arr(e, id); if (!a) return; const pts = new Array(a.length);
          for (let i = 0; i < a.length; i++) { const v = a[i] * cv.f + cv.o; pts[i] = [e.x[i], v]; grow(k.side, v); }
          lines.push({ k, id, e, a, cv, color: k.knock ? '#EF6157' : single ? k.c1 : e.color, pts, w: w0, o: k.fam && single ? Math.max(0.55, 0.95 - mi * 0.08) : 1, dash: k.dash });
          if (one && /^(whp|chp|wtq|ctq)$/.test(id)) peak[k.side] = true;
        });
      }));
      lines.sort((a, b) => (a.raw ? 0 : 1) - (b.raw ? 0 : 1));
      const ax = { L: null, R: null }, rng = {};
      ['L', 'R'].forEach(sd => { let lo = dom[sd][0], hi = dom[sd][1]; if (lo === Infinity) return; if (all.some(k => k.side === sd && k.knock) && hi <= 1e-9) { hi = 0; lo = Math.min(lo, -3); } if (lo >= 0 && lo < hi * 0.45) lo = 0; if (hi <= 0 && hi > lo * 0.45) hi = 0; if (hi - lo < 1e-9) { hi += 1; lo -= lo >= 1 ? 1 : lo > 0 ? lo : 1; } if (peak[sd]) hi += (hi - lo) * 0.08; rng[sd] = [lo, hi]; });
      if (rng.L && rng.R) { let bt = null; [4, 5, 3, 6].forEach(n => { const l = this.plNice(rng.L[0], rng.L[1], n), r = this.plNice(rng.R[0], rng.R[1], n), sc = (l.y1 - l.y0) / (rng.L[1] - rng.L[0] || 1) + (r.y1 - r.y0) / (rng.R[1] - rng.R[0] || 1); if (!bt || sc < bt.sc - 1e-9) bt = { sc, l, r }; }); ax.L = bt.l; ax.R = bt.r; }
      else { if (rng.L) ax.L = this.plNice(rng.L[0], rng.L[1], 0); if (rng.R) ax.R = this.plNice(rng.R[0], rng.R[1], 0); }
      const Y = (v, a) => 100 - (v - a.y0) / (a.y1 - a.y0) * 100;
      const path = (pts, a) => { let s = '', pen = false; for (let j = 0; j < pts.length; j++) { const q = pts[j]; if (!q) { pen = false; continue; } s += (pen ? 'L' : 'M') + X(q[0]).toFixed(1) + ' ' + Y(q[1], a).toFixed(2); pen = true; } return s; };
      const traces = lines.filter(l => ax[l.k.side]).map(l => ({ d: path(l.pts, ax[l.k.side]), c: l.color, w: l.w, dash: l.dash, o: l.o }));
      const bandVM = bands.filter(b => ax[b.k.side]).map(b => { const a = ax[b.k.side]; return { d: path(b.up, a) + path(b.dn.slice().reverse(), a).replace('M', 'L') + 'Z', c: b.color }; });
      const ga = ax.L || ax.R; let grid = ''; if (ga) ga.ticks.forEach(t => { grid += 'M0 ' + Y(t, ga).toFixed(2) + 'H1000'; }); xt.forEach(r => { grid += 'M' + X(r).toFixed(1) + ' 0V100'; });
      const tint = sd => { const ks = all.filter(k => k.side === sd); return single && ks.length === 1 ? ks[0].c1 : '#8C85A0'; };
      const tk = (sd, pos) => (ax[sd] ? ax[sd].ticks.map(t => ({ t: this.plFmt(t, ax[sd].dp), s: 'position:absolute;' + pos + ':8px;top:' + Y(t, ax[sd]).toFixed(2) + '%;transform:translateY(-50%);' + mono + 'color:' + tint(sd) })) : []);
      // one pull: a ring on peak power and peak torque, and the 5,252 rpm crossing when both share an axis
      const marks = []; let ref = '';
      if (one) { let hp = null, ht = null;
        lines.forEach(l => { if (!/^(whp|chp|wtq|ctq)$/.test(l.id) || !ax[l.k.side]) return; if (l.id === 'whp' || l.id === 'chp') hp = l.k.side; else ht = l.k.side; let bi = 0; l.pts.forEach((q, i) => { if (q[1] > l.pts[bi][1]) bi = i; }); const q = l.pts[bi], top = Y(q[1], ax[l.k.side]).toFixed(2);
          marks.push({ ring: 'position:absolute;left:' + XP(q[0]) + '%;top:' + top + '%;width:9px;height:9px;margin:-4.5px 0 0 -4.5px;box-sizing:border-box;border-radius:50%;border:2px solid ' + l.color + ';background:#0B0914;pointer-events:none', ls: 'position:absolute;left:' + XP(q[0]) + '%;top:' + top + "%;transform:translate(-50%,-22px);font:600 11px/12px 'JetBrains Mono',monospace;color:" + l.color + ';white-space:nowrap;pointer-events:none', t: this.plFmt(q[1], 1) }); });
        if (xk === 'rpm' && S.units !== 'metric' && hp && hp === ht && x0 < 5252 && x1 > 5252) { ref = 'M' + X(5252).toFixed(1) + ' 0V100'; marks.push({ ring: NONE, ls: 'position:absolute;left:' + XP(5252) + "%;bottom:4px;transform:translateX(6px);font:500 10.5px/12px 'JetBrains Mono',monospace;color:#8C85A0;white-space:nowrap;pointer-events:none", t: '5252' }); } }
      return { pn, pi, all, lines, ax, Y, traces, bands: bandVM, grid, lt: tk('L', 'right'), rt: tk('R', 'left'), marks, ref };
    });
    return (this._plg = G);
  }
  plSpark(c, id) {
    const S = this.PL(c), DT = this.plData(c), p = DT.pIx[(S.sel || [])[0]] || DT.pulls.find(x => x.q === 'Good') || DT.pulls[0]; if (!p) return '';
    const D = this.plD(c, p); D.sp = D.sp || {}; if (D.sp[id] !== undefined) return D.sp[id];
    const a = this.plArr(c, p, id); let d = '';
    if (a && a.length > 3) { let lo = Infinity, hi = -Infinity; a.forEach(v => { if (v < lo) lo = v; if (v > hi) hi = v; }); const n = a.length, k = Math.max(1, Math.floor(n / 28)); for (let i = 0, j = 0; i < n; i += k, j++) d += (j ? 'L' : 'M') + (i / (n - 1) * 56).toFixed(1) + ' ' + (hi - lo > 1e-9 ? 16 - (a[i] - lo) / (hi - lo) * 14 : 9).toFixed(1); }
    return (D.sp[id] = d);
  }
  plDom(sel, how) { if (typeof document === 'undefined') return; setTimeout(() => { try { const el = document.querySelector(sel); if (el) how(el); } catch (e) { /* the artboard may not expose its document */ } }, 30); }

  // ───────────── the screen ─────────────
  plOff() { const f = () => {}, z = { cls: '', on: 'false', t: '', go: f, dis: true }; return { show: false, modes: [], gears: [], sgears: [], groups: [], sets: [], views: [], rows: [], tmap: [], panes: [], xt: [], kpis: [], ets: [], cmp: [], scmp: [], expItems: [], xItems: [], setup: [], auto: z, tnew: z, pk: { wrap: 'display:none', title: '', meta: '', cats: [], items: [] } }; }
  plVM(c) {
    const S = this.PL(c), DT = this.plData(c), C = this.plCat(c), EP = this.plEP(), A = fn => this.act((db, e) => fn(e)), V = this.plOff(), NONE = 'display:none';
    const sets = S.mode === 'sets', lg = S.mode === 'log', met = S.units === 'metric', crank = S.basis === 'crank', vis = DT.groups.filter(g => !g.set), flat = g => [].concat(...g.logs.map(L => L.pulls));
    const best = ps => ps.slice().sort((a, b) => (b.q === 'Good' ? 1 : 0) - (a.q === 'Good' ? 1 : 0) || (b.r1 - b.r0) - (a.r1 - a.r0))[0];
    // first visit: the two newest groups open, the best third-gear pull of the newest plotted
    if (!S.open) { S.open = {}; vis.slice(0, 2).forEach(g => { S.open[g.id] = true; }); }
    if (!S.sel) { const all = vis[0] ? flat(vis[0]) : [], g3 = all.filter(p => p.gear === 3), b = best(g3.length ? g3 : all); S.sel = b ? [b.id] : []; }
    if (!S.lsel) S.lsel = vis[0] ? [vis[0].logs[0].id] : [];
    S.sel = S.sel.filter(id => DT.pIx[id]); S.lsel = S.lsel.filter(id => DT.lIx[id]);
    const panes = this.plPanes(c), close = () => { S.chOpen = false; S.menu = null; S.picker = null; }, CB = 'width:16px;height:16px;margin:0;flex:none;cursor:pointer;accent-color:var(--ac)';
    V.show = true;

    // the data panel
    V.panelOpen = S.panel; V.panelShut = !S.panel; V.togglePanel = A(() => { S.panel = !S.panel; });
    V.modes = [['pulls', 'Pulls'], ['sets', 'Sets'], ['log', 'Full log']].map(m => ({ label: m[1], t: 'pl:mode:' + m[0], on: String(S.mode === m[0]), cls: 'xsg' + (S.mode === m[0] ? ' on' : ''), go: A(() => { if (S.mode === m[0]) return; if (S.mode === 'sets' || m[0] === 'sets') S.panes = null; S.mode = m[0]; close(); S.setup = false; }) }));
    V.isPulls = !sets && !lg; V.isSets = sets; V.isLog = lg; V.hasList = !sets;
    V.stripLabel = sets ? 'Sets · ' + this.plSets(c).length : lg ? 'Logs · ' + S.lsel.length : 'Pulls · ' + S.sel.length;
    const show = p => (!S.gear || p.gear === S.gear) && (!S.good || p.q === 'Good'), gp = (cur, set, t) => [0, 2, 3, 4, 5].map(g => ({ label: g ? this.plOrd(g) : 'All', t: 'pl:' + t + ':' + g, on: String(cur === g), cls: 'xgp' + (cur === g ? ' on' : ''), go: A(() => set(g)) }));
    V.gears = gp(S.gear, g => { S.gear = g; }, 'gear'); V.good = S.good; V.toggleGood = A(() => { S.good = !S.good; });
    const dot = col => 'display:inline-block;width:8px;height:8px;border-radius:50%;flex:none;background:' + col, QC = { Good: '#B8F516', Incomplete: '#F9B925', Short: '#8C85A0', Noisy: '#EF6157' };
    const pw = this.plConv(c, crank ? 'chp' : 'whp'), tw = this.plConv(c, crank ? 'ctq' : 'wtq'), ow = this.plConv(c, crank ? 'whp' : 'chp'), bw = this.plConv(c, 'boostA'), many = S.sel.length > 1;
    const rowSt = on => 'cursor:pointer;color:' + (on ? '#F7F3FF' : '#B4ADC6'), cbx = (on, idx, n) => 'width:16px;height:16px;margin:2px 0 0;flex:none;cursor:pointer;accent-color:' + (on && n > 1 ? EP[idx % 6] : 'var(--ac)');
    if (lg) V.groups = vis.map(g => ({ rev: g.label, date: g.rev ? ' · ' + g.date : '', meta: g.rev ? g.logs.filter(L => S.lsel.indexOf(L.id) >= 0).length + ' of ' + g.logs.length + ' selected' : g.logs.length + ' CSV', open: true, openS: 'true', caret: '', t: 'pl:lgrp:' + g.id, toggle: A(() => {}), hasNote: false, note: '',
      rows: g.logs.map(L => { const idx = S.lsel.indexOf(L.id), on = idx >= 0; return { on, t: 'pl:log:' + L.id, title: L.name, sub: L.when, when: '', peak: '', q: '', dot: NONE, cb: cbx(on, idx, S.lsel.length), style: rowSt(on), toggle: A(() => { const i = S.lsel.indexOf(L.id); if (i >= 0) S.lsel.splice(i, 1); else S.lsel.push(L.id); }) }; }) }));
    else if (!sets) V.groups = vis.map(g => {
      const all = flat(g), ps = all.filter(show), open = !!S.open[g.id], hidden = all.length - ps.length;
      return { rev: g.label, date: g.rev ? ' · ' + g.date : '', meta: g.logs.length + (g.logs.length === 1 ? ' log' : ' logs') + ' · ' + ps.length + (ps.length === 1 ? ' pull' : ' pulls'), open, openS: String(open), caret: open ? '▾' : '▸', t: 'pl:grp:' + g.id, toggle: A(() => { S.open[g.id] = !S.open[g.id]; }),
        hasNote: open && hidden > 0, note: hidden + (hidden === 1 ? ' other pull' : ' other pulls') + ' hidden by the filters',
        rows: open ? ps.map(p => { const idx = S.sel.indexOf(p.id), on = idx >= 0, st = this.plStat(c, p);
          return { on, t: 'pl:pull:' + p.id, title: 'Pull ' + p.n + ' · ' + this.plOrd(p.gear), sub: this.plFmt(p.r0, 0) + '–' + this.plFmt(p.r1, 0) + ' rpm · ' + this.plFmt(st.dur, 1) + 's', when: p.log.when, peak: this.plFmt(st.pk * pw.f, 0) + ' ' + pw.unit, q: p.q, dot: dot(QC[p.q]), cb: cbx(on, idx, S.sel.length), style: rowSt(on),
            toggle: A(() => { const i = S.sel.indexOf(p.id); if (i >= 0) S.sel.splice(i, 1); else S.sel.push(p.id); }) }; }) : [] };
    });
    V.pickBest = A(() => { const ids = []; vis.forEach(g => { if (S.open[g.id]) g.logs.forEach(L => { const b = best(L.pulls.filter(show)); if (b) ids.push(b.id); }); }); S.sel = ids.slice(0, 6); });
    V.clearSel = A(() => { S.sel = []; }); V.logsK = 'Car logs (' + S.lsel.length + ')'; V.logAll = A(() => { S.lsel = [].concat(...vis.map(g => g.logs.map(L => L.id))).slice(0, 6); }); V.logClear = A(() => { S.lsel = []; });
    V.canAdd = !sets; V.addCsv = A(() => { S.ext = Math.min(3, S.ext + 1); S.open.x = true; });
    const SL = this.plSets(c), revN = c.revs.filter(r => r.logs > 0).map(r => r.n).sort((a, b) => b - a);
    if (sets) V.sets = SL.map((s, i) => {
      const ps = this.plSetPulls(c, s), nl = new Set(ps.map(p => p.log.id)).size, col = EP[s.ci % 6], ed = S.edit === s.id, rn = S.ren === s.id, T = 'pl:set:' + s.id + ':';
      const src = [s.revs.slice().sort((a, b) => a - b).map(n => this.R(n)).join(', '), s.folders ? s.folders + (s.folders === 1 ? ' folder' : ' folders') : ''].filter(Boolean).join(' · ');
      return { name: s.name, ren: rn, notRen: !rn, base: i === 0, canRm: i > 0 && SL.length > 2, sw: 'width:10px;height:10px;flex:none;background:' + col, box: 'padding:12px 14px;border:1px solid ' + (ed ? col + '8C' : 'rgba(255,255,255,.1)') + ';background:rgba(255,255,255,.025)',
        count: ps.length ? nl + (nl === 1 ? ' log' : ' logs') + ' · ' + ps.length + ' pulls used' : src ? 'No pulls pass the filter' : 'No sources yet', src, editL: ed ? 'Done editing' : 'Edit sources', renL: rn ? 'Done' : 'Rename', te: T + 'edit', tr: T + 'ren', tn: T + 'name', trm: T + 'rm', tf: T + 'folder', rmA: 'Remove ' + s.name,
        edit: A(() => { S.edit = ed ? null : s.id; }), rename: A(() => { S.ren = rn ? null : s.id; }), setName: A(e => { s.name = e.target.value; }), remove: A(() => { S.sets = S.sets.filter(x => x !== s); }), addFolder: A(() => { s.folders = Math.min(2, (s.folders || 0) + 1); }), editing: ed,
        revs: revN.map(n => { const on = s.revs.indexOf(n) >= 0; return { label: this.R(n), t: T + 'r' + n, on: String(on), cls: 'xgp bd' + (on ? ' on' : ''), go: A(() => { s.revs = on ? s.revs.filter(x => x !== n) : s.revs.concat([n]); }) }; }) };
    });
    V.noAddSet = SL.length >= 6; V.setCount = SL.length + ' of 6';
    V.addSet = A(() => { if (S.sets.length >= 6) return; const used = S.sets.map(s => s.ci), ci = [0, 1, 2, 3, 4, 5].find(i => used.indexOf(i) < 0), id = 's' + (++S.seq); S.sets.push({ id, name: 'Set ' + 'ABCDEF'[S.sets.length], ci, revs: [], folders: 0 }); S.edit = id; });
    V.band = S.band; V.raw = S.raw; V.toggleBand = A(() => { S.band = !S.band; }); V.toggleRaw = A(() => { S.raw = !S.raw; });
    V.usedText = (S.sgear ? this.plOrd(S.sgear) + ' gear' : 'All gears') + ' · ' + (S.sgood ? 'good pulls only' : 'every pull'); V.usedL = S.usedOpen ? 'Done' : 'Change'; V.usedOpen = S.usedOpen; V.toggleUsed = A(() => { S.usedOpen = !S.usedOpen; });
    V.sgears = gp(S.sgear, g => { S.sgear = g; }, 'sgear'); V.sgood = S.sgood; V.toggleSgood = A(() => { S.sgood = !S.sgood; });

    // the command bar
    const names = { dyno: 'Dyno', boost: 'Boost', fuel: 'Fueling', ign: 'Ignition' }, edited = this.plEdited(c), onPlot = {}; panes.forEach(p => p.L.concat(p.R).forEach(id => { onPlot[id] = 1; }));
    V.views = Object.keys(names).map(id => ({ label: names[id], t: 'pl:view:' + id, on: String(S.view === id), cls: 'xvt' + (S.view === id ? ' on' : ''), mark: S.view === id && edited ? '•' : '', go: A(() => { S.view = id; S.panes = null; S.picker = null; }) }));
    V.edited = edited; V.resetView = A(() => { S.panes = null; S.picker = null; });
    V.chCount = Object.keys(onPlot).length + ' of ' + C.ch.length; V.chOpen = S.chOpen; V.chS = String(S.chOpen); V.chCls = 'xsel' + (S.chOpen ? ' on' : '');
    V.toggleCh = A(() => { const o = !S.chOpen; close(); S.setup = false; S.chOpen = o; S.cq = ''; S.hi = 0; if (o) this.plDom('[data-t="pl:cq"]', el => el.focus()); });
    V.readout = (crank ? 'Crank' : 'Wheel') + ' · ' + { none: 'Uncorrected', sae: 'SAE J1349', std: 'STD J607' }[S.corr] + ' · ' + (met ? 'Metric' : 'Imperial');
    V.setupOpen = S.setup; V.setupS = String(S.setup); V.setupCls = 'xsel' + (S.setup ? ' on' : ''); V.toggleSetup = A(() => { const o = !S.setup; close(); S.setup = o; });
    V.expOpen = S.menu === 'export'; V.expS = String(V.expOpen); V.toggleExport = A(() => { const o = S.menu !== 'export'; close(); S.menu = o ? 'export' : null; });
    const slug = c.name.replace(/[^A-Za-z0-9_-]/g, '_');
    V.expItems = [['csv', 'Export summary CSV', slug + (sets ? '_cohort_comparison.csv' : '_dyno_pulls.csv')], ['png', 'Export chart PNG', slug + '_' + names[S.view].toLowerCase() + '.png']].map(x => ({ label: x[1], t: 'pl:exp:' + x[0], go: this.act(db => { S.menu = null; db.dlg = { kind: 'info', title: x[1], rows: [x[2]] }; }) }));
    V.closePops = A(close); V.shade = S.chOpen || !!S.menu || !!S.picker;

    // the Channels dropdown: a filter, the channels by category, and where a tick lands
    V.cq = S.cq; V.onCq = A(e => { S.cq = e.target.value; S.hi = 0; }); V.onCqKey = () => {}; V.noRows = false; V.noText = '';
    if (S.chOpen) {
      const q = S.cq.trim().toLowerCase(), n = q.length, list = [];
      C.ch.forEach(x => { const sym = x.sym.toLowerCase(), al = (x.alias || '').toLowerCase(), i = q ? sym.indexOf(q) : -1, j = q ? al.indexOf(q) : -1; let sc = -1;
        if (!q) sc = 0; else if (i === 0) sc = 0; else if (i > 0) sc = 1; else if (j === 0) sc = 2; else if (j > 0) sc = 3; else if (this.plUnit(c, x.id).toLowerCase() === q) sc = 4; else if (C.cats[x.cat].toLowerCase().indexOf(q) >= 0) sc = 5;
        if (sc >= 0) list.push({ x, sc, i, j }); });
      if (q) list.sort((a, b) => a.sc - b.sc || a.x.sym.length - b.x.sym.length);
      const rows = [], chans = [];
      C.cats.forEach((name, ci) => { const inC = list.filter(m => m.x.cat === ci); if (!inC.length) return; rows.push({ head: true, row: false, label: name, count: inC.filter(m => onPlot[m.x.id]).length + ' / ' + inC.length }); inC.forEach(m => { chans.push(m); rows.push(m); }); });
      const hi = Math.max(0, Math.min(chans.length - 1, S.hi)), top = chans[hi] ? chans[hi].x : null, sug = S.target === 'auto' && top && !this.plWhere(c, top.id) ? this.plAuto(c, top) : null;
      V.rows = rows.map(m => { if (m.head) return m; const x = m.x, w = this.plWhere(c, x.id), k = chans.indexOf(m), sh = m.i >= 0, ah = !sh && m.j >= 0, al = x.alias || '', t = w ? null : this.plTarget(c, x);
        return { head: false, row: true, on: !!w, t: 'pl:ch:' + x.id, hiS: k === hi ? '1' : '0', cb: CB, style: k === hi ? 'background:rgba(var(--acr),.15)' : '', pre: sh ? x.sym.slice(0, m.i) : x.sym, hit: sh ? x.sym.slice(m.i, m.i + n) : '', post: sh ? x.sym.slice(m.i + n) : '', apre: ah ? al.slice(0, m.j) : al, ahit: ah ? al.slice(m.j, m.j + n) : '', apost: ah ? al.slice(m.j + n) : '',
          unit: this.plUnit(c, x.id), loc: w ? 'On ' + this.plLoc(w) : t === 'new' ? '→ New pane' : '→ ' + this.plLoc(t), ls: 'display:block;font-size:10.5px;line-height:14px;margin-top:1px;color:' + (w ? '#B4ADC6' : '#8C85A0'), toggle: A(() => { S.hi = k; this.plAddFromList(c, x); }) }; });
      V.onCqKey = e => { const k = e.key, mv = k === 'ArrowDown' || k === 'ArrowUp'; if (!mv && k !== 'Enter' && k !== 'Escape' && !(k === ' ' && !S.cq)) return; e.preventDefault();
        this.act(() => { if (k === 'ArrowDown') S.hi = Math.min(chans.length - 1, hi + 1); else if (k === 'ArrowUp') S.hi = Math.max(0, hi - 1); else if (k === 'Escape') S.chOpen = false; else if (chans[hi]) this.plAddFromList(c, chans[hi].x); })();
        if (mv) this.plDom('[data-hi="1"]', el => el.scrollIntoView({ block: 'nearest' })); };
      const units = ids => { const u = []; ids.forEach(id => { const x = this.plUnit(c, id) || '–'; if (u.indexOf(x) < 0) u.push(x); }); return u.length ? u[0] + (u.length > 1 ? ' +' + (u.length - 1) : '') : 'Empty'; };
      const cell = (p, sd) => { const id = p + ',' + sd, on = S.target === id, hint = sug && sug !== 'new' && sug.p === p && sug.s === sd; return { cls: 'xtc' + (on ? ' on' : hint ? ' hint' : ''), label: units(panes[p][sd]), t: 'pl:to:' + p + sd, aria: 'Pane ' + (p + 1) + (sd === 'L' ? ' left axis' : ' right axis'), go: A(() => { S.target = id; }) }; };
      V.tmap = panes.map((p, i) => ({ label: 'P' + (i + 1), l: cell(i, 'L'), r: cell(i, 'R') }));
      V.auto = { cls: 'xtc wide' + (S.target === 'auto' ? ' on' : ''), go: A(() => { S.target = 'auto'; }) };
      V.tnew = { cls: 'xtc wide' + (S.target === 'new' ? ' on' : sug === 'new' ? ' hint' : ''), go: A(() => { S.target = 'new'; }), dis: panes.length >= 4 };
      V.noRows = !chans.length; V.noText = 'No channel matches “' + S.cq + '”.';
    }

    // the chart
    const G = this.plGeom(c), ents = G.ents, single = G.single, one = G.one, empty = !ents.length, X = G.X, XP = G.XP;
    const snap = G.xk === 'rpm' ? 40 : G.xk === 'time' ? 0.1 : 0.5, snapX = f => Math.max(G.x0, Math.min(G.x1, Math.round((G.x0 + f * (G.x1 - G.x0)) / snap) * snap)), xc = snapX(S.cur);
    const at = (xs, x) => { const n = xs.length; if (x < xs[0] - snap || x > xs[n - 1] + snap) return -1; let lo = 0, hi = n - 1; while (hi - lo > 1) { const m = (lo + hi) >> 1; if (xs[m] <= x) lo = m; else hi = m; } return x - xs[lo] <= xs[hi] - x ? lo : hi; };
    ents.forEach(e => { e.ci = e.x ? at(e.x, xc) : -1; });
    const valAt = l => { if (l.st) { const i = Math.round((xc - l.st.x0) / 40); return i >= 0 && i < l.st.n && l.st.mean[i] != null ? [l.st.mean[i] * l.cv.f + l.cv.o, l.st.sd[i] * Math.abs(l.cv.f)] : null; } const i = l.e.ci; return i >= 0 && i < l.a.length ? [l.a[i] * l.cv.f + l.cv.o] : null; };
    let W = 1440; try { if (typeof window !== 'undefined' && window.innerWidth) W = window.innerWidth; } catch (e) { /* headless */ }
    const budget = Math.max(360, W - 248 - (S.panel ? 300 : 44) - 40 - 150), SW = col => 'display:inline-block;width:8px;height:8px;margin-right:5px;background:' + col, ks = {};
    const pick = (pi, sd, cat) => A(() => { const o = S.picker && S.picker.p === pi && S.picker.s === sd && !cat; close(); S.setup = false; S.picker = o ? null : { p: pi, s: sd }; S.pq = ''; S.pcat = cat || 'all'; });
    V.panes = G.panes.map(g => {
      const pi = g.pi, ax = g.ax, vm = { label: 'P' + (pi + 1), traces: g.traces, bands: g.bands, grid: g.grid, lt: g.lt, rt: g.rt, marks: g.marks, ref: g.ref };
      const keyVM = k => {
        if (!ks[k.kid]) ks[k.kid] = k;
        const m0 = C.ix[k.ids[0]], name = k.fam ? this.plFamLabel(c, k.fam, k.ids) : m0.sym, dp = k.cv.dp, ls = g.lines.filter(l => l.k === k && !l.raw); let vals = [];
        if (sets) vals = ents.map(e => { const l = ls.find(x => x.e === e), v = l && valAt(l); return { sw: single ? NONE : SW(e.color), t: v ? this.plFmt(v[0], dp) + ' ±' + this.plFmt(v[1], dp) : '–' }; });
        else if (k.fam) { if (ents.length) { let lo = Infinity, hi = -Infinity; ls.filter(l => l.e === ents[0]).forEach(l => { const v = valAt(l); if (!v) return; if (v[0] < lo) lo = v[0]; if (v[0] > hi) hi = v[0]; }); if (lo !== Infinity) vals = [{ sw: single ? NONE : SW(ents[0].color), t: this.plFmt(lo, dp) + '–' + this.plFmt(hi, dp) }]; } }
        else if (ents.length <= 3) vals = ents.map(e => { const l = ls.find(x => x.e === e), v = l && valAt(l); return { sw: single ? NONE : SW(e.color), t: v ? this.plFmt(v[0], dp) : '–' }; });
        let w = 16 + 18 + 6 + name.length * 7.3 + (k.cv.unit ? 6 + k.cv.unit.length * 6.7 : 0); vals.forEach(v => { w += 6 + (v.sw === NONE ? 0 : 13) + v.t.length * 7.3; });
        return { svs: 'flex:none', name, unit: k.cv.unit || '', vals, c: k.c1, sw: k.fam ? 1.5 : 2, dash: k.dash, title: k.fam ? name + ' · ' + k.ids.length + ' channels' : (m0.alias || m0.sym), rm: 'Remove ' + name, w, t: 'pl:key:' + pi + ':' + k.kid, tx: 'pl:keyx:' + pi + ':' + k.kid, open: pick(pi, k.side), remove: A(() => { this.plToggleCh(c, pi, k.side, k.ids, false); }) };
      };
      let lk = g.all.filter(k => k.side === 'L').map(keyVM), rk = g.all.filter(k => k.side === 'R').map(keyVM), ml = 0, mr = 0; const sum = a => a.reduce((s, k) => s + k.w + 4, 0);
      while (sum(lk) + sum(rk) > budget && (lk.length > 1 || rk.length > 1)) { if ((sum(lk) >= sum(rk) && lk.length > 1) || rk.length <= 1) { lk = lk.slice(0, -1); ml++; } else { rk = rk.slice(0, -1); mr++; } }
      const more = (n, sd) => { const open = pick(pi, sd, 'sel'); return { svs: NONE, name: '+' + n, unit: '', vals: [], c: 'none', sw: 0, dash: '', title: n + ' more on this axis', rm: 'Edit axis', w: 40, t: 'pl:more:' + pi + sd, tx: 'pl:morex:' + pi + sd, open, remove: open }; };
      if (ml) lk.push(more(ml, 'L')); if (mr) rk.push(more(mr, 'R'));
      vm.lk = lk; vm.rk = rk; vm.addLt = g.pn.L.length ? '+' : '+ Left axis'; vm.addRt = g.pn.R.length ? '+' : '+ Right axis'; vm.addLa = 'Add channels to pane ' + (pi + 1) + ', left axis'; vm.addRa = 'Add channels to pane ' + (pi + 1) + ', right axis';
      vm.addL = pick(pi, 'L'); vm.addR = pick(pi, 'R'); vm.tl = 'pl:add:' + pi + 'L'; vm.tr = 'pl:add:' + pi + 'R'; vm.rmA = 'Remove pane ' + (pi + 1); vm.trm = 'pl:rmpane:' + pi; vm.rmSt = panes.length > 1 ? '' : 'visibility:hidden';
      vm.remove = A(() => { if (S.panes.length > 1) { S.panes.splice(pi, 1); S.picker = null; } });
      const dots = []; g.lines.forEach(l => { if (l.raw || l.k.fam || !ax[l.k.side]) return; const v = valAt(l); if (!v) return; dots.push({ s: 'position:absolute;left:' + XP(xc) + '%;top:' + g.Y(v[0], ax[l.k.side]).toFixed(2) + '%;width:7px;height:7px;margin:-3.5px 0 0 -3.5px;border-radius:50%;background:' + l.color + ';box-shadow:0 0 0 2px #0B0914;pointer-events:none' }); });
      vm.dots = empty ? [] : dots; vm.cur = empty ? NONE : 'position:absolute;top:0;bottom:0;left:' + XP(xc) + '%;width:1px;margin-left:-0.5px;background:rgba(247,243,255,.38);pointer-events:none';
      vm.aria = 'Pane ' + (pi + 1) + ': ' + g.all.map(k => (k.fam ? this.plFamLabel(c, k.fam, k.ids) : C.ix[k.kid].sym)).join(', ');
      return vm;
    });
    const xu = G.xk === 'rpm' ? ' rpm' : G.xk === 'time' ? ' s' : met ? ' km/h' : ' mph', xdp = G.xk === 'rpm' ? 0 : 1;
    V.empty = empty; V.hasData = !empty; V.emptyText = sets ? 'No sets with pulls yet. Assign sources to a set on the left.' : lg ? 'Nothing plotted. Check a log on the left.' : 'Nothing plotted. Check a pull on the left.';
    V.chartSt = 'flex:1;min-height:0;display:flex;flex-direction:column;position:relative' + (S.picker || S.menu === 'x' ? ';z-index:6' : '');
    V.xt = G.xt.map(r => ({ t: this.plFmt(r, G.xdp), s: 'position:absolute;left:' + XP(r) + '%;top:5px;transform:translateX(-50%);' + G.mono + 'color:#8C85A0' }));
    V.curTag = empty ? NONE : 'position:absolute;left:' + XP(xc) + "%;top:2px;transform:translateX(-50%);padding:2px 7px;border-radius:999px;background:#F7F3FF;color:#0B0816;font:700 11px/13px 'JetBrains Mono',monospace;white-space:nowrap;pointer-events:none";
    V.curLabel = this.plFmt(xc, xdp) + xu; V.range = empty ? '' : this.plFmt(G.x0, xdp) + '–' + this.plFmt(G.x1, xdp) + xu;
    V.noAdd = panes.length >= 4; V.addPane = A(() => { if (S.panes.length < 4) S.panes.push({ L: [], R: [] }); });
    V.onMove = e => { const r = e.currentTarget.getBoundingClientRect(); if (!r.width) return; const f = Math.max(0, Math.min(1, (e.clientX - r.left) / r.width)); if (snapX(f) === xc) return; S.cur = f; this._mv = true; this.setState({ t: this.state.t + 1 }); };
    V.xPick = !sets && !lg; V.xLocked = sets; V.xTime = lg; V.xLabel = { rpm: 'RPM', time: 'Pull time', speed: 'Speed' }[S.x]; V.xOpen = S.menu === 'x'; V.xS = String(V.xOpen); V.toggleX = A(() => { const o = S.menu !== 'x'; close(); S.menu = o ? 'x' : null; });
    V.xItems = [['rpm', 'RPM'], ['time', 'Pull time'], ['speed', 'Speed']].map(x => ({ label: x[1], t: 'pl:x:' + x[0], cls: 'xmi' + (S.x === x[0] ? ' on' : ''), go: A(() => { S.x = x[0]; S.menu = null; }) }));
    V.showRail = one; V.knockPath = ''; V.knockAria = '';
    if (one) { const p = ents[0].p, D = this.plD(c, p), st = this.plStat(c, p), sc = Math.max(6, st.kr); let d = ''; for (let i = 0; i < D.n; i++) if (D.krm[i] < -0.01) d += 'M' + X(ents[0].x[i]).toFixed(1) + ' 100V' + (100 - Math.min(100, -D.krm[i] / sc * 100)).toFixed(1); V.knockPath = d; V.knockAria = st.kr < 0.05 ? 'No knock retard in this pull' : 'Knock retard through the pull, worst ' + this.plFmt(st.kr, 1) + ' degrees'; }

    // the summary: one pull, several pulls, or sets
    const box = i => 'min-width:0;padding:9px 14px 9px;' + (i ? 'border-left:1px solid rgba(255,255,255,.08)' : ''), ETS = this.plEtList(c), short = sp => sp.label.split(' (')[0];
    V.single = one; V.multi = !sets && !lg && ents.length > 1; V.isSetSum = sets && ents.length > 0; V.setHint = sets && !ents.length; V.pwrUnit = pw.unit; V.tqUnit = tw.unit; V.boostUnit = bw.unit; V.hasEt = false; V.etHead = ''; V.noEt = false;
    if (one) {
      const p = ents[0].p, st = this.plStat(c, p), kf = 'fam:' + C.role.kf, ky = id => (ks[id] ? { ks: 'flex:none', kc: ks[id].c1, kd: ks[id].dash } : { ks: NONE, kc: 'none', kd: '' });
      V.kpis = [
        Object.assign({ k: 'Peak power', v: this.plFmt(st.pk * pw.f, 1), u: pw.unit, s: '@ ' + this.plFmt(st.pr, 0) + ' rpm', dot: NONE }, ky(crank ? 'chp' : 'whp')),
        Object.assign({ k: 'Peak torque', v: this.plFmt(st.tq * tw.f, 1), u: tw.unit, s: '@ ' + this.plFmt(st.tr, 0) + ' rpm', dot: NONE }, ky(crank ? 'ctq' : 'wtq')),
        Object.assign({ k: crank ? 'At the wheels' : 'Crank est.', v: this.plFmt(st.pk * ow.f, 0), u: ow.unit, s: this.plFmt(Number(S.loss) || 0, 0) + '% loss' + (C.ix.mafhp ? ' · MAF ' + this.plFmt(st.maf * (met ? 0.7457 : 1), 0) : ''), dot: NONE }, ky('')),
        Object.assign({ k: 'Peak boost', v: this.plFmt(st.bo * bw.f, bw.dp), u: bw.unit, s: this.plOrd(p.gear) + ' gear', dot: NONE }, ky('boostA')),
        Object.assign({ k: 'Knock retard', v: this.plFmt(st.kr, 1) + '°', u: '', s: st.kr < 0.05 ? 'Clean' : st.cyl + (st.cyl === 1 ? ' cyl' : ' cyls'), dot: dot(st.kr < 0.05 ? '#B8F516' : st.kr < 3 ? '#F9B925' : '#EF6157') }, ky(ks[kf] ? kf : 'krmax'))
      ].map((x, i) => Object.assign(x, { box: box(i) }));
      V.ets = ETS.map(sp => [sp, this.plEt(c, p, sp)]).filter(x => x[1] != null).map(x => ({ k: short(x[0]), v: this.plFmt(x[1], 2) + ' s' })); V.noEt = !V.ets.length;
    }
    if (V.multi) {
      const b = this.plStat(c, ents[0].p), et = ETS.find(sp => ents.some(e => this.plEt(c, e.p, sp) != null)); V.hasEt = !!et; V.etHead = et ? short(et) + ' s' : ''; V.cmpN = 'Pull (' + ents.length + ')';
      V.cmp = ents.map((e, i) => { const st = this.plStat(c, e.p), t = et ? this.plEt(c, e.p, et) : null; return { sw: 'display:inline-block;width:10px;height:10px;margin-right:8px;background:' + e.color, name: (e.p.g.rev ? e.p.g.label + ' · ' : '') + 'Pull ' + e.p.n + ' · ' + this.plOrd(e.p.gear), pk: this.plFmt(st.pk * pw.f, 1), tq: this.plFmt(st.tq * tw.f, 1), dl: i ? this.plSgn((st.pk - b.pk) * pw.f, 1) : 'Baseline', bo: this.plFmt(st.bo * bw.f, bw.dp), et: t != null ? this.plFmt(t, 2) : '–', kr: this.plFmt(st.kr, 1) + '°' }; });
    }
    if (V.isSetSum) {
      const et = ETS.find(sp => ents.some(e => this.plSetPulls(c, e.set).some(p => this.plEt(c, p, sp) != null))); V.hasEt = !!et; V.etHead = et ? short(et) + ' s' : '';
      const rs = ents.map(e => { const ps = this.plSetPulls(c, e.set); return { e, n: ps.length, P: this.plMS(ps.map(p => this.plStat(c, p).pk * pw.f)), T: this.plMS(ps.map(p => this.plStat(c, p).tq * tw.f)), E: this.plMS(et ? ps.map(p => this.plEt(c, p, et)).filter(v => v != null) : []) }; });
      const sig = p => (p == null ? '' : 'p = ' + (p < 0.001 ? '<0.001' : p.toFixed(p < 0.01 ? 3 : 2)) + ' · ' + (p < 0.05 ? 'significant' : 'not significant'));
      V.scmp = rs.map((r, i) => { const b = rs[0], dE = i && r.E.m != null && b.E.m != null ? r.E.m - b.E.m : null;
        return { sw: 'width:10px;height:10px;flex:none;background:' + r.e.color, name: r.e.set.name, sub: r.n + (r.n === 1 ? ' pull' : ' pulls') + (S.corr !== 'none' ? ' · SAE data ' + r.n + '/' + r.n : ''), pk: this.plFmt(r.P.m, 1), pks: '±' + this.plFmt(r.P.sd, 1), tq: this.plFmt(r.T.m, 1), tqs: '±' + this.plFmt(r.T.sd, 1),
          dl: i ? this.plSgn(r.P.m - b.P.m, 1) + ' ' + pw.unit : 'Baseline', dls: i ? sig(this.plWelch(b.P, r.P)) : '', dlc: i ? '#F7F3FF' : '#8C85A0', et: r.E.m != null ? this.plFmt(r.E.m, 2) : '–', ets: r.E.n > 1 ? '±' + this.plFmt(r.E.sd, 2) : '', dt: !i ? 'Baseline' : dE == null ? '–' : this.plSgn(dE, 2) + ' s ' + (dE < 0 ? 'faster' : 'slower'), dts: i && dE != null ? sig(this.plWelch(b.E, r.E)) : '' }; });
    }

    // a pane's axis picker
    V.pickerOpen = !!(S.picker && panes[S.picker.p]); V.pq = S.pq; V.onPq = A(e => { S.pq = e.target.value; });
    if (V.pickerOpen) {
      const pk = S.picker, side = pk.s, cur = panes[pk.p][side], N = panes.length, rail = one ? 20 : 0, top = 'calc(' + rail + 'px + (100% - ' + (rail + 56) + 'px) * ' + pk.p + ' / ' + N + ')', below = N === 1 || pk.p <= (N - 1) / 2;
      const q = S.pq.trim().toLowerCase(), match = x => !q || x.sym.toLowerCase().indexOf(q) >= 0 || (x.alias || '').toLowerCase().indexOf(q) >= 0 || this.plUnit(c, x.id).toLowerCase().indexOf(q) >= 0 || C.cats[x.cat].toLowerCase().indexOf(q) >= 0;
      const isOn = id => cur.indexOf(id) >= 0, cat = S.pcat, pool = C.ch.filter(match), shown = pool.filter(x => cat === 'all' || (cat === 'sel' ? isOn(x.id) : x.cat === Number(cat))), items = [];
      const cbtn = (id, label, n) => ({ label, n: String(n), t: 'pl:pcat:' + id, cls: 'xcat' + (cat === id ? ' on' : ''), go: A(() => { S.pcat = id; }) });
      const row = (x, indent, key) => { const w = this.plWhere(c, x.id), here = w && w.p === pk.p && w.s === side; return { head: false, row: true, fam: false, sym: x.sym, alias: x.alias || '', unit: this.plUnit(c, x.id), on: isOn(x.id), t: 'pl:pk:' + key + x.id, loc: w && !here ? this.plLoc(w) : '', spark: this.plSpark(c, x.id), sc: isOn(x.id) ? 'var(--ac)' : '#6B6580', cb: CB, style: indent ? 'padding-left:38px' : '', caret: '', ea: '', tx: '', expand: A(() => {}), toggle: A(() => { this.plToggleCh(c, pk.p, side, [x.id]); }) }; };
      const section = (label, list, key) => { if (!list.length) return; const ids = list.map(x => x.id), done = {};
        items.push({ head: true, row: false, label, count: ids.filter(isOn).length + ' / ' + ids.length, ta: 'pl:pkall:' + key, tn: 'pl:pknone:' + key, all: A(() => { this.plToggleCh(c, pk.p, side, ids, true); }), none: A(() => { this.plToggleCh(c, pk.p, side, ids, false); }) });
        list.forEach(x => { const mem = x.fam ? list.filter(y => y.fam === x.fam) : [];
          if (x.fam && mem.length >= 3) { if (done[x.fam]) return; done[x.fam] = true; const mids = mem.map(y => y.id), on = mids.filter(isOn).length, open = !!S.popen[x.fam], no = id => id.slice(x.fam.length + 1);
            items.push({ head: false, row: true, fam: true, sym: x.fam + '_' + no(mids[0]) + '–' + no(mids[mids.length - 1]), alias: x.alias.replace(/ \d+$/, '') + ', ' + mids.length + ' channels' + (on && on < mids.length ? ' · ' + on + ' on' : ''), unit: this.plUnit(c, x.id), on: on === mids.length, t: 'pl:pk:' + key + 'fam:' + x.fam, loc: '', spark: this.plSpark(c, mids[0]), sc: on ? 'var(--ac)' : '#6B6580', cb: CB, style: '', caret: open ? '▾' : '▸', ea: (open ? 'Collapse ' : 'Expand ') + x.fam, tx: 'pl:pkx:' + key + x.fam, expand: A(() => { S.popen[x.fam] = !S.popen[x.fam]; }), toggle: A(() => { this.plToggleCh(c, pk.p, side, mids); }) });
            if (open) mem.forEach(y => items.push(row(y, true, key)));
          } else items.push(row(x, false, key)); }); };
      if (cat === 'sel') section('On this axis', shown, 'on:'); else if (cat === 'all') { if (!q) section('On this axis', C.ch.filter(x => isOn(x.id)), 'on:'); C.cats.forEach((name, i) => section(name, pool.filter(x => x.cat === i), '')); } else section(C.cats[Number(cat)], shown, '');
      V.pk = { wrap: 'position:absolute;z-index:5;width:580px;max-width:calc(100% - 112px);' + (side === 'L' ? 'left:56px;' : 'right:56px;') + (below ? 'top:calc(' + top + ' + 32px);height:min(520px, calc(100% - ' + top + ' - 44px));' : 'bottom:calc(100% - ' + top + ' + 4px);height:min(520px, calc(' + top + ' - 12px));') + 'filter:drop-shadow(0 24px 48px rgba(0,0,0,.7))',
        title: 'Pane ' + (pk.p + 1) + ' · ' + (side === 'L' ? 'left axis' : 'right axis'), meta: cur.length + ' on this axis · showing ' + shown.length + ' of ' + C.ch.length, items, none: !items.length, noneText: 'No channel matches “' + S.pq + '”.',
        cats: [cbtn('all', 'All channels', pool.length), cbtn('sel', 'On this axis', cur.length)].concat(C.cats.map((name, i) => [name, i, C.ch.some(x => x.cat === i)]).filter(x => x[2]).map(x => cbtn(String(x[1]), x[0], pool.filter(y => y.cat === x[1]).length))),
        clear: A(() => { this.plToggleCh(c, pk.p, side, cur.slice(), false); }), done: A(() => { S.picker = null; }) };
    }

    // Dyno setup
    if (S.setup) {
      const sp = this.plSpec(c); S.f = S.f || { cw: sp.cw + ' lb', drv: '200 lb', cd: sp.cd, fa: sp.fa + ' ft²', crr: '0.012', grade: '0 %', tire: sp.tire, mint: '80 %', span: '1,500 rpm', clip: 'Off', etK: 'mph', etA: '', etB: '', preset: sp.preset, ft: '25 °C', fb: '1,013 mbar', baro: true };
      const F = S.f, inp = (label, key) => ({ isInput: true, label, t: 'pl:f:' + key, value: F[key], set: A(e => { F[key] = e.target.value; }) }), blank = { isInput: false, isSeg: false, isPick: false, isText: false, isRange: false, isEt: false, isLink: false, isCheck: false, label: '', value: '', unit: '', t: '', opts: [] }, sec = (k, rows, first) => ({ k, kcls: 'k' + (first ? '' : ' xsec'), rows: rows.filter(Boolean).map(r => Object.assign({}, blank, r, { us: r.unit ? 'flex:none;margin-left:8px;font-size:11.5px;color:#8C85A0' : 'display:none' })) });
      const seg = (label, opts) => ({ isSeg: true, label, opts: opts.map(o => ({ label: o[0], t: 'pl:' + o[1], on: String(o[2]), cls: 'xsg' + (o[2] ? ' on' : ''), go: A(o[3]) })) }), reb = fn => () => this.plRebase(c, fn), U = { mph: 'mph', kmh: 'km/h', rpm: 'RPM' };
      V.setup = [
        sec('Readout', [seg('Power at', [['Wheel', 'basis:wheel', !crank, reb(s => { s.basis = 'wheel'; })], ['Crank', 'basis:crank', crank, reb(s => { s.basis = 'crank'; })]]), { isInput: true, label: 'Drivetrain loss', t: 'pl:f:loss', value: String(S.loss), unit: '%', set: A(e => { S.loss = e.target.value; }) },
          seg('Correction', [['Off', 'corr:none', S.corr === 'none', () => { S.corr = 'none'; }], ['SAE', 'corr:sae', S.corr === 'sae', () => { S.corr = 'sae'; }], ['STD', 'corr:std', S.corr === 'std', () => { S.corr = 'std'; }]]),
          seg('Units', [['Imperial', 'units:imperial', !met, reb(s => { s.units = 'imperial'; })], ['Metric', 'units:metric', met, reb(s => { s.units = 'metric'; })]]),
          S.corr !== 'none' && { isCheck: true, label: 'Only apply SAE when log carries baro data', t: 'pl:f:baro', on: F.baro, go: A(() => { F.baro = !F.baro; }) }, S.corr !== 'none' && inp('Fallback temp', 'ft'), S.corr !== 'none' && inp('Fallback baro', 'fb')], true),
        sec('Vehicle', [{ isPick: true, label: 'Preset', t: 'pl:f:preset', value: F.preset, go: this.act(db => { db.dlg = { kind: 'pick', title: 'Preset', opts: ['Custom', 'Audi B5 S4 (2.7T · 01E 6MT)', 'Audi B5 RS4 (2.7T · 01E 6MT)', 'Audi RS3 8V / TTRS 8S (2.5T · DQ500)', 'VW Golf R / Audi S3 (2.0T · AWD)', 'Audi C7.5 S6 / S7 (4.0T · DL501 7DCT)'], cur: F.preset, set: v => { F.preset = v; } }; }) },
          inp('Curb weight', 'cw'), inp('Driver and fuel', 'drv'), inp('Drag Cd', 'cd'), inp('Frontal area', 'fa'), inp('Rolling Crr', 'crr'), inp('Road grade', 'grade')]),
        sec('Tyres and gearing', [inp('Tyre', 'tire'), { isText: true, label: '', value: sp.od, hasLink: false }, seg('Speed from', ['Auto', 'Gears', 'VSS'].map(x => [x, 'speed:' + x, S.speed === x, () => { S.speed = x; }])), { isText: true, label: 'Gear ratios', value: (sp.kv.length - 1) + ' gears and final drive', hasLink: false }]),
        sec('Smoothing', [{ isRange: true, label: 'Strength', value: S.smooth, set: A(e => { S.smooth = Number(e.target.value); }) }]),
        sec('Times', ETS.map((x, i) => ({ isEt: true, label: x.label, t: 'pl:etx:' + x.id, rmA: 'Remove ' + x.label, go: A(() => { S.ets.splice(i, 1); }) })).concat([{ isLink: true, label: S.etAdd ? 'Hide range builder' : '+ Add a speed or rpm range', t: 'pl:etadd', go: A(() => { S.etAdd = !S.etAdd; }) }],
          S.etAdd ? [seg('Range in', Object.keys(U).map(k => [U[k], 'etk:' + k, F.etK === k, () => { F.etK = k; }])), inp('From', 'etA'), inp('To', 'etB'), { isLink: true, label: 'Add', t: 'pl:etgo', go: A(() => { const a = Number(String(F.etA).replace(/,/g, '')), b = Number(String(F.etB).replace(/,/g, '')); if (!(b > a)) return; S.ets.push({ id: 'c' + (++S.seq), kind: F.etK, a, b, label: this.plFmt(a, 0) + '–' + this.plFmt(b, 0) + ' ' + U[F.etK] }); F.etA = ''; F.etB = ''; S.etAdd = false; }) }] : [])),
        sec('Pull detection', [inp('Min throttle', 'mint'), inp('Min rpm span', 'span'), inp('Clip rpm', 'clip')])];
    }
    return V;
  }
  // the Plotter page: with logs, the workspace; without, the same prompt as every other log page
  pgPlotter(c, S) {
    S.guide = 'Plotter'; S.guideHref = 'README.md'; S.bar = null;
    const e = c.revs.some(r => r.logs > 0) ? null : this.noLogs(c, 'car'); if (e) { S.blocks.push(e); return; }
    S.plot = this.plVM(c);
  }

  // ───────────── mocked turbo: boost at a fixed duty, and the request ─────────────
  RP() { return [1000, 1250, 1500, 1750, 2000, 2250, 2500, 2750, 3000, 3500, 4000, 4500, 5000, 5500, 6000, 6500]; }
  spool(c, rpm) { return 1 / (1 + Math.exp(-(rpm - (this.isM(c) ? 2500 : 2700)) / 330)); }
  bst(c, rpm, d) {
    const m = this.isM(c), s = this.spool(c, rpm), mid = 42 + 5 * Math.sin(rpm / 1300), g = x => 1 / (1 + Math.exp(-(x - mid) / 9)), g0 = g(0), g1 = g(95);
    const base = m ? 1000 + 300 * s : 5.6 * s, cap = m ? 1000 + 2500 * s * (1 - 0.12 * Math.max(0, (rpm - 5800) / 1200)) : 25 * s * (1 - 0.25 * Math.max(0, (rpm - 5200) / 1500));
    return base + (cap - base) * (g(d) - g0) / (g1 - g0);
  }
  // on MED17 the request is the boost limit: of the selected map switch on DS1, the one limit on a stock file
  boostOf(c) { const F = c.file; return this.ds1(c) || F.boostN == null ? F.boost[c.ms] : F.boostN; }
  req(c, rpm) { const s = this.spool(c, rpm); return this.isM(c) ? 1000 + (this.boostOf(c) - 1000) * s * (1 - 0.1 * Math.max(0, (rpm - 5800) / 1200)) : 18 * s * (1 - 0.22 * Math.max(0, (rpm - 5000) / 1500)); }
  inv(c, rpm, p) { let a = 0, b = 95; for (let i = 0; i < 22; i++) { const mid = (a + b) / 2; if (this.bst(c, rpm, mid) < p) a = mid; else b = mid; } return (a + b) / 2; }
  bUnit(c) { return this.isM(c) ? 'mbar absolute, at 20 °C' : 'psi over ambient, at 20 °C'; }

  // what the logs in the range hold for the linearization: full-throttle rows by duty, whatever duty each log happened to run
  bc(c) {
    const L = this.logsOf(c, 'all'), cols = {}, runs = [];
    L.on.forEach(u => { u.r.duties.forEach(d => { cols[d] = (cols[d] || 0) + u.n; }); if (u.r.run != null) runs.push(u.r.run); });
    runs.sort((a, b) => a - b);
    const all = Object.keys(cols).map(Number).sort((a, b) => a - b), pend = c.revs.find(r => r.run != null && !r.logs) || null;
    // a line needs two duties; the lowest one logged stands in for the baseline until there is a 0 % run
    const fit = all.length >= 2, first = all.length ? all[0] : 0, last = all.length ? all[all.length - 1] : 0;
    // a fixed-duty run is optional: the baseline first, then the lowest ten not logged yet, never more than ten past what has been logged
    let want = 0; if (cols[0]) { want = 95; for (let d = 10; d <= 90; d += 10) if (!cols[d]) { want = d; break; } }
    const hi = all.length ? Math.min(95, last + 10) : 0, next = Math.max(0, Math.min(hi, c.duty == null ? want : c.duty));
    return { L, cols, runs, all, fit, first, last, pend, lo: 0, hi, next, base: !!cols[0] };
  }
  // the last write also puts the protection back: the overboost threshold. On MED17 the base-boost map is live, and it is the boost at 0 % duty, so it is written once a 0 % run has measured it.
  // The duty the ECU falls back to when the controller is switched off is left alone: the files hold 0 % there, the wastegate open
  bcMaps(c, B) { return this.isM(c) ? (B && B.base ? ['KFDPVDPU'] : []).concat(c.tpl === 'dnwa' ? ['KFLDRL × 2', 'KFLDIMX × 2', 'KLDLUL'] : ['KFLDRL', 'KFLDIMX', 'KLDLUL']) : ['KFLDRL', 'KFLDIMX', 'KFDLULS']; }
  // a held duty can beat the request by more than the stock threshold allows: each run sets the cut just above its own predicted boost
  cut(c, duty) { const m = this.isM(c), stock = m ? 200 : 2.9, over = Math.max.apply(null, this.RP().map(r => this.bst(c, r, duty) - this.req(c, r))); return { stock, now: Math.max(stock, m ? Math.ceil((over + 150) / 10) * 10 : Math.ceil((over + 2.2) * 10) / 10), unit: m ? 'mbar over the request' : 'psi over the request', f: v => m ? String(v) : this.fx(v, 1) }; }
  // the maps are there to write as soon as the logs give a line; a fixed-duty run is a tick away for whoever wants one
  bcBand(c, B) {
    const maps = this.bcMaps(c, B), n = maps.length + (c.tpl === 'dnwa' ? 2 : 0), want = !!c.tick.run;
    if (B.pend) { // a run is written: finish it, flash it, bring the logs back
      const id = this.R(B.pend.n), next = B.pend.state === 'draft' ? { cta: 'Finish ' + id, write: this.finishGo(c) } : { cta: 'Import logs into ' + id + '…', write: this.act(() => this.doImport(c, B.pend)) };
      return this.band(c, 'run', B.pend.run + ' % run', '', { note: 'In ' + id, noteColor: '#B8F516', custom: next });
    }
    const ticks = [{ t: 'run', label: 'Fixed-duty run', maps: '', on: want, go: this.act(() => { c.tick.run = !c.tick.run; c.duty = null; }) }];
    if (!want) return this.band(c, 'bc', maps.join(' · '), 'Write ' + n + ' maps', Object.assign({ change: maps.join(', '), ticks }, B.fit ? {} : { idle: true }));
    const K = this.cut(c, B.next);
    return this.band(c, 'run:' + B.next + ':' + this.maxN(c), 'Next run', () => 'Write ' + B.next + ' % run', { noChange: true, ticks, vals: K.now > K.stock ? [{ k: 'Overboost cut', was: K.f(K.stock), now: K.f(K.now), unit: K.unit }] : [],
      step: B.hi <= B.lo ? null : { stepVal: B.next + ' %', less: this.act(() => { c.duty = Math.max(B.lo, B.next - 5); }), more: this.act(() => { c.duty = Math.min(B.hi, B.next + 5); }) }, onWrite: dr => { dr.run = B.next; dr.changes.push(B.next + ' % run'); c.duty = null; c.tick.run = false; } });
  }
  kfldrl(c, B, rpm, din, proposed) {
    if (!proposed || rpm < 1750) return din <= 0 ? 0 : Math.min(95, din * (1 + 0.22 * Math.sin(din / 95 * Math.PI)));
    if (din <= 0) return 0; if (din >= 95) return 95;
    const b0 = this.bst(c, rpm, B.first), bL = this.bst(c, rpm, Math.max(B.last, B.first + 10));
    return this.inv(c, rpm, b0 + (bL - b0) * din / 95);
  }

  pgBoostControl(c, S, key) {
    const m = this.isM(c), B = this.bc(c), dn = c.tpl === 'dnwa', RP = this.RP();
    const flt = !!this.cap(c).ldra, v0 = this.viewOf(c, key, 'Linearization'), v = v0 === 'PID gains' ? 'PID gains' : flt && v0 === 'Faults' ? 'Faults' : 'Linearization', wr = this.wrote(c, 'bc'), show = B.fit || wr, tag = B.fit && this.ready(c, 'bc') ? 'Proposed' : this.inRev(c);
    S.blocks.push(this.top(c, v === 'PID gains' ? 'car' : 'all', ['Linearization', 'PID gains'].concat(flt ? ['Faults'] : []), key));
    if (v === 'PID gains') return this.pgPid(c, S, B);
    if (v === 'Faults') return this.pgLdFault(c, S);
    const DA = [0, 10, 20, 30, 40, 50, 60, 70, 80, 95], ring = (a, b) => tag === 'Proposed' && Math.abs(a - b) > 1.5, R8 = [1000, 1500, 2000, 2500, 3000, 4000, 5000, 6000];
    { // what the maps are fitted from: every full-throttle row in the range, by the duty it ran
      const cols = Array.from(new Set([0, 10, 20, 30, 40, 50, 60, 70, 80].concat(B.runs, Object.keys(B.cols).map(Number)))).sort((a, b) => a - b), due = !!c.tick.run && !B.pend;
      S.blocks.push(this.tbl({ size: 'pair', title: 'WOT rows by duty', corner: 'rpm', xs: cols, ys: RP, kind: 'count', dp: 0, lo: 0, hi: 160, sel: c.rpm, ringX: due ? B.next : (B.pend ? B.pend.run : null), pickRow: y => this.act(() => { c.rpm = y; }),
        f: (r, k, x, y) => B.cols[x] && y >= 1750 ? Math.round(B.cols[x] * (0.9 + 1.6 * this.hash(r, k, 5))) : 0 }));
      const meas = Object.keys(B.cols).map(Number).sort((a, b) => a - b).map(d => [d, this.bst(c, c.rpm, d) * (1 + 0.015 * (this.hash(d, c.rpm, 2) - 0.5))]);
      const rq = this.req(c, c.rpm), series = [{ pts: [[0, rq], [95, rq]], c: '#F9B925', dash: '6 6', w: 1.5 }, { pts: meas, c: 'var(--ac)', dots: true }], legend = [['Measured', 'var(--ac)'], ['Request', '#F9B925', 1]];
      // the run being set up, as the point it is expected to add
      if (due && !B.cols[B.next]) { const near = meas.filter(q => q[0] < B.next).pop() || meas[0]; series.push({ pts: (near ? [near] : []).concat([[B.next, this.bst(c, c.rpm, B.next)]]), c: 'var(--ac)', dash: '3 5', dots: true, hollowLast: true }); }
      if (show && meas.length > 1) { series.push({ pts: [meas[0], meas[meas.length - 1]], c: 'rgba(247,243,255,.55)', w: 1.2 }); legend.push(['Line', 'rgba(247,243,255,.55)']); }
      S.blocks.push(this.chart({ size: 'pair', title: c.rpm + ' rpm', x: [0, 95], y: m ? [1000, 3600] : [0, 24], xt: [0, 10, 20, 30, 40, 50, 60, 70, 80, 95], yt: m ? [1000, 1500, 2000, 2500, 3000, 3500] : [0, 6, 12, 18, 24], xl: '% duty', yl: this.bUnit(c), legend, series }));
    }
    // every map of this write
    if (m) {
      const cur = y => y >= 2100 ? 300 : 0, nw = (x, y) => (this.bst(c, y, 0) - 1000) * x / 1000;
      S.blocks.push(this.tbl({ size: 'wide', title: 'KFDPVDPU · hPa over ambient at 0 % duty', note: B.base ? tag : this.inRev(c), corner: 'rpm \\ pu', xs: [600, 650, 700, 750, 800, 850, 900, 950, 1000, 1050], ys: R8, dp: 0, lo: 0, hi: 320, f: (r, k, x, y) => show && B.base ? nw(x, y) : cur(y), ring: (r, k, x, y) => B.base && tag === 'Proposed' && Math.abs(nw(x, y) - cur(y)) > 8 }));
    }
    (dn ? [false, true] : [false]).forEach(low => {
      S.blocks.push(this.tbl({ size: 'wide', title: (low ? 'KFLDRL during low valve lift' : 'KFLDRL') + ' · % duty out', note: tag, corner: 'rpm \\ % in', xs: DA, ys: RP, dp: 1, lo: 0, hi: 95, f: (r, k, x, y) => this.kfldrl(c, B, y, x, show), ring: (r, k, x, y) => ring(this.kfldrl(c, B, y, x, true), this.kfldrl(c, B, y, x, false)) }));
    });
    {
      const xs = m ? [200, 400, 600, 800, 1000, 1200, 1400, 1700, 2000] : [200, 400, 600, 800, 1000, 1200, 1400, 1600];
      const cur = (x) => Math.min(95, m ? x / 2000 * 72 + 6 : x / 1600 * 72 + 6), nw = (x, y) => { const p = m ? 1000 + x : x / 68.95, b0 = this.bst(c, y, B.first), bL = this.bst(c, y, Math.max(B.last, B.first + 10)); return Math.max(0, Math.min(95, 95 * (p - b0) / Math.max(1e-6, bL - b0))); };
      // DNWA has a second linearization map and a second I-limit for low valve lift. Full-throttle logs hold no boost in that state, so each is written as a copy of its main map and both lift states see one plant
      (dn ? [false, true] : [false]).forEach(low => {
        S.blocks.push(this.tbl({ size: 'wide', title: (low ? 'KFLDIMX during low valve lift' : 'KFLDIMX') + ' · % duty', note: tag, corner: 'rpm \\ hPa', xs, ys: RP, dp: 1, lo: 0, hi: 95, f: (r, k, x, y) => show && y >= 1750 ? nw(x, y) : cur(x), ring: (r, k, x, y) => y >= 1750 && ring(nw(x, y), cur(x)) }));
      });
    }
    if (m) {
      S.blocks.push(this.tbl({ size: 'wide', title: 'KLDLUL · overboost threshold · hPa', note: tag, corner: 'over base boost', xs: [0, 200, 400, 700, 1000, 1400, 1800], ys: [''], dp: 0, lo: 150, hi: 500, f: (r, k, x) => show ? (x <= 0 ? 360 : 350 - x / 12) : 200, ring: () => tag === 'Proposed' }));
    } else {
      S.blocks.push(this.tbl({ size: 'wide', title: 'KFDLULS · hPa', note: tag, corner: 'rpm \\ hPa', xs: [200, 400, 600, 800, 1000, 1200, 1400, 1600], ys: R8, dp: 0, lo: 100, hi: 320, f: (r, k, x, y) => show ? 150 + 110 * this.spool(c, y) + x / 40 : 200, ring: () => tag === 'Proposed' }));
    }
    S.blocks.push(this.bcBand(c, B));
  }

  // The underboost fault: near full load, with the controller at its limit, boost short of the request by more than EDLDRP for longer than TDLDRA
  // sets it, from NDLDRAPU rpm up and SDLDRL load. A turbo that is still spooling inside that window trips it without anything being wrong.
  // The full-throttle pulls show how long boost takes to come within EDLDRP of the request at each rpm. The check starts at the lowest rpm
  // from which every pull was there with a third of the time to spare, and never lower than the file has it; the time is lengthened only
  // if no rpm clears it. The other two are shown as the file has them, and all four can be typed over.
  pgLdFault(c, S) {
    const e = this.noLogs(c, 'all'); if (e) { S.blocks.push(e); return; }
    const F = c.file, D = F.ldra = F.ldra || { n: [3000, 2600], t: 1.5, e: 100, s: 84.75 }, RP = this.RP().filter(r => r >= 2000), wr = this.wrote(c, 'ldfault');
    const eP = Math.max(20, this.valF(c, 'ldE', D.e)), took = r => 0.3 + 2.7 / (1 + Math.exp((r - 2550) / 330)) * (100 / eP > 1 ? 1 + 0.15 * (100 / eP - 1) : 1) + 0.08 * (this.hash(r, 11) - 0.5);
    const ok = RP.filter(r => RP.filter(q => q >= r).every(q => took(q) <= D.t * 2 / 3)), from = ok.length ? Math.max(D.n[1], ok[0]) : D.n[1], tNeed = ok.length ? D.t : Math.ceil((Math.max.apply(null, RP.filter(r => r >= D.n[1]).map(took)) + 0.5) * 20) / 20;
    const up = wr ? 0 : from - D.n[1], tSet = this.valF(c, 'ldT', wr ? D.t : tNeed), sSet = this.valF(c, 'ldS', D.s);
    S.blocks.push(this.chart({ title: 'Time to boost', x: [2000, 6500], y: [0, 3.5], xt: [2000, 3000, 4000, 5000, 6000], yt: [0, 1, 2, 3], xl: 'rpm', yl: 's until boost is within ' + this.fx(eP, 0) + ' hPa of the request, full throttle',
      legend: [['Logged', 'var(--ac)'], ['TDLDRA', '#F9B925', 1]], series: [{ pts: [[2000, tSet], [6500, tSet]], c: '#F9B925', dash: '6 6', w: 1.5 }, { pts: RP.map(r => [r, took(r)]), c: 'var(--ac)', dots: true }] }));
    const nt = this.etbl(c, 'NDLDRAPU', { size: 'half', title: 'NDLDRAPU · rpm', note: up ? 'Proposed' : this.inRev(c), corner: 'ambient hPa', xs: [700, 1000], ys: [''], dp: 0, f: (r, k) => D.n[k] + up, ring: () => up > 0 });
    S.blocks.push(nt);
    S.blocks.push(this.B('Fields', { size: 'third', title: 'Underboost fault', rows: [this.conF(c, 'ldT', 'TDLDRA', wr ? D.t : tNeed, 's'), this.conF(c, 'ldE', 'EDLDRP', D.e, 'hPa'), this.conF(c, 'ldS', 'SDLDRL', D.s, '%')] }));
    const nNow = [0, 1].map(k => Math.round(this.edAt(c, 'NDLDRAPU', 0, k, D.n[k] + up))), ch = [(nNow[0] !== D.n[0] || nNow[1] !== D.n[1]) && { name: 'NDLDRAPU' }, this.fx(tSet, 2) !== this.fx(D.t, 2) && { name: 'TDLDRA' }, eP !== D.e && { name: 'EDLDRP' }, sSet !== D.s && { name: 'SDLDRL' }].filter(Boolean);
    S.blocks.push(this.setBand(c, 'ldfault', 'Underboost fault', ['NDLDRAPU', 'TDLDRA', 'EDLDRP', 'SDLDRL'], ch, { vals: [{ k: 'Checked from', was: this.num(D.n[1]), now: this.num(nNow[1]), unit: 'rpm' }, { k: 'Short for', was: this.fx(D.t, 2), now: this.fx(tSet, 2), unit: 's' }],
      onWrite: () => { D.n = nNow; D.t = tSet; D.e = eP; D.s = sSet; this.edClear(c, ['NDLDRAPU']); delete c.inp.ldT; delete c.inp.ldE; delete c.inp.ldS; } }));
  }

  // the dynamic gains come from the same logs; the steady-state gains need the engine held on the edge of oscillation, so that run is asked for
  pgPid(c, S, B) {
    const m = this.isM(c), RP = this.RP(), e = this.noLogs(c, 'car'); if (e) { S.blocks.push(e); return; }
    const wr = this.wrote(c, 'pid'), osc = c.revs.find(r => r.osc && r.logs), pend = c.revs.find(r => r.osc && !r.logs), want = !!c.tick.osc;
    const rp = RP.filter(r => r >= 2000), err = r => -(m ? 60 : 0.9) * Math.exp(-Math.pow((r - 4400) / 900, 2)) - (m ? 12 : 0.25) * this.hash(r, 6);
    S.blocks.push(this.chart({ title: 'Requested and logged boost', x: [2000, 6500], y: m ? [1000, 3600] : [0, 24], xt: [2000, 3000, 4000, 5000, 6000], yt: m ? [1000, 1500, 2000, 2500, 3000, 3500] : [0, 6, 12, 18, 24], xl: 'rpm', yl: this.bUnit(c), legend: [['Requested', '#F9B925', 1], ['Logged', 'var(--ac)']], series: [{ pts: rp.map(r => [r, this.req(c, r)]), c: '#F9B925', dash: '6 6', w: 1.5 }, { pts: rp.map(r => [r, this.req(c, r) + err(r)]), c: 'var(--ac)', dots: true }] }));
    S.blocks.push(this.tbl({ title: 'Boost error · ' + (m ? 'mbar' : 'psi'), corner: 'rpm', xs: rp, ys: ['Error'], signed: true, dp: m ? 0 : 1, eps: m ? 5 : 0.05, max: m ? 80 : 2, f: (r, k, x) => err(x) }));
    let names = ['LDRQ0DY', 'LDRQ1DY', 'KFLDRQ2'], typed = false, hold = () => {};
    if (m) { // MED17 keeps each dynamic gain as a map over boost error and engine speed. The logs are binned onto those cells, as the app's gain optimizer does:
      // a cell with enough rows moves by a bounded step, every other cell stays as the file has it, and a map nothing moved in is not written
      const E = [20, 50, 100, 250, 500, 1000], sp = y => 0.85 + 0.3 * this.spool(c, y - 200), col = (a, e) => a[E.indexOf(e)];
      const G = { KFLDRQ0: ['KFLDRQ0 · P', 2, (e, y) => (y < 1750 ? 0 : col([0.8, 1.6, 3.2, 14, 11, 7.5], e) * sp(y))], KFLDRQ1: ['KFLDRQ1 · I', 2, (e, y) => (y < 1750 ? 0 : col([0.1, 0.5, 0.9, 3, 7, 14], e) * sp(y))], KFLDRQ2: ['KFLDRQ2 · D', 1, (e, y) => (y < 2500 ? 0 : col([0, 60, 110, 35, 0, 0], e) * sp(y))] };
      // the rows the pulls put in a cell: every error while the turbo comes up, small ones once it is on target
      const rows = (e, y) => (y < 2000 ? 0 : y <= 3500 ? 6 : e <= 100 || (e === 250 && Math.abs(y - 4500) <= 500) ? 8 : 0), over = (e, y) => Math.abs(y - 4500) <= 500, slow = (e, y) => y >= 2500 && y <= 3000 && e >= 250;
      const fac = { KFLDRQ0: (e, y) => (!rows(e, y) ? 1 : over(e, y) && e <= 250 ? 0.86 + 0.06 * this.hash(e, y, 8) : slow(e, y) ? 1.08 + 0.1 * this.hash(e, y, 8) : 1),
        // the integral gain is not raised where the duty already sat on the I-limit: that needs more room in KFLDIMX, not more gain
        KFLDRQ1: (e, y) => (!rows(e, y) ? 1 : over(e, y) && e <= 100 ? 0.88 : slow(e, y) && y > 2500 ? 1.1 : 1), KFLDRQ2: () => 1 };
      const ids = Object.keys(G), on = B.fit, moved = id => RP.some(y => E.some(e => fac[id](e, y) !== 1));
      const tb = ids.map(id => this.etbl(c, id, { size: 'third', fit: true, title: G[id][0], note: on && !wr && moved(id) ? 'Proposed' : this.inRev(c), corner: 'rpm \\ hPa', xs: E, ys: RP, dp: G[id][1], lo: 0, f: (r, k, e, y) => G[id][2](e, y) * (on ? fac[id](e, y) : 1), ring: (r, k, e, y) => on && !wr && fac[id](e, y) !== 1 }));
      tb.forEach(b => S.blocks.push(b));
      typed = tb.some(b => b.edits > 0); hold = () => this.edHold(c, ids);
      names = ids.filter((id, i) => tb[i].edits > 0 || (on && this.ready(c, 'pid') && moved(id)));
      if (osc) [['Steady-state P', y => 4.5 + 3 * this.spool(c, y), 0.8], ['Steady-state I', y => 0.08 + 0.2 * this.spool(c, y), 1.15]].forEach(q => S.blocks.push(this.tbl({ size: 'wide', title: q[0], corner: 'rpm', xs: RP, ys: wr ? [this.inRev(c)] : [this.inRev(c), 'From the oscillation'], dp: 2, lo: 0, f: (r, k, x) => (x < 2000 ? 0 : (r || wr ? q[2] : 1) * q[1](x)), ring: r => r === 1 })));
    } else {
      const cur = y => y < 2000 ? 0 : 4 + 7 * this.spool(c, y - 300), nw = y => y < 2000 ? 0 : Math.min(cur(y), 100 / Math.max(1, (this.req(c, y) - this.bst(c, y, 0)) / 1.45));
      S.blocks.push(this.tbl({ title: 'LDRQ0DY · % per 100 hPa', corner: 'rpm', xs: RP, ys: B.fit && !wr ? [this.inRev(c), 'Suggested'] : [this.inRev(c)], dp: 1, lo: 0, hi: 12, f: (r, k, x) => (r || wr) && B.fit ? nw(x) : cur(x), ring: (r, k, x) => r === 1 && B.fit && !wr && Math.abs(nw(x) - cur(x)) > 0.2 }));
      if (osc) S.blocks.push(this.tbl({ title: 'LDRQ0S · % per 100 hPa', corner: 'rpm', xs: RP, ys: wr ? [this.inRev(c)] : [this.inRev(c), 'From the oscillation'], dp: 1, lo: 0, hi: 12, f: (r, k, x) => x < 2000 ? 0 : (r || wr ? 0.45 : 0.6) * cur(x), ring: r => r === 1 }));
    }
    const ticks = B.fit ? [{ t: 'osc', label: 'Steady-state gains', maps: m ? '' : 'LDRQ0S · LDRQ1ST', on: want, go: this.act(() => { c.tick.osc = !c.tick.osc; }) }] : [];
    if (want && pend) { const id = this.R(pend.n);
      S.blocks.push(this.band(c, 'osc', 'Oscillation run', '', { note: 'In ' + id, noteColor: '#B8F516', custom: pend.state === 'draft' ? { cta: 'Finish ' + id, write: this.finishGo(c) } : { cta: 'Import logs into ' + id + '…', write: this.act(() => this.doImport(c, pend)) } })); }
    else if (want && !osc && B.fit) S.blocks.push(this.band(c, 'osc:' + this.maxN(c), 'Oscillation run', 'Write oscillation run', { noChange: true, ticks, onWrite: dr => { dr.osc = true; dr.changes.push('Oscillation run'); } }));
    else { const all = want && osc ? names.concat(m ? ['Steady-state P', 'Steady-state I'] : ['LDRQ0S', 'LDRQ1ST']) : names, n = all.length;
      S.blocks.push(this.band(c, 'pid', (n ? all : ['KFLDRQ0', 'KFLDRQ1', 'KFLDRQ2']).join(' · '), 'Write ' + n + (n === 1 ? ' map' : ' maps'), Object.assign({ change: 'PID gains', ticks, onWrite: hold, maps: all }, m ? { changed: n > 0 && (this.ready(c, 'pid') || typed) } : {}, B.fit || typed ? {} : { idle: true }))); }
  }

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

  // ───────────── ME7: the settings a tuner flips rather than calibrates. Limiters, idle, and what the car is fitted with ─────────────
  // Each one sits with the function it belongs to. A switch shows what the file holds until it is flipped, and a write takes only the constants that change.
  tk(c, key, was) { return c.tick[key] === undefined ? was : c.tick[key]; }
  togF(c, key, label, on, was) { return { label, isTog: true, t: 'tog:' + key, on: String(!!on), cls: 'sw' + (!!on !== !!was ? ' ty' : ''), unit: on ? 'On' : 'Off', go: this.act(() => { c.tick[key] = !on; }) }; }
  segF(c, key, label, opts, cur, was) {
    return { label, isSeg: true, unit: '', opts: opts.map(o => ({ label: o, t: 'seg:' + key + ':' + o, on: String(cur === o), st: 'width:auto;padding:0 12px;font-size:11px;letter-spacing:1px' + (cur === o && cur !== was ? ';box-shadow:inset 0 0 0 1.5px rgba(var(--amr),.85)' : ''), go: this.act(() => { c.tick[key] = o; }) })) };
  }
  // the band of a settings page names the constants that will change, and writes those
  setBand(c, id, change, all, ch, o) {
    const n = ch.reduce((a, q) => a + (q.n || 1), 0), names = ch.map(q => q.name);
    return this.band(c, id, (names.length ? names : all).join(' · '), () => (n === 1 ? 'Write ' + names[0] : 'Write ' + n + ' maps'), Object.assign({ changed: n > 0, change, maps: names }, o));
  }
  // the gear thresholds are in some definitions and not in others: the card follows the definition
  gearsDef(c) { return !/20190711|-0002\.xdf$/.test(c.def); }
  wheelsTab(c) { return 'Wheels & Gears'; }
  tyreC(s) { const m = /(\d{3})\s*\/\s*(\d{2})\s*Z?R?\s*(\d{2})/i.exec(String(s)); return m ? Math.PI * (+m[3] * 25.4 + 2 * +m[1] * +m[2] / 100) : null; }

  // The file has two engine-speed limits: the lower one always, and a raised one that applies above a road speed for a set time.
  // Launch control is that pair turned around: the lower one becomes the launch speed, the raised one the rev limit, held for as long as the file can count.
  me7RevLimit(c, S, key) {
    const F = c.file, L = F.lim, r40 = v => Math.round(v / 40) * 40, n = v => this.num(v);
    // what the file is set up as is read from its constants, never kept beside it
    const hard0 = L.hard != null, launch0 = L.og > L.nmax && L.tnm > 0, rev0 = hard0 ? L.hard : launch0 ? L.og : L.nmax, lr0 = launch0 ? L.nmax : null, cut0 = hard0 ? 'Ignition' : 'Torque';
    const cut = this.tk(c, 'hard', cut0), hard = cut === 'Ignition', launch = !!this.tk(c, 'launch', launch0);
    const rev = Math.max(2000, Math.min(10000, this.valF(c, 'rev', rev0))), lrD = lr0 != null ? lr0 : 4500, lr = Math.max(1500, Math.min(rev - 200, this.valF(c, 'lrpm', lrD)));
    // with the spark cut at the limit, the torque limiter sits just above it as the backstop, and the fuel cut close above that
    const soft = hard ? r40(rev) + 100 : rev, dnhD = (launch && !launch0) || (hard && !hard0) ? 50 : L.dnh, dnh = Math.max(0, this.valF(c, 'dnh', dnhD)), vnD = launch0 ? L.vnmx : 1.25, vn = Math.max(0, this.valF(c, 'vnmx', vnD));
    const nfD = Math.max(L.nmaxf, soft + 300), nf = this.valF(c, 'nmaxf', nfD);
    const T = { nmax: launch ? lr : soft, og: soft, dnh, nmaxf: nf, vnmx: launch ? vn : L.vnmx, itn: launch ? 0 : L.itn, tnm: launch ? 655.35 : L.tnm, tmot: launch ? -48 : L.tmot, hard: hard ? r40(rev) : null };
    const NM = [['nmax', 'NMAX', 0], ['og', 'NMAXOG', 0], ['dnh', 'DNMAXH', 0], ['nmaxf', 'NMAXF', 0], ['vnmx', 'VNMX', 2], ['itn', 'ITNMXH', 2], ['tnm', 'TNMXH', 2], ['tmot', 'TMOTNMX', 2]];
    const ch = NM.filter(q => this.fx(T[q[0]], q[2]) !== this.fx(L[q[0]], q[2])).map(q => ({ name: q[1] }));
    S.blocks.push(this.B('Fields', { size: 'half', title: 'Rev limit', rows: [this.conF(c, 'rev', 'Rev limit', rev0, 'rpm'), this.segF(c, 'hard', 'Cut by', ['Torque', 'Ignition'], cut, cut0), this.conF(c, 'dnh', 'Fuel cut above the limit', dnhD, 'rpm'), this.conF(c, 'nmaxf', 'Overspeed fault at', nfD, 'rpm')] }));
    const rows = [this.togF(c, 'launch', 'Launch control', launch, launch0)];
    if (launch) rows.push(this.conF(c, 'lrpm', 'Launch at', lrD, 'rpm'), this.conF(c, 'vnmx', 'Released above', this.fx(vnD, 2), 'km/h'), this.plainF('Longest stretch above launch rpm', '10:55', 'min'));
    S.blocks.push(this.B('Fields', { size: 'half', title: 'Launch control', rows }));
    // the spark cut is the dwell map itself: its last engine-speed breakpoint moves to the limit and holds no dwell, and the one before it sits one step below so nothing is interpolated between them
    let kf = false;
    if (hard || hard0) {
      const top = hard ? T.hard : L.hard, RP = [440, 800, 1000, 2000, 2520, 3000, 4000, top - 40, top], dw = (y, x) => Math.max(1.4, Math.min(3, 3.3 - y / 3600 + Math.max(0, x - 50) / 90));
      const tab = this.etbl(c, 'KFTSRL', { title: 'KFTSRL · dwell ms', note: T.hard !== L.hard ? 'Calculated' : this.inRev(c), corner: 'rpm \\ load', xs: [20, 40, 50, 60, 70, 80, 100, 120, 150, 180], ys: RP, dp: 1, fit: true, f: (r, k, x, y) => (r === 8 && hard ? 0 : dw(y, x)), ring: r => T.hard !== L.hard && r >= 7 });
      S.blocks.push(tab); kf = T.hard !== L.hard || tab.edits > 0;
    }
    if (kf) ch.push({ name: 'KFTSRL' });
    S.blocks.push(this.setBand(c, 'rev', 'Rev limit', ['NMAX', 'NMAXOG'], ch, { note: hard && !hard0 ? 'A spark cut puts unburnt fuel in the exhaust: hard on catalysts, coils and valves' : '',
      vals: [{ k: 'Rev limit', was: n(rev0), now: n(rev), unit: 'rpm' }, (launch || launch0) && { k: 'Launch', was: launch0 ? n(lr0) : 'Off', now: launch ? n(lr) : 'Off', unit: launch ? 'rpm' : '' }],
      onWrite: () => { Object.assign(L, T); ['rev', 'lrpm', 'dnh', 'vnmx', 'nmaxf'].forEach(k => delete c.inp[k]); delete c.tick.hard; delete c.tick.launch; this.edHold(c, ['KFTSRL']); } }));
  }

  // idle speed by coolant temperature, out of gear and in gear: both curves as the file has them, typed over or moved together
  me7Idle(c, S, key) {
    const F = c.file, I = F.idle, ids = ['NLLM', 'NFSM'], up = this.valF(c, 'idleUp', 0), at = (r, k) => Math.round((I[ids[r]][k] + up) / 10) * 10, now = (r, k) => this.edAt(c, 'IDLE', r, k, at(r, k));
    S.blocks.push(this.B('Fields', { size: 'third', title: 'Idle speed', rows: [this.conF(c, 'idleUp', 'Raise both by', 0, 'rpm')] }));
    S.blocks.push(this.etbl(c, 'IDLE', { size: 'wide', title: 'NLLM · NFSM · rpm', note: up ? 'Calculated' : this.inRev(c), corner: '°C', xs: [-30, 0, 20, 34, 60, 90], ys: ['NLLM · out of gear', 'NFSM · in gear'], dp: 0, f: (r, k) => at(r, k), ring: () => up !== 0 }));
    const ch = ids.filter((id, r) => I[id].some((v, k) => Math.round(now(r, k)) !== v)).map(name => ({ name }));
    S.blocks.push(this.setBand(c, 'idle', 'Idle speed', ids, ch, { onWrite: () => { const v = ids.map((id, r) => I[id].map((_, k) => Math.round(now(r, k)))); ids.forEach((id, r) => { I[id] = v[r]; }); if (F.ed) delete F.ed.IDLE; this.edClear(c, ['IDLE']); delete c.inp.idleUp; } }));
  }

  // the road-speed limiter is one constant: off is the highest speed it can hold
  me7SpeedLimit(c, S, key) {
    const F = c.file, on0 = F.vmax < 500, on = !!this.tk(c, 'vmax', on0), d = on0 ? F.vmax : 250, v = Math.max(30, Math.min(500, this.valF(c, 'vmax', d))), now = on ? v : 511, rows = [this.togF(c, 'vmax', 'Speed limiter', on, on0)];
    if (on) rows.push(this.conF(c, 'vmax', 'Limit', this.fx(d, 0), 'km/h'));
    S.blocks.push(this.B('Fields', { size: 'cap', title: 'Speed limit', rows }));
    S.blocks.push(this.band(c, 'vmax', 'VMAXNB', 'Write VMAXNB', { changed: this.fx(now, 0) !== this.fx(F.vmax, 0), change: 'Speed limit', maps: ['VMAXNB'], vals: [{ k: 'Speed limit', was: on0 ? this.fx(F.vmax, 0) : 'Off', now: on ? this.fx(v, 0) : 'Off', unit: on ? 'km/h' : '' }],
      onWrite: () => { F.vmax = now; delete c.inp.vmax; delete c.tick.vmax; } }));
  }

  // The ECU counts speed pulses per metre, so a tyre of another size reads as another speed: the constant follows the two tyre sizes.
  // On a manual it tells the gear from engine speed over road speed, against a band per gear: the logs hold that quotient as the ECU sees it, so they set the bands.
  me7Wheels(c, S, key) {
    const F = c.file, gears = this.gearsDef(c), L = this.logsOf(c, 'all'), f1 = z => this.fx(z, 1);
    if (gears) S.blocks.push(this.top(c, 'all', null, key));
    const t0 = c.inp.tyre0 == null ? F.tyre : c.inp.tyre0, t1 = c.inp.tyre == null ? F.tyre : c.inp.tyre, c0 = this.tyreC(t0) || this.tyreC(F.tyre), c1 = this.tyreC(t1) || c0, aim = F.aimvm * c0 / c1, aCh = this.fx(aim, 3) !== this.fx(F.aimvm, 3);
    const txt = (k, label, val, was) => ({ label, isInput: true, cls: 'in tw' + (val !== was ? ' ty' : ''), t: 'in:' + k, value: val, unit: '', set: this.act((_, e) => { c.inp[k] = e.target.value; }) });
    S.blocks.push(this.B('Fields', { size: gears ? 'third' : 'cap', title: 'Wheels', rows: [txt('tyre0', 'File is set for', t0, F.tyre), txt('tyre', 'On the car', t1, F.tyre), this.plainF('Rolling circumference', this.num(c1), 'mm'), this.plainF('Speed pulses', this.fx(aim, 3), 'per m')] }));
    const ch = aCh ? [{ name: 'AIMVM' }] : []; let hold = () => {};
    if (gears) {
      const Q = F.nvq, lg = L.n ? [121.4, 65.6, 52.4, 41.0, 34.2, 28.9] : null, nOut = lg ? lg.filter((q, g) => q > Q[g][0] || q < Q[g][1]).length : 0;
      // a logged gear outside its band moves every edge between two gears to the middle of the two, with a little overlap; the outer two edges only move if a gear is past them
      const calc = !nOut ? Q : Q.map((q, g) => [g ? Math.sqrt(lg[g - 1] * lg[g]) * 1.03 : Math.max(q[0], lg[0] * 1.5), g < 5 ? Math.sqrt(lg[g] * lg[g + 1]) * 0.97 : Math.min(q[1], lg[5] * 0.75)]);
      const kr = r => (lg ? r - 1 : r), tab = this.etbl(c, 'NVQUOT', { size: 'wide', title: 'Gear detection · rpm per km/h', note: nOut ? nOut + ' gears outside their band' : this.inRev(c), corner: '', xs: ['1st', '2nd', '3rd', '4th', '5th', '6th'], ys: lg ? ['Logged', 'Upper', 'Lower'] : ['Upper', 'Lower'], dp: 1, kr, ro: r => kr(r) < 0,
        f: (r, k) => (kr(r) < 0 ? lg[k] : calc[k][kr(r)]), ring: (r, k) => f1(calc[k][kr(r)]) !== f1(Q[k][kr(r)]) });
      S.blocks.push(tab);
      const now = Q.map((q, g) => [0, 1].map(i => this.edAt(c, 'NVQUOT', i, g, calc[g][i]))), nq = now.reduce((a, q, g) => a + [0, 1].filter(i => f1(q[i]) !== f1(Q[g][i])).length, 0);
      if (nq) ch.push({ name: 'NVQUOT × ' + nq, n: nq });
      hold = () => { F.nvq = now; if (F.ed) delete F.ed.NVQUOT; this.edClear(c, ['NVQUOT']); };
    }
    // a definition without the thresholds says so, the way a step whose maps are missing does
    else S.blocks.push(this.B('Empty', { title: 'NVQUOT1O … NVQUOT6U are not in this definition', hasText: false, actions: [this.btn('Open Setup', this.go(c, 'Setup'), { t: 'tosetup' })] }));
    S.blocks.push(this.setBand(c, 'wheels', 'Wheels & gears', gears ? ['AIMVM', 'NVQUOT × 12'] : ['AIMVM'], ch, { vals: [{ k: 'Speed pulses', was: this.fx(F.aimvm, 3), now: this.fx(aim, 3), unit: 'per m' }],
      onWrite: () => { if (aCh) { F.aimvm = aim; if (this.tyreC(t1)) F.tyre = t1; } delete c.inp.tyre; delete c.inp.tyre0; hold(); } }));
  }

  // Traction control reaches the engine two ways, through the throttle and through the ignition, and each can be shut out on its own.
  // Shutting out both is done with the stall guard, which also shuts out the gearbox's torque requests.
  me7Traction(c, S, key) {
    const F = c.file, A = ['On', 'Ignition only', 'Off'], asr = this.tk(c, 'asr', F.asr), msr = !!this.tk(c, 'msr', F.msr), lfb = !!this.tk(c, 'lfb', F.lfb);
    const cw = (a, m) => 2 | (m ? 0 : 1) | (a !== 'On' ? 4 : 0), cw0 = cw(F.asr, F.msr), cw1 = cw(asr, msr);
    const ch = [cw1 !== cw0 && 'CWMSRCAN', (asr !== 'On') !== (F.asr !== 'On') && 'KLDMASRL', (asr === 'Off') !== (F.asr === 'Off') && 'NASNOTKL', lfb !== F.lfb && 'NWPMBBR', lfb !== F.lfb && 'VWPMBBR'].filter(Boolean).map(name => ({ name }));
    S.blocks.push(this.B('Fields', { size: 'half', title: 'Traction', rows: [this.segF(c, 'asr', 'Traction control (ASR)', A, asr, F.asr), this.togF(c, 'msr', 'Engine drag control (MSR)', msr, F.msr)] }));
    S.blocks.push(this.B('Fields', { size: 'half', title: 'Brake and throttle', rows: [this.togF(c, 'lfb', 'Left-foot braking', lfb, F.lfb)] }));
    S.blocks.push(this.setBand(c, 'trac', 'Traction', ['CWMSRCAN'], ch, { note: asr === 'Off' && F.asr !== 'Off' ? 'Off also stops the gearbox asking for less torque on a shift' : '',
      vals: [{ k: 'CWMSRCAN', was: String(cw0), now: String(cw1), unit: '' }], onWrite: () => { F.asr = asr; F.msr = msr; F.lfb = lfb; ['asr', 'msr', 'lfb'].forEach(k => delete c.tick[k]); } }));
  }

  // A bored or stroked engine moves more air per turn at the same load, and its manifold is smaller against it: both constants follow the displacement.
  // The injector constant and the alpha-N throttle map are worked out from the same displacement, so they come up to be written again.
  me7Displacement(c, S, key) {
    const F = c.file, d = Math.max(0.5, this.valF(c, 'disp', F.disp)), k = d / F.disp, kuD = F.kumsrl * k, kiD = F.kisrm * k, ku = this.valF(c, 'kumsrl', kuD), ki = this.valF(c, 'kisrm', kiD);
    const ch = [this.fx(ku, 6) !== this.fx(F.kumsrl, 6) && 'KUMSRL', this.fx(ki, 4) !== this.fx(F.kisrm, 4) && 'KISRM'].filter(Boolean).map(name => ({ name }));
    S.blocks.push(this.B('Fields', { size: 'third', title: 'Engine', rows: [this.conF(c, 'disp', 'Engine Displacement', F.disp, 'dm³')] }));
    S.blocks.push(this.B('Fields', { size: 'third', title: 'Intake model', rows: [this.conF(c, 'kumsrl', 'KUMSRL', this.fx(kuD, 6), ''), this.conF(c, 'kisrm', 'KISRM', this.fx(kiD, 4), '')] }));
    S.blocks.push(this.setBand(c, 'disp', 'Displacement', ['KUMSRL', 'KISRM'], ch, { vals: [{ k: 'KUMSRL', was: this.fx(F.kumsrl, 6), now: this.fx(ku, 6), unit: '' }, { k: 'KISRM', was: this.fx(F.kisrm, 4), now: this.fx(ki, 4), unit: '' }],
      onWrite: () => { if (this.fx(ku, 6) !== this.fx(F.kumsrl, 6)) c.veGen = (c.veGen || 0) + 1; F.kumsrl = ku; F.kisrm = ki; F.disp = d; ['disp', 'kumsrl', 'kisrm'].forEach(q => delete c.inp[q]); } }));
  }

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
}

module.exports = Component;

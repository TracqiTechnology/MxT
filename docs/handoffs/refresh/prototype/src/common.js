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

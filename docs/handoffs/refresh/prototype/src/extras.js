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

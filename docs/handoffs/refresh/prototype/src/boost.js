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

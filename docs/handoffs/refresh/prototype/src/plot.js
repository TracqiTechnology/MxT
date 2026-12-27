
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

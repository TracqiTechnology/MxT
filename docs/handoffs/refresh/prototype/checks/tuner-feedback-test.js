// the tuner's workflows, run the way he would on the definition he has (DS1), with pass/fail on each
const { open, view } = require('./open.js');
let fails = 0; const ok = (name, cond, got) => { if (!cond) fails++; console.log((cond ? 'PASS ' : 'FAIL ') + name + (got !== undefined ? '  → ' + got : '')); };
const tbl = (v, name) => v.blocks.find(b => (b.isTable || b.isETable) && b.title.indexOf(name) === 0), band = a => a.renderVals().blocks.find(x => x.isBand);
const fields = (a, title) => a.renderVals().blocks.find(b => b.isFields && b.title === title);
const setCell = (a, title, axis, i, val) => { const f = fields(a, title), cell = f.axes[axis].cells[i]; if (!cell.isInput) return false; cell.set({ target: { value: String(val) } }); return true; };
const setRow = (a, title, label, val) => { const r = fields(a, title).rows.find(r => r.label === label); if (!r || !r.isInput) return false; r.set({ target: { value: String(val) } }); return true; };
for (const id of ['rs3', 'tt']) {
  const n = id === 'rs3' ? 88 : 64; console.log('\n===== ' + id + ' =====');
  let [a, c] = open(id, 'Torque & Timing'); ok('opens on the DS1 definition', a.platOf(c, c.def) === 'DS1' && /\.xdf$/.test(c.def), c.def);
  // 0. a file whose ignition axis already stops short of its Max Load is offered the tick, and nothing is re-spaced by itself
  { const t0 = band(a).ticks.find(t => /Ignition/.test(t.label)); ok('unchanged Max Load: the ignition tick is offered and off', !!t0 && !t0.on && !t0.off && band(a).cta.indexOf('Write 5 maps') === 0, t0 && ((t0.on ? '[x] ' : '[ ] ') + t0.label) + ' | ' + band(a).cta); }
  // 1. raise Max Load: it carries to the ignition tables unless unticked
  ok('Max Load can be typed', setRow(a, 'Target', 'Max Load', 470));
  let v = a.renderVals(), k = tbl(v, 'KFMIOP'); ok('KFMIOP load axis follows Max Load', k.xs[k.xs.length - 1].t === '470', k.xs.map(x => x.t).join(','));
  ok('KFMIRL reaches the new load', Math.abs(parseFloat(tbl(v, 'KFMIRL').rows[10].cells[13].value) - 470) < 1 && tbl(v, 'KFMIRL').xs.length === 14 && k.xs.length === 14 && k.rows.length === 16, tbl(v, 'KFMIRL').rows[10].cells[13].value + ' | ' + k.xs.length + ' x ' + k.rows.length);
  ok('MDNORM follows Max Load', fields(a, 'Target').rows.find(r => r.label === 'MDNORM').value === '1180', fields(a, 'Target').rows.find(r => r.label === 'MDNORM').value + ' Nm');
  let t = band(a).ticks.find(t => /Ignition/.test(t.label)); ok('ignition axis tick is offered, not greyed, and on by default once Max Load is changed', !!t && !t.off && t.on, t && ((t.on ? '[x] ' : '[ ] ') + t.label + ' · ' + t.maps));
  ok('it counts every map on the axis, the unlisted copies included', t && t.maps === n + ' maps', t && t.maps);
  view(a, 'KFZW'); v = a.renderVals(); let z = tbl(v, 'KFZW');
  ok('by default the ignition load axis reaches the new Max Load', z.xs[z.xs.length - 1].t === '470', z.xs.map(x => x.t).join(','));
  ok('and the write covers the family', band(a).cta.indexOf('Write ' + (19 + n) + ' maps') === 0, band(a).cta);
  t.go(); v = a.renderVals(); z = tbl(v, 'KFZW'); const x0 = z.xs.map(x => x.t).join(','), y0 = z.rows.map(r => r.h).join(',');
  ok('unticked: the ignition tables stay on the axis in the file, and only the torque maps are written', z.xs[z.xs.length - 1].t === '250' && band(a).cta.indexOf('Write 19 maps') === 0, x0 + ' | ' + band(a).cta);
  band(a).ticks.find(t => /Ignition/.test(t.label)).go(); z = tbl(a.renderVals(), 'KFZW'); ok('ticked again: reaches Max Load', z.xs[z.xs.length - 1].t === '470' && band(a).cta.indexOf('Write ' + (19 + n) + ' maps') === 0, z.xs.map(x => x.t).join(',') + ' | ' + band(a).cta);
  band(a).ticks.find(t => /Ignition/.test(t.label)).go(); z = tbl(a.renderVals(), 'KFZW'); ok('unticked again: back to the axis in the file', z.xs.map(x => x.t).join(',') === x0 && band(a).cta.indexOf('Write 19 maps') === 0, z.xs.map(x => x.t).join(',') + ' | ' + band(a).cta);
  // 2. the rpm axis of the ignition tables
  ok('KFZW view shows the ignition tables\' own axes', fields(a, 'Target').axes[0].cells.map(x => x.value).join(',') === x0, fields(a, 'Target').axes[0].cells.map(x => x.value).join(','));
  const last = fields(a, 'Target').axes[1].cells.length - 1;
  ok('ignition rpm breakpoint can be typed', setCell(a, 'Target', 1, last, 7200));
  v = a.renderVals(); z = tbl(v, 'KFZW'); ok('ignition table follows the typed rpm axis', String(z.rows[z.rows.length - 1].h) === '7200', z.rows.map(r => r.h).join(','));
  ok('load axis stays where it was when only rpm is typed', z.xs.map(x => x.t).join(',') === x0, z.xs.map(x => x.t).join(','));
  t = band(a).ticks.find(t => /Ignition/.test(t.label)); ok('the tick shows the family is in the write', t.on && band(a).cta.indexOf('Write ' + (19 + n) + ' maps') === 0, (t.on ? '[x] ' : '[ ] ') + t.label + ' | ' + band(a).cta + ' | ' + band(a).label);
  t.go(); z = tbl(a.renderVals(), 'KFZW'); ok('unticking puts the typed axis back', String(z.rows[z.rows.length - 1].h) === '6500' && band(a).cta.indexOf('Write 19 maps') === 0, 'top rpm ' + z.rows[z.rows.length - 1].h + ' | ' + band(a).cta);
  setCell(a, 'Target', 1, last, 7200);
  ok('ignition load breakpoint can be typed', setCell(a, 'Target', 0, 10, 300)); v = a.renderVals(); z = tbl(v, 'KFZW'); ok('ignition table follows the typed load axis', z.xs[10].t === '300', z.xs.map(x => x.t).join(',') + ' | ' + z.note);
  view(a, 'Maps'); v = a.renderVals(); ok('torque maps keep their own rpm axis', tbl(v, 'KFMIOP').rows.map(r => r.h).join(',') === y0, tbl(v, 'KFMIOP').rows.map(r => r.h).join(','));
  band(a).write(); view(a, 'KFZW'); v = a.renderVals(); z = tbl(v, 'KFZW');
  ok('after the write the revision holds the new ignition axes', z.xs[10].t === '300' && String(z.rows[z.rows.length - 1].h) === '7200' && c.file.maxLoad === 470, z.xs.map(x => x.t).join(',') + ' / top rpm ' + z.rows[z.rows.length - 1].h + ' | ' + z.note);
  view(a, 'Knock'); v = a.renderVals(); const kn = v.blocks.find(b => b.isTable || b.isETable); ok('Knock view is on the same axes', kn && String(kn.rows[kn.rows.length - 1].h) === '7200' && kn.xs[kn.xs.length - 1].t === '300', kn && (kn.xs.map(x => x.t).join(',') + ' / ' + kn.rows[kn.rows.length - 1].h));
  // 3. lambda-target axis
  [a, c] = open(id, 'Torque & Timing'); const lt = band(a).ticks.find(t => /Lambda/.test(t.label));
  ok('lambda-target tick offered, never greyed', lt && !lt.off && lt.maps === (id === 'rs3' ? '26 maps' : '32 maps'), lt && lt.maps); lt.go(); ok('ticked: its maps join the write', band(a).cta.indexOf('Write ' + (5 + (id === 'rs3' ? 26 : 32)) + ' maps') === 0, band(a).cta + ' | ' + band(a).label);
  // 4. injectors: fuel properties by hand
  [a, c] = open(id, 'Fueling', 'Injectors'); const b0 = band(a).vals.map(x => x.k + ' ' + x.was).join(' ; ');
  ok('E0 density opens on 0.7135', fields(a, 'Fuel').rows.find(r => r.label === 'Density · E0').value === '0.7135', fields(a, 'Fuel').rows.map(r => r.label + '=' + r.value).join(' ; '));
  ok('E0 density can be typed', setRow(a, 'Fuel', 'Density · E0', 0.755)); ok('E100 stoichiometric ratio can be typed', setRow(a, 'Fuel', 'Stoichiometric A/F · E100', 9.8));
  let b = band(a); ok('KRKATE follows for both fuels', b.vals.length === 2 && b.vals.every(x => x.diff), b.vals.map(x => x.k + ' ' + x.was + '→' + x.now).join(' ; '));
  b.write(); view(a, 'Port Injector'); b = band(a); ok('port constants show the same fuel change, to be written', b.vals.every(x => x.diff) && /^Write KRKATE_PFI × 20/.test(b.cta), b.cta + ' | ' + b.vals.map(x => x.k + ' ' + x.was + '→' + x.now).join(' ; '));
  ok('engine displacement can be typed', setRow(a, 'Engine', 'Engine Displacement', 2.6), fields(a, 'Engine').rows.map(r => r.label + '=' + r.value).join(' ; '));
  // 5. the Axis Rescaler on the ignition tables
  [a, c] = open(id, 'Tools'); fields(a, 'Source').rows[0].go(); a.renderVals().dlg.rows.find(r => r.a === 'KFZW').go(); let f = fields(a, 'New axes'); ok('Axis Rescaler opens KFZW on the ignition axes', f.axes[0].cells[10].value === '250.0' || f.axes[0].cells[10].value === '250', f.axes[0].cells.map(x => x.value).join(','));
  setRow(a, 'New axes', 'Top of the load axis', 470); b = band(a); ok('its write covers the family', b.cta.indexOf('Write axes and ' + n + ' maps') === 0, b.cta); b.write();
  c.rail = 'Torque & Timing'; view(a, 'KFZW'); z = tbl(a.renderVals(), 'KFZW'); ok('Torque & Timing shows the axis the Rescaler wrote', z.xs[z.xs.length - 1].t === '470', z.xs.map(x => x.t).join(','));
}
// the same car on the other two definitions: the file is the same, so the same maps sit on each axis
for (const def of ['8S0907404E_0003.a2l', '8S0907404E_0003-stock.xdf']) { const [a, c] = open('rs3', 'Torque & Timing'); c.def = def; console.log('\n===== rs3 on ' + def + ' ====='); const tk = band(a).ticks;
  ok('both ticks offered', tk.length === 2 && tk.every(t => !t.off), tk.map(t => t.label + ' · ' + t.maps).join(' ; ')); }
// the torque map and its inverse follow each other, on MED17 and on ME7
for (const [id, A, B] of [['rs3', 'KFMIOP', 'KFMIRL'], ['tt', 'KFMIOP', 'KFMIRL'], ['s4', 'KFMIOP', 'KFMIRL']]) {
  console.log('\n===== ' + id + ' · ' + A + ' and ' + B + ' ====='); const [a, c] = open(id, 'Torque & Timing');
  const T = n => tbl(a.renderVals(), n), vals = t => t.rows.map(r => r.cells.map(z => z.value).join(' ')), num = t => t.rows.map(r => r.cells.map(z => parseFloat(z.value)));
  ok('no optimum-ignition table on MED17, still there on ME7', !!T('KFZWOP') === (id === 's4'), T('KFZWOP') ? 'KFZWOP shown' : 'no KFZWOP');
  const a0 = vals(T(A)), b0 = vals(T(B)), R = 10, K = 6, cell = T(A).rows[R].cells[K], was = parseFloat(cell.value), typed = (was + 6).toFixed(1);
  cell.set({ target: { value: typed } }); let a1 = vals(T(A)), b1 = vals(T(B));
  ok(A + ' cell typed: stays as typed, amber, counted', T(A).rows[R].cells[K].value === typed && /amr|--am/.test(T(A).rows[R].cells[K].ist) && T(A).edits === 1, was + ' → ' + T(A).rows[R].cells[K].value + ' · ' + T(A).note);
  ok(B + ' follows in that row only', b1[R] !== b0[R] && b1.every((x, i) => i === R || x === b0[i]), 'row ' + T(B).rows[R].h + ': ' + b0[R] + '  →  ' + b1[R]);
  ok(B + ' cells are not marked as typed', T(B).edits === 0, T(B).note);
  ok('other ' + A + ' cells unchanged', a1.every((x, i) => i === R ? x.split(' ').every((v, k) => k === K || v === a0[i].split(' ')[k]) : x === a0[i]));
  // the pair agrees: the torque map read at the load its inverse gives returns the torque asked for (the prototype's two maps differ by one fixed factor)
  const xs = T(A).xs.map(x => parseFloat(x.t)), tq = T(B).xs.map(x => parseFloat(x.t)), rowA = num(T(A))[R], rowB = num(T(B))[R], at = (X, V, x) => { for (let i = 1; i < X.length; i++) if (x <= X[i]) return V[i - 1] + (V[i] - V[i - 1]) * (x - X[i - 1]) / (X[i] - X[i - 1]); return V[V.length - 1]; };
  const err = Math.max.apply(null, tq.slice(1, -1).map((t, j) => Math.abs(at([0].concat(xs), [0].concat(rowA), rowB[j + 1]) - t * 96 / 99)));
  ok('the two maps agree with each other in that row', err < 0.6, 'largest mismatch ' + err.toFixed(2) + ' % torque');
  // now a cell of the inverse
  const cb = T(B).rows[3].cells[5], wb = parseFloat(cb.value), tb = (wb * 1.1).toFixed(1); cb.set({ target: { value: tb } }); const a2 = vals(T(A)), b2 = vals(T(B));
  ok(B + ' cell typed: ' + A + ' follows in that row only', a2[3] !== a1[3] && a2.every((x, i) => i === 3 || x === a1[i]), 'row ' + T(A).rows[3].h + ': ' + a1[3] + '  →  ' + a2[3]);
  ok('the first typed cell is still there', T(A).rows[R].cells[K].value === typed && b2[R] === b1[R]);
  band(a).write(); const a3 = vals(T(A)), b3 = vals(T(B));
  ok('after the write both maps hold what was shown', a3.join('|') === a2.join('|') && b3.join('|') === b2.join('|'), band(a).cta);
}
console.log('\n' + (fails ? fails + ' FAILED' : 'all passed'));

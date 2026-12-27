// the open issues: Knock and Dead Time on MED17, Simulate's list of what a draft changed, the Axis Rescaler's writes, and the temperature the I-limit table uses
const { open, view } = require('./open.js'); const C = require('./proto.js');
let fails = 0; const ok = (name, cond, got) => { if (!cond) fails++; console.log((cond ? 'PASS ' : 'FAIL ') + name + (got !== undefined ? '  → ' + got : '')); };
const tbl = (a, name) => a.renderVals().blocks.find(b => (b.isTable || b.isETable) && b.title.indexOf(name) === 0), band = a => a.renderVals().blocks.find(x => x.isBand);
const fields = (a, title) => a.renderVals().blocks.find(b => b.isFields && b.title === title);
const setRow = (a, title, label, val) => { const r = fields(a, title).rows.find(r => r.label === label); if (!r || !r.isInput) return false; r.set({ target: { value: String(val) } }); return true; };
const setAx = (a, title, axis, i, val) => { const cell = fields(a, title).axes[axis].cells[i]; if (!cell.isInput) return false; cell.set({ target: { value: String(val) } }); return true; };
const type = (a, name, r, k, val) => { const cell = tbl(a, name).rows[r].cells[k]; if (!cell.set) return false; cell.set({ target: { value: String(val) } }); return true; };
const cellv = (a, name, r, k) => parseFloat(tbl(a, name).rows[r].cells[k].value);
const pick = (a, label, opt) => { for (const t of a.renderVals().blocks.filter(b => b.isTop && b.hasPills && b.label === label)) for (const p of t.pills) if (p.label === String(opt)) { p.go(); return true; } return false; };
const pills = (a, label) => [].concat(...a.renderVals().blocks.filter(b => b.isTop && b.hasPills && b.label === label).map(b => b.pills.map(p => p.label)));
const chips = a => { const b = a.renderVals().blocks.find(x => x.isChips && /^Calibration diff/.test(x.title)); return b ? b.chips.map(x => x.replace(/ \(.*$/, '')) : []; };
const go = (c, rail, step) => { c.rail = rail; if (step) c.step[rail] = step; };
// ---- Knock on DS1: the fuel tables that had a share in the timing, by the logged ignition blend
{ let [a, c] = open('rs3', 'Torque & Timing'); view(a, 'Knock'); let b = band(a);
  ok('rs3: switch 0 ran on E10 only, switch 2 on E10 and E70: three tables', b.cta.indexOf('Write 3 maps') === 0 && !b.hasNote, b.cta);
  c.sw.tune.on = { 0: true, 2: true, 5: true }; b = band(a); ok('a switch the logs did not run on takes their knock, and the band says so', b.cta.indexOf('Write 5 maps') === 0 && b.note === 'Map switch 5 takes the knock of map switches 0, 2', b.cta + ' | ' + b.note);
  c.sw.tune.on = {}; band(a).toggleAll(); b = band(a); ok('all ten', b.cta.indexOf('Write 19 maps') === 0 && /^8 map switches take the knock of/.test(b.note), b.cta + ' | ' + b.note); band(a).toggleAll();
  band(a).write(); go(c, 'Simulate'); ok('Simulate lists the knock write', chips(a).includes('KFZW'), chips(a).join(', '));
  [a, c] = open('tt', 'Torque & Timing'); view(a, 'Knock'); ok('tt: switches 2 and 4, both fuels each', band(a).cta.indexOf('Write 4 maps') === 0, band(a).cta);
  [a, c] = open('rs3', 'Torque & Timing'); c.def = c.defs.find(d => /stock/.test(d)); view(a, 'Knock'); ok('stock definition: the maps of the full-load state, 5 injection-mode copies by 3 market copies', band(a).cta.indexOf('Write 15 maps to') === 0, band(a).cta);
  [a, c] = open('tt', 'Torque & Timing'); c.def = c.defs.find(d => /stock/.test(d)); view(a, 'Knock'); ok('tt on a stock definition: 3 by 3', band(a).cta.indexOf('Write 9 maps to') === 0, band(a).cta);
  [a, c] = open('rs3', 'Logger'); const dsV = a.VARS(c).map(x => x[0]); c.def = c.defs.find(d => /stock/.test(d)); const stV = a.VARS(c).map(x => x[0]);
  ok('the Logger reads cam, flap and valve-lift state on a stock file, and the map switch and blends on DS1', ['fwnwe', 'fwnwa', 'flb_w', 'Ign_bVlvLExNxtIAs'].every(q => stV.includes(q) && !dsV.includes(q)) && ['map_switch', 'blend_ign'].every(q => dsV.includes(q) && !stV.includes(q)), stV.length + ' / ' + dsV.length); }
// ---- Dead time: the curve can be typed point by point, on both families
for (const [id, name, view0] of [['rs3', 'TVUB_PFI', 'Dead Time'], ['s4', 'TVUB', 'TVUB']]) {
  let [a, c] = open(id, 'Fueling', 'Injectors'); view(a, view0); let t = tbl(a, name);
  ok(id + ': one row, as the file has it, and it can be typed', t.isETable && t.rows.length === 1 && t.rows[0].h === a.inRev(c) && type(a, name, 0, 2, 1.9), t.rows.map(r => r.h).join(' | '));
  t = tbl(a, name); ok(id + ': a typed point shows beside the file\'s row', t.rows.length === 2 && t.rows[1].h === 'Entered' && parseFloat(t.rows[1].cells[2].value) === 1.9 && !t.rows[0].cells[2].set && t.note === '1 by hand' && band(a).status === 'ready', t.rows.map(r => r.h + ' ' + r.cells[2].value).join(' | '));
  const f0 = parseFloat(t.rows[0].cells[6].value); setRow(a, 'Dead Time', 'Dead time at 14 V', (f0 + 0.2).toFixed(2)); t = tbl(a, name);
  ok(id + ': a new value at 14 V fills the curve again', Math.abs(parseFloat(t.rows[1].cells[6].value) - (f0 + 0.2)) < 0.006 && Math.abs(parseFloat(t.rows[1].cells[2].value) - (f0 + 0.2) * 1.4) < 0.011, t.rows[1].cells.map(z => z.value).join(' '));
  type(a, name, 1, 0, 2.5); band(a).write(); t = tbl(a, name);
  ok(id + ': written: the file holds the curve and the typed point', t.rows.length === 1 && parseFloat(t.rows[0].cells[0].value) === 2.5 && Math.abs(parseFloat(t.rows[0].cells[6].value) - (f0 + 0.2)) < 0.006, t.rows[0].cells.map(z => z.value).join(' ')); }
// ---- Simulate names every map a draft changed
{ let [a, c] = open('rs3', 'Boost', 'Boost Request'); setRow(a, 'Map switch 2', 'Boost', 3200); band(a).write();
  go(c, 'Boost', 'Boost Control'); view(a, 'PID gains'); band(a).write();
  go(c, 'Boost', 'Intake Temp'); band(a).write(); go(c, 'Fueling', 'Lambda Target'); setRow(a, 'Lambda at full load', 'Target', 0.77); band(a).write();
  go(c, 'Simulate'); const x = chips(a);
  ok('rs3 draft: boost limit and what it lifted, the gain maps, the I-limit table, the lambda target', ['Boost limit', 'Load limit', 'Compressor-outlet limit', 'Ceiling', 'KFLDRQ0', 'KFLDRQ1', 'LDIATA', 'Lambda target'].every(q => x.includes(q)) && !x.includes('KFLDRQ2'), x.join(', '));
  [a, c] = open('s4', 'Boost', 'Boost Control'); view(a, 'PID gains'); band(a).write(); go(c, 'Simulate'); ok('s4 draft: the gain maps are listed too', ['LDRQ0DY', 'LDRQ1DY', 'KFLDRQ2'].every(q => chips(a).includes(q)), chips(a).join(', ')); }
// ---- Axis Rescaler: the torque maps are not here, and a write takes every map on an axis it moves
const carMap = (a, n) => { fields(a, 'Source').rows[0].go(); a.renderVals().dlg.rows.find(r => r.a === n).go(); };
for (const id of ['rs3', 'tt', 's4', 'gti']) { const [a, c] = open(id, 'Tools'); carMap(a, 'KFMIOP'); ok(id + ': a torque map opens in the Axis Rescaler and is written on Torque & Timing', band(a).cta === 'Open Torque & Timing' && band(a).label === 'KFMIOP axes', band(a).label + ' | ' + band(a).cta); }
{ let [a, c] = open('rs3', 'Tools'); carMap(a, 'KFLDRL'); ok('rs3 KFLDRL untouched: no button', !band(a).hasCta, band(a).label);
  setAx(a, 'New axes', 0, 9, 99); ok('rs3: duty axis moved, KFLDRL alone', band(a).cta.indexOf('Write axes and map') === 0 && band(a).label === 'KFLDRL axes', band(a).cta + ' | ' + band(a).label);
  setAx(a, 'New axes', 1, 15, 7000); ok('rs3: RPM axis moved, KFLDIMX is on it too', band(a).cta.indexOf('Write axes and 2 maps') === 0 && band(a).label === 'KFLDRL · KFLDIMX axes', band(a).cta + ' | ' + band(a).label);
  [a, c] = open('tt', 'Tools'); carMap(a, 'KFLDRL'); setAx(a, 'New axes', 0, 9, 99); ok('tt: duty axis moved, the low-valve-lift twin with it', band(a).cta.indexOf('Write axes and 2 maps') === 0 && band(a).label === 'KFLDRL × 2 axes', band(a).cta + ' | ' + band(a).label);
  setAx(a, 'New axes', 1, 15, 7000); ok('tt: RPM axis moved, all four', band(a).cta.indexOf('Write axes and 4 maps') === 0 && band(a).label === 'KFLDRL × 2 · KFLDIMX × 2 axes', band(a).cta + ' | ' + band(a).label);
  [a, c] = open('s4', 'Tools'); carMap(a, 'KFLDRL'); setAx(a, 'New axes', 1, 15, 7000); ok('s4: KFLDIMX shares the RPM axis on the M-box too', band(a).cta.indexOf('Write axes and 2 maps') === 0 && band(a).label === 'KFLDRL · KFLDIMX axes', band(a).cta + ' | ' + band(a).label);
  carMap(a, 'KFZW'); setAx(a, 'New axes', 0, 10, 200); ok('s4: KFZW2 is on both of KFZW\'s axes', band(a).cta.indexOf('Write axes and 2 maps') === 0 && band(a).label === 'KFZW · KFZW2 axes', band(a).cta + ' | ' + band(a).label);
  [a, c] = open('rs3', 'Tools'); carMap(a, 'KFZW'); setAx(a, 'New axes', 0, 10, 300); ok('rs3 KFZW still writes the family', band(a).cta.indexOf('Write axes and 88 maps') === 0, band(a).cta); }
// ---- the logs are pooled by intake temperature, as the function text sets LDIATA; the outside-air table is the file's
{ let [a, c] = open('rs3', 'Boost', 'Intake Temp'); const v = a.renderVals();
  ok('Intake Temp on MED17 charts boost against intake temperature, and writes LDIATA', v.blocks.some(b => b.isChart && b.title === 'Boost against intake temperature') && !!tbl(a, 'LDIATA') && !!tbl(a, 'I-limit by outside air temperature'));
  ok('the Logger lists it for MED17, not for ME7', a.VARS(c).some(x => x[0] === 'tumc' && x[1] === 'Outside air temperature') && !a.VARS(a.db.cars.s4).some(x => x[0] === 'tumc'));
  [a, c] = open('s4', 'Boost', 'Intake Temp'); ok('ME7 still charts against intake temperature', a.renderVals().blocks.some(b => b.isChart && b.title === 'Boost against intake temperature')); }
// ---- Simulate on a MED17 car shows numbers, and reads the lambda target of the map switch it simulates
for (const id of ['rs3', 'tt']) { let [a, c] = open(id, 'Simulate'); const k = () => a.renderVals().blocks.find(b => b.isKpis).kpis.find(x => x.t === 'sim-kpi-fuel'), txt = () => JSON.stringify(a.renderVals().blocks, (q, v) => (typeof v === 'function' ? undefined : v));
  ok(id + ': Simulate shows numbers everywhere', /\d/.test(k().value) && !/NaN|undefined/.test(txt()), k().value + ' | ' + k().sub);
  go(c, 'Fueling', 'Lambda Target'); setRow(a, 'Lambda at full load', 'Target', 0.77); band(a).write(); go(c, 'Simulate');
  ok(id + ': and still does with a lambda target written, which it lists', chips(a).includes('Lambda target') && !/NaN|undefined/.test(txt()), chips(a).join(', ') + ' | ' + k().value); }
// ---- the direct injector's constant is the one at 100 bar; the size is shown at the 240 bar the engine runs
{ let [a, c] = open('rs3', 'Fueling', 'Injectors'); const f = fields(a, 'Direct Injector').rows.map(r => r.value).join(' @ '), v0 = band(a).vals.map(v => v.now).join(',');
  ok('rs3 opens on the stock injector at 240 bar, with nothing to change', f === '1668 @ 240' && band(a).vals.every(v => !v.diff), f + ' | ' + band(a).vals.map(v => v.was + '→' + v.now).join(' ; '));
  setRow(a, 'Direct Injector', 'Injector Size', 1077); setRow(a, 'Direct Injector', 'Rail Pressure', 100);
  ok('the same injector entered at 100 bar gives the same constants', band(a).vals.map(v => v.now).join(',') === v0, band(a).vals.map(v => v.was + '→' + v.now).join(' ; '));
  setRow(a, 'Direct Injector', 'Injector Size', 1523); setRow(a, 'Direct Injector', 'Rail Pressure', 200);
  ok('and at 200 bar', band(a).vals.map(v => v.now).join(',') === v0, band(a).vals.map(v => v.was + '→' + v.now).join(' ; '));
  setRow(a, 'Direct Injector', 'Injector Size', 2000); setRow(a, 'Direct Injector', 'Rail Pressure', 240);
  ok('a larger injector at 240 bar lowers the constant in proportion', Math.abs(parseFloat(band(a).vals[0].now) / parseFloat(band(a).vals[0].was) - 1668 / 2000) < 0.004, band(a).vals.map(v => v.was + '→' + v.now).join(' ; ')); }
// ---- the ignition axis follows a changed Max Load by default, on DS1 and on a stock definition, and a write puts the choice back to its default
{ let [a, c] = open('rs3', 'Torque & Timing'); const tk = () => band(a).ticks.find(t => /Ignition/.test(t.label));
  setRow(a, 'Target', 'Max Load', 450); ok('rs3: changed Max Load ticks the ignition axis', tk().on && band(a).cta.indexOf('Write 107 maps') === 0, band(a).cta);
  ok('rs3: the lambda-target axis is still a tick that is off', !!band(a).ticks.find(t => /Lambda/.test(t.label)) && !band(a).ticks.find(t => /Lambda/.test(t.label)).on);
  tk().go(); ok('rs3: unticked, the torque maps, MDNORM and the pedal maps', !tk().on && band(a).cta.indexOf('Write 19 maps') === 0, band(a).cta);
  band(a).write(); ok('rs3: written without the ignition axis, the tick is still offered, off', !!tk() && !tk().on, band(a).cta);
  setRow(a, 'Target', 'Max Load', 480); ok('rs3: the next change of Max Load ticks it again', tk().on && band(a).cta.indexOf('Write 107 maps') === 0, band(a).cta);
  band(a).write(); ok('rs3: written with it, nothing left to tick for the ignition axis', !tk(), band(a).ticks.map(t => t.label).join(','));
  ok('the torque maps carry the names the ECU gives them', /^KFMIOP · KFMIRL · MDNORM/.test(band(a).label) && !!tbl(a, 'KFMIOP') && !!tbl(a, 'KFMIRL') && !tbl(a, 'KFLMIOP'), band(a).label);
  [a, c] = open('rs3', 'Torque & Timing'); c.def = '8S0907404E_0003-stock.xdf';
  setRow(a, 'Target', 'Max Load', 450); const t2 = band(a).ticks.find(t => /Ignition/.test(t.label));
  ok('rs3 on a stock definition: the same default, with that definition\'s family', a.platOf(c, c.def) === 'Stock' && t2.on && band(a).cta.indexOf('Write ' + (19 + parseInt(t2.maps, 10)) + ' maps') === 0, c.def + ' | ' + t2.maps + ' | ' + band(a).cta); }
console.log(fails ? '\n' + fails + ' FAILED' : '\nall passed');

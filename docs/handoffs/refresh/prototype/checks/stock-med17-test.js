// the OEM path: a car on a stock binary, the torque limits and the torque monitor on Torque & Timing, the threshold on Lambda Target
const { open, view } = require('./open.js'); const C = require('./proto.js');
let fails = 0; const ok = (name, cond, got) => { if (!cond) fails++; console.log((cond ? 'PASS ' : 'FAIL ') + name + (got !== undefined ? '  → ' + got : '')); };
const tbl = (a, name) => a.renderVals().blocks.find(b => (b.isTable || b.isETable) && b.title.indexOf(name) === 0), band = a => a.renderVals().blocks.find(x => x.isBand);
const fields = (a, title) => a.renderVals().blocks.find(b => b.isFields && b.title === title);
const setRow = (a, title, label, val) => { const r = fields(a, title).rows.find(r => r.label === label); if (!r || !r.isInput) return false; r.set({ target: { value: String(val) } }); return true; };
const pills = (a, label) => [].concat(...a.renderVals().blocks.filter(b => b.isTop && b.hasPills && b.label === label).map(b => b.pills.map(p => p.label)));
const chips = a => { const b = a.renderVals().blocks.find(x => x.isChips && /^Calibration diff/.test(x.title)); return b ? b.chips.map(x => x.replace(/ \(.*$/, '')) : []; };
const tick = (a, re) => band(a).ticks.find(t => re.test(t.label)), vals = a => band(a).vals.filter(v => v.diff).map(v => v.k + ' ' + v.was + ' → ' + v.now + ' ' + (v.unit || '')).join(' ; ');

// ---- the car
{ let [a, c] = open('rs3o', 'Torque & Timing');
  ok('stock binary, stock definition, nothing flagged', a.binPlat(c) === 'Stock' && a.platOf(c, c.def) === 'Stock' && !a.ds1(c) && a.misOf(c) === '', a.binPlat(c) + ' / ' + a.platOf(c, c.def) + ' / "' + a.misOf(c) + '"');
  ok('it is Dana\'s, in the car list', c.cust === 'dana' && a.db.order.includes('rs3o'));
  ok('the same steps as any MED17 car', a.stepsOf(c, 'Fueling').join() === a.stepsOf(a.db.cars.rs3, 'Fueling').join() && a.stepsOf(c, 'Boost').join() === a.stepsOf(a.db.cars.rs3, 'Boost').join(), a.stepsOf(c, 'Fueling').join(' · ') + ' | ' + a.stepsOf(c, 'Boost').join(' · '));
  // ---- Torque & Timing
  ok('opens with nothing to lift and no ticks', band(a).cta.indexOf('Write 5 maps') === 0 && band(a).ticks.length === 0 && band(a).label === 'KFMIOP · KFMIRL · MDNORM × 3', band(a).label + ' | ' + band(a).cta);
  setRow(a, 'Target', 'Max Load', 400);
  ok('a new Max Load lifts the six torque limits that would cap it', /Torque limits × 6/.test(band(a).label) && /Torque limit 82 → 100 %/.test(vals(a)), band(a).label + ' | ' + vals(a));
  ok('the ignition axis follows by default with the stock family, the lambda-target axis is a tick', tick(a, /Ignition/).on && tick(a, /Ignition/).maps === '68 maps' && !tick(a, /Lambda/).on && tick(a, /Lambda/).maps === '6 maps', band(a).ticks.map(t => (t.on ? '[x] ' : '[ ] ') + t.label + ' · ' + t.maps).join(' ; '));
  ok('the nine pedal maps are scaled with MDNORM in the same write', /Pedal maps × 9/.test(band(a).label) && /Full pedal 540 → 900 Nm/.test(vals(a)), band(a).label + ' | ' + vals(a));
  ok('the torque monitor follows by default: five tables, its maximum scaled with MDNORM', !!tick(a, /Monitor/) && tick(a, /Monitor/).on && tick(a, /Monitor/).maps === '5 maps' && /Torque monitor × 5/.test(band(a).label) && band(a).cta.indexOf('Write 93 maps') === 0 && /Monitor maximum 660 → 1,100 Nm/.test(vals(a)), band(a).cta + ' | ' + vals(a));
  tick(a, /Monitor/).go();
  ok('unticked: five maps fewer, and the band shows the monitor\'s maximum unchanged beside what full pedal asks for', band(a).cta.indexOf('Write 88 maps') === 0 && !/Torque monitor/.test(band(a).label) && band(a).vals.some(v => v.k === 'Monitor maximum' && !v.diff && v.was === '660') && band(a).vals.some(v => v.k === 'Full pedal' && v.diff && v.now === '900'), band(a).cta + ' | ' + band(a).vals.map(v => v.k + ' ' + v.was + (v.diff ? ' → ' + v.now : '')).join(' ; '));
  tick(a, /Monitor/).go(); ok('ticked again: back to 93', band(a).cta.indexOf('Write 93 maps') === 0 && tick(a, /Monitor/).on, band(a).cta);
  band(a).write();
  ok('written: the limits are lifted and the monitor has followed', c.file.tqLim === 100 && c.file.mon === 1100 && c.file.maxLoad === 400 && band(a).cta.indexOf('Write 5 maps') === 0 && !tick(a, /Monitor/) && !/Torque limits|Pedal maps/.test(band(a).label), c.file.tqLim + ' % · ' + c.file.mon + ' Nm · ' + band(a).label);
  setRow(a, 'Target', 'Max Load', 450);
  ok('a later Max Load has no limit left to lift, and the monitor follows again', !/Torque limits/.test(band(a).label) && tick(a, /Monitor/).on && /Torque monitor × 5/.test(band(a).label), band(a).label);
  setRow(a, 'Target', 'Max Load', 400); a.db.cars.rs3o.rail = 'Simulate'; ok('Simulate names what the draft changed, the pedal maps, the limits and the monitor included', ['KFMIOP', 'KFMIRL', 'KFZW', 'Pedal maps', 'Torque limits', 'Torque monitor'].every(q => chips(a).includes(q)), chips(a).join(', ')); }
// ---- unticked and written: the monitor stays as the file has it, and is offered afterwards, off, like an axis a file already has short
{ let [a, c] = open('rs3o', 'Torque & Timing'); setRow(a, 'Target', 'Max Load', 400); tick(a, /Monitor/).go(); band(a).write();
  ok('written with the monitor unticked: it stays as the file has it and is still offered, off', c.file.mon === 660 && c.file.tqLim === 100 && !!tick(a, /Monitor/) && !tick(a, /Monitor/).on && band(a).cta.indexOf('Write 5 maps') === 0, c.file.mon + ' Nm | ' + band(a).cta);
  tick(a, /Monitor/).go(); ok('and can be written afterwards by itself', band(a).cta.indexOf('Write 10 maps') === 0 && /Monitor maximum 660 → 1,100 Nm/.test(vals(a)), band(a).cta + ' | ' + vals(a)); }
// ---- a Max Load that is lowered lifts the limits it would be capped by, and brings nothing of the monitor
{ let [a, c] = open('rs3o', 'Torque & Timing'); setRow(a, 'Target', 'Max Load', 220); ok('rs3o: a lower Max Load still lifts the limits, scales the pedal maps down with MDNORM, and offers nothing for the monitor', /Torque limits × 6/.test(band(a).label) && /82 → 100/.test(vals(a)) && /Pedal maps × 9/.test(band(a).label) && !tick(a, /Monitor/), band(a).label + ' | ' + vals(a)); }
// ---- a DS1 file already has the limits out of the way; the pedal maps and the monitor follow MDNORM there too
{ let [a, c] = open('rs3', 'Torque & Timing');
  ok('rs3 as opened: nothing of the monitor or the pedal maps', band(a).label === 'KFMIOP · KFMIRL · MDNORM × 3' && !tick(a, /Monitor/) && band(a).cta.indexOf('Write 5 maps') === 0, band(a).label + ' | ' + band(a).cta);
  setRow(a, 'Target', 'Max Load', 470);
  ok('rs3 at 470 %: no torque limit to lift; the pedal maps and the monitor follow MDNORM', !/Torque limits/.test(band(a).label) && /Pedal maps × 9/.test(band(a).label) && tick(a, /Monitor/).on && band(a).cta.indexOf('Write 107 maps') === 0 && /Full pedal 960 → 1,130 Nm/.test(vals(a)) && /Monitor maximum 1,050 → 1,240 Nm/.test(vals(a)), band(a).label + ' | ' + band(a).cta + ' | ' + vals(a));
  tick(a, /Monitor/).go(); ok('rs3: unticked, 102 maps, and the monitor\'s maximum shows as it is', band(a).cta.indexOf('Write 102 maps') === 0 && band(a).vals.some(v => v.k === 'Monitor maximum' && !v.diff && v.was === '1,050'), band(a).cta + ' | ' + band(a).vals.map(v => v.k + ' ' + v.was + (v.diff ? ' → ' + v.now : '')).join(' ; ')); }
// ---- Lambda Target
{ let [a, c] = open('rs3', 'Fueling', 'Lambda Target'); ok('rs3: the threshold is already down, so nothing about it shows', !fields(a, 'Lambda at full load').rows.some(r => /Applies above/.test(r.label)), fields(a, 'Lambda at full load').rows.map(r => r.label).join(' ; '));
  [a, c] = open('rs3o', 'Fueling', 'Lambda Target'); const rows = () => fields(a, 'Lambda at full load').rows;
  ok('rs3o: the file\'s threshold and the one the write will set', rows().find(r => /Applies above exhaust · /.test(r.label)).value === '870' && rows().find(r => r.label === 'Applies above exhaust').value === '150' && rows().find(r => r.label === 'Applies above exhaust').isInput, rows().map(r => r.label + '=' + r.value).join(' ; '));
  ok('rs3o: no map switch, no fuel', pills(a, 'Map switch').length === 0 && pills(a, 'Fuel').length === 0);
  ok('rs3o: nothing to write until the target or the threshold is touched', !band(a).hasCta || band(a).status !== 'ready', band(a).status);
  setRow(a, 'Lambda at full load', 'Target', 0.78);
  ok('rs3o: a new target writes the four state tables and the threshold', band(a).cta.indexOf('Write 5 maps') === 0 && band(a).label === 'Lambda target · Threshold' && /Applies above exhaust 870 → 150 °C/.test(vals(a)), band(a).cta + ' | ' + band(a).label + ' | ' + vals(a));
  setRow(a, 'Lambda at full load', 'Applies above exhaust', 300); ok('rs3o: the threshold can be typed', /Applies above exhaust 870 → 300 °C/.test(vals(a)) && band(a).cta.indexOf('Write 5 maps') === 0, vals(a));
  band(a).write(); ok('rs3o: written and held', c.file.lamThr === 300 && c.file.lamN === 0.78 && rows().find(r => /Applies above exhaust · /.test(r.label)).value === '300' && rows().find(r => r.label === 'Applies above exhaust').value === '300' && band(a).status !== 'ready', c.file.lamThr + ' °C · λ ' + c.file.lamN + ' · ' + band(a).status);
  setRow(a, 'Lambda at full load', 'Applies above exhaust', 150); ok('rs3o: the threshold alone is one map', band(a).cta.indexOf('Write 1 map to') === 0 && band(a).label === 'Lambda target threshold' && /Applies above exhaust 300 → 150 °C/.test(vals(a)), band(a).cta + ' | ' + band(a).label + ' | ' + vals(a)); }
{ let [a, c] = open('rs3o', 'Fueling', 'Lambda Target'); setRow(a, 'Lambda at full load', 'Applies above exhaust', 200); ok('rs3o: typing only the threshold opens the write for it alone', band(a).cta.indexOf('Write 1 map to') === 0 && /Applies above exhaust 870 → 200 °C/.test(vals(a)), band(a).cta + ' | ' + vals(a)); }
// ---- the rest of the path on a stock binary
{ let [a, c] = open('rs3o', 'Torque & Timing'); view(a, 'Knock'); ok('rs3o Knock: the maps of the full-load state', band(a).cta.indexOf('Write 15 maps to') === 0, band(a).cta);
  [a, c] = open('rs3o', 'Boost', 'Boost Request'); ok('rs3o Boost Request: one boost limit, no map switch', pills(a, 'Map switch').length === 0 && !!tbl(a, 'Boost limit') && tbl(a, 'Boost limit').title === 'Boost limit · pressure ratio', tbl(a, 'Boost limit') && tbl(a, 'Boost limit').title);
  [a, c] = open('rs3o', 'Fueling', 'Injectors'); ok('rs3o Injectors: one constant, nothing pending', /^Write KRKATE to/.test(band(a).cta) && band(a).vals.every(v => !v.diff), band(a).cta);
  [a, c] = open('rs3o', 'Logger'); const V = a.VARS(c).map(x => x[0]); ok('rs3o Logger: cam, flap and valve-lift state, no map switch or blend', ['fwnwe', 'fwnwa', 'flb_w'].every(q => V.includes(q)) && !V.includes('map_switch') && !V.includes('blend_ign'), V.length + ' variables');
  ok('rs3o axes: the stock families only', a.axAll(c, 'ign') === 68 && a.axAll(c, 'lam') === 6 && a.axAll(a.db.cars.rs3, 'ign') === 88, a.axAll(c, 'ign') + ' / ' + a.axAll(c, 'lam')); }
console.log(fails ? '\n' + fails + ' FAILED' : '\nall passed');

// the MED17 pages rebuilt on the file's real tables: PID gains, Boost Request, Lambda Target, Intake Temp; and the things that went with them
const { open, view } = require('./open.js'); const C = require('./proto.js');
let fails = 0; const ok = (name, cond, got) => { if (!cond) fails++; console.log((cond ? 'PASS ' : 'FAIL ') + name + (got !== undefined ? '  → ' + got : '')); };
const tbl = (a, name) => a.renderVals().blocks.find(b => (b.isTable || b.isETable) && b.title.indexOf(name) === 0), band = a => a.renderVals().blocks.find(x => x.isBand);
const fields = (a, title) => a.renderVals().blocks.find(b => b.isFields && b.title === title);
const setRow = (a, title, label, val) => { const r = fields(a, title).rows.find(r => r.label === label); if (!r || !r.isInput) return false; r.set({ target: { value: String(val) } }); return true; };
const type = (a, name, r, k, val) => { const cell = tbl(a, name).rows[r].cells[k]; if (!cell.set) return false; cell.set({ target: { value: String(val) } }); return true; };
const cellv = (a, name, r, k) => parseFloat(tbl(a, name).rows[r].cells[k].value), ringed = t => t.rows.reduce((n, r) => n + r.cells.filter(z => /outline/.test(z.ist || '')).length, 0);
const pick = (a, label, opt) => { for (const t of a.renderVals().blocks.filter(b => b.isTop && b.hasPills && b.label === label)) for (const p of t.pills) if (p.label === String(opt)) { p.go(); return true; } return false; };
const stock = c => { c.def = c.defs.find(d => /stock/.test(d)); };
for (const id of ['rs3', 'tt']) {
  const dz = id === 'rs3'; console.log('\n===== ' + id + ' =====');
  // ---- PID gains
  let [a, c] = open(id, 'Boost', 'Boost Control'); view(a, 'PID gains');
  const g = ['KFLDRQ0', 'KFLDRQ1', 'KFLDRQ2'].map(n => tbl(a, n));
  ok('each dynamic gain is a map by boost error and rpm', g.every(t => t && t.isETable && t.xs.length === 6 && t.rows.length === 16), g.map(t => t && t.title + ' ' + t.xs.length + 'x' + t.rows.length).join(' | '));
  ok('P and I have cells from the logs, D has none', ringed(g[0]) > 0 && ringed(g[1]) > 0 && ringed(g[2]) === 0, g.map(ringed).join(','));
  ok('cells without rows stay as the file has them', ringed(g[0]) < 96 && g[0].note === 'Proposed' && g[2].note === a.inRev(c), g.map(t => t.note).join(' | '));
  ok('P stays far lower at small errors than at large ones', cellv(a, 'KFLDRQ0', 8, 0) < cellv(a, 'KFLDRQ0', 8, 3) / 5, cellv(a, 'KFLDRQ0', 8, 0) + ' vs ' + cellv(a, 'KFLDRQ0', 8, 3));
  ok('only the maps that moved are written', band(a).cta === 'Write 2 maps to ' + a.target(c) && band(a).label === 'KFLDRQ0 · KFLDRQ1', band(a).cta + ' | ' + band(a).label);
  ok('a D cell can be typed', type(a, 'KFLDRQ2', 9, 2, 140) && cellv(a, 'KFLDRQ2', 9, 2) === 140 && tbl(a, 'KFLDRQ2').note === '1 by hand', tbl(a, 'KFLDRQ2').note);
  ok('then all three are written', band(a).cta.indexOf('Write 3 maps') === 0 && band(a).label === 'KFLDRQ0 · KFLDRQ1 · KFLDRQ2', band(a).cta + ' | ' + band(a).label);
  const p0 = cellv(a, 'KFLDRQ0', 11, 1); band(a).write();
  ok('after the write the maps hold what was shown, nothing ringed', cellv(a, 'KFLDRQ0', 11, 1) === p0 && cellv(a, 'KFLDRQ2', 9, 2) === 140 && ringed(tbl(a, 'KFLDRQ0')) === 0 && band(a).status === 'done', band(a).status);
  ok('typing after the write opens it again, for that map only', type(a, 'KFLDRQ1', 9, 4, 5) && band(a).cta.indexOf('Write 1 map to') === 0 && band(a).label === 'KFLDRQ1', band(a).cta + ' | ' + band(a).label);
  const tk = band(a).ticks.find(t => /Steady/.test(t.label)); ok('steady-state gains stay behind their tick', !!tk && !tk.on && !tbl(a, 'Steady-state P'));
  // ---- Boost Request
  [a, c] = open(id, 'Boost', 'Boost Request'); let t = tbl(a, 'Boost limit');
  ok('boost limit is the table by rpm and ambient pressure', t && t.isETable && t.xs.length === 6 && t.rows.length === 8 && /map switch 2/.test(t.title), t && t.title);
  ok('it falls toward the top of the rev range, as in the file', cellv(a, 'Boost limit', 7, 4) < cellv(a, 'Boost limit', 0, 4), cellv(a, 'Boost limit', 0, 4) + ' → ' + cellv(a, 'Boost limit', 7, 4));
  ok('nothing changed: no button, and nothing points at another page', !band(a).hasCta && band(a).status === 'none', String(band(a).cta));
  const shape0 = cellv(a, 'Boost limit', 7, 4) / cellv(a, 'Boost limit', 0, 4);
  ok('one number fills the table', setRow(a, 'Map switch 2', 'Boost', 2900) && Math.abs(cellv(a, 'Boost limit', 0, 4) - 2900 / 1013) < 0.011 && ringed(tbl(a, 'Boost limit')) === 48, cellv(a, 'Boost limit', 0, 4));
  ok('and keeps the shape over rpm', Math.abs(cellv(a, 'Boost limit', 7, 4) / cellv(a, 'Boost limit', 0, 4) - shape0) < 0.01, (cellv(a, 'Boost limit', 7, 4) / cellv(a, 'Boost limit', 0, 4)).toFixed(3) + ' vs ' + shape0.toFixed(3));
  ok('one switch: its two fuel tables, and the ceiling it would pass', band(a).cta.indexOf('Write 3 maps') === 0 && band(a).label === 'Boost limit · Ceiling', band(a).cta + ' | ' + band(a).label);
  setRow(a, 'Map switch 2', 'Boost', 3200); let b = band(a);
  ok('a boost the load limit would cap lifts it, and it is said', /Load limit/.test(b.label) && b.vals.some(v => v.k === 'Load limit' && v.was === '320' && +v.now > 320 && v.diff), b.label + ' | ' + b.vals.map(v => v.k + ' ' + v.was + '→' + v.now).join(' ; '));
  ok(dz ? 'the compressor-outlet limit is lifted where the definition holds one' : 'no compressor-outlet limit on this definition', dz ? /Compressor-outlet limit/.test(b.label) && b.cta.indexOf('Write 7 maps') === 0 : !/Compressor/.test(b.label) && b.cta.indexOf('Write 5 maps') === 0, b.cta + ' | ' + b.label);
  ok('a cell can be typed over the fill', type(a, 'Boost limit', 7, 4, 2.6) && cellv(a, 'Boost limit', 7, 4) === 2.6 && tbl(a, 'Boost limit').note === '1 by hand', tbl(a, 'Boost limit').note);
  b = band(a); b.toggleAll(); ok('all ten map switches', band(a).cta.indexOf('Write ' + (dz ? 61 : 41) + ' maps') === 0, band(a).cta); band(a).toggleAll();
  band(a).write(); ok('after the write the file holds the table as shown', Math.abs(cellv(a, 'Boost limit', 0, 4) - 3.16) < 0.011 && cellv(a, 'Boost limit', 7, 4) === 2.6 && c.file.boost[2] !== 2650 && c.file.loadLim > 320 && !band(a).hasCta, cellv(a, 'Boost limit', 0, 4) + ' · ' + cellv(a, 'Boost limit', 7, 4) + ' · load limit ' + c.file.loadLim);
  ok('nothing is ever lowered', (setRow(a, 'Map switch 2', 'Boost', 2400), band(a).vals.every(v => v.k !== 'Load limit' && v.k !== 'Ceiling')) && band(a).cta.indexOf('Write 2 maps') === 0, band(a).cta + ' | ' + band(a).label);
  ok('a new fill scales the cell set by hand with the rest', Math.abs(cellv(a, 'Boost limit', 7, 4) - 2.6 * 2400 / c.file.boost[2]) < 0.011, cellv(a, 'Boost limit', 7, 4));
  pick(a, 'Map switch', 5); ok('another map switch has its own table', /map switch 5/.test(tbl(a, 'Boost limit').title) && Math.abs(cellv(a, 'Boost limit', 0, 4) - 1500 / 1013) < 0.011, tbl(a, 'Boost limit').title + ' ' + cellv(a, 'Boost limit', 0, 4));
  // the lift shows on Intake Temp, where the load limit is
  [a] = [a]; c.rail = 'Boost'; c.step.Boost = 'Intake Temp'; c.ms = 2;
  ok('Intake Temp shows the load limit by manifold temperature, lifted', tbl(a, 'Load limit') && tbl(a, 'Load limit').xs.length === 12 && tbl(a, 'Load limit').rows.length === 7 && cellv(a, 'Load limit', 0, 5) === c.file.loadLim, tbl(a, 'Load limit') && tbl(a, 'Load limit').title + ' cool ' + cellv(a, 'Load limit', 0, 5));
  ok('hot rows stay below the cool ones', cellv(a, 'Load limit', 6, 5) < cellv(a, 'Load limit', 0, 5) * 0.8, cellv(a, 'Load limit', 6, 5) + ' vs ' + cellv(a, 'Load limit', 0, 5));
  // ---- Intake Temp
  [a, c] = open(id, 'Boost', 'Intake Temp'); t = tbl(a, 'I-limit by outside air temperature');
  ok('the I-limit offset by outside air temperature is shown as the file has it, not calculated', t && t.isETable && t.xs.length === 8 && t.rows.length === 16 && ringed(t) === 0 && !/Calculated/.test(t.note || ''), t && t.title + ' | ' + t.note);
  t = tbl(a, 'LDIATA'); ok('LDIATA is a curve by intake temperature, calculated', t && t.isETable && t.xs.length === 8 && t.rows.length === 1 && /Calculated/.test(t.note || ''), t && t.title + ' | ' + t.note);
  ok('cold comes down, 20 °C and warmer keep the file', cellv(a, 'LDIATA', 0, 0) < cellv(a, 'LDIATA', 0, 3) && cellv(a, 'LDIATA', 0, 3) < 0 && cellv(a, 'LDIATA', 0, 0) >= -15 && ringed(t) === 4 && t.rows[0].cells.slice(4).every(z => Number(z.value) === 0 && !/outline/.test(z.ist || '')), t.rows[0].cells.map(z => z.value).join(' '));
  ok('never by more than 15 % duty', t.rows.every(r => r.cells.every(z => parseFloat(z.value) >= -17.5)), Math.min.apply(null, t.rows.map(r => Math.min.apply(null, r.cells.map(z => parseFloat(z.value))))));
  ok('one map to write; the load limit is not touched unless typed', band(a).cta.indexOf('Write 1 map to') === 0 && band(a).label === 'LDIATA', band(a).cta + ' | ' + band(a).label);
  ok('a hot load-limit cell can be typed', type(a, 'Load limit', 5, 6, 215) && band(a).cta.indexOf('Write 3 maps') === 0 && band(a).label === 'LDIATA · Load limit', band(a).cta + ' | ' + band(a).label);
  ok('a cell of the outside-air table can be typed, and then it is written too', type(a, 'I-limit by outside air', 10, 1, -3.5) && band(a).cta.indexOf('Write 4 maps') === 0 && band(a).label === 'LDIATA · I-limit by outside air · Load limit', band(a).cta + ' | ' + band(a).label);
  band(a).write(); ok('written and held', cellv(a, 'Load limit', 5, 6) === 215 && cellv(a, 'I-limit by outside air', 10, 1) === -3.5 && band(a).status === 'done' && ringed(tbl(a, 'LDIATA')) === 0, band(a).status);
  // ---- Lambda Target
  [a, c] = open(id, 'Fueling', 'Lambda Target'); t = tbl(a, 'Lambda target');
  ok('lambda target is the switch table by load and rpm, per fuel', t && t.isETable && t.xs.length === (dz ? 12 : 15) && t.rows.length === 16 && /Gasoline 2/.test(t.title), t && t.title + ' ' + t.xs.length + 'x' + t.rows.length);
  ok('1 at low load, the target at full load', cellv(a, 'Lambda target', 12, 0) === 1 && cellv(a, 'Lambda target', 12, t.xs.length - 1) === 0.8, cellv(a, 'Lambda target', 12, 0) + ' … ' + cellv(a, 'Lambda target', 12, t.xs.length - 1));
  ok('nothing changed: no button', !band(a).hasCta);
  ok('the target fills the table', setRow(a, 'Lambda at full load', 'Target', 0.77) && cellv(a, 'Lambda target', 12, t.xs.length - 1) === 0.77 && ringed(tbl(a, 'Lambda target')) > 0 && band(a).cta.indexOf('Write 1 map to') === 0, band(a).cta);
  pick(a, 'Fuel', 'Ethanol'); ok('ethanol has its own target', /Ethanol 2/.test(tbl(a, 'Lambda target').title) && fields(a, 'Lambda at full load').rows[0].value === '0.78', tbl(a, 'Lambda target').title);
  setRow(a, 'Lambda at full load', 'Target', 0.75); ok('both fuels changed: two maps', band(a).cta.indexOf('Write 2 maps') === 0 && band(a).vals.length === 2, band(a).cta + ' | ' + band(a).vals.map(v => v.k + ' ' + v.was + '→' + v.now).join(' ; '));
  ok('a cell can be typed', type(a, 'Lambda target', 15, 11, 0.74) && tbl(a, 'Lambda target').note === '1 by hand');
  band(a).write(); ok('written: the file holds both targets and the typed cell', c.file.lamT.Gasoline[2] === 0.77 && c.file.lamT.Ethanol[2] === 0.75 && c.file.lamT.Gasoline[3] == null && cellv(a, 'Lambda target', 15, 11) === 0.74 && !band(a).hasCta, JSON.stringify([c.file.lamT.Gasoline[2], c.file.lamT.Ethanol[2]]));
  // ---- on a stock definition each table exists once
  [a, c] = open(id, 'Boost', 'Boost Request'); stock(c);
  ok('stock: one boost-limit table, no map-switch picker', tbl(a, 'Boost limit').title === 'Boost limit · pressure ratio' && !a.renderVals().blocks.some(b => b.isTop && b.label === 'Map switch'), tbl(a, 'Boost limit').title);
  setRow(a, 'Boost limit', 'Boost', 2900); ok('stock: one table and the ceiling', band(a).cta.indexOf('Write 2 maps') === 0, band(a).cta);
  c.rail = 'Fueling'; c.step.Fueling = 'Lambda Target'; ok('stock definition: the lambda target goes to the table of each flap and valve-lift state', tbl(a, 'Lambda target').title === 'Lambda target · λ' && (setRow(a, 'Lambda at full load', 'Target', 0.79), band(a).cta.indexOf('Write 4 maps to') === 0), band(a).cta);
  c.rail = 'Boost'; c.step.Boost = 'Intake Temp'; ok('stock: one load-limit table', tbl(a, 'Load limit').title === 'Load limit · %' && (type(a, 'Load limit', 5, 6, 222), band(a).cta.indexOf('Write 2 maps') === 0), band(a).cta);
  c.step.Boost = 'Boost Control'; view(a, 'PID gains'); ok('stock: the same three gain maps', ['KFLDRQ0', 'KFLDRQ1', 'KFLDRQ2'].every(n => tbl(a, n) && tbl(a, n).xs.length === 6));
  // ---- the steps are in the flow and on the tabs
  [a, c] = open(id, 'Fueling', 'Injectors'); ok('Lambda Target and Intake Temp are steps of the car', a.stepsOf(c, 'Fueling').includes('Lambda Target') && a.stepsOf(c, 'Boost').join().indexOf('Intake Temp') > 0, a.stepsOf(c, 'Fueling').join(' · ') + ' | ' + a.stepsOf(c, 'Boost').join(' · '));
  ok('gasoline density opens on 0.7135 and nothing is pending because of it', fields(a, 'Fuel').rows[0].value === '0.7135' && band(a).vals.every(v => !v.diff), band(a).vals.map(v => v.was + '→' + v.now).join(' ; '));
}
// ---- ME7 is as it was
{ let [a, c] = open('s4', 'Boost', 'Boost Control'); view(a, 'PID gains'); ok('ME7 PID gains unchanged: the dynamic gain by rpm, three maps', tbl(a, 'LDRQ0DY') && tbl(a, 'LDRQ0DY').xs.length === 16 && band(a).cta.indexOf('Write 3 maps') === 0 && band(a).label === 'LDRQ0DY · LDRQ1DY · KFLDRQ2', band(a).cta + ' | ' + band(a).label);
  [a, c] = open('s4', 'Fueling', 'Lambda Target'); ok('ME7 Lambda Target has no button until something is typed', !band(a).hasCta && (setRow(a, 'Lambda at full load', 'Target', 0.8), band(a).cta.indexOf('Write LAMFA') === 0), band(a).cta); }
// ---- no write band points at another page, on any car, page or view
{ const app = new C({}), hits = [];
  for (const id of app.db.order) { const c = app.db.cars[id]; app.db.mode = 'car'; app.db.carId = id; app.db.cust = c.cust;
    for (const rail of app.railItems(c)) { c.rail = rail; const steps = app.stepsOf(c, rail).map(s => s.replace(/ \(BETA\)$/, ''));
      for (const step of (steps.length ? steps : [null])) { if (step) c.step[rail] = step; const look = tag => { const v = app.renderVals(); v.blocks.filter(b => b.isBand && b.hasCta && /^Next/.test(b.cta)).forEach(b => hits.push(id + ' ' + rail + '/' + step + ' ' + tag + ': ' + b.cta)); return v; };
        const v = look(''); for (const t of v.blocks.filter(b => b.isTop && b.hasPills)) for (const p of t.pills) { p.go(); look(p.label); } } } }
  ok('no write band says Next', hits.length === 0, hits.slice(0, 4).join(' ; ')); }
console.log(fails ? '\n' + fails + ' FAILED' : '\nall passed');

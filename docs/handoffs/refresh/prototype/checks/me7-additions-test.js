// KFKHFM and the MAF limits, the underboost fault, timing by intake temperature, and the consumption display
const { open } = require('./open.js');
let fails = 0; const ok = (name, cond, got) => { if (!cond) fails++; console.log((cond ? 'PASS ' : 'FAIL ') + name + (got !== undefined ? '  → ' + got : '')); };
const V = a => a.renderVals(), band = a => V(a).blocks.find(x => x.isBand), cta = a => (band(a).hasCta ? band(a).cta : ''), fresh = a => { a._scans = {}; }, num = t => parseFloat(t);
const tbl = (a, name) => V(a).blocks.find(b => (b.isTable || b.isETable) && b.title.indexOf(name) === 0), fields = (a, t) => V(a).blocks.find(b => b.isFields && b.title === t), row = (a, t, l) => fields(a, t).rows.find(r => r.label === l);
const pills = a => V(a).blocks.find(b => b.isTop).pills, view = (a, n) => pills(a).find(p => p.label === n).go(), vals = a => band(a).vals.filter(v => v.diff).map(v => v.k + ' ' + v.was + ' → ' + v.now + ' ' + v.unit).join(' ; ');
const ringed = t => t.rows.reduce((n, r) => n + r.cells.filter(x => /outline:1.5px/.test(x.ist || '')).length, 0);

// ---- the consumption display follows the injector
{ const [a, c] = open('s4', 'Fueling', 'Injectors');
  ok('as opened the injector write is KRKTE alone', band(a).label === 'KRKTE' && /^Write KRKTE to/.test(cta(a)), band(a).label);
  row(a, 'Fuel Injector', 'Injector Size').set({ target: { value: '630' } });
  ok('a new injector size: KVB goes in the same write, at the injector\'s flow', band(a).label === 'KRKTE · KVB' && /^Write 2 maps to/.test(cta(a)) && /Consumption display \d+ → 630 cm³\/min/.test(vals(a)), band(a).label + ' | ' + vals(a));
  band(a).write(); fresh(a);
  ok('written: the file holds it, and the write is KRKTE alone again', c.file.kvb === 630 && band(a).label === 'KRKTE' && band(a).status !== 'ready', c.file.kvb + ' ' + band(a).label);
  const d = a.draftOf(c); ok('the draft lists both', (d.chg.KRKTE || []).join() === 'KRKTE,KVB', JSON.stringify(d.chg)); }
for (const id of ['gti', 'a3']) { const [a, c] = open(id, 'Fueling', 'Injectors'); row(a, 'Fuel Injector', V(a).blocks.find(b => b.isFields).rows[0].label).set({ target: { value: '500' } }); ok(id + ': no KVB', !/KVB/.test(band(a).label), band(a).label); }

// ---- KFKHFM and the MAF limits
{ const [a, c] = open('s4', 'Fueling', 'MAF'); const t = tbl(a, 'KFKHFM'), L = fields(a, 'MAF limits');
  ok('KFKHFM sits under MLHFM: 14 loads by 14 rpm, proposed', !!t && t.xs.length === 14 && t.rows.length === 14 && t.note === 'Proposed' && t.corner === 'rpm \\ load', t && t.xs.length + 'x' + t.rows.length);
  const R = ringed(t), out = t.rows.filter(r => r.h < 1240 || r.h > 4520).every(r => r.cells.every(x => !/outline:1.5px/.test(x.ist || '')));
  ok('only cells the logs cover move, and they are marked', R > 20 && R < 120 && out && t.rows.every(r => r.cells.every(x => num(x.value) > 0.95 && num(x.value) < 1.09)), R + ' cells');
  ok('the limits card: the highest airflow logged, KFMLDMX and MLMAX', L.rows.map(r => r.label).join() === 'Highest airflow logged,KFMLDMX,MLMAX' && /cells lifted/.test(L.rows[1].value) && /750 → \d+/.test(L.rows[2].value), L.rows.map(r => r.value + ' ' + r.unit).join(' | '));
  ok('one write takes the curve, the correction map and the two limits', band(a).label === 'MLHFM · KFKHFM · KFMLDMX · MLMAX' && /^Write 4 maps to/.test(cta(a)), band(a).label);
  view(a, 'Correction'); ok('the other views name the same write without the page\'s detail', /^MLHFM · KFKHFM/.test(band(a).label), band(a).label); view(a, 'MLHFM');
  band(a).write(); fresh(a);
  const t2 = tbl(a, 'KFKHFM'), L2 = fields(a, 'MAF limits');
  ok('written: the map is the file\'s, the limits are clear and MLMAX is raised, nothing is left', /^In R/.test(t2.note) && ringed(t2) === 0 && c.file.mlmax > 750 && L2.rows[1].value === 'Clear' && !/→/.test(L2.rows[2].value) && band(a).status !== 'ready' && band(a).label === 'MLHFM · KFKHFM', c.file.mlmax + ' | ' + band(a).label + ' ' + band(a).status);
  t2.rows[5].cells[4].set({ target: { value: '1.060' } });
  ok('a cell typed by hand brings the write back', tbl(a, 'KFKHFM').note === '1 by hand' && band(a).status === 'ready'); }
{ const [a, c] = open('a3', 'Fueling', 'MAF'); ok('Motronic has no KFKHFM: the write is MLHFM alone', !tbl(a, 'KFKHFM') && band(a).label === 'MLHFM', band(a).label); }

// ---- timing by intake temperature
{ const [a, c] = open('s4', 'Boost', 'Intake Temp'); const t = tbl(a, 'KFZWWLNM'), ch = V(a).blocks.filter(b => b.isChart);
  ok('two charts side by side: boost and knock against intake temperature', ch.length === 2 && ch[1].title === 'Knock against intake temperature', ch.map(x => x.title).join(' | '));
  ok('KFZWWLNM is the fifth table: 12 intake temperatures by 12 rpm, in ° crank', !!t && t.xs.length === 12 && t.rows.length === 12 && /° crank/.test(t.title) && band(a).label === 'KFTARX · KFTARXZK · LDIATA · FWFTBRTA · KFZWWLNM' && /^Write 5 maps to/.test(cta(a)), band(a).label);
  const hot = t.rows.find(r => r.h === 4000), cold = t.rows.find(r => r.h === 1000), k60 = t.xs.findIndex(x => /^60/.test(String(x.t))), k20 = t.xs.findIndex(x => /^20/.test(String(x.t)));
  ok('timing comes out only in warm air, from the rpm the knock was logged at, and those cells are marked', /outline/.test(hot.cells[k60].ist) && !/outline/.test(hot.cells[k20].ist || '') && !/outline/.test(cold.cells[k60].ist || '') && num(hot.cells[k60].value) < num(cold.cells[k60].value), hot.cells[k60].value + ' vs ' + cold.cells[k60].value);
  ok('nothing is added anywhere', t.rows.every(r => r.cells.every((x, k) => num(x.value) <= num(cold.cells[k].value) + 0.01)));
  band(a).write(); fresh(a);
  ok('written: the table is the file\'s', /^In R/.test(tbl(a, 'KFZWWLNM').note) && ringed(tbl(a, 'KFZWWLNM')) === 0 && band(a).status !== 'ready'); }

// ---- the underboost fault
{ const [a, c] = open('s4', 'Boost', 'Boost Control');
  ok('ME7 Boost Control has a Faults view; MED17 and MED9 do not', pills(a).map(p => p.label).join() === 'Linearization,PID gains,Faults' && ['rs3', 'gti'].every(id => { const [b] = open(id, 'Boost', 'Boost Control'); return !pills(b).some(p => p.label === 'Faults'); }));
  view(a, 'Faults');
  const ch = V(a).blocks.find(b => b.isChart), n = tbl(a, 'NDLDRAPU'), F = fields(a, 'Underboost fault');
  ok('the page: time to boost by rpm with TDLDRA across it, NDLDRAPU by ambient pressure, and the three constants', ch.title === 'Time to boost' && ch.series.length === 2 && n.xs.map(x => x.t).join() === '700,1000' && F.rows.map(r => r.label).join() === 'TDLDRA,EDLDRP,SDLDRL' && F.rows.map(r => r.value).join() === '1.5,100,84.75', F.rows.map(r => r.label + ' ' + r.value).join(' | '));
  const v = n.rows[0].cells.map(x => num(x.value));
  ok('the check is moved up to where the pulls are there in time, both ambient points by the same amount, and marked', v[1] > 2600 && v[0] - v[1] === 400 && n.note === 'Proposed' && ringed(n) === 2, v.join(' '));
  ok('only NDLDRAPU is in the write, and the band shows where the check now starts', band(a).label === 'NDLDRAPU' && /^Write NDLDRAPU to/.test(cta(a)) && /Checked from 2,600 → [\d,]+ rpm/.test(vals(a)) && !/Short for/.test(vals(a)), band(a).label + ' | ' + vals(a));
  fresh(a); ok('it waits quietly: the rail is not lit by it', a.scan(c).find(s => s.view === 'Faults').quiet === true);
  band(a).write(); fresh(a);
  ok('written: the file holds it and nothing is left', c.file.ldra.n[1] === v[1] && c.file.ldra.n[0] === v[0] && /^In R/.test(tbl(a, 'NDLDRAPU').note) && band(a).status !== 'ready', JSON.stringify(c.file.ldra));
  row(a, 'Underboost fault', 'TDLDRA').set({ target: { value: '2' } });
  ok('a constant typed by hand is its own write, and the line on the chart moves', band(a).label === 'TDLDRA' && /^Write TDLDRA to/.test(cta(a)) && /Short for 1.50 → 2.00 s/.test(vals(a)) && / ty/.test(row(a, 'Underboost fault', 'TDLDRA').cls), band(a).label + ' | ' + vals(a)); }
{ const [a, c] = open('s4', 'Setup'); const r = V(a).blocks.find(b => b.isRows && b.title === 'Maps in the definition'); ok('Setup lists the new maps', ['KFKHFM', 'KFZWWLNM', 'NDLDRAPU'].every(k => r.rows.find(x => x.cells[0].t === k))); }
console.log(fails ? fails + ' FAILED' : 'all passed');

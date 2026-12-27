// Throttle Handoff with two maps for two jobs, and the Pedal tab on Torque & Timing
const { open } = require('./open.js');
let fails = 0; const ok = (name, cond, got) => { if (!cond) fails++; console.log((cond ? 'PASS ' : 'FAIL ') + name + (got !== undefined ? '  → ' + got : '')); };
const V = a => a.renderVals(), band = a => V(a).blocks.find(x => x.isBand), cta = a => (band(a).hasCta ? band(a).cta : ''), fresh = a => { a._scans = {}; };
const tblOf = (a, name) => V(a).blocks.find(b => (b.isTable || b.isETable) && b.title.indexOf(name) === 0), chart = a => V(a).blocks.find(b => b.isChart);
const num = t => parseFloat(t), rowOf = (t, h) => t.rows.find(r => String(r.h) === String(h));
// the first ratio column a row lets the plate go in
const opens = (t, h) => { const r = rowOf(t, h), k = r.cells.findIndex(c => num(c.t) >= 1); return k < 0 ? 99 : k; };

// ---- Throttle Handoff
{ const [a, c] = open('s4', 'Boost', 'Throttle Handoff');
  const ch = chart(a), D = tblOf(a, 'KFVPDKSD'), E = tblOf(a, 'KFVPDKSE');
  ok('chart: the boost the turbo holds and the boost that is there within the window', ch.title === 'Boost by rpm' && ch.legend.map(g => g.label).join() === 'Holds,Within' && ch.series.length === 2, ch.legend.map(g => g.label).join());
  const knob = ch.legend[1];
  ok('the window is a typed number in the legend, half a second as opened', knob.hasIn && knob.value === '0.5' && knob.after === 's' && !ch.legend[0].hasIn, knob.value + ' ' + knob.after);
  ok('two tables, named for their jobs', /dynamic/.test(D.title) && /steady/.test(E.title), D.title + ' | ' + E.title);
  const rows = [2500, 3500, 4000, 5000, 6000];
  ok('where the turbo is still spooling the dynamic map lets the plate go earlier than the steady one', opens(D, 3500) < opens(E, 3500) && opens(D, 4000) < opens(E, 4000), rows.map(r => r + ':' + opens(D, r) + '/' + opens(E, r)).join(' '));
  ok('and never later, at any rpm', D.rows.every(r => opens(D, r.h) <= opens(E, r.h)));
  ok('where boost is there at once the two agree', opens(D, 6000) === opens(E, 6000) && opens(D, 6500) === opens(E, 6500), opens(D, 6000) + '/' + opens(E, 6000));
  ok('below the release the plate is held at the edge, 0.965', num(rowOf(E, 4000).cells[0].t) === 0.965 && num(rowOf(D, 6000).cells[0].t) === 0.965);
  ok('band writes both', band(a).label === 'KFVPDKSD · KFVPDKSE' && /^Write 2 maps to/.test(cta(a)), band(a).label + ' | ' + cta(a));
  const before = opens(D, 4000), e0 = opens(E, 4000);
  knob.set({ target: { value: '2' } });
  const ch2 = chart(a), D2 = tblOf(a, 'KFVPDKSD'), E2 = tblOf(a, 'KFVPDKSE');
  ok('a longer window: the dynamic map moves towards the steady one, which does not move', opens(D2, 4000) > before && opens(E2, 4000) === e0 && / ty/.test(ch2.legend[1].cls), before + ' → ' + opens(D2, 4000) + ' steady ' + e0 + ' → ' + opens(E2, 4000));
  band(a).write(); fresh(a);
  ok('written: the window is kept with the file, and nothing is left to write', c.file.spoolW === 2 && c.inp.spoolW === undefined && chart(a).legend[1].value === '2' && !/^Write/.test(cta(a)) && tblOf(a, 'KFVPDKSD').note !== 'Proposed', c.file.spoolW + ' | ' + cta(a) + ' | ' + tblOf(a, 'KFVPDKSD').note);
  chart(a).legend[1].set({ target: { value: '0.5' } });
  ok('typed again after a write: proposed again, and the write is back', tblOf(a, 'KFVPDKSD').note === 'Proposed' && /^Write 2 maps to/.test(cta(a)), cta(a)); }
{ const [a, c] = open('gti', 'Boost', 'Throttle Handoff'); const ch = chart(a);
  ok('MED9 keeps its one map on the boost the turbo holds: one line, no window', ch.legend.length === 1 && !ch.legend[0].hasIn && ch.series.length === 1 && !!tblOf(a, 'KFVPDKLD') && band(a).label === 'KFVPDKLD', ch.legend.map(g => g.label).join() + ' | ' + band(a).label); }

// ---- Pedal
const pills = a => V(a).blocks.find(b => b.isTop).pills.map(p => p.label).join();
const openPedal = id => { const [a, c] = open(id, 'Torque & Timing'); V(a).blocks.find(b => b.isTop).pills.find(p => p.label === 'Pedal').go(); return [a, c]; };
const cell = (a, ped, k) => rowOf(tblOf(a, 'KFPED'), ped).cells[k], lineRow = (a, k) => { const t = tblOf(a, 'KFPED'), r = t.rows.find(r => /0 -3px 0/.test(r.cells[k].st)); return r ? r.h : null; };
{ const [a, c] = open('s4', 'Torque & Timing');
  ok('ME7: Pedal sits between Maps and Knock', pills(a) === 'Maps,Pedal,Knock', pills(a));
  { const [b] = open('gti', 'Torque & Timing'); ok('gti (MED9): no Pedal tab', !/Pedal/.test(pills(b)), pills(b)); }
  for (const id of ['rs3', 'tt', 'rs3o']) { const [b] = open(id, 'Torque & Timing'); ok(id + ': Pedal sits after KFZW, before Knock', pills(b) === 'Maps,KFZW,Pedal,Knock', pills(b)); } }
{ const [a, c] = openPedal('s4'); const t = tblOf(a, 'KFPED'), ch = chart(a);
  ok('the stock pedal map: 16 pedal rows by 12 rpm columns, as the file has it', t.rows.length === 16 && t.xs.length === 12 && t.rows[0].h === 0 && t.rows[15].h === 95 && t.xs[0].t === 500 && cell(a, 30, 5).value === '46.7' && /^In R/.test(t.note), t.rows.length + 'x' + t.xs.length + ' ' + cell(a, 30, 5).value + ' ' + t.note);
  ok('no logs needed: the two knobs, the chart, the table and the band', V(a).blocks.filter(b => !b.isTop).map(b => (b.isFields ? 'fields' : b.isChart ? 'chart' : b.isETable ? 'etable' : b.isBand ? 'band' : '?')).join() === 'fields,etable,chart,etable,band' && !V(a).blocks.find(b => b.isTop).hasChip, V(a).blocks.map(b => (b.isChart ? 'chart' : b.isETable ? 'etable' : b.isBand ? 'band' : b.isTop ? 'top' : '?')).join());
  ok('chart: the pedal position boost is asked from, by rpm, one line as opened', ch.title === 'Boost asked from' && ch.series.length === 1 && ch.legend.length === 0 && ch.pts.length >= 4, ch.series.length + ' series, ' + ch.pts.length + ' points');
  ok('the same line runs through the table: one cell per column that asks for boost, none where the car never does', lineRow(a, 9) != null && lineRow(a, 11) != null && lineRow(a, 0) == null && lineRow(a, 3) == null, [0, 3, 5, 7, 8, 9, 10, 11].map(k => t.xs[k].t + ':' + lineRow(a, k)).join(' '));
  ok('the band is there to write, with nothing changed', band(a).label === 'KFPED' && band(a).hasCta && /^Write KFPED to/.test(cta(a)) && band(a).status !== 'ready' && !band(a).hasNote, band(a).status + ' | ' + cta(a));
  ok('torque monitor tick is there and off', band(a).ticks.length === 1 && band(a).ticks[0].label === 'Torque Monitor' && band(a).ticks[0].maps === 'KFMPED_UM' && !band(a).ticks[0].on && !tblOf(a, 'KFMPED_UM'));
  fresh(a); ok('as opened it does not light the rail', a.dotOf(a.scan(c).filter(s => s.rail === 'Torque & Timing' && s.view === 'Pedal')) === '');
  // ask for more at 30 % pedal and 3500 rpm
  const was = lineRow(a, 9); cell(a, 30, 9).set({ target: { value: '60' } });
  const t2 = tblOf(a, 'KFPED'), ch2 = chart(a);
  ok('typed: amber, counted, and the write is ready', /--am/.test(cell(a, 30, 9).ist) && t2.note === '1 by hand' && band(a).status === 'ready', t2.note + ' ' + band(a).status);
  ok('the line moves up the pedal in that column, and the chart shows where it was', lineRow(a, 9) === 30 && was > 30 && ch2.series.length === 2 && ch2.legend.map(g => g.label).join().indexOf('Entered') > 0, was + ' → ' + lineRow(a, 9) + ' | ' + ch2.legend.map(g => g.label).join());
  ok('unticked, the band says the monitor has not followed', band(a).hasNote && /^Torque monitor not raised at \d+ points?$/.test(band(a).note), band(a).note);
  band(a).ticks[0].go();
  const um = tblOf(a, 'KFMPED_UM');
  ok('ticked: the monitor\'s pedal map joins the write, raised where the pedal map was and marked there', !!um && band(a).label === 'KFPED · KFMPED_UM' && /^Write 2 maps to/.test(cta(a)) && !band(a).hasNote && um.rows.some(r => r.cells.some(x => /box-shadow/.test(x.st))) && um.note === 'Calculated', band(a).label + ' | ' + cta(a));
  const D = a.PED(), g0 = D.um.map(r => r.slice()), shown = um.rows.map(r => r.cells.map(x => num(x.t)));
  ok('raised only: no cell of the monitor\'s map goes down, and none passes 99.6', shown.every((r, i) => r.every((z, k) => z >= g0[i][k] - 0.051 && z <= 99.6)) && shown.some((r, i) => r.some((z, k) => z > g0[i][k] + 0.05)));
  band(a).write(); fresh(a);
  ok('written: the cell is the file\'s, the monitor holds its raise, nothing is left', cell(a, 30, 9).value === '60.0' && !cell(a, 30, 9).ist && Array.isArray(c.file.pedUm) && tblOf(a, 'KFMPED_UM').note !== 'Calculated' && band(a).status !== 'ready' && chart(a).series.length === 1, cell(a, 30, 9).value + ' ' + band(a).status);
  const d = a.draftOf(c); ok('the draft lists it as Pedal with both maps', d.changes.includes('Pedal') && (d.chg.Pedal || []).join() === 'KFPED,KFMPED_UM', d.changes.join() + ' | ' + JSON.stringify(d.chg.Pedal)); }
{ const [a, c] = openPedal('s4');
  cell(a, 30, 9).set({ target: { value: '60' } }); band(a).write(); fresh(a);
  ok('written without the tick: the note stays, and ticking brings the write back for the monitor alone', band(a).hasNote && band(a).status !== 'ready' && (band(a).ticks[0].go(), band(a).status === 'ready' && /^Write 2 maps/.test(cta(a))), band(a).note + ' | ' + cta(a)); }
{ const [a, c] = openPedal('s4');
  cell(a, 30, 9).set({ target: { value: '20' } });
  ok('a lowered cell asks the monitor for nothing', !band(a).hasNote && band(a).status === 'ready', band(a).note);
  tblOf(a, 'KFPED').actions[0].go();
  ok('Reset puts the file\'s values back', cell(a, 30, 9).value === '26.7' && band(a).status !== 'ready'); }
{ const [a, c] = openPedal('uf'); ok('the other ME7 cars have the tab too', !!tblOf(a, 'KFPED') && /^Write KFPED to/.test(cta(a)), cta(a)); }
{ const [a, c] = open('s4', 'Setup'); const r = V(a).blocks.find(b => b.isRows && b.title === 'Maps in the definition'); ok('Setup lists KFPED', !!r.rows.find(x => x.cells[0].t === 'KFPED')); }

// ---- Pedal on MED17: nine maps on one tab, one write
const tabs17 = a => V(a).blocks.filter(b => b.isETable && /^Pedal map/.test(b.title)), pm = (a, n) => tabs17(a)[n - 1], lineCol = (t, rpm) => { const r = rowOf(t, rpm), k = r.cells.findIndex(x => /-3px 0 0/.test(x.st)); return k < 0 ? null : t.xs[k].t; };
{ const [a, c] = openPedal('rs3'); const T = tabs17(a);
  ok('rs3: the knobs, then nine pedal maps on the one tab, numbered, in Nm, and the band', T.length === 9 && T.every((t, i) => t.title === 'Pedal map ' + (i + 1) + ' · Nm') && V(a).blocks.map(b => (b.isTop ? 'top' : b.isFields ? 'fields' : b.isETable ? 'e' : b.isBand ? 'band' : '?')).join('') === 'topfieldsetop' + 'e'.repeat(9) + 'band' && !V(a).blocks.find(b => b.isTop).hasChip, T.map(t => t.title).join(' | ').slice(0, 60));
  ok('laid out as the definition has them: rpm down, pedal across, in two shapes', T.filter(t => t.xs.length === 16 && t.rows.length === 9).length === 7 && T.filter(t => t.xs.length === 8 && t.rows.length === 16).length === 2 && T[0].corner === 'rpm \\ pedal %', T.map(t => t.rows.length + 'x' + t.xs.length).join(' '));
  ok('the two tall ones sit side by side', T[6].rows.length === 16 && T[7].rows.length === 16);
  ok('a DS1 file: full pedal asks for the same torque on every map, the 960 Nm the Maps band shows', T.every(t => t.rows.every(r => num(r.cells[r.cells.length - 1].value) === 960)) && c.file.pedK === 0.96 && c.file.maxLoad === 400, T[0].rows[4].cells[15].value);
  ok('the line: at one share of MDNORM, on the rows where boost can be asked for, and nowhere below', lineCol(pm(a, 1), 600) == null && lineCol(pm(a, 1), 1000) == null && lineCol(pm(a, 1), 3000) != null && T.every(t => t.rows.filter(r => r.cells.some(x => /-3px 0 0/.test(x.st))).length >= 5), [600, 1000, 1500, 3000, 6000].map(n => n + ':' + lineCol(pm(a, 1), n)).join(' '));
  const need = 1000 * 100 / c.file.maxLoad, r3 = rowOf(pm(a, 1), 3000), k3 = r3.cells.findIndex(x => /-3px 0 0/.test(x.st));
  ok('it marks the first pedal position at or past that torque', num(r3.cells[k3].value) >= need && num(r3.cells[k3 - 1].value) < need, r3.cells[k3 - 1].value + ' < ' + need + ' ≤ ' + r3.cells[k3].value);
  ok('one band for all nine, there to write, no tick while nothing asks for more', band(a).label === 'Pedal maps × 9' && /^Write 9 maps to/.test(cta(a)) && band(a).status !== 'ready' && band(a).ticks.length === 0 && !band(a).hasNote, band(a).label + ' | ' + cta(a) + ' | ' + band(a).status);
  fresh(a); ok('as opened it does not light the rail', a.dotOf(a.scan(c).filter(s => s.rail === 'Torque & Timing' && s.view === 'Pedal')) === '');
  // ask for more at 20 % pedal and 3000 rpm on map 2
  const cellOf = (n, rpm, k) => rowOf(pm(a, n), rpm).cells[k], was = cellOf(2, 3000, 6).value;
  cellOf(2, 3000, 6).set({ target: { value: String(num(was) + 150) } });
  ok('typed: amber, counted on its map, the write is ready', /--am/.test(cellOf(2, 3000, 6).ist) && pm(a, 2).note === '1 by hand' && band(a).status === 'ready');
  ok('the torque monitor follows by itself, and its two pedal maps join the write', band(a).ticks.length === 1 && band(a).ticks[0].on && band(a).ticks[0].label === 'Torque Monitor' && band(a).label === 'Pedal maps × 9 · Torque monitor × 2' && /^Write 11 maps to/.test(cta(a)) && !band(a).hasNote, band(a).label + ' | ' + cta(a));
  band(a).ticks[0].go();
  ok('unticked: nine maps, and the band says the monitor has not followed', !band(a).ticks[0].on && band(a).label === 'Pedal maps × 9' && /^Write 9 maps to/.test(cta(a)) && /^Torque monitor not raised at \d+ points?$/.test(band(a).note), band(a).note);
  band(a).write(); fresh(a);
  ok('written without it: the cell is the file\'s, the tick is offered off, the note stays', cellOf(2, 3000, 6).value === String(num(was) + 150) && !cellOf(2, 3000, 6).ist && band(a).ticks.length === 1 && !band(a).ticks[0].on && band(a).hasNote && band(a).status !== 'ready', band(a).note + ' | ' + band(a).status);
  band(a).ticks[0].go(); ok('ticked afterwards: the write is back for the monitor', band(a).status === 'ready' && /^Write 11 maps/.test(cta(a)));
  band(a).write(); fresh(a);
  ok('written with it: nothing left, no tick, no note', band(a).ticks.length === 0 && !band(a).hasNote && band(a).status !== 'ready' && Array.isArray(c.file.pedEnv));
  const d = a.draftOf(c); ok('the draft lists it as Pedal', d.changes.includes('Pedal') && (d.chg.Pedal || []).join() === 'Pedal maps,Torque monitor', JSON.stringify(d.chg.Pedal));
  cellOf(2, 3000, 6).set({ target: { value: String(num(was) - 100) } });
  ok('a lowered cell asks the monitor for nothing', band(a).ticks.length === 0 && band(a).status === 'ready' && /^Write 9 maps/.test(cta(a))); }
{ // a changed MDNORM on Maps takes the typed pedal cells with it
  const [a, c] = openPedal('rs3'); const cellOf = (n, rpm, k) => rowOf(pm(a, n), rpm).cells[k];
  cellOf(1, 3000, 6).set({ target: { value: '777' } }); band(a).ticks[0].go(); band(a).write(); fresh(a);
  const far = cellOf(1, 6000, 15).value;
  V(a).blocks.find(b => b.isTop).pills.find(p => p.label === 'Maps').go();
  V(a).blocks.find(b => b.isFields && b.title === 'Target').rows.find(r => r.label === 'Max Load').set({ target: { value: '480' } });
  ok('Maps still counts the nine pedal maps when MDNORM changes', /Pedal maps × 9/.test(band(a).label), band(a).label);
  band(a).write(); fresh(a);
  V(a).blocks.find(b => b.isTop).pills.find(p => p.label === 'Pedal').go();
  ok('after the write the typed cell and the rest are scaled together: 777 → 932, full pedal 960 → 1,152', cellOf(1, 3000, 6).value === '932' && far === '960' && cellOf(1, 6000, 15).value === '1152' && !cellOf(1, 3000, 6).ist, cellOf(1, 3000, 6).value + ' | ' + far + ' → ' + cellOf(1, 6000, 15).value); }
{ const [a, c] = openPedal('rs3o'); const T = tabs17(a), tops = T.map(t => Math.max.apply(null, t.rows.map(r => num(r.cells[r.cells.length - 1].value))));
  ok('a stock file: nine maps, and full pedal stops short of MDNORM, lower on some maps', T.length === 9 && Math.max.apply(null, tops) === 540 && Math.min.apply(null, tops) < 500 && Math.min.apply(null, tops) >= 470, tops.join(' '));
  ok('its line sits further up the pedal than on the DS1 file', (() => { const [b] = openPedal('rs3'); return lineCol(pm(a, 1), 3000) > lineCol(pm(b, 1), 3000); })(), String(lineCol(pm(a, 1), 3000))); }
{ const [a, c] = openPedal('tt'); ok('tt: the same tab', tabs17(a).length === 9 && /^Write 9 maps to/.test(cta(a))); }

// ---- the knobs, ME7
const shape = (a, l) => V(a).blocks.find(b => b.isFields && b.title === 'Shape').rows.find(r => r.label.indexOf(l) === 0), lineT = a => tblOf(a, 'Boost from'), col = (a, k) => tblOf(a, 'KFPED').rows.map(r => num(r.cells[k].value));
const bf = (a, rpm) => { const t = lineT(a), j = t.xs.findIndex(x => x.t === rpm); return j < 0 ? null : t.rows[0].cells[j]; };
{ const [a, c] = openPedal('s4'); const t = lineT(a), file = [0, 3, 5, 8, 9, 11].map(k => col(a, k));
  ok('Boost from: one typed number for each rpm that asks for boost, from 1250 up, opening on where the line is', t.xs.every(x => x.t >= 1250) && t.xs.map(x => x.t).join() === '1750,2100,2500,3500,4500,6000' && t.rows.length === 1 && num(bf(a, 3500).value) > 42 && num(bf(a, 3500).value) < 50, t.xs.map(x => x.t).join() + ' | ' + t.rows[0].cells.map(x => x.value).join(' '));
  ok('Response opens on 0, and there is no full-pedal knob on ME7', shape(a, 'Response').value === '0' && !shape(a, 'Full pedal'));
  bf(a, 3500).set({ target: { value: '30' } });
  const c9 = col(a, 9), s = 10000 / (97 + a.req(c, 3500) * 6.7);
  ok('a lower Boost from at 3500: the line is at 30 % there, and the request at 30 % is the boost threshold', lineRow(a, 9) === 30 && Math.abs(c9[6] - s) < 0.11 && tblOf(a, 'KFPED').note === 'Calculated' && band(a).status === 'ready', lineRow(a, 9) + ' | ' + c9[6] + ' vs ' + s.toFixed(1));
  ok('the ends of the curve stay put, and below the line every pedal position asks for more than it did', c9[0] === 0 && c9[15] === 100 && [1, 2, 3, 4, 5].every(r => c9[r] > file[3][r]), c9.slice(0, 7).join(' '));
  ok('the other columns are as the file has them', [0, 3, 5, 8, 11].every((k, i) => col(a, k).join() === file[[0, 1, 2, 3, 5][i]].join().replace(file[3].join(), 'x') || col(a, k).join() === [file[0], file[1], file[2], col(a, 8), file[5]][i].join()));
  ok('the chart shows the line where it was and where it is', chart(a).series.length === 2);
  band(a).write(); fresh(a);
  ok('written: the table is the file\'s, the knob shows the new line, nothing is left', Array.isArray(c.file.ped) && num(bf(a, 3500).value) === 30 && !bf(a, 3500).ist && tblOf(a, 'KFPED').note !== 'Calculated' && band(a).status !== 'ready' && lineRow(a, 9) === 30 && chart(a).series.length === 1, bf(a, 3500).value + ' ' + band(a).status); }
{ const [a, c] = openPedal('s4'); const file = [0, 3, 5, 8, 9, 11].map(k => col(a, k)), l0 = [8, 9, 10, 11].map(k => lineRow(a, k));
  shape(a, 'Response').set({ target: { value: '50' } });
  const up = [5, 8, 9, 11].map(k => col(a, k));
  ok('Response 50: from 1250 rpm up more torque comes in early', up.every((cc, i) => [2, 3, 4].every(r => cc[r] > file[[2, 3, 4, 5][i]][r])) && / ty/.test(shape(a, 'Response').cls), up[2].slice(0, 6).join(' ') + ' was ' + file[4].slice(0, 6).join(' '));
  ok('the line and both ends of every curve stay where they were', [8, 9, 10, 11].map(k => lineRow(a, k)).join() === l0.join() && up.every(cc => cc[0] === 0 && cc[15] === 100) && lineT(a).rows[0].cells.every(x => !x.ist));
  ok('the columns below 1250 rpm are not touched', col(a, 0).join() === file[0].join() && col(a, 3).join() === file[1].join());
  shape(a, 'Response').set({ target: { value: '-50' } });
  ok('Response −50: less comes in early', [8, 9, 11].every((k, i) => [2, 3, 4].every(r => col(a, k)[r] < file[[3, 4, 5][i]][r])), col(a, 9).slice(0, 6).join(' '));
  cell(a, 30, 9).set({ target: { value: '33' } });
  ok('a cell can still be typed over a shaped table', cell(a, 30, 9).value === '33' && /--am/.test(cell(a, 30, 9).ist) && tblOf(a, 'KFPED').note === '1 by hand');
  band(a).write(); fresh(a);
  ok('written: Response is back at 0 and the shaped table with the typed cell is the file\'s', shape(a, 'Response').value === '0' && cell(a, 30, 9).value === '33.0' && c.inp.pedResp === undefined && band(a).status !== 'ready'); }

// ---- the knobs, MED17
const tops = t => t.rows.map(r => num(r.cells[r.cells.length - 1].value)), firstCol = (t, rpm) => t.rows.reduce((b, x) => (Math.abs(x.h - rpm) < Math.abs(b.h - rpm) ? x : b)).cells.findIndex(x => /-3px 0 0/.test(x.st)), applies = a => V(a).blocks.filter(b => b.isTop)[1];
{ const [a, c] = openPedal('rs3'); const T0 = tabs17(a).map(t => t.rows.map(r => r.cells.map(x => num(x.value))));
  ok('rs3: Response 0, Full pedal 96 % of MDNORM, Boost from by rpm, and all nine maps acted on', shape(a, 'Response').value === '0' && shape(a, 'Full pedal').value === '96' && shape(a, 'Full pedal').label === 'Full pedal · % of MDNORM' && lineT(a).xs.map(x => x.t).join() === '1500,2000,3000,4000,5000,6000,7000' && applies(a).label === 'Applies to' && applies(a).pills.length === 9 && applies(a).pills.every(p => p.on === 'true'), lineT(a).rows[0].cells.map(x => x.value).join(' '));
  const f0 = tabs17(a).map(t => firstCol(t, 3000));
  shape(a, 'Full pedal').set({ target: { value: '100' } });
  const T1 = tabs17(a);
  ok('Full pedal 100: every map asks for all of MDNORM at the top of the pedal, on the rows that ask for boost', T1.every(t => t.rows.filter(r => r.h >= 1500).every(r => num(r.cells[r.cells.length - 1].value) === 1000)) && T1.every(t => t.note === 'Calculated'), tops(T1[0]).join(' '));
  ok('the rows below 1250 rpm are not touched, the line stays, and nothing below the line moves', T1.every((t, i) => t.rows.filter(r => r.h < 1250).every(r => r.cells.map(x => num(x.value)).join() === T0[i][t.rows.indexOf(r)].join())) && T1.map(t => firstCol(t, 3000)).join() === f0.join() && T1.every((t, i) => { const r = t.rows.findIndex(x => x.h === 3000 || x.h === 3200), k = firstCol(t, 3000); return t.rows[r].cells.slice(0, k).every((x, kk) => num(x.value) === T0[i][r][kk]); }));
  applies(a).pills[8].go();
  ok('a map taken out is left as the file has it', tabs17(a)[8].rows.every((r, ri) => r.cells.map(x => num(x.value)).join() === T0[8][ri].join()) && /^In R/.test(tabs17(a)[8].note) && tabs17(a)[0].note === 'Calculated' && applies(a).pills[8].on === 'false');
  band(a).write(); fresh(a);
  ok('written: the knob rests on the new top, the file\'s full pedal is all of MDNORM, map 9 kept its own', shape(a, 'Full pedal').value === '100' && !/ ty/.test(shape(a, 'Full pedal').cls) && c.file.pedK === 1 && tops(tabs17(a)[8]).every(z => z === 960) && band(a).status !== 'ready' && tabs17(a).every(t => /^In R/.test(t.note)), c.file.pedK + ' ' + band(a).status);
  V(a).blocks.find(b => b.isTop).pills.find(p => p.label === 'Maps').go();
  V(a).blocks.find(b => b.isFields && b.title === 'Target').rows.find(r => r.label === 'Max Load').set({ target: { value: '480' } });
  ok('Maps then shows full pedal from the new top', band(a).vals.some(v => v.k === 'Full pedal' && v.was === '1,000' && v.now === '1,200'), JSON.stringify(band(a).vals.map(v => v.k + ' ' + v.was + '→' + v.now))); }
{ const [a, c] = openPedal('rs3'); const t0 = tabs17(a), f0 = t0.map(t => firstCol(t, 3000)), px0 = t0.map((t, i) => t.xs[f0[i]].t), shown = num(bf(a, 3000).value);
  ok('Boost from opens on the earliest any of the maps asks', shown > 5 && shown <= Math.min.apply(null, px0), shown + ' ≤ ' + px0.join(' '));
  bf(a, 3000).set({ target: { value: String(shown / 2) } });
  const t1 = tabs17(a), px1 = t1.map(t => t.xs[firstCol(t, 3000)].t);
  ok('half the number at 3000 rpm: every map asks for boost earlier there, none later, and the tops stay', px1.every((p, i) => p <= px0[i]) && px1.filter((p, i) => p < px0[i]).length >= 7 && t1.every((t, i) => tops(t).join() === tops(t0[i]).join()), px0.join(' ') + ' → ' + px1.join(' '));
  ok('an rpm that was not typed, far from it, is as it was', t1.every((t, i) => rowOf(t, t.rows[t.rows.length - 1].h).cells.map(x => x.value).join() === rowOf(t0[i], t0[i].rows[t0[i].rows.length - 1].h).cells.map(x => x.value).join()));
  shape(a, 'Response').set({ target: { value: '60' } });
  ok('Response acts on the nine as well', rowOf(tabs17(a)[1], 5000).cells.slice(1, 4).every((x, k) => num(x.value) > num(rowOf(t0[1], 5000).cells[k + 1].value))); }
{ const [a, c] = openPedal('rs3o');
  ok('a stock file opens on 90 %', shape(a, 'Full pedal').value === '90');
  shape(a, 'Full pedal').set({ target: { value: '100' } });
  ok('Full pedal 100 on a stock file: the maps that stopped lower come up to MDNORM too', tabs17(a).every(t => t.rows.filter(r => r.h >= 2000).every(r => num(r.cells[r.cells.length - 1].value) === 600)), tabs17(a).map(t => Math.max.apply(null, tops(t))).join(' ')); }
console.log(fails ? fails + ' FAILED' : 'all passed');

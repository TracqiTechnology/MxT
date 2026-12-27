// the Axis Rescaler as a plain tool: a source map pasted, typed or taken from the car, new axes at their own size, values interpolated, kept breakpoints carried over
const { open } = require('./open.js');
let fails = 0; const ok = (name, cond, got) => { if (!cond) fails++; console.log((cond ? 'PASS ' : 'FAIL ') + name + (got !== undefined ? '  → ' + got : '')); };
const V = a => a.renderVals(), fields = (a, t) => V(a).blocks.find(b => b.isFields && b.title === t), band = a => V(a).blocks.find(x => x.isBand), row = (a, t, l) => fields(a, t).rows.find(r => r.label === l);
const set = (a, t, l, v) => row(a, t, l).set({ target: { value: String(v) } }), ax = (a, t, i) => fields(a, t).axes[i].cells, setAx = (a, t, i, k, v) => ax(a, t, i)[k].set({ target: { value: String(v) } });
const src = a => V(a).blocks.find(b => (b.isTable || b.isETable) && !/on the new axes/.test(b.title)), out = a => V(a).blocks.find(b => b.isTable && /on the new axes/.test(b.title));
const carMap = (a, n) => { row(a, 'Source', 'From this car').go(); V(a).dlg.rows.find(r => r.a === n).go(); }, paste = a => fields(a, 'Source').actions.find(x => x.label === 'Paste map').go(), cta = a => (band(a) && band(a).hasCta ? band(a).cta : '');
const cell = (b, r, k) => b.rows[r].cells[k], num = (b, r, k) => +(cell(b, r, k).value !== undefined ? cell(b, r, k).value : cell(b, r, k).t);

{ const [a, c] = open('s4', 'Tools');
  ok('opens as a plain tool: an empty 8 × 8 source to type into, no car map chosen, nothing to write', row(a, 'Source', 'From this car').value === 'Choose a map' && src(a).isETable && src(a).rows.length === 8 && src(a).xs.length === 8 && !band(a) && ax(a, 'Source', 0).every(x => x.isInput), src(a).title + ' ' + src(a).rows.length + '×' + src(a).xs.length);
  paste(a);
  ok('a pasted map fills the source: axes and values, all of them typed over at will', src(a).note === 'Pasted' && ax(a, 'Source', 0).map(x => x.value).join() === '10,20,30,45,60,80,100,120' && src(a).rows.every(r => r.ed) && !band(a), ax(a, 'Source', 0).map(x => x.value).join());
  ok('the new axes start as the source\'s, and the map on them is the source', ax(a, 'New axes', 0).map(x => x.value).join() === ax(a, 'Source', 0).map(x => x.value).join() && [0, 3, 7].every(r => [0, 4, 7].every(k => num(out(a), r, k) === num(src(a), r, k))) && out(a).note === '', out(a).note);
  const a10 = num(src(a), 2, 0), a20 = num(src(a), 2, 1);
  setAx(a, 'New axes', 0, 1, 15);
  ok('a breakpoint moved between two is interpolated linearly', Math.abs(num(out(a), 2, 1) - (a10 + a20) / 2) < 0.011 && num(out(a), 2, 0) === a10, a10 + ' , ' + a20 + ' → ' + num(out(a), 2, 1));
  ok('the breakpoints that did not move keep their values, and the table says how many', /^56 of 64 carried over$/.test(out(a).note) && [0, 2, 5, 7].every(k => num(out(a), 4, k) === num(src(a), 4, k)), out(a).note);
  cell(src(a), 2, 0).set({ target: { value: '50' } });
  ok('a source cell typed over is what the result is worked out from', num(out(a), 2, 0) === 50 && Math.abs(num(out(a), 2, 1) - (50 + a20) / 2) < 0.011 && /by hand/.test(src(a).note), num(out(a), 2, 0) + ' , ' + num(out(a), 2, 1));
  setAx(a, 'Source', 0, 7, 140);
  ok('a source breakpoint typed over moves the new axes\' base with it', ax(a, 'New axes', 0)[7].value === '140' && row(a, 'New axes', 'Top of the X axis').value === '140', ax(a, 'New axes', 0).map(x => x.value).join());
  setAx(a, 'New axes', 0, 7, 170);
  const edge = num(src(a), 1, 7), prev = num(src(a), 1, 6);
  ok('past the old axis the map follows its slope, dashed', out(a).rows[1].cells[7].st.includes('dashed') && /dashed extrapolated/.test(out(a).note) && Math.abs(num(out(a), 1, 7) - (edge + (edge - prev) * (170 - 140) / (140 - 100))) < 0.02, out(a).note + ' → ' + num(out(a), 1, 7));
  row(a, 'New axes', 'Past the old axis').go();
  ok('or holds its last value', num(out(a), 1, 7) === edge && /dashed held/.test(out(a).note), String(num(out(a), 1, 7)));
  set(a, 'New axes', 'Columns', 6);
  ok('the result has its own size: six columns run evenly between the ends', out(a).xs.length === 6 && ax(a, 'New axes', 0).map(x => x.value).join() === '10,36,62,88,114,140' && out(a).rows.length === 8 && src(a).xs.length === 8, ax(a, 'New axes', 0).map(x => x.value).join());
  set(a, 'New axes', 'Rows', 12); ok('and twelve rows', out(a).rows.length === 12 && ax(a, 'New axes', 1).length === 12 && src(a).rows.length === 8, String(out(a).rows.length));
  set(a, 'Source', 'Rows', 4); set(a, 'Source', 'Columns', 5);
  ok('the source has its own size too, and a new source size starts the new axes over', src(a).rows.length === 4 && src(a).xs.length === 5 && out(a).rows.length === 4 && out(a).xs.length === 5, src(a).rows.length + '×' + src(a).xs.length + ' → ' + out(a).rows.length + '×' + out(a).xs.length);
  const copy = () => out(a).actions.find(x => /^Cop/.test(x.label));
  copy().go(); ok('Copy says so until something changes', copy().label === 'Copied'); setAx(a, 'New axes', 0, 2, 70); ok('and offers itself again', copy().label === 'Copy'); }

// ---- from this car
{ const [a, c] = open('s4', 'Tools');
  row(a, 'Source', 'From this car').go();
  ok('any map of the car can be opened, the torque maps included', ['KFZW', 'KFZW2', 'KFZWOP', 'KFMIOP', 'KFMIRL', 'KFLDRL', 'KFLDIMX', 'KFTARX', 'LAMFA'].every(n => V(a).dlg.rows.some(r => r.a === n)), V(a).dlg.rows.map(r => r.a).join(' '));
  V(a).dlg.rows.find(r => r.a === 'KFLDRL').go();
  ok('a car\'s map is shown as the file holds it, not typed over', src(a).isTable && !src(a).isETable && src(a).title === 'KFLDRL' && ax(a, 'Source', 0).every(x => x.isPlain) && row(a, 'Source', 'Size').value === '16 × 10' && !cta(a), src(a).title + ' ' + row(a, 'Source', 'Size').value);
  setAx(a, 'New axes', 0, 9, 99); ok('its write is there once an axis moves', /^Write axes and map to/.test(cta(a)) && band(a).label === 'KFLDRL axes', cta(a));
  set(a, 'New axes', 'Columns', 8);
  ok('at another size it can be copied out, and the write says why it is not offered', band(a).off && /16 × 10/.test(band(a).note) && out(a).xs.length === 8 && !!out(a).actions.find(x => x.label === 'Copy'), band(a).note);
  set(a, 'New axes', 'Columns', 10); ok('back at the file\'s size the axis starts over from the file\'s, with nothing to write', !cta(a) && ax(a, 'New axes', 0)[9].value === ax(a, 'Source', 0)[9].value, cta(a));
  setAx(a, 'New axes', 0, 9, 99); ok('and a moved breakpoint brings the write back', !band(a).off && /^Write axes and map/.test(cta(a)), cta(a));
  carMap(a, 'KFLDIMX'); ok('KFLDIMX opens on its own pressure axis', fields(a, 'New axes').axes[0].label === 'Pressure axis' && !cta(a), fields(a, 'New axes').axes[0].label);
  setAx(a, 'New axes', 0, 9, 2200); ok('moving that axis writes KFLDIMX alone', band(a).label === 'KFLDIMX axes' && /^Write axes and map/.test(cta(a)), band(a).label);
  setAx(a, 'New axes', 1, 15, 7000); ok('moving the RPM axis takes KFLDRL with it', band(a).label === 'KFLDIMX · KFLDRL axes' && /^Write axes and 2 maps/.test(cta(a)), band(a).label);
  carMap(a, 'KFZWOP'); ok('s4: the optimum-ignition maps sit on the torque maps\' axes, so they are sent to Torque & Timing', cta(a) === 'Open Torque & Timing', cta(a));
  band(a).write(); ok('and the button goes there', c.rail === 'Torque & Timing', c.rail); }
{ const [a, c] = open('rs3', 'Tools'); carMap(a, 'KFZWOP'); setAx(a, 'New axes', 0, 10, 260); ok('rs3: KFZWOP is written here, with its own family', /^Write axes and 18 maps/.test(cta(a)), cta(a));
  carMap(a, 'KFMIRL'); ok('rs3: KFMIRL goes to Torque & Timing', cta(a) === 'Open Torque & Timing', cta(a)); }

// ---- the load axis from Torque & Timing
{ const [a, c] = open('s4', 'Tools'); carMap(a, 'KFZW'); const tt = () => fields(a, 'New axes').actions.find(x => x.label === 'Torque & Timing load axis');
  c.inp.bMax = '2300'; tt().go();
  ok('s4: the load axis Torque & Timing shows, typed values included, fills the new X axis', ax(a, 'New axes', 0).length === 11 && Math.abs(+ax(a, 'New axes', 0)[10].value - (2300 - 300) * 0.1125) < 0.06 && /^Write axes and 2 maps/.test(cta(a)), ax(a, 'New axes', 0).map(x => x.value).join());
  const [b, d] = open('rs3', 'Tools'); const g = () => fields(b, 'New axes').actions.find(x => x.label === 'Torque & Timing load axis'); b.renderVals(); fields(b, 'Source').actions[0].go(); d.inp.maxLoad = '470'; g().go();
  ok('rs3: on a pasted map it sets the columns to the torque maps\' fourteen and their load axis at the typed Max Load', fields(b, 'New axes').axes[0].cells.length === 14 && fields(b, 'New axes').axes[0].cells[13].value === '470' && V(b).blocks.find(x => x.isTable && /on the new axes/.test(x.title)).xs.length === 14, fields(b, 'New axes').axes[0].cells.map(x => x.value).join());
  const [e, f] = open('a3', 'Tools'); ok('Motronic has no Torque & Timing, so no such button', !V(e).blocks.find(x => x.isFields && x.title === 'New axes').actions.length); }
console.log(fails ? fails + ' FAILED' : 'all passed');

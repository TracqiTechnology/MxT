// the owner's answers of 27 December: MAP Sensor Max follows the sensor's range; Revisions has no Next button
const { C, open, view } = require('./open.js'); let n = 0; const ok = (c, m) => { n++; if (!c) { console.log('FAIL', m); process.exitCode = 1; } };
const fields = (a, t) => a.renderVals().blocks.find(b => b.isFields && b.title === t), row = (f, l) => f.rows.find(r => r.label === l), band = a => a.renderVals().blocks.find(b => b.isBand);
{ const [a, c] = open('s4', 'Torque & Timing'); const T = fields(a, 'Target');
  ok(row(T, 'MAP Sensor Max') && !row(T, 'MAP Sensor Max').isInput, 'ME7: MAP Sensor Max on Torque & Timing is not typed there');
  ok(row(T, 'MAP Sensor Max').value === '2500', 'ME7: it opens on the sensor range in the file');
  ok(row(T, 'Boost Pressure Max').isInput, 'ME7: Boost Pressure Max is still typed');
  c.inp.mapR = '4000'; c.inp.bMax = '3000';
  const T2 = fields(a, 'Target'); ok(row(T2, 'MAP Sensor Max').value === '4000', 'ME7: a range typed on the MAP Sensor page shows as MAP Sensor Max');
  ok(row(T2, 'Max load').value === '303.8', 'ME7: Max load follows the lower of the two pressures: ' + row(T2, 'Max load').value);
  delete c.inp.bMax; ok(row(fields(a, 'Target'), 'Max load').value === '191.3', 'ME7: with Boost Pressure Max lower, a bigger sensor alone does not move Max load');
  c.inp.mapR = '1800'; ok(row(fields(a, 'Target'), 'Max load').value === '168.8', 'ME7: a smaller sensor lowers Max load'); ok(band(a).status === 'ready' || /Write/.test(band(a).cta), 'ME7: the write is offered');
  const sc = a.scan(c); a._scans = {}; ok(sc.find(s => s.rail === 'Torque & Timing' && !s.view).st === 'ready', 'ME7: Torque & Timing shows as waiting once the sensor range changes');
  band(a).write(); ok(c.file.mapMax === 1800, 'ME7: the write records the scale the maps are on');
  ok(row(fields(a, a.inRev(c)), 'MAP Sensor Max').value === '1800', 'ME7: the revision card shows the written scale'); }
{ const [a, c] = open('s4', 'Air Model', 'MAP Sensor'); c.inp['ed:KFMIOP:2:3'] = '55'; c.inp.mapR = '3000';
  const f = a.renderVals().blocks.find(b => b.isFields && b.title === 'MAP Sensor'); row(f, 'Range').set({ target: { value: '4000' } });
  ok(!('ed:KFMIOP:2:3' in c.inp), 'ME7: cells typed on the old scale are dropped when the sensor range changes'); }
{ const [a] = open('gti', 'Torque & Timing'); ok(row(fields(a, 'Target'), 'MAP Sensor Max').isInput, 'MED9: no MAP Sensor page, so MAP Sensor Max stays typed on Torque & Timing'); }
for (const id of ['s4', 'rs3', 'rs3o', 'tt', 'gti', 'a3', 'ar', 'uf']) { const [a] = open(id, 'Revisions'); const v = a.renderVals(); ok(v.head.show && v.head.actions.length === 0, id + ': Revisions has no Next button'); }
console.log(n, 'checks', process.exitCode ? 'FAILED' : 'passed');

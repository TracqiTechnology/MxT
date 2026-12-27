// every control that renders greyed/disabled, on every car, page and view, in the state the prototype opens in
const C = require('./proto.js');
function scan(o, hits, depth) {
  if (!o || typeof o !== 'object' || depth > 8) return;
  if (Array.isArray(o)) { o.forEach(x => scan(x, hits, depth + 1)); return; }
  for (const k of ['off', 'dis', 'disabled', 'locked']) if (o[k] === true || o[k] === 'true') hits.push((o.label || o.cta || o.title || o.k || o.t || '?') + (o.maps ? ' · ' + o.maps : '') + (o.note ? ' · ' + o.note : '') + ' [' + k + ']');
  for (const k in o) if (o[k] && typeof o[k] === 'object') scan(o[k], hits, depth + 1);
}
const app = new C({}); const pre = process.argv[2];
for (const id of app.db.order) {
  const c = app.db.cars[id]; app.db.mode = 'car'; app.db.carId = id; app.db.cust = c.cust;
  if (pre === 'load' && c.file.maxLoad) c.inp.maxLoad = String(Math.round(c.file.maxLoad * 1.2));
  for (const rail of app.railItems(c)) {
    c.rail = rail; const steps = app.stepsOf(c, rail).map(s => s.replace(/ \(BETA\)$/, ''));
    for (const step of (steps.length ? steps : [null])) {
      if (step) c.step[rail] = step;
      const one = tag => { const v = app.renderVals(); const hits = []; scan(v.blocks, hits, 0); if (hits.length) console.log(id.padEnd(4), (rail + (step ? ' / ' + step : '')).padEnd(38), (tag || '').padEnd(14), '|', [...new Set(hits)].join(' ; ')); return v; };
      const v = one('');
      for (const t of v.blocks.filter(b => b.isTop && b.hasPills)) for (const p of t.pills) { p.go(); one(p.label); }
    }
  }
}

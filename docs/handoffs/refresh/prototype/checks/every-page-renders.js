// run every screen headless: each rail item, step and view for each car must render without throwing
const Component = require('./proto.js');
const app = new Component({});
let n = 0, bad = 0;
const scan = (o, path, hits, d) => { if (d > 10 || o == null) return; if (typeof o === 'string') { if (/NaN|undefined|Infinity/.test(o)) hits.push(path + ' = ' + o.slice(0, 80)); return; } if (typeof o === 'number') { if (!isFinite(o)) hits.push(path + ' = ' + o); return; } if (typeof o !== 'object') return; for (const k in o) scan(o[k], path + '.' + k, hits, d + 1); };
const render = (tag) => { try { const v = app.renderVals(); n++; const hits = []; scan({ blocks: v.blocks, bar: v.bar, head: v.head, tabs: v.tabs, strip: v.strip }, '', hits, 0); if (hits.length) { bad++; console.log('NAN', tag, hits.slice(0, 2).join(' || ')); } if (!v.blocks.length && !v.plot.show && tag.indexOf('customers') < 0) { console.log('EMPTY', tag); bad++; } return v; } catch (e) { bad++; console.log('THROW', tag, e.stack.split('\n').slice(0, 3).join(' | ')); return null; } };
for (const id of app.db.order) {
  const c = app.db.cars[id]; app.db.mode = 'car'; app.db.carId = id; app.db.cust = c.cust;
  for (const rail of app.railItems(c)) {
    c.rail = rail; const steps = app.stepsOf(c, rail).map(s => s.replace(/ \(BETA\)$/, ''));
    for (const step of (steps.length ? steps : [null])) {
      if (step) c.step[rail] = step;
      const v = render(id + '/' + rail + '/' + step); if (!v) continue;
      const top = v.blocks.filter(b => b.isTop && b.hasPills);
      for (const t of top) for (const p of t.pills) { p.go(); render(id + '/' + rail + '/' + step + '/' + p.label); }
    }
  }
}
app.db.mode = 'customers'; render('customers'); app.db.mode = 'cars'; render('cars');
console.log(n, 'renders', bad, 'problems');

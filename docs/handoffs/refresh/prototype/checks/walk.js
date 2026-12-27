const C = require('./proto.js');
const mk = () => { const a = new C({}); a.db.mode = 'car'; return a; };
const cta = a => { const v = a.renderVals(); const b = v.blocks.find(x => x.isBand); const c = a.db.cars[a.db.carId]; return { sid: v.sid.replace(/^\w+\//, ''), view: c.view[c.rail + '/' + (c.step[c.rail] || '')] || '', b, v }; };
function walk(id, start, n, pre) {
  const a = mk(), c = a.db.cars[id]; a.db.carId = id; a.db.cust = c.cust; c.rail = start[0]; if (start[1]) c.step[start[0]] = start[1]; if (pre) pre(c, a);
  console.log('== ' + id + ' | rail: ' + a.railItems(c).join(' · ')); console.log('   flow: ' + a.scan(c).map(s => s.name + ':' + s.st[0] + (s.quiet ? 'q' : '')).join(' ')); a._scans = {};
  for (let i = 0; i < n; i++) { const x = cta(a); if (a.db.dlg) { const d = a.renderVals().dlg; console.log('   dialog:', d.title, '|', d.rows.map(r => r.a + ' ' + (r.b || '')).join(' ; '), '|', d.actions.map(z => z.label).join(' / ')); d.actions[d.actions.length - 1].go(); continue; }
    if (!x.b || !x.b.hasCta) { console.log(String(i).padStart(2), x.sid, x.view, '| (no button)', '| bar:', x.v.bar.rev, x.v.bar.state, x.v.bar.hasStatus ? x.v.bar.status : ''); const nx = a.nextAction(c, a._at); if (!nx) break; console.log('   (rail) ' + nx.label); nx.go(); continue; }
    console.log(String(i).padStart(2), (x.sid + ' ' + x.view).padEnd(36), '|', x.b.cta.padEnd(40), '|', x.v.bar.rev, x.v.bar.state, x.v.bar.hasChanges ? x.v.bar.changes : '', x.b.vals.filter(v => v.diff).map(v => v.k + ' ' + v.was + '>' + v.now).join('; ')); if (x.b.status !== 'ready' && x.b.ctaCls === 'bt' && /^Write /.test(x.b.cta)) { const nx = a.nextAction(c, a._at); if (!nx) break; nx.go(); } else x.b.write(); }
  return a;
}
const which = process.argv[2] || 'all';
if (which === 'all' || which === 's4') walk('s4', ['Fueling', 'Injectors'], 60);
if (which === 'all' || which === 'rs3') walk('rs3', ['Fueling', 'Injectors'], 40);
if (which === 'all' || which === 'tt') walk('tt', ['Fueling', 'Injectors'], 30);
if (which === 'all' || which === 'rs3o') walk('rs3o', ['Fueling', 'Injectors'], 40);
if (which === 'all' || which === 'ar') walk('ar', ['Fueling', 'Injectors'], 30, c => { c.inp.inj = '630'; });
if (which === 'all' || which === 'gti') walk('gti', ['Fueling', 'Injectors'], 40);
if (which === 'all' || which === 'a3') walk('a3', ['Fueling', 'Injectors'], 20, c => { c.inp.inj = '440'; c.inp.maf = '76 mm'; });
if (which === 'all' || which === 'cars') { const a = mk(); for (const cu of a.db.customers) { a.db.cust = cu.id; a.db.mode = 'cars'; console.log(cu.name + ':', a.renderVals().blocks.flatMap(b => (b.cards || []).map(k => k.title + ' → ' + k.sub)).join(' ; ')); } }

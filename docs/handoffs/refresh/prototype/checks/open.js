const C = require('./proto.js');
const short = s => String(s == null ? '' : s).replace(/\s+/g, ' ').slice(0, 90);
function dump(v) {
  for (const b of v.blocks) {
    if (b.isTop) console.log('  [top]', (b.pills || []).map(p => (p.on === 'true' ? '*' : '') + p.label).join(' | '), b.hasChip ? '· chip: ' + short(b.chip) : '', b.hasWarn ? '· WARN: ' + short(b.warn) : '', b.openLogs ? '· logs: ' + short(b.logs) : '');
    else if (b.isFields) console.log('  [fields]', short(b.title), '::', (b.rows || []).map(r => short(r.label) + '=' + short(r.value) + (r.unit ? ' ' + r.unit : '') + (r.isInput ? ' (typed)' : '')).join(' ; '), (b.axes || []).length ? ' :: ' + b.axes.map(x => short(x.label) + (x.cells.some(z => z.isInput) ? ' (typed)' : '') + ' ' + x.cells.map(z => z.value).join(',')).join(' / ') : '');
    else if (b.isTable || b.isETable) console.log(b.isETable ? '  [table, typed]' : '  [table]', short(b.title), '·', short(b.note), '· x', (b.xs || []).map(x => x.t).join(','), '· rows', (b.rows || []).length, '· y', (b.rows || []).map(r => r.h).join(','));
    else if (b.isChart) console.log('  [chart]', short(b.title), '·', (b.legend || []).map(l => l.label || l[0]).join(', '));
    else if (b.isBand) console.log('  [band]', short(b.title), '=>', b.hasCta ? '[' + b.cta + ']' + (b.off ? ' GREYED' : '') : '(no button) ' + short(b.status), b.note ? '· note: ' + short(b.note) : '', (b.ticks || []).length ? '· ticks: ' + b.ticks.map(t => (t.on ? '[x] ' : '[ ] ') + t.label + ' · ' + t.maps + (t.off ? ' GREYED' : '')).join(' ; ') : '', (b.vals || []).length ? '· vals: ' + b.vals.map(x => x.k + ' ' + (x.diff ? x.was + '→' + x.now : x.now || x.was) + ' ' + (x.unit || '')).join(' ; ') : '', (b.extra || []).length ? '· extra: ' + b.extra.map(e => e.label).join(', ') : '');
    else console.log('  [' + Object.keys(b).filter(k => /^is/.test(k) && b[k]).join(',') + ']', short(b.title || b.label || ''), (b.rows || []).length ? '· ' + b.rows.map(r => short(r.a || r.label || r.name) + (r.b ? ' ' + short(r.b) : '')).slice(0, 12).join(' ; ') : '', (b.btns || b.actions || []).length ? '· btns: ' + (b.btns || b.actions).map(x => x.label).join(', ') : '');
  }
}
module.exports = { C, dump, open(id, rail, step) { const a = new C({}); a.db.mode = 'car'; const c = a.db.cars[id]; a.db.carId = id; a.db.cust = c.cust; c.rail = rail; if (step) c.step[rail] = step; return [a, c]; },
  view(a, label) { const v = a.renderVals(); for (const t of v.blocks.filter(b => b.isTop && b.hasPills)) for (const p of t.pills) if (p.label === label) { p.go(); return true; } return false; } };
if (require.main === module) { const [id, rail, step, view] = process.argv.slice(2); const [a] = module.exports.open(id, rail, step || null); if (view) module.exports.view(a, view); dump(a.renderVals()); }

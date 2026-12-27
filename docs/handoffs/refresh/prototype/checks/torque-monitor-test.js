// ME7: the monitor's torque map follows KFMIOP in every write; Simulate checks the monitor and the dense-air corner
const { C, open } = require('./open.js'); let n = 0; const ok = (c, m) => { n++; if (!c) { console.log('FAIL', m); process.exitCode = 1; } };
const band = a => a.renderVals().blocks.find(b => b.isBand), tick = a => band(a).ticks.find(t => t.t === 'tm'), tbl = (a, t) => a.renderVals().blocks.find(b => (b.isTable || b.isETable) && b.title === t);
const checks = (a, c) => { c.rail = 'Simulate'; const get = () => a.renderVals().blocks.find(x => x.isChips && /^Checks over/.test(x.title)); let b = get(); const m = b.btns.find(x => x.t === 'chk-pass'); if (m && m.on !== 'true') { m.go(); b = get(); } return b; };
const mon = b => b.btns.find(x => /Torque monitor/.test(x.aria || ''));
{ const [a, c] = open('s4', 'Torque & Timing');
  ok(/^Write 6 maps/.test(band(a).cta) && !/KFMI_UM/.test(band(a).label) && !tbl(a, 'KFMI_UM · % torque'), 'ME7: with the load axis where the file has it, six maps and no word of the monitor');
  ok(tick(a).maps === 'KFMIZUOF' && !tick(a).on, 'ME7: the Torque Monitor tick is still KFMIZUOF, off as opened');
  c.inp.mapR = '4000'; c.inp.bMax = '3000';
  ok(/KFMI_UM$/.test(band(a).label) && /^Write 7 maps/.test(band(a).cta), 'ME7: a moved load axis takes KFMI_UM with it, without a tick: ' + band(a).label + ' / ' + band(a).cta);
  const t = tbl(a, 'KFMI_UM · % torque'); ok(t && t.rows.length === 8 && t.xs.length === 8 && t.xs[7].t === '303.8', 'ME7: KFMI_UM is shown on the new load axis, 8 loads by 8 engine speeds');
  tick(a).go(); ok(/^Write 8 maps/.test(band(a).cta) && tbl(a, 'KFMIZUOF · % torque allowed'), 'ME7: the tick adds KFMIZUOF: eight maps'); tick(a).go();
  band(a).write(); ok(Math.abs(c.file.monTop - 303.75) < 0.01, 'ME7: the write leaves the monitor on the new axis'); ok(/^Write 6 maps/.test(band(a).cta) && !/KFMI_UM/.test(band(a).label), 'ME7: after it nothing is waiting for the monitor');
  const k = mon(checks(a, c)); ok(k && /^Passes/.test(k.aria) && /points clear/.test(k.aria), 'Simulate: the Torque monitor check passes after that write: ' + (k && k.aria));
  // a file that arrives with the monitor behind, as an imported BIN can
  c.file.monTop = 191.25; const k2 = mon(checks(a, c)); ok(k2 && /^Fails/.test(k2.aria) && /points over at part pedal/.test(k2.aria), 'Simulate: a file whose monitor was left behind fails it: ' + (k2 && k2.aria));
  ok(/−15 °C/.test(k2.aria) && /1040 mbar/.test(k2.aria), 'Simulate: worst in cold, dense air');
  c.rail = 'Torque & Timing'; ok(/KFMI_UM$/.test(band(a).label) && /^Write 7 maps/.test(band(a).cta) && (band(a).status === 'ready' || band(a).ctaCls === 'bt p'), 'ME7: Torque & Timing offers that file the write of KFMI_UM as it is: ' + band(a).cta);
  band(a).write(); ok(/^Passes/.test(mon(checks(a, c)).aria), 'Simulate: and after it the check passes'); }
{ const [a, c] = open('s4', 'Simulate'); const b = checks(a, c); ok(b.title === 'Checks over 60 conditions', 'Simulate: 4 intake temperatures by 3 ambient pressures by 5 gears: ' + b.title); ok(/^Passes/.test(mon(b).aria), 'Simulate: a file as loaded passes'); }
for (const id of ['gti', 'rs3', 'rs3o']) { const [a, c] = open(id, 'Simulate'); ok(!mon(checks(a, c)), id + ': no Torque monitor check (ME7 only in the prototype)'); }
console.log(n, 'checks', process.exitCode ? 'FAILED' : 'passed');

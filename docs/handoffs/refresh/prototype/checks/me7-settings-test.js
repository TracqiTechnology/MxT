// the ME7 settings pages: rev limit and launch, idle, speed limit, wheels and gears, traction, displacement
const { open } = require('./open.js');
let fails = 0; const ok = (name, cond, got) => { if (!cond) fails++; console.log((cond ? 'PASS ' : 'FAIL ') + name + (got !== undefined ? '  → ' + got : '')); };
const V = a => a.renderVals(), band = a => V(a).blocks.find(x => x.isBand), fields = (a, t) => V(a).blocks.find(b => b.isFields && b.title === t), row = (a, t, l) => { const f = fields(a, t); return f && f.rows.find(r => r.label === l); };
const set = (a, t, l, v) => row(a, t, l).set({ target: { value: String(v) } }), tog = (a, t, l) => row(a, t, l).go(), seg = (a, t, l, o) => row(a, t, l).opts.find(x => x.label === o).go();
const tbl = (a, name) => V(a).blocks.find(b => b.isETable && b.title.indexOf(name) === 0), vals = a => band(a).vals.filter(v => v.diff).map(v => v.k + ' ' + v.was + ' → ' + v.now + (v.unit ? ' ' + v.unit : '')).join(' ; ');
const cta = a => (band(a).hasCta ? band(a).cta : ''), dot = (a, c, rail) => a.dotOf(a.scan(c).filter(s => s.rail === rail)), fresh = a => { a._scans = {}; };

// ---- where they live
{ const [a, c] = open('s4', 'Revisions');
  ok('ME7 rail: Engine Speed and Drivetrain after Boost', a.railItems(c).join(' · ').includes('Boost · Engine Speed · Drivetrain · Simulate'), a.railItems(c).join(' · '));
  ok('tabs', a.stepsOf(c, 'Engine Speed').join() === 'Rev Limit,Idle' && a.stepsOf(c, 'Drivetrain').join() === 'Speed Limit,Wheels & Gears,Traction' && a.stepsOf(c, 'Air Model').join() === 'MAP Sensor,VE Model,Alpha-N,Displacement', a.stepsOf(c, 'Engine Speed') + ' | ' + a.stepsOf(c, 'Drivetrain') + ' | ' + a.stepsOf(c, 'Air Model'));
  for (const id of ['rs3', 'tt', 'rs3o', 'gti', 'a3']) { const x = a.db.cars[id]; ok(id + ': no new rail entries, Air Model unchanged', !a.railItems(x).some(r => /Engine Speed|Drivetrain/.test(r)) && !a.stepsOf(x, 'Air Model').includes('Displacement'), a.railItems(x).join(' · ')); }
  ok('settings never light the rail amber as opened', ['Engine Speed', 'Drivetrain'].every(r => dot(a, c, r) === ''), dot(a, c, 'Drivetrain')); }

// ---- rev limit
{ const [a, c] = open('s4', 'Engine Speed', 'Rev Limit'), L = c.file.lim;
  ok('opens on what the file holds, nothing to write', !band(a).hasCta || !/^Write/.test(cta(a)), band(a).label + ' | ' + cta(a));
  ok('launch card is one switch while it is off', fields(a, 'Launch control').rows.length === 1 && row(a, 'Launch control', 'Launch control').on === 'false');
  set(a, 'Rev limit', 'Rev limit', 7200);
  ok('a new rev limit moves both limits and the fault threshold 300 above', band(a).label === 'NMAX · NMAXOG · NMAXF' && /^Write 3 maps to R327/.test(cta(a)) && vals(a) === 'Rev limit 6,800 → 7,200 rpm' && row(a, 'Rev limit', 'Overspeed fault at').value === '7500', band(a).label + ' | ' + cta(a) + ' | ' + vals(a));
  fresh(a); ok('pending, the rail stays quiet', dot(a, c, 'Engine Speed') === '');
  band(a).write(); fresh(a);
  ok('written', L.nmax === 7200 && L.og === 7200 && L.nmaxf === 7500 && c.inp.rev === undefined && !/^Write/.test(cta(a)) && /0, ?184|B8F516/.test(dot(a, c, 'Engine Speed')), JSON.stringify(L) + ' dot ' + dot(a, c, 'Engine Speed')); }
{ const [a, c] = open('s4', 'Engine Speed', 'Rev Limit'), L = c.file.lim;
  tog(a, 'Launch control', 'Launch control');
  ok('launch on: the lower limit becomes the launch speed, the raised one stays the rev limit', band(a).label === 'NMAX · DNMAXH · VNMX · ITNMXH · TNMXH · TMOTNMX' && /^Write 6 maps/.test(cta(a)) && vals(a) === 'Launch Off → 4,500 rpm', band(a).label + ' | ' + cta(a) + ' | ' + vals(a));
  ok('its rows appear: launch speed, release speed, and how long the rev limit is held', fields(a, 'Launch control').rows.map(r => r.label).join() === 'Launch control,Launch at,Released above,Longest stretch above launch rpm' && row(a, 'Launch control', 'Released above').value === '1.25' && row(a, 'Rev limit', 'Fuel cut above the limit').value === '50', fields(a, 'Launch control').rows.map(r => r.label + '=' + r.value).join(' ; '));
  ok('the switch is marked while it differs from the file', / ty/.test(row(a, 'Launch control', 'Launch control').cls));
  set(a, 'Launch control', 'Launch at', 4200); band(a).write();
  ok('written: read back from the constants as a launch at 4,200 under a 6,800 limit', L.nmax === 4200 && L.og === 6800 && L.vnmx === 1.25 && L.itn === 0 && L.tnm === 655.35 && L.tmot === -48 && L.dnh === 50 && row(a, 'Launch control', 'Launch control').on === 'true' && !/ ty/.test(row(a, 'Launch control', 'Launch control').cls) && row(a, 'Rev limit', 'Rev limit').value === '6800' && row(a, 'Launch control', 'Launch at').value === '4200' && !/^Write/.test(cta(a)), JSON.stringify(L));
  set(a, 'Rev limit', 'Rev limit', 7000);
  ok('with launch on, a new rev limit is the raised limit only', band(a).label === 'NMAXOG · NMAXF' && vals(a) === 'Rev limit 6,800 → 7,000 rpm', band(a).label + ' | ' + vals(a));
  set(a, 'Rev limit', 'Rev limit', 6800); tog(a, 'Launch control', 'Launch control');
  ok('launch off again: one constant', band(a).label === 'NMAX' && /^Write NMAX to/.test(cta(a)) && vals(a) === 'Launch 4,200 → Off', band(a).label + ' | ' + cta(a) + ' | ' + vals(a));
  band(a).write(); ok('written: both limits equal, so the raised one does nothing', L.nmax === 6800 && L.og === 6800 && row(a, 'Launch control', 'Launch control').on === 'false', JSON.stringify(L)); }
{ const [a, c] = open('s4', 'Engine Speed', 'Rev Limit'), L = c.file.lim;
  ok('no dwell map on the page until the spark cut is chosen', !tbl(a, 'KFTSRL'));
  seg(a, 'Rev limit', 'Cut by', 'Ignition');
  const t = tbl(a, 'KFTSRL');
  ok('spark cut: the dwell map ends one step below the limit and at it, with no dwell at the limit', !!t && t.rows.length === 9 && t.rows[7].h === 6760 && t.rows[8].h === 6800 && t.rows[8].cells.every(x => x.value === '0.0') && t.rows[7].cells.every(x => +x.value > 1), t && t.rows.slice(6).map(r => r.h + ': ' + r.cells.map(x => x.value).join(' ')).join(' | '));
  ok('the torque limiter moves just above it, fuel cut close above that, and the band warns', band(a).label === 'NMAX · NMAXOG · DNMAXH · KFTSRL' && /^Write 4 maps/.test(cta(a)) && /unburnt fuel/.test(band(a).note) && band(a).hasNote, band(a).label + ' | ' + cta(a) + ' | ' + band(a).note);
  band(a).write();
  ok('written: read back as a spark cut at 6,800', L.hard === 6800 && L.nmax === 6900 && L.og === 6900 && L.dnh === 50 && row(a, 'Rev limit', 'Rev limit').value === '6800' && row(a, 'Rev limit', 'Cut by').opts.find(o => o.label === 'Ignition').on === 'true' && !band(a).hasNote && !/^Write/.test(cta(a)), JSON.stringify(L));
  t.rows; set(a, 'Rev limit', 'Rev limit', 7000);
  ok('a new limit moves the last two breakpoints', tbl(a, 'KFTSRL').rows[7].h === 6960 && tbl(a, 'KFTSRL').rows[8].h === 7000 && /KFTSRL/.test(band(a).label), tbl(a, 'KFTSRL').rows.slice(7).map(r => r.h).join());
  set(a, 'Rev limit', 'Rev limit', 6800); seg(a, 'Rev limit', 'Cut by', 'Torque');
  ok('back to torque: the dwell comes back at the top and the limiter returns to the limit', band(a).label === 'NMAX · NMAXOG · KFTSRL' && tbl(a, 'KFTSRL').rows[8].cells.every(x => +x.value > 1), band(a).label);
  band(a).write(); ok('written: no spark cut, no dwell map on the page', L.hard === null && L.nmax === 6800 && !tbl(a, 'KFTSRL'), JSON.stringify(L)); }

// ---- idle
{ const [a, c] = open('s4', 'Engine Speed', 'Idle'), I = c.file.idle, n0 = I.NLLM.slice(), f0 = I.NFSM.slice(), T = () => tbl(a, 'NLLM'), rowv = r => T().rows[r].cells.map(x => +x.value).join();
  ok('both curves in one table on their shared temperature axis, as the file has them', T().rows.length === 2 && rowv(0) === n0.join() && rowv(1) === f0.join() && !/^Write/.test(cta(a)), T().rows.map(r => r.h).join(' | '));
  T().rows[1].cells[5].set({ target: { value: '760' } });
  ok('one cell typed: that curve only', band(a).label === 'NFSM' && /^Write NFSM to/.test(cta(a)), band(a).label + ' | ' + cta(a));
  set(a, 'Idle speed', 'Raise both by', 100);
  ok('raised together: both curves, the typed cell kept', band(a).label === 'NLLM · NFSM' && /^Write 2 maps/.test(cta(a)) && rowv(0) === n0.map(v => v + 100).join() && T().rows[1].cells[5].value === '760', rowv(0) + ' | ' + rowv(1));
  band(a).write();
  ok('written and read back', I.NLLM.join() === n0.map(v => v + 100).join() && I.NFSM[5] === 760 && I.NFSM[0] === f0[0] + 100 && row(a, 'Idle speed', 'Raise both by').value === '0' && !/^Write/.test(cta(a)) && T().rows[1].cells[5].value === '760', I.NLLM.join() + ' | ' + I.NFSM.join()); }

// ---- speed limit
{ const [a, c] = open('s4', 'Drivetrain', 'Speed Limit');
  ok('on, at what the file holds', row(a, 'Speed limit', 'Speed limiter').on === 'true' && row(a, 'Speed limit', 'Limit').value === '230' && !/^Write/.test(cta(a)));
  tog(a, 'Speed limit', 'Speed limiter');
  ok('off: the limit row goes, one constant to write', fields(a, 'Speed limit').rows.length === 1 && /^Write VMAXNB to/.test(cta(a)) && vals(a) === 'Speed limit 230 → Off', cta(a) + ' | ' + vals(a));
  band(a).write(); ok('written and read back as off', c.file.vmax > 500 && row(a, 'Speed limit', 'Speed limiter').on === 'false' && !/ ty/.test(row(a, 'Speed limit', 'Speed limiter').cls) && !/^Write/.test(cta(a)), String(c.file.vmax));
  tog(a, 'Speed limit', 'Speed limiter'); set(a, 'Speed limit', 'Limit', 280);
  ok('on again at a typed speed', vals(a) === 'Speed limit Off → 280 km/h', vals(a)); band(a).write(); ok('written', c.file.vmax === 280 && row(a, 'Speed limit', 'Limit').value === '280'); }

// ---- wheels and gears
{ const [a, c] = open('s4', 'Drivetrain', 'Wheels & Gears'), F = c.file, q0 = JSON.stringify(F.nvq);
  const t = tbl(a, 'Gear detection');
  ok('the logged quotient per gear over the two bands, three gears outside', t.rows.map(r => r.h).join() === 'Logged,Upper,Lower' && t.rows[0].ro && t.rows[1].ed && /^3 gears outside/.test(t.note), t.note + ' | ' + t.rows.map(r => r.h + ': ' + r.cells.map(x => x.value).join(' ')).join(' | '));
  const up = t.rows[1].cells.map(x => +x.value), lo = t.rows[2].cells.map(x => +x.value), lg = t.rows[0].cells.map(x => +x.value);
  ok('the calculated bands hold every logged gear, and neighbours overlap a little', lg.every((q, g) => q < up[g] && q > lo[g]) && up.slice(1).every((u, i) => u > lo[i] && u < lg[i]), up.join(' ') + ' / ' + lo.join(' '));
  ok('only the thresholds that move are written', band(a).label === 'NVQUOT × 10' && /^Write 10 maps/.test(cta(a)), band(a).label + ' | ' + cta(a));
  set(a, 'Wheels', 'On the car', '255/35 R19');
  ok('another tyre: the pulse constant follows the two circumferences', band(a).label === 'AIMVM · NVQUOT × 10' && /^Write 11 maps/.test(cta(a)) && vals(a) === 'Speed pulses 4.130 → 3.963 per m' && row(a, 'Wheels', 'Rolling circumference').value === '2,077', band(a).label + ' | ' + vals(a) + ' | ' + row(a, 'Wheels', 'Rolling circumference').value);
  t.rows; tbl(a, 'Gear detection').rows[1].cells[0].set({ target: { value: '260' } });
  ok('a threshold typed over is kept and counted', /^Write 12 maps/.test(cta(a)) && /by hand/.test(tbl(a, 'Gear detection').note), cta(a) + ' | ' + tbl(a, 'Gear detection').note);
  band(a).write();
  ok('written: the file is set for the new tyre and every gear is inside its band', F.tyre === '255/35 R19' && Math.abs(F.aimvm - 3.963) < 0.001 && F.nvq[0][0] === 260 && JSON.stringify(F.nvq) !== q0 && !/outside/.test(tbl(a, 'Gear detection').note) && !/^Write/.test(cta(a)) && row(a, 'Wheels', 'File is set for').value === '255/35 R19', F.tyre + ' ' + F.aimvm.toFixed(3) + ' ' + tbl(a, 'Gear detection').note);
  set(a, 'Wheels', 'On the car', 'nonsense'); ok('a tyre that cannot be read changes nothing', !/^Write/.test(cta(a)) && row(a, 'Wheels', 'Speed pulses').value === '3.963', cta(a)); }
{ const [a, c] = open('uf', 'Drivetrain', 'Wheels & Gears');
  const e = V(a).blocks.find(b => b.isEmpty);
  ok('a definition without the gear thresholds says so on the page, and the wheel card still works', a.stepsOf(c, 'Drivetrain').join() === 'Speed Limit,Wheels & Gears,Traction' && !tbl(a, 'Gear detection') && !!fields(a, 'Wheels') && !!e && /NVQUOT1O … NVQUOT6U are not in this definition/.test(e.title) && e.actions[0].label === 'Open Setup', e && e.title);
  set(a, 'Wheels', 'On the car', '245/40 R18'); ok('and writes the pulse constant alone', band(a).label === 'AIMVM' && /^Write AIMVM to/.test(cta(a)), band(a).label + ' | ' + cta(a)); set(a, 'Wheels', 'On the car', '225/45 R17');
  { c.rail = 'Setup'; const r = V(a).blocks.find(b => b.isRows && b.title === 'Maps in the definition'), q = r.rows.find(x => x.cells[0].t === 'NVQUOT'); ok('Setup lists them as not found', !!q && q.cells[2].isDot && q.cells[2].t === 'Not found' && /^18 of 19/.test(r.note), r.note); c.rail = 'Drivetrain'; }
  c.def = '8D0907551M-20170411-16bit-kfzw.xdf'; c.step.Drivetrain = 'Wheels & Gears';
  const t = tbl(a, 'Gear detection'); ok('with the thresholds defined and no logs: the two bands as the file has them, typed over by hand', !!t && t.rows.map(r => r.h).join() === 'Upper,Lower' && t.rows.every(r => r.ed) && !/outside/.test(t.note), t && t.rows.map(r => r.h).join());
  t.rows[1].cells[5].set({ target: { value: '18' } }); ok('typed: one threshold', band(a).label === 'NVQUOT × 1', band(a).label); }
{ const [a, c] = open('s4', 'Logger', 'Variables'); const on = id => { const [x, y] = open(id, 'Logger', 'Variables'); const b = x.renderVals().blocks.find(q => q.isRows); return JSON.stringify(b.rows.find(r => r.cells.some(z => z.t === 'vfzg'))); };
  ok('road speed is logged by default where the gear card is, and not where it is not', /"on":true/.test(on('s4')) && !/"on":true/.test(on('uf')), on('s4').slice(0, 160) + ' || ' + on('uf').slice(0, 160)); }

// ---- traction
{ const [a, c] = open('s4', 'Drivetrain', 'Traction'), F = c.file;
  ok('as the file has it', row(a, 'Traction', 'Traction control (ASR)').opts.find(o => o.on === 'true').label === 'On' && row(a, 'Traction', 'Engine drag control (MSR)').on === 'true' && row(a, 'Brake and throttle', 'Left-foot braking').on === 'false' && !/^Write/.test(cta(a)));
  seg(a, 'Traction', 'Traction control (ASR)', 'Ignition only');
  ok('throttle path out: the code word and its reserve curve', band(a).label === 'CWMSRCAN · KLDMASRL' && vals(a) === 'CWMSRCAN 2 → 6' && !band(a).hasNote, band(a).label + ' | ' + vals(a));
  seg(a, 'Traction', 'Traction control (ASR)', 'Off');
  ok('off: the stall guard as well, and the band says what goes with it', band(a).label === 'CWMSRCAN · KLDMASRL · NASNOTKL' && /^Write 3 maps/.test(cta(a)) && /gearbox/.test(band(a).note), band(a).label + ' | ' + band(a).note);
  tog(a, 'Traction', 'Engine drag control (MSR)');
  ok('drag control off too', vals(a) === 'CWMSRCAN 2 → 7', vals(a));
  tog(a, 'Brake and throttle', 'Left-foot braking');
  ok('left-foot braking: the two thresholds', band(a).label === 'CWMSRCAN · KLDMASRL · NASNOTKL · NWPMBBR · VWPMBBR' && /^Write 5 maps/.test(cta(a)), band(a).label);
  band(a).write();
  ok('written and read back', F.asr === 'Off' && F.msr === false && F.lfb === true && !/^Write/.test(cta(a)) && !band(a).hasNote && row(a, 'Brake and throttle', 'Left-foot braking').on === 'true' && !/ ty/.test(row(a, 'Brake and throttle', 'Left-foot braking').cls) && band(a).vals[0].now === '7', F.asr + ' ' + F.msr + ' ' + F.lfb);
  seg(a, 'Traction', 'Traction control (ASR)', 'On'); ok('on again: all three go back', band(a).label === 'CWMSRCAN · KLDMASRL · NASNOTKL' && vals(a) === 'CWMSRCAN 7 → 3', band(a).label + ' | ' + vals(a)); }
{ const [a, c] = open('s4', 'Drivetrain', 'Traction'); tog(a, 'Brake and throttle', 'Left-foot braking'); ok('left-foot braking by itself writes its two constants and nothing else', band(a).label === 'NWPMBBR · VWPMBBR' && /^Write 2 maps/.test(cta(a)) && vals(a) === '', band(a).label + ' | ' + cta(a)); }

// ---- displacement
{ const [a, c] = open('s4', 'Air Model', 'Displacement'), F = c.file, k0 = F.krkte;
  ok('as the file has it', row(a, 'Engine', 'Engine Displacement').value === '2.671' && row(a, 'Intake model', 'KUMSRL').value === '0.001047' && !/^Write/.test(cta(a)));
  set(a, 'Engine', 'Engine Displacement', 2.9);
  ok('both constants follow the displacement', band(a).label === 'KUMSRL · KISRM' && /^Write 2 maps/.test(cta(a)) && vals(a) === 'KUMSRL 0.001047 → 0.001137 ; KISRM 0.1225 → 0.1330', band(a).label + ' | ' + vals(a));
  { c.rail = 'Fueling'; c.step.Fueling = 'Injectors'; const r = row(a, 'Engine Parameters', 'Engine Displacement'); ok('the injector page shows the same displacement', r && r.value === '2.9', r && r.value); c.rail = 'Air Model'; c.step['Air Model'] = 'Displacement'; }
  set(a, 'Intake model', 'KISRM', 0.14); ok('a constant typed over is kept', /KISRM 0.1225 → 0.1400/.test(vals(a)) && / ty/.test(row(a, 'Intake model', 'KISRM').cls), vals(a));
  band(a).write(); fresh(a);
  ok('written', F.disp === 2.9 && Math.abs(F.kumsrl - 0.001137) < 1e-6 && F.kisrm === 0.14 && !/^Write/.test(cta(a)) && row(a, 'Engine', 'Engine Displacement').value === '2.9', F.disp + ' ' + F.kumsrl + ' ' + F.kisrm);
  const sc = a.scan(c), kr = sc.find(s => s.rail === 'Fueling' && s.view === 'KRKTE'), an = sc.find(s => s.step === 'Alpha-N');
  ok('the injector constant and alpha-N come up to be written again', kr.st === 'ready' && an.st === 'ready' && !an.quiet && /var\(--am\)/.test(dot(a, c, 'Fueling')) && /var\(--am\)/.test(dot(a, c, 'Air Model')), kr.st + ' / ' + an.st + ' quiet ' + an.quiet);
  c.rail = 'Simulate'; const ch = V(a).blocks.find(x => x.isChips && /^Calibration diff/.test(x.title)); ok('Simulate lists the constants the draft changed', !!ch && ['KUMSRL', 'KISRM'].every(q => ch.chips.some(x => x.indexOf(q + ' ') === 0)), ch && ch.chips.join(', ')); }
{ const [a, c] = open('s4', 'Engine Speed', 'Rev Limit'); set(a, 'Rev limit', 'Rev limit', 7200); band(a).write(); const d = a.draftOf(c); ok('the draft names the change once, with its constants', d.changes.join() === 'Rev limit' && d.chg['Rev limit'].join() === 'NMAX,NMAXOG,NMAXF', d.changes.join() + ' | ' + JSON.stringify(d.chg)); set(a, 'Rev limit', 'Rev limit', 7300); band(a).write(); ok('and a second write does not list it twice', a.draftOf(c).changes.join() === 'Rev limit', a.draftOf(c).changes.join()); }
for (const id of ['ar', 'uf']) { const [a, c] = open(id, 'Engine Speed', 'Rev Limit'); tog(a, 'Launch control', 'Launch control'); ok(id + ': the pages work on the other ME7 cars', /^Write 6 maps/.test(cta(a)), cta(a)); }
console.log(fails ? fails + ' FAILED' : 'all passed');

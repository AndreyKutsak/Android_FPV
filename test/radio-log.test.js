const test = require('node:test');
const assert = require('node:assert');
const fs = require('fs');
const os = require('os');
const path = require('path');
const { EventEmitter, once } = require('events');

// A radio that isn't there: the tests plug it in themselves
const hid = { device: null };
require.cache[require.resolve('node-hid')] = {
  exports: {
    devices: () => (hid.device ? [{ path: 'fake' }] : []),
    HID: function () { return hid.device; },
  },
};
const { Boxer } = require('../lib/boxer');
const { RadioLog } = require('../lib/radio-log');

const input = (axis = 0, button = 0) => ({ axes: [axis, 0, 0, 0, 0, 0, 0, -1024], buttons: [button, ...Array(22).fill(0), 1] });

function setup(t, boxer = Object.assign(new EventEmitter(), { rate: 250 })) {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'radio-log-'));
  t.after(() => fs.rmSync(root, { recursive: true }));
  t.mock.method(console, 'log', () => {});
  const errors = t.mock.method(console, 'error', () => {});
  const dir = path.join(root, 'logs');
  return { boxer, dir, errors, log: new RadioLog(boxer, dir) };
}

// Rows as objects keyed by the header
async function read(log) {
  log.stream.end();
  await once(log.stream, 'close');
  const [header, ...rows] = fs.readFileSync(log.file, 'utf8').trimEnd().split('\n').map((line) => line.split(';'));
  for (const row of rows) assert.equal(row.length, header.length);
  return rows.map((row) => Object.fromEntries(header.map((name, i) => [name, row[i]])));
}

test('every channel gets its own column', async (t) => {
  const { boxer, log } = setup(t);
  boxer.emit('input', input(-512, 1));
  const [row] = await read(log);
  assert.equal(Object.keys(row).length, 2 + 32 + 2);
  assert.deepEqual([row.ch1, row.ch2, row.ch8, row.ch9, row.ch10, row.ch32], ['-512', '0', '-1024', '1', '0', '1']);
  assert.deepEqual([row.ms, row.rate, row.problem], ['0', '250', '']);
  assert.match(row.time, /^\d{4}-\d\d-\d\d \d\d:\d\d:\d\d\.\d{3}$/);
});

test('changes are all written, repeats only once a second', async (t) => {
  const { boxer, log } = setup(t);
  let now = 5000;
  t.mock.method(performance, 'now', () => now);
  for (let i = 0; i < 2500; i++, now++) boxer.emit('input', input(i === 1200 ? 7 : 0));
  const rows = await read(log);
  assert.deepEqual(rows.map((r) => [r.ms, r.ch1]), [['0', '0'], ['1000', '0'], ['1200', '7'], ['1201', '0'], ['2201', '0']]);
});

test('a lost radio is noted, and the same reading after it is written again', async (t) => {
  const { boxer, log } = setup(t);
  boxer.emit('input', input());
  boxer.emit('problem', 'silent');
  boxer.emit('problem', null);
  boxer.emit('input', input());
  const rows = await read(log);
  assert.deepEqual(rows.map((r) => [r.ch1, r.ch32, r.problem]), [['0', '1', ''], ['', '', 'silent'], ['0', '1', '']]);
});

test('without the radio there is no file', (t) => {
  const { boxer, dir } = setup(t);
  boxer.emit('problem', 'busy');
  assert.equal(fs.existsSync(dir), false);
});

test('a disk problem stops the log and nothing else', async (t) => {
  const { boxer, dir, errors, log } = setup(t);
  fs.writeFileSync(dir, 'a file where the folder should be');
  boxer.emit('input', input(1));
  boxer.emit('input', input(2));
  boxer.emit('problem', 'silent');
  assert.equal(log.failed, true);
  assert.equal(errors.mock.callCount(), 1);

  const later = setup(t);
  later.boxer.emit('input', input(1));
  const { stream } = later.log;
  stream.destroy(new Error('disk full'));
  await new Promise((closed) => stream.on('close', closed));
  later.boxer.emit('input', input(2));
  assert.equal(later.log.failed, true);
});

test('the Boxer tells about each problem once', (t) => {
  t.mock.timers.enable({ apis: ['setInterval', 'setTimeout'] });
  t.mock.method(console, 'log', () => {});
  const boxer = new Boxer();
  const seen = [];
  boxer.on('problem', (problem) => seen.push(problem));
  boxer.on('input', () => seen.push('input'));

  hid.device = Object.assign(new EventEmitter(), { close() {} });
  t.mock.timers.tick(1500);
  const report = Buffer.alloc(19);
  hid.device.emit('data', report);
  hid.device.emit('data', report);
  boxer.inputAt = -Infinity;
  t.mock.timers.tick(200);
  hid.device.emit('data', report);
  hid.device.emit('data', Buffer.alloc(5));
  hid.device.emit('error', new Error('unplugged'));
  assert.deepEqual(seen, [null, 'input', 'input', 'silent', null, 'input', 'format', 'absent']);
});

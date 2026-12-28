const test = require('node:test');
const assert = require('node:assert');
const crsf = require('../lib/crsf');

// Reads the channels back the way a flight controller does
function decodeChannels(frame) {
  const channels = [];
  let bits = 0, count = 0;
  for (const byte of frame.subarray(3, 25)) {
    bits |= byte << count;
    count += 8;
    while (count >= 11) { channels.push(bits & 0x7ff); bits >>>= 11; count -= 11; }
  }
  return channels;
}

function frame(type, payload) {
  const f = Buffer.from([0xc8, payload.length + 2, type, ...payload, 0]);
  f[f.length - 1] = crsf.crc8(f, 2, f.length - 1);
  return f;
}

function parse(...chunks) {
  const frames = [];
  const parser = new crsf.Parser((type, payload) => frames.push([type, Buffer.from(payload)]));
  chunks.forEach((c) => parser.push(c));
  return frames;
}

test('crc8 matches the CRC-8/DVB-S2 check value', () => {
  assert.equal(crsf.crc8(Buffer.from('123456789'), 0, 9), 0xbc);
});

test('sticks map to the range flight controllers expect', () => {
  assert.equal(crsf.toTicks(-1024), 173);
  assert.equal(crsf.toTicks(0), 992);
  assert.equal(crsf.toTicks(1024), 1811);
});

test('all 16 channels survive packing', () => {
  const values = [-1024, 1024, 0, 512, -512, 1, -1, 300, 1024, -1024, 1024, -1024, 7, 77, 777, -777];
  const packed = crsf.encodeChannels(values);
  assert.equal(packed.length, 26);
  assert.deepEqual([...packed.subarray(0, 3)], [0xc8, 24, 0x16]);
  assert.deepEqual(decodeChannels(packed), values.map(crsf.toTicks));
});

test('parser accepts frames split into pieces', () => {
  const f = crsf.encodeChannels([1, 2, 3]);
  assert.equal(parse(...[...f].map((b) => Buffer.from([b]))).length, 1);
});

test('parser skips noise and damaged frames, then finds the next good one', () => {
  const damaged = Buffer.from(crsf.encodeChannels([100]));
  damaged[10] ^= 0xff;
  const good = frame(0x21, Buffer.from('ACRO\0'));
  const frames = parse(Buffer.from([0xc8, 0xff, 0x00, 0xc8, 0x03]), damaged, good, good);
  assert.deepEqual(frames.map(([type]) => type), [0x21, 0x21]);
});

test('a frame the handler cannot read does not block the ones after it', () => {
  const modes = [];
  const parser = new crsf.Parser((type, payload) => {
    if (type === 0x08) crsf.decodeBattery(payload); // throws: the payload is too short
    else modes.push(crsf.decodeFlightMode(payload));
  });
  assert.throws(() => parser.push(frame(0x08, [1])));
  parser.push(frame(0x21, Buffer.from('ACRO\0')));
  assert.deepEqual(modes, ['ACRO']);
});

test('telemetry payloads', () => {
  assert.deepEqual(crsf.decodeBattery(Buffer.from([0, 158, 0, 124, 0, 3, 82, 64])), { volts: 15.8, amps: 12.4, mah: 850, pct: 64 });
  assert.equal(crsf.decodeFlightMode(Buffer.from('ANGL*\0')), 'ANGL*');
  assert.deepEqual(crsf.decodeBridge(Buffer.from([0, 0, 1, 0, 0, 0, 0, 5, 0, 2])), { commands: 256, fcFrames: 5, badFrames: 2 });
});

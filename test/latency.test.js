const test = require('node:test');
const assert = require('node:assert');
const { LatencyMeter, MicrosClock } = require('../lib/latency');

const near = (actual, expected, by) => assert.ok(Math.abs(actual - expected) <= by, `${actual} is not ${expected} ± ${by}`);

// 10 s of stamps; up/down give the true delays, the remote clock is shifted and drifts
function run({ up, down, shift = 123456, ppm = 0 }) {
  const meter = new LatencyMeter();
  let now = 0;
  for (let i = 0; i < 1000; i++) {
    const sent = i * 10, u = up(i), d = down(i);
    const remote = (sent + u) * (1 + ppm / 1e6) + shift;
    now = sent + u + d;
    meter.add(sent, remote, remote, now);
  }
  return meter.summary(now);
}

test('delays are separated by direction', () => {
  const s = run({ up: (i) => (i % 10 ? 25 : 5), down: () => 5 });
  near(s.up.typical, 25, 0.01);
  near(s.down.typical, 5, 0.01);
  near(s.error, 5, 0.01);
});

test('spikes show up as the worst delay', () => {
  const s = run({ up: () => 5, down: (i) => (i === 900 ? 90 : 5) });
  near(s.down.typical, 5, 0.01);
  near(s.down.worst, 90, 0.01);
  near(s.up.worst, 5, 0.01);
});

test('clock drift of a cheap crystal stays within 1 ms', () => {
  const s = run({ up: (i) => (i % 7 ? 12 : 4), down: (i) => (i % 5 ? 9 : 4), ppm: 50 });
  near(s.up.typical, 12, 1);
  near(s.down.typical, 9, 1);
});

test('a restarted device starts a new measurement', () => {
  const meter = new LatencyMeter();
  meter.add(0, 500000, 500000, 10);
  meter.add(100, 50, 50, 110);
  assert.equal(meter.samples.length, 1);
});

test('nothing fresh means no reading', () => {
  const meter = new LatencyMeter();
  assert.equal(meter.summary(0), null);
  meter.add(0, 5, 5, 10);
  assert.equal(meter.summary(5000), null);
});

test('answers overtaking each other on the way do not spoil the clock', () => {
  const clock = new MicrosClock(), meter = new LatencyMeter();
  const order = [0, 1, 2, 4, 3, 5, 7, 6, 8]; // stamp i is sent at i * 10 ms and answered 30 ms later
  let now = 60;
  for (const i of order) {
    const answered = clock.toMs((0xffffffff - 60000 + i * 10000) >>> 0); // wraps on the way, too
    meter.add(i * 10, answered, answered, now += 10);
  }
  assert.equal(meter.samples.length, order.length);
  near(meter.samples[4].answered - meter.samples[3].answered, -10, 0.001);
});

test('microsecond counter survives wrapping', () => {
  const clock = new MicrosClock();
  clock.toMs(0xffffff00);
  assert.equal(clock.toMs(0x000003e8 - 0x100), 1);
});

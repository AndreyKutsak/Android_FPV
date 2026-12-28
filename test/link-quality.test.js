const test = require('node:test');
const assert = require('node:assert');
const { LinkQuality } = require('../lib/link-quality');

// A phone that gets 20 packets a second and reports after each one.
// arrives(i, way) decides which packets get through; delays in ms
// The phone reports before it has got anything, too.
function fly({ seconds, arrives = () => true, late = () => false, quality = new LinkQuality(), start = 0, first = 1 }) {
  const rx = { last: 0, count: 0, late: 0, outages: 0, outageMs: 0 };
  let gotAt = null, now = start;
  quality.heard(now);
  quality.report({ n: 0, rx: { ...rx } }, now);
  for (let i = 0; i < seconds * 20; i++) {
    now = start + i * 50;
    if (arrives(i, 'up')) {
      rx.last = first + i; rx.count++;
      if (late(i)) rx.late++;
      if (gotAt !== null && now - gotAt > 300) { rx.outages++; rx.outageMs += now - gotAt; }
      gotAt = now;
    }
    if (arrives(i, 'down')) {
      quality.heard(now);
      quality.report({ n: i + 1, rx: { ...rx } }, now);
    }
  }
  return { quality, now };
}
const near = (actual, expected, by) => assert.ok(Math.abs(actual - expected) <= by, `${actual} is not ${expected} ± ${by}`);

test('nothing heard, nothing known', () => assert.equal(new LinkQuality().summary(0), null));

test('a clean link is good, but only after ten seconds', () => {
  const early = fly({ seconds: 5 });
  assert.equal(early.quality.summary(early.now, 20).grade, 'collecting');
  const { quality, now } = fly({ seconds: 60 });
  assert.deepEqual(quality.summary(now, 20), { grade: 'good', loss: 0, outages: 0, outageMs: 0, late: false });
});

test('loss is counted in both directions and the worse one is shown', () => {
  for (const lossy of ['up', 'down']) {
    const { quality, now } = fly({ seconds: 60, arrives: (i, way) => way !== lossy || i % 10 !== 5 });
    const s = quality.summary(now, 20);
    near(s.loss, 0.1, 0.01);
    assert.equal(s.outages, 0);
    assert.equal(s.grade, 'weak');
  }
});

test('an outage counts once although both directions fall silent, and is forgotten after a minute', () => {
  const gone = (i) => i < 400 || i >= 416; // 850 ms between packets
  const { quality, now } = fly({ seconds: 60, arrives: gone });
  const s = quality.summary(now, 20);
  assert.equal(s.outages, 1);
  near(s.outageMs, 850, 1);
  assert.equal(s.grade, 'weak');
  const later = fly({ seconds: 90, arrives: gone });
  assert.equal(later.quality.summary(later.now, 20).grade, 'good');
});

test('an outage still going on is counted already', () => {
  const { quality, now } = fly({ seconds: 30 });
  const s = quality.summary(now + 1200, 20);
  assert.equal(s.outages, 1);
  assert.equal(s.grade, 'bad');
});

test('setting the link up anew loses neither the outage nor the sense of numbers', () => {
  const { quality, now } = fly({ seconds: 30 });
  quality.restart();
  const again = fly({ seconds: 20, quality, start: now + 5000, first: 5000 }); // the server keeps counting
  const s = quality.summary(again.now, 20);
  assert.equal(s.loss, 0);
  assert.equal(s.outages, 1);
  near(s.outageMs, 5000, 1);
  assert.equal(s.grade, 'bad');
});

test('commands refused as late make the link bad, and good again once they stop', () => {
  const { quality, now } = fly({ seconds: 30, late: (i) => i > 500 });
  assert.equal(quality.summary(now, 20).late, true);
  assert.equal(quality.summary(now, 20).grade, 'bad');
  const over = fly({ seconds: 30, late: (i) => i < 500 });
  assert.equal(over.quality.summary(over.now, 20).late, false);
});

test('a long delay alone is enough', () => {
  const { quality, now } = fly({ seconds: 30 });
  assert.equal(quality.summary(now, 120).grade, 'weak');
  assert.equal(quality.summary(now, 260).grade, 'bad');
  assert.equal(quality.summary(now, undefined).grade, 'good');
});

test('a phone page without counters does not break anything', () => {
  const quality = new LinkQuality();
  quality.heard(0);
  quality.report({ battery: null }, 0);
  assert.equal(quality.summary(100, 20).loss, 0);
});

// One-way delays to a device whose clock differs from ours, measured the NTP way:
// we stamp a message, the device answers with its own time, and the quickest recent
// round trip tells how far apart the clocks are. The quickest trip is assumed to take
// equally long both ways, so each delay is accurate to ± half of that round trip.
const CLOCK_WINDOW_MS = 20000; // short enough for crystal drift to stay under 1–2 ms
const STATS_WINDOW_MS = 5000;

class LatencyMeter {
  constructor() { this.reset(); }

  reset() { this.samples = []; }

  // sent/received: our clock, arrived/answered: theirs, all in ms
  add(sent, arrived, answered, received) {
    const last = this.samples.at(-1);
    // Their clock must run as fast as ours; a jump means the device has restarted
    if (last && Math.abs((answered - last.answered) - (received - last.received)) > 2000) this.reset();
    this.samples.push({
      sent, arrived, answered, received,
      trip: (received - sent) - (answered - arrived),
      offset: ((arrived - sent) + (answered - received)) / 2,
    });
    while (received - this.samples[0].received > CLOCK_WINDOW_MS) this.samples.shift();
  }

  // Median and worst delay over the last seconds, or null when there is nothing fresh
  summary(now) {
    const recent = this.samples.filter((s) => now - s.received < STATS_WINDOW_MS);
    if (!recent.length || now - recent.at(-1).received > 1000) return null;
    const best = this.samples.reduce((a, b) => (b.trip < a.trip ? b : a));
    const describe = (delays) => {
      delays.sort((a, b) => a - b);
      return { typical: delays[delays.length >> 1], worst: delays.at(-1) };
    };
    return {
      up:   describe(recent.map((s) => s.arrived - best.offset - s.sent)),
      down: describe(recent.map((s) => s.received - (s.answered - best.offset))),
      error: best.trip / 2,
    };
  }
}

// Turns a 32-bit microsecond counter, which wraps every 71 minutes, into steady ms
class MicrosClock {
  constructor() { this.last = null; this.total = 0; }
  toMs(micros) {
    // Signed: an answer overtaken by the next one goes a little back, not 71 minutes forward
    if (this.last !== null) this.total += (micros - this.last) | 0;
    this.last = micros;
    return this.total / 1000;
  }
}

module.exports = { LatencyMeter, MicrosClock };

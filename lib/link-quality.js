// How reliable the link to the phone has been over the last minute: lost packets and
// outages. Delay alone says nothing about that, and over the internet it is what decides
// whether the drone stays under control.
const WINDOW_MS = 60000;
const OUTAGE_MS = 300;    // same value in CommandGate.kt; about when a flight controller starts to miss its receiver
const COLLECTING_MS = 10000;

class LinkQuality {
  constructor() { this.reset(); }

  // Another phone or a restarted app: the past says nothing about it
  reset() {
    this.since = null;    // when the first message came
    this.heardAt = null;
    this.up = [];         // {at, sent, lost}
    this.down = [];
    this.upOutages = [];  // {at, count, ms}
    this.downOutages = [];
    this.restart();
  }

  // The link was set up anew: both sides count from the start, the past minute stays
  restart() { this.seen = this.reportNumber = null; }

  // Any message from the phone
  heard(now) {
    this.since ??= now;
    const gap = now - (this.heardAt ?? now);
    if (gap > OUTAGE_MS) this.downOutages.push({ at: now, count: 1, ms: gap });
    this.heardAt = now;
  }

  // The phone numbers its reports and tells what it has got from us:
  // rx { last: highest number, count, late, outages, outageMs }, all since the link was set up
  report({ n, rx }, now) {
    if (n !== undefined) {
      if (this.reportNumber !== null && n > this.reportNumber) this.down.push(delivery(now, n - this.reportNumber, 1));
      this.reportNumber = Math.max(n, this.reportNumber ?? 0);
    }
    // Before the first packet the phone doesn't know where our numbers start.
    // Reports may overtake each other: an older one has a smaller count.
    if (!rx?.count || (this.seen && rx.count < this.seen.count)) return;
    if (this.seen) {
      this.up.push({ ...delivery(now, rx.last - this.seen.last, rx.count - this.seen.count), late: rx.late - this.seen.late });
      const count = rx.outages - this.seen.outages;
      if (count > 0) this.upOutages.push({ at: now, count, ms: rx.outageMs - this.seen.outageMs });
    }
    this.seen = rx;
  }

  // null until something is known
  summary(now, delay) {
    for (const list of [this.up, this.down, this.upOutages, this.downOutages]) {
      while (list.length && now - list[0].at > WINDOW_MS) list.shift();
    }
    if (this.since === null) return null;

    const silent = now - this.heardAt;
    const outages = Math.max(sum(this.upOutages, 'count'), sum(this.downOutages, 'count') + (silent > OUTAGE_MS ? 1 : 0));
    const outageMs = Math.max(sum(this.upOutages, 'ms'), sum(this.downOutages, 'ms') + (silent > OUTAGE_MS ? silent : 0));
    const loss = Math.max(share(this.up), share(this.down));
    const last = this.up.filter((s) => now - s.at < 1000);
    const late = sum(last, 'late') > (sum(last, 'sent') - sum(last, 'lost')) / 2;
    return { grade: grade({ loss, outages, outageMs, late, delay, known: now - this.since }), loss, outages, outageMs, late };
  }
}

const delivery = (at, sent, got) => ({ at, sent, lost: Math.max(0, sent - got) });
const sum = (list, key) => list.reduce((total, item) => total + item[key], 0);
const share = (list) => { const sent = sum(list, 'sent'); return sent ? sum(list, 'lost') / sent : 0; };

// The limits are our own choice, not a standard. A second of silence in a minute is close
// to the point where a flight controller gives up on its receiver.
function grade({ loss, outages, outageMs, late, delay, known }) {
  if (outageMs >= 1000 || loss >= 0.15 || late || delay >= 250) return 'bad';
  if (known < COLLECTING_MS) return 'collecting';
  if (outages || loss >= 0.05 || delay >= 100) return 'weak';
  return 'good';
}

module.exports = { LinkQuality };

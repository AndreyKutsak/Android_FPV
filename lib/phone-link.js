// Direct WebRTC link server ↔ phone for commands and telemetry.
// Unordered and without retransmits: a late command is worse than a lost one.
const { EventEmitter } = require('events');
const { PeerConnection } = require('node-datachannel');
const { encodeStamp } = require('./crsf');
const { LatencyMeter } = require('./latency');
const { LinkQuality } = require('./link-quality');

const PING_MS = 200;
const SILENCE_MS = 1000;  // the phone reports 20 times a second
// Over the internet a link often falls silent for a second or two and comes back by itself.
// A new one takes several round trips, so don't give up on the old one or on setup too soon.
const DEAD_MS = 3000;
const RETRY_MS = 8000;

class PhoneLink extends EventEmitter {
  // sendSignal(data) delivers connection setup messages to the phone
  constructor(sendSignal) {
    super();
    this.sendSignal = sendSignal;
    this.session = 0;
    this.sequence = 0;
    this.pc = null;
    this.channel = null;
    this.heardAt = -Infinity;
    this.openedAt = -Infinity;
    this.latency = new LatencyMeter();
    this.quality = new LinkQuality();
    this.grade = null; // the phone shows it, too
    this.sentAt = new Map(); // stamp number → our time
    setInterval(() => this.sendText({ t: performance.now(), grade: this.grade }), PING_MS);
  }

  get alive() { return performance.now() - this.heardAt < SILENCE_MS; }

  // Called regularly while the phone is online; reconnects when the link is dead.
  keep() {
    const now = performance.now();
    if (now - this.heardAt > DEAD_MS && now - this.openedAt > RETRY_MS) this.open();
  }

  open() {
    this.close();
    this.openedAt = performance.now();
    const session = ++this.session;
    const pc = new PeerConnection('server', { iceServers: [] });
    this.pc = pc;
    const signal = (data) => { if (session === this.session) this.sendSignal({ session, ...data }); };
    pc.onLocalDescription((sdp, type) => signal({ sdp: { type, sdp } }));
    pc.onLocalCandidate((candidate, sdpMid) => signal({ candidate: { candidate, sdpMid } }));

    const channel = pc.createDataChannel('control', { unordered: true, maxRetransmits: 0 });
    channel.onOpen(() => { if (session === this.session) this.channel = channel; });
    channel.onClosed(() => { if (session === this.session) this.channel = null; });
    channel.onMessage((message) => {
      if (session !== this.session) return;
      this.heardAt = performance.now();
      this.quality.heard(this.heardAt);
      try { this.receive(message); } // one damaged message must not stop the server in flight
      catch (e) { console.error('Bad data from phone:', e.message); }
    });
  }

  receive(message) {
    if (typeof message !== 'string') return this.emit('bytes', Buffer.from(message));
    const report = JSON.parse(message);
    if (report.echo) this.latency.add(report.echo.t, report.echo.arrived, report.echo.answered, performance.now());
    this.quality.report(report, performance.now());
    this.emit('report', report);
  }

  signal(data) {
    if (!this.pc || data.session !== this.session) return;
    if (data.sdp) this.pc.setRemoteDescription(data.sdp.sdp, data.sdp.type);
    else if (data.candidate?.candidate) this.pc.addRemoteCandidate(data.candidate.candidate, data.candidate.sdpMid);
  }

  close() {
    const pc = this.pc;
    this.pc = this.channel = null;
    this.heardAt = -Infinity;
    this.latency.reset();
    this.quality.restart();
    this.sentAt.clear();
    if (pc) pc.close();
  }

  sendText(message) {
    try { if (this.channel?.isOpen()) this.channel.sendMessage(JSON.stringify(message)); }
    catch { /* the channel has just closed */ }
  }

  // [sequence u32][time f64][command][stamp]: the phone uses the header to drop old
  // packets, the ESP32 answers the stamp. Without a command it only measures the delay.
  send(command = Buffer.alloc(0)) {
    if (!this.channel?.isOpen() || this.channel.bufferedAmount() > 0) return false;
    const now = performance.now();
    const header = Buffer.alloc(12);
    header.writeUInt32LE(++this.sequence, 0);
    header.writeDoubleLE(now, 4);
    this.sentAt.set(this.sequence, now);
    this.sentAt.delete(this.sequence - 500);
    try { return this.channel.sendMessageBinary(Buffer.concat([header, command, encodeStamp(this.sequence)])); }
    catch { return false; } // the channel has just closed
  }
}

module.exports = { PhoneLink };

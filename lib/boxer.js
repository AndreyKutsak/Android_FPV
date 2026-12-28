// Reads the Radiomaster Boxer over USB. The server does this, not the browser:
// a hidden browser tab stops updating the sticks and would keep sending old values.
// Intervals use performance.now(): the system clock may jump when Windows syncs it.
const { EventEmitter } = require('events');
const HID = require('node-hid');

const VENDOR  = 0x1209;
const PRODUCT = 0x4f54;
const RETRY_MS = 1500;
// EdgeTX sends a report on every mixer cycle even when nothing moves,
// so silence means the radio or USB has stopped, not that the sticks are still.
const SILENCE_MS = 200;

// EdgeTX "Classic" joystick report: 3 bytes of buttons (channels 9–32),
// then 8 axes (channels 1–8) as uint16 LE, 0…2047 with 1024 in the centre.
const REPORT_SIZE = 19;

function decodeReport(data) {
  if (data.length !== REPORT_SIZE) return null;
  const axes = [];
  for (let i = 0; i < 8; i++) axes.push((data[3 + i * 2] | (data[4 + i * 2] << 8)) - 1024);
  const buttons = [];
  for (let i = 0; i < 24; i++) buttons.push((data[i >> 3] >> (i & 7)) & 1);
  return { axes, buttons };
}

// 16 channels for CRSF: 8 axes, then the first 8 switches as fully off / fully on
function toChannels({ axes, buttons }) {
  return [...axes, ...buttons.slice(0, 8).map((on) => (on ? 1024 : -1024))];
}

class Boxer extends EventEmitter {
  constructor() {
    super();
    this.input = null;       // last { axes, buttons }
    this.inputAt = 0;
    this.problem = 'absent'; // null | 'absent' | 'format' | 'busy' | 'silent'
    this.rate = 0;
    this.reports = 0;
    setInterval(() => { this.rate = this.reports; this.reports = 0; }, 1000);
    setInterval(() => {
      if (this.input && performance.now() - this.inputAt > SILENCE_MS) {
        this.input = null;
        this.setProblem('silent');
      }
    }, 100);
    this.open();
  }

  open() {
    let device;
    try {
      const info = HID.devices(VENDOR, PRODUCT)[0];
      if (!info) return this.lost('absent');
      device = new HID.HID(info.path);
    } catch (e) {
      console.error('Boxer:', e.message);
      return this.lost('busy');
    }

    console.log('Boxer connected');
    device.on('data', (data) => {
      this.reports++;
      this.input = decodeReport(data);
      this.inputAt = performance.now();
      this.setProblem(this.input ? null : 'format');
      if (this.input) this.emit('input', this.input);
    });
    device.on('error', (e) => {
      console.log('Boxer disconnected:', e.message);
      try { device.close(); } catch { /* already gone */ }
      this.lost('absent');
    });
  }

  setProblem(problem) {
    if (problem === this.problem) return;
    this.problem = problem;
    this.emit('problem', problem);
  }

  lost(problem) {
    this.input = null;
    this.setProblem(problem);
    setTimeout(() => this.open(), RETRY_MS);
  }
}

module.exports = { Boxer, decodeReport, toChannels };

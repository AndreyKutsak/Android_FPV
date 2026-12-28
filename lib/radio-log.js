// Writes all readings of the Boxer to a CSV file, one file per server run.
// Logging must never get in the way of flying: a disk problem only stops the log.
const fs = require('fs');
const path = require('path');

const CHANNELS = 32; // 8 axes, then 24 switches, as in the USB report
// EdgeTX keeps repeating the same report, so only changes are written,
// plus a row a second to show that the radio is still there.
const REPEAT_MS = 1000;

// Semicolons: Excel with Ukrainian settings splits columns by them
const SEPARATOR = ';';
const HEADER = ['time', 'ms', ...Array.from({ length: CHANNELS }, (_, i) => `ch${i + 1}`), 'rate', 'problem'];

// "2026-12-28 16:05:12.345", local time
function localTime(date) {
  return new Date(date - date.getTimezoneOffset() * 60000).toISOString().slice(0, 23).replace('T', ' ');
}

class RadioLog {
  constructor(boxer, dir) {
    this.boxer = boxer;
    this.dir = dir;
    this.file = null;      // created with the first reading, so runs without the radio leave no files
    this.stream = null;
    this.failed = false;
    this.startedAt = 0;
    this.last = null;      // channels in the last row
    this.writtenAt = 0;
    boxer.on('input', (input) => this.input(input));
    boxer.on('problem', (problem) => this.problem(problem));
  }

  input({ axes, buttons }) {
    const now = performance.now();
    const channels = [...axes, ...buttons].join(SEPARATOR);
    if (channels === this.last && now - this.writtenAt < REPEAT_MS) return;
    if (!this.stream && !this.open(now)) return;
    this.last = channels;
    this.write(now, channels, '');
  }

  // null means the radio is back: the next reading tells that itself
  problem(problem) {
    this.last = null;
    if (problem && this.stream) this.write(performance.now(), SEPARATOR.repeat(CHANNELS - 1), problem);
  }

  write(now, channels, problem) {
    this.writtenAt = now;
    // ms doesn't jump when Windows sets the clock, time does
    const row = [localTime(new Date()), Math.round(now - this.startedAt), channels, this.boxer.rate, problem];
    this.stream.write(row.join(SEPARATOR) + '\n');
  }

  open(now) {
    if (this.failed) return false;
    const name = localTime(new Date()).slice(0, 19).replace(' ', '_').replaceAll(':', '-');
    try {
      fs.mkdirSync(this.dir, { recursive: true });
    } catch (e) {
      this.fail(e);
      return false;
    }
    this.file = path.join(this.dir, `boxer-${name}.csv`);
    this.startedAt = now;
    this.stream = fs.createWriteStream(this.file, { flags: 'a' });
    this.stream.on('error', (e) => this.fail(e));
    this.stream.write(HEADER.join(SEPARATOR) + '\n');
    console.log(`Radio log → ${this.file}`);
    return true;
  }

  fail(e) {
    this.failed = true;
    this.stream = null;
    console.error('Radio log stopped:', e.message);
  }
}

module.exports = { RadioLog };

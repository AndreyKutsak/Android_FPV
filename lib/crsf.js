// CRSF: the protocol ELRS/Crossfire receivers speak to a flight controller.
// Frame: [address][length][type][payload…][crc8], length counts type + payload + crc.

const ADDRESS_FC = 0xc8;
const TYPE = {
  BATTERY:     0x08,
  RC_CHANNELS: 0x16,
  FLIGHT_MODE: 0x21,
  // Our own, between the PC and the ESP32 only, never sent to the flight controller
  BRIDGE:      0x70, // ESP32 status
  STAMP:       0x71, // PC → ESP32: number of a time stamp
  STAMP_REPLY: 0x72, // ESP32 → PC: the same number and the ESP32 clock
};

const MAX_LENGTH = 62;

function crc8(bytes, from, to) {
  let crc = 0;
  for (let i = from; i < to; i++) {
    crc ^= bytes[i];
    for (let bit = 0; bit < 8; bit++) crc = crc & 0x80 ? ((crc << 1) ^ 0xd5) & 0xff : crc << 1;
  }
  return crc;
}

// EdgeTX units (−1024…+1024 = −100…+100 %) → CRSF ticks, same formula as EdgeTX itself
function toTicks(value) {
  return Math.max(0, Math.min(1984, 992 + Math.trunc((value * 4) / 5)));
}

// channels: up to 16 values in EdgeTX units; missing ones are sent as centre
function encodeChannels(channels) {
  const frame = Buffer.alloc(26);
  frame[0] = ADDRESS_FC;
  frame[1] = 24;
  frame[2] = TYPE.RC_CHANNELS;
  let bits = 0, count = 0, at = 3;
  for (let ch = 0; ch < 16; ch++) {
    bits |= toTicks(channels[ch] ?? 0) << count;
    count += 11;
    while (count >= 8) {
      frame[at++] = bits & 0xff;
      bits >>>= 8;
      count -= 8;
    }
  }
  frame[25] = crc8(frame, 2, 25);
  return frame;
}

function encodeStamp(number) {
  const frame = Buffer.from([ADDRESS_FC, 6, TYPE.STAMP, 0, 0, 0, 0, 0]);
  frame.writeUInt32BE(number, 3);
  frame[7] = crc8(frame, 2, 7);
  return frame;
}

// Finds valid frames in a byte stream that may contain noise or arrive in pieces.
class Parser {
  constructor(onFrame) {
    this.onFrame = onFrame;
    this.buffer = Buffer.alloc(0);
  }

  push(chunk) {
    this.buffer = Buffer.concat([this.buffer, chunk]);
    let at = 0;
    try {
      while (this.buffer.length - at >= 2) {
        const length = this.buffer[at + 1];
        if (this.buffer[at] !== ADDRESS_FC || length < 2 || length > MAX_LENGTH) { at++; continue; }
        const start = at, end = at + 2 + length;
        if (this.buffer.length < end) break;
        if (crc8(this.buffer, start + 2, end - 1) !== this.buffer[end - 1]) { at++; continue; }
        at = end; // before the handler: a frame it cannot read must not come back
        this.onFrame(this.buffer[start + 2], this.buffer.subarray(start + 3, end - 1));
      }
    } finally {
      this.buffer = Buffer.from(this.buffer.subarray(at));
    }
  }
}

function decodeBattery(payload) {
  return {
    volts: payload.readUInt16BE(0) / 10,
    amps:  payload.readUInt16BE(2) / 10,
    mah:   payload.readUIntBE(4, 3),
    pct:   payload[7],
  };
}

function decodeFlightMode(payload) {
  const end = payload.indexOf(0);
  return payload.toString('latin1', 0, end < 0 ? payload.length : end);
}

function decodeBridge(payload) {
  return {
    commands:  payload.readUInt32BE(0), // RC frames passed to the flight controller
    fcFrames:  payload.readUInt32BE(4), // telemetry frames received from it
    badFrames: payload.readUInt16BE(8), // damaged frames from the phone
  };
}

function decodeStampReply(payload) {
  return { number: payload.readUInt32BE(0), micros: payload.readUInt32BE(4) };
}

module.exports = { TYPE, crc8, toTicks, encodeChannels, encodeStamp, decodeStampReply, Parser, decodeBattery, decodeFlightMode, decodeBridge };

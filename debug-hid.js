// Reads raw HID report from Boxer and shows structure
// Run: node debug-hid.js
const HID = require('node-hid');

const device = new HID.HID(0x1209, 0x4F54);
console.log('Connected to Boxer. Move sticks and switches...\n');

let count = 0;
device.on('data', (data) => {
  count++;
  if (count % 20 !== 1) return; // print every 20th packet

  const hex  = Array.from(data).map(b => b.toString(16).padStart(2,'0')).join(' ');
  const dec  = Array.from(data).map(b => b.toString().padStart(3,' ')).join(' ');
  console.log(`[${count}] len=${data.length}`);
  console.log(`  HEX: ${hex}`);
  console.log(`  DEC: ${dec}`);

  // Try reading as int16 pairs
  const int16s = [];
  for (let i = 0; i + 1 < data.length; i += 2) {
    int16s.push(data[i] | (data[i+1] << 8));
  }
  console.log(`  INT16: ${int16s.join(' ')}`);
  console.log();
});

device.on('error', (e) => console.error('Error:', e));

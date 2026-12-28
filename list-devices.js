// Run this first to find your Boxer HID device
const HID = require('node-hid');

const devices = HID.devices();
console.log('\n=== All HID Devices ===\n');
devices.forEach((d, i) => {
  console.log(`[${i}] ${d.manufacturer || 'Unknown'} - ${d.product || 'Unknown'}`);
  console.log(`    vendorId: 0x${d.vendorId.toString(16).padStart(4,'0')}, productId: 0x${d.productId.toString(16).padStart(4,'0')}`);
  console.log(`    usage: ${d.usage}, usagePage: ${d.usagePage}, path: ${d.path}`);
  console.log();
});

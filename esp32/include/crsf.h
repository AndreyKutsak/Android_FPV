// CRSF frame: [address][length][type][payload...][crc8], length = type + payload + crc
#pragma once
#include <stdint.h>
#include <string.h>

namespace crsf {

constexpr uint8_t ADDRESS_FC  = 0xC8;
constexpr uint8_t RC_CHANNELS = 0x16;
// Our own frames, between the ESP32 and the PC only
constexpr uint8_t BRIDGE      = 0x70;  // status
constexpr uint8_t STAMP       = 0x71;  // number of a time stamp from the PC
constexpr uint8_t STAMP_REPLY = 0x72;  // the same number and our clock
constexpr uint8_t MAX_LENGTH  = 62;

inline uint8_t crc8(const uint8_t *data, uint8_t size) {
  uint8_t crc = 0;
  while (size--) {
    crc ^= *data++;
    for (uint8_t bit = 0; bit < 8; bit++) crc = crc & 0x80 ? (crc << 1) ^ 0xD5 : crc << 1;
  }
  return crc;
}

struct Frame {
  uint8_t bytes[MAX_LENGTH + 2];
  uint8_t size = 0;
  uint8_t type() const { return bytes[2]; }
};

// Finds valid frames in a byte stream that may contain noise.
class Parser {
 public:
  uint16_t badFrames = 0;

  // Adds a byte. Returns true when `out` holds a complete frame with a correct CRC.
  bool push(uint8_t byte, Frame &out) {
    buffer[size++] = byte;
    while (size > 0) {
      if (buffer[0] != ADDRESS_FC) { drop(1); continue; }
      if (size < 2) return false;
      const uint8_t length = buffer[1];
      if (length < 2 || length > MAX_LENGTH) { drop(1); continue; }
      const uint8_t total = length + 2;
      if (size < total) return false;
      if (crc8(buffer + 2, length - 1) != buffer[total - 1]) { badFrames++; drop(1); continue; }
      memcpy(out.bytes, buffer, total);
      out.size = total;
      drop(total);
      return true;
    }
    return false;
  }

 private:
  uint8_t buffer[MAX_LENGTH + 2];
  uint8_t size = 0;

  void drop(uint8_t count) {
    size -= count;
    memmove(buffer, buffer + count, size);
  }
};

}  // namespace crsf

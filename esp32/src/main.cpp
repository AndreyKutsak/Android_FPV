// Bridge: phone (USB) <-> ESP32 <-> flight controller (UART, CRSF receiver).
//
//   ESP32 GPIO17 (TX) -> RX of a free UART on the flight controller
//   ESP32 GPIO16 (RX) <- TX of the same UART
//   ESP32 GND         -- GND
//
// The phone powers the ESP32 over USB: do not connect 5V from the flight controller.
//
// Failsafe: commands are passed on only when a fresh valid frame arrives, and nothing
// is ever repeated. If the phone, USB or network goes silent, so does this UART, and
// the flight controller treats it as a lost receiver.
#include <Arduino.h>
#include "crsf.h"

constexpr uint32_t USB_BAUD = 460800;  // same value in public/phone.html
constexpr uint32_t FC_BAUD  = 420000;
constexpr int FC_RX_PIN = 16;
constexpr int FC_TX_PIN = 17;
constexpr int LED_PIN   = 2;           // lit while commands are flowing

constexpr uint32_t STATUS_MS = 200;
constexpr uint32_t ACTIVE_MS = 300;

crsf::Parser fromPhone;
crsf::Parser fromFc;
uint32_t commands = 0;
uint32_t fcFrames = 0;
uint32_t lastCommandAt = 0;
uint32_t lastStatusAt = 0;

void setup() {
  pinMode(LED_PIN, OUTPUT);
  Serial.setRxBufferSize(1024);
  Serial.begin(USB_BAUD);
  Serial2.setRxBufferSize(1024);
  Serial2.begin(FC_BAUD, SERIAL_8N1, FC_RX_PIN, FC_TX_PIN);
}

void putU32(uint8_t *at, uint32_t value) {
  for (int i = 0; i < 4; i++) at[i] = value >> (24 - 8 * i);
}

void sendStatus() {
  uint8_t frame[14] = {crsf::ADDRESS_FC, 12, crsf::BRIDGE};
  putU32(frame + 3, commands);
  putU32(frame + 7, fcFrames);
  frame[11] = fromPhone.badFrames >> 8;
  frame[12] = fromPhone.badFrames;
  frame[13] = crsf::crc8(frame + 2, 11);
  Serial.write(frame, sizeof frame);
}

// The PC compares our clock with its own to measure the delay in each direction
void replyToStamp(const crsf::Frame &stamp) {
  uint8_t frame[12] = {crsf::ADDRESS_FC, 10, crsf::STAMP_REPLY};
  memcpy(frame + 3, stamp.bytes + 3, 4);
  putU32(frame + 7, micros());
  frame[11] = crsf::crc8(frame + 2, 9);
  Serial.write(frame, sizeof frame);
}

void loop() {
  crsf::Frame frame;

  // If several commands have piled up, only the newest one matters
  crsf::Frame newest, stamp;
  for (int waiting = Serial.available(); waiting > 0; waiting--) {
    if (!fromPhone.push(Serial.read(), frame)) continue;
    if (frame.type() == crsf::RC_CHANNELS) newest = frame;
    if (frame.type() == crsf::STAMP) stamp = frame;
  }
  if (newest.size) {
    Serial2.write(newest.bytes, newest.size);
    commands++;
    lastCommandAt = millis();
  }
  if (stamp.size) replyToStamp(stamp);

  for (int waiting = Serial2.available(); waiting > 0; waiting--) {
    if (fromFc.push(Serial2.read(), frame)) {
      Serial.write(frame.bytes, frame.size);
      fcFrames++;
    }
  }

  if (millis() - lastStatusAt >= STATUS_MS) {
    lastStatusAt = millis();
    sendStatus();
  }
  digitalWrite(LED_PIN, commands && millis() - lastCommandAt < ACTIVE_MS);
}

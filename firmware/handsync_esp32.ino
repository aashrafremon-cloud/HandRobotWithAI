/*
 * HANDSYNC AI — ESP32 WebSocket Servo Controller
 *
 * Compatible with the website's WebSocket transport:
 *   URL: ws://192.168.4.1:81
 *   Motion: {"thumb":0,"index":45,"middle":90,"ring":90,"pinky":30}
 *   Stop:   {"command":"STOP"}
 *
 * Hardware: ESP32 + PCA9685 servo driver + five positional servos.
 * Libraries (Arduino Library Manager):
 *   - WebSockets by Markus Sattler
 *   - ArduinoJson by Benoit Blanchon
 *   - Adafruit PWM Servo Driver Library
 *   - Adafruit BusIO (dependency)
 *
 * SAFETY: Disconnect servo horns/linkages during initial tests. Power servos
 * from a suitable external supply, not the ESP32 5V pin. Connect supply GND,
 * PCA9685 GND, and ESP32 GND together. Tune MIN/MAX and pulse limits below
 * to your mechanism before connecting the real fingers.
 */

#include <WiFi.h>
#include <WebSocketsServer.h>
#include <Wire.h>
#include <Adafruit_PWMServoDriver.h>
#include <ArduinoJson.h>

// The website defaults to ws://192.168.4.1:81
static const char *AP_SSID = "HANDSYNC-ESP32";
static const char *AP_PASSWORD = "handsync123"; // Change before deployment (8+ chars).
static constexpr uint16_t WS_PORT = 81;

WebSocketsServer webSocket(WS_PORT);
Adafruit_PWMServoDriver pwm = Adafruit_PWMServoDriver(0x40);

// PCA9685 channel assignments. Change to match your wiring.
enum FingerId : uint8_t { THUMB, INDEX, MIDDLE, RING, PINKY, FINGER_COUNT };
const char *FINGER_KEYS[FINGER_COUNT] = {"thumb", "index", "middle", "ring", "pinky"};
const uint8_t SERVO_CHANNEL[FINGER_COUNT] = {0, 1, 2, 3, 4};

// Tune each channel to the robot's safe mechanical range (degrees).
// Do not assume every servo/finger can safely travel 0–180 degrees.
const float SERVO_MIN_DEG[FINGER_COUNT] = {10, 10, 10, 10, 10};
const float SERVO_MAX_DEG[FINGER_COUNT] = {165, 165, 165, 165, 165};

// Calibrate pulse limits to your servos. PCA9685 runs at 50 Hz by default.
const uint16_t SERVO_MIN_US[FINGER_COUNT] = {500, 500, 500, 500, 500};
const uint16_t SERVO_MAX_US[FINGER_COUNT] = {2500, 2500, 2500, 2500, 2500};

static constexpr uint16_t SERVO_HZ = 50;
static constexpr uint32_t COMMAND_INTERVAL_MS = 50; // 20 commands/second max.
static constexpr uint32_t SMOOTH_INTERVAL_MS = 20;
static constexpr float MAX_STEP_DEG = 3.0f; // Slew limit per smoothing tick.

float currentDeg[FINGER_COUNT] = {0, 0, 0, 0, 0};
float targetDeg[FINGER_COUNT] = {0, 0, 0, 0, 0};
bool targetValid[FINGER_COUNT] = {false, false, false, false, false};
uint32_t lastCommandMs = 0;
uint32_t lastSmoothMs = 0;
uint32_t lastStatusMs = 0;

uint16_t microsecondsToTicks(uint16_t microseconds) {
  // 12-bit PCA9685 count at the configured frequency.
  return static_cast<uint16_t>((static_cast<uint32_t>(microseconds) * SERVO_HZ * 4096UL) / 1000000UL);
}

void writeServoAngle(uint8_t i, float degrees) {
  degrees = constrain(degrees, SERVO_MIN_DEG[i], SERVO_MAX_DEG[i]);
  const float span = SERVO_MAX_DEG[i] - SERVO_MIN_DEG[i];
  if (span <= 0) return;
  const float fraction = (degrees - SERVO_MIN_DEG[i]) / span;
  const uint16_t pulseUs = static_cast<uint16_t>(SERVO_MIN_US[i] + fraction * (SERVO_MAX_US[i] - SERVO_MIN_US[i]));
  pwm.setPWM(SERVO_CHANNEL[i], 0, microsecondsToTicks(pulseUs));
}

void sendStatus(uint8_t client) {
  JsonDocument doc;
  doc["status"] = "ready";
  doc["controller"] = "HANDSYNC-ESP32";
  doc["armed"] = true; // Website owns the explicit physical-control interlock.
  JsonObject fingers = doc["angles"].to<JsonObject>();
  for (uint8_t i = 0; i < FINGER_COUNT; ++i) fingers[FINGER_KEYS[i]] = currentDeg[i];
  String reply;
  serializeJson(doc, reply);
  webSocket.sendTXT(client, reply);
}

void sendError(uint8_t client, const char *message) {
  JsonDocument doc;
  doc["status"] = "error";
  doc["message"] = message;
  String reply;
  serializeJson(doc, reply);
  webSocket.sendTXT(client, reply);
}

void stopMotion() {
  // Hold the last commanded position: do not introduce a new motor movement.
  for (uint8_t i = 0; i < FINGER_COUNT; ++i) {
    targetDeg[i] = currentDeg[i];
    targetValid[i] = true;
    writeServoAngle(i, currentDeg[i]);
  }
  Serial.println("STOP received: holding current finger positions");
}

void handleText(uint8_t client, const uint8_t *payload, size_t length) {
  if (length == 0 || length > 256) {
    sendError(client, "Invalid message size (max 256 bytes)");
    return;
  }

  JsonDocument doc;
  DeserializationError err = deserializeJson(doc, payload, length);
  if (err) {
    sendError(client, "Invalid JSON");
    return;
  }

  const char *command = doc["command"] | "";
  if (strcmp(command, "STOP") == 0) {
    stopMotion();
    sendStatus(client);
    return;
  }

  const uint32_t now = millis();
  if (now - lastCommandMs < COMMAND_INTERVAL_MS) return; // Discard excess traffic.

  // Validate the complete five-finger packet before changing any target.
  float proposed[FINGER_COUNT];
  for (uint8_t i = 0; i < FINGER_COUNT; ++i) {
    if (!doc[FINGER_KEYS[i]].is<float>() && !doc[FINGER_KEYS[i]].is<int>()) {
      sendError(client, "Each finger needs a numeric target in degrees");
      return;
    }
    const float value = doc[FINGER_KEYS[i]].as<float>();
    if (!isfinite(value) || value < -30.0f || value > 210.0f) {
      sendError(client, "Target rejected: outside accepted safety envelope");
      return;
    }
    proposed[i] = constrain(value, SERVO_MIN_DEG[i], SERVO_MAX_DEG[i]);
  }

  for (uint8_t i = 0; i < FINGER_COUNT; ++i) {
    targetDeg[i] = proposed[i];
    targetValid[i] = true;
  }
  lastCommandMs = now;
  sendStatus(client);
}

void webSocketEvent(uint8_t client, WStype_t type, uint8_t *payload, size_t length) {
  switch (type) {
    case WStype_CONNECTED:
      Serial.printf("WebSocket client %u connected\n", client);
      sendStatus(client);
      break;
    case WStype_DISCONNECTED:
      Serial.printf("WebSocket client %u disconnected; holding current positions\n", client);
      stopMotion();
      break;
    case WStype_TEXT:
      handleText(client, payload, length);
      break;
    default:
      break;
  }
}

void setup() {
  Serial.begin(115200);
  delay(300);
  Wire.begin(); // Default ESP32 SDA=21, SCL=22. Adjust if your board differs.
  pwm.begin();
  pwm.setPWMFreq(SERVO_HZ);
  delay(10);

  // Set all channels to the configured open/rest position at startup.
  // Mechanical limits above must be checked before servos are attached.
  for (uint8_t i = 0; i < FINGER_COUNT; ++i) {
    currentDeg[i] = SERVO_MIN_DEG[i];
    targetDeg[i] = currentDeg[i];
    targetValid[i] = true;
    writeServoAngle(i, currentDeg[i]);
  }

  WiFi.mode(WIFI_AP);
  bool apStarted = WiFi.softAP(AP_SSID, AP_PASSWORD);
  if (!apStarted) {
    Serial.println("ERROR: Could not start Wi-Fi access point");
  } else {
    Serial.printf("Wi-Fi: %s\nPassword: %s\n", AP_SSID, AP_PASSWORD);
    Serial.print("Join the ESP32 Wi-Fi, then use this website URL: ws://");
    Serial.print(WiFi.softAPIP());
    Serial.printf(":%u\n", WS_PORT);
  }

  webSocket.begin();
  webSocket.onEvent(webSocketEvent);
  Serial.println("HANDSYNC ESP32 WebSocket servo controller ready");
}

void loop() {
  webSocket.loop();
  const uint32_t now = millis();
  if (now - lastSmoothMs >= SMOOTH_INTERVAL_MS) {
    lastSmoothMs = now;
    for (uint8_t i = 0; i < FINGER_COUNT; ++i) {
      if (!targetValid[i]) continue;
      const float delta = targetDeg[i] - currentDeg[i];
      if (fabs(delta) < 0.5f) continue;
      const float step = constrain(delta, -MAX_STEP_DEG, MAX_STEP_DEG);
      currentDeg[i] += step;
      writeServoAngle(i, currentDeg[i]);
    }
  }

  // Print compact feedback for serial diagnostics (no network traffic required).
  if (now - lastStatusMs >= 1000) {
    lastStatusMs = now;
    Serial.printf("deg T:%3.0f I:%3.0f M:%3.0f R:%3.0f P:%3.0f\n",
      currentDeg[THUMB], currentDeg[INDEX], currentDeg[MIDDLE], currentDeg[RING], currentDeg[PINKY]);
  }
}

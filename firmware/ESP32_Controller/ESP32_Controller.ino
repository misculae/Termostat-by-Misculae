/*
  Termostat by Misculae - ESP32 #2 controller
  Libraries: PubSubClient, ArduinoJson (v6), WebServer (ESP32 core), Preferences.
  Set Wi-Fi and MQTT credentials locally before uploading. Do not commit real passwords.
*/
#include <WiFi.h>
#include <WiFiClientSecure.h>
#include <PubSubClient.h>
#include <ArduinoJson.h>
#include <WebServer.h>
#include <Preferences.h>
#include <time.h>

const char* WIFI_SSID = "YOUR_WIFI_SSID";
const char* WIFI_PASSWORD = "YOUR_WIFI_PASSWORD";
const char* MQTT_SERVER = "sdd61a0a.aka.eu-central-1.emqxsl.com";
const int MQTT_PORT = 8883;
const char* MQTT_USER = "YOUR_MQTT_USERNAME";
const char* MQTT_PASSWORD = "YOUR_MQTT_PASSWORD";

const char* TOPIC_SENSOR = "misculae/termostat/senzor";
const char* TOPIC_COMMAND = "misculae/termostat/comanda";
const char* TOPIC_STATE = "misculae/termostat/stare";

#define RELAY_PIN 25
#define RELAY_ON HIGH
#define RELAY_OFF LOW

static const uint32_t SENSOR_TIMEOUT_MS = 60000UL;
static const uint32_t MIN_OFF_TIME_MS = 180000UL; // 3 minute anti-short-cycling
static const uint32_t WIFI_RETRY_MS = 15000UL;
static const uint32_t MQTT_RETRY_MS = 5000UL;
static const uint32_t STATE_PUBLISH_MS = 5000UL;
static const uint8_t MAX_SCHEDULES = 8;

struct Schedule {
  uint8_t days;       // bit 0 Monday ... bit 6 Sunday
  uint16_t startMin;  // minutes after midnight
  uint16_t endMin;
  float temp;
  bool enabled;
};

WiFiClientSecure tls;
PubSubClient mqtt(tls);
WebServer server(80);
Preferences prefs;

float temperature = NAN;
float humidity = NAN;
float dayTemp = 23.0f;
float nightTemp = 25.0f;
float manualTemp = 22.0f;
float targetTemp = 23.0f;
String mode = "auto";
String dayStart = "08:00";
String nightStart = "18:30";
Schedule schedules[MAX_SCHEDULES];
uint8_t scheduleCount = 0;

bool sensorValid = false;
bool relayOn = false;
bool clockValid = false;
bool settingsChanged = false;

uint32_t lastSensorMs = 0;
uint32_t lastWifiAttempt = 0;
uint32_t lastMqttAttempt = 0;
uint32_t lastStatePublish = 0;
uint32_t relayOffSince = 0;

String twoDigits(int v) { return v < 10 ? "0" + String(v) : String(v); }

bool parseTime(const String& s, uint16_t& minutes) {
  if (s.length() != 5 || s.charAt(2) != ':') return false;
  int h = s.substring(0, 2).toInt();
  int m = s.substring(3, 5).toInt();
  if (h < 0 || h > 23 || m < 0 || m > 59) return false;
  if (!isDigit(s.charAt(0)) || !isDigit(s.charAt(1)) ||
      !isDigit(s.charAt(3)) || !isDigit(s.charAt(4))) return false;
  minutes = (uint16_t)(h * 60 + m);
  return true;
}

String formatTime(uint16_t m) {
  return twoDigits(m / 60) + ":" + twoDigits(m % 60);
}

void saveSettings() {
  prefs.putString("mode", mode);
  prefs.putFloat("zi", dayTemp);
  prefs.putFloat("noapte", nightTemp);
  prefs.putFloat("manual", manualTemp);
  prefs.putString("oraZi", dayStart);
  prefs.putString("oraNoapte", nightStart);
  StaticJsonDocument<1536> doc;
  JsonArray arr = doc.to<JsonArray>();
  for (uint8_t i = 0; i < scheduleCount; i++) {
    JsonObject o = arr.createNestedObject();
    o["days"] = schedules[i].days;
    o["start"] = formatTime(schedules[i].startMin);
    o["end"] = formatTime(schedules[i].endMin);
    o["temp"] = schedules[i].temp;
    o["enabled"] = schedules[i].enabled;
  }
  String encoded;
  serializeJson(doc, encoded);
  prefs.putString("programe", encoded);
}

void loadSettings() {
  mode = prefs.getString("mode", "auto");
  if (mode != "manual") mode = "auto";
  dayTemp = prefs.getFloat("zi", 23.0f);
  nightTemp = prefs.getFloat("noapte", 25.0f);
  manualTemp = prefs.getFloat("manual", 22.0f);
  dayStart = prefs.getString("oraZi", "08:00");
  nightStart = prefs.getString("oraNoapte", "18:30");
  uint16_t ignored;
  if (!parseTime(dayStart, ignored)) dayStart = "08:00";
  if (!parseTime(nightStart, ignored)) nightStart = "18:30";

  String encoded = prefs.getString("programe", "");
  if (encoded.length()) {
    StaticJsonDocument<1536> doc;
    if (deserializeJson(doc, encoded) == DeserializationError::Ok && doc.is<JsonArray>()) {
      JsonArray arr = doc.as<JsonArray>();
      for (JsonObject o : arr) {
        if (scheduleCount >= MAX_SCHEDULES) break;
        uint16_t a, b;
        String start = o["start"] | "08:00";
        String end = o["end"] | "18:00";
        float t = o["temp"] | 21.0f;
        uint8_t days = o["days"] | 127;
        if (!parseTime(start, a) || !parseTime(end, b) || t < 5 || t > 30 || days > 127) continue;
        schedules[scheduleCount++] = {days, a, b, t, (bool)(o["enabled"] | true)};
      }
    }
  }
}

void setRelay(bool on) {
  if (on == relayOn) return;
  if (on) {
    // The boiler must have been off for the full minimum interval.
    if ((uint32_t)(millis() - relayOffSince) < MIN_OFF_TIME_MS) return;
    relayOn = true;
    digitalWrite(RELAY_PIN, RELAY_ON);
    Serial.println("RELEU PORNIT");
  } else {
    relayOn = false;
    digitalWrite(RELAY_PIN, RELAY_OFF);
    relayOffSince = millis();
    Serial.println("RELEU OPRIT");
  }
}

bool getLocalTimeParts(int& weekdayMon0, int& minuteOfDay) {
  struct tm ti;
  if (!getLocalTime(&ti, 20)) return false;
  weekdayMon0 = (ti.tm_wday + 6) % 7;
  minuteOfDay = ti.tm_hour * 60 + ti.tm_min;
  return true;
}

float chooseTarget() {
  if (mode == "manual") return manualTemp;

  int wd, nowMin;
  if (!getLocalTimeParts(wd, nowMin)) return NAN;
  // First enabled matching custom schedule wins. Overnight ranges also
  // match the previous day's bit after midnight.
  for (uint8_t i = 0; i < scheduleCount; i++) {
    const Schedule& s = schedules[i];
    if (!s.enabled || s.startMin == s.endMin) continue;
    bool match = false;
    if (s.startMin < s.endMin) {
      match = (s.days & (1 << wd)) && nowMin >= s.startMin && nowMin < s.endMin;
    } else {
      int prevDay = (wd + 6) % 7;
      match = ((s.days & (1 << wd)) && nowMin >= s.startMin) ||
              ((s.days & (1 << prevDay)) && nowMin < s.endMin);
    }
    if (match) return s.temp;
  }

  uint16_t ds, ns;
  parseTime(dayStart, ds);
  parseTime(nightStart, ns);
  bool isDay;
  if (ds < ns) isDay = nowMin >= ds && nowMin < ns;
  else isDay = nowMin >= ds || nowMin < ns;
  return isDay ? dayTemp : nightTemp;
}

void controlHeating() {
  if (!sensorValid || (uint32_t)(millis() - lastSensorMs) > SENSOR_TIMEOUT_MS) {
    sensorValid = false;
    setRelay(false);
    targetTemp = NAN;
    return;
  }

  targetTemp = chooseTarget();
  if (isnan(targetTemp)) {
    // No valid clock in AUTO: fail safe, no heating request.
    setRelay(false);
    return;
  }

  const float hysteresis = 0.5f;
  if (relayOn && temperature >= targetTemp + hysteresis) setRelay(false);
  else if (!relayOn && temperature <= targetTemp - hysteresis) setRelay(true);
}

template <typename TDoc>\nvoid addStateFields(TDoc& doc) {
  doc["releu"] = relayOn;
  doc["mod"] = mode;
  doc["zi"] = dayTemp;
  doc["noapte"] = nightTemp;
  doc["manual"] = manualTemp;
  doc["oraZi"] = dayStart;
  doc["oraNoapte"] = nightStart;
  doc["temperatura"] = isnan(temperature) ? 0 : temperature;
  doc["umiditate"] = isnan(humidity) ? 0 : humidity;
  doc["target"] = isnan(targetTemp) ? 0 : targetTemp;
  doc["senzorValid"] = sensorValid;
  doc["wifi"] = WiFi.status() == WL_CONNECTED;
  doc["mqtt"] = mqtt.connected();
  doc["antiCiclareSecunde"] = relayOn ? 0 :
    (uint32_t)(millis() - relayOffSince) >= MIN_OFF_TIME_MS ? 0 :
    (MIN_OFF_TIME_MS - (uint32_t)(millis() - relayOffSince)) / 1000;
  JsonArray arr = doc["programe"].to<JsonArray>();
  for (uint8_t i = 0; i < scheduleCount; i++) {
    JsonObject o = arr.createNestedObject();
    o["days"] = schedules[i].days;
    o["start"] = formatTime(schedules[i].startMin);
    o["end"] = formatTime(schedules[i].endMin);
    o["temp"] = schedules[i].temp;
    o["enabled"] = schedules[i].enabled;
  }
}

String stateJson() {
  StaticJsonDocument<2048> doc;
  addStateFields(doc);
  String out;
  serializeJson(doc, out);
  return out;
}

template <typename TDoc>\nbool applySettings(TDoc& doc) {
  if (doc.containsKey("mod")) {
    String m = doc["mod"].as<String>();
    if (m != "auto" && m != "manual") return false;
    mode = m;
  }
  auto readTemp = [&](const char* key, float& dest) -> bool {
    if (!doc.containsKey(key)) return true;
    float v = doc[key].as<float>();
    if (!isfinite(v) || v < 5 || v > 30) return false;
    dest = v;
    return true;
  };
  if (!readTemp("zi", dayTemp) || !readTemp("noapte", nightTemp) ||
      !readTemp("manual", manualTemp)) return false;

  uint16_t tmp;
  if (doc.containsKey("oraZi")) {
    String v = doc["oraZi"].as<String>();
    if (!parseTime(v, tmp)) return false;
    dayStart = v;
  }
  if (doc.containsKey("oraNoapte")) {
    String v = doc["oraNoapte"].as<String>();
    if (!parseTime(v, tmp)) return false;
    nightStart = v;
  }

  if (doc.containsKey("programe")) {
    JsonArray arr = doc["programe"].as<JsonArray>();
    if (arr.isNull() || arr.size() > MAX_SCHEDULES) return false;
    Schedule next[MAX_SCHEDULES];
    uint8_t count = 0;
    for (JsonObject o : arr) {
      uint16_t a, b;
      String start = o["start"] | "";
      String end = o["end"] | "";
      float t = o["temp"] | 21.0f;
      int days = o["days"] | 127;
      if (!parseTime(start, a) || !parseTime(end, b) ||
          !isfinite(t) || t < 5 || t > 30 || days < 1 || days > 127) return false;
      next[count++] = {(uint8_t)days, a, b, t, (bool)(o["enabled"] | true)};
    }
    memcpy(schedules, next, sizeof(Schedule) * count);
    scheduleCount = count;
  }
  saveSettings();
  settingsChanged = true;
  return true;
}

void handleState() {
  server.send(200, "application/json; charset=utf-8", stateJson());
}

void handleCommand() {
  if (server.method() != HTTP_POST) {
    server.send(405, "application/json", "{\"ok\":false}");
    return;
  }
  StaticJsonDocument<2048> doc;
  if (deserializeJson(doc, server.arg("plain")) != DeserializationError::Ok ||
      !applySettings(doc)) {
    server.send(400, "application/json", "{\"ok\":false,\"error\":\"date invalide\"}");
    return;
  }
  controlHeating();
  server.send(200, "application/json; charset=utf-8", stateJson());
}

void handleSensor() {
  StaticJsonDocument<256> doc;
  if (deserializeJson(doc, server.arg("plain")) != DeserializationError::Ok ||
      !doc.containsKey("temperatura")) {
    server.send(400, "application/json", "{\"ok\":false}");
    return;
  }
  float t = doc["temperatura"];
  if (!isfinite(t) || t < -20 || t > 60) {
    server.send(400, "application/json", "{\"ok\":false}");
    return;
  }
  temperature = t;
  humidity = doc["umiditate"] | 0.0f;
  lastSensorMs = millis();
  sensorValid = true;
  server.send(200, "application/json", "{\"ok\":true}");
}

void mqttCallback(char* topic, byte* payload, unsigned int length) {
  String tpc(topic);
  if (tpc == TOPIC_SENSOR) {
    StaticJsonDocument<256> doc;
    if (deserializeJson(doc, payload, length) != DeserializationError::Ok ||
        !doc.containsKey("temperatura")) return;
    float t = doc["temperatura"];
    if (!isfinite(t) || t < -20 || t > 60) return;
    temperature = t;
    humidity = doc["umiditate"] | 0.0f;
    lastSensorMs = millis();
    sensorValid = true;
  } else if (tpc == TOPIC_COMMAND) {
    StaticJsonDocument<2048> doc;
    if (deserializeJson(doc, payload, length) == DeserializationError::Ok) {
      if (applySettings(doc)) {
        controlHeating();
        mqtt.publish(TOPIC_STATE, stateJson().c_str(), true);
      }
    }
  }
}

void connectWiFi() {
  if (WiFi.status() == WL_CONNECTED) return;
  if (millis() - lastWifiAttempt < WIFI_RETRY_MS) return;
  lastWifiAttempt = millis();
  WiFi.begin(WIFI_SSID, WIFI_PASSWORD);
}

void connectMqtt() {
  if (WiFi.status() != WL_CONNECTED || mqtt.connected()) return;
  if (millis() - lastMqttAttempt < MQTT_RETRY_MS) return;
  lastMqttAttempt = millis();
  String id = "TermostatESP32-" + String((uint32_t)ESP.getEfuseMac(), HEX);
  if (mqtt.connect(id.c_str(), MQTT_USER, MQTT_PASSWORD)) {
    mqtt.subscribe(TOPIC_SENSOR);
    mqtt.subscribe(TOPIC_COMMAND);
    mqtt.publish(TOPIC_STATE, stateJson().c_str(), true);
  }
}

void setup() {
  Serial.begin(115200);
  pinMode(RELAY_PIN, OUTPUT);
  digitalWrite(RELAY_PIN, RELAY_OFF);
  relayOn = false;
  relayOffSince = millis(); // wait full anti-cycle interval after controller boot

  prefs.begin("termostat", false);
  loadSettings();

  WiFi.mode(WIFI_STA);
  WiFi.setAutoReconnect(true);
  tls.setInsecure(); // use CA certificate validation for production deployments
  mqtt.setServer(MQTT_SERVER, MQTT_PORT);
  mqtt.setCallback(mqttCallback);
  mqtt.setBufferSize(4096);

  configTzTime("EET-2EEST,M3.5.0/3,M10.5.0/4", "pool.ntp.org", "time.google.com");

  server.on("/stare", HTTP_GET, handleState);
  server.on("/comanda", HTTP_POST, handleCommand);
  server.on("/sensor", HTTP_POST, handleSensor);
  server.begin();

  Serial.println("TERMOSTAT BY MISCULAE - ESP32 #2");
  Serial.println("Releu porneste oprit; anti-ciclare 180 secunde.");
  connectWiFi();
}

void loop() {
  connectWiFi();
  connectMqtt();
  if (mqtt.connected()) mqtt.loop();
  server.handleClient();

  if (WiFi.status() == WL_CONNECTED) {
    static bool ntpRequested = false;
    if (!ntpRequested) ntpRequested = true;
  }

  controlHeating();

  if (mqtt.connected() && millis() - lastStatePublish >= STATE_PUBLISH_MS) {
    lastStatePublish = millis();
    String state = stateJson();
    mqtt.publish(TOPIC_STATE, state.c_str(), true);
  }

  delay(10);
}

/*
 * TERMOSTAT BY MISCULAE - ESP32 #2 CONTROLLER
 *
 * Primeste temperatura/umiditatea de la ESP32 #1 prin MQTT.
 * Controleaza releul centralei pe GPIO25.
 * Accepta setari prin MQTT si HTTP local:
 *   GET  /stare
 *   POST /comanda
 *
 * Biblioteci Arduino necesare:
 *   PubSubClient
 *   ArduinoJson (v6 sau v7)
 *
 * IMPORTANT:
 *   Completeaza local WIFI_PASSWORD si MQTT_PASSWORD.
 *   Nu publica parolele in repository.
 */

#include <WiFi.h>
#include <WiFiClientSecure.h>
#include <PubSubClient.h>
#include <ArduinoJson.h>
#include <WebServer.h>
#include <Preferences.h>
#include <time.h>
#include <math.h>

// ---------------- WIFI ----------------
const char* WIFI_SSID = "Misculae";
const char* WIFI_PASSWORD = "COMPLETEAZA_PAROLA_WIFI_LOCAL";

// ---------------- MQTT ----------------
const char* MQTT_SERVER = "sdd61a0a.aka.eu-central-1.emqxsl.com";
const uint16_t MQTT_PORT = 8883;
const char* MQTT_USER = "misculae_esp32";
const char* MQTT_PASSWORD = "COMPLETEAZA_PAROLA_MQTT_LOCAL";

const char* TOPIC_SENSOR  = "misculae/termostat/senzor";
const char* TOPIC_COMMAND = "misculae/termostat/comanda";
const char* TOPIC_STATE   = "misculae/termostat/stare";

// ---------------- RELEU ----------------
#define RELAY_PIN 25
#define RELAY_ON HIGH
#define RELAY_OFF LOW

// ---------------- TIMP / PROTECTII ----------------
const unsigned long TIMEOUT_SENSOR = 60000UL;
const unsigned long INTERVAL_WIFI = 15000UL;
const unsigned long INTERVAL_MQTT = 5000UL;
const unsigned long INTERVAL_STATE = 5000UL;
const float HYSTERESIS = 0.5f;
const uint8_t MAX_PROGRAMS = 8;

unsigned long ultimaDate = 0;
unsigned long ultimaIncercareWiFi = 0;
unsigned long ultimaIncercareMQTT = 0;
unsigned long ultimaPublicareStare = 0;

bool primaIncercareWiFi = true;
bool dateValide = false;
bool releuPornit = false;

float temperatura = NAN;
float umiditate = NAN;
float tempZi = 23.0f;
float tempNoapte = 25.0f;
float tempManual = 22.0f;
float temperaturaTinta = NAN;

String modFunctionare = "auto";
String oraZi = "08:00";
String oraNoapte = "18:30";
String sursaTinta = "asteptare";

struct Program {
  uint8_t id;
  uint8_t zile;       // bit 0=Luni ... bit 6=Duminica
  char start[6];      // HH:MM
  char finish[6];     // HH:MM
  float temp;
  bool enabled;
};

Program programe[MAX_PROGRAMS];
uint8_t nrPrograme = 0;

WiFiClientSecure secureClient;
PubSubClient mqtt(secureClient);
WebServer server(80);
Preferences preferences;

// ---------------- UTILE ----------------
void opresteReleul() {
  releuPornit = false;
  digitalWrite(RELAY_PIN, RELAY_OFF);
}

bool timpValid(const char* value) {
  if (value == nullptr || strlen(value) != 5) return false;
  if (value[2] != ':') return false;
  if (!isDigit(value[0]) || !isDigit(value[1]) ||
      !isDigit(value[3]) || !isDigit(value[4])) return false;
  int h = (value[0] - '0') * 10 + value[1] - '0';
  int m = (value[3] - '0') * 10 + value[4] - '0';
  return h >= 0 && h <= 23 && m >= 0 && m <= 59;
}

int minuteDinZi(const char* value) {
  return ((value[0] - '0') * 10 + value[1] - '0') * 60 +
         ((value[3] - '0') * 10 + value[4] - '0');
}

uint8_t bitZi(int tmWday) {
  // tm_wday: Duminica=0 ... Sambata=6
  return (uint8_t)(1U << ((tmWday + 6) % 7));
}

bool oraCurenta(int& minute, int& ziCurenta, int& ziAnterioara) {
  struct tm timeinfo;
  if (!getLocalTime(&timeinfo, 20)) return false;
  minute = timeinfo.tm_hour * 60 + timeinfo.tm_min;
  ziCurenta = bitZi(timeinfo.tm_wday);
  int previousWday = (timeinfo.tm_wday + 6) % 7;
  ziAnterioara = bitZi(previousWday);
  return true;
}

void incarcaPrograme(const String& jsonText) {
  nrPrograme = 0;
  if (jsonText.isEmpty()) return;

  DynamicJsonDocument doc(4096);
  if (deserializeJson(doc, jsonText)) return;
  if (!doc.is<JsonArray>()) return;

  for (JsonObject item : doc.as<JsonArray>()) {
    if (nrPrograme >= MAX_PROGRAMS) break;

    int id = item["id"] | (int)(nrPrograme + 1);
    int days = item["days"] | 0;
    const char* start = item["start"] | "";
    const char* finish = item["end"] | "";
    float temp = item["temp"] | 22.0f;
    bool enabled = item["enabled"] | true;

    if (days < 1 || days > 127 ||
        !timpValid(start) || !timpValid(finish) ||
        strcmp(start, finish) == 0 ||
        !isfinite(temp) || temp < 5.0f || temp > 30.0f) continue;

    Program& p = programe[nrPrograme++];
    p.id = (uint8_t)constrain(id, 1, 255);
    p.zile = (uint8_t)days;
    strlcpy(p.start, start, sizeof(p.start));
    strlcpy(p.finish, finish, sizeof(p.finish));
    p.temp = temp;
    p.enabled = enabled;
  }
}

String programeJson() {
  DynamicJsonDocument doc(4096);
  JsonArray arr = doc.to<JsonArray>();
  for (uint8_t i = 0; i < nrPrograme; i++) {
    const Program& p = programe[i];
    JsonObject item = arr.createNestedObject();
    item["id"] = p.id;
    item["days"] = p.zile;
    item["start"] = p.start;
    item["end"] = p.finish;
    item["temp"] = p.temp;
    item["enabled"] = p.enabled;
  }
  String output;
  serializeJson(arr, output);
  return output;
}

void salveazaSetari() {
  preferences.putString("mod", modFunctionare);
  preferences.putFloat("zi", tempZi);
  preferences.putFloat("noapte", tempNoapte);
  preferences.putFloat("manual", tempManual);
  preferences.putString("oraZi", oraZi);
  preferences.putString("oraNoapte", oraNoapte);
  preferences.putString("programe", programeJson());
}

void incarcaSetari() {
  preferences.begin("termostat", false);
  modFunctionare = preferences.getString("mod", "auto");
  tempZi = preferences.getFloat("zi", 23.0f);
  tempNoapte = preferences.getFloat("noapte", 25.0f);
  tempManual = preferences.getFloat("manual", 22.0f);
  oraZi = preferences.getString("oraZi", "08:00");
  oraNoapte = preferences.getString("oraNoapte", "18:30");

  if (modFunctionare != "auto" && modFunctionare != "manual") modFunctionare = "auto";
  if (!isfinite(tempZi) || tempZi < 5 || tempZi > 30) tempZi = 23;
  if (!isfinite(tempNoapte) || tempNoapte < 5 || tempNoapte > 30) tempNoapte = 25;
  if (!isfinite(tempManual) || tempManual < 5 || tempManual > 30) tempManual = 22;
  if (!timpValid(oraZi.c_str())) oraZi = "08:00";
  if (!timpValid(oraNoapte.c_str())) oraNoapte = "18:30";

  incarcaPrograme(preferences.getString("programe", "[]"));
}

void incarcaProgrameFromJson(JsonVariantConst value);

bool aplicaSetari(JsonDocument& doc) {
  bool changed = false;

  if (doc.containsKey("mod")) {
    String value = doc["mod"].as<String>();
    value.toLowerCase();
    if (value == "auto" || value == "manual") {
      modFunctionare = value;
      changed = true;
    }
  }

  auto readTemp = [&](const char* key, float& target) {
    if (!doc.containsKey(key)) return;
    float value = doc[key].as<float>();
    if (isfinite(value) && value >= 5.0f && value <= 30.0f) {
      target = value;
      changed = true;
    }
  };
  readTemp("zi", tempZi);
  readTemp("noapte", tempNoapte);
  readTemp("manual", tempManual);

  if (doc.containsKey("oraZi")) {
    String value = doc["oraZi"].as<String>();
    if (timpValid(value.c_str())) { oraZi = value; changed = true; }
  }
  if (doc.containsKey("oraNoapte")) {
    String value = doc["oraNoapte"].as<String>();
    if (timpValid(value.c_str())) { oraNoapte = value; changed = true; }
  }

  if (doc.containsKey("programe") && doc["programe"].is<JsonArray>()) {
    incarcaProgrameFromJson(doc["programe"]);
    changed = true;
  }

  if (changed) salveazaSetari();
  return changed;
}

void incarcaProgrameFromJson(JsonVariantConst value) {
  nrPrograme = 0;
  JsonArrayConst arr = value.as<JsonArrayConst>();
  for (JsonObjectConst item : arr) {
    if (nrPrograme >= MAX_PROGRAMS) break;
    int id = item["id"] | (int)(nrPrograme + 1);
    int days = item["days"] | 0;
    const char* start = item["start"] | "";
    const char* finish = item["end"] | "";
    float temp = item["temp"] | 22.0f;
    bool enabled = item["enabled"] | true;
    if (days < 1 || days > 127 || !timpValid(start) || !timpValid(finish) ||
        strcmp(start, finish) == 0 || !isfinite(temp) || temp < 5 || temp > 30) continue;
    Program& p = programe[nrPrograme++];
    p.id = (uint8_t)constrain(id, 1, 255);
    p.zile = (uint8_t)days;
    strlcpy(p.start, start, sizeof(p.start));
    strlcpy(p.finish, finish, sizeof(p.finish));
    p.temp = temp;
    p.enabled = enabled;
  }
}

bool gasesteProgramActiv(float& target, String& source) {
  int nowMinutes, todayMask, yesterdayMask;
  if (!oraCurenta(nowMinutes, todayMask, yesterdayMask)) return false;

  for (uint8_t i = 0; i < nrPrograme; i++) {
    const Program& p = programe[i];
    if (!p.enabled) continue;
    int start = minuteDinZi(p.start);
    int finish = minuteDinZi(p.finish);
    bool active = false;

    if (start < finish) {
      active = (p.zile & todayMask) && nowMinutes >= start && nowMinutes < finish;
    } else {
      active = ((p.zile & todayMask) && nowMinutes >= start) ||
               ((p.zile & yesterdayMask) && nowMinutes < finish);
    }

    if (active) {
      target = p.temp;
      source = "program " + String(p.id);
      return true;
    }
  }
  return false;
}

bool calculeazaTinta(float& target, String& source) {
  if (modFunctionare == "manual") {
    target = tempManual;
    source = "manual";
    return true;
  }

  if (nrPrograme > 0) {
    if (gasesteProgramActiv(target, source)) return true;
    // Daca exista programe definite, dar niciunul nu este activ,
    // incalzirea ramane in asteptare; nu revine la programul vechi zi/noapte.
    source = "in afara programelor";
    return false;
  }

  int nowMinutes, todayMask, yesterdayMask;
  if (!oraCurenta(nowMinutes, todayMask, yesterdayMask)) {
    source = "ceas nesincronizat";
    return false;
  }

  int dayStart = minuteDinZi(oraZi.c_str());
  int nightStart = minuteDinZi(oraNoapte.c_str());
  bool isDay;
  if (dayStart < nightStart) isDay = nowMinutes >= dayStart && nowMinutes < nightStart;
  else isDay = nowMinutes >= dayStart || nowMinutes < nightStart;

  target = isDay ? tempZi : tempNoapte;
  source = isDay ? "zi" : "noapte";
  return true;
}

String stareJson() {
  DynamicJsonDocument doc(4096);
  doc["releu"] = releuPornit;
  doc["mod"] = modFunctionare;
  doc["zi"] = tempZi;
  doc["noapte"] = tempNoapte;
  doc["manual"] = tempManual;
  doc["oraZi"] = oraZi;
  doc["oraNoapte"] = oraNoapte;
  if (isfinite(temperatura)) doc["temperatura"] = temperatura;
  if (isfinite(umiditate)) doc["umiditate"] = umiditate;
  if (isfinite(temperaturaTinta)) doc["target"] = temperaturaTinta;
  else doc["target"] = nullptr;
  doc["sursaTinta"] = sursaTinta;
  doc["senzorValid"] = dateValide && (millis() - ultimaDate <= TIMEOUT_SENSOR);
  doc["wifi"] = WiFi.status() == WL_CONNECTED;
  doc["mqtt"] = mqtt.connected();
  JsonArray arr = doc.createNestedArray("programe");
  for (uint8_t i = 0; i < nrPrograme; i++) {
    const Program& p = programe[i];
    JsonObject item = arr.createNestedObject();
    item["id"] = p.id;
    item["days"] = p.zile;
    item["start"] = p.start;
    item["end"] = p.finish;
    item["temp"] = p.temp;
    item["enabled"] = p.enabled;
  }
  String output;
  serializeJson(doc, output);
  return output;
}

void publicaStare() {
  if (!mqtt.connected()) return;
  String payload = stareJson();
  mqtt.publish(TOPIC_STATE, payload.c_str(), true);
}

void raspundeStare() {
  server.send(200, "application/json", stareJson());
}

void raspundeComanda() {
  if (!server.hasArg("plain")) {
    server.send(400, "application/json", "{\"ok\":false,\"error\":\"Lipseste JSON\"}");
    return;
  }
  DynamicJsonDocument doc(4096);
  DeserializationError error = deserializeJson(doc, server.arg("plain"));
  if (error) {
    server.send(400, "application/json", "{\"ok\":false,\"error\":\"JSON invalid\"}");
    return;
  }
  aplicaSetari(doc);
  server.send(200, "application/json", stareJson());
  publicaStare();
}

void callback(char* topic, byte* payload, unsigned int length) {
  if (length > 4096) return;
  String mesaj;
  mesaj.reserve(length + 1);
  for (unsigned int i = 0; i < length; i++) mesaj += (char)payload[i];

  if (String(topic) == TOPIC_SENSOR) {
    DynamicJsonDocument doc(512);
    if (deserializeJson(doc, mesaj)) return;
    if (!doc.containsKey("temperatura")) return;
    float newTemp = doc["temperatura"].as<float>();
    if (!isfinite(newTemp) || newTemp < -20 || newTemp > 60) return;
    temperatura = newTemp;
    if (doc.containsKey("umiditate")) {
      float newHumidity = doc["umiditate"].as<float>();
      if (isfinite(newHumidity) && newHumidity >= 0 && newHumidity <= 100) umiditate = newHumidity;
    }
    ultimaDate = millis();
    dateValide = true;
    Serial.printf("Senzor: %.2f C | %.1f %%\n", temperatura, umiditate);
    return;
  }

  if (String(topic) == TOPIC_COMMAND) {
    DynamicJsonDocument doc(4096);
    if (deserializeJson(doc, mesaj)) {
      Serial.println("Comanda MQTT: JSON invalid");
      return;
    }
    aplicaSetari(doc);
    publicaStare();
    Serial.println("Setari primite prin MQTT si salvate.");
  }
}

void conectareWiFi() {
  if (WiFi.status() == WL_CONNECTED) return;
  if (!primaIncercareWiFi && millis() - ultimaIncercareWiFi < INTERVAL_WIFI) return;
  ultimaIncercareWiFi = millis();
  primaIncercareWiFi = false;
  Serial.println("Conectare Wi-Fi...");
  WiFi.begin(WIFI_SSID, WIFI_PASSWORD);
}

void conectareMQTT() {
  if (WiFi.status() != WL_CONNECTED || mqtt.connected()) return;
  if (millis() - ultimaIncercareMQTT < INTERVAL_MQTT) return;
  ultimaIncercareMQTT = millis();

  String clientID = "TermostatESP32-Controller-";
  clientID += String((uint32_t)ESP.getEfuseMac(), HEX);
  Serial.println("Conectare MQTT...");
  if (mqtt.connect(clientID.c_str(), MQTT_USER, MQTT_PASSWORD)) {
    Serial.println("MQTT CONECTAT!");
    mqtt.subscribe(TOPIC_SENSOR);
    mqtt.subscribe(TOPIC_COMMAND);
    publicaStare();
  } else {
    Serial.printf("Eroare MQTT: %d\n", mqtt.state());
  }
}

void controleazaCentrala() {
  bool sensorFresh = dateValide && (millis() - ultimaDate <= TIMEOUT_SENSOR);
  if (!sensorFresh) {
    temperaturaTinta = NAN;
    sursaTinta = "senzor indisponibil";
    opresteReleul();
    return;
  }

  float target;
  String source;
  if (!calculeazaTinta(target, source)) {
    temperaturaTinta = NAN;
    sursaTinta = source;
    opresteReleul();
    return;
  }

  temperaturaTinta = target;
  sursaTinta = source;

  // Histerezis total 0,5°C, centrat pe temperatura setata.
  if (!releuPornit && temperatura <= target - (HYSTERESIS / 2.0f)) {
    releuPornit = true;
    digitalWrite(RELAY_PIN, RELAY_ON);
    Serial.println("CENTRALA PORNITA");
  } else if (releuPornit && temperatura >= target + (HYSTERESIS / 2.0f)) {
    opresteReleul();
    Serial.println("CENTRALA OPRITA");
  }
}

void setup() {
  Serial.begin(115200);
  delay(300);

  pinMode(RELAY_PIN, OUTPUT);
  opresteReleul();

  Serial.println();
  Serial.println("TERMOSTAT BY MISCULAE - ESP32 #2");
  incarcaSetari();

  WiFi.mode(WIFI_STA);
  WiFi.setAutoReconnect(true);

  // Fus orar Romania, cu schimbarea automata vara/iarna.
  configTzTime("EET-2EEST,M3.5.0/3,M10.5.0/4",
               "pool.ntp.org", "time.google.com", "time.nist.gov");

  secureClient.setInsecure();
  mqtt.setServer(MQTT_SERVER, MQTT_PORT);
  mqtt.setCallback(callback);
  mqtt.setBufferSize(4096);

  server.on("/stare", HTTP_GET, raspundeStare);
  server.on("/comanda", HTTP_POST, raspundeComanda);
  server.begin();

  conectareWiFi();
}

void loop() {
  conectareWiFi();
  conectareMQTT();

  if (mqtt.connected()) mqtt.loop();
  server.handleClient();

  controleazaCentrala();

  if (millis() - ultimaPublicareStare >= INTERVAL_STATE) {
    ultimaPublicareStare = millis();
    publicaStare();
  }

  delay(5);
}

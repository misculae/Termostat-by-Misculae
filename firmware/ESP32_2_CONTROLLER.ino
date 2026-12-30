
#include <WiFi.h>
#include <WiFiClientSecure.h>
#include <PubSubClient.h>
#include <ArduinoJson.h>
#include <WebServer.h>
#include <Preferences.h>
#include <time.h>
#include <math.h>

// ==================================================
// 1. DATE CONECTARE
// ==================================================

// Completeaza cu datele tale. Nu publica parolele.
const char* WIFI_SSID = "PUNE_AICI_WIFI";
const char* WIFI_PASSWORD = "PUNE_AICI_PAROLA_WIFI";

const char* MQTT_SERVER = "sdd61a0a.aka.eu-central-1.emqxsl.com";
const int MQTT_PORT = 8883;
const char* MQTT_USER = "misculae_esp32";
const char* MQTT_PASSWORD = "PUNE_AICI_PAROLA_MQTT";

// ==================================================
// 2. CONFIGURARE SISTEM
// ==================================================

#define RELAY_PIN 25
#define RELAY_ON HIGH
#define RELAY_OFF LOW

const char* TOPIC_SENSOR  = "misculae/termostat/senzor";
const char* TOPIC_COMMAND = "misculae/termostat/comanda";
const char* TOPIC_STATE   = "misculae/termostat/stare";

float histerezis = 0.5;

const unsigned long TIMEOUT_SENSOR = 60000;
const unsigned long WIFI_RETRY = 15000;
const unsigned long MQTT_RETRY = 5000;
const unsigned long STATE_INTERVAL = 10000;

// ==================================================
// 3. OBIECTE SI VARIABILE
// ==================================================

WiFiClientSecure secureClient;
PubSubClient mqtt(secureClient);
WebServer server(80);
Preferences preferences;

float temperatura = NAN;
float umiditate = NAN;

float tempZi = 23.0;
float tempNoapte = 25.0;
float tempManual = 22.0;
float temperaturaDorita = 23.0;

String modFunctionare = "auto";

String oraZi = "08:00";
String oraNoapte = "18:30";
String programeJson = "[]";
String programActiv = "";
int ultimaCheieMinutProgram = -1;
bool programCacheActiv = false;
float temperaturaProgramCache = 0.0;

bool releuPornit = false;
bool senzorValid = false;
bool serverPornit = false;
bool stareModificata = true;

unsigned long ultimaCitireSenzor = 0;
unsigned long ultimaIncercareWiFi = 0;
unsigned long ultimaIncercareMQTT = 0;
unsigned long ultimaAfisare = 0;
unsigned long ultimaPublicareStare = 0;

int ultimaStareMQTT = 999;

// ==================================================
// 4. COMANDA RELEULUI
// ==================================================

void comandaReleu(bool pornit) {
  if (releuPornit == pornit) return;

  releuPornit = pornit;

  digitalWrite(
    RELAY_PIN,
    pornit ? RELAY_ON : RELAY_OFF
  );

  Serial.println(
    pornit ? "RELEU PORNIT" : "RELEU OPRIT"
  );

  stareModificata = true;
}

// ==================================================
// 5. SALVARE SI INCARCARE SETARI
// ==================================================

void salveazaSetari() {
  preferences.putString("mod", modFunctionare);
  preferences.putFloat("zi", tempZi);
  preferences.putFloat("noapte", tempNoapte);
  preferences.putFloat("manual", tempManual);
  preferences.putFloat("histerezis", histerezis);
  preferences.putString("oraZi", oraZi);
  preferences.putString("oraNoapte", oraNoapte);
  preferences.putString("programe", programeJson);

  Serial.println("Setari salvate in memoria.");
}

void incarcaSetari() {
  preferences.begin("termostat", false);

  modFunctionare = preferences.getString("mod", "auto");

  tempZi = preferences.getFloat("zi", 23.0);
  tempNoapte = preferences.getFloat("noapte", 25.0);
  tempManual = preferences.getFloat("manual", 22.0);
  histerezis = preferences.getFloat("histerezis", 0.5);
  if (histerezis < 0.1 || histerezis > 5.0) histerezis = 0.5;

  oraZi = preferences.getString("oraZi", "08:00");
  oraNoapte = preferences.getString("oraNoapte", "18:30");
  programeJson = preferences.getString("programe", "[]");

  if (modFunctionare != "auto" &&
      modFunctionare != "manual") {
    modFunctionare = "auto";
  }

  Serial.println("Setari incarcate:");
  Serial.println("Mod: " + modFunctionare);
  Serial.println("Zi: " + String(tempZi));
  Serial.println("Noapte: " + String(tempNoapte));
  Serial.println("Manual: " + String(tempManual));
  Serial.println("Ora zi: " + oraZi);
  Serial.println("Ora noapte: " + oraNoapte);
}

// ==================================================
// 6. VALIDARE ORA
// ==================================================

int minuteDinOra(String ora) {
  if (ora.length() != 5 || ora.charAt(2) != ':') {
    return -1;
  }

  int h = ora.substring(0, 2).toInt();
  int m = ora.substring(3, 5).toInt();

  if (h < 0 || h > 23 || m < 0 || m > 59) {
    return -1;
  }

  return h * 60 + m;
}

// ==================================================
// 7. CEAS SI PROGRAM ZI/NOAPTE
// ==================================================

bool obtineOra(struct tm &info) {
  time_t acum = time(nullptr);

  if (acum < 1700000000) {
    return false;
  }

  localtime_r(&acum, &info);
  return true;
}

bool esteProgramDeZi(struct tm &info) {
  int acum = info.tm_hour * 60 + info.tm_min;

  int inceputZi = minuteDinOra(oraZi);
  int inceputNoapte = minuteDinOra(oraNoapte);

  if (inceputZi < 0 || inceputNoapte < 0) {
    return false;
  }

  if (inceputZi < inceputNoapte) {
    return acum >= inceputZi && acum < inceputNoapte;
  }

  if (inceputZi > inceputNoapte) {
    return acum >= inceputZi || acum < inceputNoapte;
  }

  return true;
}

bool programSelectat(struct tm &info, float &temperaturaProgram) {
  int cheieMinut = info.tm_yday * 1440 + info.tm_hour * 60 + info.tm_min;
  if (cheieMinut == ultimaCheieMinutProgram) {
    if (programCacheActiv) temperaturaProgram = temperaturaProgramCache;
    return programCacheActiv;
  }

  ultimaCheieMinutProgram = cheieMinut;
  programCacheActiv = false;
  programActiv = "";

  DynamicJsonDocument lista(2048);
  if (deserializeJson(lista, programeJson)) return false;

  int acum = info.tm_hour * 60 + info.tm_min;
  int ziCurenta = info.tm_wday == 0 ? 7 : info.tm_wday; // luni=1 ... duminica=7
  int ziAnterioara = ziCurenta == 1 ? 7 : ziCurenta - 1;

  for (JsonObject p : lista.as<JsonArray>()) {
    if (!(p["enabled"] | false)) continue;

    String inceput = p["start"] | "";
    String sfarsit = p["end"] | "";
    int startMin = minuteDinOra(inceput);
    int endMin = minuteDinOra(sfarsit);
    if (startMin < 0 || endMin < 0 || startMin == endMin) continue;

    float tinta = p["temp"] | 0.0;
    if (tinta < 5 || tinta > 30) continue;

    JsonArray zile = p["zile"].as<JsonArray>();
    bool ziCurentaSelectata = false;
    bool ziAnterioaraSelectata = false;
    for (JsonVariant z : zile) {
      int zi = z.as<int>();
      if (zi == ziCurenta) ziCurentaSelectata = true;
      if (zi == ziAnterioara) ziAnterioaraSelectata = true;
    }

    bool activ = false;
    if (startMin < endMin) {
      activ = ziCurentaSelectata && acum >= startMin && acum < endMin;
    } else {
      // Program care trece peste miezul noptii.
      activ = (ziCurentaSelectata && acum >= startMin) ||
              (ziAnterioaraSelectata && acum < endMin);
    }

    if (activ) {
      temperaturaProgramCache = tinta;
      temperaturaProgram = tinta;
      programActiv = p["name"] | "Program";
      programCacheActiv = true;
      return true; // primul program potrivit are prioritate
    }
  }

  return false;
}

bool stabilesteTemperaturaDorita() {
  if (modFunctionare == "manual") {
    temperaturaDorita = tempManual;
    programActiv = "";
    return true;
  }

  struct tm info;

  if (!obtineOra(info)) {
    Serial.println("EROARE: Ora nu este sincronizata.");
    return false;
  }

  float tintaProgram = 0.0;
  if (programSelectat(info, tintaProgram)) {
    temperaturaDorita = tintaProgram;
    return true;
  }

  programActiv = "";
  if (esteProgramDeZi(info)) {
    temperaturaDorita = tempZi;
  } else {
    temperaturaDorita = tempNoapte;
  }

  return true;
}

// ==================================================
// 8. PRIMIRE DATE DE LA SENZOR
// ==================================================

bool actualizeazaSenzor(JsonDocument &doc) {
  if (!doc.containsKey("temperatura")) {
    return false;
  }

  float t = doc["temperatura"].as<float>();
  float h = doc["umiditate"] | 0.0;

  if (isnan(t) || t < -20 || t > 60) {
    Serial.println("Temperatura invalida!");
    return false;
  }

  if (h < 0 || h > 100) {
    Serial.println("Umiditate invalida!");
    return false;
  }

  temperatura = t;
  umiditate = h;

  ultimaCitireSenzor = millis();
  senzorValid = true;
  stareModificata = true;

  return true;
}

// ==================================================
// 9. PRIMIRE SETARI DIN APLICATIE
// ==================================================

bool aplicaSetari(JsonDocument &doc) {
  bool schimbat = false;

  if (doc.containsKey("mod")) {
    String nouMod = doc["mod"].as<String>();

    if (nouMod == "auto" || nouMod == "manual") {
      modFunctionare = nouMod;
      schimbat = true;
    }
  }

  if (doc.containsKey("zi")) {
    float v = doc["zi"].as<float>();

    if (v >= 5 && v <= 30) {
      tempZi = v;
      schimbat = true;
    }
  }

  if (doc.containsKey("noapte")) {
    float v = doc["noapte"].as<float>();

    if (v >= 5 && v <= 30) {
      tempNoapte = v;
      schimbat = true;
    }
  }

  if (doc.containsKey("manual")) {
    float v = doc["manual"].as<float>();

    if (v >= 5 && v <= 30) {
      tempManual = v;
      schimbat = true;
    }
  }

  if (doc.containsKey("histerezis")) {
    float v = doc["histerezis"].as<float>();
    if (v >= 0.1 && v <= 5.0) {
      histerezis = roundf(v * 10.0f) / 10.0f;
      schimbat = true;
    }
  }

  if (doc.containsKey("oraZi")) {
    String v = doc["oraZi"].as<String>();

    if (minuteDinOra(v) >= 0) {
      oraZi = v;
      schimbat = true;
    }
  }

  if (doc.containsKey("oraNoapte")) {
    String v = doc["oraNoapte"].as<String>();

    if (minuteDinOra(v) >= 0) {
      oraNoapte = v;
      schimbat = true;
    }
  }

  if (doc.containsKey("programe") && doc["programe"].is<JsonArray>()) {
    StaticJsonDocument<2048> listaValidata;
    JsonArray iesire = listaValidata.to<JsonArray>();
    JsonArray intrare = doc["programe"].as<JsonArray>();

    for (JsonObject p : intrare) {
      if (iesire.size() >= 12) break;
      String start = p["start"] | "";
      String end = p["end"] | "";
      float temp = p["temp"] | 0.0;
      JsonArray zileIntrare = p["zile"].as<JsonArray>();
      if (minuteDinOra(start) < 0 || minuteDinOra(end) < 0 ||
          start == end || temp < 5 || temp > 30 || zileIntrare.size() == 0) continue;

      JsonObject nou = iesire.createNestedObject();
      nou["id"] = p["id"] | "";
      nou["name"] = String((const char*)(p["name"] | "Program")).substring(0, 32);
      nou["start"] = start;
      nou["end"] = end;
      nou["temp"] = temp;
      nou["enabled"] = p["enabled"] | true;
      JsonArray zileIesire = nou.createNestedArray("zile");
      for (JsonVariant z : zileIntrare) {
        int zi = z.as<int>();
        if (zi >= 1 && zi <= 7) zileIesire.add(zi);
      }
      if (zileIesire.size() == 0) iesire.remove(iesire.size() - 1);
    }

    serializeJson(listaValidata, programeJson);
    ultimaCheieMinutProgram = -1;
    schimbat = true;
  }

  if (schimbat) {
    salveazaSetari();
    stareModificata = true;
    Serial.println("Setari noi primite si salvate.");
  }

  return schimbat;
}

// ==================================================
// 10. STAREA SISTEMULUI
// ==================================================

String jsonStare() {
  StaticJsonDocument<2048> doc;

  doc["releu"] = releuPornit ? "PORNIT" : "OPRIT";
  doc["mod"] = modFunctionare;

  doc["zi"] = tempZi;
  doc["noapte"] = tempNoapte;
  doc["manual"] = tempManual;
  doc["histerezis"] = histerezis;

  doc["oraZi"] = oraZi;
  doc["oraNoapte"] = oraNoapte;
  doc["programActiv"] = programActiv;

  doc["temperatura"] = senzorValid ? temperatura : -999;
  doc["umiditate"] = senzorValid ? umiditate : -1;

  doc["target"] = temperaturaDorita;
  doc["senzorValid"] = senzorValid;
  doc["wifi"] = WiFi.status() == WL_CONNECTED;
  doc["mqtt"] = mqtt.connected();

  String rezultat;
  serializeJson(doc, rezultat);

  return rezultat;
}

void publicaStare() {
  if (!mqtt.connected()) return;

  String mesaj = jsonStare();

  bool rezultat = mqtt.publish(
    TOPIC_STATE,
    mesaj.c_str(),
    true
  );

  if (rezultat) {
    ultimaPublicareStare = millis();
    stareModificata = false;
  }
}

// ==================================================
// 11. SERVER HTTP LOCAL
// ==================================================

void configureazaServer() {

  // Citirea starii controllerului
  server.on("/stare", HTTP_GET, []() {
    server.send(
      200,
      "application/json",
      jsonStare()
    );
  });

  // Primirea temperaturii de la ESP32 #1
  server.on("/sensor", HTTP_POST, []() {
    StaticJsonDocument<256> doc;

    DeserializationError eroare =
      deserializeJson(doc, server.arg("plain"));

    if (eroare || !actualizeazaSenzor(doc)) {
      server.send(
        400,
        "application/json",
        "{\"ok\":false,\"mesaj\":\"Date senzor invalide\"}"
      );
      return;
    }

    server.send(
      200,
      "application/json",
      "{\"ok\":true}"
    );
  });

  // Primirea setarilor din aplicatie
  server.on("/comanda", HTTP_POST, []() {
    StaticJsonDocument<2048> doc;

    DeserializationError eroare =
      deserializeJson(doc, server.arg("plain"));

    if (eroare) {
      server.send(
        400,
        "application/json",
        "{\"ok\":false,\"mesaj\":\"JSON invalid\"}"
      );
      return;
    }

    aplicaSetari(doc);

    server.send(
      200,
      "application/json",
      jsonStare()
    );
  });

  server.onNotFound([]() {
    server.send(404, "text/plain", "Adresa inexistenta.");
  });

  server.begin();
  serverPornit = true;

  Serial.println("Server HTTP local pornit.");

  Serial.print("IP controller: ");
  Serial.println(WiFi.localIP());

  Serial.print("Adresa locala: http://");
  Serial.println(WiFi.localIP());
}

// ==================================================
// 12. MQTT
// ==================================================

void callbackMQTT(
  char* topic,
  byte* payload,
  unsigned int length
) {
  String mesaj;

  for (unsigned int i = 0; i < length; i++) {
    mesaj += (char)payload[i];
  }

  StaticJsonDocument<2048> doc;

  DeserializationError eroare =
    deserializeJson(doc, mesaj);

  if (eroare) {
    Serial.println("Mesaj MQTT invalid.");
    return;
  }

  String topicPrimit = String(topic);

  if (topicPrimit == TOPIC_SENSOR) {
    if (actualizeazaSenzor(doc)) {
      Serial.println("Date senzor primite prin MQTT.");
    }
  }

  if (topicPrimit == TOPIC_COMMAND) {
    Serial.println("Comanda MQTT primita.");

    aplicaSetari(doc);
    publicaStare();
  }
}

void reconecteazaMQTT() {
  if (mqtt.connected()) return;

  if (WiFi.status() != WL_CONNECTED) return;

  if (millis() - ultimaIncercareMQTT < MQTT_RETRY) {
    return;
  }

  ultimaIncercareMQTT = millis();

  Serial.print("Conectare MQTT... ");

  String clientId =
    "TermostatESP32-" +
    String((uint32_t)ESP.getEfuseMac(), HEX);

  if (mqtt.connect(
        clientId.c_str(),
        MQTT_USER,
        MQTT_PASSWORD
      )) {

    Serial.println("CONECTAT");

    mqtt.subscribe(TOPIC_SENSOR);
    mqtt.subscribe(TOPIC_COMMAND);

    Serial.println("Abonat la topicurile MQTT.");

    publicaStare();

  } else {
    Serial.print("ESUAT. Cod eroare MQTT: ");
    Serial.println(mqtt.state());
  }
}

// ==================================================
// 13. WIFI
// ==================================================

void reconecteazaWiFi() {
  if (WiFi.status() == WL_CONNECTED) return;

  if (millis() - ultimaIncercareWiFi < WIFI_RETRY) {
    return;
  }

  ultimaIncercareWiFi = millis();

  Serial.println("Reconectare Wi-Fi...");

  WiFi.disconnect();
  WiFi.begin(WIFI_SSID, WIFI_PASSWORD);
}

// ==================================================
// 14. CONTROL INCALZIRE
// ==================================================

void controleazaIncalzirea() {

  // Daca senzorul nu mai transmite,
  // oprim releul pentru siguranta.

  if (!senzorValid ||
      millis() - ultimaCitireSenzor > TIMEOUT_SENSOR) {

    senzorValid = false;
    comandaReleu(false);

    return;
  }

  // Verificam ora si temperatura dorita.

  if (!stabilesteTemperaturaDorita()) {
    comandaReleu(false);
    return;
  }

  // Histerezis simetric fata de temperatura tinta.
  const float pragPornire = temperaturaDorita - (histerezis / 2.0f);
  const float pragOprire = temperaturaDorita + (histerezis / 2.0f);

  if (!releuPornit && temperatura <= pragPornire) {
    comandaReleu(true);
  }

  if (releuPornit && temperatura >= pragOprire) {
    comandaReleu(false);
  }
}

// ==================================================
// 15. SETUP
// ==================================================

void setup() {
  Serial.begin(115200);

  pinMode(RELAY_PIN, OUTPUT);
  digitalWrite(RELAY_PIN, RELAY_OFF);

  incarcaSetari();

  WiFi.mode(WIFI_STA);
  WiFi.setAutoReconnect(true);

  WiFi.begin(WIFI_SSID, WIFI_PASSWORD);

  secureClient.setInsecure();

  mqtt.setServer(MQTT_SERVER, MQTT_PORT);
  mqtt.setCallback(callbackMQTT);
  mqtt.setBufferSize(2048);

  configTzTime(
    "EET-2EEST,M3.5.0/3,M10.5.0/4",
    "pool.ntp.org",
    "time.google.com"
  );

  Serial.println();
  Serial.println("================================");
  Serial.println("TERMOSTAT BY MIS CULAE");
  Serial.println("ESP32 #2 - CONTROLLER");
  Serial.println("================================");

  Serial.println("Pornire Wi-Fi...");
}

// ==================================================
// 16. LOOP
// ==================================================

void loop() {

  // Wi-Fi
  reconecteazaWiFi();

  // Server local si MQTT
  if (WiFi.status() == WL_CONNECTED) {

    if (!serverPornit) {
      configureazaServer();
    }

    server.handleClient();

    reconecteazaMQTT();

  } else {
    Serial.println("Wi-Fi deconectat.");
  }

  // Procesare MQTT
  if (mqtt.connected()) {
    mqtt.loop();
  }

  // Control autonom al incalzirii
  controleazaIncalzirea();

  // Afisare diagnostic la fiecare 5 secunde
  if (millis() - ultimaAfisare >= 5000) {

    ultimaAfisare = millis();

    Serial.println("------------------------------");

    Serial.print("Temperatura: ");
    if (senzorValid) {
      Serial.print(temperatura);
    } else {
      Serial.print("FARA DATE");
    }

    Serial.println(" C");

    Serial.print("Tinta: ");
    Serial.print(temperaturaDorita);
    Serial.println(" C");

    Serial.print("Releu: ");
    Serial.println(releuPornit ? "PORNIT" : "OPRIT");

    Serial.print("Mod: ");
    Serial.println(modFunctionare);

    Serial.print("Wi-Fi: ");
    Serial.println(
      WiFi.status() == WL_CONNECTED ? "CONECTAT" : "DECONECTAT"
    );

    Serial.print("MQTT: ");
    Serial.print(mqtt.connected() ? "CONECTAT" : "DECONECTAT");

    if (!mqtt.connected()) {
      Serial.print(" | Cod: ");
      Serial.print(mqtt.state());
    }

    Serial.println();
  }

  // Publicare stare MQTT
  if (mqtt.connected()) {

    if (stareModificata ||
        millis() - ultimaPublicareStare >= STATE_INTERVAL) {

      publicaStare();
    }
  }

  delay(10);
}
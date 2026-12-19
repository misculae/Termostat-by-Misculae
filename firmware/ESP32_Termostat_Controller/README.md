# Firmware ESP32 #2 – Termostat by Misculae

Acesta este firmware-ul pentru ESP32 #2, controllerul care comandă releul centralei pe GPIO 25.

## Ce face
- Primește temperatura și umiditatea de la ESP32 #1 prin MQTT.
- Comandă releul în modurile AUTO și MANUAL.
- Folosește histerezis de 0,5 °C.
- Oprește releul dacă datele senzorului lipsesc mai mult de 60 de secunde.
- Sincronizează ora României prin NTP.
- Salvează temperaturile, orele și până la 8 programe săptămânale în Preferences.
- Primește setări prin MQTT și prin HTTP în rețeaua locală.

## Biblioteci Arduino
Instalează:
- PubSubClient
- ArduinoJson (versiunea 6 sau 7)

Wi-Fi, WebServer, Preferences și time sunt incluse în pachetul ESP32 Arduino.

## Înainte de încărcare
Deschide fișierul `ESP32_Termostat_Controller.ino` și completează local:
- `WIFI_PASSWORD`
- `MQTT_PASSWORD`

Nu publica aceste parole în repository și nu le trimite în conversații.

## Conexiuni și rețea
- Releu: GPIO 25
- Releu activ: HIGH
- Controller local: configurează routerul să îi păstreze adresa IP `192.168.0.180`
- MQTT senzor: `misculae/termostat/senzor`
- MQTT comenzi: `misculae/termostat/comanda`
- MQTT stare: `misculae/termostat/stare`

## API local
- `GET /stare` – returnează temperaturi, releu, mod și programe.
- `POST /comanda` – primește setări JSON și returnează starea salvată.

## Programe săptămânale
Aplicația trimite o listă `programe`, maximum 8 intrări. Fiecare intrare are:
- `id`: identificator unic
- `days`: mască de zile; bit 0 = luni, ... bit 6 = duminică
- `start`, `end`: ore în format HH:MM
- `temp`: temperatura țintă între 5 și 30 °C
- `enabled`: true/false

Un program poate trece peste miezul nopții. Dacă există programe personalizate, dar niciunul nu este activ, încălzirea rămâne oprită. Dacă lista este goală, se folosește programul simplu zi/noapte.

## Siguranță
Firmware-ul pornește cu releul oprit. În AUTO, dacă ora nu este sincronizată sau senzorul nu mai transmite, releul este oprit. Verifică separat cablarea releului și logica modulului înainte de conectarea la centrală.

Firmware CI integration is maintained with the Android app repository workflow.

package ro.misculae.termostat

import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import java.net.HttpURLConnection
import java.net.URL
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.ui.draw.scale
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.eclipse.paho.client.mqttv3.*
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.json.JSONObject
import org.json.JSONArray
import java.security.KeyStore
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

private const val MQTT_SERVER = "wss://sdd61a0a.aka.eu-central-1.emqxsl.com:8084/mqtt"
private const val TOPIC_SENSOR = "misculae/termostat/senzor"
private const val TOPIC_COMMAND = "misculae/termostat/comanda"
private const val TOPIC_STATE = "misculae/termostat/stare"
private const val MQTT_USER = "misculae_esp32"
private const val LOCAL_CONTROLLER = "http://192.168.0.180"

data class WeeklyProgram(
    val id: String = UUID.randomUUID().toString(),
    val name: String = "Program nou",
    val start: String = "07:00",
    val end: String = "09:00",
    val temperature: Float = 21f,
    val days: Set<Int> = setOf(1, 2, 3, 4, 5),
    val enabled: Boolean = true
)

private fun parseWeeklyPrograms(raw: String): List<WeeklyProgram> {
    return try {
        val array = JSONArray(raw)
        (0 until array.length()).mapNotNull { i ->
            val item = array.optJSONObject(i) ?: return@mapNotNull null
            val daysJson = item.optJSONArray("zile") ?: JSONArray()
            val days = (0 until daysJson.length()).map { daysJson.optInt(it) }
                .filter { it in 1..7 }.toSet()
            WeeklyProgram(
                id = item.optString("id", UUID.randomUUID().toString()),
                name = item.optString("name", "Program"),
                start = item.optString("start", "07:00"),
                end = item.optString("end", "09:00"),
                temperature = item.optDouble("temp", 21.0).toFloat(),
                days = days,
                enabled = item.optBoolean("enabled", true)
            )
        }
    } catch (_: Exception) { emptyList() }
}

private fun weeklyProgramsJson(programs: List<WeeklyProgram>): JSONArray =
    JSONArray().apply {
        programs.forEach { p ->
            put(JSONObject().apply {
                put("id", p.id)
                put("name", p.name)
                put("start", p.start)
                put("end", p.end)
                put("temp", p.temperature.toDouble())
                put("zile", JSONArray().apply { p.days.sorted().forEach { put(it) } })
                put("enabled", p.enabled)
            })
        }
    }

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { ThermostatApp() }
    }
}

@Composable
fun ThermostatApp() {
    val context = LocalContext.current.applicationContext
    val prefs = remember { context.getSharedPreferences("thermostat_settings", Context.MODE_PRIVATE) }
    val mode = remember { mutableStateOf(prefs.getString("mode", "auto") ?: "auto") }
    val dayTemp = remember { mutableFloatStateOf(prefs.getFloat("day", 23f)) }
    val nightTemp = remember { mutableFloatStateOf(prefs.getFloat("night", 25f)) }
    val manualTemp = remember { mutableFloatStateOf(prefs.getFloat("manual", 22f)) }
    val hysteresis = remember { mutableFloatStateOf(prefs.getFloat("hysteresis", 0.5f)) }
    val schedules = remember {
        mutableStateListOf<WeeklyProgram>().apply {
            addAll(parseWeeklyPrograms(prefs.getString("weekly_programs", "[]") ?: "[]"))
        }
    }
    var showProgramEditor by remember { mutableStateOf(false) }
    var editingProgram by remember { mutableStateOf<WeeklyProgram?>(null) }
    val temperature = remember { mutableStateOf<Float?>(null) }
    val humidity = remember { mutableStateOf<Float?>(null) }
    val relay = remember { mutableStateOf<String?>(null) }
    val deviceMode = remember { mutableStateOf<String?>(null) }
    val settingsDirty = remember { mutableStateOf(false) }
    val settingsAwaitingAck = remember { mutableStateOf(false) }
    val connection = remember { mutableStateOf("Neconectată") }
    val localActive = remember { mutableStateOf(false) }
    val localBusy = remember { mutableStateOf(false) }
    val showLogin = remember { mutableStateOf(false) }
    val password = remember { mutableStateOf("") }
    val clientState = remember { mutableStateOf<MqttAsyncClient?>(null) }
    val handler = remember { Handler(Looper.getMainLooper()) }

    fun persistSettings() {
        prefs.edit().putString("mode", mode.value)
            .putFloat("day", dayTemp.floatValue)
            .putFloat("night", nightTemp.floatValue)
            .putFloat("manual", manualTemp.floatValue)
            .putFloat("hysteresis", hysteresis.floatValue).apply()
    }

    fun settingsPayload(): String = JSONObject().apply {
        put("mod", mode.value)
        put("zi", dayTemp.floatValue.toDouble())
        put("noapte", nightTemp.floatValue.toDouble())
        put("manual", manualTemp.floatValue.toDouble())
        put("histerezis", hysteresis.floatValue.toDouble())
        put("programe", weeklyProgramsJson(schedules.toList()))
    }.toString()

    fun publishSettings() {
        persistSettings()
        val payload = settingsPayload()
        if (localActive.value) {
            Thread {
                try {
                    val conn = (URL("$LOCAL_CONTROLLER/comanda").openConnection() as HttpURLConnection).apply {
                        requestMethod = "POST"
                        connectTimeout = 2500
                        readTimeout = 2500
                        doOutput = true
                        setRequestProperty("Content-Type", "application/json; charset=utf-8")
                    }
                    conn.outputStream.use { it.write(payload.toByteArray(Charsets.UTF_8)) }
                    val code = conn.responseCode
                    conn.disconnect()
                    handler.post {
                        if (code in 200..299) { settingsDirty.value = false; settingsAwaitingAck.value = false }
                        connection.value = if (code in 200..299) "Setări trimise direct la ESP32" else "Eroare HTTP: $code"
                    }
                } catch (e: Exception) {
                    handler.post {
                        localActive.value = false
                        connection.value = "Legătura locală a căzut · folosesc MQTT"
                        publishSettings()
                    }
                }
            }.start()
            return
        }
        val client = clientState.value
        if (client == null || !client.isConnected) {
            connection.value = "Setările sunt salvate local; MQTT nu este conectat"
            return
        }
        try {
            val message = MqttMessage(payload.toByteArray(Charsets.UTF_8)).apply {
                qos = 1
                // Comenzile trebuie să fie live, nu păstrate de broker pentru reconectări viitoare.
                isRetained = false
            }
            client.publish(TOPIC_COMMAND, message)
            settingsAwaitingAck.value = true
            connection.value = "Comandă trimisă prin MQTT"
        } catch (e: Exception) {
            connection.value = "Trimitere eșuată: ${e.message ?: "eroare MQTT"}"
        }
    }

    fun pollLocalController() {
        if (localBusy.value) return
        localBusy.value = true
        Thread {
            var state: JSONObject? = null
            try {
                val conn = (URL("$LOCAL_CONTROLLER/stare").openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 1200
                    readTimeout = 1200
                }
                if (conn.responseCode in 200..299) {
                    state = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                }
                conn.disconnect()
            } catch (_: Exception) { }
            handler.post {
                localBusy.value = false
                if (state != null) {
                    localActive.value = true
                    val json = state!!
                    val t = json.optDouble("temperatura", Double.NaN)
                    val h = json.optDouble("umiditate", Double.NaN)
                    if (!t.isNaN()) temperature.value = t.toFloat()
                    if (!h.isNaN()) humidity.value = h.toFloat()
                    if (json.has("releu")) {
                        val relayValue = json.opt("releu")
                        relay.value = if (relayValue == true ||
                            relayValue.toString().equals("PORNIT", true) ||
                            relayValue.toString().equals("ON", true) ||
                            relayValue.toString().equals("true", true)) "PORNIT" else "OPRIT"
                    }
                    if (json.has("mod")) deviceMode.value = json.optString("mod")
                    if (!settingsDirty.value) {
                        val zi = json.optDouble("zi", Double.NaN)
                        val noapte = json.optDouble("noapte", Double.NaN)
                        val manual = json.optDouble("manual", Double.NaN)
                        val hyst = json.optDouble("histerezis", Double.NaN)
                        if (!zi.isNaN()) dayTemp.floatValue = zi.toFloat()
                        if (!noapte.isNaN()) nightTemp.floatValue = noapte.toFloat()
                        if (!manual.isNaN()) manualTemp.floatValue = manual.toFloat()
                        if (!hyst.isNaN()) hysteresis.floatValue = hyst.toFloat().coerceIn(0.1f, 5f)
                        if (json.has("mod")) mode.value = json.optString("mod", mode.value)
                        persistSettings()
                    }
                    connection.value = "Conectată direct la ESP32 · Wi-Fi local"
                } else {
                    if (localActive.value) connection.value = "ESP32 local indisponibil · MQTT activ"
                    localActive.value = false
                }
            }
        }.start()
    }

    fun connectMqtt(secret: String) {
        if (secret.isBlank()) {
            connection.value = "Introdu parola EMQX"
            return
        }
        try {
            clientState.value?.let { old ->
                try { if (old.isConnected) old.disconnect(); old.close() } catch (_: Exception) {}
            }
            temperature.value = null
            humidity.value = null
            connection.value = "Se conectează..."
            val client = MqttAsyncClient(MQTT_SERVER, "TermostatAndroid-" + UUID.randomUUID(), MemoryPersistence())
            clientState.value = client
            client.setCallback(object : MqttCallbackExtended {
                override fun connectComplete(reconnect: Boolean, serverURI: String) {
                    handler.post { connection.value = "Conectată la EMQX" }
                    // Șterge comanda veche reținută în broker. Payload-ul gol este ignorat
                    // de ESP32 ca JSON invalid; astfel nu mai poate reactiva MANUAL la reconectare.
                    try {
                        val clearRetained = MqttMessage(ByteArray(0)).apply {
                            qos = 1
                            isRetained = true
                        }
                        client.publish(TOPIC_COMMAND, clearRetained)
                    } catch (_: Exception) { }
                    client.subscribe(arrayOf(TOPIC_SENSOR, TOPIC_STATE), intArrayOf(0, 1), null,
                        object : IMqttActionListener {
                            override fun onSuccess(token: IMqttToken?) {
                                handler.post { connection.value = "Conectată · datele senzorului se actualizează" }
                            }
                            override fun onFailure(token: IMqttToken?, exception: Throwable?) {
                                handler.post { connection.value = "Eroare abonare MQTT: ${exception?.message ?: "necunoscută"}" }
                            }
                        })
                }
                override fun connectionLost(cause: Throwable?) {
                    handler.post { connection.value = "Conexiune pierdută · reconectare..." }
                }
                override fun messageArrived(topic: String?, message: MqttMessage?) {
                    try {
                        val json = JSONObject(message?.toString() ?: return)
                        handler.post {
                            when (topic) {
                                TOPIC_SENSOR -> {
                                    if (localActive.value) return@post
                                    val t = json.optDouble("temperatura", Double.NaN)
                                    val h = json.optDouble("umiditate", Double.NaN)
                                    if (!t.isNaN()) temperature.value = t.toFloat()
                                    if (!h.isNaN()) humidity.value = h.toFloat()
                                }
                                TOPIC_STATE -> {
                                    if (localActive.value) return@post
                                    if (json.has("releu")) {
                                        val relayValue = json.opt("releu")
                                        relay.value = if (relayValue == true || relayValue.toString().equals("PORNIT", true)) "PORNIT" else "OPRIT"
                                    }
                                    if (json.has("mod")) deviceMode.value = json.optString("mod")
                                    if (!settingsDirty.value || settingsAwaitingAck.value) {
                                        val zi = json.optDouble("zi", Double.NaN)
                                        val noapte = json.optDouble("noapte", Double.NaN)
                                        val manual = json.optDouble("manual", Double.NaN)
                                        val hyst = json.optDouble("histerezis", Double.NaN)
                                        if (!zi.isNaN()) dayTemp.floatValue = zi.toFloat()
                                        if (!noapte.isNaN()) nightTemp.floatValue = noapte.toFloat()
                                        if (!manual.isNaN()) manualTemp.floatValue = manual.toFloat()
                                        if (!hyst.isNaN()) hysteresis.floatValue = hyst.toFloat().coerceIn(0.1f, 5f)
                                        if (json.has("mod")) mode.value = json.optString("mod", mode.value)
                                        persistSettings()
                                        if (settingsAwaitingAck.value) {
                                            settingsAwaitingAck.value = false
                                            settingsDirty.value = false
                                            connection.value = "Setările au fost confirmate de ESP32"
                                        }
                                    }
                                }
                            }
                        }
                    } catch (_: Exception) {
                        handler.post { connection.value = "Mesaj MQTT în format invalid" }
                    }
                }
                override fun deliveryComplete(token: IMqttDeliveryToken?) {}
            })
            val options = MqttConnectOptions().apply {
                userName = MQTT_USER
                setPassword(secret.toCharArray())
                isCleanSession = true
                isAutomaticReconnect = true
                connectionTimeout = 15
                keepAliveInterval = 30
            }
            client.connect(options, null, object : IMqttActionListener {
                override fun onSuccess(token: IMqttToken?) {
                    handler.post { connection.value = "Conectată · abonare la date..." }
                }
                override fun onFailure(token: IMqttToken?, exception: Throwable?) {
                    handler.post { connection.value = "Conectare eșuată: ${exception?.message ?: "verifică parola"}" }
                }
            })
        } catch (e: Exception) {
            connection.value = "Eroare: ${e.message ?: "conexiune imposibilă"}"
        }
    }

    LaunchedEffect(Unit) {
        SecurePasswordStore.load(context)?.let { connectMqtt(it) }
        val poll = object : Runnable {
            override fun run() {
                pollLocalController()
                handler.postDelayed(this, 2500)
            }
        }
        handler.post(poll)
    }
    DisposableEffect(Unit) {
        onDispose {
            try { clientState.value?.let { if (it.isConnected) it.disconnect(); it.close() } } catch (_: Exception) {}
        }
    }

    val scheme = darkColorScheme(primary = Color(0xFFFF9F43), secondary = Color(0xFF55C2A3),
        background = Color(0xFF101820), surface = Color(0xFF1B2732))
    MaterialTheme(colorScheme = scheme) {
        Surface(Modifier.fillMaxSize(), color = scheme.background) {
            Column(
                Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("TERMOSTAT", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Bold, letterSpacing = 3.sp)
                Text("by Misculae", color = Color(0xFFFF9F43), fontSize = 24.sp, fontWeight = FontWeight.Bold)

                Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(26.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF243746)), elevation = CardDefaults.cardElevation(defaultElevation = 5.dp)) {
                    Column(Modifier.fillMaxWidth().padding(22.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("TEMPERATURA CAMEREI", color = Color.LightGray, fontSize = 12.sp)
                        Text(temperature.value?.let { String.format("%.2f °C", it) } ?: "--.- °C",
                            color = Color.White, fontSize = 48.sp, fontWeight = FontWeight.Light)
                        Text("Umiditate: ${humidity.value?.let { String.format("%.1f %%", it) } ?: "-- %"}",
                            color = Color(0xFF55C2A3), fontSize = 15.sp)
                    }
                }

                Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("CONTROL ÎNCĂLZIRE", color = Color.LightGray, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Button(onClick = { mode.value = "auto"; settingsDirty.value = true; persistSettings(); publishSettings() },
                                modifier = Modifier.weight(1f), enabled = mode.value != "auto") { Text("AUTOMAT + PROGRAM") }
                            OutlinedButton(onClick = { mode.value = "manual"; settingsDirty.value = true; persistSettings(); publishSettings() },
                                modifier = Modifier.weight(1f), enabled = mode.value != "manual") { Text("MANUAL") }
                        }
                        if (mode.value == "auto") {
                            Text("Temperatura de rezervă – zi · 08:00–18:30")
                            TemperatureAdjust(dayTemp.floatValue, { dayTemp.floatValue = it; settingsDirty.value = true; persistSettings() }, 0.1f)
                            Text("Temperatura de rezervă – noapte · 18:30–08:00")
                            TemperatureAdjust(nightTemp.floatValue, { nightTemp.floatValue = it; settingsDirty.value = true; persistSettings() }, 0.1f)
                        } else {
                            Text("Temperatura manuală · activă indiferent de oră")
                            TemperatureAdjust(manualTemp.floatValue, { manualTemp.floatValue = it; settingsDirty.value = true; persistSettings() }, 0.1f)
                        }
                        Button(onClick = { publishSettings() }, modifier = Modifier.fillMaxWidth()) {
                            Text("TRIMITE SETĂRILE LA ESP32")
                        }
                        Text("HISTEREZIS · PORNIRE / OPRIRE", color = Color.LightGray, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        TemperatureAdjust(hysteresis.floatValue, { hysteresis.floatValue = (kotlin.math.round(it * 10f) / 10f).coerceIn(0.1f, 5f); settingsDirty.value = true; persistSettings() }, 0.1f, 0.1f, 5f)
                        Text("Bandă simetrică: pornește la țintă − ${String.format("%.1f", hysteresis.floatValue / 2f)} °C și oprește la țintă + ${String.format("%.1f", hysteresis.floatValue / 2f)} °C. Protecție senzor: 60 secunde.", color = Color.Gray, fontSize = 11.sp)
                    }
                }

                Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("PROGRAM SĂPTĂMÂNAL", color = Color.LightGray, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        Text("Se execută când modul AUTOMAT + PROGRAM este activ. ESP32 le respectă și fără telefon conectat; în afara intervalelor folosește temperaturile de rezervă zi/noapte.", color = Color.Gray, fontSize = 12.sp)
                        if (schedules.isEmpty()) {
                            Text("Nu ai adăugat niciun program.", color = Color.White)
                        }
                        schedules.forEach { program ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(program.name + if (program.enabled) "" else " · dezactivat", color = Color.White, fontWeight = FontWeight.SemiBold)
                                    Text("${program.start}–${program.end} · ${String.format("%.1f", program.temperature)} °C", color = Color(0xFF55C2A3), fontSize = 13.sp)
                                    Text(program.days.sorted().joinToString(" ") { listOf("", "Lu", "Ma", "Mi", "Jo", "Vi", "Sâ", "Du")[it] }, color = Color.Gray, fontSize = 11.sp)
                                }
                                TextButton(onClick = { editingProgram = program; showProgramEditor = true }) { Text("Editează") }
                                TextButton(onClick = {
                                    schedules.remove(program)
                                    prefs.edit().putString("weekly_programs", weeklyProgramsJson(schedules.toList()).toString()).apply()
                                    settingsDirty.value = true
                                    publishSettings()
                                }) { Text("Șterge", color = Color(0xFFFF9F43)) }
                            }
                            Divider(color = Color.DarkGray)
                        }
                        Button(onClick = { editingProgram = null; showProgramEditor = true }, modifier = Modifier.fillMaxWidth()) {
                            Text("＋ ADAUGĂ PROGRAM")
                        }
                        Button(onClick = { settingsDirty.value = true; publishSettings() }, modifier = Modifier.fillMaxWidth()) {
                            Text("SALVEAZĂ PROGRAMUL PE ESP32")
                        }
                    }
                }

                Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp)) {
                    Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text("STARE SISTEM", color = Color.LightGray, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        FlameIndicator(isOn = relay.value == "PORNIT")
                        Text("Releu: ${relay.value ?: "Așteptare ESP32"}", color = if (relay.value == "PORNIT") Color(0xFFFF9F43) else Color.White)
                        Text("Mod ESP32: ${deviceMode.value ?: mode.value.uppercase()}", color = Color.White)
                        Text(connection.value, color = if (localActive.value || clientState.value?.isConnected == true) Color(0xFF55C2A3) else Color(0xFFFFC56D), fontSize = 13.sp)
                        OutlinedButton(onClick = { showLogin.value = true }, modifier = Modifier.fillMaxWidth()) {
                            Text(if (clientState.value?.isConnected == true) "RECONectare MQTT" else "CONECTARE MQTT")
                        }
                    }
                }
                Text("SALUS rămâne independent · controlul centralei nu este încă activat", color = Color.Gray, fontSize = 10.sp)
            }
        }
    }

    if (showProgramEditor) {
        WeeklyProgramDialog(
            initial = editingProgram,
            onDismiss = { showProgramEditor = false },
            onSave = { saved ->
                val index = schedules.indexOfFirst { it.id == saved.id }
                if (index >= 0) schedules[index] = saved else schedules.add(saved)
                prefs.edit().putString("weekly_programs", weeklyProgramsJson(schedules.toList()).toString()).apply()
                settingsDirty.value = true
                showProgramEditor = false
                publishSettings()
            }
        )
    }

    if (showLogin.value) {
        AlertDialog(
            onDismissRequest = { showLogin.value = false },
            title = { Text("Conectare la senzor") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Parola EMQX este salvată criptat pe telefon după conectare.")
                    OutlinedTextField(value = password.value, onValueChange = { password.value = it },
                        label = { Text("Parolă EMQX") }, visualTransformation = PasswordVisualTransformation(), singleLine = true)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val entered = password.value
                    showLogin.value = false
                    password.value = ""
                    SecurePasswordStore.save(context, entered)
                    connectMqtt(entered)
                }) { Text("Conectare") }
            },
            dismissButton = { TextButton(onClick = { showLogin.value = false }) { Text("Anulează") } }
        )
    }
}

@Composable
private fun WeeklyProgramDialog(
    initial: WeeklyProgram?,
    onDismiss: () -> Unit,
    onSave: (WeeklyProgram) -> Unit
) {
    var name by remember(initial?.id) { mutableStateOf(initial?.name ?: "Program nou") }
    var start by remember(initial?.id) { mutableStateOf(initial?.start ?: "07:00") }
    var end by remember(initial?.id) { mutableStateOf(initial?.end ?: "09:00") }
    var temperature by remember(initial?.id) { mutableStateOf((initial?.temperature ?: 21f).toString()) }
    var days by remember(initial?.id) { mutableStateOf(initial?.days ?: setOf(1, 2, 3, 4, 5)) }
    var enabled by remember(initial?.id) { mutableStateOf(initial?.enabled ?: true) }
    var error by remember { mutableStateOf("") }
    val dayLabels = listOf("Lu" to 1, "Ma" to 2, "Mi" to 3, "Jo" to 4, "Vi" to 5, "Sâ" to 6, "Du" to 7)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "Program nou" else "Editează program") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("Nume program") }, singleLine = true)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = start, onValueChange = { start = it }, label = { Text("De la (HH:mm)") }, modifier = Modifier.weight(1f), singleLine = true)
                    OutlinedTextField(value = end, onValueChange = { end = it }, label = { Text("Până la") }, modifier = Modifier.weight(1f), singleLine = true)
                }
                OutlinedTextField(value = temperature, onValueChange = { temperature = it }, label = { Text("Temperatură °C") }, singleLine = true)
                Text("Zile active", fontWeight = FontWeight.SemiBold)
                Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    dayLabels.take(4).forEach { (label, day) ->
                        FilterChip(selected = day in days, onClick = { days = if (day in days) days - day else days + day }, label = { Text(label) })
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    dayLabels.drop(4).forEach { (label, day) ->
                        FilterChip(selected = day in days, onClick = { days = if (day in days) days - day else days + day }, label = { Text(label) })
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Program activ", modifier = Modifier.weight(1f))
                    Switch(checked = enabled, onCheckedChange = { enabled = it })
                }
                if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val temp = temperature.replace(',', '.').toFloatOrNull()
                val timePattern = Regex("^([01]\\d|2[0-3]):[0-5]\\d$")
                error = when {
                    !timePattern.matches(start) || !timePattern.matches(end) -> "Introdu ore în format HH:mm."
                    start == end -> "Ora de început și de sfârșit trebuie să fie diferite."
                    temp == null || temp !in 5f..30f -> "Temperatura trebuie să fie între 5 și 30 °C."
                    days.isEmpty() -> "Alege cel puțin o zi."
                    else -> ""
                }
                if (error.isEmpty()) onSave(WeeklyProgram(
                    id = initial?.id ?: UUID.randomUUID().toString(),
                    name = name.ifBlank { "Program nou" },
                    start = start,
                    end = end,
                    temperature = temp!!,
                    days = days,
                    enabled = enabled
                ))
            }) { Text("Salvează") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Anulează") } }
    )
}

@Composable
private fun FlameIndicator(isOn: Boolean) {
    val transition = rememberInfiniteTransition(label = "flame")
    val pulse = if (isOn) {
        transition.animateFloat(
            initialValue = 0.88f,
            targetValue = 1.12f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 650),
                repeatMode = RepeatMode.Reverse
            ),
            label = "flamePulse"
        ).value
    } else 1f

    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center
    ) {
        Text(
            text = if (isOn) "🔥" else "♨️",
            modifier = Modifier.scale(pulse),
            fontSize = 38.sp
        )
        Spacer(Modifier.width(10.dp))
        Text(
            text = if (isOn) "CENTRALA FUNCȚIONEAZĂ" else "ÎNCĂLZIRE OPRITĂ",
            color = if (isOn) Color(0xFFFF9F43) else Color.LightGray,
            fontWeight = FontWeight.Bold,
            fontSize = 14.sp
        )
    }
}

@Composable
private fun TemperatureAdjust(
    value: Float,
    onValueChange: (Float) -> Unit,
    step: Float = 0.5f,
    minimum: Float = 5f,
    maximum: Float = 30f
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center) {
        OutlinedButton(onClick = { onValueChange((value - step).coerceAtLeast(minimum)) }) { Text("−") }
        Text(String.format("  %.1f °C  ", value), color = Color.White, fontSize = 23.sp, fontWeight = FontWeight.Bold)
        OutlinedButton(onClick = { onValueChange((value + step).coerceAtMost(maximum)) }) { Text("+") }
    }
}

private object SecurePasswordStore {
    private const val PREFS = "secure_mqtt_credentials"
    private const val PASSWORD_KEY = "mqtt_password"
    private const val KEY_ALIAS = "termostat_mqtt_aes_key"

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (keyStore.getKey(KEY_ALIAS, null) as? SecretKey)?.let { return it }
        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(KeyGenParameterSpec.Builder(KEY_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setRandomizedEncryptionRequired(true).build())
        return generator.generateKey()
    }

    fun save(context: Context, password: String) {
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            val encrypted = cipher.doFinal(password.toByteArray(Charsets.UTF_8))
            val encoded = Base64.encodeToString(cipher.iv + encrypted, Base64.NO_WRAP)
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(PASSWORD_KEY, encoded).apply()
        } catch (_: Exception) { }
    }

    fun load(context: Context): String? {
        return try {
            val encoded = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(PASSWORD_KEY, null) ?: return null
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            if (combined.size <= 12) return null
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, combined.copyOfRange(0, 12)))
            String(cipher.doFinal(combined.copyOfRange(12, combined.size)), Charsets.UTF_8)
        } catch (_: Exception) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(PASSWORD_KEY).apply()
            null
        }
    }
}

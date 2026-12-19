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



private data class HeatingProgram(
    val id: Int,
    val days: Int,
    val start: String,
    val end: String,
    val temp: Float,
    val enabled: Boolean
)

private val WEEK_DAYS = listOf("Lu", "Ma", "Mi", "Jo", "Vi", "Sa", "Du")

private fun parsePrograms(array: JSONArray?): List<HeatingProgram> {
    if (array == null) return emptyList()
    val result = mutableListOf<HeatingProgram>()
    for (i in 0 until array.length()) {
        val item = array.optJSONObject(i) ?: continue
        result += HeatingProgram(
            id = item.optInt("id", i + 1),
            days = item.optInt("days", 127),
            start = item.optString("start", "08:00"),
            end = item.optString("end", "18:30"),
            temp = item.optDouble("temp", 22.0).toFloat(),
            enabled = item.optBoolean("enabled", true)
        )
    }
    return result
}

private fun programsJson(programs: List<HeatingProgram>): JSONArray =
    JSONArray().apply {
        programs.forEach { p ->
            put(JSONObject().apply {
                put("id", p.id)
                put("days", p.days)
                put("start", p.start)
                put("end", p.end)
                put("temp", p.temp.toDouble())
                put("enabled", p.enabled)
            })
        }
    }

private fun settingsMatch(state: JSONObject, expected: JSONObject): Boolean {
    val keys = listOf("mod", "zi", "noapte", "manual", "oraZi", "oraNoapte")
    for (key in keys) {
        if (!expected.has(key) || !state.has(key)) return false
        if (key == "mod" || key == "oraZi" || key == "oraNoapte") {
            if (state.optString(key) != expected.optString(key)) return false
        } else {
            if (kotlin.math.abs(state.optDouble(key, Double.NaN) - expected.optDouble(key, Double.NaN)) > 0.02) return false
        }
    }
    val expectedPrograms = expected.optJSONArray("programe") ?: JSONArray()
    val actualPrograms = state.optJSONArray("programe") ?: return false
    if (expectedPrograms.length() != actualPrograms.length()) return false
    for (i in 0 until expectedPrograms.length()) {
        val a = expectedPrograms.optJSONObject(i) ?: return false
        val b = actualPrograms.optJSONObject(i) ?: return false
        if (a.optInt("id") != b.optInt("id") ||
            a.optInt("days") != b.optInt("days") ||
            a.optString("start") != b.optString("start") ||
            a.optString("end") != b.optString("end") ||
            a.optBoolean("enabled") != b.optBoolean("enabled") ||
            kotlin.math.abs(a.optDouble("temp") - b.optDouble("temp")) > 0.02) return false
    }
    return true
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
    val dayStartTime = remember { mutableStateOf(prefs.getString("oraZi", "08:00") ?: "08:00") }
    val nightStartTime = remember { mutableStateOf(prefs.getString("oraNoapte", "18:30") ?: "18:30") }
    val programs = remember { mutableStateListOf<HeatingProgram>().apply {
        addAll(parsePrograms(runCatching { JSONArray(prefs.getString("programs", "[]") ?: "[]") }.getOrNull()))
    } }
    val showProgramEditor = remember { mutableStateOf(false) }
    val editingProgram = remember { mutableStateOf<HeatingProgram?>(null) }
    val pendingSettings = remember { mutableStateOf<String?>(null) }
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
            .putString("oraZi", dayStartTime.value)
            .putString("oraNoapte", nightStartTime.value)
            .putString("programs", programsJson(programs).toString()).apply()
    }

    fun settingsPayload(): String = JSONObject().apply {
        put("mod", mode.value)
        put("zi", dayTemp.floatValue.toDouble())
        put("noapte", nightTemp.floatValue.toDouble())
        put("manual", manualTemp.floatValue.toDouble())
        put("oraZi", dayStartTime.value)
        put("oraNoapte", nightStartTime.value)
        put("programe", programsJson(programs))
    }.toString()

    fun syncSettingsFromState(json: JSONObject) {
        val zi = json.optDouble("zi", Double.NaN)
        val noapte = json.optDouble("noapte", Double.NaN)
        val manual = json.optDouble("manual", Double.NaN)
        if (!zi.isNaN()) dayTemp.floatValue = zi.toFloat()
        if (!noapte.isNaN()) nightTemp.floatValue = noapte.toFloat()
        if (!manual.isNaN()) manualTemp.floatValue = manual.toFloat()
        if (json.has("oraZi")) dayStartTime.value = json.optString("oraZi")
        if (json.has("oraNoapte")) nightStartTime.value = json.optString("oraNoapte")
        if (json.has("programe")) {
            programs.clear()
            programs.addAll(parsePrograms(json.optJSONArray("programe")))
        }
        if (json.has("mod")) mode.value = json.optString("mod", mode.value)
        persistSettings()
    }

    fun publishSettings() {
        persistSettings()
        val payload = settingsPayload()
        pendingSettings.value = payload
        settingsDirty.value = true
        settingsAwaitingAck.value = true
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
                    val responseText = if (code in 200..299) conn.inputStream.bufferedReader().use { it.readText() } else ""
                    conn.disconnect()
                    handler.post {
                        val expected = runCatching { JSONObject(payload) }.getOrNull()
                        val actual = runCatching { JSONObject(responseText) }.getOrNull()
                        val confirmed = code in 200..299 && expected != null && actual != null && settingsMatch(actual, expected)
                        if (confirmed) {
                            syncSettingsFromState(actual!!)
                            settingsDirty.value = false
                            settingsAwaitingAck.value = false
                            pendingSettings.value = null
                        }
                        connection.value = when {
                            code !in 200..299 -> "Eroare HTTP: $code"
                            confirmed -> "Setările au fost salvate și confirmate de ESP32"
                            else -> "Comandă trimisă · aștept confirmarea ESP32"
                        }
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
                isRetained = true
            }
            client.publish(TOPIC_COMMAND, message)
            connection.value = "Comandă trimisă prin MQTT · aștept confirmarea"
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
                    if (settingsAwaitingAck.value) {
                        val expected = runCatching { pendingSettings.value?.let { JSONObject(it) } }.getOrNull()
                        if (expected != null && settingsMatch(json, expected)) {
                            syncSettingsFromState(json)
                            settingsDirty.value = false
                            settingsAwaitingAck.value = false
                            pendingSettings.value = null
                            connection.value = "Setările au fost confirmate de ESP32"
                        }
                    } else if (!settingsDirty.value) {
                        syncSettingsFromState(json)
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
                                    if (settingsAwaitingAck.value) {
                                        val expected = runCatching { pendingSettings.value?.let { JSONObject(it) } }.getOrNull()
                                        if (expected != null && settingsMatch(json, expected)) {
                                            syncSettingsFromState(json)
                                            settingsAwaitingAck.value = false
                                            settingsDirty.value = false
                                            pendingSettings.value = null
                                            connection.value = "Setările au fost confirmate de ESP32"
                                        }
                                    } else if (!settingsDirty.value) {
                                        syncSettingsFromState(json)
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

                Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(22.dp)) {
                    Column(Modifier.fillMaxWidth().padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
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
                                modifier = Modifier.weight(1f), enabled = mode.value != "auto") { Text("AUTOMAT") }
                            OutlinedButton(onClick = { mode.value = "manual"; settingsDirty.value = true; persistSettings(); publishSettings() },
                                modifier = Modifier.weight(1f), enabled = mode.value != "manual") { Text("MANUAL") }
                        }
                        if (mode.value == "auto") {
                            Text("Temperatura de zi (fallback)")
                            TemperatureAdjust(dayTemp.floatValue, { dayTemp.floatValue = it; settingsDirty.value = true; persistSettings() })
                            Text("Temperatura de noapte (fallback)")
                            TemperatureAdjust(nightTemp.floatValue, { nightTemp.floatValue = it; settingsDirty.value = true; persistSettings() })
                            Text("Orele programului simplu")
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                OutlinedTextField(value = dayStartTime.value, onValueChange = { dayStartTime.value = it; settingsDirty.value = true; persistSettings() },
                                    label = { Text("Început zi") }, singleLine = true, modifier = Modifier.weight(1f))
                                OutlinedTextField(value = nightStartTime.value, onValueChange = { nightStartTime.value = it; settingsDirty.value = true; persistSettings() },
                                    label = { Text("Început noapte") }, singleLine = true, modifier = Modifier.weight(1f))
                            }
                            Text("PROGRAME PERSONALIZATE", color = Color.LightGray, fontWeight = FontWeight.Bold, fontSize = 12.sp)
                            if (programs.isEmpty()) {
                                Text("Nu ai adăugat programe. Se folosește programul simplu zi/noapte.", color = Color.Gray, fontSize = 12.sp)
                            }
                            programs.forEach { program ->
                                Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp)) {
                                    Column(Modifier.fillMaxWidth().padding(10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Text("${program.start}–${program.end} · ${program.temp} °C",
                                                modifier = Modifier.weight(1f), color = Color.White, fontWeight = FontWeight.SemiBold)
                                            Text(if (program.enabled) "ACTIV" else "OPRIT",
                                                color = if (program.enabled) Color(0xFF55C2A3) else Color.Gray, fontSize = 10.sp)
                                        }
                                        Text(WEEK_DAYS.filterIndexed { index, _ -> (program.days and (1 shl index)) != 0 }.joinToString("  "),
                                            color = Color.LightGray, fontSize = 12.sp)
                                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                            TextButton(onClick = { editingProgram.value = program; showProgramEditor.value = true }) { Text("Editează") }
                                            TextButton(onClick = {
                                                programs.remove(program)
                                                settingsDirty.value = true
                                                persistSettings()
                                            }) { Text("Șterge", color = Color(0xFFFF8A80)) }
                                            TextButton(onClick = {
                                                val index = programs.indexOf(program)
                                                if (index >= 0) programs[index] = program.copy(enabled = !program.enabled)
                                                settingsDirty.value = true
                                                persistSettings()
                                            }) { Text(if (program.enabled) "Dezactivează" else "Activează") }
                                        }
                                    }
                                }
                            }
                            OutlinedButton(onClick = { editingProgram.value = null; showProgramEditor.value = true },
                                modifier = Modifier.fillMaxWidth(), enabled = programs.size < 8) {
                                Text("＋ ADAUGĂ PROGRAM (${programs.size}/8)")
                            }
                        } else {
                            Text("Temperatura manuală · activă indiferent de oră")
                            TemperatureAdjust(manualTemp.floatValue, { manualTemp.floatValue = it; settingsDirty.value = true; persistSettings() })
                        }
                        Button(onClick = { publishSettings() }, modifier = Modifier.fillMaxWidth()) {
                            Text("TRIMITE SETĂRILE LA ESP32")
                        }
                        Text("Histerezis: 0,5 °C · protecție senzor: 60 secunde", color = Color.Gray, fontSize = 11.sp)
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
                Text("SALUS rămâne independent · control centrală prin ESP32 #2", color = Color.Gray, fontSize = 10.sp)
            }
        }
    }


    if (showProgramEditor.value) {
        ProgramEditorDialog(
            initial = editingProgram.value,
            nextId = (programs.maxOfOrNull { it.id } ?: 0) + 1,
            onDismiss = { showProgramEditor.value = false },
            onSave = { updated ->
                val index = programs.indexOfFirst { it.id == updated.id }
                if (index >= 0) programs[index] = updated else programs.add(updated)
                settingsDirty.value = true
                persistSettings()
                showProgramEditor.value = false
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
private fun ProgramEditorDialog(
    initial: HeatingProgram?,
    nextId: Int,
    onDismiss: () -> Unit,
    onSave: (HeatingProgram) -> Unit
) {
    val start = remember(initial) { mutableStateOf(initial?.start ?: "08:00") }
    val end = remember(initial) { mutableStateOf(initial?.end ?: "18:00") }
    val temp = remember(initial) { mutableStateOf((initial?.temp ?: 22f).toString()) }
    val days = remember(initial) { mutableIntStateOf(initial?.days ?: 127) }
    val enabled = remember(initial) { mutableStateOf(initial?.enabled ?: true) }
    val invalid = remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "Adaugă program" else "Editează program") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = start.value, onValueChange = { start.value = it },
                        label = { Text("De la (HH:MM)") }, singleLine = true, modifier = Modifier.weight(1f))
                    OutlinedTextField(value = end.value, onValueChange = { end.value = it },
                        label = { Text("Până la") }, singleLine = true, modifier = Modifier.weight(1f))
                }
                OutlinedTextField(value = temp.value, onValueChange = { temp.value = it.replace(',', '.') },
                    label = { Text("Temperatură °C") }, singleLine = true)
                Text("Zile active")
                Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    WEEK_DAYS.take(4).forEachIndexed { index, label ->
                        FilterChip(selected = (days.intValue and (1 shl index)) != 0,
                            onClick = { days.intValue = days.intValue xor (1 shl index) },
                            label = { Text(label) })
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                    WEEK_DAYS.drop(4).forEachIndexed { index, label ->
                        val bit = 1 shl (index + 4)
                        FilterChip(selected = (days.intValue and bit) != 0,
                            onClick = { days.intValue = days.intValue xor bit },
                            label = { Text(label) })
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = enabled.value, onCheckedChange = { enabled.value = it })
                    Text("Program activ")
                }
                if (invalid.value) Text("Verifică orele (HH:MM), zilele și temperatura (5–30 °C).",
                    color = MaterialTheme.colorScheme.error, fontSize = 12.sp)
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val parsedTemp = temp.value.toFloatOrNull()
                val timeRegex = Regex("^([01][0-9]|2[0-3]):[0-5][0-9]$")
                val valid = timeRegex.matches(start.value) && timeRegex.matches(end.value) &&
                    start.value != end.value && days.intValue != 0 &&
                    parsedTemp != null && parsedTemp in 5f..30f
                if (valid) onSave(HeatingProgram(initial?.id ?: nextId, days.intValue,
                    start.value, end.value, parsedTemp!!, enabled.value))
                else invalid.value = true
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
private fun TemperatureAdjust(value: Float, onValueChange: (Float) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center) {
        OutlinedButton(onClick = { onValueChange((value - 0.5f).coerceAtLeast(5f)) }) { Text("−") }
        Text(String.format("  %.1f °C  ", value), color = Color.White, fontSize = 23.sp, fontWeight = FontWeight.Bold)
        OutlinedButton(onClick = { onValueChange((value + 0.5f).coerceAtMost(30f)) }) { Text("+") }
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

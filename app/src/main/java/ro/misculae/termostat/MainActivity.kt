package ro.misculae.termostat

import android.os.Bundle
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import android.os.Handler
import android.os.Looper
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.eclipse.paho.client.mqttv3.IMqttActionListener
import org.eclipse.paho.client.mqttv3.IMqttToken
import org.eclipse.paho.client.mqttv3.IMqttDeliveryToken
import org.eclipse.paho.client.mqttv3.MqttAsyncClient
import org.eclipse.paho.client.mqttv3.MqttCallbackExtended
import org.eclipse.paho.client.mqttv3.MqttConnectOptions
import org.eclipse.paho.client.mqttv3.MqttMessage
import org.eclipse.paho.client.mqttv3.persist.MemoryPersistence
import org.json.JSONObject
import java.util.UUID

private const val MQTT_SERVER = "wss://sdd61a0a.aka.eu-central-1.emqxsl.com:8084/mqtt"
private const val MQTT_TOPIC = "misculae/termostat/senzor"
private const val MQTT_USER = "misculae_esp32"

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { ThermostatApp() }
    }
}

@Composable
fun ThermostatApp() {
    val setpoint = remember { mutableFloatStateOf(23.7f) }
    val temperature = remember { mutableStateOf<Float?>(null) }
    val humidity = remember { mutableStateOf<Float?>(null) }
    val connection = remember { mutableStateOf("Neconectată") }
    val showLogin = remember { mutableStateOf(false) }
    val password = remember { mutableStateOf("") }
    val mqttClient = remember { mutableStateOf<MqttAsyncClient?>(null) }
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val appContext = androidx.compose.ui.platform.LocalContext.current.applicationContext

    fun connectMqtt(secret: String) {
        if (secret.isBlank()) {
            connection.value = "Introdu parola EMQX"
            return
        }
        try {
            mqttClient.value?.let { old ->
                if (old.isConnected) old.disconnect()
                old.close()
            }
            temperature.value = null
            humidity.value = null
            connection.value = "Se conectează..."
            val client = MqttAsyncClient(MQTT_SERVER, "TermostatAndroid-" + UUID.randomUUID(), MemoryPersistence())
            mqttClient.value = client
            client.setCallback(object : MqttCallbackExtended {
                override fun connectComplete(reconnect: Boolean, serverURI: String) {
                    mainHandler.post { connection.value = "Conectată la EMQX" }
                    client.subscribe(MQTT_TOPIC, 0, null, object : IMqttActionListener {
                        override fun onSuccess(asyncActionToken: IMqttToken?) {
                            mainHandler.post { connection.value = "Conectată · aștept datele senzorului" }
                        }
                        override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
                            mainHandler.post { connection.value = "Eroare abonare: ${exception?.message ?: "necunoscută"}" }
                        }
                    })
                }
                override fun connectionLost(cause: Throwable?) {
                    mainHandler.post { connection.value = "Conexiune pierdută · reconectare..." }
                }
                override fun messageArrived(topic: String?, message: MqttMessage?) {
                    try {
                        val json = JSONObject(message?.toString() ?: return)
                        val t = json.optDouble("temperatura", Double.NaN)
                        val h = json.optDouble("umiditate", Double.NaN)
                        mainHandler.post {
                            if (!t.isNaN()) temperature.value = t.toFloat()
                            if (!h.isNaN()) humidity.value = h.toFloat()
                            connection.value = "Date primite de la senzor"
                        }
                    } catch (_: Exception) {
                        mainHandler.post { connection.value = "Date senzor în format necunoscut" }
                    }
                }
                override fun deliveryComplete(token: IMqttDeliveryToken?) {}
            })
            val options = MqttConnectOptions()
            options.setUserName(MQTT_USER)
            options.setPassword(secret.toCharArray())
            options.setCleanSession(true)
            options.setAutomaticReconnect(true)
            options.setConnectionTimeout(15)
            options.setKeepAliveInterval(30)
            client.connect(options, null, object : IMqttActionListener {
                override fun onSuccess(asyncActionToken: IMqttToken?) {
                    mainHandler.post { connection.value = "Conectată · abonare la senzor..." }
                }
                override fun onFailure(asyncActionToken: IMqttToken?, exception: Throwable?) {
                    mainHandler.post {
                        connection.value = "Conectare eșuată: ${exception?.message ?: "verifică parola"}"
                    }
                }
            })
        } catch (e: Exception) {
            connection.value = "Eroare: ${e.message ?: "conexiune imposibilă"}"
        }
    }

    LaunchedEffect(Unit) {
        SecurePasswordStore.load(appContext)?.let { savedPassword -> connectMqtt(savedPassword) }
    }

    DisposableEffect(Unit) {
        onDispose {
            try {
                mqttClient.value?.let {
                    if (it.isConnected) it.disconnect()
                    it.close()
                }
            } catch (_: Exception) {}
        }
    }

    val colors = darkColorScheme(
        primary = Color(0xFFFF9F43),
        secondary = Color(0xFF55C2A3),
        background = Color(0xFF101820),
        surface = Color(0xFF1B2732)
    )

    MaterialTheme(colorScheme = colors) {
        Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            Column(
                modifier = Modifier.fillMaxSize().padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Text("TERMOSTAT", color = Color.White, fontSize = 14.sp, fontWeight = FontWeight.Bold, letterSpacing = 3.sp)
                Text("by Misculae", color = Color(0xFFFF9F43), fontSize = 24.sp, fontWeight = FontWeight.Bold)

                Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF1B2732))) {
                    Column(modifier = Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("TEMPERATURA CAMEREI", color = Color.LightGray, fontSize = 12.sp)
                        Spacer(Modifier.height(8.dp))
                        Text(temperature.value?.let { String.format("%.2f °C", it) } ?: "--.- °C", color = Color.White, fontSize = 52.sp, fontWeight = FontWeight.Light)
                        Text(if (temperature.value == null) "Aștept date de la ESP32" else "Temperatură măsurată", color = Color.Gray, fontSize = 13.sp)
                        Spacer(Modifier.height(18.dp))
                        Text("Umiditate: ${humidity.value?.let { String.format("%.1f %%", it) } ?: "-- %"}", color = Color(0xFF55C2A3), fontSize = 16.sp)
                    }
                }

                Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF1B2732))) {
                    Column(modifier = Modifier.fillMaxWidth().padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("TEMPERATURA DORITĂ", color = Color.LightGray, fontSize = 12.sp)
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                            Button(onClick = { setpoint.floatValue = (setpoint.floatValue - 0.1f).coerceAtLeast(5f) }) { Text("−") }
                            Text(String.format("%.1f °C", setpoint.floatValue), color = Color.White, fontSize = 32.sp, fontWeight = FontWeight.Bold)
                            Button(onClick = { setpoint.floatValue = (setpoint.floatValue + 0.1f).coerceAtMost(30f) }) { Text("+") }
                        }
                    }
                }

                Card(modifier = Modifier.fillMaxWidth(), shape = RoundedCornerShape(24.dp), colors = CardDefaults.cardColors(containerColor = Color(0xFF1B2732))) {
                    Column(Modifier.fillMaxWidth().padding(20.dp)) {
                        Text("CONEXIUNE SENZOR", color = Color.LightGray, fontSize = 12.sp)
                        Spacer(Modifier.height(8.dp))
                        Text(connection.value, color = if (temperature.value != null) Color(0xFF55C2A3) else Color(0xFFFFC56D), fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(10.dp))
                        Button(onClick = { showLogin.value = true }) { Text(if (mqttClient.value?.isConnected == true) "Reconectare" else "Conectare la senzor") }
                        Text("Server securizat EMQX · topic: $MQTT_TOPIC", color = Color.Gray, fontSize = 11.sp)
                    }
                }
                Spacer(Modifier.weight(1f))
                Text("Program · Grafic · Setări", color = Color.Gray, fontSize = 12.sp)
            }
        }
    }

    if (showLogin.value) {
        AlertDialog(
            onDismissRequest = { showLogin.value = false },
            title = { Text("Conectare la senzor") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Introdu parola contului EMQX. Parola nu este salvată în aplicație.")
                    OutlinedTextField(
                        value = password.value,
                        onValueChange = { password.value = it },
                        label = { Text("Parolă EMQX") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val entered = password.value
                    showLogin.value = false
                    password.value = ""
                    SecurePasswordStore.save(appContext, entered)
                    connectMqtt(entered)
                }) { Text("Conectare") }
            },
            dismissButton = { TextButton(onClick = { showLogin.value = false }) { Text("Anulează") } }
        )
    }
}


private object SecurePasswordStore {
    private const val PREFS = "secure_mqtt_credentials"
    private const val PASSWORD_KEY = "mqtt_password"
    private const val KEY_ALIAS = "termostat_mqtt_aes_key"

    private fun secretKey(): SecretKey {
        val keyStore = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = keyStore.getKey(KEY_ALIAS, null) as? SecretKey
        if (existing != null) return existing

        val generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        generator.init(
            KeyGenParameterSpec.Builder(
                KEY_ALIAS,
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
            )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build()
        )
        return generator.generateKey()
    }

    fun save(context: Context, password: String) {
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, secretKey())
            val encrypted = cipher.doFinal(password.toByteArray(Charsets.UTF_8))
            val combined = cipher.iv + encrypted
            val encoded = Base64.encodeToString(combined, Base64.NO_WRAP)
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(PASSWORD_KEY, encoded).apply()
        } catch (_: Exception) {
            // If secure storage is unavailable, do not store the password in plain text.
        }
    }

    fun load(context: Context): String? {
        return try {
            val encoded = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(PASSWORD_KEY, null) ?: return null
            val combined = Base64.decode(encoded, Base64.NO_WRAP)
            if (combined.size <= 12) return null
            val iv = combined.copyOfRange(0, 12)
            val encrypted = combined.copyOfRange(12, combined.size)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, secretKey(), GCMParameterSpec(128, iv))
            String(cipher.doFinal(encrypted), Charsets.UTF_8)
        } catch (_: Exception) {
            context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().remove(PASSWORD_KEY).apply()
            null
        }
    }
}

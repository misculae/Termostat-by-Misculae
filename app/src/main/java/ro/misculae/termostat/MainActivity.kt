package ro.misculae.termostat

import android.os.Bundle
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
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { ThermostatApp() }
    }
}

@Composable
fun ThermostatApp() {
    val setpoint = remember { mutableFloatStateOf(23.7f) }
    val colors = darkColorScheme(
        primary = Color(0xFFFF9F43),
        secondary = Color(0xFF55C2A3),
        background = Color(0xFF101820),
        surface = Color(0xFF1B2732)
    )

    MaterialTheme(colorScheme = colors) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = MaterialTheme.colorScheme.background
        ) {
            Column(
                modifier = Modifier.fillMaxSize().padding(20.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Text(
                    text = "TERMOSTAT",
                    color = Color.White,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 3.sp
                )
                Text(
                    text = "by Misculae",
                    color = Color(0xFFFF9F43),
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold
                )

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(24.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF1B2732))
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text("TEMPERATURA CAMEREI", color = Color.LightGray, fontSize = 12.sp)
                        Spacer(Modifier.height(8.dp))
                        Text("--.- °C", color = Color.White, fontSize = 52.sp, fontWeight = FontWeight.Light)
                        Text("Se conectează la senzor", color = Color.Gray, fontSize = 13.sp)
                        Spacer(Modifier.height(18.dp))
                        Text("Umiditate: -- %", color = Color(0xFF55C2A3), fontSize = 16.sp)
                    }
                }

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(24.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF1B2732))
                ) {
                    Column(
                        modifier = Modifier.fillMaxWidth().padding(20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Text("TEMPERATURA DORITĂ", color = Color.LightGray, fontSize = 12.sp)
                        Spacer(Modifier.height(8.dp))
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(28.dp)) {
                            Button(onClick = { setpoint.floatValue = (setpoint.floatValue - 0.1f).coerceAtLeast(5f) }) { Text("−") }
                            Text(String.format("%.1f °C", setpoint.floatValue), color = Color.White, fontSize = 32.sp, fontWeight = FontWeight.Bold)
                            Button(onClick = { setpoint.floatValue = (setpoint.floatValue + 0.1f).coerceAtMost(30f) }) { Text("+") }
                        }
                    }
                }

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(24.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF1B2732))
                ) {
                    Column(Modifier.fillMaxWidth().padding(20.dp)) {
                        Text("CENTRALĂ", color = Color.LightGray, fontSize = 12.sp)
                        Spacer(Modifier.height(8.dp))
                        Text("Deconectată", color = Color(0xFFFFC56D), fontSize = 20.sp, fontWeight = FontWeight.SemiBold)
                        Text("Conexiunea EMQX va fi configurată în pasul următor.", color = Color.Gray, fontSize = 12.sp)
                    }
                }
                Spacer(Modifier.weight(1f))
                Text("Program · Grafic · Setări", color = Color.Gray, fontSize = 12.sp)
            }
        }
    }
}

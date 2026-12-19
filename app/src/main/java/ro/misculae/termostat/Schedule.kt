package ro.misculae.termostat

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

data class HeatingSchedule(
    val days: Int = 127,
    val start: String = "08:00",
    val end: String = "18:00",
    val temp: Float = 21f,
    val enabled: Boolean = true
)

private val dayLabels = listOf("Lu", "Ma", "Mi", "Jo", "Vi", "Sâ", "Du")

@Composable
fun ScheduleManager(schedules: List<HeatingSchedule>, onChange: (List<HeatingSchedule>) -> Unit) {
    var editing by remember { mutableStateOf<HeatingSchedule?>(null) }
    var isAdding by remember { mutableStateOf(false) }
    var start by remember { mutableStateOf("08:00") }
    var end by remember { mutableStateOf("18:00") }
    var temp by remember { mutableStateOf("21.0") }
    var days by remember { mutableIntStateOf(127) }
    var enabled by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf("") }

    fun openEditor(item: HeatingSchedule?) {
        editing = item
        isAdding = item == null
        start = item?.start ?: "08:00"
        end = item?.end ?: "18:00"
        temp = item?.temp?.toString() ?: "21.0"
        days = item?.days ?: 127
        enabled = item?.enabled ?: true
        error = ""
    }

    Card(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("PROGRAME ORARE", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                TextButton(onClick = { openEditor(null) }, enabled = schedules.size < 8) { Text("＋ ADAUGĂ") }
            }
            if (schedules.isEmpty()) {
                Text("Nu ai programe personalizate. Se folosesc temperaturile de zi/noapte.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            schedules.forEachIndexed { index, item ->
                Card(colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    Column(Modifier.fillMaxWidth().padding(10.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("${item.start}–${item.end} · ${item.temp} °C", modifier = Modifier.weight(1f))
                            Switch(checked = item.enabled, onCheckedChange = { v ->
                                onChange(schedules.toMutableList().also { it[index] = item.copy(enabled = v) })
                            })
                        }
                        Text(dayLabels.filterIndexed { i, _ -> item.days and (1 shl i) != 0 }.joinToString("  "), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
                            TextButton(onClick = { openEditor(item) }) { Text("Modifică") }
                            TextButton(onClick = { onChange(schedules.toMutableList().also { it.removeAt(index) }) }) { Text("Șterge") }
                        }
                    }
                }
            }
            Text("Maximum 8 programe. Dacă se suprapun, are prioritate primul din listă.", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }

    if (isAdding || editing != null) {
        AlertDialog(
            onDismissRequest = { isAdding = false; editing = null },
            title = { Text(if (isAdding) "Program nou" else "Modifică programul") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(value = start, onValueChange = { start = it }, label = { Text("Început (HH:MM)") }, singleLine = true)
                    OutlinedTextField(value = end, onValueChange = { end = it }, label = { Text("Sfârșit (HH:MM)") }, singleLine = true)
                    OutlinedTextField(value = temp, onValueChange = { temp = it }, label = { Text("Temperatură °C") }, singleLine = true)
                    Text("Zile active")
                    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        dayLabels.forEachIndexed { i, label ->
                            FilterChip(selected = days and (1 shl i) != 0,
                                onClick = { days = days xor (1 shl i) }, label = { Text(label) })
                        }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Activ", modifier = Modifier.weight(1f))
                        Switch(checked = enabled, onCheckedChange = { enabled = it })
                    }
                    if (error.isNotBlank()) Text(error, color = MaterialTheme.colorScheme.error)
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val value = temp.replace(',', '.').toFloatOrNull()
                    if (!start.matches(Regex("[0-2][0-9]:[0-5][0-9]")) ||
                        (start.substring(0, 2).toIntOrNull() ?: -1) !in 0..23 ||
                        !end.matches(Regex("[0-2][0-9]:[0-5][0-9]")) ||
                        (end.substring(0, 2).toIntOrNull() ?: -1) !in 0..23 ||
                        value == null || value !in 5f..30f || days == 0) {
                        error = "Verifică orele, temperatura (5–30 °C) și zilele."
                    } else {
                        val item = HeatingSchedule(days, start, end, value, enabled)
                        val updated = schedules.toMutableList()
                        if (isAdding) updated.add(item)
                        else {
                            val index = schedules.indexOf(editing)
                            if (index >= 0) updated[index] = item
                        }
                        onChange(updated)
                        isAdding = false
                        editing = null
                    }
                }) { Text("Salvează") }
            },
            dismissButton = { TextButton(onClick = { isAdding = false; editing = null }) { Text("Anulează") } }
        )
    }
}

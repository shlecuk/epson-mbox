package ua.anvilbrain.epsonmbox

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(colorScheme = lightColorScheme(primary = Color(0xFF1565C0))) {
                Surface(Modifier.fillMaxSize()) { Screen() }
            }
        }
    }
}

private val BoxColors = mapOf(0 to Color(0xFF2E7D32), 1 to Color(0xFFEF6C00), 2 to Color(0xFFC62828))

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun Screen() {
    val ctx = LocalContext.current
    val prefs = remember { ctx.getSharedPreferences("mbox", Context.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()

    var ip by remember { mutableStateOf(prefs.getString("ip", "") ?: "") }
    var found by remember { mutableStateOf(listOf<Pair<String, String>>()) }
    var menuOpen by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<EpsonSnmp.Status?>(null) }
    var confirm by remember { mutableStateOf(false) }
    val log = remember { mutableStateListOf<String>() }

    fun run(label: String, block: suspend () -> Unit) {
        busy = label
        scope.launch {
            try { block() } catch (e: Exception) { log.add("Помилка: ${e.message}") }
            busy = null
        }
    }

    fun check() = run("Читаю стан…") {
        val target = ip.trim()
        prefs.edit().putString("ip", target).apply()
        status = withContext(Dispatchers.IO) { EpsonSnmp.status(target) }
        log.add("Підключено до $target")
    }

    fun discover() = run("Шукаю принтери…") {
        val wifi = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val lock = wifi.createMulticastLock("mbox").apply { acquire() }
        try {
            found = withContext(Dispatchers.IO) { EpsonSnmp.discover() }
        } finally { lock.release() }
        if (found.isEmpty()) log.add("Нічого не знайдено. Телефон і принтер мають бути в одній Wi-Fi мережі.")
        else { ip = found.first().first; menuOpen = found.size > 1; log.add("Знайдено: ${found.size}") }
    }

    fun doBypass() = run("Надсилаю команду…") {
        val target = ip.trim()
        val s = status ?: return@run
        val (ok, reply) = withContext(Dispatchers.IO) { EpsonSnmp.bypass(target, s.serial) }
        log.add((if (ok) "Готово: " else "Принтер не підтвердив: ") + reply)
        status = withContext(Dispatchers.IO) { EpsonSnmp.status(target) }
    }

    Column(
        Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text("Epson Бокс C9344", style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.Bold)
        Text("L3550 / L3560 / L5590 і схожі · Wi-Fi", color = Color.Gray)

        Card(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ExposedDropdownMenuBox(expanded = menuOpen, onExpandedChange = { menuOpen = it && found.isNotEmpty() }) {
                    OutlinedTextField(
                        value = ip, onValueChange = { ip = it },
                        label = { Text("IP принтера") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth().menuAnchor(),
                    )
                    ExposedDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        found.forEach { (addr, descr) ->
                            DropdownMenuItem(
                                text = { Text("$addr  ${descr.take(30)}") },
                                onClick = { ip = addr; menuOpen = false },
                            )
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = ::discover, enabled = busy == null, modifier = Modifier.weight(1f)) {
                        Text("Знайти в мережі")
                    }
                    Button(onClick = ::check, enabled = busy == null && ip.isNotBlank(), modifier = Modifier.weight(1f)) {
                        Text("Перевірити")
                    }
                }
            }
        }

        busy?.let {
            Row(verticalAlignment = Alignment.CenterVertically) {
                CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
                Spacer(Modifier.width(8.dp)); Text(it)
            }
        }

        status?.let { s ->
            Card(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    InfoRow("Модель", s.model)
                    InfoRow("Серійний", s.serial.ifEmpty { "?" })
                    InfoRow("Стан", s.state)
                    InfoRow("Помилка", s.error ?: "немає")
                    val b = s.boxes.firstOrNull()
                    InfoRow("Бокс", b?.status ?: "принтер не повідомив", BoxColors[b?.code] ?: Color.Unspecified)
                    val fill = EpsonSnmp.boxFill(s.supplies)
                    val pct = s.tankLevel ?: fill?.second
                    InfoRow(
                        "Заповнено",
                        when {
                            pct != null -> "$pct %  (вільно ${100 - pct} %)"
                            fill != null -> "невідомо (рівень ${fill.first.level}, макс ${fill.first.max})"
                            else -> "принтер не повідомив"
                        },
                        BoxColors[b?.code] ?: Color.Unspecified,
                    )
                    if (pct != null) {
                        LinearProgressIndicator(
                            progress = { pct / 100f },
                            color = BoxColors[b?.code] ?: MaterialTheme.colorScheme.primary,
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp).height(8.dp),
                        )
                    }
                    InfoRow("Обходів було", b?.bypassCount?.toString() ?: "—")
                    val c = maxOf(s.pagesColor ?: 0, 0); val m = maxOf(s.pagesMono ?: 0, 0)
                    InfoRow("Відбитків", if (s.pagesColor == null) "—" else "${c + m}\nкольор. $c · ч/б $m")
                    InfoRow("Чорнило", when {
                        s.ink.isEmpty() -> "—"
                        s.ink.all { it > 100 } -> "принтер не вимірює"
                        else -> s.ink.zip(listOf("K", "C", "M", "Y")).joinToString("  ") { "${it.second} ${it.first}%" }
                    })
                }
            }
            var diag by remember { mutableStateOf(false) }
            TextButton(onClick = { diag = !diag }) { Text(if (diag) "Сховати діагностику" else "Діагностика") }
            if (diag) {
                val txt = buildString {
                    appendLine("Витратні матеріали (опис — рівень / макс):")
                    if (s.supplies.isEmpty()) appendLine("  немає")
                    s.supplies.forEach { appendLine("  ${it.name} — ${it.level} / ${it.max}") }
                    appendLine("Поля ST2:")
                    s.fields.toSortedMap().forEach { (t, v) ->
                        appendLine("  0x%02X: ".format(t) + v.joinToString(" ") { "%02x".format(it) })
                    }
                }
                Text(txt, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            }
            Button(
                onClick = { confirm = true },
                enabled = busy == null && s.boxes.isNotEmpty() && s.serial.isNotEmpty(),
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFC62828)),
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Text("Зняти блок «бокс повний»", fontWeight = FontWeight.Bold) }
            Text(
                "Діє до вимкнення принтера; чип боксу не змінюється. Перед цим промийте " +
                    "або замініть губку в боксі, інакше чорнило потече в принтер.",
                color = Color(0xFFA33333), style = MaterialTheme.typography.bodySmall,
            )
        }

        if (log.isNotEmpty()) {
            Text("Журнал", fontWeight = FontWeight.Bold)
            log.takeLast(8).forEach {
                Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Зняти блок?") },
            text = { Text("Блок знімається до вимкнення принтера.\n\nГубку в боксі вже промили або замінили?") },
            confirmButton = { TextButton(onClick = { confirm = false; doBypass() }) { Text("Так, зняти") } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Скасувати") } },
        )
    }
}

@Composable
private fun InfoRow(label: String, value: String, color: Color = Color.Unspecified) {
    Row {
        Text("$label:", Modifier.width(120.dp), color = Color.Gray)
        Text(value, fontWeight = FontWeight.SemiBold, color = color)
    }
}

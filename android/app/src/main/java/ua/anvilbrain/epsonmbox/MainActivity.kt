package ua.anvilbrain.epsonmbox

import android.content.Context
import android.net.wifi.WifiManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

// ------------------------------------------------------------------ iOS-палітра і шрифт

private class Pal(
    val dark: Boolean,
    val bg: Color, val card: Color, val label: Color, val secondary: Color, val separator: Color,
    val blue: Color, val green: Color, val orange: Color, val red: Color, val gray: Color,
    val indigo: Color, val teal: Color, val pink: Color, val graphite: Color,
    val track: Color, val placeholder: Color, val chevron: Color, val dialog: Color,
)

// Системні кольори iOS для світлої і темної теми
private val LightPal = Pal(
    false, Color(0xFFF2F2F7), Color.White, Color.Black, Color(0xFF8A8A8E), Color(0xFFE5E5EA),
    Color(0xFF007AFF), Color(0xFF34C759), Color(0xFFFF9500), Color(0xFFFF3B30), Color(0xFF8E8E93),
    Color(0xFF5856D6), Color(0xFF30B0C7), Color(0xFFFF2D55), Color(0xFF3A3A3C),
    Color(0xFFE5E5EA), Color(0xFFC7C7CC), Color(0xFFC4C4C7), Color(0xFFF9F9F9),
)
private val DarkPal = Pal(
    true, Color.Black, Color(0xFF1C1C1E), Color.White, Color(0xFF98989F), Color(0xFF38383A),
    Color(0xFF0A84FF), Color(0xFF30D158), Color(0xFFFF9F0A), Color(0xFFFF453A), Color(0xFF8E8E93),
    Color(0xFF5E5CE6), Color(0xFF40C8E0), Color(0xFFFF375F), Color(0xFF636366),
    Color(0xFF38383A), Color(0xFF48484A), Color(0xFF5A5A5E), Color(0xFF2C2C2E),
)
private val LocalPal = staticCompositionLocalOf { LightPal }
private val Ios: Pal @Composable get() = LocalPal.current

private val Inter = FontFamily(
    Font(R.font.inter_regular, FontWeight.Normal),
    Font(R.font.inter_medium, FontWeight.Medium),
    Font(R.font.inter_semibold, FontWeight.SemiBold),
    Font(R.font.inter_bold, FontWeight.Bold),
)

@Composable
private fun t(size: Int, w: FontWeight = FontWeight.Normal, c: Color = Ios.label, ls: Double = -0.2) =
    TextStyle(fontFamily = Inter, fontSize = size.sp, fontWeight = w, color = c, letterSpacing = ls.sp)

@Composable
private fun boxColor(code: Int?) = when (code) { 0 -> Ios.green; 1 -> Ios.orange; 2 -> Ios.red; else -> Ios.gray }

private val ThemeNames = listOf("Як у системі", "Світла", "Темна")

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val prefs = getSharedPreferences("mbox", Context.MODE_PRIVATE)
        setContent {
            var mode by remember { mutableIntStateOf(prefs.getInt("theme", 0)) }
            val dark = when (mode) { 1 -> false; 2 -> true; else -> isSystemInDarkTheme() }
            LaunchedEffect(dark) {
                val tr = android.graphics.Color.TRANSPARENT
                val style = if (dark) SystemBarStyle.dark(tr) else SystemBarStyle.light(tr, tr)
                enableEdgeToEdge(statusBarStyle = style, navigationBarStyle = style)
            }
            val pal = if (dark) DarkPal else LightPal
            CompositionLocalProvider(LocalPal provides pal) {
                MaterialTheme(colorScheme = if (dark) darkColorScheme(primary = pal.blue) else lightColorScheme(primary = pal.blue)) {
                    Box(Modifier.fillMaxSize().background(pal.bg)) {
                        Screen(themeMode = mode, onThemeChange = {
                            mode = (mode + 1) % 3; prefs.edit().putInt("theme", mode).apply()
                        })
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------ екран

@Composable
fun Screen(themeMode: Int, onThemeChange: () -> Unit) {
    val ctx = LocalContext.current
    val prefs = remember { ctx.getSharedPreferences("mbox", Context.MODE_PRIVATE) }
    val scope = rememberCoroutineScope()

    var ip by remember { mutableStateOf(prefs.getString("ip", "") ?: "") }
    var found by remember { mutableStateOf(listOf<Pair<String, String>>()) }
    var busy by remember { mutableStateOf<String?>(null) }
    var status by remember { mutableStateOf<EpsonSnmp.Status?>(null) }
    var confirm by remember { mutableStateOf(false) }
    var diag by remember { mutableStateOf(false) }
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
        else { ip = found.first().first; log.add("Знайдено: ${found.size}") }
    }

    fun doBypass() = run("Надсилаю команду…") {
        val target = ip.trim()
        val s = status ?: return@run
        val (ok, reply) = withContext(Dispatchers.IO) { EpsonSnmp.bypass(target, s.serial) }
        log.add((if (ok) "Готово: " else "Принтер не підтвердив: ") + reply)
        status = withContext(Dispatchers.IO) { EpsonSnmp.status(target) }
    }

    Column(
        Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp).padding(bottom = 32.dp),
    ) {
        Spacer(Modifier.height(20.dp))
        Text("Принтер", style = t(34, FontWeight.Bold, ls = 0.4))
        Text(status?.model ?: "Epson EcoTank · бокс C9344", style = t(15, c = Ios.secondary))
        Spacer(Modifier.height(18.dp))

        // ---------------- підключення
        SectionHeader("Підключення")
        Group {
            Row(Modifier.fillMaxWidth().heightIn(min = 52.dp).padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IconTile(Icons.Filled.Wifi, Ios.blue)
                Spacer(Modifier.width(14.dp))
                Text("IP-адреса", style = t(17))
                Spacer(Modifier.width(12.dp))
                BasicTextField(
                    value = ip, onValueChange = { ip = it }, singleLine = true,
                    textStyle = t(17, c = Ios.secondary).copy(textAlign = TextAlign.End),
                    cursorBrush = SolidColor(Ios.blue),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    decorationBox = { inner ->
                        Box(contentAlignment = Alignment.CenterEnd) {
                            if (ip.isEmpty()) Text("192.168.1.10", style = t(17, c = Ios.placeholder))
                            inner()
                        }
                    },
                    modifier = Modifier.weight(1f),
                )
            }
            if (found.size > 1) {
                found.forEach { (addr, descr) ->
                    Separator()
                    ListRow(Icons.Filled.Print, Ios.gray, addr, descr.take(18),
                        onClick = { ip = addr }, chevron = false,
                        trailingColor = if (addr == ip) Ios.blue else Ios.secondary)
                }
            }
            Separator()
            ListRow(Icons.Filled.Search, Ios.indigo, "Знайти в мережі", null,
                onClick = { if (busy == null) discover() }, titleColor = Ios.blue,
                busy = busy == "Шукаю принтери…")
        }
        Spacer(Modifier.height(14.dp))
        PrimaryButton(
            text = if (busy == "Читаю стан…") "Читаю…" else "Перевірити стан",
            enabled = busy == null && ip.isNotBlank(), onClick = ::check,
        )

        status?.let { s ->
            val b = s.boxes.firstOrNull()
            val boxColor = boxColor(b?.code)
            val pct = s.tankLevel ?: EpsonSnmp.boxFill(s.supplies)?.second

            // ---------------- бокс: велика картка з кільцем
            Spacer(Modifier.height(26.dp))
            SectionHeader("Бокс обслуговування")
            Group {
                Row(Modifier.fillMaxWidth().padding(18.dp), verticalAlignment = Alignment.CenterVertically) {
                    Ring(pct, boxColor)
                    Spacer(Modifier.width(18.dp))
                    Column {
                        Text(b?.status?.replaceFirstChar { it.uppercase() } ?: "Невідомо",
                            style = t(22, FontWeight.SemiBold, boxColor))
                        Spacer(Modifier.height(2.dp))
                        Text(if (pct != null) "Заповнено $pct %, вільно ${100 - pct} %" else "Рівень не повідомлено",
                            style = t(15, c = Ios.secondary))
                        Spacer(Modifier.height(2.dp))
                        Text("Обходів: ${b?.bypassCount ?: "—"}", style = t(15, c = Ios.secondary))
                    }
                }
            }

            // ---------------- принтер
            Spacer(Modifier.height(26.dp))
            SectionHeader("Принтер")
            Group {
                ListRow(Icons.Filled.Print, Ios.blue, "Модель", s.model)
                Separator()
                ListRow(Icons.Filled.Tag, Ios.gray, "Серійний", s.serial.ifEmpty { "?" })
                Separator()
                ListRow(Icons.Filled.CheckCircle, if (s.error == null) Ios.green else Ios.orange,
                    "Стан", s.state.replaceFirstChar { it.uppercase() })
                Separator()
                ListRow(Icons.Filled.Warning, if (s.error == null) Ios.gray else Ios.red,
                    "Помилка", s.error ?: "Немає", trailingColor = if (s.error == null) Ios.secondary else Ios.red)
            }

            // ---------------- лічильники
            Spacer(Modifier.height(26.dp))
            SectionHeader("Лічильники")
            Group {
                val c = maxOf(s.pagesColor ?: 0, 0)
                val m = maxOf(s.pagesMono ?: 0, 0)
                ListRow(Icons.Filled.Description, Ios.teal, "Всього відбитків",
                    if (s.pagesColor == null) "—" else fmt(c + m))
                Separator()
                ListRow(Icons.Filled.Palette, Ios.pink, "Кольорові", if (s.pagesColor == null) "—" else fmt(c))
                Separator()
                ListRow(Icons.Filled.Contrast, Ios.graphite, "Чорно-білі", if (s.pagesColor == null) "—" else fmt(m))
                Separator()
                ListRow(Icons.Filled.WaterDrop, Ios.indigo, "Чорнило", when {
                    s.ink.isEmpty() -> "—"
                    s.ink.all { it > 100 } -> "Не вимірюється"
                    else -> s.ink.zip(listOf("K", "C", "M", "Y")).joinToString(" ") { "${it.second} ${it.first}%" }
                })
            }

            // ---------------- дія
            Spacer(Modifier.height(26.dp))
            Group {
                ListRow(Icons.Filled.LockOpen, Ios.red, "Зняти блок «бокс повний»", null,
                    titleColor = Ios.red, chevron = false,
                    onClick = { if (busy == null && b != null && s.serial.isNotEmpty()) confirm = true })
            }
            Text(
                "Діє до вимкнення принтера; чип боксу не змінюється. Перед цим промийте або замініть губку, " +
                    "інакше чорнило потече в принтер.",
                style = t(13, c = Ios.secondary, ls = 0.0),
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
            )

            // ---------------- діагностика
            Spacer(Modifier.height(18.dp))
            Group {
                ListRow(Icons.Filled.BugReport, Ios.gray, "Діагностика", null,
                    onClick = { diag = !diag }, chevronDown = diag)
                AnimatedVisibility(diag) {
                    Column(Modifier.padding(start = 14.dp, end = 14.dp, bottom = 14.dp)) {
                        Separator(start = 0.dp)
                        Spacer(Modifier.height(10.dp))
                        val txt = buildString {
                            appendLine("Printer-MIB (опис — рівень / макс):")
                            if (s.supplies.isEmpty()) appendLine("  немає")
                            s.supplies.forEach { appendLine("  ${it.name} — ${it.level} / ${it.max}") }
                            appendLine("Поля ST2:")
                            s.fields.toSortedMap().forEach { (k, v) ->
                                appendLine("  0x%02X: ".format(k) + v.joinToString(" ") { "%02x".format(it) })
                            }
                        }
                        Text(txt, style = TextStyle(fontFamily = FontFamily.Monospace, fontSize = 12.sp, color = Ios.label))
                    }
                }
            }
        }

        Spacer(Modifier.height(26.dp))
        SectionHeader("Вигляд")
        Group {
            ListRow(if (Ios.dark) Icons.Filled.DarkMode else Icons.Filled.LightMode, Ios.indigo,
                "Тема", ThemeNames[themeMode], onClick = onThemeChange)
        }

        if (log.isNotEmpty()) {
            Spacer(Modifier.height(26.dp))
            SectionHeader("Журнал")
            Group {
                log.takeLast(6).forEachIndexed { i, line ->
                    if (i > 0) Separator(start = 14.dp)
                    Text(line, style = t(14, c = Ios.secondary, ls = 0.0),
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 11.dp))
                }
            }
        }
    }

    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            containerColor = Ios.dialog,
            shape = RoundedCornerShape(14.dp),
            title = { Text("Зняти блок?", style = t(17, FontWeight.SemiBold), textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth()) },
            text = { Text("Блок знімається до вимкнення принтера.\nГубку в боксі вже промили або замінили?",
                style = t(13, ls = 0.0), textAlign = TextAlign.Center, modifier = Modifier.fillMaxWidth()) },
            confirmButton = {
                TextButton(onClick = { confirm = false; doBypass() }) {
                    Text("Зняти", style = t(17, FontWeight.SemiBold, Ios.red))
                }
            },
            dismissButton = {
                TextButton(onClick = { confirm = false }) { Text("Скасувати", style = t(17, c = Ios.blue)) }
            },
        )
    }
}

private fun fmt(n: Int) = "%,d".format(n).replace(',', ' ').replace('\u00A0', ' ').replace('\u202F', ' ')

// ------------------------------------------------------------------ iOS-компоненти

@Composable
private fun SectionHeader(text: String) {
    Text(text.uppercase(), style = t(13, c = Ios.secondary, ls = 0.0),
        modifier = Modifier.padding(start = 16.dp, bottom = 7.dp))
}

@Composable
private fun Group(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Ios.card), content = content)
}

@Composable
private fun Separator(start: Dp = 57.dp) {
    Box(Modifier.padding(start = start).fillMaxWidth().height(0.5.dp).background(Ios.separator))
}

@Composable
private fun IconTile(icon: ImageVector, color: Color) {
    Box(Modifier.size(29.dp).clip(RoundedCornerShape(7.dp)).background(color), contentAlignment = Alignment.Center) {
        Icon(icon, null, tint = Color.White, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun ListRow(
    icon: ImageVector, iconColor: Color, title: String, value: String?,
    onClick: (() -> Unit)? = null, titleColor: Color = Ios.label, trailingColor: Color = Ios.secondary,
    chevron: Boolean = onClick != null, chevronDown: Boolean = false, busy: Boolean = false,
) {
    val rot by animateFloatAsState(if (chevronDown) 90f else 0f, tween(200), label = "chev")
    Row(
        Modifier.fillMaxWidth().heightIn(min = 50.dp)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        IconTile(icon, iconColor)
        Spacer(Modifier.width(14.dp))
        if (value == null) {
            Text(title, style = t(17, c = titleColor), modifier = Modifier.weight(1f))
        } else {
            Text(title, style = t(17, c = titleColor), maxLines = 1)
            Spacer(Modifier.width(12.dp))
            Text(value, style = t(17, c = trailingColor), textAlign = TextAlign.End, maxLines = 2,
                modifier = Modifier.weight(1f))
        }
        if (busy) {
            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Ios.secondary)
        } else if (chevron) {
            Spacer(Modifier.width(6.dp))
            Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Ios.chevron,
                modifier = Modifier.size(22.dp).rotate(rot))
        }
    }
}

@Composable
private fun PrimaryButton(text: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.fillMaxWidth().height(50.dp).clip(RoundedCornerShape(12.dp))
            .background(if (enabled) Ios.blue else Ios.blue.copy(alpha = 0.4f))
            .clickable(enabled = enabled, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) { Text(text, style = t(17, FontWeight.SemiBold, Color.White)) }
}

@Composable
private fun Ring(pct: Int?, color: Color) {
    val target = (pct ?: 0) / 100f
    val p by animateFloatAsState(target, tween(700), label = "ring")
    val track = Ios.track
    Box(Modifier.size(84.dp), contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize()) {
            val w = 9.dp.toPx()
            val inset = w / 2
            val sz = Size(size.width - w, size.height - w)
            drawArc(track, -90f, 360f, false, Offset(inset, inset), sz, style = Stroke(w))
            drawArc(color, -90f, 360f * p, false, Offset(inset, inset), sz, style = Stroke(w, cap = StrokeCap.Round))
        }
        Text(if (pct != null) "$pct%" else "—", style = t(20, FontWeight.Bold))
    }
}

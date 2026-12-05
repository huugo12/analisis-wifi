package com.wifiam

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.location.LocationManager
import android.net.*
import android.net.wifi.*
import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket

// ---------- Tema (claro / oscuro automático) ----------
private val LightC = lightColorScheme(primary = Color(0xFF0B6BCB), onPrimary = Color.White, primaryContainer = Color(0xFFD6E8FF), onPrimaryContainer = Color(0xFF00315E),
    background = Color(0xFFF1F4F9), surface = Color.White, onSurface = Color(0xFF14181F), onBackground = Color(0xFF14181F),
    surfaceVariant = Color(0xFFE6EAF2), onSurfaceVariant = Color(0xFF586174), outline = Color(0xFFC5CCD8))
private val DarkC = darkColorScheme(primary = Color(0xFF7DB7FF), onPrimary = Color(0xFF00315E), primaryContainer = Color(0xFF16345C), onPrimaryContainer = Color(0xFFD6E8FF),
    background = Color(0xFF0B0E14), surface = Color(0xFF161B24), onSurface = Color(0xFFE8ECF3), onBackground = Color(0xFFE8ECF3),
    surfaceVariant = Color(0xFF232935), onSurfaceVariant = Color(0xFF9AA4B5), outline = Color(0xFF343C4B))
val PALETTE = listOf(Color(0xFF3B82F6), Color(0xFFF59E0B), Color(0xFF14B8A6), Color(0xFFA78BFA))
fun sigCol(d: Int) = when { d >= -60 -> Color(0xFF22C55E); d >= -72 -> Color(0xFFF59E0B); else -> Color(0xFFEF4444) }
fun roleCol(r: String) = when (r) { "Router" -> Color(0xFF3B82F6); "AP", "Router / AP" -> Color(0xFF14B8A6); "Repetidor" -> Color(0xFFF59E0B); "Mesh" -> Color(0xFFA78BFA); else -> Color.Gray }

// ---------- Modelo ----------
fun chOf(f: Int) = when { f == 2484 -> 14; f < 3000 -> (f - 2407) / 5; f < 5925 -> (f - 5000) / 5; else -> (f - 5950) / 5 }
fun bandOf(f: Int) = if (f < 3000) 2 else if (f < 5925) 5 else 6
data class Net(val ssid: String, val bssid: String, val dbm: Int, val freq: Int, val sec: String, val width: Int, val age: Int) {
    val band get() = bandOf(freq)
    val ch get() = chOf(freq)
}
data class Conn(val ssid: String, val bssid: String, val dbm: Int, val freq: Int, val speed: Int, val ip: String, val gw: Int, val gwS: String, val mask: String, val dns: String)
data class Dev(val key: String, val aps: List<Net>, val guess: String)
data class Host(val ip: String, val name: String, val mac: String)

fun ip(i: Int) = "${i and 255}.${i shr 8 and 255}.${i shr 16 and 255}.${i shr 24 and 255}"
fun virt(b: String) = b.length > 1 && ((b[1].digitToIntOrNull(16) ?: 0) and 2) != 0
fun secOf(c: String) = when { "SAE" in c -> "WPA3"; "WPA2" in c -> "WPA2"; "WPA" in c -> "WPA"; "WEP" in c -> "WEP"; else -> "Abierta" }
fun widthMhz(w: Int) = when (w) { 0 -> 20; 1 -> 40; 2 -> 80; 3, 4 -> 160; else -> 20 }
fun bandName(b: Int) = when (b) { 2 -> "2,4 GHz"; 5 -> "5 GHz"; else -> "6 GHz" }

fun cong(c: Int, b: Int, n: List<Net>): Double = n.filter { it.band == b }.sumOf { x ->
    val d = Math.abs(x.ch - c)
    val o = if (b == 2) (if (d <= 4) (5 - d) / 5.0 else 0.0) else (if (d <= 2) 1.0 else 0.0)
    o * maxOf(0, x.dbm + 100)
}

fun devices(ssid: String, nets: List<Net>): List<Dev> =
    nets.filter { it.ssid == ssid }.groupBy { it.bssid.take(14) }
        .map { (k, l) -> Dev(k, l.sortedBy { it.band }, if (l.any { virt(it.bssid) }) "Repetidor" else "Router / AP") }
        .sortedByDescending { d -> d.aps.maxOf { it.dbm } }

// ---------- Sistema ----------
@Suppress("DEPRECATION")
@SuppressLint("MissingPermission")
fun scan(wm: WifiManager): List<Net> {
    wm.startScan()  // Android lo limita; si lo rechaza se usan los últimos resultados
    val now = SystemClock.elapsedRealtime()
    return wm.scanResults.map {
        Net(it.SSID.ifBlank { "(oculta)" }, it.BSSID.uppercase(), it.level, it.frequency, secOf(it.capabilities), widthMhz(it.channelWidth), ((now - it.timestamp / 1000) / 1000).toInt())
    }
}

@Suppress("DEPRECATION")
@SuppressLint("MissingPermission")
fun conn(wm: WifiManager): Conn? {
    val i = wm.connectionInfo ?: return null
    val s = i.ssid?.trim('"') ?: return null
    if (s.isEmpty() || s == "<unknown ssid>" || i.networkId == -1) return null
    val d = wm.dhcpInfo
    return Conn(s, (i.bssid ?: "").uppercase(), i.rssi, i.frequency, i.linkSpeed, ip(d.ipAddress), d.gateway, ip(d.gateway), ip(d.netmask), ip(d.dns1))
}

fun connect(ctx: Context, n: Net, pass: String, onMsg: (String) -> Unit) {
    try {
        val b = WifiNetworkSpecifier.Builder().setSsid(n.ssid).setBssid(MacAddress.fromString(n.bssid.lowercase()))
        if (n.sec == "WPA3") b.setWpa3Passphrase(pass) else if (pass.isNotEmpty()) b.setWpa2Passphrase(pass)
        val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).setNetworkSpecifier(b.build()).build()
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        onMsg("Conectando a ${n.bssid}…")
        cm.requestNetwork(req, object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { cm.bindProcessToNetwork(network); onMsg("Conectado a ${n.ssid} (${n.bssid}) solo para esta app") }
            override fun onUnavailable() { onMsg("No se pudo conectar (¿contraseña correcta?)") }
        }, 30000)
    } catch (e: Exception) { onMsg("Error: ${e.message}") }
}

fun readArp(): Map<String, String> = try {
    File("/proc/net/arp").readLines().drop(1).mapNotNull {
        val t = it.trim().split(Regex("\\s+"))
        if (t.size >= 4 && t[3] != "00:00:00:00:00:00") t[0] to t[3].uppercase() else null
    }.toMap()
} catch (e: Exception) { emptyMap() }

fun alive(a: String): Boolean {
    try { if (InetAddress.getByName(a).isReachable(250)) return true } catch (e: Exception) { }
    for (p in intArrayOf(80, 443, 53)) {
        try { Socket().use { it.connect(InetSocketAddress(a, p), 200); return true } }
        catch (e: Exception) { if (e.message?.contains("refused", true) == true) return true }
    }
    return false
}

suspend fun lan(gw: Int): List<Host> = withContext(Dispatchers.IO) {
    val p = ip(gw).substringBeforeLast(".")
    coroutineScope {
        (1..254).map { i -> async {
            val a = "$p.$i"
            if (alive(a)) {
                val n = try { InetAddress.getByName(a).canonicalHostName.takeIf { it != a } ?: "-" } catch (e: Exception) { "-" }
                Host(a, n, readArp()[a] ?: "n/d")
            } else null
        } }.awaitAll().filterNotNull()
    }
}

// ---------- Componentes ----------
@Composable
fun Panel(mod: Modifier = Modifier, onClick: (() -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    val cs = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(18.dp)
    var m = mod.fillMaxWidth().padding(vertical = 5.dp).clip(shape)
    if (onClick != null) m = m.clickable { onClick() }
    Card(modifier = m, shape = shape, colors = CardDefaults.cardColors(containerColor = cs.surface), border = BorderStroke(1.dp, cs.outline.copy(alpha = .5f))) {
        Column(Modifier.padding(16.dp), content = content)
    }
}

@Composable
fun Pill(t: String, c: Color) {
    Text(t, color = c, fontSize = 11.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.background(c.copy(alpha = .15f), RoundedCornerShape(50)).padding(horizontal = 9.dp, vertical = 3.dp))
}

@Composable
fun Bars(d: Int) {
    val on = when { d >= -55 -> 4; d >= -65 -> 3; d >= -75 -> 2; else -> 1 }
    val off = MaterialTheme.colorScheme.outline
    Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
        for (i in 1..4) Box(Modifier.width(6.dp).height((6 + i * 5).dp).background(if (i <= on) sigCol(d) else off, RoundedCornerShape(2.dp)))
    }
}

@Composable
fun Section(t: String) = Text(t, fontSize = 12.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 14.dp, bottom = 2.dp, start = 4.dp))

@Composable
fun Info(k: String, v: String) = Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.SpaceBetween) {
    Text(k, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp); Text(v, fontSize = 13.sp, fontWeight = FontWeight.Medium)
}

@Composable
fun ConnPanel(c: Conn) {
    Panel {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Column {
                Text(c.ssid, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                Text("${bandName(bandOf(c.freq))} · canal ${chOf(c.freq)}", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Column(horizontalAlignment = Alignment.End) { Bars(c.dbm); Text("${c.dbm} dBm", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = sigCol(c.dbm)) }
        }
        Spacer(Modifier.height(10.dp))
        Info("Velocidad de enlace", "${c.speed} Mbps"); Info("Conectado al AP", c.bssid)
        Info("Tu IP", c.ip); Info("Router / gateway", c.gwS); Info("Máscara", c.mask); Info("DNS", c.dns)
    }
}

@Composable
fun DevPanel(n: Int, d: Dev, role: String, connected: String, onClick: () -> Unit) {
    val rc = roleCol(role)
    Panel(onClick = onClick) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
            Text("Equipo $n", fontWeight = FontWeight.Bold, fontSize = 16.sp); Pill(role.uppercase(), rc)
        }
        d.aps.forEach { a ->
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Pill(bandName(a.band), MaterialTheme.colorScheme.primary)
                    Text("canal ${a.ch} · ${a.width} MHz", fontSize = 13.sp)
                }
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("${a.dbm} dBm", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = sigCol(a.dbm)); Bars(a.dbm)
                }
            }
            Text(a.bssid + (if (a.bssid == connected) "  ● conectado" else "") + (if (virt(a.bssid)) "  · MAC virtual" else ""), fontSize = 11.sp,
                color = if (a.bssid == connected) Color(0xFF22C55E) else MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun Chart(mine: List<Pair<Net, String>>, others: List<Net>, band: Int) {
    val tm = rememberTextMeasurer()
    val tc = MaterialTheme.colorScheme.onSurfaceVariant
    val gray = MaterialTheme.colorScheme.outline
    val (mn, mx) = when (band) { 2 -> -1 to 15; 5 -> 34 to 170; else -> -2 to 235 }
    val ticks = when (band) { 2 -> (1..13).toList(); 5 -> listOf(36, 44, 52, 60, 100, 116, 132, 149, 157, 165); else -> listOf(1, 49, 97, 145, 193, 233) }
    Canvas(Modifier.fillMaxWidth().height(260.dp)) {
        val w = size.width; val h = size.height - 22.dp.toPx()
        fun x(c: Float) = (c - mn) / (mx - mn) * w
        fun hOf(n: Net) = h * ((n.dbm + 100) / 70f).coerceIn(0.05f, 1f)
        fun curve(n: Net): Path { val half = n.width / 10f; return Path().apply { moveTo(x(n.ch - half), h); quadraticBezierTo(x(n.ch.toFloat()), h - 2 * hOf(n), x(n.ch + half), h) } }
        others.filter { it.band == band }.forEach { drawPath(curve(it), gray.copy(alpha = .35f)) }
        mine.filter { it.first.band == band }.forEachIndexed { i, (n, lab) ->
            val col = PALETTE[i % PALETTE.size]
            drawPath(curve(n), col.copy(alpha = .28f)); drawPath(curve(n), col, style = Stroke(4f))
            drawText(tm, lab, Offset(x(n.ch.toFloat()) - 30f, h - hOf(n) - 34f), TextStyle(fontSize = 11.sp, color = col, fontWeight = FontWeight.Bold))
        }
        drawLine(gray, Offset(0f, h), Offset(w, h))
        ticks.forEach { t -> drawText(tm, "$t", Offset(x(t.toFloat()) - 10f, h + 4f), TextStyle(fontSize = 9.sp, color = tc)) }
    }
}

@Composable
fun Analisis(mine: List<Net>, others: List<Net>, labelOf: (Net) -> String) {
    Column(Modifier.verticalScroll(rememberScrollState())) {
        if (mine.isEmpty()) Panel { Text("Conéctate a una red WiFi para analizar sus canales.") }
        for (b in mine.map { it.band }.distinct().sorted()) {
            val l = mine.filter { it.band == b }
            Panel {
                Text(bandName(b), fontWeight = FontWeight.Bold, fontSize = 16.sp)
                l.forEach { ap ->
                    val v = cong(ap.ch, b, others)
                    val cands = when (b) { 2 -> listOf(1, 6, 11); 5 -> listOf(36, 40, 44, 48, 149, 153, 157, 161, 165); else -> listOf(ap.ch) }
                    val best = cands.minByOrNull { cong(it, b, others) } ?: ap.ch
                    val bv = cong(best, b, others)
                    val ok = v <= bv * 1.25 + 5
                    Spacer(Modifier.height(10.dp))
                    Text("${labelOf(ap)} · canal ${ap.ch}", fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    LinearProgressIndicator(progress = { (v / 100.0).coerceIn(0.02, 1.0).toFloat() }, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp), color = if (ok) Color(0xFF22C55E) else Color(0xFFF59E0B))
                    Text(if (ok) "Buen canal: poca interferencia de redes vecinas." else "Interferencia alta. Prueba el canal $best.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                l.groupBy { it.ch }.filter { (_, g) -> g.map { it.bssid.take(14) }.toSet().size > 1 }.forEach { (ch, _) ->
                    Spacer(Modifier.height(8.dp))
                    Text("⚠ Dos equipos comparten el canal $ch en ${bandName(b)}: se estorban entre sí. Pon canales distintos.", fontSize = 12.sp, color = Color(0xFFF59E0B))
                }
            }
        }
        Text("La interferencia se calcula con las redes vecinas, que no se muestran.", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(8.dp))
    }
}

// ---------- App ----------
class MainActivity : ComponentActivity() {
    override fun onCreate(s: Bundle?) {
        super.onCreate(s); enableEdgeToEdge()
        setContent { MaterialTheme(colorScheme = if (isSystemInDarkTheme()) DarkC else LightC) { App() } }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun App() {
    val ctx = LocalContext.current
    val cs = MaterialTheme.colorScheme
    val wm = remember { ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager }
    val prefs = remember { ctx.getSharedPreferences("wifiam", Context.MODE_PRIVATE) }
    var roles by remember { mutableStateOf(prefs.all.mapValues { it.value.toString() }) }
    var granted by remember { mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) }
    var c by remember { mutableStateOf<Conn?>(null) }
    var nets by remember { mutableStateOf(listOf<Net>()) }
    var hosts by remember { mutableStateOf(listOf<Host>()) }
    var locOn by remember { mutableStateOf(true) }
    var tab by remember { mutableStateOf(0) }
    var band by remember { mutableStateOf(0) }
    var showOthers by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var selKey by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()

    fun setRole(k: String, v: String?) { prefs.edit().apply { if (v == null) remove(k) else putString(k, v) }.apply(); roles = prefs.all.mapValues { it.value.toString() } }
    fun refresh() {
        try {
            locOn = ctx.getSystemService(LocationManager::class.java).isLocationEnabled
            val cc = conn(wm); var l = scan(wm)
            if (cc != null) {
                l = l.map { if (it.bssid == cc.bssid) it.copy(dbm = cc.dbm) else it }
                if (l.none { it.bssid == cc.bssid }) l = l + Net(cc.ssid, cc.bssid, cc.dbm, cc.freq, "?", 20, -1)
            }
            c = cc; nets = l
        } catch (e: Exception) { msg = "Error: ${e.message}" }
    }
    fun runLan() { val g = c?.gw ?: return; if (busy) return; busy = true
        scope.launch { try { hosts = lan(g) } catch (e: Exception) { msg = "Error: ${e.message}" }; busy = false } }

    val perm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    LaunchedEffect(Unit) { if (!granted) perm.launch(Manifest.permission.ACCESS_FINE_LOCATION) }
    LaunchedEffect(granted) { while (granted) { refresh(); delay(1000) } }   // actualización cada segundo
    LaunchedEffect(tab) { if (tab == 3 && hosts.isEmpty()) runLan() }

    val cc = c
    val ssid = cc?.ssid ?: ""
    val mineNets = if (cc != null) nets.filter { it.ssid == ssid } else emptyList()
    val others = if (cc != null) nets.filter { it.ssid != ssid } else emptyList()
    val devs = if (cc != null) devices(ssid, nets) else emptyList()
    fun roleOf(d: Dev) = roles["$ssid|${d.key}"] ?: d.guess
    fun labelOf(n: Net): String { val i = devs.indexOfFirst { it.key == n.bssid.take(14) }; return if (i < 0) "?" else roleOf(devs[i]) + " " + (i + 1) }
    val live = granted && cc != null
    val age = nets.filter { it.age >= 0 }.minOfOrNull { it.age }

    Scaffold(containerColor = cs.background, contentWindowInsets = WindowInsets(0, 0, 0, 0), topBar = {
        Column(Modifier.background(cs.background)) {
            Row(Modifier.fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 12.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                Text("WiFi Analyzer+Man", fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Pill(if (live) "● EN VIVO" else "● PAUSA", if (live) Color(0xFF22C55E) else Color.Gray)
            }
            TabRow(selectedTabIndex = tab, containerColor = cs.background) {
                listOf("Red", "Canales", "Análisis", "Equipos").forEachIndexed { i, t -> Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t) }) }
            }
        }
    }) { pad ->
        Column(Modifier.padding(pad).navigationBarsPadding().padding(horizontal = 12.dp)) {
            when (tab) {
                0 -> LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                    if (msg.isNotEmpty()) item { Panel { Text(msg, color = cs.primary) } }
                    if (!granted) item { Panel { Text("Falta el permiso de ubicación", fontWeight = FontWeight.Bold)
                        Text("Android lo exige para ver los puntos de acceso WiFi. No se envía a ningún sitio.", fontSize = 13.sp)
                        Button(onClick = { perm.launch(Manifest.permission.ACCESS_FINE_LOCATION) }, modifier = Modifier.padding(top = 8.dp)) { Text("Dar permiso") } } }
                    else if (cc == null) item { Panel { Text("No estás conectado a ninguna red WiFi", fontWeight = FontWeight.Bold)
                        Text(if (!locOn) "Activa también la ubicación del móvil: sin ella Android oculta el nombre de la red." else "Conéctate a una red para ver sus puntos de acceso.", fontSize = 13.sp) } }
                    else {
                        item { ConnPanel(cc) }
                        item { Section("PUNTOS DE ACCESO DE «${cc.ssid.uppercase()}»") }
                        itemsIndexed(devs) { i, d -> DevPanel(i + 1, d, roleOf(d), cc.bssid) { selKey = d.key } }
                        item { Text("Toca un equipo para cambiar su tipo o conectarte a él. El tipo se deduce de la MAC (las MAC virtuales suelen ser repetidores), pero puedes corregirlo." +
                            (if (age != null) "\nÚltimo escaneo de Android: hace ${age}s. La señal del AP conectado se actualiza cada segundo; la del resto, cuando Android escanea (para acelerarlo: Opciones de desarrollador > desactivar limitación de escaneo Wi-Fi)." else ""),
                            fontSize = 11.sp, color = cs.onSurfaceVariant, modifier = Modifier.padding(8.dp)) }
                    }
                }
                1 -> Column(Modifier.verticalScroll(rememberScrollState())) {
                    val bands = (mineNets.map { it.band }.distinct().sorted()).ifEmpty { listOf(2) }
                    val b = if (band in bands) band else bands.first()
                    Row(Modifier.padding(vertical = 8.dp)) { bands.forEach { x -> FilterChip(selected = b == x, onClick = { band = x }, label = { Text(bandName(x)) }, modifier = Modifier.padding(end = 8.dp)) } }
                    Panel { Chart(mineNets.map { it to labelOf(it) }, if (showOthers) others else emptyList(), b) }
                    Row(verticalAlignment = Alignment.CenterVertically) { Switch(checked = showOthers, onCheckedChange = { showOthers = it }); Text("  Mostrar redes vecinas en gris", fontSize = 13.sp) }
                }
                2 -> Analisis(mineNets, others) { labelOf(it) }
                else -> Column {
                    Row(Modifier.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        Button(onClick = { runLan() }, enabled = !busy && cc != null) { Text(if (busy) "Buscando…" else "Buscar de nuevo") }
                        Text("   ${hosts.size} equipos", fontSize = 13.sp, color = cs.onSurfaceVariant)
                    }
                    Text("Android 10+ oculta la MAC de otros equipos (n/d). La banda de cada equipo solo la muestra el router.", fontSize = 11.sp, color = cs.onSurfaceVariant)
                    LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) { items(hosts) { h -> Panel {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text(h.ip, fontWeight = FontWeight.Bold); if (h.ip == cc?.gwS) Pill("ROUTER", roleCol("Router"))
                        }
                        Text("${h.name} · ${h.mac}", fontSize = 12.sp, color = cs.onSurfaceVariant)
                    } } }
                }
            }
        }
    }

    selKey?.let { k ->
        val d = devs.firstOrNull { it.key == k }
        if (d == null) selKey = null else {
            var pw by remember { mutableStateOf("") }
            AlertDialog(onDismissRequest = { selKey = null }, title = { Text("Equipo ${devs.indexOf(d) + 1}") },
                text = { Column {
                    Text("Tipo de equipo", fontSize = 12.sp, color = cs.onSurfaceVariant)
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        listOf("Auto", "Router", "AP", "Repetidor", "Mesh").forEach { r ->
                            FilterChip(selected = (roles["$ssid|$k"] ?: "Auto") == r, onClick = { setRole("$ssid|$k", if (r == "Auto") null else r) }, label = { Text(r) }, modifier = Modifier.padding(end = 6.dp))
                        }
                    }
                    Text("Conectarse a este equipo", fontSize = 12.sp, color = cs.onSurfaceVariant, modifier = Modifier.padding(top = 12.dp))
                    OutlinedTextField(value = pw, onValueChange = { pw = it }, label = { Text("Contraseña de la red") }, singleLine = true)
                    d.aps.forEach { a -> TextButton(onClick = { connect(ctx, a, pw) { m -> msg = m }; selKey = null }) { Text("Conectar a ${bandName(a.band)} · canal ${a.ch}") } }
                    Text("La conexión vale solo para esta app. Para todo el móvil usa los ajustes WiFi del sistema.", fontSize = 11.sp, color = cs.onSurfaceVariant)
                } },
                confirmButton = { TextButton(onClick = { selKey = null }) { Text("Cerrar") } })
        }
    }
}

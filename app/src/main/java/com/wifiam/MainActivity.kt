package com.wifiam

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.*
import android.net.wifi.*
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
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

// ---------- Modelo ----------
fun chOf(f: Int) = when { f == 2484 -> 14; f < 3000 -> (f - 2407) / 5; f < 5925 -> (f - 5000) / 5; else -> (f - 5950) / 5 }
data class Net(val ssid: String, val bssid: String, val dbm: Int, val freq: Int, val sec: String, val width: Int) {
    val band get() = if (freq < 3000) 2 else if (freq < 5925) 5 else 6
    val ch get() = chOf(freq)
}
data class Host(val ip: String, val name: String, val mac: String)

fun ip(i: Int) = "${i and 255}.${i shr 8 and 255}.${i shr 16 and 255}.${i shr 24 and 255}"
fun virt(b: String) = b.length > 1 && ((b[1].digitToIntOrNull(16) ?: 0) and 2) != 0
fun secOf(c: String) = when { "SAE" in c -> "WPA3"; "WPA2" in c -> "WPA2"; "WPA" in c -> "WPA"; "WEP" in c -> "WEP"; else -> "Abierta" }
fun widthMhz(w: Int) = when (w) { 0 -> 20; 1 -> 40; 2 -> 80; 3, 4 -> 160; else -> 20 }
fun q(d: Int) = (2 * (d + 100)).coerceIn(0, 100)
fun bandName(b: Int) = when (b) { 2 -> "2,4 GHz"; 5 -> "5 GHz"; else -> "6 GHz" }

fun cong(c: Int, b: Int, n: List<Net>): Double = n.filter { it.band == b }.sumOf { x ->
    val d = Math.abs(x.ch - c)
    val o = if (b == 2) (if (d <= 4) (5 - d) / 5.0 else 0.0) else (if (d <= 2) 1.0 else 0.0)
    o * maxOf(0, x.dbm + 100)
}

// ---------- Escaneo, conexión, red local ----------
@Suppress("DEPRECATION")
@SuppressLint("MissingPermission")
fun scan(wm: WifiManager): List<Net> {
    wm.startScan()
    return wm.scanResults.map {
        Net(it.SSID.ifBlank { "(oculta)" }, it.BSSID.uppercase(), it.level, it.frequency, secOf(it.capabilities), widthMhz(it.channelWidth))
    }.sortedByDescending { it.dbm }
}

@Suppress("DEPRECATION")
@SuppressLint("MissingPermission")
fun current(wm: WifiManager): List<Pair<String, String>> {
    val i = wm.connectionInfo; val d = wm.dhcpInfo
    return listOf(
        "SSID" to i.ssid.trim('"'), "BSSID (AP)" to (i.bssid ?: "n/d"),
        "Señal" to "${i.rssi} dBm", "Velocidad" to "${i.linkSpeed} Mbps",
        "Frecuencia" to "${i.frequency} MHz (canal ${chOf(i.frequency)})",
        "Tu IP" to ip(d.ipAddress), "Router / gateway" to ip(d.gateway),
        "Máscara" to ip(d.netmask), "DNS" to ip(d.dns1)
    )
}

fun connect(ctx: Context, n: Net, pass: String, onMsg: (String) -> Unit) {
    try {
        val b = WifiNetworkSpecifier.Builder().setSsid(n.ssid).setBssid(MacAddress.fromString(n.bssid.lowercase()))
        when (n.sec) { "WPA3" -> b.setWpa3Passphrase(pass); "WPA2", "WPA" -> b.setWpa2Passphrase(pass); else -> {} }
        val req = NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).setNetworkSpecifier(b.build()).build()
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
        onMsg("Conectando a ${n.ssid}…")
        cm.requestNetwork(req, object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { cm.bindProcessToNetwork(network); onMsg("Conectado a ${n.ssid} (${n.bssid})") }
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
    val arp = readArp()
    coroutineScope {
        (1..254).map { i -> async {
            val a = "$p.$i"
            if (alive(a)) {
                val n = try { InetAddress.getByName(a).canonicalHostName.takeIf { it != a } ?: "-" } catch (e: Exception) { "-" }
                Host(a, n, readArp()[a] ?: arp[a] ?: "n/d")
            } else null
        } }.awaitAll().filterNotNull()
    }
}

// ---------- UI ----------
class MainActivity : ComponentActivity() {
    override fun onCreate(s: Bundle?) { super.onCreate(s); setContent { MaterialTheme { App() } } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun App() {
    val ctx = LocalContext.current
    val wm = remember { ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager }
    var nets by remember { mutableStateOf(listOf<Net>()) }
    var hosts by remember { mutableStateOf(listOf<Host>()) }
    var info by remember { mutableStateOf(listOf<Pair<String, String>>()) }
    var tab by remember { mutableStateOf(0) }
    var band by remember { mutableStateOf(2) }
    var msg by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var sel by remember { mutableStateOf<Net?>(null) }
    val scope = rememberCoroutineScope()

    fun refresh() { try { nets = scan(wm); info = current(wm) } catch (e: Exception) { msg = "Error: ${e.message}" } }
    val perm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) refresh() else msg = "Falta el permiso de ubicación (Android lo exige para escanear WiFi)"
    }
    LaunchedEffect(Unit) {
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED) refresh()
        else perm.launch(Manifest.permission.ACCESS_FINE_LOCATION)
    }

    Scaffold(topBar = {
        Column {
            TopAppBar(title = { Text("WiFi Analyzer+Man") }, actions = { TextButton(onClick = { refresh() }) { Text("Escanear") } })
            ScrollableTabRow(selectedTabIndex = tab) {
                listOf("Redes", "Canales", "Análisis", "Conexión", "Equipos").forEachIndexed { i, t ->
                    Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t) })
                }
            }
        }
    }) { pad ->
        Column(Modifier.padding(pad).padding(8.dp)) {
            if (msg.isNotEmpty()) Text(msg, color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(4.dp))
            when (tab) {
                0 -> LazyColumn { items(nets) { n -> NetCard(n) { sel = n } } }
                1 -> Column(Modifier.verticalScroll(rememberScrollState())) {
                    Row { listOf(2, 5, 6).forEach { b -> FilterChip(selected = band == b, onClick = { band = b }, label = { Text(bandName(b)) }, modifier = Modifier.padding(end = 6.dp)) } }
                    Chart(nets, band)
                    Text("${nets.count { it.band == band }} redes en esta banda. La anchura de cada curva es el ancho de canal real.", fontSize = 12.sp)
                }
                2 -> Analisis(nets)
                3 -> Conexion(info, nets) { refresh() }
                4 -> Equipos(hosts, busy) {
                    busy = true
                    scope.launch {
                        try { val gw = current(wm).first { it.first == "Router / gateway" }.second.split(".").map { it.toInt() }
                            hosts = lan(gw[0] or (gw[1] shl 8) or (gw[2] shl 16) or (gw[3] shl 24)) } catch (e: Exception) { msg = "Error: ${e.message}" }
                        busy = false
                    }
                }
            }
        }
    }

    sel?.let { n ->
        var pw by remember { mutableStateOf("") }
        AlertDialog(onDismissRequest = { sel = null }, title = { Text(n.ssid) },
            text = { Column {
                Text("${n.bssid} · canal ${n.ch}\nSe conecta a este AP concreto (sirve para elegir router o repetidor). La conexión es solo para esta app; para usarla en todo el móvil usa Ajustes WiFi.", fontSize = 13.sp)
                if (n.sec != "Abierta") OutlinedTextField(value = pw, onValueChange = { pw = it }, label = { Text("Contraseña") })
            } },
            confirmButton = { TextButton(onClick = { connect(ctx, n, pw) { m -> msg = m }; sel = null }) { Text("Conectar") } },
            dismissButton = { TextButton(onClick = { sel = null }) { Text("Cancelar") } })
    }
}

@Composable
fun NetCard(n: Net, onClick: () -> Unit) {
    Card(Modifier.fillMaxWidth().padding(vertical = 3.dp).clickable { onClick() }) {
        Column(Modifier.padding(10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(n.ssid, fontWeight = FontWeight.Bold); Text("${n.dbm} dBm", fontSize = 13.sp)
            }
            LinearProgressIndicator(progress = { q(n.dbm) / 100f }, modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp))
            Text("${n.bssid} · canal ${n.ch} · ${bandName(n.band)} · ${n.width} MHz · ${n.sec}" + if (virt(n.bssid)) " · MAC virtual" else "", fontSize = 12.sp)
        }
    }
}

@Composable
fun Chart(nets: List<Net>, band: Int) {
    val tm = rememberTextMeasurer()
    val list = nets.filter { it.band == band }
    val (mn, mx) = when (band) { 2 -> -1 to 15; 5 -> 34 to 170; else -> -2 to 235 }
    val ticks = when (band) { 2 -> (1..13).toList(); 5 -> listOf(36, 44, 52, 60, 100, 116, 132, 149, 157, 165); else -> listOf(1, 49, 97, 145, 193, 233) }
    Canvas(Modifier.fillMaxWidth().height(280.dp)) {
        val w = size.width; val h = size.height - 24.dp.toPx()
        fun x(c: Float) = (c - mn) / (mx - mn) * w
        list.forEachIndexed { i, n ->
            val col = Color.hsv((i * 67 % 360).toFloat(), .7f, .85f)
            val half = n.width / 10f
            val ht = h * ((n.dbm + 100) / 70f).coerceIn(0.05f, 1f)
            val p = Path().apply { moveTo(x(n.ch - half), h); quadraticBezierTo(x(n.ch.toFloat()), h - 2 * ht, x(n.ch + half), h) }
            drawPath(p, col.copy(alpha = .25f)); drawPath(p, col, style = Stroke(3f))
            drawText(tm, n.ssid.take(10), Offset(x(n.ch.toFloat()) - 24f, h - ht - 32f), TextStyle(fontSize = 10.sp, color = col))
        }
        drawLine(Color.Gray, Offset(0f, h), Offset(w, h))
        ticks.forEach { t -> drawText(tm, "$t", Offset(x(t.toFloat()) - 10f, h + 4f), TextStyle(fontSize = 9.sp, color = Color.Gray)) }
    }
}

@Composable
fun Analisis(nets: List<Net>) {
    Column(Modifier.verticalScroll(rememberScrollState())) {
        for ((b, cands) in listOf(2 to listOf(1, 6, 11), 5 to listOf(36, 40, 44, 48, 149, 153, 157, 161, 165))) {
            val r = cands.map { it to cong(it, b, nets) }
            val best = r.minOf { it.second }; val mx = maxOf(1.0, r.maxOf { it.second })
            Card(Modifier.fillMaxWidth().padding(4.dp)) { Column(Modifier.padding(10.dp)) {
                Text("${bandName(b)}: canal recomendado ${r.first { it.second == best }.first}", fontWeight = FontWeight.Bold)
                r.forEach { (c, v) -> Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Can $c", Modifier.width(56.dp), fontSize = 12.sp)
                    LinearProgressIndicator(progress = { (v / mx).toFloat() }, modifier = Modifier.weight(1f))
                    Text(" ${v.toInt()}", fontSize = 12.sp)
                } }
                Text("Menos = menos interferencia (señal × solape).", fontSize = 11.sp)
            } }
        }
        val g = nets.groupBy { it.ssid }.filter { it.value.size > 1 && it.key != "(oculta)" }
        Card(Modifier.fillMaxWidth().padding(4.dp)) { Column(Modifier.padding(10.dp)) {
            Text("AP, router y repetidores", fontWeight = FontWeight.Bold)
            if (g.isEmpty()) Text("No hay SSID con varios BSSID.", fontSize = 12.sp)
            g.forEach { (s, l) ->
                Text("$s: ${l.size} BSSID", fontWeight = FontWeight.Bold, modifier = Modifier.padding(top = 6.dp))
                l.forEach { Text("${it.bssid} · can ${it.ch} · ${it.dbm} dBm" + if (virt(it.bssid)) " · MAC virtual: posible repetidor" else "", fontSize = 12.sp) }
                if (l.map { it.ch }.toSet().size > 1) Text("Canales distintos: típico de repetidor o mesh.", fontSize = 12.sp)
            }
            val o = nets.filter { it.sec == "Abierta" }
            if (o.isNotEmpty()) Text("⚠ Redes abiertas: " + o.joinToString { it.ssid }, modifier = Modifier.padding(top = 6.dp))
        } }
    }
}

@Composable
fun Conexion(info: List<Pair<String, String>>, nets: List<Net>, onRefresh: () -> Unit) {
    val ctx = LocalContext.current
    Column(Modifier.verticalScroll(rememberScrollState())) {
        Row {
            Button(onClick = onRefresh) { Text("Actualizar") }; Spacer(Modifier.width(8.dp))
            OutlinedButton(onClick = { ctx.startActivity(Intent(Settings.ACTION_WIFI_SETTINGS)) }) { Text("Ajustes WiFi") }
        }
        info.forEach { (k, v) -> Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.SpaceBetween) { Text(k, fontSize = 13.sp); Text(v, fontSize = 13.sp) } }
        val cur = nets.find { it.bssid == info.firstOrNull { it.first == "BSSID (AP)" }?.second?.uppercase() }
        if (cur != null) {
            val same = nets.filter { it.ssid == cur.ssid && it.bssid != cur.bssid }
            Card(Modifier.fillMaxWidth().padding(top = 8.dp)) { Column(Modifier.padding(10.dp)) {
                Text("Estás en: ${cur.bssid} (${bandName(cur.band)}, canal ${cur.ch})", fontWeight = FontWeight.Bold)
                if (virt(cur.bssid)) Text("MAC virtual: probablemente un repetidor o BSSID secundario.", fontSize = 12.sp)
                if (same.isNotEmpty()) Text("Otros puntos con el mismo SSID:\n" + same.joinToString("\n") { "${it.bssid} · can ${it.ch} · ${it.dbm} dBm" }, fontSize = 12.sp)
            } }
        }
    }
}

@Composable
fun Equipos(hosts: List<Host>, busy: Boolean, onScan: () -> Unit) {
    Column {
        Button(onClick = onScan, enabled = !busy) { Text(if (busy) "Buscando…" else "Buscar equipos de la red") }
        Text("Android 10+ oculta la MAC de otros equipos (aparece n/d). La banda 2,4/5 de cada equipo solo la muestra el router.", fontSize = 11.sp, modifier = Modifier.padding(vertical = 4.dp))
        LazyColumn { items(hosts) { h -> Card(Modifier.fillMaxWidth().padding(vertical = 3.dp)) { Column(Modifier.padding(10.dp)) {
            Text(h.ip, fontWeight = FontWeight.Bold); Text("${h.name} · ${h.mac}", fontSize = 12.sp)
        } } } }
    }
}

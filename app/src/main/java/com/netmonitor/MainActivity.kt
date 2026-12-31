package com.netmonitor

import android.Manifest
import android.content.Context
import android.net.*
import android.os.*
import androidx.activity.*
import androidx.activity.compose.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.*
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.*
import kotlinx.coroutines.*
import java.text.SimpleDateFormat
import java.util.*

val Cyan = Color(0xFF22D3EE)
val Blue = Color(0xFF3B82F6)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(SystemBarStyle.dark(0), SystemBarStyle.dark(0))
        setContent {
            MaterialTheme(darkColorScheme(primary = Cyan, secondary = Blue, background = Color(0xFF080D18),
                surface = Color(0xFF0E1422), surfaceVariant = Color(0xFF171E2D), secondaryContainer = Color(0xFF12344A))) { App() }
        }
    }
}

data class Rec(val time: Long, val kind: String, val down: Double?, val up: Double?, val ping: Double?)

fun load(c: Context) = c.getSharedPreferences("h", 0).getString("h", "")!!.lines().filter { it.isNotBlank() }.map {
    val p = it.split(";")
    Rec(p[0].toLong(), p[1], p[2].toDoubleOrNull(), p[3].toDoubleOrNull(), p[4].toDoubleOrNull())
}
fun store(c: Context, l: List<Rec>) = c.getSharedPreferences("h", 0).edit()
    .putString("h", l.joinToString("\n") { "${it.time};${it.kind};${it.down};${it.up};${it.ping}" }).apply()

fun f(v: Double?, unit: String) = if (v == null) "—" else String.format(Locale.FRANCE, "%.1f %s", v, unit)

@Composable
fun Panel(title: String, content: @Composable ColumnScope.() -> Unit) =
    Card(Modifier.fillMaxWidth(), shape = RoundedCornerShape(20.dp)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(title.uppercase(), color = Cyan, style = MaterialTheme.typography.labelLarge)
            content()
        }
    }

@Composable
fun Line(k: String, v: String) = Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween) {
    Text(k, Modifier.weight(1f), color = Color.Gray)
    Text(v, Modifier.weight(1f))
}

@Composable
fun Gauge(fraction: Float, big: String, small: String) {
    val a by animateFloatAsState(fraction.coerceIn(0f, 1f), tween(600), label = "gauge")
    Box(Modifier.fillMaxWidth().height(230.dp), Alignment.Center) {
        Canvas(Modifier.size(210.dp)) {
            val s = Stroke(16.dp.toPx(), cap = StrokeCap.Round)
            drawArc(Color(0xFF1E293B), 135f, 270f, false, style = s)
            drawArc(Brush.linearGradient(listOf(Blue, Cyan)), 135f, 270f * a, false, style = s)
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(big, style = MaterialTheme.typography.displaySmall)
            Text(small, color = Color.Gray)
        }
    }
}

@Composable
fun Chart(title: String, values: List<Double>) = Panel(title) {
    val grow by animateFloatAsState(if (values.isEmpty()) 0f else 1f, tween(900), label = "chart")
    if (values.isEmpty()) Text("Aucune mesure pour l’instant") else {
        val max = values.max().coerceAtLeast(1.0)
        Text("Max : ${f(max, "")}", color = Color.Gray)
        Canvas(Modifier.fillMaxWidth().height(100.dp)) {
            val pts = values.mapIndexed { i, v ->
                Offset(if (values.size == 1) size.width / 2 else size.width * i / (values.size - 1),
                    size.height * (1f - (v / max).toFloat() * grow))
            }
            pts.zipWithNext().forEach { (a, b) -> drawLine(Cyan, a, b, 3.dp.toPx()) }
            pts.forEach { drawCircle(Blue, 4.dp.toPx(), it) }
        }
    }
}

@Composable
fun Tool(title: String, hint: String, run: suspend (String) -> String) = Panel(title) {
    var input by remember { mutableStateOf(hint) }
    var out by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    OutlinedTextField(input, { input = it }, Modifier.fillMaxWidth(), singleLine = true)
    Button({ busy = true; scope.launch { out = run(input.trim()); busy = false } }, enabled = !busy) { Text("Lancer") }
    if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
    if (out.isNotEmpty()) Text(out)
}

@Composable
fun App() {
    val c = LocalContext.current
    val scope = rememberCoroutineScope()
    var tab by remember { mutableIntStateOf(0) }
    var info by remember { mutableStateOf(netInfo(c)) }
    var lat by remember { mutableStateOf<Double?>(null) }
    var ip by remember { mutableStateOf("Non vérifiée") }
    var history by remember { mutableStateOf(load(c)) }
    var down by remember { mutableStateOf<Double?>(null) }
    var up by remember { mutableStateOf<Double?>(null) }
    var testPing by remember { mutableStateOf<Double?>(null) }
    var phase by remember { mutableStateOf("Prêt") }
    var progress by remember { mutableFloatStateOf(0f) }
    var live by remember { mutableDoubleStateOf(0.0) }
    var busy by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf(false) }
    val events = remember { mutableStateListOf<String>() }
    fun add(r: Rec) { history = (history + r).takeLast(200); store(c, history) }
    val clock = remember { SimpleDateFormat("dd/MM HH:mm:ss", Locale.FRANCE) }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { info = netInfo(c) }
    DisposableEffect(Unit) {
        val cm = c.getSystemService(ConnectivityManager::class.java)
        val cb = object : ConnectivityManager.NetworkCallback() {
            fun log(s: String) { events.add(0, "${clock.format(Date())}  $s"); if (events.size > 30) events.removeAt(events.lastIndex) }
            override fun onAvailable(network: Network) { ip = "Non vérifiée"; log("Réseau disponible") }
            override fun onLost(network: Network) { ip = "Non vérifiée"; lat = null; log("Réseau perdu"); info = netInfo(c) }
        }
        cm.registerDefaultNetworkCallback(cb, Handler(Looper.getMainLooper()))
        onDispose { cm.unregisterNetworkCallback(cb) }
    }
    LaunchedEffect(Unit) { while (true) { info = netInfo(c); lat = latency(); delay(5000) } }

    val tabs = listOf("Dashboard" to Icons.Default.Dashboard, "Speed" to Icons.Default.Speed,
        "Network" to Icons.Default.Wifi, "Tools" to Icons.Default.Build, "History" to Icons.Default.History)
    Scaffold(bottomBar = {
        NavigationBar {
            tabs.forEachIndexed { i, (name, icon) ->
                NavigationBarItem(tab == i, { tab = i }, { Icon(icon, name) }, label = { Text(name, maxLines = 1) })
            }
        }
    }) { pad ->
        key(tab) {
            Column(Modifier.padding(pad).fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(tabs[tab].first, style = MaterialTheme.typography.headlineMedium)
                when (tab) {
                    0 -> {
                        val score = lat?.let { (100 - (it - 20) / 3).coerceIn(0.0, 100.0).toInt() }
                        Gauge((score ?: 0) / 100f, score?.toString() ?: "—", when {
                            score == null -> "Latence non mesurée"
                            score >= 80 -> "Excellente réactivité"
                            score >= 50 -> "Réactivité correcte"
                            else -> "Réactivité faible"
                        })
                        val last = history.lastOrNull { it.kind == "speed" }
                        Panel("En direct") {
                            Line("Internet", if (info.online) "Connecté" else "Non validé")
                            Line("Latence TCP", f(lat, "ms"))
                            info.rows.filter { it.first in listOf("Type", "Nom Wi-Fi", "IP locale", "Opérateur") }.forEach { Line(it.first, it.second) }
                            Line("IP publique", ip)
                            Button({ ip = "Vérification…"; scope.launch { ip = publicIp() } }) { Text("Vérifier l’IP publique") }
                        }
                        Panel("Dernier test de débit") {
                            Line("Descendant", f(last?.down, "Mbps"))
                            Line("Montant", f(last?.up, "Mbps"))
                            Line("Date", last?.let { clock.format(Date(it.time)) } ?: "Aucun test")
                        }
                    }
                    1 -> {
                        Gauge(progress, f(live, ""), "Mbps · $phase")
                        Button({
                            busy = true
                            scope.launch {
                                down = null; up = null; live = 0.0; progress = 0f
                                phase = "Latence"; testPing = latency()
                                phase = "Téléchargement"; down = speed(false) { p, v -> progress = p; live = v }
                                phase = "Envoi"; progress = 0f; live = 0.0; up = speed(true) { p, v -> progress = p; live = v }
                                phase = if (down == null || up == null) "Test incomplet (erreur réseau)" else "Terminé"
                                if (down != null || up != null) add(Rec(System.currentTimeMillis(), "speed", down, up, testPing))
                                busy = false
                            }
                        }, Modifier.fillMaxWidth(), enabled = !busy) { Text(if (busy) "Test en cours…" else "Démarrer le test") }
                        Panel("Résultats") {
                            Line("Téléchargement", f(down, "Mbps"))
                            Line("Envoi", f(up, "Mbps"))
                            Line("Latence", f(testPing, "ms"))
                        }
                        Text("Serveurs Cloudflare, 4 flux, environ 8 s par sens. Peut consommer beaucoup de données mobiles.", color = Color.Gray)
                        Chart("Téléchargements (Mbps)", history.mapNotNull { it.down }.takeLast(20))
                    }
                    2 -> {
                        Panel("Réseau actif") { if (info.rows.isEmpty()) Text("Aucune connexion") else info.rows.forEach { Line(it.first, it.second) } }
                        Button({ permission.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION)) }) {
                            Text("Autoriser la lecture du nom Wi-Fi")
                        }
                        Text("Activez aussi la localisation du téléphone. En cas de refus répété, passez par les réglages Android.", color = Color.Gray)
                    }
                    3 -> {
                        Tool("Ping (ICMP)", "1.1.1.1") { h ->
                            val (out, avg) = ping(h)
                            if (avg != null) add(Rec(System.currentTimeMillis(), "ping", null, null, avg))
                            out
                        }
                        Tool("Recherche DNS", "example.com") { dns(it) }
                        Tool("Disponibilité d’un site", "example.com") { site(it) }
                        Panel("Changements de connexion") { if (events.isEmpty()) Text("Aucun événement") else events.forEach { Text(it) } }
                        Button({ tab = 2 }) { Text("Détails du réseau") }
                    }
                    else -> {
                        Chart("Descendant (Mbps)", history.mapNotNull { it.down }.takeLast(20))
                        Chart("Montant (Mbps)", history.mapNotNull { it.up }.takeLast(20))
                        Chart("Latence et ping (ms)", history.mapNotNull { it.ping }.takeLast(20))
                        OutlinedButton({
                            if (confirm) { history = emptyList(); store(c, history) }
                            confirm = !confirm
                        }, enabled = history.isNotEmpty()) { Text(if (confirm) "Confirmer la suppression" else "Supprimer l’historique") }
                        history.asReversed().forEach {
                            Panel(clock.format(Date(it.time))) {
                                if (it.kind == "speed") Text("↓ ${f(it.down, "Mbps")}   ↑ ${f(it.up, "Mbps")}")
                                Text("${if (it.kind == "ping") "Ping" else "Latence"} : ${f(it.ping, "ms")}")
                            }
                        }
                    }
                }
            }
        }
    }
}

package com.netmonitor

import android.content.Context
import android.net.*
import android.net.wifi.WifiManager
import android.os.Build
import android.telephony.TelephonyManager
import kotlinx.coroutines.*
import java.net.*
import java.util.concurrent.atomic.AtomicLong

data class NetInfo(val type: String, val online: Boolean, val rows: List<Pair<String, String>>)

@Suppress("DEPRECATION")
fun netInfo(c: Context): NetInfo {
    val cm = c.getSystemService(ConnectivityManager::class.java)
    val n = cm.activeNetwork
    val caps = cm.getNetworkCapabilities(n) ?: return NetInfo("Hors ligne", false, emptyList())
    val lp = cm.getLinkProperties(n)
    val wifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    val cell = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)
    val type = if (wifi) "Wi-Fi" else if (cell) "Données mobiles" else "Autre"
    val rows = mutableListOf(
        "Type" to type,
        "VPN" to if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) "Oui" else "Non",
        "IP locale" to (lp?.linkAddresses?.map { it.address }?.filter { !it.isLoopbackAddress }
            ?.sortedBy { it !is Inet4Address }?.firstOrNull()?.hostAddress ?: "Indisponible"),
        "Passerelle" to (lp?.routes?.firstOrNull { it.isDefaultRoute && it.gateway?.isAnyLocalAddress == false }
            ?.gateway?.hostAddress ?: "Indisponible"),
        "DNS" to (lp?.dnsServers?.joinToString("\n") { it.hostAddress ?: "" } ?: "Indisponible"),
        "Interface" to (lp?.interfaceName ?: "Indisponible"),
        "Capacité estimée par Android" to "↓ ${caps.linkDownstreamBandwidthKbps / 1000} / ↑ ${caps.linkUpstreamBandwidthKbps / 1000} Mbps"
    )
    if (wifi) {
        val w = c.applicationContext.getSystemService(WifiManager::class.java).connectionInfo
        val ssid = w.ssid?.trim('"')
        rows += "Nom Wi-Fi" to if (ssid == null || ssid == "<unknown ssid>") "Indisponible (localisation requise)" else ssid
        if (w.frequency > 0) rows += "Fréquence" to "${w.frequency} MHz"
        if (w.rssi > -127) rows += "Signal" to "${w.rssi} dBm"
        if (w.linkSpeed > 0) rows += "Vitesse de liaison" to "${w.linkSpeed} Mbps"
    }
    if (cell) {
        val t = c.getSystemService(TelephonyManager::class.java)
        rows += "Opérateur" to t.networkOperatorName.ifBlank { "Indisponible" }
        rows += "Itinérance" to if (t.isNetworkRoaming) "Oui" else "Non"
        if (Build.VERSION.SDK_INT >= 29 && caps.signalStrength != Int.MIN_VALUE) rows += "Signal" to "${caps.signalStrength} dBm"
    }
    return NetInfo(type, caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED), rows)
}

/** Latence = durée d'ouverture d'une connexion TCP vers 1.1.1.1:443. */
suspend fun latency(): Double? = withContext(Dispatchers.IO) {
    runCatching {
        Socket().use { s ->
            val t = System.nanoTime()
            s.connect(InetSocketAddress("1.1.1.1", 443), 3000)
            (System.nanoTime() - t) / 1e6
        }
    }.getOrNull()
}

private const val BASE = "https://speed.cloudflare.com"
private fun open(url: String) = (URL(url).openConnection() as HttpURLConnection).apply {
    connectTimeout = 5000; readTimeout = 8000; useCaches = false
}

suspend fun publicIp(): String = withContext(Dispatchers.IO) {
    runCatching {
        open("$BASE/cdn-cgi/trace").inputStream.bufferedReader().readLines()
            .first { it.startsWith("ip=") }.drop(3)
    }.getOrDefault("Indisponible")
}

/** 4 flux parallèles pendant 8 s. Renvoie des Mbps, ou null si rien n'a été transféré. */
suspend fun speed(upload: Boolean, progress: (Float, Double) -> Unit): Double? = coroutineScope {
    val bytes = AtomicLong()
    val start = System.nanoTime()
    fun elapsed() = (System.nanoTime() - start) / 1e9
    val jobs = List(4) {
        launch(Dispatchers.IO) {
            val buf = ByteArray(if (upload) 262144 else 32768)
            while (isActive && elapsed() < 8) {
                val ok = runCatching {
                    if (upload) {
                        val h = open("$BASE/__up")
                        h.doOutput = true
                        h.setFixedLengthStreamingMode(buf.size)
                        h.outputStream.use { it.write(buf) }
                        check(h.responseCode == 200)
                        h.inputStream.use { it.readBytes() }
                        bytes.addAndGet(buf.size.toLong())
                    } else {
                        val h = open("$BASE/__down?bytes=25000000")
                        check(h.responseCode == 200)
                        h.inputStream.use { input ->
                            while (isActive && elapsed() < 8) {
                                val read = input.read(buf)
                                if (read < 0) break
                                bytes.addAndGet(read.toLong())
                            }
                        }
                    }
                }.isSuccess
                if (!ok) delay(500)
            }
        }
    }
    while (jobs.any { it.isActive }) {
        delay(200)
        progress((elapsed() / 8).toFloat().coerceAtMost(1f), bytes.get() * 8 / elapsed() / 1e6)
    }
    if (bytes.get() == 0L) null else bytes.get() * 8 / elapsed() / 1e6
}

suspend fun ping(host: String): Pair<String, Double?> = withContext(Dispatchers.IO) {
    runCatching {
        require(host.isNotBlank() && !host.startsWith("-"))
        val p = ProcessBuilder("/system/bin/ping", "-c", "4", "-W", "2", host).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        out to Regex("= [\\d.]+/([\\d.]+)/").find(out)?.groupValues?.get(1)?.toDouble()
    }.getOrElse { "Ping impossible : ${it.message}" to null }
}

suspend fun dns(host: String): String = withContext(Dispatchers.IO) {
    runCatching { InetAddress.getAllByName(host).joinToString("\n") { it.hostAddress ?: "" } }
        .getOrElse { "Échec DNS : ${it.message}" }
}

suspend fun site(input: String): String = withContext(Dispatchers.IO) {
    runCatching {
        val h = open(if ("://" in input) input else "https://$input")
        val t = System.currentTimeMillis()
        val code = h.responseCode
        h.disconnect()
        "Réponse HTTP $code en ${System.currentTimeMillis() - t} ms\n" +
            if (code < 400) "Site disponible" else "Le serveur répond avec une erreur"
    }.getOrElse { "Site injoignable : ${it.message}" }
}

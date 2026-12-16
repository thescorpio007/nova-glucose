package com.nova.glucose

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.admin.DevicePolicyManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

/**
 * 🔀 Always online (Wi-Fi ↔ mobile data).
 *  1. Patient's phone: Android's own "avoid bad Wi-Fi" + "mobile data always active" switched on (ADB secure-settings permission),
 *     so every app (LibreLink too) moves to mobile data when the Wi-Fi has no internet.
 *  2. Patient's phone (device owner): a watchdog tests the real internet on Wi-Fi and on mobile data every 10 s; when the Wi-Fi has had
 *     no internet for 30 s and mobile data works, that Wi-Fi network is disconnected (others can still connect) and retested every 15 min.
 *  3. Every phone: Nova's own traffic (readings, family sync, alarms, AI) is bound to whichever network really has internet.
 * The family gets a short note at each switch. Mobile data can't be switched on by an app: its switch stays locked (device owner)
 * and the parents are warned if it is off. Never connects to an open Wi-Fi.
 */
object NetLive {
    private const val ON = "nl_on"
    private const val BAD_AFTER = 30_000L
    private const val RETEST = 15 * 60_000L
    private const val NOTE = 7973
    private var thread: HandlerThread? = null
    private var h: Handler? = null
    private var app: Context? = null
    private var bound: Network? = null
    private var cellCb: ConnectivityManager.NetworkCallback? = null
    @Volatile var wifiOk: Boolean? = null; @Volatile var cellOk: Boolean? = null
    private var wifiBadSince = 0L
    private var lastProbe = 0L
    private val probes = HashMap<String, Pair<Long, Boolean>>()

    fun on(c: Context) = Store(c).raw.getBoolean(ON, true)
    fun setOn(c: Context, v: Boolean) { Store(c).raw.edit().putBoolean(ON, v).apply(); if (!v) restore(c); ErrorLog.e("Network", "always online ${if (v) "on" else "off"}") }

    // ------------------------------------------------------------------ start / stop (MonitorService)
    fun start(c: Context) {
        if (thread != null) return
        app = c.applicationContext
        thread = HandlerThread("netlive").apply { start() }
        h = Handler(thread!!.looper)
        h!!.post(loop)
    }
    fun stop() { h?.removeCallbacksAndMessages(null); thread?.quitSafely(); thread = null; h = null }

    private val loop = object : Runnable {
        override fun run() {
            val c = app ?: return
            val st = Store(c)
            try { tick(c) } catch (e: Exception) { ErrorLog.e("Network", "always online: ${e.javaClass.simpleName}") }
            h?.postDelayed(this, if (st.isPatient) 10_000L else 20_000L)
        }
    }

    // ------------------------------------------------------------------ the check
    private fun cm(c: Context) = c.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private fun nets(c: Context, t: Int): List<Pair<Network, NetworkCapabilities>> = try {
        cm(c).allNetworks.mapNotNull { n -> cm(c).getNetworkCapabilities(n)?.let { n to it } }.filter { it.second.hasTransport(t) && it.second.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) }
    } catch (_: Exception) { emptyList() }

    // ------------------------------------------------------------------ quality (response time, lost tests, speed)
    const val SLOW_MS = 1000L            // response time above 1 s for 1 min = bad
    const val LOST_MAX = 3               // 3 lost tests out of the last 12 = bad
    const val MIN_MBS = 0.3              // speed below 0.3 MB/s on 2 tests in a row = bad
    class Sample(val ts: Long, val ok: Boolean, val ms: Long)
    private val hist = HashMap<String, ArrayDeque<Sample>>()
    @Volatile var wifiMbs: Double? = null
    private var slowSpeeds = 0
    private var lastSpeed = 0L
    @Volatile var why: String = ""

    private fun add(key: String, s: Sample) { val q = hist.getOrPut(key) { ArrayDeque() }; q.addLast(s); while (q.size > 12) q.removeFirst() }
    fun samples(key: String): List<Sample> = hist[key]?.toList() ?: emptyList()
    fun lost(key: String) = samples(key).count { !it.ok }
    fun medianMs(key: String): Long? = samples(key).filter { it.ok }.map { it.ms }.sorted().let { if (it.isEmpty()) null else it[it.size / 2] }
    private fun resetWifi() { hist.remove("w"); slowSpeeds = 0; wifiMbs = null; lastSpeed = 0L }

    /** The Wi-Fi the phone really uses: the active one first; a second background Wi-Fi link that apps may not use (EPERM) is skipped. */
    private val blocked = HashMap<String, Long>()
    private fun wifiNet(c: Context): Pair<Network, NetworkCapabilities>? {
        val all = nets(c, NetworkCapabilities.TRANSPORT_WIFI)
        val act = try { cm(c).activeNetwork } catch (_: Exception) { null }
        val now = System.currentTimeMillis()
        // only the second Wi-Fi link (not usable by apps) left → treat Wi-Fi as not connected
        return all.sortedBy { if (it.first == act) 0 else 1 }.firstOrNull { (blocked[it.first.toString()] ?: 0L) < now }
    }

    /** One test through this network: an empty Google "204" page; records success and response time. */
    private fun probe(key: String, n: Network): Boolean {
        val now = System.currentTimeMillis()
        probes[key]?.let { if (now - it.first < 8_000L) return it.second }
        val t0 = System.currentTimeMillis()
        val ok = try {
            val u = n.openConnection(URL("https://www.google.com/generate_204")) as HttpURLConnection
            u.connectTimeout = 5000; u.readTimeout = 5000; u.useCaches = false; u.instanceFollowRedirects = false
            val code = u.responseCode; u.disconnect(); code == 204
        } catch (e: Exception) {
            if ((e.message ?: "").contains("EPERM")) {         // this Wi-Fi link isn't usable by apps: skip it for 10 min, don't count a lost test
                val first = !blocked.containsKey(n.toString())
                blocked[n.toString()] = now + 10 * 60_000L; probes.remove(key)
                if (first) ErrorLog.e("Network", "Wi-Fi link $n not usable by apps (second Wi-Fi link) → skipped")
                return true
            }
            false
        }
        probes[key] = now to ok
        add(key, Sample(now, ok, System.currentTimeMillis() - t0))
        return ok
    }

    /** Wi-Fi only: ~200 KB download every 5 min (no mobile data used). */
    private fun speed(n: Network) {
        val now = System.currentTimeMillis(); if (now - lastSpeed < 5 * 60_000L) return
        lastSpeed = now
        val mbs = try {
            val u = n.openConnection(URL("https://speed.cloudflare.com/__down?bytes=200000")) as HttpURLConnection
            u.connectTimeout = 8000; u.readTimeout = 15000; u.useCaches = false
            val t0 = System.nanoTime(); var total = 0L
            u.inputStream.use { ins -> val buf = ByteArray(16384); while (true) { val r = ins.read(buf); if (r < 0) break; total += r } }
            u.disconnect()
            val sec = (System.nanoTime() - t0) / 1e9
            if (total < 50_000 || sec <= 0) null else total / sec / 1_000_000.0
        } catch (_: Exception) { null }
        if (mbs == null) return
        wifiMbs = mbs
        slowSpeeds = if (mbs < MIN_MBS) slowSpeeds + 1 else 0
    }

    /** Why the Wi-Fi is bad right now, or "" when it is fine. */
    private fun wifiBad(now: Long): String {
        if (wifiOk == false && wifiBadSince > 0 && now - wifiBadSince >= BAD_AFTER) return L.s("no internet")
        val s = samples("w")
        if (!measurable("w")) return ""            // safety rule: never call a Wi-Fi bad because Nova can't measure it (Android confirms internet)
        val lastMin = s.filter { now - it.ts <= 65_000L }
        if (lastMin.size >= 3 && lastMin.all { !it.ok || it.ms > SLOW_MS }) {
            val m = lastMin.filter { it.ok }.map { it.ms }.sorted().let { if (it.isEmpty()) null else it[it.size / 2] }
            return L.s("too slow (response {0})").replace("{0}", if (m == null) "—" else "%.1f s".format(java.util.Locale.US, m / 1000.0))
        }
        if (s.size >= 6 && s.count { !it.ok } >= LOST_MAX) return L.s("losing data ({0}/{1} tests lost)").replace("{0}", "${s.count { !it.ok }}").replace("{1}", "${s.size}")
        if (slowSpeeds >= 2) return L.s("too slow ({0} MB/s)").replace("{0}", "%.2f".format(java.util.Locale.US, wifiMbs ?: 0.0))
        return ""
    }

    /** Mobile data is usable and not worse than the bad Wi-Fi. */
    private fun cellBetter(): Boolean {
        if (cellOk != true) return false
        val c = samples("c"); if (c.size >= 3 && c.count { !it.ok } >= LOST_MAX) return false
        val cm = medianMs("c") ?: return true
        return cm <= SLOW_MS * 2
    }

    /** Nova's tests can measure this network (at least one test got through recently). */
    fun measurable(key: String): Boolean { val s = samples(key); return s.size < 6 || s.any { it.ok } }

    /** Route + remembered Wi-Fi networks, for the connection card. */
    fun routeLine(c: Context): String {
        val cur = curSsid(c)?.first
        val m = mem(c)
        return if (cur != null && m[cur]?.st != "slow" && m[cur]?.st != "none") L.s("Route: Wi-Fi '{0}'").replace("{0}", cur)
            else L.s("Route: mobile data") + (m.values.firstOrNull { it.st != "good" }?.let { " (" + L.s("Wi-Fi '{0}' {1}").replace("{0}", it.ssid).replace("{1}", it.why.ifBlank { it.st }) + ")" } ?: "")
    }
    fun netLines(c: Context): List<String> {
        val tf = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())
        return mem(c).values.map { n ->
            (when (n.st) { "good" -> "✓"; "slow" -> "🐢"; "none" -> "✗"; else -> "?" }) + " " + n.ssid +
                (n.mbs?.let { " · " + "%.2f MB/s".format(java.util.Locale.US, it) } ?: "") +
                (if (n.st != "good" && n.next > 1) " · " + L.s("retest {0}").replace("{0}", tf.format(java.util.Date(n.next))) else "") +
                (if (n.ok1 == 1) " · " + L.s("1st test good, confirming") else "")
        }
    }

    fun qualityLine(key: String): String {
        val s = samples(key); if (s.isEmpty()) return "—"
        if (!measurable(key)) return L.s("quality can't be measured on this network (Android confirms internet ✓)")
        val m = medianMs(key)
        return L.s("response {0}").replace("{0}", if (m == null) "—" else "$m ms") + " · " + L.s("lost {0}/{1}").replace("{0}", "${lost(key)}").replace("{1}", "${s.size}") +
            (if (key == "w") wifiMbs?.let { " · " + "%.1f MB/s".format(java.util.Locale.US, it) } ?: "" else "")
    }

    /** 🔬 Connector tool: tests the Wi-Fi (and data) several ways and shows the exact error of each. */
    fun diagnose(c: Context): String {
        val sb = StringBuilder()
        fun t(name: String, f: () -> String) {
            val t0 = System.currentTimeMillis()
            val r = try { "✓ " + f() } catch (e: Throwable) { "✗ ${e.javaClass.simpleName}: ${e.message?.take(160)}" }
            sb.append("  $name (${System.currentTimeMillis() - t0} ms): $r\n")
        }
        fun http(n: Network?, url: String): String {
            val u = (if (n != null) n.openConnection(URL(url)) else URL(url).openConnection()) as HttpURLConnection
            u.connectTimeout = 6000; u.readTimeout = 6000; u.useCaches = false; u.instanceFollowRedirects = false
            val code = u.responseCode; u.disconnect(); return "HTTP $code"
        }
        val cmm = cm(c)
        sb.append("active network: ${cmm.activeNetwork} · bound: ${cmm.boundNetworkForProcess} · restrict background: ${try { cmm.restrictBackgroundStatus } catch (_: Exception) { "?" }}\n")
        for ((label, tr) in listOf("Wi-Fi" to NetworkCapabilities.TRANSPORT_WIFI, "Mobile data" to NetworkCapabilities.TRANSPORT_CELLULAR)) {
            val nn = nets(c, tr).firstOrNull()
            if (nn == null) { sb.append("$label: not connected\n"); continue }
            val (n, cap) = nn
            val lp = try { cmm.getLinkProperties(n) } catch (_: Exception) { null }
            sb.append("$label $n · validated ${cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)} · captive ${cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)}" +
                " · not-metered ${cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)} · down ${cap.linkDownstreamBandwidthKbps} kbps" +
                (if (Build.VERSION.SDK_INT >= 28 && lp != null) " · private DNS ${lp.isPrivateDnsActive} ${lp.privateDnsServerName ?: ""}" else "") +
                " · DNS ${lp?.dnsServers?.joinToString(",") { it.hostAddress ?: "" }}\n")
            t("DNS www.google.com") { n.getAllByName("www.google.com").joinToString(",") { it.hostAddress ?: "" } }
            t("https google 204") { http(n, "https://www.google.com/generate_204") }
            t("http gstatic 204") { http(n, "http://connectivitycheck.gstatic.com/generate_204") }
            t("https cloudflare") { http(n, "https://speed.cloudflare.com/__down?bytes=1000") }
            t("socket 8.8.8.8:443") { n.socketFactory.createSocket().use { s -> s.connect(java.net.InetSocketAddress("8.8.8.8", 443), 5000); "connected" } }
        }
        t("default route https google 204") { http(null, "https://www.google.com/generate_204") }
        sb.append("quality now: Wi-Fi ${qualityLine("w")} · data ${qualityLine("c")} · bad: ${why.ifBlank { "no" }}")
        return sb.toString()
    }

    private var goodSince = 0L

    /** Her phone on Wi-Fi, no new reading for 5 min, while LibreLink still reaches the sensor → the Wi-Fi isn't carrying the uploads. */
    private fun uploadGap(c: Context, now: Long): Boolean {
        val st = Store(c)
        if (st.lastTs <= 0 || now - st.lastTs < 5 * 60_000L || now - st.lastTs > 6 * 3600_000L) return false
        val sensorLost = st.raw.getString("ll_last_kind", "") == "stale" && now - st.raw.getLong("ll_last_ts", 0L) < 15 * 60_000L
        if (sensorLost) return false                                   // that's Bluetooth / distance, not internet
        val warm = try { Sensor.warmingUp(c) } catch (_: Exception) { false }
        return !warm
    }

    private fun tick(c: Context) {
        val st = Store(c)
        val on = on(c)
        val wifi = wifiNet(c)
        val cell = nets(c, NetworkCapabilities.TRANSPORT_CELLULAR).firstOrNull()
        val patient = st.isPatient && on
        val now = System.currentTimeMillis()
        if (patient) { system(c); keepCell(c, true) }
        if (wifi == null) resetWifi()
        // Wi-Fi and data: Android's own validation + our own tests (response time, lost tests, speed) — every phone (4a)
        // Android's own check decides "internet yes/no"; Nova's tests only judge quality, and only when they can measure this Wi-Fi
        wifiOk = wifi?.let { (n, cap) -> if (on) probe("w", n); cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) }
        cellOk = cell?.let { (n, cap) -> val p = on && probe("c", n); cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) || p }
        if (on && wifi != null && wifiOk == true) speed(wifi.first)
        if (wifi != null && wifiOk == false) { if (wifiBadSince == 0L) wifiBadSince = now } else wifiBadSince = 0L
        why = if (on && wifi != null) wifiBad(now) else ""
        val bad = wifi != null && (wifiOk == false || why.isNotBlank())
        // 3. Nova's own traffic on the better network (every phone)
        val target: Network? = when {
            !on -> null
            !bad -> null                                                       // normal: let Android choose
            cell != null && (cellOk == true && (wifiOk == false || cellBetter())) -> cell.first
            else -> null
        }
        if (target != bound) {
            try { cm(c).bindProcessToNetwork(target) } catch (_: Exception) { }
            bound = target
            ErrorLog.e("Network", if (target != null) "Nova's own traffic moved to mobile data (Wi-Fi ${why.ifBlank { L.s("no internet") }})" else "Nova's own traffic back on the phone's normal network")
        }
        if (!patient) return
        glucoseFirst(c, wifi, now)
        mobileDataCheck(c)
    }

    // ------------------------------------------------------------------ 🩸 "Glucose first" — one decision engine (her phone)
    // Each Wi-Fi is remembered as good / slow / none (no internet). Only proven-good Wi-Fi is used; slow or no-internet Wi-Fi is
    // avoided (disconnected, device owner) and retested every 2 h with a quick 30-s test (one speed test). Readings not arriving for
    // 5 min while LibreLink still has the sensor → that Wi-Fi is avoided at once. Daily data used up → slow Wi-Fi is allowed again.
    const val RETEST_EVERY = 2 * 3600_000L
    private const val EVAL_MS = 45_000L
    private const val CONFIRM_MS = 20 * 60_000L
    class NetMem(val ssid: String, var st: String, var mbs: Double?, var ts: Long, var id: Int, var next: Long, var why: String, var ok1: Int = 0)
    fun mem(c: Context): MutableMap<String, NetMem> {
        val o = try { JSONObject(Store(c).raw.getString("nl_nets", "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
        val m = linkedMapOf<String, NetMem>()
        o.keys().forEach { k -> val j = o.getJSONObject(k); m[k] = NetMem(k, j.optString("st"), if (j.has("mbs")) j.optDouble("mbs") else null, j.optLong("ts"), j.optInt("id", -1), j.optLong("next"), j.optString("why"), j.optInt("ok1", 0)) }
        return m
    }
    private fun save(c: Context, m: Map<String, NetMem>) {
        val o = JSONObject(); m.values.forEach { n -> o.put(n.ssid, JSONObject().put("st", n.st).apply { n.mbs?.let { put("mbs", it) } }.put("ts", n.ts).put("id", n.id).put("next", n.next).put("why", n.why).put("ok1", n.ok1)) }
        Store(c).raw.edit().putString("nl_nets", o.toString()).putString("nl_bad_ssid", m.values.filter { it.st != "good" }.joinToString(", ") { it.ssid }).apply()
    }
    /** "Try this Wi-Fi again" (Settings). */
    fun tryAgain(c: Context, ssid: String) { val m = mem(c); m[ssid]?.let { it.next = 1L; save(c, m) }; ErrorLog.e("Network", "Wi-Fi '$ssid': try again (asked)") }

    private var evalSsid = ""; private var evalStart = 0L; private var pendingSsid = ""; private var pendingUntil = 0L

    @Suppress("DEPRECATION", "MissingPermission")
    private fun curSsid(c: Context): Pair<String, Int>? = try {
        val i = (c.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).connectionInfo
        val s = i?.ssid?.trim('"'); if (s.isNullOrBlank() || s == "<unknown ssid>") null else s to (i.networkId)
    } catch (_: Exception) { null }

    private fun usedUp(c: Context): Boolean = try {
        val g = DataPlan.gb(c); val u = Store(c).raw.getString("plan_used", "")?.toDoubleOrNull()
        DataPlan.on(c) && g > 0 && u != null && u >= g && Store(c).raw.getLong("plan_used_ps", 0L) == DataPlan.periodStart(c)
    } catch (_: Exception) { false }

    @Suppress("DEPRECATION")
    private fun setAllowed(c: Context, id: Int, allow: Boolean): Boolean {
        if (id < 0 || !Net.owner(c)) return false
        val wm = c.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        return try { if (allow) wm.enableNetwork(id, false) else (wm.disableNetwork(id) or wm.disconnect()) } catch (_: Exception) { false }
    }

    private fun glucoseFirst(c: Context, wifi: Pair<Network, NetworkCapabilities>?, now: Long) {
        val m = mem(c)
        // one-time move from the old rules: a Wi-Fi the old watchdog disabled is remembered as slow (so it gets retested)
        val oldId = Store(c).raw.getInt("nl_bad_id", -1); val oldSsid = Store(c).raw.getString("nl_bad_ssid", "").orEmpty()
        if (m.isEmpty() && oldId >= 0 && oldSsid.isNotBlank() && !oldSsid.contains(",")) {
            m[oldSsid] = NetMem(oldSsid, "slow", null, now, oldId, now + RETEST_EVERY, L.s("too slow")); Store(c).raw.edit().putInt("nl_bad_id", -1).apply(); save(c, m)
        }
        val upGone = usedUp(c)
        // daily data used up → slow Wi-Fi allowed again (better than nothing)
        if (upGone) {
            m.values.filter { it.st == "slow" && it.id >= 0 && it.next != -2L }.forEach { setAllowed(c, it.id, true); it.next = -2L
                ErrorLog.e("Network", "daily data used up → slow Wi-Fi '${it.ssid}' allowed again") }
            save(c, m)
        } else m.values.filter { it.next == -2L }.forEach { it.next = now; save(c, m) }
        val cur = if (wifi != null) curSsid(c) else null
        if (cur == null) {
            evalSsid = ""
            // time for a retest? let one avoided Wi-Fi in for a quick test
            if (pendingSsid.isNotBlank() && now > pendingUntil) { m[pendingSsid]?.let { setAllowed(c, it.id, false); it.next = now + RETEST_EVERY; save(c, m) }; pendingSsid = "" }
            if (pendingSsid.isBlank() && !upGone && cellBetter()) m.values.firstOrNull { it.st != "good" && it.id >= 0 && it.next in 1..now }?.let {
                pendingSsid = it.ssid; pendingUntil = now + 3 * 60_000L; setAllowed(c, it.id, true)
                ErrorLog.e("Network", "quick retest of Wi-Fi '${it.ssid}' (30 s)")
            }
            return
        }
        val (ssid, id) = cur
        val n = m.getOrPut(ssid) { NetMem(ssid, "", null, 0L, id, 0L, "") }
        n.id = id
        if (pendingSsid == ssid) pendingSsid = ""
        // a Wi-Fi known as slow / no internet joined by itself → leave at once (unless data is used up, or a retest is running)
        if (n.st != "good" && n.st != "" && evalSsid != ssid && !upGone && n.next !in 1..now) {
            if (n.st == "none" || cellBetter()) { setAllowed(c, id, false); save(c, m); return }
        }
        // unknown Wi-Fi, or retest: quick evaluation (speed test now)
        if (n.st == "" || (n.st != "good" && n.next in 1..now)) {
            if (evalSsid != ssid) { evalSsid = ssid; evalStart = now; resetWifi(); lastSpeed = 0L; if (wifi != null && wifiOk == true) speed(wifi.first) }
        }
        val evaluating = evalSsid == ssid && now - evalStart < EVAL_MS
        // decide
        var verdict = ""; var why2 = ""
        if (wifiOk == false && wifiBadSince > 0 && now - wifiBadSince >= (if (evaluating) 10_000L else BAD_AFTER)) { verdict = "none"; why2 = L.s("no internet") }
        else if (evaluating && wifiMbs != null) {
            if (wifiMbs!! < MIN_MBS) { verdict = "slow"; why2 = L.s("too slow ({0} MB/s)").replace("{0}", "%.2f".format(java.util.Locale.US, wifiMbs)) }
            else if (lost("w") < LOST_MAX) verdict = "good"
        } else if (evalSsid == ssid && now - evalStart >= EVAL_MS) verdict = if (wifiOk == true && measurable("w") && (wifiMbs ?: 1.0) >= MIN_MBS) "good" else if (wifiOk == true) "good" else "none"
        else if (why.isNotBlank()) { verdict = if (wifiOk == false) "none" else "slow"; why2 = why }
        if (verdict == "" && uploadGap(c, now)) { verdict = "slow"; why2 = L.s("readings not arriving (upload gap)") }
        if (verdict == "") return
        evalSsid = ""
        val was = n.st
        // build 95: an avoided Wi-Fi must pass 2 quick retests in a row (20 min apart) before Nova goes back to it
        if (verdict == "good" && (was == "slow" || was == "none") && n.ok1 == 0 && !upGone) {
            n.ok1 = 1; n.ts = now; n.mbs = wifiMbs ?: n.mbs; n.next = now + CONFIRM_MS
            setAllowed(c, id, false); save(c, m)
            ErrorLog.e("Network", "quick retest: Wi-Fi '$ssid' good (${"%.2f".format(java.util.Locale.US, wifiMbs ?: 0.0)} MB/s) → confirming with a 2nd test in 20 min, phone stays on mobile data")
            return
        }
        n.ok1 = 0
        n.st = verdict; n.ts = now; n.mbs = wifiMbs ?: n.mbs; n.why = why2
        if (verdict == "good") {
            n.next = 0L; save(c, m)
            if (was == "slow" || was == "none") { ErrorLog.e("Network", "Wi-Fi '$ssid' is good again — 2 tests in a row (${"%.2f".format(java.util.Locale.US, wifiMbs ?: 0.0)} MB/s) → back on Wi-Fi"); event(c, "wifi", ssid) }
            else if (was == "") ErrorLog.e("Network", "Wi-Fi '$ssid' tested good")
            return
        }
        if (upGone && verdict == "slow") { save(c, m); return }               // data used up: keep the slow Wi-Fi
        if (!cellBetter() && verdict == "slow") { save(c, m); return }         // data no better: stay
        n.next = now + RETEST_EVERY
        val ok = setAllowed(c, id, false)
        save(c, m)
        if (was == "good" || was == "") {
            ErrorLog.e("Network", "Wi-Fi '$ssid' $why2 → " + if (ok) "avoided, phone on mobile data (quick retest every 2 h)" else "Android moves apps to mobile data (not device owner)")
            event(c, "data", ssid, why2)
        } else ErrorLog.e("Network", "quick retest: Wi-Fi '$ssid' still $why2 → avoided (next retest in 2 h)")
    }

    // ------------------------------------------------------------------ layer 1: Android's own switch
    private var sysLast = 0L
    private fun system(c: Context) {
        val now = System.currentTimeMillis(); if (now - sysLast < 10 * 60_000L) return
        if (!Net.nfcAllowed(c)) return              // WRITE_SECURE_SETTINGS (ADB) — retried every 10 s until granted
        sysLast = now
        try {
            val r = c.contentResolver
            if (Settings.Global.getString(r, "network_avoid_bad_wifi") != "1") { Settings.Global.putString(r, "network_avoid_bad_wifi", "1"); ErrorLog.e("Network", "Android 'avoid bad Wi-Fi' switched on") }
            if (Settings.Global.getInt(r, "mobile_data_always_on", 0) != 1) { Settings.Global.putInt(r, "mobile_data_always_on", 1); ErrorLog.e("Network", "Android 'mobile data always active' switched on") }
        } catch (e: Exception) { ErrorLog.e("Network", "Android switch: ${e.javaClass.simpleName}") }
        if (Net.owner(c) && Build.VERSION.SDK_INT >= 28) try {       // 7a: data roaming allowed
            val dpm = c.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            if (Settings.Global.getInt(c.contentResolver, Settings.Global.DATA_ROAMING, 0) != 1) dpm.setGlobalSetting(Guard.admin(c), Settings.Global.DATA_ROAMING, "1")
        } catch (_: Exception) { }
    }
    fun systemState(c: Context): Pair<Boolean, Boolean> = try {
        val r = c.contentResolver
        (Settings.Global.getString(r, "network_avoid_bad_wifi") == "1") to (Settings.Global.getInt(r, "mobile_data_always_on", 0) == 1)
    } catch (_: Exception) { false to false }

    /** Keeps the mobile-data link up in the background so it is ready the moment the Wi-Fi fails. */
    private fun keepCell(c: Context, want: Boolean) {
        if (want && cellCb == null) try {
            val cb = object : ConnectivityManager.NetworkCallback() {}
            cm(c).requestNetwork(NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_CELLULAR)
                .addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cb)
            cellCb = cb
        } catch (_: Exception) { }
        if (!want && cellCb != null) { try { cm(c).unregisterNetworkCallback(cellCb!!) } catch (_: Exception) { }; cellCb = null }
    }

    private fun restore(c: Context) {
        keepCell(c, false)
        try { cm(c).bindProcessToNetwork(null) } catch (_: Exception) { }; bound = null
        val st = Store(c); val id = st.raw.getInt("nl_bad_id", -1)
        if (id >= 0) try { @Suppress("DEPRECATION") (c.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).enableNetwork(id, false) } catch (_: Exception) { }
        mem(c).values.forEach { setAllowed(c, it.id, true) }
        st.raw.edit().putInt("nl_bad_id", -1).putString("nl_bad_ssid", "").putLong("nl_retest", 0L).putString("nl_nets", "{}").apply()
    }

    // ------------------------------------------------------------------ layer 2: drop the bad Wi-Fi (device owner)
    @Suppress("DEPRECATION", "MissingPermission")
    private fun dropWifi(c: Context, why: String) {
        val st = Store(c)
        if (st.raw.getLong("nl_retest", 0L) > System.currentTimeMillis()) return
        val wm = c.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
        val info = try { wm.connectionInfo } catch (_: Exception) { null }
        val ssid = info?.ssid?.trim('"')?.takeIf { it.isNotBlank() && it != "<unknown ssid>" } ?: "Wi-Fi"
        val id = info?.networkId ?: -1
        var done = false
        if (Net.owner(c)) {
            done = try { (id >= 0 && wm.disableNetwork(id)) or wm.disconnect() } catch (_: Exception) { false }
        }
        val first = st.raw.getString("nl_bad_ssid", "").isNullOrBlank()
        st.raw.edit().putInt("nl_bad_id", if (done) id else -1).putString("nl_bad_ssid", ssid).putLong("nl_retest", System.currentTimeMillis() + RETEST).apply()
        wifiBadSince = 0L
        if (!first) { ErrorLog.e("Network", "Wi-Fi '$ssid' still bad ($why) → dropped again (retest in 15 min)"); return }
        ErrorLog.e("Network", "Wi-Fi '$ssid' $why → " + if (done) "disconnected, phone on mobile data (retest in 15 min)" else "Android moves apps to mobile data (not device owner: Wi-Fi kept)")
        event(c, "data", ssid, why)
    }

    @Suppress("DEPRECATION")
    private fun retest(c: Context) {
        val st = Store(c); val id = st.raw.getInt("nl_bad_id", -1)
        st.raw.edit().putLong("nl_retest", 0L).apply()
        if (id >= 0) try { (c.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager).enableNetwork(id, false) } catch (_: Exception) { }
        ErrorLog.e("Network", "retesting Wi-Fi '${st.raw.getString("nl_bad_ssid", "")}'")
        // if it still has no internet, the watchdog drops it again after 30 s; when it works, "back on Wi-Fi" is sent
    }

    // ------------------------------------------------------------------ mobile data switched off
    private var dataLast = 0L
    private fun mobileDataCheck(c: Context) {
        val now = System.currentTimeMillis(); if (now - dataLast < 5 * 60_000L) return
        dataLast = now
        val on = try { Settings.Global.getInt(c.contentResolver, "mobile_data", 1) == 1 } catch (_: Exception) { true }
        val st = Store(c); val was = st.raw.getBoolean("nl_data_off", false)
        if (!on && !was) { st.raw.edit().putBoolean("nl_data_off", true).apply(); ErrorLog.e("Network", "mobile data is switched OFF"); event(c, "dataoff", "") }
        if (on && was) { st.raw.edit().putBoolean("nl_data_off", false).apply(); ErrorLog.e("Network", "mobile data is on again"); event(c, "dataon", "") }
    }

    // ------------------------------------------------------------------ family notes
    fun event(c: Context, to: String, ssid: String, why: String = "") {
        val st = Store(c); val now = System.currentTimeMillis()
        val a = try { JSONArray(st.raw.getString("nl_log", "[]")) } catch (_: Exception) { JSONArray() }
        a.put(JSONObject().put("to", to).put("ssid", ssid).put("why", why).put("ts", now))
        val keep = JSONArray(); for (i in maxOf(0, a.length() - 10) until a.length()) keep.put(a.get(i))
        st.raw.edit().putString("nl_log", keep.toString()).apply()
        if (st.syncFam.isNotBlank()) Db.get(c).queue("netsw-$now", "netsw")
    }

    fun log(c: Context, key: String = "nl_log"): List<JSONObject> {
        val a = try { JSONArray(Store(c).raw.getString(key, "[]")) } catch (_: Exception) { JSONArray() }
        return (0 until a.length()).map { a.getJSONObject(it) }.reversed()
    }

    fun text(o: JSONObject): String = when (o.optString("to")) {
        "data" -> if (o.optString("why").isNotBlank()) L.s("Wi-Fi '{0}' {1} → switched to mobile data").replace("{0}", o.optString("ssid")).replace("{1}", o.optString("why"))
            else L.s("Wi-Fi '{0}' has no internet → switched to mobile data").replace("{0}", o.optString("ssid"))
        "btfix" -> L.s("LibreLink lost the sensor → Bluetooth restarted and LibreLink reopened")
        "sperr" -> "🩹 " + L.s("Sensor error: readings paused by the sensor — use the meter") + (o.optString("ssid").takeIf { it.isNotBlank() }?.let { " (" + L.s("for {0}").replace("{0}", it) + ")" } ?: "")
        "sperr3h" -> "🩹 " + L.s("Sensor error for 3 h — replace the sensor and contact Abbott")
        "spok" -> "🩹 " + L.s("Sensor readings resumed")
        "wifi" -> L.s("back on Wi-Fi '{0}' (internet works again)").replace("{0}", o.optString("ssid"))
        "dataoff" -> L.s("mobile data is switched OFF — no backup if the Wi-Fi fails")
        else -> L.s("mobile data is on again")
    }

    fun item(c: Context, gid: String): JSONObject? {
        val ts = gid.removePrefix("netsw-").toLongOrNull() ?: return null
        val e = log(c).firstOrNull { it.optLong("ts") == ts } ?: return null
        return JSONObject(e.toString()).put("t", "netsw").put("g", gid).put("u", ts)
    }

    /** Family phone: a short note, and the patient's switch log for Settings. */
    fun received(c: Context, it: JSONObject): String {
        val st = Store(c); if (st.isPatient) return ""
        val ts = it.optLong("ts")
        val a = try { JSONArray(st.raw.getString("sync_netsw", "[]")) } catch (_: Exception) { JSONArray() }
        for (i in 0 until a.length()) if (a.getJSONObject(i).optLong("ts") == ts) return ""
        a.put(JSONObject().put("to", it.optString("to")).put("ssid", it.optString("ssid")).put("why", it.optString("why")).put("ts", ts))
        val keep = JSONArray(); for (i in maxOf(0, a.length() - 10) until a.length()) keep.put(a.get(i))
        st.raw.edit().putString("sync_netsw", keep.toString()).apply()
        val kind = if (it.optString("to").startsWith("sp")) "sensor" else "net"
        if (it.optString("to") == "btfix") { ErrorLog.e("Network", "her phone: " + text(it) + " (no note — build 96)"); return "netsw" }
        if (System.currentTimeMillis() - ts < 30 * 60_000L && st.onFor(kind)) try {
            val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(c, Sounds.channel(c, kind)) else @Suppress("DEPRECATION") Notification.Builder(c)
            val open = PendingIntent.getActivity(c, NOTE, Intent(c, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            c.getSystemService(NotificationManager::class.java)?.notifyLog(NOTE, b.setSmallIcon(c.applicationInfo.icon)
                .setContentTitle((if (kind == "sensor") "" else "📶 ") + L.s("Her phone") + ": " + text(it)).setAutoCancel(true).setContentIntent(open).build())
            Sounds.after(c, kind)
        } catch (_: Exception) { }
        return "netsw"
    }
}

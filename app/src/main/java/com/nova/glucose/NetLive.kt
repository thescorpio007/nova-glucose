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
            h?.postDelayed(this, if (st.isPatient) 10_000L else 30_000L)
        }
    }

    // ------------------------------------------------------------------ the check
    private fun cm(c: Context) = c.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private fun nets(c: Context, t: Int): List<Pair<Network, NetworkCapabilities>> = try {
        cm(c).allNetworks.mapNotNull { n -> cm(c).getNetworkCapabilities(n)?.let { n to it } }.filter { it.second.hasTransport(t) && it.second.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) }
    } catch (_: Exception) { emptyList() }

    /** Real internet through this network: an empty Google "204" page (no data to speak of), cached 25 s. */
    private fun probe(key: String, n: Network): Boolean {
        val now = System.currentTimeMillis()
        probes[key]?.let { if (now - it.first < 25_000L) return it.second }
        val ok = try {
            val u = n.openConnection(URL("http://connectivitycheck.gstatic.com/generate_204")) as HttpURLConnection
            u.connectTimeout = 5000; u.readTimeout = 5000; u.useCaches = false; u.instanceFollowRedirects = false
            val code = u.responseCode; u.disconnect(); code == 204
        } catch (_: Exception) { false }
        probes[key] = now to ok
        return ok
    }

    private fun tick(c: Context) {
        val st = Store(c)
        val on = on(c)
        val wifi = nets(c, NetworkCapabilities.TRANSPORT_WIFI).firstOrNull()
        val cell = nets(c, NetworkCapabilities.TRANSPORT_CELLULAR).firstOrNull()
        val patient = st.isPatient && on
        if (patient) { system(c); keepCell(c, true) }
        // Wi-Fi: Android's own validation, and (patient) our own test
        wifiOk = wifi?.let { (n, cap) -> cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) && (!patient || probe("w", n)) }
        cellOk = cell?.let { (n, cap) -> cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) || (patient && probe("c", n)) }
        // 3. Nova's own traffic on a live network (every phone)
        val target: Network? = when {
            !on -> null
            wifi != null && wifiOk == true -> null                               // normal: let Android choose
            cell != null && cellOk == true -> cell.first
            else -> null
        }
        if (target != bound) {
            try { cm(c).bindProcessToNetwork(target) } catch (_: Exception) { }
            bound = target
            if (target != null) ErrorLog.e("Network", "Nova's own traffic moved to mobile data (Wi-Fi has no internet)")
        }
        if (!patient) return
        // 2. watchdog (patient's phone)
        val now = System.currentTimeMillis()
        if (wifi != null && wifiOk == false) {
            if (wifiBadSince == 0L) wifiBadSince = now
            if (now - wifiBadSince >= BAD_AFTER && cellOk == true) dropWifi(c)
        } else wifiBadSince = 0L
        val badSsid = st.raw.getString("nl_bad_ssid", "").orEmpty()
        if (wifi != null && wifiOk == true && badSsid.isNotBlank()) {
            st.raw.edit().putString("nl_bad_ssid", "").putInt("nl_bad_id", -1).putLong("nl_retest", 0L).apply()
            ErrorLog.e("Network", "Wi-Fi '$badSsid' has internet again → back on Wi-Fi")
            event(c, "wifi", badSsid)
        }
        val ra = st.raw.getLong("nl_retest", 0L)
        if (ra in 1..now) retest(c)
        mobileDataCheck(c)
    }

    // ------------------------------------------------------------------ layer 1: Android's own switch
    private var sysLast = 0L
    private fun system(c: Context) {
        val now = System.currentTimeMillis(); if (now - sysLast < 10 * 60_000L) return
        sysLast = now
        if (!Net.nfcAllowed(c)) return              // WRITE_SECURE_SETTINGS (ADB)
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
        st.raw.edit().putInt("nl_bad_id", -1).putString("nl_bad_ssid", "").putLong("nl_retest", 0L).apply()
    }

    // ------------------------------------------------------------------ layer 2: drop the bad Wi-Fi (device owner)
    @Suppress("DEPRECATION", "MissingPermission")
    private fun dropWifi(c: Context) {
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
        if (!first) { ErrorLog.e("Network", "Wi-Fi '$ssid' still has no internet → dropped again (retest in 15 min)"); return }
        ErrorLog.e("Network", "Wi-Fi '$ssid' has no internet → " + if (done) "disconnected, phone on mobile data (retest in 15 min)" else "Android moves apps to mobile data (not device owner: Wi-Fi kept)")
        event(c, "data", ssid)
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
    private fun event(c: Context, to: String, ssid: String) {
        val st = Store(c); val now = System.currentTimeMillis()
        val a = try { JSONArray(st.raw.getString("nl_log", "[]")) } catch (_: Exception) { JSONArray() }
        a.put(JSONObject().put("to", to).put("ssid", ssid).put("ts", now))
        val keep = JSONArray(); for (i in maxOf(0, a.length() - 10) until a.length()) keep.put(a.get(i))
        st.raw.edit().putString("nl_log", keep.toString()).apply()
        if (st.syncFam.isNotBlank()) Db.get(c).queue("netsw-$now", "netsw")
    }

    fun log(c: Context, key: String = "nl_log"): List<JSONObject> {
        val a = try { JSONArray(Store(c).raw.getString(key, "[]")) } catch (_: Exception) { JSONArray() }
        return (0 until a.length()).map { a.getJSONObject(it) }.reversed()
    }

    fun text(o: JSONObject): String = when (o.optString("to")) {
        "data" -> L.s("Wi-Fi '{0}' has no internet → switched to mobile data").replace("{0}", o.optString("ssid"))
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
        a.put(JSONObject().put("to", it.optString("to")).put("ssid", it.optString("ssid")).put("ts", ts))
        val keep = JSONArray(); for (i in maxOf(0, a.length() - 10) until a.length()) keep.put(a.get(i))
        st.raw.edit().putString("sync_netsw", keep.toString()).apply()
        if (System.currentTimeMillis() - ts < 30 * 60_000L && st.onFor("net")) try {
            val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(c, Sounds.channel(c, "net")) else @Suppress("DEPRECATION") Notification.Builder(c)
            val open = PendingIntent.getActivity(c, NOTE, Intent(c, SettingsActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            c.getSystemService(NotificationManager::class.java)?.notify(NOTE, b.setSmallIcon(c.applicationInfo.icon)
                .setContentTitle("📶 " + L.s("Her phone") + ": " + text(it)).setAutoCancel(true).setContentIntent(open).build())
            Sounds.after(c, "net")
        } catch (_: Exception) { }
        return "netsw"
    }
}

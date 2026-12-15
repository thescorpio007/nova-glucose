package com.nova.glucose

import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 📱 Her phone's health, sent to the parents every 5 min (a few hundred bytes, end-to-end encrypted like all family sync):
 * internet (Wi-Fi / data, ✓/✗), Bluetooth, LibreLink, battery, last reading. Parents see a card in Settings → Network,
 * and the No-signal alarm says the likely reason. If her phone has no internet its status can't arrive — that silence is the diagnosis.
 */
object PhoneHealth {
    private const val EVERY = 5 * 60_000L
    private const val ST = "sync_hs"

    fun libre(c: Context): String? = AppGuard.chosen(c).firstOrNull { LibreLocal.isLibre(it) } ?: "com.freestylelibre.app.ae"

    fun snapshot(c: Context): JSONObject {
        val st = Store(c); val now = System.currentTimeMillis()
        val o = JSONObject().put("u", now)
        try {
            val cm = c.getSystemService(Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val cap = cm.getNetworkCapabilities(cm.activeNetwork)
            val net = when {
                cap == null -> "none"
                cap.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                cap.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "data"
                else -> "other"
            }
            o.put("net", net).put("ok", cap?.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true)
        } catch (_: Exception) { }
        NetLive.wifiOk?.let { o.put("wok", it) }; NetLive.cellOk?.let { o.put("cok", it) }
        o.put("wq", NetLive.qualityLine("w")).put("cq", NetLive.qualityLine("c")).put("why", NetLive.why)
        try { o.put("route", NetLive.routeLine(c)).put("nets", NetLive.netLines(c).joinToString("\n")) } catch (_: Exception) { }
        BtGuard.libreExempt(c)?.let { o.put("llbat", it) }
        st.raw.getString("nl_bad_ssid", "").orEmpty().takeIf { it.isNotBlank() }?.let { o.put("bad", it) }
        try { (c.applicationContext.getSystemService(Context.WIFI_SERVICE) as android.net.wifi.WifiManager).connectionInfo?.ssid?.trim('"')
            ?.takeIf { it.isNotBlank() && it != "<unknown ssid>" }?.let { o.put("ssid", it) } } catch (_: Exception) { }
        try { (c.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter?.isEnabled?.let { o.put("bt", it) } } catch (_: Exception) { }
        val lp = libre(c)
        o.put("ll", if (lp == null) "missing" else AppGuard.state(c, lp))
        o.put("lln", st.raw.getLong("ll_last_ts", 0L)).put("llk", st.raw.getString("ll_last_kind", "") ?: "")
        o.put("llscr", st.raw.getLong("ll_scr_ts", 0L))
        o.put("last", st.lastTs).put("mg", st.lastMg).put("sp", try { Sensor.pausedActive(c) } catch (_: Exception) { false })
        try { o.put("dr", Sensor.dropsJson(c)) } catch (_: Exception) { }
        try {
            val b = c.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            val lvl = b?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1; val sc = b?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
            if (lvl >= 0) o.put("bat", lvl * 100 / maxOf(1, sc))
            val plug = b?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0; o.put("chg", plug != 0)
            o.put("saver", (c.getSystemService(Context.POWER_SERVICE) as PowerManager).isPowerSaveMode)
        } catch (_: Exception) { }
        return o
    }

    /** Patient's phone, every minute: send the status every 5 min. */
    fun maybe(c: Context) {
        val st = Store(c); if (!st.isPatient || st.syncFam.isBlank()) return
        val now = System.currentTimeMillis()
        if (now - st.raw.getLong("hs_sent", 0L) < EVERY - 10_000L) return
        st.raw.edit().putLong("hs_sent", now).putString("hs_last", snapshot(c).toString()).apply()
        Db.get(c).queue("hs-$now", "hs", kick = false)
    }

    fun item(c: Context, gid: String): JSONObject? {
        val o = try { JSONObject(Store(c).raw.getString("hs_last", "") ?: "") } catch (_: Exception) { return null }
        return o.put("t", "hs").put("g", gid)
    }

    fun received(c: Context, it: JSONObject): String {
        val st = Store(c); if (st.isPatient) return ""
        val old = status(c)
        if (old != null && old.optLong("u") >= it.optLong("u")) return ""
        val x = JSONObject(it.toString()); x.remove("t"); x.remove("g")
        st.raw.edit().putString(ST, x.toString()).apply()
        return "hs"
    }

    fun status(c: Context): JSONObject? = try { JSONObject(Store(c).raw.getString(ST, "") ?: "").takeIf { it.has("u") } } catch (_: Exception) { null }

    fun dur(ms: Long): String { val m = ms / 60_000; return if (m >= 60) "${m / 60} h ${m % 60} min" else "$m min" }

    /** Family phone: the likely reason readings stopped, from her phone's last status. */
    fun reason(c: Context): String {
        val o = status(c) ?: return L.s("No status from her phone yet.")
        val age = System.currentTimeMillis() - o.optLong("u")
        if (age > 15 * 60_000L) return L.s("Her phone is offline: no status for {0} (phone off, or no internet).").replace("{0}", dur(age))
        val bat = o.optInt("bat", -1)
        return when {
            o.optString("net") == "none" || !o.optBoolean("ok", true) -> L.s("Her phone has no internet.")
            bat in 0..5 && !o.optBoolean("chg") -> L.s("Her phone battery is {0}%.").replace("{0}", "$bat")
            o.has("bt") && !o.optBoolean("bt") -> L.s("Bluetooth is off on her phone.")
            o.optString("ll") !in listOf("ok", "") -> L.s("LibreLink is {0} on her phone.").replace("{0}", AppGuard.stateText(o.optString("ll")))
            o.optBoolean("sp") -> L.s("Sensor error: readings paused by the sensor (quality check) — not distance. Use the meter.")
            o.optString("llk") == "stale" && System.currentTimeMillis() - o.optLong("lln") < 15 * 60_000L ->
                L.s("LibreLink lost the sensor: her phone is too far from her or Bluetooth dropped. Keep the phone close to her.")
            else -> L.s("Her phone is online, but LibreLink isn't sending (sensor out of range or Bluetooth).")
        }
    }

    /** Lines for the 📱 card (family phones). */
    fun lines(c: Context): List<String> {
        val o = status(c) ?: return listOf(L.s("No status from her phone yet."))
        val tf = SimpleDateFormat("HH:mm", Locale.getDefault())
        val age = System.currentTimeMillis() - o.optLong("u")
        fun yn(k: String) = if (!o.has(k)) "—" else if (o.optBoolean(k)) "✓" else "✗"
        val net = when (o.optString("net")) { "wifi" -> "Wi-Fi" + (o.optString("ssid").takeIf { it.isNotBlank() }?.let { " '$it'" } ?: ""); "data" -> L.s("Mobile data"); "none" -> L.s("none"); else -> o.optString("net") }
        val l = mutableListOf(
            L.s("Status at {0}").replace("{0}", tf.format(Date(o.optLong("u")))) + if (age > 15 * 60_000L) " ⚠ " + L.s("{0} ago").replace("{0}", dur(age)) else "",
            L.s("Internet") + ": $net ${if (o.optBoolean("ok")) "✓" else "✗"} · Wi-Fi ${yn("wok")} · " + L.s("data") + " ${yn("cok")}",
            "Bluetooth ${yn("bt")} · LibreLink ${AppGuard.stateText(o.optString("ll"))}" +
                (o.optLong("last").takeIf { it > 0 }?.let { " · " + L.s("last reading {0}").replace("{0}", tf.format(Date(it))) } ?: ""),
            L.s("Battery") + " ${o.optInt("bat", -1).takeIf { it >= 0 }?.let { "$it%" } ?: "—"}" + (if (o.optBoolean("chg")) " ⚡" else "") + (if (o.optBoolean("saver")) " · " + L.s("battery saver ON") else ""))
        o.optString("route").takeIf { it.isNotBlank() }?.let { l += "🩸 $it" }
        o.optString("nets").takeIf { it.isNotBlank() }?.let { l += it }
        l += "Wi-Fi: " + o.optString("wq", "—") + " · " + L.s("data") + ": " + o.optString("cq", "—")
        if (o.has("llbat")) l += "LibreLink " + (if (o.optBoolean("llbat")) "✓ " + L.s("never put to sleep") else "⚠ " + L.s("may be put to sleep by battery saving"))
        o.optString("bad").takeIf { it.isNotBlank() }?.let { l += "⚠ " + L.s("On mobile data: Wi-Fi '{0}' has no internet").replace("{0}", it) }
        return l
    }
}

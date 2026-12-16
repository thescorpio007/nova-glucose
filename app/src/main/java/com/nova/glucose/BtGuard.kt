package com.nova.glucose

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.speech.tts.TextToSpeech
import java.util.Locale

/**
 * 🔵 Bluetooth for LibreLink (her phone):
 *  1. Bluetooth can't stay off — switched straight back on (device owner); pairing a watch still works.
 *  2. Build 96: at LibreLink's first "Signal loss" alarm (≈5 min without readings) → Bluetooth restarted and LibreLink reopened at once,
 *     once per drop-out; still lost 5 min later → a 2nd try. No note to the parents (their phones only hold their alarm up to 3 min).
 *  3. LibreLink kept out of battery saving (ADB) — checked and shown in the 📱 card.
 *  4. Voice once, only if readings are still missing 3 min after the last restart: "Keep your phone close to you."
 * Nova can't see or boost the sensor ↔ LibreLink link itself (Android doesn't share it); it reacts to LibreLink's own signal-loss alarms.
 */
object BtGuard {
    const val ADB_LIBRE = "adb shell dumpsys deviceidle whitelist +com.freestylelibre.app.ae"
    private var rx: BroadcastReceiver? = null

    private fun adapter(c: Context) = try { (c.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter } catch (_: Exception) { null }

    @Suppress("DEPRECATION", "MissingPermission")
    private fun setBt(c: Context, on: Boolean): Boolean = try { val a = adapter(c); if (a == null || !Net.btAllowed(c)) false else if (on) a.enable() else a.disable() } catch (_: Exception) { false }

    /** MonitorService: keep Bluetooth on (her phone, device owner). */
    fun start(c: Context) {
        val app = c.applicationContext
        if (rx != null) return
        rx = object : BroadcastReceiver() {
            override fun onReceive(x: Context, i: Intent) {
                val st = Store(app)
                if (!st.isPatient || !Net.owner(app)) return
                if (i.getIntExtra(BluetoothAdapter.EXTRA_STATE, -1) == BluetoothAdapter.STATE_OFF && System.currentTimeMillis() > st.raw.getLong("bt_restarting", 0L)) {
                    Handler(Looper.getMainLooper()).postDelayed({ if (setBt(app, true)) ErrorLog.e("Network", "Bluetooth was switched off → switched straight back on (LibreLink needs it)") }, 1500)
                }
            }
        }
        try { app.registerReceiver(rx, IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED)) } catch (_: Exception) { rx = null }
    }
    fun stop(c: Context) { rx?.let { try { c.applicationContext.unregisterReceiver(it) } catch (_: Exception) { } }; rx = null }

    fun libreExempt(c: Context): Boolean? {
        val p = PhoneHealth.libre(c) ?: return null
        return try { (c.getSystemService(Context.POWER_SERVICE) as PowerManager).isIgnoringBatteryOptimizations(p) } catch (_: Exception) { null }
    }

    /** Every minute (her phone): LibreLink signal loss → voice + recovery. */
    fun maybe(c: Context) {
        val st = Store(c); if (!st.isPatient) return
        val r = st.raw; val now = System.currentTimeMillis()
        if (adapter(c)?.isEnabled == false && Net.owner(c) && now > r.getLong("bt_restarting", 0L)) { if (setBt(c, true)) ErrorLog.e("Network", "Bluetooth was off → switched back on") }
        val lastStale = r.getLong("ll_last_ts", 0L)
        val active = r.getString("ll_last_kind", "") == "stale" && now - lastStale < 7 * 60_000L && st.lastTs < lastStale && !Sensor.pausedActive(c)
        if (!active) { if (r.getLong("bt_loss_since", 0L) != 0L) r.edit().putLong("bt_loss_since", 0L).putBoolean("bt_voiced", false).apply(); return }
        val since = r.getLong("bt_loss_since", 0L).takeIf { it > 0 } ?: lastStale.also { r.edit().putLong("bt_loss_since", it).putInt("bt_tries", 0).apply() }
        val tries = r.getInt("bt_tries", 0); val lastFix = r.getLong("bt_fix_last", 0L)
        when {
            tries == 0 -> { r.edit().putInt("bt_tries", 1).putLong("bt_fix_last", now).apply(); recover(c, 1) }
            tries == 1 && now - lastFix >= 5 * 60_000L -> { r.edit().putInt("bt_tries", 2).putLong("bt_fix_last", now).apply(); recover(c, 2) }
            tries >= 2 && now - lastFix >= 3 * 60_000L && !r.getBoolean("bt_voiced", false) -> { r.edit().putBoolean("bt_voiced", true).apply(); say(c, L.s("Keep your phone close to you.")) }
        }
    }
    /** Family phone: her phone restarted Bluetooth for this drop-out in the last 8 min and no reading came since → hold the no-signal alarm (max 3 min). */
    fun patientFixing(c: Context): Boolean {
        val st = Store(c); val a = try { org.json.JSONArray(st.raw.getString("sync_netsw", "[]")) } catch (_: Exception) { return false }
        val t = (0 until a.length()).map { a.getJSONObject(it) }.filter { it.optString("to") == "btfix" }.maxOfOrNull { it.optLong("ts") } ?: return false
        return System.currentTimeMillis() - t < 8 * 60_000L && st.lastTs < t
    }

    private fun recover(c: Context, n: Int) {
        val st = Store(c)
        val canBt = Net.owner(c) && adapter(c)?.isEnabled == true
        ErrorLog.e("Network", "LibreLink lost the sensor (${if (n == 1) "1st" else "2nd"} try) → " + if (canBt) "restarting Bluetooth and reopening LibreLink" else "reopening LibreLink")
        val h = Handler(Looper.getMainLooper())
        if (canBt) {
            st.raw.edit().putLong("bt_restarting", System.currentTimeMillis() + 20_000L).apply()
            setBt(c, false)
            h.postDelayed({ setBt(c, true) }, 4000)
        }
        h.postDelayed({
            try { PhoneHealth.libre(c)?.let { p -> c.packageManager.getLaunchIntentForPackage(p)?.let { c.startActivity(it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } } }
            catch (e: Exception) { ErrorLog.e("Network", "couldn't reopen LibreLink: ${e.javaClass.simpleName}") }
        }, if (canBt) 9000L else 500L)
        try { NetLive.event(c, "btfix", "", "$n") } catch (_: Exception) { }
    }

    private var tts: TextToSpeech? = null
    private fun say(c: Context, text: String) {
        val app = c.applicationContext
        Handler(Looper.getMainLooper()).post {
            try {
                tts?.shutdown()
                var t: TextToSpeech? = null
                t = TextToSpeech(app) { ok ->
                    if (ok != TextToSpeech.SUCCESS) return@TextToSpeech
                    try { t?.language = L.loc() } catch (_: Exception) { }
                    t?.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ALARM).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                    t?.speak(text, TextToSpeech.QUEUE_FLUSH, null, "nova_bt")
                }
                tts = t
                ErrorLog.e("Alert", "voice on her phone: $text")
            } catch (_: Exception) { }
        }
    }
}

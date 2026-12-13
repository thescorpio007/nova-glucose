package com.nova.glucose

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 🩹 Sensor: Nova notices a new sensor by itself (LibreLinkUp sends the sensor's serial number and start time with the readings),
 * tells the family (Confirm ✓ · Correct), knows the model and life span (typed, or read by the AI from a photo of the box/applicator),
 * and reminds every phone 2 days and 1 day before the end, then every 3 h from 08:00 on the last day, and when it has ended.
 * Shared (family): model, life span, confirmations and corrections. Per phone: what LibreLinkUp reported and which reminders were shown.
 */
object Sensor {
    const val MODEL = "sensor_cfg_model"; const val DAYS = "sensor_cfg_days"
    private const val OK = "sensor_cfg_ok"            // serial confirmed by a parent/patient
    private const val FIX = "sensor_cfg_fix"          // "serial|startMs" correction, or "manual|startMs" (new sensor typed by hand)
    private const val SN = "sensor_rt_sn"; private const val START = "sensor_rt_start"; private const val PT = "sensor_rt_pt"
    private const val HIST = "sensor_rt_hist"
    private const val NOTE = 7997; private const val NOTE_NEW = 7998
    private const val DAY = 24 * 3600_000L
    val PHOTO = "sensor.jpg"

    data class Info(val sn: String, val start: Long, val days: Int, val model: String, val confirmed: Boolean, val manual: Boolean) {
        val end get() = start + days * DAY
    }

    const val WARM = "sensor_cfg_warm"
    fun warmMin(c: Context) = Store(c).raw.getInt(WARM, 70).coerceIn(0, 180)
    fun setWarm(c: Context, m: Int) = Store(c).raw.edit().putInt(WARM, m.coerceIn(0, 180)).apply()
    fun warmUntil(c: Context): Long = (current(c)?.start ?: 0L) + warmMin(c) * 60_000L
    /** A new sensor is warming up: started less than the warm-up time ago and no reading has come from it yet (ends at the first reading). */
    fun warmingUp(c: Context): Boolean {
        val i = current(c) ?: return false
        val now = System.currentTimeMillis()
        return now in i.start until warmUntil(c) && Store(c).lastTs < i.start + 60_000L
    }

    /** Patient's phone: a LibreLink message about the sensor that is not a signal loss (warm-up, ready, ending, replace…): one short 🩹 note. */
    fun libreInfo(c: Context, title: String, text: String) {
        val st = Store(c); val now = System.currentTimeMillis()
        val sig = (title + text).lowercase().replace(Regex("\\d+"), "#")
        ErrorLog.e("Sensor", "LibreLink: ${title.take(60)} ${text.take(80)}")
        if (st.raw.getString("sensor_rt_info", "") == sig && now - st.raw.getLong("sensor_rt_info_ts", 0L) < 30 * 60_000L) return
        st.raw.edit().putString("sensor_rt_info", sig).putLong("sensor_rt_info_ts", now).apply()
        if (!st.onFor("sensor")) return
        try {
            c.getSystemService(NotificationManager::class.java)?.notifyLog(NOTE + 3, builder(c).setSmallIcon(c.applicationInfo.icon)
                .setContentTitle("🩹 " + title.ifBlank { L.s("Sensor") }).setContentText(text).setAutoCancel(true).setContentIntent(openSettings(c, NOTE + 3)).build())
            Sounds.after(c, "sensor")
        } catch (_: Exception) { }
    }

    // ------------------------------------------------------------------ sensor error / readings paused by the sensor
    private val PAUSE_WORDS = listOf("sensor error", "readings paused", "paused", "erreur du capteur", "erreur capteur", "suspendu", "en pause",
        "خطأ في المستشعر", "خطأ المستشعر", "متوقفة مؤقت", "إيقاف القراءات")
    fun isPauseText(t: String) = t.lowercase().let { s -> PAUSE_WORDS.any { it in s } }

    /** Her phone: LibreLink says the sensor paused its readings (quality checks). */
    fun paused(c: Context, how: String) {
        val st = Store(c); val now = System.currentTimeMillis(); val r = st.raw
        val active = pausedActive(c)
        r.edit().putLong("sensor_rt_pause_seen", now).apply()
        if (!active) {
            r.edit().putLong("sensor_rt_pause_start", now).putLong("sensor_rt_pause_rem", now).putBoolean("sensor_rt_pause_3h", false).putBoolean("sensor_rt_pause_on", true).apply()
            ErrorLog.e("Sensor", "sensor error: readings paused by the sensor ($how)")
            NetLive.event(c, "sperr", "")
        }
    }
    fun pausedSince(c: Context) = Store(c).raw.getLong("sensor_rt_pause_start", 0L)
    /** Her phone: still paused = seen in the last 20 min and no reading arrived since it started. */
    fun pausedActive(c: Context): Boolean {
        val st = Store(c); val r = st.raw; val now = System.currentTimeMillis()
        val s = r.getLong("sensor_rt_pause_start", 0L)
        return s > 0 && r.getBoolean("sensor_rt_pause_on", false) && now - r.getLong("sensor_rt_pause_seen", 0L) < 20 * 60_000L && st.lastTs < s
    }
    /** Every minute (her phone): reminders every 30 min, "replace the sensor" after 3 h, "resumed" when readings come back. */
    fun pauseTick(c: Context) {
        val st = Store(c); val r = st.raw; val now = System.currentTimeMillis()
        if (!r.getBoolean("sensor_rt_pause_on", false)) return
        if (!pausedActive(c)) {
            r.edit().putBoolean("sensor_rt_pause_on", false).apply()
            if (st.lastTs > pausedSince(c)) { ErrorLog.e("Sensor", "sensor readings resumed"); NetLive.event(c, "spok", "") }
            return
        }
        if (now - pausedSince(c) >= 3 * 3600_000L && !r.getBoolean("sensor_rt_pause_3h", false)) { r.edit().putBoolean("sensor_rt_pause_3h", true).putLong("sensor_rt_pause_rem", now).apply(); NetLive.event(c, "sperr3h", "") }
        else if (now - r.getLong("sensor_rt_pause_rem", 0L) >= 30 * 60_000L) { r.edit().putLong("sensor_rt_pause_rem", now).apply(); NetLive.event(c, "sperr", PhoneHealth.dur(now - pausedSince(c))) }
    }
    /** Family phone: her sensor reported paused readings recently and nothing newer arrived. */
    fun patientPaused(c: Context): Boolean {
        val st = Store(c); val o = try { org.json.JSONArray(st.raw.getString("sync_netsw", "[]")) } catch (_: Exception) { return false }
        val ev = (0 until o.length()).map { o.getJSONObject(it) }.filter { it.optString("to").startsWith("sp") }.maxByOrNull { it.optLong("ts") } ?: return false
        return ev.optString("to") != "spok" && System.currentTimeMillis() - ev.optLong("ts") < 45 * 60_000L && st.lastTs < ev.optLong("ts")
    }

    fun model(c: Context) = Store(c).raw.getString(MODEL, "") ?: ""
    fun days(c: Context) = Store(c).raw.getInt(DAYS, 14).coerceIn(1, 30)
    fun setModel(c: Context, m: String, d: Int) = Store(c).raw.edit().putString(MODEL, m.trim()).putInt(DAYS, d.coerceIn(1, 30)).apply()

    /** Life span for well-known models (the AI's answer is used otherwise). */
    fun knownDays(model: String): Int? {
        val m = model.lowercase()
        return when {
            "libre" in m && "plus" in m -> 15
            "libre" in m -> 14
            "g7" in m -> 10
            "g6" in m -> 10
            "simplera" in m -> 7
            "guardian" in m -> 7
            else -> null
        }
    }

    fun current(c: Context): Info? {
        val st = Store(c); val r = st.raw
        var sn = r.getString(SN, "") ?: ""; var start = r.getLong(START, 0L); var manual = false
        val fix = (r.getString(FIX, "") ?: "").split('|')
        if (fix.size == 2) {
            val fs = fix[0]; val ft = fix[1].toLongOrNull() ?: 0L
            if (fs == sn && ft > 0) start = ft
            else if (fs == "manual" && ft > start) { sn = "manual"; start = ft; manual = true }
        }
        if (start <= 0) return null
        return Info(sn, start, days(c), model(c), r.getString(OK, "") == sn || manual, manual)
    }

    // ------------------------------------------------------------------ every minute (after LibreLinkUp)
    /** Called from Libre.fetch with the sensor object LibreLinkUp sent. */
    fun seen(st: Store, s: JSONObject?) {
        val sn = s?.optString("sn").orEmpty(); val a = s?.optLong("a") ?: 0L
        if (sn.isBlank() || a <= 0) return
        st.raw.edit().putString("ll_sensor_sn", sn).putLong("ll_sensor_a", a * 1000L).putInt("ll_sensor_pt", s?.optInt("pt") ?: 0).apply()
    }

    fun check(c: Context) {
        val st = Store(c); val r = st.raw
        val sn = r.getString("ll_sensor_sn", "") ?: ""; val start = r.getLong("ll_sensor_a", 0L)
        if (sn.isNotBlank() && start > 0) {
            val old = r.getString(SN, "") ?: ""
            if (sn != old) {
                val oldStart = r.getLong(START, 0L)
                val e = r.edit().putString(SN, sn).putLong(START, start).putInt(PT, r.getInt("ll_sensor_pt", 0))
                if (old.isNotBlank() && oldStart > 0) e.putString(HIST, addHist(r.getString(HIST, "[]") ?: "[]", old, oldStart, start))
                e.apply()
                ErrorLog.e("Sensor", "new sensor detected (started ${fmt(start)})")
                if (System.currentTimeMillis() - start < DAY && old.isNotBlank()) announce(c, start)
                else if (old.isBlank() && System.currentTimeMillis() - start < 6 * 3600_000L) announce(c, start)
            }
        }
        reminders(c)
    }

    private fun addHist(raw: String, sn: String, start: Long, end: Long): String {
        val a = try { JSONArray(raw) } catch (_: Exception) { JSONArray() }
        a.put(JSONObject().put("sn", sn.takeLast(4)).put("s", start).put("e", end))
        val out = JSONArray(); for (i in maxOf(0, a.length() - 12) until a.length()) out.put(a.get(i))
        return out.toString()
    }

    fun history(c: Context): List<Triple<Long, Long, String>> {
        val a = try { JSONArray(Store(c).raw.getString(HIST, "[]")) } catch (_: Exception) { JSONArray() }
        return (0 until a.length()).map { val o = a.getJSONObject(it); Triple(o.optLong("s"), o.optLong("e"), o.optString("sn")) }
    }

    // ------------------------------------------------------------------ notifications
    private val tf get() = SimpleDateFormat("EEE d MMM HH:mm", Locale.getDefault())
    fun fmt(ts: Long): String = tf.format(Date(ts))

    private fun builder(c: Context) = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(c, Sounds.channel(c, "sensor")) else @Suppress("DEPRECATION") Notification.Builder(c)
    private fun openSettings(c: Context, rc: Int) = PendingIntent.getActivity(c, rc, Intent(c, SettingsActivity::class.java).putExtra("section", "sensor")
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    private fun announce(c: Context, start: Long) {
        if (!Store(c).onFor("sensor")) return
        try {
            val nm = c.getSystemService(NotificationManager::class.java) ?: return
            // "Confirm" opens the confirmation popup in Settings — nothing is confirmed without it
            val ok = PendingIntent.getActivity(c, NOTE_NEW + 3, Intent(c, SettingsActivity::class.java).putExtra("section", "sensor").putExtra("confirm_sensor", true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val end = start + days(c) * DAY
            val text = L.s("Started {0} · ends {1}. Confirm, or correct the time.").replace("{0}", fmt(start)).replace("{1}", fmt(end))
            nm.notifyLog(NOTE_NEW, builder(c).setSmallIcon(c.applicationInfo.icon).setContentTitle("🩹 " + L.s("New sensor detected"))
                .setContentText(text).setStyle(Notification.BigTextStyle().bigText(text)).setAutoCancel(true).setContentIntent(openSettings(c, NOTE_NEW + 1))
                .addAction(@Suppress("DEPRECATION") Notification.Action.Builder(0, L.s("Confirm ✓"), ok).build())
                .addAction(@Suppress("DEPRECATION") Notification.Action.Builder(0, L.s("Correct"), openSettings(c, NOTE_NEW + 2)).build()).build())
            Sounds.after(c, "sensor")
        } catch (_: Exception) { }
    }

    fun confirm(c: Context) {
        val i = current(c) ?: return
        Store(c).raw.edit().putString(OK, i.sn).apply()
        try { c.getSystemService(NotificationManager::class.java)?.cancel(NOTE_NEW) } catch (_: Exception) { }
        ErrorLog.e("Sensor", "sensor start confirmed")
    }

    fun correctStart(c: Context, ts: Long) {
        val i = current(c)
        val sn = if (i == null || i.manual) "manual" else i.sn
        Store(c).raw.edit().putString(FIX, "$sn|$ts").putString(OK, sn).apply()
        ErrorLog.e("Sensor", "sensor start corrected to ${fmt(ts)}")
    }

    fun startedNow(c: Context) {
        Store(c).raw.edit().putString(FIX, "manual|${System.currentTimeMillis()}").apply()
        ErrorLog.e("Sensor", "new sensor entered by hand")
    }

    /** Reminder times for the current sensor: 2 days, 1 day, every 3 h from 08:00 on the last day, and the end. */
    fun slots(i: Info): List<Pair<String, Long>> {
        val end = i.end
        val out = mutableListOf("d2" to end - 2 * DAY, "d1" to end - DAY)
        val cal = Calendar.getInstance().apply { timeInMillis = end; set(Calendar.HOUR_OF_DAY, 8); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
        while (cal.timeInMillis < end) { if (cal.timeInMillis > end - DAY + 3600_000L) out += "h${cal.get(Calendar.HOUR_OF_DAY)}" to cal.timeInMillis; cal.add(Calendar.HOUR_OF_DAY, 3) }
        out += "end" to end
        return out.sortedBy { it.second }
    }

    private fun reminders(c: Context) {
        val st = Store(c); val i = current(c) ?: return
        val now = System.currentTimeMillis()
        if (now > i.end + DAY) return
        val due = slots(i).filter { it.second <= now && !st.raw.getBoolean("sensor_rt_done_${i.sn}_${i.start}_${it.first}", false) }
        if (due.isEmpty()) return
        val e = st.raw.edit(); due.forEach { e.putBoolean("sensor_rt_done_${i.sn}_${i.start}_${it.first}", true) }; e.apply()
        val last = due.last()
        if (now - last.second > 3 * 3600_000L || !st.onFor("sensor")) return          // too old (phone was off) or switched off
        val left = i.end - now
        val title = "🩹 " + when {
            last.first == "end" -> L.s("Sensor has ended — change it now")
            left > 36 * 3600_000L -> L.s("Sensor ends in 2 days")
            left > 12 * 3600_000L && last.first == "d1" -> L.s("Sensor ends tomorrow")
            else -> L.s("Sensor ends today at {0}").replace("{0}", SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(i.end)))
        }
        val text = (i.model.ifBlank { L.s("Sensor") }) + " · " + L.s("ends {0}").replace("{0}", fmt(i.end)) + " · " + L.s("prepare a new sensor")
        try {
            c.getSystemService(NotificationManager::class.java)?.notifyLog(NOTE, builder(c).setSmallIcon(c.applicationInfo.icon)
                .setContentTitle(title).setContentText(text).setAutoCancel(true).setContentIntent(openSettings(c, NOTE)).build())
            Sounds.after(c, "sensor")
            ErrorLog.e("Alert", "sensor reminder: ${last.first}")
        } catch (_: Exception) { }
    }

    fun leftText(i: Info): String {
        val left = i.end - System.currentTimeMillis()
        if (left <= 0) return L.s("ended")
        val d = left / DAY; val h = (left % DAY) / 3600_000L
        return if (d > 0) L.s("{0} d {1} h left").replace("{0}", "$d").replace("{1}", "$h") else L.s("{0} h left").replace("{0}", "$h")
    }

    /** For the AI and the doctor report. */
    fun aiText(c: Context): String {
        val i = current(c) ?: return ""
        val h = history(c).takeLast(6)
        return "Sensor: ${i.model.ifBlank { "model not set" }}, life ${i.days} days, current started ${fmt(i.start)}, ends ${fmt(i.end)} (${leftText(i)})." +
            (if (h.isNotEmpty()) " Previous sensors: " + h.joinToString("; ") { (s, e, _) ->
                val d = (e - s) / 3600_000.0 / 24
                "${fmt(s)} → ${fmt(e)} (${"%.1f".format(Locale.US, d)} days${if (d < i.days - 1) ", ended early" else ""})" } + "." else "") +
            " Readings in the first 24 h of a sensor can be less accurate.\n"
    }

    fun photo(c: Context) = File(c.filesDir, PHOTO)
}

class SensorReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent?) { }     // kept for old notifications: confirming now needs the popup
}

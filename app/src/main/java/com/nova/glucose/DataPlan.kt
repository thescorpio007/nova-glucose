package com.nova.glucose

import android.app.AppOpsManager
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.usage.NetworkStatsManager
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.os.Build
import android.os.Process
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 📶 Mobile data plan (each phone its own): renewal date + length (days, a set end date, or monthly), optional GB limit and note.
 * Reminders 3 days, 1 day and on the end day; "Renewed ✓" starts the next period. With usage access Nova also counts the mobile
 * data used this period (warns at 80 % and 95 %). The patient's phone shares its plan status with the family.
 */
object DataPlan {
    private const val START = "plan_start"; private const val MODE = "plan_mode"; private const val DAYS = "plan_days"
    private const val END = "plan_end"; private const val GB = "plan_gb"; private const val NOTE_T = "plan_note"
    private const val ST = "sync_plan"                       // the patient's plan status (family phones)
    private const val NOTE = 7999
    private const val DAY = 24 * 3600_000L

    fun start(c: Context) = Store(c).raw.getLong(START, 0L)
    fun mode(c: Context) = Store(c).raw.getString(MODE, "days") ?: "days"
    fun days(c: Context) = Store(c).raw.getInt(DAYS, 30)
    fun gb(c: Context) = (Store(c).raw.getString(GB, "") ?: "").toDoubleOrNull() ?: 0.0
    fun note(c: Context) = Store(c).raw.getString(NOTE_T, "") ?: ""
    fun on(c: Context) = start(c) > 0

    fun set(c: Context, start: Long, mode: String, days: Int, end: Long, gb: String, note: String) {
        Store(c).raw.edit().putLong(START, start).putString(MODE, mode).putInt(DAYS, days.coerceIn(1, 400)).putLong(END, end)
            .putString(GB, gb.trim().replace(',', '.')).putString(NOTE_T, note.trim()).putLong("plan_sent", 0L).apply()
    }
    fun clear(c: Context) { Store(c).raw.edit().putLong(START, 0L).putLong("plan_sent", 0L).apply() }

    fun end(c: Context): Long {
        val s = start(c); if (s <= 0) return 0L
        return when (mode(c)) {
            "end" -> Store(c).raw.getLong(END, 0L).takeIf { it > s } ?: (s + 30 * DAY)
            "monthly" -> Calendar.getInstance().apply { timeInMillis = s; add(Calendar.MONTH, 1) }.timeInMillis
            else -> s + days(c) * DAY
        }
    }

    /** Next period starts where this one ended (or today, if it ended more than a week ago). */
    fun renewed(c: Context) {
        val s = start(c); val e = end(c); val now = System.currentTimeMillis()
        val ns = if (e > 0 && now - e < 7 * DAY) e else now
        val ed = Store(c).raw.edit().putLong(START, ns).putLong("plan_sent", 0L)
        if (mode(c) == "end" && e > s) ed.putLong(END, ns + (e - s))
        ed.apply()
        try { c.getSystemService(NotificationManager::class.java)?.cancel(NOTE) } catch (_: Exception) { }
        ErrorLog.e("Plan", "data plan renewed: ${fmt(ns)} → ${fmt(end(c))}")
    }

    private fun fmt(ts: Long) = SimpleDateFormat("EEE d MMM", Locale.getDefault()).format(Date(ts))

    // ------------------------------------------------------------------ usage (needs usage access)
    fun usageAllowed(c: Context): Boolean = try {
        val ao = c.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
        @Suppress("DEPRECATION")
        val m = if (Build.VERSION.SDK_INT >= 29) ao.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), c.packageName)
            else ao.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), c.packageName)
        m == AppOpsManager.MODE_ALLOWED
    } catch (_: Exception) { false }

    /** Mobile data used since the plan started, in GB, or null. */
    fun usedGb(c: Context): Double? {
        if (!on(c) || !usageAllowed(c)) return null
        return try {
            val nsm = c.getSystemService(NetworkStatsManager::class.java) ?: return null
            @Suppress("DEPRECATION")
            val b = nsm.querySummaryForDevice(ConnectivityManager.TYPE_MOBILE, null, start(c), System.currentTimeMillis())
            (b.rxBytes + b.txBytes) / 1_000_000_000.0
        } catch (_: Exception) { null }
    }

    // ------------------------------------------------------------------ every minute
    fun maybe(c: Context) {
        val st = Store(c); val now = System.currentTimeMillis()
        if (on(c)) {
            val e = end(c); val key = "plan_done_${start(c)}_"
            val endDay = Calendar.getInstance().apply { timeInMillis = e; set(Calendar.HOUR_OF_DAY, 9); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0) }.timeInMillis
            val slots = listOf("d3" to e - 3 * DAY, "d1" to e - DAY, "end" to minOf(endDay, e - 3600_000L))
            val due = slots.filter { it.second <= now && !st.raw.getBoolean(key + it.first, false) }
            if (due.isNotEmpty()) {
                val ed = st.raw.edit(); due.forEach { ed.putBoolean(key + it.first, true) }; ed.apply()
                val last = due.last()
                if (now - last.second < 6 * 3600_000L && now < e + DAY) note(c, when (last.first) {
                    "d3" -> L.s("Mobile data plan ends in 3 days")
                    "d1" -> L.s("Mobile data plan ends tomorrow")
                    else -> L.s("Mobile data plan ends today")
                } + " (${fmt(e)})")
            }
            // usage warnings
            val g = gb(c)
            if (g > 0 && now - st.raw.getLong("plan_used_ts", 0L) > 15 * 60_000L) {
                st.raw.edit().putLong("plan_used_ts", now).apply()
                usedGb(c)?.let { u ->
                    st.raw.edit().putString("plan_used", "%.2f".format(Locale.US, u)).apply()
                    listOf(95, 80).firstOrNull { u >= g * it / 100.0 }?.let { pct ->
                        val k = key + "pct$pct"
                        if (!st.raw.getBoolean(k, false)) {
                            st.raw.edit().putBoolean(k, true).putBoolean(key + "pct80", true).apply()
                            note(c, L.s("{0}% of the mobile data used").replace("{0}", "$pct") + " · " +
                                "%.1f / %.0f GB".format(Locale.US, u, g))
                        }
                    }
                }
            }
        }
        // the patient's phone tells the family (on change, or every hour)
        if (st.isPatient && st.syncFam.isNotBlank()) {
            val sig = "${start(c)}|${end(c)}|${gb(c)}|${st.raw.getString("plan_used", "")}"
            if (sig != st.raw.getString("plan_sig", "") || now - st.raw.getLong("plan_sent", 0L) > 3600_000L) {
                st.raw.edit().putString("plan_sig", sig).putLong("plan_sent", now).apply()
                Db.get(c).queue("plan-$now", "plan", kick = false)
            }
        }
    }

    private fun note(c: Context, title: String) {
        if (!Store(c).onFor("plan")) return
        try {
            val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(c, Sounds.channel(c, "plan")) else @Suppress("DEPRECATION") Notification.Builder(c)
            val open = PendingIntent.getActivity(c, NOTE, Intent(c, SettingsActivity::class.java).putExtra("section", "plan").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val text = note(c).ifBlank { L.s("Renew it, then tap Renewed ✓ in Settings.") }
            c.getSystemService(NotificationManager::class.java)?.notify(NOTE, b.setSmallIcon(c.applicationInfo.icon).setContentTitle("📶 $title")
                .setContentText(text).setAutoCancel(true).setContentIntent(open).build())
            Sounds.after(c, "plan")
            ErrorLog.e("Alert", "data plan: $title")
        } catch (_: Exception) { }
    }

    // ------------------------------------------------------------------ family sync (patient → family)
    fun item(c: Context, gid: String): JSONObject? {
        val st = Store(c); if (!st.isPatient) return null
        return JSONObject().put("t", "plan").put("g", gid).put("u", System.currentTimeMillis()).put("on", on(c))
            .put("s", start(c)).put("e", end(c)).put("gb", gb(c)).put("used", st.raw.getString("plan_used", "")).put("ua", usageAllowed(c))
    }

    fun received(c: Context, it: JSONObject): String {
        val st = Store(c); if (st.isPatient) return ""
        val old = try { JSONObject(st.raw.getString(ST, "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
        if (old.optLong("u") >= it.optLong("u")) return ""
        val x = JSONObject(it.toString()); x.remove("t"); x.remove("g")
        st.raw.edit().putString(ST, x.toString()).apply()
        return "plan"
    }

    /** Family phone: one line about the patient's plan, or null. */
    fun patientLine(c: Context): String? {
        val o = try { JSONObject(Store(c).raw.getString(ST, "") ?: "") } catch (_: Exception) { return null }
        if (!o.optBoolean("on")) return if (o.has("u")) L.s("Her phone: no data plan entered") else null
        val e = o.optLong("e"); val left = (e - System.currentTimeMillis()) / DAY
        val used = o.optString("used").toDoubleOrNull(); val g = o.optDouble("gb", 0.0)
        return L.s("Her phone: plan ends {0}").replace("{0}", fmt(e)) + " (" + (if (left >= 0) L.s("{0} days left").replace("{0}", "$left") else L.s("ended")) + ")" +
            (if (used != null && g > 0) " · " + "%.1f / %.0f GB".format(Locale.US, used, g) else if (used != null) " · " + "%.1f GB".format(Locale.US, used) else "")
    }
}

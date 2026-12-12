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
    /** Daily plan: renewal time (minutes after midnight, default 00:00). */
    fun renewMin(c: Context) = Store(c).raw.getInt("plan_renew_min", 0).coerceIn(0, 1439)
    fun warn1(c: Context) = Store(c).raw.getInt("plan_w1", 80).coerceIn(10, 99)
    fun warn2(c: Context) = Store(c).raw.getInt("plan_w2", 95).coerceIn(10, 99)
    fun reserveMb(c: Context) = Store(c).raw.getInt("plan_reserve_mb", 150).coerceIn(0, 2000)
    fun setExtra(c: Context, renewMin: Int, w1: Int, w2: Int, reserveMb: Int) =
        Store(c).raw.edit().putInt("plan_renew_min", renewMin.coerceIn(0, 1439)).putInt("plan_w1", minOf(w1, w2).coerceIn(10, 99))
            .putInt("plan_w2", maxOf(w1, w2).coerceIn(10, 99)).putInt("plan_reserve_mb", reserveMb.coerceIn(0, 2000)).apply()

    /** Start of the current period (daily: the last renewal time). */
    fun periodStart(c: Context): Long {
        if (mode(c) != "daily") return start(c)
        val now = System.currentTimeMillis(); val m = renewMin(c)
        val cal = Calendar.getInstance().apply { timeInMillis = now; set(Calendar.HOUR_OF_DAY, m / 60); set(Calendar.MINUTE, m % 60); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
        if (cal.timeInMillis > now) cal.add(Calendar.DAY_OF_MONTH, -1)
        return cal.timeInMillis
    }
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
            "daily" -> periodStart(c) + DAY
            "end" -> Store(c).raw.getLong(END, 0L).takeIf { it > s } ?: (s + 30 * DAY)
            "monthly" -> Calendar.getInstance().apply { timeInMillis = s; add(Calendar.MONTH, 1) }.timeInMillis
            else -> s + days(c) * DAY
        }
    }

    /** Preview of the next period for the confirmation popup: start → end. */
    fun preview(c: Context): Pair<Long, Long> {
        val s = start(c); val e = end(c); val now = System.currentTimeMillis()
        val ns = if (e > 0 && now - e < 7 * DAY) e else now
        val ne = when (mode(c)) {
            "end" -> ns + (e - s); "monthly" -> Calendar.getInstance().apply { timeInMillis = ns; add(Calendar.MONTH, 1) }.timeInMillis
            else -> ns + days(c) * DAY
        }
        return ns to ne
    }
    fun fmtDay(ts: Long) = fmt(ts)

    /** Next period starts where this one ended (or today, if it ended more than a week ago). Only after the popup is confirmed. */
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
            val b = nsm.querySummaryForDevice(ConnectivityManager.TYPE_MOBILE, null, periodStart(c), System.currentTimeMillis())
            (b.rxBytes + b.txBytes) / 1_000_000_000.0
        } catch (_: Exception) { null }
    }

    // ------------------------------------------------------------------ every minute
    fun maybe(c: Context) {
        val st = Store(c); val now = System.currentTimeMillis()
        if (on(c)) {
            val ps = periodStart(c); val e = end(c); val key = "plan_done_${ps}_"
            if (mode(c) != "daily") {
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
            }
            // usage warnings (adjustable %, default 80 / 95) — every 5 min
            val g = gb(c)
            if (g > 0 && now - st.raw.getLong("plan_used_ts", 0L) > 5 * 60_000L) {
                st.raw.edit().putLong("plan_used_ts", now).apply()
                usedGb(c)?.let { u ->
                    st.raw.edit().putString("plan_used", "%.2f".format(Locale.US, u)).putLong("plan_used_ps", ps).apply()
                    listOf(100, warn2(c), warn1(c)).firstOrNull { u >= g * it / 100.0 }?.let { pct ->
                        val k = key + "pct$pct"
                        if (!st.raw.getBoolean(k, false)) {
                            val ed = st.raw.edit(); listOf(100, warn2(c), warn1(c)).filter { it <= pct }.forEach { ed.putBoolean(key + "pct$it", true) }; ed.apply()
                            note(c, (if (pct >= 100) L.s("Mobile data used up") else L.s("{0}% of the mobile data used").replace("{0}", "$pct")) + " · " +
                                "%.2f / %.2f GB".format(Locale.US, u, g) + if (mode(c) == "daily") " · " + L.s("renews at {0}").replace("{0}", hm(renewMin(c))) else "")
                        }
                    }
                }
            }
        }
        if (st.isPatient) try { reserve(c) } catch (e: Exception) { ErrorLog.e("Plan", "reserve: ${e.javaClass.simpleName}") }
        // the patient's phone tells the family (on change, or every hour)
        if (st.isPatient && st.syncFam.isNotBlank()) {
            val sig = "${start(c)}|${end(c)}|${gb(c)}|${st.raw.getString("plan_used", "")}|${st.raw.getString("dr_paused", "")}"
            if (sig != st.raw.getString("plan_sig", "") || now - st.raw.getLong("plan_sent", 0L) > 3600_000L) {
                st.raw.edit().putString("plan_sig", sig).putLong("plan_sent", now).apply()
                Db.get(c).queue("plan-$now", "plan", kick = false)
            }
        }
    }

    fun hm(min: Int) = "%02d:%02d".format(min / 60, min % 60)

    // ------------------------------------------------------------------ 🛡 data reserve (her phone, device owner)
    /** Apps never paused by the reserve (parents can add / remove; system apps are never paused). */
    fun allowList(c: Context): Set<String> {
        val raw = Store(c).raw.getString("plan_allow", null)
        if (raw != null) return raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }.toSet() + c.packageName
        val d = mutableSetOf(c.packageName, "com.huawei.health", "nl.appyhapps.healthsync")
        PhoneHealth.libre(c)?.let { d += it }
        try { (c.getSystemService(Context.TELECOM_SERVICE) as android.telecom.TelecomManager).defaultDialerPackage?.let { d += it } } catch (_: Exception) { }
        try { android.provider.Telephony.Sms.getDefaultSmsPackage(c)?.let { d += it } } catch (_: Exception) { }
        return d
    }
    fun setAllow(c: Context, pkg: String, allow: Boolean) {
        val cur = allowList(c).toMutableSet(); if (allow) cur += pkg else cur -= pkg
        Store(c).raw.edit().putString("plan_allow", cur.joinToString(",")).apply()
    }
    fun paused(c: Context): List<String> = (Store(c).raw.getString("dr_paused", "") ?: "").split(',').filter { it.isNotBlank() }

    /** Mobile data used per app since the period started: package → MB (biggest first). */
    fun perApp(c: Context): List<Pair<String, Double>> {
        if (!usageAllowed(c)) return emptyList()
        val nsm = c.getSystemService(NetworkStatsManager::class.java) ?: return emptyList()
        val byUid = HashMap<Int, Long>()
        try {
            @Suppress("DEPRECATION")
            val ns = nsm.querySummary(ConnectivityManager.TYPE_MOBILE, null, periodStart(c), System.currentTimeMillis())
            val bk = android.app.usage.NetworkStats.Bucket()
            while (ns.hasNextBucket()) { ns.getNextBucket(bk); byUid[bk.uid] = (byUid[bk.uid] ?: 0L) + bk.rxBytes + bk.txBytes }
            ns.close()
        } catch (_: Exception) { return emptyList() }
        val pm = c.packageManager
        return byUid.flatMap { (uid, b) -> (pm.getPackagesForUid(uid)?.toList() ?: emptyList()).map { it to b / 1_000_000.0 } }
            .filter { it.second >= 0.5 }.sortedByDescending { it.second }
    }
    fun label(c: Context, p: String): String = try { c.packageManager.getApplicationLabel(c.packageManager.getApplicationInfo(p, 0)).toString() } catch (_: Exception) { p }
    private fun system(c: Context, p: String) = try { (c.packageManager.getApplicationInfo(p, 0).flags and (android.content.pm.ApplicationInfo.FLAG_SYSTEM or android.content.pm.ApplicationInfo.FLAG_UPDATED_SYSTEM_APP)) != 0 } catch (_: Exception) { true }

    private fun onData(c: Context): Boolean = try {
        val cm = c.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val cap = cm.getNetworkCapabilities(cm.activeNetwork)
        cap != null && cap.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) && !cap.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)
    } catch (_: Exception) { false }

    /** On mobile data, when the plan has only the reserve left: pause every app that used mobile data and isn't allowed.
     *  On Wi-Fi, or once the plan renews: everything released. */
    private fun reserve(c: Context) {
        val st = Store(c); val now = System.currentTimeMillis()
        if (now - st.raw.getLong("dr_last", 0L) < 60_000L) return
        st.raw.edit().putLong("dr_last", now).apply()
        val owner = Net.owner(c)
        val g = gb(c); val ps = periodStart(c)
        val used = if (st.raw.getLong("plan_used_ps", 0L) == ps) st.raw.getString("plan_used", "")?.toDoubleOrNull() else null
        val reached = on(c) && owner && g > 0 && used != null && used * 1000 >= g * 1000 - reserveMb(c)
        val pause = reached && onData(c)
        val cur = paused(c)
        if (!pause) {
            if (cur.isNotEmpty()) { suspend(c, cur, false); st.raw.edit().putString("dr_paused", "").apply()
                ErrorLog.e("Plan", "data reserve: ${cur.size} app(s) released (" + (if (!reached) "plan renewed" else "on Wi-Fi") + ")") }
            return
        }
        val allow = allowList(c)
        val want = perApp(c).map { it.first }.filter { it !in allow && !system(c, it) && it != c.packageName }
        val add = want - cur.toSet()
        if (add.isEmpty()) return
        val failed = suspend(c, add, true)
        val now2 = (cur + add - failed.toSet()).distinct()
        st.raw.edit().putString("dr_paused", now2.joinToString(",")).apply()
        ErrorLog.e("Plan", "data reserve reached (${"%.2f".format(Locale.US, used)} of ${"%.2f".format(Locale.US, g)} GB, keeping ${reserveMb(c)} MB): paused ${add.joinToString { label(c, it) }}")
        if (!st.raw.getBoolean("dr_noted_$ps", false)) {
            st.raw.edit().putBoolean("dr_noted_$ps", true).apply()
            note(c, L.s("Some apps are paused until {0} to keep data for your glucose readings").replace("{0}", if (mode(c) == "daily") hm(renewMin(c)) else fmt(end(c))), L.s("They work normally on Wi-Fi."))
        }
    }

    private fun suspend(c: Context, pkgs: List<String>, on: Boolean): List<String> = try {
        val dpm = c.getSystemService(Context.DEVICE_POLICY_SERVICE) as android.app.admin.DevicePolicyManager
        dpm.setPackagesSuspended(Guard.admin(c), pkgs.toTypedArray(), on).toList()
    } catch (e: Exception) { ErrorLog.e("Plan", "pause apps: ${e.javaClass.simpleName}"); pkgs }

    private fun note(c: Context, title: String, body: String? = null) {
        if (!Store(c).onFor("plan")) return
        try {
            val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(c, Sounds.channel(c, "plan")) else @Suppress("DEPRECATION") Notification.Builder(c)
            val open = PendingIntent.getActivity(c, NOTE, Intent(c, SettingsActivity::class.java).putExtra("section", "plan").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val text = body ?: note(c).ifBlank { L.s("Renew it, then tap Renewed ✓ in Settings.") }
            c.getSystemService(NotificationManager::class.java)?.notifyLog(NOTE, b.setSmallIcon(c.applicationInfo.icon).setContentTitle("📶 $title")
                .setContentText(text).setAutoCancel(true).setContentIntent(open).build())
            Sounds.after(c, "plan")
            ErrorLog.e("Alert", "data plan: $title")
        } catch (_: Exception) { }
    }

    // ------------------------------------------------------------------ family sync (patient → family)
    fun item(c: Context, gid: String): JSONObject? {
        val st = Store(c); if (!st.isPatient) return null
        return JSONObject().put("t", "plan").put("g", gid).put("u", System.currentTimeMillis()).put("on", on(c))
            .put("s", periodStart(c)).put("e", end(c)).put("gb", gb(c)).put("used", st.raw.getString("plan_used", "")).put("ua", usageAllowed(c))
            .put("mode", mode(c)).put("rm", renewMin(c)).put("paused", paused(c).joinToString(", ") { label(c, it) })
            .put("top", try { perApp(c).take(5).joinToString(", ") { label(c, it.first) + " " + "%.0f MB".format(Locale.US, it.second) } } catch (_: Exception) { "" })
    }

    fun received(c: Context, it: JSONObject): String {
        val st = Store(c); if (st.isPatient) return ""
        val old = try { JSONObject(st.raw.getString(ST, "{}") ?: "{}") } catch (_: Exception) { JSONObject() }
        if (old.optLong("u") >= it.optLong("u")) return ""
        val x = JSONObject(it.toString()); x.remove("t"); x.remove("g")
        st.raw.edit().putString(ST, x.toString()).apply()
        // 3a: tell the parents when her data is used up, and when apps get paused to keep the reserve
        val used = x.optString("used").toDoubleOrNull(); val g = x.optDouble("gb", 0.0); val ps = x.optLong("s")
        val fresh = System.currentTimeMillis() - x.optLong("u") < 30 * 60_000L
        val until = if (x.optString("mode") == "daily") hm(x.optInt("rm", 0)) else fmt(x.optLong("e"))
        if (fresh && used != null && g > 0 && used >= g && !st.raw.getBoolean("plan_up_$ps", false)) {
            st.raw.edit().putBoolean("plan_up_$ps", true).apply()
            note(c, L.s("Her phone: mobile data used up — Wi-Fi only until {0}").replace("{0}", until), "")
        }
        if (fresh && x.optString("paused").isNotBlank() && old.optString("paused").isBlank()) note(c, L.s("Her phone: apps paused to keep data for her readings ({0})").replace("{0}", x.optString("paused")), "")
        return "plan"
    }

    /** Family phone: one line about the patient's plan, or null. */
    fun patientLine(c: Context): String? {
        val o = try { JSONObject(Store(c).raw.getString(ST, "") ?: "") } catch (_: Exception) { return null }
        if (!o.optBoolean("on")) return if (o.has("u")) L.s("Her phone: no data plan entered") else null
        val e = o.optLong("e"); val left = (e - System.currentTimeMillis()) / DAY
        val used = o.optString("used").toDoubleOrNull(); val g = o.optDouble("gb", 0.0)
        if (o.optString("mode") == "daily") return L.s("Her phone: daily {0} GB").replace("{0}", "%.2f".format(Locale.US, g)) +
            (if (used != null) " · " + L.s("{0} GB used today").replace("{0}", "%.2f".format(Locale.US, used)) else "") +
            " · " + L.s("renews {0}").replace("{0}", hm(o.optInt("rm", 0))) +
            (if (o.optString("paused").isNotBlank()) "\n⏸ " + L.s("Paused") + ": " + o.optString("paused") else "") +
            (if (o.optString("top").isNotBlank()) "\n" + L.s("Top apps today") + ": " + o.optString("top") else "")
        return L.s("Her phone: plan ends {0}").replace("{0}", fmt(e)) + " (" + (if (left >= 0) L.s("{0} days left").replace("{0}", "$left") else L.s("ended")) + ")" +
            (if (used != null && g > 0) " · " + "%.1f / %.0f GB".format(Locale.US, used, g) else if (used != null) " · " + "%.1f GB".format(Locale.US, used) else "") +
            (if (o.optString("paused").isNotBlank()) "\n⏸ " + L.s("Paused") + ": " + o.optString("paused") else "")
    }
}

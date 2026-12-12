package com.nova.glucose

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * 🔮 Risk forecast (estimate, never a dose): the next 60 min from
 *  • the speed of change (last 15–20 min),
 *  • rapid insulin still active (recorded R doses, aspart curve, action ≈ 4 h),
 *  • food still being absorbed (recorded meals; meals without carbs widen the band),
 *  • an ongoing illness incident (highs more likely).
 * Without the correction factor / carb ratio (family's choice), insulin and food change how long the current trend lasts
 * (they slow it down or keep it going) and how wide the band is — they are not turned into mg/dL by a dose formula.
 */
object Forecast {
    const val HORIZON = 60
    data class Point(val ts: Long, val mg: Int, val lo: Int, val hi: Int)
    data class Result(
        val now: Long, val mg: Int, val slope: Double, val points: List<Point>,
        val iob: Double, val cob: Int, val unknownMeal: Boolean, val illness: String,
        val lowIn: Int?, val urgentLowIn: Int?, val veryHighIn: Int?, val minMg: Int, val maxMg: Int
    )

    private const val DIA = 240.0      // rapid action, minutes
    private const val PEAK = 75.0      // aspart peak, minutes

    /** Fraction of a rapid dose still active after [t] minutes (exponential insulin curve, as in open-source closed loops). */
    fun iobFraction(t: Double): Double {
        if (t <= 0) return 1.0; if (t >= DIA) return 0.0
        val tau = PEAK * (1 - PEAK / DIA) / (1 - 2 * PEAK / DIA)
        val a = 2 * tau / DIA; val s = 1 / (1 - a + (1 + a) * exp(-DIA / tau))
        return 1 - s * (1 - a) * ((t * t / (tau * DIA * (1 - a)) - t / tau - 1) * exp(-t / tau) + 1)
    }

    fun compute(c: Context, now: Long = System.currentTimeMillis()): Result? {
        val st = Store(c); val db = Db.get(c)
        val rs = db.readings(now - 40 * 60_000L, now).sortedBy { it.ts }
        val last = rs.lastOrNull() ?: return null
        if (now - last.ts > 20 * 60_000L) return null                       // no fresh reading: no forecast
        val base = rs.filter { it.ts >= last.ts - 20 * 60_000L }
        // speed: least squares over the last 15–20 min (mg/dL per min)
        val slope = if (base.size >= 3) {
            val xs = base.map { (it.ts - last.ts) / 60_000.0 }; val ys = base.map { it.mg.toDouble() }
            val mx = xs.average(); val my = ys.average()
            val den = xs.sumOf { (it - mx) * (it - mx) }
            if (den > 0) xs.indices.sumOf { (xs[it] - mx) * (ys[it] - my) } / den else 0.0
        } else 0.0
        val doses = db.doses(now - DIA.toLong() * 60_000L).noDup().filter { it.kind == "rapid" && it.ts <= now }
        val iob = doses.sumOf { it.units * iobFraction((now - it.ts) / 60_000.0) }
        val iob30 = doses.sumOf { it.units * iobFraction((now + 30 * 60_000L - it.ts) / 60_000.0) }
        val meals = db.meals(60).filter { it.ts in (now - 4 * 3600_000L)..now }
        val cob = meals.filter { it.known }.sumOf { m -> val left = 1 - (now - m.ts) / (180 * 60_000.0); if (left > 0) (m.carbs * left).toInt() else 0 }
        val unknownMeal = meals.any { !it.known && now - it.ts < 3 * 3600_000L }
        val illness = try { db.incidents(now - 14 * 24 * 3600_000L).firstOrNull { it.ongoing }?.kind ?: "" } catch (_: Exception) { "" }
        // how long the current trend keeps going (minutes): insulin and food keep a fall / rise going, or slow it down
        val insulinActive = iob - iob30 >= 0.3            // insulin still working in the next 30 min
        val foodActive = cob >= 10 || unknownMeal
        var tau = 25.0
        if (slope < 0) { if (insulinActive) tau += 20; if (foodActive) tau -= 10 }
        if (slope > 0) { if (foodActive) tau += 20; if (insulinActive) tau -= 10; if (illness.isNotBlank()) tau += 10 }
        tau = tau.coerceIn(10.0, 60.0)
        val s = slope.coerceIn(-4.0, 4.0)
        val pts = mutableListOf<Point>()
        var lowIn: Int? = null; var ulIn: Int? = null; var vhIn: Int? = null
        for (m in 5..HORIZON step 5) {
            val delta = s * tau * (1 - exp(-m / tau))
            var v = last.mg + delta
            // a drift when there is no trend: insulin alone pulls down a little, food alone pushes up a little
            if (abs(s) < 0.3) { if (insulinActive && !foodActive) v -= m * 0.25; if (foodActive && !insulinActive) v += m * 0.25 }
            val mg = v.toInt().coerceIn(39, 450)
            var width = 6 + 0.45 * m + abs(s) * m * 0.15
            if (unknownMeal) width += 0.25 * m; if (illness.isNotBlank()) width += 0.15 * m; if (base.size < 3) width += 10
            val w = width.toInt()
            val t = last.ts + m * 60_000L
            pts += Point(t, mg, max(39, mg - w), min(450, mg + w))
            val minsFromNow = ((t - now) / 60_000).toInt()
            if (minsFromNow > 0) {
                if (lowIn == null && mg < st.low && last.mg >= st.low) lowIn = minsFromNow
                if (ulIn == null && mg <= st.urgentLow && last.mg > st.urgentLow) ulIn = minsFromNow
                if (vhIn == null && mg >= st.veryHigh && last.mg < st.veryHigh) vhIn = minsFromNow
            }
        }
        return Result(now, last.mg, slope, pts, iob, cob, unknownMeal, illness, lowIn, ulIn, vhIn, pts.minOf { it.mg }, pts.maxOf { it.mg })
    }

    private fun u(x: Double) = if (x % 1.0 == 0.0) x.toInt().toString() else "%.1f".format(java.util.Locale.US, x)

    /** One line under the glucose card. */
    fun line(r: Result): String {
        val end = r.points.last()
        val parts = mutableListOf("🔮 " + L.s("Next {0} min").replace("{0}", "$HORIZON") + ": ${r.mg} → ~${end.mg} (${end.lo}–${end.hi})")
        if (r.iob >= 0.1) parts += L.s("R still active: {0} u").replace("{0}", u(r.iob))
        if (r.cob > 0) parts += L.s("food active: {0} g").replace("{0}", "${r.cob}")
        if (r.unknownMeal) parts += L.s("meal without carbs")
        if (r.illness.isNotBlank()) parts += "🤒 " + L.s(r.illness)
        return parts.joinToString(" · ")
    }
    fun warning(r: Result): String? = when {
        r.urgentLowIn != null -> "⚠ " + L.s("Urgent low expected in ~{0} min").replace("{0}", "${r.urgentLowIn}") + " (${r.minMg})"
        r.lowIn != null -> "⚠ " + L.s("Low expected in ~{0} min").replace("{0}", "${r.lowIn}") + " (${r.minMg})"
        r.veryHighIn != null -> "⚠ " + L.s("Very high expected in ~{0} min").replace("{0}", "${r.veryHighIn}") + " (${r.maxMg})"
        else -> null
    }

    /** For the AI: the forecast in plain words. */
    fun aiText(c: Context): String {
        val r = compute(c) ?: return ""
        return "Forecast (estimate by the app, trend + active insulin + food, next $HORIZON min): " + line(r).removePrefix("🔮 ") +
            (warning(r)?.let { " · $it" } ?: "") + "\n"
    }

    // ------------------------------------------------------------ early warnings (normal alerts, family's choice)
    private const val NOTE = 7940
    fun maybeWarn(c: Context) {
        val st = Store(c); if (!st.onFor("forecast")) return
        val r = compute(c) ?: return
        val w = warning(r) ?: return
        val kind = if (r.urgentLowIn != null || r.lowIn != null) "low" else "high"
        val now = System.currentTimeMillis()
        if (now - st.raw.getLong("fc_warn_$kind", 0L) < 30 * 60_000L) return
        st.raw.edit().putLong("fc_warn_$kind", now).apply()
        ErrorLog.e("Alert", "forecast: $w")
        try {
            val nm = c.getSystemService(NotificationManager::class.java) ?: return
            val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(c, Sounds.channel(c, "forecast")) else @Suppress("DEPRECATION") Notification.Builder(c)
            val open = PendingIntent.getActivity(c, NOTE, Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), PendingIntent.FLAG_IMMUTABLE)
            val text = line(r) + "\n" + L.s("Estimate by Nova — check the reading and follow her care plan.")
            nm.notifyLog(NOTE, b.setSmallIcon(android.R.drawable.stat_sys_warning).setContentTitle(w).setContentText(line(r))
                .setStyle(Notification.BigTextStyle().bigText(text)).setContentIntent(open).setAutoCancel(true).build())
            Sounds.after(c, "forecast")
        } catch (_: Exception) { }
    }

    // ------------------------------------------------------------ 📋 risk patterns (AI, weekly summary, doctor report)
    /** Lows and highs of the last [days] days with what came before them, and the patterns that repeat. */
    fun patterns(c: Context, days: Int): String {
        val st = Store(c); val db = Db.get(c); val now = System.currentTimeMillis(); val from = now - days * 24 * 3600_000L
        val rs = db.readings(from, now).sortedBy { it.ts }
        if (rs.size < 10) return ""
        val doses = db.doses(from - 6 * 3600_000L).noDup(); val rapid = doses.filter { it.kind == "rapid" }
        val meals = db.meals(2000).filter { it.ts >= from - 6 * 3600_000L }
        val incs = try { db.incidents(from - 14 * 24 * 3600_000L) } catch (_: Exception) { emptyList() }
        val hm = java.text.SimpleDateFormat("EEE d MMM HH:mm", java.util.Locale.US)
        // episodes: low < low threshold, high > 250 (at least 15 min)
        data class Ep(val kind: String, val start: Long, val ext: Int)
        val eps = mutableListOf<Ep>()
        fun scan(kind: String, test: (Int) -> Boolean) {
            var s: Long? = null; var ext = 0
            rs.forEach { r -> if (test(r.mg)) { if (s == null) { s = r.ts; ext = r.mg }; ext = if (kind == "low") min(ext, r.mg) else max(ext, r.mg) }
                else { s?.let { if (r.ts - it >= 15 * 60_000L) eps += Ep(kind, it, ext) }; s = null } }
        }
        scan("low") { it < st.low }; scan("high") { it > 250 }
        if (eps.isEmpty()) return "Risk patterns (last $days days): no low and no high above 250 lasting 15 min or more.\n"
        var stacked = 0; var unknown = 0; var late = 0; var ill = 0; var noR = 0
        val lines = eps.sortedBy { it.start }.takeLast(25).map { e ->
            val before = rapid.filter { it.ts in (e.start - 4 * 3600_000L)..e.start }
            val mealsB = meals.filter { it.ts in (e.start - 4 * 3600_000L)..e.start }
            val why = mutableListOf<String>()
            val iob = before.sumOf { it.units * iobFraction((e.start - it.ts) / 60_000.0) }
            if (e.kind == "low") {
                if (before.size >= 2 && before.zipWithNext().any { (a, b) -> b.ts - a.ts < 2 * 3600_000L }) { why += "two R doses within 2 h"; stacked++ }
                if (iob >= 1) why += "R still active ${u(iob)} u"
                if (before.any { it.correction }) why += "correction R before"
                if (mealsB.isEmpty() && before.isNotEmpty()) why += "R without a recorded meal"
            } else {
                if (mealsB.any { !it.known }) { why += "meal without carbs recorded"; unknown++ }
                mealsB.forEach { m -> val r = rapid.firstOrNull { abs(it.ts - m.ts) < 90 * 60_000L }
                    if (r == null) { why += "meal ${java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(m.ts))} without R recorded"; noR++ }
                    else if (r.ts - m.ts > 15 * 60_000L) { why += "R ${(r.ts - m.ts) / 60_000} min after the meal"; late++ } }
            }
            incs.firstOrNull { e.start >= it.ts && (it.ongoing || e.start <= it.end) }?.let { why += "during ${it.kind}"; ill++ }
            "- ${hm.format(java.util.Date(e.start))} ${if (e.kind == "low") "LOW down to" else "HIGH up to"} ${e.ext} mg/dL" + if (why.isNotEmpty()) " · before: " + why.distinct().joinToString(", ") else ""
        }
        val sum = listOfNotNull(
            if (stacked > 0) "$stacked low(s) after two R doses within 2 h" else null,
            if (unknown > 0) "$unknown high(s) after meals without carbs recorded" else null,
            if (late > 0) "$late high(s) with R given more than 15 min after the meal" else null,
            if (noR > 0) "$noR high(s) after a meal with no R recorded" else null,
            if (ill > 0) "$ill episode(s) during an illness" else null)
        return "Risk patterns (last $days days, computed by the app; lows = below ${st.low}, highs = above 250 for 15 min or more):\n" +
            lines.joinToString("\n") + "\n" + (if (sum.isNotEmpty()) "Repeating: " + sum.joinToString("; ") + "\n" else "")
    }
}

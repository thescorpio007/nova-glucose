package com.nova.glucose

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build

/** 🍞 One short notification 30 min after a meal saved without carbs ("Carbs missing for this meal"), so the AI and forecast can count it. */
object CarbsMissing {
    private const val NOTE = 7996
    private const val AFTER = 30 * 60_000L

    fun maybe(c: Context) {
        val st = Store(c); val now = System.currentTimeMillis()
        if (!st.onFor("carbs")) return
        val m = Db.get(c).meals(20).filter { !it.known && it.ts in (now - 3 * 3600_000L)..(now - AFTER) }
            .firstOrNull { !st.raw.getBoolean("cm_done_${it.ts}", false) } ?: return
        st.raw.edit().putBoolean("cm_done_${m.ts}", true).apply()
        if (Db.get(c).meals(20).any { it.known && kotlin.math.abs(it.ts - m.ts) < 45 * 60_000L }) return   // carbs were added on another entry
        try {
            val nm = c.getSystemService(NotificationManager::class.java) ?: return
            val open = PendingIntent.getActivity(c, NOTE, Intent(c, LogbookActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(c, Sounds.channel(c, "carbs")) else @Suppress("DEPRECATION") Notification.Builder(c)
            val t = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault()).format(java.util.Date(m.ts))
            nm.notifyLog(NOTE, b.setSmallIcon(c.applicationInfo.icon)
                .setContentTitle("🍞 " + L.s("Carbs missing for this meal"))
                .setContentText(L.s("Meal at {0} — add the carbs in the logbook.").replace("{0}", t))
                .setAutoCancel(true).setContentIntent(open).build())
            Sounds.after(c, "carbs")
            ErrorLog.e("Alert", "carbs missing reminder for the meal at $t")
        } catch (_: Exception) { }
    }
}

package com.nova.glucose

import android.app.Activity
import android.app.Notification
import android.app.NotificationManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Build
import android.provider.MediaStore
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 🔔 Every notification Nova shows on this phone, kept 7 days: exact time (to the second), type, full title and text, the glucose
 * at that moment and what happened to it (rang, snoozed, stopped — by whom or automatically). Opened from the 🔔 button at the top
 * of Settings, shared as a TXT file and also saved in Downloads/Nova Glucose. Included in the Nova backup.
 */
object NotifLog {
    const val KEEP = 7 * 24 * 3600_000L
    private const val FILE = "notif_log.json"
    @Volatile var app: Context? = null
    private val lock = Any()

    class E(val ts: Long, val id: Int, val cat: String, val title: String, val text: String, val mg: Int, val out: MutableList<String>)

    private fun file(c: Context) = File(c.filesDir, FILE)

    /** Build 100: tapping a notification that isn't about her glucose opens the 🔔 window on the main page, the tapped one highlighted
     *  at the top, with an "Open" button to [target] when there is a page to act on. */
    fun open(c: Context, id: Int, target: Intent?): android.app.PendingIntent {
        val i = Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            .putExtra("open_bell", true).putExtra("bell_id", id)
        target?.let { i.putExtra("bell_target", it.toUri(Intent.URI_INTENT_SCHEME)) }
        return android.app.PendingIntent.getActivity(c, 60000 + (id and 0xFFFF), i,
            android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE)
    }

    fun all(c: Context): MutableList<E> = synchronized(lock) {
        val a = try { JSONArray(file(c).takeIf { it.exists() }?.readText() ?: "[]") } catch (_: Exception) { JSONArray() }
        val cut = System.currentTimeMillis() - KEEP
        (0 until a.length()).map { a.getJSONObject(it) }.filter { it.optLong("ts") >= cut }.map { o ->
            E(o.optLong("ts"), o.optInt("id"), o.optString("cat"), o.optString("t"), o.optString("x"), o.optInt("mg"),
                o.optJSONArray("o")?.let { oa -> (0 until oa.length()).map { oa.getString(it) }.toMutableList() } ?: mutableListOf())
        }.toMutableList()
    }

    private fun save(c: Context, l: List<E>) = synchronized(lock) {
        val a = JSONArray()
        l.takeLast(3000).forEach { e -> a.put(JSONObject().put("ts", e.ts).put("id", e.id).put("cat", e.cat).put("t", e.title).put("x", e.text).put("mg", e.mg)
            .put("o", JSONArray(e.out))) }
        try { file(c).writeText(a.toString()) } catch (_: Exception) { }
    }

    fun cat(id: Int, t: String): String {
        val s = t.lowercase()
        return when {
            id == AlarmPlayer.ID_URGENT || "urgent" in s || "very high" in s || "🚨" in t -> "urgent"
            "🩹" in t || "🔵" in t || "sensor" in s || "bluetooth" in s || "librelink lost" in s -> "sensor"
            "📶" in t || "📊" in t || "wi-fi" in s || "mobile data" in s || "connection" in s || "offline" in s || "🛡" in t || "librelinkup" in s -> "net"
            "mg/dl" in s || "low" in s || "high" in s || "🔮" in t || "no signal" in s || "📵" in t || "glucose" in s -> "glucose"
            else -> "other"
        }
    }

    /** Called right after a notification is shown. Ongoing (status) notifications are not listed. */
    fun record(id: Int, n: Notification) {
        val c = app ?: return
        if (n.flags and Notification.FLAG_ONGOING_EVENT != 0) return
        val ex = n.extras
        val t = ex.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val x = (ex.getCharSequence(Notification.EXTRA_BIG_TEXT) ?: ex.getCharSequence(Notification.EXTRA_TEXT))?.toString().orEmpty()
        if (t.isBlank() && x.isBlank()) return
        val now = System.currentTimeMillis()
        val st = Store(c)
        val l = all(c)
        if (l.lastOrNull()?.let { it.title == t && it.text == x && now - it.ts < 30_000L } == true) return    // same note refreshed
        val mg = if (now - st.lastTs < 30 * 60_000L) st.lastMg else 0
        val out = mutableListOf(if (id == AlarmPlayer.ID_URGENT) L.s("Rang through silent / Do Not Disturb") else L.s("Shown"))
        l += E(now, id, cat(id, "$t $x"), t, x, mg, out)
        save(c, l)
    }

    /** What happened to the last alarm (rang / snoozed / stopped …), added to its entry. */
    fun outcome(c: Context, what: String) {
        val l = all(c); val now = System.currentTimeMillis()
        val e = l.lastOrNull { it.id == AlarmPlayer.ID_URGENT && now - it.ts < 6 * 3600_000L } ?: return
        e.out += what + " " + SimpleDateFormat("HH:mm:ss", Locale.getDefault()).format(Date(now))
        save(c, l)
    }

    fun unseen(c: Context): Int { val s = Store(c).raw.getLong("nlog_seen", 0L); return all(c).count { it.ts > s } }

    // ------------------------------------------------------------------ TXT
    private val CATS = linkedMapOf("all" to "All", "urgent" to "🚨 Urgent", "glucose" to "🩸 Glucose", "net" to "📶 Network", "sensor" to "🩹 Sensor", "other" to "Other")
    private val TAG = mapOf("urgent" to "URGENT", "glucose" to "GLUCOSE", "net" to "NETWORK", "sensor" to "SENSOR", "other" to "OTHER")

    fun txt(c: Context, l: List<E>): String {
        val st = Store(c); val now = System.currentTimeMillis()
        val df = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US); val dd = SimpleDateFormat("EEE d MMM HH:mm", Locale.getDefault())
        val sb = StringBuilder()
        sb.append("Nova Glucose · ").append(L.s("notifications on")).append(": ").append(st.syncName.ifBlank { if (st.isPatient) "patient phone" else "family phone" })
            .append(if (st.isPatient) " (patient)" else " (family)").append('\n')
        sb.append(L.s("From {0} to {1}").replace("{0}", dd.format(Date(now - KEEP))).replace("{1}", dd.format(Date(now)))).append(" · ${l.size} items\n")
        sb.append("Designed by A.HAMROUNI · 1.0 · build ${Updater.current(c)}\n").append("-".repeat(50)).append('\n')
        l.sortedByDescending { it.ts }.forEach { e ->
            sb.append(df.format(Date(e.ts))).append("  [").append(TAG[e.cat] ?: "OTHER").append("]  ").append(e.title).append('\n')
            if (e.text.isNotBlank()) sb.append("    ").append(e.text.replace("\n", "\n    ")).append('\n')
            sb.append("    ").append(e.out.joinToString(" · ")).append(if (e.mg > 0) " · glucose ${e.mg} mg/dL" else "").append('\n')
        }
        return sb.toString()
    }

    private fun fileName() = "Nova-notifications-" + SimpleDateFormat("yyyy-MM-dd-HHmm", Locale.US).format(Date()) + ".txt"

    fun share(a: Activity, text: String) {
        try {
            val dir = File(a.cacheDir, "share").apply { mkdirs() }
            val f = File(dir, fileName()).apply { writeText(text) }
            val u = androidx.core.content.FileProvider.getUriForFile(a, "com.nova.glucose.files", f)
            a.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_STREAM, u)
                .putExtra(Intent.EXTRA_SUBJECT, f.name).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION), L.s("Share notifications")))
        } catch (e: Exception) { Ui.toast(a, e.message ?: "Error") }
    }

    fun saveDownloads(a: Activity, text: String): Boolean = try {
        if (Build.VERSION.SDK_INT >= 29) {
            val v = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName()); put(MediaStore.MediaColumns.MIME_TYPE, "text/plain")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "Download/Nova Glucose") }
            a.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)?.let { u -> a.contentResolver.openOutputStream(u)?.use { it.write(text.toByteArray()) } } != null
        } else false
    } catch (_: Exception) { false }

    // ------------------------------------------------------------------ the popup
    fun show(a: Activity, onClose: () -> Unit = {}, hlId: Int = Int.MIN_VALUE, target: String? = null) {
        val all = all(a).sortedByDescending { it.ts }
        Store(a).raw.edit().putLong("nlog_seen", System.currentTimeMillis()).apply()
        val root = Ui.col(a).apply { setPadding(Ui.dp(a, 14), Ui.dp(a, 12), Ui.dp(a, 14), Ui.dp(a, 8)) }
        root.addView(Ui.text(a, "🔔 " + L.s("Notifications on this phone"), 17f, Ui.TEXT, true))
        root.addView(Ui.text(a, L.s("Last 7 days · newest first · exact time"), 12f, Ui.MUTED))
        val chips = android.widget.HorizontalScrollView(a).apply { isHorizontalScrollBarEnabled = false }
        val chipRow = Ui.row(a); chips.addView(chipRow)
        root.addView(chips, Ui.lp(top = Ui.dp(a, 8)))
        // build 100: the notification just tapped, highlighted at the top
        all.firstOrNull { it.id == hlId }?.let { e ->
            val tfx = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
            val hc = Ui.col(a).apply {
                background = android.graphics.drawable.GradientDrawable().apply { setColor(Ui.CARD); cornerRadius = Ui.dp(a, 10).toFloat(); setStroke(Ui.dp(a, 2), Ui.ACCENT) }
                setPadding(Ui.dp(a, 10), Ui.dp(a, 7), Ui.dp(a, 10), Ui.dp(a, 8))
            }
            hc.addView(Ui.text(a, "👆 " + L.s("You tapped"), 11f, Ui.ACCENT, true))
            hc.addView(Ui.text(a, tfx.format(Date(e.ts)) + "  " + e.title, 13f, Ui.TEXT, true))
            if (e.text.isNotBlank()) hc.addView(Ui.text(a, e.text, 12f, Ui.TEXT))
            if (!target.isNullOrBlank()) hc.addView(Ui.button(a, "↗ " + L.s("Open"), true) {
                try { a.startActivity(Intent.parseUri(target, Intent.URI_INTENT_SCHEME).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) { Ui.toast(a, L.s("Couldn't open it")) }
            }, Ui.lp(top = Ui.dp(a, 6)))
            root.addView(hc, Ui.lp(top = Ui.dp(a, 8)))
        }
        val list = Ui.col(a)
        val sv = ScrollView(a).apply { addView(list) }
        root.addView(sv, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        var cur = "all"
        val dayF = SimpleDateFormat("EEE d MMM", Locale.getDefault()); val tf = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
        val col = mapOf("urgent" to Ui.BAD, "glucose" to Ui.WARN, "net" to 0xFF4EA1F2.toInt(), "sensor" to Ui.GOOD, "other" to Ui.MUTED)
        fun shown() = if (cur == "all") all else all.filter { it.cat == cur }
        fun render() {
            list.removeAllViews(); chipRow.removeAllViews()
            CATS.forEach { (k, name) ->
                val n = if (k == "all") all.size else all.count { it.cat == k }
                chipRow.addView(Ui.smallButton(a, L.s(name) + " $n") { cur = k; render() }.apply { alpha = if (k == cur) 1f else 0.5f }, Ui.lp(w = android.view.ViewGroup.LayoutParams.WRAP_CONTENT, end = Ui.dp(a, 5)))
            }
            val l = shown()
            if (l.isEmpty()) list.addView(Ui.text(a, L.s("No notifications in the last 7 days."), 13f, Ui.MUTED).apply { setPadding(0, Ui.dp(a, 12), 0, 0) })
            var day = ""
            l.forEach { e ->
                val d = dayF.format(Date(e.ts)).uppercase()
                if (d != day) { day = d; list.addView(Ui.text(a, d, 12f, Ui.ACCENT, true).apply { setPadding(0, Ui.dp(a, 8), 0, Ui.dp(a, 3)) }) }
                val card = Ui.col(a).apply {
                    background = Ui.round(Ui.CARD, Ui.dp(a, 10).toFloat()); setPadding(Ui.dp(a, 10), Ui.dp(a, 7), Ui.dp(a, 10), Ui.dp(a, 7))
                    val bar = View(a).apply { setBackgroundColor(col[e.cat] ?: Ui.MUTED) }
                    addView(bar, LinearLayout.LayoutParams(Ui.dp(a, 30), Ui.dp(a, 3)))
                }
                card.addView(Ui.text(a, tf.format(Date(e.ts)) + "  " + e.title, 13f, Ui.TEXT, true))
                if (e.text.isNotBlank()) card.addView(Ui.text(a, e.text, 12f, Ui.TEXT))
                card.addView(Ui.text(a, e.out.joinToString(" · ") + (if (e.mg > 0) " · 🩸 ${e.mg}" else ""), 11f, Ui.MUTED))
                list.addView(card, Ui.lp(top = Ui.dp(a, 4)))
            }
        }
        render()
        val btns = Ui.row(a)
        btns.addView(Ui.button(a, "📤 " + L.s("Share TXT"), true) { share(a, txt(a, shown())) }, Ui.lp(0, weight = 1f, end = Ui.dp(a, 6)))
        btns.addView(Ui.button(a, "💾 " + L.s("Save to Downloads")) {
            Ui.toast(a, if (saveDownloads(a, txt(a, shown()))) L.s("Saved in Downloads/Nova Glucose") else L.s("Couldn't save on this phone — use Share"))
        }, Ui.lp(0, weight = 1f))
        root.addView(btns, Ui.lp(top = Ui.dp(a, 8)))
        val dlg = android.app.Dialog(a)
        dlg.setContentView(root)
        dlg.window?.setBackgroundDrawable(Ui.round(Ui.BG, Ui.dp(a, 18).toFloat()))
        dlg.window?.setLayout((a.resources.displayMetrics.widthPixels * 0.96).toInt(), (a.resources.displayMetrics.heightPixels * 0.88).toInt())
        dlg.setOnDismissListener { onClose() }
        dlg.show()
    }
}

/** Shows the notification and lists it in 🔔. */
fun NotificationManager.notifyLog(id: Int, n: Notification) { notify(id, n); try { NotifLog.record(id, n) } catch (_: Exception) { } }
fun NotificationManager.notifyLog(tag: String?, id: Int, n: Notification) { notify(tag, id, n); try { NotifLog.record(id, n) } catch (_: Exception) { } }

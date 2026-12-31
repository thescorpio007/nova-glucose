package com.nova.glucose

import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 💊 Pills & supplements (build 102). Stored as an entry of the insulin table with kind = "pill" (so it syncs to the family, is
 * included in the backup and can be edited / deleted like any entry), but kept out of every insulin list: Db.doses() never returns
 * pills, Db.pills() does. units = the amount, note = {"n": name, "u": unit (mg, tablet, capsule, ml, IU), "x": the user's note}.
 * Shown on the chart (💊), in the logbook, in the report and doctor PDF, and given to the AI — which only describes patterns
 * (NO_DOSE: Nova never suggests doses or medicine changes).
 */
object Pills {
    const val KIND = "pill"
    val UNITS = listOf("mg", "tablet", "capsule", "ml", "IU")

    class P(val name: String, val unit: String, val note: String)

    fun parse(d: Dose): P = try {
        JSONObject(d.note).let { P(it.optString("n"), it.optString("u", "mg"), it.optString("x")) }
    } catch (_: Exception) { P(d.note, "", "") }

    fun encode(name: String, unit: String, note: String): String = JSONObject().put("n", name).put("u", unit).put("x", note).toString()

    fun amt(v: Double): String = if (v % 1.0 == 0.0) v.toInt().toString() else "%.1f".format(Locale.US, v)
    fun label(d: Dose): String = parse(d).let { p -> p.name.ifBlank { L.s("Pill") } + if (d.units > 0) " · ${amt(d.units)} ${L.s(p.unit)}" else "" }
    fun short(d: Dose): String = parse(d).let { p -> p.name.take(12) + if (d.units > 0) " ${amt(d.units)} ${p.unit}" else "" }

    // ------------------------------------------------------------------ the form part (also used inside "Add earlier injection or meal")
    class Panel(val view: LinearLayout, val name: EditText, val amount: EditText, var unit: String, val msg: TextView)

    fun panel(a: Activity, init: Dose? = null): Panel {
        val p0 = init?.let { parse(it) }
        val box = Ui.col(a)
        val accent = 0xFFF5A623.toInt()
        box.addView(Ui.text(a, "💊 " + L.s("Pill / supplement"), 13f, accent, true).apply { setPadding(0, Ui.dp(a, 12), 0, Ui.dp(a, 4)) })
        val name = Ui.input(a, L.s("e.g. Vitamin C"), multi = false).apply { setText(p0?.name ?: "") }
        val nameRow = Ui.row(a).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        nameRow.addView(name, Ui.lp(0, -2, weight = 1f, end = Ui.dp(a, 8)))
        val msg = Ui.text(a, L.s("📷 Scan box: the AI reads the name and strength from a photo of the box or the pill. You can correct them."), 12f, Ui.MUTED)
        box.addView(nameRow)
        box.addView(msg.apply { setPadding(0, Ui.dp(a, 4), 0, 0) })
        box.addView(Ui.text(a, L.s("Amount"), 13f, accent, true).apply { setPadding(0, Ui.dp(a, 10), 0, Ui.dp(a, 4)) })
        val amount = Ui.input(a, "500", multi = false).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            if (init != null && init.units > 0) setText(amt(init.units))
        }
        val pn = Panel(box, name, amount, p0?.unit?.takeIf { it in UNITS } ?: "mg", msg)
        val (sv, chips) = Ui.chipRow(a)
        fun renderUnits() {
            chips.removeAllViews()
            UNITS.forEach { u -> chips.addView(Ui.chip(a, L.s(u), pn.unit == u) { pn.unit = u; renderUnits() }, Ui.lp(-2, -2, end = Ui.dp(a, 6))) }
        }
        renderUnits()
        val ar = Ui.row(a).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        ar.addView(amount, Ui.lp(Ui.dp(a, 90), -2, end = Ui.dp(a, 8))); ar.addView(sv, Ui.lp(0, -2, weight = 1f))
        box.addView(ar)
        nameRow.addView(Ui.smallButton(a, "📷 " + L.s("Scan box")) {
            Tr.Builder(a).setTitle("📷 " + L.s("Scan box"))
                .setItems(arrayOf(L.s("Take a photo"), L.s("Choose from gallery"))) { _, w ->
                    scan(a, w == 0) { raw -> if (raw != null) identify(a, raw, pn) { renderUnits() } }
                }.setNegativeButton(L.s("Cancel"), null).show()
        })
        return pn
    }

    /** Checks the panel; returns (name, amount, unit) or null after showing the error. */
    fun read(a: Activity, p: Panel): Triple<String, Double, String>? {
        val n = p.name.text.toString().trim()
        if (n.isBlank()) { p.name.error = L.s("Enter the name, e.g. Vitamin C"); return null }
        val t = p.amount.text.toString().replace(',', '.').trim()
        val v = if (t.isBlank()) 0.0 else t.toDoubleOrNull()
        if (v == null || v < 0 || v > 100000) { p.amount.error = L.s("Enter the amount, or leave it empty"); return null }
        return Triple(n, v, p.unit)
    }

    // ------------------------------------------------------------------ 📷 scan the box with the AI
    @Volatile var pending: ((ByteArray?) -> Unit)? = null

    fun scan(a: Activity, camera: Boolean, onBytes: (ByteArray?) -> Unit) {
        pending = onBytes
        a.startActivity(Intent(a, PillScanActivity::class.java).putExtra("camera", camera))
    }

    private fun identify(a: Activity, raw: ByteArray, p: Panel, after: () -> Unit) {
        val st = Store(a); val pr = st.current()
        val small = try {
            val bmp = android.graphics.BitmapFactory.decodeByteArray(raw, 0, raw.size, android.graphics.BitmapFactory.Options().apply { inSampleSize = 2 })
            java.io.ByteArrayOutputStream().also { bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, it) }.toByteArray()
        } catch (_: Exception) { raw }
        if (st.key(pr).isBlank()) { p.msg.setTextColor(Ui.BAD); p.msg.text = L.s("Add an AI key in Settings to read the box."); return }
        p.msg.setTextColor(Ui.MUTED); p.msg.text = L.s("Reading the box…")
        Thread {
            val r = try {
                Result.success(Providers.ask(st, pr, "You read medicine and supplement packaging from photos. Reply with JSON only.",
                    "What medicine or supplement is this (box, bottle, blister or pill)? Reply only as JSON: " +
                        "{\"name\":\"<product or active ingredient, e.g. Vitamin C>\",\"amount\":<strength per pill as a number, or 0>,\"unit\":\"<one of mg, tablet, capsule, ml, IU>\"}. " +
                        "If you can't tell, reply {\"name\":\"unknown\",\"amount\":0,\"unit\":\"mg\"}. Do not give any advice.", listOf(small)))
            } catch (e: Exception) { Result.failure(e) }
            a.runOnUiThread {
                r.onSuccess { s ->
                    val o = try { JSONObject(s.substring(s.indexOf('{'), s.lastIndexOf('}') + 1)) } catch (_: Exception) { null }
                    val n = o?.optString("name").orEmpty()
                    if (o == null || n.isBlank() || n.equals("unknown", true)) { p.msg.setTextColor(Ui.WARN); p.msg.text = L.s("Couldn't read the box — type the name.") }
                    else {
                        p.name.setText(n)
                        o.optDouble("amount", 0.0).takeIf { it > 0 }?.let { p.amount.setText(amt(it)) }
                        o.optString("unit").let { u -> UNITS.firstOrNull { it.equals(u, true) }?.let { p.unit = it } }
                        after()
                        p.msg.setTextColor(Ui.GOOD); p.msg.text = "✓ " + L.s("Read from the photo — check it before saving.")
                    }
                }.onFailure { p.msg.setTextColor(Ui.BAD); p.msg.text = it.message }
            }
        }.start()
    }

    // ------------------------------------------------------------------ edit / delete an existing pill entry
    fun edit(a: Activity, id: Long, done: () -> Unit) {
        val db = Db.get(a)
        val d = db.dose(id) ?: return
        if (d.kind != KIND) return
        val p0 = parse(d)
        val cal = Calendar.getInstance().apply { timeInMillis = d.ts }
        val root = Ui.col(a, 18)
        val dateB = Ui.smallButton(a, "") {}; val timeB = Ui.smallButton(a, "") {}
        fun renderTime() {
            dateB.text = "📅  " + SimpleDateFormat("EEE d MMM", L.loc()).format(cal.time)
            timeB.text = "🕘  " + SimpleDateFormat("HH:mm", L.loc()).format(cal.time)
        }
        dateB.setOnClickListener {
            DatePickerDialog(a, { _, y, m, dd -> cal.set(y, m, dd); renderTime() }, cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH))
                .apply { datePicker.maxDate = System.currentTimeMillis() }.show()
        }
        timeB.setOnClickListener {
            TimePickerDialog(a, { _, h, m -> cal.set(Calendar.HOUR_OF_DAY, h); cal.set(Calendar.MINUTE, m); renderTime() },
                cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), true).show()
        }
        val tr = Ui.row(a)
        tr.addView(dateB, Ui.lp(0, Ui.dp(a, 44), weight = 1f, end = Ui.dp(a, 8))); tr.addView(timeB, Ui.lp(0, Ui.dp(a, 44), weight = 1f))
        root.addView(tr); renderTime()
        val pn = panel(a, d); root.addView(pn.view)
        root.addView(Ui.text(a, L.s("Note (optional)"), 13f, Ui.MUTED).apply { setPadding(0, Ui.dp(a, 12), 0, Ui.dp(a, 4)) })
        val note = Ui.input(a, L.s("Note, e.g. after breakfast"), multi = false).apply { setText(p0.note) }
        root.addView(note)
        if (d.mgAt > 0) root.addView(Ui.text(a, L.s("Glucose then: {0} mg/dL").replace("{0}", "${d.mgAt}"), 12f, Ui.MUTED).apply { setPadding(0, Ui.dp(a, 8), 0, 0) })
        val dlg = Tr.Builder(a).setTitle("💊 " + L.s("Edit pill / supplement"))
            .setView(ScrollView(a).apply { addView(root) })
            .setPositiveButton(L.s("Save"), null).setNegativeButton(L.s("Cancel"), null).setNeutralButton("🗑 " + L.s("Delete"), null).create()
        dlg.setOnShowListener {
            dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val v = read(a, pn) ?: return@setOnClickListener
                val ts = cal.timeInMillis
                if (ts > System.currentTimeMillis() + 60_000) { Ui.toast(a, "Time is in the future"); return@setOnClickListener }
                val mg = db.near(ts)?.mg ?: d.mgAt
                db.updateDose(d.id, Dose(d.id, ts, KIND, v.second, 0, 0, mg, encode(v.first, v.third, note.text.toString().trim())), System.currentTimeMillis(), share = true)
                FamilySync.kick(a); Ui.toast(a, "Saved"); dlg.dismiss(); done()
            }
            dlg.getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener {
                Parent.guardOwn(a, L.s("Enter the PIN to delete an entry."), "insulin", d.id, d.ts) { _ ->
                    Tr.confirm(a, "🗑 " + L.s("Delete this entry?"),
                        "💊 " + SimpleDateFormat("EEE d MMM HH:mm", L.loc()).format(Date(d.ts)) + " · " + label(d) + "\n\n" + L.s("It is removed from all family phones."),
                        L.s("Delete")) { db.deleteDose(d.id); FamilySync.kick(a); Ui.toast(a, "Deleted"); dlg.dismiss(); done() }
                }
            }
        }
        dlg.show()
    }

    // ------------------------------------------------------------------ effect on glucose (report, AI)
    class Row(val name: String, val amount: String, val times: Int, val usual: String, val after: Int?, val without: Int?)

    /** For each pill name in the last [days] days: how often, usual time, average glucose in the 2 h after it, and the same clock hours on days without it. */
    fun impact(c: Context, days: Int = 14, to: Long = System.currentTimeMillis()): List<Row> {
        val db = Db.get(c); val from = to - days * 24 * 3600_000L
        val ps = db.pills(from, to); if (ps.isEmpty()) return emptyList()
        val rs = db.readings(from, to + 2 * 3600_000L)
        val cal = Calendar.getInstance()
        fun dayKey(t: Long): Int { cal.timeInMillis = t; return cal.get(Calendar.YEAR) * 1000 + cal.get(Calendar.DAY_OF_YEAR) }
        fun minOfDay(t: Long): Int { cal.timeInMillis = t; return cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE) }
        return ps.groupBy { parse(it).name.trim().lowercase() }.map { (_, l) ->
            val first = l.first()
            val amounts = l.map { amt(it.units) + " " + parse(it).unit }.groupingBy { it }.eachCount().maxByOrNull { it.value }?.key.orEmpty()
            val mins = l.map { minOfDay(it.ts) }.sorted(); val med = mins[mins.size / 2]
            val usual = "%02d:%02d".format(med / 60, med % 60)
            val after = l.flatMap { p -> rs.filter { it.ts > p.ts && it.ts <= p.ts + 2 * 3600_000L }.map { it.mg } }.takeIf { it.size >= 3 }?.average()?.toInt()
            val withDays = l.map { dayKey(it.ts) }.toSet()
            val without = rs.filter { dayKey(it.ts) !in withDays }.filter { val m = minOfDay(it.ts); m >= med && m <= med + 120 }
                .map { it.mg }.takeIf { it.size >= 3 }?.average()?.toInt()
            Row(parse(first).name, amounts.takeIf { first.units > 0 } ?: "", l.size, usual, after, without)
        }.sortedByDescending { it.times }
    }

    fun impactLine(r: Row): String = L.s(if (r.times == 1) "{0} time · usually around {1}" else "{0} times · usually around {1}").replace("{0}", "${r.times}").replace("{1}", r.usual) +
        if (r.after != null && r.without != null) "\n" + L.s("Average glucose 2 h after: {0} · same hours on days without: {1}").replace("{0}", "${r.after}").replace("{1}", "${r.without}") +
            " (" + L.s(if (kotlin.math.abs(r.after - r.without) < 15) "small difference, not conclusive" else "difference seen — discuss with the care team") + ")"
        else if (r.after != null) "\n" + L.s("Average glucose 2 h after: {0}").replace("{0}", "${r.after}") else ""

    /** For the AI: every pill (time, name, amount) plus the summary — facts only. */
    fun aiText(c: Context, days: Int = 14): String {
        val ps = Db.get(c).pills(System.currentTimeMillis() - days * 24 * 3600_000L)
        if (ps.isEmpty()) return ""
        val f = SimpleDateFormat("EEE d MMM HH:mm", Locale.US)
        return "Pills & supplements taken (last $days days; record only — never suggest doses or medicine changes):\n" +
            ps.sortedBy { it.ts }.joinToString("\n") { "${f.format(Date(it.ts))} ${label(it)}" + (if (it.mgAt > 0) " · glucose then ${it.mgAt}" else "") } + "\n" +
            impact(c, days).joinToString("\n") { r -> "${r.name}: ${r.times}× around ${r.usual}" + (r.after?.let { " · avg 2 h after $it" } ?: "") + (r.without?.let { " · same hours on days without $it" } ?: "") } + "\n"
    }
}

/** Invisible helper: takes the photo / picks the image for 📷 Scan box, hands the bytes to Pills.pending and closes. */
class PillScanActivity : Activity() {
    private var file: java.io.File? = null
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState != null) return
        try {
            if (intent.getBooleanExtra("camera", true)) {
                val dir = java.io.File(cacheDir, "capture").apply { mkdirs() }
                val f = java.io.File(dir, "pill_${System.currentTimeMillis()}.jpg"); file = f
                val u = androidx.core.content.FileProvider.getUriForFile(this, "com.nova.glucose.files", f)
                startActivityForResult(Intent(android.provider.MediaStore.ACTION_IMAGE_CAPTURE).putExtra(android.provider.MediaStore.EXTRA_OUTPUT, u)
                    .addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION), 1)
            } else startActivityForResult(Intent(Intent.ACTION_GET_CONTENT).setType("image/*").addCategory(Intent.CATEGORY_OPENABLE), 2)
        } catch (_: Exception) { Ui.toast(this, "No camera app"); finishWith(null) }
    }
    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        val raw = if (resultCode != RESULT_OK) null else try {
            if (requestCode == 1) file?.readBytes() else data?.data?.let { contentResolver.openInputStream(it)?.use { s -> s.readBytes() } }
        } catch (_: Exception) { null }
        try { file?.delete() } catch (_: Exception) { }
        finishWith(raw)
    }
    private fun finishWith(raw: ByteArray?) { val cb = Pills.pending; Pills.pending = null; finish(); cb?.invoke(raw) }
}

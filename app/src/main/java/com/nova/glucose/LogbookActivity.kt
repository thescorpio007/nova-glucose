package com.nova.glucose

import android.app.AlertDialog
import android.graphics.BitmapFactory
import android.os.Bundle
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.json.JSONArray
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Saved meals with their carb estimate and how her glucose responded 2 hours later. */
class LogbookActivity : BaseActivity() {
    private lateinit var list: LinearLayout
    private lateinit var today: LinearLayout
    private lateinit var incCard: LinearLayout
    private val fmt = SimpleDateFormat("EEE d MMM · HH:mm", L.loc())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = Ui.col(this, 16)
        val sv = ScrollView(this).apply { addView(root); setBackgroundColor(Ui.BG) }
        val head = Ui.row(this)
        head.addView(Ui.title(this, "Logbook"), Ui.lp(0, weight = 1f))
        head.addView(Ui.smallButton(this, "Close") { finish() })
        root.addView(head)
        root.addView(Ui.text(this, "Each meal shows glucose at the meal and 2 hours later, to help judge future estimates. Tap a meal to edit it, long-press to delete it.",
            13f, Ui.MUTED))
        val br = Ui.row(this)
        br.addView(Ui.button(this, "📊 AI review") { startActivity(android.content.Intent(this, AiReviewActivity::class.java)) }, Ui.lp(0, weight = 1f, end = Ui.dp(this, 8)))
        br.addView(Ui.button(this, "📤 Share with doctor", true) { DoctorReport.pick(this) }, Ui.lp(0, weight = 1f))
        root.addView(br, Ui.lp(top = Ui.dp(this, 10)))
        today = Ui.card(this)
        root.addView(today, Ui.lp(top = Ui.dp(this, 10)))
        incCard = Ui.card(this)
        root.addView(incCard, Ui.lp(top = Ui.dp(this, 10)))
        list = Ui.col(this)
        root.addView(list, Ui.lp(top = Ui.dp(this, 10)))
        root.addView(Ui.signature(this))
        setContentView(sv)
    }

    override fun onResume() { super.onResume(); render() }

    private fun renderToday() {
        today.removeAllViews()
        val st = Store(this)
        val (a, b) = Vault.dayRange(java.util.Calendar.getInstance())
        val s = Vault.stats(st, Db.get(this).readings(a, b))
        today.addView(Ui.text(this, "Today's glucose assessment", 13f, Ui.MUTED, true))
        if (s == null) { today.addView(Ui.text(this, "No readings yet today.", 14f, Ui.MUTED)); return }
        today.addView(Ui.text(this, "${s.inRange}% in range (${st.low}–${st.high})", 20f,
            if (s.inRange >= 70) Ui.GOOD else if (s.inRange >= 50) Ui.WARN else Ui.BAD, true))
        today.addView(Ui.text(this, "Average ${s.avg} mg/dL · lowest ${s.min} · highest ${s.max}\n" +
            "Below ${st.low}: ${s.below}% · above ${st.high}: ${s.above}% · low episodes: ${s.lowEpisodes}", 13f, Ui.TEXT))
        today.addView(Ui.text(this, if (Vault.ready(this)) "Full daily report saved in ${Vault.folderLabel(this)}/assessment"
            else "Choose the Download/NovaGlucose folder in Settings to save daily reports.", 12f, Ui.MUTED).apply {
            setPadding(0, Ui.dp(context, 6), 0, 0) })
    }

    private fun renderIncidents() {
        incCard.removeAllViews()
        val h = Ui.row(this)
        h.addView(Ui.text(this, "Incidents (sick days, events)", 13f, Ui.MUTED, true), Ui.lp(0, weight = 1f))
        h.addView(Ui.smallButton(this, "+ Add") { IncidentActivity.open(this) })
        incCard.addView(h)
        val list = Db.get(this).incidents(System.currentTimeMillis() - 180L * 24 * 3600_000)
        if (list.isEmpty()) { incCard.addView(Ui.text(this, "None in the last 6 months.", 13f, Ui.MUTED).apply { setPadding(0, Ui.dp(context, 6), 0, 0) }); return }
        list.forEach { i ->
            incCard.addView(Ui.col(this).apply {
                setPadding(0, Ui.dp(context, 10), 0, 0)
                addView(Ui.text(context, "! ${i.kind}" + if (i.photo.isNotBlank()) "  📄" else "", 15f, Incidents.COLOR, true))
                addView(Ui.text(context, Incidents.period(i), 12f, Ui.MUTED))
                if (i.details.isNotBlank()) addView(Ui.text(context, i.details, 13f, Ui.TEXT))
                if (i.meds.isNotBlank()) addView(Ui.text(context, i.meds, 12f, Ui.MUTED))
                setOnClickListener { IncidentActivity.open(this@LogbookActivity, i.id) }
            })
        }
    }

    private fun render() {
        renderToday()
        renderIncidents()
        list.removeAllViews()
        val db = Db.get(this)
        val meals = db.meals()
        val from0 = meals.lastOrNull()?.ts?.minus(24 * 3600_000L) ?: (System.currentTimeMillis() - 90L * 24 * 3600_000)
        val doses = db.doses(from0) + db.pills(from0)
        if (meals.isEmpty() && doses.isEmpty()) {
            list.addView(Ui.card(this).apply {
                addView(Ui.text(context, "No meals yet. Use \"Carbs from photo / video\" and tap Save to logbook.", 14f, Ui.MUTED))
            })
            return
        }
        val now = System.currentTimeMillis()
        val all = (meals.map { it.ts to (it as Any) } + doses.map { it.ts to (it as Any) }).sortedByDescending { it.first }
        for ((_, x) in all) {
            if (x is Dose) { list.addView(doseCard(x, fmt), Ui.lp(top = Ui.dp(this, 8))); continue }
            val m = x as Meal
            val card = Ui.card(this)
            val top = Ui.row(this)
            if (m.photo.isNotBlank() && File(m.photo).exists()) {
                val bmp = BitmapFactory.decodeFile(m.photo, BitmapFactory.Options().apply { inSampleSize = 4 })
                top.addView(ImageView(this).apply {
                    setImageBitmap(bmp); scaleType = ImageView.ScaleType.CENTER_CROP
                    background = Ui.round(Ui.CARD2, Ui.dp(context, 10).toFloat()); clipToOutline = true
                }, LinearLayout.LayoutParams(Ui.dp(this, 64), Ui.dp(this, 64)).apply { marginEnd = Ui.dp(this@LogbookActivity, 12) })
            }
            val col = Ui.col(this)
            col.addView(Ui.text(this, fmt.format(Date(m.ts)), 12f, Ui.MUTED))
            col.addView(Ui.text(this, m.title.ifBlank { "Meal" }, 15f, Ui.TEXT, true))
            val range = if (m.high > m.low) "  (${m.low}–${m.high})" else ""
            col.addView(Ui.text(this, if (m.known) "${m.carbs} g carbs$range" else L.s("? g · carbs unknown"), 15f, Ui.ACCENT, true))
            top.addView(col, Ui.lp(0, weight = 1f))
            card.addView(top)

            val after = db.near(m.ts + 2 * 3600_000L)
            val at = if (m.mgAt > 0) "${m.mgAt}" else "–"
            val line = when {
                after != null -> {
                    val diff = if (m.mgAt > 0) after.mg - m.mgAt else null
                    "Glucose: $at → ${after.mg} mg/dL after 2 h" + (diff?.let { "  (${if (it >= 0) "+" else ""}$it)" } ?: "")
                }
                now - m.ts < 2 * 3600_000L -> "Glucose at meal: $at mg/dL · 2-hour check pending"
                else -> "Glucose at meal: $at mg/dL · no reading 2 h later"
            }
            card.addView(Ui.text(this, line, 13f, Ui.TEXT).apply { setPadding(0, Ui.dp(context, 8), 0, 0) })

            val items = try { JSONArray(m.itemsJson) } catch (_: Exception) { JSONArray() }
            if (items.length() > 1) {
                val sb = StringBuilder()
                for (k in 0 until items.length()) items.getJSONObject(k).let {
                    sb.append("•  ${it.optString("name")} ${it.optString("portion").let { p -> if (p.isNotBlank()) "($p)" else "" }} — ${it.optInt("carbs")} g\n")
                }
                card.addView(Ui.text(this, sb.toString().trim(), 12f, Ui.MUTED).apply { setPadding(0, Ui.dp(context, 6), 0, 0) })
            }
            if (m.note.isNotBlank()) card.addView(Ui.text(this, "Note: ${m.note}", 12f, Ui.MUTED))

            val btns = Ui.row(this)
            btns.addView(Ui.smallButton(this, "✏️ Edit") { EditEntry.open(this, null, m.id) { render() } }, Ui.lp(-2, Ui.dp(this, 36), end = Ui.dp(this, 8)))
            btns.addView(Ui.smallButton(this, "🗑 Delete") { del("M ${fmt.format(Date(m.ts))} · ${m.title} · ${m.carbText}", "meals", m.id, m.ts) {
                db.deleteMeal(m.id); if (m.photo.isNotBlank()) File(m.photo).delete() } }, Ui.lp(-2, Ui.dp(this, 36)))
            card.addView(btns, Ui.lp(top = Ui.dp(this, 8)))
            card.setOnClickListener { EditEntry.open(this, null, m.id) { render() } }
            card.setOnLongClickListener {
                Parent.guard(this, "Enter the PIN to delete a meal.") { Tr.Builder(this).setMessage("Delete this meal?")
                    .setPositiveButton("Delete") { _, _ ->
                        db.deleteMeal(m.id); if (m.photo.isNotBlank()) File(m.photo).delete(); render()
                    }
                    .setNegativeButton("Cancel", null).show() }
                true
            }
            list.addView(card, Ui.lp(top = Ui.dp(this, 8)))
        }
    }

    private fun del(what: String, table: String, id: Long, ts: Long, go: () -> Unit) = Parent.guardOwn(this, L.s("Enter the PIN to delete an entry."), table, id, ts) { own ->
        Tr.confirm(this, "🗑 " + L.s("Delete this entry?"), what + "\n\n" + L.s("It is removed from all family phones."), L.s("Delete")) {
            go(); if (own) try { Chat.send(this, "🗑 " + L.s("deleted") + ": " + what) } catch (_: Exception) { }
            FamilySync.kick(this); Ui.toast(this, "Deleted"); render() } }

    /** R (rapid) or L (long-acting) entry, with ✏️ Edit and 🗑 Delete. */
    /** 💊 pill / supplement entry (build 102), with ✏️ Edit and 🗑 Delete. */
    private fun pillCard(d: Dose, fmt: java.text.SimpleDateFormat): LinearLayout {
        val db = Db.get(this); val p = Pills.parse(d)
        val card = Ui.card(this)
        card.addView(Ui.text(this, fmt.format(Date(d.ts)), 12f, Ui.MUTED))
        card.addView(Ui.text(this, "💊  " + Pills.label(d), 15f, 0xFFF5A623.toInt(), true))
        val more = listOfNotNull(if (d.mgAt > 0) L.s("glucose then {0} mg/dL").replace("{0}", "${d.mgAt}") else null,
            db.who("insulin", d.id).takeIf { it.isNotBlank() }?.let { L.s("by {0}").replace("{0}", it) }).joinToString(" · ")
        if (more.isNotBlank()) card.addView(Ui.text(this, more, 13f, Ui.MUTED))
        if (p.note.isNotBlank()) card.addView(Ui.text(this, "Note: ${p.note}", 12f, Ui.MUTED))
        val btns = Ui.row(this)
        btns.addView(Ui.smallButton(this, "✏️ Edit") { Pills.edit(this, d.id) { render() } }, Ui.lp(-2, Ui.dp(this, 36), end = Ui.dp(this, 8)))
        btns.addView(Ui.smallButton(this, "🗑 Delete") { del("💊 ${fmt.format(Date(d.ts))} · ${Pills.label(d)}", "insulin", d.id, d.ts) { db.deleteDose(d.id) } }, Ui.lp(-2, Ui.dp(this, 36)))
        card.addView(btns, Ui.lp(top = Ui.dp(this, 8)))
        card.setOnClickListener { Pills.edit(this, d.id) { render() } }
        return card
    }

    private fun doseCard(d: Dose, fmt: java.text.SimpleDateFormat): LinearLayout {
        if (d.kind == Pills.KIND) return pillCard(d, fmt)
        val st = Store(this); val db = Db.get(this)
        val card = Ui.card(this)
        val rapid = d.kind == "rapid"
        val name = if (rapid) st.rapidName.ifBlank { L.s("Rapid insulin") } else st.longName.ifBlank { L.s("Long-acting insulin") }
        val u = if (d.units % 1.0 == 0.0) d.units.toInt().toString() else "%.1f".format(java.util.Locale.US, d.units)
        val sb = android.text.SpannableStringBuilder()
        val tag = if (rapid) "R" else "L"
        sb.append(tag); sb.setSpan(android.text.style.ForegroundColorSpan(0xFFFF5A5F.toInt()), 0, tag.length, 0)
        sb.setSpan(android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0, tag.length, 0)
        sb.append("  $name · $u u")
        card.addView(Ui.text(this, fmt.format(Date(d.ts)), 12f, Ui.MUTED))
        card.addView(TextView(this).apply { text = sb; textSize = 15f; setTextColor(Ui.TEXT) })
        val more = listOfNotNull(when { d.carbs > 0 -> L.s("for {0} g carbs").replace("{0}", "${d.carbs}"); d.correction -> L.s("correction"); else -> null },
            if (d.mgAt > 0) L.s("glucose then {0} mg/dL").replace("{0}", "${d.mgAt}") else null,
            db.who("insulin", d.id).takeIf { it.isNotBlank() }?.let { L.s("by {0}").replace("{0}", it) }).joinToString(" · ")
        if (more.isNotBlank()) card.addView(Ui.text(this, more, 13f, Ui.MUTED))
        if (d.note.isNotBlank()) card.addView(Ui.text(this, "Note: ${d.note}", 12f, Ui.MUTED))
        val btns = Ui.row(this)
        btns.addView(Ui.smallButton(this, "✏️ Edit") { EditEntry.open(this, d.id, null) { render() } }, Ui.lp(-2, Ui.dp(this, 36), end = Ui.dp(this, 8)))
        btns.addView(Ui.smallButton(this, "🗑 Delete") { del("$tag ${fmt.format(Date(d.ts))} · $u u", "insulin", d.id, d.ts) { db.deleteDose(d.id) } }, Ui.lp(-2, Ui.dp(this, 36)))
        card.addView(btns, Ui.lp(top = Ui.dp(this, 8)))
        card.setOnClickListener { EditEntry.open(this, d.id, null) { render() } }
        return card
    }
}

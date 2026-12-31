package com.nova.glucose

import android.app.Activity
import android.app.AlertDialog
import android.app.DatePickerDialog
import android.app.TimePickerDialog
import android.text.InputType
import android.widget.LinearLayout
import android.widget.ScrollView
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/** "Add earlier injection or meal": something that already happened, at its real time. */
object PastEntry {
    fun show(a: Activity, done: () -> Unit) {
        val st = Store(a)
        val cal = Calendar.getInstance().apply { set(Calendar.SECOND, 0)  /* build 98: starts at the exact current time */; set(Calendar.MILLISECOND, 0) }
        var kind = "rapid"
        val root = Ui.col(a, 18)
        val chips = Ui.row(a)
        root.addView(chips)
        val dateB = Ui.smallButton(a, "") {}
        val timeB = Ui.smallButton(a, "") {}
        fun renderTime() {
            val today = Calendar.getInstance()
            val sameDay = today.get(Calendar.YEAR) == cal.get(Calendar.YEAR) && today.get(Calendar.DAY_OF_YEAR) == cal.get(Calendar.DAY_OF_YEAR)
            dateB.text = "📅  " + if (sameDay) "Today" else SimpleDateFormat("EEE d MMM", L.loc()).format(cal.time)
            timeB.text = "🕘  " + SimpleDateFormat("HH:mm", L.loc()).format(cal.time)
        }
        dateB.setOnClickListener {
            DatePickerDialog(a, { _, y, m, d -> cal.set(y, m, d); renderTime() },
                cal.get(Calendar.YEAR), cal.get(Calendar.MONTH), cal.get(Calendar.DAY_OF_MONTH)).apply {
                datePicker.maxDate = System.currentTimeMillis()
            }.show()
        }
        timeB.setOnClickListener {
            TimePickerDialog(a, { _, h, m -> cal.set(Calendar.HOUR_OF_DAY, h); cal.set(Calendar.MINUTE, m); renderTime() },
                cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), true).show()
        }
        val tr = Ui.row(a).apply { setPadding(0, Ui.dp(a, 12), 0, 0) }
        tr.addView(dateB, Ui.lp(0, Ui.dp(a, 44), weight = 1f, end = Ui.dp(a, 8)))
        tr.addView(timeB, Ui.lp(0, Ui.dp(a, 44), weight = 1f))
        root.addView(tr)
        renderTime()

        fun num(hint: String, dec: Boolean) = Ui.input(a, hint, multi = false).apply {
            inputType = InputType.TYPE_CLASS_NUMBER or if (dec) InputType.TYPE_NUMBER_FLAG_DECIMAL else 0
        }
        val unitsL = Ui.text(a, "Units injected", 13f, Ui.MUTED).apply { setPadding(0, Ui.dp(a, 12), 0, Ui.dp(a, 4)) }
        val units = num("u", true)
        val carbs = num("g (approx)", false)
        val note = Ui.input(a, "Note, e.g. school lunch", multi = false)
        val toggle = MealToggle(a, carbs).also { it.attachNote(note) }
        val urow = Ui.row(a).apply { gravity = android.view.Gravity.CENTER_VERTICAL }
        urow.addView(units, Ui.lp(0, -2, weight = 1f, end = Ui.dp(a, 8))); urow.addView(toggle.view)
        root.addView(unitsL); root.addView(urow)
        root.removeView(unitsL); root.removeView(urow)
        val unitsBox = Ui.col(a).apply { addView(unitsL); addView(urow) }
        // 💊 build 102: pills & supplements
        val pill = Pills.panel(a)
        root.addView(unitsBox); root.addView(pill.view)
        val carbsL = Ui.text(a, "Carbs eaten (approx)", 13f, Ui.MUTED).apply { setPadding(0, Ui.dp(a, 12), 0, Ui.dp(a, 4)) }
        val carbsH = Ui.text(a, "", 12f, Ui.MUTED).apply { setPadding(0, Ui.dp(a, 4), 0, 0) }
        val carbsBox = Ui.col(a).apply { addView(carbsL); addView(carbs); addView(carbsH) }
        root.addView(carbsBox)
        root.addView(Ui.text(a, "Note (optional)", 13f, Ui.MUTED).apply { setPadding(0, Ui.dp(a, 12), 0, Ui.dp(a, 4)) })
        root.addView(note)
        val noteHint = note.hint
        root.addView(Ui.text(a, "The glucose at that time is filled in from the readings.", 12f, Ui.MUTED).apply {
            setPadding(0, Ui.dp(a, 10), 0, 0) })

        fun renderChips() {
            chips.removeAllViews()
            // build 103: four equal buttons, same gaps, one line each
            val opts = listOf("rapid" to "Rapid", "long" to "Long-acting", "meal" to "Meal only", Pills.KIND to "💊 Pills")
            opts.forEachIndexed { i, (id, l) ->
                chips.addView(Ui.chip(a, L.s(l), kind == id) { kind = id; renderChips() }.apply {
                    setPadding(Ui.dp(a, 2), Ui.dp(a, 9), Ui.dp(a, 2), Ui.dp(a, 9)); textSize = 12.5f; maxLines = 1; isSingleLine = true
                    ellipsize = android.text.TextUtils.TruncateAt.END
                }, Ui.lp(0, -2, weight = 1f, end = if (i < opts.size - 1) Ui.dp(a, 6) else 0))
            }
            val isPill = kind == Pills.KIND
            pill.view.visibility = if (isPill) android.view.View.VISIBLE else android.view.View.GONE
            // pills: insulin units, Meal / Correction and carbs stay visible but grey and unusable
            fun grey(v: android.view.View, off: Boolean) { v.alpha = if (off) 0.28f else 1f; setEnabledDeep(v, !off) }
            grey(unitsBox, isPill); grey(carbsBox, isPill)
            note.hint = if (isPill) L.s("Note, e.g. after breakfast") else noteHint
            val ins = kind != "meal"
            unitsL.visibility = if (ins) android.view.View.VISIBLE else android.view.View.GONE
            units.visibility = unitsL.visibility
            toggle.view.visibility = if (kind == "rapid") android.view.View.VISIBLE else android.view.View.GONE
            if (kind == "long" && units.text.isBlank()) units.setText(st.longDose)
            val cv = if (kind == "long") android.view.View.GONE else android.view.View.VISIBLE
            carbsL.visibility = cv; carbs.visibility = cv; carbsH.visibility = cv
            carbsH.text = L.s(if (kind == "meal") "Empty = meal eaten, carbs not recorded" else "0 = correction only, no meal · empty = meal eaten, carbs not recorded · or write \"correction\" in the note")
        }
        renderChips()

        val d = Tr.Builder(a).setTitle("🕘 Add earlier injection or meal")
            .setView(ScrollView(a).apply { addView(root) })
            .setPositiveButton("Save to logbook", null).setNegativeButton("Cancel", null).create()
        d.setOnShowListener {
            d.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
                val ts = cal.timeInMillis
                if (ts > System.currentTimeMillis() + 60_000) { Ui.toast(a, "Time is in the future"); return@setOnClickListener }
                if (kind == Pills.KIND) {
                    val v = Pills.read(a, pill) ?: return@setOnClickListener
                    val db = Db.get(a)
                    db.addDose(Dose(0, ts, Pills.KIND, v.second, 0, 0, db.near(ts)?.mg ?: 0, Pills.encode(v.first, v.third, note.text.toString().trim())))
                    FamilySync.kick(a)
                    Ui.toast(a, "Saved at " + SimpleDateFormat("HH:mm", L.loc()).format(cal.time))
                    d.dismiss(); done(); return@setOnClickListener
                }
                val u = units.text.toString().replace(',', '.').toDoubleOrNull()
                val c = if (kind == "long") 0 else if (kind == "rapid") Carbs.parse(carbs.text.toString(), note.text.toString()) else Carbs.parse(carbs.text.toString())
                val n = note.text.toString().trim()
                if (kind != "meal" && (u == null || u <= 0 || u > 100)) { units.error = L.s("Enter the units injected"); return@setOnClickListener }
                if (c == null) { carbs.error = L.s("Grams 1–500, 0 for a correction, or empty if not known"); return@setOnClickListener }
                if (kind == "meal" && c == Carbs.CORRECTION) { carbs.error = L.s("0 means a correction: choose Rapid, or leave empty if the carbs are not known"); return@setOnClickListener }
                val db = Db.get(a)
                val mg = db.near(ts)?.mg ?: 0
                if (kind != "meal") db.addDose(Dose(0, ts, kind, u!!, if (kind == "rapid") c else 0, 0, mg, "entered later" + if (n.isNotBlank()) ": $n" else ""))
                if (kind != "long" && c != Carbs.CORRECTION) {
                    val title = n.ifBlank { L.s(if (c < 0) "Meal (carbs not recorded)" else "Meal (entered later)") }
                    db.addMeal(Meal(0, ts, title, JSONArray().put(JSONObject().put("name", title).put("portion", "").put("carbs", c)).toString(),
                        c, c, c, mg, "", "entered later"))
                }
                val app = a.applicationContext
                Thread { Vault.exportAll(app, pdfNow = true) }.start()
                Ui.toast(a, "Saved at " + SimpleDateFormat("HH:mm", L.loc()).format(cal.time))
                d.dismiss(); done()
            }
        }
        d.show()
    }

    private fun setEnabledDeep(v: android.view.View, on: Boolean) {
        v.isEnabled = on
        if (v is android.view.ViewGroup) for (i in 0 until v.childCount) setEnabledDeep(v.getChildAt(i), on)
    }

    @Suppress("unused") private val keep = LinearLayout::class
}

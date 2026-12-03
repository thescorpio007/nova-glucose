package com.nova.glucose

import android.app.Activity
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Duplicate insulin entries (same kind, same units, within 10 min — e.g. a double tap, or two phones saving the same injection).
 * The logbook keeps showing every entry so a parent can delete the extra one; analysis (AI, forecast, reports, averages) counts it once.
 */
object Dups {
    const val WINDOW = 10 * 60_000L
    fun same(a: Dose, b: Dose) = a.kind == b.kind && kotlin.math.abs(a.units - b.units) < 0.01 && kotlin.math.abs(a.ts - b.ts) <= WINDOW

    /** The entry already saved that this new one would duplicate, or null. */
    fun existing(db: Db, kind: String, units: Double, ts: Long): Dose? =
        db.doses(ts - WINDOW, ts + WINDOW).firstOrNull { it.kind == kind && kotlin.math.abs(it.units - units) < 0.01 }

    /** Asks before saving a likely duplicate; runs save() when there is none or the user confirms. */
    fun confirm(a: Activity, kind: String, units: Double, save: () -> Unit) {
        val prev = try { existing(Db.get(a), kind, units, System.currentTimeMillis()) } catch (_: Exception) { null }
        if (prev == null) { save(); return }
        val name = if (kind == "rapid") "R" else "L"
        Tr.Builder(a).setTitle("⚠ " + L.s("Already entered?"))
            .setMessage(L.s("{0} {1} u was already saved at {2}. Save it again?")
                .replace("{0}", name).replace("{1}", Calc.fmt(units)).replace("{2}", SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(prev.ts))))
            .setPositiveButton(L.s("Don't save")) { _, _ -> Ui.toast(a, L.s("Not saved — already in the log")) }
            .setNegativeButton(L.s("Save anyway")) { _, _ -> save() }
            .show()
    }
}

/** Counts each injection once for analysis (keeps the first of an exact duplicate). */
fun List<Dose>.noDup(): List<Dose> {
    val kept = mutableListOf<Dose>()
    sortedBy { it.ts }.forEach { d -> if (kept.none { Dups.same(it, d) }) kept += d }
    return if (size == kept.size) this else kept.sortedByDescending { it.ts }
}

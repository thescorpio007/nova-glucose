package com.nova.glucose

import android.content.Context
import android.graphics.Canvas
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.view.View
import java.util.Calendar

/**
 * Glucose chart with the target band.
 * mode "12": last 12 hours, every hour labelled · "24": one full day · "w": one week · "m": one month (daily average + low–high band).
 */
class GraphView(c: Context) : View(c) {
    var readings: List<Reading> = emptyList()
    var mode = "12"
    var t0 = 0L; var t1 = 0L
    var low = 70; var high = 180; var lowLine = 70; var highLine = 180; var urgentLine = 55; var veryHighLine = 250
    /** Crosshair: null = live (latest reading); while the finger moves, the time under it. Returns to live on release. */
    private var cursorT: Long? = null
    /** The small card hides 10 s after the chart appears (or after a drag); the guide lines and axis labels stay. */
    private var cardUntil = System.currentTimeMillis() + 10_000L
    fun showCard() { cardUntil = System.currentTimeMillis() + 10_000L; invalidate(); postInvalidateDelayed(10_100L) }
    override fun onAttachedToWindow() { super.onAttachedToWindow(); showCard() }
    private var dragging = false
    private var downX = 0f; private var downY = 0f
    private val slop = android.view.ViewConfiguration.get(c).scaledTouchSlop
    var meals: List<Long> = emptyList()
    var doses: List<Long> = emptyList()
    var forecast: List<Forecast.Point> = emptyList()      // 🔮 next 60 min (dotted line + band)
    var longs: List<Long> = emptyList()      // long-acting insulin: "L"
    var pills: List<Long> = emptyList()      // 💊 pills & supplements (build 102)
    /** Tap on an M or I mark: time of the meal/dose. */
    var onMark: ((Long) -> Unit)? = null
    var incidents: List<Incident> = emptyList()
    var onIncident: ((Long) -> Unit)? = null
    private var gTop = 0f; private var gBottom = 0f
    private var gx0 = 0f; private var gx1 = 0f; private var markBottom = 0f

    private fun xOf(t: Long) = gx0 + (t - t0).toFloat() / (t1 - t0) * (gx1 - gx0)

    private fun markAt(ex: Float, ey: Float): Long? {
        if (onMark == null || mode == "m" || ey > markBottom + 10 * d) return null
        val hit = (meals + doses + longs + pills).filter { it in t0..t1 }.minByOrNull { kotlin.math.abs(xOf(it) - ex) } ?: return null
        return if (kotlin.math.abs(xOf(hit) - ex) < 22 * d) hit else null
    }

    private fun incidentAt(ex: Float, ey: Float): Incident? {
        if (onIncident == null || ey < gTop || ey > gBottom + 12 * d) return null
        val now = System.currentTimeMillis()
        return incidents.filter { ex >= xOf(maxOf(it.ts, t0)) - 10 * d && ex <= xOf(minOf(if (it.ongoing) now else it.end, t1)) + 10 * d }
            .maxByOrNull { it.ts }
    }

    private fun timeAt(x: Float): Long = t0 + ((x.coerceIn(gx0, gx1) - gx0) / (gx1 - gx0) * (t1 - t0)).toLong()

    // ---------------------------------------------------------------- zoom: t0..t1 = what is shown, fa..fb = the whole period
    private var fa = 0L; private var fb = 0L
    val zoomed get() = fb > fa && (t1 - t0) < (fb - fa) - 60_000L
    /** Called when the zoom changes: (zoomed, shown from, shown to). */
    var onZoom: ((Boolean, Long, Long) -> Unit)? = null
    private var sticky = false            // zoomed: a tapped crosshair stays until the next tap
    private var panning = false
    private fun minSpan() = 30 * 60_000L
    private fun setView(a0: Long, b0: Long) {
        var span = (b0 - a0).coerceIn(minOf(minSpan(), fb - fa), fb - fa)
        var a = a0; if (a < fa) a = fa; if (a + span > fb) a = fb - span
        t0 = a; t1 = a + span
        invalidate(); onZoom?.invoke(zoomed, t0, t1)
    }
    fun resetZoom() { cursorT = null; sticky = false; setView(fa, fb) }
    private val scaler = android.view.ScaleGestureDetector(c, object : android.view.ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScaleBegin(g: android.view.ScaleGestureDetector): Boolean { parent?.requestDisallowInterceptTouchEvent(true); dragging = false; panning = false; return true }
        override fun onScale(g: android.view.ScaleGestureDetector): Boolean {
            val f = g.currentSpanX.coerceAtLeast(1f) / g.previousSpanX.coerceAtLeast(1f)
            if (f <= 0f) return true
            val focusT = timeAt(g.focusX)
            val span = ((t1 - t0) / f).toLong()
            val ratio = ((g.focusX - gx0) / (gx1 - gx0)).coerceIn(0f, 1f)
            setView(focusT - (span * ratio).toLong(), focusT - (span * ratio).toLong() + span)
            return true
        }
    })
    init { scaler.isQuickScaleEnabled = false }
    /** Double-tap: zoom ×2 around the tapped spot (down to 30 min). Single tap (confirmed, so it never blocks a double-tap): a letter, an incident or the crosshair. */
    private val taps = android.view.GestureDetector(c, object : android.view.GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: android.view.MotionEvent) = true
        override fun onDoubleTap(e: android.view.MotionEvent): Boolean {
            val t = timeAt(e.x); val span = (t1 - t0) / 2
            val ratio = ((e.x - gx0) / (gx1 - gx0)).coerceIn(0f, 1f)
            setView(t - (span * ratio).toLong(), t - (span * ratio).toLong() + span)
            return true
        }
        override fun onSingleTapConfirmed(e: android.view.MotionEvent): Boolean {
            val m = markAt(e.x, e.y)
            if (m != null) { performClick(); onMark?.invoke(m); return true }
            if (!zoomed) { incidentAt(e.x, e.y)?.let { performClick(); onIncident?.invoke(it.id) }; return true }
            cursorT = timeAt(e.x); sticky = true; invalidate(); return true
        }
    })
    // two-finger double-tap = back to the full view
    private var twoDown = 0L; private var twoTapAt = 0L; private var twoMoved = false

    private fun twoFinger(e: android.view.MotionEvent) {
        when (e.actionMasked) {
            android.view.MotionEvent.ACTION_POINTER_DOWN -> { parent?.requestDisallowInterceptTouchEvent(true); dragging = false; panning = false
                if (e.pointerCount == 2) { twoDown = System.currentTimeMillis(); twoMoved = false } }
            android.view.MotionEvent.ACTION_POINTER_UP -> if (e.pointerCount == 2 && !twoMoved && System.currentTimeMillis() - twoDown < 300) {
                val now = System.currentTimeMillis()
                if (now - twoTapAt < 450) { twoTapAt = 0L; resetZoom() } else twoTapAt = now
            }
        }
        if (scaler.isInProgress) twoMoved = true
    }

    override fun onTouchEvent(e: android.view.MotionEvent): Boolean {
        if (t1 <= t0) return false
        scaler.onTouchEvent(e); twoFinger(e)
        if (e.pointerCount == 1) taps.onTouchEvent(e)
        if (scaler.isInProgress || e.pointerCount > 1) { parent?.requestDisallowInterceptTouchEvent(true); return true }
        if (zoomed) when (e.actionMasked) {          // zoomed: drag = move earlier / later, tap = crosshair that stays
            android.view.MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; panning = false; panFrom = t0; return true }
            android.view.MotionEvent.ACTION_MOVE -> {
                val dx = e.x - downX
                if (!panning && kotlin.math.abs(dx) > slop && kotlin.math.abs(dx) > kotlin.math.abs(e.y - downY)) { panning = true; parent?.requestDisallowInterceptTouchEvent(true) }
                if (panning) { val dt = (dx / (gx1 - gx0) * (t1 - t0)).toLong(); setView(panFrom - dt, panFrom - dt + (t1 - t0)) }
                return true
            }
            android.view.MotionEvent.ACTION_UP -> { panning = false; parent?.requestDisallowInterceptTouchEvent(false); return true }   // taps: onSingleTapConfirmed
            android.view.MotionEvent.ACTION_CANCEL -> { panning = false; return true }
        }
        when (e.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> { downX = e.x; downY = e.y; dragging = false; return true }
            android.view.MotionEvent.ACTION_MOVE -> {
                val dx = e.x - downX; val dy = e.y - downY
                if (!dragging && kotlin.math.abs(dx) > slop && kotlin.math.abs(dx) > kotlin.math.abs(dy)) {
                    dragging = true; parent?.requestDisallowInterceptTouchEvent(true)
                }
                if (dragging) { cursorT = timeAt(e.x); invalidate() }
                return true
            }
            android.view.MotionEvent.ACTION_UP -> {
                if (dragging) { dragging = false; cursorT = null; showCard(); parent?.requestDisallowInterceptTouchEvent(false); return true }     // back to live immediately
                parent?.requestDisallowInterceptTouchEvent(false)
                return true                                                    // taps: onSingleTapConfirmed
            }
            android.view.MotionEvent.ACTION_CANCEL -> { dragging = false; cursorT = null; showCard(); return true }
        }
        return true
    }

    override fun performClick(): Boolean { super.performClick(); return true }
    private var panFrom = 0L

    /** New period. A zoom is kept when the same period only moved on (new readings); otherwise the whole period is shown. */
    fun set(mode: String, t0: Long, t1: Long, rs: List<Reading>) {
        val keep = zoomed && mode == this.mode && kotlin.math.abs((t1 - t0) - (fb - fa)) < 5 * 60_000L && kotlin.math.abs(t1 - fb) < 3 * 3600_000L
        val za = this.t0; val zb = this.t1
        this.mode = mode; fa = t0; fb = t1; readings = rs
        if (keep) setView(za, zb) else { this.t0 = t0; this.t1 = t1; sticky = false; cursorT = null; invalidate(); onZoom?.invoke(false, t0, t1) }
    }

    private val d = resources.displayMetrics.density
    private val grid = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x22FFFFFF; strokeWidth = d }
    private val vgrid = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x14FFFFFF; strokeWidth = d }
    private val band = Paint().apply { color = 0x267DCB6B }
    private val range = Paint().apply { color = 0x337C6CFF }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.MUTED; textSize = 11 * d }
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Ui.TEXT; style = Paint.Style.STROKE; strokeJoin = Paint.Join.ROUND; strokeCap = Paint.Cap.ROUND
    }
    private val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 1.5f * d; style = Paint.Style.STROKE; pathEffect = DashPathEffect(floatArrayOf(6 * d, 5 * d), 0f)
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)
    private val limLabel = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 10.5f * d; isFakeBoldText = true }
    private val crossLine = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 1.2f * d; style = Paint.Style.STROKE; pathEffect = DashPathEffect(floatArrayOf(4 * d, 3 * d), 0f) }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val chip = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF062B27.toInt(); textSize = 11 * d; isFakeBoldText = true }
    private val cardBg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xF0232A34.toInt() }
    private val cardEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 0.8f * d }
    private val card1 = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.TEXT; textSize = 12.5f * d; isFakeBoldText = true }
    private val card2 = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.MUTED; textSize = 11 * d }
    private val incBand = Paint().apply { color = 0x22F5A623 }
    private val incEdge = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x88F5A623.toInt(); strokeWidth = 1.2f * d }
    private val incLabel = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Incidents.COLOR; textSize = 11 * d; isFakeBoldText = true }
    private val incMark = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Incidents.COLOR; textSize = 14 * d; isFakeBoldText = true }
    private val mark = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 12 * d; isFakeBoldText = true; color = MARK }

    override fun onMeasure(w: Int, h: Int) {
        setMeasuredDimension(View.MeasureSpec.getSize(w), (240 * d).toInt())
    }

    private fun cal(t: Long) = Calendar.getInstance().apply { timeInMillis = t }

    override fun onDraw(cv: Canvas) {
        if (t1 <= t0) return
        val left = 34 * d; val right = width - 30 * d; val top = 18 * d; val bottom = height - 30 * d
        // zoomed: a thin bar at the very bottom shows where the view is in the whole period
        if (zoomed) {
            val by = height - 5 * d
            fill.color = 0x33FFFFFF; cv.drawRoundRect(android.graphics.RectF(left, by - 2 * d, right, by + 2 * d), 2 * d, 2 * d, fill)
            val xa = left + (t0 - fa).toFloat() / (fb - fa) * (right - left); val xb = left + (t1 - fa).toFloat() / (fb - fa) * (right - left)
            fill.color = Ui.ACCENT; cv.drawRoundRect(android.graphics.RectF(xa, by - 3 * d, maxOf(xb, xa + 4 * d), by + 3 * d), 3 * d, 3 * d, fill)
        }
        gx0 = left; gx1 = right; markBottom = top + 12 * d; gTop = top; gBottom = bottom
        val maxV = maxOf(300, (readings.maxOfOrNull { it.mg } ?: 0) + 20)
        val minV = 40
        fun y(v: Int) = bottom - (v - minV).toFloat() / (maxV - minV) * (bottom - top)
        fun x(t: Long) = left + (t - t0).toFloat() / (t1 - t0) * (right - left)

        cv.drawRect(left, y(high), right, y(low), band)
        // Incidents: shaded period, name at the top, "!" at the bottom
        val now = System.currentTimeMillis()
        incidents.forEach { inc ->
            val a = maxOf(inc.ts, t0); val b = minOf(if (inc.ongoing) now else inc.end, t1)
            if (b < t0 || a > t1) return@forEach
            val xa = x(a); val xb = maxOf(x(b), xa + 3 * d)
            cv.drawRect(xa, top, xb, bottom, incBand)
            cv.drawLine(xa, top, xa, bottom, incEdge)
            val name = inc.kind.let { if (incLabel.measureText(it) > xb - xa - 6 * d && xb - xa < 60 * d) "" else it }
            if (name.isNotEmpty()) cv.drawText(L.s(name), xa + 4 * d, top + 24 * d, incLabel)
            cv.drawText("!", xa - 2 * d, bottom - 4 * d, incMark)
        }
        var v = 50
        while (v <= maxV) {
            cv.drawLine(left, y(v), right, y(v), grid)
            cv.drawText(v.toString(), 2 * d, y(v) + 4 * d, label)
            v += if (maxV > 320) 100 else 50
        }
        // The four limits, labelled on the right: very high, high, low (dashed), urgent low (solid); extreme zones shaded
        cv.drawRect(left, top, right, y(veryHighLine).coerceAtLeast(top), Paint().apply { color = 0x12FF5A5F })
        cv.drawRect(left, y(urgentLine), right, bottom, Paint().apply { color = 0x1FFF5A5F })
        fun limit(v: Int, col: Int, solid: Boolean) {
            val p = if (solid) Paint(Paint.ANTI_ALIAS_FLAG).apply { color = col; strokeWidth = 1.6f * d } else dash.apply { color = col }
            cv.drawLine(left, y(v), right, y(v), p)
            limLabel.color = col; cv.drawText(v.toString(), right + 3 * d, y(v) + 4 * d, limLabel)
        }
        limit(veryHighLine, 0xFFFF5A5F.toInt(), false); limit(highLine, Ui.WARN, false)
        limit(lowLine, 0xFFFF9B9E.toInt(), false); limit(urgentLine, 0xFFFF5A5F.toInt(), true)

        // ---------------------------------------------------------- x axis
        val span = t1 - t0
        val axis = if (zoomed && span <= 3 * 24 * 3600_000L) "z" else mode
        when (axis) {
            "z" -> {
                val stepM = when { span <= 75 * 60_000L -> 10; span <= 3 * 3600_000L -> 30; span <= 6 * 3600_000L -> 60; span <= 12 * 3600_000L -> 120; span <= 30 * 3600_000L -> 180; else -> 720 }
                val c0 = cal(t0).apply { set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0); set(Calendar.MINUTE, (get(Calendar.MINUTE) / minOf(stepM, 60)) * minOf(stepM, 60)) }
                if (stepM > 60) c0.set(Calendar.MINUTE, 0)
                while (c0.timeInMillis < t0 || (c0.get(Calendar.HOUR_OF_DAY) * 60 + c0.get(Calendar.MINUTE)) % stepM != 0) c0.add(Calendar.MINUTE, if (stepM >= 60) 60 else stepM)
                var lastR = -1f
                while (c0.timeInMillis <= t1) {
                    val xx = x(c0.timeInMillis)
                    cv.drawLine(xx, top, xx, bottom, vgrid)
                    val s = if (stepM >= 60 && c0.get(Calendar.HOUR_OF_DAY) == 0 && span > 12 * 3600_000L) java.text.SimpleDateFormat("EEE", L.loc()).format(c0.time)
                        else "%02d:%02d".format(c0.get(Calendar.HOUR_OF_DAY), c0.get(Calendar.MINUTE))
                    val tw = label.measureText(s)
                    if (xx - tw / 2 > maxOf(left - 4 * d, lastR + 4 * d) && xx + tw / 2 < width) { cv.drawText(s, xx - tw / 2, height - 14 * d, label); lastR = xx + tw / 2 }
                    c0.add(Calendar.MINUTE, stepM)
                }
            }
            "12", "24" -> {
                val stepH = if (mode == "12") 1 else 3
                val c0 = cal(t0).apply { set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }
                if (c0.timeInMillis < t0) c0.add(Calendar.HOUR_OF_DAY, 1)
                while (c0.get(Calendar.HOUR_OF_DAY) % stepH != 0) c0.add(Calendar.HOUR_OF_DAY, 1)
                while (c0.timeInMillis <= t1) {
                    val xx = x(c0.timeInMillis)
                    cv.drawLine(xx, top, xx, bottom, vgrid)
                    val s = "%02d".format(c0.get(Calendar.HOUR_OF_DAY))
                    val tw = label.measureText(s)
                    if (xx - tw / 2 > left - 4 * d && xx + tw / 2 < width) cv.drawText(s, xx - tw / 2, height - 14 * d, label)
                    c0.add(Calendar.HOUR_OF_DAY, stepH)
                }
                // Last 24 hours: dotted midnight line with the two days' names
                if (mode == "24") {
                    val m0 = cal(t1).apply { set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0) }.timeInMillis
                    if (m0 in (t0 + 1) until t1) {
                        val xm = x(m0); crossLine.color = 0xAA8A93A0.toInt(); cv.drawLine(xm, top, xm, bottom, crossLine)
                        val df = java.text.SimpleDateFormat("EEE d", L.loc())
                        val a = df.format(java.util.Date(m0 - 1)); val b = df.format(java.util.Date(m0))
                        if (xm - label.measureText(a) - 4 * d > left) cv.drawText(a, xm - label.measureText(a) - 4 * d, top + 11 * d, label)
                        if (xm + label.measureText(b) + 4 * d < right) cv.drawText(b, xm + 4 * d, top + 11 * d, label)
                    }
                }
            }
            "w" -> {
                val names = arrayOf("Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat")
                val c0 = cal(t0)
                for (k in 0 until 7) {
                    val xs = x(c0.timeInMillis)
                    cv.drawLine(xs, top, xs, bottom, vgrid)
                    val s = L.s(names[c0.get(Calendar.DAY_OF_WEEK) - 1])
                    val mid = xs + (right - left) / 14
                    cv.drawText(s, mid - label.measureText(s) / 2, height - 14 * d, label)
                    c0.add(Calendar.DAY_OF_YEAR, 1)
                }
            }
            "m" -> {
                val c0 = cal(t0)
                while (c0.timeInMillis < t1) {
                    val day = c0.get(Calendar.DAY_OF_MONTH)
                    if (day == 1 || day % 7 == 1 || day == c0.getActualMaximum(Calendar.DAY_OF_MONTH)) {
                        val xx = x(c0.timeInMillis + 12 * 3600_000L)
                        val s = day.toString()
                        cv.drawText(s, xx - label.measureText(s) / 2, height - 14 * d, label)
                    }
                    c0.add(Calendar.DAY_OF_YEAR, 1)
                }
            }
        }

        val pts = readings.filter { it.ts in t0..t1 }
        if (pts.isEmpty()) {
            val s = L.s("No readings for this period")
            cv.drawText(s, (width - label.measureText(s)) / 2f, height / 2f, label); return
        }

        if (mode == "m" && !(zoomed && span <= 3 * 24 * 3600_000L)) {
            // Daily average line with lowest–highest band.
            val byDay = pts.groupBy { val c = cal(it.ts); c.get(Calendar.YEAR) * 400 + c.get(Calendar.DAY_OF_YEAR) }
            val days = byDay.values.map { l ->
                val c = cal(l.first().ts).apply { set(Calendar.HOUR_OF_DAY, 12); set(Calendar.MINUTE, 0) }
                Triple(c.timeInMillis, l.sumOf { it.mg } / l.size, l.minOf { it.mg } to l.maxOf { it.mg })
            }.sortedBy { it.first }
            val w = (right - left) / 31f * 0.6f
            days.forEach { (t, _, mm) -> cv.drawRect(x(t) - w / 2, y(mm.second), x(t) + w / 2, y(mm.first), range) }
            val p = Path()
            days.forEachIndexed { k, (t, avg, _) -> if (k == 0) p.moveTo(x(t), y(avg)) else p.lineTo(x(t), y(avg)) }
            line.strokeWidth = 2.5f * d; cv.drawPath(p, line)
            days.forEach { (t, avg, _) -> dot.color = colorFor(avg); cv.drawCircle(x(t), y(avg), 3 * d, dot) }
            val ct = cursorT
            val pick = if (ct == null) days.last() else days.minByOrNull { kotlin.math.abs(it.first - ct) }!!
            cross(cv, x(pick.first), y(pick.second), pick.second, ct == null && dayOf(pick.first) == dayOf(System.currentTimeMillis()),
                java.text.SimpleDateFormat("EEE d MMM", L.loc()).format(java.util.Date(pick.first)) + " · average ${pick.second}",
                "lowest ${pick.third.first} · highest ${pick.third.second}", java.text.SimpleDateFormat("d MMM", L.loc()).format(java.util.Date(pick.first)),
                left, right, top, bottom)
            return
        }

        // Meal (M) and rapid insulin (I) marks
        meals.filter { it in t0..t1 }.forEach { cv.drawText("M", x(it) - 5 * d, top - 4 * d, mark) }
        doses.filter { it in t0..t1 }.forEach { cv.drawText("R", x(it) - 3 * d, top + 10 * d, mark) }
        longs.filter { it in t0..t1 }.forEach { t -> val near = doses.any { kotlin.math.abs(x(it) - x(t)) < 12 * d }
            cv.drawText("L", x(t) - 3 * d + (if (near) 12 * d else 0f), top + 10 * d, mark) }
        // 💊 pills: orange dashed line + pill sign
        if (pills.isNotEmpty()) {
            val pl = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFF5A623.toInt(); strokeWidth = 1.2f * d; pathEffect = android.graphics.DashPathEffect(floatArrayOf(4 * d, 4 * d), 0f) }
            val pt = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 12 * d }
            pills.filter { it in t0..t1 }.forEach { t -> cv.drawLine(x(t), top + 14 * d, x(t), bottom, pl); cv.drawText("💊", x(t) - 7 * d, top + 10 * d, pt) }
        }

        val path = Path()
        var prev: Reading? = null
        val gap = if (mode == "w") 60 * 60_000L else 30 * 60_000L
        for (r in pts) {
            if (prev == null || r.ts - prev.ts > gap) path.moveTo(x(r.ts), y(r.mg)) else path.lineTo(x(r.ts), y(r.mg))
            prev = r
        }
        line.strokeWidth = (if (mode == "w" && !zoomed) 1.3f else 2.5f) * d
        cv.drawPath(path, line)
        // 🔮 forecast: shaded future, band and dotted line from the last reading
        val lastPt = pts.lastOrNull()
        if (forecast.isNotEmpty() && lastPt != null) {
            val fx0 = x(lastPt.ts)
            fill.color = 0x12FFFFFF; cv.drawRect(fx0, top, right, bottom, fill)
            val bandP = android.graphics.Path(); bandP.moveTo(fx0, y(lastPt.mg))
            forecast.forEach { bandP.lineTo(x(it.ts), y(it.hi.coerceIn(minV, maxV))) }
            forecast.reversed().forEach { bandP.lineTo(x(it.ts), y(it.lo.coerceIn(minV, maxV))) }
            bandP.close()
            fill.color = 0x332EC4B6; cv.drawPath(bandP, fill)
            val fp = android.graphics.Path(); fp.moveTo(fx0, y(lastPt.mg)); forecast.forEach { fp.lineTo(x(it.ts), y(it.mg.coerceIn(minV, maxV))) }
            val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeWidth = 2.5f * d; color = Ui.ACCENT
                pathEffect = android.graphics.DashPathEffect(floatArrayOf(6 * d, 5 * d), 0f) }
            cv.drawPath(fp, dash)
            val lbl = "🔮 " + L.s("forecast"); val lp = Paint(label).apply { color = Ui.ACCENT }
            if (right - fx0 > lp.measureText(lbl) + 6 * d) cv.drawText(lbl, fx0 + 4 * d, bottom - 4 * d, lp)
        }
        if (zoomed && span <= 3 * 3600_000L) { dot.color = Ui.TEXT; pts.forEach { cv.drawCircle(x(it.ts), y(it.mg), 2.6f * d, dot) } }
        // Crosshair: live by default, follows the finger while dragging
        val ct = cursorT
        val k = if (ct == null) pts.size - 1 else pts.indices.minByOrNull { kotlin.math.abs(pts[it].ts - ct) }!!
        val r = pts[k]
        val live = ct == null && now - r.ts < 15 * 60_000L
        val arrow = if (live) Libre.trendArrow(r.trend) else {
            val prev = pts.getOrNull(k - 1)?.takeIf { r.ts - it.ts < 20 * 60_000L }
            when { prev == null -> ""; r.mg - prev.mg > 3 -> "↗"; r.mg - prev.mg < -3 -> "↘"; else -> "→" }
        }
        val hm = java.text.SimpleDateFormat(if (mode == "w" || (mode == "24" && r.ts < t1 - 18 * 3600_000L)) "EEE HH:mm" else "HH:mm", java.util.Locale.US).format(java.util.Date(r.ts))
        // change over the last 15 min, and time since the last meal / insulin
        val back = pts.lastOrNull { it.ts <= r.ts - 12 * 60_000L && it.ts >= r.ts - 25 * 60_000L }
        val ch = back?.let { b -> val dm = r.mg - b.mg; val mins = ((r.ts - b.ts) / 60_000).coerceAtLeast(1)
            (if (dm >= 0) "+" else "") + "$dm " + L.s("in {0} min").replace("{0}", "$mins") + " · " + (if (dm >= 0) "+" else "") + "%.1f".format(java.util.Locale.US, dm.toFloat() / mins) + "/min" }
        val lastMark = (meals.map { it to "M" } + doses.map { it to "R" } + longs.map { it to "L" }).filter { it.first <= r.ts && r.ts - it.first < 6 * 3600_000L }.maxByOrNull { it.first }
        val since = lastMark?.let { (mt, _) ->
            val tags = (meals.map { it to "M" } + doses.map { it to "R" } + longs.map { it to "L" }).filter { kotlin.math.abs(it.first - mt) < 15 * 60_000L }.map { it.second }.distinct().sorted().joinToString(" ")
            L.s("{0} min after {1}").replace("{0}", "${(r.ts - mt) / 60_000}").replace("{1}", tags + " " + java.text.SimpleDateFormat("HH:mm", java.util.Locale.US).format(java.util.Date(mt))) }
        l3 = listOfNotNull(ch, since).joinToString(" · ")
        val ago = ((now - r.ts) / 60_000).let { m -> if (m < 1) "now" else if (m < 60) "$m min ago" else if (m < 48 * 60) "${m / 60} h ${m % 60} min ago" else "${m / 1440} days ago" }
        if (mode == "12" || live) { dot.color = colorFor(r.mg); cv.drawCircle(x(r.ts), y(r.mg), 6 * d, dot) }
        cross(cv, x(r.ts), y(r.mg), r.mg, live,
            (if (live) L.s("LIVE") + " · " else "$hm · ") + "${r.mg} mg/dL $arrow".trim(),
            L.s(if (live) "Now" else ago) + " · " + L.s(zone(r.mg)), if (live) L.s("Now") else hm, left, right, top, bottom)
    }

    private fun dayOf(t: Long) = cal(t).let { it.get(Calendar.YEAR) * 400 + it.get(Calendar.DAY_OF_YEAR) }

    private fun zone(v: Int) = when { v < urgentLine -> "urgent low"; v < lowLine -> "low"; v > veryHighLine -> "very high"; v > highLine -> "high"; else -> "in range" }

    /** Two guide lines (time and value) with their labels on the axes and a small card. Teal = live, blue = earlier time. */
    private var l3 = ""
    private fun cross(cv: Canvas, x: Float, y: Float, v: Int, live: Boolean, l1: String, l2: String, xText: String,
                      left: Float, right: Float, top: Float, bottom: Float) {
        val col = if (live) Ui.ACCENT else 0xFF8FA8FF.toInt()
        crossLine.color = col
        cv.drawLine(x, top, x, bottom, crossLine); cv.drawLine(left, y, right, y, crossLine)
        fill.color = col
        // value on the left axis
        val vs = v.toString(); val vw = chip.measureText(vs) + 8 * d
        cv.drawRoundRect(android.graphics.RectF(left - vw - 2 * d, y - 9 * d, left - 2 * d, y + 9 * d), 5 * d, 5 * d, fill)
        cv.drawText(vs, left - vw + 2 * d, y + 4 * d, chip)
        // time on the bottom axis
        val xw = chip.measureText(xText) + 10 * d
        val xl = (x - xw / 2).coerceIn(left - 4 * d, width - xw)
        cv.drawRoundRect(android.graphics.RectF(xl, bottom + 2 * d, xl + xw, bottom + 20 * d), 5 * d, 5 * d, fill)
        cv.drawText(xText, xl + 5 * d, bottom + 15 * d, chip)
        // card (hidden 10 s after the chart appears, shown while dragging)
        if (!dragging && !sticky && System.currentTimeMillis() > cardUntil) return
        val extra = if (mode == "m" && !zoomed) "" else l3
        val w = minOf(maxOf(card1.measureText(l1), card2.measureText(l2), card3.measureText(extra)) + 18 * d, right - left)
        val h = if (extra.isBlank()) 40 * d else 55 * d
        val bx = (if (x + 10 * d + w < right) x + 8 * d else x - 8 * d - w).coerceIn(2 * d, width - w - 2 * d)
        val by = (y - h - 10 * d).coerceIn(top, bottom - h)
        val rr = android.graphics.RectF(bx, by, bx + w, by + h)
        cv.drawRoundRect(rr, 8 * d, 8 * d, cardBg)
        cardEdge.color = col; cv.drawRoundRect(rr, 8 * d, 8 * d, cardEdge)
        cv.drawText(l1, bx + 9 * d, by + 17 * d, card1)
        cv.drawText(l2, bx + 9 * d, by + 32 * d, card2)
        if (extra.isNotBlank()) cv.drawText(extra, bx + 9 * d, by + 47 * d, card3)
    }
    private val card3 = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Ui.WARN; textSize = 10.5f * d }

    companion object { const val MARK = 0xFFFF5A5F.toInt() }

    private fun colorFor(mg: Int) = when {
        mg < lowLine -> Ui.BAD
        mg > highLine -> Ui.WARN
        else -> Ui.IN_RANGE
    }
}

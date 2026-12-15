package com.nova.glucose

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 🔌 Test connector (family phone only, off by default): Claude writes a test request into the parents' PRIVATE GitHub repository
 * (glucose/requests/…json); this phone checks it every 2 min, asks the parent on the phone (one popup per request: Allow · Deny, plus Allow all when several wait; no answer in 15 min = No), runs the TEST
 * tool and writes the answer back (glucose/responses/…md). Test tools only — read data, run checks, sync / update check now.
 * It never changes alerts or settings and never enters, edits or deletes meals, doses or anything else. Names are hidden.
 * Refuses a public repository; answers older than 7 days are deleted; switches itself off after 24 h. Designed by A.HAMROUNI
 */
object Connector {
    const val DIR = "glucose"
    /** Requests folder: the parents' phone uses glucose/, her phone glucose/patient/. */
    fun dir(c: Context) = if (Store(c).isPatient) "$DIR/patient" else DIR
    private const val ON = "tc_on"; private const val UNTIL = "tc_until"; private const val REPO = "tc_repo"; private const val TOKEN = "tc_token"
    private const val ALLOW_UNTIL = "tc_allow_until"; private const val LAST = "tc_last"; private const val STATUS = "tc_status"; private const val CALLS = "tc_calls"
    private const val NOTE = 7990
    const val AUTO_OFF_MS = 24 * 3600_000L
    const val ASK_TIMEOUT_MS = 15 * 60_000L
    private val busy = AtomicBoolean(false)
    private val tf = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)

    fun available(c: Context) = !Store(c).isPatient || Store(c).raw.getBoolean("tc_shared", false)
    fun on(c: Context) = available(c) && Store(c).raw.getBoolean(ON, false) && System.currentTimeMillis() < until(c)
    fun until(c: Context) = Store(c).raw.getLong(UNTIL, 0L)
    fun repo(c: Context) = Store(c).raw.getString(REPO, "thescorpio007/nova-test-relay") ?: ""
    fun token(c: Context) = Store(c).raw.getString(TOKEN, "") ?: ""
    fun status(c: Context) = Store(c).raw.getString(STATUS, "") ?: ""
    fun allowUntil(c: Context) = Store(c).raw.getLong(ALLOW_UNTIL, 0L)
    fun calls(c: Context): List<String> = (Store(c).raw.getString(CALLS, "") ?: "").split('\n').filter { it.isNotBlank() }

    fun setRepo(c: Context, r: String) = Store(c).raw.edit().putString(REPO, r.trim().trim('/').removePrefix("https://github.com/")).apply()
    fun setToken(c: Context, t: String) = Store(c).raw.edit().putString(TOKEN, t.trim()).apply()

    fun setOn(c: Context, v: Boolean) {
        val e = Store(c).raw.edit().putBoolean(ON, v).putLong(ALLOW_UNTIL, 0L)
        if (v) e.putLong(UNTIL, System.currentTimeMillis() + AUTO_OFF_MS).putLong(LAST, 0L) else e.putLong(UNTIL, 0L)
        e.apply()
        ErrorLog.e("Connector", if (v) "test connector switched on (24 h)" else "test connector switched off")
        if (v) maybe(c, force = true)
    }

    private fun setStatus(c: Context, s: String) = Store(c).raw.edit().putString(STATUS, s).apply()
    private fun logCall(c: Context, s: String) {
        val l = (listOf("${tf.format(Date())} · $s") + calls(c)).take(20)
        Store(c).raw.edit().putString(CALLS, l.joinToString("\n")).apply()
    }

    // ------------------------------------------------------------------ GitHub
    private fun http(c: Context, method: String, path: String, body: JSONObject? = null): Pair<Int, String> {
        val h = URL("https://api.github.com/$path").openConnection() as HttpURLConnection
        h.requestMethod = method; h.connectTimeout = 20_000; h.readTimeout = 40_000
        h.setRequestProperty("Accept", "application/vnd.github+json")
        h.setRequestProperty("Authorization", "Bearer " + token(c))
        h.setRequestProperty("X-GitHub-Api-Version", "2022-11-28")
        h.setRequestProperty("User-Agent", "NovaGlucose-TestConnector/" + Updater.current(c))
        if (body != null) { h.doOutput = true; h.setRequestProperty("Content-Type", "application/json"); h.outputStream.use { it.write(body.toString().toByteArray()) } }
        val code = h.responseCode
        val txt = try { (if (code < 400) h.inputStream else h.errorStream)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: "" } catch (_: Exception) { "" }
        h.disconnect()
        return code to txt
    }

    /** Checks the repository: must exist, be PRIVATE and writable with the key. */
    fun check(c: Context): String {
        if (token(c).length < 10) throw Exception(L.s("Paste the GitHub key first."))
        val (code, txt) = http(c, "GET", "repos/${repo(c)}")
        if (code != 200) throw Exception("GitHub $code · ${repo(c)} — " + L.s("check the name and that the key gives access to this repository."))
        val o = JSONObject(txt)
        if (!o.optBoolean("private")) throw Exception(repo(c) + " " + L.s("is PUBLIC — Nova only uses a private repository."))
        val push = o.optJSONObject("permissions")?.optBoolean("push") == true
        return "✓ ${repo(c)} · " + L.s("private") + " · " + if (push) L.s("Nova can write the answers") else "⚠ " + L.s("the key can't write — give it Contents: Read and write")
    }

    private fun b64(s: String) = Base64.encodeToString(s.toByteArray(), Base64.NO_WRAP)

    private fun put(c: Context, path: String, text: String, msg: String) {
        val o = JSONObject().put("message", msg).put("content", b64(text))
        var r = http(c, "PUT", "repos/${repo(c)}/contents/$path", o)
        if (r.first == 422 || r.first == 409) {
            val g = http(c, "GET", "repos/${repo(c)}/contents/$path")
            if (g.first == 200) { o.put("sha", JSONObject(g.second).optString("sha")); r = http(c, "PUT", "repos/${repo(c)}/contents/$path", o) }
        }
        if (r.first !in 200..201) throw Exception("GitHub ${r.first} " + L.s("writing the answer (the key needs Contents: Read and write)"))
    }

    private fun delete(c: Context, path: String, sha: String, msg: String) {
        try { http(c, "DELETE", "repos/${repo(c)}/contents/$path", JSONObject().put("message", msg).put("sha", sha)) } catch (_: Exception) { }
    }

    // ------------------------------------------------------------------ every 2 min (monitor + wake-up timer)
    fun maybe(c: Context, force: Boolean = false) {
        val app = c.applicationContext
        val st = Store(app)
        if (!available(app) || !st.raw.getBoolean(ON, false)) return
        val now = System.currentTimeMillis()
        if (now >= until(app)) { setOn(app, false); setStatus(app, L.s("Switched off by itself after 24 h.")); return }
        if (!force && now - st.raw.getLong(LAST, 0L) < Wake.EVERY - 10_000L) return
        if (!busy.compareAndSet(false, true)) return
        st.raw.edit().putLong(LAST, now).apply()
        Thread {
            try { pass(app) }
            catch (e: Exception) { setStatus(app, "⚠ " + (e.message ?: e.javaClass.simpleName)) }
            finally { busy.set(false) }
        }.start()
    }

    private fun pass(c: Context) {
        val st = Store(c); val now = System.currentTimeMillis()
        val repoO = http(c, "GET", "repos/${repo(c)}")
        if (repoO.first != 200) throw Exception("GitHub ${repoO.first} · ${repo(c)}")
        if (!JSONObject(repoO.second).optBoolean("private")) { setOn(c, false); throw Exception(repo(c) + " " + L.s("is PUBLIC — Nova only uses a private repository.")) }
        val (code, txt) = http(c, "GET", "repos/${repo(c)}/contents/${dir(c)}/requests")
        if (code == 404) { setStatus(c, "✓ " + L.s("Connected") + " · ${tf.format(Date(now))} · " + L.s("no request waiting")); clean(c); return }
        if (code != 200) throw Exception("GitHub $code " + L.s("reading the requests"))
        val arr = JSONArray(txt); var n = 0; var waiting = 0
        for (i in 0 until arr.length()) {
            val f = arr.getJSONObject(i); val name = f.optString("name"); val sha = f.optString("sha")
            if (!name.endsWith(".json")) continue
            val id = name.removeSuffix(".json")
            val path = "${dir(c)}/requests/$name"
            var answer: String
            var tool = "?"
            try {
                val meta = JSONObject(http(c, "GET", "repos/${repo(c)}/contents/$path").second)
                val req = JSONObject(String(Base64.decode(meta.optString("content").replace("\n", ""), Base64.DEFAULT)))
                tool = req.optString("tool")
                val args = req.optJSONObject("args") ?: JSONObject()
                // ✋ ask the parent before each request (Allow · Deny); no answer in 15 min = No
                when (decision(c, id, tool)) {
                    "wait" -> { waiting++; continue }
                    "deny" -> answer = "# $id · $tool · ${L.s("DENIED on the phone")} · ${tf.format(Date())}\n\n" + L.s("The parent denied this request.")
                    "timeout" -> answer = "# $id · $tool · ${L.s("NO ANSWER on the phone")} · ${tf.format(Date())}\n\n" + L.s("Nobody allowed this request within 15 min.")
                    else -> {
                        setStatus(c, "⏳ " + L.s("answering") + " $tool…")
                        val body = try { hide(c, run(c, tool, args)) } catch (e: Exception) { "⚠ " + (e.message ?: e.javaClass.simpleName) }
                        answer = "# $id · $tool · answered ${tf.format(Date())} · Nova Glucose build ${Updater.current(c)}\n\n$body"
                    }
                }
            } catch (e: Exception) { answer = "# $id · ERROR ${tf.format(Date())}\n\n${e.message}" }
            try { put(c, "${dir(c)}/responses/$id.md", answer, "answer $id") } catch (e: Exception) { ErrorLog.e("Connector", e.message) }
            delete(c, path, sha, "done $id")
            st.raw.edit().remove("tc_ask_$id").remove("tc_dec_$id").remove("tc_tool_$id").apply(); cancelAsk(c, id)
            logCall(c, "$tool · " + answer.lines().first().substringAfterLast("· ").take(40))
            n++
        }
        setStatus(c, "✓ " + L.s("Connected") + " · ${tf.format(Date(now))} · " +
            (if (n > 0) L.s("{0} request(s) answered").replace("{0}", "$n") else L.s("no request waiting")) +
            (if (waiting > 0) " · " + L.s("{0} waiting for your OK").replace("{0}", "$waiting") else ""))
        clean(c)
    }

    /** "go", "deny", "timeout" or "wait" (the question is on the phone). */
    private fun decision(c: Context, id: String, tool: String): String {
        val st = Store(c); val now = System.currentTimeMillis()
        if (st.isPatient) return "go"            // her phone: shared by a parent, answers silently (test tools only)
        when (st.raw.getString("tc_dec_$id", "")) { "allow" -> return "go"; "deny" -> return "deny" }
        val asked = st.raw.getLong("tc_ask_$id", 0L)
        if (asked == 0L) { st.raw.edit().putLong("tc_ask_$id", now).putString("tc_tool_$id", tool).apply(); askAll(c); return "wait" }
        if (now - asked > ASK_TIMEOUT_MS) { cancelAsk(c, id); return "timeout" }
        return "wait"
    }

    /** Requests waiting for the parent's OK: id → tool, oldest first. */
    private fun pending(c: Context): List<Pair<String, String>> {
        val st = Store(c)
        return st.raw.all.keys.filter { it.startsWith("tc_ask_") && st.raw.getString("tc_dec_" + it.removePrefix("tc_ask_"), "").isNullOrEmpty() }
            .sortedBy { st.raw.getLong(it, 0L) }
            .map { val id = it.removePrefix("tc_ask_"); id to (st.raw.getString("tc_tool_$id", "") ?: "") }
    }

    /** One popup per waiting request (own slot, own buttons); with 2 or more waiting each popup also has "Allow all". */
    private fun askAll(c: Context) {
        val p = pending(c)
        p.forEach { (id, tool) -> ask(c, id, tool, p.size) }
    }

    private fun rc(id: String, k: Int) = ((id.hashCode() and 0x3ffffff) shl 2) + k
    private fun tag(id: String) = "tc_$id"

    private fun ask(c: Context, id: String, tool: String, waiting: Int) {
        try {
            val nm = c.getSystemService(NotificationManager::class.java) ?: return
            fun act(a: String, k: Int) = PendingIntent.getBroadcast(c, rc(id, k),
                Intent(c, ConnectorReceiver::class.java).putExtra("a", a).putExtra("id", id), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
            val b = if (Build.VERSION.SDK_INT >= 26) Notification.Builder(c, Sounds.channel(c, "other")) else @Suppress("DEPRECATION") Notification.Builder(c)
            val title = "🔌 " + L.s("Claude asks to test: {0}").replace("{0}", tool)
            val text = L.s("Test tools only · names hidden · nothing is changed. Allow?") +
                (if (waiting > 1) "\n" + L.s("{0} requests are waiting.").replace("{0}", "$waiting") else "")
            b.setSmallIcon(c.applicationInfo.icon).setContentTitle(title).setContentText(text)
                .setStyle(Notification.BigTextStyle().bigText(text)).setAutoCancel(true).setOnlyAlertOnce(true)
                .addAction(@Suppress("DEPRECATION") Notification.Action.Builder(0, L.s("Allow"), act("allow", 1)).build())
                .addAction(@Suppress("DEPRECATION") Notification.Action.Builder(0, L.s("Deny"), act("deny", 2)).build())
            if (waiting > 1) b.addAction(@Suppress("DEPRECATION") Notification.Action.Builder(0, L.s("Allow all ({0})").replace("{0}", "$waiting"), act("all", 3)).build())
            nm.notifyLog(tag(id), NOTE, b.build())
        } catch (_: Exception) { }
    }
    fun cancelAsk(c: Context, id: String) { try { c.getSystemService(NotificationManager::class.java)?.cancel(tag(id), NOTE) } catch (_: Exception) { } }

    fun decide(c: Context, a: String, id: String) {
        val e = Store(c).raw.edit()
        when (a) {
            "all" -> { val p = pending(c).map { it.first }.ifEmpty { listOf(id) }; p.forEach { e.putString("tc_dec_$it", "allow"); cancelAsk(c, it) } }
            "allow" -> e.putString("tc_dec_$id", "allow")
            else -> e.putString("tc_dec_$id", "deny")
        }
        e.apply(); cancelAsk(c, id)
        if (a != "all") askAll(c)          // refresh the others (count / Allow all)
        maybe(c, force = true)
    }

    private var lastClean = 0L
    private fun clean(c: Context) {
        val now = System.currentTimeMillis()
        if (now - lastClean < 6 * 3600_000L) return
        lastClean = now
        val (code, txt) = try { http(c, "GET", "repos/${repo(c)}/contents/${dir(c)}/responses") } catch (_: Exception) { return }
        if (code != 200) return
        val arr = JSONArray(txt); val fmt = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
        for (i in 0 until arr.length()) {
            val f = arr.getJSONObject(i); val name = f.optString("name")
            val d = try { fmt.parse(name.take(15))?.time } catch (_: Exception) { null } ?: continue
            if (now - d > 7 * 24 * 3600_000L) delete(c, "${dir(c)}/responses/$name", f.optString("sha"), "clean $name")
        }
        // old pending decisions
        val st = Store(c); val e = st.raw.edit()
        st.raw.all.keys.filter { it.startsWith("tc_ask_") && now - st.raw.getLong(it, 0L) > 24 * 3600_000L }.forEach { e.remove(it); e.remove("tc_dec_" + it.removePrefix("tc_ask_")); e.remove("tc_tool_" + it.removePrefix("tc_ask_")) }
        e.apply()
    }

    // ------------------------------------------------------------------ share with her phone (family sync, end-to-end encrypted)
    fun shareToPatient(c: Context, on: Boolean) {
        val now = System.currentTimeMillis()
        val o = JSONObject().put("on", on).put("repo", if (on) repo(c) else "").put("key", if (on) token(c) else "").put("until", if (on) now + AUTO_OFF_MS else 0L).put("u", now)
        Store(c).raw.edit().putString("tc_share_out", o.toString()).putLong("tc_share_until", if (on) now + AUTO_OFF_MS else 0L).apply()
        Db.get(c).queue("tcsh-$now", "tcsh")
        ErrorLog.e("Connector", if (on) "test connector shared with her phone (24 h)" else "test connector stopped on her phone")
    }
    fun sharedUntil(c: Context) = Store(c).raw.getLong("tc_share_until", 0L)

    fun shareItem(c: Context, gid: String): JSONObject? {
        val o = try { JSONObject(Store(c).raw.getString("tc_share_out", "") ?: "") } catch (_: Exception) { return null }
        if (gid != "tcsh-${o.optLong("u")}") return null
        return JSONObject(o.toString()).put("t", "tcsh").put("g", gid)
    }

    /** Her phone: switch the connector on/off as a parent asked (silent answers, test tools only). */
    fun shareReceived(c: Context, it: JSONObject): String {
        val st = Store(c); if (!st.isPatient) return ""
        if (it.optLong("u") <= st.raw.getLong("tc_share_u", 0L)) return ""
        val on = it.optBoolean("on") && it.optLong("until") > System.currentTimeMillis() && it.optString("key").length >= 10
        val e = st.raw.edit().putLong("tc_share_u", it.optLong("u"))
        if (on) e.putBoolean("tc_shared", true).putString(REPO, it.optString("repo")).putString(TOKEN, it.optString("key"))
            .putBoolean(ON, true).putLong(UNTIL, it.optLong("until")).putLong(LAST, 0L)
        else e.putBoolean(ON, false).putLong(UNTIL, 0L).putString(TOKEN, "").putBoolean("tc_shared", false)
        e.apply()
        ErrorLog.e("Connector", if (on) "test connector switched on by a parent (silent, 24 h)" else "test connector switched off by a parent")
        if (on) maybe(c, force = true)
        return "tcsh"
    }

    // ------------------------------------------------------------------ names hidden
    private fun hide(c: Context, s: String): String {
        val st = Store(c)
        var out = ErrorLog.scrub(s)
        val names = mutableListOf<Pair<String, String>>()
        if (st.patientName.isNotBlank()) names += st.patientName to "<patient>"
        try { FamilySync.members(c).forEachIndexed { i, m -> if (m.first.length >= 3) names += m.first to "<phone ${i + 1}>" } } catch (_: Exception) { }
        if (st.syncName.length >= 3) names += st.syncName to "<this phone>"
        names.sortedByDescending { it.first.length }.forEach { (n, r) ->
            out = out.replace(n, r, ignoreCase = true)
            n.split(' ').filter { it.length >= 3 }.forEach { p -> out = out.replace(Regex("\\b" + Regex.escape(p) + "\\b", RegexOption.IGNORE_CASE), r) }
        }
        return out
    }

    // ------------------------------------------------------------------ the test tools
    val TOOLS = listOf(
        "help" to "this list",
        "status" to "setup, permissions, alerts, sounds and the error log (the 🐞 error report)",
        "errors {n=80}" to "the last n lines of the error log",
        "readings {hours=24}" to "glucose readings (time, mg/dL, trend), up to 14 days",
        "entries {days=7}" to "day-by-day log: meals, carbs, R and L doses, incidents, totals",
        "period {days=14}" to "statistics for the period (time in range, averages, lows/highs)",
        "forecast" to "🔮 the live 60-min forecast with slope, active R, active food",
        "patterns {days=14}" to "🔮 lows/highs with their recorded causes",
        "alarms {hours=48}" to "alerts, relayed alarms, bells and warnings from the log",
        "sync" to "family sync state and phones (names hidden)",
        "action.sync_now" to "run the family sync now",
        "action.update_check" to "check for an app update now (this phone)",
        "network" to "her phone: Wi-Fi / data tests, Android switch, 🔀 switch log",
        "health" to "her phone: the 📱 status sent to the parents (internet, Bluetooth, LibreLink, battery)",
        "wifitest" to "tests Wi-Fi and data several ways (DNS, https, http, socket) with the exact error of each",
        "librelink" to "her phone: LibreLink state, relayed alarms, screen readings, last LibreLink messages",
        "sensor" to "🩹 sensor: model, start/end, previous sensors, 📉 drop-outs report (last 7 days) with each drop-out"
    )

    fun run(c: Context, tool: String, a: JSONObject): String {
        val st = Store(c); val db = Db.get(c); val now = System.currentTimeMillis()
        fun t(ts: Long) = tf.format(Date(ts))
        return when (tool) {
            "help", "" -> "Nova Glucose test tools (family phone · read only · names hidden):\n" + TOOLS.joinToString("\n") { "- ${it.first}: ${it.second}" } +
                "\nRequest file: ${dir(c)}/requests/<yyyyMMdd-HHmmss-xx>.json = {\"tool\":\"readings\",\"args\":{\"hours\":12}}"
            "status" -> ErrorLog.report(c) + "\n— Live —\nLast reading: ${st.lastMg} mg/dL · trend ${st.lastTrend} · ${t(st.lastTs)} (${(now - st.lastTs) / 60_000} min ago) · source ${st.raw.getString("last_src", "").orEmpty().ifBlank { "LibreLinkUp" }}\n" +
                "LibreLinkUp: ${st.lastError.ifBlank { "ok" }} · maintenance since ${st.raw.getLong("maint_since", 0L).let { if (it > 0) t(it) else "—" }}\n" +
                "Monitor last tick ${t(st.raw.getLong("last_tick", 0L))} · wake sync ${t(st.raw.getLong("wake_sync", 0L))}\n" +
                "Forecast: " + (Forecast.compute(c)?.let { Forecast.line(it) + (Forecast.warning(it)?.let { w -> " · $w" } ?: "") } ?: "not enough readings")
            "errors" -> {
                val n = a.optInt("n", 80).coerceIn(1, 400)
                val f = File(c.filesDir, "errlog.txt")
                if (!f.exists()) "No errors recorded." else f.readLines().takeLast(n).joinToString("\n")
            }
            "readings" -> {
                val h = a.optInt("hours", 24).coerceIn(1, 336)
                val rs = db.readings(now - h * 3600_000L).sortedBy { it.ts }
                "Readings, last $h h (${rs.size}), mg/dL:\n" + rs.joinToString("\n") { "${t(it.ts)} ${it.mg} ${it.trend}" }
            }
            "entries" -> AiData.dailyLog(c, a.optInt("days", 7).coerceIn(1, 90))
            "period" -> AiData.period(c, a.optInt("days", 14).coerceIn(1, 90))
            "forecast" -> {
                val r = Forecast.compute(c) ?: return "Not enough recent readings for a forecast."
                Forecast.aiText(c) + "\n" + Forecast.line(r) + "\n" + (Forecast.warning(r) ?: "no warning") +
                    "\nslope ${"%.2f".format(Locale.US, r.slope)} mg/dL/min · IOB ${"%.2f".format(Locale.US, r.iob)} u · COB ${r.cob} g · unknown meal ${r.unknownMeal} · illness ${r.illness.ifBlank { "—" }}" +
                    "\nlowIn ${r.lowIn} · urgentLowIn ${r.urgentLowIn} · veryHighIn ${r.veryHighIn} · min ${r.minMg} · max ${r.maxMg}" +
                    "\npoints: " + r.points.joinToString(" ") { "${(it.ts - now) / 60_000}m:${it.mg}(${it.lo}-${it.hi})" } +
                    "\nlast warnings: low ${st.raw.getLong("fc_warn_low", 0L).let { if (it > 0) t(it) else "—" }} · high ${st.raw.getLong("fc_warn_high", 0L).let { if (it > 0) t(it) else "—" }}"
            }
            "patterns" -> Forecast.patterns(c, a.optInt("days", 14).coerceIn(1, 90)).ifBlank { "Not enough readings." }
            "alarms" -> {
                val h = a.optInt("hours", 48).coerceIn(1, 720)
                val f = File(c.filesDir, "errlog.txt"); val from = t(now - h * 3600_000L)
                val keys = listOf("| Alert", "| Alarm", "| Relay", "| Bell", "| Forecast", "| Libre", "| Monitor", "| Locate")
                val l = if (f.exists()) f.readLines().filter { it.take(16) >= from && keys.any { k -> it.contains(k) } } else emptyList()
                "Alerts and alarms, last $h h (${l.size}):\n" + l.joinToString("\n").ifBlank { "none" } +
                    "\nRinging now: ${AlarmPlayer.playing}${if (AlarmPlayer.playing) " (${AlarmPlayer.kind})" else ""} · last dismissed ${st.raw.getLong("alarm_dismissed", 0L).let { if (it > 0) t(it) else "—" }}"
            }
            "sync" -> "Family sync ${if (st.syncFam.isNotBlank()) "on" else "off"} · last ${t(st.syncLast)} · ${st.syncInfo.take(200)}\n" +
                try { FamilySync.members(c).mapIndexed { i, m -> "phone ${i + 1}${if (m.third) " (this phone)" else ""} · last seen ${t(m.second)}" }.joinToString("\n") } catch (e: Exception) { "members: ${e.message}" }
            "network" -> Net.line(c) + "\nWi-Fi internet ${NetLive.wifiOk} · data internet ${NetLive.cellOk} · always online ${NetLive.on(c)}" +
                "\nAndroid avoid-bad-Wi-Fi / data-always-on: ${NetLive.systemState(c)} · device owner ${Net.owner(c)} · secure settings ${Net.nfcAllowed(c)}" +
                "\nWi-Fi quality: ${NetLive.qualityLine("w")} · data: ${NetLive.qualityLine("c")} · bad: ${NetLive.why.ifBlank { "no" }}" +
                "\nbad Wi-Fi now: ${st.raw.getString("nl_bad_ssid", "").orEmpty().ifBlank { "—" }}\nswitches:\n" +
                NetLive.log(c).joinToString("\n") { t(it.optLong("ts")) + " · " + NetLive.text(it) }.ifBlank { "none" } +
                "\n" + File(c.filesDir, "errlog.txt").let { f -> if (f.exists()) f.readLines().filter { "| Network" in it || "| Libre " in it || "| Sync" in it }.takeLast(60).joinToString("\n") else "" }
            "health" -> PhoneHealth.snapshot(c).toString(2)
            "wifitest" -> NetLive.diagnose(c)
            "librelink" -> "LibreLink: ${PhoneHealth.libre(c)} · ${PhoneHealth.libre(c)?.let { AppGuard.state(c, it) }} · relay on ${st.libreRelay} · alarm listener ${LibreLocal.listenerOn(c)} · screen reading ${LibreLocal.screenOn(c)}" +
                "\nlast LibreLink alarm: ${st.raw.getString("ll_last_kind", "")} ${t(st.raw.getLong("ll_last_ts", 0L))} · last screen reading ${st.raw.getInt("ll_scr_mg", 0)} at ${t(st.raw.getLong("ll_scr_ts", 0L))}\n" +
                File(c.filesDir, "errlog.txt").let { f -> if (f.exists()) f.readLines().filter { "| Relay" in it || "| Sensor" in it || "| Libre" in it }.takeLast(60).joinToString("\n") else "" }
            "sensor" -> Sensor.aiText(c) + "📉 " + Sensor.dropReport(c).joinToString("\n") + "\nDrop-outs:\n" +
                Sensor.drops(c, 7).joinToString("\n") { t(it.first) + " → " + (if (it.second > 0) t(it.second) + " (" + PhoneHealth.dur(it.second - it.first) + ")" else "still open") }.ifBlank { "none" }
            "action.sync_now" -> { FamilySync.kick(c); "Family sync started." }
            "action.update_check" -> { Updater.requested(c, 0, "test connector"); "Update check started. Use status in 1–2 min to see the result." }
            else -> "Unknown tool \"$tool\". Use help."
        }
    }
}

/** Allow · Deny from the connector's notification. */
class ConnectorReceiver : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent?) {
        val id = i?.getStringExtra("id") ?: return
        Connector.decide(c.applicationContext, i.getStringExtra("a") ?: "deny", id)
    }
}

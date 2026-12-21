package com.pulseapp.android

import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Build
import androidx.core.app.NotificationCompat
import com.pulseapp.android.data.ActivitySession
import com.pulseapp.android.data.AppDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Detección de actividades sobre un tramo ya guardado de hr_log.csv, con las mismas reglas que
 * [LiveHrProcessor] (media 4 min > 60 % FCmáx durante 8 min → empieza; < 55 % 5 min → termina;
 * hueco > 10 min reinicia). Para cuando el pulso del partido llega luego desde el historial de la pulsera.
 * Igual que `ActivityDetector` de iOS.
 */
object ActivityDetector {
    data class Reading(val timeMillis: Long, val bpm: Int)

    fun detect(readings: List<Reading>, hrMax: Double): List<Pair<Long, Long>> {
        val out = mutableListOf<Pair<Long, Long>>()
        val recent = ArrayDeque<Reading>()
        var sum = 0.0
        var recording = false
        var autoStart: Long? = null
        var aboveSince: Long? = null
        var belowSince: Long? = null
        var lastTime = 0L
        for (r in readings) {
            val t = r.timeMillis
            if (t <= lastTime) continue
            if (lastTime > 0 && t - lastTime > 10 * 60_000L) {
                val s = autoStart
                if (recording && s != null && lastTime - s >= 8 * 60_000L) out.add(s to (belowSince ?: lastTime))
                recording = false; autoStart = null
                recent.clear(); sum = 0.0; aboveSince = null; belowSince = null
            }
            lastTime = t
            recent.addLast(r); sum += r.bpm
            while (recent.isNotEmpty() && t - recent.first().timeMillis > 4 * 60_000L) sum -= recent.removeFirst().bpm
            val pct = sum / recent.size / hrMax
            if (!recording) {
                if (pct > 0.6) {
                    val since = aboveSince ?: t.also { aboveSince = it }
                    if (t - since > 8 * 60_000L) { recording = true; autoStart = since; aboveSince = null }
                } else aboveSince = null
            } else {
                if (pct < 0.55) {
                    val since = belowSince ?: t.also { belowSince = it }
                    val s = autoStart
                    if (t - since > 5 * 60_000L && s != null) {
                        out.add(s to since)
                        recording = false; autoStart = null; belowSince = null
                    }
                } else belowSince = null
            }
        }
        val s = autoStart
        if (recording && s != null && lastTime - s >= 8 * 60_000L) out.add(s to (belowSince ?: lastTime))
        return out
    }
}

/**
 * Pasa a PulseGPS, sin tocar nada, las actividades y el pulso del tramo de cada sesión del GPS.
 * Cuando el dispositivo cierra la sesión enciende su WiFi "PulseGPS" (http://192.168.4.1). Si el móvil
 * está en esa WiFi, el servicio de la WHOOP lo nota en [tick] y sube:
 *  - POST /api/actividades?s=S0024 → "ini_ms,fin_ms,tipo,fc_media,fc_max,esfuerzo,kcal"
 *  - POST /api/pulso?s=S0024       → "unix_ms,bpm"
 * Solo reenvía si algo cambió (nueva actividad, tipo editado o más pulso del historial). Igual que iOS.
 */
object PulseGpsSync {
    private const val BASE = "http://192.168.4.1"
    private const val PROBE_EVERY_MS = 30_000L
    private const val MAX_AGE_MS = 7 * 86_400_000L
    private const val PULSE_MARGIN_MS = 10 * 60_000L
    private const val PREFS = "pulseapp_pulsegps"
    private const val CHANNEL_ID = "pulsegps_channel"

    @Volatile var status: String = "Aún no se ha visto el dispositivo PulseGPS."
    @Volatile var lastSent: String? = null
    @Volatile var busy = false

    private val running = AtomicBoolean(false)
    @Volatile private var lastProbe = 0L
    @Volatile private var lastContact = 0L

    /** Se llama cada pocos segundos desde el servicio (y al pulsar el botón con force = true). */
    fun tick(context: Context, scope: CoroutineScope, csvFile: File, flush: () -> Unit,
             requestHistory: () -> Unit, force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - lastProbe < PROBE_EVERY_MS) return
        if (!running.compareAndSet(false, true)) return
        lastProbe = now
        val app = context.applicationContext
        scope.launch {
            try { run(app, csvFile, flush, requestHistory, force) }
            catch (e: Exception) { status = "PulseGPS: error ${e.javaClass.simpleName}: ${e.message}" }
            finally { busy = false; running.set(false) }
        }
    }

    /** Botón "Enviar a PulseGPS ahora": olvida lo enviado y vuelve a mandarlo todo. */
    fun forgetSent(context: Context) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().clear().apply()
    }

    private data class GpsSession(val name: String, val ini: Long, val fin: Long, val hasPulse: Boolean, val hasActivities: Boolean)

    private suspend fun run(ctx: Context, csvFile: File, flush: () -> Unit, requestHistory: () -> Unit, manual: Boolean) {
        val net = wifiNetwork(ctx)
        val info = net?.let { getJson(it, "/api/info") as? JSONObject }
        if (net == null || info == null || !info.has("fw")) {
            if (manual) status = "No encuentro PulseGPS. Conéctate a la WiFi «PulseGPS» (se enciende al cerrar la sesión) y vuelve a probar."
            return
        }
        busy = true
        val now = System.currentTimeMillis()
        if (now - lastContact > 10 * 60_000L) requestHistory()   // el pulso del partido puede seguir en la pulsera
        lastContact = now
        val fw = info.optString("fw", "?")
        val list = getJson(net, "/api/sesiones") as? JSONArray
        if (list == null) { status = "PulseGPS $fw está conectado, pero no pude leer la lista de sesiones."; return }

        val sessions = (0 until list.length()).mapNotNull { i ->
            val d = list.optJSONObject(i) ?: return@mapNotNull null
            if (d.isNull("ini") || d.isNull("fin") || !d.has("ini") || !d.has("fin")) return@mapNotNull null
            val ini = d.optLong("ini", 0); val fin = d.optLong("fin", 0)
            if (fin - ini <= 60_000L) return@mapNotNull null
            GpsSession(d.optString("s"), ini, fin, d.optBoolean("pulso", false), d.optBoolean("actividades", false))
        }.filter { it.name.isNotEmpty() && now - it.fin < MAX_AGE_MS }
        if (sessions.isEmpty()) { status = "PulseGPS $fw conectado: no hay sesiones de los últimos 7 días con hora del GPS."; return }

        flush()
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val all = readCsv(csvFile, sessions.minOf { it.ini }, sessions.maxOf { it.fin })
        val summary = mutableListOf<String>()
        val errors = mutableListOf<String>()
        val clock = SimpleDateFormat("HH:mm", Locale.US)
        for (s in sessions) {
            val key = "${s.name}@${s.ini}"
            val readings = all.filter { it.timeMillis in s.ini..s.fin }
            val acts = activitiesFor(ctx, csvFile, s, readings)
            val pulse = if (acts.isEmpty()) readings else readings.filter { r ->
                acts.any { r.timeMillis >= it.startMillis - PULSE_MARGIN_MS && r.timeMillis <= it.endMillis + PULSE_MARGIN_MS }
            }
            if (acts.isEmpty() && pulse.isEmpty()) continue
            val signature = acts.joinToString(";") { "${it.startMillis}-${it.endMillis}-${it.type}" } + "#${pulse.size}"
            if (prefs.getString(key, null) == signature && s.hasPulse && (acts.isEmpty() || s.hasActivities)) continue

            var ok = true
            if (acts.isNotEmpty()) ok = post(net, "/api/actividades?s=${s.name}", activitiesCsv(acts))
            if (ok && pulse.isNotEmpty()) ok = post(net, "/api/pulso?s=${s.name}", pulseCsv(pulse))
            if (ok) {
                prefs.edit().putString(key, signature).apply()
                val what = if (acts.isEmpty()) "pulso sin actividad detectada"
                else acts.joinToString(", ") { "${it.type} ${clock.format(java.util.Date(it.startMillis))}–${clock.format(java.util.Date(it.endMillis))}" }
                summary.add("${s.name}: $what")
            } else errors.add(s.name)
        }
        if (summary.isNotEmpty()) {
            val text = summary.joinToString("\n")
            lastSent = clock.format(java.util.Date(now)) + " · " + text
            notify(ctx, "Pulso enviado a PulseGPS", text)
        }
        status = if (errors.isNotEmpty()) "PulseGPS $fw: falló el envío de ${errors.joinToString(", ")}. Lo reintento en 30 s."
        else "PulseGPS $fw conectado: todo enviado (${sessions.size} sesiones revisadas)."
    }

    /** Actividades guardadas que se solapan con la sesión; si faltan, se detectan en el pulso guardado y se guardan. */
    private suspend fun activitiesFor(ctx: Context, csvFile: File, s: GpsSession, readings: List<ActivityDetector.Reading>): List<ActivitySession> {
        val db = AppDatabase.getInstance(ctx)
        suspend fun overlapping() = db.activitySessionDao().getAll()
            .filter { it.startMillis < s.fin && it.endMillis > s.ini }.sortedBy { it.startMillis }
        var acts = overlapping()
        if (ActivityState.manualStart(ctx) == null) {
            val profile = db.userProfileDao().getOnce()
            val age = profile?.ageYears() ?: 30
            val hrMax = Formulas.hrMax(ctx, age)
            var added = 0
            for ((start, end) in ActivityDetector.detect(readings, hrMax)) {
                if (acts.any { it.startMillis < end && it.endMillis > start }) continue
                val a = ActivityRecorder().summarize(
                    csvFile, start, end, ageYears = age, weightKg = profile?.weightKg ?: 75f, sex = profile?.sex ?: "M",
                    type = "Sin clasificar", autoDetected = true,
                    restingHr = BaselineProvider().compute(db)?.avgRestingHr?.toInt()
                ) ?: continue
                Formulas.updateObservedHrMax(ctx, a.maxHr)
                db.activitySessionDao().save(a)
                added++
            }
            if (added > 0) acts = overlapping()
        }
        return acts
    }

    private fun activitiesCsv(acts: List<ActivitySession>): String {
        val sb = StringBuilder("ini_ms,fin_ms,tipo,fc_media,fc_max,esfuerzo,kcal\n")
        for (a in acts) {
            val type = a.type.replace(",", " ").replace("\n", " ")
            sb.append(a.startMillis).append(',').append(a.endMillis).append(',').append(type).append(',')
                .append(a.avgHr).append(',').append(a.maxHr).append(',')
                .append(String.format(Locale.US, "%.1f", a.strain)).append(',')
                .append(String.format(Locale.US, "%.0f", a.caloriesKcal)).append('\n')
        }
        return sb.toString()
    }

    private fun pulseCsv(pulse: List<ActivityDetector.Reading>): String {
        val sb = StringBuilder(pulse.size * 18 + 16).append("unix_ms,bpm\n")
        for (r in pulse) sb.append(r.timeMillis).append(',').append(r.bpm).append('\n')
        return sb.toString()
    }

    /** hr_log.csv (hora LOCAL "yyyy-MM-ddTHH:mm:ss") entre from y to, ordenado y sin duplicados por segundo. */
    private fun readCsv(file: File, from: Long, to: Long): List<ActivityDetector.Reading> {
        if (!file.exists()) return emptyList()
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
        // Filtro rápido por fecha (texto) antes de convertir la hora: días locales que tocan el intervalo
        val day = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        val days = HashSet<String>()
        var d = from - 86_400_000L
        while (d <= to + 86_400_000L) { days.add(day.format(java.util.Date(d))); d += 3_600_000L }
        val out = ArrayList<ActivityDetector.Reading>()
        file.forEachLine { line ->
            if (line.length < 21 || !days.contains(line.substring(0, 10))) return@forEachLine
            val c = line.indexOf(',')
            if (c < 0) return@forEachLine
            val t = try { sdf.parse(line.substring(0, c))?.time } catch (e: Exception) { null } ?: return@forEachLine
            if (t < from || t > to) return@forEachLine
            val c2 = line.indexOf(',', c + 1).let { if (it < 0) line.length else it }
            val bpm = line.substring(c + 1, c2).toIntOrNull() ?: return@forEachLine
            if (bpm in 1..250) out.add(ActivityDetector.Reading(t, bpm))
        }
        return out.sortedBy { it.timeMillis }.distinctBy { it.timeMillis / 1000 }
    }

    // ---------- HTTP por la WiFi del dispositivo (sin internet: Android mandaría lo demás por datos) ----------

    @Suppress("DEPRECATION")
    private fun wifiNetwork(ctx: Context): Network? {
        val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return null
        return cm.allNetworks.firstOrNull { n ->
            cm.getNetworkCapabilities(n)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true
        }
    }

    private fun open(net: Network, path: String, timeoutMs: Int): HttpURLConnection {
        val c = net.openConnection(URL(BASE + path)) as HttpURLConnection
        c.connectTimeout = timeoutMs
        c.readTimeout = timeoutMs
        return c
    }

    private fun getJson(net: Network, path: String): Any? = try {
        val c = open(net, path, 4000)
        try {
            if (c.responseCode != 200) null
            else {
                val text = c.inputStream.bufferedReader().readText().trim()
                if (text.startsWith("[")) JSONArray(text) else JSONObject(text)
            }
        } finally { c.disconnect() }
    } catch (e: Exception) { null }

    private fun post(net: Network, path: String, csv: String): Boolean = try {
        val body = csv.toByteArray(Charsets.UTF_8)
        val c = open(net, path, 60_000)
        try {
            c.requestMethod = "POST"
            c.doOutput = true
            c.setRequestProperty("Content-Type", "text/csv")
            c.setFixedLengthStreamingMode(body.size)
            c.outputStream.use { it.write(body) }
            if (c.responseCode != 200) false
            else JSONObject(c.inputStream.bufferedReader().readText()).optBoolean("ok", false)
        } finally { c.disconnect() }
    } catch (e: Exception) { false }

    private fun notify(ctx: Context, title: String, text: String) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel(CHANNEL_ID, "PulseGPS", NotificationManager.IMPORTANCE_DEFAULT))
        }
        val n = NotificationCompat.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.stat_sys_upload_done)
            .setContentTitle(title)
            .setContentText(text.lineSequence().first())
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
            .build()
        try { nm.notify(4242, n) } catch (e: SecurityException) { }
    }
}

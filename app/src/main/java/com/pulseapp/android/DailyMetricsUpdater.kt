package com.pulseapp.android

import com.pulseapp.android.data.AppDatabase
import com.pulseapp.android.data.DailyMetrics
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.sqrt

class DailyMetricsUpdater {

    private data class Reading(val timeMillis: Long, val bpm: Int, val rr: List<Double>)

    companion object {
        private const val REST_THRESHOLD_MULTIPLIER = 1.25
        private const val REST_GRACE_MINUTES = 20
        private const val REST_MIN_DURATION_MINUTES = 90
        private const val DISCONNECT_GAP_MINUTES = 3
        /** 22/11: último día cerrado de sueño a sueño (ver updateYesterdayIfNeeded) */
        private const val CLOSED_FILE = "cycle_closed_day.txt"
        const val RECALC_FLAG = "night_recalc_v32"   // v32 (28/12): huecos de movimiento de la noche rellenados si el pulso es de dormido; v31 (9/12): cobertura de latidos sin contar cortes de conexión; v30 (1/12): ONSET_RUN 7; v29 (29/11): inicio/fin de la noche con despertares cortos en medio; v28 (26/11): inicio con vueltas en la cama de hasta 30 pasos; v27 (24/11): reparto de fases corregido con tu historial de WHOOP (StagePrior); v26 (24/11): VFC y respiración con latidos perdidos (historial de la pulsera); v25 (22/11): esfuerzo, FC media y calorías del día de sueño a sueño (DayCycle); v24 (21/11): suelo del giroscopio de cada pulsera; v23 (20/11): inicio de la noche con giros en la cama; v22 (19/11): modelo de fases con 30 noches y contexto ±7 min; v21 (18/11): VO₂ máx con K 16,45; v20 (12/11): inicio con tramo quieto de 9 min; v19 (11/11): los paseos no suman carga aparte de su pulso al esfuerzo del día; v18 (11/11): esfuerzo del día sin el pulso casi en reposo fuera de las actividades; v17 (10/11): fin de la noche sin cortar al dormitar con el pulso alto ni con un despertar de 3 min; v16 (9/11 tarde): temperatura de la piel de cada noche; v15 (9/11): fin de la noche antes del rato despierto tumbado e inquieto; v14 (7/11): inicio/fin de la noche despierto en la cama; v13 (5/11): fases con segunda pasada sobre la noche recortada; v12 (4/11): VFC sin los tramos de pulso alto; v11 (3/11): fin de la noche con 40 pasos y pesas con su carga; v10 (2/11): esfuerzo con la FCR de referencia; v9 (1/11): VFC por profundo + ligero; v8 (1/11): fin de la noche sin el rato remoloneando; v7 (30/10): esfuerzo sin el pulso bajo dormido; v6 (27/10): esfuerzo del día sin la base fuera de las actividades; v5 (26/10): modelo de fases con 11 noches (v4: VFC mezcla, esfuerzo v4, cambio de hora)
    }

    private val dayFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private val timestampFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)

    suspend fun updateYesterdayIfNeeded(
        db: AppDatabase, csvFile: File, ageYears: Int, weightKg: Float, sex: String
    ) {
        runCatching { StagePrior.refresh(db, csvFile.parentFile) }
        recalcPastNightsOnce(db, csvFile, ageYears, weightKg, sex)
        val yesterdayCal = Calendar.getInstance()
        yesterdayCal.add(Calendar.DAY_OF_YEAR, -1)
        val yesterdayKey = dayFormat.format(yesterdayCal.time)
        // 22/11: el día va de sueño a sueño (DayCycle). Ayer se cierra cuando ya ha empezado el día de hoy (has dormido la noche que
        // acaba hoy) o, si no hay noche, a las 15:00. Se guarda una vez cerrado (aunque ya hubiera una fila guardada antes de tiempo).
        val marker = File(csvFile.parentFile, CLOSED_FILE)
        if (runCatching { marker.readText().trim() }.getOrNull() == yesterdayKey) return
        val importUntil = Formulas.whoopImportUntil()
        if (importUntil.isNotEmpty() && yesterdayKey <= importUntil) { runCatching { marker.writeText(yesterdayKey) }; return }
        if (!csvFile.exists()) return
        val all = parseCsv(csvFile)
        val todayKey = dayFormat.format(Date())
        val night = detectNight(all, csvFile, todayKey)
        val opens = night?.let { DayCycle.opensDay(it.asleep, it.window.second, java.time.LocalDate.parse(todayKey)) } ?: false
        val today15 = Calendar.getInstance().apply { set(Calendar.HOUR_OF_DAY, 15); set(Calendar.MINUTE, 0) }.timeInMillis
        if (!opens && System.currentTimeMillis() < today15) return
        computeDay(db, all, csvFile, yesterdayKey, ageYears, weightKg, sex)?.let { db.dailyMetricsDao().save(it) }
        runCatching { marker.writeText(yesterdayKey) }
    }

    private class Night(val sleep: SleepDetector.SleepWindow, val staged: SleepStager.Result?, val window: Pair<Long, Long>, val asleep: Int?)

    /** La noche que termina el día [key] (de las 18:00 de la víspera a las 15:00 de ese día). */
    private fun detectNight(allReadings: List<Reading>, csvFile: File, key: String): Night? {
        val d0 = Calendar.getInstance().apply {
            time = dayFormat.parse(key)!!
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val nightReadings = allReadings.filter { it.timeMillis in (d0 - 6 * 3_600_000L)..(d0 + 15 * 3_600_000L) }
        val sleep = SleepDetector.detect(nightReadings.map { it.timeMillis to it.bpm }) ?: return null
        val staged = SleepStager.stageNight(csvFile, File(csvFile.parentFile, MotionTracker.FILE_NAME), sleep.startMillis, sleep.endMillis)
        val window = staged?.let { it.startMillis to it.endMillis - 1 } ?: (sleep.startMillis to sleep.endMillis)
        return Night(sleep, staged, window, staged?.asleepMinutes ?: sleep.asleepMinutes)
    }

    /**
     * Una sola vez tras actualizar (23/10, VFC nueva y recuperación nueva): rehace con las fórmulas de ahora todos los días
     * guardados que tengan pulso en hr_log.csv (desde el 14/10), para que tu línea base de VFC esté en la misma escala que
     * las noches nuevas. Los días sin pulso se dejan como estaban.
     */
    suspend fun recalcPastNightsOnce(db: AppDatabase, csvFile: File, ageYears: Int, weightKg: Float, sex: String) {
        val flag = File(csvFile.parentFile, RECALC_FLAG)
        if (flag.exists() || !csvFile.exists()) return
        val all = parseCsv(csvFile)
        val today = dayFormat.format(Date())
        val importUntil = Formulas.whoopImportUntil()
        val before = StagePrior.refresh(db, csvFile.parentFile)
        val rows = db.dailyMetricsDao().getLastDays(60)
        suspend fun pass() {
            for (row in rows) {
                if (row.date >= today) continue
                if (importUntil.isNotEmpty() && row.date <= importUntil) continue   // los días importados se quedan con lo de WHOOP
                val fresh = computeDay(db, all, csvFile, row.date, ageYears, weightKg, sex) ?: continue
                db.dailyMetricsDao().save(fresh)
            }
        }
        pass()
        // 24/11: la 1.ª pasada guarda lo que da el modelo de fases en cada noche (stage_raw.csv); si con eso cambia la corrección personal
        // de las fases (StagePrior), se rehacen otra vez con ella
        val after = StagePrior.refresh(db, csvFile.parentFile)
        if (after != null && (before == null || (0 until 3).any { kotlin.math.abs(after[it] - before[it]) > 0.01 })) pass()
        runCatching { flag.writeText("1") }
    }

    /**
     * 5/11: rehace UN día ya guardado (p. ej. al registrar las series de un entreno de ese día). Los días importados de WHOOP
     * y hoy no se tocan (hoy se calcula en directo).
     */
    suspend fun recalcDay(db: AppDatabase, csvFile: File, date: String, ageYears: Int, weightKg: Float, sex: String) {
        if (date >= dayFormat.format(Date())) return
        val importUntil = Formulas.whoopImportUntil()
        if (importUntil.isNotEmpty() && date <= importUntil) return
        if (db.dailyMetricsDao().getByDate(date) == null || !csvFile.exists()) return
        computeDay(db, parseCsv(csvFile), csvFile, date, ageYears, weightKg, sex)?.let { db.dailyMetricsDao().save(it) }
    }

    private suspend fun computeDay(
        db: AppDatabase, allReadings: List<Reading>, csvFile: File, yesterdayKey: String, ageYears: Int, weightKg: Float, sex: String
    ): DailyMetrics? {
        val yesterdayCal = Calendar.getInstance().apply { time = dayFormat.parse(yesterdayKey)!! }
        val d0 = yesterdayCal.timeInMillis
        val d1 = (yesterdayCal.clone() as Calendar).apply { add(Calendar.DAY_OF_YEAR, 1) }.timeInMillis
        val dayReadings = allReadings.filter { it.timeMillis in d0 until d1 }
        if (dayReadings.isEmpty()) return null

        val hrMax = Formulas.hrMax(ageYears)

        // La noche que TERMINÓ ese día (se duerme la víspera y se despierta ese día): de las 18:00 de la víspera
        // a las 14:00. Antes se buscaba solo dentro del día natural y la noche quedaba partida en dos.
        val dayStart = Calendar.getInstance().apply {
            time = yesterdayCal.time
            set(Calendar.HOUR_OF_DAY, 0); set(Calendar.MINUTE, 0); set(Calendar.SECOND, 0); set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        val nightReadings = allReadings.filter { it.timeMillis in (dayStart - 6 * 3_600_000L)..(dayStart + 15 * 3_600_000L) }
        val sleep = SleepDetector.detect(nightReadings.map { it.timeMillis to it.bpm })
        // Con movimiento grabado esa noche, el tiempo despierto sale de SleepStager (más fiable que el pulso solo)
        // y la ventana se recorta a cuando estabas dormido (17/10)
        val staged = sleep?.let {
            SleepStager.stageNight(csvFile, File(csvFile.parentFile, MotionTracker.FILE_NAME), it.startMillis, it.endMillis)
        }
        staged?.let { SleepStagesStore.save(csvFile.parentFile, yesterdayKey, it) }   // para la gráfica de fases de días pasados
        StagePrior.record(csvFile.parentFile, yesterdayKey, staged?.rawFrac)   // 24/11: reparto del modelo sin corregir (StagePrior)
        val window = staged?.let { it.startMillis to it.endMillis - 1 } ?: sleep?.let { it.startMillis to it.endMillis }
        window?.let { SkinTemp.ensure(csvFile.parentFile, yesterdayKey, it.first, it.second) }   // 9/11: temperatura de la piel de esa noche
        val sleepWindowReadings = if (window != null) {
            nightReadings.filter { it.timeMillis in window.first..window.second }
        } else emptyList()

        val restingHr = if (sleepWindowReadings.isNotEmpty()) findRestingHr(sleepWindowReadings) else null
        // VFC: con fases, la de los tramos de sueño profundo (como WHOOP); ver NightMetrics
        val avgHrv = if (sleepWindowReadings.isNotEmpty()) {
            NightMetrics.hrv(sleepWindowReadings.map { it.timeMillis to it.rr }, staged, sleepWindowReadings.map { it.bpm })
        } else null
        val vo2Max = restingHr?.let { Formulas.vo2Max(hrMax, it) }
        // 22/11: el día va de sueño a sueño (DayCycle): desde que te dormiste esa noche hasta que te dormiste la siguiente
        // (sin noche, de 00:00 a 00:00). El esfuerzo, la FC media y las calorías salen de ese tramo, como el ciclo de WHOOP.
        val cycleStart = window?.first ?: d0
        val nextKey = dayFormat.format(Date(d1 + 12 * 3_600_000L))
        // 23/11 (igual que iOS): si el día siguiente ya está guardado (pasado), su noche sale de lo guardado (mismo cálculo, sin repetir
        // la búsqueda en cada día del recálculo); hoy no está guardado → se busca.
        val nextLd = java.time.LocalDate.parse(nextKey)
        val stored = if (nextKey < dayFormat.format(Date())) db.dailyMetricsDao().getByDate(nextKey) else null
        val nextStart: Long? = if (stored != null) {
            val ns = stored.sleepStartMinuteOfDay; val ne = stored.sleepEndMinuteOfDay
            if (ns != null && ne != null) {
                val endMs = d1 + ne * 60_000L
                if (DayCycle.opensDay(stored.sleepMinutes, endMs, nextLd)) DayCycle.startMillis(nextLd, ns, ne) else null
            } else null
        } else detectNight(allReadings, csvFile, nextKey)
            ?.takeIf { DayCycle.opensDay(it.asleep, it.window.second, nextLd) }?.window?.first
        val cycleEnd = maxOf(cycleStart + 3_600_000L, nextStart ?: d1)
        val cycleReadings = allReadings.filter { it.timeMillis in cycleStart until cycleEnd }.ifEmpty { dayReadings }
        // Día con fuerza/funcional: + carga muscular, como WHOOP (22/10)
        val allSessionsForDay = db.activitySessionDao().getAll()
        val daySessions = allSessionsForDay.filter { it.startMillis in cycleStart until cycleEnd }
        // 2/11: FCR de referencia; 11/11: fuera de las actividades el pulso casi en reposo no suma (DAY_STRAIN_FLOOR)
        val strainHr = Formulas.strainOf(cycleReadings.map { it.timeMillis to it.bpm }, Formulas.zoneRestingHr(), hrMax, sex != "F", sleepWindow = window,
            activities = allSessionsForDay.filter { it.type != Formulas.NAP_TYPE }.map { it.startMillis to it.endMillis })
        val strengthMin = daySessions.sumOf { Formulas.dayMuscleMinutes(it.type, it.startMillis, it.endMillis) }
        // 27/10: la base por minuto solo en las actividades (el pulso del día va sin ella)
        val activityMin = daySessions.sumOf { Formulas.activityLoadMinutes(it.type, (it.endMillis - it.startMillis) / 60000.0) }
        val strain = Formulas.addStrength(strainHr, strengthMin, activityMin)
        val sleepMinutes = staged?.asleepMinutes ?: sleep?.asleepMinutes

        var sleepStartMinute: Int? = null
        var sleepEndMinute: Int? = null
        val sleepEfficiency: Int? = staged?.efficiencyPct ?: sleep?.efficiencyPct
        if (window != null) {
            val startCal = Calendar.getInstance().apply { timeInMillis = window.first }
            val endCal = Calendar.getInstance().apply { timeInMillis = window.second }
            sleepStartMinute = startCal.get(Calendar.HOUR_OF_DAY) * 60 + startCal.get(Calendar.MINUTE)
            sleepEndMinute = endCal.get(Calendar.HOUR_OF_DAY) * 60 + endCal.get(Calendar.MINUTE)
        }
        val respiratoryRate = if (sleepWindowReadings.isNotEmpty()) {
            RespiratoryRateCalculator().estimate(sleepWindowReadings.map { it.timeMillis to it.rr })
        } else null

        val avgHr = cycleReadings.map { it.bpm }.average()
        val durationMinutes = cycleReadings.size / 60.0
        val calories = estimateCalories(avgHr, durationMinutes, ageYears, weightKg, sex)

        return DailyMetrics(
                date = yesterdayKey,
                restingHr = restingHr,
                avgHrv = avgHrv,
                sleepMinutes = sleepMinutes,
                strain = strain,
                vo2Max = vo2Max,
                caloriesKcal = calories,
                sleepStartMinuteOfDay = sleepStartMinute,
                sleepEndMinuteOfDay = sleepEndMinute,
                sleepEfficiencyPct = sleepEfficiency,
                respiratoryRate = respiratoryRate,
                lightMinutes = staged?.lightMinutes,
                deepMinutes = staged?.deepMinutes,
                remMinutes = staged?.remMinutes,
                awakeMinutes = staged?.awakeMinutes ?: sleep?.awakeMinutes,
                wakeEpisodes = staged?.awakenings,
                latencyMinutes = if (staged != null && sleep != null) ((staged.startMillis - sleep.startMillis) / 60_000L).toInt().coerceAtLeast(0) else null
            )
    }

    private fun estimateCalories(avgHr: Double, durationMinutes: Double, age: Int, weightKg: Float, sex: String): Double {
        if (durationMinutes <= 0) return 0.0
        val kcalPerMinute = if (sex == "M") {
            (-55.0969 + (0.6309 * avgHr) + (0.1988 * weightKg) + (0.2017 * age)) / 4.184
        } else {
            (-20.4022 + (0.4472 * avgHr) - (0.1263 * weightKg) + (0.074 * age)) / 4.184
        }
        return kcalPerMinute.coerceAtLeast(0.0) * durationMinutes
    }

    /** FC en reposo = media del 10% de lecturas más bajas del día. */
    private fun findRestingHr(readings: List<Reading>): Int? {
        if (readings.isEmpty()) return null
        val sortedBpm = readings.map { it.bpm }.sorted()
        val mid = sortedBpm.size / 2
        return if (sortedBpm.size % 2 == 0) {
            (sortedBpm[mid - 1] + sortedBpm[mid]) / 2
        } else {
            sortedBpm[mid]
        }
    }

    /** Igual que en MetricsCalculator: agrupa por minuto y tolera picos breves de FC. */
    private fun isNightHour(timeMillis: Long): Boolean {
        val cal = Calendar.getInstance().apply { timeInMillis = timeMillis }
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        return hour >= 20 || hour < 10
    }

    private fun findLongestRestWindowMinutes(readings: List<Reading>): Int? {
        val nightReadings = readings.filter { isNightHour(it.timeMillis) }
        if (nightReadings.size < 2) return null

        val buckets = LinkedHashMap<Long, MutableList<Int>>()
        for (r in nightReadings) {
            val minuteKey = r.timeMillis / 60000
            buckets.getOrPut(minuteKey) { mutableListOf() }.add(r.bpm)
        }
        val series = buckets.entries.sortedBy { it.key }
            .map { (key, values) -> key to (values.sum().toDouble() / values.size) }

        val sortedBpm = nightReadings.map { it.bpm }.sorted()
        val tenPercentCount = (sortedBpm.size * 0.10).toInt().coerceAtLeast(1)
        val restingHr = sortedBpm.take(tenPercentCount).average()
        val threshold = restingHr * REST_THRESHOLD_MULTIPLIER

        var bestDurationMin = 0L
        var currentStart: Long? = null
        var aboveSince: Long? = null
        var prevKey: Long? = null

        for ((key, avg) in series) {
            val gapMinutes = prevKey?.let { key - it } ?: 0
            if (prevKey != null && gapMinutes > DISCONNECT_GAP_MINUTES) {
                if (currentStart != null && prevKey != null) {
                    val d = prevKey - currentStart!!
                    if (d >= REST_MIN_DURATION_MINUTES) bestDurationMin = d
                }
                currentStart = key
                aboveSince = null
            } else {
                if (avg <= threshold) {
                    aboveSince = null
                    if (currentStart == null) currentStart = key
                } else if (currentStart != null) {
                    if (aboveSince == null) {
                        aboveSince = key
                    } else if (key - aboveSince!! > REST_GRACE_MINUTES) {
                        val d = aboveSince!! - currentStart!!
                        if (d >= REST_MIN_DURATION_MINUTES) bestDurationMin = d
                        currentStart = null
                        aboveSince = null
                    }
                }
            }
            prevKey = key
        }
        if (currentStart != null && prevKey != null) {
            val d = prevKey - currentStart!!
            if (d >= REST_MIN_DURATION_MINUTES) bestDurationMin = d
        }

        if (bestDurationMin < REST_MIN_DURATION_MINUTES) return null
        return bestDurationMin.toInt()
    }
/** Igual que findLongestRestWindowMinutes, pero devuelve las lecturas de esa ventana en vez de solo la duración. */
    private fun findLongestRestWindowReadings(readings: List<Reading>): List<Reading> {
        val nightReadings = readings.filter { isNightHour(it.timeMillis) }
        if (nightReadings.size < 2) return emptyList()

        val buckets = LinkedHashMap<Long, MutableList<Int>>()
        for (r in nightReadings) {
            val minuteKey = r.timeMillis / 60000
            buckets.getOrPut(minuteKey) { mutableListOf() }.add(r.bpm)
        }
        val series = buckets.entries.sortedBy { it.key }
            .map { (key, values) -> key to (values.sum().toDouble() / values.size) }

        val sortedBpm = nightReadings.map { it.bpm }.sorted()
        val tenPercentCount = (sortedBpm.size * 0.10).toInt().coerceAtLeast(1)
        val restingHr = sortedBpm.take(tenPercentCount).average()
        val threshold = restingHr * REST_THRESHOLD_MULTIPLIER

        var bestDurationMin = 0L
        var bestStartKey: Long? = null
        var bestEndKey: Long? = null
        var currentStart: Long? = null
        var aboveSince: Long? = null
        var prevKey: Long? = null

        for ((key, avg) in series) {
            val gapMinutes = prevKey?.let { key - it } ?: 0
            if (prevKey != null && gapMinutes > DISCONNECT_GAP_MINUTES) {
                if (currentStart != null && prevKey != null) {
                    val d = prevKey - currentStart!!
                    if (d >= REST_MIN_DURATION_MINUTES) { bestDurationMin = d; bestStartKey = currentStart; bestEndKey = prevKey }
                }
                currentStart = key
                aboveSince = null
            } else {
                if (avg <= threshold) {
                    aboveSince = null
                    if (currentStart == null) currentStart = key
                } else if (currentStart != null) {
                    if (aboveSince == null) {
                        aboveSince = key
                    } else if (key - aboveSince!! > REST_GRACE_MINUTES) {
                        val d = aboveSince!! - currentStart!!
                        if (d >= REST_MIN_DURATION_MINUTES) { bestDurationMin = d; bestStartKey = currentStart; bestEndKey = aboveSince }
                        currentStart = null
                        aboveSince = null
                    }
                }
            }
            prevKey = key
        }
       if (currentStart != null && prevKey != null) {
            val d = prevKey - currentStart!!
            if (d >= REST_MIN_DURATION_MINUTES) { bestDurationMin = d; bestStartKey = currentStart; bestEndKey = prevKey }
        }

        if (bestDurationMin < REST_MIN_DURATION_MINUTES || bestStartKey == null || bestEndKey == null) return emptyList()
        val startMillis = bestStartKey * 60000
        val endMillis = bestEndKey * 60000
        return readings.filter { it.timeMillis in startMillis..endMillis }
    }
    private fun filterRRArtifacts(rr: List<Double>): List<Double> {
        if (rr.size < 2) return rr
        val filtered = mutableListOf(rr[0])
        for (i in 1 until rr.size) {
            val prev = filtered.last()
            val diffPct = kotlin.math.abs(rr[i] - prev) / prev
            if (diffPct <= 0.20) filtered.add(rr[i])
        }
        return filtered
    }

    private fun computeRMSSD(rrRaw: List<Double>): Double? {
        val rr = filterRRArtifacts(rrRaw)
        if (rr.size < 2) return null
        var sumSq = 0.0
        for (i in 1 until rr.size) { val d = rr[i] - rr[i - 1]; sumSq += d * d }
        return sqrt(sumSq / (rr.size - 1))
    }

    private fun parseCsv(file: File): List<Reading> {
        if (!file.exists()) return emptyList()
        val result = mutableListOf<Reading>()
        file.forEachLine { line ->
            if (line.startsWith("timestamp") || line.isBlank()) return@forEachLine
            val parts = splitCsvLine(line)
            if (parts.size < 2) return@forEachLine
            try {
                val time = HrTime.parse(parts[0]) ?: return@forEachLine
                val bpm = parts[1].toIntOrNull() ?: return@forEachLine
                if (bpm <= 0 || bpm > 250) return@forEachLine
                val rr = if (parts.size > 2) parts[2].split("|").mapNotNull { it.replace(',', '.').toDoubleOrNull() }.filter { it in 300.0..2000.0 } else emptyList()
                result.add(Reading(time, bpm, rr))
            } catch (e: Exception) { }
        }
        // Ordenado y sin duplicados: el historial de la pulsera puede llegar después de lecturas en directo
        return result.sortedBy { it.timeMillis }.distinctBy { it.timeMillis / 1000 }
    }

    private fun splitCsvLine(line: String): List<String> {
        val result = mutableListOf<String>()
        val current = StringBuilder()
        var inQuotes = false
        for (c in line) {
            when {
                c == '"' -> inQuotes = !inQuotes
                c == ',' && !inQuotes -> { result.add(current.toString()); current.setLength(0) }
                else -> current.append(c)
            }
        }
        result.add(current.toString())
        return result
    }
}

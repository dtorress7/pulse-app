package com.pulseapp.android

import android.content.Context
import com.pulseapp.android.data.ActivitySession
import com.pulseapp.android.data.AppDatabase
import com.pulseapp.android.data.DailyMetrics
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.BitSet
import java.util.Calendar
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Todo lo que enseña Inicio con el aspecto de WHOOP (17/10), para HOY (en directo) o para un día pasado
 * (con lo guardado en daily_metrics). Las fórmulas son las mismas de siempre (Formulas, SleepPlanner,
 * BaselineProvider): aquí solo se reúnen y se comparan con tu media de los 30 días anteriores.
 */
data class DayRecord(
    val date: LocalDate,
    val hrv: Double?, val rhr: Int?, val resp: Double?,
    val sleepMinutes: Int?, val efficiency: Int?,
    val sleepStartMinute: Int?, val sleepEndMinute: Int?,
    val strain: Double?, val recovery: Int?, val sleepScore: Int?,
    /** Lo que necesitas dormir la noche que empieza ese día. */
    val needTonight: Int?,
    /** Deuda de sueño tras la noche que termina ese día. */
    val debt: Int?,
    val consistency: Int?, val steps: Int?, val kcal: Double?, val vo2: Double?,
    // Sueño de esa noche (pantalla Sueño): fases (si hubo movimiento), despertares, latencia, tiempo en cama
    val light: Int? = null, val deep: Int? = null, val rem: Int? = null, val awake: Int? = null,
    val wakeEpisodes: Int? = null, val latency: Int? = null, val inBed: Int? = null,
    /** Lo que necesitabas la noche que termina ese día y de dónde sale (base + esfuerzo de la víspera + deuda). */
    val needLastNight: Int? = null, val needBase: Int? = null, val needStrainAdj: Int? = null, val needDebtAdj: Int? = null,
    // Esfuerzo de ese día (pantalla Esfuerzo)
    val strengthMinutes: Int = 0, val zones: ZoneDay? = null
) {
    /** Sueño reparador = profundo + REM. */
    val restorative: Int? get() = if (deep != null && rem != null) deep + rem else null
    val hoursVsNeedPct: Int? get() = sleepMinutes?.let { s -> needLastNight?.let { n -> (s * 100 / n.coerceAtLeast(1)).coerceAtMost(100) } }
}

enum class Trend { UP, DOWN, SAME }

/** Fila de "Mi panel de control": [good] true = verde, false = naranja, null = gris (neutro). */
data class PanelRow(
    val key: String, val label: String, val iconRes: Int,
    val value: String, val average: String?, val trend: Trend?, val good: Boolean?
)

/** Señal del Monitor de salud con su rango habitual. [ok] null = aún sin rango (menos de 3 noches). */
data class VitalStatus(
    val key: String, val label: String, val iconRes: Int, val value: Double?, val unit: String, val decimals: Int,
    val lo: Double?, val hi: Double?, val goodWhenHigh: Boolean, val ok: Boolean?
)

data class WeekPoint(val date: LocalDate, val strain: Double?, val recovery: Int?)

data class HomeData(
    val date: LocalDate,
    val isToday: Boolean,
    val summary: DailySummary?,
    val day: DayRecord,
    val vitals: List<VitalStatus>,
    val healthOk: Int,
    val healthTotal: Int,
    val stressScore: Float?,
    val stressLevel: String,
    val stressMinute: Int?,
    val stressSeries: List<StressPoint>,
    val stressFrom: Long,
    val stressTo: Long,
    val sleepFromMillis: Long?,
    val sleepToMillis: Long?,
    val sessions: List<ActivitySession>,
    /** Minutos dormido de cada siesta del día (id → min), para la píldora de "Actividades" (2/11). */
    val napAsleep: Map<Long, Int> = emptyMap(),
    val bedtime: String?,
    val wakeMinute: Int,
    val panel: List<PanelRow>,
    val week: List<WeekPoint>,
    val streak: Int,
    val insight: String,
    val baselineReady: Boolean,
    val profileMissing: Boolean,
    /** Todos los días con datos (hasta 40 antes + el elegido), de más antiguo a más reciente. */
    val records: List<DayRecord> = emptyList(),
    /** Estrés durante la noche que termina ese día. */
    val sleepStressSeries: List<StressPoint> = emptyList(),
    /** Fases minuto a minuto de esa noche (solo hoy, si hubo movimiento). */
    /** 9/11: plan de esta noche como el planificador de sueño de WHOOP. */
    val alarmPlan: SleepAlarm.Plan? = null,
    val stages: SleepStager.Result? = null,
    /** 11/11: "Sueño detectado" sin procesar (anillos en "--" como WHOOP, ver SleepPending). */
    val sleepPending: Boolean = false
)

object PanelKeys {
    const val HRV = "hrv"; const val RHR = "rhr"; const val STEPS = "steps"; const val Z13 = "z13"; const val Z45 = "z45"
    const val STRENGTH = "strength"; const val VO2 = "vo2"; const val KCAL = "kcal"; const val STRESS = "stress_card"
    const val STRAIN_RECOVERY = "strain_recovery_card"; const val REGULARITY = "regularity"; const val NEED = "need"
    const val STRAIN = "strain"; const val EFFICIENCY = "efficiency"; const val SLEEP_SCORE = "sleep_score"; const val DEBT = "debt"

    /** Orden y nombres tal como salen en WHOOP. */
    val ALL = listOf(
        HRV to "Variabilidad de la frecuencia cardíaca", RHR to "Frecuencia cardíaca en reposo", STEPS to "Pasos",
        Z13 to "Zonas de FC 1-3 (semanal)", Z45 to "Zonas de FC 4-5 (semanal)", STRENGTH to "Tiempo de actividad de fuerza",
        VO2 to "VO₂ máx", KCAL to "Calorías", STRESS to "Monitor de estrés", STRAIN_RECOVERY to "Esfuerzo y recuperación",
        REGULARITY to "Regularidad del sueño", NEED to "Sueño necesario", STRAIN to "Esfuerzo del día",
        EFFICIENCY to "Eficiencia del sueño", SLEEP_SCORE to "Calificación del sueño", DEBT to "Deuda de sueño"
    )

    private const val PREFS = "pulseapp_home"
    fun hidden(ctx: Context): Set<String> =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getStringSet("panel_hidden", emptySet()) ?: emptySet()
    fun setHidden(ctx: Context, keys: Set<String>) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putStringSet("panel_hidden", keys).apply()
}

class HomeDataLoader(private val ctx: Context) {

    private val zone: ZoneId = ZoneId.systemDefault()
    private val iso = DateTimeFormatter.ISO_LOCAL_DATE

    suspend fun load(dayOffset: Int): HomeData {
        val db = AppDatabase.getInstance(ctx)
        val profile = db.userProfileDao().getOnce()
        val age = profile?.ageYears() ?: 30
        val male = profile?.sex != "F"
        // Para las zonas (reserva de FC) y las calorías de las actividades: FC en reposo de tus noches y metabolismo basal
        profile?.let {
            Formulas.setBmr(ctx, CalorieCalculator().basalMetabolicRate(it.ageYears(), it.weightKg, it.heightCm, it.sex))
            Formulas.setBodyKg(ctx, it.weightKg.toDouble())
        }
        BaselineProvider().compute(db)?.avgRestingHr?.let { Formulas.setZoneRestingHr(ctx, Math.round(it).toInt()) }
        val hrMax = Formulas.hrMax(age)
        val dir = ctx.getExternalFilesDir(null)
        val hrFile = File(dir, "hr_log.csv")
        val motionFile = File(dir, MotionTracker.FILE_NAME)

        // 22/11: el día va de sueño a sueño, como WHOOP (DayCycle): pasadas las 00:00 sin haber dormido sigues en el día anterior.
        val today = LocalDate.now(zone)   // día del reloj (cachés por día natural)
        val now = System.currentTimeMillis()
        val wantToday = dayOffset >= 0

        // Tras actualizar (23/10): rehace una vez las noches guardadas con la VFC y la recuperación nuevas
        if (wantToday) withContext(Dispatchers.IO) {
            DailyMetricsUpdater().recalcPastNightsOnce(db, hrFile, age, profile?.weightKg ?: 75f, profile?.sex ?: "M")
        }
        if (wantToday) AutoActivityScanner.scan(ctx, hrFile)
        val allSessions = db.activitySessionDao().getAll()
        // 11/11: las actividades se pasan al esfuerzo del día (fuera de ellas el pulso casi en reposo no suma)
        val actWindows = allSessions.filter { it.type != Formulas.NAP_TYPE }.map { it.startMillis to it.endMillis }
        var cycleToday = if (wantToday) today else DayCycle.today(zone)
        val summary = if (wantToday) withContext(Dispatchers.IO) {
            val calc = MetricsCalculator(ageYears = age, male = male)
            val s0 = calc.analyze(hrFile, activities = actWindows)
            if (DayCycle.opensDay(s0.sleepMinutes, s0.sleepEndMillis, today, zone)) s0
            else { cycleToday = today.minusDays(1); calc.analyze(hrFile, activities = actWindows, date = cycleToday) }
        } else null
        if (wantToday) {
            DayCycle.setToday(cycleToday)
            // El día anterior se guarda cuando ya ha empezado el nuevo (antes se guardaba a las 00:00)
            if (cycleToday == today) withContext(Dispatchers.IO) {
                DailyMetricsUpdater().updateYesterdayIfNeeded(db, hrFile, age, profile?.weightKg ?: 75f, profile?.sex ?: "M")
            }
        }
        val date = cycleToday.plusDays(dayOffset.toLong().coerceAtMost(0))
        val isToday = date == cycleToday
        // Días guardados (la fila D = noche que termina D + esfuerzo de D), de más antiguo a más reciente
        val stored = db.dailyMetricsDao().getLastDays(80).sortedBy { it.date }
        val byDate = stored.associateBy { it.date }
        // 20/12: temperatura de la piel de cada noche (diferencia con sus 30 anteriores) para el castigo de respiración + temperatura altas
        val skinAllCache = SkinTemp.loadAll(dir)
        fun skinDiffOf(from: Long?, to: Long?): Double? {
            val key = date.format(iso)
            val v = if (from != null && to != null) SkinTemp.todayValue(dir, key, from, to) else skinAllCache[key]
            return SkinTemp.deviation(skinAllCache, key, v)?.diff
        }
        // 22/11: inicio y fin de cada día = de que te duermes a que te vuelves a dormir (sin noche guardada, las 00:00)
        fun cycleStartOf(d: LocalDate): Long =
            if (d == cycleToday && summary?.cycleStartMillis != null) summary.cycleStartMillis
            else byDate[d.format(iso)]?.let { DayCycle.startMillis(d, it.sleepStartMinuteOfDay, it.sleepEndMinuteOfDay, zone) }
                ?: d.atStartOfDay(zone).toInstant().toEpochMilli()
        fun cycleEndOf(d: LocalDate): Long = if (d >= cycleToday) now else maxOf(cycleStartOf(d.plusDays(1)), cycleStartOf(d))
        val dayStart = cycleStartOf(date)
        val dayEnd = cycleEndOf(date)
        // 2/11: fases de las siestas recientes (una vez cada una; restan de la necesidad con su tiempo dormido)
        if (NapStages.dir == null) NapStages.dir = dir
        withContext(Dispatchers.IO) {
            val since = date.minusDays(2).atStartOfDay(zone).toInstant().toEpochMilli()
            allSessions.filter { it.type == Formulas.NAP_TYPE && it.startMillis >= since }.forEach { NapStages.get(it) }
        }
        val stepMinutes = withContext(Dispatchers.IO) { BandSteps.perMinute(BandSteps.read(dir), MotionTracker.readMinutes(motionFile)) }
        fun stepsOf(d: LocalDate): Int? = BandSteps.sumBetween(stepMinutes, cycleStartOf(d), cycleEndOf(d) + if (d >= cycleToday) 60_000L else 0L).takeIf { it > 0 }
        val zoneDays = withContext(Dispatchers.IO) { ZoneDayCache(ctx).load(hrFile, hrMax, today, 40) }
        val base = SleepPlanner.baselineForAge(profile?.ageYears())
        val calories = CalorieCalculator()
        val planner = SleepPlanner()
        val wake = SleepPlanner.wakeMinute(ctx)

        fun rowsBefore(d: LocalDate): List<DailyMetrics> = stored.filter { it.date < d.format(iso) }
        // Ritmo fuera de entrenos de WHOOP (de tus días importados), guardado para cuando ya no estén en la ventana de días
        val restKcal = Formulas.whoopRestKcalPerDay(stored, allSessions, zone)?.also { Formulas.setRestKcalPerDay(ctx, it) }
            ?: Formulas.restKcalPerDay(ctx)
        // 22/11: calorías del día de sueño a sueño (como el ciclo de WHOOP): ritmo de reposo × duración del ciclo + actividades
        fun kcalFor(d: LocalDate): Double? = profile?.let {
            val s = cycleStartOf(d)
            val e = cycleEndOf(d)
            val elapsedMinutes = (e - s) / 60_000.0
            val daySessions = allSessions.filter { x -> x.startMillis in s until e }
            val act = daySessions.sumOf { x -> x.caloriesKcal }
            // minutos de actividad (sin siestas) dentro de lo transcurrido del día: ahí ya cuentan las kcal de la actividad
            val limit = e
            val actMin = daySessions.filter { x -> x.type != Formulas.NAP_TYPE }
                .sumOf { x -> (minOf(x.endMillis, limit, e) - x.startMillis).coerceAtLeast(0L) / 60000.0 }
            calories.estimateDailyTotal(elapsedMinutes, act, it.ageYears(), it.weightKg, it.heightCm, it.sex, actMin, restKcal)
        }

        fun strengthOf(d: LocalDate): Int {
            val s = cycleStartOf(d)
            val e = cycleEndOf(d)
            return allSessions.filter { it.type.contains("fuerza", ignoreCase = true) && it.startMillis in s until e }
                .sumOf { ((it.endMillis - it.startMillis) / 60_000L).toInt() }
        }

        /** Día guardado → el mismo cálculo que hizo Inicio ese día (línea base, necesidad y regularidad de los días anteriores). */
        fun recordFromStored(d: LocalDate, row: DailyMetrics): DayRecord {
            val before = rowsBefore(d)
            val last7 = before.takeLast(7)
            val baseline = BaselineProvider().computeFrom(before.reversed())
            // Días importados de WHOOP (23/10): se muestran las notas oficiales de WHOOP; si no, las calcula PulseApp
            val prevStrain = byDate[d.minusDays(1).format(iso)]?.strain
            val debtBefore = SleepPlanner.debtFrom(before.takeLast(14), base)
            val napAdj = Formulas.napNeedMinutes(Formulas.napsForNight(allSessions, d.format(iso), zone))
            val needLastNight = row.whoopSleepNeed ?: (base + Formulas.sleepNeedFromStrain(prevStrain ?: 0.0) + debtBefore - napAdj)
            // Regularidad de esa noche: ella y las 3 anteriores (2/11: con las siestas de cada día)
            val nightRows = (last7 + row).filter { it.sleepStartMinuteOfDay != null && it.sleepEndMinuteOfDay != null }
            val consistency = row.whoopConsistency ?: Formulas.sleepConsistency(
                nightRows.map { r -> Formulas.standardNight(r.date, r.sleepStartMinuteOfDay!!, r.sleepEndMinuteOfDay!!) },
                nightRows.map { r -> Formulas.napMinutes(Formulas.napsForNight(allSessions, r.date, zone), zone) })
            val score = row.whoopSleepScore ?: row.sleepMinutes?.let {
                Formulas.sleepScore((it * 100 / needLastNight.coerceAtLeast(1)).coerceAtMost(100), row.sleepEfficiencyPct, consistency)
            }
            // 21/11: la calibración personal usa también la calificación del sueño de esa noche
            val recovery = row.whoopRecovery ?: if (row.avgHrv != null || row.restingHr != null)
                Formulas.recovery(row.avgHrv, row.restingHr, row.respiratoryRate, baseline, d.toString(), score, row.sleepMinutes,
                    skinAllCache.let { SkinTemp.deviation(it, d.toString(), it[d.toString()])?.diff }).total else null
            val debtAfter = SleepPlanner.nextDebt(debtBefore, base, prevStrain, row.sleepMinutes, row.date)
            val needTonight = base + Formulas.sleepNeedFromStrain(row.strain ?: 0.0) + debtAfter
            return DayRecord(
                d, row.avgHrv, row.restingHr, row.respiratoryRate, row.sleepMinutes, row.sleepEfficiencyPct,
                row.sleepStartMinuteOfDay, row.sleepEndMinuteOfDay, row.strain, recovery, score, needTonight, debtAfter,
                consistency, stepsOf(d), kcalFor(d), row.vo2Max,
                light = row.lightMinutes, deep = row.deepMinutes, rem = row.remMinutes, awake = row.awakeMinutes,
                wakeEpisodes = row.wakeEpisodes, latency = row.latencyMinutes,
                inBed = if (row.sleepStartMinuteOfDay != null && row.sleepEndMinuteOfDay != null)
                    ((row.sleepEndMinuteOfDay - row.sleepStartMinuteOfDay + 1440) % 1440) else null,
                needLastNight = needLastNight, needBase = base, needStrainAdj = Formulas.sleepNeedFromStrain(prevStrain ?: 0.0),
                needDebtAdj = debtBefore, strengthMinutes = strengthOf(d), zones = zoneDays[d]
            )
        }

        // ---------- Hoy en directo (mismas cuentas que el Inicio anterior) ----------
        var todayRecord: DayRecord? = null
        var bedtime: String? = null
        var alarmPlan: SleepAlarm.Plan? = null
        if (isToday && summary != null) {
            val baseline = BaselineProvider().compute(db)
            val lastPlan = planner.planForLastNight(db, summary)
            val lastNightNeed = lastPlan.totalNeedMinutes
            // Deuda tras la noche de hoy: la mitad de lo que faltó para la necesidad de esa noche
            val debtAfter = summary.sleepMinutes?.let { ((lastNightNeed - it) / 2.0).let { d -> Math.round(d).toInt().coerceAtLeast(0) } }
                ?: lastPlan.debtAdjustmentMinutes
            // Día con fuerza/funcional: WHOOP suma carga muscular al esfuerzo del día (22/10)
            val todaySessions = allSessions.filter { it.startMillis >= dayStart && it.startMillis < dayEnd }
            val strengthMin = todaySessions.sumOf { Formulas.dayMuscleMinutes(it.type, it.startMillis, it.endMillis) }
            val activityMin = todaySessions.sumOf { Formulas.activityLoadMinutes(it.type, (it.endMillis - it.startMillis) / 60000.0) }
            val dayStrain = summary.strain?.let { Formulas.addStrength(it, strengthMin, activityMin) }
            val plan = planner.computeTonightPlan(db, dayStrain, wake / 60, wake % 60, debtOverride = debtAfter)
            // 9/11: como el planificador de WHOOP: hora de acostarse = despertar − (meta + tiempo medio despierto)
            // Noches guardadas + la de hoy (para el Óptimo y la regularidad prevista de "Mejorar mi sueño")
            val planNights = stored.filter { it.date < date.format(iso) && it.sleepStartMinuteOfDay != null && it.sleepEndMinuteOfDay != null }
                .map { SleepAlarm.Night(it.date, it.sleepStartMinuteOfDay!!, it.sleepEndMinuteOfDay!!) }.toMutableList()
            summary.sleepStartMinuteOfDay?.let { a -> summary.sleepEndMinuteOfDay?.let { b -> planNights.add(SleepAlarm.Night(date.format(iso), a, b)) } }
            val planNaps = planNights.takeLast(3).map { Formulas.napMinutes(Formulas.napsForNight(allSessions, it.date, zone), zone) }
            val ap = SleepAlarm.plan(ctx, stored.filter { it.date < date.format(iso) }.map { it.awakeMinutes }, plan, planNights, planNaps)
            alarmPlan = ap
            bedtime = "%02d:%02d".format(ap.bedMinute / 60, ap.bedMinute % 60)
            val prevRows = stored.filter { it.date < date.format(iso) && it.sleepStartMinuteOfDay != null && it.sleepEndMinuteOfDay != null }.takeLast(3)
            val prevNights = prevRows.map { r -> Formulas.standardNight(r.date, r.sleepStartMinuteOfDay!!, r.sleepEndMinuteOfDay!!) }
            val prevNaps = prevRows.map { r -> Formulas.napMinutes(Formulas.napsForNight(allSessions, r.date, zone), zone) }
            val tonight = summary.sleepStartMinuteOfDay?.let { s -> summary.sleepEndMinuteOfDay?.let { e -> Formulas.standardNight(date.format(iso), s, e) } }
            val tonightNaps = Formulas.napMinutes(Formulas.napsForNight(allSessions, date.format(iso), zone), zone)
            val consistency = if (tonight != null) Formulas.sleepConsistency(prevNights + tonight, prevNaps + listOf(tonightNaps)) else null
            val score = summary.sleepMinutes?.let {
                Formulas.sleepScore((it * 100 / lastNightNeed.coerceAtLeast(1)).coerceAtMost(100), summary.sleepEfficiencyPct, consistency)
            }
            val recovery = if (summary.avgHrv != null || summary.restingHr != null)
                RecoveryCalculator().breakdown(summary.avgHrv, summary.restingHr, baseline, summary.respiratoryRate, score, summary.sleepMinutes,
                    skinDiffOf(summary.stages?.startMillis ?: summary.sleepStartMillis, summary.stages?.endMillis ?: summary.sleepEndMillis)).total else null
            // VO2 máx estable: se recalcula solo los martes (o si nunca se ha calculado), como antes
            val isTuesday = Calendar.getInstance().get(Calendar.DAY_OF_WEEK) == Calendar.TUESDAY
            val vo2 = if (profile != null && (isTuesday || profile.vo2Max == null || (profile.vo2MaxUpdatedDate ?: "") < Formulas.VO2_SINCE) && summary.vo2Max != null) {
                db.userProfileDao().save(profile.copy(vo2Max = summary.vo2Max, vo2MaxUpdatedDate = date.format(iso)))
                summary.vo2Max
            } else profile?.vo2Max ?: summary.vo2Max
            val liveSteps = stepsOf(date) ?: 0
            todayRecord = DayRecord(
                date, summary.avgHrv, summary.restingHr, summary.respiratoryRate, summary.sleepMinutes, summary.sleepEfficiencyPct,
                summary.sleepStartMinuteOfDay, summary.sleepEndMinuteOfDay, dayStrain, recovery, score,
                plan.totalNeedMinutes, debtAfter, consistency, liveSteps.takeIf { it > 0 }, kcalFor(date), vo2,
                light = summary.stages?.lightMinutes, deep = summary.stages?.deepMinutes, rem = summary.stages?.remMinutes,
                awake = summary.stages?.awakeMinutes ?: summary.awakeMinutes, wakeEpisodes = summary.stages?.awakenings,
                latency = summary.stages?.let { st -> summary.sleepStartMillis?.let { ((st.startMillis - it) / 60_000L).toInt().coerceAtLeast(0) } },
                inBed = summary.stages?.minutes ?: summary.timeInBedMinutes,
                needLastNight = lastNightNeed, needBase = lastPlan.baselineMinutes, needStrainAdj = lastPlan.strainAdjustmentMinutes,
                needDebtAdj = lastPlan.debtAdjustmentMinutes, strengthMinutes = strengthOf(date), zones = zoneDays[date]
            )
        }

        // Registros de los 40 días anteriores + el día elegido
        val records = LinkedHashMap<LocalDate, DayRecord>()
        for (i in 40 downTo 1) {
            val d = date.minusDays(i.toLong())
            byDate[d.format(iso)]?.let { records[d] = recordFromStored(d, it) }
        }
        val day: DayRecord = todayRecord
            ?: byDate[date.format(iso)]?.let { recordFromStored(date, it) }
            ?: DayRecord(date, null, null, null, null, null, null, null, null, null, null, null, null, null,
                stepsOf(date), null, null, strengthMinutes = strengthOf(date), zones = zoneDays[date])
        records[date] = day
        val previous = records.values.filter { it.date < date && it.date >= date.minusDays(30) }

        // Ventana de sueño de la noche que termina ese día
        var sleepFrom: Long? = null
        var sleepTo: Long? = null
        if (isToday && summary?.sleepStartMillis != null && summary.sleepEndMillis != null) {
            sleepFrom = summary.stages?.startMillis ?: summary.sleepStartMillis
            sleepTo = summary.stages?.endMillis ?: summary.sleepEndMillis
        } else if (day.sleepStartMinute != null && day.sleepEndMinute != null) {
            val d0 = date.atStartOfDay(zone).toInstant().toEpochMilli()
            sleepTo = d0 + day.sleepEndMinute * 60_000L
            sleepFrom = DayCycle.startMillis(date, day.sleepStartMinute, day.sleepEndMinute, zone)
        }

        // ---------- Estrés del día (00:00 → ahora, como WHOOP) ----------
        val baselineNow = BaselineProvider().compute(db)
        val stressCalc = StressCalculator()
        // Una sola lectura del archivo: el día elegido y, si es hoy, también las últimas 24 h (el valor "actual" de siempre)
        val loadFrom = listOfNotNull(dayStart, sleepFrom, if (isToday) now - 86_400_000L else null).minOrNull()!!
        val samples = withContext(Dispatchers.IO) { stressCalc.loadSamples(hrFile, loadFrom) }
        val sleepRange = if (sleepFrom != null && sleepTo != null) listOf(sleepFrom..sleepTo) else emptyList()
        val sleepStress = if (sleepFrom != null && sleepTo != null) stressCalc.seriesBetween(samples, sleepFrom, sleepTo, day.rhr, baselineNow, sleepRange) else emptyList()
        val stressTo = if (isToday) now else dayEnd
        val series = stressCalc.seriesBetween(samples, dayStart, stressTo, day.rhr, baselineNow, sleepRange)
        val current = if (isToday) stressCalc.seriesBetween(samples, now - 86_400_000L, now, day.rhr, baselineNow, sleepRange).lastOrNull() else null
        val lastPoint = (current ?: series.lastOrNull())?.score
        val lastMinute = (current ?: series.lastOrNull())?.minuteOfDay
        val level = when {
            lastPoint == null || lastPoint < 1f -> "BAJO"
            lastPoint < 2f -> "MEDIO"
            else -> "ALTO"
        }

        // ---------- Monitor de salud ----------
        // 1/11: 30 días como WHOOP ("Hoy vs. los últimos 30 días"). Con 14 días el rango de la VFC era 84–105 y la de WHOOP (78, media
        // 30 d 90) también habría salido fuera; WHOOP la daba dentro (5/5). Con 30 días: 75–107.
        val hist = records.values.filter { it.date < date && it.date >= date.minusDays(30) }
        // 19/11: el rango son las 30 noches CONTANDO la de hoy → las 29 anteriores + hoy (ver vital)
        val hist29 = hist.filter { it.date > date.minusDays(30) }
        val vitals0 = listOf(
            vital("resp", "Frecuencia respiratoria", R.drawable.ic_lungs, day.resp, "rpm", 1,
                hist29.filter { BaselineProvider.sameScale(it.date.format(iso)) }.mapNotNull { it.resp }, goodWhenHigh = false,
                badMargin = RESP_OK_MARGIN),
            vital("rhr", "FCR", R.drawable.ic_rhr, day.rhr?.toDouble(), "lpm", 0,
                hist29.mapNotNull { it.rhr?.toDouble() }, goodWhenHigh = false, badMargin = RHR_OK_MARGIN),
            vital("hrv", "VFC", R.drawable.ic_hrv, day.hrv, "ms", 0,
                hist29.filter { BaselineProvider.sameScale(it.date.format(iso)) }.mapNotNull { it.hrv }, goodWhenHigh = true, badRel = HRV_OK_REL)
        )
        // 9/11: temperatura de la piel (diferencia con la media de las noches anteriores, como WHOOP). Cuenta como "dentro" salvo que
        // se salga más de 0,5 °C del rango: WHOOP el 9/11 daba ✓ con +0,9 y rango −0,4…+0,5 (provisional).
        val dateKey = date.format(iso)
        val skinAll = SkinTemp.loadAll(dir)
        val skinNight = if (sleepFrom != null && sleepTo != null) {
            if (isToday) SkinTemp.todayValue(dir, dateKey, sleepFrom, sleepTo) else SkinTemp.ensure(dir, dateKey, sleepFrom, sleepTo)
        } else skinAll[dateKey]
        val skinDev = SkinTemp.deviation(skinAll, dateKey, skinNight)
        val tempVital = VitalStatus("temp", "Temp. cutánea (dif. valor inicial)", R.drawable.ic_thermo, skinDev?.diff, "°C", 1,
            skinDev?.lo, skinDev?.hi, false, skinDev?.let { it.diff >= it.lo - TEMP_OK_MARGIN && it.diff <= it.hi + TEMP_OK_MARGIN })
        val vitals = vitals0 + tempVital
        val withRange = vitals.filter { it.ok != null }
        val healthOk = withRange.count { it.ok == true }

        // ---------- Mi panel de control ----------
        val panel = mutableListOf<PanelRow>()
        fun avgOf(values: List<Double>): Double? = values.takeIf { it.isNotEmpty() }?.average()
        fun add(key: String, icon: Int, value: Double?, avg: Double?, goodWhenHigh: Boolean?, fmt: (Double) -> String, sameTol: Double) {
            val label = PanelKeys.ALL.first { it.first == key }.second.uppercase(Locale("es", "ES"))
            val trend = if (value == null || avg == null) null else when {
                abs(value - avg) <= sameTol -> Trend.SAME
                value > avg -> Trend.UP
                else -> Trend.DOWN
            }
            val good = when {
                trend == null || trend == Trend.SAME || goodWhenHigh == null -> null
                else -> (trend == Trend.UP) == goodWhenHigh
            }
            panel.add(PanelRow(key, label, icon, value?.let(fmt) ?: "--", avg?.let(fmt), trend, good))
        }
        val hm = { v: Double -> Ui.hm(Math.round(v).toInt()) }
        val int0 = { v: Double -> "%.0f".format(v) }
        val pct = { v: Double -> "%.0f %%".format(v) }
        add(PanelKeys.HRV, R.drawable.ic_hrv, day.hrv,
            avgOf(previous.filter { BaselineProvider.sameScale(it.date.format(iso)) }.mapNotNull { it.hrv }), true, int0, 0.5)
        add(PanelKeys.RHR, R.drawable.ic_rhr, day.rhr?.toDouble(), avgOf(previous.mapNotNull { it.rhr?.toDouble() }), false, int0, 0.5)
        add(PanelKeys.STEPS, R.drawable.ic_steps, day.steps?.toDouble(),
            avgOf(previous.mapNotNull { it.steps?.toDouble() }), true, { Ui.thousands(Math.round(it)) }, 0.5)

        // Zonas de FC semanales (7 días hasta ese día) frente a la media semanal de las 4 semanas anteriores
        fun zoneWeek(endDay: LocalDate, pick: (ZoneDay) -> Int): Double? {
            val days = (0..6).mapNotNull { zoneDays[endDay.minusDays(it.toLong())] }
            return if (days.isEmpty()) null else days.sumOf(pick) / 60.0
        }
        fun zoneAvgWeek(endDay: LocalDate, pick: (ZoneDay) -> Int): Double? {
            val days = (7..34).mapNotNull { zoneDays[endDay.minusDays(it.toLong())] }.filter { it.totalSeconds >= 3600 }
            return if (days.size < 3) null else days.sumOf(pick) / 60.0 / days.size * 7
        }
        add(PanelKeys.Z13, R.drawable.ic_heart_zone, zoneWeek(date) { it.z13Seconds }, zoneAvgWeek(date) { it.z13Seconds }, true, hm, 0.5)
        add(PanelKeys.Z45, R.drawable.ic_heart_up, zoneWeek(date) { it.z45Seconds }, zoneAvgWeek(date) { it.z45Seconds }, true, hm, 0.5)

        // Fuerza: actividades de tipo "fuerza" de los últimos 7 días frente a la media semanal de las 4 anteriores
        val strength = allSessions.filter { it.type.contains("fuerza", ignoreCase = true) }
        fun strengthMinutes(from: LocalDate, toExclusive: LocalDate): Double {
            val s = from.atStartOfDay(zone).toInstant().toEpochMilli()
            val e = toExclusive.atStartOfDay(zone).toInstant().toEpochMilli()
            return strength.filter { it.startMillis in s until e }.sumOf { (it.endMillis - it.startMillis) / 60000.0 }
        }
        val hasHistory = previous.size >= 7
        add(PanelKeys.STRENGTH, R.drawable.ic_dumbbell, strengthMinutes(date.minusDays(6), date.plusDays(1)),
            if (hasHistory) strengthMinutes(date.minusDays(34), date.minusDays(6)) / 4.0 else null, true, hm, 0.5)
        add(PanelKeys.VO2, R.drawable.ic_lungs, day.vo2, avgOf(previous.mapNotNull { it.vo2 }), true, int0, 0.5)
        add(PanelKeys.KCAL, R.drawable.ic_calories, day.kcal, avgOf(previous.mapNotNull { it.kcal }), null, { Ui.thousands(Math.round(it)) }, 0.5)
        add(PanelKeys.REGULARITY, R.drawable.ic_regularity, day.consistency?.toDouble(),
            avgOf(previous.mapNotNull { it.consistency?.toDouble() }), true, pct, 0.5)
        add(PanelKeys.NEED, R.drawable.ic_sleep_need, day.needTonight?.toDouble(),
            avgOf(previous.mapNotNull { it.needTonight?.toDouble() }), false, hm, 0.5)
        add(PanelKeys.STRAIN, R.drawable.ic_strain, day.strain, avgOf(previous.mapNotNull { it.strain }), true, { Ui.comma(it) }, 0.05)
        add(PanelKeys.EFFICIENCY, R.drawable.ic_efficiency, day.efficiency?.toDouble(),
            avgOf(previous.mapNotNull { it.efficiency?.toDouble() }), true, pct, 0.5)
        add(PanelKeys.SLEEP_SCORE, R.drawable.ic_moon, day.sleepScore?.toDouble(),
            avgOf(previous.mapNotNull { it.sleepScore?.toDouble() }), true, pct, 0.5)
        add(PanelKeys.DEBT, R.drawable.ic_debt, day.debt?.toDouble(), avgOf(previous.mapNotNull { it.debt?.toDouble() }), false, hm, 0.5)

        // ---------- Esfuerzo y recuperación: 7 días ----------
        val week = (6 downTo 0).map { i ->
            val d = date.minusDays(i.toLong())
            val r = records[d]
            WeekPoint(d, r?.strain, r?.recovery)
        }

        // ---------- Racha: días seguidos llevando la pulsera (≥ 1 h de pulso) ----------
        var streak = 0
        var cursor = if ((zoneDays[date]?.totalSeconds ?: 0) >= 3600 || !isToday) date else date.minusDays(1)
        while ((zoneDays[cursor]?.totalSeconds ?: 0) >= 3600) { streak++; cursor = cursor.minusDays(1) }

        val sessionsOfDay = allSessions.filter { it.startMillis in dayStart until dayEnd }.sortedBy { it.startMillis }

        return HomeData(
            date = date, isToday = isToday, summary = summary, day = day,
            vitals = vitals, healthOk = healthOk, healthTotal = withRange.size,
            stressScore = lastPoint, stressLevel = level, stressMinute = lastMinute, stressSeries = series,
            stressFrom = dayStart, stressTo = stressTo, sleepFromMillis = sleepFrom, sleepToMillis = sleepTo,
            sessions = sessionsOfDay, napAsleep = sessionsOfDay.filter { it.type == Formulas.NAP_TYPE }.associate { it.id to NapStages.asleepMinutes(it) },
            bedtime = bedtime, wakeMinute = alarmPlan?.wakeMinute ?: wake, alarmPlan = alarmPlan, panel = panel, week = week, streak = streak,
            insight = Insight.build(day, previous, isToday, baselineNow != null),
            baselineReady = baselineNow != null, profileMissing = profile == null,
            records = records.values.sortedBy { it.date }, sleepStressSeries = sleepStress,
            stages = if (isToday) summary?.stages else SleepStagesStore.load(dir, date.toString()),
            sleepPending = isToday && SleepPending.isPending(ctx, date.toString(), sleepTo, now)
        )
    }

    /**
     * Rango habitual (19/11) = percentiles 25–75 de las 30 noches CONTANDO HOY (las 29 anteriores + hoy), como el Monitor de salud de WHOOP.
     * Comprobado con las dos capturas de WHOOP y sus valores (API): 9/11 VFC 79–102 → 78,4–101,9, FCR 56–61 → 56–60,8, resp 13,3–13,5 →
     * 13,3–13,5; 19/11 VFC 85–103 → 85,4–102,7, FCR 56–59 → 56–59. Dentro = el valor redondeado como se muestra cae en el rango redondeado
     * (19/11: VFC 85 en 85–103 = "dentro", como WHOOP). Antes: media ± 0,85 sd (19/11 daba 82–103). Null con menos de 3 noches.
     */
    private fun vital(key: String, label: String, icon: Int, value: Double?, unit: String, decimals: Int,
                      history: List<Double>, goodWhenHigh: Boolean, badMargin: Double = 0.0, badRel: Double = 0.0): VitalStatus {
        if (history.size < BaselineProvider.MIN_DAYS_REQUIRED || value == null) {
            return VitalStatus(key, label, icon, value, unit, decimals, null, null, goodWhenHigh, null)
        }
        val all = (history + value).sorted()
        fun q(p: Double): Double { val x = p * (all.size - 1); val i = x.toInt(); val f = x - i
            return if (i + 1 < all.size) all[i] + f * (all[i + 1] - all[i]) else all[i] }
        val lo = q(0.25); val hi = q(0.75)
        val k = Math.pow(10.0, decimals.toDouble())
        fun r(x: Double) = Math.round(x * k) / k
        val v = r(value); val rl = r(lo); val rh = r(hi)
        // Como WHOOP: fuera del rango hacia el lado bueno (VFC alta, FCR o respiración baja) sigue contando como bien
        // 17/12: y hacia el lado malo hasta [badMargin] fuera ("cerca de", en verde)
        val e = 1e-9
        val badMargin = badMargin + badRel * (if (goodWhenHigh) rl else rh)
        val ok = v in rl..rh || (goodWhenHigh && v > rh) || (!goodWhenHigh && v < rl) ||
            (goodWhenHigh && v >= rl - badMargin - e) || (!goodWhenHigh && v <= rh + badMargin + e)
        return VitalStatus(key, label, icon, value, unit, decimals, lo, hi, goodWhenHigh, ok)
    }

    /**
     * 17/12: WHOOP pinta en VERDE una respiración algo por encima del rango: 17/12 rango 13,4–13,7, valor 13,9 "cerca de 13,7" ✓; su ventana
     * de ayuda dice "Verde = 14,1 rpm e inferior, Naranja = 14,2 a 14,3, Rojo = 14,4 y superior" → verde hasta el límite + 0,4.
     * Solo la respiración (de la VFC y la FCR no hay datos de dónde corta).
     */
    /**
     * 18/12: límites de "verde" de WHOOP en sus ventanas de ayuda (18/12): VFC rango 79–98 → verde ≥ 65 (−18 % del límite), naranja 52–64,
     * rojo ≤ 51; FCR rango 56–59 → verde ≤ 65 (+6), naranja 66–68, rojo ≥ 69; temperatura rango 33,1–34,1 °C → verde ≤ 34,9 (+0,8), naranja
     * 35,0–35,5, rojo ≥ 35,6; respiración 17/12 rango 13,4–13,7 → verde ≤ 14,1 (+0,4). No siguen una misma regla de desviaciones (probado:
     * media ± k·sd da k 1,5–3,2 según la métrica) → márgenes por métrica, PROVISIONAL (una persona, un día).
     */
    companion object {
        const val RESP_OK_MARGIN = 0.4
        const val RHR_OK_MARGIN = 6.0
        const val HRV_OK_REL = 0.18
        const val TEMP_OK_MARGIN = 0.8
    }

    /** 30/10: pasos de la propia pulsera (historial) donde los hay; el acelerómetro de PulseApp solo donde la pulsera no llega. */
    private fun stepsPerDay(motionFile: File, dir: File?): Map<LocalDate, Int> =
        BandSteps.perDay(BandSteps.read(dir), MotionTracker.readMinutes(motionFile), zone)
}

/** Segundos con pulso de un día y segundos en zonas 1–3 (50–80 % FC máx) y 4–5 (≥ 80 %), como las zonas de la app. */
data class ZoneDay(val totalSeconds: Int, val z1: Int, val z2: Int, val z3: Int, val z4: Int, val z5: Int) {
    val z13Seconds get() = z1 + z2 + z3
    val z45Seconds get() = z4 + z5
}

/**
 * Tiempo por zonas de cada día sacado de hr_log.csv en UNA pasada, con caché de los días cerrados
 * (zone_days.csv en la carpeta privada). Hoy siempre se recalcula. Si cambia la FC máx se rehace todo.
 */
class ZoneDayCache(private val cacheFile: File) {
    constructor(ctx: Context) : this(File(ctx.filesDir, "zone_days.csv"))

    fun load(hrFile: File, hrMax: Double, today: LocalDate, days: Int): Map<LocalDate, ZoneDay> {
        val result = HashMap<LocalDate, ZoneDay>()
        val zb = Formulas.zoneBounds(hrMax)
        val header = "v3,zonas=" + zb.joinToString("/")
        try {
            if (cacheFile.exists()) {
                val lines = cacheFile.readLines()
                if (lines.firstOrNull() == header) {
                    lines.drop(1).forEach { l ->
                        val p = l.split(',')
                        if (p.size == 7) result[LocalDate.parse(p[0])] =
                            ZoneDay(p[1].toInt(), p[2].toInt(), p[3].toInt(), p[4].toInt(), p[5].toInt(), p[6].toInt())
                    }
                }
            }
        } catch (e: Exception) { result.clear() }

        val wanted = (0..days).map { today.minusDays(it.toLong()) }.filter { it > today.minusDays(3) || it !in result }.toSet()
        if (wanted.isEmpty() || !hrFile.exists()) return result
        val wantedKeys = wanted.associateBy { it.toString() }
        // Por día: [0] = segundos con pulso, [1..5] = segundos en cada zona (marcados en un BitSet de 86 400 s)
        val bits = HashMap<LocalDate, Array<BitSet>>()
        try {
            hrFile.forEachLine { line ->
                if (line.length < 21 || line[10] != 'T') return@forEachLine
                val d = wantedKeys[line.substring(0, 10)] ?: return@forEachLine
                val h = line.substring(11, 13).toIntOrNull() ?: return@forEachLine
                val m = line.substring(14, 16).toIntOrNull() ?: return@forEachLine
                val s = line.substring(17, 19).toIntOrNull() ?: return@forEachLine
                val comma1 = line.indexOf(',', 19)   // tras la hora (con "+01:00" si es cerca del cambio de hora)
                if (comma1 < 0) return@forEachLine
                val comma2 = line.indexOf(',', comma1 + 1)
                val bpm = (if (comma2 > 0) line.substring(comma1 + 1, comma2) else line.substring(comma1 + 1)).trim().toIntOrNull() ?: return@forEachLine
                if (bpm <= 0 || bpm > 250) return@forEachLine
                val sec = h * 3600 + m * 60 + s
                if (sec !in 0 until 86400) return@forEachLine
                val b = bits.getOrPut(d) { Array(6) { BitSet(86400) } }
                b[0].set(sec)
                val z = Formulas.zoneOf(bpm, zb)
                if (z > 0) b[z].set(sec)
            }
        } catch (e: Exception) { return result }
        for (d in wanted) {
            val b = bits[d]
            result[d] = if (b == null) ZoneDay(0, 0, 0, 0, 0, 0)
            else ZoneDay(b[0].cardinality(), b[1].cardinality(), b[2].cardinality(), b[3].cardinality(), b[4].cardinality(), b[5].cardinality())
        }
        // Guarda solo días cerrados hace ≥ 3 días y con datos: el historial de la pulsera puede llegar tarde y rellenar huecos
        try {
            val sb = StringBuilder(header).append('\n')
            result.filter { (d, z) -> d <= today.minusDays(3) && d >= today.minusDays(days.toLong()) && z.totalSeconds > 0 }
                .toSortedMap().forEach { (d, z) ->
                    sb.append(d).append(',').append(z.totalSeconds).append(',').append(z.z1).append(',').append(z.z2).append(',')
                        .append(z.z3).append(',').append(z.z4).append(',').append(z.z5).append('\n')
                }
            cacheFile.writeText(sb.toString())
        } catch (e: Exception) { }
        return result
    }
}

/** "Perspectiva diaria": texto corto con lo más importante del día, hecho con tus propios datos. */
object Insight {
    fun build(day: DayRecord, previous: List<DayRecord>, isToday: Boolean, baselineReady: Boolean): String {
        val parts = mutableListOf<String>()
        val rec = day.recovery
        if (rec != null) {
            val state = when {
                rec >= 67 -> "Recuperación en verde ($rec %): tu cuerpo está preparado para un día exigente."
                rec >= 34 -> "Recuperación en amarillo ($rec %): puedes entrenar, pero sin pasarte."
                else -> "Recuperación en rojo ($rec %): hoy toca priorizar el descanso."
            }
            parts.add(state)
            val target = when {
                rec >= 67 -> "14 y 18"
                rec >= 34 -> "10 y 14"
                else -> "0 y 10"
            }
            parts.add("Esfuerzo recomendado para ${if (isToday) "hoy" else "ese día"}: entre $target.")
        }
        val avgHrv = previous.mapNotNull { it.hrv }.takeIf { it.size >= 3 }?.average()
        if (day.hrv != null && avgHrv != null) {
            val diff = (day.hrv / avgHrv - 1) * 100
            parts.add(when {
                diff >= 5 -> "Tu VFC (%.0f ms) está un %.0f %% por encima de tu media.".format(day.hrv, diff)
                diff <= -5 -> "Tu VFC (%.0f ms) está un %.0f %% por debajo de tu media.".format(day.hrv, -diff)
                else -> "Tu VFC (%.0f ms) está en tu media.".format(day.hrv)
            })
        }
        val avgRhr = previous.mapNotNull { it.rhr }.takeIf { it.size >= 3 }?.average()
        if (day.rhr != null && avgRhr != null) {
            val d = day.rhr - avgRhr
            if (d >= 2) parts.add("La FC en reposo (%d lpm) sube %.0f lpm sobre lo normal.".format(day.rhr, d))
            else if (d <= -2) parts.add("La FC en reposo (%d lpm) baja %.0f lpm respecto a lo normal.".format(day.rhr, -d))
        }
        if (day.sleepMinutes != null) {
            parts.add("Dormiste ${Ui.hm(day.sleepMinutes)}" + (day.sleepScore?.let { " (calificación $it %)" } ?: "") + ".")
        }
        if (day.debt != null && day.debt >= 30) parts.add("Arrastras ${Ui.hm(day.debt)} de deuda de sueño.")
        if (!baselineReady) parts.add("Aún estoy aprendiendo tu línea base: con 3 noches más los números serán más tuyos.")
        if (parts.isEmpty()) return "Todavía no hay datos suficientes de este día. Lleva la pulsera puesta y vuelve más tarde."
        return parts.joinToString(" ")
    }
}

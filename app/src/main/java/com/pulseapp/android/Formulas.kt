package com.pulseapp.android

import android.content.Context
import com.pulseapp.android.data.ActivitySession
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Fórmulas de PulseApp, CALIBRADAS CON TU HISTÓRICO REAL DE WHOOP
 * (export del 08/09/2026: 155 noches, 173 entrenamientos, 65 de fútbol).
 *
 * ESFUERZO (0–21)                                         error medio en tu fútbol: 0,7 puntos
 *   TRIMP de Banister con reserva de FC (Karvonen), minuto a minuto:
 *     HRr = (FC − FC reposo) / (FC máx − FC reposo)
 *     carga/min = HRr · 0,64 · e^(1,92·HRr)   (mujeres: 0,86 · e^(1,67·HRr))
 *   Solo cuentan los minutos por encima del 45 % de tu FC máx (el resto es vida normal sin carga).
 *   Esfuerzo = 4,14 · ln(1 + TRIMP / 2,6), máximo 21.
 *   La misma curva sirve para el día (TRIMP de todo el día) y para cada actividad.
 *
 * RECUPERACIÓN (1–99 %)                                   error medio con WHOOP: 5,6 puntos, color igual 88 %
 *   Con tus datos, lo que mueve la nota de WHOOP es casi solo la VFC frente a tu media reciente:
 *     Δ = ln(VFC de esta noche) − media ponderada de ln(VFC) de tus noches anteriores (EWMA, 14 días)
 *     logit = 5,5·Δ − 0,028·(FC reposo − tu media) + 0,84
 *     Recuperación = 100 / (1 + e^−logit)
 *   Una noche con tu VFC media → ~70 %. VFC un 10 % por debajo → ~56 %. Un 20 % por encima → ~86 %.
 *   La respiración solo resta si sube claramente (alerta de enfermedad); el sueño NO entra en la nota
 *   porque en tus 155 noches no la cambia (WHOOP lo usa a través de la VFC, que ya refleja cómo dormiste).
 *
 * CALIFICACIÓN DEL SUEÑO (%)                              error medio con WHOOP: 1,8 puntos
 *   0,281 · horas vs necesidad (máx 100) + 0,202 · eficiencia + 0,288 · regularidad + 19,6
 *
 * NECESIDAD DE SUEÑO = 7:50 + esfuerzo + deuda − siestas, con esfuerzo = max(0, esfuerzo − 8) · 6 min.
 */
object Formulas {

    // ---------- FC máxima ----------

    private const val PREFS = "pulseapp_formulas"
    private const val KEY_HR_MAX = "hr_max_observed"

    fun tanaka(ageYears: Int): Double = 208.0 - 0.7 * ageYears

    /** Copia en memoria de la FC máx registrada (se carga con [init] al abrir la app o los servicios). */
    @Volatile private var cachedObserved = 0

    fun init(context: Context) {
        if (NapStages.dir == null) NapStages.dir = context.getExternalFilesDir(null)
        if (Strength.dir == null) Strength.dir = context.getExternalFilesDir(null)
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        cachedObserved = sp.getInt(KEY_HR_MAX, 0)
        cachedZoneRhr = sp.getInt(KEY_RHR_ZONE, DEFAULT_RESTING_HR)
        cachedZoneRhrManual = sp.getInt(KEY_RHR_ZONE_MANUAL, 0)
        cachedBmr = sp.getFloat(KEY_BMR, 0f).toDouble()
        cachedBodyKg = sp.getFloat(KEY_BODY_KG, 70f).toDouble()
        cachedImportUntil = sp.getString(KEY_IMPORT_UNTIL, "") ?: ""
        personalRecCoef = sp.getString(KEY_REC_PERSONAL, null)?.split(";")?.mapNotNull { it.toDoubleOrNull() }
            ?.takeIf { it.size == 4 || it.size == 7 }?.toDoubleArray()
    }

    // ---------- Historial importado de WHOOP (23/10) ----------
    private const val KEY_IMPORT_UNTIL = "whoop_import_until"
    @Volatile private var cachedImportUntil = ""

    /** Último día importado del export de WHOOP ("" = ninguno). Hasta ese día los datos son de WHOOP. */
    fun whoopImportUntil(): String = cachedImportUntil

    fun setWhoopImportUntil(context: Context, date: String) {
        cachedImportUntil = date
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_IMPORT_UNTIL, date).apply()
    }

    // ---------- Zonas de FC como WHOOP (20/10) ----------
    // WHOOP (rangos del 19/10: 112 / 141 / 155 / 168 / 182) usa % de la RESERVA de FC: FCR + p·(FCmáx − FCR) con
    // p = 40/60/70/80/90 %. Con el pulso de PulseApp y esos límites, el funcional del 19/10 sale 3:51/21:13/9:07/4:40/0:08
    // (WHOOP 3:48/21:16/9:07/4:40/0:08). FCR = media de tus noches (se guarda al calcular Inicio).
    private const val KEY_RHR_ZONE = "rhr_zone"
    private const val KEY_BMR = "bmr_kcal"
    // Confirmado con "Ajustes de FC" de WHOOP (20/10): FCR 59, FCmáx 195 → 112/141/155/168/182 = ceil(FCR + p·reserva)
    // con p = 0,385 / 0,60 / 0,70 / 0,80 / 0,90 (la zona 1 de WHOOP empieza un poco por debajo del 40 %).
    /* 18/11: VO₂ máx = K · FCmáx / FC en reposo (Uth). Con el 15,3 de la fórmula original salía 51–53 mientras WHOOP da 55–57 (tendencia
       de 6 meses del usuario: jun 56, jul 55, ago 55, sep 56, oct 57, nov 57). Con la FCR media de cada mes (export + API), K = 16,45 da
       56,5/56,7/54,8/57,3/55,6/55,2 → error medio 1,15 (con 15,3: 4,1). Pesa 1,1 años en la WHOOP Age. Calibrado con UNA persona. */
    const val VO2_UTH_K = 16.45
    /** Valores de VO₂ guardados antes de esta fecha se hicieron con 15,3: se rehacen. */
    const val VO2_SINCE = "2026-11-18"
    fun vo2Max(hrMax: Double, restingHr: Number): Double = VO2_UTH_K * hrMax / restingHr.toDouble()

    val ZONE_HRR = doubleArrayOf(0.385, 0.60, 0.70, 0.80, 0.90)
    @Volatile private var cachedZoneRhr = 58
    @Volatile private var cachedBmr = 0.0

    // 29/10: WHOOP fija la FC en reposo de referencia de las zonas cada cierto tiempo ("se actualizan automáticamente el 19/10": 59)
    // y PulseApp la movía cada día (58). Con 59 y la ventana de WHOOP, el fútbol del 28/10 da las zonas de WHOOP al segundo
    // (31:03/30:06/11:15/8:30/4:05 vs 31:03/30:05/11:15/8:30/4:04). Campo opcional en Sobre mí; 0 = automática.
    private const val KEY_RHR_ZONE_MANUAL = "rhr_zone_manual"
    @Volatile private var cachedZoneRhrManual = 0

    fun zoneRestingHr(): Int = if (cachedZoneRhrManual > 0) cachedZoneRhrManual else cachedZoneRhr

    fun manualZoneRestingHr(context: Context): Int? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_RHR_ZONE_MANUAL, 0).takeIf { it > 0 }

    /** 0 = automática (la media de tus noches). Si cambia, se rehacen zonas/esfuerzo/calorías de las actividades. */
    fun setManualZoneRestingHr(context: Context, rhr: Int) {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (sp.getInt(KEY_RHR_ZONE_MANUAL, 0) != rhr) sp.edit().putInt(KEY_RHR_ZONE_MANUAL, rhr).putInt("act_recalc", 0).apply()
        cachedZoneRhrManual = rhr
    }

    fun setZoneRestingHr(context: Context, rhr: Int) {
        if (rhr !in 35..100 || rhr == cachedZoneRhr) return
        cachedZoneRhr = rhr
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putInt(KEY_RHR_ZONE, rhr).apply()
    }

    /** Límite inferior (lpm) de las zonas 1..5. */
    fun zoneBounds(hrMax: Double, rhr: Int = zoneRestingHr()): IntArray =
        IntArray(5) { kotlin.math.ceil(rhr + ZONE_HRR[it] * (hrMax - rhr)).toInt() }

    fun zoneOf(bpm: Int, bounds: IntArray): Int = bounds.count { bpm >= it }

    // ---------- Calorías de actividad (20/10) ----------
    // Ajustadas con tus 173 entrenamientos del export de WHOOP: kcal/min por zona (0..5) = factor × metabolismo basal por minuto.
    // Error medio 13 kcal (5 %). Funcional 19/10: ≈291 kcal (WHOOP 271); con Keytel salían 484.
    val ZONE_KCAL_BMR = doubleArrayOf(1.09, 5.13, 10.14, 10.14, 14.56, 16.53)

    fun bmr(): Double = cachedBmr

    // Peso corporal (5/11): lo usa la carga muscular de los ejercicios con tu propio peso (dominadas, fondos…)
    private const val KEY_BODY_KG = "body_kg"
    @Volatile private var cachedBodyKg = 70.0
    fun bodyKg(): Double = cachedBodyKg
    fun setBodyKg(context: Context, kg: Double) {
        if (kg !in 30.0..250.0 || kotlin.math.abs(kg - cachedBodyKg) < 0.01) return
        cachedBodyKg = kg
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putFloat(KEY_BODY_KG, kg.toFloat()).apply()
    }

    /**
     * Ritmo de calorías fuera de los entrenos que usa WHOOP (kcal/24 h), sacado de tus días importados de WHOOP (30/10):
     * mediana de (energía del ciclo − entrenos) / (duración del ciclo − entrenos). Ciclo de D = desde que te dormiste la noche
     * que acaba D hasta la noche siguiente. Con el export del usuario: 1705 (198 días); con la API 1706 ±17. null con < 7 días.
     */
    fun whoopRestKcalPerDay(days: List<com.pulseapp.android.data.DailyMetrics>, sessions: List<ActivitySession>, zone: java.time.ZoneId): Double? {
        val until = whoopImportUntil()
        if (until.isEmpty()) return null
        val byDate = days.filter { it.date <= until && it.caloriesKcal != null && it.sleepStartMinuteOfDay != null }.associateBy { it.date }
        val actByDay = HashMap<String, DoubleArray>()
        for (s in sessions) {
            if (s.type == NAP_TYPE) continue
            val d = java.time.Instant.ofEpochMilli(s.startMillis).atZone(zone).toLocalDate().toString()
            val a = actByDay.getOrPut(d) { DoubleArray(2) }; a[0] += s.caloriesKcal; a[1] += (s.endMillis - s.startMillis) / 60000.0
        }
        val rates = ArrayList<Double>()
        for ((date, row) in byDate) {
            val next = byDate[java.time.LocalDate.parse(date).plusDays(1).toString()] ?: continue
            fun axis(m: Int) = if (m >= 720) m else m + 1440
            val mins = 1440 + axis(next.sleepStartMinuteOfDay!!) - axis(row.sleepStartMinuteOfDay!!)
            if (mins < 1000 || mins > 2000) continue
            val a = actByDay[date] ?: DoubleArray(2)
            if (mins - a[1] < 600) continue
            rates.add((row.caloriesKcal!! - a[0]) / (mins - a[1]) * 1440)
        }
        if (rates.size < 7) return null
        rates.sort()
        return rates[rates.size / 2].takeIf { it in 1000.0..4000.0 }
    }
    private const val KEY_REST_KCAL = "rest_kcal_day"
    fun restKcalPerDay(context: Context): Double? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getFloat(KEY_REST_KCAL, 0f).toDouble().takeIf { it > 0 }
    fun setRestKcalPerDay(context: Context, v: Double) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putFloat(KEY_REST_KCAL, v.toFloat()).apply()
    }

    fun setBmr(context: Context, bmr: Double) {
        if (bmr < 800 || kotlin.math.abs(bmr - cachedBmr) < 1) return
        cachedBmr = bmr
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putFloat(KEY_BMR, bmr.toFloat()).apply()
    }

    /** [zoneMinutes] = minutos en zonas 0..5. [bmrPerDay] = metabolismo basal (kcal/día). */
    fun activityKcal(zoneMinutes: DoubleArray, bmrPerDay: Double): Double {
        var f = 0.0
        for (i in 0..5) f += zoneMinutes[i] * ZONE_KCAL_BMR[i]
        return f * bmrPerDay / 1440.0
    }

    // ---------- Siestas (21/10) ----------
    // Como WHOOP: sueño fuera de la noche principal = siesta (en tu export: 17 siestas de 21 a 151 min, casi todas entre 14:20 y 18:30).
    // No cuentan en la calificación del sueño ni en la recuperación; restan de la necesidad de sueño de esa noche.
    // Regla (necesita movimiento grabado): tramo de minutos quietos (≥50 s quieto, giro < 2,5 °/s, 0 pasos; tolera 2 min sueltos) de
    // ≥ 20 min, que empiece entre las 10:00 y las 21:00, con el pulso mediano ≤ FC en reposo + 12. Sentado despierto (sofá, reunión)
    // el giro va de 3 a 10 aunque el pulso sea bajo; dormido está en su suelo (1,3–1,7).
    // 6/11: mínimo 20 → 45 min. WHOOP no registró las de 21 min (5/11 19:58, tumbado en la cama) ni 33 min (31/10 14:56) y sí la de
    // 1/11 (105 min). En el export, las siestas que WHOOP detecta solo duran 59–190 min en cama (las de 25 y 45 min son a mano, horas en punto).
    const val NAP_TYPE = "Siesta"
    const val NAP_MIN_MINUTES = 45

    fun detectNaps(minutes: List<Pair<Long, Double>>, motion: List<MotionMinute>, rhr: Int): List<Pair<Long, Long>> {
        val byMin = HashMap<Long, MotionMinute>(motion.size * 2)
        for (mm in motion) byMin[mm.minuteStartUnix / 60] = mm
        val hrByMin = HashMap<Long, Double>(minutes.size * 2)
        for ((k, v) in minutes) hrByMin[k] = v
        fun still(m: MotionMinute?) = m != null && m.stillSecs >= 50 && m.gyroDps < 2.5f && m.steps == 0
        val keys = byMin.keys.sorted()
        val out = ArrayList<Pair<Long, Long>>()
        var i = 0
        while (i < keys.size) {
            if (!still(byMin[keys[i]])) { i++; continue }
            val a = keys[i]; var b = a
            var k = a + 1
            while (true) {
                if (still(byMin[k])) { b = k; k++ }
                else if (k - b <= 2 && (still(byMin[k + 1]) || still(byMin[k + 2]))) k++
                else break
            }
            val len = b - a + 1
            val h = java.util.Calendar.getInstance().apply { timeInMillis = a * 60_000L }.get(java.util.Calendar.HOUR_OF_DAY)
            // 25/10: la "siesta" del 24/10 10:47–11:12 era el final de la noche. Una siesta va después de estar levantado: en las 3 h
            // de antes tiene que haber ≥ 5 min andando (≥ 10 pasos). Tardes reales 22–24/10: 10–77 min; antes de las 10:47 del 24: 1.
            var walked = 0; var covered = 0
            for (q in a - 180 until a) { val mm = byMin[q] ?: continue; covered++; if (mm.steps >= 10) walked++ }
            val afterNight = covered >= 108 && walked < 5
            if (len >= NAP_MIN_MINUTES && h in 10..20 && !afterNight) {
                val hrs = (a..b).mapNotNull { hrByMin[it] }.sorted()
                if (hrs.size >= len * 0.6 && hrs[hrs.size / 2] <= rhr + 12) out.add(a to b)
            }
            i = keys.indexOfFirst { it > b }.let { if (it < 0) keys.size else it }
        }
        return out
    }

    // ---------- Detección automática de actividades (v2, 20/10) ----------
    // Calibrada con los dos funcionales que WHOOP detectó solo (19/10 18:16–18:54 y 20/10 18:20–19:04, horas de la API).
    //  - Tramo = minutos seguidos con el pulso ≥ 26 % de la reserva (≈95 lpm), tolerando 2 min por debajo o sin dato.
    //  - Núcleo = minutos ≥ 50 % de la reserva. Vale si el tramo tiene ≥ 8 min de núcleo y dura ≥ 12 min (IA de WHOOP: mínimo 12).
    //  - Inicio = primer minuto del tramo elevado.
    //  - Fin = último minuto de núcleo, o más tarde si después el pulso VUELVE A SUBIR ≥ 5 lpm sobre el mínimo desde entonces
    //    (sigues haciendo series aunque más suaves). Si solo va bajando (te estás recuperando), acaba en el último minuto de núcleo.
    const val ACT_ELEVATED_HRR = 0.26
    const val ACT_CORE_HRR = 0.50
    const val ACT_MAX_LOW_MIN = 2
    const val ACT_RERISE_BPM = 5.0
    const val ACT_MIN_MINUTES = 12
    const val ACT_MIN_CORE = 8
    const val ACT_STILL_CUT_MIN = 10
    // Sesiones suaves (28/10): funcional 22/10 (media 106) y fútbol 26/10 (media 108) que WHOOP detectó y la regla de arriba no
    // (casi nunca ≥ 50 % de reserva). Media móvil de 5 min ≥ 28 % de reserva, huecos ≤ 5 min, ≥ 15 min, media ≥ 30 % y ≥ 80 % con pulso.
    const val SOFT_WINDOW_MIN = 5
    const val SOFT_ELEVATED_HRR = 0.28
    const val SOFT_MEAN_HRR = 0.30
    const val SOFT_MAX_LOW_MIN = 5
    const val SOFT_MIN_MINUTES = 15
    // 4/11: el pulso sigue alto después de un entreno (cenando tras el fútbol 22:30–22:44, 31/10 20:00–20:58 tras el partido) y antes
    // (llegar/calentar 20:25–20:50): una suave que empieza ≤ 45 min después de otra actividad o acaba ≤ 30 min antes NO cuenta.
    // 15/10→3/11: quita esas 3 (WHOOP no tiene nada ahí) y deja las 2 de verdad (funcional 22/10, fútbol 26/10: ninguna actividad cerca).
    const val SOFT_AFTER_GAP_MIN = 45
    const val SOFT_BEFORE_GAP_MIN = 30
    // 4/11: WHOOP empieza la actividad cuando EMPIEZAS A MOVERTE (contador de pasos de la pulsera, que funciona aunque el móvil
    // esté lejos): fútbol 3/11 sin pasos de 20:59 a 21:10 (calentando/esperando a 98–114 lpm) y 30 pasos a las 21:11 = inicio de
    // WHOOP; 31/10 0–4 pasos/min de 18:01 a 18:15 y 11 a las 18:16 (WHOOP 18:15). Si el principio de la actividad tiene ≥ 5 min
    // seguidos con historial de la pulsera y ≤ 5 pasos/min, empieza en el primer minuto con ≥ 10 pasos.
    const val BAND_TRIM_IDLE_STEPS = 5
    const val BAND_TRIM_START_STEPS = 10
    const val BAND_TRIM_MIN_IDLE = 5
    fun trimStartByBandSteps(s: Long, e: Long, band: BandSteps.Data, coreStart: Long? = null): Long {
        if (band.perMinute.isEmpty()) return s
        var m = s
        while (m <= e - 12) {
            if (!band.covers(m * 60 + 30)) return trimByIdleBeforeCore(s, band, coreStart)
            val st = band.perMinute[m] ?: 0
            if (st >= BAND_TRIM_START_STEPS) return if (m - s >= BAND_TRIM_MIN_IDLE) m else trimByIdleBeforeCore(s, band, coreStart)
            if (st > BAND_TRIM_IDLE_STEPS) return trimByIdleBeforeCore(s, band, coreStart)
            m++
        }
        return s
    }

    /**
     * 12/11: fútbol 11/11 PulseApp 21:20 vs WHOOP 21:38. Al principio hubo pasos sueltos (5–15/min, calentar), un paseo corto (21:28–29) y luego
     * 8 min parado (0 pasos) hasta las 21:38, cuando empieza el partido; la regla de arriba solo miraba el principio. Ahora: el último tramo de
     * ≥ 5 min seguidos con ≤ 5 pasos/min que acaba ANTES del primer minuto de núcleo (≥ 50 % de reserva) → el entreno empieza en el primer
     * minuto con ≥ 10 pasos después de él. Pasos de la pulsera 31/10→11/11 (check/act25): 11/11 → 21:38 (W 21:38); 31/10 18:16 y 3/11 21:11 iguales
     * que antes (W 18:15 / 21:11); 5/11, 6/11 y 7/11 sin cambios (sin tramo parado). Solo para entrenos (las suaves no tienen núcleo).
     */
    private fun trimByIdleBeforeCore(s: Long, band: BandSteps.Data, coreStart: Long?): Long {
        if (coreStart == null || coreStart <= s) return s
        var lastRunEnd = -1L
        var m = s
        while (m < coreStart) {
            if (band.covers(m * 60 + 30) && (band.perMinute[m] ?: 0) <= BAND_TRIM_IDLE_STEPS) {
                val a = m
                while (m < coreStart && band.covers(m * 60 + 30) && (band.perMinute[m] ?: 0) <= BAND_TRIM_IDLE_STEPS) m++
                if (m - a >= BAND_TRIM_MIN_IDLE) lastRunEnd = m
            } else m++
        }
        if (lastRunEnd < 0) return s
        var n = lastRunEnd
        while (n < coreStart && (band.perMinute[n] ?: 0) < BAND_TRIM_START_STEPS) n++
        return n
    }

    /** Primer minuto de [s]..[e] con pulso de núcleo (≥ 50 % de la reserva), o null. */
    fun firstCoreMinute(s: Long, e: Long, minutes: List<Pair<Long, Double>>, hrMax: Double, rhr: Int = zoneRestingHr()): Long? {
        val core = rhr + ACT_CORE_HRR * (hrMax - rhr)
        return minutes.firstOrNull { it.first in s..e && it.second >= core }?.first
    }

    /**
     * 20/11: calentamiento al principio. Funcional 19/11: 18:07–18:20 andando y estirando a 93–107 lpm (debajo de la zona 1, 113) y WHOOP empieza
     * a las 18:21, cuando el pulso pasa a 116–145. Si los primeros ≥ [WARMUP_MIN] min están TODOS por debajo del inicio de la zona 1, la actividad
     * empieza en el primer minuto ≥ zona 1 con al menos 3 de los 4 minutos siguientes también ≥ zona 1. 27 entrenos de WHOOP (21/10→19/11):
     * solo cambian el funcional 19/11 (−14 → 0 min) y el fútbol 11/11 sin pasos de la pulsera (−18 → +1); con 8 min o tolerando un minuto
     * por encima cambiaban otros a peor (pádel +10, fútbol +12). Inicio MAE 4,96 → 3,86 min.
     */
    const val WARMUP_MIN = 10

    fun trimWarmup(s: Long, e: Long, minutes: List<Pair<Long, Double>>, hrMax: Double, rhr: Int = zoneRestingHr()): Long {
        val z1 = zoneBounds(hrMax, rhr)[0].toDouble()
        val hr = HashMap<Long, Double>()
        for ((m, v) in minutes) if (m in s..e + 4) hr[m] = v
        var c: Long? = null
        var m = s
        while (m <= e) {
            if ((hr[m] ?: 0.0) >= z1 && (0..3).count { (hr[m + it] ?: 0.0) >= z1 } >= 3) { c = m; break }
            m++
        }
        if (c == null || c - s < WARMUP_MIN) return s
        val pre = (s until c).mapNotNull { hr[it] }
        return if (pre.isNotEmpty() && pre.all { it < z1 }) c else s
    }

    /** ¿Una suave [s]..[e] (minutos) queda pegada a otra actividad de [taken]? */
    fun softNextToActivity(s: Long, e: Long, taken: List<Pair<Long, Long>>): Boolean =
        taken.any { (a, b) -> (s > b && s - b <= SOFT_AFTER_GAP_MIN) || (a > e && a - e <= SOFT_BEFORE_GAP_MIN) }

    // ---------- Paseos (25/10) ----------
    // WHOOP detectó solo los dos paseos del 24/10 (21:26–21:49 y 22:20–22:49, FC media 107/100, casi todo zona 0): con el pulso no
    // basta (no hay minutos intensos). Con movimiento grabado: minuto andando = ≥ 30 pasos; se juntan con pausas ≤ 10 min. Es un paseo si
    // dura ≥ 12 min, tiene ≥ 8 min andando, ≥ 40 pasos/min de media y FC media ≥ 26 % de la reserva (≈ 94 lpm). En 14–25/10 da los dos
    // paseos (21:26–21:48 y 22:20–22:50) y nada más: el paseo largo del 24/10 13:17–14:48 (FC 86) y la vuelta a casa (FC 97, 27 pasos/min)
    // no salen. Sin movimiento grabado no se detectan paseos.
    const val WALK_TYPE = "Caminar"

    /** 19/11: pulso medio mínimo de un paseo, en fracción de la reserva (antes 0,26 como las actividades). Paseos de WHOOP con
     *  pulso del móvil: 24/10 109 y 102 lpm, 7/11 112 y 108 (y las pesas del 2/11, 101); paseos falsos (andar por casa tras
     *  cenar): 10/11 95 y 18/11 94. Con FCR 59 / FCmáx 195: 0,26 → 94,4 lpm; 0,28 → 97,1 (en medio). */
    const val WALK_MIN_HRR = 0.28

    fun detectWalks(minutes: List<Pair<Long, Double>>, motion: Map<Long, MotionMinute>, hrMax: Double, rhr: Int = zoneRestingHr()): List<Pair<Long, Long>> {
        val elevated = rhr + WALK_MIN_HRR * (hrMax - rhr)
        val hrBy = HashMap<Long, Double>(minutes.size * 2)
        for ((k, v) in minutes) hrBy[k] = v
        val walk = motion.filterValues { it.steps >= 30 }.keys.sorted()
        val out = ArrayList<Pair<Long, Long>>()
        var i = 0
        while (i < walk.size) {
            val a = walk[i]; var b = a; var cnt = 1; var j = i + 1
            while (j < walk.size && walk[j] - b <= 11) { b = walk[j]; cnt++; j++ }
            val dur = b - a + 1
            val steps = (a..b).sumOf { motion[it]?.steps ?: 0 }
            val hrs = (a..b).mapNotNull { hrBy[it] }
            if (dur >= 12 && cnt >= 8 && steps >= 40 * dur && hrs.size >= dur * 0.6 && hrs.average() >= elevated) out.add(a to b)
            i = j
        }
        return out
    }

    /** [minutes] = (minuto unix, FC media de ese minuto) ordenados. Devuelve (primer minuto, último minuto) de cada actividad. */
    fun detectActivities(
        minutes: List<Pair<Long, Double>>, hrMax: Double, rhr: Int = zoneRestingHr(), motion: Map<Long, MotionMinute>? = null
    ): List<Pair<Long, Long>> {
        val res = hrMax - rhr
        val elevated = rhr + ACT_ELEVATED_HRR * res
        val core = rhr + ACT_CORE_HRR * res
        val z1 = rhr + ZONE_HRR[0] * res
        val out = ArrayList<Pair<Long, Long>>()
        val n = minutes.size
        var i = 0
        while (i < n) {
            if (minutes[i].second < elevated) { i++; continue }
            // Tramo elevado [s0, e0]: se corta con > 2 min por debajo o sin datos
            val s0 = i
            var e0 = i
            var j = i + 1
            while (j < n && minutes[j].first - minutes[e0].first <= ACT_MAX_LOW_MIN + 1) {
                if (minutes[j].second >= elevated) e0 = j
                j++
            }
            val coreIdx = (s0..e0).filter { minutes[it].second >= core }
            if (coreIdx.size >= ACT_MIN_CORE) {
                // Inicio = primer minuto del tramo elevado (22/10: funcional 21/10 empieza a las 18:27 con 102 lpm, como WHOOP;
                // antes, "adelantar mientras ≥ zona 1" daba 18:33). 19/10 y 20/10 siguen exactos.
                val s = s0
                var e = coreIdx.last()
                val lastCore = e
                var low = Double.MAX_VALUE
                for (k in e + 1..e0) {
                    val v = minutes[k].second
                    if (v >= low + ACT_RERISE_BPM) e = k
                    low = minOf(low, v)
                }
                // 25/10 (fútbol 24/10): tras el partido el pulso siguió en 110–125 y los paseos lo alargaban hasta las 21:48 (WHOOP
                // 21:07). Con movimiento grabado: si tras el último minuto intenso estás ≥ 10 min quieto (< 10 pasos y giro < 40),
                // acaba en el último minuto con movimiento. Los otros 7 entrenos con movimiento no cambian.
                if (motion != null) {
                    var lastMove = lastCore; var stillRun = 0
                    for (k in lastCore + 1..e) {
                        val mm = motion[minutes[k].first]
                        if (mm == null) { stillRun = 0; continue }
                        if (mm.steps >= 10 || mm.gyroDps >= 40f) { lastMove = k; stillRun = 0 }
                        else if (++stillRun >= ACT_STILL_CUT_MIN) { e = lastMove; break }
                    }
                }
                if (minutes[e].first - minutes[s].first + 1 >= ACT_MIN_MINUTES) out.add(minutes[s].first to minutes[e].first)
            }
            i = e0 + 1
        }
        return out
    }

    /**
     * Actividades suaves (28/10): pulso moderado sostenido sin minutos intensos (funcional ligero, partido tranquilo). Se usa DESPUÉS
     * de [detectActivities] y [detectWalks]: solo cuenta lo que no se solapa con [taken]. 14 días (14–28/10) con los entrenos de WHOOP:
     * funcional 22/10 18:07–18:42 (WHOOP 18:07–18:41), fútbol 26/10 21:06–22:14 (21:06–22:01), sin ningún falso positivo
     * (lo más parecido que no es entreno: media 95 lpm; aquí hace falta ≥ 100). Muchas combinaciones de parámetros dan lo mismo.
     */
    fun detectSoftActivities(
        minutes: List<Pair<Long, Double>>, hrMax: Double, rhr: Int = zoneRestingHr(), taken: List<Pair<Long, Long>> = emptyList()
    ): List<Pair<Long, Long>> {
        val res = hrMax - rhr
        val thr = rhr + SOFT_ELEVATED_HRR * res
        val meanThr = rhr + SOFT_MEAN_HRR * res
        val n = minutes.size
        if (n == 0) return emptyList()
        val t = LongArray(n) { minutes[it].first }
        val prefix = DoubleArray(n + 1).also { p -> for (k in 0 until n) p[k + 1] = p[k] + minutes[k].second }
        fun lowerBound(x: Long): Int { var lo = 0; var hi = n; while (lo < hi) { val m = (lo + hi) ushr 1; if (t[m] < x) lo = m + 1 else hi = m }; return lo }
        val half = SOFT_WINDOW_MIN / 2
        val sm = DoubleArray(n) { k ->
            val lo = lowerBound(t[k] - half); val hi = lowerBound(t[k] + half + 1)
            (prefix[hi] - prefix[lo]) / (hi - lo)
        }
        val out = ArrayList<Pair<Long, Long>>()
        var i = 0
        while (i < n) {
            if (sm[i] < thr) { i++; continue }
            val s = i; var e = i; var j = i + 1
            while (j < n && t[j] - t[e] <= SOFT_MAX_LOW_MIN + 1) { if (sm[j] >= thr) e = j; j++ }
            val len = t[e] - t[s] + 1
            val count = e - s + 1
            val mean = (prefix[e + 1] - prefix[s]) / count
            if (len >= SOFT_MIN_MINUTES && mean >= meanThr && count >= 0.8 * len &&
                taken.none { it.first < t[e] && it.second > t[s] } && !softNextToActivity(t[s], t[e], taken)) out.add(t[s] to t[e])
            i = e + 1
        }
        return out
    }

    // ---------- Deporte automático (29/10) ----------
    /**
     * Pone el deporte a una actividad detectada comparándola con TUS actividades anteriores con deporte (las importadas de WHOOP y
     * las que has clasificado tú): las 5 más parecidas en hora del día, día de la semana, duración, FC máxima y % de tiempo en cada
     * zona. Solo decide si al menos 4 de las 5 coinciden; si no, se queda "Sin clasificar".
     * Validado con los 213 entrenos del export de WHOOP usando solo los anteriores a cada uno: fútbol 65 de 67 bien (97 %), funcional
     * 48 de 63 (76 %; la mayoría de fallos eran "fuerza"), últimos 60 entrenos 38 bien / 4 mal / 18 sin decidir.
     */
    const val UNCLASSIFIED = "Sin clasificar"
    private val NOT_A_SPORT = setOf(UNCLASSIFIED, NAP_TYPE, "Otro", "Actividad")

    fun guessSport(s: ActivitySession, history: List<ActivitySession>): String? {
        val refs = history.filter { it.id != s.id && it.type !in NOT_A_SPORT && it.endMillis > it.startMillis }
        if (refs.size < 5) return null
        val k = 5
        val nb = refs.map { it to sportDistance(s, it) }.sortedBy { it.second }.take(k)
        val best = nb.groupingBy { it.first.type }.eachCount().maxByOrNull { it.value } ?: return null
        return if (best.value >= 4) best.key else null
    }

    private fun sportFeatures(a: ActivitySession): DoubleArray {
        val c = java.util.Calendar.getInstance().apply { timeInMillis = a.startMillis }
        val mins = intArrayOf(a.minutesZone0, a.minutesZone1, a.minutesZone2, a.minutesZone3, a.minutesZone4, a.minutesZone5)
        val tot = mins.sum().coerceAtLeast(1).toDouble()
        return doubleArrayOf(
            (c.get(java.util.Calendar.HOUR_OF_DAY) * 60 + c.get(java.util.Calendar.MINUTE)).toDouble(),
            c.get(java.util.Calendar.DAY_OF_WEEK).toDouble(),
            max(1.0, (a.endMillis - a.startMillis) / 60_000.0),
            a.maxHr.toDouble(),
            100 * mins[0] / tot, 100 * mins[1] / tot, 100 * mins[2] / tot, 100 * mins[3] / tot, 100 * mins[4] / tot, 100 * mins[5] / tot)
    }

    fun sportDistance(a: ActivitySession, b: ActivitySession): Double {
        val x = sportFeatures(a); val y = sportFeatures(b)
        var dm = kotlin.math.abs(x[0] - y[0]); dm = minOf(dm, 1440 - dm) / 60.0
        var d = 0.5 * dm * dm + (if (x[1] == y[1]) 0.0 else 1.0) + ln(x[2] / y[2]).let { it * it } + 0.5 * ((x[3] - y[3]) / 10).let { it * it }
        for (z in 4..9) d += 0.5 * ((x[z] - y[z]) / 20).let { it * it }
        return d
    }

    /** FC máx usada en zonas y esfuerzo: la mayor entre la de tu edad y la máxima real registrada. */
    fun hrMax(ageYears: Int): Double = max(tanaka(ageYears), cachedObserved.toDouble())

    fun hrMax(context: Context, ageYears: Int): Double { init(context); return hrMax(ageYears) }

    /** FC máx sin saber la edad (estrés): la registrada, o 195 (la tuya en WHOOP) si no hay. */
    fun hrMaxOrDefault(): Double = if (cachedObserved > 0) cachedObserved.toDouble() else 195.0

    fun observedHrMax(context: Context): Int? =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_HR_MAX, 0).takeIf { it > 0 }

    /** 0 = borrar (volver a la fórmula por edad). */
    fun setObservedHrMax(context: Context, bpm: Int) {
        // Si cambia, se rehacen zonas/esfuerzo/calorías de las actividades guardadas (AutoActivityScanner)
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (sp.getInt(KEY_HR_MAX, 0) != bpm) sp.edit().putInt(KEY_HR_MAX, bpm).putInt("act_recalc", 0).apply()
        cachedObserved = bpm
    }

    /** Si en una actividad alcanzas una FC más alta (y creíble), pasa a ser tu FC máx (como hace WHOOP). */
    fun updateObservedHrMax(context: Context, bpm: Int) {
        if (bpm !in 150..220) return
        val current = observedHrMax(context) ?: 0
        // 4/11: WHOOP NO sube la FC máxima con un entreno (fútbol 3/11 con máx 197 y la suya sigue en 195; solo la revisa al
        // actualizar las zonas, una vez al mes). Antes PulseApp la subía sola a 197 → zonas, esfuerzo y calorías distintos.
        // Solo se pone si aún no hay ninguna; después se cambia a mano en Sobre mí.
        if (current == 0) setObservedHrMax(context, bpm)
    }

    // ---------- Esfuerzo ----------

    // RONDA DE ESFUERZO (22/10) con los 10 entrenos de la API de WHOOP (zonas exactas) + 4 con pulso segundo a segundo:
    //   carga = Σ minutos · r · e^(8,41·r), r = (FC − FCR) / (FCmáx − FCR)   (sin umbral: lo suave apenas suma)
    //   esfuerzo = 2,014 · ln(1 + (carga + 50 · minutos de fuerza) / 10,418)
    // Fuerza/funcional: WHOOP suma carga MUSCULAR ("cardio 50 % / muscular 50 %"); aquí entra en la misma curva, proporcional a la duración
    // (v2 22/10: un bono fijo de +2,72 dejaba los funcionales 19 y 20/10 peor que antes; así quedan todos mejor o igual).
    // Antes (Banister, 0,64·e^(1,92·r), ≥45 % FCmáx, 4,14·ln(1+T/2,6)) daba fútbol 21/10 13,4 (WHOOP 8,8) y pickleball 13,9 (8,7).
    // Ahora (WHOOP): func 19/10 11,6 (11,5) · func 20/10 12,0 (12,6) · func 21/10 11,4 (11,1) · fútbol 21/10 9,8 (8,8) · fútbol 14/10 11,9 (12,6) ·
    // fútbol 15/10 10,3 (9,6) · fútbol 19/10 12,2 (12,8) · pickleball 9,3 (8,7) · paseo 3,3 (4,1). Error medio 2,2 → 0,56 (dejando uno fuera 0,94).
    // Esfuerzo v3 (24/10, 15 casos con pulso segundo a segundo o zonas de la API: 13 entrenos + 2 días): carga por minuto =
    // r·e^(5,005·r) + 0,0951 (r = reserva de FC; el 0,0951 hace que también cuente el rato tranquilo, como WHOOP: mañana 23/10
    // 2,6 = WHOOP 2,6) → esfuerzo = 4,252·ln(1 + (carga + 13,21·min de fuerza)/68,87). Error medio 0,83 → 0,35 (dejando uno
    // fuera 0,50): fútbol 22/10 15,1 (WHOOP 15,1; antes 13,8), fútbol 23/10 7,6 (7,6; antes 8,9), funcional 22/10 9,4 (8,6; 10,5),
    // día 22/10 16,4 (16,3; 14,2). Solo empeora el paseo 17/10, calculado por zonas (1,4 vs 4,1): pendiente de un paseo grabado.
    // Esfuerzo v4 (25/10, + 2 paseos y el partido del 24/10 segundo a segundo): WHOOP da a un paseo de 24–30 min a 100–107 lpm
    // 4,6–4,9 aunque casi todo es zona 0 → los paseos llevan carga por minuto propia, como la fuerza. 18 casos: error medio 0,57 → 0,21
    // (dejando uno fuera 0,46): paseos 24/10 4,9/5,1 (WHOOP 4,8/4,6; antes 2,8/2,4), paseo 17/10 3,7 (4,1), fútbol 24/10 18,4 (18,4).
    const val STRAIN_SCALE = 4.5300296
    const val STRAIN_TRIMP_REF = 90.426399
    const val STRAIN_EXP = 5.1623827
    const val STRAIN_BASE_PER_MIN = 0.1208666
    const val STRENGTH_LOAD_PER_MIN = 14.613395
    const val WALK_LOAD_PER_MIN = 4.3826189
    const val DEFAULT_RESTING_HR = 58

    /** Fuerza / funcional: WHOOP les suma carga muscular. */
    fun isStrength(type: String?): Boolean {
        val t = type?.lowercase() ?: return false
        return "funcional" in t || "fuerza" in t || "crossfit" in t || "gimnasio" in t || "pesas" in t
    }

    /**
     * Pesas / "Entrenamiento de fuerza" (3/11): WHOOP ("Entrenador de fuerza") les suma MUCHA menos carga muscular que al funcional.
     * Export: 8 sesiones de fuerza/potencia → carga muscular por minuto de mediana ≈ 4 (funcional, 62 sesiones: 14). Ejemplo: 60 min a
     * 92–93 lpm de media = fuerza 4,3–4,6, funcional 54 min a 91 = 10,7. Pesas 2/11 19:04–19:31: solo pulso 2,5, WHOOP 4,46 → 3,05/min;
     * con la carga del funcional PulseApp daba 8,3–8,6. Con 4,2/min: 4,9.
     */
    fun isWeights(type: String?): Boolean {
        val t = type?.lowercase() ?: return false
        return "funcional" !in t && "crossfit" !in t && ("fuerza" in t || "pesas" in t || "gimnasio" in t || "potencia" in t)
    }
    const val WEIGHTS_LOAD_PER_MIN = 4.2

    /** Paseo / caminar / senderismo: WHOOP también les suma carga por minuto (25/10). */
    fun isWalk(type: String?): Boolean {
        val t = type?.lowercase() ?: return false
        return "caminar" in t || "paseo" in t || "senderismo" in t || "andar" in t
    }

    /** Minutos "de fuerza equivalentes" de una actividad: fuerza = sus minutos; paseo = sus minutos × 4,38/14,61; resto 0. */
    fun muscleMinutes(type: String?, minutes: Double): Double = when {
        minutes <= 0 -> 0.0
        isWeights(type) -> minutes * WEIGHTS_LOAD_PER_MIN / STRENGTH_LOAD_PER_MIN
        isStrength(type) -> minutes
        isWalk(type) -> minutes * WALK_LOAD_PER_MIN / STRENGTH_LOAD_PER_MIN
        else -> 0.0
    }

    /**
     * 5/11: minutos "de fuerza equivalentes" de UNA actividad. Si tiene series registradas en el entrenador de fuerza, la carga
     * muscular sale de ellas ([Strength.muscleLoad]); si no, de su tipo y duración ([muscleMinutes]).
     */
    fun sessionMuscleMinutes(type: String?, startMillis: Long, endMillis: Long): Double {
        val log = Strength.logOverlapping(startMillis, endMillis)
        if (log != null && log.setCount > 0) return Strength.muscleLoad(log, bodyKg()) / STRENGTH_LOAD_PER_MIN
        return muscleMinutes(type, (endMillis - startMillis) / 60000.0)
    }

    @Suppress("UNUSED_PARAMETER")
    fun trimp(
        minutes: Double, hr: Int, restingHr: Int, hrMax: Double, male: Boolean = true, withBase: Boolean = true, floor: Double = 0.0
    ): Double {
        if (minutes <= 0) return 0.0
        val reserve = (hrMax - restingHr).coerceAtLeast(20.0)
        val hrr = ((hr - restingHr) / reserve - floor).coerceIn(0.0, 1.1)
        return minutes * (hrr * exp(STRAIN_EXP * hrr) + if (withBase) STRAIN_BASE_PER_MIN else 0.0)
    }

    fun strainFromTrimp(trimp: Double, strengthMinutes: Double = 0.0): Double =
        (STRAIN_SCALE * ln(1.0 + (max(0.0, trimp) + STRENGTH_LOAD_PER_MIN * max(0.0, strengthMinutes)) / STRAIN_TRIMP_REF)).coerceIn(0.0, 21.0)

    /**
     * Esfuerzo del día + la carga muscular de [strengthMinutes] minutos de fuerza/funcional (se suma en la misma curva)
     * + la base por minuto de las actividades ([activityMinutes], 27/10): el pulso del día va SIN base (ver [strainOf]).
     */
    fun addStrength(strain: Double, strengthMinutes: Double, activityMinutes: Double = 0.0): Double {
        if (strengthMinutes <= 0 && activityMinutes <= 0) return strain
        val t = STRAIN_TRIMP_REF * (kotlin.math.exp(strain / STRAIN_SCALE) - 1.0) + STRAIN_BASE_PER_MIN * max(0.0, activityMinutes)
        return strainFromTrimp(t, max(0.0, strengthMinutes))
    }

    /** Minutos de actividades que llevan la base por minuto en el esfuerzo del día (todas menos las siestas). */
    fun activityLoadMinutes(type: String?, minutes: Double): Double = if (minutes <= 0 || type == NAP_TYPE || isWalk(type)) 0.0 else minutes

    /**
     * 11/11: carga muscular de una actividad en el esfuerzo del DÍA. Los paseos no suman nada aparte de su pulso (IA de WHOOP: "añadir el paseo
     * no supone sumar esfuerzo por duplicado"). 20 ciclos de WHOOP (check/n30/Z11.kt, código real): 0,52 → 0,43; los 3 días con paseos de
     * WHOOP mejoran (8/11 5,55 → 3,98 con WHOOP 4,04; 24/10 18,92 → 18,72 / 18,75; 7/11 19,47 → 19,31 / 19,27). El esfuerzo del propio paseo no cambia.
     */
    fun dayMuscleMinutes(type: String?, startMillis: Long, endMillis: Long): Double =
        if (isWalk(type)) 0.0 else sessionMuscleMinutes(type, startMillis, endMillis)

    /**
     * Esfuerzo del DÍA (27/10): sin la base por minuto. Con ella, 24 h de pulso en reposo sumaban 2,5–3 puntos que WHOOP no da
     * (noche 26→27: 2,8 vs 0,2; día 25/10 6,7 vs 4,1). La base solo cuenta dentro de las actividades ([addStrength]).
     */
    fun strainOf(
        readings: List<Pair<Long, Int>>, restingHr: Int?, hrMax: Double, male: Boolean = true, maxGapMinutes: Double = 5.0,
        sleepWindow: Pair<Long, Long>? = null, activities: List<Pair<Long, Long>> = emptyList()
    ): Double {
        if (readings.size < 2) return 0.0
        val rhr = restingHr ?: DEFAULT_RESTING_HR
        var total = 0.0
        for (i in 1 until readings.size) {
            val dt = (readings[i].first - readings[i - 1].first) / 60000.0
            if (dt <= 0 || dt > maxGapMinutes) continue
            val t = readings[i].first
            val asleep = sleepWindow != null && t in sleepWindow.first..sleepWindow.second
            val inAct = activities.any { t in it.first..it.second }
            val floor = if (inAct) 0.0 else if (asleep) SLEEP_STRAIN_FLOOR else DAY_STRAIN_FLOOR
            total += trimp(dt, readings[i].second, rhr, hrMax, male, withBase = false, floor = floor)
        }
        return strainFromTrimp(total)
    }

    /**
     * 30/10: dormido, el pulso que pasa poco de la FC en reposo (< 5 % de la reserva) no suma esfuerzo. Antes la noche sola daba
     * 0,7–0,8 (WHOOP 0,2 las noches 26→27 y 29→30). Con 11 ciclos de WHOOP 20→30/10: error medio 0,59 → 0,45 y ningún día
     * empeora (quitarlo también de día bajaba el día de descanso 25/10 de 4,3 a 2,5 con WHOOP 4,1 → solo dormido).
     */
    const val SLEEP_STRAIN_FLOOR = 0.05

    /**
     * 11/11: despierto y FUERA de las actividades, el pulso que pasa menos del 3 % de la reserva sobre la FCR no suma esfuerzo
     * (dentro de las actividades no se toca). 20 ciclos de WHOOP 20/10→10/11 (check/n30/Z9b.kt, FCR 59, ventanas de WHOOP):
     * error medio 0,77 → 0,52; octubre 0,38 → 0,26 y noviembre 1,16 → 0,77 (mejoran las dos mitades por separado); días de descanso
     * 25/10 +0,5 → −0,6 y 1/11 +0,9 → −0,1. 10/11: 12,0 → 11,7 (WHOOP 10,9). Sigue sin explicar el 2/11 (+2,7).
     */
    const val DAY_STRAIN_FLOOR = 0.03

    // ---------- Recuperación ----------

    /**
     * Recuperación (30/10): lineal + PERCENTIL de la VFC de hoy entre tus últimas 30 noches (WHOOP satura en los extremos:
     * una VFC muy alta o muy baja respecto a lo habitual pesa menos que la recta). 193 noches de WHOOP (export + API con decimales),
     * línea base calculada como en BaselineProvider: validación cruzada 4,67 → 3,92; ajustando hasta el 14/09 y probando en las
     * 46 noches siguientes 4,57 → 4,07; con la VFC/FCR de PulseApp en 23→30/10 5,6 → 4,1. El sueño sigue sin aportar (≤ 0,07).
     *   recuperación = 44,89 + 39,11 · (ln VFC − EWMA14) − 0,4969 · (FCR − EWMA14) + 37,54 · Φ((ln VFC − media 30) / sd 30)
     * (antes: 64,28 + 89,74 · ΔlnVFC − 0,4625 · ΔFCR, sin percentil).
     */
    const val REC_BIAS = 44.8897
    const val REC_K_HRV = 39.1063
    const val REC_K_RHR = 0.4969
    const val REC_K_PCT = 37.5384
    /** Variación típica de ln VFC en 30 noches (tu historial: 0,196), si aún no hay 7 noches. */
    const val REC_LN_SD_DEFAULT = 0.196

    /** Función de distribución normal Φ(x) (Abramowitz–Stegun 7.1.26, error < 2e-7), igual en iOS. */
    fun normalCdf(x: Double): Double {
        val z = kotlin.math.abs(x) / kotlin.math.sqrt(2.0)
        val t = 1.0 / (1.0 + 0.3275911 * z)
        val erf = 1.0 - (((((1.061405429 * t - 1.453152027) * t) + 1.421413741) * t - 0.284496736) * t + 0.254829592) * t * exp(-z * z)
        return if (x >= 0) 0.5 * (1.0 + erf) else 0.5 * (1.0 - erf)
    }
    /**
     * Línea base de partida (23/10): la de WHOOP el 14/10, antes de usar PulseApp (media ponderada de 14 días de tus
     * 30 noches anteriores en WHOOP: VFC 88 ms, FC reposo 58,5). BaselineProvider parte de aquí y cada noche propia la mueve.
     */
    const val FALLBACK_HRV = 88.0
    const val FALLBACK_RHR = 58.5

    data class RecoveryResult(
        val total: Int,
        val hrvDeltaPct: Double?,   // % de tu VFC frente a tu media (+10 = un 10 % por encima)
        val rhrDelta: Double?,      // lpm frente a tu media
        val respPenalty: Boolean,
        val usedPersonalBaseline: Boolean
    )

    /**
     * 14/11: escalón de WHOOP desde el 10/11 (el día de su versión 5.78). Con la VFC/FCR EXACTAS de WHOOP la fórmula acertaba hasta el
     * 9/11 (23/10–9/11: sesgo −0,9, 18 noches) y desde el 10/11 se queda corta SIEMPRE lo mismo: −8, −8, −8, −5, −8 (59 a 95, sin cambiar
     * con el nivel). +7,4 a partir de esa fecha: esas 5 noches 7,4 → 1,2 de error (dejando cada una fuera), 23/10–14/11 4,13 → 2,78.
     * Las noches de antes del 10/11 se calculan sin él (así salían en WHOOP).
     * 25/11: desde el 23/11 WHOOP lo ha QUITADO. Con su VFC/FCR la fórmula con el escalón da +11, +8, +9 (23, 24, 25/11) y sin él +4, +1, +2;
     * del 10 al 22/11 sigue haciendo falta (con él −1…+4, sin él −3…−8). Solo se aplica del 10 al 22/11.
     */
    const val REC_WHOOP_STEP = 7.4
    const val REC_WHOOP_STEP_SINCE = "2026-11-10"
    const val REC_WHOOP_STEP_UNTIL = "2026-11-22"
    fun inStepWindow(date: String?): Boolean {
        val d = date ?: java.time.LocalDate.now().toString()
        return d >= REC_WHOOP_STEP_SINCE && d <= REC_WHOOP_STEP_UNTIL
    }
    /** 2.º escalón (10/12): desde el 1/12, con la VFC/FCR EXACTAS de WHOOP la fórmula sale −4, −6, −4, −3, −5, −3, −3, −6, −9, −3 (10 noches seguidas,
     *  media −4,6), la misma huella que el del 10–22/11. Abierto hasta que WHOOP lo quite (entonces se pone la fecha de fin). Solo la fórmula general. */
    const val REC_WHOOP_STEP2 = 4.6
    const val REC_WHOOP_STEP2_SINCE = "2026-12-01"
    /** Fin (22/12): con la VFC/FCR de WHOOP y el escalón, 1–17/12 −1…+4 (MAE 1,2) pero 21 y 22/12 −6 y −6; sin él −3 y −1.
     *  Con el castigo de respiración + temperatura (18 y 20/12), error 18–22/12 según el último día con escalón: 17/12 13, 18–19/12 8,
     *  20/12 12, 21/12 15, sin fin 20 (suma de errores) → hasta el 19/12. Igual que el del 10–22/11, empieza y acaba de golpe. */
    const val REC_WHOOP_STEP2_UNTIL = "2026-12-19"
    /** 3.er escalón, hacia ABAJO (29/12): desde el 26/12, con la VFC/FCR EXACTAS de WHOOP la fórmula sale +7, (+13 → −1 con el castigo
     *  de respiración + temperatura del 27/12), +8, +8 → −7,7 (media de las 3 noches sin señales de enfermedad). Abierto hasta que WHOOP lo quite. */
    const val REC_WHOOP_STEP3 = -7.7
    const val REC_WHOOP_STEP3_SINCE = "2026-12-26"
    fun recoveryStep(date: String?): Double {
        val d = date ?: java.time.LocalDate.now().toString()
        return if (inStepWindow(d)) REC_WHOOP_STEP
            else if (d >= REC_WHOOP_STEP2_SINCE && d <= REC_WHOOP_STEP2_UNTIL) REC_WHOOP_STEP2
            else if (d >= REC_WHOOP_STEP3_SINCE) REC_WHOOP_STEP3 else 0.0
    }

    /** Coeficientes de la recuperación [base, VFC, FCR, percentil]: los personales del export de WHOOP si mejoran a los generales. */
    @Volatile private var personalRecCoef: DoubleArray? = null
    private const val KEY_REC_PERSONAL = "rec_personal_coef"
    fun recoveryCoefficients(): DoubleArray = personalRecCoef ?: doubleArrayOf(REC_BIAS, REC_K_HRV, REC_K_RHR, REC_K_PCT)
    fun hasPersonalRecovery(): Boolean = personalRecCoef != null
    fun setPersonalRecovery(context: Context, coef: DoubleArray?) {
        personalRecCoef = coef
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString(KEY_REC_PERSONAL, coef?.joinToString(";") { it.toString() }).apply()
    }

    /** Las 3 entradas de la fórmula: [Δ ln VFC frente a la EWMA, Δ FCR, percentil de la VFC entre tus 30 noches]. */
    fun recoveryFeatures(hrv: Double?, restingHr: Int?, b: PersonalBaseline?): DoubleArray {
        val lnRef = b?.lnHrvMean ?: ln(FALLBACK_HRV)
        val delta = hrv?.takeIf { it > 0 }?.let { ln(it) - lnRef }
        val rhrDelta = if (restingHr != null) restingHr - (b?.avgRestingHr ?: FALLBACK_RHR) else null
        val lnToday = hrv?.takeIf { it > 0 }?.let { ln(it) } ?: (lnRef - 0.1)
        val mu = b?.lnHrvMean30 ?: lnRef
        val sdLn = if (b?.lnHrvMean30 != null) b.lnHrvSd else REC_LN_SD_DEFAULT
        return doubleArrayOf(delta ?: -0.1, rhrDelta ?: 0.0, normalCdf((lnToday - mu) / sdLn))
    }

    /**
     * [date] = día de la noche (yyyy-MM-dd); null = hoy. [sleepScore] = calificación del sueño de esa noche (solo la usa la
     * calibración personal v2, 21/11; si falta, su media). Coeficientes personales de 7 números = [base, VFC, FCR, percentil,
     * calificación, escalón personal desde el 10/11, calificación media]: con ellos NO se suma el escalón general del usuario.
     */
    /**
     * 24/11: dormir poco baja la recuperación de WHOOP más de lo que explican la VFC y la FCR. Error de la fórmula (con los valores de
     * WHOOP) en noches de < 5 h: Nico −22, Pablo −10, tú −5; de 5 a 7 h casi nada. Ajuste conjunto de las 3 personas (417 noches):
     * −6 puntos por cada hora por debajo de 6 h dormido. Dejando a cada persona fuera: Nico 7,28 → 6,32, Pablo 5,67 → 5,37, tú 3,95 → 4,01;
     * ajustando con tus noches y las de Pablo hasta el 1/9 y probando después: Nico 7,28 → 6,32, Pablo 5,89 → 5,67, tú 4,28 → 4,38 (por una
     * noche de 3,5 h que ya estaba en 9). Solo con los números generales (la calibración personal ya incluye la calificación del sueño).
     * [asleepMinutes] null = sin esta corrección (p. ej. el despertador inteligente, a media noche).
     */
    const val SHORT_SLEEP_MIN = 360
    const val SHORT_SLEEP_K = 6.0

    /**
     * Respiración y temperatura altas A LA VEZ (20/12): con la VFC/FCR EXACTAS de WHOOP la fórmula salía 41 (W 30) el 18/12 y 47 (W 29) el 20/12,
     * las dos únicas noches de 202 (export + API) con la respiración ≥ +0,7 rpm Y la temperatura de la piel ≥ +0,8 °C sobre sus medias de 30 noches.
     * Con solo la respiración alta (11 noches, +0,63…+1,0) o solo la temperatura (+0,8…+1,7, 10 noches) WHOOP NO baja la recuperación (error
     * medio ≈ 0). El castigo de antes (−12 por cada z > 2 de respiración, sin temperatura) empeoraba: 3,711 → 3,723; con este 3,711 → 3,604.
     * PROVISIONAL: 2 noches (14 = media de 11 y 18). Las más cerca de saltar: 28/9 (+0,94 / +0,71 °C, error +4) y 4/6 (+0,65 / +0,74, +1).
     */
    const val ILL_RESP_DELTA = 0.7
    const val ILL_TEMP_DELTA = 0.8
    const val ILL_PENALTY = 14.0

    fun recovery(hrv: Double?, restingHr: Int?, respiratoryRate: Double?, b: PersonalBaseline?, date: String? = null,
                 sleepScore: Int? = null, asleepMinutes: Int? = null, skinTempDiff: Double? = null): RecoveryResult {
        val lnRef = b?.lnHrvMean ?: ln(FALLBACK_HRV)
        val delta = hrv?.takeIf { it > 0 }?.let { ln(it) - lnRef }
        val rhrDelta = if (restingHr != null) restingHr - (b?.avgRestingHr ?: FALLBACK_RHR) else null
        val f = recoveryFeatures(hrv, restingHr, b)
        val c = recoveryCoefficients()
        var score = c[0] + c[1] * f[0] - c[2] * f[1] + c[3] * f[2] + if (c.size >= 7) {
            c[4] * (sleepScore?.toDouble() ?: c[6]) + if (inStepWindow(date)) c[5] else 0.0
        } else recoveryStep(date) - SHORT_SLEEP_K * maxOf(0, SHORT_SLEEP_MIN - (asleepMinutes ?: SHORT_SLEEP_MIN)) / 60.0
        var penalty = false
        if (respiratoryRate != null && respiratoryRate in 8.0..25.0 && b?.respMean != null && skinTempDiff != null &&
            respiratoryRate - b.respMean >= ILL_RESP_DELTA && skinTempDiff >= ILL_TEMP_DELTA) {
            score -= ILL_PENALTY; penalty = true
        }
        val total = Math.round(score).toInt().coerceIn(1, 99)
        return RecoveryResult(total, delta?.let { (exp(it) - 1) * 100 }, rhrDelta, penalty, b != null)
    }

    // ---------- Sueño ----------

    /**
     * Calificación del sueño como WHOOP (17/12) = 29,605 + 0,41141·horas vs necesidad (máx 100) + 0,13487·eficiencia
     * − 0,30085·R + 0,00489·R², R = regularidad (mín. 31, donde la curva toca fondo), REDONDEADO (antes se truncaba).
     * WHOOP castiga más la regularidad baja y premia más la alta que una recta. 249 noches (export abr–oct + API 27/10→17/12):
     * error medio 1,88 → 1,51 (±2: 74 → 83 %), dejando una fuera 1,57; ajustando solo con el export y probando la API (oct–dic)
     * 1,92 → 1,27; export + octubre–noviembre → diciembre 2,18 → 1,35. Con los datos de WHOOP 14–17/12: 88/90/90/89 → 88/92/93/90
     * (WHOOP 89/92/94/91). Antes: 0,281·horas + 0,202·eficiencia + 0,288·regularidad + 19,6 truncado.
     * [consistency] null → se usa 66 (tu media en WHOOP).
     */
    fun sleepScore(hoursVsNeedPct: Int, efficiencyPct: Int?, consistencyPct: Int?): Int {
        val r = maxOf((consistencyPct ?: 66).toDouble(), 31.0)
        val v = 29.605 + 0.41141 * hoursVsNeedPct.coerceIn(0, 100) + 0.13487 * (efficiencyPct ?: 93) - 0.30085 * r + 0.00489 * r * r
        return Math.round(v).toInt().coerceIn(0, 100)
    }

    /**
     * Regularidad 0–100 como WHOOP (18/10): cuánto se solapa la última noche con cada una de las 3 anteriores
     * (intersección / unión del tramo en cama, por hora del día), en media, menos 7.
     * Ajustado con las 145 noches del export de WHOOP: error medio 4,9 puntos, 87 % a ±10 (la fórmula anterior, por la
     * desviación de la hora de dormirse, fallaba 27 puntos de media). [nightsOldestFirst] = (minuto de inicio, minuto de fin)
     * de cada noche, la última es la que se califica. Null con menos de 2 noches.
     */
    /**
     * 26/10: WHOOP mide la regularidad en hora "del cuerpo", sin el cambio de hora (con sus propias horas de 9 noches: en hora
     * local la noche 25→26 da 54 %, sin cambio de hora 67 %, WHOOP 66 %; error medio 4,7 → 3,5). Pasa la noche [date]
     * (inicio [s], fin [e] en minutos del día, hora local) a hora de invierno: en verano se resta 1 h.
     */
    fun standardNight(date: String, s: Int, e: Int): Pair<Int, Int> {
        val d = try { java.time.LocalDate.parse(date) } catch (ex: Exception) { return s to e }
        val tz = java.util.TimeZone.getDefault()
        val zone = java.time.ZoneId.systemDefault()
        fun shift(day: java.time.LocalDate, minute: Int): Int {
            val t = day.atStartOfDay(zone).toInstant().toEpochMilli() + minute * 60_000L
            return (tz.getOffset(t) - tz.rawOffset) / 60_000
        }
        val startDay = if (s > e) d.minusDays(1) else d
        return (s - shift(startDay, s)) to (e - shift(d, e))
    }

    /**
     * 2/11: cada noche cuenta con las SIESTAS de su día (las que empiezan entre las 12:00 de la víspera y las 12:00 del día en que
     * acaba la noche) y la corrección pasa de −7 a −4. 44 noches de la API de WHOOP (20/09 → 2/11, 3 con siesta antes): error medio
     * 4,49 → 3,26; las dos mitades por separado piden −4 (20/09–15/10: 3,78; 16/10–2/11: 2,67, con −7 4,17 / 4,00). El −7 salió del
     * export (abril–octubre); WHOOP parece haberlo cambiado. [napsOldestFirst] va alineado con las noches (null = sin siestas).
     */
    const val CONSISTENCY_OFFSET = 4

    fun sleepConsistency(nightsOldestFirst: List<Pair<Int, Int>>, napsOldestFirst: List<List<Pair<Int, Int>>>? = null): Int? {
        if (nightsOldestFirst.size < 2) return null
        // Eje desde las 12:00: la noche queda en un tramo continuo [ini, fin)
        fun axis(n: Pair<Int, Int>): Pair<Int, Int> {
            val s = ((n.first - 720) % 1440 + 1440) % 1440
            var e = ((n.second - 720) % 1440 + 1440) % 1440
            if (e <= s) e += 1440
            return s to e
        }
        val sets = nightsOldestFirst.mapIndexed { i, n -> listOf(axis(n)) + (napsOldestFirst?.getOrNull(i) ?: emptyList()).map { axis(it) } }
        fun overlap(a: List<Pair<Int, Int>>, b: List<Pair<Int, Int>>): Int =
            a.sumOf { x -> b.sumOf { y -> (minOf(x.second, y.second) - maxOf(x.first, y.first)).coerceAtLeast(0) } }
        fun unionLen(v: List<Pair<Int, Int>>): Int {
            val l = v.sortedBy { it.first }; var tot = 0; var cs = l[0].first; var ce = l[0].second
            for (k in 1 until l.size) { val (a, b) = l[k]; if (a <= ce) ce = maxOf(ce, b) else { tot += ce - cs; cs = a; ce = b } }
            return tot + ce - cs
        }
        val last = sets.last()
        val prev = sets.dropLast(1).takeLast(3)
        val j = prev.map { p -> val u = unionLen(last + p); if (u > 0) overlap(last, p).toDouble() / u else 0.0 }.average()
        return (j * 100 - CONSISTENCY_OFFSET).roundToInt().coerceIn(0, 100)
    }

    /** Siestas del día de la noche que acaba el [nightDate] (yyyy-MM-dd): empiezan entre las 12:00 de la víspera y las 12:00 de ese día. */
    fun napsForNight(sessions: List<com.pulseapp.android.data.ActivitySession>, nightDate: String,
                     zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): List<com.pulseapp.android.data.ActivitySession> {
        val d = try { java.time.LocalDate.parse(nightDate) } catch (e: Exception) { return emptyList() }
        val to = d.atTime(12, 0).atZone(zone).toInstant().toEpochMilli()
        val from = to - 86_400_000L
        return sessions.filter { it.type == NAP_TYPE && it.startMillis in from until to }
    }

    /** Siestas como (minuto de inicio, minuto de fin) del día en hora de invierno, para [sleepConsistency]. */
    fun napMinutes(naps: List<com.pulseapp.android.data.ActivitySession>, zone: java.time.ZoneId = java.time.ZoneId.systemDefault()): List<Pair<Int, Int>> =
        naps.map { n ->
            val a = java.time.Instant.ofEpochMilli(n.startMillis).atZone(zone); val b = java.time.Instant.ofEpochMilli(n.endMillis).atZone(zone)
            standardNight(a.toLocalDate().toString(), a.hour * 60 + a.minute, b.hour * 60 + b.minute)
        }

    /**
     * Minutos que restan las siestas a la necesidad de la noche (2/11). WHOOP resta el tiempo DORMIDO de la siesta (need_from_recent_nap:
     * 29/09 −65,5 de 69 en cama, 1/10 −58,7 de 59,8, 1/11 −91,6 de 98,9 → 95 %).
     */
    fun napNeedMinutes(naps: List<com.pulseapp.android.data.ActivitySession>): Int = naps.sumOf { NapStages.asleepMinutes(it) }
    const val NAP_ASLEEP_FRACTION = 0.95

    /**
     * Minutos extra de sueño por el esfuerzo del día (30/10): 0,0386 · esfuerzo^2,527, ajustado con 32 noches de la API de WHOOP
     * (need_from_recent_strain frente al esfuerzo del ciclo anterior, 27/09→30/10): error medio 0,8 min dejando cada noche fuera
     * (la de antes, 6 min por punto desde 8, 3,9). 4 → 1 min, 8 → 7, 12 → 21, 14 → 31, 16 → 43, 19 → 66.
     */
    fun sleepNeedFromStrain(strain: Double): Int = if (strain <= 0) 0 else (0.0386 * strain.pow(2.527)).roundToInt()
}

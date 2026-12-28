package com.pulseapp.android

import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * Fases del sueño (Despierto / Ligero / Profundo / REM) con movimiento + pulso + VFC, minuto a minuto.
 *
 * Se ejecuta SOLO sobre la ventana que ya detectó [SleepDetector] y SOLO si esa noche hay movimiento
 * (motion_minutes.csv, "Movimiento y pasos" activado). Sin movimiento no se inventan fases.
 *
 * Calibrado con WHOOP (15→16 y 16→17/10, las dos noches con movimiento). 17/10: REM más fácil al final de la
 * noche (umbral −0,4 → 0,0 según avanza; antes −0,3 fijo daba 76 min de REM frente a 131 de WHOOP) y la noche
 * empieza en el primer tramo de ≥15 min dormido y acaba en el último minuto dormido (antes contaba como
 * "despierto" el rato en la cama antes de dormirse: 1:05 frente a 0:15 de WHOOP).
 *
 * 1) DESPIERTO. Un minuto es "agitado" si hay movimiento (≥10 s moviéndose o pasos) y el pulso sube ≥6 lpm sobre su
 *    base local (percentil 33 de ±20 min), o hay movimiento fuerte (≥30 s), o el pulso sube ≥15 lpm con giro/cambio
 *    de postura. Cada grupo de minutos agitados (huecos ≤2 min) se amplía 1 min antes y hasta 2 min después
 *    mientras el pulso siga ≥6 lpm alto. Solo cuenta como despertar si dura ≥3 min o el pulso sube ≥12 lpm.
 * 2) Del resto de minutos (lejos de un despertar, ±2 min) se miran dos señales respecto a la mediana de los 90 min
 *    de alrededor (así se quita la subida natural de VFC y la bajada de pulso a lo largo de la noche):
 *      - PROFUNDO: VFC (RMSSD de 7 min, en logaritmo) por encima de la mediana local y pulso ≥0,5 lpm por debajo
 *        de la local. El umbral de VFC sube un poco hacia el final de la noche (más profundo al principio).
 *      - REM: VFC por debajo de la local (≥0,4 al principio, ≥0,2 a mitad, ≥0 al final: el REM se alarga al
 *        final de la noche) y pulso igual o por encima de la local. No hay REM en los primeros 45 min ni
 *        profundo en los últimos 45 min.
 *      - LIGERO: todo lo demás. Los tramos de profundo/REM de menos de 4 min pasan a ligero.
 */
object SleepStager {

    const val AWAKE = 0
    const val LIGHT = 1
    const val DEEP = 2
    const val REM = 3

    // Despierto
    private const val WAKE_MOVE_SECS = 10
    private const val WAKE_SPIKE = 6.0
    private const val WAKE_BIG_MOVE_SECS = 30
    private const val WAKE_SPIKE_HIGH = 15.0
    private const val WAKE_GAP = 2
    private const val WAKE_TAIL = 2
    private const val WAKE_MIN_MINUTES = 3
    private const val WAKE_MIN_SPIKE = 12.0

    // Profundo / REM — RONDA GRANDE 22/10: ajustados a la vez con las 7 noches con movimiento y WHOOP (16→22/10).
    // Error medio por noche: ligero 34→14 min, profundo 21→16, REM 28→13, VFC 4,3→4,3 ms (antes: ventana 91, profundo 0/0,3/−0,5,
    // REM −0,2/0,4/0). Arnés: /home/claude/check/tune (TStager.kt + Tune.kt).
    private const val LOCAL_WINDOW = 61
    private const val DEEP_HRV = -0.05
    private const val DEEP_HRV_SLOPE = 0.0
    private const val DEEP_HR = -0.5
    private const val REM_HRV = -0.1
    private const val REM_HRV_SLOPE = 0.3
    private const val REM_HR = -1.0
    private const val REM_NO_FIRST_MIN = 45
    private const val DEEP_NO_LAST_MIN = 45
    private const val MIN_RUN = 4

    private const val MIN_WINDOW_MINUTES = 90
    /** La noche empieza en el primer tramo de al menos estos minutos sin despertar (24/10: 15 → 10). */
    /** 20/11: 10 → 8. Noche 19→20/11: quieto 23:11–23:19 (9 min) y luego dos vueltas en la cama; con 10 el inicio pasaba a 23:27 (WHOOP 23:11). */
    private const val ONSET_RUN = 7   // 1/12: 8 → 7 (00:12–00:18 dormido y una vuelta a las 00:20 → empezaba 00:22, WHOOP 00:11)
    /** Tramo quieto antes de un cambio de postura que adelanta el inicio (24/10: 15 → 10; la noche 23→24 empezaba 15 min tarde).
     *  12/11: 10 → 9. Noche 11→12: quieto 23:31–23:39 (9 min), giro con 9 pasos a las 23:40, y PulseApp empezaba a las 23:42 (WHOOP 23:31).
     *  27 noches (check/n12, código real): solo cambia esa → 23:31, VFC 86,0 → 84,4 (W 82,1); con 8 sale igual. */
    private const val ONSET_STILL = 9
    private const val MIN_MOTION_COVERAGE = 0.6

    class Result(val startMinute: Long, val stages: IntArray, val rawFrac: DoubleArray? = null) {
        val minutes get() = stages.size
        fun count(stage: Int) = stages.count { it == stage }
        val awakeMinutes get() = count(AWAKE)
        val lightMinutes get() = count(LIGHT)
        val deepMinutes get() = count(DEEP)
        val remMinutes get() = count(REM)
        val asleepMinutes get() = minutes - awakeMinutes
        val efficiencyPct get() = if (minutes > 0) (asleepMinutes * 100 / minutes).coerceIn(0, 100) else 0
        /** Número de despertares (tramos "despierto" seguidos). */
        val awakenings: Int
            get() {
                var n = 0
                for (i in stages.indices) if (stages[i] == AWAKE && (i == 0 || stages[i - 1] != AWAKE)) n++
                return n
            }
        val startMillis get() = startMinute * 60_000L
        val endMillis get() = (startMinute + minutes) * 60_000L
    }

    data class HrReading(val timeMillis: Long, val bpm: Int, val rr: List<Double>)

    private val tsFormat = ThreadLocal.withInitial { SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US) }

    /** Lee hr_log.csv (solo las lecturas entre [fromMillis] y [toMillis]). */
    fun parseHr(file: File, fromMillis: Long, toMillis: Long): List<HrReading> {
        if (!file.exists()) return emptyList()
        val fmt = tsFormat.get()!!
        val fromStr = fmt.format(java.util.Date(fromMillis))
        val toStr = fmt.format(java.util.Date(toMillis))
        val out = ArrayList<HrReading>()
        file.forEachLine { line ->
            if (line.length < 21 || line[0] != '2') return@forEachLine
            val ts = line.substring(0, 19)
            if (ts < fromStr || ts > toStr) return@forEachLine
            val c1 = line.indexOf(',', 19)
            if (c1 < 0) return@forEachLine
            val c2 = line.indexOf(',', c1 + 1)
            val bpmStr = if (c2 < 0) line.substring(c1 + 1) else line.substring(c1 + 1, c2)
            val bpm = bpmStr.trim().toIntOrNull() ?: return@forEachLine
            if (bpm <= 0 || bpm > 250) return@forEachLine
            val rr = if (c2 >= 0) {
                line.substring(c2 + 1).replace("\"", "").split('|')
                    .mapNotNull { it.replace(',', '.').toDoubleOrNull() }.filter { it in 300.0..2000.0 }
            } else emptyList()
            val t = HrTime.parse(line.substring(0, c1)) ?: return@forEachLine
            out.add(HrReading(t, bpm, rr))
        }
        return out.sortedBy { it.timeMillis }.distinctBy { it.timeMillis / 1000 }
    }

    /** Todo el proceso: lee los archivos, y clasifica la ventana. null si no hay movimiento o datos suficientes. */
    private var cacheKey: String? = null
    private var cacheValue: Result? = null

    fun stageNight(hrFile: File, motionFile: File, startMillis: Long, endMillis: Long): Result? {
        if (!motionFile.exists()) return null
        // Inicio solo se llama una vez por minuto desde Inicio: se reaprovecha si no cambió la ventana ni el movimiento
        val key = "${SleepModel.personalShift?.joinToString(";")}-$startMillis-$endMillis-${motionFile.length()}-${hrFile.length() / 200_000L}-${SleepEdits.stamp(hrFile.parentFile ?: File("."))}-${SleepEdits.capsStamp(hrFile.parentFile ?: File("."))}"
        synchronized(this) { if (key == cacheKey) return cacheValue }
        val computed = computeNight(hrFile, motionFile, startMillis, endMillis)
        synchronized(this) { cacheKey = key; cacheValue = computed }
        return computed
    }

    private fun computeNight(hrFile: File, motionFile: File, startMillis0: Long, endMillis0: Long): Result? {
        // 22/11: noche editada a mano → exactamente ese tramo en cama, sin buscar límites ni recortar
        SleepEdits.find(hrFile.parentFile ?: File("."), startMillis0, endMillis0)?.let { ed ->
            val motion = fillMotionGaps(normalizeGyro(MotionTracker.readMinutes(motionFile), ed.startMillis, ed.endMillis), ed.startMillis, ed.endMillis) { parseHr(hrFile, ed.startMillis, ed.endMillis) }
                .filter { it.minuteStartUnix / 60 in (ed.startMillis / 60_000L)..(ed.endMillis / 60_000L) }
            if (motion.isEmpty()) return null
            return stage(ed.startMillis, ed.endMillis, parseHr(hrFile, ed.startMillis, ed.endMillis), motion, forced = true)
        }
        // 23/11: noche ya procesada ("FIN DEL SUEÑO" o "Sueño detectado" que pasó solo): se calcula con los datos que había entonces,
        // así el fin no se sigue alargando si te quedas tumbado quieto en la cama (WHOOP no lo cambia una vez procesado)
        val cap = SleepEdits.capFor(hrFile.parentFile ?: File("."), startMillis0, endMillis0)
        val end0 = cap ?: endMillis0
        val rawMotion = MotionTracker.readMinutes(motionFile).let { m -> if (cap == null) m else m.filter { it.minuteStartUnix * 1000L < cap } }
        val allMotion = fillMotionGaps(normalizeGyro(rawMotion, startMillis0, end0), startMillis0, end0) { parseHr(hrFile, startMillis0, end0) }
        val (startMillis, endMillis) = motionBounds(startMillis0, end0, allMotion)
        val motion = allMotion.filter { it.minuteStartUnix / 60 in (startMillis / 60_000L)..(endMillis / 60_000L) }
        if (motion.isEmpty()) return null
        val readings = parseHr(hrFile, startMillis, endMillis)
        return stage(startMillis, endMillis, readings, motion)
    }

    /**
     * Suelo del giroscopio de cada pulsera (21/11). Quieto del todo, la pulsera del usuario marca ~1,4 °/s y la de Pablo 0,7: todos los
     * umbrales (quieto < 2,5, inquieto ≥ 3…) y el modelo de fases se ajustaron con 1,4, así que con 0,7 los pequeños movimientos
     * contaban como quietud (19→20/11 de Pablo: 01:32–10:02 frente a WHOOP 02:44–10:02). Suelo = percentil 10 del giro en los
     * minutos quietos (≥ 50 s, 0 pasos) de la ventana; si se aleja más de 0,3 de 1,4, se desplaza todo el giro para que su suelo sea 1,4.
     */
    /**
     * Huecos de movimiento en mitad de la noche (28/12). Si iOS cierra la app o se pierde el directo, el pulso se recupera después del
     * historial de la pulsera pero el movimiento NO (27→28/12: sin movimiento 00:55–06:30 → sin fases, noche solo por pulso, VFC 107 vs
     * WHOOP 101,5). Un hueco ≥ [MOTION_GAP_FILL_MIN] min ENTRE dos minutos con movimiento se rellena con minutos quietos (giro en el suelo
     * 1,4, 0 pasos): el pulso sigue marcando los despertares. 27→28/12: 22:37–07:57, 21/285/142/112, VFC 102,0 (WHOOP 22:38–07:58,
     * 21/275/142/122, 101,5). 21 noches de diciembre quitando el movimiento de inicio + 2 h a fin − 80 min: mismos inicio/fin y FCR,
     * VFC ±0,9 ms de media (antes: ninguna noche); despierto −17 min de media (sin movimiento se ven menos despertares).
     * Solo si el pulso del hueco es de dormido: mediana ≤ la de toda la ventana + [MOTION_GAP_FILL_HR] (8/11: en el sofá 10:23–11:02
     * sin el móvil, pulso 78 frente a 62 de la noche → no se rellena; 28/12 56 frente a 58). 46 noches 16/10→30/11 con todo el
     * movimiento: idénticas. El final (movimiento que va por detrás del pulso) no se toca: solo huecos entre dos minutos grabados.
     */
    fun fillMotionGaps(motion: List<MotionMinute>, startMillis: Long, endMillis: Long, hr: () -> List<HrReading>): List<MotionMinute> {
        val a = startMillis / 60_000L; val b = endMillis / 60_000L
        val mins = motion.map { it.minuteStartUnix / 60 }.filter { it in a..b }.sorted()
        val gaps = (1 until mins.size).filter { mins[it] - mins[it - 1] - 1 >= MOTION_GAP_FILL_MIN }
        if (gaps.isEmpty()) return motion
        val readings = hr()
        fun median(v: List<Int>) = v.sorted().let { if (it.isEmpty()) null else it[it.size / 2] }
        val all = median(readings.map { it.bpm }) ?: return motion
        val add = ArrayList<MotionMinute>()
        for (i in gaps) {
            val g0 = (mins[i - 1] + 1) * 60_000L; val g1 = mins[i] * 60_000L
            val m = median(readings.filter { it.timeMillis in g0 until g1 }.map { it.bpm }) ?: continue
            if (m > all + MOTION_GAP_FILL_HR) continue
            for (k in mins[i - 1] + 1 until mins[i]) add.add(MotionMinute(k * 60, 60, 0, 17f, GYRO_FLOOR_REF, 60, 0f, 0f, 0f))
        }
        return if (add.isEmpty()) motion else (motion + add).sortedBy { it.minuteStartUnix }
    }

    fun normalizeGyro(motion: List<MotionMinute>, startMillis: Long, endMillis: Long): List<MotionMinute> {
        val a = startMillis / 60_000L; val b = endMillis / 60_000L
        val g = motion.filter { it.minuteStartUnix / 60 in a..b && it.stillSecs >= 50 && it.steps == 0 }.map { it.gyroDps }.sorted()
        if (g.size < GYRO_FLOOR_MIN_N) return motion
        val floor = g[g.size / 10]
        val off = GYRO_FLOOR_REF - floor
        if (abs(off) <= GYRO_FLOOR_TOL) return motion
        return motion.map { it.copy(gyroDps = maxOf(0f, it.gyroDps + off)) }
    }

    /**
     * Inicio y fin de la noche por QUIETUD (21/10). Minuto quieto = ≥50 s sin moverse, giro < 2,5 °/s y 0 pasos
     * (dormido el giro está en su suelo, 1,3–1,7; en el sofá viendo la tele va de 3 a 10 aunque el pulso esté tan bajo como dormido).
     *  - Ancla = el primer tramo quieto de ≥15 min que llega a la ventana del pulso.
     *  - Inicio = desde el ancla hacia atrás, saltando cambios de postura (≤5 min moviéndose, ≤12 pasos), hasta el primer tramo
     *    quieto de ≥15 min (20/10: el sofá de 22:14 ya no cuenta → 23:11; 19→20 tras entrenar sigue en 23:11).
     *  - Fin = final del último tramo quieto de ≥15 min que empieza antes del fin del pulso, si después hay movimiento grabado
     *    (21/10: sentado desayunando 08:04–08:11 ya no alarga la noche), alargado por ratos quietos separados por ≤2 min de giros.
     */
    fun motionBounds(startMillis: Long, endMillis: Long, motion: List<MotionMinute>): Pair<Long, Long> {
        val byMin = HashMap<Long, MotionMinute>(motion.size * 2)
        for (mm in motion) byMin[mm.minuteStartUnix / 60] = mm
        fun still(m: MotionMinute?) = m != null && m.stillSecs >= 50 && m.gyroDps < 2.5f && m.steps == 0
        val m0 = startMillis / 60_000L
        // 21/11: en tiempo real el movimiento puede ir unos minutos por detrás del pulso (21/11 a las 09:35: pulso hasta 09:34 y
        // movimiento hasta ~09:20 → la noche acababa a las 09:34 y luego, con todo, a las 09:20 = WHOOP). Si el movimiento se corta
        // antes del final del pulso (≤ MOTION_LAG_MAX min), la noche solo se mira hasta el último minuto con movimiento.
        val lastMotion = motion.maxOfOrNull { it.minuteStartUnix / 60 } ?: Long.MIN_VALUE
        val m1 = (endMillis / 60_000L).let { e ->
            if (lastMotion in (m0 + 60) until e && e - lastMotion <= MOTION_LAG_MAX) lastMotion else e
        }
        // Tramos quietos (se tolera 1 minuto suelto que no lo sea)
        val runs = ArrayList<LongArray>()
        var k = m0 - 180
        while (k <= m1 + 120) {
            if (!still(byMin[k])) { k++; continue }
            val a = k; var b = k
            var j = k + 1
            while (j <= m1 + 120) {
                if (still(byMin[j])) { b = j; j++ }
                else if (still(byMin[j + 1])) j++
                else break
            }
            runs.add(longArrayOf(a, b)); k = b + 1
        }
        // 10/11: por la mañana, en tiempo real, el último rato quieto aún no ha terminado (07:18–07:31, sigue en la cama): si llega hasta
        // el último dato cuenta como tramo largo aunque dure < 15 min (si no, la noche acababa a las 07:14 hasta que se levantaba).
        val lastData = byMin.keys.maxOrNull() ?: 0L
        val long = runs.filter { it[1] - it[0] + 1 >= 15 || (it[1] >= minOf(m1, lastData) - 1 && it[1] - it[0] + 1 >= ONGOING_MIN) }
        val anchor = long.firstOrNull { it[1] >= m0 && it[0] <= m1 } ?: return startMillis to endMillis
        // Inicio: hacia atrás desde el ancla
        var onset = anchor[0]
        var m = anchor[0] - 1
        while (true) {
            var b = m; var steps = 0
            while (byMin[b] != null && !still(byMin[b]) && m - b < 6) { steps += byMin[b]!!.steps; b-- }
            if (byMin[b] == null || m - b > 5 || steps > ONSET_TURN_STEPS) break
            var q = b
            while (still(byMin[q])) q--
            if (b - q >= ONSET_STILL) onset = q + 1
            if (b == q) break
            m = q
        }
        // Fin: último tramo largo que empieza antes del fin del pulso
        var end = m1
        val last = long.filter { it[0] in onset..m1 }.maxByOrNull { it[0] }
        if (last != null && last[1] < m1) {
            val after = (last[1] + 1..m1).count { byMin[it] != null }
            if (after * 2 >= (m1 - last[1]).toInt()) {
                end = last[1]
                // Al despertar suele haber ratos quietos cortos entre giros (≤2 min, ≤15 pasos): siguen siendo noche
                while (true) {
                    var b = end + 1; var steps = 0
                    while (byMin[b] != null && !still(byMin[b]) && b - end <= END_EXT_GAP + 1) { steps += byMin[b]!!.steps; b++ }
                    if (b - end - 1 > END_EXT_GAP || steps > END_EXT_STEPS || !still(byMin[b])) break
                    while (still(byMin[b + 1])) b++
                    end = b
                }
                end = minOf(end, m1)
            }
        }
        return onset * 60_000L to end * 60_000L
    }

    /**
     * Inicio del sueño por QUIETUD (20/10). Tras entrenar, el pulso sigue alto la primera hora de sueño y el detector
     * (solo pulso) empezaba tarde (00:00 en vez de 23:11). Hacia atrás desde el inicio: se aceptan ráfagas de movimiento
     * de ≤5 min con ≤12 pasos (cambios de postura) y, antes de cada una, un tramo de quietud total (≥50 s quieto, giro <3 °/s,
     * sin pasos) de ≥15 min. El inicio pasa al principio del tramo quieto más antiguo. Comprobado con las 5 noches con
     * movimiento: solo cambia la 19→20 (23:12; WHOOP 23:11); las demás quedan igual.
     */
    fun extendOnsetByStillness(startMillis: Long, motion: List<MotionMinute>): Long {
        val byMin = HashMap<Long, MotionMinute>(motion.size * 2)
        for (mm in motion) byMin[mm.minuteStartUnix / 60] = mm
        fun still(m: MotionMinute?) = m != null && m.stillSecs >= 50 && m.gyroDps < 3f && m.steps == 0
        var m = startMillis / 60_000L - 1
        var best = startMillis / 60_000L
        var first = true
        while (true) {
            var b = m; var stepsB = 0
            while (byMin[b] != null && !still(byMin[b]) && m - b < 6) { stepsB += byMin[b]!!.steps; b-- }
            if (byMin[b] == null || m - b > 5 || stepsB > 12) break
            var k = b
            while (still(byMin[k])) k--
            if (b - k < (if (first) 1 else 15)) break
            if (b - k >= 15) best = k + 1
            first = false
            m = k
        }
        return best * 60_000L
    }

    fun stage(startMillis: Long, endMillis: Long, readings: List<HrReading>, motion: List<MotionMinute>,
              minWindow: Int = MIN_WINDOW_MINUTES, forced: Boolean = false, useShift: Boolean = true): Result? {
        val m0 = startMillis / 60_000L
        val m1 = endMillis / 60_000L
        val n = (m1 - m0 + 1).toInt()
        if (n < minWindow) return null

        // ---- Pulso y RR por minuto ----
        val hrSum = DoubleArray(n); val hrCnt = IntArray(n)
        val rrLists = Array(n) { ArrayList<Double>() }
        for (r in readings) {
            val i = (r.timeMillis / 60_000L - m0).toInt()
            if (i < 0 || i >= n) continue
            hrSum[i] = hrSum[i] + r.bpm.toDouble()
            hrCnt[i] = hrCnt[i] + 1
            rrLists[i].addAll(r.rr)
        }
        val hrRaw = DoubleArray(n) { if (hrCnt[it] >= 20) hrSum[it] / hrCnt[it] else Double.NaN }
        if (hrRaw.count { !it.isNaN() } < n * 0.6) return null
        val hrm = interp(hrRaw)

        // ---- Movimiento por minuto ----
        val moveSecs = IntArray(n); val steps = IntArray(n); val hasMotion = BooleanArray(n)
        val gx = DoubleArray(n); val gy = DoubleArray(n); val gz = DoubleArray(n); val gyro = DoubleArray(n)
        for (mm in motion) {
            val i = (mm.minuteStartUnix / 60 - m0).toInt()
            if (i < 0 || i >= n) continue
            hasMotion[i] = true
            moveSecs[i] = (mm.seconds - mm.stillSecs).coerceAtLeast(0)
            steps[i] = mm.steps
            gx[i] = mm.gravX.toDouble(); gy[i] = mm.gravY.toDouble(); gz[i] = mm.gravZ.toDouble()
            gyro[i] = mm.gyroDps.toDouble()
        }
        if (hasMotion.count { it } < n * MIN_MOTION_COVERAGE) return null
        val dg = DoubleArray(n)
        var prev = -1
        for (i in 0 until n) {
            if (!hasMotion[i]) continue
            if (prev >= 0) {
                val dx = gx[i] - gx[prev]; val dy = gy[i] - gy[prev]; val dz = gz[i] - gz[prev]
                dg[i] = sqrt(dx * dx + dy * dy + dz * dz)
            }
            prev = i
        }

        // ---- 1) Despertares ----
        val base = DoubleArray(n) { i ->
            val w = ArrayList<Double>()
            for (j in maxOf(0, i - 20)..minOf(n - 1, i + 20)) w.add(hrm[j])
            w.sort(); w[w.size / 3]
        }
        val sp = DoubleArray(n) { hrm[it] - base[it] }
        val ar = BooleanArray(n) { i ->
            val mv = moveSecs[i]
            ((mv >= WAKE_MOVE_SECS || steps[i] > 0) && sp[i] >= WAKE_SPIKE) ||
                mv >= WAKE_BIG_MOVE_SECS ||
                (sp[i] >= WAKE_SPIKE_HIGH && (mv >= 3 || dg[i] >= 0.8))
        }
        val eps = ArrayList<IntArray>()
        run {
            var i = 0
            while (i < n) {
                if (ar[i]) {
                    var j = i; var last = i
                    while (j < n && j - last <= WAKE_GAP) { if (ar[j]) last = j; j++ }
                    val s = maxOf(0, i - 1)
                    var e = last
                    var k = e + 1; var t = 0
                    while (k < n && t < WAKE_TAIL && sp[k] >= WAKE_SPIKE) { e = k; k++; t++ }
                    eps.add(intArrayOf(s, e))
                    i = last + 1
                } else i++
            }
        }
        val merged = ArrayList<IntArray>()
        for (ep in eps) {
            if (merged.isNotEmpty() && ep[0] <= merged.last()[1] + 1) merged.last()[1] = maxOf(merged.last()[1], ep[1])
            else merged.add(ep)
        }
        val aw = BooleanArray(n)
        for (ep in merged) {
            val len = ep[1] - ep[0] + 1
            var peak = 0.0
            for (k in ep[0]..ep[1]) if (sp[k] > peak) peak = sp[k]
            if (len >= WAKE_MIN_MINUTES || peak >= WAKE_MIN_SPIKE) for (k in ep[0]..ep[1]) aw[k] = true
        }

        // ---- 2) Señales de pulso y VFC ----
        val hrs = rollMedian(hrm, 5)
        val sumSq = DoubleArray(n); val cnt = IntArray(n)
        for (i in 0 until n) {
            val x = rrLists[i]
            for (k in 0 until x.size - 1) {
                val a = x[k]; val b = x[k + 1]
                if (abs(b - a) < 0.2 * a && a > 300 && a < 2000) { sumSq[i] += (b - a) * (b - a); cnt[i]++ }
            }
        }
        val lrmRaw = DoubleArray(n) { i ->
            var s = 0.0; var c = 0
            for (j in maxOf(0, i - 3)..minOf(n - 1, i + 3)) { s += sumSq[j]; c += cnt[j] }
            if (c >= 40) ln(sqrt(s / c)) else Double.NaN
        }
        if (lrmRaw.count { !it.isNaN() } < n * 0.4) return null
        val lrm = interp(lrmRaw)

        val awakeIdx = (0 until n).filter { !aw[it] }
        if (awakeIdx.isEmpty()) return Result(m0, IntArray(n) { AWAKE })
        val globalHr = median(awakeIdx.map { hrs[it] })
        val globalLr = median(awakeIdx.map { lrm[it] })
        val xh = DoubleArray(n); val xl = DoubleArray(n)
        val half = LOCAL_WINDOW / 2
        for (i in 0 until n) {
            val idx = (maxOf(0, i - half) until minOf(n, i + half + 1)).filter { !aw[it] }
            val hl = if (idx.isNotEmpty()) median(idx.map { hrs[it] }) else globalHr
            val ll = if (idx.isNotEmpty()) median(idx.map { lrm[it] }) else globalLr
            xh[i] = hrs[i] - hl
            xl[i] = lrm[i] - ll
        }

        // ---- Clasificación (23/10): modelo aprendido del hipnograma de WHOOP; si no se puede cargar, las reglas de antes ----
        // Los despertares siguen saliendo de las reglas de arriba (ajustadas a los totales y al número de despertares de WHOOP):
        // en las capturas los despertares cortos son líneas de 1 px y el modelo aprendió menos minutos despierto de la cuenta.
        val raw1 = DoubleArray(3); val raw2 = DoubleArray(3)
        modelStages(m0, n, readings, motion, raw1, useShift)?.let { ms ->
            for (k in 0 until n) ms[k] = if (aw[k]) AWAKE else if (ms[k] == AWAKE) LIGHT else ms[k]
            if (forced) return Result(m0, ms, raw1)   // noche editada: la ventana ya es el tiempo en cama (como el modelo se entrenó)
            val (a0, b0) = trimBounds(ms, hrm, gyro, steps, 0)
            // 5/11: segunda pasada SOLO sobre la noche ya recortada. El modelo se entrenó con el "progreso" de la noche medido sobre el
            // tiempo en cama de WHOOP; con la ventana sin recortar, ese progreso dependía de cuánto rato llevabas levantado (la ventana del
            // pulso crece por la mañana) y las fases de TODA la noche cambiaban: 5/11 a las 8:00 VFC 94,0 / recuperación 69 y a las
            // 8:15 93,1 / 67 (12 minutos de fase distintos a las 23:08, 00:43, 02:50 y 07:06).
            if (b0 - a0 >= minWindow) debugModelWindow?.invoke(m0 + a0, b0 - a0)
            if (b0 - a0 >= minWindow) modelStages(m0 + a0, b0 - a0, readings, motion, raw2, useShift)?.let { ms2 ->
                for (k in ms2.indices) ms2[k] = if (aw[a0 + k]) AWAKE else if (ms2[k] == AWAKE) LIGHT else ms2[k]
                val (a1, b1) = trimBounds(ms2, hrm, gyro, steps, a0, keepStart = true)
                if (b1 > a1) return Result(m0 + a0 + a1, ms2.copyOfRange(a1, b1), raw2)
            }
            return Result(m0 + a0, ms.copyOfRange(a0, b0), raw1)
        }
        val st = IntArray(n) { if (aw[it]) AWAKE else LIGHT }
        for (i in 0 until n) {
            if (aw[i]) continue
            var near = false
            for (j in maxOf(0, i - 2)..minOf(n - 1, i + 2)) if (aw[j]) { near = true; break }
            if (near) continue
            val prog = i.toDouble() / maxOf(1, n - 1)
            val deepThr = DEEP_HRV + DEEP_HRV_SLOPE * (prog - 0.5)
            if (xl[i] >= deepThr && xh[i] <= DEEP_HR && i <= n - DEEP_NO_LAST_MIN) st[i] = DEEP
            else if (xl[i] <= REM_HRV + REM_HRV_SLOPE * (prog - 0.5) && xh[i] >= REM_HR && i >= REM_NO_FIRST_MIN) st[i] = REM
        }
        // Tramos cortos de profundo/REM → ligero
        var i = 0
        while (i < n) {
            var j = i
            while (j < n && st[j] == st[i]) j++
            if ((st[i] == DEEP || st[i] == REM) && j - i < MIN_RUN) for (k in i until j) st[k] = LIGHT
            i = j
        }
        if (forced) return Result(m0, st)
        // Recorte: fuera el rato en la cama antes de dormirse y después de despertarse
        val (a, b) = trimBounds(st, hrm, gyro, steps, 0)
        return Result(m0 + a, st.copyOfRange(a, b))
    }

    /**
     * Fases de una SIESTA (2/11), como WHOOP en el detalle de la siesta. Mismo clasificador que la noche sobre la ventana de la siesta
     * (sin buscar límites por quietud: la siesta ya viene recortada por la detección), y sin REM en los primeros [NAP_NO_REM_MIN] minutos:
     * en las 4 siestas de WHOOP de la API (60–99 min) solo una tuvo REM (9 min, la de 69 min). Siesta del 1/11 15:51–17:35:
     * 15:58–17:36, despierto 2 / ligero 74 / profundo 22 / REM 0 (WHOOP 15:57–17:36, 7/51/40/0): el profundo sale corto (solo 1 siesta
     * para comparar; el modelo se entrenó con noches).
     */
    fun stageNap(hrFile: File, motionFile: File, startMillis: Long, endMillis: Long): Result? {
        if (!motionFile.exists()) return null
        val motion = normalizeGyro(MotionTracker.readMinutes(motionFile), startMillis, endMillis)
            .filter { it.minuteStartUnix / 60 in (startMillis / 60_000L)..(endMillis / 60_000L) }
        if (motion.isEmpty()) return null
        val r = stage(startMillis, endMillis, parseHr(hrFile, startMillis, endMillis), motion, NAP_MIN_MINUTES, useShift = false) ?: return null
        val st = r.stages.copyOf()
        for (i in 0 until minOf(NAP_NO_REM_MIN, st.size)) if (st[i] == REM) st[i] = LIGHT
        return Result(r.startMinute, st, r.rawFrac)
    }

    /** 3/11: levantarse 2 min (16 + 9 pasos, p. ej. al baño) y volver a dormirse sigue siendo noche (WHOOP 06:55, antes 06:44).
     *  15 → 40 pasos: 18 noches, solo cambia la 3/11 (error del fin 1,9 → 1,3 min); igual con 25–60. */
    private const val END_EXT_STEPS = 40
    /** 20/11: pasos máximos de un giro en la cama al buscar el inicio hacia atrás (antes 12; al darse la vuelta salen 16–17 "pasos").
     *  Con 20 + ONSET_RUN 8, de 35 noches solo cambia la 19→20/11: 23:26 → 23:11 (WHOOP 23:11); inicio MAE 2,14 → 1,71 min.
     *  26/11: 20 → 30. Quieto desde las 23:28 con el pulso alto (75–80) y a la 01:01–01:05 una vuelta en la cama de 21 + 14 "pasos"
     *  → el inicio se quedaba en la 01:06 (WHOOP 23:28). Con 30 (igual 40 o 60): 23:28; de 43 noches solo cambia esa (inicio MAE 4,19 → 1,56
     *  sin las editadas); Pablo y Nico iguales. */
    private const val ONSET_TURN_STEPS = 30
    // 10/11: despertar de 3 min (07:15–07:17, 26 pasos) y otra vez quieto: sigue siendo noche (antes ≤ 2 min)
    private const val END_EXT_GAP = 3
    private const val ONGOING_MIN = 5
    private const val MOTION_LAG_MAX = 60L
    private const val GYRO_FLOOR_REF = 1.4f
    const val MOTION_GAP_FILL_MIN = 30
    const val MOTION_GAP_FILL_HR = 5
    private const val GYRO_FLOOR_TOL = 0.3f
    private const val GYRO_FLOOR_MIN_N = 60
    private const val NAP_MIN_MINUTES = 20
    private const val NAP_NO_REM_MIN = 60

    /** Solo para comprobaciones fuera de la app (arneses): ventana (minuto inicial, minutos) de la 2.ª pasada del modelo. */
    @JvmStatic var debugModelWindow: ((Long, Int) -> Unit)? = null

    /** Fases con SleepModel (pulso y RR de cada segundo + movimiento de cada minuto de la ventana). */
    private fun modelStages(m0: Long, n: Int, readings: List<HrReading>, motion: List<MotionMinute>, raw: DoubleArray? = null,
                            useShift: Boolean = true): IntArray? {
        val secs = List(n) { ArrayList<SleepModel.Second>() }
        for (r in readings) {
            val i = (r.timeMillis / 60_000L - m0).toInt()
            if (i in 0 until n) secs[i].add(SleepModel.Second(r.bpm, r.rr))
        }
        val mot = arrayOfNulls<SleepModel.Minute>(n)
        for (mm in motion) {
            val i = (mm.minuteStartUnix / 60 - m0).toInt()
            if (i in 0 until n) mot[i] = SleepModel.Minute(mm.stillSecs.toDouble(), mm.gyroDps.toString().toDouble(), mm.steps.toDouble())
        }
        return SleepModel.classify(secs, mot.toList(), raw, if (useShift) SleepModel.personalShift else null)
    }

    /** [inicio, fin) de la noche: del primer tramo de ≥[ONSET_RUN] min sin despertar al último minuto dormido. */
    fun trimBounds(st: IntArray, hr: DoubleArray? = null, gyro: DoubleArray? = null, steps: IntArray? = null, off: Int = 0,
                   keepStart: Boolean = false): Pair<Int, Int> {
        val n = st.size
        var start = -1
        var i = 0
        // 7/11: en la 2.ª pasada el inicio ya está decidido (la 1.ª): un despertar corto justo después (23:47–49) no lo retrasa
        if (keepStart) { start = (0 until n).firstOrNull { st[it] != AWAKE } ?: -1; i = n }
        while (i < n) {
            if (st[i] == AWAKE) { i++; continue }
            var j = i
            while (j < n && st[j] != AWAKE) j++
            if (j - i >= ONSET_RUN) { start = i; break }
            i = j
        }
        if (start < 0) return 0 to n
        var end = n
        while (end > start && st[end - 1] == AWAKE) end--
        // 1/11: un despertar de ≥ FINAL_WAKE_MIN min seguido de < FINAL_DOZE_MAX min "dormido" al final = remolonear en la cama
        // despierto: la noche acaba en ese despertar (31/10→1/11: 10:37 → 10:11, WHOOP 10:12). Las otras 15 noches no cambian.
        // 29/11: los despertares cortos de en medio ya no paran la búsqueda; cuenta todo el rato "dormido" que queda tras el despertar.
        // 28/11: 09:03–09:07 despierto, 6 min dormitando, 3 min despierto, 23 min tumbado → la noche seguía hasta 09:39 (WHOOP 09:03).
        // 44 noches: solo cambian 28/11 (09:39 → 09:03) y 17/11 (07:53 → 08:11, WHOOP 08:11); fin MAE 4,35 → 2,76 min. Pablo y Nico iguales.
        run {
            var e = end; var doze = 0
            while (true) {
                var s = e
                while (s > start && st[s - 1] != AWAKE) s--
                doze += e - s
                if (s <= start || doze >= FINAL_DOZE_MAX) break
                var a = s
                while (a > start && st[a - 1] == AWAKE) a--
                if (a <= start) break
                if (s - a >= FINAL_WAKE_MIN) { end = a; doze = 0 }
                e = a
            }
        }
        if (hr == null || gyro == null || steps == null) return start to end
        // 7/11: tumbado DESPIERTO en la cama antes de dormirse (con el móvil): quieto, pero la muñeca hace movimientos pequeños.
        // Si en los primeros ONSET_PRE_MAX min hay un despertar de ≥ ONSET_WAKE_MIN min y antes de él ≥ ONSET_FIDGET de los minutos
        // tienen giro ≥ FIDGET_GYRO, la noche empieza después de ese despertar. 7/11: 23:02 → 23:40 (WHOOP 23:39; antes 21 % de minutos
        // con giro). Las otras 21 noches (16/10→6/11) no cambian: su tramo previo tiene 0–10 % (26/10 y 5/11, despertar de 6 y 11 min, 0 y 3 %).
        if (!keepStart) run {
            // 29/11: vale CUALQUIER despertar ≥ ONSET_WAKE_MIN que empiece en los primeros ONSET_PRE_MAX min (se queda el último): 27/11
            // tumbado 23:09–23:34 (giros en el 23 % de los minutos), despertar corto 23:26–28 y despierto 23:35–00:01 → antes solo miraba
            // el primero (3 min) y empezaba a las 23:09 (WHOOP 00:01) → ahora 00:02. 44 noches: solo cambia esa; inicio MAE 3,03 → 1,49.
            var j = start; var newStart = start
            while (true) {
                while (j < end && st[j] != AWAKE) j++
                if (j >= end || j - start >= ONSET_PRE_MAX) break
                var k = j
                while (k < end && st[k] == AWAKE) k++
                val fid = (start until j).count { gyro[off + it] >= FIDGET_GYRO }
                if (k - j >= ONSET_WAKE_MIN && k < end && fid >= ONSET_FIDGET * (j - start)) newStart = k
                j = k
            }
            start = newStart
        }
        // 7/11: despierto en la cama al final, quieto con el móvil (09:19 → 09:48, WHOOP 09:19): el pulso se queda ≥ END_HR_RISE lpm por
        // encima de la media hora de antes desde un giro/paso/despertar hasta el final (≥ END_HR_MIN min) → la noche acaba ahí.
        // 22 noches: error del final 2,6 → 1,5 min (7/11 +31 → −1); cambia también el 26/10 (+7 → −13: WHOOP siguió contando 14 min con el
        // pulso alto). Si la ventana sigue creciendo por la mañana, el final ya no se mueve.
        run {
            for (t in maxOf(start + END_BEFORE, end - END_LOOK)..(end - END_HR_MIN - 1)) {
                val ev = gyro[off + t] >= END_EVENT_GYRO || steps[off + t] > 0 || st[t] == AWAKE
                if (!ev) continue
                val after = ((t + 1) until end).map { hr[off + it] }.filter { !it.isNaN() }
                val before = ((t - END_BEFORE) until t).map { hr[off + it] }.filter { !it.isNaN() }
                if (after.size < END_HR_MIN || before.size < 10) continue
                // 10/11: y el pulso NO vuelve a bajar a lo de antes (ningún rato de 5 min a ≤ +END_HR_RETURN): 06:48–07:30 dormitando (REM, 61–72
                // lpm con ratos a 54–58) cortaba la noche a las 06:47 mientras seguía en la cama (WHOOP 07:30).
                val base = median(before)
                val back = (0..after.size - 5).any { k -> median(after.subList(k, k + 5)) <= base + END_HR_RETURN }
                if (median(after) >= base + END_HR_RISE && !back) {
                    // 7/11: los giros (≥ 3 °/s) de los 3 min siguientes (09:17, 09:19) son aún el despertar: acaba en el último (WHOOP 09:19)
                    var t2 = t
                    for (u in t + 1..minOf(t + END_CLUSTER, end - 1)) if (gyro[off + u] >= FIDGET_GYRO || steps[off + u] > 0) t2 = u
                    end = t2 + 1; break
                }
            }
        }
        // 9/11: despierto tumbado (sofá/cama con el móvil) DESPUÉS de levantarse: domingo 8/11 10:15–13:16 la muñeca hizo giros ≥ 3 °/s
        // en el 48 % de los minutos y la noche se alargaba hasta las 13:16 (WHOOP 09:53). Dormido, en 24 noches, ningún tramo de 45 min
        // pasa del 24 %. Si desde un minuto inquieto hasta el final (≥ END_RESTLESS_MIN min) y sus primeros END_RESTLESS_MIN min tienen
        // ≥ END_RESTLESS_FRAC de minutos inquietos, la noche acaba antes de ese tramo (solo cuentan los minutos con movimiento grabado).
        run {
            // cnt/tot = desde t hasta el final; el tramo inquieto empieza en un minuto inquieto y sus primeros END_RESTLESS_MIN min
            // también lo son (si no, el tramo largo del sofá "arrastraba" hacia atrás minutos dormidos).
            var cnt = 0; var tot = 0; var cut = -1
            val fid = IntArray(end - start + 1); val has = IntArray(end - start + 1)
            for (t in end - 1 downTo start) {
                val g = gyro[off + t]
                val k = t - start
                has[k] = has[k + 1] + (if (g > 0) 1 else 0); fid[k] = fid[k + 1] + (if (g >= FIDGET_GYRO) 1 else 0)
                if (g > 0) { tot++; if (g >= FIDGET_GYRO) cnt++ }
                if (g < FIDGET_GYRO || end - t < END_RESTLESS_MIN) continue
                val k2 = k + END_RESTLESS_MIN
                val wt = has[k] - has[k2]; val wf = fid[k] - fid[k2]
                if (tot >= END_RESTLESS_MIN / 2 && cnt >= END_RESTLESS_FRAC * tot && wt >= END_RESTLESS_MIN / 2 && wf >= END_RESTLESS_FRAC * wt) cut = t
            }
            if (cut > start) {
                var e = cut
                while (e > start && st[e - 1] == AWAKE) e--
                end = e
            }
        }
        return start to end
    }

    private const val END_RESTLESS_MIN = 45
    private const val END_RESTLESS_FRAC = 0.40
    private const val ONSET_PRE_MAX = 40
    private const val ONSET_WAKE_MIN = 5
    private const val ONSET_FIDGET = 0.15
    private const val FIDGET_GYRO = 3.0
    private const val END_BEFORE = 30
    private const val END_LOOK = 120
    private const val END_HR_MIN = 10
    private const val END_HR_RISE = 7.0
    private const val END_HR_RETURN = 4.0
    private const val END_EVENT_GYRO = 6.0
    private const val END_CLUSTER = 3

    private const val FINAL_WAKE_MIN = 5
    private const val FINAL_DOZE_MAX = 30

    private fun median(v: List<Double>): Double {
        val s = v.sorted(); val n = s.size
        return if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2.0
    }

    private fun interp(v: DoubleArray): DoubleArray {
        val n = v.size; val out = v.copyOf()
        val idx = (0 until n).filter { !v[it].isNaN() }
        if (idx.isEmpty()) return out
        var lo = -1; var p = 0
        for (i in 0 until n) {
            if (!v[i].isNaN()) { lo = i; continue }
            while (p < idx.size && idx[p] < i) p++
            val hi = if (p < idx.size) idx[p] else -1
            out[i] = when {
                lo < 0 -> v[hi]
                hi < 0 -> v[lo]
                else -> v[lo] + (v[hi] - v[lo]) * (i - lo) / (hi - lo)
            }
        }
        return out
    }

    private fun rollMedian(v: DoubleArray, w: Int): DoubleArray {
        val h = w / 2
        return DoubleArray(v.size) { i ->
            val x = ArrayList<Double>()
            for (j in maxOf(0, i - h)..minOf(v.size - 1, i + h)) if (!v[j].isNaN()) x.add(v[j])
            if (x.isEmpty()) Double.NaN else median(x)
        }
    }
}

/**
 * Fases minuto a minuto de cada noche guardada (25/10): para pintar en Sueño dónde cae cada fase en días pasados.
 * sleep_stages.csv: "fecha,minuto de inicio (unix/60),fases" con una cifra por minuto (0 despierto, 1 ligero, 2 profundo, 3 REM).
 */
object SleepStagesStore {
    private const val FILE = "sleep_stages.csv"

    @Synchronized
    fun save(dir: File?, date: String, r: SleepStager.Result) {
        if (dir == null) return
        try {
            val f = File(dir, FILE)
            val lines = (if (f.exists()) f.readLines() else emptyList()).filter { it.isNotBlank() && !it.startsWith("$date,") }.toMutableList()
            lines.add(date + "," + r.startMinute + "," + r.stages.joinToString(""))
            lines.sort()
            val keep = if (lines.size > 400) lines.takeLast(400) else lines
            f.writeText(keep.joinToString("\n") + "\n")
        } catch (_: Exception) { }
    }

    @Synchronized
    fun load(dir: File?, date: String): SleepStager.Result? {
        if (dir == null) return null
        return try {
            val f = File(dir, FILE)
            if (!f.exists()) return null
            val line = f.readLines().firstOrNull { it.startsWith("$date,") } ?: return null
            val p = line.split(',')
            if (p.size != 3) return null
            val st = p[2].mapNotNull { it.digitToIntOrNull() }.filter { it in 0..3 }.toIntArray()
            if (st.isEmpty()) null else SleepStager.Result(p[1].toLong(), st)
        } catch (_: Exception) { null }
    }
}

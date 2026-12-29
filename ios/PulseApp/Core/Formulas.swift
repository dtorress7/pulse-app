import Foundation

/// Fórmulas de PulseApp, calibradas con tu histórico real de WHOOP (155 noches, 173 entrenamientos).
/// Son las MISMAS que en Android (ver Formulas.kt):
///  - Esfuerzo (0–21): TRIMP de Banister con reserva de FC, solo minutos ≥ 45 % de FC máx → 4,14·ln(1+TRIMP/2,6).
///  - Recuperación: sigmoide(0,84 + 5,5·ΔlnVFC − 0,028·ΔFCreposo), resta si la respiración sube mucho.
///  - Sueño: 0,281·horas vs necesidad (máx 100) + 0,202·eficiencia + 0,288·regularidad + 19,6.
///  - Necesidad de sueño = 7:50 + max(0, esfuerzo − 8)·6 min + deuda − siestas.
enum Formulas {

    // ---------- FC máxima ----------
    private static let keyHrMax = "pulseapp_hr_max_observed"

    static func tanaka(_ ageYears: Int) -> Double { return 208.0 - 0.7 * Double(ageYears) }

    /// FC máxima registrada (0 = ninguna). Se guarda en UserDefaults.
    static func observedHrMax() -> Int? {
        let v = UserDefaults.standard.integer(forKey: keyHrMax)
        return v > 0 ? v : nil
    }

    /// 0 = borrar (volver a la fórmula por edad).
    static func setObservedHrMax(_ bpm: Int) {
        // Si cambia, se rehacen zonas/esfuerzo/calorías de las actividades guardadas (AutoActivityScanner)
        if UserDefaults.standard.integer(forKey: keyHrMax) != bpm { UserDefaults.standard.set(0, forKey: "pulseapp_act_recalc") }
        UserDefaults.standard.set(bpm, forKey: keyHrMax)
    }

    /// FC máx usada en zonas y esfuerzo: la mayor entre la de tu edad y la máxima real registrada.
    static func hrMax(ageYears: Int) -> Double {
        return max(tanaka(ageYears), Double(observedHrMax() ?? 0))
    }

    /// Si en una actividad alcanzas una FC más alta (y creíble), pasa a ser tu FC máx (como hace WHOOP).
    static func updateObservedHrMax(_ bpm: Int) {
        if bpm < 150 || bpm > 220 { return }
        let current = observedHrMax() ?? 0
        // 4/11 (igual que Android): WHOOP NO sube la FC máxima con un entreno (fútbol 3/11 con máx 197 y la suya sigue en 195).
        // Solo se pone si aún no hay ninguna; después se cambia a mano en Sobre mí.
        if current == 0 { setObservedHrMax(bpm) }
    }

    // ---------- Zonas de FC como WHOOP (20/10) ----------
    // WHOOP (rangos del 19/10: 112/141/155/168/182) usa % de la RESERVA de FC: FCR + p·(FCmáx − FCR), p = 40/60/70/80/90 %.
    // Igual que Android (Formulas.kt). FCR = media de tus noches (se guarda al calcular Inicio).
    // Confirmado con "Ajustes de FC" de WHOOP (20/10): FCR 59, FCmáx 195 → 112/141/155/168/182.
    /* 18/11: VO₂ máx = K · FCmáx / FC en reposo (Uth). Con el 15,3 de la fórmula original salía 51–53 mientras WHOOP da 55–57 (tendencia
       de 6 meses del usuario: jun 56, jul 55, ago 55, sep 56, oct 57, nov 57). Con la FCR media de cada mes (export + API), K = 16,45 da
       56,5/56,7/54,8/57,3/55,6/55,2 → error medio 1,15 (con 15,3: 4,1). Pesa 1,1 años en la WHOOP Age. Calibrado con UNA persona. */
    static let vo2UthK = 16.45
    static let vo2Since = "2026-11-18"
    static func vo2Max(hrMax: Double, restingHr: Double) -> Double { return vo2UthK * hrMax / restingHr }

    static let zoneHrr: [Double] = [0.385, 0.60, 0.70, 0.80, 0.90]
    private static let keyRhrZone = "pulseapp_rhr_zone"
    private static let keyBmr = "pulseapp_bmr_kcal"

    static func zoneRestingHr() -> Int {
        let m = UserDefaults.standard.integer(forKey: keyRhrZoneManual)
        if m > 0 { return m }
        let v = UserDefaults.standard.integer(forKey: keyRhrZone)
        return v > 0 ? v : defaultRestingHr
    }

    // 29/10 (igual que Android): FC en reposo de referencia de las zonas puesta a mano (la de "Ajustes de FC" de WHOOP); 0 = automática.
    // Con 59 y la ventana de WHOOP el fútbol del 28/10 da las zonas de WHOOP al segundo.
    private static let keyRhrZoneManual = "pulseapp_rhr_zone_manual"
    static func manualZoneRestingHr() -> Int? {
        let m = UserDefaults.standard.integer(forKey: keyRhrZoneManual); return m > 0 ? m : nil
    }
    /// Si cambia, se rehacen zonas/esfuerzo/calorías de las actividades guardadas (como al cambiar la FC máxima).
    static func setManualZoneRestingHr(_ rhr: Int) {
        if UserDefaults.standard.integer(forKey: keyRhrZoneManual) == rhr { return }
        UserDefaults.standard.set(rhr, forKey: keyRhrZoneManual)
        UserDefaults.standard.set(0, forKey: "pulseapp_act_recalc")
    }

    static func setZoneRestingHr(_ rhr: Int) {
        if rhr < 35 || rhr > 100 || rhr == UserDefaults.standard.integer(forKey: keyRhrZone) { return }
        UserDefaults.standard.set(rhr, forKey: keyRhrZone)
    }

    /// Límite inferior (lpm) de las zonas 1..5.
    static func zoneBounds(hrMax: Double, rhr: Int? = nil) -> [Int] {
        let r = Double(rhr ?? zoneRestingHr())
        return zoneHrr.map { Int((r + $0 * (hrMax - r)).rounded(.up)) }
    }

    static func zoneOf(_ bpm: Int, _ bounds: [Int]) -> Int { return bounds.filter { bpm >= $0 }.count }

    // ---------- Calorías de actividad (20/10) ----------
    // Ajustadas con tus 173 entrenamientos de WHOOP: kcal/min por zona 0..5 = factor × metabolismo basal por minuto.
    static let zoneKcalBmr: [Double] = [1.09, 5.13, 10.14, 10.14, 14.56, 16.53]

    static func bmr() -> Double { return UserDefaults.standard.double(forKey: keyBmr) }

    static func setBmr(_ v: Double) {
        if v < 800 || abs(v - bmr()) < 1 { return }
        UserDefaults.standard.set(v, forKey: keyBmr)
    }

    static func activityKcal(zoneMinutes: [Double], bmrPerDay: Double) -> Double {
        var f = 0.0
        for i in 0..<6 { f += zoneMinutes[i] * zoneKcalBmr[i] }
        return f * bmrPerDay / 1440.0
    }

    // ---------- Siestas (21/10), igual que Android (Formulas.detectNaps) ----------
    // Tramo de minutos quietos (≥50 s, giro < 2,5, 0 pasos; tolera 2 min sueltos) ≥ 20 min que empiece entre las 10:00 y las 21:00,
    // con el pulso mediano ≤ FC en reposo + 12. No cuenta en sueño ni recuperación; resta de la necesidad de sueño.
    static let napType = "Siesta"
    static let napMinMinutes: Int64 = 45

    /// Ritmo de calorías fuera de los entrenos que usa WHOOP (kcal/24 h), de tus días importados (30/10, igual que Android):
    /// mediana de (energía del ciclo − entrenos) / (duración del ciclo − entrenos). Export: 1705; API 1706 ±17. nil con < 7 días.
    static func whoopRestKcalPerDay(days: [DailyMetrics], sessions: [ActivitySession]) -> Double? {
        let until = WhoopImport.importedUntil()
        if until.isEmpty { return nil }
        var byDate = [String: DailyMetrics]()
        for d in days where d.date <= until && d.caloriesKcal != nil && d.sleepStartMinuteOfDay != nil { byDate[d.date] = d }
        var act = [String: (Double, Double)]()
        for s in sessions where s.type != napType {
            let k = TimeUtil.dayKey(s.startMillis)
            let a = act[k] ?? (0, 0)
            act[k] = (a.0 + s.caloriesKcal, a.1 + Double(s.endMillis - s.startMillis) / 60_000.0)
        }
        func axis(_ m: Int) -> Int { return m >= 720 ? m : m + 1440 }
        var rates = [Double]()
        for (date, row) in byDate {
            guard let next = byDate[Day.add(date, 1)] else { continue }
            let mins = Double(1440 + axis(next.sleepStartMinuteOfDay!) - axis(row.sleepStartMinuteOfDay!))
            if mins < 1000 || mins > 2000 { continue }
            let a = act[date] ?? (0, 0)
            if mins - a.1 < 600 { continue }
            rates.append((row.caloriesKcal! - a.0) / (mins - a.1) * 1440)
        }
        if rates.count < 7 { return nil }
        rates.sort()
        let m = rates[rates.count / 2]
        return (m >= 1000 && m <= 4000) ? m : nil
    }
    private static let keyRestKcal = "pulseapp_rest_kcal_day"
    static func restKcalPerDay() -> Double? {
        let v = UserDefaults.standard.double(forKey: keyRestKcal); return v > 0 ? v : nil
    }
    static func setRestKcalPerDay(_ v: Double) { UserDefaults.standard.set(v, forKey: keyRestKcal) }

    // ---------- Deporte automático (29/10), igual que Android (Formulas.guessSport) ----------
    // Las 5 actividades tuyas con deporte más parecidas (hora, día de la semana, duración, FC máxima, % por zona); decide si ≥ 4 coinciden.
    // 213 entrenos del export (solo los anteriores a cada uno): fútbol 66 de 69 bien, funcional 48 de 64, 51 sin decidir.
    static let unclassified = "Sin clasificar"
    private static let notASport: Set<String> = [unclassified, napType, "Otro", "Actividad"]

    static func guessSport(_ s: ActivitySession, _ history: [ActivitySession]) -> String? {
        let refs = history.filter { $0.id != s.id && !notASport.contains($0.type) && $0.endMillis > $0.startMillis }
        if refs.count < 5 { return nil }
        let nb = refs.map { ($0, sportDistance(s, $0)) }.sorted { $0.1 < $1.1 }.prefix(5)
        var count = [String: Int]()
        var order = [String]()
        for (r, _) in nb { if count[r.type] == nil { order.append(r.type) }; count[r.type, default: 0] += 1 }
        guard let best = order.max(by: { count[$0]! < count[$1]! }) else { return nil }
        return count[best]! >= 4 ? best : nil
    }

    private static func sportFeatures(_ a: ActivitySession) -> [Double] {
        let p = TimeUtil.parts(a.startMillis)
        let mins = [a.minutesZone0, a.minutesZone1, a.minutesZone2, a.minutesZone3, a.minutesZone4, a.minutesZone5]
        let tot = Double(max(mins.reduce(0, +), 1))
        return [Double(p.hour * 60 + p.minute), Double(p.weekday), max(1.0, Double(a.endMillis - a.startMillis) / 60_000.0), Double(a.maxHr)]
            + mins.map { 100 * Double($0) / tot }
    }

    static func sportDistance(_ a: ActivitySession, _ b: ActivitySession) -> Double {
        let x = sportFeatures(a), y = sportFeatures(b)
        var dm = abs(x[0] - y[0]); dm = min(dm, 1440 - dm) / 60.0
        let dl = log(x[2] / y[2]), dh = (x[3] - y[3]) / 10
        var d = 0.5 * dm * dm + (x[1] == y[1] ? 0 : 1) + dl * dl + 0.5 * dh * dh
        for z in 4...9 { let q = (x[z] - y[z]) / 20; d += 0.5 * q * q }
        return d
    }

    static func detectNaps(_ minutes: [(Int64, Double)], motion: [MotionMinute], rhr: Int) -> [(Int64, Int64)] {
        var byMin = [Int64: MotionMinute](minimumCapacity: motion.count)
        for mm in motion { byMin[mm.minuteStartUnix / 60] = mm }
        var hrByMin = [Int64: Double](minimumCapacity: minutes.count)
        for (k, v) in minutes { hrByMin[k] = v }
        func still(_ m: MotionMinute?) -> Bool {
            guard let m = m else { return false }
            return m.stillSecs >= 50 && m.gyroDps < 2.5 && m.steps == 0
        }
        let keys = byMin.keys.sorted()
        var out = [(Int64, Int64)]()
        var i = 0
        while i < keys.count {
            if !still(byMin[keys[i]]) { i += 1; continue }
            let a = keys[i]
            var b = a, k = a + 1
            while true {
                if still(byMin[k]) { b = k; k += 1 }
                else if k - b <= 2 && (still(byMin[k + 1]) || still(byMin[k + 2])) { k += 1 }
                else { break }
            }
            let len = b - a + 1
            let h = TimeUtil.parts(a * 60_000).hour
            // 25/10 (igual que Android): una siesta va después de estar levantado; si en las 3 h de antes casi no hay pasos,
            // es el final de la noche (24/10 10:47–11:12).
            var walked = 0, covered = 0
            for q in (a - 180)..<a { guard let mm = byMin[q] else { continue }; covered += 1; if mm.steps >= 10 { walked += 1 } }
            let afterNight = covered >= 108 && walked < 5
            // 6/11 (igual que Android): mínimo 45 min (WHOOP no registra siestas de 21–33 min; las suyas automáticas duran ≥ 59)
            if len >= napMinMinutes && h >= 10 && h <= 20 && !afterNight {
                let hrs = (a...b).compactMap { hrByMin[$0] }.sorted()
                if Double(hrs.count) >= Double(len) * 0.6 && hrs[hrs.count / 2] <= Double(rhr + 12) { out.append((a, b)) }
            }
            i = keys.firstIndex(where: { $0 > b }) ?? keys.count
        }
        return out
    }

    // ---------- Actividades suaves (28/10), igual que Android (Formulas.detectSoftActivities) ----------
    // Pulso moderado sostenido sin minutos intensos (funcional 22/10, fútbol 26/10 que WHOOP detectó): media móvil de 5 min ≥ 28 %
    // de reserva, huecos ≤ 5 min, ≥ 15 min, media ≥ 30 % y ≥ 80 % de minutos con pulso; solo lo que no se solapa con [taken].
    /// 4/11 (igual que Android): WHOOP empieza la actividad cuando empiezas a moverte (pasos de la pulsera): si el principio tiene
    /// ≥ 5 min seguidos con historial de la pulsera y ≤ 5 pasos/min, empieza en el primer minuto con ≥ 10 pasos
    /// (fútbol 3/11 20:59 → 21:11 = WHOOP; 31/10 18:01 → 18:16, WHOOP 18:15).
    static let bandTrimIdleSteps = 5
    static let bandTrimStartSteps = 10
    static let bandTrimMinIdle: Int64 = 5
    static func trimStartByBandSteps(_ s: Int64, _ e: Int64, _ band: BandSteps.Data, coreStart: Int64? = nil) -> Int64 {
        if band.perMinute.isEmpty { return s }
        var m = s
        while m <= e - 12 {
            if !band.covers(m * 60 + 30) { return trimByIdleBeforeCore(s, band, coreStart) }
            let st = band.perMinute[m] ?? 0
            if st >= bandTrimStartSteps { return m - s >= bandTrimMinIdle ? m : trimByIdleBeforeCore(s, band, coreStart) }
            if st > bandTrimIdleSteps { return trimByIdleBeforeCore(s, band, coreStart) }
            m += 1
        }
        return s
    }

    /// 12/11 (igual que Android): el último tramo de ≥ 5 min con ≤ 5 pasos/min que acaba antes del primer minuto de núcleo → el entreno
    /// empieza en el primer minuto con ≥ 10 pasos después (fútbol 11/11: 21:20 → 21:38 = WHOOP). Solo entrenos.
    private static func trimByIdleBeforeCore(_ s: Int64, _ band: BandSteps.Data, _ coreStart: Int64?) -> Int64 {
        guard let core = coreStart, core > s else { return s }
        var lastRunEnd: Int64 = -1
        var m = s
        while m < core {
            if band.covers(m * 60 + 30) && (band.perMinute[m] ?? 0) <= bandTrimIdleSteps {
                let a = m
                while m < core && band.covers(m * 60 + 30) && (band.perMinute[m] ?? 0) <= bandTrimIdleSteps { m += 1 }
                if m - a >= bandTrimMinIdle { lastRunEnd = m }
            } else { m += 1 }
        }
        if lastRunEnd < 0 { return s }
        var n = lastRunEnd
        while n < core && (band.perMinute[n] ?? 0) < bandTrimStartSteps { n += 1 }
        return n
    }

    /// Primer minuto de [s]..[e] con pulso de núcleo (≥ 50 % de la reserva), o nil.
    /// 20/11 (igual que Android): quita el calentamiento suave del principio (≥ 10 min todos por debajo de la zona 1 → empieza en el primer
    /// minuto ≥ zona 1 con al menos 3 de los 4 siguientes también ≥ zona 1).
    static let warmupMin: Int64 = 10
    static func trimWarmup(_ s: Int64, _ e: Int64, _ minutes: [(Int64, Double)], hrMax: Double, rhr: Int? = nil) -> Int64 {
        let z1 = Double(zoneBounds(hrMax: hrMax, rhr: rhr)[0])
        var hr = [Int64: Double]()
        for (m, v) in minutes where m >= s && m <= e + 4 { hr[m] = v }
        var c: Int64? = nil
        var m = s
        while m <= e {
            if (hr[m] ?? 0) >= z1 && (0...3).filter({ (hr[m + Int64($0)] ?? 0) >= z1 }).count >= 3 { c = m; break }
            m += 1
        }
        guard let c0 = c, c0 - s >= warmupMin else { return s }
        let pre = (s..<c0).compactMap { hr[$0] }
        return (!pre.isEmpty && pre.allSatisfy { $0 < z1 }) ? c0 : s
    }

    static func firstCoreMinute(_ s: Int64, _ e: Int64, _ minutes: [(Int64, Double)], hrMax: Double, rhr: Int? = nil) -> Int64? {
        let r = Double(rhr ?? zoneRestingHr())
        let core = r + 0.50 * (hrMax - r)   // = núcleo de detectActivities (Android ACT_CORE_HRR)
        return minutes.first { $0.0 >= s && $0.0 <= e && $0.1 >= core }?.0
    }

    /// 4/11 (igual que Android): el pulso sigue alto después de un entreno (cenando tras el fútbol, 31/10 tras el partido) y antes
    /// (llegar/calentar): una suave que empieza ≤ 45 min después de otra actividad o acaba ≤ 30 min antes NO cuenta.
    static let softAfterGapMin: Int64 = 45
    static let softBeforeGapMin: Int64 = 30
    static func softNextToActivity(_ s: Int64, _ e: Int64, _ taken: [(Int64, Int64)]) -> Bool {
        return taken.contains { (s > $0.1 && s - $0.1 <= softAfterGapMin) || ($0.0 > e && $0.0 - e <= softBeforeGapMin) }
    }

    static func detectSoftActivities(_ minutes: [(Int64, Double)], hrMax: Double, rhr: Int? = nil,
                                     taken: [(Int64, Int64)] = []) -> [(Int64, Int64)] {
        let r = Double(rhr ?? zoneRestingHr())
        let res = hrMax - r
        let thr = r + 0.28 * res, meanThr = r + 0.30 * res
        let n = minutes.count
        if n == 0 { return [] }
        let t = minutes.map { $0.0 }
        var prefix = [Double](repeating: 0, count: n + 1)
        for k in 0..<n { prefix[k + 1] = prefix[k] + minutes[k].1 }
        func lowerBound(_ x: Int64) -> Int { var lo = 0, hi = n; while lo < hi { let m = (lo + hi) / 2; if t[m] < x { lo = m + 1 } else { hi = m } }; return lo }
        let half: Int64 = 2
        var sm = [Double](repeating: 0, count: n)
        for k in 0..<n { let lo = lowerBound(t[k] - half), hi = lowerBound(t[k] + half + 1); sm[k] = (prefix[hi] - prefix[lo]) / Double(hi - lo) }
        var out = [(Int64, Int64)]()
        var i = 0
        while i < n {
            if sm[i] < thr { i += 1; continue }
            let s = i; var e = i; var j = i + 1
            while j < n && t[j] - t[e] <= 6 { if sm[j] >= thr { e = j }; j += 1 }
            let len = t[e] - t[s] + 1, count = e - s + 1
            let mean = (prefix[e + 1] - prefix[s]) / Double(count)
            if len >= 15 && mean >= meanThr && Double(count) >= 0.8 * Double(len)
                && !taken.contains(where: { $0.0 < t[e] && $0.1 > t[s] }) && !softNextToActivity(t[s], t[e], taken) { out.append((t[s], t[e])) }
            i = e + 1
        }
        return out
    }

    // ---------- Detección automática de actividades (v2, 20/10) ----------
    // Igual que Android (Formulas.kt), calibrada con los funcionales que WHOOP detectó solo (19/10 y 20/10):
    // tramo ≥ 26 % de la reserva (tolera 2 min por debajo), núcleo ≥ 50 % (≥ 8 min), inicio = primer núcleo adelantado
    // mientras ≥ zona 1, fin = último núcleo o más tarde si el pulso vuelve a subir ≥ 5 lpm; dura ≥ 12 min.
    static func detectActivities(_ minutes: [(Int64, Double)], hrMax: Double, rhr: Int? = nil,
                                 motion: [Int64: MotionMinute]? = nil) -> [(Int64, Int64)] {
        let r = Double(rhr ?? zoneRestingHr())
        let res = hrMax - r
        let elevated = r + 0.26 * res, core = r + 0.50 * res, z1 = r + zoneHrr[0] * res
        var out = [(Int64, Int64)]()
        let n = minutes.count
        var i = 0
        while i < n {
            if minutes[i].1 < elevated { i += 1; continue }
            let s0 = i
            var e0 = i, j = i + 1
            while j < n && minutes[j].0 - minutes[e0].0 <= 3 {
                if minutes[j].1 >= elevated { e0 = j }
                j += 1
            }
            let coreIdx = (s0...e0).filter { minutes[$0].1 >= core }
            if coreIdx.count >= 8, var e = coreIdx.last {
                let s = s0   // inicio = primer minuto del tramo elevado (22/10, como Android)
                let lastCore = e
                var low = Double.greatestFiniteMagnitude
                if e < e0 {
                    for k in (e + 1)...e0 {
                        let v = minutes[k].1
                        if v >= low + 5 { e = k }
                        low = min(low, v)
                    }
                }
                // 25/10 (igual que Android): con movimiento grabado, ≥ 10 min quieto tras el último minuto intenso = fin
                // (fútbol 24/10: 21:07 como WHOOP; antes los paseos de después lo alargaban hasta las 21:48).
                if let mo = motion, e > lastCore {
                    var lastMove = lastCore, stillRun = 0
                    for k in (lastCore + 1)...e {
                        guard let mm = mo[minutes[k].0] else { stillRun = 0; continue }
                        if mm.steps >= 10 || mm.gyroDps >= 40 { lastMove = k; stillRun = 0 }
                        else { stillRun += 1; if stillRun >= 10 { e = lastMove; break } }
                    }
                }
                if minutes[e].0 - minutes[s].0 + 1 >= 12 { out.append((minutes[s].0, minutes[e].0)) }
            }
            i = e0 + 1
        }
        return out
    }

    // ---------- Paseos (25/10, igual que Android detectWalks) ----------
    // Minuto andando = ≥ 30 pasos; pausas ≤ 10 min. Paseo si dura ≥ 12 min, ≥ 8 min andando, ≥ 40 pasos/min y FC media ≥ 26 % de la reserva.
    static let walkType = "Caminar"

    /// 19/11: pulso medio mínimo de un paseo en fracción de la reserva (antes 0,26). Paseos de WHOOP 102–112 lpm; falsos (andar por casa) 94–95.
    static let walkMinHrr = 0.28

    static func detectWalks(_ minutes: [(Int64, Double)], motion: [Int64: MotionMinute], hrMax: Double, rhr: Int? = nil) -> [(Int64, Int64)] {
        let r = Double(rhr ?? zoneRestingHr())
        let elevated = r + walkMinHrr * (hrMax - r)
        var hrBy = [Int64: Double](minimumCapacity: minutes.count)
        for (k, v) in minutes { hrBy[k] = v }
        let walk = motion.filter { $0.value.steps >= 30 }.keys.sorted()
        var out = [(Int64, Int64)]()
        var i = 0
        while i < walk.count {
            let a = walk[i]
            var b = a, cnt = 1, j = i + 1
            while j < walk.count && walk[j] - b <= 11 { b = walk[j]; cnt += 1; j += 1 }
            let dur = b - a + 1
            var steps = 0
            var hrs = [Double]()
            for q in a...b { steps += motion[q]?.steps ?? 0; if let h = hrBy[q] { hrs.append(h) } }
            if dur >= 12 && cnt >= 8 && Int64(steps) >= 40 * dur && Double(hrs.count) >= Double(dur) * 0.6
                && hrs.reduce(0, +) / Double(hrs.count) >= elevated { out.append((a, b)) }
            i = j
        }
        return out
    }

    // ---------- Esfuerzo ----------
    // Ronda de esfuerzo 22/10 v2 (igual que Android, ver Formulas.kt): carga = Σ min · r · e^(6,694·r), r = reserva de FC;
    // esfuerzo = 2,014 · ln(1 + (carga + 50 · minutos de fuerza/funcional) / 10,418).
    // Esfuerzo v3 (24/10, igual que Android): carga/min = r·e^(5,005 r) + 0,0951; esfuerzo = 4,252·ln(1 + (carga + 13,21·min fuerza)/68,87)
    // Esfuerzo v4 (25/10, igual que Android): + carga por minuto de los paseos (WHOOP: paseo 24–30 min a 100–107 lpm ≈ 4,6–4,9).
    static let strainScale = 4.5300296
    static let strainTrimpRef = 90.426399
    static let strainExp = 5.1623827
    static let strainBasePerMin = 0.1208666
    static let strengthLoadPerMin = 14.613395
    static let walkLoadPerMin = 4.3826189
    static let defaultRestingHr = 58

    static func isStrength(_ type: String?) -> Bool {
        guard let t = type?.lowercased() else { return false }
        return t.contains("funcional") || t.contains("fuerza") || t.contains("crossfit") || t.contains("gimnasio") || t.contains("pesas")
    }

    /// Pesas / "Entrenamiento de fuerza" (3/11, igual que Android): WHOOP les suma mucha menos carga muscular que al funcional
    /// (export: mediana ≈ 4 por minuto frente a 14; pesas 2/11 WHOOP 4,46, antes PulseApp 8,3–8,6, ahora 4,9).
    static func isWeights(_ type: String?) -> Bool {
        guard let t = type?.lowercased() else { return false }
        return !t.contains("funcional") && !t.contains("crossfit") &&
            (t.contains("fuerza") || t.contains("pesas") || t.contains("gimnasio") || t.contains("potencia"))
    }
    static let weightsLoadPerMin = 4.2

    static func isWalk(_ type: String?) -> Bool {
        guard let t = type?.lowercased() else { return false }
        return t.contains("caminar") || t.contains("paseo") || t.contains("senderismo") || t.contains("andar")
    }

    /// Minutos "de fuerza equivalentes": fuerza = sus minutos; paseo = sus minutos × 4,38/14,61; resto 0.
    static func muscleMinutes(_ type: String?, _ minutes: Double) -> Double {
        if minutes <= 0 { return 0 }
        if isWeights(type) { return minutes * weightsLoadPerMin / strengthLoadPerMin }
        if isStrength(type) { return minutes }
        if isWalk(type) { return minutes * walkLoadPerMin / strengthLoadPerMin }
        return 0
    }

    /// 5/11: minutos "de fuerza equivalentes" de UNA actividad: con series registradas en el entrenador de fuerza, de su carga
    /// muscular; si no, de su tipo y duración (igual que Android).
    static func sessionMuscleMinutes(_ type: String?, _ startMillis: Int64, _ endMillis: Int64) -> Double {
        if let log = Strength.logOverlapping(startMillis, endMillis), log.setCount > 0 {
            return Strength.muscleLoad(log, bodyKg: bodyKg()) / strengthLoadPerMin
        }
        return muscleMinutes(type, Double(endMillis - startMillis) / 60000.0)
    }

    // Peso corporal (5/11) para los ejercicios con tu propio peso
    private static let keyBodyKg = "pulseapp_body_kg"
    static func bodyKg() -> Double { let v = UserDefaults.standard.double(forKey: keyBodyKg); return v > 0 ? v : 70 }
    static func setBodyKg(_ kg: Double) { if kg >= 30 && kg <= 250 { UserDefaults.standard.set(kg, forKey: keyBodyKg) } }

    static func trimp(minutes: Double, hr: Int, restingHr: Int, hrMax: Double, male: Bool = true, withBase: Bool = true,
                      floor: Double = 0) -> Double {
        if minutes <= 0 { return 0 }
        let reserve = max(hrMax - Double(restingHr), 20.0)
        let hrr = min(max((Double(hr) - Double(restingHr)) / reserve - floor, 0.0), 1.1)
        return minutes * (hrr * exp(strainExp * hrr) + (withBase ? strainBasePerMin : 0))
    }

    static func strainFromTrimp(_ trimp: Double, strengthMinutes: Double = 0) -> Double {
        let v = strainScale * log(1.0 + (max(0.0, trimp) + strengthLoadPerMin * max(0.0, strengthMinutes)) / strainTrimpRef)
        return min(max(v, 0.0), 21.0)
    }

    /// Esfuerzo del día + la carga muscular de [strengthMinutes] minutos de fuerza/funcional + la base por minuto de las
    /// actividades ([activityMinutes], 27/10): el pulso del día va SIN base (ver strainOf). Igual que Android.
    static func addStrength(_ strain: Double, _ strengthMinutes: Double, _ activityMinutes: Double = 0) -> Double {
        if strengthMinutes <= 0 && activityMinutes <= 0 { return strain }
        let t = strainTrimpRef * (exp(strain / strainScale) - 1.0) + strainBasePerMin * max(0, activityMinutes)
        return strainFromTrimp(t, strengthMinutes: max(0, strengthMinutes))
    }

    /// Minutos de actividades que llevan la base por minuto en el esfuerzo del día (todas menos las siestas).
    static func activityLoadMinutes(_ type: String?, _ minutes: Double) -> Double {
        (minutes <= 0 || type == napType || isWalk(type)) ? 0 : minutes
    }

    /// 11/11 (igual que Android): carga muscular de una actividad en el esfuerzo del DÍA; los paseos no suman nada aparte de su pulso.
    /// 20 ciclos de WHOOP: 0,52 → 0,43 (8/11 5,55 → 3,98, WHOOP 4,04).
    static func dayMuscleMinutes(_ type: String?, _ startMillis: Int64, _ endMillis: Int64) -> Double {
        isWalk(type) ? 0 : sessionMuscleMinutes(type, startMillis, endMillis)
    }

    /// [readings] = (hora en ms, pulso), en orden. Esfuerzo del DÍA (27/10): sin la base por minuto (24 h en reposo sumaban
    /// 2,5–3 puntos que WHOOP no da); la base solo cuenta dentro de las actividades (addStrength).
    static func strainOf(readings: [(Int64, Int)], restingHr: Int?, hrMax: Double, male: Bool = true,
                         maxGapMinutes: Double = 5.0, sleepWindow: (Int64, Int64)? = nil,
                         activities: [(Int64, Int64)] = []) -> Double {
        if readings.count < 2 { return 0 }
        let rhr = restingHr ?? defaultRestingHr
        var total = 0.0
        for i in 1..<readings.count {
            let dt = Double(readings[i].0 - readings[i - 1].0) / 60000.0
            if dt <= 0 || dt > maxGapMinutes { continue }
            let t = readings[i].0
            var asleep = false
            if let w = sleepWindow { asleep = t >= w.0 && t <= w.1 }
            let inAct = activities.contains { t >= $0.0 && t <= $0.1 }
            let floor = inAct ? 0 : (asleep ? sleepStrainFloor : dayStrainFloor)
            total += trimp(minutes: dt, hr: readings[i].1, restingHr: rhr, hrMax: hrMax, male: male, withBase: false, floor: floor)
        }
        return strainFromTrimp(total)
    }

    /// 30/10 (igual que Android): dormido, el pulso que pasa poco de la FC en reposo (< 5 % de la reserva) no suma esfuerzo.
    /// La noche sola daba 0,7–0,8 (WHOOP 0,2). 11 ciclos de WHOOP: error medio 0,59 → 0,45, ningún día empeora.
    static let sleepStrainFloor = 0.05
    /// 11/11 (igual que Android DAY_STRAIN_FLOOR): despierto y fuera de las actividades, < 3 % de la reserva no suma esfuerzo.
    /// 20 ciclos de WHOOP 20/10→10/11: error medio 0,77 → 0,52 (octubre 0,38 → 0,26, noviembre 1,16 → 0,77).
    static let dayStrainFloor = 0.03

    // ---------- Recuperación ----------
    /// 30/10 (igual que Android): lineal + percentil de la VFC de hoy entre tus últimas 30 noches. 193 noches de WHOOP:
    /// validación cruzada 4,67 → 3,92; por tiempo 4,57 → 4,07; con la VFC de PulseApp 23→30/10 5,6 → 4,1.
    ///   recuperación = 44,89 + 39,11 · ΔlnVFC − 0,4969 · ΔFCR + 37,54 · Φ((ln VFC − media 30) / sd 30)
    static let recBias = 44.8897
    static let recKHrv = 39.1063
    static let recKRhr = 0.4969
    static let recKPct = 37.5384
    static let recLnSdDefault = 0.196

    /// Φ(x) (Abramowitz–Stegun 7.1.26), la misma aproximación que Android.
    static func normalCdf(_ x: Double) -> Double {
        let z = abs(x) / 2.0.squareRoot()
        let t = 1.0 / (1.0 + 0.3275911 * z)
        let poly = ((((1.061405429 * t - 1.453152027) * t + 1.421413741) * t - 0.284496736) * t + 0.254829592) * t
        let e = 1.0 - poly * exp(-z * z)
        return x >= 0 ? 0.5 * (1.0 + e) : 0.5 * (1.0 - e)
    }
    /// Línea base de partida: la de WHOOP el 14/10, antes de usar PulseApp (VFC 88 ms, FC reposo 58,5 lpm).
    static let fallbackHrv = 88.0
    static let fallbackRhr = 58.5

    struct RecoveryResult {
        let total: Int
        let hrvDeltaPct: Double?    // % de tu VFC frente a tu media (+10 = un 10 % por encima)
        let rhrDelta: Double?       // lpm frente a tu media
        let respPenalty: Bool
        let usedPersonalBaseline: Bool
    }

    /// 14/11 (igual que Android): escalón de WHOOP desde el 10/11 (su versión 5.78). Con la VFC/FCR exactas de WHOOP la fórmula acertaba
    /// hasta el 9/11 y desde el 10/11 se queda corta siempre lo mismo (−8, −8, −8, −5, −8) → +7,4 desde esa fecha.
    /// 25/11: desde el 23/11 WHOOP lo ha quitado (con el escalón +11/+8/+9, sin él +4/+1/+2) → solo del 10 al 22/11.
    static let recWhoopStep = 7.4
    static let recWhoopStepSince = "2026-11-10"
    static let recWhoopStepUntil = "2026-11-22"
    static func inStepWindow(_ date: String?) -> Bool {
        let d = date ?? TimeUtil.dayKey(TimeUtil.nowMillis())
        return d >= recWhoopStepSince && d <= recWhoopStepUntil
    }
    /// 2.º escalón (10/12, igual que Android): desde el 1/12 la fórmula sale −4,6 de media frente a WHOOP (10 noches). Solo la fórmula general.
    static let recWhoopStep2 = 4.6
    static let recWhoopStep2Since = "2026-12-01"
    /// Fin (22/12, igual que Android): 21 y 22/12 con el escalón −6 y −6, sin él −3 y −1 → hasta el 19/12.
    static let recWhoopStep2Until = "2026-12-19"
    /// 3.er escalón, hacia abajo (29/12, igual que Android): desde el 26/12 la fórmula sale +7, +8, +8 frente a WHOOP (27/12 cuadra con el
    /// castigo de respiración + temperatura) → −7,7. Abierto.
    static let recWhoopStep3 = -7.7
    static let recWhoopStep3Since = "2026-12-26"
    static func recoveryStep(_ date: String?) -> Double {
        let d = date ?? TimeUtil.dayKey(TimeUtil.nowMillis())
        if inStepWindow(d) { return recWhoopStep }
        if d >= recWhoopStep2Since && d <= recWhoopStep2Until { return recWhoopStep2 }
        return d >= recWhoopStep3Since ? recWhoopStep3 : 0
    }

    /// Coeficientes [base, VFC, FCR, percentil]: los personales del export de WHOOP si mejoran a los generales (RecoveryCalibration).
    private static let keyRecPersonal = "pulseapp_rec_personal_coef"
    static func recoveryCoefficients() -> [Double] {
        if let c = UserDefaults.standard.array(forKey: keyRecPersonal) as? [Double], c.count == 4 || c.count == 7 { return c }
        return [recBias, recKHrv, recKRhr, recKPct]
    }
    static func hasPersonalRecovery() -> Bool { let n = (UserDefaults.standard.array(forKey: keyRecPersonal) as? [Double])?.count; return n == 4 || n == 7 }
    static func setPersonalRecovery(_ c: [Double]?) {
        if let c = c { UserDefaults.standard.set(c, forKey: keyRecPersonal) } else { UserDefaults.standard.removeObject(forKey: keyRecPersonal) }
    }

    /// Las 3 entradas de la fórmula: [Δ ln VFC frente a la EWMA, Δ FCR, percentil de la VFC entre tus 30 noches].
    static func recoveryFeatures(hrv: Double?, restingHr: Int?, baseline b: PersonalBaseline?) -> [Double] {
        let lnRef = b?.lnHrvMean ?? log(fallbackHrv)
        var delta: Double? = nil
        if let h = hrv, h > 0 { delta = log(h) - lnRef }
        var rhrDelta: Double? = nil
        if let r = restingHr { rhrDelta = Double(r) - (b?.avgRestingHr ?? fallbackRhr) }
        var lnToday = lnRef - 0.1
        if let h = hrv, h > 0 { lnToday = log(h) }
        let mu = b?.lnHrvMean30 ?? lnRef
        let sdLn = (b?.lnHrvMean30 != nil) ? (b?.lnHrvSd ?? recLnSdDefault) : recLnSdDefault
        return [delta ?? -0.1, rhrDelta ?? 0.0, normalCdf((lnToday - mu) / sdLn)]
    }

    /// [date] = día de la noche (yyyy-MM-dd); nil = hoy. [sleepScore] = calificación del sueño (calibración personal v2, 21/11, igual
    /// que Android): con 7 coeficientes [base, VFC, FCR, percentil, calificación, escalón personal, calificación media] no se suma el escalón general.
    /// 24/11 (igual que Android): −6 puntos por cada hora por debajo de 6 h dormido, solo con los números generales (dormir poco le baja
    /// la recuperación a WHOOP más de lo que explican la VFC y la FCR: < 5 h Nico −22, Pablo −10, tú −5). `asleepMinutes` nil = sin corrección.
    static let shortSleepMin = 360
    static let shortSleepK = 6.0
    /// 20/12 (igual que Android): respiración ≥ +0,7 rpm Y temperatura de la piel ≥ +0,8 °C sobre sus medias de 30 noches → −14 (PROVISIONAL, 2 noches:
    /// 18/12 y 20/12; con solo una de las dos WHOOP no baja la recuperación). Sustituye al castigo de −12 por cada z > 2 de respiración.
    static let illRespDelta = 0.7
    static let illTempDelta = 0.8
    static let illPenalty = 14.0
    static func recovery(hrv: Double?, restingHr: Int?, respiratoryRate: Double?, baseline b: PersonalBaseline?, date: String? = nil,
                         sleepScore: Int? = nil, asleepMinutes: Int? = nil, skinTempDiff: Double? = nil) -> RecoveryResult {
        let lnRef = b?.lnHrvMean ?? log(fallbackHrv)
        var delta: Double? = nil
        if let h = hrv, h > 0 { delta = log(h) - lnRef }
        var rhrDelta: Double? = nil
        if let r = restingHr { rhrDelta = Double(r) - (b?.avgRestingHr ?? fallbackRhr) }
        let f = recoveryFeatures(hrv: hrv, restingHr: restingHr, baseline: b)
        let c = recoveryCoefficients()
        var score = c[0] + c[1] * f[0] - c[2] * f[1] + c[3] * f[2]
        if c.count >= 7 {
            score += c[4] * (sleepScore.map { Double($0) } ?? c[6]) + (inStepWindow(date) ? c[5] : 0)
        } else {
            score += recoveryStep(date) - shortSleepK * Double(max(0, shortSleepMin - (asleepMinutes ?? shortSleepMin))) / 60.0
        }
        var penalty = false
        if let rr = respiratoryRate, rr >= 8.0, rr <= 25.0, let bb = b, let m = bb.respMean, let dt = skinTempDiff,
           rr - m >= illRespDelta, dt >= illTempDelta {
            score -= illPenalty; penalty = true
        }
        let raw = Int(score.rounded())
        let total = min(max(raw, 1), 99)
        var pct: Double? = nil
        if let d = delta { pct = (exp(d) - 1) * 100 }
        return RecoveryResult(total: total, hrvDeltaPct: pct, rhrDelta: rhrDelta, respPenalty: penalty, usedPersonalBaseline: b != nil)
    }

    // ---------- Sueño ----------
    /// Calificación del sueño como WHOOP. consistency nil → se usa 66 (tu media en WHOOP).
    static func sleepScore(hoursVsNeedPct: Int, efficiencyPct: Int?, consistencyPct: Int?) -> Int {
        let h = Double(min(max(hoursVsNeedPct, 0), 100))
        // 17/12 (igual que Android): curva en la regularidad (mín. 31) y redondeo; 249 noches 1,88 → 1,51 (ver Formulas.kt)
        let r = max(Double(consistencyPct ?? 66), 31)
        let v = 29.605 + 0.41141 * h + 0.13487 * Double(efficiencyPct ?? 93) - 0.30085 * r + 0.00489 * r * r
        return min(max(Int(v.rounded()), 0), 100)
    }

    /// Regularidad 0–100 como WHOOP (18/10): cuánto se solapa la última noche con cada una de las 3 anteriores
    /// (intersección / unión del tramo en cama, por hora del día), en media, menos 7. Ajustado con 145 noches del export
    /// de WHOOP: error medio 4,9 puntos (la fórmula anterior fallaba 27). Cada noche = (minuto de inicio, minuto de fin);
    /// la última es la que se califica. nil con menos de 2 noches.
    /// 26/10: WHOOP mide la regularidad en hora "del cuerpo", sin el cambio de hora (con sus propias horas de 9 noches: en hora
    /// local la noche 25→26 da 54 %, sin cambio de hora 67 %, WHOOP 66 %). Pasa la noche [date] (inicio s, fin e en minutos del
    /// día, hora local) a hora de invierno: en verano se resta 1 h. Igual que Android.
    static func standardNight(_ date: String, _ s: Int, _ e: Int) -> (Int, Int) {
        guard let day = TimeUtil.parseDayKey(date) else { return (s, e) }
        let tz = TimeUtil.timeZone
        func shift(_ dayStart: Int64, _ minute: Int) -> Int {
            let t = Date(timeIntervalSince1970: TimeInterval(dayStart / 1000 + Int64(minute) * 60))
            return Int(tz.daylightSavingTimeOffset(for: t) / 60)
        }
        let startDay = s > e ? TimeUtil.addDays(day, -1) : day
        return (s - shift(startDay, s), e - shift(day, e))
    }

    /// 2/11 (igual que Android): cada noche cuenta con las siestas de su día y la corrección pasa de −7 a −4
    /// (44 noches de la API de WHOOP: error medio 4,49 → 3,26). [napsOldestFirst] alineado con las noches.
    static let consistencyOffset = 4
    static func sleepConsistency(_ nightsOldestFirst: [(Int, Int)], naps napsOldestFirst: [[(Int, Int)]]? = nil) -> Int? {
        if nightsOldestFirst.count < 2 { return nil }
        func axis(_ n: (Int, Int)) -> (Int, Int) {
            let s = ((n.0 - 720) % 1440 + 1440) % 1440
            var e = ((n.1 - 720) % 1440 + 1440) % 1440
            if e <= s { e += 1440 }
            return (s, e)
        }
        var sets = [[(Int, Int)]]()
        for (i, n) in nightsOldestFirst.enumerated() {
            var v = [axis(n)]
            if let np = napsOldestFirst, i < np.count { v += np[i].map { axis($0) } }
            sets.append(v)
        }
        func overlap(_ a: [(Int, Int)], _ b: [(Int, Int)]) -> Int {
            var t = 0
            for x in a { for y in b { t += max(min(x.1, y.1) - max(x.0, y.0), 0) } }
            return t
        }
        func unionLen(_ v: [(Int, Int)]) -> Int {
            let l = v.sorted { $0.0 < $1.0 }
            var tot = 0, cs = l[0].0, ce = l[0].1
            for k in 1..<l.count { let (a, b) = l[k]; if a <= ce { ce = max(ce, b) } else { tot += ce - cs; cs = a; ce = b } }
            return tot + ce - cs
        }
        let last = sets.last!
        let prev = Array(sets.dropLast().suffix(3))
        var sum = 0.0
        for p in prev { let u = unionLen(last + p); sum += u > 0 ? Double(overlap(last, p)) / Double(u) : 0 }
        let v = Int((sum / Double(prev.count) * 100 - Double(consistencyOffset)).rounded())
        return min(max(v, 0), 100)
    }

    /// Siestas del día de la noche que acaba el [nightDate]: empiezan entre las 12:00 de la víspera y las 12:00 de ese día.
    static func napsForNight(_ sessions: [ActivitySession], _ nightDate: String) -> [ActivitySession] {
        guard let d0 = TimeUtil.parseDayKey(nightDate) else { return [] }
        let to = d0 + 12 * 3_600_000
        let from = to - 86_400_000
        return sessions.filter { $0.type == napType && $0.startMillis >= from && $0.startMillis < to }
    }

    /// Siestas como (minuto de inicio, minuto de fin) en hora de invierno, para sleepConsistency.
    static func napMinutes(_ naps: [ActivitySession]) -> [(Int, Int)] {
        return naps.map { n in
            let a = TimeUtil.parts(n.startMillis), b = TimeUtil.parts(n.endMillis)
            return standardNight(TimeUtil.dayKey(n.startMillis), a.hour * 60 + a.minute, b.hour * 60 + b.minute)
        }
    }

    /// Minutos que restan las siestas a la necesidad (WHOOP resta el tiempo DORMIDO de la siesta: ~95 % del tiempo en cama).
    static let napAsleepFraction = 0.95
    static func napNeedMinutes(_ naps: [ActivitySession]) -> Int {
        return naps.reduce(0) { $0 + NapStages.asleepMinutes($1) }
    }

    /// Minutos extra de sueño por el esfuerzo del día (30/10, igual que Android): 0,0386 · esfuerzo^2,527, ajustado con 32 noches
    /// de la API de WHOOP (error medio 0,8 min; la de antes, 6 min por punto desde 8, 3,9).
    static func sleepNeedFromStrain(_ strain: Double) -> Int {
        if strain <= 0 { return 0 }
        return Int((0.0386 * pow(strain, 2.527)).rounded())
    }
}

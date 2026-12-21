import Foundation
import UIKit
import UserNotifications

/// Detección de actividades sobre un tramo ya guardado de hr_log.csv.
/// Mismas reglas que `LiveHrProcessor` (media de 4 min > 60 % FCmáx durante 8 min → empieza;
/// < 55 % durante 5 min → termina; hueco > 10 min = se reinicia). Sirve para cuando el pulso
/// del partido llega después desde el historial de la pulsera (móvil lejos, en el vestuario).
enum ActivityDetector {

    static func detect(_ readings: [HrReading], hrMax: Double) -> [(start: Int64, end: Int64)] {
        var out = [(start: Int64, end: Int64)]()
        var recent = [(Int64, Int)]()
        var head = 0
        var sum = 0.0
        var recording = false
        var autoStart: Int64? = nil
        var aboveSince: Int64? = nil
        var belowSince: Int64? = nil
        var lastTime: Int64 = 0

        for r in readings {
            let t = r.timeMillis
            if t <= lastTime { continue }
            if lastTime > 0 && t - lastTime > 10 * 60_000 {
                // Hueco: si estaba grabando, la actividad acaba en la última lectura antes del hueco
                if recording, let s = autoStart, lastTime - s >= 8 * 60_000 { out.append((s, belowSince ?? lastTime)) }
                recording = false; autoStart = nil
                recent.removeAll(); head = 0; sum = 0; aboveSince = nil; belowSince = nil
            }
            lastTime = t
            recent.append((t, r.bpm)); sum += Double(r.bpm)
            while head < recent.count && t - recent[head].0 > 4 * 60_000 { sum -= Double(recent[head].1); head += 1 }
            if head > 4096 { recent.removeFirst(head); head = 0 }
            let pct = sum / Double(recent.count - head) / hrMax

            if !recording {
                if pct > 0.6 {
                    let since = aboveSince ?? t
                    aboveSince = since
                    if t - since > 8 * 60_000 { recording = true; autoStart = since; aboveSince = nil }
                } else {
                    aboveSince = nil
                }
            } else {
                if pct < 0.55 {
                    let since = belowSince ?? t
                    belowSince = since
                    if t - since > 5 * 60_000, let s = autoStart {
                        out.append((s, since))
                        recording = false; autoStart = nil; belowSince = nil
                    }
                } else {
                    belowSince = nil
                }
            }
        }
        // Se acabaron los datos con la actividad abierta: termina en la última lectura
        if recording, let s = autoStart, lastTime - s >= 8 * 60_000 { out.append((s, belowSince ?? lastTime)) }
        return out
    }
}

/// Pasa a PulseGPS, sin tocar nada, las actividades y el pulso del tramo de cada sesión del GPS.
///
/// Cuando el dispositivo cierra la sesión enciende su WiFi "PulseGPS" (http://192.168.4.1).
/// Si el iPhone está conectado a esa WiFi, PulseApp (despierta en segundo plano por la WHOOP)
/// lo nota en `tick()`, pide la lista de sesiones con su hora de inicio y fin (UTC del GPS) y sube:
///  - POST /api/actividades?s=S0024  → "ini_ms,fin_ms,tipo,fc_media,fc_max,esfuerzo,kcal"
///  - POST /api/pulso?s=S0024        → "unix_ms,bpm"
/// Solo vuelve a enviar si algo cambió (nueva actividad, tipo editado o más pulso del historial).
final class PulseGpsSync: ObservableObject {

    static let shared = PulseGpsSync()
    static let baseURL = "http://192.168.4.1"
    private static let probeEvery: TimeInterval = 30
    private static let maxAgeMillis: Int64 = 7 * 86_400_000
    private static let pulseMarginMillis: Int64 = 10 * 60_000
    private static let sentKey = "pulsegps_sent_signatures"

    @Published var status = "Aún no se ha visto el dispositivo PulseGPS."
    @Published var lastSent: String? = nil
    @Published var busy = false

    private let queue = DispatchQueue(label: "pulseapp.pulsegps", qos: .utility)
    private var lastProbe = Date.distantPast
    private var lastContact = Date.distantPast
    private var running = false
    private let lock = NSLock()

    private lazy var session: URLSession = {
        let c = URLSessionConfiguration.ephemeral
        c.timeoutIntervalForRequest = 4
        c.timeoutIntervalForResource = 120
        c.waitsForConnectivity = false
        return URLSession(configuration: c)
    }()

    /// Se llama con cada notificación de la WHOOP (≈1/s) y al abrir la app: como mucho, una comprobación cada 30 s.
    func tick(force: Bool = false) {
        lock.lock()
        if running || (!force && Date().timeIntervalSince(lastProbe) < PulseGpsSync.probeEvery) { lock.unlock(); return }
        running = true
        lastProbe = Date()
        lock.unlock()
        queue.async { [weak self] in self?.run(manual: force) }
    }

    /// Botón "Enviar a PulseGPS ahora": vuelve a mandar todo aunque ya se hubiera enviado.
    func sendNow() {
        UserDefaults.standard.removeObject(forKey: PulseGpsSync.sentKey)
        tick(force: true)
    }

    static func requestNotificationPermission() {
        UNUserNotificationCenter.current().requestAuthorization(options: [.alert, .sound]) { _, _ in }
    }

    // ---------- Trabajo ----------

    private struct GpsSession {
        let name: String
        let ini: Int64
        let fin: Int64
        let hasPulse: Bool
        let hasActivities: Bool
    }

    private func run(manual: Bool) {
        let bg = beginBackground()
        defer {
            lock.lock(); running = false; lock.unlock()
            setBusy(false)
            endBackground(bg)
        }
        // 1) ¿Está a la vista? (si no estamos en su WiFi, falla en unos segundos y no hace nada)
        guard let info = getJSON("/api/info") as? [String: Any], info["fw"] != nil else {
            if manual { setStatus("No encuentro PulseGPS. Conéctate a la WiFi «PulseGPS» (se enciende al cerrar la sesión) y vuelve a probar.") }
            return
        }
        setBusy(true)
        // Primera vez que lo vemos en un rato: pedir ya el historial de la WHOOP, por si el pulso del partido
        // aún está en la pulsera (móvil lejos durante el partido). Si llega más pulso, se reenvía en el siguiente tick.
        if Date().timeIntervalSince(lastContact) > 10 * 60 {
            DispatchQueue.main.async { WhoopManager.shared.requestHistoryNow() }
        }
        lastContact = Date()
        let fw = info["fw"].map { "\($0)" } ?? "?"
        guard let list = getJSON("/api/sesiones") as? [[String: Any]] else {
            setStatus("PulseGPS \(fw) está conectado, pero no pude leer la lista de sesiones.")
            return
        }
        let now = TimeUtil.nowMillis()
        let sessions: [GpsSession] = list.compactMap { d in
            guard let name = d["s"] as? String,
                  let ini = (d["ini"] as? NSNumber)?.int64Value,
                  let fin = (d["fin"] as? NSNumber)?.int64Value, fin - ini > 60_000 else { return nil }
            return GpsSession(name: name, ini: ini, fin: fin,
                              hasPulse: (d["pulso"] as? Bool) ?? false,
                              hasActivities: (d["actividades"] as? Bool) ?? false)
        }.filter { now - $0.fin < PulseGpsSync.maxAgeMillis }

        if sessions.isEmpty {
            setStatus("PulseGPS \(fw) conectado: no hay sesiones de los últimos 7 días con hora del GPS.")
            return
        }

        var sent = UserDefaults.standard.dictionary(forKey: PulseGpsSync.sentKey) as? [String: String] ?? [:]
        var summary = [String]()
        var errors = [String]()
        for s in sessions {
            let key = "\(s.name)@\(s.ini)"
            let (acts, pulse) = prepare(s)
            if acts.isEmpty && pulse.isEmpty { continue }
            let signature = acts.map { "\($0.startMillis)-\($0.endMillis)-\($0.type)" }.joined(separator: ";") + "#\(pulse.count)"
            if sent[key] == signature && s.hasPulse && (acts.isEmpty || s.hasActivities) { continue }

            var ok = true
            if !acts.isEmpty {
                ok = post("/api/actividades?s=\(s.name)", csv: activitiesCSV(acts)) && ok
            }
            if ok && !pulse.isEmpty {
                ok = post("/api/pulso?s=\(s.name)", csv: pulseCSV(pulse)) && ok
            }
            if ok {
                sent[key] = signature
                UserDefaults.standard.set(sent, forKey: PulseGpsSync.sentKey)
                let what = acts.isEmpty ? "pulso sin actividad detectada"
                    : acts.map { "\($0.type) \(Fmt.clock($0.startMillis))–\(Fmt.clock($0.endMillis))" }.joined(separator: ", ")
                summary.append("\(s.name): \(what)")
                ServiceLog.shared.log("📡 PulseGPS \(s.name): \(acts.count) actividades, \(pulse.count) lecturas de pulso enviadas")
            } else {
                errors.append(s.name)
                ServiceLog.shared.log("⚠️ PulseGPS \(s.name): no se pudo enviar")
            }
        }
        if !summary.isEmpty {
            let text = summary.joined(separator: "\n")
            DispatchQueue.main.async { self.lastSent = "\(TimeUtil.timestamp(now).suffix(8).prefix(5)) · " + text }
            notify(title: "Pulso enviado a PulseGPS", body: text)
        }
        if !errors.isEmpty {
            setStatus("PulseGPS \(fw): falló el envío de \(errors.joined(separator: ", ")). Lo reintento en 30 s.")
        } else {
            setStatus("PulseGPS \(fw) conectado: todo enviado (\(sessions.count) sesiones revisadas).")
        }
    }

    /// Actividades de PulseApp que se solapan con la sesión (detectándolas en el pulso guardado si faltan)
    /// y el pulso a enviar: el de las actividades ±10 min, o el de toda la sesión si no hubo actividad.
    private func prepare(_ s: GpsSession) -> ([ActivitySession], [HrReading]) {
        let mgr = WhoopManager.shared
        let store = AppStore.shared
        let readings = mgr.hrLog.readings(from: s.ini, to: s.fin)
        let profile = store.getProfile()
        let age = profile?.ageYears() ?? 30
        let hrMax = Formulas.hrMax(ageYears: age)

        func overlapping() -> [ActivitySession] {
            return store.allSessions()
                .filter { $0.startMillis < s.fin && $0.endMillis > s.ini }
                .sorted { $0.startMillis < $1.startMillis }
        }
        var acts = overlapping()
        // Si el móvil estaba lejos, el pulso del partido llega luego del historial y la detección en directo no lo ve
        if ActivityState.manualStart() == nil {
            var added = 0
            for p in ActivityDetector.detect(readings, hrMax: hrMax) where !acts.contains(where: { $0.startMillis < p.end && $0.endMillis > p.start }) {
                let rhr = BaselineProvider.compute(store: store).map { Int($0.avgRestingHr) }
                if let a = ActivityRecorder.summarize(hrLog: mgr.hrLog, startMillis: p.start, endMillis: p.end, ageYears: age,
                                                     weightKg: profile?.weightKg ?? 75, sex: profile?.sex ?? "M",
                                                     type: "Sin clasificar", autoDetected: true, restingHr: rhr) {
                    Formulas.updateObservedHrMax(a.maxHr)
                    _ = store.saveSession(a)
                    added += 1
                }
            }
            if added > 0 {
                ServiceLog.shared.log("🏃 \(added) actividad(es) detectadas en el pulso de la sesión \(s.name)")
                acts = overlapping()
                DispatchQueue.main.async { AppModel.shared.refresh() }
            }
        }
        let pulse: [HrReading]
        if acts.isEmpty {
            pulse = readings
        } else {
            let m = PulseGpsSync.pulseMarginMillis
            pulse = readings.filter { r in acts.contains { r.timeMillis >= $0.startMillis - m && r.timeMillis <= $0.endMillis + m } }
        }
        return (acts, pulse)
    }

    private func activitiesCSV(_ acts: [ActivitySession]) -> String {
        var out = "ini_ms,fin_ms,tipo,fc_media,fc_max,esfuerzo,kcal\n"
        for a in acts {
            let type = a.type.replacingOccurrences(of: ",", with: " ").replacingOccurrences(of: "\n", with: " ")
            out += "\(a.startMillis),\(a.endMillis),\(type),\(a.avgHr),\(a.maxHr),"
                + String(format: "%.1f", a.strain) + "," + String(format: "%.0f", a.caloriesKcal) + "\n"
        }
        return out
    }

    private func pulseCSV(_ pulse: [HrReading]) -> String {
        var out = "unix_ms,bpm\n"
        out.reserveCapacity(pulse.count * 18)
        for r in pulse { out += "\(r.timeMillis),\(r.bpm)\n" }
        return out
    }

    // ---------- HTTP (síncrono, siempre en la cola propia) ----------

    private func getJSON(_ path: String) -> Any? {
        guard let url = URL(string: PulseGpsSync.baseURL + path) else { return nil }
        var req = URLRequest(url: url)
        req.timeoutInterval = 4
        guard let (data, code) = send(req), code == 200 else { return nil }
        return try? JSONSerialization.jsonObject(with: data)
    }

    private func post(_ path: String, csv: String) -> Bool {
        guard let url = URL(string: PulseGpsSync.baseURL + path) else { return false }
        var req = URLRequest(url: url)
        req.httpMethod = "POST"
        req.timeoutInterval = 60
        req.setValue("text/csv", forHTTPHeaderField: "Content-Type")
        let body = Data(csv.utf8)
        req.setValue(String(body.count), forHTTPHeaderField: "Content-Length")
        req.httpBody = body
        guard let (data, code) = send(req) else { return false }
        if code != 200 {
            ServiceLog.shared.log("⚠️ PulseGPS \(path) → HTTP \(code): \(String(decoding: data.prefix(200), as: UTF8.self))")
            return false
        }
        let json = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any]
        return (json?["ok"] as? Bool) ?? false
    }

    private func send(_ req: URLRequest) -> (Data, Int)? {
        let sem = DispatchSemaphore(value: 0)
        var result: (Data, Int)? = nil
        session.dataTask(with: req) { data, resp, _ in
            if let http = resp as? HTTPURLResponse { result = (data ?? Data(), http.statusCode) }
            sem.signal()
        }.resume()
        sem.wait()
        return result
    }

    // ---------- Utilidades ----------

    private func setStatus(_ s: String) { DispatchQueue.main.async { self.status = s } }
    private func setBusy(_ b: Bool) { DispatchQueue.main.async { self.busy = b } }

    private func beginBackground() -> UIBackgroundTaskIdentifier {
        var id = UIBackgroundTaskIdentifier.invalid
        DispatchQueue.main.sync {
            id = UIApplication.shared.beginBackgroundTask(withName: "PulseGPS") { }
        }
        return id
    }

    private func endBackground(_ id: UIBackgroundTaskIdentifier) {
        if id == .invalid { return }
        DispatchQueue.main.async { UIApplication.shared.endBackgroundTask(id) }
    }

    private func notify(title: String, body: String) {
        let c = UNMutableNotificationContent()
        c.title = title
        c.body = body
        c.sound = .default
        let req = UNNotificationRequest(identifier: "pulsegps-\(UUID().uuidString)", content: c, trigger: nil)
        UNUserNotificationCenter.current().add(req, withCompletionHandler: nil)
    }
}

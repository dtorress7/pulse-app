import Foundation

/// 23/12: hr_log.csv pesa ya ~160 MB. Para mandar los datos de la noche basta con los últimos días:
/// copia el final de hr_log.csv (desde 3 días antes, con la búsqueda binaria de HrLog) y los minutos de movimiento
/// de esos días a dos archivos pequeños en la carpeta temporal. Los originales no se tocan.
enum RecentExport {
    static let days = 3
    static let hrName = "hr_log_ultimos.csv"
    static let motionName = "motion_minutes_ultimos.csv"

    /// Devuelve las URLs de los archivos creados (hr_log y movimiento, los que existan).
    static func make(now: Date = Date()) -> [URL] {
        let cal = Calendar.current
        let startDay = cal.date(byAdding: .day, value: -days, to: cal.startOfDay(for: now)) ?? now
        let cutoffMs = Int64(startDay.timeIntervalSince1970 * 1000)
        let tmp = FileManager.default.temporaryDirectory
        var out: [URL] = []

        // Pulso: bytes desde la primera línea a partir de la que todo es más nuevo que el corte (puede incluir algo más viejo, nunca menos).
        let hrSrc = AppPaths.file(AppPaths.hrLog)
        let hrDst = tmp.appendingPathComponent(hrName)
        if FileManager.default.fileExists(atPath: hrSrc.path) {
            let from = HrLog.offsetBefore(url: hrSrc, time: cutoffMs)
            if copyTail(src: hrSrc, from: from, dst: hrDst) { out.append(hrDst) }
        }

        // Movimiento: cabecera + minutos (hora unix en la 1.ª columna) desde el corte.
        let moSrc = AppPaths.file(AppPaths.motion)
        let moDst = tmp.appendingPathComponent(motionName)
        if let text = try? String(contentsOf: moSrc, encoding: .utf8) {
            let cutoffS = cutoffMs / 1000
            var lines: [Substring] = []
            for (i, line) in text.split(separator: "\n", omittingEmptySubsequences: true).enumerated() {
                if i == 0 && !(line.first?.isNumber ?? false) { lines.append(line); continue }
                if let c = line.firstIndex(of: ","), let t = Int64(line[line.startIndex..<c]), t >= cutoffS { lines.append(line) }
            }
            let body = lines.joined(separator: "\n") + "\n"
            if (try? body.write(to: moDst, atomically: true, encoding: .utf8)) != nil { out.append(moDst) }
        }
        return out
    }

    private static func copyTail(src: URL, from: UInt64, dst: URL) -> Bool {
        guard let inH = try? FileHandle(forReadingFrom: src) else { return false }
        defer { try? inH.close() }
        try? FileManager.default.removeItem(at: dst)
        guard FileManager.default.createFile(atPath: dst.path, contents: nil),
              let outH = try? FileHandle(forWritingTo: dst) else { return false }
        defer { try? outH.close() }
        do {
            try inH.seek(toOffset: from)
            while true {
                guard let chunk = try inH.read(upToCount: 4 * 1024 * 1024), !chunk.isEmpty else { break }
                try outH.write(contentsOf: chunk)
            }
            return true
        } catch {
            return false
        }
    }
}

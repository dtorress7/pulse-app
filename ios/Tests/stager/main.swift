import Foundation

// Comprobación en CI (7/11): las fases y los límites de la noche en Swift (SleepStager.stage, con el modelo y el recorte de inicio/fin
// despierto en la cama) dan lo mismo que Android con 3 noches reales (6→7/11 despierto en la cama al principio y al final, 25→26/10 y
// 4→5/11 de control). nights.csv: "#night,día,inicio ms,fin ms,minuto de inicio de Kotlin,fases de Kotlin", lecturas "ms,lpm,rr|rr…"
// y movimiento "M,<línea de motion_minutes.csv>".
let args = CommandLine.arguments
SleepModel.modelURL = URL(fileURLWithPath: args[2])
let text = try! String(contentsOfFile: args[1], encoding: .utf8)
struct N { var day: String; var s: Int64; var e: Int64; var refStart: Int64; var refStages: String; var ds: Int64 = 0; var de: Int64 = 0; var hr: [HrReading] = []; var mot: [MotionMinute] = []; var wide: [MotionMinute] = []; var shStart: Int64 = 0; var shStages = "" }
var nights: [N] = []
for line in text.split(separator: "\n") {
    if line.hasPrefix("#night") {
        let p = line.split(separator: ",")
        var n = N(day: String(p[1]), s: Int64(p[2])!, e: Int64(p[3])!, refStart: Int64(p[4])!, refStages: String(p[5]))
        if p.count > 7 { n.ds = Int64(p[6])!; n.de = Int64(p[7])! }
        if p.count > 9 { n.shStart = Int64(p[8])!; n.shStages = String(p[9]) }
        nights.append(n)
    } else if line.hasPrefix("W,") {
        if let m = MotionMinute.fromCsv(line.dropFirst(2)) { nights[nights.count - 1].wide.append(m) }
    } else if line.hasPrefix("M,") {
        if let m = MotionMinute.fromCsv(line.dropFirst(2)) { nights[nights.count - 1].mot.append(m) }
    } else {
        let p = line.split(separator: ",", omittingEmptySubsequences: false)
        let rr = p.count > 2 ? p[2].split(separator: "|").compactMap { Double($0) } : []
        nights[nights.count - 1].hr.append(HrReading(timeMillis: Int64(p[0])!, bpm: Int(p[1])!, rr: rr))
    }
}
var bad = 0
for n in nights {
    // 10/11: también los límites por movimiento (motionBounds) desde la ventana del detector
    if n.ds > 0 {
        let b = SleepStager.motionBounds(n.ds, n.de, n.wide)
        let okB = b.0 == n.s && b.1 == n.e
        print("::notice::Noche \(n.day): límites por movimiento Swift \(b.0)–\(b.1) / Kotlin \(n.s)–\(n.e) \(okB ? "OK" : "DISTINTO")")
        if !okB { bad += 1 }
    }
    guard let r = SleepStager.stage(startMillis: n.s, endMillis: n.e, readings: n.hr, motion: n.mot) else {
        print("::error::\(n.day): Swift no da noche"); bad += 1; continue
    }
    let s = r.stages.map(String.init).joined()
    let same = zip(s, n.refStages).filter { $0 == $1 }.count
    let ok = r.startMinute == n.refStart && s.count == n.refStages.count && same == s.count
    print("::notice::Noche \(n.day): inicio Swift \(r.startMinute) / Kotlin \(n.refStart), minutos \(s.count) / \(n.refStages.count), fases iguales \(same) \(ok ? "OK" : "DISTINTO")")
    if !ok { bad += 1 }
    // 24/11: con la corrección personal de las fases (StagePrior) fija [-0,10; 0,03; 0,07]
    if !n.shStages.isEmpty {
        SleepModel.personalShift = [-0.10, 0.03, 0.07]
        let r2 = SleepStager.stage(startMillis: n.s, endMillis: n.e, readings: n.hr, motion: n.mot)
        SleepModel.personalShift = nil
        let s2 = r2.map { $0.stages.map(String.init).joined() } ?? ""
        let ok2 = r2?.startMinute == n.shStart && s2 == n.shStages
        print("::notice::Noche \(n.day) con corrección de fases: \(ok2 ? "OK" : "DISTINTO")")
        if !ok2 { bad += 1 }
    }
}
// 28/12: huecos de movimiento (igual que Android fillMotionGaps): 60 min sin movimiento con pulso de dormido → se rellenan 60;
// con el pulso del hueco a 80 (despierto, sin el móvil) → nada
do {
    let base: Int64 = 1_798_000_000 / 60 * 60
    var mm: [MotionMinute] = []
    for i in 0..<180 where i < 60 || i >= 120 {
        mm.append(MotionMinute(minuteStartUnix: base + Int64(i) * 60, seconds: 60, steps: 0, enmoMg: 0,
                               gyroDps: 1.4, stillSecs: 60, gravX: 0, gravY: 0, gravZ: 0))
    }
    func hr(_ gapBpm: Int) -> [HrReading] {
        var out: [HrReading] = []
        for i in 0..<(180 * 60) {
            let inGap = i >= 3600 && i < 7200
            out.append(HrReading(timeMillis: (base + Int64(i)) * 1000, bpm: inGap ? gapBpm : 56, rr: []))
        }
        return out
    }
    let s0 = base * 1000, e0 = (base + 180 * 60) * 1000
    let a = SleepStager.fillMotionGaps(mm, s0, e0) { hr(56) }.count - mm.count
    let b = SleepStager.fillMotionGaps(mm, s0, e0) { hr(80) }.count - mm.count
    let ok = a == 60 && b == 0
    print("::notice::Huecos de movimiento: rellenados \(a) (60) y \(b) (0) \(ok ? "OK" : "DISTINTO")")
    if !ok { bad += 1 }
}
if bad > 0 { print("::error::El recorte/fases de la noche en Swift no coincide con Android en \(bad) noches"); exit(1) }

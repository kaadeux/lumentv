import Foundation
import os

/// What the AirPlay converter (files taken from Another IPTV Player) expects around it.
enum Log {
    private static let logger = Logger(subsystem: "com.lumentv.ios", category: "airplay")
    static func info(_: String, _ message: @autoclosure () -> String) { let m = message(); logger.info("\(m, privacy: .private)") }
    static func error(_: String, _ message: @autoclosure () -> String) { let m = message(); logger.error("\(m, privacy: .private)") }
}

/// An audio or subtitle track of the file; the id is its stream number.
struct TrackMenuOption: Identifiable, Hashable {
    let id: Int
    let title: String
    var detail: String?
    var langCode: String?
    var isSyntheticTitle = false
}

enum LanguageCode {
    private static let three: [String: String] = [
        "eng": "en", "fra": "fr", "fre": "fr", "spa": "es", "deu": "de", "ger": "de", "ita": "it", "por": "pt",
        "ara": "ar", "nld": "nl", "dut": "nl", "tur": "tr", "rus": "ru", "pol": "pl", "ron": "ro", "rum": "ro",
        "jpn": "ja", "kor": "ko", "zho": "zh", "chi": "zh", "swe": "sv", "dan": "da", "nor": "no", "fin": "fi",
    ]
    static func twoLetters(for code: String) -> String? { code.count == 2 ? code.lowercased() : three[code.lowercased()] }
}

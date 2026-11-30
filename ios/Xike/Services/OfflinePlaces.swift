import Foundation

struct OfflinePlace: Sendable {
    let zhName: String
    let enName: String
    let zhParent: String
    let enParent: String
    let countryCode: String
    let latitude: Double
    let longitude: Double
    let rank: Int
    let pinyinFull: String
    let pinyinInitials: String
}

struct OfflinePlaceIndex: Sendable {
    private static let latitudeWindowDegrees = 1.5
    private static let localReverseMaxKm = 50.0
    private static let regionalReverseMaxKm = 150.0
    private static let defaultSearchLimit = 8

    static let shared: OfflinePlaceIndex = loadBundled()

    let places: [OfflinePlace]

    static func loadBundled() -> OfflinePlaceIndex {
        guard let url = Bundle.main.url(forResource: "outdoor_places", withExtension: "tsv"),
              let text = try? String(contentsOf: url, encoding: .utf8)
        else {
            return OfflinePlaceIndex(places: [])
        }
        return OfflinePlaceIndex(places: parse(text))
    }

    static func parse(_ content: String) -> [OfflinePlace] {
        var result: [OfflinePlace] = []
        result.reserveCapacity(5200)
        content.enumerateLines { line, _ in
            guard !line.isEmpty else { return }
            let cols = line.split(separator: "\t", omittingEmptySubsequences: false)
            guard cols.count >= 8,
                  let lat = Double(cols[5]),
                  let lon = Double(cols[6]),
                  let rank = Int(cols[7]),
                  lat.isFinite, (-90.0...90.0).contains(lat),
                  lon.isFinite, (-180.0...180.0).contains(lon)
            else { return }
            let pinyinCol = cols.count > 8 ? String(cols[8]) : ""
            let pinyinFull: String
            let pinyinInitials: String
            if let comma = pinyinCol.firstIndex(of: ",") {
                pinyinFull = String(pinyinCol[..<comma]).trimmingCharacters(in: .whitespaces)
                pinyinInitials = String(pinyinCol[pinyinCol.index(after: comma)...])
                    .trimmingCharacters(in: .whitespaces)
            } else {
                pinyinFull = pinyinCol.trimmingCharacters(in: .whitespaces)
                pinyinInitials = ""
            }
            result.append(
                OfflinePlace(
                    zhName: String(cols[0]).trimmingCharacters(in: .whitespaces),
                    enName: String(cols[1]).trimmingCharacters(in: .whitespaces),
                    zhParent: String(cols[2]).trimmingCharacters(in: .whitespaces),
                    enParent: String(cols[3]).trimmingCharacters(in: .whitespaces),
                    countryCode: String(cols[4]).trimmingCharacters(in: .whitespaces),
                    latitude: lat,
                    longitude: lon,
                    rank: rank,
                    pinyinFull: pinyinFull,
                    pinyinInitials: pinyinInitials
                )
            )
        }
        return result
    }

    func nearest(latitude: Double, longitude: Double, language: XikeLanguage) -> (name: String, full: String?)? {
        guard !places.isEmpty, latitude.isFinite, longitude.isFinite else { return nil }
        var nearestAny: OfflinePlace?
        var nearestAnyKm = Double.infinity
        var nearestMajor: OfflinePlace?
        var nearestMajorKm = Double.infinity

        for place in places {
            if abs(place.latitude - latitude) > Self.latitudeWindowDegrees { continue }
            let distanceKm = Self.haversineKm(latitude, longitude, place.latitude, place.longitude)
            if distanceKm < nearestAnyKm {
                nearestAnyKm = distanceKm
                nearestAny = place
            }
            if place.rank >= 2 && distanceKm < nearestMajorKm {
                nearestMajorKm = distanceKm
                nearestMajor = place
            }
        }

        let matched: OfflinePlace?
        if let any = nearestAny, nearestAnyKm <= Self.localReverseMaxKm {
            matched = any
        } else if let major = nearestMajor, nearestMajorKm <= Self.regionalReverseMaxKm {
            matched = major
        } else if let any = nearestAny, nearestAnyKm <= Self.regionalReverseMaxKm {
            matched = any
        } else {
            matched = nil
        }

        guard let matched else { return nil }
        return Self.reverseLabel(for: matched, language: language)
    }

    func search(_ query: String, language: XikeLanguage, limit: Int = defaultSearchLimit) -> [WeatherCity] {
        let trimmed = query.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !trimmed.isEmpty, !places.isEmpty else { return [] }

        let lower = trimmed.lowercased()
        let compact = lower.replacingOccurrences(of: " ", with: "")
        let strippedZh = WeatherService.fallbackCityQuery(trimmed) ?? trimmed
        let tokens = lower.split(whereSeparator: { $0.isWhitespace }).map(String.init)
        let isAsciiQuery = compact.unicodeScalars.allSatisfy { scalar in
            let v = scalar.value
            return (0x61...0x7A).contains(v) || (0x30...0x39).contains(v) || v == 0x2D || v == 0x27
        }

        var scored: [(score: Int, index: Int, place: OfflinePlace)] = []
        for (index, place) in places.enumerated() {
            if let score = matchScore(place: place, raw: trimmed, strippedZh: strippedZh,
                                      lower: lower, compact: compact, tokens: tokens,
                                      isAsciiQuery: isAsciiQuery) {
                scored.append((score, index, place))
            }
        }
        guard !scored.isEmpty else { return [] }

        scored.sort { lhs, rhs in
            if lhs.score != rhs.score { return lhs.score < rhs.score }
            if lhs.place.rank != rhs.place.rank { return lhs.place.rank > rhs.place.rank }
            let lName = lhs.place.zhName.isEmpty ? lhs.place.enName : lhs.place.zhName
            let rName = rhs.place.zhName.isEmpty ? rhs.place.enName : rhs.place.zhName
            if lName.count != rName.count { return lName.count < rName.count }
            return lhs.place.enName < rhs.place.enName
        }

        return scored.prefix(limit).map { item in
            Self.cityCandidate(for: item.place, id: -(item.index + 1), language: language)
        }
    }

    private func matchScore(
        place: OfflinePlace,
        raw: String,
        strippedZh: String,
        lower: String,
        compact: String,
        tokens: [String],
        isAsciiQuery: Bool
    ) -> Int? {
        let zh = place.zhName
        let zhStripped = zh.isEmpty ? "" : (WeatherService.fallbackCityQuery(zh) ?? zh)
        let enLower = place.enName.lowercased()
        let enCompact = enLower.replacingOccurrences(of: " ", with: "")
        let zhParent = place.zhParent
        let enParentLower = place.enParent.lowercased()

        if (!zh.isEmpty && (zh == raw || zh == strippedZh || zhStripped == strippedZh))
            || enLower == lower
            || enCompact == compact {
            return 0
        }

        if isAsciiQuery && !place.pinyinFull.isEmpty && place.pinyinFull == compact {
            return 1
        }

        if (!zh.isEmpty && (zh.hasPrefix(raw) || (strippedZh.count >= 2 && zh.hasPrefix(strippedZh))))
            || (lower.count >= 2 && enLower.hasPrefix(lower)) {
            return 2
        }

        if isAsciiQuery && compact.count >= 2 && !place.pinyinInitials.isEmpty && place.pinyinInitials == compact {
            return 3
        }

        if tokens.count == 2 {
            let first = tokens[0]
            let second = tokens[1]
            let secondStripped = WeatherService.fallbackCityQuery(second) ?? second
            let parentMatch = (!zhParent.isEmpty && zhParent.contains(first))
                || (!enParentLower.isEmpty && enParentLower.hasPrefix(first))
            let nameMatch = (!zh.isEmpty && (zh.contains(second) || zh.contains(secondStripped)))
                || enLower.hasPrefix(second)
            if parentMatch && nameMatch { return 4 }
        } else if !isAsciiQuery && raw.count >= 4 && !zhParent.isEmpty && !zh.isEmpty {
            let combined = (WeatherService.fallbackCityQuery(zhParent) ?? zhParent) + zh
            if combined.contains(raw) || combined.contains(strippedZh) { return 4 }
        }

        if isAsciiQuery && compact.count >= 3 && !place.pinyinFull.isEmpty && place.pinyinFull.hasPrefix(compact) {
            return 5
        }
        if raw.count >= 2 && !zh.isEmpty && zh.contains(strippedZh) {
            return 5
        }
        return nil
    }

    private static func displayCountry(_ code: String, language: XikeLanguage) -> String? {
        guard !code.isEmpty else { return nil }
        if !language.isEnglish {
            switch code {
            case "CN": return "中国"
            case "HK": return "中国香港"
            case "MO": return "中国澳门"
            case "TW": return "中国台湾"
            default: break
            }
        }
        let name = language.locale.localizedString(forRegionCode: code)?.trimmingCharacters(in: .whitespacesAndNewlines)
        return (name?.isEmpty == false) ? name : nil
    }

    private static func reverseLabel(for place: OfflinePlace, language: XikeLanguage) -> (name: String, full: String?) {
        let primary = language.isEnglish ? place.enName : (place.zhName.isEmpty ? place.enName : place.zhName)
        let parent = language.isEnglish ? place.enParent : (place.zhParent.isEmpty ? place.enParent : place.zhParent)
        let name = (place.rank == 1 && !parent.isEmpty && parent != primary) ? "\(parent) · \(primary)" : primary
        let country = (["HK", "MO"].contains(place.countryCode) && parent.isEmpty)
            ? nil
            : displayCountry(place.countryCode, language: language)
        var seen = Set<String>()
        let fullParts = [country, parent.isEmpty ? nil : parent, primary]
            .compactMap { $0 }
            .filter { !$0.isEmpty && seen.insert($0).inserted }
        let full = fullParts.joined(separator: language.isEnglish ? ", " : " · ")
        return (name, full.isEmpty ? nil : full)
    }

    private static func cityCandidate(for place: OfflinePlace, id: Int, language: XikeLanguage) -> WeatherCity {
        let primary = language.isEnglish ? place.enName : (place.zhName.isEmpty ? place.enName : place.zhName)
        let parent = language.isEnglish ? place.enParent : (place.zhParent.isEmpty ? place.enParent : place.zhParent)
        let isDistrict = place.rank == 1 && !parent.isEmpty && parent != primary
        let displayName = isDistrict ? "\(parent) · \(primary)" : primary
        let admin1: String? = (isDistrict || parent.isEmpty || parent == primary) ? nil : parent
        let country = (["HK", "MO"].contains(place.countryCode) && parent.isEmpty)
            ? nil
            : displayCountry(place.countryCode, language: language)
        return WeatherCity(
            id: id,
            name: displayName,
            latitude: place.latitude,
            longitude: place.longitude,
            admin1: admin1,
            country: country
        )
    }

    private static func haversineKm(_ lat1: Double, _ lon1: Double, _ lat2: Double, _ lon2: Double) -> Double {
        let earthRadiusKm = 6371.0
        let dLat = (lat2 - lat1) * .pi / 180.0
        let dLon = (lon2 - lon1) * .pi / 180.0
        let rLat1 = lat1 * .pi / 180.0
        let rLat2 = lat2 * .pi / 180.0
        let sinLat = sin(dLat / 2.0)
        let sinLon = sin(dLon / 2.0)
        let a = min(1.0, max(0.0, sinLat * sinLat + cos(rLat1) * cos(rLat2) * sinLon * sinLon))
        return 2.0 * earthRadiusKm * asin(sqrt(a))
    }
}

import CoreLocation
import Foundation

struct WeatherCity: Decodable, Identifiable {
    let id: Int
    let name: String
    let latitude: Double
    let longitude: Double
    let admin1: String?
    let country: String?

    var title: String { [name, admin1, country].compactMap { $0 }.joined(separator: " · ") }
}

enum WeatherService {
    struct RawWeather: Sendable {
        let temperatureCelsius: Double
        let weatherCode: Int
    }

    private struct SearchResponse: Decodable { var results: [WeatherCity]? }
    private struct ForecastResponse: Decodable {
        struct Current: Decodable {
            var temperature_2m: Double
            var weather_code: Int
        }
        let current: Current
    }

    private actor MemoryCache {
        private struct Entry {
            let value: RawWeather
            let storedAt: ContinuousClock.Instant
            let order: UInt64
        }

        private let ttl: Duration = .seconds(600)
        private let maxEntries = 16
        private var entries: [String: Entry] = [:]
        private var sequence: UInt64 = 0

        func get(_ key: String) -> RawWeather? {
            guard let entry = entries[key] else { return nil }
            if entry.storedAt.duration(to: .now) >= ttl {
                entries.removeValue(forKey: key)
                return nil
            }
            sequence += 1
            entries[key] = Entry(value: entry.value, storedAt: entry.storedAt, order: sequence)
            return entry.value
        }

        func set(_ key: String, value: RawWeather) {
            let now = ContinuousClock.Instant.now
            entries = entries.filter { $0.value.storedAt.duration(to: now) < ttl }
            sequence += 1
            entries[key] = Entry(value: value, storedAt: now, order: sequence)
            while entries.count > maxEntries {
                if let eldestKey = entries.min(by: { $0.value.order < $1.value.order })?.key {
                    entries.removeValue(forKey: eldestKey)
                } else {
                    break
                }
            }
        }
    }

    private static let cache = MemoryCache()
    private static let maxWeatherAttempts = 2
    private static let weatherRetryDelay: Duration = .milliseconds(800)
    private static let chineseAdminSuffixes = [
        "特别行政区", "自治区", "自治州", "地区", "新区", "市", "省", "区", "县",
    ]
    private static let session: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.urlCache = nil
        config.timeoutIntervalForRequest = 12
        config.timeoutIntervalForResource = 15
        return URLSession(configuration: config)
    }()

    static func cities(_ text: String, language: XikeLanguage) async throws -> [WeatherCity] {
        let local = await Task.detached(priority: .userInitiated) {
            OfflinePlaceIndex.shared.search(text, language: language)
        }.value
        try Task.checkCancellation()
        if !local.isEmpty { return local }
        let primary = try await queryCities(text, language: language)
        if !primary.isEmpty { return primary }
        guard let fallback = fallbackCityQuery(text) else { return [] }
        return try await queryCities(fallback, language: language)
    }

    private static func queryCities(_ text: String, language: XikeLanguage) async throws -> [WeatherCity] {
        let response: SearchResponse = try await fetch(host: "geocoding-api.open-meteo.com", path: "/v1/search",
            query: ["name": text, "count": "10", "language": language.isEnglish ? "en" : "zh", "format": "json"])
        return response.results ?? []
    }

    static func fallbackCityQuery(_ text: String) -> String? {
        let trimmed = text.trimmingCharacters(in: .whitespacesAndNewlines)
        guard trimmed.count > 2,
              trimmed.unicodeScalars.contains(where: { (0x4E00...0x9FFF).contains($0.value) })
        else { return nil }
        for suffix in chineseAdminSuffixes where trimmed.hasSuffix(suffix) {
            let stripped = String(trimmed.dropLast(suffix.count)).trimmingCharacters(in: .whitespacesAndNewlines)
            if stripped.count >= 2 && stripped != trimmed { return stripped }
        }
        return nil
    }

    static func weatherCacheKey(latitude: Double, longitude: Double) -> String {
        let latValue = (latitude * 100).rounded() / 100
        let lonValue = (longitude * 100).rounded() / 100
        let lat = latValue == 0 ? 0.0 : latValue
        let lon = lonValue == 0 ? 0.0 : lonValue
        return String(format: "%.2f,%.2f", locale: Locale(identifier: "en_US_POSIX"), lat, lon)
    }

    static func rawWeather(latitude: Double, longitude: Double) async throws -> RawWeather {
        let key = weatherCacheKey(latitude: latitude, longitude: longitude)
        if let cached = await cache.get(key) { return cached }
        var lastError: Error?
        for attempt in 0..<maxWeatherAttempts {
            do {
                let response: ForecastResponse = try await fetch(host: "api.open-meteo.com", path: "/v1/forecast", query: [
                    "latitude": String(format: "%.3f", locale: Locale(identifier: "en_US_POSIX"), latitude),
                    "longitude": String(format: "%.3f", locale: Locale(identifier: "en_US_POSIX"), longitude),
                    "current": "temperature_2m,weather_code",
                ])
                let raw = RawWeather(temperatureCelsius: response.current.temperature_2m,
                                     weatherCode: response.current.weather_code)
                await cache.set(key, value: raw)
                return raw
            } catch is CancellationError {
                throw CancellationError()
            } catch {
                lastError = error
                if attempt + 1 < maxWeatherAttempts {
                    try await Task.sleep(for: weatherRetryDelay)
                }
            }
        }
        throw lastError ?? JournalError.unavailable
    }

    static func weather(latitude: Double, longitude: Double, location: String,
                        fullLocation: String?, source: String) async throws -> OutdoorSnapshot {
        let raw = try await rawWeather(latitude: latitude, longitude: longitude)
        let snapshot = OutdoorSnapshot(placeName: location, temperatureCelsius: raw.temperatureCelsius,
                                       weatherCode: raw.weatherCode, capturedAt: Date.now.epochMillis,
                                       fullPlaceName: fullLocation, locationSource: source)
        guard let normalized = snapshot.normalized else { throw JournalError.unavailable }
        return normalized
    }

    static func place(for location: CLLocation, precise: Bool, language: XikeLanguage) async throws -> (name: String, full: String?) {
        let geocoder = CLGeocoder()
        do {
            let places = try await withTaskCancellationHandler {
                try await geocoder.reverseGeocodeLocation(location, preferredLocale: language.locale)
            } onCancel: { geocoder.cancelGeocode() }
            if let place = places.first {
                let region = place.subLocality ?? place.locality ?? place.administrativeArea ?? place.country
                if let name = precise ? (place.thoroughfare ?? region) : region {
                    let parts = precise
                        ? [place.administrativeArea, place.locality, place.subLocality, place.thoroughfare, place.subThoroughfare]
                        : [place.administrativeArea, place.locality, place.subLocality]
                    var seen = Set<String>()
                    let full = parts.compactMap { $0 }.filter { seen.insert($0).inserted }.joined(separator: language.isEnglish ? ", " : "")
                    return (name, full.isEmpty ? nil : full)
                }
            }
        } catch is CancellationError {
            throw CancellationError()
        } catch {
            // Fall through to offline coordinate index.
        }
        try Task.checkCancellation()
        let lat = location.coordinate.latitude
        let lon = location.coordinate.longitude
        let offline = await Task.detached(priority: .userInitiated) {
            OfflinePlaceIndex.shared.nearest(latitude: lat, longitude: lon, language: language)
        }.value
        try Task.checkCancellation()
        if let offline {
            return offline
        }
        throw JournalError.unavailable
    }

    private static func fetch<T: Decodable>(host: String, path: String, query: [String: String]) async throws -> T {
        var components = URLComponents()
        components.scheme = "https"
        components.host = host
        components.path = path
        components.queryItems = query.sorted { $0.key < $1.key }.map { URLQueryItem(name: $0.key, value: $0.value) }
        guard let url = components.url else { throw JournalError.unavailable }
        let (data, response) = try await session.data(from: url)
        guard let http = response as? HTTPURLResponse, http.statusCode == 200 else { throw JournalError.unavailable }
        return try JSONDecoder().decode(T.self, from: data)
    }
}

@MainActor
final class OneTimeLocation: NSObject, @preconcurrency CLLocationManagerDelegate {
    private static let fallbackMaxAgeSeconds: TimeInterval = 300
    private let manager = CLLocationManager()
    private var requested = false
    private var continuation: CheckedContinuation<CLLocation, Error>?
    private var timeout: Task<Void, Never>?

    override init() {
        super.init()
        manager.delegate = self
        manager.desiredAccuracy = kCLLocationAccuracyHundredMeters
    }

    func get() async throws -> CLLocation {
        try await withTaskCancellationHandler {
            try await withCheckedThrowingContinuation { continuation in
                self.continuation = continuation
                if Task.isCancelled { complete(.failure(CancellationError())); return }
                timeout = Task { [weak self] in
                    try? await Task.sleep(for: .seconds(20))
                    if !Task.isCancelled { self?.completeWithFallbackOrFailure() }
                }
                resolvePermission()
            }
        } onCancel: {
            Task { @MainActor in self.complete(.failure(CancellationError())) }
        }
    }

    func locationManagerDidChangeAuthorization(_ manager: CLLocationManager) { resolvePermission() }

    func locationManager(_ manager: CLLocationManager, didUpdateLocations locations: [CLLocation]) {
        guard let location = locations.last,
              CLLocationCoordinate2DIsValid(location.coordinate), location.horizontalAccuracy >= 0
        else { completeWithFallbackOrFailure(); return }
        complete(.success(location))
    }

    func locationManager(_ manager: CLLocationManager, didFailWithError error: Error) {
        completeWithFallbackOrFailure()
    }

    func weather(_ language: XikeLanguage) async throws -> OutdoorSnapshot {
        let location = try await get()
        let precise = manager.accuracyAuthorization == .fullAccuracy && location.horizontalAccuracy <= 100
        async let placeTask: (name: String, full: String?)? = {
            do {
                return try await WeatherService.place(for: location, precise: precise, language: language)
            } catch {
                return nil
            }
        }()
        async let weatherTask: WeatherService.RawWeather? = {
            do {
                return try await WeatherService.rawWeather(latitude: location.coordinate.latitude,
                                                           longitude: location.coordinate.longitude)
            } catch {
                return nil
            }
        }()
        let (place, weather) = await (placeTask, weatherTask)
        try Task.checkCancellation()
        if let weather {
            let name = place?.name ?? language.text("当前位置", "Current location")
            let snapshot = OutdoorSnapshot(placeName: name, temperatureCelsius: weather.temperatureCelsius,
                                           weatherCode: weather.weatherCode, capturedAt: Date.now.epochMillis,
                                           fullPlaceName: place?.full, locationSource: "system")
            guard let normalized = snapshot.normalized else { throw JournalError.unavailable }
            return normalized
        }
        if let place {
            let snapshot = OutdoorSnapshot(placeName: place.name, temperatureCelsius: nil, weatherCode: nil,
                                           capturedAt: Date.now.epochMillis, source: nil,
                                           fullPlaceName: place.full, locationSource: "system")
            guard let normalized = snapshot.normalized else { throw JournalError.unavailable }
            return normalized
        }
        throw JournalError.unavailable
    }

    private func completeWithFallbackOrFailure() {
        if let cached = manager.location,
           CLLocationCoordinate2DIsValid(cached.coordinate),
           cached.horizontalAccuracy >= 0,
           abs(cached.timestamp.timeIntervalSinceNow) <= Self.fallbackMaxAgeSeconds {
            complete(.success(cached))
            return
        }
        complete(.failure(JournalError.unavailable))
    }

    private func resolvePermission() {
        guard continuation != nil else { return }
        switch manager.authorizationStatus {
        case .notDetermined: manager.requestWhenInUseAuthorization()
        case .authorizedAlways, .authorizedWhenInUse:
            if !requested { requested = true; manager.requestLocation() }
        default: complete(.failure(JournalError.unavailable))
        }
    }

    private func complete(_ result: Result<CLLocation, Error>) {
        timeout?.cancel()
        timeout = nil
        manager.stopUpdatingLocation()
        continuation?.resume(with: result)
        continuation = nil
        requested = false
    }
}

extension OutdoorSnapshot {
    func condition(_ language: XikeLanguage) -> String {
        guard let weatherCode else { return "" }
        return switch weatherCode {
        case 0: language.text("晴", "Clear")
        case 1, 2, 3: language.text("多云", "Cloudy")
        case 45, 48: language.text("雾", "Fog")
        case 51...57: language.text("毛毛雨", "Drizzle")
        case 61...67, 80...82: language.text("雨", "Rain")
        case 71...77, 85, 86: language.text("雪", "Snow")
        case 95...99: language.text("雷雨", "Thunderstorm")
        default: language.text("天气", "Weather")
        }
    }

    var weatherIcon: String {
        guard let weatherCode else { return "mappin.and.ellipse" }
        return switch weatherCode {
        case 0: "sun.max"
        case 45, 48: "cloud.fog"
        case 51...67, 80...82: "cloud.rain"
        case 71...77, 85, 86: "cloud.snow"
        case 95...99: "cloud.bolt.rain"
        default: "cloud.sun"
        }
    }
}

package com.xike.app.outdoor

import android.content.Context
import com.xike.app.data.model.MAX_PLACE_NAME_LENGTH
import java.io.BufferedReader
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.Locale
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

internal data class OfflinePlace(
    val zhName: String,
    val enName: String,
    val zhParent: String,
    val enParent: String,
    val countryCode: String,
    val latitude: Double,
    val longitude: Double,
    val rank: Int,
    val pinyinFull: String,
    val pinyinInitials: String,
)

internal data class OfflinePlaceLabel(
    val label: String,
    val fullLabel: String,
)

internal class OfflinePlaceIndex(private val places: List<OfflinePlace>) {
    fun nearest(
        latitude: Double,
        longitude: Double,
        locale: Locale,
    ): OfflinePlaceLabel? {
        if (places.isEmpty() || !latitude.isFinite() || !longitude.isFinite()) return null
        var nearestAny: OfflinePlace? = null
        var nearestAnyKm = Double.POSITIVE_INFINITY
        var nearestMajor: OfflinePlace? = null
        var nearestMajorKm = Double.POSITIVE_INFINITY

        for (place in places) {
            if (abs(place.latitude - latitude) > LATITUDE_SEARCH_WINDOW_DEGREES) continue
            val distanceKm = haversineKm(latitude, longitude, place.latitude, place.longitude)
            if (distanceKm < nearestAnyKm) {
                nearestAnyKm = distanceKm
                nearestAny = place
            }
            if (place.rank >= 2 && distanceKm < nearestMajorKm) {
                nearestMajorKm = distanceKm
                nearestMajor = place
            }
        }

        val matched =
            when {
                nearestAny != null && nearestAnyKm <= LOCAL_REVERSE_MAX_KM -> nearestAny
                nearestMajor != null && nearestMajorKm <= REGIONAL_REVERSE_MAX_KM -> nearestMajor
                nearestAny != null && nearestAnyKm <= REGIONAL_REVERSE_MAX_KM -> nearestAny
                else -> null
            } ?: return null

        return matched.toReverseLabel(locale)
    }

    fun search(
        query: String,
        locale: Locale,
        limit: Int = DEFAULT_SEARCH_LIMIT,
    ): List<OutdoorCityCandidate> {
        val trimmed = query.trim()
        if (trimmed.isBlank() || places.isEmpty()) return emptyList()

        val lower = trimmed.lowercase(Locale.ROOT)
        val compact = lower.replace(" ", "")
        val strippedZh = fallbackCitySearchQuery(trimmed) ?: trimmed
        val tokens = lower.split(WHITESPACE_REGEX).filter(String::isNotBlank)
        val isAsciiQuery = compact.all {
            it in 'a'..'z' || it in '0'..'9' || it == '-' || it == '\''
        }

        val scored = mutableListOf<Pair<Int, OfflinePlace>>()
        for (place in places) {
            val score = matchScore(place, trimmed, strippedZh, lower, compact, tokens, isAsciiQuery)
            if (score != null) {
                scored.add(score to place)
            }
        }
        if (scored.isEmpty()) return emptyList()

        return scored
            .sortedWith(
                compareBy<Pair<Int, OfflinePlace>>(
                    { it.first },
                    { -it.second.rank },
                    { it.second.zhName.ifBlank { it.second.enName }.length },
                    { it.second.enName },
                )
            )
            .take(limit)
            .map { (_, place) -> place.toCityCandidate(locale) }
    }

    private fun matchScore(
        place: OfflinePlace,
        raw: String,
        strippedZh: String,
        lower: String,
        compact: String,
        tokens: List<String>,
        isAsciiQuery: Boolean,
    ): Int? {
        val zh = place.zhName
        val zhStripped = if (zh.isNotEmpty()) stripTrailingPlaceSuffix(zh) else ""
        val enLower = place.enName.lowercase(Locale.ROOT)
        val enCompact = enLower.replace(" ", "")
        val zhParent = place.zhParent
        val enParentLower = place.enParent.lowercase(Locale.ROOT)

        // Tier 0: Exact match on Chinese or English place name.
        if (
            (zh.isNotEmpty() && (zh == raw || zh == strippedZh || zhStripped == strippedZh)) ||
                enLower == lower ||
                enCompact == compact
        ) {
            return 0
        }

        // Tier 1: Exact Pinyin full-spelling match.
        if (isAsciiQuery && place.pinyinFull.isNotEmpty() && place.pinyinFull == compact) {
            return 1
        }

        // Tier 2: Prefix match on Chinese or English name.
        if (
            (zh.isNotEmpty() &&
                (zh.startsWith(raw) || (strippedZh.length >= 2 && zh.startsWith(strippedZh)))) ||
                (lower.length >= 2 && enLower.startsWith(lower))
        ) {
            return 2
        }

        // Tier 3: Exact Pinyin initials match (e.g., "hz" -> 杭州, "bj" -> 北京).
        if (
            isAsciiQuery &&
                compact.length >= 2 &&
                place.pinyinInitials.isNotEmpty() &&
                place.pinyinInitials == compact
        ) {
            return 3
        }

        // Tier 4: Combined parent + name query (e.g., "北京 朝阳" or "杭州西湖").
        if (tokens.size == 2) {
            val (first, second) = tokens
            val secondStripped = fallbackCitySearchQuery(second) ?: second
            val parentMatch =
                (zhParent.isNotEmpty() && zhParent.contains(first)) ||
                    (enParentLower.isNotEmpty() && enParentLower.startsWith(first))
            val nameMatch =
                (zh.isNotEmpty() && (zh.contains(second) || zh.contains(secondStripped))) ||
                    enLower.startsWith(second)
            if (parentMatch && nameMatch) return 4
        } else if (!isAsciiQuery && raw.length >= 4 && zhParent.isNotEmpty() && zh.isNotEmpty()) {
            val combined = stripTrailingPlaceSuffix(zhParent) + zh
            if (combined.contains(raw) || combined.contains(strippedZh)) return 4
        }

        // Tier 5: Pinyin prefix or substring match.
        if (
            isAsciiQuery &&
                compact.length >= 3 &&
                place.pinyinFull.isNotEmpty() &&
                place.pinyinFull.startsWith(compact)
        ) {
            return 5
        }
        if (raw.length >= 2 && zh.isNotEmpty() && zh.contains(strippedZh)) {
            return 5
        }

        return null
    }

    companion object {
        private const val ASSET_NAME = "outdoor_places.tsv"
        private const val LATITUDE_SEARCH_WINDOW_DEGREES = 1.5
        private const val LOCAL_REVERSE_MAX_KM = 50.0
        private const val REGIONAL_REVERSE_MAX_KM = 150.0
        private const val DEFAULT_SEARCH_LIMIT = 8
        private val WHITESPACE_REGEX = Regex("\\s+")

        @Volatile private var cached: OfflinePlaceIndex? = null

        fun load(context: Context): OfflinePlaceIndex {
            cached?.let {
                return it
            }
            return synchronized(this) {
                cached?.let {
                    return it
                }
                val parsed = runCatching {
                    context.applicationContext.assets.open(ASSET_NAME).use { stream ->
                        BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8))
                            .use(::parse)
                    }
                }
                    .getOrDefault(emptyList())
                OfflinePlaceIndex(parsed).also { cached = it }
            }
        }

        internal fun parse(reader: BufferedReader): List<OfflinePlace> = buildList {
            reader.forEachLine { rawLine ->
                if (rawLine.isBlank()) return@forEachLine
                val cols = rawLine.split('\t')
                if (cols.size < 8) return@forEachLine
                val lat = cols[5].toDoubleOrNull() ?: return@forEachLine
                val lon = cols[6].toDoubleOrNull() ?: return@forEachLine
                val rank = cols[7].toIntOrNull() ?: return@forEachLine
                if (
                    !lat.isFinite() ||
                        lat !in -90.0..90.0 ||
                        !lon.isFinite() ||
                        lon !in -180.0..180.0
                ) {
                    return@forEachLine
                }
                val pinyinCol = cols.getOrNull(8).orEmpty()
                val comma = pinyinCol.indexOf(',')
                val pinyinFull = if (comma >= 0) pinyinCol.substring(0, comma) else pinyinCol
                val pinyinInitials = if (comma >= 0) pinyinCol.substring(comma + 1) else ""
                add(
                    OfflinePlace(
                        zhName = cols[0].trim(),
                        enName = cols[1].trim(),
                        zhParent = cols[2].trim(),
                        enParent = cols[3].trim(),
                        countryCode = cols[4].trim(),
                        latitude = lat,
                        longitude = lon,
                        rank = rank,
                        pinyinFull = pinyinFull.trim(),
                        pinyinInitials = pinyinInitials.trim(),
                    )
                )
            }
        }
    }
}

private fun stripTrailingPlaceSuffix(name: String): String = fallbackCitySearchQuery(name) ?: name

private fun displayCountryName(countryCode: String, locale: Locale): String {
    if (countryCode.isBlank()) return ""
    if (locale.language != "en") {
        when (countryCode) {
            "CN" -> return "中国"
            "HK" -> return "中国香港"
            "MO" -> return "中国澳门"
            "TW" -> return "中国台湾"
        }
    }
    return runCatching {
            Locale.Builder().setRegion(countryCode).build().getDisplayCountry(locale).trim()
        }
        .getOrDefault("")
}

private fun OfflinePlace.toReverseLabel(locale: Locale): OfflinePlaceLabel {
    val isEnglish = locale.language == "en"
    val primary = if (isEnglish) enName else zhName.ifBlank { enName }
    val parent = if (isEnglish) enParent else zhParent.ifBlank { enParent }
    val label =
        if (rank == 1 && parent.isNotBlank() && parent != primary) {
            "$parent · $primary"
        } else {
            primary
        }
    val country =
        if (countryCode in setOf("HK", "MO") && parent.isBlank()) ""
        else displayCountryName(countryCode, locale)
    val fullLabel =
        listOf(country, parent, primary)
            .filter(String::isNotBlank)
            .distinct()
            .joinToString(" · ")
            .ifBlank { label }
    return OfflinePlaceLabel(
        label = label.take(MAX_PLACE_NAME_LENGTH),
        fullLabel = fullLabel.take(MAX_PLACE_NAME_LENGTH),
    )
}

private fun OfflinePlace.toCityCandidate(locale: Locale): OutdoorCityCandidate {
    val isEnglish = locale.language == "en"
    val primary = if (isEnglish) enName else zhName.ifBlank { enName }
    val parent = if (isEnglish) enParent else zhParent.ifBlank { enParent }
    val name =
        (if (rank == 1 && parent.isNotBlank() && parent != primary) "$parent · $primary"
            else primary)
            .take(MAX_PLACE_NAME_LENGTH)
    val country =
        if (countryCode in setOf("HK", "MO") && parent.isBlank()) ""
        else displayCountryName(countryCode, locale)
    val subtitle =
        listOf(parent, country)
            .filter(String::isNotBlank)
            .distinct()
            .joinToString(" · ")
            .take(MAX_PLACE_NAME_LENGTH)
    val fullLabel =
        listOf(parent, primary)
            .filter(String::isNotBlank)
            .distinct()
            .joinToString(" · ")
            .ifBlank { primary }
            .take(MAX_PLACE_NAME_LENGTH)
    return OutdoorCityCandidate(
        name = name,
        subtitle = subtitle,
        fullLabel = fullLabel,
        latitude = latitude,
        longitude = longitude,
    )
}

private fun haversineKm(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val earthRadiusKm = 6371.0
    val dLat = Math.toRadians(lat2 - lat1)
    val dLon = Math.toRadians(lon2 - lon1)
    val rLat1 = Math.toRadians(lat1)
    val rLat2 = Math.toRadians(lat2)
    val sinLat = sin(dLat / 2.0)
    val sinLon = sin(dLon / 2.0)
    val a = sinLat * sinLat + cos(rLat1) * cos(rLat2) * sinLon * sinLon
    return 2.0 * earthRadiusKm * asin(sqrt(a.coerceIn(0.0, 1.0)))
}

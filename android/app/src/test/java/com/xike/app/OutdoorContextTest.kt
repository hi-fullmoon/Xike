package com.xike.app

import com.xike.app.data.JournalEntry
import com.xike.app.data.Mood
import com.xike.app.data.model.JournalDraft
import com.xike.app.data.model.LocationSource
import com.xike.app.data.model.OutdoorSnapshot
import com.xike.app.data.model.retainOutdoorForEditedTime
import com.xike.app.feature.moment.suggestedCityQuery
import com.xike.app.outdoor.InMemoryWeatherCache
import com.xike.app.outdoor.OfflinePlaceIndex
import com.xike.app.outdoor.coarseRetryCoordinates
import com.xike.app.outdoor.fallbackCitySearchQuery
import com.xike.app.outdoor.firstNonNullResult
import com.xike.app.outdoor.formatReverseGeocodedShortLabel
import com.xike.app.outdoor.formatWeatherCacheKey
import com.xike.app.outdoor.locationSourceName
import com.xike.app.outdoor.parseOutdoorCityCandidates
import com.xike.app.outdoor.placeOnlySnapshot
import java.io.File
import java.nio.charset.StandardCharsets
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OutdoorContextTest {
    @Test
    fun `location providers survive snapshot draft and backup json independently of weather`() {
        for (provider in LocationSource.entries) {
            val snapshot = OutdoorSnapshot("杭州", 20.0, 1, 123L, locationSource = provider)
            val restored = OutdoorSnapshot.fromJson(snapshot.toJson())!!
            assertEquals(provider, restored.locationSource)
            assertEquals("Open-Meteo", restored.source)
            val draft = JournalDraft(outdoor = snapshot, updatedAt = 123L)
            assertEquals(provider, JournalDraft.fromJson(draft.toJson()).outdoor!!.locationSource)
            val entry =
                JournalEntry(
                    id = "source-round-trip",
                    mood = Mood.CALM,
                    tags = emptyList(),
                    note = "",
                    outdoor = snapshot,
                )
            assertEquals(provider, JournalEntry.fromJson(entry.toJson()).outdoor!!.locationSource)
        }
    }

    @Test
    fun `legacy and unrecognized location sources remain unknown instead of guessing system`() {
        val legacy = OutdoorSnapshot("杭州", 20.0, 1, 123L).toJson()
        assertNull(OutdoorSnapshot.fromJson(legacy)!!.locationSource)
        legacy.put("locationSource", "future-provider")
        assertNull(OutdoorSnapshot.fromJson(legacy)!!.locationSource)
        assertEquals("Open-Meteo", OutdoorSnapshot.fromJson(legacy)!!.source)
    }

    @Test
    fun `location source display labels follow the requested language`() {
        assertEquals("高德定位", locationSourceName(LocationSource.AMAP, Locale.CHINESE))
        assertEquals("系统定位", locationSourceName(LocationSource.SYSTEM, Locale.CHINESE))
        assertEquals("手动选择", locationSourceName(LocationSource.MANUAL, Locale.CHINESE))
        assertEquals("AMap", locationSourceName(LocationSource.AMAP, Locale.ENGLISH))
        assertEquals("System location", locationSourceName(LocationSource.SYSTEM, Locale.ENGLISH))
        assertEquals("Manually selected", locationSourceName(LocationSource.MANUAL, Locale.ENGLISH))
    }

    @Test
    fun `snapshot json round trip preserves normalized values`() {
        val snapshot =
            OutdoorSnapshot(
                placeName = "上海 · 浦东新区 · 世纪大道",
                temperatureCelsius = 27.2,
                weatherCode = 2,
                capturedAt = 1_700_000_000_000L,
            )

        val json = snapshot.toJson()
        assertEquals(snapshot, OutdoorSnapshot.fromJson(json))
        assertEquals(
            setOf("placeName", "temperatureCelsius", "weatherCode", "capturedAt", "source"),
            json.keys().asSequence().toSet(),
        )
    }

    @Test
    fun `invalid snapshot is rejected`() {
        assertNull(OutdoorSnapshot("", 27.0, 2, 100L).normalizedOrNull())
        assertNull(OutdoorSnapshot("上海", Double.NaN, 2, 100L).normalizedOrNull())
        assertNull(OutdoorSnapshot("上海", 27.0, -1, 100L).normalizedOrNull())
        assertNull(OutdoorSnapshot("上海", 27.0, null, 100L).normalizedOrNull())
        assertNull(OutdoorSnapshot("上海", null, 2, 100L).normalizedOrNull())
        assertNull(OutdoorSnapshot("上海", 27.0, 2, 0L).normalizedOrNull())
    }

    @Test
    fun `place only snapshot survives draft entry and json round trip without weather`() {
        val snapshot =
            placeOnlySnapshot(
                placeName = "杭州 · 西湖区",
                fullPlaceName = "中国 · 浙江省 · 杭州市 · 西湖区",
                locationSource = LocationSource.SYSTEM,
                capturedAt = 1_700_000_000_000L,
            )!!
        assertFalse(snapshot.hasWeather)
        assertNull(snapshot.temperatureCelsius)
        assertNull(snapshot.weatherCode)
        assertNull(snapshot.source)

        val json = snapshot.toJson()
        assertEquals(
            setOf("placeName", "capturedAt", "fullPlaceName", "locationSource"),
            json.keys().asSequence().toSet(),
        )
        assertEquals(snapshot, OutdoorSnapshot.fromJson(json))

        val draft = JournalDraft(outdoor = snapshot, updatedAt = 1_700_000_000_000L)
        assertEquals(snapshot, JournalDraft.fromJson(draft.toJson()).outdoor)

        val entry =
            JournalEntry(
                id = "place-only-round-trip",
                mood = Mood.CALM,
                tags = emptyList(),
                note = "",
                outdoor = snapshot,
            )
        assertEquals(snapshot, JournalEntry.fromJson(entry.toJson()).outdoor)
    }

    @Test
    fun `coarse retry coordinates round to three decimal places`() {
        val coarse = coarseRetryCoordinates(30.293654, 120.161421)
        assertEquals(30.294, coarse.latitude, 0.000001)
        assertEquals(120.161, coarse.longitude, 0.000001)
    }

    @Test
    fun `suggested city query extracts leading city segment and skips fallback placeholders`() {
        assertEquals("上海", suggestedCityQuery("上海 · 浦东新区 · 世纪大道"))
        assertEquals("杭州", suggestedCityQuery("杭州"))
        assertEquals("Hangzhou", suggestedCityQuery("Hangzhou · Xihu District"))
        assertEquals("", suggestedCityQuery("当前位置"))
        assertEquals("", suggestedCityQuery("Current location"))
        assertEquals("", suggestedCityQuery("   "))
        assertEquals("", suggestedCityQuery(null))
    }

    @Test
    fun `weather codes map to stable Chinese labels`() {
        assertEquals("晴朗", weatherConditionLabel(0))
        assertEquals("有雨", weatherConditionLabel(63))
        assertEquals("雷雨伴冰雹", weatherConditionLabel(99))
        assertEquals("天气未知", weatherConditionLabel(100))
    }

    @Test
    fun `slow first provider does not block a later location result`() = runBlocking {
        val result =
            withTimeout(1_000L) {
                firstNonNullResult(listOf("network", "gps")) { provider ->
                    if (provider == "network") awaitCancellation() else "gps-location"
                }
            }

        assertEquals("gps-location", result)
    }

    @Test
    fun `selection waits for a preferred result instead of taking the first result`() =
        runBlocking {
            val result =
                firstNonNullResult(
                    listOf(500, 20),
                    timeoutMillis = 1_000L,
                    isPreferred = { it <= 100 },
                    isBetter = { candidate, previous -> candidate < previous },
                ) { value ->
                    if (value == 20) delay(20)
                    value
                }
            assertEquals(20, result)
        }

    @Test
    fun `timeout retains the best available result and cancels unfinished requests`() =
        runBlocking {
            var unfinishedCancelled = false
            val result =
                firstNonNullResult(
                    listOf(500, 200, null),
                    timeoutMillis = 100L,
                    isPreferred = { it <= 100 },
                    isBetter = { candidate, previous -> candidate < previous },
                ) { value ->
                    if (value == null) {
                        try {
                            awaitCancellation()
                        } finally {
                            unfinishedCancelled = true
                        }
                    } else value
                }
            assertEquals(200, result)
            assertTrue(unfinishedCancelled)
        }

    @Test
    fun `failed provider does not discard the other provider result`() = runBlocking {
        val result =
            firstNonNullResult(listOf(false, true)) { available ->
                check(available)
                available
            }
        assertEquals(true, result)
    }

    @Test
    fun `editing within a date retains outdoor snapshot while crossing dates removes it`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val original =
            LocalDate.of(2026, 8, 26).atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
        val sameDate =
            LocalDate.of(2026, 8, 26).atTime(22, 0).atZone(zone).toInstant().toEpochMilli()
        val nextDate =
            LocalDate.of(2026, 8, 27).atTime(9, 0).atZone(zone).toInstant().toEpochMilli()
        val snapshot = OutdoorSnapshot("上海", 28.0, 1, original)

        assertEquals(snapshot, retainOutdoorForEditedTime(snapshot, original, sameDate, zone))
        assertNull(retainOutdoorForEditedTime(snapshot, original, nextDate, zone))

        val placeOnly =
            placeOnlySnapshot(
                placeName = "京都 · 鸭川",
                fullPlaceName = null,
                locationSource = LocationSource.MANUAL,
                capturedAt = original,
            )!!
        assertEquals(placeOnly, retainOutdoorForEditedTime(placeOnly, original, nextDate, zone))
    }

    @Test
    fun `backdated draft retains manual place without weather`() {
        val zone = ZoneId.of("Asia/Shanghai")
        val yesterday =
            LocalDate.of(2026, 8, 25).atTime(20, 0).atZone(zone).toInstant().toEpochMilli()
        val today = LocalDate.of(2026, 8, 26).atTime(10, 0).atZone(zone).toInstant().toEpochMilli()
        val placeOnly =
            placeOnlySnapshot(
                placeName = "家里书房",
                fullPlaceName = null,
                locationSource = LocationSource.MANUAL,
                capturedAt = yesterday,
            )!!
        val weatherToday = OutdoorSnapshot("上海", 26.0, 1, today)

        val backdatedPlaceDraft =
            JournalDraft(recordedAt = yesterday, outdoor = placeOnly, updatedAt = today)
                .normalized()
        assertEquals(placeOnly, backdatedPlaceDraft.outdoor)

        val backdatedWeatherDraft =
            JournalDraft(recordedAt = yesterday, outdoor = weatherToday, updatedAt = today)
                .normalized()
        assertNull(backdatedWeatherDraft.outdoor)
    }

    @Test
    fun `city candidate parser returns multiple matches and skips invalid coordinates`() {
        val payload =
            JSONObject(
                """
                {
                  "results": [
                    {
                      "name": "Chaoyang",
                      "admin1": "Beijing",
                      "country": "China",
                      "latitude": 39.9219,
                      "longitude": 116.4436
                    },
                    {
                      "name": "Chaoyang",
                      "admin1": "Liaoning",
                      "country": "China",
                      "latitude": 41.5737,
                      "longitude": 120.4508
                    },
                    {
                      "name": "Broken",
                      "admin1": "Nowhere"
                    }
                  ]
                }
                """
                    .trimIndent()
            )
        val candidates = parseOutdoorCityCandidates(payload, "Chaoyang", Locale.ENGLISH)
        assertEquals(2, candidates.size)
        assertEquals("Chaoyang", candidates[0].name)
        assertEquals("Beijing · China", candidates[0].subtitle)
        assertEquals("Beijing · Chaoyang", candidates[0].fullLabel)
        assertEquals("Liaoning · China", candidates[1].subtitle)
    }

    @Test
    fun `grace window finishes early with best result and cancels slower provider`() = runBlocking {
        var slowCancelled = false
        val result =
            withTimeout(1_000L) {
                firstNonNullResult(
                    listOf(220, null),
                    timeoutMillis = 5_000L,
                    graceAfterFirstMillis = 60L,
                    isPreferred = { it <= 100 },
                    isBetter = { candidate, previous -> candidate < previous },
                ) { value ->
                    if (value == null) {
                        try {
                            awaitCancellation()
                        } finally {
                            slowCancelled = true
                        }
                    } else {
                        value
                    }
                }
            }
        assertEquals(220, result)
        assertTrue(slowCancelled)
    }

    @Test
    fun `grace window adopts preferred result arriving before deadline`() = runBlocking {
        val result =
            withTimeout(1_000L) {
                firstNonNullResult(
                    listOf(220, 35),
                    timeoutMillis = 5_000L,
                    graceAfterFirstMillis = 300L,
                    isPreferred = { it <= 100 },
                    isBetter = { candidate, previous -> candidate < previous },
                ) { value ->
                    if (value == 35) delay(30L)
                    value
                }
            }
        assertEquals(35, result)
    }

    @Test
    fun `short label preserves Chinese municipality when locality is absent`() {
        assertEquals(
            "北京市 · 海淀区",
            formatReverseGeocodedShortLabel(
                adminArea = "北京市",
                locality = null,
                subAdminArea = null,
                subLocality = "海淀区",
                thoroughfare = null,
                countryName = "中国",
                fullLabel = "中国 · 北京市 · 海淀区",
            ),
        )
        assertEquals(
            "Beijing · Haidian",
            formatReverseGeocodedShortLabel(
                adminArea = "Beijing",
                locality = "",
                subAdminArea = null,
                subLocality = "Haidian",
                thoroughfare = null,
                countryName = "China",
                fullLabel = "China · Beijing · Haidian",
            ),
        )
        assertEquals(
            "杭州市 · 西湖区",
            formatReverseGeocodedShortLabel(
                adminArea = "浙江省",
                locality = "杭州市",
                subAdminArea = null,
                subLocality = "西湖区",
                thoroughfare = null,
                countryName = "中国",
                fullLabel = "中国 · 浙江省 · 杭州市 · 西湖区",
            ),
        )
    }

    @Test
    fun `fallback city search query strips Chinese administrative suffixes safely`() {
        assertEquals("杭州", fallbackCitySearchQuery("杭州市"))
        assertEquals("北京", fallbackCitySearchQuery("北京市"))
        assertEquals("浦东", fallbackCitySearchQuery("浦东新区"))
        assertEquals("香港", fallbackCitySearchQuery("香港特别行政区"))
        assertNull(fallbackCitySearchQuery("沙市"))
        assertNull(fallbackCitySearchQuery("杭州"))
        assertNull(fallbackCitySearchQuery("Hangzhou"))
    }

    @Test
    fun `in-memory weather cache returns fresh entries expires stale ones and bounds size`() {
        assertEquals("30.29,120.16", formatWeatherCacheKey(30.2936, 120.1614))
        assertEquals("0.00,0.00", formatWeatherCacheKey(-0.001, -0.001))

        var now = 1_000L
        val cache = InMemoryWeatherCache<String>(ttlMillis = 100L, maxEntries = 2) { now }
        cache.put("a", "clear")
        cache.put("b", "cloudy")
        assertEquals("clear", cache.get("a"))

        // Access to "a" makes "b" the eldest entry.
        cache.put("c", "rain")
        assertNull(cache.get("b"))
        assertEquals("clear", cache.get("a"))
        assertEquals("rain", cache.get("c"))

        now += 100L
        assertNull(cache.get("a"))
        assertNull(cache.get("c"))
    }

    @Test
    fun `bundled offline place index resolves reverse geocoding and rejects open ocean`() {
        val assetFile = File("src/main/assets/outdoor_places.tsv")
        assertTrue("Expected bundled offline places asset", assetFile.isFile)
        val places = assetFile.bufferedReader(StandardCharsets.UTF_8).use(OfflinePlaceIndex::parse)
        assertTrue(places.size > 4_000)
        val index = OfflinePlaceIndex(places)

        val hangzhouZh = index.nearest(30.259, 120.130, Locale.SIMPLIFIED_CHINESE)!!
        assertEquals("杭州 · 西湖区", hangzhouZh.label)
        assertTrue(hangzhouZh.fullLabel.contains("杭州"))

        val hangzhouEn = index.nearest(30.259, 120.130, Locale.ENGLISH)!!
        assertTrue(hangzhouEn.label.contains("Hangzhou"))
        assertTrue(hangzhouEn.label.contains("Xihu"))

        val tokyoZh = index.nearest(35.659, 139.701, Locale.SIMPLIFIED_CHINESE)!!
        assertEquals("东京", tokyoZh.label)

        val tokyoEn = index.nearest(35.659, 139.701, Locale.ENGLISH)!!
        assertEquals("Tokyo", tokyoEn.label)

        assertNull(index.nearest(0.0, -160.0, Locale.SIMPLIFIED_CHINESE))
    }

    @Test
    fun `bundled offline place index supports Chinese suffixes pinyin initials and English queries`() {
        val assetFile = File("src/main/assets/outdoor_places.tsv")
        val index =
            OfflinePlaceIndex(
                assetFile.bufferedReader(StandardCharsets.UTF_8).use(OfflinePlaceIndex::parse)
            )

        val hangzhouSuffixed = index.search("杭州市", Locale.SIMPLIFIED_CHINESE)
        assertTrue(hangzhouSuffixed.isNotEmpty())
        assertEquals("杭州", hangzhouSuffixed.first().name)

        val hangzhouInitials = index.search("hz", Locale.SIMPLIFIED_CHINESE)
        assertTrue(hangzhouInitials.any { it.name == "杭州" })

        val chongqingPinyin = index.search("chongqing", Locale.SIMPLIFIED_CHINESE)
        assertTrue(chongqingPinyin.isNotEmpty())
        assertEquals("重庆", chongqingPinyin.first().name)

        val beijingChaoyang = index.search("北京 朝阳", Locale.SIMPLIFIED_CHINESE)
        assertTrue(beijingChaoyang.any { it.name == "北京 · 朝阳区" })

        val hangzhouEn = index.search("Hangzhou", Locale.ENGLISH)
        assertTrue(hangzhouEn.isNotEmpty())
        assertEquals("Hangzhou", hangzhouEn.first().name)

        // Unbundled English towns must not be hijacked by mid-word substring matches (e.g. New
        // York).
        assertTrue(index.search("York", Locale.ENGLISH).isEmpty())
    }
}

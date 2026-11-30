package com.xike.app.outdoor

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Address
import android.location.Geocoder
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import com.xike.app.AppLocale
import com.xike.app.BuildConfig
import com.xike.app.data.model.LocationSource
import com.xike.app.data.model.MAX_PLACE_NAME_LENGTH
import com.xike.app.data.model.OutdoorSnapshot
import com.xike.app.localizedText
import java.io.IOException
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.Locale
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.roundToLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONObject

internal suspend fun <Candidate, Value : Any> firstNonNullResult(
    candidates: List<Candidate>,
    timeoutMillis: Long? = null,
    graceAfterFirstMillis: Long? = null,
    isPreferred: (Value) -> Boolean = { true },
    isBetter: (Value, Value) -> Boolean = { _, _ -> false },
    request: suspend (Candidate) -> Value?,
): Value? {
    if (candidates.isEmpty()) return null
    return supervisorScope {
        val scope = this
        val result = CompletableDeferred<Unit>()
        val best = AtomicReference<Value?>(null)
        val remaining = AtomicInteger(candidates.size)
        val graceStarted = AtomicBoolean(false)
        candidates.forEach { candidate ->
            launch {
                try {
                    val resolved =
                        try {
                            request(candidate)
                        } catch (error: CancellationException) {
                            throw error
                        } catch (_: Exception) {
                            null
                        }
                    if (resolved != null) {
                        best.updateAndGet { previous ->
                            if (previous == null || isBetter(resolved, previous)) resolved
                            else previous
                        }
                        if (isPreferred(resolved)) {
                            result.complete(Unit)
                        } else if (
                            graceAfterFirstMillis != null &&
                                graceAfterFirstMillis > 0L &&
                                graceStarted.compareAndSet(false, true)
                        ) {
                            scope.launch {
                                delay(graceAfterFirstMillis)
                                result.complete(Unit)
                            }
                        }
                    }
                } finally {
                    if (remaining.decrementAndGet() == 0) result.complete(Unit)
                }
            }
        }
        if (timeoutMillis == null) result.await()
        else withTimeoutOrNull(timeoutMillis) { result.await() }
        coroutineContext.cancelChildren()
        best.get()
    }
}

internal class OutdoorContextException(
    message: String,
    cause: Throwable? = null,
    val amapDiagnostic: AmapNetworkDiagnostic? = null,
) : IllegalStateException(message, cause)

/**
 * Coarse WGS84 coordinates kept strictly in memory for single-tap weather retry within the active
 * editor session. Never written to drafts, database, or backups.
 */
internal data class OutdoorRetryCoordinates(
    val latitude: Double,
    val longitude: Double,
)

/** In-memory geocoding candidate for city selection; coordinates are never persisted. */
data class OutdoorCityCandidate(
    val name: String,
    val subtitle: String,
    val fullLabel: String,
    val latitude: Double,
    val longitude: Double,
)

internal data class OutdoorFetchResult(
    val snapshot: OutdoorSnapshot,
    val weatherError: String? = null,
    val retryCoordinates: OutdoorRetryCoordinates? = null,
)

internal fun coarseRetryCoordinates(latitude: Double, longitude: Double): OutdoorRetryCoordinates =
    OutdoorRetryCoordinates(
        latitude = (latitude * 1_000.0).roundToLong() / 1_000.0,
        longitude = (longitude * 1_000.0).roundToLong() / 1_000.0,
    )

internal fun placeOnlySnapshot(
    placeName: String,
    fullPlaceName: String?,
    locationSource: LocationSource,
    capturedAt: Long = System.currentTimeMillis(),
): OutdoorSnapshot? =
    OutdoorSnapshot(
            placeName = placeName,
            temperatureCelsius = null,
            weatherCode = null,
            capturedAt = capturedAt,
            source = null,
            fullPlaceName = fullPlaceName,
            locationSource = locationSource,
        )
        .normalizedOrNull()

internal class OutdoorContextRepository(
    context: Context,
    private val amapSettings: AmapSettingsStore = AmapSettingsStore(context),
) {
    private val appContext = context.applicationContext
    private val locationManager =
        appContext.getSystemService(Context.LOCATION_SERVICE) as LocationManager

    suspend fun current(): OutdoorSnapshot = currentWithFallback().snapshot

    suspend fun currentWithFallback(
        onPlaceReady: suspend (OutdoorSnapshot) -> Unit = {}
    ): OutdoorFetchResult {
        val settings = withContext(Dispatchers.IO) { amapSettings.read() }
        if (settings.enabled) {
            if (!settings.canUseAmap) throw amapFailure(-5)
            val place = currentAmapPlace(settings, allowMissingAddress = true)
            val coordinates = weatherCoordinates(place.latitude, place.longitude, place.wgs84)
            val partial =
                place.labels?.let { labels ->
                    placeOnlySnapshot(
                        placeName = labels.label,
                        fullPlaceName = labels.fullLabel,
                        locationSource = LocationSource.AMAP,
                    )
                }
            if (partial != null) onPlaceReady(partial)
            return try {
                val weather =
                    fetchWeatherWithRetry(
                        coordinates.latitude,
                        coordinates.longitude,
                        place.labels?.label ?: localizedText("当前位置"),
                        place.labels?.fullLabel,
                        LocationSource.AMAP,
                    )
                OutdoorFetchResult(weather)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (partial != null) {
                    OutdoorFetchResult(
                        snapshot = partial,
                        weatherError = error.message ?: localizedText("天气暂未获取到"),
                        retryCoordinates =
                            coarseRetryCoordinates(coordinates.latitude, coordinates.longitude),
                    )
                } else {
                    throw amapFailure(-4)
                }
            }
        }
        val location = currentLocation()
        return coroutineScope {
            val geocodeDeferred = async { reverseGeocode(location) }
            val weatherDeferred = async {
                runCatching { fetchRawWeatherWithRetry(location.latitude, location.longitude) }
            }
            val place = geocodeDeferred.await()
            val partial = place?.let {
                placeOnlySnapshot(
                    placeName = it.label,
                    fullPlaceName = it.fullLabel,
                    locationSource = LocationSource.SYSTEM,
                )
            }
            if (partial != null) onPlaceReady(partial)
            val weatherResult = weatherDeferred.await()
            weatherResult.fold(
                onSuccess = { weather ->
                    val snapshot =
                        OutdoorSnapshot(
                                placeName = place?.label ?: localizedText("当前位置"),
                                fullPlaceName = place?.fullLabel,
                                locationSource = LocationSource.SYSTEM,
                                temperatureCelsius = weather.temperatureCelsius,
                                weatherCode = weather.weatherCode,
                                capturedAt = System.currentTimeMillis(),
                            )
                            .normalizedOrNull()
                            ?: throw OutdoorContextException(localizedText("天气服务返回了无法识别的数据。"))
                    OutdoorFetchResult(snapshot)
                },
                onFailure = { error ->
                    if (error is CancellationException) throw error
                    if (partial != null) {
                        OutdoorFetchResult(
                            snapshot = partial,
                            weatherError = error.message ?: localizedText("天气暂未获取到"),
                            retryCoordinates =
                                coarseRetryCoordinates(location.latitude, location.longitude),
                        )
                    } else {
                        throw error
                    }
                },
            )
        }
    }

    internal suspend fun weatherAt(
        latitude: Double,
        longitude: Double,
        wgs84: Boolean,
        labels: PlaceLabels,
    ): OutdoorSnapshot {
        val coordinates = weatherCoordinates(latitude, longitude, wgs84)
        return fetchWeatherWithRetry(
            coordinates.latitude,
            coordinates.longitude,
            labels.label,
            labels.fullLabel,
            LocationSource.AMAP,
        )
    }

    suspend fun retryWeather(
        snapshot: OutdoorSnapshot,
        coordinates: OutdoorRetryCoordinates,
    ): OutdoorFetchResult =
        try {
            val updated =
                fetchWeatherWithRetry(
                    latitude = coordinates.latitude,
                    longitude = coordinates.longitude,
                    placeName = snapshot.placeName,
                    fullPlaceName = snapshot.fullPlaceName,
                    locationSource = snapshot.locationSource ?: LocationSource.SYSTEM,
                )
            OutdoorFetchResult(updated)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            OutdoorFetchResult(
                snapshot = snapshot,
                weatherError = error.message ?: localizedText("天气暂未获取到"),
                retryCoordinates = coordinates,
            )
        }

    private suspend fun currentAmapPlace(
        settings: AmapSettings,
        allowMissingAddress: Boolean = false,
    ): AmapPlace =
        AmapLocator(appContext).current(settings, allowMissingAddress) { location ->
            reverseGeocode(location)?.let { PlaceLabels(it.label, it.fullLabel) }
        }

    internal suspend fun testAmapLocation(settings: AmapSettings): String {
        val place = currentAmapPlace(settings, allowMissingAddress = false)
        val labels = place.labels ?: throw amapFailure(-4)
        return labels.fullLabel +
            if (place.systemAddressCompleted) {
                com.xike.app.tr("（系统地址服务补全）", " (completed by system address service)")
            } else ""
    }

    suspend fun city(query: String): OutdoorSnapshot = cityWithFallback(query).snapshot

    suspend fun searchCities(query: String): List<OutdoorCityCandidate> {
        val normalizedQuery = query.trim()
        require(normalizedQuery.isNotBlank()) { localizedText("请输入城市名称。") }
        return withContext(Dispatchers.IO) { fetchCityCandidates(normalizedQuery) }
    }

    suspend fun cityCandidateWithFallback(
        candidate: OutdoorCityCandidate,
        preservePlace: OutdoorSnapshot? = null,
        onPlaceReady: suspend (OutdoorSnapshot) -> Unit = {},
    ): OutdoorFetchResult {
        val targetPlaceName = preservePlace?.placeName ?: candidate.name
        val targetFullPlaceName =
            if (preservePlace != null) preservePlace.fullPlaceName else candidate.fullLabel
        val targetSource = preservePlace?.locationSource ?: LocationSource.MANUAL
        val partial =
            preservePlace
                ?: placeOnlySnapshot(
                    placeName = targetPlaceName,
                    fullPlaceName = targetFullPlaceName,
                    locationSource = targetSource,
                )
        if (partial != null && preservePlace == null) onPlaceReady(partial)
        return try {
            val weather =
                fetchWeatherWithRetry(
                    candidate.latitude,
                    candidate.longitude,
                    targetPlaceName,
                    targetFullPlaceName,
                    targetSource,
                )
            OutdoorFetchResult(weather)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (partial != null) {
                OutdoorFetchResult(
                    snapshot = partial,
                    weatherError = error.message ?: localizedText("天气暂未获取到"),
                    retryCoordinates =
                        coarseRetryCoordinates(candidate.latitude, candidate.longitude),
                )
            } else {
                throw error
            }
        }
    }

    suspend fun cityWithFallback(
        query: String,
        preservePlace: OutdoorSnapshot? = null,
        onPlaceReady: suspend (OutdoorSnapshot) -> Unit = {},
    ): OutdoorFetchResult {
        val normalizedQuery = query.trim()
        require(normalizedQuery.isNotBlank()) { localizedText("请输入城市名称。") }
        val city = withContext(Dispatchers.IO) { searchCity(normalizedQuery) }
        val targetPlaceName = preservePlace?.placeName ?: city.name
        val targetFullPlaceName =
            if (preservePlace != null) preservePlace.fullPlaceName else city.fullLabel
        val targetSource = preservePlace?.locationSource ?: LocationSource.MANUAL
        val partial =
            preservePlace
                ?: placeOnlySnapshot(
                    placeName = targetPlaceName,
                    fullPlaceName = targetFullPlaceName,
                    locationSource = targetSource,
                )
        if (partial != null && preservePlace == null) onPlaceReady(partial)
        return try {
            val weather =
                fetchWeatherWithRetry(
                    city.latitude,
                    city.longitude,
                    targetPlaceName,
                    targetFullPlaceName,
                    targetSource,
                )
            OutdoorFetchResult(weather)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            if (partial != null) {
                OutdoorFetchResult(
                    snapshot = partial,
                    weatherError = error.message ?: localizedText("天气暂未获取到"),
                    retryCoordinates = coarseRetryCoordinates(city.latitude, city.longitude),
                )
            } else {
                throw error
            }
        }
    }

    fun manualPlace(
        placeName: String,
        capturedAt: Long = System.currentTimeMillis(),
    ): OutdoorSnapshot {
        val normalized = placeName.trim()
        require(normalized.isNotBlank()) { localizedText("请输入地点名称。") }
        return placeOnlySnapshot(
            placeName = normalized,
            fullPlaceName = null,
            locationSource = LocationSource.MANUAL,
            capturedAt = capturedAt,
        ) ?: throw OutdoorContextException(localizedText("请输入地点名称。"))
    }

    private suspend fun currentLocation(): Location {
        if (
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            throw OutdoorContextException(localizedText("需要粗略位置权限才能获取当前位置。"))
        }
        if (!LocationManagerCompat.isLocationEnabled(locationManager)) {
            throw OutdoorContextException(localizedText("系统定位尚未开启，也可以手动选择城市。"))
        }

        val candidateProviders = buildList {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                add(LocationManager.FUSED_PROVIDER)
            }
            add(LocationManager.NETWORK_PROVIDER)
            add(LocationManager.GPS_PROVIDER)
        }
        val providers = candidateProviders.filter { provider ->
            LocationManagerCompat.hasProvider(locationManager, provider) &&
                runCatching { locationManager.isProviderEnabled(provider) }.getOrDefault(false)
        }
        if (providers.isEmpty()) {
            throw OutdoorContextException(localizedText("暂时找不到可用的定位服务，也可以手动选择城市。"))
        }

        val precise =
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_FINE_LOCATION,
            ) == PackageManager.PERMISSION_GRANTED
        val location =
            firstNonNullResult(
                providers,
                timeoutMillis = LOCATION_TIMEOUT_MILLIS,
                graceAfterFirstMillis = LOCATION_CONVERGENCE_GRACE_MILLIS,
                isPreferred = { !precise || it.accuracy <= PREFERRED_ACCURACY_METERS },
                isBetter = { candidate, previous -> candidate.accuracy < previous.accuracy },
            ) { provider ->
                requestCurrentLocation(provider)?.takeIf { candidate ->
                    isUsableLocation(candidate, MAX_LOCATION_AGE_NANOS)
                }
            } ?: lastKnownFallbackLocation(providers)
        if (location != null) return location
        throw OutdoorContextException(localizedText("暂时无法取得当前位置，请稍后重试或手动选择城市。"))
    }

    private fun isUsableLocation(candidate: Location, maxAgeNanos: Long): Boolean {
        val ageNanos = SystemClock.elapsedRealtimeNanos() - candidate.elapsedRealtimeNanos
        return ageNanos in 0..maxAgeNanos &&
            candidate.hasAccuracy() &&
            candidate.accuracy.isFinite() &&
            candidate.accuracy >= 0 &&
            candidate.latitude.isFinite() &&
            candidate.latitude in -90.0..90.0 &&
            candidate.longitude.isFinite() &&
            candidate.longitude in -180.0..180.0
    }

    private fun lastKnownFallbackLocation(providers: List<String>): Location? {
        if (
            ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.ACCESS_COARSE_LOCATION,
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            return null
        }
        return providers
            .mapNotNull { provider ->
                runCatching { locationManager.getLastKnownLocation(provider) }.getOrNull()
            }
            .filter { candidate -> isUsableLocation(candidate, FALLBACK_LAST_KNOWN_AGE_NANOS) }
            .minByOrNull { it.accuracy }
    }

    private suspend fun requestCurrentLocation(provider: String): Location? =
        suspendCancellableCoroutine { continuation ->
            if (
                ContextCompat.checkSelfPermission(
                    appContext,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                ) != PackageManager.PERMISSION_GRANTED
            ) {
                continuation.resume(null)
                return@suspendCancellableCoroutine
            }
            val cancellationSignal = CancellationSignal()
            continuation.invokeOnCancellation { cancellationSignal.cancel() }
            runCatching {
                LocationManagerCompat.getCurrentLocation(
                    locationManager,
                    provider,
                    cancellationSignal,
                    ContextCompat.getMainExecutor(appContext),
                ) { location ->
                    if (continuation.isActive) continuation.resume(location)
                }
            }
                .onFailure { error ->
                    if (continuation.isActive) continuation.resume(null)
                }
        }

    private suspend fun reverseGeocode(location: Location): PlaceLabel? {
        val locale = AppLocale.locale
        if (Geocoder.isPresent()) {
            val address =
                withTimeoutOrNull(NETWORK_TIMEOUT_MILLIS.toLong()) {
                    geocodeAddress(location, locale)
                }
            if (address != null) {
                val includeStreet = canIncludeStreet(location)
                val fullLabel = address.asPlaceLabel(includeStreet)
                if (fullLabel != null) {
                    val label =
                        formatReverseGeocodedShortLabel(
                            adminArea = address.adminArea,
                            locality = address.locality,
                            subAdminArea = address.subAdminArea,
                            subLocality = address.subLocality,
                            thoroughfare = address.thoroughfare.takeIf { includeStreet },
                            countryName = address.countryName,
                            fullLabel = fullLabel,
                        )
                    return withContext(Dispatchers.Default) {
                        PlaceLabel(
                            localizePlaceName(label, locale),
                            localizePlaceName(fullLabel, locale),
                        )
                    }
                }
            }
        }
        val offline =
            withContext(Dispatchers.IO) {
                OfflinePlaceIndex.load(appContext)
                    .nearest(location.latitude, location.longitude, locale)
            } ?: return null
        return PlaceLabel(offline.label, offline.fullLabel)
    }

    private fun canIncludeStreet(location: Location): Boolean =
        ContextCompat.checkSelfPermission(
            appContext,
            Manifest.permission.ACCESS_FINE_LOCATION,
        ) == PackageManager.PERMISSION_GRANTED && location.accuracy <= PREFERRED_ACCURACY_METERS

    private suspend fun geocodeAddress(location: Location, locale: Locale): Address? {
        val geocoder = runCatching { Geocoder(appContext, locale) }.getOrNull() ?: return null
        val address =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                suspendCancellableCoroutine { continuation ->
                    runCatching {
                        geocoder.getFromLocation(
                            location.latitude,
                            location.longitude,
                            1,
                            object : Geocoder.GeocodeListener {
                                override fun onGeocode(addresses: List<Address>) {
                                    if (continuation.isActive)
                                        continuation.resume(addresses.firstOrNull())
                                }

                                override fun onError(errorMessage: String?) {
                                    if (continuation.isActive) continuation.resume(null)
                                }
                            },
                        )
                    }
                        .onFailure {
                            if (continuation.isActive) continuation.resume(null)
                        }
                }
            } else {
                // A blocking Binder call may ignore interruption. Do not make the caller
                // wait for that worker after timeout, or queue more calls behind it.
                suspendCancellableCoroutine { continuation ->
                    runCatching {
                        legacyGeocoderExecutor.submit {
                            @Suppress("DEPRECATION")
                            val result = runCatching {
                                geocoder
                                    .getFromLocation(location.latitude, location.longitude, 1)
                                    ?.firstOrNull()
                            }
                                .getOrNull()
                            if (continuation.isActive) continuation.resume(result)
                        }
                    }
                        .onSuccess { task ->
                            continuation.invokeOnCancellation { task.cancel(true) }
                        }
                        .onFailure {
                            if (continuation.isActive) continuation.resume(null)
                        }
                }
            }
        return address
    }

    private suspend fun fetchWeatherWithRetry(
        latitude: Double,
        longitude: Double,
        placeName: String,
        fullPlaceName: String? = null,
        locationSource: LocationSource,
    ): OutdoorSnapshot {
        val weather = fetchRawWeatherWithRetry(latitude, longitude)
        return OutdoorSnapshot(
                placeName = placeName,
                fullPlaceName = fullPlaceName,
                locationSource = locationSource,
                temperatureCelsius = weather.temperatureCelsius,
                weatherCode = weather.weatherCode,
                capturedAt = System.currentTimeMillis(),
            )
            .normalizedOrNull() ?: throw OutdoorContextException(localizedText("天气服务返回了无法识别的数据。"))
    }

    private suspend fun fetchRawWeatherWithRetry(
        latitude: Double,
        longitude: Double,
    ): RawWeather {
        val cacheKey = formatWeatherCacheKey(latitude, longitude)
        weatherCache.get(cacheKey)?.let {
            return it
        }
        var lastError: Exception? = null
        repeat(WEATHER_MAX_ATTEMPTS) { attempt ->
            try {
                val weather = fetchRawWeather(latitude, longitude)
                weatherCache.put(cacheKey, weather)
                return weather
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                lastError = error
                if (attempt + 1 < WEATHER_MAX_ATTEMPTS) {
                    delay(WEATHER_RETRY_DELAY_MILLIS)
                }
            }
        }
        throw lastError ?: OutdoorContextException(localizedText("无法连接天气服务，请检查网络后重试。"))
    }

    private suspend fun fetchRawWeather(
        latitude: Double,
        longitude: Double,
    ): RawWeather =
        withContext(Dispatchers.IO) {
            // Weather models do not benefit from street-level coordinates. Rounding here keeps
            // the outgoing request coarse even if a device provider supplies more precision.
            val coordinateFormat = "%.3f"
            val url = buildString {
                append("https://api.open-meteo.com/v1/forecast?latitude=")
                append(coordinateFormat.format(Locale.US, latitude))
                append("&longitude=")
                append(coordinateFormat.format(Locale.US, longitude))
                append("&current=temperature_2m,weather_code&timezone=auto&forecast_days=1")
            }
            val current =
                requestJson(url).optJSONObject("current")
                    ?: throw OutdoorContextException(localizedText("天气服务暂时没有返回当前天气。"))
            val temperature = current.optDouble("temperature_2m", Double.NaN)
            val weatherCode = current.optInt("weather_code", -1)
            if (!temperature.isFinite() || weatherCode < 0) {
                throw OutdoorContextException(localizedText("天气服务返回了无法识别的数据。"))
            }
            RawWeather(temperatureCelsius = temperature, weatherCode = weatherCode)
        }

    private suspend fun searchCity(query: String): OutdoorCityCandidate =
        fetchCityCandidates(query).firstOrNull()
            ?: throw OutdoorContextException(localizedText("没有找到这个城市，请换一种写法。"))

    private suspend fun fetchCityCandidates(query: String): List<OutdoorCityCandidate> {
        val locale = AppLocale.locale
        val local = OfflinePlaceIndex.load(appContext).search(query, locale)
        if (local.isNotEmpty()) return local
        val primary = queryCityCandidates(query, locale)
        if (primary.isNotEmpty()) return primary
        val fallback = fallbackCitySearchQuery(query) ?: return emptyList()
        return queryCityCandidates(fallback, locale)
    }

    private suspend fun queryCityCandidates(
        query: String,
        locale: Locale,
    ): List<OutdoorCityCandidate> {
        val encoded = URLEncoder.encode(query, StandardCharsets.UTF_8.toString())
        val response =
            requestJson(
                "https://geocoding-api.open-meteo.com/v1/search?name=$encoded&count=5&language=${locale.language}&format=json"
            )
        return parseOutdoorCityCandidates(response, query, locale)
    }

    private suspend fun requestJson(url: String): JSONObject =
        suspendCancellableCoroutine { continuation ->
            val request =
                Request.Builder()
                    .url(url)
                    .get()
                    .header("Accept", "application/json")
                    .header("User-Agent", "Xike/${BuildConfig.VERSION_NAME}")
                    .build()
            val call = httpClient.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(
                object : Callback {
                    override fun onFailure(call: Call, e: IOException) {
                        if (!continuation.isActive) return
                        continuation.resumeWithException(
                            OutdoorContextException(
                                localizedText("无法连接天气服务，请检查网络后重试。"),
                                e,
                            )
                        )
                    }

                    override fun onResponse(call: Call, response: Response) {
                        try {
                            val json = response.use { res ->
                                if (!res.isSuccessful) {
                                    throw OutdoorContextException(localizedText("天气服务暂时不可用，请稍后重试。"))
                                }
                                val payload = res.body?.string().orEmpty()
                                JSONObject(payload)
                            }
                            if (continuation.isActive) continuation.resume(json)
                        } catch (error: OutdoorContextException) {
                            if (continuation.isActive) continuation.resumeWithException(error)
                        } catch (error: Exception) {
                            if (continuation.isActive) {
                                continuation.resumeWithException(
                                    OutdoorContextException(
                                        localizedText("无法连接天气服务，请检查网络后重试。"),
                                        error,
                                    )
                                )
                            }
                        }
                    }
                }
            )
        }

    internal data class RawWeather(
        val temperatureCelsius: Double,
        val weatherCode: Int,
    )

    private data class PlaceLabel(val label: String, val fullLabel: String)

    private companion object {
        const val LOCATION_TIMEOUT_MILLIS = 12_000L
        const val LOCATION_CONVERGENCE_GRACE_MILLIS = 2_500L
        const val NETWORK_TIMEOUT_MILLIS = 10_000
        const val WEATHER_MAX_ATTEMPTS = 2
        const val WEATHER_RETRY_DELAY_MILLIS = 800L
        const val WEATHER_CACHE_TTL_MILLIS = 10 * 60_000L
        const val MAX_LOCATION_AGE_NANOS = 120_000_000_000L
        const val FALLBACK_LAST_KNOWN_AGE_NANOS = 300_000_000_000L
        const val PREFERRED_ACCURACY_METERS = 100f
        val weatherCache = InMemoryWeatherCache<RawWeather>(ttlMillis = WEATHER_CACHE_TTL_MILLIS)
        val httpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .cache(null)
                .connectTimeout(NETWORK_TIMEOUT_MILLIS.toLong(), TimeUnit.MILLISECONDS)
                .readTimeout(NETWORK_TIMEOUT_MILLIS.toLong(), TimeUnit.MILLISECONDS)
                .callTimeout((NETWORK_TIMEOUT_MILLIS + 2_000).toLong(), TimeUnit.MILLISECONDS)
                .retryOnConnectionFailure(true)
                .build()
        }
        val legacyGeocoderExecutor =
            ThreadPoolExecutor(
                0,
                1,
                30L,
                TimeUnit.SECONDS,
                SynchronousQueue(),
                { task -> Thread(task, "xike-geocoder").apply { isDaemon = true } },
            )
    }
}

internal fun formatWeatherCacheKey(latitude: Double, longitude: Double): String {
    val lat = ((latitude * 100.0).roundToLong() / 100.0).let { if (it == 0.0) 0.0 else it }
    val lon = ((longitude * 100.0).roundToLong() / 100.0).let { if (it == 0.0) 0.0 else it }
    return String.format(Locale.US, "%.2f,%.2f", lat, lon)
}

internal class InMemoryWeatherCache<Value : Any>(
    private val ttlMillis: Long,
    private val maxEntries: Int = 16,
    private val clockMillis: () -> Long = SystemClock::elapsedRealtime,
) {
    private data class Entry<Value>(val value: Value, val storedAtMillis: Long)

    private val lock = Any()
    private val entries = LinkedHashMap<String, Entry<Value>>(maxEntries + 1, 0.75f, true)

    fun get(key: String): Value? =
        synchronized(lock) {
            val now = clockMillis()
            val entry = entries[key] ?: return null
            val age = now - entry.storedAtMillis
            if (age < 0L || age >= ttlMillis) {
                entries.remove(key)
                return null
            }
            entry.value
        }

    fun put(key: String, value: Value) {
        synchronized(lock) {
            val now = clockMillis()
            val iterator = entries.entries.iterator()
            while (iterator.hasNext()) {
                val age = now - iterator.next().value.storedAtMillis
                if (age < 0L || age >= ttlMillis) iterator.remove()
            }
            entries[key] = Entry(value, now)
            while (entries.size > maxEntries) {
                val eldest = entries.entries.firstOrNull() ?: break
                entries.remove(eldest.key)
            }
        }
    }
}

private fun normalizeMunicipalityKey(value: String): String =
    when (val stripped = value.removeSuffix("市")) {
        "北京",
        "上海",
        "天津",
        "重庆" -> stripped
        else ->
            when (value.lowercase(Locale.US).removeSuffix(" municipality").trim()) {
                "beijing",
                "shanghai",
                "tianjin",
                "chongqing" -> value.lowercase(Locale.US).removeSuffix(" municipality").trim()
                else -> value
            }
    }

private fun isChineseMunicipality(value: String?): Boolean {
    val trimmed = value?.trim()?.takeIf(String::isNotBlank) ?: return false
    val zh = trimmed.removeSuffix("市")
    if (zh == "北京" || zh == "上海" || zh == "天津" || zh == "重庆") return true
    val en = trimmed.lowercase(Locale.US).removeSuffix(" municipality").trim()
    return en == "beijing" || en == "shanghai" || en == "tianjin" || en == "chongqing"
}

internal fun formatReverseGeocodedShortLabel(
    adminArea: String?,
    locality: String?,
    subAdminArea: String?,
    subLocality: String?,
    thoroughfare: String?,
    countryName: String?,
    fullLabel: String,
): String {
    val municipalityAdmin = adminArea?.takeIf {
        locality.isNullOrBlank() && isChineseMunicipality(it)
    }
    return listOf(municipalityAdmin, locality, subAdminArea, subLocality, thoroughfare)
        .mapNotNull { it?.trim()?.takeIf(String::isNotBlank) }
        .distinctBy(::normalizeMunicipalityKey)
        .joinToString(" · ")
        .ifBlank {
            adminArea?.trim()?.takeIf(String::isNotBlank)
                ?: countryName?.trim()?.takeIf(String::isNotBlank)
                ?: fullLabel
        }
}

private val CHINESE_ADMIN_SUFFIXES = listOf("特别行政区", "自治区", "自治州", "地区", "新区", "市", "省", "区", "县")

internal fun fallbackCitySearchQuery(query: String): String? {
    val trimmed = query.trim()
    if (trimmed.length <= 2) return null
    if (trimmed.none { Character.UnicodeScript.of(it.code) == Character.UnicodeScript.HAN }) {
        return null
    }
    for (suffix in CHINESE_ADMIN_SUFFIXES) {
        if (trimmed.endsWith(suffix)) {
            val stripped = trimmed.removeSuffix(suffix).trim()
            if (stripped.length >= 2 && stripped != trimmed) return stripped
        }
    }
    return null
}

private fun Address.asPlaceLabel(includeStreet: Boolean): String? {
    if (includeStreet) {
        val fullAddress =
            (0..maxAddressLineIndex)
                .mapNotNull { getAddressLine(it)?.trim()?.takeIf(String::isNotBlank) }
                .distinct()
                .joinToString(" · ")
        if (fullAddress.isNotBlank()) return fullAddress
    }
    val regions =
        listOf(countryName, adminArea, locality, subAdminArea, subLocality)
            .mapNotNull { it?.trim()?.takeIf(String::isNotBlank) }
            .distinctBy(::normalizeMunicipalityKey)
    val street =
        if (includeStreet) listOfNotNull(thoroughfare, subThoroughfare, premises, postalCode)
        else emptyList()
    return (regions + street)
        .mapNotNull { it.trim().takeIf(String::isNotBlank) }
        .distinct()
        .joinToString(" · ")
        .takeIf(String::isNotBlank)
}

internal fun parseOutdoorCityCandidates(
    response: JSONObject,
    fallbackQuery: String,
    locale: Locale,
): List<OutdoorCityCandidate> {
    val results = response.optJSONArray("results") ?: return emptyList()
    return buildList {
        for (index in 0 until results.length()) {
            val item = results.optJSONObject(index) ?: continue
            val latitude = item.optDouble("latitude", Double.NaN)
            val longitude = item.optDouble("longitude", Double.NaN)
            if (!latitude.isFinite() || !longitude.isFinite()) continue
            val rawName = item.optString("name").trim().ifBlank { fallbackQuery.trim() }
            if (rawName.isBlank()) continue
            val admin = item.optString("admin1").trim()
            val country = item.optString("country").trim()
            val localizedName = localizePlaceName(rawName, locale).take(MAX_PLACE_NAME_LENGTH)
            val fullParts =
                listOf(admin, rawName)
                    .filter(String::isNotBlank)
                    .distinct()
                    .joinToString(" · ")
                    .ifBlank { rawName }
            val fullLabel = localizePlaceName(fullParts, locale).take(MAX_PLACE_NAME_LENGTH)
            val subtitleParts =
                listOf(admin, country).filter(String::isNotBlank).distinct().joinToString(" · ")
            val subtitle =
                if (subtitleParts.isNotBlank()) {
                    localizePlaceName(subtitleParts, locale).take(MAX_PLACE_NAME_LENGTH)
                } else {
                    ""
                }
            add(
                OutdoorCityCandidate(
                    name = localizedName,
                    subtitle = subtitle,
                    fullLabel = fullLabel,
                    latitude = latitude,
                    longitude = longitude,
                )
            )
        }
    }
}

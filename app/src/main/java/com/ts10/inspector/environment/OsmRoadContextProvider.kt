package com.ts10.inspector.environment

import com.ts10.inspector.launcher.LauncherStore
import com.ts10.inspector.diagnostics.TelemetryLog
import kotlinx.coroutines.delay
import com.ts10.inspector.ui.uiText
import com.ts10.inspector.ui.fail
import com.ts10.inspector.ui.UiText
import com.ts10.inspector.R
import android.content.Context
import android.location.Location
import com.ts10.inspector.BuildConfig
import android.os.SystemClock
import com.ts10.inspector.vehicle.fuel.distanceMeters
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.StringReader
import java.io.InputStream
import javax.xml.parsers.SAXParserFactory
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.helpers.DefaultHandler
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.min

internal enum class RoadLineStyle {
    UNKNOWN,
    NONE,
    DASHED,
    SOLID,
    DOUBLE_SOLID,
}

internal data class OsmRoadContext(
    val wayId: Long,
    val name: String?,
    val reference: String?,
    val highway: String,
    val maxSpeedKmh: Int?,
    val lanesInTravelDirection: Int?,
    val lanesEstimated: Boolean,
    val oneway: Boolean,
    val isRoundabout: Boolean,
    val centerLineStyle: RoadLineStyle,
    val laneLineStyles: List<RoadLineStyle>,
    val distanceMeters: Double,
    val headingDifferenceDegrees: Double?,
    val curvature: Float,
    val tags: Map<String, String>,
    /**
     * Curvatura de la vía en la posición del coche (rad/m, positiva a la izquierda), medida a lo
     * largo de la geometría en sentido de marcha; null si el tramo es demasiado corto.
     */
    val curvatureAtCarPerMeter: Float? = null,
    /** Próxima señal de OSM por delante (rotonda, STOP, semáforo...), si hay alguna cerca. */
    val upcoming: UpcomingRoadFeature? = null,
)

internal data class OsmRoadContextState(
    val road: OsmRoadContext? = null,
    val status: UiText = UiText.of(R.string.osm_waiting_gps),
    val lastError: UiText? = null,
    val cachedWays: Int = 0,
    val queryInProgress: Boolean = false,
    val lastQueryElapsedMs: Long? = null,
    val lastSuccessElapsedMs: Long? = null,
    val lastSource: String? = null,
    /** País ISO 3166-1 de la última consulta (decide si se avisa de radares). */
    val countryCode: String? = null,
)

internal data class OsmCoordinate(val latitude: Double, val longitude: Double)

internal data class OsmRoadWay(
    val id: Long,
    val tags: Map<String, String>,
    val geometry: List<OsmCoordinate>,
)

/**
 * Rate-limited OpenStreetMap road context. Public Overpass is only used to refresh a compact
 * local envelope; every GPS fix is matched against the in-memory geometry without network I/O.
 */
internal object OsmRoadContextProvider {
    private val OVERPASS_URLS = listOf(
        "https://overpass-api.de/api/interpreter",
        "https://overpass.kumi.systems/api/interpreter",
        "https://overpass.private.coffee/api/interpreter",
    )
    // Requesting full geometry for every road in 1.4 km plus every speed-tagged road in 3.5 km
    // made dense-city Overpass replies huge. The current road already carries its maxspeed tag,
    // so one compact envelope is both faster and sufficient for matching and speed limits.
    // The 550 m query repeatedly timed out on the TS10 in dense areas, leaving an empty cache and
    // therefore no speed sign or lane layout. Keep the live envelope deliberately compact.
    private const val ROAD_CONTEXT_RADIUS_METERS = 300
    /**
     * A 100 km/h se recorren 550 m entre consultas: con solo 300 m el tramo siguiente de la autovía
     * aún no estaba descargado y se mantenía el límite del anterior.
     */
    private const val MOTORWAY_CONTEXT_RADIUS_METERS = 2_000
    private const val MOTORWAY_CONTEXT_MIN_MPS = 60f / 3.6f
    private const val REFRESH_DISTANCE_METERS = 140f
    private const val MIN_QUERY_INTERVAL_MS = 20_000L
    private const val CACHE_MAX_AGE_MS = 12 * 60 * 60 * 1_000L
    private const val MAX_MATCH_DISTANCE_METERS = 65.0
    private const val TRANSIENT_MISS_HOLD_MS = 12_000L
    private const val CACHE_PREFERENCES = "osm_road_context"
    private const val KEY_JSON = "overpass_json"
    private const val CACHE_FILE = "osm_road_cache.json"
    private const val KEY_LATITUDE = "latitude"
    private const val KEY_LONGITUDE = "longitude"
    private const val KEY_SAVED_AT = "saved_at"
    private const val KEY_CACHE_SCHEMA = "schema"
    private const val KEY_COUNTRY = "country"
    // 4: la respuesta incluye los nodos con señal. 5: y el país.
    private const val CACHE_SCHEMA = 5
    private const val OSM_FALLBACK_RADIUS_METERS = 160
    private const val OSM_FALLBACK_LOOKAHEAD_S = 6f
    private const val OSM_FALLBACK_MAX_AHEAD_M = 120f
    private const val TUNNEL_RADIUS_METERS = 2_000
    private const val TUNNEL_REFRESH_METERS = 1_000f
    private const val TUNNEL_QUERY_INTERVAL_MS = 30_000L
    private const val TUNNEL_TICK_MS = 1_000L
    /** Sin posición válida durante este tiempo se empieza a avanzar por la geometría. */
    private const val TUNNEL_START_MS = 3_000L
    private const val MAX_RESPONSE_CHARS = 8 * 1024 * 1024

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val mutableState = MutableStateFlow(OsmRoadContextState())
    val state: StateFlow<OsmRoadContextState> = mutableState.asStateFlow()

    private var applicationContext: Context? = null
    private var onRoadChanged: ((OsmRoadContext?) -> Unit)? = null
    private var cachedWays: List<OsmRoadWay> = emptyList()
    private var cachedNodes: List<OsmRoadNode> = emptyList()
    private var countryCode: String? = null
    private var cacheCenter: Location? = null
    private var lastQueryElapsedMs = -MIN_QUERY_INTERVAL_MS
    private var queryJob: Job? = null
    private var lastMatchedWayId: Long? = null
    /** Copia propia: la caché nueva puede no traer ya la vía por la que se circulaba. */
    private var lastMatchedWay: OsmRoadWay? = null
    private var latestRoadLocation: Location? = null
    private var tunnelWays: List<OsmRoadWay> = emptyList()
    private var tunnelCenter: Location? = null
    private var tunnelQueryJob: Job? = null
    private var lastTunnelQueryElapsedMs = -TUNNEL_QUERY_INTERVAL_MS
    private var tunnelTrackingJob: Job? = null
    /** Vía, rumbo y metros recorridos desde la última posición válida. */
    private var anchorWay: OsmRoadWay? = null
    private var anchorBearing: Float? = null
    private var metersSinceFix = 0.0
    private var travelUpdatedElapsedMs = 0L

    /** Se avanza por la geometría de un túnel, sin GPS. */
    @Volatile var inTunnel = false
        private set
    private var lastMatchElapsedMs = 0L
    private var nextOverpassUrlIndex = 0
    private var cacheRestoreStarted = false
    private val stabilizer = OsmRoadStabilizer()
    private val heldBearing = HeldBearing()

    private data class RoadEnvelope(
        val ways: List<OsmRoadWay>,
        val nodes: List<OsmRoadNode>,
        val countryCode: String?,
        val cacheJson: String,
        val source: String,
        val overpassError: UiText? = null,
    )


    fun start(context: Context, onRoadChanged: (OsmRoadContext?) -> Unit) {
        applicationContext = context.applicationContext
        this.onRoadChanged = onRoadChanged
        if (cacheRestoreStarted) return
        cacheRestoreStarted = true
        // La cache puede ocupar varios MB: leerla y parsearla fuera del hilo principal.
        scope.launch { restoreCache(context.applicationContext) }
    }

    @Synchronized
    fun onLocation(location: Location) {
        val now = SystemClock.elapsedRealtime()
        if (!isUsableRoadFix(location.accuracy.takeIf { location.hasAccuracy() },
                now - location.elapsedRealtimeNanos / 1_000_000)) {
            val previous = latestRoadLocation
            if (previous == null || now - previous.elapsedRealtimeNanos / 1_000_000 > 10_000) {
                onLocationUnavailable()
            }
            return
        }
        // Network callbacks can arrive after a newer GPS fix.
        if (latestRoadLocation?.let { it.elapsedRealtimeNanos > location.elapsedRealtimeNanos } == true) return
        val snapshot = Location(location)
        latestRoadLocation = snapshot
        val match = matchAt(snapshot, now)
        val moved = cacheCenter?.distanceTo(snapshot) ?: Float.MAX_VALUE
        publishMatch(match, now)
        anchorAt(snapshot, match)
        refreshTunnels(snapshot, now)
        val needsRefresh = cachedWays.isEmpty() || moved >= REFRESH_DISTANCE_METERS || match == null
        if (needsRefresh && queryJob?.isActive != true && now - lastQueryElapsedMs >= MIN_QUERY_INTERVAL_MS) {
            lastQueryElapsedMs = now
            queryJob = scope.launch { refresh(snapshot) }
        }
    }

    private fun knownWays(): List<OsmRoadWay> =
        if (tunnelWays.isEmpty()) cachedWays else (cachedWays + tunnelWays).distinctBy { it.id }

    private fun anchorAt(location: Location, match: OsmRoadContext?) {
        if (inTunnel) TelemetryLog.event("OSM_TUNNEL", "gps back after ${metersSinceFix.toInt()} m way=${match?.wayId}")
        inTunnel = false
        anchorWay = match?.let { road -> cachedWays.firstOrNull { it.id == road.wayId } } ?: lastMatchedWay
        anchorBearing = heldBearing.resolve(null, OsmCoordinate(location.latitude, location.longitude))
        metersSinceFix = 0.0
        travelUpdatedElapsedMs = location.elapsedRealtimeNanos / 1_000_000
        if (tunnelTrackingJob?.isActive == true) return
        tunnelTrackingJob = scope.launch {
            while (followTunnelTick()) delay(TUNNEL_TICK_MS)
        }
    }

    @Synchronized
    private fun followTunnelTick(): Boolean {
        val fix = latestRoadLocation ?: return false
        val now = SystemClock.elapsedRealtime()
        if (now - fix.elapsedRealtimeNanos / 1_000_000 >= TUNNEL_START_MS) followTunnel(fix, now)
        return true
    }

    /** Sin GPS, sigue la carretera con la velocidad del coche. False si no hay un túnel que lo explique. */
    private fun followTunnel(fix: Location, now: Long): Boolean {
        val speedKmh = LauncherStore.state.value.speedKmh
        metersSinceFix += speedKmh / 3.6 * (now - travelUpdatedElapsedMs).coerceAtLeast(0L) / 1_000.0
        travelUpdatedElapsedMs = now
        val way = anchorWay ?: return false
        val bearing = anchorBearing ?: return false
        val ways = knownWays()
        val travel = travelAlongRoad(ways, way, OsmCoordinate(fix.latitude, fix.longitude), bearing, metersSinceFix)
            ?.takeIf { it.nearTunnel }
        val road = travel?.let {
            matchOsmRoad(
                ways = ways,
                latitude = it.position.latitude,
                longitude = it.position.longitude,
                bearingDegrees = it.bearing,
                previousWayId = it.way.id,
                maxDistanceMeters = MAX_MATCH_DISTANCE_METERS,
                nodes = cachedNodes,
                speedKmh = speedKmh.toFloat(),
                lastWay = it.way,
            )
        }
        if (road == null) {
            if (inTunnel) TelemetryLog.event("OSM_TUNNEL", "lost after ${metersSinceFix.toInt()} m")
            inTunnel = false
            return false
        }
        if (!inTunnel) TelemetryLog.event("OSM_TUNNEL", "no gps, following way=${road.wayId} at ${metersSinceFix.toInt()} m")
        inTunnel = true
        val previous = mutableState.value.road
        publishMatch(
            road.copy(
                // Un túnel sin límite en OSM conserva el de la vía por la que se entró.
                maxSpeedKmh = road.maxSpeedKmh ?: previous?.takeIf { it.highway == road.highway }?.maxSpeedKmh,
                upcoming = road.upcoming?.let {
                    it.copy(distanceMeters = it.distanceMeters - roadFeatureLeadMeters(it.kind), measuredAtMs = now)
                },
            ),
            now,
        )
        return true
    }

    private fun refreshTunnels(location: Location, now: Long) {
        val moved = tunnelCenter?.distanceTo(location) ?: Float.MAX_VALUE
        if (moved < TUNNEL_REFRESH_METERS || tunnelQueryJob?.isActive == true ||
            now - lastTunnelQueryElapsedMs < TUNNEL_QUERY_INTERVAL_MS
        ) {
            return
        }
        lastTunnelQueryElapsedMs = now
        val url = OVERPASS_URLS[nextOverpassUrlIndex % OVERPASS_URLS.size]
        tunnelQueryJob = scope.launch {
            val query = buildOsmTunnelQuery(location.latitude, location.longitude, TUNNEL_RADIUS_METERS)
            runCatching {
                parseOsmRoadResponse(requestWaysFrom(url, "data=" + URLEncoder.encode(query, Charsets.UTF_8.name())))
            }.onSuccess { ways ->
                synchronized(this@OsmRoadContextProvider) {
                    tunnelWays = ways
                    tunnelCenter = Location(location)
                }
            }.onFailure { error ->
                // Se pasa al siguiente espejo: el próximo intento no debe repetir el que ha fallado.
                synchronized(this@OsmRoadContextProvider) { nextOverpassUrlIndex++ }
                val reason = applicationContext?.let { error.uiText().english(it) } ?: error.javaClass.simpleName
                TelemetryLog.event("OSM_TUNNEL", "query failed host=${URL(url).host} error=$reason")
            }
        }
    }

    /** Empareja donde está el coche ahora, no donde estaba cuando el GPS midió [location]. */
    private fun matchAt(location: Location, nowElapsedMs: Long): OsmRoadContext? {
        val measured = OsmCoordinate(location.latitude, location.longitude)
        val movingBearing = location.bearing.takeIf { location.hasBearing() && location.speed >= 2f }
        val position = projectRoadPosition(
            measured, movingBearing, location.speed, nowElapsedMs - location.elapsedRealtimeNanos / 1_000_000,
        )
        val road = matchOsmRoad(
            ways = cachedWays,
            latitude = position.latitude,
            longitude = position.longitude,
            bearingDegrees = heldBearing.resolve(movingBearing, measured),
            previousWayId = lastMatchedWayId,
            maxDistanceMeters = MAX_MATCH_DISTANCE_METERS,
            nodes = cachedNodes,
            speedKmh = location.speed * 3.6f,
            lastWay = lastMatchedWay,
        ) ?: return null
        return road.copy(upcoming = road.upcoming?.let {
            it.copy(
                distanceMeters = it.distanceMeters - roadFeatureLeadMeters(it.kind),
                measuredAtMs = nowElapsedMs,
            )
        })
    }

    @Synchronized
    fun clear() {
        inTunnel = false
        heldBearing.reset()
        latestRoadLocation = null
        stabilizer.reset()
        lastMatchedWayId = null
        lastMatchElapsedMs = 0L
        publish(null, UiText.of(R.string.osm_stopped))
    }

    /** False si se está en un túnel y la carretera se mantiene. */
    @Synchronized
    fun onLocationUnavailable(): Boolean {
        val fix = latestRoadLocation
        if (fix != null && followTunnel(fix, SystemClock.elapsedRealtime())) return false
        inTunnel = false
        heldBearing.reset()
        latestRoadLocation = null
        stabilizer.reset()
        lastMatchedWayId = null
        lastMatchElapsedMs = 0L
        publish(null, UiText.of(R.string.osm_no_gps))
        return true
    }

    private fun refresh(location: Location) {
        mutableState.value = mutableState.value.copy(
            status = if (mutableState.value.road == null) UiText.of(R.string.osm_querying) else UiText.of(R.string.osm_updating_cache),
            queryInProgress = true,
            lastQueryElapsedMs = SystemClock.elapsedRealtime(),
        )
        runCatching {
            val envelope = requestWays(location)
            val ways = envelope.ways
            if (ways.isEmpty()) fail(R.string.osm_no_ways)
            synchronized(this) {
                // El respaldo de la API de OSM no trae país: se mantiene el último conocido.
                envelope.countryCode?.let { countryCode = it }
            }
            persistCache(envelope.cacheJson, location)
            synchronized(this) {
                cachedWays = mergeMotorwayAhead(ways, cachedWays, OsmCoordinate(location.latitude, location.longitude))
                cachedNodes = envelope.nodes.forCountry(countryCode)
                cacheCenter = Location(location)
                mutableState.value = mutableState.value.copy(
                    countryCode = countryCode,
                    cachedWays = ways.size,
                    queryInProgress = false,
                    lastSuccessElapsedMs = SystemClock.elapsedRealtime(),
                    lastError = envelope.overpassError,
                    lastSource = envelope.source,
                )
                val latest = latestRoadLocation ?: return@synchronized
                val now = SystemClock.elapsedRealtime()
                if (!isUsableRoadFix(latest.accuracy.takeIf { latest.hasAccuracy() },
                        now - latest.elapsedRealtimeNanos / 1_000_000)) {
                    onLocationUnavailable()
                    return@synchronized
                }
                // Overpass can take tens of seconds. Match its geometry at the current
                // position, never at the position where the request started.
                publishMatch(matchAt(latest, now), now)
            }
        }.onFailure { error ->
            mutableState.value = mutableState.value.copy(
                status = if (mutableState.value.road == null) UiText.of(R.string.osm_unavailable) else UiText.of(R.string.osm_using_cache),
                lastError = error.uiText(),
                queryInProgress = false,
            )
        }
    }

    private fun publishMatch(road: OsmRoadContext?, nowElapsedMs: Long) {
        if (road != null) {
            lastMatchElapsedMs = nowElapsedMs
            publish(stabilizer.stabilize(road, nowElapsedMs), UiText.of(R.string.osm_road_found))
            return
        }
        // A single imprecise GPS fix or a junction must not make the sign and lane data flicker.
        // Keep the last match briefly while a new envelope is fetched, then clear it if the miss
        // is sustained so stale road limits cannot remain indefinitely.
        if (mutableState.value.road != null && nowElapsedMs - lastMatchElapsedMs <= TRANSIENT_MISS_HOLD_MS) {
            mutableState.value = mutableState.value.copy(status = UiText.of(R.string.osm_keeping_road))
        } else {
            stabilizer.reset()
            publish(null, UiText.of(R.string.osm_searching))
        }
    }

    private fun publish(road: OsmRoadContext?, status: UiText) {
        if (road == null) {
            lastMatchedWayId = null
            lastMatchedWay = null
        } else if (road.wayId != lastMatchedWay?.id) {
            lastMatchedWayId = road.wayId
            lastMatchedWay = knownWays().firstOrNull { it.id == road.wayId }
        }
        val previous = mutableState.value.road
        mutableState.value = mutableState.value.copy(road = road, status = status)
        val relevantChange = previous?.wayId != road?.wayId ||
            previous?.maxSpeedKmh != road?.maxSpeedKmh ||
            previous?.lanesInTravelDirection != road?.lanesInTravelDirection ||
            previous?.isRoundabout != road?.isRoundabout ||
            previous?.upcoming?.kind != road?.upcoming?.kind
        if (relevantChange) onRoadChanged?.invoke(road)
    }

    private fun requestWays(location: Location): RoadEnvelope {
        val latitude = location.latitude
        val longitude = location.longitude
        val query = buildOsmRoadQuery(
            latitude,
            longitude,
            ROAD_CONTEXT_RADIUS_METERS,
            MOTORWAY_CONTEXT_RADIUS_METERS.takeIf { location.speed >= MOTORWAY_CONTEXT_MIN_MPS },
        )
        val body = "data=" + URLEncoder.encode(query, Charsets.UTF_8.name())
        // One rotating Overpass mirror per refresh avoids chaining three long timeouts. If it
        // fails, the official OSM map API supplies a deliberately small local envelope.
        val index = nextOverpassUrlIndex % OVERPASS_URLS.size
        nextOverpassUrlIndex = (index + 1) % OVERPASS_URLS.size
        // Un espejo saturado puede responder 200 con un aviso en XML en vez de JSON: se trata
        // como fallo de Overpass para que actúe el respaldo, no como error de toda la consulta.
        val overpass = runCatching {
            val response = requestWaysFrom(OVERPASS_URLS[index], body)
            Triple(response, parseOsmRoadResponse(response), parseOsmRoadNodes(response))
        }
        overpass.getOrNull()?.let { (response, ways, nodes) ->
            if (ways.isNotEmpty()) {
                val country = runCatching { parseOsmCountryCode(response) }.getOrNull()
                return RoadEnvelope(ways, nodes, country, response, "Overpass")
            }
        }
        val overpassError = overpass.exceptionOrNull()?.uiText() ?: UiText.of(R.string.osm_no_ways_response)
        // El recuadro es pequeño y se consulta como mucho cada 20 s: en autovía se centra por delante
        // para no salirse de él antes de la siguiente consulta.
        val ahead = aheadOnRoad(
            OsmCoordinate(latitude, longitude),
            location.bearing.takeIf { location.hasBearing() },
            (location.speed * OSM_FALLBACK_LOOKAHEAD_S).coerceAtMost(OSM_FALLBACK_MAX_AHEAD_M),
        )
        val xml = requestOsmMapApi(ahead.latitude, ahead.longitude, OSM_FALLBACK_RADIUS_METERS)
        val ways = parseOsmMapResponse(xml)
        val nodes = parseOsmMapNodes(xml)
        return RoadEnvelope(
            ways = ways,
            nodes = nodes,
            countryCode = null,
            cacheJson = serializeOsmRoadWays(ways, nodes),
            source = "OSM API fallback",
            overpassError = UiText.of(R.string.osm_overpass_fallback, overpassError),
        )
    }

    private fun requestWaysFrom(url: String, body: String): String {
        val connection = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 4_000
            readTimeout = 4_000
            doOutput = true
            setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
            setRequestProperty(
                "User-Agent",
                "AstraTS10Launcher/${BuildConfig.VERSION_NAME} (OSM road context)",
            )
        }
        return try {
            connection.outputStream.bufferedWriter(Charsets.UTF_8).use { it.write(body) }
            val code = connection.responseCode
            val stream = if (code in 200..299) connection.inputStream else connection.errorStream
            val response = stream?.readUtf8Bounded(MAX_RESPONSE_CHARS).orEmpty()
            if (code !in 200..299) fail(R.string.osm_http_error, "Overpass", code)
            response
        } finally {
            connection.disconnect()
        }
    }

    private fun requestOsmMapApi(
        latitude: Double,
        longitude: Double,
        radiusMeters: Int,
    ): String {
        val latitudeDelta = radiusMeters / 111_320.0
        val longitudeDelta = radiusMeters / (111_320.0 * cos(Math.toRadians(latitude)).coerceAtLeast(0.2))
        val bbox = listOf(
            longitude - longitudeDelta,
            latitude - latitudeDelta,
            longitude + longitudeDelta,
            latitude + latitudeDelta,
        ).joinToString(",") { formatCoordinate(it) }
        val connection = (URL("https://api.openstreetmap.org/api/0.6/map?bbox=$bbox")
            .openConnection() as HttpURLConnection).apply {
            connectTimeout = 6_000
            readTimeout = 15_000
            setRequestProperty("Accept", "application/xml")
            setRequestProperty(
                "User-Agent",
                "AstraTS10Launcher/${BuildConfig.VERSION_NAME} (OSM road context fallback)",
            )
        }
        return try {
            val code = connection.responseCode
            if (code !in 200..299) fail(R.string.osm_http_error, "OSM API", code)
            connection.inputStream.readUtf8Bounded(MAX_RESPONSE_CHARS)
        } finally {
            connection.disconnect()
        }
    }

    private fun cacheFile(context: Context) = File(context.filesDir, CACHE_FILE)

    private fun persistCache(json: String, location: Location) {
        val context = applicationContext ?: return
        // El JSON va a un archivo: en SharedPreferences cada apply() reescribe todo el XML.
        val target = cacheFile(context)
        val temporary = File(target.path + ".tmp")
        if (runCatching { temporary.writeText(json, Charsets.UTF_8) }.isFailure ||
            !temporary.renameTo(target)
        ) {
            temporary.delete()
            return
        }
        context.getSharedPreferences(CACHE_PREFERENCES, Context.MODE_PRIVATE)
            .edit()
            .remove(KEY_JSON)
            .putLong(KEY_LATITUDE, location.latitude.toRawBits())
            .putLong(KEY_LONGITUDE, location.longitude.toRawBits())
            .putLong(KEY_SAVED_AT, System.currentTimeMillis())
            .putInt(KEY_CACHE_SCHEMA, CACHE_SCHEMA)
            .putString(KEY_COUNTRY, countryCode)
            .apply()
    }

    private fun restoreCache(context: Context) {
        val preferences = context.getSharedPreferences(CACHE_PREFERENCES, Context.MODE_PRIVATE)
        // Versiones anteriores guardaban el JSON dentro de las preferencias.
        if (preferences.contains(KEY_JSON)) preferences.edit().remove(KEY_JSON).apply()
        val age = System.currentTimeMillis() - preferences.getLong(KEY_SAVED_AT, 0L)
        if (age !in 0..CACHE_MAX_AGE_MS) return
        if (preferences.getInt(KEY_CACHE_SCHEMA, 0) != CACHE_SCHEMA) return
        val json = runCatching { cacheFile(context).readText(Charsets.UTF_8) }.getOrNull() ?: return
        val ways = runCatching { parseOsmRoadResponse(json) }.getOrDefault(emptyList())
        if (ways.isEmpty()) return
        val nodes = runCatching { parseOsmRoadNodes(json) }.getOrDefault(emptyList())
        val country = preferences.getString(KEY_COUNTRY, null)
        synchronized(this) {
            // Una consulta en vivo terminada mientras se leia la cache tiene prioridad.
            if (cachedWays.isNotEmpty()) return
            cachedWays = ways
            countryCode = country
            cachedNodes = nodes.forCountry(country)
            cacheCenter = Location("osm-cache").apply {
                latitude = Double.fromBits(preferences.getLong(KEY_LATITUDE, 0L))
                longitude = Double.fromBits(preferences.getLong(KEY_LONGITUDE, 0L))
            }
            mutableState.value = OsmRoadContextState(status = UiText.of(R.string.osm_cache_ready))
                .copy(cachedWays = ways.size, lastSource = "Cache local", countryCode = country)
        }
    }
}

private fun InputStream.readUtf8Bounded(maxChars: Int): String =
    bufferedReader(Charsets.UTF_8).use { reader ->
        val result = StringBuilder(minOf(maxChars, 64 * 1024))
        val buffer = CharArray(8 * 1024)
        while (true) {
            val read = reader.read(buffer)
            if (read < 0) break
            if (result.length + read > maxChars) fail(R.string.osm_response_too_large)
            result.append(buffer, 0, read)
        }
        result.toString()
    }

internal fun buildOsmRoadQuery(
    latitude: Double,
    longitude: Double,
    roadContextRadiusMeters: Int,
    /** Radio de autovías y sus enlaces; null si no se circula a velocidad de carretera. */
    motorwayRadiusMeters: Int? = null,
): String = """
    [out:json][timeout:8][maxsize:8388608];
    (
      way(around:$roadContextRadiusMeters,${formatCoordinate(latitude)},${formatCoordinate(longitude)})
        ["highway"]["highway"!~"^(footway|path|cycleway|pedestrian|steps|bridleway|corridor|platform)$"];
      ${motorwayRadiusMeters?.let {
        "way(around:$it,${formatCoordinate(latitude)},${formatCoordinate(longitude)})[\"highway\"~\"^(motorway|trunk)(_link)?$\"];"
    }.orEmpty()}
    );
    out tags geom;
    (
      node(around:$roadContextRadiusMeters,${formatCoordinate(latitude)},${formatCoordinate(longitude)})
        ["highway"~"^(traffic_signals|stop|give_way|crossing|mini_roundabout|speed_camera)$"];
      node(around:$roadContextRadiusMeters,${formatCoordinate(latitude)},${formatCoordinate(longitude)})["railway"="level_crossing"];
      node(around:$roadContextRadiusMeters,${formatCoordinate(latitude)},${formatCoordinate(longitude)})["traffic_calming"];
    );
    out body;
    is_in(${formatCoordinate(latitude)},${formatCoordinate(longitude)})->.here;
    area.here["admin_level"="2"]["ISO3166-1"];
    out tags;
""".trimIndent()

/**
 * Añade a [fresh] las autovías ya descargadas cerca de [position]: el respaldo de OSM solo trae
 * 160 m y, sin esto, borraba el tramo siguiente que una consulta anterior sí había traído.
 */
internal fun mergeMotorwayAhead(
    fresh: List<OsmRoadWay>,
    known: List<OsmRoadWay>,
    position: OsmCoordinate,
): List<OsmRoadWay> {
    val ids = fresh.mapTo(HashSet()) { it.id }
    return fresh + known.filter { way ->
        way.id !in ids && way.tags["highway"] in THROUGH_ROAD_CLASSES &&
            way.geometry.any { approximateMeters(it, position) <= KEEP_MOTORWAY_METERS }
    }
}

private const val KEEP_MOTORWAY_METERS = 2_000.0
private val THROUGH_ROAD_CLASSES = setOf("motorway", "motorway_link", "trunk", "trunk_link")

internal fun parseOsmRoadResponse(json: String): List<OsmRoadWay> {
    val elements = JSONObject(json).optJSONArray("elements") ?: return emptyList()
    return buildList {
        for (index in 0 until elements.length()) {
            val element = elements.optJSONObject(index) ?: continue
            if (element.optString("type") != "way") continue
            val tagsJson = element.optJSONObject("tags") ?: continue
            val highway = tagsJson.optString("highway").takeIf(String::isNotBlank) ?: continue
            if (!isDrivableHighway(highway)) continue
            val tags = buildMap {
                val keys = tagsJson.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    put(key, tagsJson.optString(key))
                }
            }
            if (tags["access"] in setOf("no", "private") || tags["motor_vehicle"] in setOf("no", "private")) continue
            val geometryJson = element.optJSONArray("geometry") ?: continue
            val geometry = buildList {
                for (pointIndex in 0 until geometryJson.length()) {
                    val point = geometryJson.optJSONObject(pointIndex) ?: continue
                    add(OsmCoordinate(point.optDouble("lat"), point.optDouble("lon")))
                }
            }
            if (geometry.size >= 2) add(OsmRoadWay(element.optLong("id"), tags, geometry))
        }
    }
}

/** Parses the compact XML returned by the official OSM map API fallback. */
internal fun parseOsmMapResponse(xml: String): List<OsmRoadWay> {
    val nodes = HashMap<Long, OsmCoordinate>()
    val roads = ArrayList<OsmRoadWay>()
    var wayId: Long? = null
    var nodeRefs = ArrayList<Long>()
    var tags = LinkedHashMap<String, String>()
    val handler = object : DefaultHandler() {
        override fun startElement(uri: String?, localName: String?, qName: String, attributes: Attributes) {
            when (qName) {
                "node" -> {
                    val id = attributes.getValue("id")?.toLongOrNull()
                    val latitude = attributes.getValue("lat")?.toDoubleOrNull()
                    val longitude = attributes.getValue("lon")?.toDoubleOrNull()
                    if (id != null && latitude != null && longitude != null) {
                        nodes[id] = OsmCoordinate(latitude, longitude)
                    }
                }
                "way" -> {
                    wayId = attributes.getValue("id")?.toLongOrNull()
                    nodeRefs = ArrayList()
                    tags = LinkedHashMap()
                }
                "nd" -> if (wayId != null) {
                    attributes.getValue("ref")?.toLongOrNull()?.let(nodeRefs::add)
                }
                "tag" -> if (wayId != null) {
                    val key = attributes.getValue("k")
                    val value = attributes.getValue("v")
                    if (key != null && value != null) tags[key] = value
                }
            }
        }

        override fun endElement(uri: String?, localName: String?, qName: String) {
            if (qName == "way") {
                val id = wayId
                val highway = tags["highway"]
                val geometry = nodeRefs.mapNotNull(nodes::get)
                if (id != null && highway != null && isDrivableHighway(highway) && geometry.size >= 2 &&
                    tags["access"] !in setOf("no", "private") &&
                    tags["motor_vehicle"] !in setOf("no", "private")) {
                    roads += OsmRoadWay(id, tags.toMap(), geometry)
                }
                wayId = null
            }
        }
    }
    val factory = SAXParserFactory.newInstance().apply {
        isNamespaceAware = false
        runCatching { setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
    }
    factory.newSAXParser().xmlReader.apply { contentHandler = handler }
        .parse(InputSource(StringReader(xml)))
    return roads
}

/** Stores fallback data in the same bounded JSON shape already understood by the cache. */
internal fun serializeOsmRoadWays(ways: List<OsmRoadWay>, nodes: List<OsmRoadNode> = emptyList()): String = JSONObject()
    .put("elements", JSONArray().apply {
        nodes.forEach { node ->
            put(JSONObject()
                .put("type", "node")
                .put("id", node.id)
                .put("lat", node.coordinate.latitude)
                .put("lon", node.coordinate.longitude)
                .put("tags", JSONObject(node.tags)))
        }
        ways.forEach { way ->
            put(JSONObject()
                .put("type", "way")
                .put("id", way.id)
                .put("tags", JSONObject(way.tags))
                .put("geometry", JSONArray().apply {
                    way.geometry.forEach { coordinate ->
                        put(JSONObject().put("lat", coordinate.latitude).put("lon", coordinate.longitude))
                    }
                }))
        }
    })
    .toString()

internal fun matchOsmRoad(
    ways: List<OsmRoadWay>,
    latitude: Double,
    longitude: Double,
    bearingDegrees: Float?,
    previousWayId: Long?,
    maxDistanceMeters: Double,
    nodes: List<OsmRoadNode> = emptyList(),
    speedKmh: Float = 0f,
    /** La vía anterior, por si [ways] ya no la incluye. */
    lastWay: OsmRoadWay? = null,
): OsmRoadContext? {
    data class Candidate(
        val way: OsmRoadWay,
        val distance: Double,
        val forward: Boolean,
        val headingDifference: Double?,
        val score: Double,
        val segmentIndex: Int,
    )

    fun Candidate.directionalMaxSpeedKmh(): Int? {
        val direction = if (forward) "forward" else "backward"
        return parseMaxSpeedKmh(way.tags["maxspeed:$direction"] ?: way.tags["maxspeed"])
    }

    val previousWay = previousWayId?.let { id -> ways.firstOrNull { it.id == id } ?: lastWay?.takeIf { it.id == id } }

    /** La vía anterior, otro tramo de la misma carretera o uno que empieza donde acaba aquella. */
    fun continuityBonus(way: OsmRoadWay): Double {
        if (previousWay == null) return 0.0
        if (way.id == previousWay.id) return SAME_WAY_BONUS
        val sameRoad = samePhysicalRoad(previousWay.tags, way.tags)
        val connected = waysTouch(previousWay.geometry, way.geometry)
        return when {
            sameRoad && connected -> CONNECTED_SAME_ROAD_BONUS
            sameRoad -> SAME_ROAD_BONUS
            connected -> CONNECTED_BONUS
            else -> 0.0
        }
    }

    val candidates = ways.mapNotNull { way ->
        val highway = way.tags["highway"]
        // El 23/12, a 85 km/h por la MA-20 y sin su tramo en la caché, se tomó el 50 de una calle paralela.
        if (speedKmh >= NO_STREET_SPEED_KMH && highway in SLOW_STREET_CLASSES) return@mapNotNull null
        if (speedKmh >= NO_JUMP_SPEED_KMH && previousWay != null && previousWay.tags["highway"] in MOTORWAY_CLASSES &&
            highway !in MOTORWAY_CLASSES && !connects(previousWay, way)
        ) {
            return@mapNotNull null
        }
        val nearest = nearestSegment(way.geometry, latitude, longitude) ?: return@mapNotNull null
        if (nearest.distanceMeters > maxDistanceMeters) return@mapNotNull null
        val headingDifference = bearingDegrees?.let { angularDifference(it.toDouble(), nearest.bearingDegrees) }
        val reverseDifference = bearingDegrees?.let { angularDifference(it.toDouble(), normalizeBearing(nearest.bearingDegrees + 180.0)) }
        val forward = when {
            headingDifference == null || reverseDifference == null -> way.tags["oneway"] != "-1"
            headingDifference <= reverseDifference -> true
            else -> false
        }
        val travelDifference = if (forward) headingDifference else reverseDifference
        if (travelDifference != null && travelDifference > 50.0) return@mapNotNull null
        val oneway = effectiveOneway(way.tags)
        if (bearingDegrees != null && oneway != 0 && ((oneway > 0) != forward)) {
            return@mapNotNull null
        }
        val headingPenalty = travelDifference?.let { min(it, 90.0) * 0.22 } ?: 0.0
        val classPenalty = highwayMatchPenalty(way.tags["highway"]) +
            if (previousWay != null && isUnreachableFromMotorway(previousWay, way)) UNREACHABLE_STREET_PENALTY else 0.0
        Candidate(
            way,
            nearest.distanceMeters,
            forward,
            travelDifference,
            nearest.distanceMeters + headingPenalty + classPenalty - continuityBonus(way),
            nearest.segmentIndex,
        )
    }
    val selected = candidates.minByOrNull(Candidate::score) ?: return null
    // Parallel roads with different limits cannot be distinguished from this fix.
    // Keep the road geometry but suppress the sign instead of guessing a limit.
    val selectedSpeed = selected.directionalMaxSpeedKmh()
    // OSM commonly splits one physical road into adjacent ways at junctions. A short selected
    // segment may omit maxspeed even though another nearby segment with the same ref/name has it.
    val inheritedSpeed = selectedSpeed ?: candidates
        .filter { other ->
            other.way.id != selected.way.id &&
                samePhysicalRoad(selected.way.tags, other.way.tags)
        }
        .mapNotNull(Candidate::directionalMaxSpeedKmh)
        .distinct()
        .singleOrNull()
    val effectiveSpeed = selectedSpeed ?: inheritedSpeed
    // Siguiendo la misma carretera no se duda: un ramal o una vía paralela cercana con otro límite
    // apagaba la señal en cada enlace aunque el coche no hubiera salido de la vía.
    val continuing = previousWay != null &&
        (selected.way.id == previousWay.id || samePhysicalRoad(previousWay.tags, selected.way.tags))
    val ambiguous = !continuing && effectiveSpeed != null && candidates.any { other ->
        val otherSpeed = other.directionalMaxSpeedKmh()
        other.way.id != selected.way.id && abs(other.score - selected.score) < 8.0 &&
            otherSpeed != null && !samePhysicalRoad(selected.way.tags, other.way.tags) &&
            otherSpeed != effectiveSpeed
    }
    return selected.way.toRoadContext(
        forward = selected.forward,
        distanceMeters = selected.distance,
        headingDifferenceDegrees = selected.headingDifference,
        segmentIndex = selected.segmentIndex,
        latitude = latitude,
        longitude = longitude,
    ).let {
        val actualForward = selected.forward && effectiveOneway(selected.way.tags) >= 0
        val upcoming = findUpcomingRoadFeature(
            ways, nodes, selected.way, selected.segmentIndex, actualForward, latitude, longitude,
        )?.takeIf { feature -> feature.distanceMeters <= roadFeatureNoticeMeters(feature.kind) }
        it.copy(upcoming = upcoming)
    }.let {
        when {
            ambiguous -> it.copy(maxSpeedKmh = null)
            it.maxSpeedKmh == null && inheritedSpeed != null -> it.copy(maxSpeedKmh = inheritedSpeed)
            else -> it
        }
    }
}

internal fun samePhysicalRoad(first: Map<String, String>, second: Map<String, String>): Boolean {
    val firstRef = first["ref"]?.trim()?.takeIf(String::isNotEmpty)
    val secondRef = second["ref"]?.trim()?.takeIf(String::isNotEmpty)
    if (firstRef != null && secondRef != null) return firstRef.equals(secondRef, ignoreCase = true)
    val firstName = first["name"]?.trim()?.takeIf(String::isNotEmpty)
    val secondName = second["name"]?.trim()?.takeIf(String::isNotEmpty)
    return firstName != null && secondName != null &&
        firstName.equals(secondName, ignoreCase = true) && first["highway"] == second["highway"]
}

private const val SAME_WAY_BONUS = 14.0
private const val CONNECTED_SAME_ROAD_BONUS = 12.0
private const val SAME_ROAD_BONUS = 8.0
private const val CONNECTED_BONUS = 5.0
private const val TOUCH_METERS = 6.0

/** De una autovía o su enlace no se pasa a una calle que no toca: es una calle paralela o un cruce a otro nivel. */
private fun isUnreachableFromMotorway(previous: OsmRoadWay, next: OsmRoadWay): Boolean =
    previous.tags["highway"] in MOTORWAY_CLASSES && next.tags["highway"] in STREET_CLASSES &&
        !connects(previous, next)

private fun connects(first: OsmRoadWay, second: OsmRoadWay): Boolean =
    endTouchesWay(first.geometry, second.geometry) || endTouchesWay(second.geometry, first.geometry)

private fun endTouchesWay(ends: List<OsmCoordinate>, way: List<OsmCoordinate>): Boolean =
    ends.isNotEmpty() && listOf(ends.first(), ends.last()).any { end ->
        way.any { approximateMeters(end, it) <= TOUCH_METERS }
    }

private const val UNREACHABLE_STREET_PENALTY = 25.0
/** A esta velocidad no se circula por una calle residencial. */
private const val NO_STREET_SPEED_KMH = 70f
/** A esta velocidad no se pasa de una autovía a otra vía que no la toca. */
private const val NO_JUMP_SPEED_KMH = 60f
private val SLOW_STREET_CLASSES = setOf("residential", "living_street", "service", "track")
private val MOTORWAY_CLASSES = setOf("motorway", "motorway_link")
private val STREET_CLASSES = setOf("residential", "living_street", "unclassified", "service", "track")

/** True si algún extremo de una vía está a menos de [TOUCH_METERS] de un extremo de la otra. */
private fun waysTouch(first: List<OsmCoordinate>, second: List<OsmCoordinate>): Boolean {
    if (first.isEmpty() || second.isEmpty()) return false
    val ends = listOf(first.first(), first.last())
    val others = listOf(second.first(), second.last())
    return ends.any { a -> others.any { b -> approximateMeters(a, b) <= TOUCH_METERS } }
}

internal fun approximateMeters(a: OsmCoordinate, b: OsmCoordinate): Double {
    val latitudeScale = 111_320.0
    val longitudeScale = latitudeScale * cos(Math.toRadians((a.latitude + b.latitude) / 2.0))
    return hypot((a.longitude - b.longitude) * longitudeScale, (a.latitude - b.latitude) * latitudeScale)
}

/**
 * Suaviza lo que se muestra de OSM. En la TS10 la señal y los carriles parpadeaban porque:
 * - en enlaces y vías paralelas el emparejamiento saltaba unos segundos a un ramal;
 * - un tramo nuevo de la misma carretera llegaba sin `maxspeed` o con los carriles estimados.
 * Un cambio a otra carretera solo se acepta si se mantiene [SWITCH_CONFIRM_MS]; el límite se
 * conserva [SPEED_HOLD_MS] mientras se sigue la misma vía (o una rotonda) sin límite propio, y los
 * carriles reales del tramo anterior se mantienen si el nuevo solo los estima.
 */
internal class OsmRoadStabilizer {
    private var shown: OsmRoadContext? = null
    private var speedKmh: Int? = null
    private var speedAtMs = 0L
    private var pendingWayId: Long? = null
    private var pendingSinceMs = 0L

    fun reset() {
        shown = null
        speedKmh = null
        pendingWayId = null
    }

    fun stabilize(raw: OsmRoadContext, nowMs: Long): OsmRoadContext {
        val previous = shown
        if (previous != null && raw.wayId != previous.wayId && !sameCarriageway(previous, raw)) {
            if (pendingWayId != raw.wayId) {
                pendingWayId = raw.wayId
                pendingSinceMs = nowMs
            }
            if (nowMs - pendingSinceMs < SWITCH_CONFIRM_MS) return previous
        }
        pendingWayId = null
        val keepLanes = previous != null && raw.wayId != previous.wayId && raw.lanesEstimated &&
            !previous.lanesEstimated && samePhysicalRoad(previous.tags, raw.tags)
        val speed = when {
            raw.maxSpeedKmh != null -> raw.maxSpeedKmh.also {
                speedKmh = it
                speedAtMs = nowMs
            }
            previous != null && nowMs - speedAtMs <= SPEED_HOLD_MS && holdsSpeed(previous, raw) -> speedKmh
            // Se olvida del todo: si no, la segunda lectura del mismo ramal sin límite recuperaba
            // el de la vía anterior (120 de la MA-20 en un enlace de salida, 19/12).
            else -> null.also { speedKmh = null }
        }
        val result = raw.copy(
            maxSpeedKmh = speed,
            lanesInTravelDirection = if (keepLanes) previous!!.lanesInTravelDirection else raw.lanesInTravelDirection,
            lanesEstimated = if (keepLanes) false else raw.lanesEstimated,
            laneLineStyles = if (keepLanes) previous!!.laneLineStyles else raw.laneLineStyles,
        )
        shown = result
        return result
    }

    private fun sameCarriageway(previous: OsmRoadContext, next: OsmRoadContext): Boolean =
        samePhysicalRoad(previous.tags, next.tags) || next.isRoundabout || previous.isRoundabout ||
            (previous.highway == next.highway && !next.highway.endsWith("_link"))

    private fun holdsSpeed(previous: OsmRoadContext, next: OsmRoadContext): Boolean =
        next.wayId == previous.wayId || samePhysicalRoad(previous.tags, next.tags) || next.isRoundabout ||
            (previous.highway == next.highway && next.highway in MAIN_ROADS)

    private companion object {
        const val SWITCH_CONFIRM_MS = 3_000L
        const val SPEED_HOLD_MS = 60_000L
        val MAIN_ROADS = setOf("motorway", "trunk", "primary")
    }
}

internal fun isUsableRoadFix(accuracyMeters: Float?, ageMs: Long): Boolean =
    accuracyMeters != null && accuracyMeters.isFinite() && accuracyMeters in 0f..40f && ageMs in 0..15_000

internal data class NearestSegment(
    val distanceMeters: Double,
    val bearingDegrees: Double,
    val segmentIndex: Int,
)

internal fun nearestSegment(
    geometry: List<OsmCoordinate>,
    latitude: Double,
    longitude: Double,
): NearestSegment? {
    val latitudeScale = 111_320.0
    val longitudeScale = latitudeScale * cos(Math.toRadians(latitude))
    var best: NearestSegment? = null
    geometry.zipWithNext().forEachIndexed { index, (start, end) ->
        val ax = (start.longitude - longitude) * longitudeScale
        val ay = (start.latitude - latitude) * latitudeScale
        val bx = (end.longitude - longitude) * longitudeScale
        val by = (end.latitude - latitude) * latitudeScale
        val dx = bx - ax
        val dy = by - ay
        val lengthSquared = dx * dx + dy * dy
        if (lengthSquared <= 0.001) return@forEachIndexed
        val projection = ((-ax * dx - ay * dy) / lengthSquared).coerceIn(0.0, 1.0)
        val distance = hypot(ax + projection * dx, ay + projection * dy)
        if (best == null || distance < best!!.distanceMeters) {
            best = NearestSegment(distance, normalizeBearing(Math.toDegrees(atan2(dx, dy))), index)
        }
    }
    return best
}

private fun OsmRoadWay.toRoadContext(
    forward: Boolean,
    distanceMeters: Double,
    headingDifferenceDegrees: Double?,
    segmentIndex: Int,
    latitude: Double,
    longitude: Double,
): OsmRoadContext {
    val onewayValue = effectiveOneway(tags)
    val actualForward = if (onewayValue < 0) false else forward
    val direction = if (actualForward) "forward" else "backward"
    val speed = parseMaxSpeedKmh(tags["maxspeed:$direction"] ?: tags["maxspeed"])
    val lanes = resolveDirectionalLanes(tags, actualForward, onewayValue != 0)
    val changes = tags["change:lanes:$direction"] ?: tags["change:lanes"]
    return OsmRoadContext(
        wayId = id,
        name = tags["name"],
        reference = tags["ref"],
        highway = tags["highway"].orEmpty(),
        maxSpeedKmh = speed,
        lanesInTravelDirection = lanes.first,
        lanesEstimated = lanes.second,
        oneway = onewayValue != 0,
        isRoundabout = tags["junction"] in setOf("roundabout", "circular"),
        centerLineStyle = parseRoadLineStyle(tags["divider"]),
        laneLineStyles = resolveLaneLineStyles(lanes.first, changes, tags["lane_markings"]),
        distanceMeters = distanceMeters,
        headingDifferenceDegrees = headingDifferenceDegrees,
        curvature = roadCurvatureAhead(geometry, segmentIndex, actualForward),
        tags = tags,
        curvatureAtCarPerMeter = roadCurvatureAtPosition(geometry, segmentIndex, actualForward, latitude, longitude),
    )
}

/**
 * Curvatura media de la vía en [halfWindowMeters] por detrás y por delante del punto del tramo
 * [segmentIndex] más cercano al coche: giro del rumbo de la geometría dividido por la distancia
 * recorrida. Rad/m con signo positivo a la izquierda; null con menos de [MIN_CURVATURE_SPAN_M].
 */
internal fun roadCurvatureAtPosition(
    geometry: List<OsmCoordinate>,
    segmentIndex: Int,
    forward: Boolean,
    latitude: Double,
    longitude: Double,
    halfWindowMeters: Double = CURVATURE_HALF_WINDOW_M,
): Float? {
    if (geometry.size < 2 || segmentIndex !in 0..geometry.size - 2) return null
    val longitudeScale = 111_320.0 * cos(Math.toRadians(latitude))
    val points = geometry.map { Pair((it.longitude - longitude) * longitudeScale, (it.latitude - latitude) * 111_320.0) }
        .let { if (forward) it else it.reversed() }
    val index = if (forward) segmentIndex else geometry.size - 2 - segmentIndex
    fun length(i: Int) = hypot(points[i + 1].first - points[i].first, points[i + 1].second - points[i].second)
    fun bearing(i: Int) = Math.toDegrees(atan2(points[i + 1].first - points[i].first, points[i + 1].second - points[i].second))
    val segmentLength = length(index)
    if (segmentLength <= 0.01) return null
    val (ax, ay) = points[index]
    val (bx, by) = points[index + 1]
    val fraction = ((-ax * (bx - ax) - ay * (by - ay)) / (segmentLength * segmentLength)).coerceIn(0.0, 1.0)

    var behind = fraction * segmentLength
    var first = index
    while (behind < halfWindowMeters && first > 0) {
        first--
        behind += length(first)
    }
    var ahead = (1.0 - fraction) * segmentLength
    var last = index
    while (ahead < halfWindowMeters && last < points.size - 2) {
        last++
        ahead += length(last)
    }
    val span = minOf(behind, halfWindowMeters) + minOf(ahead, halfWindowMeters)
    if (first == last || span < MIN_CURVATURE_SPAN_M) return if (span < MIN_CURVATURE_SPAN_M) null else 0f
    var turnDegrees = 0.0
    for (i in first until last) turnDegrees += ((bearing(i + 1) - bearing(i) + 540.0) % 360.0) - 180.0
    // El rumbo de brújula crece hacia la derecha; la curvatura del volante es positiva a la izquierda.
    return (-Math.toRadians(turnDegrees) / span).toFloat()
}

private const val CURVATURE_HALF_WINDOW_M = 25.0
private const val MIN_CURVATURE_SPAN_M = 20.0

/** Signed bend of the OSM geometry ahead: negative left, positive right. */
internal fun roadCurvatureAhead(
    geometry: List<OsmCoordinate>,
    segmentIndex: Int,
    forward: Boolean,
): Float {
    if (geometry.size < 3) return 0f
    val lastSegment = geometry.size - 2
    val currentIndex = segmentIndex.coerceIn(0, lastSegment)
    val aheadIndex = if (forward) {
        (currentIndex + 2).coerceAtMost(lastSegment)
    } else {
        (currentIndex - 2).coerceAtLeast(0)
    }
    if (aheadIndex == currentIndex) return 0f
    fun travelBearing(index: Int): Double {
        val start = geometry[index]
        val end = geometry[index + 1]
        val meanLatitude = Math.toRadians((start.latitude + end.latitude) / 2.0)
        val dx = (end.longitude - start.longitude) * cos(meanLatitude)
        val dy = end.latitude - start.latitude
        val bearing = normalizeBearing(Math.toDegrees(atan2(dx, dy)))
        return if (forward) bearing else normalizeBearing(bearing + 180.0)
    }
    val current = travelBearing(currentIndex)
    val ahead = travelBearing(aheadIndex)
    val signedDegrees = ((ahead - current + 540.0) % 360.0) - 180.0
    return (signedDegrees / 500.0).toFloat().coerceIn(-0.22f, 0.22f)
}

internal fun parseMaxSpeedKmh(value: String?): Int? {
    val normalized = value?.trim()?.lowercase(Locale.ROOT) ?: return null
    val number = Regex("""\d+(?:[.,]\d+)?""").find(normalized)?.value?.replace(',', '.')?.toDoubleOrNull()
        ?: return null
    val kmh = when {
        "mph" in normalized -> number * 1.609344
        "knot" in normalized -> number * 1.852
        else -> number
    }
    return kmh.toInt().takeIf { it in 5..200 }
}

internal fun resolveDirectionalLanes(tags: Map<String, String>, forward: Boolean, oneway: Boolean): Pair<Int?, Boolean> {
    val direction = if (forward) "forward" else "backward"
    parsePositiveInt(tags["lanes:$direction"])?.let { return it to false }
    val total = parsePositiveInt(tags["lanes"])
    if (oneway) return total to false
    if (total != null) return ceil(total / 2.0).toInt().coerceAtLeast(1) to true
    return null to false
}

internal fun resolveLaneLineStyles(laneCount: Int?, changes: String?, laneMarkings: String?): List<RoadLineStyle> {
    if (laneCount == null || laneCount <= 1) return emptyList()
    if (laneMarkings == "no") return List(laneCount - 1) { RoadLineStyle.NONE }
    val values = changes?.split('|')?.map(String::trim).orEmpty()
    return List(laneCount - 1) { boundary ->
        val left = values.getOrNull(boundary)
        val right = values.getOrNull(boundary + 1)
        val blockedFromLeft = left == "no" || left == "not_right"
        val blockedFromRight = right == "no" || right == "not_left"
        if (blockedFromLeft || blockedFromRight) RoadLineStyle.SOLID else RoadLineStyle.DASHED
    }
}

internal fun parseRoadLineStyle(value: String?): RoadLineStyle = when (value?.lowercase(Locale.ROOT)) {
    "no" -> RoadLineStyle.NONE
    "dashed", "dashed_line" -> RoadLineStyle.DASHED
    "solid", "solid_line" -> RoadLineStyle.SOLID
    "double_solid", "double_solid_line" -> RoadLineStyle.DOUBLE_SOLID
    else -> RoadLineStyle.UNKNOWN
}

private fun parsePositiveInt(value: String?): Int? = value?.toIntOrNull()?.takeIf { it in 1..12 }

private fun parseOneway(value: String?): Int = when (value?.lowercase(Locale.ROOT)) {
    "yes", "true", "1" -> 1
    "-1", "reverse" -> -1
    else -> 0
}

internal fun effectiveOneway(tags: Map<String, String>): Int {
    val explicit = parseOneway(tags["oneway"])
    if (explicit != 0 || tags.containsKey("oneway")) return explicit
    return if (tags["junction"] in setOf("roundabout", "circular")) 1 else 0
}

private fun isDrivableHighway(highway: String): Boolean = highway !in setOf(
    "footway", "path", "cycleway", "pedestrian", "steps", "bridleway", "corridor", "platform",
)

private fun highwayMatchPenalty(highway: String?): Double = when (highway) {
    "motorway", "trunk", "primary", "secondary", "tertiary" -> 0.0
    "motorway_link", "trunk_link", "primary_link", "secondary_link", "tertiary_link" -> 1.0
    "unclassified", "residential", "living_street" -> 2.0
    "service" -> 7.0
    "track" -> 12.0
    else -> 5.0
}

internal fun angularDifference(first: Double, second: Double): Double {
    val difference = abs(normalizeBearing(first) - normalizeBearing(second))
    return min(difference, 360.0 - difference)
}

private fun normalizeBearing(value: Double): Double = (value % 360.0 + 360.0) % 360.0

internal fun formatCoordinate(value: Double): String = String.format(Locale.US, "%.7f", value)

package com.arca.flitrak

import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.os.SystemClock
import android.view.Choreographer
import android.util.Log
import android.icu.util.TimeZone as IcuTimeZone
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.tv.material3.Button
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.LocalContentColor
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Switch
import androidx.tv.material3.Text
import com.arca.flitrak.ui.theme.FlitrakTheme
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

private const val GLOBAL_COST = 4 // OpenSky credits for a worldwide /states/all
private const val GLOBAL_EVERY_MS = 5 * 60_000L // while following, the rest of the world still refreshes
private const val FOLLOW_BOX = 2.0 // degrees around the followed aircraft: 1 credit
private const val IDLE_MS = 60_000L // auto-track starts after this long without input
private const val AUTO_SWITCH_MS = 3 * 60_000L
private const val AUTO_RADIUS_KM = 2500.0
private val FOLLOW_DISTS = listOf(2.0, 5.0, 20.0, 50.0, 100.0) // km, menu cycles through them
private val ORBITS = listOf("off" to 0.0, "slow" to 3.0, "fast" to 10.0) // deg/s: a turn in 2 min, 36 s
private val HOME_DISTS = listOf(20.0, 100.0, 300.0, 1000.0, 3000.0, 8000.0, 18_000.0)
private val POS_SRC = listOf("ADS-B", "ASTERIX", "MLAT", "FLARM")
private val PANEL = Color(0xE6202124)
val SELECTED = Color(0xFFE53935)
private val clock = DateTimeFormatter.ofLocalizedTime(FormatStyle.MEDIUM).withZone(ZoneId.systemDefault())
private val dayTime = DateTimeFormatter.ofPattern("EEE HH:mm").withZone(ZoneId.systemDefault())
private val FLIGHT_NO = Regex("([A-Z0-9]{2})(\\d+[A-Z]?)")
private val TRAILING_NO = Regex("\\d+[A-Z]?$")

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { FlitrakTheme { FlitrakApp() } }
    }
}

/** Runs [block] on the IO dispatcher. Errors other than cancellation go to [onError] and yield null. */
private suspend fun <T> io(onError: (Exception) -> Unit, block: () -> T): T? = try {
    withContext(Dispatchers.IO) { block() }
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    Log.w("Flitrak", e)
    onError(e)
    null
}

/** Up to 6 aircraft for a flight number ("AF1234" finds AFR1234 via [airlines] IATA→ICAO) or callsign fragment */
fun search(query: String, all: Collection<Aircraft>, airlines: Map<String, String>): List<Aircraft> {
    val q = query.uppercase().filter { it.isLetterOrDigit() }
    if (q.length < 2) return emptyList()
    val icao = FLIGHT_NO.matchEntire(q)?.let { m -> airlines[m.groupValues[1]]?.plus(m.groupValues[2]) }
    val num = TRAILING_NO.find(q)?.value?.trimStart('0')
    val named = all.filter { it.callsign != null }
    val exact = named.filter { it.callsign == q || it.callsign == icao }
    val partial = named.filter { q in it.callsign!! }
    // the airline prefix may be unknown: same flight number from any airline
    val sameNo = if (num.isNullOrEmpty()) emptyList() else named.filter {
        TRAILING_NO.find(it.callsign!!)?.value?.trimStart('0') == num
    }
    return (exact + partial + sameNo).distinct().take(6)
}

/** Coordinates of the first zone in [names] from a tz database zone.tab, e.g. Europe/Paris → (48.87, 2.33) */
fun zoneCoords(zoneTab: Sequence<String>, names: Set<String>): Pair<Double, Double>? {
    val c = zoneTab.map { it.split('\t') }.firstOrNull { it.size >= 3 && it[2] in names }?.get(1) ?: return null
    val m = Regex("([+-])(\\d{2})(\\d{2})(\\d{2})?([+-])(\\d{3})(\\d{2})(\\d{2})?").matchEntire(c) ?: return null
    fun deg(i: Int): Double {
        val (sign, d, min, sec) = m.groupValues.subList(i, i + 4)
        return (if (sign == "-") -1 else 1) * (d.toDouble() + min.toDouble() / 60 + (sec.toDoubleOrNull() ?: 0.0) / 3600)
    }
    return deg(1) to deg(5)
}

private enum class Panel { MENU, SEARCH, SETTINGS, HOME }

/** Start view: camera target and distance */
private data class Home(val name: String, val lat: Double, val lon: Double, val dist: Double)

/** The saved home, else where the user probably is from the device time zone (TVs rarely have a location provider) */
private fun loadHome(ctx: Context, prefs: SharedPreferences): Home {
    prefs.getString("homeName", null)?.let {
        return Home(it, prefs.getFloat("homeLat", 0f).toDouble(), prefs.getFloat("homeLon", 0f).toDouble(), prefs.getFloat("homeDist", 4000f).toDouble())
    }
    val id = java.util.TimeZone.getDefault().id
    val names = setOf(id) + (0 until IcuTimeZone.countEquivalentIDs(id)).map { IcuTimeZone.getEquivalentID(id, it) }
    val area = ctx.assets.open("zone.tab").bufferedReader().useLines { zoneCoords(it, names) }
        ?: return Home("whole globe", 30.0, 0.0, 18_000.0)
    return Home("time zone $id", area.first, area.second, 4000.0)
}

private fun saveHome(prefs: SharedPreferences, h: Home) = prefs.edit {
    putString("homeName", h.name)
    putFloat("homeLat", h.lat.toFloat())
    putFloat("homeLon", h.lon.toFloat())
    putFloat("homeDist", h.dist.toFloat())
}

/**
 * Towns matching [q] from OpenStreetMap Nominatim: "Lyon, Auvergne-Rhône-Alpes, France" to (lat, lon). Blocking.
 * Android's Geocoder is absent on TVs without Google services and flaky on the rest. Nominatim's policy:
 * identify the app, no more than 1 request/s, no search-as-you-type: one request per explicit search fits
 */
private fun geocode(q: String): List<Triple<String, Double, Double>> {
    val url = "https://nominatim.openstreetmap.org/search?format=jsonv2&limit=4&featureType=settlement&addressdetails=1" +
        "&accept-language=${Locale.getDefault().toLanguageTag()}&q=${URLEncoder.encode(q, "UTF-8")}"
    val conn = URL(url).openConnection() as HttpURLConnection
    try {
        conn.connectTimeout = 15_000
        conn.readTimeout = 15_000
        conn.setRequestProperty("User-Agent", "Flitrak/${BuildConfig.VERSION_NAME} (Android TV)")
        if (conn.responseCode != 200) error("HTTP ${conn.responseCode}")
        val a = JSONArray(conn.inputStream.bufferedReader().use { it.readText() })
        return (0 until a.length()).map { a.getJSONObject(it) }.map {
            val addr = it.optJSONObject("address")
            val name = listOf(it.optString("name"), addr?.optString("state").orEmpty(), addr?.optString("country").orEmpty())
            Triple(name.filter { n -> n.isNotEmpty() }.distinct().joinToString(", "), it.getDouble("lat"), it.getDouble("lon"))
        }
    } finally {
        conn.disconnect()
    }
}

private fun km(d: Double) = "%,.0f km".format(d)

private fun loadAirlines(ctx: Context) = ctx.assets.open("airlines.csv").bufferedReader().useLines { lines ->
    lines.mapNotNull { l -> l.split(',').takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
}

@Composable
fun FlitrakApp() {
    val ctx = LocalContext.current
    val density = LocalDensity.current.density
    val prefs = remember { ctx.getSharedPreferences("settings", Context.MODE_PRIVATE) }
    val db = remember { lazy { KindDb.load(ctx.assets) } } // first used on IO
    val airlines = remember { lazy { loadAirlines(ctx) } }
    var aircraft by remember { mutableStateOf(emptyMap<String, Aircraft>()) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    var selected by remember { mutableStateOf<Aircraft?>(null) } // last known state, frozen once out of the data
    var track by remember { mutableStateOf(emptyList<Triple<Double, Double, Double>>()) }
    var flights by remember { mutableStateOf(emptyList<String>()) }
    var status by remember { mutableStateOf("loading…") }
    var hoveredId by remember { mutableStateOf<String?>(null) }
    var longPress by remember { mutableStateOf(false) }
    var panel by remember { mutableStateOf<Panel?>(null) }
    var home by remember { mutableStateOf(loadHome(ctx, prefs)) }
    var followDist by remember { mutableStateOf(prefs.getFloat("followDist", 50f).toDouble()) }
    var orbit by remember { mutableStateOf(ORBITS.firstOrNull { it.first == prefs.getString("orbit", null) } ?: ORBITS[1]) }
    var trailOn by remember { mutableStateOf(prefs.getBoolean("trail", true)) }
    var autoTrack by remember { mutableStateOf(prefs.getBoolean("autoTrack", false)) }
    var vectorsOn by remember { mutableStateOf(prefs.getBoolean("vectors", false)) }
    val smooth = remember { mutableStateOf(prefs.getBoolean("smooth", false)) } // 60 fps, else 30: half the GPU work
    var autoFollowing by remember { mutableStateOf(false) }
    val lastInput = remember { mutableLongStateOf(SystemClock.uptimeMillis()) } // read off-composition only
    val autoSince = remember { mutableLongStateOf(0L) }
    val nextPoll = remember { mutableLongStateOf(0L) } // wall clock ms
    val focus = remember { FocusRequester() }
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val renderer = remember {
        GlobeRenderer(ctx.cacheDir, density, Triple(home.lat, home.lon, home.dist)) { hoveredId = it }
            .apply {
                followDistance(followDist)
                orbitSpeed = orbit.second
            }
    }
    val glView = remember {
        GLSurfaceView(ctx).apply {
            setEGLContextClientVersion(3)
            setEGLConfigChooser(MsaaChooser)
            preserveEGLContextOnPause = true
            setRenderer(renderer)
            renderMode = GLSurfaceView.RENDERMODE_WHEN_DIRTY // paced by the frame callback below
            isFocusable = false
            // cap 4K render cost, TV GPUs are sized for 1080p
            addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
                if (v.width > 1920) holder.setFixedSize(v.width / 2, v.height / 2)
            }
        }
    }
    val following = selectedId != null
    val hovered = hoveredId?.let { aircraft[it] }

    fun select(id: String?, auto: Boolean = false) {
        selectedId = id
        autoFollowing = auto && id != null
        autoSince.longValue = SystemClock.uptimeMillis()
        selected = id?.let { aircraft[it] }
        track = emptyList()
        flights = listOf("loading…")
        renderer.follow(id)
    }

    fun pickAuto() {
        val (lat, lon) = renderer.view()
        val pool = aircraft.values.filter {
            !it.onGround && it.callsign != null && (it.velocity ?: 0.0) > 50 && it.icao24 != selectedId
        }
        val near = pool.filter { gcRad(lat, lon, it.lat, it.lon) * R_KM < AUTO_RADIUS_KM }
        near.ifEmpty { pool }.randomOrNull()?.let { select(it.icao24, auto = true) }
    }

    LifecycleResumeEffect(glView) {
        glView.onResume()
        // a frame every vsync, or every other one: planes move slowly, 30 fps looks the same on a TV
        val choreographer = Choreographer.getInstance()
        var vsyncs = 0
        val tick = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (smooth.value || vsyncs++ % 2 == 0) glView.requestRender()
                choreographer.postFrameCallback(this)
            }
        }
        choreographer.postFrameCallback(tick)
        onPauseOrDispose {
            choreographer.removeFrameCallback(tick)
            glView.onPause()
        }
    }

    // Worldwide every GLOBAL_COST credits' worth of the daily budget; while following, a 1-credit box around
    // the aircraft instead, with a worldwide refresh every GLOBAL_EVERY_MS. Pauses in the background.
    LaunchedEffect(selectedId) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val creditMs = 86_400_000L / OpenSky.dailyCredits
            var lastGlobal = if (aircraft.isEmpty()) 0L else System.currentTimeMillis()
            // a new follow gets its first box soon, without exceeding one box per credit interval
            delay((nextPoll.longValue - System.currentTimeMillis()).coerceAtMost(if (following) creditMs else Long.MAX_VALUE))
            while (true) {
                val f = selected?.takeIf { following }
                val global = f == null || System.currentTimeMillis() - lastGlobal > GLOBAL_EVERY_MS
                val s = (f?.lat ?: 0.0) - FOLLOW_BOX
                val n = (f?.lat ?: 0.0) + FOLLOW_BOX
                val w = max(-180.0, (f?.lon ?: 0.0) - FOLLOW_BOX)
                val e = min(180.0, (f?.lon ?: 0.0) + FOLLOW_BOX)
                val res = io({ status = "error: ${it.message}" }) {
                    val (list, time) = if (global) OpenSky.states() else OpenSky.states(s, w, n, e)
                    val merged = if (global) list else aircraft.filterValues { it.lat !in s..n || it.lon !in w..e } + list
                    Triple(merged, list, Fleet.build(merged, time, db.value, renderer.fleet)) to time
                }
                if (res != null) {
                    val (data, time) = res
                    if (global) lastGlobal = System.currentTimeMillis()
                    aircraft = data.first
                    renderer.fleet = data.third
                    data.second[selectedId]?.let {
                        selected = it
                        track = track + Triple(it.lat, it.lon, it.baroAlt ?: 0.0)
                    }
                    nextPoll.longValue = System.currentTimeMillis() + creditMs * if (global) GLOBAL_COST else 1
                    status = "${aircraft.size} aircraft · updated ${clock.format(Instant.ofEpochSecond(time))}" +
                        " · refresh every ${creditMs * (if (global) GLOBAL_COST else 1) / 1000} s · credits left: ${OpenSky.creditsLeft}"
                } else {
                    nextPoll.longValue = System.currentTimeMillis() + creditMs * GLOBAL_COST
                }
                delay(nextPoll.longValue - System.currentTimeMillis())
            }
        }
    }

    LaunchedEffect(selectedId) {
        val id = selectedId ?: return@LaunchedEffect
        launch {
            val list = io({ flights = listOf("unavailable: ${it.message}") }) { OpenSky.flights(id) } ?: return@launch
            flights = list.mapIndexed { i, f ->
                val to = f.to ?: if (i == 0 && selected?.onGround == false) "in flight" else "?"
                "${f.from ?: "?"} → $to · ${dayTime.format(Instant.ofEpochSecond(f.firstSeen))} · ${f.callsign.orEmpty()}"
            }.ifEmpty { listOf("none in the last 2 days") }
        }
        val path = io({ status = "track error: ${it.message}" }) { OpenSky.track(id) } ?: return@LaunchedEffect
        track = path + track // polls may already have appended live positions
    }

    // Auto-track: idle with nothing followed → follow a random nearby flight, switch every few minutes
    LaunchedEffect(autoTrack) {
        if (!autoTrack) return@LaunchedEffect
        while (true) {
            delay(1000)
            val now = SystemClock.uptimeMillis()
            val idle = now - lastInput.longValue > IDLE_MS && panel == null
            val current = selectedId?.let { aircraft[it] }
            when {
                selectedId == null && idle -> pickAuto()
                autoFollowing && (now - autoSince.longValue > AUTO_SWITCH_MS || current == null || current.onGround) -> pickAuto()
            }
        }
    }

    // read here, not inside SideEffect, so changes recompose and reach the renderer
    val trail = if (trailOn && following) track else null
    val vectors = vectorsOn
    SideEffect {
        renderer.trail = trail
        renderer.vectors = vectors
    }
    LaunchedEffect(panel) { if (panel == null) focus.requestFocus() }
    BackHandler {
        when {
            panel == Panel.MENU -> panel = null
            panel == Panel.HOME -> panel = Panel.SETTINGS
            panel != null -> panel = Panel.MENU
            following -> select(null)
            else -> panel = Panel.MENU
        }
    }

    CompositionLocalProvider(LocalContentColor provides Color.White) {
        Box(
            Modifier
                .fillMaxSize()
                .onPreviewKeyEvent {
                    lastInput.longValue = SystemClock.uptimeMillis()
                    false
                }
                .onKeyEvent { e ->
                    if (panel != null || e.key == Key.Back) return@onKeyEvent false
                    val down = e.type == KeyEventType.KeyDown
                    if (autoFollowing) { // any key takes over; act on release so its own key up does nothing
                        if (!down) select(null)
                        return@onKeyEvent true
                    }
                    when (e.key) {
                        Key.DirectionUp -> if (down) if (following) renderer.tilt(5.0) else renderer.rotate(0, 1)
                        Key.DirectionDown -> if (down) if (following) renderer.tilt(-5.0) else renderer.rotate(0, -1)
                        Key.DirectionLeft -> if (down) if (following) renderer.orbit(-10.0) else renderer.rotate(-1, 0)
                        Key.DirectionRight -> if (down) if (following) renderer.orbit(10.0) else renderer.rotate(1, 0)
                        Key.ChannelUp, Key.MediaFastForward, Key.Plus, Key.Equals -> if (down) renderer.zoom(0.7)
                        Key.ChannelDown, Key.MediaRewind, Key.Minus -> if (down) renderer.zoom(1 / 0.7)
                        Key.Menu -> if (down) panel = Panel.MENU
                        // OK: follow the aircraft under the crosshair, else zoom in. Hold OK: zoom out.
                        Key.DirectionCenter, Key.Enter, Key.NumPadEnter -> when {
                            down && e.nativeKeyEvent.repeatCount > 0 -> {
                                longPress = true
                                renderer.zoom(1.06)
                            }
                            down -> {}
                            longPress -> longPress = false
                            !following && hovered != null -> select(hovered.icao24)
                            else -> renderer.zoom(0.6)
                        }
                        else -> return@onKeyEvent false
                    }
                    true
                }
                .focusRequester(focus)
                .focusable()
        ) {
            AndroidView({ glView }, Modifier.fillMaxSize())

            if (!following) Canvas(Modifier.align(Alignment.Center).size(24.dp)) {
                val w = 2.dp.toPx()
                drawLine(Color.White, Offset(0f, center.y), Offset(size.width, center.y), w)
                drawLine(Color.White, Offset(center.x, 0f), Offset(center.x, size.height), w)
            }

            // TV overscan-safe margins: 48 dp sides, 27 dp top/bottom
            Column(
                Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 48.dp, bottom = 27.dp)
                    .background(PANEL, RoundedCornerShape(8.dp))
                    .padding(horizontal = 12.dp, vertical = 8.dp)
            ) {
                Text(status, style = MaterialTheme.typography.bodyMedium)
                val help = when {
                    autoFollowing -> "auto-tracking · press any key to take over"
                    following -> "◀▶ orbit · ▲▼ tilt · OK zoom in · hold OK zoom out · BACK stop following"
                    else -> "◀▲▼▶ move · OK ${hovered?.let { "follow ${it.callsign ?: it.icao24}" } ?: "zoom in"}" +
                        " · hold OK zoom out · BACK menu"
                }
                Text(help, style = MaterialTheme.typography.bodySmall, color = Color.LightGray)
                Text(
                    (if (BuildConfig.ARCGIS_KEY.isEmpty()) "" else "Powered by Esri: Esri, Vantor, GeoEye, Earthstar Geographics, " +
                        "CNES/Airbus DS, USDA, USGS, AeroGRID, IGN, and the GIS User Community · ") +
                        "Sentinel-2 cloudless - s2maps.eu by EOX IT Services GmbH (contains modified Copernicus Sentinel data 2024)" +
                        " · Night lights: NASA GIBS · Terrain: Mapzen, AWS Terrain Tiles · Flights & aircraft DB: The OpenSky Network",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color.Gray,
                )
            }
            selected?.let {
                InfoPanel(
                    it,
                    kindOf(it, db.takeIf { d -> d.isInitialized() }?.value),
                    live = it.icao24 in aircraft,
                    flights,
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(top = 27.dp, end = 48.dp)
                        .width(340.dp)
                )
            }
            val panelModifier = Modifier
                .align(Alignment.TopStart)
                .padding(start = 48.dp, top = 27.dp, bottom = 27.dp) // overscan-safe, panels scroll past it
                .width(360.dp)
            when (panel) {
                Panel.MENU -> Menu(
                    "Flitrak",
                    listOf(
                        MenuItem("Search flight") { panel = Panel.SEARCH },
                        MenuItem("Settings") { panel = Panel.SETTINGS },
                        MenuItem("Exit") { (ctx as? Activity)?.finish() },
                    ),
                    panelModifier,
                )
                Panel.SETTINGS -> Menu(
                    "Settings",
                    listOf(
                        header("Start view"),
                        MenuItem("Home: ${home.name.substringBefore(',')} · ${km(home.dist)}") { panel = Panel.HOME },
                        header("Following a flight"),
                        MenuItem("Distance: ${km(followDist)}") {
                            followDist = FOLLOW_DISTS.firstOrNull { it > followDist } ?: FOLLOW_DISTS.first()
                            prefs.edit { putFloat("followDist", followDist.toFloat()) }
                            renderer.followDistance(followDist)
                        },
                        MenuItem("Orbit: ${orbit.first}") {
                            orbit = ORBITS[(ORBITS.indexOf(orbit) + 1) % ORBITS.size]
                            prefs.edit { putString("orbit", orbit.first) }
                            renderer.orbitSpeed = orbit.second
                        },
                        MenuItem("Trail", trailOn) {
                            trailOn = !trailOn
                            prefs.edit { putBoolean("trail", trailOn) }
                        },
                        header("When idle"),
                        MenuItem("Auto-track flights", autoTrack) {
                            autoTrack = !autoTrack
                            prefs.edit { putBoolean("autoTrack", autoTrack) }
                        },
                        header("Display"),
                        MenuItem("Direction vectors", vectorsOn) {
                            vectorsOn = !vectorsOn
                            prefs.edit { putBoolean("vectors", vectorsOn) }
                        },
                        MenuItem("Smooth motion (60 fps)", smooth.value) {
                            smooth.value = !smooth.value
                            prefs.edit { putBoolean("smooth", smooth.value) }
                        },
                    ),
                    panelModifier,
                )
                Panel.SEARCH -> FlightSearch(
                    { q -> search(q, aircraft.values, airlines.value) },
                    onPick = {
                        panel = null
                        select(it.icao24)
                    },
                    panelModifier,
                )
                Panel.HOME -> {
                    fun setHome(h: Home) {
                        home = h
                        saveHome(prefs, h)
                        if (!following) renderer.goTo(h.lat, h.lon, h.dist)
                    }
                    HomePanel(
                        "Now: ${home.name} · ${km(home.dist)}",
                        listOf(
                            "Use the current view" to {
                                val (lat, lon, dist) = renderer.view()
                                setHome(Home("%.2f, %.2f".format(lat, lon), lat, lon, dist))
                            },
                            "Zoom: ${km(home.dist)}" to {
                                setHome(home.copy(dist = HOME_DISTS.firstOrNull { it > home.dist + 1 } ?: HOME_DISTS.first()))
                            },
                            "Go home" to { renderer.goTo(home.lat, home.lon, home.dist) },
                        ),
                        find = { q -> withContext(Dispatchers.IO) { geocode(q) } },
                        onPick = { (name, lat, lon) -> setHome(Home(name, lat, lon, home.dist)) },
                        panelModifier,
                    )
                }
                null -> {}
            }
        }
    }
}

/** Menu entry; [on] non-null shows a switch, no [action] makes it a category header */
private class MenuItem(val label: String, val on: Boolean? = null, val action: (() -> Unit)?)

private fun header(label: String) = MenuItem(label, action = null)

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun Menu(title: String, items: List<MenuItem>, modifier: Modifier) {
    val first = remember { FocusRequester() }
    val firstButton = items.indexOfFirst { it.action != null }
    Column(
        modifier.background(PANEL, RoundedCornerShape(8.dp)).verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(title, style = MaterialTheme.typography.titleLarge)
        items.forEachIndexed { i, item ->
            val action = item.action
            if (action == null) {
                // not focusable: the D-pad skips it
                Text(
                    item.label.uppercase(),
                    Modifier.padding(start = 12.dp, top = if (i == 0) 0.dp else 8.dp),
                    style = MaterialTheme.typography.labelMedium,
                    color = Color.LightGray,
                )
                return@forEachIndexed
            }
            // the whole row is the focus target, OK flips the switch: it only displays the state
            Button(action, Modifier.fillMaxWidth().then(if (i == firstButton) Modifier.focusRequester(first) else Modifier)) {
                Text(item.label, Modifier.weight(1f).align(Alignment.CenterVertically))
                item.on?.let { Switch(it, null) }
            }
        }
    }
    LaunchedEffect(Unit) { first.requestFocus() }
}

/** Text field for the TV on-screen keyboard; its search key calls [onSearch] */
@Composable
private fun TvTextField(
    value: String,
    onChange: (String) -> Unit,
    onSearch: () -> Unit,
    modifier: Modifier,
    caps: KeyboardCapitalization = KeyboardCapitalization.Characters,
) = BasicTextField(
    value,
    onChange,
    modifier
        .fillMaxWidth()
        .background(Color(0xFF3C4043), RoundedCornerShape(4.dp))
        .padding(8.dp),
    textStyle = TextStyle(color = Color.White, fontSize = 20.sp),
    singleLine = true,
    cursorBrush = SolidColor(Color.White),
    keyboardOptions = KeyboardOptions(capitalization = caps, imeAction = ImeAction.Search),
    keyboardActions = KeyboardActions(onSearch = { onSearch() }),
)

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun FlightSearch(find: (String) -> List<Aircraft>, onPick: (Aircraft) -> Unit, modifier: Modifier) {
    var q by remember { mutableStateOf("") }
    val field = remember { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val results = remember(q) { find(q) }
    Column(
        modifier.background(PANEL, RoundedCornerShape(8.dp)).verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Flight number or callsign", style = MaterialTheme.typography.titleMedium)
        TvTextField(q, { q = it.uppercase() }, { focusManager.moveFocus(FocusDirection.Down) }, Modifier.focusRequester(field))
        if (q.length >= 2 && results.isEmpty()) {
            Text("no match among aircraft broadcasting a callsign", style = MaterialTheme.typography.bodySmall)
        }
        results.forEach { a ->
            Button({ onPick(a) }, Modifier.fillMaxWidth()) {
                Text("${a.callsign} · ${a.country}${if (a.onGround) " · on ground" else ""}")
            }
        }
    }
    LaunchedEffect(Unit) { field.requestFocus() }
}

/** Home view settings: [actions], then a town search whose results go to [onPick] */
@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
private fun HomePanel(
    current: String,
    actions: List<Pair<String, () -> Unit>>,
    find: suspend (String) -> List<Triple<String, Double, Double>>,
    onPick: (Triple<String, Double, Double>) -> Unit,
    modifier: Modifier,
) {
    var q by remember { mutableStateOf("") }
    var results by remember { mutableStateOf(emptyList<Triple<String, Double, Double>>()) }
    var note by remember { mutableStateOf<String?>(null) }
    val first = remember { FocusRequester() }
    val firstResult = remember { FocusRequester() }
    val scope = rememberCoroutineScope()
    Column(
        modifier.background(PANEL, RoundedCornerShape(8.dp)).verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Home view", style = MaterialTheme.typography.titleMedium)
        Text(current, style = MaterialTheme.typography.bodySmall, color = Color.LightGray)
        actions.forEachIndexed { i, (label, action) ->
            Button(action, Modifier.fillMaxWidth().then(if (i == 0) Modifier.focusRequester(first) else Modifier)) { Text(label) }
        }
        Text("Or search a town", style = MaterialTheme.typography.bodySmall, color = Color.LightGray)
        TvTextField(q, { q = it }, {
            scope.launch {
                note = "searching…"
                results = try {
                    find(q)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    note = "search failed: ${e.message}"
                    return@launch
                }
                note = if (results.isEmpty()) "no place found" else null
            }
        }, Modifier, KeyboardCapitalization.Words)
        note?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
        results.forEachIndexed { i, r ->
            Button({
                onPick(r)
                results = emptyList()
                q = ""
                first.requestFocus() // the picked button goes away
            }, Modifier.fillMaxWidth().then(if (i == 0) Modifier.focusRequester(firstResult) else Modifier)) { Text(r.first) }
        }
    }
    LaunchedEffect(Unit) { first.requestFocus() }
    LaunchedEffect(results) { if (results.isNotEmpty()) firstResult.requestFocus() } // once composed
}

@Composable
private fun InfoPanel(s: Aircraft, kind: Kind?, live: Boolean, flights: List<String>, modifier: Modifier) {
    val alt = { v: Double -> "%.0f m / %.0f ft".format(v, v * 3.28084) }
    val rows = listOf(
        "ICAO24" to s.icao24,
        "Type" to (kind?.label ?: "—"),
        "Country" to s.country,
        "Position" to "%.4f, %.4f".format(s.lat, s.lon),
        "Baro alt" to (s.baroAlt?.let(alt) ?: "—"),
        "Geo alt" to (s.geoAlt?.let(alt) ?: "—"),
        "Speed" to (s.velocity?.let { "%.0f kt / %.0f km/h".format(it * 1.94384, it * 3.6) } ?: "—"),
        "Heading" to (s.track?.let { "%.0f°".format(it) } ?: "—"),
        "Vert. rate" to (s.vertRate?.let { "%.1f m/s".format(it) } ?: "—"),
        "Squawk" to (s.squawk ?: "—"),
        "On ground" to if (s.onGround) "yes" else "no",
        "Source" to (s.posSource?.let { POS_SRC.getOrNull(it) } ?: "—"),
        "Last contact" to "${max(0, System.currentTimeMillis() / 1000 - s.lastContact)} s ago",
        "Live" to if (live) "yes" else "no (data frozen)",
    )
    Column(modifier.background(PANEL, RoundedCornerShape(8.dp)).padding(16.dp)) {
        Text(s.callsign ?: s.icao24, style = MaterialTheme.typography.titleLarge, color = SELECTED)
        rows.forEach { (k, v) ->
            Row {
                Text(k, Modifier.width(110.dp), style = MaterialTheme.typography.bodySmall, color = Color.LightGray)
                Text(v, style = MaterialTheme.typography.bodySmall)
            }
        }
        Text("Recent flights", Modifier.padding(top = 12.dp, bottom = 4.dp), style = MaterialTheme.typography.titleSmall)
        // no scrolling on TV (D-pad moves the camera), so cap the list
        flights.take(8).forEach { Text(it, style = MaterialTheme.typography.bodySmall) }
    }
}

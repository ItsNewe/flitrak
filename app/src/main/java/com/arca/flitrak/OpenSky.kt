package com.arca.flitrak

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/** Representation of /states/all: https://openskynetwork.github.io/opensky-api/rest.html#all-state-vectors */
data class Aircraft(
    val icao24: String,
    val callsign: String?,
    val country: String,
    val timePosition: Long?,
    val lastContact: Long,
    val lon: Double,
    val lat: Double,
    val baroAlt: Double?,
    val onGround: Boolean,
    val velocity: Double?,
    val track: Double?,
    val vertRate: Double?,
    val geoAlt: Double?,
    val squawk: String?,
    val posSource: Int?,
    val category: Int,
)

data class Flight(val from: String?, val to: String?, val firstSeen: Long, val callsign: String?)

class HttpError(val code: Int) : Exception(
    "HTTP $code" + when (code) {
        429 -> " (daily quota used up)"
        403 -> " (needs login: opensky.clientId/clientSecret in local.properties)"
        else -> ""
    }
)

/** Blocking calls, run them off the main thread. Logs in with OAuth2 client credentials if set else anon */
object OpenSky {
    private const val API = "https://opensky-network.org/api"
    private const val TOKEN_URL =
        "https://auth.opensky-network.org/auth/realms/opensky-network/protocol/openid-connect/token"
    val loggedIn = BuildConfig.OPENSKY_CLIENT_ID.isNotEmpty()
    val dailyCredits = BuildConfig.OPENSKY_DAILY_CREDITS.takeIf { it > 0 } ?: if (loggedIn) 4000 else 400

    @Volatile private var remaining = "?"
    val creditsLeft get() = if (loggedIn) remaining else "$remaining (anonymous)"
    private var token: String? = null
    private var tokenExp = 0L

    /** Aircraft with a position worldwide (4 credits) keyed by icao24, and the server time */
    fun states() = parseStates(get("/states/all", "extended" to 1))

    /** Same inside the bbox, 1 credit under 25 sq° */
    fun states(s: Double, w: Double, n: Double, e: Double) =
        parseStates(get("/states/all", "extended" to 1, "lamin" to s, "lomin" to w, "lamax" to n, "lomax" to e))

    private fun parseStates(body: String): Pair<Map<String, Aircraft>, Long> {
        val o = JSONObject(body)
        val list = o.optJSONArray("states") ?: JSONArray()
        val map = (0 until list.length()).map { list.getJSONArray(it) }
            .filter { !it.isNull(5) && !it.isNull(6) }
            .associate {
                it.getString(0) to Aircraft(
                    icao24 = it.getString(0),
                    callsign = it.str(1)?.trim()?.ifEmpty { null },
                    country = it.getString(2),
                    timePosition = it.num(3)?.toLong(),
                    lastContact = it.getLong(4),
                    lon = it.getDouble(5),
                    lat = it.getDouble(6),
                    baroAlt = it.num(7),
                    onGround = it.getBoolean(8),
                    velocity = it.num(9),
                    track = it.num(10),
                    vertRate = it.num(11),
                    geoAlt = it.num(13),
                    squawk = it.str(14),
                    posSource = it.num(16)?.toInt(),
                    category = it.optInt(17),
                )
            }
        return map to o.getLong("time")
    }

    /** Waypoints (lat, lon, baro alt m) of the aircraft's current or last flight */
    fun track(icao24: String): List<Triple<Double, Double, Double>> {
        val path = JSONObject(get("/tracks/all", "icao24" to icao24, "time" to 0)).optJSONArray("path")
            ?: return emptyList()
        return (0 until path.length()).map {
            path.getJSONArray(it).let { p -> Triple(p.getDouble(1), p.getDouble(2), p.num(3) ?: 0.0) }
        }
    }

    /** Needs login, API allows max 2 UTC days per query (newest first) */
    fun flights(icao24: String): List<Flight> {
        val now = System.currentTimeMillis() / 1000
        val body = try {
            get("/flights/aircraft", "icao24" to icao24, "begin" to (now / 86400 - 1) * 86400, "end" to now)
        } catch (e: HttpError) {
            if (e.code == 404) return emptyList() // answers 404 when there are no flights
            throw e
        }
        val a = JSONArray(body)
        return (0 until a.length()).map { a.getJSONObject(it) }
            .map { Flight(it.str("estDepartureAirport"), it.str("estArrivalAirport"), it.getLong("firstSeen"), it.str("callsign")?.trim()) }
            .sortedByDescending { it.firstSeen }
    }

    private fun get(path: String, vararg params: Pair<String, Any>): String {
        val query = params.joinToString("&") { (k, v) -> "$k=" + URLEncoder.encode(v.toString(), "UTF-8") }
        val conn = URL("$API$path?$query").openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 20_000
            conn.readTimeout = 20_000
            conn.useCaches = false
            bearer()?.let { conn.setRequestProperty("Authorization", "Bearer $it") }
            conn.getHeaderField("X-Rate-Limit-Remaining")?.let { remaining = it }
            if (conn.responseCode != 200) throw HttpError(conn.responseCode)
            return conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    @Synchronized
    private fun bearer(): String? {
        if (!loggedIn) return null
        if (System.currentTimeMillis() > tokenExp) {
            val form = "grant_type=client_credentials" +
                "&client_id=" + URLEncoder.encode(BuildConfig.OPENSKY_CLIENT_ID, "UTF-8") +
                "&client_secret=" + URLEncoder.encode(BuildConfig.OPENSKY_CLIENT_SECRET, "UTF-8")
            val conn = URL(TOKEN_URL).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = 20_000
                conn.readTimeout = 20_000
                conn.doOutput = true
                conn.outputStream.use { it.write(form.toByteArray()) }
                if (conn.responseCode != 200) throw Exception("login failed: HTTP ${conn.responseCode}")
                val t = JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
                token = t.getString("access_token")
                tokenExp = System.currentTimeMillis() + (t.getLong("expires_in") - 60) * 1000
            } finally {
                conn.disconnect()
            }
        }
        return token
    }
}

private fun JSONArray.num(i: Int) = if (isNull(i)) null else getDouble(i)
private fun JSONArray.str(i: Int) = if (isNull(i)) null else getString(i)
private fun JSONObject.str(k: String) = if (isNull(k)) null else getString(k)

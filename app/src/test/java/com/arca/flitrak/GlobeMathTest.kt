package com.arca.flitrak

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import java.time.Instant

class GlobeMathTest {
    private fun plane(icao24: String, callsign: String?, lat: Double = 0.0, lon: Double = 0.0, track: Double? = null, v: Double? = null) =
        Aircraft(icao24, callsign, "X", 1000, 1000, lon, lat, 10000.0, false, v, track, null, null, null, null, 0)

    @Test
    fun subsolarPoint() {
        val (jLat, jLon) = subsolar(Instant.parse("2026-06-21T12:00:00Z").toEpochMilli())
        assertEquals(23.44, jLat, 0.3)
        assertEquals(0.0, jLon, 2.0)
        val (dLat, dLon) = subsolar(Instant.parse("2026-12-21T00:00:00Z").toEpochMilli())
        assertEquals(-23.44, dLat, 0.3)
        assertEquals(180.0, kotlin.math.abs(dLon), 2.0)
    }

    @Test
    fun deadReckoning() {
        val f = Fleet.build(mapOf("a" to plane("a", null, track = 90.0, v = 100.0)), 1000, null, null)
        val out = DoubleArray(3)
        fun lonAt(now: Double): Double {
            f.position(0, out, now)
            assertEquals(R_KM + 10.0, kotlin.math.sqrt(out[0] * out[0] + out[1] * out[1] + out[2] * out[2]), 1e-6)
            assertEquals(0.0, out[1], 1e-6) // stays on the equator
            return Math.toDegrees(kotlin.math.atan2(out[0], out[2]))
        }
        assertEquals(0.5396, lonAt(1600.0), 1e-3) // 600 s east at 100 m/s
        assertEquals(0.5396, lonAt(1e6), 1e-3) // stale: capped at 600 s
        assertEquals(0.0, lonAt(900.0), 1e-9) // before the fix: stays put
    }

    @Test
    fun flightNumberSearch() {
        val all = listOf(plane("1", "AFR1234"), plane("2", "DLH1234"), plane("3", "BAW12"), plane("4", null))
        val airlines = mapOf("AF" to "AFR")
        assertEquals(listOf("AFR1234", "DLH1234"), search("af 1234", all, airlines).map { it.callsign })
        assertEquals(listOf("BAW12"), search("BAW", all, airlines).map { it.callsign })
        assertEquals(emptyList<Aircraft>(), search("Z", all, airlines))
    }

    @Test
    fun timeZoneArea() {
        val tab = sequenceOf("# comment", "FR\t+4852+00220\tEurope/Paris", "US\t+404251-0740023\tAmerica/New_York\tEastern")
        val (pLat, pLon) = zoneCoords(tab, setOf("Europe/Paris"))!!
        assertEquals(48.867, pLat, 1e-3)
        assertEquals(2.333, pLon, 1e-3)
        val (nLat, nLon) = zoneCoords(tab, setOf("US/Eastern", "America/New_York"))!!
        assertEquals(40.714, nLat, 1e-3)
        assertEquals(-74.006, nLon, 1e-3)
        assertNull(zoneCoords(tab, setOf("Etc/UTC")))
    }

    @Test
    fun terrainGrid() {
        assertEquals(0.3, latToY(yToLat(0.3)), 1e-9)
        val g = floatArrayOf(0f, 1f, 2f, 3f) // 2×2: rows (0, 1), (2, 3)
        assertEquals(0.0, sampleGrid(g, 2, 0.0, 0.0), 1e-9)
        assertEquals(1.5, sampleGrid(g, 2, 0.5, 0.5), 1e-6)
        assertEquals(3.0, sampleGrid(g, 2, 1.0, 1.0), 1e-6)
        assertEquals(2.5, sampleGrid(g, 2, 0.5, 1.0), 1e-6)
    }

    @Test
    fun kindLookup() {
        val db = KindDb(intArrayOf(0x000010 shl 3 or Kind.LIGHT.code, 0x4b1234 shl 3 or Kind.BIG.code, 0xffffff shl 3 or Kind.HELI.code))
        assertEquals(Kind.BIG, db.lookup(0x4b1234))
        assertEquals(Kind.HELI, db.lookup(0xffffff))
        assertEquals(Kind.LIGHT, db.lookup(0x000010))
        assertNull(db.lookup(0x4b1235))
        assertNull(db.lookup(0x000001))
    }
}

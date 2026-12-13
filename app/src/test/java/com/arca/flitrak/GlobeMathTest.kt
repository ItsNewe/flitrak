package com.arca.flitrak

import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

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
    fun earClipping() {
        fun area(p: IntArray, t: IntArray) = t.toList().chunked(3).sumOf { (a, b, c) ->
            kotlin.math.abs(ringArea(intArrayOf(p[2 * a], p[2 * a + 1], p[2 * b], p[2 * b + 1], p[2 * c], p[2 * c + 1])))
        }
        val square = intArrayOf(0, 0, 10, 0, 10, 10, 0, 10)
        assertEquals(200L, ringArea(square)) // positive: an MVT exterior ring (clockwise, y down)
        assertEquals(6, earClip(square).size)
        val l = intArrayOf(0, 0, 10, 0, 10, 5, 5, 5, 5, 10, 0, 10) // concave L, area 75
        val t = earClip(l)
        assertEquals(12, t.size)
        assertEquals(150L, area(l, t)) // ×2, no overlap or gap
    }

    // protobuf writing, just enough for a vector tile
    private fun varint(v: Long): ByteArray {
        val out = ArrayList<Byte>()
        var x = v
        while (x >= 0x80) {
            out += (x and 0x7F or 0x80).toByte()
            x = x ushr 7
        }
        out += x.toByte()
        return out.toByteArray()
    }

    private fun len(field: Int, data: ByteArray) = varint((field shl 3 or 2).toLong()) + varint(data.size.toLong()) + data
    private fun num(field: Int, v: Long) = varint((field shl 3).toLong()) + varint(v)
    private fun packed(field: Int, vararg v: Int) = len(field, v.fold(ByteArray(0)) { a, x -> a + varint(x.toLong()) })

    @Test
    fun buildingTile() {
        val height = java.nio.ByteBuffer.allocate(8).order(java.nio.ByteOrder.LITTLE_ENDIAN).putDouble(20.0).array()
        // 10×10 squares: MoveTo (x, y), LineTo +10,0 / 0,+10 / -10,0 (zigzag), ClosePath
        fun square(x: Int, y: Int) = packed(2, 0, 0) + num(3, 3) +
            packed(4, 9, (x shl 1) xor (x shr 31), (y shl 1) xor (y shr 31), 26, 20, 0, 0, 20, 19, 0, 15)
        val features = len(2, square(0, 0)) + len(2, square(4080, 4080)) + len(2, square(-30, 100)) // last: centred outside
        val building = len(1, "building".toByteArray()) + features + len(3, "render_height".toByteArray()) +
            len(4, varint(3 shl 3 or 1) + height) + num(5, 4096)
        // a layer before it with fields to skip over
        val tile = len(3, len(1, "water".toByteArray()) + len(2, square(0, 0)) + num(5, 4096)) + len(3, building)
        val only = buildingLayer(tile)
        assertEquals(len(3, building).toList(), only.toList())
        val mesh = buildingMesh(only, 1.0)
        // per square: 4 walls of 4 vertices and 2 triangles, a roof of 4 vertices and 2 triangles
        assertEquals(2 * 20 * BUILDING_VERTEX_BYTES, mesh.vertices.capacity())
        assertEquals(2 * 30, mesh.indices.capacity())
        assertEquals(30, mesh.buckets[1]) // first square in bucket 0 (Morton order)
        assertEquals(30, mesh.buckets[255]) // second in the last one, bucket 255
        assertEquals(60, mesh.buckets[256])
        val roof = (20 - 1) * BUILDING_VERTEX_BYTES // a roof vertex: 20 m = 200 dm, normal up
        assertEquals(200, (mesh.vertices.get(roof + 8).toInt() and 0xFF) or (mesh.vertices.get(roof + 9).toInt() shl 8))
        assertEquals(127, mesh.vertices.get(roof + 14).toInt())
        val wall = BUILDING_VERTEX_BYTES // second vertex of the first wall: 10 units along it at 1 m a unit = 100 dm
        assertEquals(100, (mesh.vertices.get(wall + 10).toInt() and 0xFF) or (mesh.vertices.get(wall + 11).toInt() shl 8))
        assertEquals(0, buildingMesh(buildingLayer(len(3, len(1, "water".toByteArray()))), 1.0).buckets.last())
    }

    @Test
    fun nightRoads() {
        fun str(s: String) = len(1, s.toByteArray())
        // line from (100, 200) to (150, 200) at extent 512: MoveTo 1, LineTo 1 (zigzag deltas)
        fun road(vararg tags: Int) = len(2, packed(2, *tags) + num(3, 2) + packed(4, 9, 200, 400, 10, 100, 0))
        val transportation = str("transportation") + road(0, 0) + road(0, 0, 1, 1) + road(0, 2) +
            len(3, "class".toByteArray()) + len(3, "brunnel".toByteArray()) +
            len(4, str("primary")) + len(4, str("tunnel")) + len(4, str("rail")) + num(5, 512)
        val f = nightFeatures(len(3, transportation)).single() // the tunnel and the railway are unlit
        assertArrayEquals(floatArrayOf(800f, 1600f, 1200f, 1600f), f.parts.single(), 0f)
        assertFalse(f.closed)
        assertEquals(0.9f, f.weight, 0f)
        assertEquals(15f, f.widthM, 0f)
    }

    @Test
    fun mortonOrder() {
        assertEquals(1, morton(1, 0))
        assertEquals(2, morton(0, 1))
        assertEquals(15, morton(3, 3))
        assertEquals(255, morton(15, 15))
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

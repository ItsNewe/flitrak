package com.arca.flitrak

import java.nio.*
import kotlin.math.*

// 3D buildings from OpenMapTiles vector tiles (OpenFreeMap): footprints of the "building" layer extruded to their
// render_height. GL side is in EarthTiles

const val BUILDING_VERTEX_BYTES = 16
const val BUCKET_LEVELS = 4 // buildings sorted into 16×16 buckets (zoom 18 cells) of their zoom 14 tile, Morton order

/** Minimal protobuf reader over [b] from [i] to [end] */
class Pb(val b: ByteArray, var i: Int = 0, val end: Int = b.size) {
    fun more() = i < end

    fun varint(): Long {
        var r = 0L
        var s = 0
        while (true) {
            val c = b[i++].toInt() and 0xFF
            r = r or ((c and 0x7F).toLong() shl s)
            if (c < 0x80) return r
            s += 7
        }
    }

    fun skip(type: Int) {
        when (type) {
            0 -> varint()
            1 -> i += 8
            2 -> varint().toInt().let { i += it } // not i += varint(): that reads i before the length is consumed
            5 -> i += 4
            else -> error("protobuf wire type $type")
        }
    }

    fun sub(): Pb = varint().toInt().let { n -> Pb(b, i, i + n).also { i += n } }
    fun string() = sub().let { String(b, it.i, it.end - it.i) }

    fun packed(): IntArray {
        val p = sub()
        val out = Ints()
        while (p.more()) out += p.varint().toInt()
        return out.toArray()
    }
}

/** Growable int array: no boxing */
private class Ints(capacity: Int = 64) {
    var a = IntArray(capacity)
    var n = 0

    operator fun plusAssign(v: Int) {
        if (n == a.size) a = a.copyOf(max(8, n * 2))
        a[n++] = v
    }

    fun clear() {
        n = 0
    }

    fun toArray() = a.copyOf(n)
}

/** The "building" layer of a vector tile, as a one-layer tile: a fraction of the ~600 kB city tile, worth caching */
fun buildingLayer(tile: ByteArray): ByteArray {
    val t = Pb(tile)
    while (t.more()) {
        val k = t.varint().toInt()
        if (k != (3 shl 3 or 2)) {
            t.skip(k and 7)
            continue
        }
        val start = t.i
        val layer = t.sub()
        while (layer.more()) {
            val lk = layer.varint().toInt()
            if (lk == (1 shl 3 or 2)) {
                if (layer.string() == "building") return tile.copyOfRange(start - 1, layer.end) // tag byte 0x1A
            } else {
                layer.skip(lk and 7)
            }
        }
    }
    return ByteArray(0)
}

/** Signed area ×2 of ring [p] (first [n] x, y pairs); positive for MVT exterior rings (clockwise, y down) */
fun ringArea(p: IntArray, n: Int = p.size / 2): Long {
    var a = 0L
    for (i in 0 until n) {
        val j = (i + 1) % n
        a += p[2 * i].toLong() * p[2 * j + 1] - p[2 * j].toLong() * p[2 * i + 1]
    }
    return a
}

/**
 * Triangle indices of simple polygon [p] (first [n] x, y pairs) by ear clipping over a linked list, testing only reflex
 * vertices (the only ones that can lie in an ear); a fan past 1000 vertices or if stuck on a malformed ring
 */
fun earClip(p: IntArray, n: Int = p.size / 2): IntArray {
    if (n < 3) return IntArray(0)
    val out = IntArray(3 * (n - 2))
    var o = 0
    val prev = IntArray(n) { (it + n - 1) % n }
    val next = IntArray(n) { (it + 1) % n }
    val sign = if (ringArea(p, n) >= 0) 1L else -1L
    fun cross(a: Int, b: Int, c: Int) =
        ((p[2 * b] - p[2 * a]).toLong() * (p[2 * c + 1] - p[2 * b + 1]) - (p[2 * b + 1] - p[2 * a + 1]).toLong() * (p[2 * c] - p[2 * b])) * sign

    // on an edge counts as inside: a reflex vertex lying on the diagonal would leave a self-touching remainder
    fun inside(a: Int, b: Int, c: Int, q: Int) = cross(a, b, q) >= 0 && cross(b, c, q) >= 0 && cross(c, a, q) >= 0
    fun ear(b: Int): Boolean {
        val a = prev[b]
        val c = next[b]
        if (cross(a, b, c) <= 0) return false
        var q = next[c]
        while (q != a) {
            if (cross(prev[q], q, next[q]) <= 0 && inside(a, b, c, q)) return false
            q = next[q]
        }
        return true
    }
    var left = n
    var b = 0
    var stuck = 0
    while (left > 3 && n <= 1000 && stuck < left) {
        if (ear(b)) {
            val a = prev[b]
            val c = next[b]
            out[o++] = a
            out[o++] = b
            out[o++] = c
            next[a] = c
            prev[c] = a
            left--
            b = c
            stuck = 0
        } else {
            b = next[b]
            stuck++
        }
    }
    val first = b // the last triangle, or a fallback fan over what's left
    var v = next[first]
    while (next[v] != first) {
        out[o++] = first
        out[o++] = v
        out[o++] = next[v]
        v = next[v]
    }
    return out.copyOf(o)
}

/** Interleaves the bits of [x] and [y] (x even, y odd): quadtree cells in Morton order */
fun morton(x: Int, y: Int): Int {
    var r = 0
    for (i in 0 until 15) r = r or ((x shr i and 1) shl (2 * i)) or ((y shr i and 1) shl (2 * i + 1))
    return r
}

/**
 * GPU-ready buildings of a zoom 14 tile: [vertices] ([BUILDING_VERTEX_BYTES] each, native order) and triangle
 * [indices] sorted by bucket, bucket b's being indices [buckets] (b) until [buckets] (b + 1)
 */
class BuildingMesh(val vertices: ByteBuffer, val indices: IntBuffer, val buckets: IntArray)

/** Little-endian vertices that grow as needed */
private class Vertices {
    var b = ByteArray(16 * 1024)
    var n = 0

    private fun short(o: Int, v: Int) {
        b[o] = v.toByte()
        b[o + 1] = (v shr 8).toByte()
    }

    /**
     * [x], [y], [cx], [cy] in 4096-unit tile coordinates (centre c: where the ground height is read), [h] decimetres
     * above the ground, [u] decimetres along the wall, normal [nx] east, [ny] north, [nz] up; returns its index
     */
    fun add(x: Int, y: Int, cx: Int, cy: Int, h: Int, u: Int, nx: Float, ny: Float, nz: Float): Int {
        if ((n + 1) * BUILDING_VERTEX_BYTES > b.size) b = b.copyOf(b.size * 2)
        val o = n * BUILDING_VERTEX_BYTES
        // +4096: footprints reach a little past the tile edges, unsigned shorts can't go negative
        short(o, (x + 4096).coerceIn(0, 65535))
        short(o + 2, (y + 4096).coerceIn(0, 65535))
        short(o + 4, (cx + 4096).coerceIn(0, 65535))
        short(o + 6, (cy + 4096).coerceIn(0, 65535))
        short(o + 8, h.coerceIn(-32768, 32767))
        short(o + 10, u.coerceIn(-32768, 32767))
        b[o + 12] = (nx * 127).roundToInt().toByte()
        b[o + 13] = (ny * 127).roundToInt().toByte()
        b[o + 14] = (nz * 127).roundToInt().toByte()
        b[o + 15] = 0
        return n++
    }
}

/**
 * Walls and flat roofs of the buildings in vector [tile], one zoom 14 tile at [metresPerUnit] (4096 units a side).
 * Buildings centred outside the tile are left to the neighbour, which has them whole
 */
fun buildingMesh(tile: ByteArray, metresPerUnit: Double): BuildingMesh {
    val verts = Vertices()
    val bucketIdx = Array(1 shl (2 * BUCKET_LEVELS)) { Ints(0) } // triangles per bucket, merged in order at the end
    for (l in mvtLayers(tile)) {
        if (l.name != "building") continue
        val ring = Ints()
        for (f in l.features) feature(f, l.keys, l.values, 4096.0 / l.extent, metresPerUnit, ring, verts, bucketIdx)
    }
    val buckets = IntArray(bucketIdx.size + 1)
    for (i in bucketIdx.indices) buckets[i + 1] = buckets[i] + bucketIdx[i].n
    val indices = ByteBuffer.allocateDirect(max(buckets.last(), 1) * 4).order(ByteOrder.nativeOrder()).asIntBuffer()
    for (b in bucketIdx) indices.put(b.a, 0, b.n)
    indices.position(0)
    val vertices = ByteBuffer.allocateDirect(max(verts.n, 1) * BUILDING_VERTEX_BYTES).order(ByteOrder.nativeOrder())
    vertices.put(verts.b, 0, verts.n * BUILDING_VERTEX_BYTES).position(0)
    return BuildingMesh(vertices, indices, buckets)
}

/** Vector tile layer, its [features] still encoded */
class MvtLayer(val name: String, val extent: Int, val keys: List<String>, val values: List<Any?>, val features: List<Pb>)

/** Layers of vector [tile] */
fun mvtLayers(tile: ByteArray): List<MvtLayer> {
    val out = ArrayList<MvtLayer>()
    val t = Pb(tile)
    while (t.more()) {
        val k = t.varint().toInt()
        if (k != (3 shl 3 or 2)) {
            t.skip(k and 7)
            continue
        }
        val layer = t.sub()
        var name = ""
        var extent = 4096
        val keys = ArrayList<String>()
        val values = ArrayList<Any?>()
        val features = ArrayList<Pb>()
        while (layer.more()) {
            val lk = layer.varint().toInt()
            when (lk shr 3) {
                1 -> name = layer.string()
                2 -> features += layer.sub()
                3 -> keys += layer.string()
                4 -> values += value(layer.sub())
                5 -> extent = layer.varint().toInt()
                else -> layer.skip(lk and 7)
            }
        }
        out += MvtLayer(name, extent, keys, values, features)
    }
    return out
}

private fun value(p: Pb): Any? {
    var v: Any? = null
    while (p.more()) {
        val k = p.varint().toInt()
        v = when (k shr 3) {
            1 -> p.string()
            2 -> Float.fromBits((0..3).fold(0) { a, s -> a or ((p.b[p.i + s].toInt() and 0xFF) shl (8 * s)) }).also { p.i += 4 }
            3 -> Double.fromBits((0..7).fold(0L) { a, s -> a or ((p.b[p.i + s].toLong() and 0xFF) shl (8 * s)) }).also { p.i += 8 }
            4, 5 -> p.varint()
            6 -> p.varint().let { (it ushr 1) xor -(it and 1) }
            7 -> p.varint() != 0L
            else -> v.also { p.skip(k and 7) }
        }
    }
    return v
}

private fun feature(
    f: Pb, keys: List<String>, values: List<Any?>, scale: Double, metresPerUnit: Double,
    ring: Ints, verts: Vertices, buckets: Array<Ints>,
) {
    var tags = IntArray(0)
    var geom = IntArray(0)
    while (f.more()) {
        val k = f.varint().toInt()
        when (k shr 3) {
            2 -> tags = f.packed()
            4 -> geom = f.packed()
            else -> f.skip(k and 7)
        }
    }
    var height = 8.0 // metres, when OSM doesn't say
    var minHeight = 0.0
    for (i in 0 until tags.size - 1 step 2) {
        val v = values.getOrNull(tags[i + 1])
        when (keys.getOrNull(tags[i])) {
            "render_height" -> (v as? Number)?.let { height = it.toDouble() }
            "render_min_height" -> (v as? Number)?.let { minHeight = it.toDouble() }
            "hide_3d" -> if (v == true) return // a part drawn by another feature
        }
    }
    height = max(height, minHeight + 3)
    // sink the base a little where nothing is under it: on a slope the ground is lower on one side
    val base = if (minHeight > 0) (minHeight * 10).roundToInt() else -50
    val top = (height * 10).roundToInt()

    // geometry commands: MoveTo(1), LineTo(2) with zigzag deltas, ClosePath(7)
    var x = 0
    var y = 0
    var i = 0
    while (i < geom.size) {
        val cmd = geom[i] and 7
        val count = geom[i] ushr 3
        i++
        when (cmd) {
            1, 2 -> repeat(count) {
                x += (geom[i] ushr 1) xor -(geom[i] and 1)
                y += (geom[i + 1] ushr 1) xor -(geom[i + 1] and 1)
                i += 2
                if (cmd == 1) ring.clear()
                ring += (x * scale).roundToInt()
                ring += (y * scale).roundToInt()
            }
            7 -> extrude(ring.a, ring.n / 2, base, top, metresPerUnit, verts, buckets)
        }
    }
}

/** Walls and roof of one ring; holes (negative area) are skipped, so courtyards get roofed over */
private fun extrude(p: IntArray, n: Int, base: Int, top: Int, metresPerUnit: Double, verts: Vertices, buckets: Array<Ints>) {
    if (n < 3 || ringArea(p, n) <= 0) return // ponytail: holes skipped; earcut-style hole bridging if courtyards matter
    var sx = 0L
    var sy = 0L
    for (i in 0 until n) {
        sx += p[2 * i]
        sy += p[2 * i + 1]
    }
    val c = (sx / n).toInt()
    val d = (sy / n).toInt()
    if (c !in 0 until 4096 || d !in 0 until 4096) return // the neighbour tile draws it
    val cell = 4096 shr BUCKET_LEVELS
    val tri = buckets[morton(c / cell, d / cell)]
    for (i in 0 until n) {
        val j = (i + 1) % n
        val dx = (p[2 * j] - p[2 * i]).toFloat()
        val dy = (p[2 * j + 1] - p[2 * i + 1]).toFloat()
        val len = sqrt(dx * dx + dy * dy)
        if (len == 0f) continue
        // outward for a clockwise (y down) exterior ring: (dy, -dx); y down is south, so north = -y
        val e = dy / len
        val nn = dx / len
        val u = (len * metresPerUnit * 10).roundToInt() // decimetres along the wall: window bays
        val a0 = verts.add(p[2 * i], p[2 * i + 1], c, d, base, 0, e, nn, 0f)
        val b0 = verts.add(p[2 * j], p[2 * j + 1], c, d, base, u, e, nn, 0f)
        val b1 = verts.add(p[2 * j], p[2 * j + 1], c, d, top, u, e, nn, 0f)
        val a1 = verts.add(p[2 * i], p[2 * i + 1], c, d, top, 0, e, nn, 0f)
        tri += a0; tri += b0; tri += b1
        tri += a0; tri += b1; tri += a1
    }
    val roof = verts.n
    for (k in 0 until n) verts.add(p[2 * k], p[2 * k + 1], c, d, top, 0, 0f, 0f, 1f)
    for (v in earClip(p, n)) tri += roof + v
}

package com.arca.flitrak

import android.content.res.AssetManager
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Generic aircraft model, [scale] relative to SMALL. [code] as written by tools/aircraft_db.py */
enum class Kind(val label: String, val scale: Float) {
    LIGHT("Light aircraft", 0.7f),
    SMALL("Airliner / jet", 1f),
    BIG("Wide-body", 1.35f),
    HELI("Helicopter", 0.65f),
    GLIDER("Glider", 0.7f);

    val code get() = ordinal + 1
}

/** icao24 to [Kind] from assets/kinds.bin: sorted ints (icao24 shl 3 or code) */
class KindDb(private val table: IntArray) {
    fun lookup(icao24: Int): Kind? {
        val i = table.binarySearch(icao24 shl 3 or 7).let { if (it >= 0) it else -it - 2 }
        val v = table.getOrNull(i) ?: return null
        return if (v ushr 3 == icao24) Kind.entries.getOrNull((v and 7) - 1) else null
    }

    companion object {
        fun load(assets: AssetManager): KindDb {
            val bytes = assets.open("kinds.bin").use { it.readBytes() }
            return KindDb(IntArray(bytes.size / 4).also { ByteBuffer.wrap(bytes).asIntBuffer().get(it) })
        }
    }
}

/** null for things not worth drawing (surface vehicles, obstacles) */
fun kindOf(a: Aircraft, db: KindDb?): Kind? {
    if (a.category in 16..20) return null
    a.icao24.toIntOrNull(16)?.let { db?.lookup(it) }?.let { return it }
    return when (a.category) {
        2, 10, 11, 12, 14 -> Kind.LIGHT
        3, 4, 5, 7, 15 -> Kind.SMALL
        6 -> Kind.BIG
        8 -> Kind.HELI
        9 -> Kind.GLIDER
        // speed/altitude guess for the ~14% of traffic missing from the DB
        else -> if ((a.velocity ?: 0.0) < 75 && (a.baroAlt ?: 0.0) < 4500) Kind.LIGHT else Kind.SMALL
    }
}

private class V(val x: Float, val y: Float, val z: Float) {
    operator fun minus(o: V) = V(x - o.x, y - o.y, z - o.z)
    fun flipZ() = V(x, y, -z)
}

/** Low-poly mesh: non-indexed triangles, 6 floats per vertex (position, flat normal). 1 unit long, nose +x, y up */
private class MeshBuilder {
    val out = ArrayList<Float>()

    fun tri(a: V, b: V, c: V) {
        val u = b - a
        val w = c - a
        val n = V(u.y * w.z - u.z * w.y, u.z * w.x - u.x * w.z, u.x * w.y - u.y * w.x)
        val l = sqrt(n.x * n.x + n.y * n.y + n.z * n.z)
        if (l < 1e-9f) return // degenerate, e.g. at a cone tip
        for (p in listOf(a, b, c)) out += listOf(p.x, p.y, p.z, n.x / l, n.y / l, n.z / l)
    }

    fun quad(a: V, b: V, c: V, d: V) {
        tri(a, b, c)
        tri(a, c, d)
    }

    /** Body of revolution along x: rings of (x, radius), hexagonal, centred at [y], [z] */
    fun loft(vararg rings: Pair<Float, Float>, y: Float = 0f, z: Float = 0f, sides: Int = 6) {
        fun at(r: Pair<Float, Float>, j: Int) = (2 * PI * j / sides).let {
            V(r.first, y + r.second * cos(it).toFloat(), z + r.second * sin(it).toFloat())
        }
        for (i in 0 until rings.size - 1) for (j in 0 until sides) {
            quad(at(rings[i], j), at(rings[i + 1], j), at(rings[i + 1], j + 1), at(rings[i], j + 1))
        }
    }

    /**
     * Flat plate from 4 corners (wings, tails, blades): thickness never shows at a few dozen pixels, culling is off
     * and lighting two-sided. Mirrored across z = 0 when [mirror]
     */
    fun plate(a: V, b: V, c: V, d: V, mirror: Boolean = true) {
        quad(a, b, c, d)
        if (mirror) plate(a.flipZ(), b.flipZ(), c.flipZ(), d.flipZ(), false)
    }

    fun airliner(r: Float, span: Float, engines: List<Float>) {
        loft(0.5f to 0f, 0.45f to r * 0.7f, 0.38f to r, -0.28f to r, -0.44f to r * 0.5f, -0.5f to 0f)
        val wy = -r * 0.4f
        plate(V(0.1f, wy, 0f), V(-0.14f, wy + 0.02f, span), V(-0.2f, wy + 0.02f, span), V(-0.12f, wy, 0f))
        for (ez in engines) for (s in listOf(1f, -1f)) {
            loft(0.16f - ez * 0.3f to 0f, 0.14f - ez * 0.3f to r * 0.45f, 0.02f - ez * 0.3f to r * 0.45f, -ez * 0.3f to 0f, y = wy - r * 0.45f, z = ez * s, sides = 4)
        }
        plate(V(-0.36f, r * 0.2f, 0f), V(-0.46f, r * 0.3f, span * 0.35f), V(-0.5f, r * 0.3f, span * 0.35f), V(-0.48f, r * 0.2f, 0f))
        plate(V(-0.32f, r * 0.6f, 0f), V(-0.44f, r + 0.15f, 0f), V(-0.5f, r + 0.15f, 0f), V(-0.49f, r * 0.4f, 0f), false)
    }
}

/** 6-triangle silhouette for aircraft only a few pixels long, whatever their kind: flat, plus a fin for side views */
val FAR_MESH: FloatArray by lazy {
    MeshBuilder().apply {
        quad(V(0.5f, 0f, 0f), V(0f, 0f, 0.05f), V(-0.5f, 0f, 0f), V(0f, 0f, -0.05f)) // fuselage
        quad(V(0.1f, 0f, 0f), V(-0.2f, 0f, 0.5f), V(-0.25f, 0f, 0f), V(-0.2f, 0f, -0.5f)) // wings
        tri(V(-0.38f, 0f, 0f), V(-0.5f, 0f, 0.18f), V(-0.5f, 0f, -0.18f)) // tail
        tri(V(-0.3f, 0f, 0f), V(-0.5f, 0.2f, 0f), V(-0.5f, 0f, 0f)) // fin
    }.out.toFloatArray()
}

/** Mesh per kind, see [MeshBuilder] */
val MESHES: Map<Kind, FloatArray> by lazy {
    Kind.entries.associateWith { kind ->
        MeshBuilder().apply {
            when (kind) {
                Kind.SMALL -> airliner(0.055f, 0.46f, listOf(0.17f))
                Kind.BIG -> airliner(0.07f, 0.52f, listOf(0.17f, 0.32f))
                Kind.LIGHT -> {
                    loft(0.5f to 0.02f, 0.42f to 0.07f, 0.1f to 0.08f, -0.5f to 0.015f, sides = 4)
                    plate(V(0.18f, 0.07f, 0f), V(0.16f, 0.07f, 0.55f), V(0.02f, 0.07f, 0.55f), V(0f, 0.07f, 0f))
                    plate(V(-0.36f, 0.02f, 0f), V(-0.38f, 0.02f, 0.18f), V(-0.5f, 0.02f, 0.18f), V(-0.5f, 0.02f, 0f))
                    plate(V(-0.34f, 0.04f, 0f), V(-0.46f, 0.18f, 0f), V(-0.52f, 0.18f, 0f), V(-0.5f, 0.02f, 0f), false)
                }
                Kind.HELI -> {
                    loft(0.4f to 0f, 0.32f to 0.1f, 0.05f to 0.12f, -0.15f to 0.06f, -0.2f to 0f)
                    loft(-0.1f to 0.025f, -0.5f to 0.015f, y = 0.04f, sides = 4)
                    plate(V(-0.42f, 0.04f, 0f), V(-0.48f, 0.16f, 0f), V(-0.52f, 0.16f, 0f), V(-0.5f, 0.04f, 0f), false)
                    plate(V(0.5f, 0.16f, -0.025f), V(0.5f, 0.16f, 0.025f), V(-0.5f, 0.16f, 0.025f), V(-0.5f, 0.16f, -0.025f), false)
                    plate(V(-0.025f, 0.16f, 0.5f), V(0.025f, 0.16f, 0.5f), V(0.025f, 0.16f, -0.5f), V(-0.025f, 0.16f, -0.5f), false)
                }
                Kind.GLIDER -> {
                    loft(0.5f to 0f, 0.4f to 0.04f, 0.2f to 0.045f, -0.5f to 0.012f)
                    plate(V(0.18f, 0.02f, 0f), V(0.12f, 0.03f, 0.9f), V(0.07f, 0.03f, 0.9f), V(0.04f, 0.02f, 0f))
                    plate(V(-0.42f, 0.03f, 0f), V(-0.48f, 0.16f, 0f), V(-0.52f, 0.16f, 0f), V(-0.5f, 0.01f, 0f), false)
                    plate(V(-0.45f, 0.16f, 0f), V(-0.47f, 0.16f, 0.16f), V(-0.52f, 0.16f, 0.16f), V(-0.52f, 0.16f, 0f))
                }
            }
        }.out.toFloatArray()
    }
}

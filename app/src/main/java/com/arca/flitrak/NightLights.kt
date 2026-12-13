package com.arca.flitrak

import android.graphics.*
import java.io.*
import kotlin.math.*

// City lights past VIIRS' zoom 8 (~500 m, no finer free source): OpenMapTiles roads, urban land use and buildings
// (OpenFreeMap) drawn as a light mask, times the VIIRS radiance there so unlit roads stay dark. GL side is in EarthTiles

// calibration knobs, the z8 → z9 brightness step being the one to watch; after changing any, rename EarthTiles'
// "night-osm" cache folder, which holds tiles drawn with the old values
private const val BASE = 0.15f // share of VIIRS kept where OSM has nothing lit
private const val GAIN = 1.3f
private const val GLOW = 0.3f // road halo brightness, 3× the road's width
private const val DARK = 0.15f // VIIRS luminance under which a tile is left unlit: no vector tile fetched
private const val LANDUSE = 0.08f
private const val BUILDING = 0.2f
private const val TILE = 256

// road class: width m, brightness; the rest (rail, path, track, ferry…) unlit
private val ROADS = mapOf(
    "motorway" to (25f to 1f), "trunk" to (20f to 1f), "primary" to (15f to 0.9f), "secondary" to (12f to 0.85f),
    "tertiary" to (10f to 0.75f), "minor" to (8f to 0.6f), "service" to (5f to 0.4f),
)
private val URBAN = setOf("residential", "commercial", "industrial", "retail")

/** Lines or polygon rings in 0..4096 tile units, [weight] their brightness, [widthM] a road's width */
class NightFeature(val parts: List<FloatArray>, val closed: Boolean, val weight: Float, val widthM: Float)

/** Lit features of vector [tile]: roads above ground, urban land use, buildings */
fun nightFeatures(tile: ByteArray): List<NightFeature> {
    val out = ArrayList<NightFeature>()
    for (l in mvtLayers(tile)) {
        if (l.name != "transportation" && l.name != "landuse" && l.name != "building") continue
        for (f in l.features) {
            var tags = IntArray(0)
            var type = 0
            var geom = IntArray(0)
            while (f.more()) {
                val k = f.varint().toInt()
                when (k shr 3) {
                    2 -> tags = f.packed()
                    3 -> type = f.varint().toInt()
                    4 -> geom = f.packed()
                    else -> f.skip(k and 7)
                }
            }
            fun tag(key: String): Any? {
                for (i in 0 until tags.size - 1 step 2) if (l.keys.getOrNull(tags[i]) == key) return l.values.getOrNull(tags[i + 1])
                return null
            }
            val (width, weight) = when (l.name) {
                "building" -> 0f to BUILDING
                "landuse" -> if (tag("class") in URBAN) 0f to LANDUSE else continue
                else -> if (tag("brunnel") == "tunnel") continue else ROADS[tag("class")] ?: continue
            }
            if (type != (if (width > 0) 2 else 3)) continue // roads as lines, areas as polygons
            out += NightFeature(parts(geom, 4096f / l.extent), type == 3, weight, width)
        }
    }
    return out
}

/** Geometry commands, MoveTo (1) then LineTo (2) with zigzag deltas, to one point array per line or ring */
private fun parts(geom: IntArray, scale: Float): List<FloatArray> {
    val out = ArrayList<FloatArray>()
    var x = 0
    var y = 0
    var i = 0
    while (i < geom.size) {
        val cmd = geom[i] and 7
        val count = geom[i] ushr 3
        i++
        if (cmd != 1 && cmd != 2) continue // ClosePath: rings are closed when drawn
        val p = if (cmd == 2) FloatArray(2 * count + 2).also { out += it; it[0] = x * scale; it[1] = y * scale } else null
        for (c in 1..count) {
            x += (geom[i] ushr 1) xor -(geom[i] and 1)
            y += (geom[i + 1] ushr 1) xor -(geom[i + 1] and 1)
            i += 2
            if (p != null) {
                p[2 * c] = x * scale
                p[2 * c + 1] = y * scale
            }
        }
    }
    return out
}

/** Luminance 0..1 as the shaders weigh it */
private fun lum(c: Int) = (0.3f * (c shr 16 and 0xFF) + 0.5f * (c shr 8 and 0xFF) + 0.2f * (c and 0xFF)) / 255

/**
 * Grey PNG of a night tile: [viirs] (the tile's area, 256²) times a light mask of the [vector] tile's features,
 * [metresPerPx] at the tile's latitude. A tile dark in VIIRS skips the vector tile
 */
fun nightTile(viirs: Bitmap, metresPerPx: Double, vector: () -> ByteArray): ByteArray {
    val v = IntArray(TILE * TILE).also { viirs.getPixels(it, 0, TILE, 0, 0, TILE, TILE) }
    val bmp = Bitmap.createBitmap(TILE, TILE, Bitmap.Config.ARGB_8888)
    bmp.eraseColor(Color.BLACK) // opaque, so adding keeps grey levels as they are
    if (v.any { lum(it) >= DARK }) {
        val canvas = Canvas(bmp)
        canvas.scale(TILE / 4096f, TILE / 4096f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            xfermode = PorterDuffXfermode(PorterDuff.Mode.ADD) // overlaps add up
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        fun grey(w: Float) = (w.coerceIn(0f, 1f) * 255).roundToInt().let { Color.rgb(it, it, it) }
        val path = Path()
        for (f in nightFeatures(vector())) {
            path.rewind()
            for (p in f.parts) {
                path.moveTo(p[0], p[1])
                for (i in 2 until p.size step 2) path.lineTo(p[i], p[i + 1])
                if (f.closed) path.close()
            }
            if (f.closed) {
                paint.style = Paint.Style.FILL
                paint.color = grey(f.weight)
                canvas.drawPath(path, paint)
            } else {
                paint.style = Paint.Style.STROKE
                val w = max(f.widthM / metresPerPx, 1.0).toFloat() * 4096 / TILE // under a pixel still shows as one
                paint.strokeWidth = 3 * w
                paint.color = grey(f.weight * GLOW)
                canvas.drawPath(path, paint)
                paint.strokeWidth = w
                paint.color = grey(f.weight)
                canvas.drawPath(path, paint)
            }
        }
    }
    val m = IntArray(TILE * TILE).also { bmp.getPixels(it, 0, TILE, 0, 0, TILE, TILE) }
    for (i in m.indices) {
        val g = (lum(v[i]) * GAIN * (BASE + (m[i] and 0xFF) / 255f) * 255).roundToInt().coerceAtMost(255)
        m[i] = Color.rgb(g, g, g)
    }
    bmp.setPixels(m, 0, TILE, 0, 0, TILE, TILE)
    return ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.PNG, 0, it) }.toByteArray().also { bmp.recycle() }
}

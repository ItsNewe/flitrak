package com.arca.flitrak

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.opengl.GLES30.*
import android.opengl.GLUtils
import android.util.Half
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.tan
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sinh
import kotlin.math.sqrt

/** Web Mercator y (0 = north edge, 1 = south) to latitude */
fun yToLat(y: Double) = Math.toDegrees(atan(sinh(PI * (1 - 2 * y))))

/** Latitude to Web Mercator y, inverse of [yToLat] */
fun latToY(lat: Double) = Math.toRadians(lat.coerceIn(-85.05, 85.05)).let { (1 - ln(tan(it) + 1 / cos(it)) / PI) / 2 }

/** Bilinear sample of an n×n row-major grid at u, v in 0..1 */
fun sampleGrid(g: FloatArray, n: Int, u: Double, v: Double): Double {
    val gx = u.coerceIn(0.0, 1.0) * (n - 1)
    val gy = v.coerceIn(0.0, 1.0) * (n - 1)
    val i = gx.toInt().coerceAtMost(n - 2)
    val j = gy.toInt().coerceAtMost(n - 2)
    val tx = gx - i
    val ty = gy - j
    return (g[j * n + i] * (1 - tx) + g[j * n + i + 1] * tx) * (1 - ty) + (g[(j + 1) * n + i] * (1 - tx) + g[(j + 1) * n + i + 1] * tx) * ty
}

private const val GIBS = "https://gibs.earthdata.nasa.gov/wmts/epsg3857/best"
private const val DAY = 0
private const val NIGHT = 1
private const val HEIGHT = 2

// Esri World Imagery (~0.5-1 m/px in cities) only close up: the free tier is 2M tiles a month, and the wide views an
// all-day auto-tracking TV shows would use that up; Sentinel-2 cloudless covers those
private const val ESRI_FROM_ZOOM = 13
private const val ESRI_MAX_ZOOM = 18

/**
 * Tile URL per layer: day imagery from Esri close up, else Sentinel-2 cloudless (EOX, ~10 m/px at zoom 14,
 * CC BY-NC-SA); NASA GIBS city lights (~600 m/px is plenty); AWS Terrain Tiles elevation (Terrarium)
 */
private fun url(layer: Int, z: Int, x: Int, y: Int) = when {
    layer == DAY && esri(z) ->
        "https://ibasemaps-api.arcgis.com/arcgis/rest/services/World_Imagery/MapServer/tile/$z/$y/$x?token=${BuildConfig.ARCGIS_KEY}"
    layer == DAY -> "https://tiles.maps.eox.at/wmts/1.0.0/s2cloudless-2024_3857/default/g/$z/$y/$x.jpg"
    layer == NIGHT -> "$GIBS/VIIRS_CityLights_2012/default/GoogleMapsCompatible_Level8/$z/$y/$x.jpeg"
    else -> "https://s3.amazonaws.com/elevation-tiles-prod/terrarium/$z/$x/$y.png"
}
private const val GRID = 16 // quads per tile side, heights sampled at the (GRID+1)² vertices
// disk cache folder per layer, named after source and stored format: renaming one drops its old files
private val CACHE_DIRS = arrayOf("s2cloudless-2024", "citylights-2012", "terrarium-h${GRID + 1}", "esri-world-imagery")

@Volatile private var esriOff = false // after a 4xx (quota used up, bad key): Sentinel-2 for the rest of the session

private fun esri(z: Int) = z >= ESRI_FROM_ZOOM && BuildConfig.ARCGIS_KEY.isNotEmpty() && !esriOff

private fun cacheDir(layer: Int, z: Int) = if (layer == DAY && esri(z)) CACHE_DIRS[3] else CACHE_DIRS[layer]

private fun maxZoom(layer: Int) = if (layer == DAY && esri(ESRI_MAX_ZOOM)) ESRI_MAX_ZOOM else MAX_ZOOM[layer]
private val MIN_ZOOM = intArrayOf(0, 0, 5) // relief is invisible from further out
private val MAX_ZOOM = intArrayOf(14, 8, 14) // past these, the ancestor's texture is magnified
private val MAX_TEXTURES = intArrayOf(320, 96, 1024) // RGB565 + mipmaps ~171 kB each, heights 578 B
private const val MAX_Z = ESRI_MAX_ZOOM // geometry
private const val TILE_PX = 256 // split a tile once it covers more screen pixels than its texture has
private const val MAX_LOADING = 24
const val MAX_EXAGGERATION = 2.0 // of the relief from afar, see GlobeRenderer
private const val MAX_RELIEF_KM = 8.85 * MAX_EXAGGERATION // Everest: culling bounds must reach this high
private val RELIEF_HORIZON = acos(R_KM / (R_KM + MAX_RELIEF_KM)) // how far past the horizon peaks still show
private const val BASE_ZOOM = 5 // always fetched first: a few dozen tiles give every view a blurry but complete cover
private const val CACHE_MAX = 300L shl 20 // bytes on disk, trimmed to 3/4 when exceeded

private val VS = """#version 300 es
layout(location = 0) in vec3 aST; // s, t within the tile, 1 = skirt
uniform mat4 uVP;
uniform vec4 uTile; // Mercator x0, y0, size, skirt depth km
uniform vec4 uHeightUv; // scale xy, offset zw into an ancestor's height grid
uniform float uExag; // relief exaggeration
uniform sampler2D uHeight; // km at the grid vertices, at texel centres
out vec2 vUv;
out vec3 vPos;
const float PI = 3.14159265;
void main() {
    vec2 m = uTile.xy + aST.xy * uTile.z;
    float lat = m.y <= 0.0 ? PI / 2.0 : m.y >= 1.0 ? -PI / 2.0 : atan(sinh(PI * (1.0 - 2.0 * m.y))); // poles fill the caps
    float lon = m.x * 2.0 * PI - PI;
    vec2 a = aST.xy * uHeightUv.xy + uHeightUv.zw;
    float h = texture(uHeight, (a * ${GRID}.0 + 0.5) / ${GRID + 1}.0).r;
    vPos = (6371.0 + h * uExag - aST.z * uTile.w) * vec3(cos(lat) * sin(lon), sin(lat), cos(lat) * cos(lon));
    vUv = aST.xy;
    gl_Position = uVP * vec4(vPos, 1.0);
}"""

private val FS = """#version 300 es
precision highp float;
uniform sampler2D uDay;
uniform sampler2D uNight;
uniform vec4 uDayUv;   // scale xy, offset zw into an ancestor tile
uniform vec4 uNightUv;
uniform vec3 uSun;
uniform vec3 uEye;
in vec2 vUv;
in vec3 vPos;
out vec4 o;
void main() {
    vec3 n = normalize(vPos);
    float s = dot(n, uSun); // sine of the sun's elevation
    vec3 c = texture(uDay, vUv * uDayUv.xy + uDayUv.zw).rgb * mix(0.07, 1.0, smoothstep(-0.08, 0.08, s));
    // power curve keeps city cores, drops the diffuse glow that blurs into blobs when magnified
    float lights = pow(dot(texture(uNight, vUv * uNightUv.xy + uNightUv.zw).rgb, vec3(0.3, 0.5, 0.2)), 1.8) * 1.3;
    c += vec3(1.0, 0.78, 0.45) * lights * (1.0 - smoothstep(-0.1, 0.0, s)); // on after sunset, full by ~-6 deg
    c += vec3(1.0, 0.45, 0.15) * 0.22 * (1.0 - smoothstep(0.0, 0.06, abs(s))); // day/night boundary
    float rim = pow(1.0 - max(dot(n, normalize(uEye - vPos)), 0.0), 4.0);
    c += vec3(0.3, 0.55, 1.0) * rim * (0.15 + 0.85 * smoothstep(-0.2, 0.2, s)); // atmosphere
    o = vec4(c, 1.0);
}"""

/** Terrarium PNG (m = R·256 + G + B/256 − 32768) to km at the tile's (GRID+1)² vertices, as half floats; sea floor = 0 */
private fun heights(bmp: Bitmap): ShortArray {
    val px = IntArray(bmp.width * bmp.height).also { bmp.getPixels(it, 0, bmp.width, 0, 0, bmp.width, bmp.height) }
    return ShortArray((GRID + 1) * (GRID + 1)) {
        // the edge vertex takes the last pixel: neighbours differ by one pixel, the skirts hide that
        val c = px[(it / (GRID + 1)) * (bmp.height - 1) / GRID * bmp.width + (it % (GRID + 1)) * (bmp.width - 1) / GRID]
        val m = ((c shr 16) and 0xFF) * 256 + ((c shr 8) and 0xFF) + (c and 0xFF) / 256f - 32768
        Half.toHalf(max(0f, m) / 1000)
    }
}

/** GL texture of a tile, [frame] it was last drawn in */
private class Tex(val id: Int, var frame: Int)

/** Globe surface from Mercator tiles: quadtree LOD, imagery + elevation textures in LRUs, disk cache. GL thread except loads */
class EarthTiles(private val cacheDir: File) {
    private var frame = 0
    // LRU per layer; past the cap it only evicts textures not drawn this frame, else visible tiles would evict
    // each other every frame and flicker between sharp and blurry
    private val textures = Array(3) { layer ->
        object : LinkedHashMap<Long, Tex>(256, 0.75f, true) {
            override fun removeEldestEntry(e: MutableMap.MutableEntry<Long, Tex>) =
                (size > MAX_TEXTURES[layer] && e.value.frame != frame).also { if (it) glDeleteTextures(1, intArrayOf(e.value.id), 0) }
        }
    }
    private val loading = ConcurrentHashMap.newKeySet<Long>()
    private val retryAt = ConcurrentHashMap<Long, Long>()
    private val ready = ConcurrentLinkedQueue<Pair<Long, Any>>() // Bitmap or ShortArray of heights
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(8))
    private val wanted = ArrayList<Pair<Double, Long>>() // missing tiles seen this frame: distance km, key
    private val downloads = java.util.concurrent.atomic.AtomicInteger()
    // per tile: 9 sample points xyz, centre unit vector, angular radius, width km; static, so computed once
    private val geo = HashMap<Long, DoubleArray>()

    private var prog = 0
    private var vao = 0
    private var indices = 0
    private val fallback = IntArray(3)
    private var uTile = 0
    private val uUv = IntArray(3)
    // height grids kept on the CPU too, for the camera to stay above the terrain; 1 kB each
    private val grids = object : LinkedHashMap<Long, FloatArray>(256, 0.75f, true) {
        override fun removeEldestEntry(e: MutableMap.MutableEntry<Long, FloatArray>) = size > 512
    }

    // per frame
    private lateinit var vp: FloatArray
    private var eye = DoubleArray(3)
    private val eyeDir = DoubleArray(3)
    private var horizon = 0.0
    private var focal = 0.0
    private var sun = FloatArray(3)
    private var halfW = 1.0
    private var halfH = 1.0
    var drawn = 0 // tiles last frame, for the debug log
    var uploads = 0 // since the last debug log

    init {
        scope.launch { trimCache() }
    }

    /** (Re)creates GL objects for a new context */
    fun init() {
        textures.forEach { it.clear() } // ids died with the old context
        loading.clear()
        prog = program(VS, FS)
        uTile = glGetUniformLocation(prog, "uTile")
        uUv[DAY] = glGetUniformLocation(prog, "uDayUv")
        uUv[NIGHT] = glGetUniformLocation(prog, "uNightUv")
        uUv[HEIGHT] = glGetUniformLocation(prog, "uHeightUv")
        glUseProgram(prog)
        glUniform1i(glGetUniformLocation(prog, "uDay"), DAY)
        glUniform1i(glGetUniformLocation(prog, "uNight"), NIGHT)
        glUniform1i(glGetUniformLocation(prog, "uHeight"), HEIGHT)
        glPixelStorei(GL_UNPACK_ALIGNMENT, 1) // height rows are 34 bytes

        // (GRID+1)² grid then a skirt ring hanging below the border, hiding cracks between LOD levels
        val v = ArrayList<Float>()
        for (j in 0..GRID) for (i in 0..GRID) v += listOf(i.toFloat() / GRID, j.toFloat() / GRID, 0f)
        val border = (0 until GRID).map { it to 0 } + (0 until GRID).map { GRID to it } +
            (GRID downTo 1).map { it to GRID } + (GRID downTo 1).map { 0 to it }
        border.forEach { (i, j) -> v += listOf(i.toFloat() / GRID, j.toFloat() / GRID, 1f) }
        val idx = ArrayList<Int>()
        fun at(i: Int, j: Int) = j * (GRID + 1) + i
        for (j in 0 until GRID) for (i in 0 until GRID) {
            idx += listOf(at(i, j), at(i, j + 1), at(i + 1, j), at(i + 1, j), at(i, j + 1), at(i + 1, j + 1))
        }
        val base = (GRID + 1) * (GRID + 1)
        border.indices.forEach { k ->
            val k2 = (k + 1) % border.size
            val a = border[k].let { (i, j) -> at(i, j) }
            val b = border[k2].let { (i, j) -> at(i, j) }
            idx += listOf(a, b, base + k2, a, base + k2, base + k)
        }
        indices = idx.size
        vao = gen(::glGenVertexArrays)
        glBindVertexArray(vao)
        glBindBuffer(GL_ARRAY_BUFFER, gen(::glGenBuffers))
        glBufferData(GL_ARRAY_BUFFER, v.size * 4, floats(v.size).put(v.toFloatArray()).position(0), GL_STATIC_DRAW)
        glEnableVertexAttribArray(0)
        glVertexAttribPointer(0, 3, GL_FLOAT, false, 12, 0)
        glBindBuffer(GL_ELEMENT_ARRAY_BUFFER, gen(::glGenBuffers))
        val ib = ByteBuffer.allocateDirect(idx.size * 2).order(ByteOrder.nativeOrder()).asShortBuffer()
        idx.forEach { ib.put(it.toShort()) }
        glBufferData(GL_ELEMENT_ARRAY_BUFFER, idx.size * 2, ib.position(0), GL_STATIC_DRAW)
        glBindVertexArray(0)

        // shown until a tile or one of its ancestors is loaded: deep ocean by day, dark by night, flat
        fallback[DAY] = texture(Bitmap.createBitmap(intArrayOf(0xFF0A2A5A.toInt()), 1, 1, Bitmap.Config.RGB_565), false)
        fallback[NIGHT] = texture(Bitmap.createBitmap(intArrayOf(0xFF000000.toInt()), 1, 1, Bitmap.Config.RGB_565), false)
        fallback[HEIGHT] = heightTexture(ShortArray(1), 1)
    }

    private fun texture(bmp: Bitmap, mipmap: Boolean): Int {
        val id = gen(::glGenTextures)
        glBindTexture(GL_TEXTURE_2D, id)
        GLUtils.texImage2D(GL_TEXTURE_2D, 0, bmp, 0)
        if (mipmap) glGenerateMipmap(GL_TEXTURE_2D)
        params(if (mipmap) GL_LINEAR_MIPMAP_NEAREST else GL_LINEAR)
        bmp.recycle()
        return id
    }

    private fun heightTexture(h: ShortArray, size: Int): Int {
        val id = gen(::glGenTextures)
        glBindTexture(GL_TEXTURE_2D, id)
        val buf = ByteBuffer.allocateDirect(h.size * 2).order(ByteOrder.nativeOrder()).asShortBuffer().put(h).position(0)
        glTexImage2D(GL_TEXTURE_2D, 0, GL_R16F, size, size, 0, GL_RED, GL_HALF_FLOAT, buf)
        params(GL_LINEAR)
        return id
    }

    private fun params(min: Int) {
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MIN_FILTER, min)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_MAG_FILTER, GL_LINEAR)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_S, GL_CLAMP_TO_EDGE)
        glTexParameteri(GL_TEXTURE_2D, GL_TEXTURE_WRAP_T, GL_CLAMP_TO_EDGE)
    }

    /** Terrain height in km (not exaggerated) at lat, lon from the finest loaded grid, 0 when none is */
    fun heightAt(lat: Double, lon: Double): Double {
        val mx = (wrap(lon) + 180) / 360
        val my = latToY(lat)
        for (z in MAX_ZOOM[HEIGHT] downTo MIN_ZOOM[HEIGHT]) {
            val n = 1 shl z
            val x = (mx * n).toInt().coerceIn(0, n - 1)
            val y = (my * n).toInt().coerceIn(0, n - 1)
            val g = grids[key(HEIGHT, z, x, y)] ?: continue
            return sampleGrid(g, GRID + 1, mx * n - x, my * n - y)
        }
        return 0.0
    }

    fun draw(vp: FloatArray, eye: DoubleArray, sun: FloatArray, focal: Double, width: Int, height: Int, exag: Double) {
        repeat(4) { // spread uploads over frames
            val (key, data) = ready.poll() ?: return@repeat
            val layer = (key shr 56).toInt()
            textures[layer][key] = Tex(if (data is Bitmap) texture(data, true) else heightTexture(data as ShortArray, GRID + 1), frame)
            if (data is ShortArray) grids[key] = FloatArray(data.size) { Half.toFloat(data[it]) }
            uploads++
            loading.remove(key)
        }
        frame++ // after the uploads: their evictions spare what the last frame drew
        this.vp = vp
        this.eye = eye
        this.focal = focal
        this.sun = sun
        halfW = width / 2.0
        halfH = height / 2.0
        val r = sqrt(eye[0] * eye[0] + eye[1] * eye[1] + eye[2] * eye[2])
        for (i in 0..2) eyeDir[i] = eye[i] / r
        horizon = acos(min(1.0, R_KM / r))
        if (geo.size > 8192) geo.clear()

        glUseProgram(prog)
        glUniformMatrix4fv(glGetUniformLocation(prog, "uVP"), 1, false, vp, 0)
        glUniform3fv(glGetUniformLocation(prog, "uSun"), 1, sun, 0)
        glUniform3f(glGetUniformLocation(prog, "uEye"), eye[0].toFloat(), eye[1].toFloat(), eye[2].toFloat())
        glUniform1f(glGetUniformLocation(prog, "uExag"), exag.toFloat())
        glBindVertexArray(vao)
        drawn = 0
        for (x in 0..3) for (y in 0..3) visit(2, x, y) // from zoom 2: a smooth enough silhouette
        glBindVertexArray(0)
        // nearest first, so the view sharpens where the eye is
        wanted.sortBy { it.first }
        for ((_, key) in wanted) if (loading.size < MAX_LOADING) request(key)
        wanted.clear()
    }

    private fun geometry(z: Int, x: Int, y: Int): DoubleArray {
        val n = 1 shl z
        val g = DoubleArray(32)
        val cLat = yToLat((y + 0.5) / n)
        val cLon = (x + 0.5) / n * 360 - 180
        val s = DoubleArray(3)
        for (i in 0..2) for (j in 0..2) {
            val lat = when {
                y == 0 && j == 0 -> 90.0
                y == n - 1 && j == 2 -> -90.0
                else -> yToLat((y + j / 2.0) / n)
            }
            val lon = (x + i / 2.0) / n * 360 - 180
            g[30] = max(g[30], gcRad(cLat, cLon, lat, lon))
            xyz(lat, lon, R_KM, s)
            s.copyInto(g, (i * 3 + j) * 3)
        }
        xyz(cLat, cLon, 1.0, s)
        s.copyInto(g, 27)
        g[31] = 2 * PI * R_KM * cos(Math.toRadians(cLat)) / n
        return g
    }

    private fun visit(z: Int, x: Int, y: Int) {
        val g = geo.getOrPut(key(0, z, x, y)) { geometry(z, x, y) }
        // whole tile past the horizon, even its highest possible peak
        val angle = acos((g[27] * eyeDir[0] + g[28] * eyeDir[1] + g[29] * eyeDir[2]).coerceIn(-1.0, 1.0))
        if (angle > horizon + g[30] + RELIEF_HORIZON) return
        var nearest = Double.MAX_VALUE
        var behind = false
        var x0 = Double.MAX_VALUE
        var x1 = -Double.MAX_VALUE
        var y0 = Double.MAX_VALUE
        var y1 = -Double.MAX_VALUE
        var out = 0b11111 // planes left, right, bottom, top, near that every sample so far is outside of
        // samples at sea level and at the highest relief: terrain can lift a tile into view
        for (k in 0 until 54 step 3) {
            val r = if (k < 27) 1.0 else 1 + MAX_RELIEF_KM / R_KM
            val sx = g[k % 27] * r
            val sy = g[k % 27 + 1] * r
            val sz = g[k % 27 + 2] * r
            val cx = vp[0] * sx + vp[4] * sy + vp[8] * sz + vp[12]
            val cy = vp[1] * sx + vp[5] * sy + vp[9] * sz + vp[13]
            val cz = vp[2] * sx + vp[6] * sy + vp[10] * sz + vp[14]
            val cw = vp[3] * sx + vp[7] * sy + vp[11] * sz + vp[15]
            // clip-space plane tests hold for points behind the camera too
            out = out and ((if (cx < -cw) 1 else 0) or (if (cx > cw) 2 else 0) or (if (cy < -cw) 4 else 0) or
                (if (cy > cw) 8 else 0) or (if (cz < -cw) 16 else 0))
            if (k >= 27) continue // relief only widens the culling bounds, not the size
            nearest = min(nearest, sqrt((sx - eye[0]).let { it * it } + (sy - eye[1]).let { it * it } + (sz - eye[2]).let { it * it }))
            if (cw <= 0) {
                behind = true
                continue
            }
            x0 = min(x0, cx / cw); x1 = max(x1, cx / cw); y0 = min(y0, cy / cw); y1 = max(y1, cy / cw)
        }
        // all samples outside one plane; 9 × 2 samples can miss a big tile bulging between them, so from zoom 4
        if (z >= 4 && out != 0) return
        val tileKm = g[31]
        // on-screen size: √area of the projected bounds, so tiles foreshortened towards the horizon don't split
        // for nothing (mipmaps cover their squeezed axis); by distance when part of it is behind the camera
        val px = if (behind) tileKm / nearest * focal else sqrt((x1 - x0) * halfW * (y1 - y0) * halfH)
        if (z < MAX_Z && px > TILE_PX) {
            for (dy in 0..1) for (dx in 0..1) visit(z + 1, 2 * x + dx, 2 * y + dy)
            return
        }
        val n = 1 shl z
        // skirts reach below the tallest exaggerated relief, which a flat neighbour (heights still loading) can't hide
        glUniform4f(uTile, x.toFloat() / n, y.toFloat() / n, 1f / n, (tileKm * 0.02).coerceIn(20.0, 30.0).toFloat())
        // all in sunlight: no city lights to fetch or sample
        val sunlit = g[27] * sun[0] + g[28] * sun[1] + g[29] * sun[2] > kotlin.math.sin(g[30] + 0.02)
        for (layer in 0..2) bind(layer, z, x, y, nearest, layer == NIGHT && sunlit)
        glDrawElements(GL_TRIANGLES, indices, GL_UNSIGNED_SHORT, 0)
        drawn++
    }

    /**
     * Binds the layer's tile (capped at its max zoom), else its nearest loaded ancestor's sub-rect, else the
     * fallback; a missing tile is wanted at [dist] km unless [skip]
     */
    private fun bind(layer: Int, z: Int, x: Int, y: Int, dist: Double, skip: Boolean) {
        glActiveTexture(GL_TEXTURE0 + layer)
        var zz = min(z, maxZoom(layer))
        var xx = x shr (z - zz)
        var yy = y shr (z - zz)
        if (skip) zz = -1
        if (zz >= MIN_ZOOM[layer]) {
            // coarse to fine: the base cover first, then a 3-levels-up stand-in, then the tile itself
            val base = max(BASE_ZOOM, MIN_ZOOM[layer])
            if (zz > base) want(layer, base, xx shr (zz - base), yy shr (zz - base), 0.0)
            if (zz - 3 > base) want(layer, zz - 3, xx shr 3, yy shr 3, dist / 2)
            want(layer, zz, xx, yy, dist)
        }
        while (zz >= MIN_ZOOM[layer]) {
            val tex = textures[layer][key(layer, zz, xx, yy)]
            if (tex != null) {
                tex.frame = frame
                val dz = z - zz
                val sc = 1f / (1 shl dz)
                glUniform4f(uUv[layer], sc, sc, (x - (xx shl dz)) * sc, (y - (yy shl dz)) * sc)
                glBindTexture(GL_TEXTURE_2D, tex.id)
                return
            }
            zz--
            xx = xx shr 1
            yy = yy shr 1
        }
        glUniform4f(uUv[layer], 1f, 1f, 0f, 0f)
        glBindTexture(GL_TEXTURE_2D, fallback[layer])
    }

    private fun want(layer: Int, z: Int, x: Int, y: Int, priority: Double) {
        val key = key(layer, z, x, y)
        if (key !in textures[layer] && key !in loading) wanted += priority to key
    }

    // 24 bits a coordinate: zoom 18 has 262,144 tiles a side
    private fun key(layer: Int, z: Int, x: Int, y: Int) =
        (layer.toLong() shl 56) or (z.toLong() shl 48) or (x.toLong() shl 24) or y.toLong()

    private fun request(key: Long) {
        val layer = (key shr 56).toInt()
        val z = (key shr 48 and 0xFF).toInt()
        val x = (key shr 24 and 0xFFFFFF).toInt()
        val y = (key and 0xFFFFFF).toInt()
        if ((retryAt[key] ?: 0) > System.currentTimeMillis() || !loading.add(key)) return
        scope.launch {
            val file = File(cacheDir, "tiles/${cacheDir(layer, z)}/$z/$x/$y")
            try {
                ready += key to if (layer == HEIGHT) {
                    // cached as the sampled grid, a few hundred bytes instead of the ~140 kB PNG
                    val n = (GRID + 1) * (GRID + 1)
                    if (file.length() == n * 2L) {
                        ShortArray(n).also { ByteBuffer.wrap(file.readBytes()).asShortBuffer().get(it) }
                    } else {
                        val png = download(url(layer, z, x, y))
                        val bmp = BitmapFactory.decodeByteArray(png, 0, png.size) ?: error("bad tile $layer/$z/$x/$y")
                        heights(bmp).also {
                            bmp.recycle()
                            save(file, ByteBuffer.allocate(n * 2).apply { asShortBuffer().put(it) }.array())
                        }
                    }
                } else {
                    val bytes = if (file.exists()) file.readBytes() else download(url(layer, z, x, y)).also { save(file, it) }
                    val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: run {
                        file.delete()
                        error("bad tile $layer/$z/$x/$y")
                    }
                }
            } catch (e: Exception) { // offline or server error: retry later
                if (e is HttpError && e.code in 400..499 && layer == DAY && esri(z)) {
                    esriOff = true
                    android.util.Log.w("Globe", "Esri imagery off for this session: HTTP ${e.code}")
                }
                retryAt[key] = System.currentTimeMillis() + 15_000
                loading.remove(key)
            }
        }
    }

    private fun save(file: File, bytes: ByteArray) {
        file.parentFile?.mkdirs()
        val tmp = File(file.path + ".tmp")
        tmp.writeBytes(bytes)
        tmp.renameTo(file)
        if (downloads.incrementAndGet() % 500 == 0) trimCache() // the app may run for days
    }

    private fun download(url: String): ByteArray {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 15_000
            conn.readTimeout = 15_000
            conn.setRequestProperty("User-Agent", "Flitrak/${BuildConfig.VERSION_NAME} (Android TV)")
            if (conn.responseCode != 200) throw HttpError(conn.responseCode)
            return conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }

    /** Imagery and terrain never change, so the cache only needs a size cap: drop the oldest files past [CACHE_MAX] */
    private fun trimCache() {
        File(cacheDir, "http").deleteRecursively() // the 2D map's HttpResponseCache
        File(cacheDir, "tiles").listFiles()?.filter { it.name !in CACHE_DIRS }?.forEach { it.deleteRecursively() }
        val files = File(cacheDir, "tiles").walk().filter { it.isFile }.toList()
        var total = files.sumOf { it.length() }
        if (total < CACHE_MAX) return
        for (f in files.sortedBy { it.lastModified() }) {
            if (total < CACHE_MAX / 4 * 3) break
            total -= f.length()
            f.delete()
        }
    }
}

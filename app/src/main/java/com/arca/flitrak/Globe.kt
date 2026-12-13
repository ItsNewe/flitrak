package com.arca.flitrak

import android.opengl.GLES30.*
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import javax.microedition.khronos.egl.EGL10
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

const val R_KM = 6371.0
private const val FOV = 45.0 // vertical, degrees
private const val MIN_DIST = 2.0 // free camera; closer, the ~10 m/px imagery is mush
private const val FOLLOW_MIN_DIST = 0.5 // followed aircraft is the subject
private const val CLEARANCE_KM = 0.2 // eye stays this far above the terrain under it
private const val FAR_PX = 24.0 // shorter on screen than this, an aircraft is drawn as FAR_MESH
private val FAR = Kind.entries.size // its instance bucket, after one per kind
private val MESH_LIST by lazy { Kind.entries.map { MESHES.getValue(it) } + listOf(FAR_MESH) }
private const val MAX_DIST = 25_000.0

/** Degrees to -180..180 */
fun wrap(deg: Double) = ((deg + 180) % 360 + 360) % 360 - 180

/** Point at radius [r] km into [out]: y = north pole, z = (lat 0, lon 0) */
fun xyz(lat: Double, lon: Double, r: Double, out: DoubleArray) {
    val la = Math.toRadians(lat)
    val lo = Math.toRadians(lon)
    out[0] = r * cos(la) * sin(lo)
    out[1] = r * sin(la)
    out[2] = r * cos(la) * cos(lo)
}

/** Great-circle angle between two points, radians */
fun gcRad(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val a = Math.toRadians(lat1)
    val b = Math.toRadians(lat2)
    return acos((sin(a) * sin(b) + cos(a) * cos(b) * cos(Math.toRadians(lon2 - lon1))).coerceIn(-1.0, 1.0))
}

/** Subsolar point (lat, lon) in degrees at [epochMs]; almanac formula, ~0.1° */
fun subsolar(epochMs: Long): Pair<Double, Double> {
    val d = epochMs / 86_400_000.0 - 10957.5 // days since J2000.0
    val g = Math.toRadians(357.529 + 0.98560028 * d)
    val l = Math.toRadians(280.459 + 0.98564736 * d + 1.915 * sin(g) + 0.020 * sin(2 * g))
    val e = Math.toRadians(23.439 - 0.00000036 * d)
    val ra = Math.toDegrees(atan2(cos(e) * sin(l), cos(l)))
    val gmst = 280.46061837 + 360.98564736629 * d
    return Math.toDegrees(asin(sin(e) * sin(l))) to wrap(ra - gmst)
}

/**
 * Aircraft snapshot for the renderer, built off the GL thread at each poll. Positions are dead-reckoned in
 * earth-centred km along each aircraft's great circle: per frame that is a multiply-add and one sqrt, no trig.
 */
class Fleet private constructor(
    val list: List<Aircraft>,
    val kinds: Array<Kind?>,
    private val p0: DoubleArray, // xyz on the surface at t0
    private val vel: DoubleArray, // xyz km/s along the track
    private val t0: DoubleArray, // server s
    private val alt: DoubleArray, // km
    private val climb: DoubleArray, // km/s
    private val err: DoubleArray, // xyz km from the previous snapshot's prediction, decaying since [builtAt]
    private val clockOffset: Double, // server minus device clock, s
    private val builtAt: Double, // device s
) {
    val index = HashMap<String, Int>(list.size * 2).apply { list.forEachIndexed { i, a -> put(a.icao24, i) } }
    val heading = FloatArray(list.size) { Math.toRadians(list[it].track ?: 0.0).toFloat() }

    fun now() = System.currentTimeMillis() / 1000.0 + clockOffset

    /** Weight of the correction [err] at server time [now], same for every aircraft */
    fun decay(now: Double) = exp(-(now - clockOffset - builtAt) / 3)

    /** Ground velocity of aircraft [i], xyz km/s */
    fun velocity(i: Int, out: DoubleArray) {
        for (k in 0..2) out[k] = vel[3 * i + k]
    }

    /** xyz km of aircraft [i] at server time [now], gliding out of the previous snapshot's prediction */
    fun position(i: Int, out: DoubleArray, now: Double, decay: Double = decay(now)) {
        val dt = (now - t0[i]).coerceIn(0.0, 600.0) // stale data stops, OpenSky drops it after 300 s anyway
        val x = p0[3 * i] + vel[3 * i] * dt
        val y = p0[3 * i + 1] + vel[3 * i + 1] * dt
        val z = p0[3 * i + 2] + vel[3 * i + 2] * dt
        val r = (R_KM + max(0.0, alt[i] + climb[i] * min(dt, 120.0))) / sqrt(x * x + y * y + z * z) // climbs level off
        out[0] = x * r + err[3 * i] * decay
        out[1] = y * r + err[3 * i + 1] * decay
        out[2] = z * r + err[3 * i + 2] * decay
    }

    companion object {
        fun build(map: Map<String, Aircraft>, serverTime: Long, db: KindDb?, prev: Fleet?): Fleet {
            val list = map.values.toList()
            val n = list.size
            val device = System.currentTimeMillis() / 1000.0
            val p0 = DoubleArray(3 * n)
            val vel = DoubleArray(3 * n)
            val t0 = DoubleArray(n)
            val alt = DoubleArray(n)
            val climb = DoubleArray(n)
            list.forEachIndexed { i, a ->
                val la = Math.toRadians(a.lat)
                val lo = Math.toRadians(a.lon)
                val trk = Math.toRadians(a.track ?: 0.0)
                val v = if (a.onGround) 0.0 else (a.velocity ?: 0.0) / 1000
                val vn = v * cos(trk)
                val ve = v * sin(trk)
                p0[3 * i] = R_KM * cos(la) * sin(lo)
                p0[3 * i + 1] = R_KM * sin(la)
                p0[3 * i + 2] = R_KM * cos(la) * cos(lo)
                // north = (-sin la sin lo, cos la, -sin la cos lo), east = (cos lo, 0, -sin lo)
                vel[3 * i] = -vn * sin(la) * sin(lo) + ve * cos(lo)
                vel[3 * i + 1] = vn * cos(la)
                vel[3 * i + 2] = -vn * sin(la) * cos(lo) - ve * sin(lo)
                t0[i] = (a.timePosition ?: a.lastContact).toDouble()
                alt[i] = (a.geoAlt ?: a.baroAlt ?: 0.0) / 1000
                climb[i] = if (a.onGround) 0.0 else (a.vertRate ?: 0.0) / 1000
            }
            val err = DoubleArray(3 * n)
            val f = Fleet(list, Array(n) { kindOf(list[it], db) }, p0, vel, t0, alt, climb, err, serverTime - device, device)
            if (prev != null) {
                val now = prev.now()
                val decay = prev.decay(now)
                val o = DoubleArray(3)
                val q = DoubleArray(3)
                for (i in 0 until n) {
                    val j = prev.index[list[i].icao24] ?: continue
                    prev.position(j, o, now, decay)
                    f.position(i, q, now, 0.0)
                    if ((o[0] - q[0]).let { it * it } + (o[1] - q[1]).let { it * it } + (o[2] - q[2]).let { it * it } > 100.0 * 100) {
                        continue // a data glitch: just jump
                    }
                    for (k in 0..2) err[3 * i + k] = o[k] - q[k]
                }
            }
            return f
        }
    }
}

/** Tries 4x MSAA (cheap on tile-based TV GPUs), else none */
object MsaaChooser : GLSurfaceView.EGLConfigChooser {
    override fun chooseConfig(egl: EGL10, display: javax.microedition.khronos.egl.EGLDisplay): EGLConfig {
        fun choose(samples: Int): EGLConfig? {
            val attrs = intArrayOf(
                EGL10.EGL_RED_SIZE, 8, EGL10.EGL_GREEN_SIZE, 8, EGL10.EGL_BLUE_SIZE, 8, EGL10.EGL_DEPTH_SIZE, 24,
                EGL10.EGL_RENDERABLE_TYPE, 0x40, // EGL_OPENGL_ES3_BIT_KHR
                EGL10.EGL_SAMPLE_BUFFERS, if (samples > 0) 1 else 0, EGL10.EGL_SAMPLES, samples, EGL10.EGL_NONE,
            )
            val out = arrayOfNulls<EGLConfig>(1)
            val n = IntArray(1)
            return if (egl.eglChooseConfig(display, attrs, out, 1, n) && n[0] > 0) out[0] else null
        }
        return choose(4) ?: choose(0) ?: error("no OpenGL ES 3 config")
    }
}

private val PLANE_VS = """#version 300 es
layout(location = 0) in vec3 aPos;
layout(location = 1) in vec3 aNrm;
layout(location = 2) in vec4 iPos;   // world km, heading rad
layout(location = 3) in vec2 iStyle; // length km, colour index
uniform mat4 uVP;
uniform vec3 uSun;
out vec3 vCol;
const vec3 COLS[4] = vec3[4](vec3(1.0, 0.85, 0.3), vec3(0.6), vec3(0.9, 0.15, 0.15), vec3(0.3, 0.9, 1.0));
void main() {
    vec3 up = normalize(iPos.xyz);
    vec3 east = normalize(vec3(up.z, 0.0, -up.x) + vec3(1e-6, 0.0, 0.0));
    vec3 north = cross(up, east);
    vec3 f = north * cos(iPos.w) + east * sin(iPos.w);
    vec3 r = cross(f, up);
    vec3 n = f * aNrm.x + up * aNrm.y + r * aNrm.z;
    vCol = COLS[int(iStyle.y)] * (0.55 + 0.45 * abs(dot(n, uSun)));
    gl_Position = uVP * vec4(iPos.xyz + (f * aPos.x + up * aPos.y + r * aPos.z) * iStyle.x, 1.0);
}"""

private val COLOR_FS = """#version 300 es
precision mediump float;
in vec3 vCol;
out vec4 o;
void main() { o = vec4(vCol, 1.0); }"""

private val LINE_VS = """#version 300 es
layout(location = 0) in vec3 aPos;
uniform mat4 uVP;
uniform vec3 uColor;
out vec3 vCol;
void main() { vCol = uColor; gl_Position = uVP * vec4(aPos, 1.0); }"""

internal fun program(vs: String, fs: String): Int {
    fun shader(type: Int, src: String) = glCreateShader(type).also {
        glShaderSource(it, src)
        glCompileShader(it)
        val ok = IntArray(1)
        glGetShaderiv(it, GL_COMPILE_STATUS, ok, 0)
        check(ok[0] != 0) { glGetShaderInfoLog(it) }
    }
    return glCreateProgram().also {
        glAttachShader(it, shader(GL_VERTEX_SHADER, vs))
        glAttachShader(it, shader(GL_FRAGMENT_SHADER, fs))
        glLinkProgram(it)
        val ok = IntArray(1)
        glGetProgramiv(it, GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { glGetProgramInfoLog(it) }
    }
}

internal fun gen(f: (Int, IntArray, Int) -> Unit) = IntArray(1).also { f(1, it, 0) }[0]

internal fun floats(n: Int): FloatBuffer = ByteBuffer.allocateDirect(n * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()

/** Globe, aircraft and the followed flight's trail, starting over [start] (lat, lon, camera distance km) */
class GlobeRenderer(
    cacheDir: File,
    private val density: Float,
    start: Triple<Double, Double, Double>,
    private val onHover: (String?) -> Unit,
) : GLSurfaceView.Renderer {
    @Volatile var fleet: Fleet? = null
    @Volatile var trail: List<Triple<Double, Double, Double>>? = null // lat, lon, alt m of the followed flight
    @Volatile var vectors = false // radar-style speed vectors
    @Volatile var orbitSpeed = 3.0 // deg/s the follow camera circles the aircraft, 0 = stays behind it

    private val earth = EarthTiles(cacheDir)
    private val main = Handler(Looper.getMainLooper())

    // camera goal, guarded by this
    private var goalLat = start.first
    private var goalLon = start.second
    private var goalDist = start.third.coerceIn(MIN_DIST, MAX_DIST)
    private var goalTilt = 55.0 // follow mode
    private var orbit = 0.0 // follow mode, relative to the aircraft track
    private var followId: String? = null
    private var followDist = 50.0

    // camera now, eased towards the goal each frame
    private var lat = goalLat
    private var lon = goalLon
    private var dist = goalDist
    private var alt = 0.0 // km, target point
    private var heading = 0.0
    private var tilt = 0.0
    private var exag = MAX_EXAGGERATION

    @Synchronized fun rotate(dx: Int, dy: Int) {
        val step = min(15.0, Math.toDegrees(goalDist / R_KM) * 0.05)
        goalLat = (goalLat + dy * step).coerceIn(-85.0, 85.0)
        goalLon = wrap(goalLon + dx * step / max(cos(Math.toRadians(goalLat)), 0.2))
    }

    @Synchronized fun zoom(f: Double) {
        goalDist = (goalDist * f).coerceIn(if (followId != null) FOLLOW_MIN_DIST else MIN_DIST, MAX_DIST)
    }

    /** Camera distance when following starts; applies now if following */
    @Synchronized fun followDistance(km: Double) {
        followDist = km
        if (followId != null) goalDist = km
    }

    /** Flies the free camera to (lat, lon) at [distKm] */
    @Synchronized fun goTo(lat: Double, lon: Double, distKm: Double) {
        goalLat = lat.coerceIn(-85.0, 85.0)
        goalLon = wrap(lon)
        goalDist = distKm.coerceIn(MIN_DIST, MAX_DIST)
    }

    @Synchronized fun orbit(d: Double) {
        orbit = wrap(orbit + d)
    }

    @Synchronized fun tilt(d: Double) {
        goalTilt = (goalTilt + d).coerceIn(0.0, 75.0)
    }

    @Synchronized fun follow(id: String?) {
        followId = id
        if (id == null) {
            goalLat = lat
            goalLon = lon
            goalDist = max(goalDist, MIN_DIST)
        } else {
            orbit = 0.0
            goalTilt = 55.0
            goalDist = followDist
        }
    }

    /** Current camera target lat, lon and distance km */
    @Synchronized fun view() = Triple(lat, lon, dist)

    private var w = 1
    private var h = 1
    private var lastT = 0.0
    private var frames = 0
    private var cpuNs = 0L
    private var earthNs = 0L
    private var airNs = 0L
    private var fpsT = 0.0
    private var hovered: String? = null

    private val view = FloatArray(16)
    private val proj = FloatArray(16)
    private val vp = FloatArray(16)
    private val tgt = DoubleArray(3)
    private val eye = DoubleArray(3)
    private val p = DoubleArray(3)
    private val q = DoubleArray(3)
    private val sun = FloatArray(3)

    private var planeProg = 0
    private var lineProg = 0
    private val vao = IntArray(FAR + 1)
    private val instVbo = IntArray(FAR + 1)
    private val meshVerts = IntArray(FAR + 1)
    private var inst = Array(FAR + 1) { FloatArray(6 * 256) }
    private var instBuf = Array(FAR + 1) { floats(6 * 256) }
    private val count = IntArray(FAR + 1)
    private var triangles = 0 // aircraft, last frame, for the debug log
    private var lineVao = 0
    private var lineVbo = 0
    private var line = FloatArray(3 * 256)
    private var lineBuf = floats(3 * 256)
    private var vec = FloatArray(6 * 256)
    private var vecBuf = floats(6 * 256)
    private var vecCount = 0

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        earth.init()
        planeProg = program(PLANE_VS, COLOR_FS)
        lineProg = program(LINE_VS, COLOR_FS)
        MESH_LIST.forEachIndexed { k, mesh ->
            meshVerts[k] = mesh.size / 6
            vao[k] = gen(::glGenVertexArrays)
            glBindVertexArray(vao[k])
            glBindBuffer(GL_ARRAY_BUFFER, gen(::glGenBuffers))
            glBufferData(GL_ARRAY_BUFFER, mesh.size * 4, floats(mesh.size).put(mesh).position(0), GL_STATIC_DRAW)
            glEnableVertexAttribArray(0)
            glVertexAttribPointer(0, 3, GL_FLOAT, false, 24, 0)
            glEnableVertexAttribArray(1)
            glVertexAttribPointer(1, 3, GL_FLOAT, false, 24, 12)
            instVbo[k] = gen(::glGenBuffers)
            glBindBuffer(GL_ARRAY_BUFFER, instVbo[k])
            glEnableVertexAttribArray(2)
            glVertexAttribPointer(2, 4, GL_FLOAT, false, 24, 0)
            glVertexAttribDivisor(2, 1)
            glEnableVertexAttribArray(3)
            glVertexAttribPointer(3, 2, GL_FLOAT, false, 24, 16)
            glVertexAttribDivisor(3, 1)
        }
        lineVao = gen(::glGenVertexArrays)
        glBindVertexArray(lineVao)
        lineVbo = gen(::glGenBuffers)
        glBindBuffer(GL_ARRAY_BUFFER, lineVbo)
        glEnableVertexAttribArray(0)
        glVertexAttribPointer(0, 3, GL_FLOAT, false, 12, 0)
        glBindVertexArray(0)
        glEnable(GL_DEPTH_TEST)
        glClearColor(0f, 0f, 0.02f, 1f)
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        w = width
        h = height
        glViewport(0, 0, w, h)
    }

    override fun onDrawFrame(gl: GL10?) {
        val cpu0 = System.nanoTime()
        val t = SystemClock.uptimeMillis() / 1000.0
        val dt = (t - lastT).coerceIn(0.0, 0.1)
        // relief at true scale up close where aircraft fly over; doubled from afar where it would be invisible
        exag = 1 + (MAX_EXAGGERATION - 1) * ((dist - 30) / 300).coerceIn(0.0, 1.0)
        lastT = t
        val f = fleet
        val now = f?.now() ?: 0.0
        val fi = updateCamera(f, now, dt)

        // camera frame: target, its local up/forward, eye behind and above
        xyz(lat, lon, R_KM + alt, tgt)
        val up = norm(tgt[0], tgt[1], tgt[2])
        val east = norm(up[2], 0.0, -up[0])
        val north = cross(up, east)
        val hr = Math.toRadians(heading)
        val tr = Math.toRadians(tilt)
        val fwd = DoubleArray(3) { north[it] * cos(hr) + east[it] * sin(hr) }
        for (i in 0..2) eye[i] = tgt[i] + dist * (up[i] * cos(tr) - fwd[i] * sin(tr))
        // never below the ground: raise the eye straight up over the terrain under it
        val eyeR = sqrt(eye[0] * eye[0] + eye[1] * eye[1] + eye[2] * eye[2])
        val floor = R_KM + CLEARANCE_KM +
            earth.heightAt(Math.toDegrees(asin(eye[1] / eyeR)), Math.toDegrees(atan2(eye[0], eye[2]))) * exag
        if (eyeR < floor) for (i in 0..2) eye[i] *= floor / eyeR
        val camUp = DoubleArray(3) { up[it] * sin(tr) + fwd[it] * cos(tr) }
        Matrix.setLookAtM(
            view, 0, eye[0].toFloat(), eye[1].toFloat(), eye[2].toFloat(),
            tgt[0].toFloat(), tgt[1].toFloat(), tgt[2].toFloat(), camUp[0].toFloat(), camUp[1].toFloat(), camUp[2].toFloat(),
        )
        val eyeLen = sqrt(eye[0] * eye[0] + eye[1] * eye[1] + eye[2] * eye[2])
        Matrix.perspectiveM(proj, 0, FOV.toFloat(), w.toFloat() / h, (dist * 0.05).toFloat(), (eyeLen + R_KM).toFloat())
        Matrix.multiplyMM(vp, 0, proj, 0, view, 0)
        val (sLat, sLon) = subsolar(System.currentTimeMillis())
        xyz(sLat, sLon, 1.0, p)
        for (i in 0..2) sun[i] = p[i].toFloat()
        val focal = h / 2 / tan(Math.toRadians(FOV / 2))

        glClear(GL_COLOR_BUFFER_BIT or GL_DEPTH_BUFFER_BIT)
        val e0 = System.nanoTime()
        earth.draw(vp, eye, sun, focal, w, h, exag)
        earthNs += System.nanoTime() - e0
        drawTrail(f, fi, now)
        glClear(GL_DEPTH_BUFFER_BIT) // aircraft are scaled up far beyond real size: never hide them in the ground
        val a0 = System.nanoTime()
        drawAircraft(f, fi, now, focal)
        airNs += System.nanoTime() - a0

        frames++
        cpuNs += System.nanoTime() - cpu0
        if (t - fpsT > 5) {
            if (BuildConfig.DEBUG) Log.d(
                "Globe", "%.1f fps, cpu %.1f ms/frame (earth %.1f, aircraft %.1f), %d tiles, %d uploads, %dk aircraft triangles, GL error %d".format(
                    frames / (t - fpsT), cpuNs / 1e6 / frames, earthNs / 1e6 / frames, airNs / 1e6 / frames,
                    earth.drawn, earth.uploads, triangles / 1000, glGetError(),
                )
            )
            earth.uploads = 0
            frames = 0
            cpuNs = 0
            earthNs = 0
            airNs = 0
            fpsT = t
        }
    }

    /** Eases the camera towards its goal (the followed aircraft if any); returns that aircraft's index */
    @Synchronized private fun updateCamera(f: Fleet?, now: Double, dt: Double): Int? {
        val k = 1 - exp(-3 * dt)
        val i = followId?.let { f?.index?.get(it) }
        var gLat = goalLat
        var gLon = goalLon
        var gAlt = earth.heightAt(goalLat, goalLon) * exag // free mode looks at the ground not sea level
        var gHead = 0.0
        // free mode tilts towards the horizon when close, showing the relief
        var gTilt = 60 * ((3000 - goalDist) / 2500).coerceIn(0.0, 1.0)
        if (i != null && f != null) {
            f.position(i, p, now)
            val r = sqrt(p[0] * p[0] + p[1] * p[1] + p[2] * p[2])
            gLat = Math.toDegrees(asin(p[1] / r))
            gLon = Math.toDegrees(atan2(p[0], p[2]))
            gAlt = r - R_KM
            orbit = wrap(orbit + orbitSpeed * dt)
            gHead = (f.list[i].track ?: heading) + orbit
            gTilt = goalTilt
        } else if (followId != null) { // followed aircraft out of the data: hold still
            gLat = lat
            gLon = lon
            gAlt = alt
            gHead = heading
            gTilt = tilt
        }
        val gap = gcRad(lat, lon, gLat, gLon) * R_KM // far jumps arc out and back in
        lat += (gLat - lat) * k
        lon = wrap(lon + wrap(gLon - lon) * k)
        dist *= (max(goalDist, gap * 1.2) / dist).pow(k)
        alt += (gAlt - alt) * k
        heading = wrap(heading + wrap(gHead - heading) * k)
        tilt += (gTilt - tilt) * k
        return i
    }

    private fun drawTrail(f: Fleet?, fi: Int?, now: Double) {
        val tr = trail ?: return
        val n = tr.size + if (fi != null) 1 else 0
        if (n < 2) return
        if (line.size < n * 3) {
            line = FloatArray(n * 6)
            lineBuf = floats(n * 6)
        }
        tr.forEachIndexed { i, (la, lo, al) -> put(line, i * 3, la, lo, al) }
        if (fi != null && f != null) {
            f.position(fi, p, now)
            for (k in 0..2) line[tr.size * 3 + k] = p[k].toFloat()
        }
        lineBuf.position(0)
        lineBuf.put(line, 0, n * 3).position(0)
        glUseProgram(lineProg)
        glUniformMatrix4fv(glGetUniformLocation(lineProg, "uVP"), 1, false, vp, 0)
        glUniform3f(glGetUniformLocation(lineProg, "uColor"), 0.9f, 0.15f, 0.15f)
        glLineWidth(3f)
        glBindVertexArray(lineVao)
        glBindBuffer(GL_ARRAY_BUFFER, lineVbo)
        glBufferData(GL_ARRAY_BUFFER, n * 12, lineBuf, GL_STREAM_DRAW)
        glDrawArrays(GL_LINE_STRIP, 0, n)
    }

    private fun put(out: FloatArray, o: Int, lat: Double, lon: Double, altM: Double) {
        xyz(lat, lon, R_KM + altM / 1000, p)
        for (i in 0..2) out[o + i] = p[i].toFloat()
    }

    private fun drawAircraft(f: Fleet?, fi: Int?, now: Double, focal: Double) {
        count.fill(0)
        vecCount = 0
        var best: String? = null
        var bestPx = 40 * density.toDouble()
        val free = fi == null && followId == null
        if (f != null) {
            // on-screen length: 24 dp up close, 5 dp for the whole globe
            val sizeDp = 24 - 19 * (ln(dist / 500) / ln(20.0)).coerceIn(0.0, 1.0)
            val kmPerPxPerKm = 1 / focal
            val decay = f.decay(now)
            // like a radar's speed vector: track × ground speed × a time that keeps it ~2.5 plane lengths at 250 m/s
            val vecSeconds = 2.5 * sizeDp * density * dist * kmPerPxPerKm / 0.25
            val showVectors = vectors
            for (i in f.list.indices) {
                val kind = f.kinds[i] ?: continue
                f.position(i, p, now, decay)
                val a = f.list[i]
                val followed = i == fi
                if (!followed && p[0] * eye[0] + p[1] * eye[1] + p[2] * eye[2] <= R_KM * R_KM) continue // past the horizon
                val d = sqrt((p[0] - eye[0]).pow(2) + (p[1] - eye[1]).pow(2) + (p[2] - eye[2]).pow(2))
                // constant on-screen size up to the camera target, perspective shrink beyond (no wall at the horizon)
                val km = sizeDp * density * min(d, dist) * kmPerPxPerKm * kind.scale * if (followed) 1.5 else 1.0
                val lenPx = km / d * focal
                val cw = vp[3] * p[0] + vp[7] * p[1] + vp[11] * p[2] + vp[15]
                if (!followed) {
                    if (cw <= 0) continue // behind the camera
                    // off screen, with room for the model and its speed vector (~2.5 lengths)
                    val sx = (vp[0] * p[0] + vp[4] * p[1] + vp[8] * p[2] + vp[12]) / cw * w / 2
                    val sy = (vp[1] * p[0] + vp[5] * p[1] + vp[9] * p[2] + vp[13]) / cw * h / 2
                    val pad = lenPx * if (showVectors) 4 else 1
                    if (abs(sx) > w / 2 + pad || abs(sy) > h / 2 + pad) continue
                    if (free) {
                        val px = hypot(sx, sy)
                        if (px < bestPx) {
                            bestPx = px
                            best = a.icao24
                        }
                    }
                }
                val ki = if (lenPx < FAR_PX && !followed) FAR else kind.ordinal
                val c = count[ki]
                if (inst[ki].size < (c + 1) * 6) {
                    inst[ki] = inst[ki].copyOf(inst[ki].size * 2)
                    instBuf[ki] = floats(inst[ki].size)
                }
                val arr = inst[ki]
                val o = c * 6
                arr[o] = p[0].toFloat()
                arr[o + 1] = p[1].toFloat()
                arr[o + 2] = p[2].toFloat()
                arr[o + 3] = f.heading[i]
                arr[o + 4] = km.toFloat()
                arr[o + 5] = when {
                    i == fi -> 2f
                    a.icao24 == hovered -> 3f
                    a.onGround -> 1f
                    else -> 0f
                }
                count[ki] = c + 1
                if (showVectors && !a.onGround) {
                    if (vec.size < (vecCount + 1) * 6) {
                        vec = vec.copyOf(vec.size * 2)
                        vecBuf = floats(vec.size)
                    }
                    f.velocity(i, q)
                    val v = vecCount * 6
                    for (k in 0..2) {
                        vec[v + k] = p[k].toFloat()
                        vec[v + 3 + k] = (p[k] + q[k] * vecSeconds).toFloat()
                    }
                    vecCount++
                }
            }
        }
        if (best != hovered) {
            hovered = best
            main.post { onHover(best) }
        }
        glUseProgram(planeProg)
        glUniformMatrix4fv(glGetUniformLocation(planeProg, "uVP"), 1, false, vp, 0)
        glUniform3fv(glGetUniformLocation(planeProg, "uSun"), 1, sun, 0)
        triangles = 0
        for (k in 0..FAR) {
            val c = count[k]
            if (c == 0) continue
            val buf = instBuf[k]
            buf.position(0)
            buf.put(inst[k], 0, c * 6).position(0)
            glBindVertexArray(vao[k])
            glBindBuffer(GL_ARRAY_BUFFER, instVbo[k])
            glBufferData(GL_ARRAY_BUFFER, c * 24, buf, GL_STREAM_DRAW)
            glDrawArraysInstanced(GL_TRIANGLES, 0, meshVerts[k], c)
            triangles += c * meshVerts[k] / 3
        }
        if (vecCount > 0) {
            vecBuf.position(0)
            vecBuf.put(vec, 0, vecCount * 6).position(0)
            glUseProgram(lineProg)
            glUniformMatrix4fv(glGetUniformLocation(lineProg, "uVP"), 1, false, vp, 0)
            glUniform3f(glGetUniformLocation(lineProg, "uColor"), 0.85f, 1f, 0.85f)
            glLineWidth(2f)
            glBindVertexArray(lineVao)
            glBindBuffer(GL_ARRAY_BUFFER, lineVbo)
            glBufferData(GL_ARRAY_BUFFER, vecCount * 24, vecBuf, GL_STREAM_DRAW)
            glDrawArrays(GL_LINES, 0, vecCount * 2)
        }
        glBindVertexArray(0)
    }
}

private fun norm(x: Double, y: Double, z: Double) = sqrt(x * x + y * y + z * z).let { doubleArrayOf(x / it, y / it, z / it) }

private fun cross(a: DoubleArray, b: DoubleArray) =
    doubleArrayOf(a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0])

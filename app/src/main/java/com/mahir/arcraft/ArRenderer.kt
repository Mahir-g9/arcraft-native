package com.mahir.arcraft

import android.app.Activity
import android.content.Context
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.opengl.Matrix
import android.util.Log
import android.view.WindowManager
import com.google.ar.core.Anchor
import com.google.ar.core.Camera
import com.google.ar.core.Coordinates2d
import com.google.ar.core.Frame
import com.google.ar.core.Plane
import com.google.ar.core.Session
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.CameraNotAvailableException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.floor

class ArRenderer(private val activity: Activity, private val onHud: (String) -> Unit) : GLSurfaceView.Renderer {

    private class Chunk(val vbo: Int, val count: Int)
    private class Ready(val epoch: Int, val cx: Int, val cz: Int, val data: FloatArray)

    @Volatile var session: Session? = null
    @Volatile var blockSize = 0.1f
    @Volatile private var seed = 20261224L
    @Volatile private var flat = false
    @Volatile private var epoch = 0
    @Volatile private var needReset = false
    @Volatile private var dropAnchor = false
    @Volatile private var coreError: String? = null

    private var viewW = 0
    private var viewH = 0
    private var geometryDirty = true
    private var bgTex = 0
    private var bgProg = 0
    private var bgPos = 0
    private var bgUv = 0
    private var wProg = 0
    private var wPos = 0
    private var wCol = 0
    private var wMvp = 0
    private var lastHud = 0L
    private var spawnTop = 0.5f
    private var anchor: Anchor? = null

    private val quad = floatBuf(floatArrayOf(-1f, -1f, -1f, 1f, 1f, -1f, 1f, 1f))
    private val quadTex = floatBuf(FloatArray(8))
    private val reticle = floatBuf(floatArrayOf(
        -0.1f, 0.002f, -0.1f, 0.3f, 0.9f, 0.3f,
        0.1f, 0.002f, -0.1f, 0.3f, 0.9f, 0.3f,
        0.1f, 0.002f, 0.1f, 0.3f, 0.9f, 0.3f,
        -0.1f, 0.002f, -0.1f, 0.3f, 0.9f, 0.3f,
        0.1f, 0.002f, 0.1f, 0.3f, 0.9f, 0.3f,
        -0.1f, 0.002f, 0.1f, 0.3f, 0.9f, 0.3f
    ))
    private val taps = ConcurrentLinkedQueue<FloatArray>()
    private val ready = ConcurrentLinkedQueue<Ready>()
    private val chunks = HashMap<Long, Chunk>()
    private val requested = HashSet<Long>()
    private val pool = Executors.newFixedThreadPool(2) { r -> Thread(r).apply { isDaemon = true } }
    private val genNanos = AtomicLong(0)
    private val genCount = AtomicLong(0)

    private val proj = FloatArray(16)
    private val view = FloatArray(16)
    private val vp = FloatArray(16)
    private val model = FloatArray(16)
    private val mvp = FloatArray(16)
    private val inv = FloatArray(16)
    private val camIn = FloatArray(4)
    private val camOut = FloatArray(4)

    fun queueTap(x: Float, y: Float) { taps.add(floatArrayOf(x, y)) }
    fun newSeed() { seed = System.nanoTime() and 0x7fffffffL; needReset = true }
    fun replace() { dropAnchor = true }

    private fun floatBuf(a: FloatArray): FloatBuffer {
        val b = ByteBuffer.allocateDirect(a.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        b.put(a)
        b.position(0)
        return b
    }

    private fun key(cx: Int, cz: Int): Long = (cx.toLong() shl 32) or (cz.toLong() and 0xffffffffL)

    private fun shader(type: Int, src: String): Int {
        val s = GLES20.glCreateShader(type)
        GLES20.glShaderSource(s, src)
        GLES20.glCompileShader(s)
        return s
    }

    private fun program(vs: String, fs: String): Int {
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, shader(GLES20.GL_VERTEX_SHADER, vs))
        GLES20.glAttachShader(p, shader(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(p)
        return p
    }

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        bgTex = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, bgTex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        bgProg = program(BG_VS, BG_FS)
        bgPos = GLES20.glGetAttribLocation(bgProg, "a_Position")
        bgUv = GLES20.glGetAttribLocation(bgProg, "a_TexCoord")
        wProg = program(W_VS, W_FS)
        wPos = GLES20.glGetAttribLocation(wProg, "a_Pos")
        wCol = GLES20.glGetAttribLocation(wProg, "a_Col")
        wMvp = GLES20.glGetUniformLocation(wProg, "u_Mvp")
        chunks.clear()
        requested.clear()
        ready.clear()
        epoch++
        geometryDirty = true
    }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        GLES20.glViewport(0, 0, width, height)
        viewW = width
        viewH = height
        geometryDirty = true
    }

    private fun clearChunks() {
        for (c in chunks.values) {
            if (c.vbo != 0) GLES20.glDeleteBuffers(1, intArrayOf(c.vbo), 0)
        }
        chunks.clear()
        requested.clear()
        ready.clear()
        epoch++
    }

    private fun safeHeight(): Float {
        return try {
            NativeCore.heightAt(seed, 0, 0, flat) + 0.5f
        } catch (t: Throwable) {
            coreError = t.toString()
            0.5f
        }
    }

    override fun onDrawFrame(gl: GL10?) {
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        val s = session ?: return
        try {
            if (needReset) {
                needReset = false
                clearChunks()
                spawnTop = safeHeight()
            }
            if (dropAnchor) {
                dropAnchor = false
                anchor?.detach()
                anchor = null
            }
            if (geometryDirty && viewW > 0) {
                @Suppress("DEPRECATION")
                val rot = (activity.getSystemService(Context.WINDOW_SERVICE) as WindowManager).defaultDisplay.rotation
                s.setDisplayGeometry(rot, viewW, viewH)
                geometryDirty = false
            }
            s.setCameraTextureName(bgTex)
            val frame = s.update()
            val cam = frame.camera
            if (frame.hasDisplayGeometryChanged()) {
                quad.position(0)
                quadTex.position(0)
                frame.transformCoordinates2d(Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES, quad, Coordinates2d.TEXTURE_NORMALIZED, quadTex)
                quad.position(0)
                quadTex.position(0)
            }
            drawBackground()
            if (cam.trackingState != TrackingState.TRACKING) {
                hud("Move your phone slowly so AR can find the room...")
                return
            }
            cam.getProjectionMatrix(proj, 0, 0.02f, 300f)
            cam.getViewMatrix(view, 0)
            Matrix.multiplyMM(vp, 0, proj, 0, view, 0)
            val tap = taps.poll()
            if (tap != null) tryPlace(frame, tap[0], tap[1])
            if (anchor == null) drawReticle(frame) else drawWorld(cam)
        } catch (e: CameraNotAvailableException) {
            // camera is busy, try again next frame
        } catch (t: Throwable) {
            Log.e("ArCraft", "draw", t)
        }
    }

    private fun drawBackground() {
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        GLES20.glDepthMask(false)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, bgTex)
        GLES20.glUseProgram(bgProg)
        quad.position(0)
        quadTex.position(0)
        GLES20.glVertexAttribPointer(bgPos, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glVertexAttribPointer(bgUv, 2, GLES20.GL_FLOAT, false, 0, quadTex)
        GLES20.glEnableVertexAttribArray(bgPos)
        GLES20.glEnableVertexAttribArray(bgUv)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(bgPos)
        GLES20.glDisableVertexAttribArray(bgUv)
        GLES20.glDepthMask(true)
        GLES20.glEnable(GLES20.GL_DEPTH_TEST)
    }

    private fun tryPlace(frame: Frame, x: Float, y: Float) {
        for (hit in frame.hitTest(x, y)) {
            val t = hit.trackable
            if (t is Plane && t.isPoseInPolygon(hit.hitPose) && t.type == Plane.Type.HORIZONTAL_UPWARD_FACING) {
                anchor?.detach()
                anchor = hit.createAnchor()
                clearChunks()
                spawnTop = safeHeight()
                return
            }
        }
    }

    private fun drawReticle(frame: Frame) {
        for (hit in frame.hitTest(viewW / 2f, viewH / 2f)) {
            val t = hit.trackable
            if (t is Plane && t.isPoseInPolygon(hit.hitPose) && t.type == Plane.Type.HORIZONTAL_UPWARD_FACING) {
                hit.hitPose.toMatrix(model, 0)
                Matrix.multiplyMM(mvp, 0, vp, 0, model, 0)
                drawSolid(reticle, 6)
                hud("Floor found. Tap to place the world here.")
                return
            }
        }
        hud("Point at the floor and move slowly...")
    }

    private fun drawSolid(buf: FloatBuffer, count: Int) {
        GLES20.glUseProgram(wProg)
        GLES20.glUniformMatrix4fv(wMvp, 1, false, mvp, 0)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        buf.position(0)
        GLES20.glVertexAttribPointer(wPos, 3, GLES20.GL_FLOAT, false, 24, buf)
        buf.position(3)
        GLES20.glVertexAttribPointer(wCol, 3, GLES20.GL_FLOAT, false, 24, buf)
        GLES20.glEnableVertexAttribArray(wPos)
        GLES20.glEnableVertexAttribArray(wCol)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, count)
        GLES20.glDisableVertexAttribArray(wPos)
        GLES20.glDisableVertexAttribArray(wCol)
        buf.position(0)
    }

    private fun drawWorld(cam: Camera) {
        val a = anchor ?: return
        if (a.trackingState != TrackingState.TRACKING) {
            hud("Tracking the anchor... move slowly")
            return
        }
        val bs = blockSize
        a.pose.toMatrix(model, 0)
        Matrix.translateM(model, 0, 0f, -(spawnTop * bs), 0f)
        Matrix.scaleM(model, 0, bs, bs, bs)
        Matrix.multiplyMM(mvp, 0, vp, 0, model, 0)

        val cp = cam.pose
        camIn[0] = cp.tx()
        camIn[1] = cp.ty()
        camIn[2] = cp.tz()
        camIn[3] = 1f
        Matrix.invertM(inv, 0, model, 0)
        Matrix.multiplyMV(camOut, 0, inv, 0, camIn, 0)
        val pcx = floor((camOut[0] + 0.5f) / 8f).toInt()
        val pcz = floor((camOut[2] + 0.5f) / 8f).toInt()
        stream(pcx, pcz)

        GLES20.glUseProgram(wProg)
        GLES20.glUniformMatrix4fv(wMvp, 1, false, mvp, 0)
        GLES20.glEnableVertexAttribArray(wPos)
        GLES20.glEnableVertexAttribArray(wCol)
        for (c in chunks.values) {
            if (c.count == 0) continue
            GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, c.vbo)
            GLES20.glVertexAttribPointer(wPos, 3, GLES20.GL_FLOAT, false, 24, 0)
            GLES20.glVertexAttribPointer(wCol, 3, GLES20.GL_FLOAT, false, 24, 12)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, c.count)
        }
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        GLES20.glDisableVertexAttribArray(wPos)
        GLES20.glDisableVertexAttribArray(wCol)

        val n = genCount.get()
        val avg = if (n > 0) genNanos.get() / n / 1000000.0 else 0.0
        val err = coreError
        if (err != null) hud("Rust core error: " + err)
        else hud("Chunks: " + chunks.size + "   Rust: " + String.format("%.2f", avg) + " ms/chunk   Blocks: " + bs + " m")
    }

    private fun upload(data: FloatArray): Chunk {
        val b = IntArray(1)
        GLES20.glGenBuffers(1, b, 0)
        val fb = floatBuf(data)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, b[0])
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, data.size * 4, fb, GLES20.GL_STATIC_DRAW)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        return Chunk(b[0], data.size / 6)
    }

    private fun stream(pcx: Int, pcz: Int) {
        val r = 3
        val need = ArrayList<IntArray>()
        for (dx in -r..r) for (dz in -r..r) {
            if (dx * dx + dz * dz > r * r + 1) continue
            val cx = pcx + dx
            val cz = pcz + dz
            val k = key(cx, cz)
            if (!chunks.containsKey(k) && !requested.contains(k)) need.add(intArrayOf(cx, cz, dx * dx + dz * dz))
        }
        need.sortBy { it[2] }
        for (n in need) {
            requested.add(key(n[0], n[1]))
            val ep = epoch
            val sd = seed
            val fl = flat
            val cx = n[0]
            val cz = n[1]
            pool.execute {
                try {
                    val t0 = System.nanoTime()
                    val d = NativeCore.generateChunk(sd, cx, cz, fl, true)
                    genNanos.addAndGet(System.nanoTime() - t0)
                    genCount.incrementAndGet()
                    ready.add(Ready(ep, cx, cz, d))
                } catch (t: Throwable) {
                    coreError = t.toString()
                }
            }
        }
        var up = 0
        while (up < 2) {
            val rd = ready.poll() ?: break
            if (rd.epoch != epoch) continue
            chunks[key(rd.cx, rd.cz)] = if (rd.data.isEmpty()) Chunk(0, 0) else upload(rd.data)
            up++
        }
        val iter = chunks.entries.iterator()
        while (iter.hasNext()) {
            val e = iter.next()
            val cx = (e.key shr 32).toInt()
            val cz = e.key.toInt()
            if (maxOf(abs(cx - pcx), abs(cz - pcz)) > r + 1) {
                if (e.value.vbo != 0) GLES20.glDeleteBuffers(1, intArrayOf(e.value.vbo), 0)
                requested.remove(e.key)
                iter.remove()
            }
        }
    }

    private fun hud(msg: String) {
        val now = System.currentTimeMillis()
        if (now - lastHud > 250) {
            lastHud = now
            onHud(msg)
        }
    }

    companion object {
        private const val BG_VS = "attribute vec4 a_Position;\nattribute vec2 a_TexCoord;\nvarying vec2 v_TexCoord;\nvoid main() {\n  gl_Position = a_Position;\n  v_TexCoord = a_TexCoord;\n}\n"
        private const val BG_FS = "#extension GL_OES_EGL_image_external : require\nprecision mediump float;\nvarying vec2 v_TexCoord;\nuniform samplerExternalOES s_Texture;\nvoid main() {\n  gl_FragColor = texture2D(s_Texture, v_TexCoord);\n}\n"
        private const val W_VS = "uniform mat4 u_Mvp;\nattribute vec3 a_Pos;\nattribute vec3 a_Col;\nvarying vec3 v_Col;\nvoid main() {\n  gl_Position = u_Mvp * vec4(a_Pos, 1.0);\n  v_Col = a_Col;\n}\n"
        private const val W_FS = "precision mediump float;\nvarying vec3 v_Col;\nvoid main() {\n  gl_FragColor = vec4(v_Col, 1.0);\n}\n"
    }
}

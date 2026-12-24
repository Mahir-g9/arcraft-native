package com.mahir.arcraft

import android.Manifest
import android.app.Activity
import android.content.pm.PackageManager
import android.graphics.Color
import android.opengl.GLSurfaceView
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.ViewGroup
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Session
import com.google.ar.core.exceptions.CameraNotAvailableException
import com.google.ar.core.exceptions.UnavailableDeviceNotCompatibleException
import com.google.ar.core.exceptions.UnavailableUserDeclinedInstallationException

class MainActivity : Activity() {
    private lateinit var surface: GLSurfaceView
    private lateinit var hud: TextView
    private lateinit var renderer: ArRenderer
    private var session: Session? = null
    private var installRequested = false
    private val sizes = arrayOf("Tabletop" to 0.035f, "Small" to 0.1f, "Medium" to 0.25f, "Big" to 1.0f)
    private var sizeIdx = 1

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        hud = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 13f
            setBackgroundColor(0x99000000.toInt())
            setPadding(24, 48, 24, 16)
            text = "Starting AR..."
        }
        renderer = ArRenderer(this) { msg -> runOnUiThread { hud.text = msg } }
        renderer.blockSize = sizes[sizeIdx].second
        surface = GLSurfaceView(this).apply {
            preserveEGLContextOnPause = true
            setEGLContextClientVersion(2)
            setEGLConfigChooser(8, 8, 8, 8, 16, 0)
            setRenderer(renderer)
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
            setWillNotDraw(false)
            setOnTouchListener { _, e ->
                if (e.action == MotionEvent.ACTION_UP) renderer.queueTap(e.x, e.y)
                true
            }
        }

        val bSize = Button(this)
        bSize.text = "Size: " + sizes[sizeIdx].first
        bSize.setOnClickListener {
            sizeIdx = (sizeIdx + 1) % sizes.size
            renderer.blockSize = sizes[sizeIdx].second
            bSize.text = "Size: " + sizes[sizeIdx].first
        }
        val bSeed = Button(this)
        bSeed.text = "New seed"
        bSeed.setOnClickListener { renderer.newSeed() }
        val bMove = Button(this)
        bMove.text = "Re-place"
        bMove.setOnClickListener { renderer.replace() }
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            setPadding(8, 8, 8, 24)
            addView(bSize)
            addView(bSeed)
            addView(bMove)
        }

        val root = FrameLayout(this)
        root.addView(surface)
        root.addView(hud, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP))
        root.addView(bar, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM))
        setContentView(root)
    }

    private fun ensureSession(): Boolean {
        if (session != null) return true
        try {
            when (ArCoreApk.getInstance().requestInstall(this, !installRequested)) {
                ArCoreApk.InstallStatus.INSTALL_REQUESTED -> {
                    installRequested = true
                    return false
                }
                ArCoreApk.InstallStatus.INSTALLED -> {}
            }
            if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
                requestPermissions(arrayOf(Manifest.permission.CAMERA), 1)
                return false
            }
            val s = Session(this)
            val cfg = Config(s)
            cfg.planeFindingMode = Config.PlaneFindingMode.HORIZONTAL
            cfg.updateMode = Config.UpdateMode.LATEST_CAMERA_IMAGE
            cfg.focusMode = Config.FocusMode.AUTO
            cfg.lightEstimationMode = Config.LightEstimationMode.DISABLED
            s.configure(cfg)
            session = s
            renderer.session = s
            return true
        } catch (e: UnavailableUserDeclinedInstallationException) {
            hud.text = "ARCore install was declined."
        } catch (e: UnavailableDeviceNotCompatibleException) {
            hud.text = "This phone does not support ARCore."
        } catch (e: Exception) {
            hud.text = "AR error: " + e
        }
        return false
    }

    override fun onResume() {
        super.onResume()
        if (!ensureSession()) return
        try {
            session!!.resume()
        } catch (e: CameraNotAvailableException) {
            hud.text = "Camera not available. Close other camera apps and reopen."
            session = null
            renderer.session = null
            return
        }
        surface.onResume()
    }

    override fun onPause() {
        super.onPause()
        surface.onPause()
        session?.pause()
    }

    override fun onDestroy() {
        session?.close()
        session = null
        super.onDestroy()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.isEmpty() || grantResults[0] != PackageManager.PERMISSION_GRANTED) {
            hud.text = "Camera permission is required for AR."
        }
    }
}

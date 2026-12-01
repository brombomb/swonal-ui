package com.swonal.kiosk.ui

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.hardware.Camera
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.TextureView
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.LinearLayout
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import java.util.ArrayDeque

/** A bounded, in-memory window of preview frames. Both frames and rep events use elapsedRealtime. */
internal class RepFrameWindow<T> {
    private val frames = ArrayDeque<Pair<Long, T>>()
    private var boundary: Long? = null
    private var count = 0
    var clip: List<Pair<Long, T>> = emptyList()
        private set

    fun begin(now: Long, reps: Int) {
        clear()
        count = reps
        boundary = now
    }
    fun frame(now: Long, image: T) {
        frames.addLast(now to image)
        while (frames.size > 64 || now - frames.first.first > 8000) frames.removeFirst()
    }
    fun mark(now: Long, reps: Int) {
        if (reps == count) return
        val start = boundary
        val slice = if (start != null && reps == count + 1) frames.filter { it.first in start..now } else emptyList()
        clip = slice.takeIf { it.size >= 2 && it.first().first - start!! <= 400 &&
            now - it.last().first <= 400 && it.zipWithNext().all { (a, b) -> b.first - a.first <= 400 } }.orEmpty()
        boundary = now
        count = reps
    }
    fun clear() { frames.clear(); clip = emptyList(); boundary = null; count = 0 }
}

@Suppress("DEPRECATION")
internal class WorkoutSmartView(private val activity: MainActivity) : LinearLayout(activity), TextureView.SurfaceTextureListener {
    private val preview = TextureView(activity)
    private val toggle = Button(activity)
    private val history = RepFrameWindow<Bitmap>()
    private val handler = Handler(Looper.getMainLooper())
    private var camera: Camera? = null
    private var enabled = false
    private var engaged = false
    private var reps = 0
    private var pendingPermission = false
    private var dialog: AlertDialog? = null
    private var lastFrameAt = 0L
    private var aspect = 0.75f
    private val permission = activity.registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && pendingPermission && isShown) enable()
        pendingPermission = false
    }

    init {
        orientation = VERTICAL
        addView(toggle)
        toggle.text = "Enable Smart View"
        preview.visibility = View.GONE
        preview.surfaceTextureListener = this
        addView(preview, LayoutParams(-1, (activity.resources.displayMetrics.density * 180).toInt()))
        toggle.setOnClickListener {
            if (enabled) reset() else if (activity.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) enable()
            else { pendingPermission = true; permission.launch(Manifest.permission.CAMERA) }
        }
    }

    private fun enable() {
        enabled = true
        toggle.text = "Turn camera off"
        preview.visibility = View.VISIBLE
        preview.surfaceTexture?.let(::open)
    }

    fun telemetry(weightOn: Boolean, count: Int) {
        val now = SystemClock.elapsedRealtime()
        if (weightOn && !engaged) {
            dialog?.dismiss()
            history.begin(now, count)
        } else if (engaged && count >= reps) history.mark(now, count)
        else if (weightOn && count < reps) history.begin(now, count)
        engaged = weightOn
        reps = count
    }

    fun replay() {
        if (engaged || dialog?.isShowing == true) return
        val clip = history.clip
        if (clip.isEmpty()) {
            dialog = AlertDialog.Builder(activity).setMessage("No complete rep captured. Enable Smart View before the next set.")
                .setPositiveButton("Done", null).show()
            return
        }
        val image = ImageView(activity).apply { adjustViewBounds = true }
        val player = AlertDialog.Builder(activity).setTitle("Last captured rep").setView(image)
            .setPositiveButton("Done", null).create()
        player.setOnDismissListener { handler.removeCallbacksAndMessages(null); image.setImageDrawable(null) }
        dialog = player
        player.show()
        val start = SystemClock.uptimeMillis()
        clip.forEach { (time, bitmap) ->
            handler.postAtTime({ if (player.isShowing) image.setImageBitmap(bitmap) }, start + time - clip.first().first)
        }
    }

    fun reset() {
        pendingPermission = false
        enabled = false
        closeCamera()
        history.clear()
        dialog?.dismiss()
        preview.visibility = View.GONE
        toggle.text = "Enable Smart View"
    }

    private fun open(surface: SurfaceTexture) {
        if (!enabled || camera != null) return
        try {
            val info = Camera.CameraInfo()
            val id = (0 until Camera.getNumberOfCameras()).firstOrNull {
                Camera.getCameraInfo(it, info)
                info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT
            } ?: 0
            Camera.getCameraInfo(id, info)
            val cam = Camera.open(id)
            camera = cam
            val params = cam.parameters
            params.supportedPreviewSizes.firstOrNull { it.width == 640 && it.height == 480 }?.let {
                params.setPreviewSize(it.width, it.height)
            }
            if (params.isZoomSupported) params.zoom = 0
            cam.parameters = params
            val size = cam.parameters.previewSize
            val rotation = activity.windowManager.defaultDisplay.rotation * 90
            val degrees = if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT)
                (360 - (info.orientation + rotation) % 360) % 360 else (info.orientation - rotation + 360) % 360
            aspect = if (degrees % 180 == 0) size.width.toFloat() / size.height else size.height.toFloat() / size.width
            preview.layoutParams = (preview.layoutParams as LayoutParams).apply {
                width = (height * aspect).toInt()
                gravity = android.view.Gravity.CENTER_HORIZONTAL
            }
            cam.setDisplayOrientation(degrees)
            cam.setPreviewTexture(surface)
            cam.startPreview()
        } catch (e: Exception) {
            reset()
            toggle.text = "Camera unavailable · Retry"
        }
    }

    private fun closeCamera() {
        camera?.release()
        camera = null
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) = open(surface)
    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}
    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean { closeCamera(); return true }
    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {
        val now = SystemClock.elapsedRealtime()
        if (enabled && engaged && now - lastFrameAt >= 140) {
            lastFrameAt = now
            preview.getBitmap(144, (144 / aspect).toInt().coerceIn(1, 256))?.let { history.frame(now, it) }
        }
    }
}

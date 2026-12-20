package com.adi.slowfreq

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.media.ImageReader
import android.media.MediaExtractor
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Range
import android.util.Size
import android.util.TypedValue
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.io.File
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

class HsMode(val size: Size, val range: Range<Int>, val fps: Int, val highSpeed: Boolean)

class MainActivity : Activity() {

    companion object {
        const val ST_AIM = 0
        const val ST_COUNT = 1
        const val ST_PREP = 2
        const val ST_REC = 3
        const val ST_ANALYSE = 4
        const val ST_RESULT = 5
        const val REQ_PICK = 77
        const val COUNT_MS = 2000L
    }

    private val GREEN = Color.rgb(57, 255, 136)
    private val AMBER = Color.rgb(255, 196, 0)
    private val RED = Color.rgb(255, 90, 90)
    private val GREY = Color.rgb(90, 100, 110)
    private val WHITE = Color.rgb(200, 210, 220)

    private val ui = Handler(Looper.getMainLooper())

    // views
    private lateinit var bannerMain: TextView
    private lateinit var bannerSub: TextView
    private lateinit var preview: PreviewContainer
    private lateinit var snap: SnapshotView
    private lateinit var freqTv: TextView
    private lateinit var errTv: TextView
    private lateinit var verdictTv: TextView
    private lateinit var segTv: TextView
    private lateinit var plot: PlotView
    private lateinit var btnGo: Button
    private lateinit var btnFps: Button
    private lateinit var btnTime: Button
    private lateinit var btnImport: Button
    private lateinit var btnCam: Button
    private lateinit var diagTv: TextView

    private val tracker = Tracker()

    // camera
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var camIds: List<String> = emptyList()
    private var camIdx = 0
    private var camDevice: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var recorder: MediaRecorder? = null
    private var recFile: File? = null

    @Volatile private var opening = false
    @Volatile private var state = ST_AIM
    @Volatile private var recEnd = 0L
    @Volatile private var countEnd = 0L
    @Volatile private var analyseProgress = 0
    @Volatile private var recFps = 0

    private var hsModes: List<HsMode> = emptyList()
    private var modesCamId = ""
    private var fpsIdx = 0
    private val durChoices = intArrayOf(3, 5, 8)
    private var durIdx = 1
    private var sensorOrient = 90
    private var curId = ""
    private var camInfo = ""
    private var prevW = 0
    private var prevH = 0
    private var curW = 0
    private var curH = 0
    private var lastUiMs = 0L
    private var askedPerm = false
    private var hintXY: FloatArray? = null

    private var beginTask: Runnable? = null
    private var finishTask: Runnable? = null

    // ------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        deleteTemp()
        buildUi()
        applyStateUi()
    }

    override fun onResume() {
        super.onResume()
        startBg()
        if (state == ST_AIM) {
            if (hasCamPerm()) {
                tryOpen()
            } else if (!askedPerm) {
                askedPerm = true
                requestPermissions(arrayOf(Manifest.permission.CAMERA), 10)
            } else {
                setBanner("Camera permission needed", "allow it in phone Settings", RED)
            }
        }
    }

    override fun onPause() {
        if (state == ST_COUNT || state == ST_PREP || state == ST_REC) {
            abortRecording("Stopped because the app was left")
        }
        closeCamera()
        stopBg()
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.isEmpty() || grantResults[0] != PackageManager.PERMISSION_GRANTED) {
            setBanner("Camera permission needed", "allow it in phone Settings", RED)
        }
    }

    private fun hasCamPerm(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun tryOpen() {
        if (!hasCamPerm()) return
        if (!preview.tex.isAvailable) return
        if (state != ST_AIM) return
        openCamera()
    }

    private fun startBg() {
        if (bgThread != null) return
        val t = HandlerThread("slowfreq-bg")
        t.start()
        bgThread = t
        bgHandler = Handler(t.looper)
    }

    private fun stopBg() {
        bgThread?.quitSafely()
        try {
            bgThread?.join()
        } catch (e: InterruptedException) {
        }
        bgThread = null
        bgHandler = null
    }

    private fun deleteTemp() {
        try {
            val fs = cacheDir.listFiles()
            if (fs != null) {
                for (f in fs) {
                    if (f.name.startsWith("slowfreq_")) f.delete()
                }
            }
        } catch (e: Exception) {
        }
    }

    // ------------------------------------------------------------ UI

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun mkText(sp: Float, color: Int, mono: Boolean): TextView {
        val t = TextView(this)
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        t.setTextColor(color)
        if (mono) t.typeface = Typeface.MONOSPACE
        return t
    }

    private fun mkBtn(label: String, onClick: () -> Unit): Button {
        val b = Button(this)
        b.text = label
        b.textSize = 13f
        b.setOnClickListener { onClick() }
        b.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        return b
    }

    private fun buildUi() {
        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setBackgroundColor(Color.rgb(11, 15, 20))
        root.fitsSystemWindows = true
        root.setPadding(dp(8), dp(4), dp(8), dp(8))

        // cooldown / instruction banner at the very top
        bannerMain = mkText(21f, AMBER, false)
        bannerMain.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        bannerMain.text = "Starting camera..."
        root.addView(bannerMain)
        bannerSub = mkText(12.5f, WHITE, false)
        root.addView(bannerSub)

        val stage = FrameLayout(this)
        preview = PreviewContainer(this)
        preview.tex.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                tryOpen()
            }

            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {}

            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean = true

            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
        }
        preview.overlay.onTap = { u, v -> onPreviewTap(u, v) }
        stage.addView(preview, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        snap = SnapshotView(this)
        snap.visibility = View.GONE
        stage.addView(snap, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        val sp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        sp.topMargin = dp(4)
        root.addView(stage, sp)

        freqTv = mkText(42f, GREY, true)
        freqTv.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        freqTv.text = "— — —"
        root.addView(freqTv)

        errTv = mkText(14f, WHITE, true)
        root.addView(errTv)
        verdictTv = mkText(13f, WHITE, false)
        root.addView(verdictTv)
        segTv = mkText(11.5f, Color.rgb(150, 170, 185), true)
        root.addView(segTv)

        plot = PlotView(this)
        val pp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(96))
        pp.topMargin = dp(4)
        root.addView(plot, pp)

        val row1 = LinearLayout(this)
        row1.orientation = LinearLayout.HORIZONTAL
        btnGo = mkBtn("START") { onGo() }
        btnFps = mkBtn("FPS") { cycleFps() }
        btnTime = mkBtn("5 s") { cycleTime() }
        row1.addView(btnGo)
        row1.addView(btnFps)
        row1.addView(btnTime)
        root.addView(row1)

        val row2 = LinearLayout(this)
        row2.orientation = LinearLayout.HORIZONTAL
        btnImport = mkBtn("OPEN VIDEO") { pickVideo() }
        btnCam = mkBtn("CAM") { switchCamera() }
        row2.addView(btnImport)
        row2.addView(btnCam)
        root.addView(row2)

        diagTv = mkText(10f, Color.rgb(110, 130, 145), true)
        val dpm = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        dpm.topMargin = dp(4)
        root.addView(diagTv, dpm)

        setContentView(root)
    }

    private fun setBanner(main: String, sub: String, color: Int) {
        runOnUiThread {
            bannerMain.text = main
            bannerMain.setTextColor(color)
            bannerSub.text = sub
        }
    }

    private fun f1(v: Double): String = String.format(Locale.US, "%.1f", v)

    private fun setState(s: Int) {
        state = s
        runOnUiThread { applyStateUi() }
    }

    private val ticker = object : Runnable {
        override fun run() {
            updateBanner()
            if (state == ST_COUNT || state == ST_PREP || state == ST_REC || state == ST_ANALYSE) {
                ui.postDelayed(this, 100)
            }
        }
    }

    private fun updateBanner() {
        val now = SystemClock.elapsedRealtime()
        when (state) {
            ST_COUNT -> {
                val left = max(0L, countEnd - now)
                setBanner("GET READY - hold steady", "recording starts in " + f1(left / 1000.0) + " s", AMBER)
            }
            ST_PREP -> setBanner("Starting the camera...", "keep the phone steady and pointed at the LED", AMBER)
            ST_REC -> {
                val left = max(0L, recEnd - now)
                setBanner(
                    "RECORDING  " + f1(left / 1000.0) + " s left",
                    "Keep steady. When this reaches 0 you can move the phone away.",
                    RED
                )
            }
            ST_ANALYSE -> setBanner(
                "You can move the phone away now",
                "Measuring... " + analyseProgress + " %   (the video is deleted right after)",
                GREEN
            )
        }
    }

    private fun applyStateUi() {
        val busy = state == ST_COUNT || state == ST_PREP || state == ST_REC || state == ST_ANALYSE
        btnGo.text = when (state) {
            ST_AIM -> "START"
            ST_COUNT -> "CANCEL"
            ST_PREP, ST_REC -> "STOP"
            ST_ANALYSE -> "..."
            else -> "NEW MEASURE"
        }
        btnGo.isEnabled = state != ST_ANALYSE
        btnFps.isEnabled = !busy
        btnTime.isEnabled = !busy
        btnImport.isEnabled = !busy
        btnCam.isEnabled = !busy
        snap.visibility = if (state == ST_RESULT) View.VISIBLE else View.GONE
        updateFpsLabel()
        btnTime.text = durChoices[durIdx].toString() + " s"
        ui.removeCallbacks(ticker)
        ui.post(ticker)
        if (state == ST_AIM) {
            setBanner("Aim at the LED", "Tap the light to lock the green box on it, then press START.", GREEN)
        }
    }

    private fun updateFpsLabel() {
        val opts = fpsOptions()
        if (opts.isEmpty()) {
            btnFps.text = "FPS ?"
            return
        }
        val m = pickMode()
        btnFps.text = if (m != null && !m.highSpeed) "NORMAL " + m.fps else "FPS " + opts[fpsIdx.coerceIn(0, opts.size - 1)]
    }

    private fun onGo() {
        when (state) {
            ST_AIM -> startCountdown()
            ST_RESULT -> goAim(null)
            ST_COUNT -> {
                beginTask?.let { ui.removeCallbacks(it) }
                setState(ST_AIM)
            }
            ST_PREP, ST_REC -> abortRecording("Stopped")
        }
    }

    private fun cycleFps() {
        val opts = fpsOptions()
        if (opts.isEmpty()) return
        fpsIdx = (fpsIdx + 1) % opts.size
        updateFpsLabel()
        restartAim()
    }

    private fun cycleTime() {
        durIdx = (durIdx + 1) % durChoices.size
        btnTime.text = durChoices[durIdx].toString() + " s"
    }

    private fun switchCamera() {
        camIdx++
        modesCamId = ""
        restartAim()
    }

    private fun restartAim() {
        closeCamera()
        tracker.reset()
        ui.postDelayed({ tryOpen() }, 350)
    }

    private fun goAim(msg: String?) {
        tracker.reset()
        closeCamera()
        setState(ST_AIM)
        if (msg != null) setBanner(msg, "Aim at the LED and press START again.", AMBER)
        ui.postDelayed({ tryOpen() }, 350)
    }

    private fun onPreviewTap(u: Float, v: Float) {
        val tw = tracker.w
        val th = tracker.h
        if (tw <= 0 || th <= 0) return
        val bu: Float
        val bv: Float
        when (sensorOrient) {
            90 -> {
                bu = v
                bv = 1f - u
            }
            270 -> {
                bu = 1f - v
                bv = u
            }
            180 -> {
                bu = 1f - u
                bv = 1f - v
            }
            else -> {
                bu = u
                bv = v
            }
        }
        tracker.lockAt(bu * tw, bv * th)
    }

    // ------------------------------------------------------------ camera modes

    private fun buildModes(ch: CameraCharacteristics): List<HsMode> {
        val out = ArrayList<HsMode>()
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return out
        val caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
        val hs = caps != null &&
            caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO)
        if (hs) {
            val sizes = map.highSpeedVideoSizes
            if (sizes != null) {
                for (s in sizes) {
                    val ranges = map.getHighSpeedVideoFpsRangesFor(s)
                    if (ranges != null) {
                        for (r in ranges) {
                            if (r.lower == r.upper && r.upper >= 60) out.add(HsMode(s, r, r.upper, true))
                        }
                    }
                }
            }
        }
        if (out.isEmpty()) {
            val rs = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            var best: Range<Int>? = null
            if (rs != null) {
                for (r in rs) {
                    val b = best
                    if (b == null || r.upper > b.upper || (r.upper == b.upper && r.lower > b.lower)) best = r
                }
            }
            val sizes = map.getOutputSizes(MediaRecorder::class.java)
            var bs: Size? = null
            if (sizes != null) {
                for (s in sizes) {
                    if (s.width <= 1280 && s.height <= 720) {
                        val c = bs
                        if (c == null || s.width.toLong() * s.height > c.width.toLong() * c.height) bs = s
                    }
                }
            }
            val fb = best
            val fs = bs
            if (fb != null && fs != null) out.add(HsMode(fs, fb, fb.upper, false))
        }
        return out
    }

    private fun fpsOptions(): List<Int> = hsModes.map { it.fps }.distinct().sortedDescending()

    private fun pickMode(): HsMode? {
        val opts = fpsOptions()
        if (opts.isEmpty()) return null
        val fps = opts[fpsIdx.coerceIn(0, opts.size - 1)]
        var best: HsMode? = null
        var bd = Long.MAX_VALUE
        for (m in hsModes) {
            if (m.fps == fps) {
                val d = abs(m.size.width.toLong() * m.size.height - 921_600L)
                if (d < bd) {
                    bd = d
                    best = m
                }
            }
        }
        return best
    }

    // ------------------------------------------------------------ camera: aim phase

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (camDevice != null || opening) return
        val h = bgHandler ?: return
        try {
            val mgr = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            if (camIds.isEmpty()) {
                val back = mgr.cameraIdList.filter {
                    mgr.getCameraCharacteristics(it).get(CameraCharacteristics.LENS_FACING) ==
                        CameraCharacteristics.LENS_FACING_BACK
                }
                val all = if (back.isNotEmpty()) back else mgr.cameraIdList.toList()
                // cameras that allow high-speed recording first
                camIds = all.sortedBy { id ->
                    if (buildModes(mgr.getCameraCharacteristics(id)).any { m -> m.highSpeed }) 0 else 1
                }
            }
            if (camIds.isEmpty()) {
                setBanner("No camera found", "", RED)
                return
            }
            val id = camIds[camIdx % camIds.size]
            val ch = mgr.getCameraCharacteristics(id)
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (map == null) {
                setBanner("Camera has no stream map", "", RED)
                return
            }
            hsModes = buildModes(ch)
            if (modesCamId != id) {
                modesCamId = id
                val opts = fpsOptions()
                var di = if (opts.isEmpty()) 0 else opts.size - 1
                for (i in opts.indices) {
                    if (opts[i] <= 240) {
                        di = i
                        break
                    }
                }
                fpsIdx = di
            }
            val tm = pickMode()
            val ar = if (tm != null) tm.size.width.toDouble() / tm.size.height else 16.0 / 9.0

            val sizes = map.getOutputSizes(ImageFormat.YUV_420_888)
            if (sizes == null || sizes.isEmpty()) {
                setBanner("Camera has no YUV output", "", RED)
                return
            }
            var best: Size? = null
            for (s in sizes) {
                val a = s.width.toLong() * s.height
                if (s.width >= s.height && a <= 1_100_000L && abs(s.width.toDouble() / s.height - ar) < 0.02) {
                    val b = best
                    if (b == null || a > b.width.toLong() * b.height) best = s
                }
            }
            if (best == null) {
                for (s in sizes) {
                    val a = s.width.toLong() * s.height
                    if (s.width >= s.height && a <= 1_100_000L) {
                        val b = best
                        if (b == null || a > b.width.toLong() * b.height) best = s
                    }
                }
            }
            val size = best ?: sizes[sizes.size - 1]

            var pbest: Size? = null
            val psizes = map.getOutputSizes(SurfaceTexture::class.java)
            if (psizes != null) {
                for (s in psizes) {
                    val same = s.width.toLong() * size.height == s.height.toLong() * size.width
                    val a = s.width.toLong() * s.height
                    if (same && a <= 1_600_000L) {
                        val b = pbest
                        if (b == null || a > b.width.toLong() * b.height) pbest = s
                    }
                }
            }
            val psize = pbest ?: size

            sensorOrient = ch.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val swap = sensorOrient == 90 || sensorOrient == 270
            val dispW = if (swap) psize.height else psize.width
            val dispH = if (swap) psize.width else psize.height
            val so = sensorOrient
            runOnUiThread {
                preview.setRatio(dispW, dispH)
                preview.overlay.orient = so
            }
            curId = id
            curW = size.width
            curH = size.height
            prevW = psize.width
            prevH = psize.height
            val facing = if (ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) "back" else "front"
            val hsTxt = if (hsModes.any { it.highSpeed }) "high-speed OK: " + fpsOptions().joinToString("/") + " fps" else "NO high-speed for apps on this camera"
            camInfo = "cam " + id + " (" + facing + ") · " + hsTxt
            tracker.reset()
            opening = true
            runOnUiThread { updateFpsLabel() }
            mgr.openCamera(id, stateCb, h)
        } catch (e: Exception) {
            opening = false
            setBanner("Camera error", e.message ?: "", RED)
        }
    }

    private val stateCb = object : CameraDevice.StateCallback() {
        override fun onOpened(device: CameraDevice) {
            opening = false
            camDevice = device
            if (state == ST_AIM) createAimSession(device)
        }

        override fun onDisconnected(device: CameraDevice) {
            opening = false
            device.close()
            camDevice = null
        }

        override fun onError(device: CameraDevice, error: Int) {
            opening = false
            device.close()
            camDevice = null
            setBanner("Camera error code " + error, "Close other camera apps and try again.", RED)
        }
    }

    @Suppress("DEPRECATION")
    private fun createAimSession(device: CameraDevice) {
        val h = bgHandler ?: return
        try {
            val st = preview.tex.surfaceTexture
            if (st == null) {
                setBanner("No preview surface", "", RED)
                return
            }
            st.setDefaultBufferSize(prevW, prevH)
            val ps = Surface(st)
            previewSurface = ps
            val rd = ImageReader.newInstance(curW, curH, ImageFormat.YUV_420_888, 3)
            rd.setOnImageAvailableListener({ r -> onImage(r) }, h)
            reader = rd
            device.createCaptureSession(
                listOf(ps, rd.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        try {
                            val b = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                            b.addTarget(ps)
                            b.addTarget(rd.surface)
                            b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
                            s.setRepeatingRequest(b.build(), null, bgHandler)
                        } catch (e: Exception) {
                            setBanner("Preview error", e.message ?: "", RED)
                        }
                        runOnUiThread {
                            if (state == ST_AIM) {
                                bannerMain.text = "Aim at the LED"
                                bannerMain.setTextColor(GREEN)
                                bannerSub.text = "Tap the light to lock the green box on it, then press START.\n" + camInfo
                            }
                        }
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        setBanner("Camera configure failed", "", RED)
                    }
                },
                h
            )
        } catch (e: Exception) {
            setBanner("Camera session error", e.message ?: "", RED)
        }
    }

    private fun onImage(r: ImageReader) {
        val image = try {
            r.acquireLatestImage()
        } catch (e: Exception) {
            null
        } ?: return
        try {
            val pl = image.planes[0]
            tracker.update(pl.buffer, image.width, image.height, pl.rowStride, pl.pixelStride)
            val now = SystemClock.elapsedRealtime()
            if (now - lastUiMs >= 33) {
                lastUiMs = now
                val v = tracker.valid
                val bx = tracker.cx
                val by = tracker.cy
                val bs = tracker.side
                val tw = tracker.w
                val th = tracker.h
                runOnUiThread { preview.overlay.setBox(v, bx, by, bs, tw, th) }
            }
        } catch (e: Exception) {
        } finally {
            image.close()
        }
    }

    private fun closeCamera() {
        opening = false
        try {
            session?.close()
        } catch (e: Exception) {
        }
        session = null
        try {
            camDevice?.close()
        } catch (e: Exception) {
        }
        camDevice = null
        try {
            reader?.close()
        } catch (e: Exception) {
        }
        reader = null
        try {
            previewSurface?.release()
        } catch (e: Exception) {
        }
        previewSurface = null
    }

    // ------------------------------------------------------------ recording

    private fun startCountdown() {
        if (!hasCamPerm()) return
        val mode = pickMode()
        if (mode == null) {
            setBanner("This camera cannot record at a fixed fast frame rate", "Use OPEN VIDEO with a slow-motion video from your phone's camera.", RED)
            return
        }
        if (camDevice == null || session == null) {
            setBanner("Camera is not ready yet", "wait a second and press START again", AMBER)
            return
        }
        hintXY = if (tracker.valid && tracker.w > 0 && tracker.h > 0) {
            floatArrayOf(tracker.cx / tracker.w, tracker.cy / tracker.h)
        } else {
            null
        }
        countEnd = SystemClock.elapsedRealtime() + COUNT_MS
        setState(ST_COUNT)
        val t = Runnable { if (state == ST_COUNT) beginRecording(mode) }
        beginTask = t
        ui.postDelayed(t, COUNT_MS)
    }

    private fun beginRecording(mode: HsMode) {
        setState(ST_PREP)
        val durMs = durChoices[durIdx] * 1000L
        bgHandler?.post { doRecord(mode, durMs) }
    }

    @Suppress("DEPRECATION")
    private fun newRecorder(): MediaRecorder {
        return if (Build.VERSION.SDK_INT >= 31) MediaRecorder(this) else MediaRecorder()
    }

    @Suppress("DEPRECATION")
    private fun doRecord(mode: HsMode, durMs: Long) {
        val dev = camDevice
        val h = bgHandler
        val st = preview.tex.surfaceTexture
        if (dev == null || h == null || st == null) {
            failRecording("Camera was not ready")
            return
        }
        try {
            // leave the aiming session
            try {
                session?.close()
            } catch (e: Exception) {
            }
            session = null
            try {
                reader?.close()
            } catch (e: Exception) {
            }
            reader = null
            try {
                previewSurface?.release()
            } catch (e: Exception) {
            }
            previewSurface = null

            val file = File(cacheDir, "slowfreq_tmp.mp4")
            if (file.exists()) file.delete()
            recFile = file
            val rec = newRecorder()
            recorder = rec
            rec.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            rec.setOutputFile(file.absolutePath)
            val bitrate = min(40_000_000L, mode.size.width.toLong() * mode.size.height * mode.fps / 10L).toInt()
            rec.setVideoEncodingBitRate(bitrate)
            rec.setVideoFrameRate(mode.fps)
            rec.setVideoSize(mode.size.width, mode.size.height)
            rec.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            rec.setOrientationHint(sensorOrient)
            rec.prepare()
            val recSurface = rec.surface

            st.setDefaultBufferSize(mode.size.width, mode.size.height)
            val ps = Surface(st)
            previewSurface = ps
            val swap = sensorOrient == 90 || sensorOrient == 270
            val dispW = if (swap) mode.size.height else mode.size.width
            val dispH = if (swap) mode.size.width else mode.size.height
            runOnUiThread { preview.setRatio(dispW, dispH) }
            recFps = mode.fps

            val cb = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    try {
                        val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
                        b.addTarget(ps)
                        b.addTarget(recSurface)
                        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                        b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, mode.range)
                        if (mode.highSpeed && s is CameraConstrainedHighSpeedCaptureSession) {
                            val list = s.createHighSpeedRequestList(b.build())
                            s.setRepeatingBurst(list, null, bgHandler)
                        } else {
                            s.setRepeatingRequest(b.build(), null, bgHandler)
                        }
                        rec.start()
                        recEnd = SystemClock.elapsedRealtime() + durMs
                        setState(ST_REC)
                        val ft = Runnable { finishRecording() }
                        finishTask = ft
                        bgHandler?.postDelayed(ft, durMs)
                    } catch (e: Exception) {
                        failRecording("Could not start recording: " + (e.message ?: e.javaClass.simpleName))
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    failRecording("This phone does not let apps use this fast camera mode. Use OPEN VIDEO with a slow-motion video from the phone's camera.")
                }
            }
            if (mode.highSpeed) {
                dev.createConstrainedHighSpeedCaptureSession(listOf(ps, recSurface), cb, h)
            } else {
                dev.createCaptureSession(listOf(ps, recSurface), cb, h)
            }
        } catch (e: Exception) {
            failRecording("Recording setup failed: " + (e.message ?: e.javaClass.simpleName))
        }
    }

    private fun cleanupRecorder() {
        try {
            session?.stopRepeating()
        } catch (e: Exception) {
        }
        try {
            recorder?.stop()
        } catch (e: Exception) {
        }
        try {
            recorder?.reset()
        } catch (e: Exception) {
        }
        try {
            recorder?.release()
        } catch (e: Exception) {
        }
        recorder = null
    }

    private fun failRecording(msg: String) {
        cleanupRecorder()
        closeCamera()
        try {
            recFile?.delete()
        } catch (e: Exception) {
        }
        recFile = null
        runOnUiThread { goAim(msg) }
    }

    private fun abortRecording(msg: String) {
        beginTask?.let { ui.removeCallbacks(it) }
        finishTask?.let { bgHandler?.removeCallbacks(it) }
        val h = bgHandler
        if (h != null && Looper.myLooper() != h.looper) {
            h.post { failRecording(msg) }
        } else {
            failRecording(msg)
        }
    }

    private fun finishRecording() {
        var stopOk = true
        try {
            session?.stopRepeating()
        } catch (e: Exception) {
        }
        try {
            recorder?.stop()
        } catch (e: Exception) {
            stopOk = false
        }
        try {
            recorder?.reset()
        } catch (e: Exception) {
        }
        try {
            recorder?.release()
        } catch (e: Exception) {
        }
        recorder = null
        closeCamera()
        val file = recFile
        val fps = recFps
        val hint = hintXY
        analyseProgress = 0
        setState(ST_ANALYSE)
        if (file == null || !stopOk || !file.exists()) {
            try {
                file?.delete()
            } catch (e: Exception) {
            }
            runOnUiThread {
                showResult(
                    VideoResult(Analysis.fail(Dsp.ST_ERROR, "the camera produced no usable video"), null, null, ""),
                    fps
                )
            }
            return
        }
        val path = file.absolutePath
        Thread {
            val res = VideoAnalyzer.analyze({ ex -> ex.setDataSource(path) }, fps.toDouble(), hint) { p -> analyseProgress = p }
            try {
                file.delete()
            } catch (e: Exception) {
            }
            recFile = null
            runOnUiThread { showResult(res, fps) }
        }.start()
    }

    // ------------------------------------------------------------ opening an existing slow-motion video

    private fun pickVideo() {
        val i = Intent(Intent.ACTION_OPEN_DOCUMENT)
        i.addCategory(Intent.CATEGORY_OPENABLE)
        i.type = "video/*"
        try {
            startActivityForResult(i, REQ_PICK)
        } catch (e: Exception) {
            setBanner("No file picker found", "", RED)
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        val labels = arrayOf("60 fps", "120 fps", "240 fps", "480 fps", "960 fps")
        val values = intArrayOf(60, 120, 240, 480, 960)
        AlertDialog.Builder(this)
            .setTitle("Frame rate this video was recorded at")
            .setItems(labels) { _, which -> analyseImported(uri, values[which]) }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun analyseImported(uri: Uri, fps: Int) {
        closeCamera()
        analyseProgress = 0
        setState(ST_ANALYSE)
        Thread {
            var res = VideoResult(Analysis.fail(Dsp.ST_ERROR, "could not open that video"), null, null, "")
            try {
                val pfd = contentResolver.openFileDescriptor(uri, "r")
                if (pfd == null) {
                    res = VideoResult(Analysis.fail(Dsp.ST_ERROR, "could not open that video"), null, null, "")
                } else {
                    res = VideoAnalyzer.analyze(
                        { ex: MediaExtractor -> ex.setDataSource(pfd.fileDescriptor) },
                        fps.toDouble(), null
                    ) { p -> analyseProgress = p }
                    try {
                        pfd.close()
                    } catch (e: Exception) {
                    }
                }
            } catch (e: Exception) {
                res = VideoResult(Analysis.fail(Dsp.ST_ERROR, "could not open that video: " + (e.message ?: "")), null, null, "")
            }
            runOnUiThread { showResult(res, fps) }
        }.start()
    }

    // ------------------------------------------------------------ result screen

    private fun fmtHz(hz: Double): String {
        return if (hz >= 1000.0) String.format(Locale.US, "%.3f kHz", hz / 1000.0)
        else String.format(Locale.US, "%.3f Hz", hz)
    }

    private fun showResult(res: VideoResult, fps: Int) {
        val a = res.analysis
        state = ST_RESULT
        val good = a.status == Dsp.ST_OK || a.status == Dsp.ST_UNSTABLE
        if (good) {
            val color = if (a.status == Dsp.ST_OK) GREEN else AMBER
            freqTv.text = fmtHz(a.freq)
            freqTv.setTextColor(color)
            errTv.text = "± " + String.format(Locale.US, "%.3f", a.sd) + " Hz   (" + String.format(Locale.US, "%.2f", 100.0 * a.sd / a.freq) + " %)"
            verdictTv.text = (if (a.status == Dsp.ST_OK) "✓ " else "⚠ ") + a.msg
            verdictTv.setTextColor(color)
            setBanner("Measurement done", "Frequency of the LED, from " + a.frames + " frames.", GREEN)
        } else {
            freqTv.text = "— — —"
            freqTv.setTextColor(GREY)
            errTv.text = ""
            verdictTv.text = "✗ " + a.msg
            verdictTv.setTextColor(RED)
            setBanner("No result", a.msg, RED)
        }
        val sb = StringBuilder()
        if (a.seg.isNotEmpty()) {
            for (i in a.seg.indices) {
                sb.append("second ").append(i + 1).append(":  ").append(String.format(Locale.US, "%.3f", a.seg[i])).append(" Hz\n")
            }
            sb.append("spread between seconds: ").append(String.format(Locale.US, "%.2f", a.spread * 100.0)).append(" %\n")
        }
        if (good) {
            sb.append("whole video FFT:  ").append(String.format(Locale.US, "%.3f", a.fFft)).append(" Hz\n")
            if (!a.fEdge.isNaN()) {
                sb.append("edge timing:      ").append(String.format(Locale.US, "%.3f", a.fEdge)).append(" ± ")
                    .append(String.format(Locale.US, "%.3f", a.edgeSd)).append(" Hz  (").append(a.cycles)
                    .append(" cycles, jitter ").append(String.format(Locale.US, "%.2f", a.jitMs)).append(" ms)\n")
            }
        }
        segTv.text = sb.toString().trimEnd()
        plot.setData(a.trace, a.traceStepMs, a.spec, a.specPeak, a.fs / 2.0)
        val label = if (good) fmtHz(a.freq) else ""
        snap.setData(res.snapshot, res.box, label)
        val limit = if (a.fs > 0.0) "measurable range 8 - " + (0.45 * a.fs).toInt() + " Hz at " + f1(a.fs) + " fps" else ""
        diagTv.text = res.info + "\n" + limit + "\nA light faster than half the fps can show up as a wrong, lower number."
        applyStateUi()
    }
}

package com.adi.freqcam

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.text.InputType
import android.util.Size
import android.util.TypedValue
import android.view.Surface
import android.view.TextureView
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlin.math.max
import kotlin.math.min

class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var preview: PreviewContainer
    private lateinit var freqTv: TextView
    private lateinit var statusTv: TextView
    private lateinit var diagTv: TextView
    private lateinit var plot: PlotView
    private lateinit var btnMode: Button
    private lateinit var btnHold: Button
    private lateinit var btnFocus: Button
    private lateinit var btnExp: Button

    private val analyzer = Analyzer()
    private val tracker = Tracker()

    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var camIds: List<String> = emptyList()
    private var camIdx = 0
    private var camDevice: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null
    private var previewSurface: Surface? = null

    @Volatile private var opening = false
    @Volatile private var hold = false
    @Volatile private var measureMode = false
    @Volatile private var focusNear = true
    @Volatile private var manual = false
    @Volatile private var skewNs = 0L
    @Volatile private var calRtNs = 0f
    @Volatile private var lastPeriodRows = 0.0
    @Volatile private var expNs = 100_000L
    @Volatile private var isoCur = 400

    private var expMin = 0L
    private var expMax = 0L
    private var isoMin = 100
    private var isoMax = 3200
    private var frameDurNs = 16_666_667L
    private var minFocus = 0f
    private var hasAfCont = false
    private var nrOff = false
    private var edgeOff = false
    private var curW = 0
    private var curH = 0
    private var prevW = 0
    private var prevH = 0
    private var sensorOrient = 90
    private var curId = ""
    private var camInfo = ""
    private var expIdx = 0
    private val expMult = longArrayOf(1, 4, 16, 64, 256)
    private var lastEvalMs = 0L
    private var lastUiMs = 0L
    private var lumaAcc = 0f
    private var boxAcc = 0f
    private var lumaN = 0
    private var askedPerm = false

    private var rows = FloatArray(0)

    // ------------------------------------------------------------ lifecycle

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        prefs = getSharedPreferences("freqcam", Context.MODE_PRIVATE)
        buildUi()
    }

    override fun onResume() {
        super.onResume()
        startBg()
        if (hasCamPerm()) {
            tryOpen()
        } else if (!askedPerm) {
            askedPerm = true
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 10)
        } else {
            setStatus("Camera permission needed (allow it in phone Settings)")
        }
    }

    override fun onPause() {
        closeCamera()
        stopBg()
        super.onPause()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.isEmpty() || grantResults[0] != PackageManager.PERMISSION_GRANTED) {
            setStatus("Camera permission needed (allow it in phone Settings)")
        }
    }

    private fun hasCamPerm(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun tryOpen() {
        if (!hasCamPerm()) return
        if (!preview.tex.isAvailable) return
        openCamera()
    }

    private fun startBg() {
        if (bgThread != null) return
        val t = HandlerThread("freqcam-bg")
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
        root.addView(preview, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))

        freqTv = mkText(44f, Color.rgb(90, 100, 110), true)
        freqTv.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        freqTv.text = "— — —"
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(4)
        root.addView(freqTv, lp)

        statusTv = mkText(13f, Color.rgb(200, 210, 220), false)
        statusTv.text = "Starting camera..."
        root.addView(statusTv)

        plot = PlotView(this)
        val pp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(100))
        pp.topMargin = dp(4)
        root.addView(plot, pp)

        val row1 = LinearLayout(this)
        row1.orientation = LinearLayout.HORIZONTAL
        btnMode = mkBtn("MEASURE") { toggleMode() }
        btnHold = mkBtn("HOLD") { toggleHold() }
        btnFocus = mkBtn("FOCUS NEAR") { toggleFocus() }
        row1.addView(btnMode)
        row1.addView(btnHold)
        row1.addView(btnFocus)
        root.addView(row1)

        val row2 = LinearLayout(this)
        row2.orientation = LinearLayout.HORIZONTAL
        btnExp = mkBtn("EXP") { cycleExposure() }
        val btnCam = mkBtn("CAM") { switchCamera() }
        val btnCal = mkBtn("CAL") { doCalibrate() }
        row2.addView(btnExp)
        row2.addView(btnCam)
        row2.addView(btnCal)
        root.addView(row2)

        diagTv = mkText(10f, Color.rgb(110, 130, 145), true)
        val dpm = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        dpm.topMargin = dp(4)
        root.addView(diagTv, dpm)

        setContentView(root)
    }

    private fun setStatus(msg: String) {
        runOnUiThread { statusTv.text = msg }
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

    private fun toggleMode() {
        measureMode = !measureMode
        btnMode.text = if (measureMode) "VIEW" else "MEASURE"
        analyzer.reset()
        lumaAcc = 0f
        boxAcc = 0f
        lumaN = 0
        applyRequest()
        if (measureMode) {
            if (!manual) {
                setStatus("This camera has no manual exposure, so results may be poor.")
            } else {
                setStatus("Measuring... the preview is dark on purpose. Press VIEW to aim again.")
            }
        } else {
            freqTv.text = "— — —"
            freqTv.setTextColor(Color.rgb(90, 100, 110))
            preview.overlay.label = ""
            setStatus("Aim at the LED. Tap it to lock on, then press MEASURE.")
        }
    }

    private fun toggleHold() {
        hold = !hold
        btnHold.text = if (hold) "RESUME" else "HOLD"
    }

    private fun toggleFocus() {
        if (minFocus <= 0f) {
            Toast.makeText(this, "This camera has fixed focus.", Toast.LENGTH_SHORT).show()
            return
        }
        focusNear = !focusNear
        btnFocus.text = if (focusNear) "FOCUS NEAR" else "FOCUS FAR"
        analyzer.reset()
        applyRequest()
    }

    private fun cycleExposure() {
        expIdx = (expIdx + 1) % expMult.size
        updateExp()
        analyzer.reset()
        applyRequest()
    }

    private fun updateExp() {
        val base = expMin.coerceAtLeast(1000L)
        val top = expMax.coerceAtLeast(base)
        expNs = (base * expMult[expIdx]).coerceIn(base, top)
        runOnUiThread { btnExp.text = "EXP " + fmtTime(expNs) }
    }

    private fun switchCamera() {
        closeCamera()
        camIdx++
        analyzer.reset()
        tracker.reset()
        Handler(mainLooper).postDelayed({ tryOpen() }, 400)
    }

    private fun calKey(): String = "cal_" + curId + "_" + curW + "x" + curH

    private fun doCalibrate() {
        if (!measureMode) {
            Toast.makeText(this, "Press MEASURE first, aim at a light of known frequency, then press CAL.", Toast.LENGTH_LONG).show()
            return
        }
        val pr = lastPeriodRows
        val et = EditText(this)
        et.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        et.hint = "true frequency in Hz (0 = clear calibration)"
        AlertDialog.Builder(this)
            .setTitle("Calibrate row time")
            .setMessage(
                "Aim at a light of KNOWN frequency so it fills the view " +
                    "(a mains LED bulb flickers at 100 Hz, or use your own LED), " +
                    "then type that frequency."
            )
            .setView(et)
            .setPositiveButton("OK") { _, _ ->
                val f = et.text.toString().toDoubleOrNull()
                if (f != null) {
                    if (f <= 0.0) {
                        prefs.edit().remove(calKey()).apply()
                        calRtNs = 0f
                        analyzer.reset()
                        Toast.makeText(this, "Calibration cleared", Toast.LENGTH_SHORT).show()
                    } else {
                        var rtNew = -1.0
                        if (pr > 0.0) {
                            rtNew = 1e9 / (f * pr)
                        } else {
                            rtNew = analyzer.fitRowTime(f)
                        }
                        if (rtNew > 0.0) {
                            prefs.edit().putFloat(calKey(), rtNew.toFloat()).apply()
                            calRtNs = rtNew.toFloat()
                            analyzer.reset()
                            Toast.makeText(
                                this,
                                "Row time set to " + String.format(Locale.US, "%.1f", rtNew / 1000.0) + " us",
                                Toast.LENGTH_LONG
                            ).show()
                        } else {
                            Toast.makeText(
                                this,
                                "Could not fit. Make the light fill the view, hold steady for 2 s, and try again.",
                                Toast.LENGTH_LONG
                            ).show()
                        }
                    }
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------------------ camera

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
                camIds = if (back.isNotEmpty()) back else mgr.cameraIdList.toList()
            }
            if (camIds.isEmpty()) {
                setStatus("No camera found")
                return
            }
            val id = camIds[camIdx % camIds.size]
            val ch = mgr.getCameraCharacteristics(id)
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            if (map == null) {
                setStatus("Camera has no stream map")
                return
            }
            val sizes = map.getOutputSizes(ImageFormat.YUV_420_888)
            if (sizes == null || sizes.isEmpty()) {
                setStatus("Camera has no YUV output")
                return
            }
            var best: Size? = null
            for (s in sizes) {
                val a = s.width.toLong() * s.height
                if (s.width >= s.height && a <= 2_100_000L) {
                    val b = best
                    if (b == null || a > b.width.toLong() * b.height) best = s
                }
            }
            val size = best ?: sizes[sizes.size - 1]

            // preview size with exactly the same aspect ratio as the analysis frames
            var pbest: Size? = null
            val psizes = map.getOutputSizes(SurfaceTexture::class.java)
            if (psizes != null) {
                for (s in psizes) {
                    val sameAspect = s.width.toLong() * size.height == s.height.toLong() * size.width
                    val a = s.width.toLong() * s.height
                    if (sameAspect && a <= 1_600_000L) {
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

            val expRange = ch.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val isoRange = ch.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
            val hasManual = caps != null &&
                caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
            manual = hasManual && expRange != null && isoRange != null
            if (expRange != null) {
                expMin = expRange.lower
                expMax = expRange.upper
            }
            if (isoRange != null) {
                isoMin = isoRange.lower
                isoMax = isoRange.upper
            }
            isoCur = 400.coerceIn(isoMin, isoMax)
            val minFd = map.getOutputMinFrameDuration(ImageFormat.YUV_420_888, size)
            frameDurNs = maxOf(16_666_667L, minFd)
            minFocus = ch.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
            hasAfCont = ch.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
                ?.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE) == true
            nrOff = ch.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)
                ?.contains(CameraMetadata.NOISE_REDUCTION_MODE_OFF) == true
            edgeOff = ch.get(CameraCharacteristics.EDGE_AVAILABLE_EDGE_MODES)
                ?.contains(CameraMetadata.EDGE_MODE_OFF) == true
            val level = when (ch.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
                0 -> "LIMITED"
                1 -> "FULL"
                2 -> "LEGACY"
                3 -> "LEVEL3"
                4 -> "EXTERNAL"
                else -> "?"
            }
            val facing = if (ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) "back" else "front"

            curId = id
            curW = size.width
            curH = size.height
            prevW = psize.width
            prevH = psize.height
            camInfo = "cam " + id + " (" + facing + ") · " + curW + "x" + curH + " · " + level +
                (if (manual) "" else " · NO MANUAL EXPOSURE") +
                (if (minFocus > 0f) "" else " · fixed focus")
            calRtNs = prefs.getFloat(calKey(), 0f)
            skewNs = 0L
            lastPeriodRows = 0.0
            updateExp()
            analyzer.reset()
            tracker.reset()
            setStatus("Opening camera " + id + "...")
            opening = true
            mgr.openCamera(id, stateCb, h)
        } catch (e: Exception) {
            opening = false
            setStatus("Camera error: " + e.message)
        }
    }

    private val stateCb = object : CameraDevice.StateCallback() {
        override fun onOpened(device: CameraDevice) {
            opening = false
            camDevice = device
            createSession(device)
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
            setStatus("Camera error code " + error)
        }
    }

    @Suppress("DEPRECATION")
    private fun createSession(device: CameraDevice) {
        val h = bgHandler ?: return
        try {
            val st = preview.tex.surfaceTexture
            if (st == null) {
                setStatus("No preview surface")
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
                        applyRequest()
                        setStatus("Aim at the LED. Tap it to lock on, then press MEASURE.")
                    }

                    override fun onConfigureFailed(s: CameraCaptureSession) {
                        setStatus("Camera configure failed")
                    }
                },
                h
            )
        } catch (e: Exception) {
            setStatus("Camera session error: " + e.message)
        }
    }

    private val capCb = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            s: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val sk = result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW)
            if (sk != null && sk > 0L) skewNs = sk
        }
    }

    private fun applyRequest() {
        val s = session ?: return
        val d = camDevice ?: return
        val rd = reader ?: return
        val ps = previewSurface ?: return
        try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(ps)
            b.addTarget(rd.surface)
            b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
            if (measureMode && manual) {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                if (minFocus > 0f) {
                    b.set(CaptureRequest.LENS_FOCUS_DISTANCE, if (focusNear) minFocus else 0f)
                }
                b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, expNs)
                b.set(CaptureRequest.SENSOR_SENSITIVITY, isoCur)
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(frameDurNs, expNs))
                if (nrOff) b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
                if (edgeOff) b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
            } else {
                if (hasAfCont) {
                    b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                }
                b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            }
            s.setRepeatingRequest(b.build(), capCb, bgHandler)
        } catch (e: Exception) {
            setStatus("Request error: " + e.message)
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

    // ------------------------------------------------------------ frames

    private fun rowTime(h: Int): Pair<Double, String> {
        val cal = calRtNs
        if (cal > 0f) return Pair(cal.toDouble(), "calibrated")
        val sk = skewNs
        if (sk > 0L) return Pair(sk.toDouble() / h, "camera skew")
        return Pair(25_000_000.0 / h, "GUESS - use CAL")
    }

    private fun onImage(r: ImageReader) {
        val image = try {
            r.acquireLatestImage()
        } catch (e: Exception) {
            null
        } ?: return
        try {
            val w = image.width
            val h = image.height
            val pl = image.planes[0]
            val buf = pl.buffer
            val rs = pl.rowStride
            val ps = pl.pixelStride

            // 1) find the light source and its square box
            tracker.update(buf, w, h, rs, ps)

            // 2) row profile inside the box
            var n = 0
            var y0 = 0
            if (tracker.valid) {
                val sd = tracker.side.toInt().coerceIn(1, min(w, h))
                val x0 = (tracker.cx - sd / 2f).toInt().coerceIn(0, w - sd)
                y0 = (tracker.cy - sd / 2f).toInt().coerceIn(0, h - sd)
                n = sd
                if (rows.size < h) rows = FloatArray(h)
                val cs = max(1, sd / 64)
                for (rr in 0 until sd) {
                    val base = (y0 + rr) * rs
                    var s = 0
                    var cnt = 0
                    var c = x0
                    val cEnd = x0 + sd
                    while (c < cEnd) {
                        s += buf.get(base + c * ps).toInt() and 0xFF
                        cnt++
                        c += cs
                    }
                    rows[rr] = s.toFloat() / cnt
                }
            }

            val now = SystemClock.elapsedRealtime()

            // 3) keep the overlay box moving smoothly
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

            if (!measureMode) return

            // 4) measurement
            val (rtNs, src) = rowTime(h)
            analyzer.setRowTimeNs(rtNs)
            analyzer.addFrame(image.timestamp, rows, n, y0, h, tracker.boxPeak)

            // simple auto-gain so the LED stays bright enough without clipping the whole box
            if (manual) {
                lumaAcc += tracker.peak.toFloat()
                boxAcc += tracker.boxMean
                lumaN++
                if (lumaN >= 8) {
                    val avgPeak = lumaAcc / lumaN
                    val avgBox = boxAcc / lumaN
                    lumaAcc = 0f
                    boxAcc = 0f
                    lumaN = 0
                    var ni = isoCur
                    if (avgPeak < 110f) {
                        ni = (isoCur * 1.5f).toInt() + 1
                    } else if (avgBox > 215f) {
                        ni = (isoCur / 1.5f).toInt()
                    }
                    ni = ni.coerceIn(isoMin, isoMax)
                    if (ni != isoCur) {
                        isoCur = ni
                        applyRequest()
                    }
                }
            }

            if (now - lastEvalMs >= 500) {
                lastEvalMs = now
                val res = analyzer.evaluate()
                lastPeriodRows = if (res.mode == 1) res.periodRows else 0.0
                val diag = buildDiag(res, rtNs, src, h)
                val calibrated = src == "calibrated"
                runOnUiThread { showResult(res, diag, calibrated) }
            }
        } catch (e: Exception) {
            // camera was probably closing; ignore
        } finally {
            image.close()
        }
    }

    private fun buildDiag(res: Result, rtNs: Double, src: String, h: Int): String {
        val readoutMs = rtNs * h / 1e6
        val maxHz = min(0.4e9 / rtNs, if (manual) 0.6e9 / expNs else 1e12)
        val roi = if (res.roiRows > 0) res.roiRows else h
        val rowMin = 3e9 / (rtNs * roi)
        return camInfo + "\n" +
            "exp " + fmtTime(expNs) + " · ISO " + isoCur + " · " + String.format(Locale.US, "%.1f", res.fps) + " fps" +
            " · box " + res.roiRows + " rows\n" +
            "row " + String.format(Locale.US, "%.1f", rtNs / 1000.0) + " us (" + src + ") · readout " +
            String.format(Locale.US, "%.1f", readoutMs) + " ms\n" +
            "blink 1-" + fmtHz(0.35 * res.fps) + " | time-scan 8-500 Hz (LED fills view) | row-scan " +
            fmtHz(rowMin) + "-" + fmtHz(maxHz)
    }

    private fun showResult(r: Result, diag: String, calibrated: Boolean) {
        if (hold || !measureMode) return
        if (r.hz > 0.0) {
            val unsure = !calibrated && r.mode != 3
            freqTv.text = (if (unsure) "~ " else "") + fmtHz(r.hz)
            freqTv.setTextColor(if (unsure) Color.rgb(255, 196, 0) else Color.rgb(57, 255, 136))
            preview.overlay.label = (if (unsure) "~ " else "") + fmtHz(r.hz)
        } else {
            freqTv.text = "— — —"
            freqTv.setTextColor(Color.rgb(90, 100, 110))
            preview.overlay.label = ""
        }
        statusTv.text = if (r.hz > 0.0 && !calibrated && r.mode != 3) {
            r.msg + "\nNot calibrated yet: use CAL with a light of known frequency (mains LED bulb = 100 Hz)."
        } else {
            r.msg
        }
        plot.setData(r.trace, r.spectrum, r.peakIndex, r.mode)
        diagTv.text = diag
    }

    private fun fmtHz(hz: Double): String {
        return when {
            hz >= 1000.0 -> String.format(Locale.US, "%.3f kHz", hz / 1000.0)
            hz >= 100.0 -> String.format(Locale.US, "%.1f Hz", hz)
            else -> String.format(Locale.US, "%.2f Hz", hz)
        }
    }

    private fun fmtTime(ns: Long): String {
        return if (ns < 1_000_000L) {
            String.format(Locale.US, "%.0f us", ns / 1000.0)
        } else {
            String.format(Locale.US, "%.1f ms", ns / 1e6)
        }
    }
}

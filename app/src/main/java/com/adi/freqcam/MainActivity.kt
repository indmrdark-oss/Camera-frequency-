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
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale
import kotlin.math.min

class MainActivity : Activity() {

    private lateinit var prefs: SharedPreferences
    private lateinit var freqTv: TextView
    private lateinit var statusTv: TextView
    private lateinit var diagTv: TextView
    private lateinit var plot: PlotView
    private lateinit var btnExp: Button
    private lateinit var btnHold: Button

    private val analyzer = Analyzer()

    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null
    private var camIds: List<String> = emptyList()
    private var camIdx = 0
    private var camDevice: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var reader: ImageReader? = null

    @Volatile private var hold = false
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
    private var nrOff = false
    private var edgeOff = false
    private var curW = 0
    private var curH = 0
    private var curId = ""
    private var camInfo = ""
    private var expIdx = 0
    private val expMult = longArrayOf(1, 4, 16, 64, 256)
    private var lastEvalMs = 0L
    private var lumaAcc = 0f
    private var lumaN = 0
    private var askedPerm = false

    private var rows = FloatArray(0)
    private val cellSum = FloatArray(Analyzer.GX * Analyzer.GY)
    private val cellCnt = IntArray(Analyzer.GX * Analyzer.GY)
    private val cellMean = FloatArray(Analyzer.GX * Analyzer.GY)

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
            openCamera()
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
        b.setOnClickListener { onClick() }
        b.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        return b
    }

    private fun buildUi() {
        val scroll = ScrollView(this)
        scroll.setBackgroundColor(Color.rgb(11, 15, 20))
        scroll.isFillViewport = true
        scroll.fitsSystemWindows = true

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(16), dp(12), dp(16), dp(16))

        val title = mkText(14f, Color.rgb(143, 163, 181), true)
        title.text = "FREQCAM  ·  LED frequency via camera"
        root.addView(title)

        freqTv = mkText(54f, Color.rgb(90, 100, 110), true)
        freqTv.typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        freqTv.text = "— — —"
        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        lp.topMargin = dp(8)
        root.addView(freqTv, lp)

        statusTv = mkText(15f, Color.rgb(200, 210, 220), false)
        statusTv.text = "Starting camera..."
        root.addView(statusTv)

        plot = PlotView(this)
        val pp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(230))
        pp.topMargin = dp(10)
        root.addView(plot, pp)

        val hint = mkText(13f, Color.rgb(143, 163, 181), false)
        hint.text = "Put the LED almost touching the camera lens (blurry is fine) or let it light a white sheet. " +
            "Hold still for 2-3 s. Blink counting (below ~20 Hz) needs 2-4 s."
        val hp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        hp.topMargin = dp(8)
        root.addView(hint, hp)

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        btnHold = mkBtn("HOLD") { toggleHold() }
        btnExp = mkBtn("EXP") { cycleExposure() }
        val btnCam = mkBtn("CAM") { switchCamera() }
        val btnCal = mkBtn("CAL") { doCalibrate() }
        row.addView(btnHold)
        row.addView(btnExp)
        row.addView(btnCam)
        row.addView(btnCal)
        val rp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        rp.topMargin = dp(8)
        root.addView(row, rp)

        diagTv = mkText(11f, Color.rgb(110, 130, 145), true)
        val dpm = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        dpm.topMargin = dp(10)
        root.addView(diagTv, dpm)

        scroll.addView(root)
        setContentView(scroll)
    }

    private fun setStatus(msg: String) {
        runOnUiThread { statusTv.text = msg }
    }

    private fun toggleHold() {
        hold = !hold
        btnHold.text = if (hold) "RESUME" else "HOLD"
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
        Handler(mainLooper).postDelayed({ openCamera() }, 400)
    }

    private fun calKey(): String = "cal_" + curId + "_" + curW + "x" + curH

    private fun doCalibrate() {
        val pr = lastPeriodRows
        if (pr <= 0.0) {
            Toast.makeText(
                this,
                "Need a clear ROW-SCAN reading first. Point at a steady 50% square wave of known frequency (say 2000 Hz).",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val et = EditText(this)
        et.inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
        et.hint = "true frequency in Hz (0 = clear calibration)"
        AlertDialog.Builder(this)
            .setTitle("Calibrate row time")
            .setMessage("Type the real frequency of the LED you are measuring right now.")
            .setView(et)
            .setPositiveButton("OK") { _, _ ->
                val f = et.text.toString().toDoubleOrNull()
                if (f != null) {
                    if (f <= 0.0) {
                        prefs.edit().remove(calKey()).apply()
                        calRtNs = 0f
                    } else {
                        val rt = (1e9 / (f * pr)).toFloat()
                        prefs.edit().putFloat(calKey(), rt).apply()
                        calRtNs = rt
                    }
                    analyzer.reset()
                }
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ------------------------------------------------------------ camera

    @SuppressLint("MissingPermission")
    private fun openCamera() {
        if (camDevice != null) return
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
            camInfo = "cam " + id + " (" + facing + ") · " + curW + "x" + curH + " · " + level +
                (if (manual) "" else " · NO MANUAL EXPOSURE")
            calRtNs = prefs.getFloat(calKey(), 0f)
            skewNs = 0L
            lastPeriodRows = 0.0
            updateExp()
            analyzer.reset()
            setStatus("Opening camera " + id + "...")
            mgr.openCamera(id, stateCb, h)
        } catch (e: Exception) {
            setStatus("Camera error: " + e.message)
        }
    }

    private val stateCb = object : CameraDevice.StateCallback() {
        override fun onOpened(device: CameraDevice) {
            camDevice = device
            createSession(device)
        }

        override fun onDisconnected(device: CameraDevice) {
            device.close()
            camDevice = null
        }

        override fun onError(device: CameraDevice, error: Int) {
            device.close()
            camDevice = null
            setStatus("Camera error code " + error)
        }
    }

    @Suppress("DEPRECATION")
    private fun createSession(device: CameraDevice) {
        val h = bgHandler ?: return
        try {
            val rd = ImageReader.newInstance(curW, curH, ImageFormat.YUV_420_888, 3)
            rd.setOnImageAvailableListener({ r -> onImage(r) }, h)
            reader = rd
            device.createCaptureSession(
                listOf(rd.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(s: CameraCaptureSession) {
                        session = s
                        applyRequest()
                        setStatus("Measuring...")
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
        try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(rd.surface)
            b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            if (minFocus > 0f) b.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f)
            if (manual) {
                b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, expNs)
                b.set(CaptureRequest.SENSOR_SENSITIVITY, isoCur)
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, maxOf(frameDurNs, expNs))
            }
            if (nrOff) b.set(CaptureRequest.NOISE_REDUCTION_MODE, CameraMetadata.NOISE_REDUCTION_MODE_OFF)
            if (edgeOff) b.set(CaptureRequest.EDGE_MODE, CameraMetadata.EDGE_MODE_OFF)
            s.setRepeatingRequest(b.build(), capCb, bgHandler)
        } catch (e: Exception) {
            setStatus("Request error: " + e.message)
        }
    }

    private fun closeCamera() {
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
            if (rows.size != h) rows = FloatArray(h)
            java.util.Arrays.fill(cellSum, 0f)
            java.util.Arrays.fill(cellCnt, 0)
            var total = 0L
            var totalN = 0
            val step = 8
            for (row in 0 until h) {
                val base = row * rs
                val cy = row * Analyzer.GY / h
                var s = 0
                var cnt = 0
                var c = 0
                while (c < w) {
                    val v = buf.get(base + c * ps).toInt() and 0xFF
                    s += v
                    cnt++
                    val cell = cy * Analyzer.GX + c * Analyzer.GX / w
                    cellSum[cell] += v.toFloat()
                    cellCnt[cell]++
                    c += step
                }
                rows[row] = s.toFloat() / cnt
                total += s
                totalN += cnt
            }
            for (i in cellMean.indices) {
                cellMean[i] = if (cellCnt[i] > 0) cellSum[i] / cellCnt[i] else 0f
            }
            val mean = total.toFloat() / totalN

            val (rtNs, src) = rowTime(h)
            analyzer.setRowTimeNs(rtNs)
            analyzer.addFrame(image.timestamp, rows, h, cellMean, mean)

            // simple auto-gain so the LED stays in a usable brightness range
            if (manual) {
                lumaAcc += mean
                lumaN++
                if (lumaN >= 8) {
                    val avg = lumaAcc / lumaN
                    lumaAcc = 0f
                    lumaN = 0
                    var ni = isoCur
                    if (avg < 60f) ni = (isoCur * 1.5f).toInt() + 1
                    else if (avg > 205f) ni = (isoCur / 1.5f).toInt()
                    ni = ni.coerceIn(isoMin, isoMax)
                    if (ni != isoCur) {
                        isoCur = ni
                        applyRequest()
                    }
                }
            }

            val now = SystemClock.elapsedRealtime()
            if (now - lastEvalMs >= 500) {
                lastEvalMs = now
                val res = analyzer.evaluate()
                lastPeriodRows = if (res.mode == 1) res.periodRows else 0.0
                val diag = buildDiag(res, rtNs, src, h)
                runOnUiThread { showResult(res, diag) }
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
        val rowMin = 3e9 / (rtNs * h)
        return camInfo + "\n" +
            "exp " + fmtTime(expNs) + " · ISO " + isoCur + " · " + String.format(Locale.US, "%.1f", res.fps) + " fps\n" +
            "row " + String.format(Locale.US, "%.1f", rtNs / 1000.0) + " us (" + src + ") · readout " +
            String.format(Locale.US, "%.1f", readoutMs) + " ms\n" +
            "blink 1-" + fmtHz(0.35 * res.fps) + " | time-scan 8-500 Hz | row-scan " + fmtHz(rowMin) + "-" + fmtHz(maxHz) +
            "\nlight " + String.format(Locale.US, "%.0f", res.meanLuma.toDouble()) + "/255"
    }

    private fun showResult(r: Result, diag: String) {
        if (hold) return
        if (r.hz > 0.0) {
            freqTv.text = fmtHz(r.hz)
            freqTv.setTextColor(Color.rgb(57, 255, 136))
        } else {
            freqTv.text = "— — —"
            freqTv.setTextColor(Color.rgb(90, 100, 110))
        }
        statusTv.text = r.msg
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

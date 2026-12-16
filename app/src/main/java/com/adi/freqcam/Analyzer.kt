package com.adi.freqcam

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

class Result(
    val hz: Double,
    val mode: Int,            // 0 none, 1 row-scan, 2 time-scan, 3 blink
    val conf: Float,
    val msg: String,
    val periodRows: Double,   // only for mode 1 (used by calibration)
    val meanLuma: Float,
    val fps: Double,
    val trace: FloatArray?,
    val spectrum: FloatArray?,
    val peakIndex: Int
)

internal class SpecFrame(val t: Long, val p: DoubleArray, val g: FloatArray)

class Analyzer {

    companion object {
        const val NFFT = 4096
        const val GX = 8
        const val GY = 8
        const val CAP = 600
        const val GROUP = 16
        const val WINDOW_NS = 1_000_000_000L
        const val BLINK_WINDOW_S = 4.0
        const val C_LO = 8.0
        const val C_HI = 500.0
        const val C_STEP = 0.5
    }

    private val frames = ArrayList<SpecFrame>()
    private val tBuf = DoubleArray(CAP)
    private val cellBuf = Array(GX * GY) { FloatArray(CAP) }
    private var head = 0
    private var count = 0
    private var rowTimeNs = 20000.0
    private var lastProfile = FloatArray(0)
    private var lastMean = 0f

    private val re = DoubleArray(NFFT)
    private val im = DoubleArray(NFFT)
    private val cosT = DoubleArray(NFFT / 2) { cos(2.0 * PI * it / NFFT) }
    private val sinT = DoubleArray(NFFT / 2) { -sin(2.0 * PI * it / NFFT) }

    @Synchronized
    fun setRowTimeNs(ns: Double) {
        rowTimeNs = ns
    }

    @Synchronized
    fun reset() {
        frames.clear()
        head = 0
        count = 0
        lastProfile = FloatArray(0)
    }

    private fun fft() {
        val n = NFFT
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]; re[i] = re[j]; re[j] = tr
                val ti = im[i]; im[i] = im[j]; im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val half = len shr 1
            val step = n / len
            var i = 0
            while (i < n) {
                var k = 0
                for (m in 0 until half) {
                    val wr = cosT[k]
                    val wi = sinT[k]
                    val a = i + m
                    val b = a + half
                    val xr = re[b] * wr - im[b] * wi
                    val xi = re[b] * wi + im[b] * wr
                    re[b] = re[a] - xr
                    im[b] = im[a] - xi
                    re[a] += xr
                    im[a] += xi
                    k += step
                }
                i += len
            }
            len = len shl 1
        }
    }

    @Synchronized
    fun addFrame(tNs: Long, rows: FloatArray, n: Int, cells: FloatArray, mean: Float) {
        lastMean = mean

        // temporal buffers (for blink counting)
        tBuf[head] = tNs / 1e9
        for (c in 0 until GX * GY) cellBuf[c][head] = cells[c]
        head = (head + 1) % CAP
        if (count < CAP) count++

        if (n < 64 || n > NFFT) return
        if (lastProfile.size != n) lastProfile = FloatArray(n)
        System.arraycopy(rows, 0, lastProfile, 0, n)

        // linear detrend
        var sx = 0.0
        var sy = 0.0
        var sxx = 0.0
        var sxy = 0.0
        for (i in 0 until n) {
            val y = rows[i].toDouble()
            sx += i
            sy += y
            sxx += i.toDouble() * i
            sxy += i * y
        }
        val nn = n.toDouble()
        val den = nn * sxx - sx * sx
        val slope = if (den != 0.0) (nn * sxy - sx * sy) / den else 0.0
        val icpt = (sy - slope * sx) / nn

        java.util.Arrays.fill(re, 0.0)
        java.util.Arrays.fill(im, 0.0)
        val taper = (n * 0.1).toInt().coerceAtLeast(1)
        for (i in 0 until n) {
            var w = 1.0
            if (i < taper) {
                w = 0.5 - 0.5 * cos(PI * i / taper)
            } else if (i >= n - taper) {
                w = 0.5 - 0.5 * cos(PI * (n - 1 - i) / taper)
            }
            re[i] = (rows[i] - (icpt + slope * i)) * w
        }
        fft()
        val half = NFFT / 2
        val p = DoubleArray(half)
        for (k in 0 until half) p[k] = re[k] * re[k] + im[k] * im[k]

        // row groups for the timestamp (coherent) method
        val groups = n / GROUP
        val g = FloatArray(groups)
        for (j in 0 until groups) {
            var s = 0f
            for (r in j * GROUP until (j + 1) * GROUP) s += rows[r]
            g[j] = s / GROUP
        }

        frames.add(SpecFrame(tNs, p, g))
        while (frames.isNotEmpty() && tNs - frames[0].t > WINDOW_NS) frames.removeAt(0)
    }

    private fun estimateFps(): Double {
        if (count < 3) return 0.0
        val m = min(count, 30)
        val i1 = (head - 1 + CAP) % CAP
        val i0 = (head - m + CAP) % CAP
        val dt = tBuf[i1] - tBuf[i0]
        return if (dt > 0) (m - 1) / dt else 0.0
    }

    private fun interp(a0: Double, b0: Double, c0: Double): Double {
        val a = ln(a0 + 1e-12)
        val b = ln(b0 + 1e-12)
        val c = ln(c0 + 1e-12)
        val d = a - 2.0 * b + c
        if (d > -1e-12) return 0.0
        var delta = 0.5 * (a - c) / d
        if (delta < -0.5) delta = -0.5
        if (delta > 0.5) delta = 0.5
        return delta
    }

    @Synchronized
    fun evaluate(): Result {
        val rt = rowTimeNs * 1e-9
        val fps = estimateFps()
        val n = lastProfile.size
        val trace: FloatArray? = if (n > 0) lastProfile.copyOf() else null

        var fStrong: Result? = null
        var fWeak: Result? = null

        // ---- Method 1: row-scan (FFT inside each frame, averaged over 1 s) ----
        if (frames.size >= 4 && n >= 64) {
            val half = NFFT / 2
            val sum = DoubleArray(half)
            for (fr in frames) {
                val p = fr.p
                for (k in 0 until half) sum[k] += p[k]
            }
            val kMin = ceil(0.9 * NFFT / n).toInt().coerceAtLeast(3)
            val kMax = (NFFT * 0.4).toInt()
            val seg = DoubleArray(kMax - kMin + 1) { sum[kMin + it] }
            java.util.Arrays.sort(seg)
            val med = seg[seg.size / 2] + 1e-9
            var pk = kMin
            var pmax = 0.0
            for (k in kMin..kMax) {
                if (sum[k] > pmax) {
                    pmax = sum[k]
                    pk = k
                }
            }
            val snr = pmax / med
            val interior = pk > kMin + 1 && pk < kMax - 1 && sum[pk] > sum[pk - 1] && sum[pk] >= sum[pk + 1]
            if (interior && snr >= 30.0) {
                val kf = pk + interp(sum[pk - 1], sum[pk], sum[pk + 1])
                val hz = kf / (NFFT * rt)
                val cyc = kf * n / NFFT
                val per = NFFT / kf
                val conf = min(1.0, ln(snr) / ln(3000.0)).toFloat()
                val spec = FloatArray(kMax + 1) { if (it >= kMin) sqrt(sum[it] / pmax).toFloat() else 0f }
                if (cyc >= 3.0) {
                    fStrong = Result(hz, 1, conf, "ROW-SCAN · ${(conf * 100).toInt()}%", per, lastMean, fps, trace, spec, pk)
                } else {
                    fWeak = Result(hz, 1, conf * 0.4f, "ROW-SCAN (rough, ±10%) · ${(conf * 40).toInt()}%", per, lastMean, fps, trace, spec, pk)
                }
            }
        }

        // ---- Method 2: time-scan (coherent, uses frame timestamps) ----
        var cRes: Result? = null
        if (fStrong == null && frames.size >= 12 && n >= 64) {
            val span = (frames[frames.size - 1].t - frames[0].t) * 1e-9
            if (span >= 0.6) cRes = evalCoherent(rt, fps, trace)
        }

        // ---- Method 3: blink counting ----
        var bRes: Result? = null
        if (fStrong == null && cRes == null) bRes = evalBlink(fps)

        val r = fStrong ?: cRes ?: bRes ?: fWeak
        if (r != null) return r

        val msg = when {
            lastMean < 4f -> "Too dark: put the LED almost touching the camera lens"
            frames.size < 4 -> "Warming up..."
            else -> "No pattern: put the LED right on the lens (blurry is fine) or light a white sheet with it"
        }
        return Result(0.0, 0, 0f, msg, 0.0, lastMean, fps, trace, null, -1)
    }

    private fun evalCoherent(rt: Double, fps: Double, trace: FloatArray?): Result? {
        var sum = 0.0
        var cnt = 0
        for (fr in frames) {
            for (v in fr.g) {
                sum += v
                cnt++
            }
        }
        if (cnt == 0) return null
        val mu = sum / cnt
        val nGrid = ((C_HI - C_LO) / C_STEP).toInt() + 1
        val dtG = GROUP * rt
        val tRef = frames[0].t
        val pw = DoubleArray(nGrid)
        for (gi in 0 until nGrid) {
            val w = 2.0 * PI * (C_LO + gi * C_STEP)
            val stepC = cos(w * dtG)
            val stepS = -sin(w * dtG)
            var sr = 0.0
            var si = 0.0
            for (fr in frames) {
                val tt = (fr.t - tRef) * 1e-9 + 0.5 * dtG
                val ang = -w * tt
                var qr = cos(ang)
                var qi = sin(ang)
                val g = fr.g
                for (j in g.indices) {
                    val y = g[j] - mu
                    sr += y * qr
                    si += y * qi
                    val nr = qr * stepC - qi * stepS
                    qi = qr * stepS + qi * stepC
                    qr = nr
                }
            }
            pw[gi] = sr * sr + si * si
        }
        val tmp = pw.copyOf()
        java.util.Arrays.sort(tmp)
        val med = tmp[nGrid / 2] + 1e-9
        var pk = 0
        var pmax = 0.0
        for (i in 0 until nGrid) {
            if (pw[i] > pmax) {
                pmax = pw[i]
                pk = i
            }
        }
        val snr = pmax / med
        if (pk < 2 || pk > nGrid - 3 || snr < 50.0) return null
        val delta = interp(pw[pk - 1], pw[pk], pw[pk + 1])
        val hz = C_LO + (pk + delta) * C_STEP
        val conf = min(1.0, ln(snr) / ln(20000.0)).toFloat()
        val spec = FloatArray(nGrid) { sqrt(pw[it] / pmax).toFloat() }
        return Result(hz, 2, conf, "TIME-SCAN · ${(conf * 100).toInt()}%", 0.0, lastMean, fps, trace, spec, pk)
    }

    private fun evalBlink(fps: Double): Result? {
        if (count < 10) return null
        val tEnd = tBuf[(head - 1 + CAP) % CAP]
        val ord = IntArray(count)
        var m = 0
        for (j in 0 until count) {
            val ii = (head - count + j + CAP) % CAP
            if (tEnd - tBuf[ii] <= BLINK_WINDOW_S) {
                ord[m] = ii
                m++
            }
        }
        if (m < 10) return null

        val tmp = FloatArray(m)
        var bestCell = -1
        var bestAmp = 0f
        var bestLo = 0f
        for (c in 0 until GX * GY) {
            val cb = cellBuf[c]
            for (j in 0 until m) tmp[j] = cb[ord[j]]
            java.util.Arrays.sort(tmp, 0, m)
            val lo = tmp[(m * 0.05).toInt()]
            val hi = tmp[((m - 1) * 0.95).toInt()]
            if (hi - lo > bestAmp) {
                bestAmp = hi - lo
                bestCell = c
                bestLo = lo
            }
        }
        if (bestCell < 0 || bestAmp < 10f) return null

        val v = FloatArray(m)
        val ts = DoubleArray(m)
        for (j in 0 until m) {
            v[j] = cellBuf[bestCell][ord[j]]
            ts[j] = tBuf[ord[j]]
        }
        val mid = bestLo + 0.5f * bestAmp
        val thHi = bestLo + 0.65f * bestAmp
        val thLo = bestLo + 0.35f * bestAmp
        val cross = ArrayList<Double>()
        var high = v[0] >= thHi
        for (i in 1 until m) {
            if (!high && v[i] >= thHi) {
                high = true
                val d = v[i] - v[i - 1]
                var fr = if (d > 1e-6f) ((mid - v[i - 1]) / d).toDouble() else 1.0
                if (fr < 0.0) fr = 0.0
                if (fr > 1.0) fr = 1.0
                cross.add(ts[i - 1] + (ts[i] - ts[i - 1]) * fr)
            } else if (high && v[i] <= thLo) {
                high = false
            }
        }
        if (cross.size < 2) return null
        val nP = cross.size - 1
        val per = (cross[cross.size - 1] - cross[0]) / nP
        if (per <= 0.0) return null
        var var2 = 0.0
        for (i in 1 until cross.size) {
            val d = (cross[i] - cross[i - 1]) - per
            var2 += d * d
        }
        val cv = sqrt(var2 / nP) / per
        val hz = 1.0 / per
        if (cv > 0.25) return null
        if (fps > 0 && hz > 0.35 * fps) return null
        val conf = (min(0.9, 0.3 + 0.15 * nP) * (1.0 - min(1.0, cv * 2.0))).toFloat()
        return Result(hz, 3, conf, "BLINK COUNT · ${(conf * 100).toInt()}% (only valid if the LED visibly blinks)", 0.0, lastMean, fps, v, null, -1)
    }
}

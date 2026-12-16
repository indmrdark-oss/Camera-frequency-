package com.adi.freqcam

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

class Result(
    val hz: Double,
    val mode: Int,            // 0 none, 1 row-scan, 2 time-scan, 3 blink
    val conf: Float,
    val msg: String,
    val periodRows: Double,   // only for mode 1 (used by calibration)
    val fps: Double,
    val roiRows: Int,
    val trace: FloatArray?,
    val spectrum: FloatArray?,
    val peakIndex: Int
)

internal class SpecFrame(val t: Long, val p: DoubleArray, val g: FloatArray, val r0: Int)

class Analyzer {

    companion object {
        const val NFFT = 4096
        const val CAP = 600
        const val GROUP = 16
        const val MIN_ROWS = 16
        const val WINDOW_NS = 1_000_000_000L
        const val BLINK_WINDOW_S = 4.0
        const val C_LO = 8.0
        const val C_HI = 500.0
        const val C_STEP = 0.5
    }

    private val frames = ArrayList<SpecFrame>()
    private val tBuf = DoubleArray(CAP)
    private val vBuf = FloatArray(CAP)
    private var head = 0
    private var count = 0
    private var rowTimeNs = 20000.0
    private var lastTrace = FloatArray(0)
    private var lastN = 0
    private var lastH = 0
    private var lastLevel = 0f

    private val re = DoubleArray(NFFT)
    private val im = DoubleArray(NFFT)
    private val tmpD = DoubleArray(NFFT)
    private val basis = Array(4) { DoubleArray(NFFT) }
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
        lastTrace = FloatArray(0)
        lastN = 0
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

    // removes a polynomial trend of the given order (1 = line, 3 = cubic) from y[0 until n]
    private fun detrend(y: FloatArray, n: Int, order: Int, out: DoubleArray) {
        val m = order + 1
        for (k in 0 until m) {
            val b = basis[k]
            for (i in 0 until n) {
                val x = if (n > 1) 2.0 * i / (n - 1) - 1.0 else 0.0
                b[i] = x.pow(k)
            }
            for (j in 0 until k) {
                val bj = basis[j]
                var dot = 0.0
                for (i in 0 until n) dot += b[i] * bj[i]
                for (i in 0 until n) b[i] -= dot * bj[i]
            }
            var nrm = 0.0
            for (i in 0 until n) nrm += b[i] * b[i]
            nrm = sqrt(nrm)
            if (nrm < 1e-12) nrm = 1.0
            for (i in 0 until n) b[i] /= nrm
        }
        for (i in 0 until n) out[i] = y[i].toDouble()
        for (k in 0 until m) {
            val b = basis[k]
            var dot = 0.0
            for (i in 0 until n) dot += out[i] * b[i]
            for (i in 0 until n) out[i] -= dot * b[i]
        }
    }

    private fun prune(tNs: Long) {
        while (frames.isNotEmpty() && tNs - frames[0].t > WINDOW_NS) frames.removeAt(0)
    }

    /**
     * rows[0 until n] = brightness of each sensor row inside the tracking box,
     * r0 = sensor row where the box starts, frameH = total sensor rows,
     * level = brightest value inside the box (used for blink counting).
     */
    @Synchronized
    fun addFrame(tNs: Long, rows: FloatArray, n: Int, r0: Int, frameH: Int, level: Float) {
        tBuf[head] = tNs / 1e9
        vBuf[head] = level
        head = (head + 1) % CAP
        if (count < CAP) count++
        lastH = frameH
        lastLevel = level
        lastN = n
        prune(tNs)
        if (n < MIN_ROWS || n > NFFT) return

        val order = if (n >= 0.6 * frameH) 1 else 3
        detrend(rows, n, order, tmpD)
        if (lastTrace.size != n) lastTrace = FloatArray(n)
        for (i in 0 until n) lastTrace[i] = tmpD[i].toFloat()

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
            re[i] = tmpD[i] * w
        }
        fft()
        val half = NFFT / 2
        val p = DoubleArray(half)
        for (k in 0 until half) p[k] = re[k] * re[k] + im[k] * im[k]

        // row groups for the timestamp method (only when the box fills most of the frame)
        val g: FloatArray
        if (n >= 0.6 * frameH) {
            val groups = n / GROUP
            g = FloatArray(groups)
            for (j in 0 until groups) {
                var s = 0f
                for (r in j * GROUP until (j + 1) * GROUP) s += rows[r]
                g[j] = s / GROUP
            }
        } else {
            g = FloatArray(0)
        }
        frames.add(SpecFrame(tNs, p, g, r0))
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
        val n = lastN
        val full = n >= 0.6 * lastH
        val trace: FloatArray? = if (n >= MIN_ROWS && lastTrace.size == n) lastTrace.copyOf() else null

        var fStrong: Result? = null

        // ---- Method 1: row-scan (FFT across the sensor rows inside the box) ----
        if (frames.size >= 4 && n >= MIN_ROWS) {
            val half = NFFT / 2
            val sum = DoubleArray(half)
            for (fr in frames) {
                val p = fr.p
                for (k in 0 until half) sum[k] += p[k]
            }
            val cycMin = if (full) 0.9 else 2.0
            val kMin = ceil(cycMin * NFFT / n).toInt().coerceAtLeast(3)
            val kMax = (NFFT * 0.4).toInt()
            if (kMax - kMin > 12) {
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
                if (interior && snr >= 12.0) {
                    val kf = pk + interp(sum[pk - 1], sum[pk], sum[pk + 1])
                    val hz = kf / (NFFT * rt)
                    val cyc = kf * n / NFFT
                    val per = NFFT / kf
                    val conf = min(1.0, ln(snr) / ln(1000.0)).toFloat()
                    val spec = FloatArray(kMax + 1) { if (it >= kMin) sqrt(sum[it] / pmax).toFloat() else 0f }
                    if (cyc >= 3.0) {
                        fStrong = Result(hz, 1, conf, "ROW-SCAN · " + (conf * 100).toInt() + "%", per, fps, n, trace, spec, pk)
                    }
                }
            }
        }

        // ---- Method 2: time-scan (needs the LED to fill most of the frame) ----
        var cRes: Result? = null
        if (fStrong == null && full) {
            var cnt = 0
            var tFirst = 0L
            var tLast = 0L
            for (fr in frames) {
                if (fr.g.isNotEmpty()) {
                    if (cnt == 0) tFirst = fr.t
                    tLast = fr.t
                    cnt++
                }
            }
            if (cnt >= 12 && (tLast - tFirst) * 1e-9 >= 0.6) cRes = evalCoherent(rt, fps, trace, n)
        }

        // ---- Method 3: blink counting ----
        var bRes: Result? = null
        if (fStrong == null && cRes == null) bRes = evalBlink(fps, n)

        val r = fStrong ?: cRes ?: bRes
        if (r != null) return r

        val msg = when {
            count < 10 -> "Warming up..."
            lastLevel < 35f -> "No light found. Aim at the LED, or tap it on the screen to lock on."
            n < MIN_ROWS -> "LED is too small in the image (" + n + " rows). Try FOCUS NEAR to blur it bigger, or move closer."
            !full -> "No clear stripes. A small LED reads above ~" + String.format(java.util.Locale.US, "%.1f", 3.0 / (n * rt) / 1000.0) +
                " kHz, or when it blinks slowly (under ~20 Hz). For 20 Hz - 3 kHz bring it closer so it fills the view."
            else -> "No pattern found. Try EXP (shorter exposure) or bring the LED closer."
        }
        return Result(0.0, 0, 0f, msg, 0.0, fps, n, trace, null, -1)
    }

    private fun evalCoherent(rt: Double, fps: Double, trace: FloatArray?, roi: Int): Result? {
        val use = ArrayList<SpecFrame>()
        for (fr in frames) if (fr.g.isNotEmpty()) use.add(fr)
        if (use.size < 12) return null
        val mj = rowMeans(use) ?: return null
        val minG = mj.size
        val nGrid = ((C_HI - C_LO) / C_STEP).toInt() + 1
        val dtG = GROUP * rt
        val tRef = use[0].t
        val pw = DoubleArray(nGrid)
        for (gi in 0 until nGrid) {
            val w = 2.0 * PI * (C_LO + gi * C_STEP)
            val stepC = cos(w * dtG)
            val stepS = -sin(w * dtG)
            var sr = 0.0
            var si = 0.0
            for (fr in use) {
                val tt = (fr.t - tRef) * 1e-9 + (fr.r0 + 0.5 * GROUP) * rt
                val ang = -w * tt
                var qr = cos(ang)
                var qi = sin(ang)
                val g = fr.g
                for (j in 0 until minG) {
                    val y = g[j] - mj[j]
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
        return Result(hz, 2, conf, "TIME-SCAN · " + (conf * 100).toInt() + "%", 0.0, fps, roi, trace, spec, pk)
    }

    // average of every row group over all frames = the static scene (bulb shape, curtain, vignetting)
    private fun rowMeans(use: List<SpecFrame>): DoubleArray? {
        var minG = Int.MAX_VALUE
        for (fr in use) if (fr.g.size < minG) minG = fr.g.size
        if (minG == Int.MAX_VALUE || minG < 8) return null
        val mj = DoubleArray(minG)
        for (fr in use) {
            for (j in 0 until minG) mj[j] += fr.g[j].toDouble()
        }
        val cntF = use.size.toDouble()
        for (j in 0 until minG) mj[j] = mj[j] / cntF
        return mj
    }

    // energy of one light frequency inside each frame, summed over frames (does not need frame timestamps)
    private fun energyAt(use: List<SpecFrame>, mj: DoubleArray, rt: Double, f: Double): Double {
        val w = 2.0 * PI * f
        val dtG = GROUP * rt
        val stepC = cos(w * dtG)
        val stepS = -sin(w * dtG)
        var total = 0.0
        for (fr in use) {
            val ang = -w * (fr.r0 + 0.5 * GROUP) * rt
            var qr = cos(ang)
            var qi = sin(ang)
            var sr = 0.0
            var si = 0.0
            val g = fr.g
            for (j in 0 until mj.size) {
                val y = g[j] - mj[j]
                sr += y * qr
                si += y * qi
                val nr = qr * stepC - qi * stepS
                qi = qr * stepS + qi * stepC
                qr = nr
            }
            total += sr * sr + si * si
        }
        return total
    }

    /**
     * Finds the true time per sensor row (in ns) from a light of known frequency.
     * Needs the light to fill most of the view. Returns -1 if no clear fit.
     */
    @Synchronized
    fun fitRowTime(trueHz: Double): Double {
        val use = ArrayList<SpecFrame>()
        for (fr in frames) if (fr.g.isNotEmpty()) use.add(fr)
        if (use.size < 10) return -1.0
        val mj = rowMeans(use) ?: return -1.0
        val base = rowTimeNs * 1e-9
        var best = -1.0
        var bestE = 0.0
        var sumE = 0.0
        var cntE = 0
        var s = 0.4
        while (s <= 1.6001) {
            val e = energyAt(use, mj, base * s, trueHz)
            sumE += e
            cntE++
            if (e > bestE) {
                bestE = e
                best = base * s
            }
            s += 0.004
        }
        if (best <= 0.0 || cntE == 0) return -1.0
        val meanE = sumE / cntE
        if (bestE < 2.2 * meanE) return -1.0
        // refine around the best value
        var best2 = best
        var bestE2 = bestE
        var k = -20
        while (k <= 20) {
            val rt = best * (1.0 + k * 0.0002)
            val e = energyAt(use, mj, rt, trueHz)
            if (e > bestE2) {
                bestE2 = e
                best2 = rt
            }
            k++
        }
        return best2 * 1e9
    }

    private fun evalBlink(fps: Double, roi: Int): Result? {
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

        val v = FloatArray(m)
        val ts = DoubleArray(m)
        for (j in 0 until m) {
            v[j] = vBuf[ord[j]]
            ts[j] = tBuf[ord[j]]
        }
        val sorted = v.copyOf()
        java.util.Arrays.sort(sorted)
        val lo = sorted[(m * 0.05).toInt()]
        val hi = sorted[((m - 1) * 0.95).toInt()]
        val amp = hi - lo
        if (amp < 40f) return null

        val mid = lo + 0.5f * amp
        val thHi = lo + 0.65f * amp
        val thLo = lo + 0.35f * amp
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
        return Result(hz, 3, conf, "BLINK COUNT · " + (conf * 100).toInt() + "% (valid only if the LED visibly blinks)", 0.0, fps, roi, v, null, -1)
    }
}

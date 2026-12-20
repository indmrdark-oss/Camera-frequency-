package com.adi.slowfreq

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** Everything the screen needs after one measurement. */
class Analysis(
    val status: Int,
    val msg: String,
    val fs: Double,
    val durS: Double,
    val frames: Int,
    val freq: Double,          // best estimate (Hz), 0 if none
    val sd: Double,            // 1-sigma uncertainty (Hz)
    val fFft: Double,          // whole-record FFT peak
    val fEdge: Double,         // edge timing estimate, NaN if none
    val edgeSd: Double,
    val cycles: Int,
    val jitMs: Double,
    val seg: DoubleArray,      // one frequency per second of video
    val spread: Double,        // (max-min)/mean of the per-second values
    val contrast: Double,      // flicker size in brightness levels
    val trace: FloatArray?,    // detrended brightness, a few cycles
    val traceStepMs: Double,   // time between trace samples
    val spec: FloatArray?,     // spectrum 0 .. fs/2, 0..1
    val specPeak: Int          // index of the peak inside spec, -1 if none
) {
    companion object {
        fun fail(status: Int, msg: String): Analysis =
            Analysis(
                status, msg, 0.0, 0.0, 0, 0.0, 0.0, 0.0, Double.NaN, 0.0, 0, 0.0,
                DoubleArray(0), 0.0, 0.0, null, 0.0, null, -1
            )
    }
}

object Dsp {

    const val ST_OK = 0
    const val ST_UNSTABLE = 1
    const val ST_NO_FLICKER = 2
    const val ST_TOO_FAST = 3
    const val ST_ERROR = 4

    fun nextPow2(n: Int): Int {
        var p = 1
        while (p < n) p = p shl 1
        return p
    }

    /** In-place iterative radix-2 FFT. */
    fun fft(re: DoubleArray, im: DoubleArray, inverse: Boolean) {
        val n = re.size
        var j = 0
        for (i in 1 until n) {
            var bit = n shr 1
            while ((j and bit) != 0) {
                j = j xor bit
                bit = bit shr 1
            }
            j = j xor bit
            if (i < j) {
                val tr = re[i]
                re[i] = re[j]
                re[j] = tr
                val ti = im[i]
                im[i] = im[j]
                im[j] = ti
            }
        }
        var len = 2
        while (len <= n) {
            val ang = 2.0 * PI / len * (if (inverse) 1.0 else -1.0)
            val wr = cos(ang)
            val wi = sin(ang)
            val half = len / 2
            var i = 0
            while (i < n) {
                var cr = 1.0
                var ci = 0.0
                for (k in 0 until half) {
                    val a = i + k
                    val b = a + half
                    val vr = re[b] * cr - im[b] * ci
                    val vi = re[b] * ci + im[b] * cr
                    re[b] = re[a] - vr
                    im[b] = im[a] - vi
                    re[a] = re[a] + vr
                    im[a] = im[a] + vi
                    val ncr = cr * wr - ci * wi
                    ci = cr * wi + ci * wr
                    cr = ncr
                }
                i += len
            }
            len = len shl 1
        }
        if (inverse) {
            for (i in 0 until n) {
                re[i] /= n.toDouble()
                im[i] /= n.toDouble()
            }
        }
    }

    class Spec(val mag: DoubleArray, val df: Double)

    /** Hann-windowed, zero-padded magnitude spectrum of x[from until from+len]. */
    fun hannSpectrum(x: DoubleArray, from: Int, len: Int, fs: Double, pad: Int): Spec {
        val nfft = nextPow2(len * pad)
        val re = DoubleArray(nfft)
        val im = DoubleArray(nfft)
        var mean = 0.0
        for (i in 0 until len) mean += x[from + i]
        mean /= len.toDouble()
        for (i in 0 until len) {
            val w = 0.5 - 0.5 * cos(2.0 * PI * (i + 0.5) / len)
            re[i] = (x[from + i] - mean) * w
        }
        fft(re, im, false)
        val half = nfft / 2
        val mag = DoubleArray(half + 1)
        for (k in 0..half) mag[k] = sqrt(re[k] * re[k] + im[k] * im[k])
        return Spec(mag, fs / nfft)
    }

    /** Strongest peak between fLo and fHi with parabolic refinement. Returns [freq, sharpness]. */
    fun peakIn(s: Spec, fLo: Double, fHi: Double): DoubleArray? {
        val m = s.mag
        val k0 = max(1, ceil(fLo / s.df).toInt())
        val k1 = min(m.size - 2, floor(fHi / s.df).toInt())
        if (k1 <= k0) return null
        var k = k0
        for (i in k0..k1) {
            if (m[i] > m[k]) k = i
        }
        val a = ln(m[k - 1] + 1e-12)
        val b = ln(m[k] + 1e-12)
        val c = ln(m[k + 1] + 1e-12)
        val den = a - 2.0 * b + c
        var d = if (abs(den) > 1e-12) 0.5 * (a - c) / den else 0.0
        if (d > 1.0) d = 1.0
        if (d < -1.0) d = -1.0
        val tmp = DoubleArray(k1 - k0 + 1)
        for (i in tmp.indices) tmp[i] = m[k0 + i]
        tmp.sort()
        val med = tmp[tmp.size / 2] + 1e-12
        return doubleArrayOf((k + d) * s.df, m[k] / med)
    }

    /** Linear resampling onto an even time grid (handles small timestamp jitter). Returns fs in out[0]. */
    fun resampleUniform(x: DoubleArray, t: DoubleArray, fsOut: DoubleArray): DoubleArray {
        val n = x.size
        val fs = (n - 1) / (t[n - 1] - t[0])
        fsOut[0] = fs
        val dt = 1.0 / fs
        val m = floor((t[n - 1] - t[0]) * fs).toInt() + 1
        val out = DoubleArray(m)
        var j = 0
        for (i in 0 until m) {
            val tt = t[0] + i * dt
            while (j < n - 2 && t[j + 1] < tt) j++
            val d = t[j + 1] - t[j]
            var a = if (d <= 0.0) 0.0 else (tt - t[j]) / d
            if (a < 0.0) a = 0.0
            if (a > 1.0) a = 1.0
            out[i] = x[j] * (1.0 - a) + x[j + 1] * a
        }
        return out
    }

    /** Subtract a moving average (removes slow brightness drift and auto-exposure wander). */
    fun detrend(x: DoubleArray, fs: Double, winS: Double): DoubleArray {
        val n = x.size
        var w = (winS * fs).roundToInt()
        if (w < 3) w = 3
        if (w % 2 == 0) w++
        val cs = DoubleArray(n + 1)
        for (i in 0 until n) cs[i + 1] = cs[i] + x[i]
        val out = DoubleArray(n)
        val h = w / 2
        for (i in 0 until n) {
            val a = max(0, i - h)
            val b = min(n, i + h + 1)
            out[i] = x[i] - (cs[b] - cs[a]) / (b - a)
        }
        return out
    }

    private fun bandpass(x: DoubleArray, fs: Double, f0: Double, rel: Double): DoubleArray {
        val n = x.size
        val nfft = nextPow2(n)
        val re = DoubleArray(nfft)
        val im = DoubleArray(nfft)
        for (i in 0 until n) re[i] = x[i]
        fft(re, im, false)
        val lo = f0 * (1.0 - rel)
        val hi = f0 * (1.0 + rel)
        val df = fs / nfft
        for (k in 0..nfft / 2) {
            val f = k * df
            if (f < lo || f > hi) {
                re[k] = 0.0
                im[k] = 0.0
                if (k > 0 && k < nfft / 2) {
                    re[nfft - k] = 0.0
                    im[nfft - k] = 0.0
                }
            }
        }
        fft(re, im, true)
        val out = DoubleArray(n)
        for (i in 0 until n) out[i] = re[i]
        return out
    }

    /**
     * Time between rising zero-crossings of the band-passed signal, fitted with a straight line.
     * Returns [freq, sigma, cycles, jitter_ms] or null.
     */
    fun edgeTiming(x: DoubleArray, fs: Double, f0: Double): DoubleArray? {
        val y = bandpass(x, fs, f0, 0.35)
        val skip = (fs / f0 * 1.5).toInt()
        val a0 = skip
        val a1 = y.size - skip
        if (a1 - a0 < 8) return null
        val times = ArrayList<Double>()
        for (i in a0 until a1 - 1) {
            if (y[i] < 0.0 && y[i + 1] >= 0.0) {
                val fr = -y[i] / (y[i + 1] - y[i])
                times.add((i + fr) / fs)
            }
        }
        val kN = times.size
        if (kN < 4) return null
        var kb = 0.0
        var tb = 0.0
        for (i in 0 until kN) {
            kb += i
            tb += times[i]
        }
        kb /= kN
        tb /= kN
        var sxx = 0.0
        var sxy = 0.0
        for (i in 0 until kN) {
            sxx += (i - kb) * (i - kb)
            sxy += (i - kb) * (times[i] - tb)
        }
        val period = sxy / sxx
        val t0 = tb - period * kb
        var ss = 0.0
        for (i in 0 until kN) {
            val r = times[i] - (t0 + period * i)
            ss += r * r
        }
        val s = sqrt(ss / max(1, kN - 2))
        val sT = s / sqrt(sxx)
        val f = 1.0 / period
        return doubleArrayOf(f, f * f * sT, kN.toDouble(), s * 1000.0)
    }

    /**
     * sig = brightness of the light per frame, ts = frame time in seconds.
     * Search range: 8 Hz up to 0.45 * frame rate.
     */
    fun analyze(sig: DoubleArray, ts: DoubleArray): Analysis {
        val n0 = sig.size
        if (n0 < 24 || ts.size != n0) return Analysis.fail(ST_ERROR, "too few frames to measure")
        if (ts[n0 - 1] - ts[0] <= 0.0) return Analysis.fail(ST_ERROR, "bad frame timestamps")
        val fsBox = DoubleArray(1)
        val x = resampleUniform(sig, ts, fsBox)
        val fs = fsBox[0]
        val n = x.size
        val dur = n / fs
        val xd = detrend(x, fs, 0.15)

        // flicker size: 5th..95th percentile of the detrended signal
        val srt = xd.copyOf()
        srt.sort()
        val contrast = srt[(0.95 * (n - 1)).toInt()] - srt[(0.05 * (n - 1)).toInt()]

        fun fail(st: Int, msg: String): Analysis {
            return Analysis(
                st, msg, fs, dur, n, 0.0, 0.0, 0.0, Double.NaN, 0.0, 0, 0.0,
                DoubleArray(0), 0.0, contrast, null, 0.0, null, -1
            )
        }
        if (contrast < 2.0) return fail(ST_NO_FLICKER, "no flicker seen in the green box")

        val full = hannSpectrum(xd, 0, n, fs, 8)
        val fLo = max(8.0, 3.0 / dur)
        val fHi = 0.45 * fs
        val k0 = ceil(fLo / full.df).toInt()
        val k1 = floor(fHi / full.df).toInt()
        val k2 = floor(0.5 * fs / full.df).toInt()
        if (k1 <= k0 + 2) return fail(ST_ERROR, "frame rate too low for this range")
        var main = 0.0
        for (k in k0..k1) if (full.mag[k] > main) main = full.mag[k]
        var nyq = 0.0
        var kn = k1 + 1
        while (kn <= k2 && kn < full.mag.size) {
            if (full.mag[kn] > nyq) nyq = full.mag[kn]
            kn++
        }
        if (nyq > 0.8 * main) {
            return fail(
                ST_TOO_FAST,
                "light is faster than " + (0.45 * fs).roundToInt() + " Hz, the limit of this frame rate. Use a higher fps."
            )
        }
        val pk = peakIn(full, fLo, fHi) ?: return fail(ST_ERROR, "no spectrum")
        val fFft = pk[0]
        if (pk[1] < 5.0) return fail(ST_NO_FLICKER, "no clear single frequency")

        // frequency of every full second of video
        val w = fs.roundToInt()
        val segList = ArrayList<Double>()
        var s0 = 0
        while (s0 + w <= n) {
            val sp = hannSpectrum(xd, s0, w, fs, 8)
            val p = peakIn(sp, max(fLo, 3.0), fHi)
            if (p != null) segList.add(p[0])
            s0 += w
        }
        val seg = segList.toDoubleArray()

        // edge timing over the whole record
        var fBest = fFft
        var sd = fFft * 0.002
        var fEdge = Double.NaN
        var edgeSd = 0.0
        var cycles = 0
        var jit = 0.0
        val e = edgeTiming(xd, fs, fFft)
        if (e != null) {
            fEdge = e[0]
            edgeSd = e[1]
            cycles = e[2].toInt()
            jit = e[3]
            if (abs(fEdge - fFft) / fFft < 0.01 && jit * 1e-3 * fEdge < 0.12) {
                fBest = fEdge
                sd = max(edgeSd, fEdge * 1e-4)
            }
        }
        var spread = 0.0
        if (seg.size >= 2) {
            var lo = seg[0]
            var hi = seg[0]
            for (v in seg) {
                if (v < lo) lo = v
                if (v > hi) hi = v
            }
            spread = (hi - lo) / fBest
        }
        val ok = spread < 0.03
        val st = if (ok) ST_OK else ST_UNSTABLE
        val msg = if (ok) "every second agrees" else "seconds disagree by " + String.format(java.util.Locale.US, "%.1f", spread * 100.0) + " %"

        // small picture data: 8 cycles of the signal and the spectrum
        val tn = min(n, max(40, (8.0 / fBest * fs).roundToInt()))
        val trace = FloatArray(tn)
        for (i in 0 until tn) trace[i] = xd[i].toFloat()
        val bins = 400
        val specOut = FloatArray(bins)
        val kMaxAll = min(k2, full.mag.size - 1)
        var norm = 1e-12
        for (k in k0..kMaxAll) if (full.mag[k] > norm) norm = full.mag[k]
        for (b in 0 until bins) {
            val ka = (b.toLong() * kMaxAll / bins).toInt()
            var kb2 = ((b + 1).toLong() * kMaxAll / bins).toInt()
            if (kb2 <= ka) kb2 = ka + 1
            var mv = 0.0
            for (k in ka until min(kb2, kMaxAll + 1)) {
                if (k >= k0 && full.mag[k] > mv) mv = full.mag[k]
            }
            specOut[b] = min(1.0, mv / norm).toFloat()
        }
        val peakIdx = ((fBest / (0.5 * fs)) * bins).toInt().coerceIn(0, bins - 1)

        return Analysis(
            st, msg, fs, dur, n, fBest, sd, fFft, fEdge, edgeSd, cycles, jit,
            seg, spread, contrast, trace, 1000.0 / fs, specOut, peakIdx
        )
    }
}

package com.adi.slowfreq

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import java.nio.ByteBuffer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

class VideoResult(
    val analysis: Analysis,
    val snapshot: Bitmap?,
    val box: FloatArray?,   // x0, y0, x1, y1 in 0..1 of the snapshot (already rotated for display)
    val info: String
)

/**
 * Reads a recorded video frame by frame, finds the flickering light by itself
 * (the place where brightness changes the most over time), turns it into one brightness
 * number per frame and hands that to Dsp.analyze.
 * The video is only read, never written or copied anywhere.
 */
object VideoAnalyzer {

    private fun err(msg: String): VideoResult =
        VideoResult(Analysis.fail(Dsp.ST_ERROR, msg), null, null, "")

    fun analyze(
        setup: (MediaExtractor) -> Unit,
        captureFps: Double,
        hint: FloatArray?,
        progress: (Int) -> Unit
    ): VideoResult {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            setup(ex)
            var track = -1
            var fmt: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: ""
                if (mime.startsWith("video/")) {
                    track = i
                    fmt = f
                    break
                }
            }
            if (track < 0 || fmt == null) return err("no video found in this file")
            ex.selectTrack(track)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: return err("unknown video type")
            val w = fmt.getInteger(MediaFormat.KEY_WIDTH)
            val h = fmt.getInteger(MediaFormat.KEY_HEIGHT)
            val rot = if (fmt.containsKey(MediaFormat.KEY_ROTATION)) fmt.getInteger(MediaFormat.KEY_ROTATION) else 0

            // count the frames first so memory can be planned
            var total = 0
            while (true) {
                if (ex.sampleTime < 0L) break
                total++
                if (!ex.advance()) break
            }
            ex.seekTo(0L, MediaExtractor.SEEK_TO_CLOSEST_SYNC)
            if (total < 24) return err("video has only " + total + " frames")

            val px = (80_000_000L / max(total, 1)).toInt().coerceIn(4000, 60000)
            val b = max(1, ceil(sqrt(w.toDouble() * h / px)).toInt())
            val sw = max(8, w / b)
            val sh = max(8, h / b)
            val step = max(1, b / 2)
            val row = ByteArray(w * 2 + 64)

            fmt.setInteger(
                MediaFormat.KEY_COLOR_FORMAT,
                MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible
            )
            val dec = MediaCodec.createDecoderByType(mime)
            codec = dec
            dec.configure(fmt, null, null, 0)
            dec.start()

            val frames = ArrayList<ByteArray>(total + 4)
            val ptsUs = ArrayList<Long>(total + 4)
            val info = MediaCodec.BufferInfo()
            var inDone = false
            var outDone = false
            val t0 = SystemClock.elapsedRealtime()
            while (!outDone) {
                if (SystemClock.elapsedRealtime() - t0 > 120_000L) return err("decoding took too long")
                if (!inDone) {
                    val ii = dec.dequeueInputBuffer(5000)
                    if (ii >= 0) {
                        val ib = dec.getInputBuffer(ii)
                        val sz = if (ib != null) ex.readSampleData(ib, 0) else -1
                        if (sz < 0) {
                            dec.queueInputBuffer(ii, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inDone = true
                        } else {
                            dec.queueInputBuffer(ii, 0, sz, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val oi = dec.dequeueOutputBuffer(info, 5000)
                if (oi >= 0) {
                    val real = info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0
                    if (real) {
                        var small: ByteArray? = null
                        val img: Image? = try {
                            dec.getOutputImage(oi)
                        } catch (e: Exception) {
                            null
                        }
                        if (img != null) {
                            try {
                                val pl = img.planes[0]
                                val crop = img.cropRect
                                small = downsample(
                                    pl.buffer, pl.rowStride, pl.pixelStride,
                                    crop.left, crop.top, crop.width(), crop.height(),
                                    b, sw, sh, step, row
                                )
                            } finally {
                                img.close()
                            }
                        } else {
                            val ob = dec.getOutputBuffer(oi)
                            if (ob != null) {
                                val of = dec.outputFormat
                                val stride = if (of.containsKey("stride")) of.getInteger("stride") else w
                                small = downsample(ob, stride, 1, 0, 0, w, h, b, sw, sh, step, row)
                            }
                        }
                        if (small != null) {
                            frames.add(small)
                            ptsUs.add(info.presentationTimeUs)
                            if (frames.size % 20 == 0) progress(min(95, frames.size * 95 / max(total, 1)))
                        }
                    }
                    dec.releaseOutputBuffer(oi, false)
                    if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true
                }
            }
            val n = frames.size
            if (n < 24) return err("could only decode " + n + " frames")
            progress(96)

            // ---- where is the flickering light? ----
            val npx = sw * sh
            val sum = DoubleArray(npx)
            val sum2 = DoubleArray(npx)
            for (fr in frames) {
                for (i in 0 until npx) {
                    val v = (fr[i].toInt() and 0xFF).toDouble()
                    sum[i] += v
                    sum2[i] += v * v
                }
            }
            val sd = DoubleArray(npx)
            for (i in 0 until npx) {
                val m = sum[i] / n
                val vr = sum2[i] / n - m * m
                sd[i] = if (vr > 0.0) sqrt(vr) else 0.0
            }
            var gMax = 0.0
            for (i in 0 until npx) if (sd[i] > gMax) gMax = sd[i]

            var wx0 = 0
            var wx1 = sw - 1
            var wy0 = 0
            var wy1 = sh - 1
            if (hint != null) {
                val rx = (0.30 * sw).toInt()
                val ry = (0.30 * sh).toInt()
                val cx = (hint[0] * sw).toInt()
                val cy = (hint[1] * sh).toInt()
                val ax0 = max(0, cx - rx)
                val ax1 = min(sw - 1, cx + rx)
                val ay0 = max(0, cy - ry)
                val ay1 = min(sh - 1, cy + ry)
                var wMax = 0.0
                for (y in ay0..ay1) for (x in ax0..ax1) if (sd[y * sw + x] > wMax) wMax = sd[y * sw + x]
                if (wMax >= 0.25 * gMax) {
                    wx0 = ax0
                    wx1 = ax1
                    wy0 = ay0
                    wy1 = ay1
                }
            }
            var maxSd = 0.0
            for (y in wy0..wy1) for (x in wx0..wx1) if (sd[y * sw + x] > maxSd) maxSd = sd[y * sw + x]
            val thr = max(1.0, 0.4 * maxSd)
            val idx = ArrayList<Int>()
            val wgt = ArrayList<Double>()
            var minX = sw
            var maxX = 0
            var minY = sh
            var maxY = 0
            for (y in wy0..wy1) {
                for (x in wx0..wx1) {
                    val s = sd[y * sw + x]
                    if (s >= thr) {
                        idx.add(y * sw + x)
                        wgt.add(s)
                        if (x < minX) minX = x
                        if (x > maxX) maxX = x
                        if (y < minY) minY = y
                        if (y > maxY) maxY = y
                    }
                }
            }
            if (idx.isEmpty()) {
                // nothing moves at all: use the brightest spot so the user still sees something
                var bi = 0
                var bv = -1.0
                for (i in 0 until npx) if (sum[i] > bv) {
                    bv = sum[i]
                    bi = i
                }
                idx.add(bi)
                wgt.add(1.0)
                minX = bi % sw
                maxX = minX
                minY = bi / sw
                maxY = minY
            }
            val cnt = idx.size
            val ia = IntArray(cnt) { idx[it] }
            val wa = DoubleArray(cnt) { wgt[it] }
            var wsum = 0.0
            for (v in wa) wsum += v
            val sig = DoubleArray(n)
            for (f in 0 until n) {
                val fr = frames[f]
                var s = 0.0
                for (k in 0 until cnt) s += wa[k] * (fr[ia[k]].toInt() and 0xFF)
                sig[f] = s / wsum
            }

            // ---- time axis ----
            val pts = DoubleArray(n) { ptsUs[it] / 1e6 }
            var mono = true
            for (i in 1 until n) if (pts[i] <= pts[i - 1]) mono = false
            val ptsFps = if (mono) (n - 1) / (pts[n - 1] - pts[0]) else 0.0
            val useFile = mono && captureFps > 0.0 && abs(ptsFps / captureFps - 1.0) < 0.08
            val ts = if (useFile) pts else DoubleArray(n) { it / captureFps }
            val timeNote = if (useFile) {
                "frame times from the file (" + String.format(Locale.US, "%.1f", ptsFps) + " fps)"
            } else {
                "frame times from the chosen " + String.format(Locale.US, "%.0f", captureFps) +
                    " fps (file says " + String.format(Locale.US, "%.1f", ptsFps) + ")"
            }

            val analysis = Dsp.analyze(sig, ts)

            // ---- picture with the green box ----
            val mid = frames[n / 2]
            val bmp = Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
            val pix = IntArray(npx)
            for (i in 0 until npx) {
                val g = mid[i].toInt() and 0xFF
                pix[i] = Color.rgb(g, g, g)
            }
            bmp.setPixels(pix, 0, sw, 0, 0, sw, sh)
            var shown = bmp
            if (rot != 0) {
                val mt = Matrix()
                mt.postRotate(rot.toFloat())
                shown = Bitmap.createBitmap(bmp, 0, 0, sw, sh, mt, true)
            }
            val padX = 2.0f
            val padY = 2.0f
            var bx0 = (minX - padX) / sw
            var by0 = (minY - padY) / sh
            var bx1 = (maxX + 1 + padX) / sw
            var by1 = (maxY + 1 + padY) / sh
            val minHalf = 0.04f
            val cxn = (bx0 + bx1) / 2f
            val cyn = (by0 + by1) / 2f
            if (bx1 - bx0 < 2 * minHalf) {
                bx0 = cxn - minHalf
                bx1 = cxn + minHalf
            }
            if (by1 - by0 < 2 * minHalf) {
                by0 = cyn - minHalf
                by1 = cyn + minHalf
            }
            val box = rotRect(
                floatArrayOf(
                    bx0.coerceIn(0f, 1f), by0.coerceIn(0f, 1f),
                    bx1.coerceIn(0f, 1f), by1.coerceIn(0f, 1f)
                ),
                rot
            )
            progress(100)
            val infoText = w.toString() + "x" + h + " · " + n + " frames · " + timeNote
            return VideoResult(analysis, shown, box, infoText)
        } catch (e: Throwable) {
            return err("could not read the video: " + (e.message ?: e.javaClass.simpleName))
        } finally {
            try {
                codec?.stop()
            } catch (e: Throwable) {
            }
            try {
                codec?.release()
            } catch (e: Throwable) {
            }
            try {
                ex.release()
            } catch (e: Throwable) {
            }
        }
    }

    private fun rotRect(r: FloatArray, rot: Int): FloatArray {
        val a = rotPoint(r[0], r[1], rot)
        val c = rotPoint(r[2], r[3], rot)
        return floatArrayOf(min(a[0], c[0]), min(a[1], c[1]), max(a[0], c[0]), max(a[1], c[1]))
    }

    private fun rotPoint(u: Float, v: Float, rot: Int): FloatArray {
        return when (rot) {
            90 -> floatArrayOf(1f - v, u)
            180 -> floatArrayOf(1f - u, 1f - v)
            270 -> floatArrayOf(v, 1f - u)
            else -> floatArrayOf(u, v)
        }
    }

    /** Average brightness of every b x b block (only every step-th pixel is read, to keep it fast). */
    private fun downsample(
        buf: ByteBuffer, rs: Int, ps: Int, left: Int, top: Int, cw: Int, ch: Int,
        b: Int, sw: Int, sh: Int, step: Int, row: ByteArray
    ): ByteArray {
        val out = ByteArray(sw * sh)
        val sums = IntArray(sw)
        var nx = 0
        var o = 0
        while (o < b) {
            nx++
            o += step
        }
        var ny = 0
        o = 0
        while (o < b) {
            ny++
            o += step
        }
        val cnt = max(1, nx * ny)
        val rowLen = (cw - 1) * ps + 1
        for (by in 0 until sh) {
            java.util.Arrays.fill(sums, 0)
            var oy = 0
            while (oy < b) {
                val y = by * b + oy
                if (y < ch) {
                    val base = (top + y) * rs + left * ps
                    if (base < buf.limit()) {
                        buf.position(base)
                        val take = min(min(rowLen, buf.remaining()), row.size)
                        buf.get(row, 0, take)
                        for (bx in 0 until sw) {
                            var ox = 0
                            var s = 0
                            while (ox < b) {
                                val xi = (bx * b + ox) * ps
                                if (xi < take) s += row[xi].toInt() and 0xFF
                                ox += step
                            }
                            sums[bx] += s
                        }
                    }
                }
                oy += step
            }
            for (bx in 0 until sw) out[by * sw + bx] = (sums[bx] / cnt).toByte()
        }
        return out
    }
}

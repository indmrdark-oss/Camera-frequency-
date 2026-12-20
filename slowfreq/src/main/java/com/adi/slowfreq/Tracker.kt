package com.adi.slowfreq

import java.nio.ByteBuffer
import kotlin.math.max
import kotlin.math.min

/**
 * Finds the brightest light source in the camera frame and keeps a square box around it.
 * Works on a coarse grid (every G-th pixel) of the Y plane.
 */
class Tracker {

    companion object {
        const val G = 4
        const val DECAY = 0.8f
        const val MIN_LIGHT = 35f
    }

    // results (buffer pixel coordinates)
    @Volatile var valid = false
    @Volatile var cx = 0f
    @Volatile var cy = 0f
    @Volatile var side = 0f
    @Volatile var w = 0
    @Volatile var h = 0
    @Volatile var peak = 0          // brightest sample in the whole frame
    @Volatile var boxPeak = 0f      // brightest sample inside the box
    @Volatile var boxMean = 0f

    private var lockX = -1f
    private var lockY = -1f
    private var gw = 0
    private var gh = 0
    private var grid = ByteArray(0)
    private var acc = FloatArray(0)
    private var vis = BooleanArray(0)
    private var queue = IntArray(0)
    private var lost = 0

    @Synchronized
    fun lockAt(x: Float, y: Float) {
        lockX = x
        lockY = y
        lost = 0
        if (!valid) {
            cx = x
            cy = y
        }
    }

    @Synchronized
    fun reset() {
        valid = false
        lockX = -1f
        lost = 0
        java.util.Arrays.fill(acc, 0f)
    }

    @Synchronized
    fun update(buf: ByteBuffer, width: Int, height: Int, rs: Int, ps: Int) {
        w = width
        h = height
        val ngw = width / G
        val ngh = height / G
        if (ngw != gw || ngh != gh) {
            gw = ngw
            gh = ngh
            grid = ByteArray(gw * gh)
            acc = FloatArray(gw * gh)
            vis = BooleanArray(gw * gh)
            queue = IntArray(gw * gh)
            valid = false
            lockX = -1f
        }

        // 1) sample the frame and keep a decaying maximum (so flicker stripes fill in)
        var rawMax = 0
        for (gy in 0 until gh) {
            val base = gy * G * rs
            val rowIdx = gy * gw
            for (gx in 0 until gw) {
                val b = buf.get(base + gx * G * ps)
                val i = rowIdx + gx
                grid[i] = b
                val v = b.toInt() and 0xFF
                if (v > rawMax) rawMax = v
                val a = acc[i] * DECAY
                acc[i] = if (v > a) v.toFloat() else a
            }
        }
        peak = rawMax

        // 2) search window: whole frame, or around the lock point
        var x0 = 0
        var y0 = 0
        var x1 = gw - 1
        var y1 = gh - 1
        if (lockX >= 0f) {
            val rad = (max(0.15f * min(width, height), 2f * side) / G).toInt()
            val lgx = (lockX / G).toInt()
            val lgy = (lockY / G).toInt()
            x0 = max(0, lgx - rad)
            x1 = min(gw - 1, lgx + rad)
            y0 = max(0, lgy - rad)
            y1 = min(gh - 1, lgy + rad)
        }
        var mv = 0f
        var mx = x0
        var my = y0
        for (gy in y0..y1) {
            for (gx in x0..x1) {
                val a = acc[gy * gw + gx]
                if (a > mv) {
                    mv = a
                    mx = gx
                    my = gy
                }
            }
        }

        if (mv < MIN_LIGHT) {
            lost++
            if (lost > 90) {
                valid = false
                lockX = -1f
            }
            measureBox()
            return
        }
        lost = 0

        // 3) flood fill the bright blob around the peak
        val th = max(30f, mv * 0.5f)
        java.util.Arrays.fill(vis, false)
        var qh = 0
        var qt = 0
        val start = my * gw + mx
        queue[qt++] = start
        vis[start] = true
        var minX = mx
        var maxX = mx
        var minY = my
        var maxY = my
        while (qh < qt) {
            val idx = queue[qh++]
            val gx = idx % gw
            val gy = idx / gw
            if (gx < minX) minX = gx
            if (gx > maxX) maxX = gx
            if (gy < minY) minY = gy
            if (gy > maxY) maxY = gy
            if (gx > x0) {
                val j = idx - 1
                if (!vis[j] && acc[j] >= th) {
                    vis[j] = true
                    queue[qt++] = j
                }
            }
            if (gx < x1) {
                val j = idx + 1
                if (!vis[j] && acc[j] >= th) {
                    vis[j] = true
                    queue[qt++] = j
                }
            }
            if (gy > y0) {
                val j = idx - gw
                if (!vis[j] && acc[j] >= th) {
                    vis[j] = true
                    queue[qt++] = j
                }
            }
            if (gy < y1) {
                val j = idx + gw
                if (!vis[j] && acc[j] >= th) {
                    vis[j] = true
                    queue[qt++] = j
                }
            }
        }

        val bw = (maxX - minX + 1) * G
        val bh = (maxY - minY + 1) * G
        val ncx = (minX + maxX + 1) * G / 2f
        val ncy = (minY + maxY + 1) * G / 2f
        var ns = max(bw, bh) * 1.5f + 16f
        val maxSide = min(width, height).toFloat()
        if (ns < 32f) ns = 32f
        if (ns > maxSide) ns = maxSide

        if (!valid) {
            cx = ncx
            cy = ncy
            side = ns
        } else {
            cx += 0.4f * (ncx - cx)
            cy += 0.4f * (ncy - cy)
            side += 0.25f * (ns - side)
        }
        val half = side / 2f
        cx = cx.coerceIn(half, width - half)
        cy = cy.coerceIn(half, height - half)
        valid = true
        lockX = cx
        lockY = cy
        measureBox()
    }

    private fun measureBox() {
        if (!valid || gw == 0) {
            boxPeak = 0f
            boxMean = 0f
            return
        }
        val bx0 = ((cx - side / 2f) / G).toInt().coerceIn(0, gw - 1)
        val bx1 = ((cx + side / 2f) / G).toInt().coerceIn(0, gw - 1)
        val by0 = ((cy - side / 2f) / G).toInt().coerceIn(0, gh - 1)
        val by1 = ((cy + side / 2f) / G).toInt().coerceIn(0, gh - 1)
        var mxv = 0
        var sum = 0L
        var c = 0
        for (gy in by0..by1) {
            for (gx in bx0..bx1) {
                val v = grid[gy * gw + gx].toInt() and 0xFF
                if (v > mxv) mxv = v
                sum += v
                c++
            }
        }
        boxPeak = mxv.toFloat()
        boxMean = if (c > 0) sum.toFloat() / c else 0f
    }
}

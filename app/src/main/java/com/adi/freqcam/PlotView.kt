package com.adi.freqcam

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View

class PlotView(ctx: Context) : View(ctx) {

    private var trace: FloatArray? = null
    private var spec: FloatArray? = null
    private var peak = -1
    private var mode = 0

    private val pTrace = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(57, 255, 136)
        strokeWidth = 3f
        style = Paint.Style.STROKE
    }
    private val pSpec = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 196, 0)
        strokeWidth = 3f
        style = Paint.Style.STROKE
    }
    private val pPeak = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(255, 80, 80)
        strokeWidth = 3f
    }
    private val pText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(120, 140, 155)
        textSize = 26f
    }
    private val path = Path()

    fun setData(t: FloatArray?, s: FloatArray?, p: Int, m: Int) {
        trace = t
        spec = s
        peak = p
        mode = m
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.rgb(5, 8, 11))
        val w = width.toFloat()
        val h = height.toFloat()
        val mid = h * 0.5f
        drawTrace(c, w, 34f, mid - 8f)
        drawSpec(c, w, mid + 34f, h - 6f)
        val label1 = if (mode == 3) "brightness vs time" else "brightness vs sensor row"
        c.drawText(label1, 8f, 24f, pText)
        val label2 = when (mode) {
            1 -> "spectrum (row-scan)"
            2 -> "spectrum 8 - 500 Hz (time-scan)"
            else -> "spectrum"
        }
        c.drawText(label2, 8f, mid + 24f, pText)
    }

    private fun drawTrace(c: Canvas, w: Float, top: Float, bottom: Float) {
        val t = trace
        if (t == null || t.size < 2) return
        var lo = Float.MAX_VALUE
        var hi = -Float.MAX_VALUE
        for (v in t) {
            if (v < lo) lo = v
            if (v > hi) hi = v
        }
        val span = if (hi - lo < 1e-3f) 1f else hi - lo
        path.reset()
        val cols = w.toInt().coerceAtLeast(2)
        for (x in 0 until cols) {
            val i = (x.toLong() * (t.size - 1) / (cols - 1)).toInt()
            val y = bottom - (t[i] - lo) / span * (bottom - top)
            if (x == 0) path.moveTo(0f, y) else path.lineTo(x.toFloat(), y)
        }
        c.drawPath(path, pTrace)
    }

    private fun drawSpec(c: Canvas, w: Float, top: Float, bottom: Float) {
        val s = spec
        if (s == null || s.size < 2) return
        path.reset()
        val cols = w.toInt().coerceAtLeast(2)
        for (x in 0 until cols) {
            val i0 = (x.toLong() * s.size / cols).toInt()
            var i1 = ((x + 1).toLong() * s.size / cols).toInt()
            if (i1 <= i0) i1 = i0 + 1
            if (i1 > s.size) i1 = s.size
            var mx = 0f
            for (i in i0 until i1) if (s[i] > mx) mx = s[i]
            val y = bottom - mx * (bottom - top)
            if (x == 0) path.moveTo(0f, y) else path.lineTo(x.toFloat(), y)
        }
        c.drawPath(path, pSpec)
        if (peak >= 0) {
            val px = peak.toFloat() * w / s.size
            c.drawLine(px, top, px, bottom, pPeak)
        }
    }
}

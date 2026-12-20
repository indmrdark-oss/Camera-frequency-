package com.adi.slowfreq

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.view.View

/** Top: a few cycles of the measured brightness (dots = real frames). Bottom: spectrum. */
class PlotView(ctx: Context) : View(ctx) {

    private var trace: FloatArray? = null
    private var traceMs = 0.0
    private var spec: FloatArray? = null
    private var peak = -1
    private var specMaxHz = 0.0

    private val pTrace = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(57, 255, 136)
        strokeWidth = 3f
        style = Paint.Style.STROKE
    }
    private val pDot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(57, 255, 136)
        style = Paint.Style.FILL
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

    fun setData(t: FloatArray?, stepMs: Double, s: FloatArray?, p: Int, maxHz: Double) {
        trace = t
        traceMs = stepMs
        spec = s
        peak = p
        specMaxHz = maxHz
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.rgb(5, 8, 11))
        val w = width.toFloat()
        val h = height.toFloat()
        val mid = h * 0.5f
        val t = trace
        if (t != null && t.size > 1) {
            c.drawText("brightness of the light, " + String.format(java.util.Locale.US, "%.0f", t.size * traceMs) + " ms", 8f, 24f, pText)
            drawTrace(c, t, w, 34f, mid - 8f)
        } else {
            c.drawText("brightness of the light", 8f, 24f, pText)
        }
        val s = spec
        c.drawText("spectrum 0 - " + String.format(java.util.Locale.US, "%.0f", specMaxHz) + " Hz", 8f, mid + 24f, pText)
        if (s != null && s.size > 1) drawSpec(c, s, w, mid + 34f, h - 6f)
    }

    private fun drawTrace(c: Canvas, t: FloatArray, w: Float, top: Float, bottom: Float) {
        var lo = Float.MAX_VALUE
        var hi = -Float.MAX_VALUE
        for (v in t) {
            if (v < lo) lo = v
            if (v > hi) hi = v
        }
        val span = if (hi - lo < 1e-3f) 1f else hi - lo
        path.reset()
        for (i in t.indices) {
            val x = 6f + i.toFloat() * (w - 12f) / (t.size - 1)
            val y = bottom - (t[i] - lo) / span * (bottom - top)
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        c.drawPath(path, pTrace)
        if (t.size <= 200) {
            for (i in t.indices) {
                val x = 6f + i.toFloat() * (w - 12f) / (t.size - 1)
                val y = bottom - (t[i] - lo) / span * (bottom - top)
                c.drawCircle(x, y, 4f, pDot)
            }
        }
    }

    private fun drawSpec(c: Canvas, s: FloatArray, w: Float, top: Float, bottom: Float) {
        path.reset()
        for (i in s.indices) {
            val x = i.toFloat() * w / (s.size - 1)
            val y = bottom - s[i] * (bottom - top)
            if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
        }
        c.drawPath(path, pSpec)
        if (peak >= 0) {
            val px = peak.toFloat() * w / (s.size - 1)
            c.drawLine(px, top, px, bottom, pPeak)
        }
    }
}

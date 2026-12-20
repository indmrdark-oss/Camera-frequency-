package com.adi.slowfreq

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.widget.FrameLayout

/** Draws the tracking box over the live preview and reports taps. */
class BoxOverlay(ctx: Context) : View(ctx) {

    var onTap: ((Float, Float) -> Unit)? = null
    var label: String = ""
    var orient = 90

    private var valid = false
    private var cx = 0f
    private var cy = 0f
    private var side = 0f
    private var bw = 1
    private var bh = 1

    private val pBox = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(57, 255, 136)
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val pText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(57, 255, 136)
        textSize = 44f
        typeface = android.graphics.Typeface.MONOSPACE
        isFakeBoldText = true
        setShadowLayer(6f, 0f, 0f, Color.BLACK)
    }
    private val pHint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 255, 255, 255)
        textSize = 30f
        setShadowLayer(5f, 0f, 0f, Color.BLACK)
    }
    private val rect = RectF()

    fun setBox(v: Boolean, x: Float, y: Float, s: Float, w: Int, h: Int) {
        valid = v
        cx = x
        cy = y
        side = s
        bw = if (w > 0) w else 1
        bh = if (h > 0) h else 1
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        val vw = width.toFloat()
        val vh = height.toFloat()
        if (!valid) {
            c.drawText("tap the LED to lock on", 16f, vh - 20f, pHint)
            return
        }
        val bu = cx / bw
        val bv = cy / bh
        val u: Float
        val v: Float
        when (orient) {
            90 -> {
                u = 1f - bv
                v = bu
            }
            270 -> {
                u = bv
                v = 1f - bu
            }
            180 -> {
                u = 1f - bu
                v = 1f - bv
            }
            else -> {
                u = bu
                v = bv
            }
        }
        val swap = orient == 90 || orient == 270
        val halfU = if (swap) side / 2f / bh else side / 2f / bw
        val halfV = if (swap) side / 2f / bw else side / 2f / bh
        rect.set((u - halfU) * vw, (v - halfV) * vh, (u + halfU) * vw, (v + halfV) * vh)
        c.drawRect(rect, pBox)
        if (label.isNotEmpty()) {
            val ty = if (rect.top > 60f) rect.top - 14f else rect.bottom + 46f
            c.drawText(label, rect.left, ty, pText)
        }
    }

    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (e.action == MotionEvent.ACTION_UP && width > 0 && height > 0) {
            onTap?.invoke(e.x / width, e.y / height)
            performClick()
        }
        return true
    }

    override fun performClick(): Boolean {
        return super.performClick()
    }
}

/** Camera preview + overlay, kept at the camera's aspect ratio and centred in the available space. */
class PreviewContainer(ctx: Context) : FrameLayout(ctx) {

    val tex = TextureView(ctx)
    val overlay = BoxOverlay(ctx)
    private var ratioW = 3
    private var ratioH = 4

    init {
        addView(tex)
        addView(overlay)
        setBackgroundColor(Color.BLACK)
    }

    fun setRatio(w: Int, h: Int) {
        ratioW = w
        ratioH = h
        requestLayout()
    }

    private fun fitW(w: Int, h: Int): Int {
        return if (w * ratioH <= h * ratioW) w else h * ratioW / ratioH
    }

    private fun fitH(w: Int, h: Int): Int {
        return if (w * ratioH <= h * ratioW) w * ratioH / ratioW else h
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = MeasureSpec.getSize(heightMeasureSpec)
        setMeasuredDimension(w, h)
        val fw = fitW(w, h)
        val fh = fitH(w, h)
        val ws = MeasureSpec.makeMeasureSpec(fw, MeasureSpec.EXACTLY)
        val hs = MeasureSpec.makeMeasureSpec(fh, MeasureSpec.EXACTLY)
        tex.measure(ws, hs)
        overlay.measure(ws, hs)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val w = r - l
        val h = b - t
        val fw = fitW(w, h)
        val fh = fitH(w, h)
        val x = (w - fw) / 2
        val y = (h - fh) / 2
        tex.layout(x, y, x + fw, y + fh)
        overlay.layout(x, y, x + fw, y + fh)
    }
}

/** Frozen picture of the measured scene with the green box and the answer written on it. */
class SnapshotView(ctx: Context) : View(ctx) {

    private var bmp: android.graphics.Bitmap? = null
    private var box: FloatArray? = null
    private var label = ""
    private val dst = RectF()
    private val rect = RectF()

    private val pBox = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(57, 255, 136)
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val pText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.rgb(57, 255, 136)
        textSize = 48f
        typeface = android.graphics.Typeface.MONOSPACE
        isFakeBoldText = true
        setShadowLayer(6f, 0f, 0f, Color.BLACK)
    }
    private val pImg = Paint(Paint.FILTER_BITMAP_FLAG)

    fun setData(b: android.graphics.Bitmap?, bx: FloatArray?, text: String) {
        bmp = b
        box = bx
        label = text
        invalidate()
    }

    override fun onDraw(c: Canvas) {
        c.drawColor(Color.BLACK)
        val b = bmp ?: return
        val vw = width.toFloat()
        val vh = height.toFloat()
        val sc = minOf(vw / b.width, vh / b.height)
        val dw = b.width * sc
        val dh = b.height * sc
        val x0 = (vw - dw) / 2f
        val y0 = (vh - dh) / 2f
        dst.set(x0, y0, x0 + dw, y0 + dh)
        c.drawBitmap(b, null, dst, pImg)
        val bx = box ?: return
        rect.set(x0 + bx[0] * dw, y0 + bx[1] * dh, x0 + bx[2] * dw, y0 + bx[3] * dh)
        c.drawRect(rect, pBox)
        if (label.isNotEmpty()) {
            val ty = if (rect.top > 70f) rect.top - 14f else rect.bottom + 52f
            c.drawText(label, rect.left, ty, pText)
        }
    }
}

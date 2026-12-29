package com.nic.roam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.ClipDrawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.ScrollView
import android.widget.SeekBar
import kotlin.math.roundToInt

internal fun View.dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

internal fun View.sp(v: Float) =
    TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, v, resources.displayMetrics)

/** The look of a switch only; the row around it takes the tap and speaks for it. */
internal class Toggle(context: Context, private val palette: Palette) : View(context) {

    var isOn = false
        set(value) {
            if (field != value) invalidate()
            field = value
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val d = resources.displayMetrics.density

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        setMeasuredDimension(dp(52), dp(32))

    override fun onDraw(canvas: Canvas) {
        paint.color = if (isOn) palette.accent else palette.ink
        if (!isOn) paint.alpha = 51
        canvas.drawRoundRect(0f, 0f, width.toFloat(), height.toFloat(), 16 * d, 16 * d, paint)
        paint.color = if (isOn) palette.accentInk else palette.ink
        canvas.drawCircle((if (isOn) 36 else 16) * d, 16 * d, 12 * d, paint)
    }
}

/**
 * A slider's value in the readout's face. Teko's line box is far taller than its glyphs, so a
 * TextView would push the row apart; this one centres the glyphs in a plain text line.
 */
internal class ValueText(context: Context, face: Typeface, colour: Int) : View(context) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = face
        textSize = sp(22f)
        color = colour
    }
    private val zero = Rect().also { paint.getTextBounds("0", 0, 1, it) }

    var text = ""
        set(value) {
            if (field == value) return
            field = value
            requestLayout()
            invalidate()
        }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        setMeasuredDimension(paint.measureText(text).roundToInt(), sp(22f).roundToInt())

    override fun onDraw(canvas: Canvas) {
        canvas.drawText(text, 0f, height / 2f - zero.exactCenterY(), paint)
    }
}

/** An outlined 7, the icon of the Digits page. */
internal class OutlineSeven(context: Context, colour: Int) : View(context) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.createFromAsset(context.assets, "fonts/Teko-digits-outline.ttf")
        textSize = 32 * resources.displayMetrics.density
        textAlign = Paint.Align.CENTER
        color = colour
        style = Paint.Style.FILL_AND_STROKE
        strokeWidth = 0.7f * resources.displayMetrics.density
    }
    private val bounds = Rect().also { paint.getTextBounds("7", 0, 1, it) }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        setMeasuredDimension(dp(28), dp(28))

    override fun onDraw(canvas: Canvas) {
        canvas.drawText("7", width / 2f, height / 2f - bounds.exactCenterY(), paint)
    }
}

/** A colour to pick. The chosen one gets a ring with a gap, visible on every swatch colour. */
internal class SwatchDot(context: Context, private val colour: Int, private val ring: Int) :
    View(context) {

    var chosen = false
        set(value) {
            if (field != value) invalidate()
            field = value
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val d = resources.displayMetrics.density

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        setMeasuredDimension(dp(44), dp(44))

    override fun onDraw(canvas: Canvas) {
        paint.style = Paint.Style.FILL
        paint.color = colour
        canvas.drawCircle(width / 2f, height / 2f, 16 * d, paint)
        if (!chosen) return
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = 3 * d
        paint.color = ring
        canvas.drawCircle(width / 2f, height / 2f, 20.5f * d, paint)
    }
}

/** Equal cells in one row, or in two where one row would make them narrower than 48 dp. */
internal class SwatchGrid(context: Context) : ViewGroup(context) {

    private var columns = 1

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        columns = if (width >= childCount * dp(48)) childCount else (childCount + 1) / 2
        val cellW = MeasureSpec.makeMeasureSpec(width / columns, MeasureSpec.EXACTLY)
        val cellH = MeasureSpec.makeMeasureSpec(dp(52), MeasureSpec.EXACTLY)
        for (i in 0 until childCount) getChildAt(i).measure(cellW, cellH)
        setMeasuredDimension(width, (childCount + columns - 1) / columns * dp(52))
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            val x = (i % columns) * width / columns
            val y = i / columns * dp(52)
            child.layout(x, y, x + child.measuredWidth, y + child.measuredHeight)
        }
    }
}

/** A thick rounded track with a round thumb that stays inside its ends. */
// The SeekBar mirrors the whole track in right-to-left, so a START fill would be flipped twice.
@SuppressLint("RtlHardcoded")
internal fun SeekBar.styleAsSlider(palette: Palette) {
    fun pill(colour: Int) = GradientDrawable().apply {
        cornerRadius = dp(4).toFloat()
        setColor(colour)
    }
    fun dot(colour: Int, size: Int) = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        setColor(colour)
        setSize(size, size)
    }
    splitTrack = false
    background = null
    // The theme's tints would repaint the drawables below.
    thumbTintList = null
    progressTintList = null
    progressBackgroundTintList = null

    val ink = palette.ink
    val accent = palette.accent
    val track = LayerDrawable(
        arrayOf(
            pill(ink and 0x00FFFFFF or (46 shl 24)),
            ClipDrawable(pill(accent), Gravity.LEFT, ClipDrawable.HORIZONTAL)
        )
    )
    track.setId(0, android.R.id.background)
    track.setId(1, android.R.id.progress)
    for (i in 0..1) {
        track.setLayerHeight(i, dp(8))
        track.setLayerGravity(i, Gravity.CENTER_VERTICAL or Gravity.FILL_HORIZONTAL)
    }
    progressDrawable = track

    // The 4 dp ring in the card colour parts the thumb from the track.
    thumb = LayerDrawable(arrayOf(dot(palette.card, dp(30)), dot(accent, dp(22))))
        .apply { setLayerInset(1, dp(4), dp(4), dp(4), dp(4)) }
    thumbOffset = dp(4)
    setPadding(0, 0, 0, 0)
}

/** A scroll view whose thumb takes any colour; below API 29 the platform's can only come from XML. */
internal class PageScrollView(context: Context, thumbColour: Int) : ScrollView(context) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = thumbColour }

    init {
        clipToPadding = false
        isVerticalScrollBarEnabled = false
        isVerticalFadingEdgeEnabled = true
        setFadingEdgeLength(dp(24))
    }

    // After draw, so the fading edges do not wash the thumb out.
    override fun draw(canvas: Canvas) {
        super.draw(canvas)
        val range = computeVerticalScrollRange()
        if (range <= height) return
        val length = maxOf(dp(32), height * height / range)
        val top = scrollY + (height - length) * scrollY.toFloat() / (range - height)
        val r = dp(2).toFloat()
        canvas.drawRoundRect(width - 2 * r, top, width.toFloat(), top + length, r, r, paint)
    }
}

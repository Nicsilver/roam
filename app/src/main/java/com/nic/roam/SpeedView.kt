package com.nic.roam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Build
import android.os.SystemClock
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ViewConfiguration
import android.view.View
import android.view.WindowInsets
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

enum class SpeedUnit(val pref: String, val perKmh: Float, val distance: String) {
    KMH("kmh", 1f, "km"),
    MPH("mph", 0.621371f, "mi"),
    KNOTS("kn", 0.539957f, "nm");

    companion object {
        fun fromPref(value: String?) = entries.firstOrNull { it.pref == value } ?: KMH
    }
}

/**
 * Draws the whole UI itself so the readout can be placed at an arbitrary offset.
 * All the burn-in mitigation lives here:
 *  - the block jumps to a new spot every few minutes, sliding briefly so the move reads as
 *    intentional rather than a glitch
 *  - hue drift, so no single subpixel carries the load for long
 *  - pure black background and an optional outline digit style, which lights far fewer pixels
 */
class SpeedView(context: Context, attrs: AttributeSet? = null) : View(context, attrs) {

    var speedKmh = 0f
    var hasFix = false
    // Once any fix has arrived, losing it almost always means the phone is parked somewhere the
    // GPS chip has gone quiet, so 0 is a better answer than a "no signal" placeholder.
    var hadFix = false
    var stale = false
    var maxKmh = 0f
    var averageKmh: Float? = null
    var distanceM = 0.0

    var unit = SpeedUnit.KMH
    var roam = true
    var colorShift = true
    var outline = false
    var showMax = true
    var showHeading = true
    var showAverage = false
    var showDistance = false
    var decimals = false
    var baseColor = Color.WHITE
    // HUD use: the phone lies flat under the windshield, which shows the screen reflected.
    var mirror = false
    var speedScale = 1f
    var labelScale = 1f
    // Course over ground in degrees, or -1 when there is none. GPS bearing is meaningless at a
    // standstill, so MainActivity clears it below a small speed rather than us guessing here.
    var headingDeg = -1f
    var moveIntervalSec = 180f

    // Teko (SIL OFL), tall and condensed, for the digits. The outline style uses a second copy
    // converted offline to clean single-line hollow outlines — one line per digit, counters and
    // all. Stroking the solid face at draw time instead would trace both walls of every stem and
    // cross itself at the tight junctions.
    private val fillTypeface =
        Typeface.createFromAsset(context.assets, "fonts/Teko-digits.ttf")
    private val outlineTypeface =
        Typeface.createFromAsset(context.assets, "fonts/Teko-digits-outline.ttf")
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = fillTypeface
    }
    // Widest digit advance per unit of text size. Decimal mode gives every digit this much, so
    // a 1 turning into an 8 cannot shift the number sideways.
    private val digitCell = Paint().let { p ->
        p.typeface = fillTypeface
        p.textSize = 1000f
        (0..9).maxOf { p.measureText(it.toString()) } / 1000f
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.createFromAsset(context.assets, "fonts/Teko-text.ttf")
    }

    private var previewBox: RectF? = null
    private var previewScale = 1f
    private var previewBare = false
    private val inkBounds = Rect()

    /**
     * While the settings page is open the block sits still in [box] instead of roaming, drawn at
     * [scale] of its real size or smaller if it would not fit. Null puts it back in its slot.
     * [bare] leaves out the trip lines and the GPS hint.
     */
    fun showPreview(box: RectF?, scale: Float = 1f, bare: Boolean = false) {
        previewBox = box
        previewScale = scale
        previewBare = bare
        if (box != null) indicatorHideAt = 0L
        invalidate()
    }

    var swipeEnabled = true
    // The drag fraction is in screen heights since the drag began, positive upwards.
    var onBrightnessDragStart: (() -> Unit)? = null
    var onBrightnessDrag: ((Float) -> Unit)? = null
    var onBrightnessDragEnd: (() -> Unit)? = null

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop
    private val minEdgeGuard = 24 * resources.displayMetrics.density
    private var pointerId = 0
    private var downX = 0f
    private var downY = 0f
    private var trackingDrag = false
    private var dragging = false
    private var dragBaseY = 0f
    // Fraction already dragged by fingers that have since lifted.
    private var carried = 0f

    // A plain View clicks on any down/up pair inside it, so an edge swipe for back or the
    // system bars would also open the settings. Only a real tap counts.
    private val tapDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true
        override fun onSingleTapUp(e: MotionEvent): Boolean {
            performClick()
            return true
        }
    })

    private fun endDrag() {
        if (dragging) onBrightnessDragEnd?.invoke()
        dragging = false
        trackingDrag = false
    }

    // A drag that starts inside the system gesture area (back, home, revealing the bars)
    // belongs to the system, never to us.
    private fun startsInGestureArea(x: Float, y: Float): Boolean {
        var l = minEdgeGuard
        var t = minEdgeGuard
        var r = minEdgeGuard
        var b = minEdgeGuard
        val root = rootWindowInsets
        if (root != null && Build.VERSION.SDK_INT >= 29) {
            val g = if (Build.VERSION.SDK_INT >= 30) {
                root.getInsets(WindowInsets.Type.systemGestures())
            } else {
                @Suppress("DEPRECATION")
                root.systemGestureInsets
            }
            l = max(l, g.left.toFloat())
            t = max(t, g.top.toFloat())
            r = max(r, g.right.toFloat())
            b = max(b, g.bottom.toFloat())
        }
        return x < l || x > width - r || y < t || y > height - b
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                pointerId = event.getPointerId(0)
                downX = event.x
                downY = event.y
                dragging = false
                carried = 0f
                trackingDrag = swipeEnabled && !startsInGestureArea(downX, downY)
            }
            MotionEvent.ACTION_POINTER_UP -> {
                if (event.getPointerId(event.actionIndex) == pointerId) {
                    // Hand over to a remaining finger, re-baselined so the value does not jump.
                    val next = if (event.actionIndex == 0) 1 else 0
                    val y = event.getY(next)
                    if (dragging) carried += (dragBaseY - event.getY(event.actionIndex)) / height
                    pointerId = event.getPointerId(next)
                    downX = event.getX(next)
                    downY = y
                    dragBaseY = y
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val i = event.findPointerIndex(pointerId)
                if (i < 0) return true
                val x = event.getX(i)
                val y = event.getY(i)
                if (trackingDrag && !dragging) {
                    val dx = x - downX
                    val dy = y - downY
                    if (abs(dx) > touchSlop || abs(dy) > touchSlop) {
                        if (abs(dy) > abs(dx) * 1.5f) {
                            dragging = true
                            // Start from here so the value does not jump by the slop distance.
                            dragBaseY = y
                            carried = 0f
                            onBrightnessDragStart?.invoke()
                            val cancel = MotionEvent.obtain(event)
                            cancel.action = MotionEvent.ACTION_CANCEL
                            tapDetector.onTouchEvent(cancel)
                            cancel.recycle()
                        } else {
                            // Mostly horizontal drags are not ours; stop looking at this gesture.
                            trackingDrag = false
                        }
                    }
                }
                if (dragging) {
                    onBrightnessDrag?.invoke(carried + (dragBaseY - y) / height)
                    return true
                }
            }
            MotionEvent.ACTION_UP -> {
                if (dragging) {
                    endDrag()
                    return true
                }
            }
            MotionEvent.ACTION_CANCEL -> endDrag()
        }
        return if (dragging) true else tapDetector.onTouchEvent(event)
    }

    private var indicatorPct = 0
    private var indicatorHideAt = 0L
    private val indicatorPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val indicatorText = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.createFromAsset(context.assets, "fonts/Teko-text.ttf")
    }
    // Horizontal extent of the speed block in padded coordinates, for placing the indicator.
    private var blockLeft = 0f
    private var blockRight = 0f
    private var blockTop = 0f
    private var blockBottom = 0f

    /** Shows the brightness bar for a moment; call again to keep it up while dragging. */
    fun flashBrightness(pct: Int) {
        indicatorPct = pct
        indicatorHideAt = SystemClock.elapsedRealtime() + INDICATOR_MS
        invalidate()
    }

    private fun indicatorVisible() = SystemClock.elapsedRealtime() < indicatorHideAt

    private val startedAt = SystemClock.elapsedRealtime()
    private var running = false
    private var sliding = false
    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            invalidate()
            postDelayed(this, if (sliding || indicatorVisible()) SLIDE_FRAME_MS else IDLE_FRAME_MS)
        }
    }

    fun setRunning(value: Boolean) {
        if (running == value) return
        running = value
        removeCallbacks(tick)
        if (value) post(tick)
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        setRunning(false)
    }

    override fun onDraw(canvas: Canvas) {
        canvas.drawColor(Color.BLACK)

        // Padding carries the camera cutout's safe insets; the readout lays out inside them.
        val w = (width - paddingLeft - paddingRight).toFloat()
        val h = (height - paddingTop - paddingBottom).toFloat()
        if (w <= 0f || h <= 0f) return

        val t = (SystemClock.elapsedRealtime() - startedAt) / 1000.0

        paint.typeface = if (outline) outlineTypeface else fillTypeface
        // Labels hang off the unscaled size so the speed slider and the label slider stay
        // independent of each other.
        val baseSize = baseTextSize(w, h)
        val fit = labelFit(w, baseSize * 0.13f * labelScale, baseSize * 0.11f * labelScale)
        val headingSize = baseSize * 0.13f * labelScale * fit
        val smallSize = baseSize * 0.11f * labelScale * fit
        // Not label-scaled: at large label sizes this line would outgrow the screen width.
        val hintSize = baseSize * 0.11f
        val bare = previewBox != null && previewBare
        val hintLine = if (!bare && !hasFix && !hadFix) "searching for GPS" else null
        val statsLine = if (bare) null else statsLine(
            if (showMax && maxKmh > 0f) (maxKmh * unit.perKmh).roundToInt() else null,
            if (showAverage) averageKmh?.let { (it * unit.perKmh).roundToInt() } else null
        )
        val distanceLine = if (!bare && showDistance) distanceLabel(distanceM, unit) else null
        val tripLines = listOfNotNull(statsLine, distanceLine)
        val hintUnderLines = hintLine != null && tripLines.isNotEmpty()

        val speed = speedKmh * unit.perKmh
        val tenths = if (!hasFix) 0 else (speed * 10f).roundToInt().coerceAtLeast(0)
        val digits = when {
            decimals -> (tenths / 10).toString()
            !hasFix -> "0"
            else -> speed.roundToInt().coerceAtLeast(0).toString()
        }
        val bigSize = digitTextSize(
            w, h, baseSize, headingSize, smallSize, hintUnderLines, digits.length
        )
        paint.textSize = bigSize

        val digitsW =
            if (decimals) decimalWidth(digits.length, bigSize) else paint.measureText(digits)
        val gap = baseSize * 0.10f
        // Cap height, not the font's full line height: digits have no descenders, so using
        // the metrics directly would leave the block visibly high in the safe area.
        val digitsH = bigSize * 0.72f
        val headingLine =
            if (showHeading && hasFix && headingDeg >= 0f) headingLabel(headingDeg) else null
        // Average and distance keep changing on the way, and the block's size decides where it
        // sits, so it is sized for their widest values or the readout would creep between moves.
        val steadyBlock = !bare && (showAverage || showDistance)

        // Each label line is a fixed gap plus its own size, so large labels do not open up a
        // wide hole under the digits. At 100% this matches the original spacing.
        var blockH = digitsH
        if (headingLine != null) blockH += gap + headingSize * HEADING_ADVANCE
        // The trip lines sit together, set off from what is above by a single gap.
        val blockRows = if (steadyBlock) tripRows() else tripLines.size
        if (blockRows > 0) blockH += gap + blockRows * smallSize * MAX_ADVANCE
        // The hint goes under whatever lines are showing. Alone it stays outside the block, so
        // the 0 above it sits in the same place as once a fix arrives.
        if (hintUnderLines) blockH += gap + hintSize * HINT_ADVANCE
        // Big labels can be wider than a one-digit speed; the roam range must keep them on screen.
        var blockW = digitsW
        if (headingLine != null) {
            labelPaint.textSize = headingSize
            blockW = max(blockW, labelPaint.measureText(headingLine))
        }
        if (steadyBlock) blockW = max(blockW, tripWidth(smallSize))
        labelPaint.textSize = smallSize
        if (statsLine != null) blockW = max(blockW, labelPaint.measureText(statsLine))
        if (distanceLine != null) blockW = max(blockW, labelPaint.measureText(distanceLine))
        if (hintLine != null) {
            labelPaint.textSize = hintSize
            blockW = max(blockW, labelPaint.measureText(hintLine))
        }

        val margin = min(w, h) * 0.03f
        val ax = ((w - blockW) / 2f - margin).coerceAtLeast(0f)
        // "avg" hangs below its baseline, which can be the bottom edge of the block.
        val below = if (showAverage && !showDistance) max(margin, smallSize * 0.3f) else margin
        val ay = ((h - blockH) / 2f - below).coerceAtLeast(0f)

        var dx = 0f
        var dy = 0f
        sliding = false
        val box = previewBox
        if (roam && box == null) {
            val step = (t / moveIntervalSec).toInt()
            val into = (t - step * moveIntervalSec).toFloat()
            var k = if (step == 0) 1f else (into / SLIDE_SECONDS).coerceIn(0f, 1f)
            k = k * k * (3f - 2f * k)
            sliding = k < 1f
            dx = lerp(slotX(step - 1), slotX(step), k) * ax
            dy = lerp(slotY(step - 1), slotY(step), k) * ay
        }

        val cx = w / 2f + dx
        val top = (h - blockH) / 2f + dy
        blockLeft = cx - blockW / 2f
        blockRight = cx + blockW / 2f
        blockTop = top
        blockBottom = top + blockH

        canvas.save()
        if (box == null) {
            canvas.translate(paddingLeft.toFloat(), paddingTop.toFloat())
            if (mirror) canvas.scale(-1f, 1f, w / 2f, h / 2f)
        } else {
            // Everything that gets drawn: a hint outside the block and the tail of "avg" too.
            // The digits' ink starts below their slot's top; the box has no room for that air.
            paint.getTextBounds("0", 0, 1, inkBounds)
            val air = (digitsH + inkBounds.top).coerceAtLeast(0f)
            var drawnH = blockH - air
            if (hintLine != null && !hintUnderLines) drawnH += gap + hintSize * HINT_ADVANCE
            if (!bare && showAverage && !showDistance) drawnH += smallSize * 0.3f
            val k = minOf(previewScale, box.width() * 0.94f / blockW, box.height() / drawnH)
            canvas.translate(box.centerX(), box.centerY())
            canvas.scale(if (mirror) -k else k, k)
            canvas.translate(-w / 2f, -(top + air + drawnH / 2f))
        }

        val tint = if (colorShift) driftedColor(t) else baseColor
        // Dimming flags a speed that has gone stale while moving. Without a fix the readout is
        // a resting 0, which should look like any other 0.
        val alpha = if (stale && hasFix) 90 else 255

        paint.color = tint
        paint.alpha = alpha
        if (decimals) {
            drawDecimal(canvas, digits, tenths % 10, cx, top + digitsH)
        } else {
            canvas.drawText(digits, cx, top + digitsH, paint)
        }

        labelPaint.color = tint

        var baseline = top + digitsH
        if (headingLine != null) {
            baseline += gap + headingSize * HEADING_ADVANCE
            labelPaint.textSize = headingSize
            labelPaint.alpha = (alpha * 0.62f).toInt()
            canvas.drawText(headingLine, cx, baseline, labelPaint)
        }

        labelPaint.textSize = smallSize
        labelPaint.alpha = (alpha * 0.5f).toInt()
        if (tripLines.isNotEmpty()) baseline += gap
        for (line in tripLines) {
            baseline += smallSize * MAX_ADVANCE
            canvas.drawText(line, cx, baseline, labelPaint)
        }

        if (hintLine != null) {
            labelPaint.textSize = hintSize
            labelPaint.alpha = 110
            canvas.drawText(hintLine, cx, baseline + gap + hintSize * HINT_ADVANCE, labelPaint)
        }

        canvas.restore()
        drawBrightnessIndicator(canvas)
    }

    // Drawn in the same padded, optionally mirrored space as the readout. The bar sits on the
    // left at full size; it only moves right when the speed block reaches into its strip, and
    // only shrinks when neither side has room. The number follows the fill but slides along the
    // bar to stay clear of the block.
    private fun drawBrightnessIndicator(canvas: Canvas) {
        val left = indicatorHideAt - SystemClock.elapsedRealtime()
        if (left <= 0L) return
        val fade = (left / INDICATOR_FADE_MS.toFloat()).coerceAtMost(1f)
        val w = (width - paddingLeft - paddingRight).toFloat()
        val h = (height - paddingTop - paddingBottom).toFloat()
        if (w <= 0f || h <= 0f) return
        val d = resources.displayMetrics.density

        val fullBarW = 28 * d
        val fullGap = 10 * d
        val fullTextSize = 40 * d
        val margin = 12 * d
        val clear = 10 * d
        indicatorText.textSize = fullTextSize
        val fullTextW = indicatorText.measureText("100%")
        val barH = h * 0.8f
        val barTop = (h - barH) / 2f
        val barBottom = barTop + barH

        var barW = fullBarW
        var gap = fullGap
        var textScale = 1f
        val x: Float
        val groupW = fullBarW + fullGap + fullTextW
        val freeRight = w - blockRight - margin - clear
        val freeLeft = blockLeft - margin - clear
        if (freeLeft >= fullBarW) {
            x = margin
        } else if (freeRight >= groupW) {
            x = w - margin - groupW
        } else if (decimals && freeLeft < 8 * d && freeRight < 0.2f * groupW) {
            // A three-digit speed with its decimal spans a portrait screen. A thin bar in the
            // edge margin stays visible, and the number goes above or below the speed.
            x = 2 * d
            barW = (blockLeft - 2 * x).coerceIn(4 * d, fullBarW)
        } else if (freeRight >= freeLeft) {
            textScale = (freeRight / groupW).coerceIn(0.05f, 1f)
            barW *= textScale
            gap *= textScale
            x = w - margin - groupW * textScale
        } else {
            barW = freeLeft.coerceAtLeast(2 * d)
            x = margin
        }

        val a = (255 * fade).toInt()
        canvas.save()
        canvas.translate(paddingLeft.toFloat(), paddingTop.toFloat())
        if (mirror) canvas.scale(-1f, 1f, w / 2f, h / 2f)

        indicatorPaint.color = Color.WHITE
        indicatorPaint.alpha = (a * 0.25f).toInt()
        canvas.drawRoundRect(x, barTop, x + barW, barBottom, barW / 2f, barW / 2f, indicatorPaint)
        indicatorPaint.alpha = a
        val fillTop = barBottom - barH * indicatorPct / 100f
        canvas.save()
        canvas.clipRect(x, fillTop, x + barW, barBottom)
        canvas.drawRoundRect(x, barTop, x + barW, barBottom, barW / 2f, barW / 2f, indicatorPaint)
        canvas.restore()

        // Last resort when no clear spot exists right of the bar: shrink the number, and past
        // a point leave it out rather than cover the readout.
        val nx = x + barW + gap
        var k = textScale
        while (k >= 0.2f) {
            val ts = fullTextSize * k
            indicatorText.textSize = ts
            val tw = indicatorText.measureText("100%")
            val th = ts * 0.7f
            val cy = numberCentre(nx, tw, th, barTop, barBottom, fillTop, w - margin, clear)
            if (cy != null) {
                indicatorText.color = Color.WHITE
                indicatorText.alpha = a
                indicatorText.textAlign = Paint.Align.LEFT
                canvas.drawText("$indicatorPct%", nx, cy + th / 2f, indicatorText)
                break
            }
            k -= 0.1f
        }
        canvas.restore()
    }

    // Vertical centre for the number: at the fill level if that is clear of the speed block,
    // else the nearest clear spot above or below it along the bar. Null when there is none.
    private fun numberCentre(
        nx: Float, tw: Float, th: Float, barTop: Float, barBottom: Float,
        fillTop: Float, rightLimit: Float, clear: Float
    ): Float? {
        if (nx + tw > rightLimit) return null
        val lo = barTop + th / 2f
        val hi = barBottom - th / 2f
        val c = fillTop.coerceIn(lo, hi)
        val overlapsColumn = nx < blockRight + clear && nx + tw > blockLeft - clear
        if (!overlapsColumn) return c
        val above = blockTop - clear - th / 2f
        val below = blockBottom + clear + th / 2f
        if (c <= above || c >= below) return c
        return listOf(above, below).filter { it in lo..hi }.minByOrNull { abs(it - c) }
    }

    private fun decimalWidth(wholeDigits: Int, size: Float) =
        ((wholeDigits + 1) * digitCell + DOT_ADVANCE) * size

    // The digit fonts have no "." and a fallback font would not match, so the dot is drawn here,
    // hollow with the outline face's line weight in outline mode.
    private fun drawDecimal(
        canvas: Canvas, whole: String, tenth: Int, cx: Float, baseline: Float
    ) {
        val size = paint.textSize
        val cell = digitCell * size
        var left = cx - decimalWidth(whole.length, size) / 2f
        for (i in whole.indices) {
            // Right-aligned so a leading 1 leaves no gap after it; spare room on the outside is unseen.
            paint.textAlign = if (i == 0) Paint.Align.RIGHT else Paint.Align.CENTER
            val x = if (i == 0) left + cell else left + cell / 2f
            canvas.drawText(whole, i, i + 1, x, baseline, paint)
            left += cell
        }

        val side = DOT_SIDE * size
        val inset = if (outline) OUTLINE_WEIGHT * size / 2f else 0f
        val dotLeft = left + (DOT_ADVANCE * size - side) / 2f
        if (outline) {
            paint.style = Paint.Style.STROKE
            paint.strokeWidth = OUTLINE_WEIGHT * size
        }
        canvas.drawRect(
            dotLeft + inset, baseline - side + inset,
            dotLeft + side - inset, baseline - inset, paint
        )
        paint.style = Paint.Style.FILL
        left += DOT_ADVANCE * size

        // Not centred in its cell: a narrow 1 would otherwise drift away from the dot.
        paint.textAlign = Paint.Align.LEFT
        canvas.drawText(tenth.toString(), left, baseline, paint)
        paint.textAlign = Paint.Align.CENTER
    }

    private fun driftedColor(t: Double): Int {
        val hsv = FloatArray(3)
        Color.colorToHSV(baseColor, hsv)
        if (hsv[1] < 0.05f) {
            // White has no hue to keep, so tint it faintly and walk the whole wheel.
            val hue = ((t / 720.0 * 360.0) % 360.0).toFloat()
            return Color.HSVToColor(floatArrayOf(hue, 0.20f, 1f))
        }
        // A picked colour should stay recognisably itself, so only sway around its hue.
        hsv[0] = ((hsv[0] + 20f * sin(t / 720.0 * 2.0 * PI).toFloat()) + 360f) % 360f
        return Color.HSVToColor(hsv)
    }

    // R2 low-discrepancy sequence: consecutive slots land far apart and the set fills the
    // safe area evenly, which a plain random pick does not guarantee over a short drive.
    private fun slotX(step: Int) = frac(0.5f + 0.7548776f * step) * 2f - 1f

    private fun slotY(step: Int) = frac(0.5f + 0.5698403f * step) * 2f - 1f

    internal fun headingLabel(deg: Float): String {
        val d = ((deg % 360f) + 360f) % 360f
        val point = COMPASS_8[(d / 45f).roundToInt() % 8]
        return "%s %03d°".format(point, d.roundToInt() % 360)
    }

    private fun frac(v: Float) = v - kotlin.math.floor(v)

    private fun lerp(a: Float, b: Float, k: Float) = a + (b - a) * k

    private fun refWidth(): Float {
        paint.textSize = 100f
        return paint.measureText("188")
    }

    private fun baseTextSize(w: Float, h: Float) = min(w * 0.62f / refWidth() * 100f, h * 0.40f)

    private fun statsLine(max: Int?, average: Int?) =
        listOfNotNull(max?.let { "max $it" }, average?.let { "avg $it" })
            .joinToString("   ")
            .ifEmpty { null }

    // How much to shrink the labels so the widest enabled line fits across the screen. Measured
    // on the widest values each line can hold, so the size does not change as the numbers do.
    private fun labelFit(w: Float, headingSize: Float, smallSize: Float): Float {
        var widest = 0f
        if (showHeading) {
            labelPaint.textSize = headingSize
            widest = labelPaint.measureText("NW 888°")
        }
        widest = max(widest, tripWidth(smallSize))
        return if (widest > 0f) min(1f, w * 0.94f / widest) else 1f
    }

    private fun tripWidth(smallSize: Float): Float {
        labelPaint.textSize = smallSize
        val stats = statsLine(if (showMax) 888 else null, if (showAverage) 888 else null)
        val distance = if (showDistance) "8888 ${unit.distance}" else null
        return listOfNotNull(stats, distance).maxOfOrNull { labelPaint.measureText(it) } ?: 0f
    }

    private fun tripRows() = (if (showMax || showAverage) 1 else 0) + (if (showDistance) 1 else 0)

    // Reserves room for the enabled label lines whether or not they are showing yet, so the
    // digits do not shrink the moment one of them first appears.
    private fun digitTextSize(
        w: Float, h: Float, base: Float, headingSize: Float, smallSize: Float, hintUnderLines: Boolean,
        wholeDigits: Int
    ): Float {
        val gap = base * 0.10f
        var labelsH = 0f
        if (showHeading) labelsH += gap + headingSize * HEADING_ADVANCE
        val rows = tripRows()
        if (rows > 0) labelsH += gap + rows * smallSize * MAX_ADVANCE
        if (hintUnderLines) labelsH += gap + base * 0.11f * HINT_ADVANCE
        // Sized for three whole digits in decimal mode too, so passing 100 does not resize it.
        val widest = if (decimals) decimalWidth(max(3, wholeDigits), 100f) else refWidth()
        val fitWidth = w * 0.94f / widest * 100f
        val fitHeight = ((h * 0.94f - labelsH) / 0.72f).coerceAtLeast(base * 0.3f)
        return min(base * speedScale, min(fitWidth, fitHeight))
    }

    companion object {
        private const val IDLE_FRAME_MS = 250L
        private const val SLIDE_FRAME_MS = 16L
        private const val SLIDE_SECONDS = 1.1f
        private const val INDICATOR_MS = 900L
        private const val INDICATOR_FADE_MS = 400L
        private const val HEADING_ADVANCE = 1.2f
        private const val MAX_ADVANCE = 1.3f
        private const val HINT_ADVANCE = 1.5f
        // Fractions of the text size, matched to the digit faces.
        private const val DOT_SIDE = 0.17f
        private const val DOT_ADVANCE = 0.25f
        private const val OUTLINE_WEIGHT = 0.028f
        private val COMPASS_8 = arrayOf(
            "N", "NE", "E", "SE", "S", "SW", "W", "NW"
        )
    }
}

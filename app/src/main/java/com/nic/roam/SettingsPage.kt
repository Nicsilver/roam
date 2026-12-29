package com.nic.roam

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.AttributeSet
import android.util.TypedValue
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver
import android.view.WindowInsets
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.window.OnBackInvokedCallback
import android.window.OnBackInvokedDispatcher
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.reflect.KMutableProperty0

/**
 * The full screen settings page: a first level with four subpages, one column in portrait and
 * list plus subpage in landscape. The readout behind it stays live in a box pinned on top.
 * Also owns the stored settings, which [load] applies at launch.
 */
class SettingsPage(context: Context, attrs: AttributeSet? = null) : FrameLayout(context, attrs) {

    private enum class Sub(val title: String) {
        DIGITS("Digits"), COLOUR("App colour"), TRIP("Trip and heading"), GUARD("Burn-in guard")
    }

    private class Card(val view: LinearLayout, val clickable: Boolean, val selected: Boolean = false)

    private inner class Slider(
        val label: String,
        private val key: String,
        private val default: Int,
        val max: Int,
        val format: (Int) -> String,
        private val apply: (Int) -> Unit
    ) {
        var progress = default
            set(value) {
                field = value
                apply(value)
            }

        fun load() {
            progress = prefs.getInt(key, default)
        }

        fun save() = prefs.edit().putInt(key, progress).apply()
    }

    private lateinit var activity: Activity
    private lateinit var speed: SpeedView
    private lateinit var prefs: SharedPreferences
    private var palette = Palette.ALL.first()

    var onOpenChanged: () -> Unit = {}
    var onResetTrip: () -> Unit = {}
    var onReleaseNotes: () -> Unit = {}

    var isOpen = false
        private set
    // Null is the first level. Side by side it shows Digits without that counting as opened.
    private var sub: Sub? = null
    private var twoPane = false
    private var geometry = ""
    private var listScroll: ScrollView? = null
    private var subScroll: ScrollView? = null
    private var listY = 0
    private var levelTitle: View? = null

    // The right half side by side, which is all a change of level rebuilds there.
    private var pane: LinearLayout? = null
    private var paneH = 0
    // How many of the binders belong to the list beside it.
    private var listBinders = 0
    private val selectors = mutableMapOf<Sub, (Boolean) -> Unit>()

    private var gpsStatus = ""
    private var gpsStatusAt = 0L

    // Each puts the current values into the views built by the last render.
    private val binders = mutableListOf<() -> Unit>()

    private val handler = Handler(Looper.getMainLooper())
    private val timeout = Runnable { close() }

    private val valueFace by lazy { Typeface.createFromAsset(context.assets, "fonts/Teko-text.ttf") }
    private val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    private val regular = Typeface.create("sans-serif", Typeface.NORMAL)

    private val brightness = Slider("Brightness", "brightness", 80, 100, { "$it%" }) { p ->
        val lp = activity.window.attributes
        lp.screenBrightness = 0.02f + p / 100f * 0.98f
        activity.window.attributes = lp
    }
    private val interval = Slider("Move every", "interval", 2, 9, { "${it + 1} min" }) { p ->
        speed.moveIntervalSec = (p + 1) * 60f
    }
    private val speedSize = Slider("Speed size", "speedsize", 5, 15, { "${50 + it * 10}%" }) { p ->
        speed.speedScale = (50 + p * 10) / 100f
    }
    private val labelSize = Slider("Label size", "labelsize", 0, 8, { "${100 + it * 25}%" }) { p ->
        speed.labelScale = (100 + p * 25) / 100f
    }

    var brightnessPct: Int
        get() = brightness.progress
        set(value) {
            brightness.progress = value
        }

    fun saveBrightness() = brightness.save()

    init {
        // Touches on the empty parts must not reach the readout behind, whose tap opens this.
        isClickable = true
        isSoundEffectsEnabled = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    fun attach(activity: Activity, speed: SpeedView, prefs: SharedPreferences) {
        this.activity = activity
        this.speed = speed
        this.prefs = prefs
        // Rotation and a moving cutout both end up here, since the activity is not recreated.
        speed.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            if (isOpen && geometry != geometryNow()) post { if (isOpen) render() }
        }
    }

    fun load() {
        // "mph" is the boolean older versions stored before there was a third unit.
        speed.unit = prefs.getString("unit", null)?.let { SpeedUnit.fromPref(it) }
            ?: if (prefs.getBoolean("mph", false)) SpeedUnit.MPH else SpeedUnit.KMH
        speed.roam = prefs.getBoolean("roam", true)
        speed.colorShift = prefs.getBoolean("color", false)
        speed.outline = prefs.getBoolean("outline", true)
        speed.showMax = prefs.getBoolean("showmax", false)
        speed.showHeading = prefs.getBoolean("heading", false)
        speed.showAverage = prefs.getBoolean("showavg", false)
        speed.showDistance = prefs.getBoolean("showdist", false)
        speed.decimals = prefs.getBoolean("decimals", false)
        speed.mirror = prefs.getBoolean("mirror", false)
        speed.baseColor = prefs.getInt("colour", Color.WHITE)
        palette = Palette.stored(prefs)
        for (slider in listOf(brightness, interval, speedSize, labelSize)) slider.load()
    }

    // ---- Opening, levels and closing

    fun open() {
        if (isOpen) return
        isOpen = true
        sub = null
        listY = 0
        // Before it shows, so the last visit's subpage is not what gets announced.
        namePane(this, "Settings")
        visibility = VISIBLE
        speed.swipeEnabled = false
        speed.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setBackCallback(true)
        onOpenChanged()
        render()
        keepAwake()
    }

    fun close() {
        if (!isOpen) return
        isOpen = false
        handler.removeCallbacks(timeout)
        setBackCallback(false)
        visibility = GONE
        discardViews()
        speed.showPreview(null)
        speed.swipeEnabled = true
        speed.importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
        onOpenChanged()
    }

    /** One step back: from a subpage to the first level, from there to the readout. */
    fun back() {
        if (sub != null && !twoPane) show(null) else close()
    }

    private fun show(next: Sub?) {
        val previous = sub
        val deeper = next != null
        sub = next
        val half = pane
        if (half != null) {
            fillPane(half)
            refresh()
        } else {
            subScroll = null
            render()
        }
        keepAwake()
        // Side by side the readout box comes first and stays put, or a GPS warning in it would blink.
        val moving = if (half != null) (1 until half.childCount).map(half::getChildAt) else listOfNotNull(getChildAt(0))
        if (moving.isEmpty()) return
        val target = if (deeper) levelTitle else listScroll?.findViewWithTag<View>(previous)
        for (view in moving) {
            view.alpha = 0f
            view.translationX = (if (deeper) dp(24) else -dp(24)).toFloat()
            view.animate().alpha(1f).translationX(0f).setDuration(TRANSITION_MS).start()
        }
        // Focus waits for the slide: a screen reader skips what is still transparent.
        moving.last().animate().withEndAction { target?.let { focus(it) } }
    }

    // Keyboard focus only takes outside touch mode, accessibility focus only with a screen reader.
    private fun focus(view: View) {
        view.requestFocus()
        view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null)
    }

    /** Restarts the auto close. The page is static, so it is the one thing that could burn in. */
    fun keepAwake() {
        if (!isOpen) return
        handler.removeCallbacks(timeout)
        handler.postDelayed(timeout, timeoutMs())
    }

    // Longer where the system's "time to take action" or an accessibility service asks for it.
    private fun timeoutMs(): Long {
        if (Build.VERSION.SDK_INT < 29) return TIMEOUT_MS
        return context.getSystemService(AccessibilityManager::class.java)
            .getRecommendedTimeoutMillis(
                TIMEOUT_MS.toInt(),
                AccessibilityManager.FLAG_CONTENT_CONTROLS or AccessibilityManager.FLAG_CONTENT_TEXT
            ).toLong()
    }

    fun onPause() = handler.removeCallbacks(timeout)

    fun onResume() {
        keepAwake()
        refresh()
    }

    // From targetSdk 36 predictive back skips onBackPressed, so on API 33+ back is caught with
    // a callback that only exists while the page is open; otherwise back leaves the app.
    private val backCallback: Any? by lazy {
        if (Build.VERSION.SDK_INT >= 33) OnBackInvokedCallback { back() } else null
    }

    private fun setBackCallback(enabled: Boolean) {
        if (Build.VERSION.SDK_INT < 33) return
        val callback = backCallback as OnBackInvokedCallback
        if (enabled) {
            activity.onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT, callback
            )
        } else {
            activity.onBackInvokedDispatcher.unregisterOnBackInvokedCallback(callback)
        }
    }

    /** Puts changed values on screen. Does nothing while the page is closed. */
    fun refresh() {
        for (bind in binders) bind()
    }

    private fun changed() {
        refresh()
        speed.invalidate()
        keepAwake()
    }

    // ---- Layout

    private fun geometryNow() = with(speed) {
        "$width $height $paddingLeft $paddingTop $paddingRight $paddingBottom"
    }

    private fun discardViews() {
        removeAllViews()
        binders.clear()
        selectors.clear()
        listScroll = null
        subScroll = null
        pane = null
        levelTitle = null
    }

    private fun render() {
        // A list that has not been laid out yet has nothing to remember.
        listScroll?.let { if (it.isLaidOut) listY = it.scrollY }
        val subY = subScroll?.scrollY ?: 0
        discardViews()
        geometry = geometryNow()

        // The readout's padding carries the camera cutout's safe insets.
        setPadding(speed.paddingLeft, speed.paddingTop, speed.paddingRight, speed.paddingBottom)
        val w = speed.width - speed.paddingLeft - speed.paddingRight
        val h = speed.height - speed.paddingTop - speed.paddingBottom
        twoPane = w > h && w >= dp(560)
        if (twoPane) buildTwoPane(w, h) else buildOnePane(w, h)
        refresh()

        val list = listScroll
        val page = subScroll
        beforeNextDraw {
            list?.let { s ->
                s.scrollTo(0, listY)
                // After a rotation the open subpage's row may be below the fold.
                if (twoPane) s.findViewWithTag<View>(sub ?: Sub.DIGITS)?.let {
                    it.requestRectangleOnScreen(Rect(0, 0, it.width, it.height), true)
                }
            }
            page?.scrollTo(0, subY)
        }
    }

    // Scroll positions only take once laid out, and a posted restore would show a frame at the top.
    private fun beforeNextDraw(action: () -> Unit) {
        viewTreeObserver.addOnPreDrawListener(object : ViewTreeObserver.OnPreDrawListener {
            override fun onPreDraw(): Boolean {
                viewTreeObserver.removeOnPreDrawListener(this)
                action()
                return true
            }
        })
    }

    private fun buildOnePane(w: Int, h: Int) {
        val column = vertical()
        val shown = sub
        val columnW = min(w, dp(MAX_COLUMN_DP))
        val header = header(shown?.title ?: "Settings")
        val content = if (shown == null) firstLevel(compact = false) else subPage(shown, gap = 16)
        content.setPadding(dp(16), 0, dp(16), bottomSpace(16))
        refresh()
        levelTitle = header.getChildAt(1).apply { isFocusable = true }
        // On the page, which outlives the levels: screen readers move to the top of a new pane.
        namePane(this, shown?.title ?: "Settings")

        // The box sizes are for a 915 dp tall phone and shrink with shorter screens. It gives
        // up a little more where that saves the list from scrolling.
        val boxDp = if (shown == null) 168 else 320
        val most = min(dp(boxDp), (boxDp * h.toFloat() / 866).roundToInt())
        val below = dp(if (shown == null) 20 else 16)
        val rest = h - dp(3) - heightAt(header, columnW) - below - heightAt(content, columnW)
        val box = rest.coerceIn(min(dp(112), most), most)

        column.addView(header, rowParams(top = 3))
        column.addView(
            readoutBox(if (shown == null) 0.72f else 1.06f),
            LinearLayout.LayoutParams(MATCH, box).apply { bottomMargin = below }
        )
        val scroll = scroller(content)
        if (shown == null) listScroll = scroll else subScroll = scroll
        column.addView(scroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
        addView(column, LayoutParams(columnW, MATCH, Gravity.CENTER_HORIZONTAL))
    }

    private fun heightAt(v: View, width: Int): Int {
        // Measured before it is attached, it would resolve left-to-right and its icons stay so.
        v.layoutDirection = speed.layoutDirection
        v.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED)
        )
        return v.measuredHeight
    }

    private fun buildTwoPane(w: Int, h: Int) {
        val shown = sub ?: Sub.DIGITS
        val row = LinearLayout(context)

        val leftW = min(dp(384), (w * 0.48f).toInt())
        val left = vertical()
        left.addView(header("Settings"), rowParams(top = 10))
        val list = firstLevel(compact = true, current = shown)
        list.setPadding(dp(16), 0, dp(16), bottomSpace(12))
        listScroll = scroller(list)
        left.addView(listScroll, LinearLayout.LayoutParams(MATCH, 0, 1f).apply { topMargin = dp(2) })
        row.addView(left, LinearLayout.LayoutParams(leftW, MATCH))
        namePane(this, "Settings")
        listBinders = binders.size

        val rightW = min(w - leftW - dp(48), dp(MAX_COLUMN_DP))
        // Wider than its cards, so the scroll thumb has room beside them.
        val side = dp(PANE_SIDE_DP)
        val paneW = rightW + 2 * side
        paneH = h
        val right = vertical()
        pane = right
        fillPane(right)
        row.addView(right, LinearLayout.LayoutParams(paneW, MATCH).apply {
            marginStart = dp(24) - side
            marginEnd = dp(24) - side
        })

        addView(row, LayoutParams(leftW + rightW + dp(48), MATCH, Gravity.CENTER_HORIZONTAL))
    }

    private fun fillPane(right: LinearLayout) {
        val shown = sub ?: Sub.DIGITS
        binders.subList(listBinders, binders.size).clear()
        right.removeAllViews()
        for ((page, select) in selectors) select(page == shown)

        val side = dp(PANE_SIDE_DP)
        val content = subPage(shown, gap = 12)
        content.setPadding(side, 0, side, bottomSpace(20))
        val title = text(shown.title, 17f, palette.ink, medium, lineSp = 22f)
        heading(title)
        title.isFocusable = true
        levelTitle = title
        // The same height for every subpage, so the readout does not jump between them.
        right.addView(readoutBox(0.8f), LinearLayout.LayoutParams(MATCH, (paneH * 0.4f).toInt()).apply {
            topMargin = dp(12)
            marginStart = side
            marginEnd = side
        })
        right.addView(title, rowParams().apply {
            marginStart = side + dp(20)
            bottomMargin = dp(10)
        })
        subScroll = scroller(content)
        right.addView(subScroll, LinearLayout.LayoutParams(MATCH, 0, 1f))
        namePane(right, shown.title)
    }

    // Keeps the last row above the system gesture area.
    private fun bottomSpace(least: Int): Int {
        val insets = speed.rootWindowInsets
        val gesture = if (Build.VERSION.SDK_INT >= 30 && insets != null) {
            insets.getInsets(WindowInsets.Type.systemGestures()).bottom
        } else {
            0
        }
        return max(dp(least), gesture - speed.paddingBottom)
    }

    private fun header(title: String): LinearLayout {
        val row = LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            setPadding(dp(4), 0, dp(16), 0)
        }
        row.addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_back)
            imageTintList = ColorStateList.valueOf(palette.ink)
            setPadding(dp(14), dp(14), dp(14), dp(14))
            background = themeDrawable(android.R.attr.selectableItemBackgroundBorderless)
            contentDescription = "Back"
            isFocusable = true
            setOnClickListener { back() }
        }, LinearLayout.LayoutParams(dp(52), dp(52)))
        val label = text(title, 24f, palette.ink, regular)
        heading(label)
        row.addView(label, LinearLayout.LayoutParams(0, WRAP, 1f).apply { marginStart = dp(4) })
        return row
    }

    // The room the readout is drawn in, with the reason for a missing speed under it.
    @SuppressLint("ClickableViewAccessibility")
    private fun readoutBox(scale: Float): View {
        val box = FrameLayout(context)
        val status = text("", 14f, palette.ink, regular).apply {
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(16), dp(16), 0)
        }
        box.addView(status, LayoutParams(MATCH, WRAP, Gravity.BOTTOM))
        box.isFocusable = true
        box.contentDescription = "Close settings"
        box.setOnClickListener { close() }
        // As on the readout itself: a swipe or a drag across it is not a tap.
        val taps = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent) = true
            override fun onSingleTapUp(e: MotionEvent) = box.performClick()
        })
        box.setOnTouchListener { _, event ->
            taps.onTouchEvent(event)
            true
        }
        box.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
            val warning = status.visibility == VISIBLE
            val rect = Rect(0, 0, box.width, if (warning) status.top else box.height)
            offsetDescendantRectToMyCoords(box, rect)
            // The trip lines make way for the warning, so the digits keep their size.
            speed.showPreview(RectF(rect), scale, bare = warning)
        }
        binders += {
            val message = statusMessage()
            if (status.text.toString() != message) {
                status.text = message
                status.visibility = if (message.isEmpty()) GONE else VISIBLE
                box.contentDescription =
                    if (message.isEmpty()) "Close settings" else "$message. Close settings"
            }
        }
        status.visibility = GONE
        return box
    }

    // Refreshed on every fix and slider step, and each query is a call into the system.
    private fun statusMessage(): String {
        val now = SystemClock.elapsedRealtime()
        if (gpsStatusAt == 0L || now - gpsStatusAt >= STATUS_MS) {
            gpsStatusAt = now
            gpsStatus = queryStatus()
        }
        return gpsStatus
    }

    private fun queryStatus(): String {
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val gpsOn = try {
            lm.isProviderEnabled(LocationManager.GPS_PROVIDER)
        } catch (e: Exception) {
            false
        }
        return when {
            activity.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) !=
                PackageManager.PERMISSION_GRANTED -> "Location permission denied"
            !gpsOn -> "GPS is off. Turn on Location"
            else -> ""
        }
    }

    // ---- Levels

    private fun firstLevel(compact: Boolean, current: Sub? = null): LinearLayout {
        val min = if (compact) 60 else 64
        val content = vertical()
        // Tighter than the subpages, so all of the first level fits under the readout.
        val gap = 12
        group(
            content, 0,
            unitRow(),
            sliderRow(brightness, compact, R.drawable.ic_brightness)
        )
        group(
            content, gap,
            navRow(Sub.DIGITS, OutlineSeven(context, palette.ink), min, current) { digitsSummary() },
            navRow(Sub.COLOUR, icon(R.drawable.ic_colour), min, current) { palette.name },
            navRow(Sub.TRIP, icon(R.drawable.ic_trip), min, current) { tripSummary() },
            navRow(Sub.GUARD, icon(R.drawable.ic_guard), min, current) {
                if (speed.roam) "Moves every ${interval.format(interval.progress)}" else "Off"
            },
            switchRow(
                "HUD mirror", speed::mirror, "mirror", min, icon(R.drawable.ic_mirror)
            ) { "Flips it for the windshield" }
        )
        group(
            content, gap,
            actionRow("Reset trip", R.drawable.ic_reset, compact) { onResetTrip() }.also { card ->
                binders += {
                    val on = speed.showMax || speed.showAverage || speed.showDistance
                    dim(card.view, !on)
                }
            },
            actionRow("Release notes", R.drawable.ic_notes, compact) { onReleaseNotes() }
        )
        return content
    }

    private fun subPage(page: Sub, gap: Int): LinearLayout {
        val content = vertical()
        when (page) {
            Sub.DIGITS -> {
                group(
                    content, 0,
                    swatchRow(),
                    switchRow("Colour drift", speed::colorShift, "color") {
                        "The colour shifts slowly over time"
                    }
                )
                group(
                    content, gap,
                    switchRow("Outline digits", speed::outline, "outline") {
                        "Hollow numbers instead of solid"
                    },
                    switchRow("Show decimals", speed::decimals, "decimals") { "74.3 instead of 74" },
                    sliderRow(speedSize, false)
                )
            }
            Sub.COLOUR -> group(content, 0, appColourRow())
            Sub.TRIP -> {
                group(
                    content, 0,
                    switchRow("Show max speed", speed::showMax, "showmax") {
                        if (speed.maxKmh > 0f) speedNow(speed.maxKmh) else "No max yet"
                    },
                    switchRow("Show average speed", speed::showAverage, "showavg") {
                        speed.averageKmh?.let { speedNow(it) } ?: "No average yet"
                    },
                    switchRow("Show trip distance", speed::showDistance, "showdist") {
                        "${distanceLabel(speed.distanceM, speed.unit)} now"
                    },
                    switchRow("Show heading", speed::showHeading, "heading") {
                        if (speed.hasFix && speed.headingDeg >= 0f) {
                            "${speed.headingLabel(speed.headingDeg)} now"
                        } else {
                            "Shows while moving"
                        }
                    }
                )
                val size = sliderRow(labelSize, false)
                binders += {
                    val on = speed.showMax || speed.showAverage || speed.showDistance ||
                        speed.showHeading
                    dim(size.view, !on)
                }
                group(content, gap, size)
            }
            Sub.GUARD -> {
                val every = sliderRow(interval, false)
                binders += { dim(every.view, !speed.roam) }
                group(
                    content, 0,
                    switchRow("Reposition over time", speed::roam, "roam") {
                        "The readout jumps to a new spot"
                    },
                    every
                )
            }
        }
        return content
    }

    private fun speedNow(kmh: Float): String {
        val label = when (speed.unit) {
            SpeedUnit.KMH -> "km/h"
            SpeedUnit.MPH -> "mph"
            SpeedUnit.KNOTS -> "kn"
        }
        return "${(kmh * speed.unit.perKmh).roundToInt()} $label now"
    }

    private fun digitsSummary() = listOfNotNull(
        SWATCHES.firstOrNull { it.second == speed.baseColor }?.first,
        if (speed.outline) "outline" else "solid",
        if (speed.decimals) "decimals" else null,
        if (speed.colorShift) "colour drift" else null
    ).joinToString(", ")

    private fun tripSummary() = listOfNotNull(
        if (speed.showMax) "max speed" else null,
        if (speed.showAverage) "average" else null,
        if (speed.showDistance) "distance" else null,
        if (speed.showHeading) "heading" else null
    ).joinToString(", ").replaceFirstChar { it.uppercase() }.ifEmpty { "All off" }

    // ---- Rows

    private fun group(parent: LinearLayout, top: Int, vararg cards: Card) {
        val group = vertical()
        cards.forEachIndexed { i, card ->
            card.view.background = cardBackground(
                i == 0, i == cards.lastIndex, card.clickable, card.selected
            )
            group.addView(card.view, rowParams(top = if (i == 0) 0 else 2))
            (card.view.tag as? Sub)?.let { page ->
                selectors[page] = { on ->
                    card.view.isSelected = on
                    card.view.background =
                        cardBackground(i == 0, i == cards.lastIndex, card.clickable, on)
                }
            }
        }
        parent.addView(group, rowParams(top = top))
    }

    // Big corners on the outside of a group, small ones between its rows.
    private fun cardBackground(
        first: Boolean, last: Boolean, clickable: Boolean, selected: Boolean
    ): Drawable {
        val top = dp(if (first) 26 else 5).toFloat()
        val bottom = dp(if (last) 26 else 5).toFloat()
        val card = palette.card
        val shape = GradientDrawable().apply {
            setColor(if (selected) blend(palette.accent, card, 0.26f) else card)
            cornerRadii = floatArrayOf(top, top, top, top, bottom, bottom, bottom, bottom)
        }
        return if (clickable) ripple(shape) else shape
    }

    private fun ripple(content: Drawable?, mask: Drawable? = null) = RippleDrawable(
        ColorStateList.valueOf(palette.accentDim),
        content, mask
    )

    private fun blend(over: Int, under: Int, k: Float): Int {
        fun mix(a: Int, b: Int) = (a * k + b * (1 - k)).roundToInt()
        return Color.rgb(
            mix(Color.red(over), Color.red(under)),
            mix(Color.green(over), Color.green(under)),
            mix(Color.blue(over), Color.blue(under))
        )
    }

    private fun row(minDp: Int) = LinearLayout(context).apply {
        gravity = Gravity.CENTER_VERTICAL
        minimumHeight = dp(minDp)
    }

    private fun LinearLayout.padRow(top: Int = 8, bottom: Int = 8, side: Int = 20) =
        setPadding(dp(side), dp(top), dp(side), dp(bottom))

    private fun LinearLayout.addIcon(icon: View) =
        addView(icon, LinearLayout.LayoutParams(dp(28), dp(28)).apply { marginEnd = dp(16) })

    private fun icon(res: Int) = ImageView(context).apply {
        setImageResource(res)
        imageTintList = ColorStateList.valueOf(palette.ink)
        scaleType = ImageView.ScaleType.CENTER
    }

    private fun LinearLayout.addTexts(title: String, subtitle: (() -> String)?) {
        val texts = vertical()
        texts.addView(text(title, 17f, palette.ink, medium, lineSp = 22f), rowParams())
        if (subtitle != null) {
            val line = text("", 14f, palette.ink2, regular, lineSp = 19f)
            texts.addView(line, rowParams())
            binders += {
                val now = subtitle()
                if (line.text.toString() != now) line.text = now
                // Dim text would vanish on the lighter card of the open subpage.
                line.setTextColor(if (isSelected) palette.ink else palette.ink2)
            }
        }
        addView(texts, LinearLayout.LayoutParams(0, WRAP, 1f))
    }

    private fun navRow(
        page: Sub, icon: View, minDp: Int, current: Sub?, summary: () -> String
    ): Card {
        val row = row(minDp)
        row.padRow()
        row.tag = page
        row.isSelected = page == current
        row.isFocusable = true
        row.addIcon(icon)
        row.addTexts(page.title, summary)
        row.addView(ImageView(context).apply {
            setImageResource(R.drawable.ic_chevron)
            imageTintList = ColorStateList.valueOf(palette.ink2)
        }, LinearLayout.LayoutParams(dp(22), dp(22)).apply { marginStart = dp(16) })
        row.setOnClickListener {
            // Side by side the row may already be the open one, without having been opened.
            if (twoPane && page == (sub ?: Sub.DIGITS)) sub = page else show(page)
        }
        return Card(row, clickable = true, selected = page == current)
    }

    private fun switchRow(
        title: String,
        setting: KMutableProperty0<Boolean>,
        key: String,
        minDp: Int = 68,
        icon: View? = null,
        subtitle: () -> String
    ): Card {
        val row = row(minDp)
        row.padRow()
        row.isFocusable = true
        if (icon != null) row.addIcon(icon)
        row.addTexts(title, subtitle)
        val toggle = Toggle(context, palette)
        row.addView(toggle, LinearLayout.LayoutParams(WRAP, WRAP).apply { marginStart = dp(16) })
        binders += { toggle.isOn = setting.get() }
        row.actsAs("android.widget.Switch") { setting.get() }
        row.setOnClickListener {
            val on = !setting.get()
            setting.set(on)
            prefs.edit().putBoolean(key, on).apply()
            changed()
        }
        return Card(row, clickable = true)
    }

    private fun actionRow(title: String, icon: Int, compact: Boolean, action: () -> Unit): Card {
        val row = row(if (compact) 60 else 58)
        row.padRow()
        row.isFocusable = true
        row.addIcon(icon(icon))
        row.addTexts(title, null)
        row.setOnClickListener {
            keepAwake()
            action()
        }
        row.actsAs("android.widget.Button")
        return Card(row, clickable = true)
    }

    private fun sliderRow(slider: Slider, compact: Boolean, icon: Int? = null): Card {
        val row = row(if (compact) 60 else 68)
        if (compact) row.padRow(top = 8, bottom = 0) else row.padRow(top = 12, bottom = 2)
        if (icon != null) row.addIcon(icon(icon))

        val column = vertical()
        val head = LinearLayout(context).apply { gravity = Gravity.CENTER_VERTICAL }
        val label = text(slider.label, 17f, palette.ink, medium, lineSp = 22f).apply {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        head.addView(label, LinearLayout.LayoutParams(0, WRAP, 1f))
        val value = ValueText(context, valueFace, palette.accent).apply {
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
            translationY = dp(1).toFloat()
        }
        head.addView(value)
        column.addView(head, rowParams())

        val bar = SeekBar(context).apply {
            styleAsSlider(palette)
            max = slider.max
            progress = slider.progress
        }
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            private var dragging = false
            override fun onProgressChanged(sb: SeekBar, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                slider.progress = p
                // Accessibility actions never lift a finger, so they save here.
                if (!dragging) slider.save()
                changed()
            }

            override fun onStartTrackingTouch(sb: SeekBar) {
                dragging = true
            }

            override fun onStopTrackingTouch(sb: SeekBar) {
                dragging = false
                slider.save()
            }
        })
        column.addView(
            bar, LinearLayout.LayoutParams(MATCH, dp(48)).apply { topMargin = -dp(if (compact) 8 else 4) }
        )
        row.addView(column, LinearLayout.LayoutParams(0, WRAP, 1f))

        binders += {
            val now = slider.format(slider.progress)
            value.text = now
            if (bar.progress != slider.progress) bar.progress = slider.progress
            if (Build.VERSION.SDK_INT >= 30) {
                bar.contentDescription = slider.label
                bar.stateDescription = now
            } else {
                bar.contentDescription = "${slider.label}, $now"
            }
        }
        return Card(row, clickable = false)
    }

    private fun unitRow(): Card {
        val row = row(60)
        row.padRow(top = 6, bottom = 6, side = 8)
        for (unit in SpeedUnit.entries) {
            val knots = unit == SpeedUnit.KNOTS
            val button = text(
                if (unit == SpeedUnit.KMH) "km/h" else unit.pref, 17f, palette.ink2, medium
            ).apply {
                gravity = Gravity.CENTER
                isFocusable = true
                if (knots) contentDescription = "knots"
                actsAs("android.widget.RadioButton") { speed.unit == unit }
                setOnClickListener {
                    speed.unit = unit
                    prefs.edit().putString("unit", unit.pref).apply()
                    changed()
                }
            }
            var shown: Boolean? = null
            binders += binder@{
                val on = speed.unit == unit
                // The watchdog refreshes every second; a new background would count as a change
                // for accessibility services each time.
                if (on == shown) return@binder
                shown = on
                val pill = GradientDrawable().apply {
                    cornerRadius = dp(18).toFloat()
                    setColor(if (on) palette.accent else Color.TRANSPARENT)
                }
                button.background = ripple(pill, GradientDrawable().apply {
                    cornerRadius = dp(18).toFloat()
                    setColor(Color.WHITE)
                })
                button.setTextColor(if (on) palette.accentInk else palette.ink2)
            }
            // km/h and mph take 40% each, knots 20%.
            row.addView(
                button,
                LinearLayout.LayoutParams(0, dp(48), if (knots) 1f else 2f)
            )
        }
        return Card(row, clickable = false)
    }

    private fun swatchRow(): Card {
        val row = row(68)
        row.orientation = LinearLayout.VERTICAL
        row.padRow(top = 12, bottom = 6, side = 8)
        row.addView(
            text("Digit colour", 14f, palette.ink2, regular, lineSp = 19f).apply {
                setPadding(dp(12), 0, dp(12), 0)
            },
            rowParams()
        )
        val grid = SwatchGrid(context)
        for ((name, colour) in SWATCHES) {
            val dot = SwatchDot(context, colour, palette.ink)
            val cell = FrameLayout(context).apply {
                addView(dot, LayoutParams(WRAP, WRAP, Gravity.CENTER))
                background = themeDrawable(android.R.attr.selectableItemBackgroundBorderless)
                contentDescription = "Digit colour, $name"
                isFocusable = true
                actsAs("android.widget.RadioButton") { speed.baseColor == colour }
                setOnClickListener {
                    speed.baseColor = colour
                    prefs.edit().putInt("colour", colour).apply()
                    changed()
                }
            }
            binders += { dot.chosen = speed.baseColor == colour }
            grid.addView(cell)
        }
        row.addView(grid, LinearLayout.LayoutParams(MATCH, WRAP))
        return Card(row, clickable = false)
    }

    // Two rows of four, each colour with its name.
    private fun appColourRow(): Card {
        val rows = vertical()
        rows.setPadding(dp(8), dp(8), dp(8), dp(8))
        for (four in Palette.ALL.chunked(4)) {
            val line = LinearLayout(context)
            for (choice in four) {
                val on = choice.id == palette.id
                val cell = vertical().apply {
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(0, dp(6), 0, dp(6))
                    background = themeDrawable(android.R.attr.selectableItemBackgroundBorderless)
                    contentDescription = "App colour, ${choice.name}"
                    tag = choice.id
                    isFocusable = true
                    actsAs("android.widget.RadioButton") { palette.id == choice.id }
                    setOnClickListener { pickPalette(choice) }
                }
                cell.addView(SwatchDot(context, choice.accent, palette.ink).apply { chosen = on })
                cell.addView(
                    text(choice.name, 14f, if (on) palette.ink else palette.ink2, regular, lineSp = 19f)
                        .apply { importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO },
                    LinearLayout.LayoutParams(WRAP, WRAP).apply { topMargin = dp(2) }
                )
                line.addView(cell, LinearLayout.LayoutParams(0, WRAP, 1f))
            }
            rows.addView(line, rowParams())
        }
        return Card(rows, clickable = false)
    }

    // Every surface and control takes the palette, so the page is simply built again.
    private fun pickPalette(choice: Palette) {
        keepAwake()
        if (choice.id == palette.id) return
        palette = choice
        prefs.edit().putString(Palette.KEY, choice.id).apply()
        render()
        post { findViewWithTag<View>(choice.id)?.let { focus(it) } }
    }

    // Dimmed rows stay in place, locked. The card keeps its colour, only the content fades.
    private fun dim(row: ViewGroup, off: Boolean) {
        row.isEnabled = !off
        fun apply(v: View) {
            v.isEnabled = !off
            if (v is ViewGroup) for (i in 0 until v.childCount) apply(v.getChildAt(i))
        }
        for (i in 0 until row.childCount) {
            val child = row.getChildAt(i)
            child.alpha = if (off) 0.35f else 1f
            apply(child)
        }
    }

    // ---- Small helpers

    private fun View.actsAs(role: String, checked: (() -> Boolean)? = null) {
        accessibilityDelegate = object : View.AccessibilityDelegate() {
            @Suppress("DEPRECATION")
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = role
                if (checked != null) {
                    info.isCheckable = true
                    info.isChecked = checked()
                }
            }

            override fun onInitializeAccessibilityEvent(host: View, event: AccessibilityEvent) {
                super.onInitializeAccessibilityEvent(host, event)
                event.className = role
                if (checked != null) event.isChecked = checked()
            }
        }
    }

    private fun namePane(v: View, title: String) {
        if (Build.VERSION.SDK_INT >= 28) v.accessibilityPaneTitle = title
    }

    private fun heading(v: View) {
        if (Build.VERSION.SDK_INT >= 28) v.isAccessibilityHeading = true
    }

    private fun themeDrawable(attr: Int): Drawable? {
        val value = TypedValue()
        context.theme.resolveAttribute(attr, value, true)
        return context.getDrawable(value.resourceId)
    }

    private fun vertical() = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }

    private fun rowParams(top: Int = 0) =
        LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(top) }

    private fun text(s: String, size: Float, colour: Int, face: Typeface, lineSp: Float = 0f) =
        TextView(context).apply {
            text = s
            textSize = size
            typeface = face
            includeFontPadding = false
            setTextColor(colour)
            if (lineSp > 0f) {
                minHeight = sp(lineSp).roundToInt()
                gravity = Gravity.CENTER_VERTICAL
            }
        }

    private fun scroller(content: View): ScrollView {
        val scroll = PageScrollView(context, palette.accent and 0x00FFFFFF or (128 shl 24))
        scroll.addView(content, LayoutParams(MATCH, WRAP))
        scroll.setOnScrollChangeListener { _, _, _, _, _ -> keepAwake() }
        return scroll
    }

    companion object {
        private const val TIMEOUT_MS = 60_000L
        private const val TRANSITION_MS = 180L
        private const val STATUS_MS = 1_000L
        private const val PANE_SIDE_DP = 8
        private const val MAX_COLUMN_DP = 480
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        private val SWATCHES = listOf(
            "White" to Color.WHITE,
            "Red" to Color.rgb(255, 59, 48),
            "Orange" to Color.rgb(255, 138, 61),
            "Yellow" to Color.rgb(255, 214, 10),
            "Green" to Color.rgb(52, 199, 89),
            "Cyan" to Color.rgb(34, 211, 238),
            "Blue" to Color.rgb(64, 132, 255),
        )
    }
}

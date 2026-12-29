package com.nic.roam

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.view.WindowManager
import kotlin.math.roundToInt

class MainActivity : Activity(), LocationListener {

    private lateinit var prefs: SharedPreferences
    private lateinit var speed: SpeedView
    private lateinit var settings: SettingsPage

    private val handler = Handler(Looper.getMainLooper())
    private var lastFixAt = 0L
    private var smoothed = 0f
    private var listening = false
    private val trip = TripMeter()
    private var tripSavedAt = 0L
    private var tripDirty = false

    private val watchdog = object : Runnable {
        override fun run() {
            val age = SystemClock.elapsedRealtime() - lastFixAt
            if (lastFixAt > 0L) {
                speed.stale = age > 4_000
                if (age > 20_000) {
                    speed.hasFix = false
                    smoothed = 0f
                    speed.speedKmh = 0f
                }
            }
            settings.refresh()
            handler.postDelayed(this, 1_000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        prefs = getSharedPreferences("roam", Context.MODE_PRIVATE)
        speed = findViewById(R.id.speed)
        settings = findViewById(R.id.settings)
        settings.attach(this, speed, prefs)

        // The window covers the camera cutout (see applyImmersive), so the readout and the
        // settings page step around it themselves.
        speed.setOnApplyWindowInsetsListener { v, insets ->
            if (Build.VERSION.SDK_INT >= 28) {
                val c = insets.displayCutout
                v.setPadding(
                    c?.safeInsetLeft ?: 0, c?.safeInsetTop ?: 0,
                    c?.safeInsetRight ?: 0, c?.safeInsetBottom ?: 0
                )
            }
            insets
        }

        settings.load()
        trip.restore(
            prefs.getFloat("trip_max", 0f),
            prefs.getFloat("trip_distance", 0f).toDouble(),
            prefs.getFloat("trip_moving", 0f).toDouble(),
            prefs.getLong("trip_updated", 0L)
        )
        showTrip()

        speed.setOnClickListener { settings.open() }
        settings.onOpenChanged = { applyImmersive() }
        settings.onResetTrip = {
            trip.reset()
            showTrip()
            saveTrip()
        }
        settings.onReleaseNotes = {
            // Closed while the dialog is up, so the readout keeps moving behind it.
            settings.close()
            showReleaseNotesDialog(
                "Release notes", ReleaseNotes.all, "Close", Palette.stored(prefs), markLatest = true
            ) { settings.open() }
        }

        var dragStartPct = 0f
        speed.onBrightnessDragStart = { dragStartPct = settings.brightnessPct.toFloat() }
        speed.onBrightnessDrag = { frac ->
            val pct = (dragStartPct + frac / BRIGHTNESS_DRAG_SPAN * 100)
                .coerceIn(0f, 100f).roundToInt()
            if (pct != settings.brightnessPct) settings.brightnessPct = pct
            speed.flashBrightness(pct)
        }
        speed.onBrightnessDragEnd = { settings.saveBrightness() }

        maybeShowWhatsNew()

        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION
                ), 1
            )
        }
    }

    // Once per update, covering every release since the app was last opened. No marker on an
    // update means it came from before release notes existed, so only the current release is
    // shown. The marker is written on dismiss so a killed app shows it again.
    private fun maybeShowWhatsNew() {
        val lastSeen = prefs.getInt("last_seen_version", -1)
        if (lastSeen >= BuildConfig.VERSION_CODE) return
        val info = packageManager.getPackageInfo(packageName, 0)
        if (lastSeen < 0 && info.firstInstallTime == info.lastUpdateTime) {
            // Fresh install: nothing is new to this user.
            prefs.edit().putInt("last_seen_version", BuildConfig.VERSION_CODE).apply()
            return
        }
        val releases = if (lastSeen < 0) ReleaseNotes.all.take(1) else ReleaseNotes.since(lastSeen)
        if (releases.isEmpty()) return
        showReleaseNotesDialog("What's new", releases, "Got it", Palette.stored(prefs)) {
            prefs.edit().putInt("last_seen_version", BuildConfig.VERSION_CODE).apply()
        }
    }

    @Deprecated("Only reached below API 33; newer versions use the OnBackInvokedCallback")
    override fun onBackPressed() {
        if (settings.isOpen) settings.back() else super.onBackPressed()
    }

    // Any touch restarts the settings page's auto close.
    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        settings.keepAwake()
        return super.dispatchTouchEvent(event)
    }

    override fun onUserInteraction() {
        super.onUserInteraction()
        settings.keepAwake()
    }

    override fun onResume() {
        super.onResume()
        trip.onScreen(SystemClock.elapsedRealtimeNanos(), System.currentTimeMillis())
        showTrip()
        saveTrip()
        applyImmersive()
        speed.setRunning(true)
        startLocation()
        handler.post(watchdog)
        settings.onResume()
    }

    override fun onPause() {
        super.onPause()
        saveTrip()
        speed.setRunning(false)
        stopLocation()
        handler.removeCallbacks(watchdog)
        settings.onPause()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyImmersive()
    }

    private fun applyImmersive() {
        window.applyImmersive(oneSwipeBack = settings.isOpen)
    }

    private fun startLocation() {
        if (listening) return
        if (checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION)
            != PackageManager.PERMISSION_GRANTED
        ) return
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        try {
            lm.requestLocationUpdates(LocationManager.GPS_PROVIDER, 500L, 0f, this)
            listening = true
        } catch (e: Exception) {
            listening = false
        }
    }

    private fun stopLocation() {
        if (!listening) return
        val lm = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        try {
            lm.removeUpdates(this)
        } catch (e: Exception) {
            // provider already gone
        }
        listening = false
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        startLocation()
        settings.refresh()
    }

    private fun showTrip() {
        speed.maxKmh = trip.maxKmh
        speed.averageKmh = trip.averageKmh
        speed.distanceM = trip.distanceM
        settings.refresh()
    }

    private fun saveTrip() {
        prefs.edit()
            .putFloat("trip_max", trip.maxKmh)
            .putFloat("trip_distance", trip.distanceM.toFloat())
            .putFloat("trip_moving", trip.movingSec.toFloat())
            .putLong("trip_updated", trip.updatedAtMs)
            .apply()
        tripSavedAt = SystemClock.elapsedRealtime()
        tripDirty = false
    }

    override fun onLocationChanged(location: Location) {
        val mps = if (location.hasSpeed() && TripMeter.isPlausible(location.speed)) {
            location.speed
        } else {
            null
        }
        var kmh = (mps ?: 0f) * 3.6f
        if (kmh < TripMeter.STANDSTILL_KMH) kmh = 0f
        smoothed += (kmh - smoothed) * 0.45f
        if (smoothed < 0.4f) smoothed = 0f

        speed.speedKmh = smoothed
        // Below a walking pace GPS bearing is just noise; clear it so the heading hides rather
        // than flickering through random directions while parked.
        speed.headingDeg = if (location.hasBearing() && smoothed >= HEADING_MIN_KMH) {
            location.bearing
        } else {
            -1f
        }
        speed.hasFix = true
        speed.hadFix = true
        speed.stale = false
        lastFixAt = SystemClock.elapsedRealtime()

        val updatedBefore = trip.updatedAtMs
        trip.onFix(
            location.elapsedRealtimeNanos, location.latitude, location.longitude,
            mps, smoothed, System.currentTimeMillis()
        )
        if (trip.updatedAtMs != updatedBefore) tripDirty = true
        showTrip()
        // A killed process never gets to onPause, so write now and then on the way.
        if (tripDirty && lastFixAt - tripSavedAt >= TRIP_SAVE_MS) saveTrip()
    }

    // Defaulted on modern SDKs, but abstract in the framework on older ones — leaving them
    // out risks AbstractMethodError on API 26-29 devices.
    override fun onProviderEnabled(provider: String) = settings.refresh()
    override fun onProviderDisabled(provider: String) = settings.refresh()
    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}

    companion object {
        // Share of the screen height a full 0-100% brightness sweep takes.
        private const val BRIGHTNESS_DRAG_SPAN = 0.6f
        private const val HEADING_MIN_KMH = 5f
        private const val TRIP_SAVE_MS = 10_000L
    }
}

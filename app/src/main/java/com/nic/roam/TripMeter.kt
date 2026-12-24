package com.nic.roam

import java.util.Locale
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Max speed, distance and moving time of the current trip. */
class TripMeter {

    var maxKmh = 0f
        private set
    var distanceM = 0.0
        private set
    var movingSec = 0.0
        private set
    // Wall clock, because it has to mean something after a reboot. 0 while the trip is empty.
    var updatedAtMs = 0L
        private set

    // Max comes from the smoothed readout, which lags the raw speed, so on a short or hard
    // accelerating trip the raw average can end up above it.
    val averageKmh: Float?
        get() = if (movingSec > 0.0) {
            (distanceM / movingSec * 3.6).toFloat().coerceAtMost(maxKmh)
        } else {
            null
        }

    private class Fix(val nanos: Long, val lat: Double, val lon: Double, val speedMps: Float) {
        val moving get() = speedMps * 3.6f >= STANDSTILL_KMH
    }

    private var last: Fix? = null
    private var oldestUsableNanos = 0L

    fun restore(maxKmh: Float, distanceM: Double, movingSec: Double, updatedAtMs: Long) {
        this.maxKmh = maxKmh
        this.distanceM = distanceM
        this.movingSec = movingSec
        this.updatedAtMs = updatedAtMs
    }

    fun reset() {
        restore(0f, 0.0, 0.0, 0L)
        // Otherwise a reset during a signal gap still gets the whole gap added afterwards.
        last = null
    }

    fun onScreen(nowNanos: Long, nowMs: Long) {
        last = null
        // A cached fix from before the app left the screen would turn the whole absence into a
        // signal gap on the next one.
        oldestUsableNanos = nowNanos - MAX_FIX_AGE_NANOS
        if (updatedAtMs == 0L) return
        // A clock set back would otherwise keep the trip alive until it caught up again.
        if (nowMs < updatedAtMs) updatedAtMs = nowMs
        else if (nowMs - updatedAtMs > EXPIRY_MS) reset()
    }

    /**
     * [speedMps] is the fix's own speed, which distance is integrated from: adding up position
     * differences instead collects phantom metres while parked. [shownKmh] is what the readout
     * displays, so that max never exceeds a number that was on screen.
     */
    fun onFix(
        nanos: Long, lat: Double, lon: Double, speedMps: Float?, shownKmh: Float, nowMs: Long
    ) {
        if (speedMps == null || !isPlausible(speedMps) || nanos < oldestUsableNanos) return
        val previous = last
        if (previous != null && nanos <= previous.nanos) return
        val fix = Fix(nanos, lat, lon, speedMps)
        last = fix

        if (shownKmh > maxKmh) {
            maxKmh = shownKmh
            updatedAtMs = nowMs
        }
        if (previous == null) return

        val seconds = (nanos - previous.nanos) / 1e9
        if (seconds <= GAP_SEC) {
            if (fix.moving) add(speedMps * seconds, seconds, nowMs)
        } else if (fix.moving || previous.moving) {
            // Signal lost on the way, as in a tunnel. With both ends at a standstill it is a
            // parked phone with a poor signal, where the positions only differ by GPS error.
            val metres = straightLineM(previous.lat, previous.lon, lat, lon)
            val kmh = metres / seconds * 3.6
            if (kmh >= STANDSTILL_KMH && kmh <= MAX_GAP_KMH) {
                // The gap can hide a long stop, so it never counts as more moving time than
                // the distance takes at the speed seen around it.
                val pace = (previous.speedMps + speedMps) / 2.0
                add(metres, minOf(seconds, metres / pace), nowMs)
            }
        }
    }

    private fun add(metres: Double, seconds: Double, nowMs: Long) {
        distanceM += metres
        movingSec += seconds
        updatedAtMs = nowMs
    }

    private fun straightLineM(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLon = Math.toRadians(lon2 - lon1)
        val a = sin(dLat / 2) * sin(dLat / 2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2) * sin(dLon / 2)
        return 2 * EARTH_RADIUS_M * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    companion object {
        // GPS reports a metre or two of drift as motion when parked.
        const val STANDSTILL_KMH = 1.5f
        const val EXPIRY_MS = 4 * 60 * 60 * 1000L
        private const val GAP_SEC = 5.0
        private const val MAX_FIX_AGE_NANOS = 2_000_000_000L
        private const val MAX_SPEED_MPS = 340f
        private const val MAX_GAP_KMH = 350.0
        private const val EARTH_RADIUS_M = 6_371_000.0

        fun isPlausible(speedMps: Float) = speedMps >= 0f && speedMps <= MAX_SPEED_MPS
    }
}

// Always a decimal point, to match the digits of the readout which are never localised.
fun distanceLabel(metres: Double, unit: SpeedUnit): String {
    val value = metres / 1000.0 * unit.perKmh
    // 99.95 and up would print as "100.0" with a decimal.
    val pattern = if (value < 99.95) "%.1f %s" else "%.0f %s"
    return String.format(Locale.US, pattern, value, unit.distance)
}

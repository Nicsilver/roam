package com.nic.roam

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class TripMeterTest {

    private val trip = TripMeter()
    private var seconds = 100.0
    private val wall = 1_000_000_000_000L

    private fun nanos(s: Double) = (s * 1e9).toLong()

    // About 111 m of latitude per 0.001 degree.
    private fun fix(speedMps: Float?, after: Double = 1.0, lat: Double = 55.0) {
        seconds += after
        trip.onFix(nanos(seconds), lat, 12.0, speedMps, (speedMps ?: 0f) * 3.6f, wall + nanos(seconds) / 1_000_000)
    }

    private fun drive(speedMps: Float, count: Int) = repeat(count) { fix(speedMps) }

    @Test
    fun steadySpeed() {
        drive(10f, 101)
        assertEquals(1000.0, trip.distanceM, 0.01)
        assertEquals(100.0, trip.movingSec, 0.001)
        assertEquals(36f, trip.averageKmh!!, 0.001f)
        assertEquals(36f, trip.maxKmh, 0.001f)
    }

    @Test
    fun stopsDoNotDragTheAverageDown() {
        drive(10f, 61)
        drive(0f, 30)
        drive(20f, 60)
        assertEquals(1800.0, trip.distanceM, 0.01)
        assertEquals(120.0, trip.movingSec, 0.001)
        assertEquals(54f, trip.averageKmh!!, 0.001f)
    }

    @Test
    fun standstillDriftCountsNothing() {
        repeat(60) { fix(0.4f, lat = 55.0 + it % 2 * 0.0002) }
        assertEquals(0.0, trip.distanceM, 0.0)
        assertEquals(0.0, trip.movingSec, 0.0)
        assertNull(trip.averageKmh)
    }

    @Test
    fun gapWithPlausibleSpeedUsesTheStraightLine() {
        fix(20f)
        fix(20f, after = 60.0, lat = 55.01)
        assertEquals(1112.0, trip.distanceM, 1.0)
        assertEquals(55.6, trip.movingSec, 0.1)
    }

    @Test
    fun gapSlowerThanItsEndsCountsAllItsTime() {
        fix(20f)
        fix(1f, after = 60.0, lat = 55.01)
        assertEquals(60.0, trip.movingSec, 0.001)
    }

    @Test
    fun longStopInsideAGapIsNotMovingTime() {
        fix(20f)
        fix(10f, after = 1800.0, lat = 55.01)
        assertEquals(1112.0, trip.distanceM, 1.0)
        assertEquals(74.1, trip.movingSec, 0.1)
    }

    @Test
    fun resetDuringAGapDropsTheGap() {
        drive(20f, 10)
        trip.reset()
        fix(20f, after = 60.0, lat = 55.01)
        assertEquals(0.0, trip.distanceM, 0.0)
        fix(20f, lat = 55.01)
        assertEquals(20.0, trip.distanceM, 0.001)
    }

    @Test
    fun averageNeverExceedsMax() {
        trip.onFix(nanos(1.0), 55.0, 12.0, 20f, 32f, wall)
        trip.onFix(nanos(2.0), 55.0, 12.0, 20f, 50f, wall)
        assertEquals(50f, trip.maxKmh, 0f)
        assertEquals(50f, trip.averageKmh!!, 0f)
    }

    @Test
    fun gapWithImplausibleSpeedIsSkipped() {
        fix(20f)
        fix(20f, after = 10.0, lat = 56.0)
        assertEquals(0.0, trip.distanceM, 0.0)
        fix(20f, lat = 56.0)
        assertEquals(20.0, trip.distanceM, 0.001)
    }

    @Test
    fun gapWhileParkedAddsNothing() {
        fix(0f)
        fix(0f, after = 10.0, lat = 55.0002)
        fix(10f, after = 3600.0, lat = 55.0003)
        assertEquals(0.0, trip.distanceM, 0.0)
        assertEquals(0.0, trip.movingSec, 0.0)
    }

    @Test
    fun timeAwayAddsNoJump() {
        drive(10f, 11)
        seconds += 600.0
        trip.onScreen(nanos(seconds), wall)
        // A cached position from before the return.
        trip.onFix(nanos(seconds - 500.0), 55.0, 12.0, 10f, 36f, wall)
        fix(10f, lat = 55.05)
        assertEquals(100.0, trip.distanceM, 0.01)
        fix(10f, lat = 55.05)
        assertEquals(110.0, trip.distanceM, 0.01)
        assertEquals(11.0, trip.movingSec, 0.001)
    }

    @Test
    fun unusableFixesAreIgnored() {
        drive(10f, 2)
        fix(null)
        fix(-5f)
        fix(5000f)
        fix(Float.NaN)
        fix(10f, after = -100.0)
        assertEquals(10.0, trip.distanceM, 0.01)
        assertEquals(36f, trip.maxKmh, 0.001f)
    }

    @Test
    fun newTripAfterFourHours() {
        trip.restore(40f, 5000.0, 600.0, wall)
        trip.onScreen(0, wall + TripMeter.EXPIRY_MS)
        assertEquals(5000.0, trip.distanceM, 0.0)
        trip.onScreen(0, wall + TripMeter.EXPIRY_MS + 1)
        assertEquals(0.0, trip.distanceM, 0.0)
        assertEquals(0.0, trip.movingSec, 0.0)
        assertEquals(0f, trip.maxKmh, 0f)
    }

    @Test
    fun clockSetBackKeepsTheTripAndRestartsTheCountdown() {
        trip.restore(40f, 5000.0, 600.0, wall)
        val earlier = wall - 30L * 24 * 3600 * 1000
        trip.onScreen(0, earlier)
        assertEquals(5000.0, trip.distanceM, 0.0)
        assertEquals(earlier, trip.updatedAtMs)
        trip.onScreen(0, earlier + TripMeter.EXPIRY_MS + 1)
        assertEquals(0.0, trip.distanceM, 0.0)
    }

    @Test
    fun restoreAfterRestartCarriesOn() {
        drive(10f, 11)
        val restarted = TripMeter()
        restarted.restore(trip.maxKmh, trip.distanceM, trip.movingSec, trip.updatedAtMs)
        restarted.onScreen(nanos(seconds), trip.updatedAtMs + 60_000)
        restarted.onFix(nanos(seconds + 1), 57.0, 12.0, 10f, 20f, wall)
        restarted.onFix(nanos(seconds + 2), 57.0, 12.0, 10f, 20f, wall)
        assertEquals(110.0, restarted.distanceM, 0.01)
        assertEquals(36f, restarted.maxKmh, 0.001f)
    }

    @Test
    fun distanceLabels() {
        assertEquals("0.0 km", distanceLabel(0.0, SpeedUnit.KMH))
        assertEquals("12.3 km", distanceLabel(12_345.0, SpeedUnit.KMH))
        assertEquals("99.9 km", distanceLabel(99_940.0, SpeedUnit.KMH))
        assertEquals("100 km", distanceLabel(99_960.0, SpeedUnit.KMH))
        assertEquals("6.2 mi", distanceLabel(10_000.0, SpeedUnit.MPH))
        assertEquals("5.4 nm", distanceLabel(10_000.0, SpeedUnit.KNOTS))
    }
}

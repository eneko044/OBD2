package com.eneko.toledoobd.sensors

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Bundle
import android.os.Looper
import androidx.core.content.ContextCompat

/**
 * GPS y barómetro del móvil, con el mismo reloj que las lecturas OBD (segundos desde el arranque).
 * Del GPS solo se usan velocidad y altitud: las posiciones ni se guardan ni salen del móvil.
 */
class PhoneSensors(
    private val ctx: Context,
    private val onSpeed: (ms: Double, sd: Double, t: Double) -> Unit,
    private val onAltitude: (m: Double, t: Double) -> Unit,
    private val onPressure: (hPa: Double, t: Double) -> Unit,
) {
    private val sm = ctx.getSystemService(SensorManager::class.java)
    private val lm = ctx.getSystemService(LocationManager::class.java)
    private var baroOn = false
    private var gpsOn = false

    private val location = object : LocationListener {
        override fun onLocationChanged(l: Location) {
            val t = l.elapsedRealtimeNanos / 1e9
            if (l.hasSpeed() && (!l.hasAccuracy() || l.accuracy < 25f)) {
                onSpeed(l.speed.toDouble(), if (l.hasSpeedAccuracy()) l.speedAccuracyMetersPerSecond.toDouble() else 0.5, t)
            }
            if (l.hasAltitude() && l.hasVerticalAccuracy() && l.verticalAccuracyMeters < 8f) onAltitude(l.altitude, t)
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) = Unit
        override fun onProviderEnabled(provider: String) = Unit
        override fun onProviderDisabled(provider: String) = Unit
    }

    private val pressure = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) = onPressure(e.values[0].toDouble(), e.timestamp / 1e9)
        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
    }

    @SuppressLint("MissingPermission")
    fun start(useGps: Boolean) {
        val m = sm
        if (!baroOn && m != null) {
            m.getDefaultSensor(Sensor.TYPE_PRESSURE)?.let {
                baroOn = m.registerListener(pressure, it, SensorManager.SENSOR_DELAY_NORMAL)
            }
        }
        if (useGps && !gpsOn && granted(ctx)) {
            gpsOn = runCatching {
                lm!!.requestLocationUpdates(LocationManager.GPS_PROVIDER, 1000L, 0f, location, Looper.getMainLooper())
            }.isSuccess
        } else if (!useGps && gpsOn) stopGps()
    }

    private fun stopGps() {
        runCatching { lm?.removeUpdates(location) }
        gpsOn = false
    }

    fun stop() {
        if (baroOn) sm?.unregisterListener(pressure)
        baroOn = false
        if (gpsOn) stopGps()
    }

    companion object {
        fun granted(ctx: Context) =
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }
}

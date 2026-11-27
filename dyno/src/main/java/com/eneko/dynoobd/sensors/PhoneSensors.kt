package com.eneko.dynoobd.sensors

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import android.os.SystemClock
import com.eneko.dyno.core.model.Ch
import com.eneko.dyno.core.model.Recording

/** Última posición GPS útil para la pantalla. */
data class GpsFix(
    val speedMs: Double,
    val bearing: Double?,
    val accuracyM: Double,
    val altitude: Double?,
    val ageS: Double,
    val hz: Double,
)

/**
 * GPS, acelerómetro y barómetro del móvil. Todo se marca con el mismo reloj que el OBD
 * (elapsedRealtimeNanos) y se guarda en la grabación activa.
 */
class PhoneSensors(private val ctx: Context) {

    @Volatile
    var t0Ns: Long = SystemClock.elapsedRealtimeNanos()

    @Volatile
    var target: Recording? = null

    @Volatile
    var lastFix: Location? = null
        private set
    private var lastFixNs = 0L
    private val fixTimes = ArrayDeque<Long>()

    @Volatile
    var pressureHpa: Double? = null
        private set
    val hasBarometer: Boolean

    private val sm = ctx.getSystemService(SensorManager::class.java)
    private val lm = ctx.getSystemService(LocationManager::class.java)
    private var running = false

    /** El modo demo mete su propio "GPS". */
    var simulated = false

    init {
        hasBarometer = sm?.getDefaultSensor(Sensor.TYPE_PRESSURE) != null
    }

    private fun t(ns: Long) = (ns - t0Ns) / 1e9

    private val locListener = object : LocationListener {
        override fun onLocationChanged(l: Location) {
            if (!simulated) onLocation(l)
        }

        @Deprecated("Deprecated in Java")
        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {
        }

        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    fun onLocation(l: Location) {
        lastFix = l
        val ns = l.elapsedRealtimeNanos.takeIf { it > 0 } ?: SystemClock.elapsedRealtimeNanos()
        lastFixNs = ns
        synchronized(fixTimes) {
            fixTimes.addLast(ns)
            while (fixTimes.size > 1 && ns - fixTimes.first() > 5_000_000_000L) fixTimes.removeFirst()
        }
        val rec = target ?: return
        val tt = t(ns)
        if (l.hasSpeed()) rec.series(Ch.GPS_SPEED).add(tt, l.speed.toDouble())
        if (l.hasBearing() && l.hasSpeed() && l.speed > 2f) rec.series(Ch.GPS_BEARING).add(tt, l.bearing.toDouble())
        if (l.hasAltitude()) rec.series(Ch.GPS_ALT).add(tt, l.altitude)
        if (l.hasAccuracy()) rec.series(Ch.GPS_ACC).add(tt, l.accuracy.toDouble())
        if (Build.VERSION.SDK_INT >= 26 && l.hasSpeedAccuracy()) rec.series(Ch.GPS_SPEED_ACC).add(tt, l.speedAccuracyMetersPerSecond.toDouble())
    }

    // Acelerómetro: se promedia a ~25 Hz para no inflar el archivo.
    private var accN = 0
    private var ax = 0.0
    private var ay = 0.0
    private var az = 0.0
    private var accStart = 0L
    private var lastBaroNs = 0L

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            when (e.sensor.type) {
                Sensor.TYPE_ACCELEROMETER -> {
                    if (accN == 0) accStart = e.timestamp
                    ax += e.values[0]; ay += e.values[1]; az += e.values[2]; accN++
                    if (e.timestamp - accStart >= 40_000_000L) {
                        val rec = target
                        if (rec != null) {
                            val tt = t((accStart + e.timestamp) / 2)
                            rec.series(Ch.ACC_X).add(tt, ax / accN)
                            rec.series(Ch.ACC_Y).add(tt, ay / accN)
                            rec.series(Ch.ACC_Z).add(tt, az / accN)
                        }
                        ax = 0.0; ay = 0.0; az = 0.0; accN = 0
                    }
                }
                Sensor.TYPE_PRESSURE -> {
                    pressureHpa = e.values[0].toDouble()
                    if (e.timestamp - lastBaroNs > 1_000_000_000L) {
                        lastBaroNs = e.timestamp
                        target?.series(Ch.PHONE_BARO)?.add(t(e.timestamp), e.values[0].toDouble())
                    }
                }
            }
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    @SuppressLint("MissingPermission")
    fun start(locationAllowed: Boolean) {
        if (running) return
        running = true
        val m = sm
        if (m != null) {
            m.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)?.let { m.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_GAME) }
            m.getDefaultSensor(Sensor.TYPE_PRESSURE)?.let { m.registerListener(sensorListener, it, SensorManager.SENSOR_DELAY_NORMAL) }
        }
        if (locationAllowed) startGps()
    }

    @SuppressLint("MissingPermission")
    fun startGps() {
        try {
            val l = lm ?: return
            if (l.isProviderEnabled(LocationManager.GPS_PROVIDER)) {
                l.requestLocationUpdates(LocationManager.GPS_PROVIDER, 0L, 0f, locListener, Looper.getMainLooper())
            }
        } catch (e: SecurityException) {
        } catch (e: IllegalArgumentException) {
        }
    }

    fun gpsEnabled(): Boolean = try {
        lm?.isProviderEnabled(LocationManager.GPS_PROVIDER) == true
    } catch (e: Exception) {
        false
    }

    fun stop() {
        if (!running) return
        running = false
        sm?.unregisterListener(sensorListener)
        try {
            lm?.removeUpdates(locListener)
        } catch (e: SecurityException) {
        }
    }

    fun fix(): GpsFix? {
        val l = lastFix ?: return null
        val now = SystemClock.elapsedRealtimeNanos()
        val hz = synchronized(fixTimes) {
            if (fixTimes.size < 2) 0.0 else (fixTimes.size - 1) / ((fixTimes.last() - fixTimes.first()) / 1e9)
        }
        return GpsFix(
            speedMs = if (l.hasSpeed()) l.speed.toDouble() else 0.0,
            bearing = if (l.hasBearing()) l.bearing.toDouble() else null,
            accuracyM = if (l.hasAccuracy()) l.accuracy.toDouble() else 99.0,
            altitude = if (l.hasAltitude()) l.altitude else null,
            ageS = (now - lastFixNs) / 1e9,
            hz = hz,
        )
    }
}

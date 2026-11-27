package com.eneko.dyno.core.sim

import com.eneko.dyno.core.physics.Units
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.random.Random

/** Coche simulado con una curva de par conocida: sirve para probar el cálculo y para el modo demo. */
data class SimCar(
    val massKg: Double = 1350.0,
    val cdA: Double = 0.66,
    val crr: Double = 0.012,
    /** km/h por 1000 rpm de cada marcha. */
    val kmhPer1000: DoubleArray = doubleArrayOf(7.6, 13.6, 20.6, 28.2, 35.0, 41.5),
    val tireRadius: Double = 0.305,
    val wheelInertiaEach: Double = 1.0,
    val engineInertia: Double = 0.20,
    val drivetrainEff: Double = 0.93,
    val idleRpm: Double = 820.0,
    val redline: Double = 6200.0,
    /** Curva de par a plena carga (rpm → Nm). */
    val torqueRpm: DoubleArray = doubleArrayOf(1000.0, 1500.0, 2000.0, 2500.0, 3000.0, 3500.0, 4000.0, 4500.0, 5000.0, 5500.0, 6000.0, 6500.0),
    val torqueNm: DoubleArray = doubleArrayOf(120.0, 165.0, 205.0, 225.0, 232.0, 235.0, 233.0, 226.0, 212.0, 192.0, 168.0, 140.0),
    /** La velocidad OBD marca este factor respecto a la real. */
    val obdSpeedFactor: Double = 1.025,
    /** Pendiente en el sentido "ida" (en la vuelta, la contraria). */
    val grade: Double = 0.004,
    /** Viento de cara en la ida (m/s, en la vuelta a favor). */
    val wind: Double = 1.5,
    val turbo: Boolean = true,
) {
    fun torque(rpm: Double): Double {
        if (rpm <= torqueRpm.first()) return torqueNm.first() * rpm / torqueRpm.first()
        if (rpm >= torqueRpm.last()) return torqueNm.last()
        val i = torqueRpm.indexOfFirst { it >= rpm }
        val f = (rpm - torqueRpm[i - 1]) / (torqueRpm[i] - torqueRpm[i - 1])
        return torqueNm[i - 1] + (torqueNm[i] - torqueNm[i - 1]) * f
    }

    fun powerKw(rpm: Double) = torque(rpm) * Units.rpmToRadS(rpm) / 1000
    fun peakPowerKw(): Double = (1000..6500 step 10).maxOf { powerKw(it.toDouble()) }
    fun peakTorque(): Double = (1000..6500 step 10).maxOf { torque(it.toDouble()) }

    /** m/s por rpm en la marcha g (1..n). */
    fun k(g: Int) = kmhPer1000[g - 1] / 3.6 / 1000
}

/** Qué hace el conductor simulado. */
sealed class Maneuver {
    object Idle : Maneuver()
    data class Cruise(val gear: Int, val kmh: Double) : Maneuver()
    /** Acelera hasta [fromKmh], punto muerto y deja caer hasta [toKmh]. */
    data class Coast(val fromKmh: Double, val toKmh: Double = 25.0) : Maneuver()
    /** Rodando en [gear] a [fromRpm], a fondo hasta [toRpm] y suelta. */
    data class Pull(val gear: Int, val fromRpm: Double, val toRpm: Double) : Maneuver()
}

/**
 * Estado físico del coche simulado. [advanceTo] integra hasta el instante pedido (s).
 * El sentido de la marcha cambia en cada maniobra (ida/vuelta), como se pide al usuario.
 */
class CarSimulator(val car: SimCar = SimCar(), seed: Int = 7) {
    private val rnd = Random(seed)
    var t = 0.0
        private set
    var v = 0.0
        private set
    var rpm = car.idleRpm
        private set
    var gear = 0
        private set
    var throttle = 0.0
        private set
    var heading = 30.0
        private set
    var coolant = 60.0
        private set
    var iat = 22.0
        private set
    var mapKpa = 101.0
        private set

    private var maneuver: Maneuver = Maneuver.Idle
    private var phase = 0
    private var phaseT = 0.0
    var maneuverDone = true
        private set
    var forward = true
        private set
    val ambientC = 20.0

    fun start(m: Maneuver) {
        maneuver = m
        phase = 0
        phaseT = t
        maneuverDone = m is Maneuver.Idle
        if (m !is Maneuver.Idle && m !is Maneuver.Cruise) {
            forward = !forward
            heading = if (forward) 30.0 else 210.0
        }
        when (m) {
            is Maneuver.Cruise -> {
                gear = m.gear
                v = m.kmh / 3.6
            }
            is Maneuver.Coast -> {
                gear = 4.coerceAtMost(car.kmhPer1000.size)
                v = m.fromKmh / 3.6 + 2
            }
            is Maneuver.Pull -> {
                gear = m.gear
                v = car.k(m.gear) * m.fromRpm
            }
            Maneuver.Idle -> {
                gear = 0
                v = 0.0
            }
        }
    }

    private val mWheels get() = 4 * car.wheelInertiaEach / (car.tireRadius * car.tireRadius)

    private fun roadForce(): Double {
        val sign = if (forward) 1 else -1
        val air = v + car.wind * sign
        return car.crr * car.massKg * Units.G + 0.5 * 1.204 * car.cdA * air * abs(air) + car.massKg * Units.G * car.grade * sign
    }

    fun advanceTo(target: Double) {
        val dt = 0.002
        while (t < target) {
            step(min(dt, target - t))
        }
    }

    private fun step(dt: Double) {
        t += dt
        coolant = min(90.0, coolant + dt * 0.5)
        drive()
        if (gear > 0) {
            val k = car.k(gear)
            val n = v / k
            val i = Units.rpmToRadS(1.0) * car.tireRadius / k // desmultiplicación total
            val engineT = if (throttle > 0.02) car.torque(n) * throttle else -18.0 - n * 0.004 // freno motor
            val etaUsed = if (engineT > 0) car.drivetrainEff else 1 / car.drivetrainEff
            val mEff = car.massKg + mWheels + car.engineInertia * i * i * etaUsed / (car.tireRadius * car.tireRadius)
            val fWheel = engineT * i * etaUsed / car.tireRadius
            v = max(0.0, v + (fWheel - roadForce()) / mEff * dt)
            rpm = max(car.idleRpm * 0.9, v / k)
        } else {
            val mEff = car.massKg + mWheels
            if (v > 0) v = max(0.0, v - roadForce() / mEff * dt)
            rpm += (car.idleRpm + 15 * sin(t * 3) - rpm) * min(1.0, dt * 4)
        }
        // Admisión simulada: turbo según rpm y pedal
        val boost = if (car.turbo) throttle * (0.2 + 1.1 * ((rpm - 1200) / 1300).coerceIn(0.0, 1.0)) * (1 - ((rpm - 4500) / 6000).coerceIn(0.0, 0.3)) else 0.0
        mapKpa = 101.0 + boost * 100 - (1 - throttle) * (if (car.turbo) 3.0 else 60.0)
        iat += ((ambientC + 6 + boost * 18) - iat) * min(1.0, dt * 0.15)
    }

    private fun drive() {
        when (val m = maneuver) {
            Maneuver.Idle -> throttle = 0.0
            is Maneuver.Cruise -> {
                // mantener velocidad (pequeñas oscilaciones como un conductor real)
                val target = m.kmh / 3.6 + 0.15 * sin(t * 0.7)
                throttle = (0.18 + (target - v) * 0.8).coerceIn(0.0, 1.0)
                if (t - phaseT > 14) maneuverDone = true
            }
            is Maneuver.Coast -> {
                gear = 0
                throttle = 0.0
                if (v * 3.6 <= m.toKmh) {
                    maneuverDone = true
                    maneuver = Maneuver.Idle
                    gear = 0
                }
            }
            is Maneuver.Pull -> when (phase) {
                0 -> { // rodando estable
                    throttle = 0.15
                    v = car.k(m.gear) * m.fromRpm
                    if (t - phaseT > 1.5) {
                        phase = 1; phaseT = t
                    }
                }
                1 -> { // a fondo (el pedal tarda ~0,15 s en llegar)
                    throttle = min(1.0, (t - phaseT) / 0.15)
                    if (rpm >= m.toRpm) {
                        phase = 2; phaseT = t
                    }
                }
                2 -> { // suelta
                    throttle = 0.0
                    if (t - phaseT > 1.5) {
                        maneuverDone = true
                        phase = 3
                    }
                }
                else -> throttle = 0.0
            }
        }
    }

    // --------------------------------------------------------------- valores OBD

    /** Respuesta de la centralita al PID pedido (bytes de datos) o null si no lo soporta. */
    fun obdBytes(pid: Int): IntArray? {
        fun b(x: Double) = x.toInt().coerceIn(0, 255)
        return when (pid) {
            0x04 -> intArrayOf(b(throttle * 255))
            0x05 -> intArrayOf(b(coolant + 40))
            0x0B -> intArrayOf(b(mapKpa))
            0x0C -> {
                val raw = (rpm * 4 + rnd.nextDouble(-2.0, 2.0)).toInt().coerceIn(0, 65535)
                intArrayOf(raw shr 8, raw and 0xFF)
            }
            0x0D -> intArrayOf(b(v * 3.6 * car.obdSpeedFactor))
            0x0F -> intArrayOf(b(iat + 40))
            0x10 -> {
                val maf = (rpm / 60 / 2 * 1.9 * mapKpa / 101 * 1.18) * (if (throttle > 0.05) 1.0 else 0.4)
                val raw = (maf * 100).toInt().coerceIn(0, 65535)
                intArrayOf(raw shr 8, raw and 0xFF)
            }
            0x11, 0x49 -> intArrayOf(b(throttle * 255))
            0x33 -> intArrayOf(101)
            0x46 -> intArrayOf(b(ambientC + 40))
            else -> null
        }
    }

    val supportedPids = setOf(0x04, 0x05, 0x0B, 0x0C, 0x0D, 0x0F, 0x10, 0x11, 0x33, 0x46, 0x49)

    fun noise(sd: Double) = rnd.nextDouble(-sd, sd)

    companion object {
        const val TWO_PI = 2 * PI
    }
}

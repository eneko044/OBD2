package com.eneko.toledoobd.engine

import com.eneko.toledoobd.data.EnginePreset
import com.eneko.toledoobd.data.Gearbox
import com.eneko.toledoobd.obd.Pid
import com.eneko.toledoobd.obd.PidScheduler
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * Toledo virtual con física propia, a propósito distinta de lo que supone la app: otra masa, otro
 * Cx, otro rendimiento y otro límite de humos. La centralita da lo mismo que la real: km/h enteros
 * un ~9 % bajos, carga en pasos de 1/255 con cero desplazado, y ~5 respuestas por segundo.
 */
class VirtualCar(seed: Int, val c: Truth = Truth()) {
    class Truth(
        val vssGain: Double = 0.91, val mass: Double = 1460.0, val cdA: Double = 0.67, val crr: Double = 0.0115,
        val etaInd: Double = 0.44, val smokeAfr: Double = 18.3, val maxIq: Double = 57.0, val zero: Double = 0.8,
        val truncate: Boolean = true, val friction: Double = 1.0, val gears: DoubleArray = Gearbox.TOLEDO_02J.kmhPer1000.map { it * 1.013 }.toDoubleArray(),
    )

    private val rnd = Random(seed)
    var t = 0.0; var v = 0.0; var d = 0.0; var fuelL = 0.0; var h = 100.0
    var gear = 1; private var clutch = 0.0; var rpm = 900.0; var iq = 0.0; var boost = 0.0; private var a = 0.0
    private var target = 0.0; private var hold = 3.0
    var cutD = 0.0
    val locked get() = clutch <= 0 && v > 1.5
    var profile: (Random) -> Pair<Double, Double> = CITY

    private fun slope() = 0.02 * sin(d / 900) + 0.012 * sin(d / 310 + 1)

    fun step(dt: Double) {
        hold -= dt
        if (hold <= 0) profile(rnd).let { target = it.first / 3.6; hold = it.second }
        val sl = slope()
        val resist = 0.5 * 1.2 * c.cdA * v * v + c.crr * c.mass * 9.81 + c.mass * 9.81 * sl
        val err = target - v
        var want = (err * 0.5).coerceIn(-1.8, if (v < 17) 1.7 else 0.8)
        if (target == 0.0 && v < 0.6) { want = 0.0; v = 0.0 }
        val kmh = v * 3.6
        val coupled = clutch <= 0 && v > 1.5
        val inGear = kmh / c.gears[gear - 1] * 1000
        if (clutch > 0) clutch -= dt
        else if (v > 1.5) {
            if (inGear > (if (want > 0.4) 2700 else 2200) && gear < 5) { gear++; clutch = 0.5 }
            else if (inGear < 1250 && gear > 1) { gear--; clutch = 0.4 }
        } else gear = 1
        val m = c.mass * 1.05
        val f = m * want + resist
        if (coupled) {
            rpm = max(850.0, inGear)
            val fric = friction(rpm)
            val drag = -(fric / 0.93) / max(v, 1.0)
            val top = (limit() * rpm / 30 / 1e6 * c.etaInd * 42.7e6 - fric) * 0.93 / max(v, 1.0)
            val fEng = f.coerceIn(drag, max(top, drag))
            // Por debajo del freno motor, lo que falta lo pone el freno.
            a = if (f < drag) want else (fEng - resist) / m
            val pBrake = if (fEng > 0) fEng * v / 0.93 else fEng * v * 0.93
            iq = max(0.0, pBrake + fric) / (c.etaInd * 42.7e6) / (rpm / 30) * 1e6
            if (iq < 0.4) iq = 0.0
        } else {
            rpm += ((if (v > 1.5) 1300.0 else 900.0) - rpm) * min(1.0, dt * 3)
            val launch = if (v < 1.5 && want > 0) f * v / 0.8 else 0.0
            iq = min(limit(), (friction(rpm) + launch) / (c.etaInd * 42.7e6) / (rpm / 30) * 1e6)
            a = if (v < 1.5) want else min(want, -resist / m)
        }
        val v1 = max(0.0, v + a * dt)
        d += (v + v1) / 2 * dt
        if (iq == 0.0 && v > 5) cutD += (v + v1) / 2 * dt
        h += (v + v1) / 2 * dt * sl
        v = v1
        val want2 = if (rpm > 1500) iq / 50 * 1.15 * min(1.0, (rpm - 1500) / 700) else iq * 0.0005
        boost += (want2 - boost) * min(1.0, dt * 1.2)
        fuelL += iq * rpm / 30 / 1000 * dt / 835
        t += dt
    }

    private fun friction(r: Double) = (1.25e5 + 0.25e5 * r / 1000) * c.friction * 0.001896 * r / 120 + 450
    private fun map() = 98.5 + boost * 100
    private val iat get() = 32 + boost * 12
    private fun airMg() = 0.89 * map() * 1000 * 0.000474 / (287 * (iat + 273.15)) * 1e6
    private fun limit() = min(airMg() / c.smokeAfr, c.maxIq * (if (rpm > 3000) 1 - (rpm - 3000) / 5000 else 1.0))

    /** Lo que contesta la centralita. */
    fun read(pid: Int): Double? = when (pid) {
        Pid.RPM -> (rpm * 4).roundToInt() / 4.0
        Pid.SPEED -> (v * 3.6 * c.vssGain).let { if (it < 2.5) 0.0 else if (c.truncate) floor(it) else it.roundToInt().toDouble() }
        Pid.LOAD -> ((c.zero + (100 - c.zero) * iq / limit()) * 2.55).roundToInt() / 2.55
        Pid.MAP -> map().roundToInt().toDouble()
        Pid.IAT -> iat.roundToInt().toDouble()
        Pid.COOLANT -> 88.0
        Pid.MAF -> airMg() * (if (iq < 15) 0.65 else 0.97) * rpm / 30 / 1000
        Pid.VOLTAGE -> 14.1
        else -> null
    }

    companion object {
        val CITY: (Random) -> Pair<Double, Double> = { r -> if (r.nextInt(4) == 0) 0.0 to 12.0 + r.nextInt(20) else (25.0 + r.nextInt(35)) to 10.0 + r.nextInt(25) }
        val ROAD: (Random) -> Pair<Double, Double> = { r -> (65.0 + r.nextInt(35)) to 25.0 + r.nextInt(50) }
        val HIGHWAY: (Random) -> Pair<Double, Double> = { r -> (105.0 + r.nextInt(22)) to 40.0 + r.nextInt(90) }
        val SUP = setOf(Pid.LOAD, Pid.COOLANT, Pid.MAP, Pid.RPM, Pid.SPEED, Pid.IAT, Pid.MAF)
    }

    class Run(val km: Double, val litres: Double)

    /**
     * Conduce [seconds] con la app conectada. [cut] = intervalos sin OBD. [old] recibe las mismas
     * lecturas para comparar con el método de la versión 2.x.
     */
    fun drive(e: TelemetryEngine, seconds: Double, gps: Boolean = false, baro: Boolean = false, cut: ClosedFloatingPointRange<Double>? = null, old: OldMethod? = null, glitches: Boolean = false): Run {
        val sched = PidScheduler(SUP, Pid.LOAD, null)
        val d0 = d; val f0 = fuelL; val t0 = t
        var nextObd = t; var nextGps = t; var nextBaro = t
        while (t - t0 < seconds) {
            step(0.02)
            val rel = t - t0
            if (t >= nextObd) {
                nextObd = t + 0.17 + rnd.nextDouble() * 0.06
                if (cut == null || rel !in cut) {
                    val pid = sched.next(t).first()
                    var x = read(pid)
                    if (glitches && rnd.nextInt(400) == 0 && x != null) x = when (pid) { Pid.SPEED -> 240.0; Pid.LOAD -> 0.0; Pid.RPM -> 6500.0; else -> x }
                    sched.done(pid, t, x != null)
                    if (x != null) { e.onPid(pid, x, t); old?.on(pid, x, t) }
                    val s = e.snapshot(t)
                    sched.geared = s.gear != null; sched.stopped = s.live.speed < 1
                }
            }
            if (gps && t >= nextGps) { nextGps = t + 1; e.onGps(max(0.0, v + rnd.nextDouble(-0.2, 0.2) - a * 0.4), 0.3, t - 0.1) }
            if (baro && t >= nextBaro) {
                nextBaro = t + 0.3
                e.onPhonePressure(1013.25 * Math.pow(1 - (h + rnd.nextDouble(-1.0, 1.0)) / 44330, 5.255), t)
            }
        }
        return Run((d - d0) / 1000, fuelL - f0)
    }
}

/** Cálculo de la versión 2.15: km/h enteros por trapecio y un único factor de consumo. */
class OldMethod(private val factor: Double = 1.0) {
    var km = 0.0; var litres = 0.0
    private var rpm = 0.0; private var v = 0.0; private var load = 0.0; private var map = 101.0; private var iat = 30.0
    private var pv = 0.0; private var pl = 0.0; private var pt = Double.NaN
    private var zero = 0.0

    fun on(pid: Int, x: Double, t: Double) {
        when (pid) { Pid.RPM -> rpm = x; Pid.SPEED -> v = x * factor; Pid.LOAD -> load = x; Pid.MAP -> map = x; Pid.IAT -> iat = x }
        val dt = if (pt.isNaN()) 0.0 else (t - pt).coerceAtMost(45.0)
        pt = t
        val air = 0.85 * map * 1000 * 0.0004745 / (287 * (iat + 273.15)) * 1e6
        val iq = ((load - zero) / (100 - zero)).coerceIn(0.0, 1.0) * min(air / 17, EnginePreset.ASV_STAGE1.maxIqMg.toDouble())
        val lph = iq * rpm / 30 / 1000 * 3600 / 835
        km += (pv + v) / 2 * dt / 3600; litres += (pl + lph) / 2 * dt / 3600
        pv = v; pl = lph
    }
}

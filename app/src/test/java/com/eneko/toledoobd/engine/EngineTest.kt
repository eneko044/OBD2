package com.eneko.toledoobd.engine

import com.eneko.toledoobd.data.EnginePreset
import com.eneko.toledoobd.data.FuelSource
import com.eneko.toledoobd.data.Gearbox
import com.eneko.toledoobd.data.LiveData
import com.eneko.toledoobd.obd.ObdParser
import com.eneko.toledoobd.obd.Pid
import com.eneko.toledoobd.obd.PidCatalog
import com.eneko.toledoobd.obd.PidScheduler
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class EngineTest {
    private fun engine() = TelemetryEngine(EnginePreset.ASV_STAGE1, Gearbox.TOLEDO_02J)
    private fun TelemetryEngine.s(c: VirtualCar) = snapshot(c.t)
    private fun err(a: Double, b: Double) = (a / b - 1) * 100

    /** Un recorrido mixto: ciudad, carretera y autovía (~45 km). */
    private fun mixed(c: VirtualCar, e: TelemetryEngine, gps: Boolean = false, baro: Boolean = false, old: OldMethod? = null): VirtualCar.Run {
        val d0 = c.d; val f0 = c.fuelL
        c.profile = VirtualCar.CITY; c.drive(e, 700.0, gps, baro, old = old)
        c.profile = VirtualCar.ROAD; c.drive(e, 900.0, gps, baro, old = old)
        c.profile = VirtualCar.HIGHWAY; c.drive(e, 700.0, gps, baro, old = old)
        return VirtualCar.Run((c.d - d0) / 1000, c.fuelL - f0)
    }

    @Test
    fun distanceWithoutGpsBeatsOldMethodOnceFactorIsKnown() {
        // Misma corrección manual para los dos métodos: solo cambia cómo se integra.
        var o = 0.0; var n = 0.0
        for (seed in 1..6) {
            val c = VirtualCar(seed)
            val e = engine(); e.setSpeedFactor(1 / 0.91)
            val old = OldMethod(1 / 0.91)
            c.profile = VirtualCar.CITY
            val r = c.drive(e, 1500.0, old = old)
            println("ciudad semilla $seed: real %.3f km · 2.15 %+.2f %% · 3.0 %+.2f %%".format(r.km, err(old.km, r.km), err(e.s(c).trip.distanceKm, r.km)))
            o += abs(err(old.km, r.km)); n += abs(err(e.s(c).trip.distanceKm, r.km))
        }
        println("media ciudad: 2.15 %.2f %% · 3.0 %.2f %%".format(o / 6, n / 6))
        assertTrue(n / 6 < 1.2)
        assertTrue(n < o)
    }

    @Test
    fun gpsAndClutchDebug() {
        // Escala perfecta conocida: el error que quede es solo de integrar.
        for (truncate in listOf(true, false)) for (seed in 1..3) {
            val c = VirtualCar(seed, VirtualCar.Truth(truncate = truncate)); val e = engine()
            c.profile = VirtualCar.ROAD; c.drive(e, 1500.0, gps = true); c.profile = VirtualCar.CITY; c.drive(e, 900.0, gps = true); e.resetTrip()
            val r = c.drive(e, 1500.0); val x = err(e.s(c).trip.distanceKm, r.km)
            println("ciudad calibrada, trunca=$truncate semilla $seed: b=%.2f %+.2f %%".format(e.scale.b, x))
            assertTrue(abs(x) < 1.2)
        }
    }

    @Test
    fun gpsCalibratesSpeedByItself() {
        for (seed in 1..4) {
            val c = VirtualCar(seed)
            val e = engine()
            mixed(c, e, gps = true)
            val p = e.s(c).precision
            assertEquals(SpeedRef.GPS, p.speedRef)
            e.resetTrip()
            // Ya calibrado, sin GPS.
            val r = mixed(c, e)
            val x = err(e.s(c).trip.distanceKm, r.km)
            println("GPS semilla $seed: k=%.4f b=%.2f (verdad %.4f) ±%.2f %% → distancia sin GPS %+.2f %%".format(e.scale.k, e.scale.b, 1 / 0.91, p.distanceSd * 100, x))
            assertTrue("distancia $x", abs(x) < 1.0)
        }
    }

    @Test
    fun disconnectionDoesNotLoseKilometres() {
        val c = VirtualCar(3); val e = engine(); e.setSpeedFactor(1 / 0.91)
        c.profile = VirtualCar.ROAD
        c.drive(e, 300.0); e.resetTrip()
        val r = c.drive(e, 600.0, cut = 200.0..235.0)
        val t = e.s(c).trip
        println("corte de 35 s: km %+.2f %%, litros/real %.2f".format(err(t.distanceKm, r.km), t.fuelL / r.litres))
        assertTrue(abs(err(t.distanceKm, r.km)) < 2.5)
        val g = VirtualCar(3); val eg = engine(); eg.setSpeedFactor(1 / 0.91); g.profile = VirtualCar.ROAD
        g.drive(eg, 300.0, gps = true); eg.resetTrip()
        val rg = g.drive(eg, 600.0, gps = true, cut = 200.0..235.0)
        println("con GPS: km %+.2f %%".format(err(eg.s(g).trip.distanceKm, rg.km)))
        assertTrue(abs(err(eg.s(g).trip.distanceKm, rg.km)) < 1.0)
    }

    @Test
    fun corruptReadingsAreIgnored() {
        val c = VirtualCar(5); val e = engine(); e.setSpeedFactor(1 / 0.91)
        c.profile = VirtualCar.ROAD
        val r = c.drive(e, 1200.0, glitches = true)
        val t = e.s(c).trip
        assertTrue("máx ${t.maxSpeed}", t.maxSpeed < 125)
        assertTrue(abs(err(t.distanceKm, r.km)) < 1.5)
    }

    @Test
    fun fuelImprovesWithPhysicsAndWithEachRefuel() {
        val sum = DoubleArray(5)
        val n = 16
        var inside = 0; var total = 0
        for (seed in 1..n) {
            // Cada semilla, un coche distinto: centralita, masa y rendimiento cambian.
            val r = kotlin.random.Random(100 + seed)
            fun around(x: Double, rel: Double) = x * (1 + rel * r.nextDouble(-1.0, 1.0))
            val truth = VirtualCar.Truth(
                smokeAfr = around(17.0, 0.12), maxIq = around(59.0, 0.12), mass = around(1400.0, 0.06), cdA = around(0.64, 0.08),
                crr = around(0.0105, 0.12), etaInd = around(0.45, 0.04), friction = around(0.92, 0.15),
            )
            val c = VirtualCar(seed, truth)
            val e = engine(); e.setSpeedFactor(1 / 0.91)
            val old = OldMethod(1 / 0.91)
            val a = mixed(c, e, old = old)
            val e0 = abs(err(old.litres, a.litres)); val e1 = abs(err(e.s(c).trip.fuelL, a.litres))
            // Con barómetro entra el balance de energía.
            e.resetTrip(); mixed(c, e, baro = true); e.resetTrip()
            val b = mixed(c, e, baro = true)
            val e2 = abs(err(e.s(c).trip.fuelL, b.litres))
            // Dos depósitos.
            e.refuel(40.0, 1000.0, true, 0); var f0 = c.fuelL; var d0 = c.d; var odo = 1000.0
            val res = DoubleArray(2)
            for (k in 0..1) {
                repeat(4) { mixed(c, e, baro = true) }
                odo += (c.d - d0) / 1000
                val fill = e.refuel(c.fuelL - f0, odo, true, 1L + k)
                assertTrue(fill.message, fill.ok)
                f0 = c.fuelL; d0 = c.d
                e.resetTrip()
                val m = mixed(c, e, baro = true)
                val t = e.s(c).trip
                res[k] = abs(err(t.fuelL, m.litres))
                total++; if (res[k] / 100 < 2 * t.relSd) inside++
            }
            println("coche $seed: litros 2.15 %.1f %% · 3.0 de fábrica %.1f %% · +balance %.1f %% · 1 lleno %.1f %% · 2 llenos %.1f %% (±%.1f %%) · cero %.1f".format(e0, e1, e2, res[0], res[1], e.s(c).trip.relSd * 100, e.s(c).precision.zeroLoad ?: -1.0))
            for ((i, x) in listOf(e0, e1, e2, res[0], res[1]).withIndex()) sum[i] += x / n
        }
        println("error medio de litros: 2.15 %.1f %% · fábrica %.1f %% · balance %.1f %% · 1 lleno %.1f %% · 2 llenos %.1f %%; dentro de 2σ $inside/$total".format(*sum.toTypedArray()))
        assertTrue(sum[4] < 3.0)
        assertTrue(sum[4] < sum[1])
        assertTrue(sum[2] < sum[1])
        assertTrue(inside >= total * 0.9)
    }

    @Test
    fun refuelDiscountsKilometresDrivenWithoutTheApp() {
        val c = VirtualCar(2); val e = engine(); e.setSpeedFactor(1 / 0.91)
        mixed(c, e); e.refuel(40.0, 5000.0, true, 0)
        val d0 = c.d; val f0 = c.fuelL
        repeat(4) { mixed(c, e) }
        // 25 % del depósito con la app apagada (motor de cálculo aparte).
        mixed(c, engine())
        val r = e.refuel(c.fuelL - f0, 5000 + (c.d - d0) / 1000, true, 1)
        val ref = e.s(c).precision.refuels.single()
        println(r.message + " cobertura %.2f".format(ref.coverage))
        assertTrue(ref.coverage in 0.7..0.9)
        e.resetTrip(); val m = mixed(c, e)
        assertTrue(abs(err(e.s(c).trip.fuelL, m.litres)) < 7)
    }

    @Test
    fun learnsLoadZeroUpAndDown() {
        val c = VirtualCar(4, VirtualCar.Truth(zero = 6.0)); val e = engine(); e.setSpeedFactor(1 / 0.91)
        e.migrate(1 / 0.91, 1.0, 0.8, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
        c.profile = VirtualCar.CITY; c.drive(e, 1500.0)
        println("cero aprendido ${e.s(c).precision.zeroLoad} · km en retención ${e.s(c).trip.cutKm}")
        assertEquals(6.0, e.s(c).precision.zeroLoad!!, 0.8)
        e.resetTrip(); val c0 = c.cutD; c.drive(e, 1500.0)
        println("retención: app %.2f km, real %.2f".format(e.s(c).trip.cutKm, (c.cutD - c0) / 1000))
        assertEquals((c.cutD - c0) / 1000, e.s(c).trip.cutKm, 0.35 * (c.cutD - c0) / 1000)
    }

    @Test
    fun saveAndLoadKeepEverything() {
        val c = VirtualCar(1); val e = engine()
        mixed(c, e, gps = true, baro = true); e.refuel(40.0, 1000.0, true, 7)
        repeat(3) { mixed(c, e, gps = true, baro = true) }
        val a = e.s(c); val e2 = engine(); e2.load(e.save()); val b = e2.snapshot(c.t)
        assertEquals(a.trip.distanceKm, b.trip.distanceKm, 1e-6)
        assertEquals(a.trip.fuelL, b.trip.fuelL, 1e-6)
        assertEquals(a.precision.speedFactor, b.precision.speedFactor, 1e-9)
        assertEquals(a.tank.leftL!!, b.tank.leftL!!, 1e-6)
        assertEquals(SpeedRef.GPS, b.precision.speedRef)
        engine().load("basura"); engine().load(null)
    }

    @Test
    fun migratesOldCalibration() {
        val e = engine(); e.migrate(1.10, 0.9, 0.8, 36.8, 2.5, 3000.0, 121.0, 1.1, 3900.0)
        val s = e.snapshot(0.0)
        assertEquals(36.8, s.trip.distanceKm, 1e-9); assertEquals(2.5, s.trip.fuelL, 1e-6); assertEquals(1.10, s.precision.speedFactor, 1e-9)
    }

    @Test
    fun realIdleAndCruiseFiguresStayRealistic() {
        // Lecturas reales del Toledo al ralentí: 900 rpm, carga 21,2 %, colector 102 kPa, admisión 61 °C.
        val f = FuelEngine(EnginePreset.ASV_STAGE1); f.zero.restore(0.8)
        val idle = f.compute(LiveData(rpm = 900f, load = 21.2f, mapKpa = 102f, intakeTemp = 61f), FuelSource.LOAD).lph
        assertTrue("$idle", idle in 0.5..0.9)
        val c = f.compute(LiveData(rpm = 2600f, speed = 120f, load = 68f, mapKpa = 125f, intakeTemp = 30f), FuelSource.LOAD).lph / 1.2
        assertTrue("$c", c in 5.0..8.0)
        assertTrue(f.compute(LiveData(rpm = 2100f, speed = 90f, load = 0.8f, mapKpa = 100f), FuelSource.LOAD).cut)
        // Con sonda lambda y caudalímetro: 40 g/s a λ 2 ≈ 1,38 g/s de gasoil.
        assertEquals(5.95, f.compute(LiveData(rpm = 2000f, speed = 100f, maf = 40f, lambda = 2f), FuelSource.LAMBDA).lph, 0.05)
    }

    @Test
    fun parsesCanBatches() {
        val ask = setOf(Pid.RPM, Pid.SPEED, Pid.LOAD)
        val one = ObdParser.parseMany("410C1AF80D3204\r", ask)
        assertEquals(setOf(Pid.RPM, Pid.SPEED), one.keys) // el último llegó cortado
        val multi = ObdParser.parseMany("008\r0:410C1AF80D32\r1:045A0000000000\r", ask)
        assertEquals(3, multi.size)
        assertEquals(1726.0, PidCatalog.decode(Pid.RPM, multi[Pid.RPM]!!)!!, 1e-9)
        assertEquals(50.0, PidCatalog.decode(Pid.SPEED, multi[Pid.SPEED]!!)!!, 1e-9)
        assertNull(PidCatalog.decode(Pid.RPM, intArrayOf(0x1A)))
    }

    @Test
    fun schedulerServesEverythingOnASlowLine() {
        val s = PidScheduler(VirtualCar.SUP, Pid.LOAD, null)
        val n = mutableMapOf<Int, Int>()
        var t = 0.0
        while (t < 120) { val p = s.next(t).first(); n[p] = (n[p] ?: 0) + 1; s.done(p, t, true); t += 0.2 }
        println("reparto en 2 min: " + n.entries.joinToString { "%s=%d".format(PidCatalog[it.key]?.name ?: "voltaje", it.value) })
        assertTrue(n[Pid.RPM]!! > 150 && n[Pid.LOAD]!! > 150)
        assertTrue(VirtualCar.SUP.all { (n[it] ?: 0) >= 5 })
    }
}

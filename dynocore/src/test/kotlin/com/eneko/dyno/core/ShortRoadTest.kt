package com.eneko.dyno.core

import com.eneko.dyno.core.model.Fuel
import com.eneko.dyno.core.model.RunKind
import com.eneko.dyno.core.model.TireSize
import com.eneko.dyno.core.model.VehicleConfig
import com.eneko.dyno.core.physics.Analysis
import com.eneko.dyno.core.physics.RoadPlanner
import com.eneko.dyno.core.physics.Units
import com.eneko.dyno.core.sim.Maneuver
import com.eneko.dyno.core.sim.SimCar
import com.eneko.dyno.core.sim.SimSessionRunner
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** Medición con una recta corta: tirones en 2.ª y deceleraciones cortas (70 → 45 km/h). */
class ShortRoadTest {
    private val car = SimCar()
    private val veh = VehicleConfig(massKg = car.massKg, tire = TireSize(205, 55, 16), fuel = Fuel.GASOLINA, turbo = true, ratedPowerCv = 150.0)

    @Test
    fun shortCoastsAndSecondGear() = runBlocking {
        val r = SimSessionRunner(car, true, veh)
        r.connect()
        r.record(RunKind.SPEED_CAL, Maneuver.Cruise(2, 40.0), gear = 2)
        repeat(4) { r.record(RunKind.COASTDOWN, Maneuver.Coast(70.0, 45.0)) }
        repeat(4) { r.record(RunKind.PULL, Maneuver.Pull(2, 1800.0, 5500.0), gear = 2) }
        val res = Analysis.analyze(r.session)
        val truth = Units.kwToCv(car.peakPowerKw())
        println("Recta corta: ${"%.1f".format(res.peakCvRaw)} CV (real ${"%.1f".format(truth)}) ±${"%.1f".format(res.uncertaintyPct)} % · ${res.roadLoad}")
        res.coastRuns.forEach { println("  coast ${it.vFromKmh.toInt()}→${it.vToKmh.toInt()} corto=${it.short}") }
        res.uncertainty.forEach { println("  u ${it.first}: ${"%.2f".format(it.second)}") }
        assertTrue(res.roadLoad.measured)
        assertEquals(truth, res.peakCvRaw, truth * 0.05)
    }

    @Test
    fun plannerNumbersAreSensible() {
        val toledo = VehicleConfig(massKg = 1320.0, fuel = Fuel.DIESEL, turbo = true, ratedPowerCv = 110.0, redlineRpm = 4800.0)
        val k2 = 16.6 / 3.6 / 1000 // 2.ª del Toledo
        val full = RoadPlanner.planPull(toledo, k2, 1300.0, 4500.0, 90.0, 2000.0)
        println("Toledo 2.ª 1300-4500: ${full.pullM.toInt()} m + ${full.brakeM.toInt()} m de frenada, ${full.kmhFrom.toInt()}-${full.kmhTo.toInt()} km/h")
        assertTrue(full.pullM in 50.0..200.0)
        val short = RoadPlanner.planPull(toledo, k2, 1300.0, 4500.0, 90.0, 120.0)
        println("Con 120 m: hasta ${short.rpmTo.toInt()} rpm (${short.limitedBy})")
        assertTrue(short.rpmTo < 4500)
        val coast = RoadPlanner.planCoast(toledo, 80.0, 500.0)
        println("Deceleración en 500 m: ${coast.fromKmh.toInt()} → ${coast.toKmh.toInt()} km/h (${coast.distanceM.toInt()} m)")
        assertTrue(coast.fits)
    }
}

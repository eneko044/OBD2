package com.eneko.dyno.core

import com.eneko.dyno.core.model.Fuel
import com.eneko.dyno.core.model.RunKind
import com.eneko.dyno.core.model.Session
import com.eneko.dyno.core.model.TireSize
import com.eneko.dyno.core.model.VehicleConfig
import com.eneko.dyno.core.physics.Analysis
import com.eneko.dyno.core.physics.DynoResult
import com.eneko.dyno.core.physics.Units
import com.eneko.dyno.core.sim.Maneuver
import com.eneko.dyno.core.sim.SimCar
import com.eneko.dyno.core.sim.SimSessionRunner
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class EndToEndTest {

    private val car = SimCar()

    private fun vehicle(exact: Boolean) = VehicleConfig(
        massKg = car.massKg, tire = TireSize(205, 55, 16), fuel = Fuel.GASOLINA, turbo = true,
        engineInertia = if (exact) car.engineInertia else null,
        wheelInertiaEach = if (exact) car.wheelInertiaEach else null,
        drivetrainEff = if (exact) car.drivetrainEff else null,
        redlineRpm = 6200.0,
    )

    private fun run(can: Boolean, exact: Boolean, twoGears: Boolean = false, coast: Boolean = true): Pair<SimSessionRunner, DynoResult> = runBlocking {
        val r = SimSessionRunner(car, can, vehicle(exact))
        r.connect()
        r.record(RunKind.SPEED_CAL, Maneuver.Cruise(3, 60.0), gear = 3)
        if (twoGears) r.record(RunKind.SPEED_CAL, Maneuver.Cruise(2, 45.0), gear = 2)
        if (coast) repeat(2) { r.record(RunKind.COASTDOWN, Maneuver.Coast(115.0, 25.0)) }
        repeat(4) { r.record(RunKind.PULL, Maneuver.Pull(3, 1500.0, 6000.0), gear = 3) }
        if (twoGears) repeat(2) { r.record(RunKind.PULL, Maneuver.Pull(2, 1500.0, 6000.0), gear = 2) }
        r to Analysis.analyze(r.session)
    }

    private fun report(label: String, r: SimSessionRunner, res: DynoResult) {
        val truth = Units.kwToCv(car.peakPowerKw())
        println("== $label: muestreo rpm ${"%.1f".format(r.session.link.rpmRateHz)} Hz, multi=${r.session.link.multiPid}")
        println("   real ${"%.1f".format(truth)} CV / ${"%.0f".format(car.peakTorque())} Nm  ->  medido ${"%.1f".format(res.peakCvRaw)} CV / ${"%.0f".format(res.peakTorqueDin / res.cfDin)} Nm  ±${"%.1f".format(res.uncertaintyPct)} %")
        println("   resistencia: ${res.roadLoad}  Je=${"%.3f".format(res.engineInertia)} (${res.engineInertiaSource})")
        res.pulls.forEach { p -> println("   tirón ${p.index} ${p.direction} ${"%.1f".format(Units.kwToCv(p.peakEngineKw))} CV @${p.peakEngineRpm.toInt()} k=${"%.6f".format(p.kMsPerRpm)} ${p.kSource} ${"%.1f".format(p.rateHz)} Hz ${p.excluded ?: ""}") }
        res.warnings.forEach { println("   ! $it") }
        res.uncertainty.forEach { println("   u ${it.first}: ${"%.2f".format(it.second)}") }
    }

    /** Error relativo de la curva de potencia frente a la real entre 2500 y 5800 rpm. */
    private fun curveError(res: DynoResult): Double {
        val pts = res.curve.filter { it.rpm in 2500.0..5800.0 }
        return pts.maxOf { abs(it.engineKw / car.powerKw(it.rpm) - 1) }
    }

    @Test
    fun canWithExactParametersMatchesTruth() {
        val (r, res) = run(can = true, exact = true)
        report("CAN, parámetros exactos", r, res)
        val truth = Units.kwToCv(car.peakPowerKw())
        assertEquals(truth, res.peakCvRaw, truth * 0.02)
        assertEquals(car.peakTorque(), res.peakTorqueDin / res.cfDin, car.peakTorque() * 0.03)
        assertTrue("curva: ${curveError(res)}", curveError(res) < 0.035)
        assertTrue(res.directionsBalanced)
        assertTrue(res.roadLoad.measured)
    }

    @Test
    fun canWithDefaultParametersIsClose() {
        val (r, res) = run(can = true, exact = false)
        report("CAN, valores típicos", r, res)
        val truth = Units.kwToCv(car.peakPowerKw())
        assertEquals(truth, res.peakCvRaw, truth * 0.05)
    }

    @Test
    fun kLineIsSlowerButStillClose() {
        val (r, res) = run(can = false, exact = true)
        report("Línea K, parámetros exactos", r, res)
        val truth = Units.kwToCv(car.peakPowerKw())
        assertTrue(r.session.link.rpmRateHz < 15)
        assertEquals(truth, res.peakCvRaw, truth * 0.04)
    }

    @Test
    fun engineInertiaFromTwoGears() {
        val (r, res) = run(can = true, exact = false, twoGears = true)
        report("CAN, dos marchas", r, res)
        assertTrue(res.engineInertiaSource, res.engineInertiaSource.startsWith("medida"))
        assertEquals(car.engineInertia, res.engineInertia, 0.08)
    }

    @Test
    fun withoutCoastdownUsesDefaults() {
        val (r, res) = run(can = true, exact = true, coast = false)
        report("CAN sin deceleración", r, res)
        assertTrue(!res.roadLoad.measured)
        val truth = Units.kwToCv(car.peakPowerKw())
        assertEquals(truth, res.peakCvRaw, truth * 0.05)
    }

    @Test
    fun sessionSurvivesJsonRoundTrip() {
        val (r, res) = run(can = true, exact = true)
        val text = r.session.toJsonText()
        val back = Session.fromJson(text)
        val res2 = Analysis.analyze(back)
        println("JSON: ${text.length / 1024} KB")
        assertEquals(res.peakCvRaw, res2.peakCvRaw, 0.3)
        assertEquals(r.session.recordings.size, back.recordings.size)
    }
}

class ReportPrintTest {
    @Test
    fun printsReport() = runBlocking {
        val car = SimCar()
        val r = SimSessionRunner(car, true, VehicleConfig(name = "Simulado", massKg = car.massKg, tire = TireSize(205, 55, 16), turbo = true, ratedPowerCv = 150.0, ratedTorqueNm = 235.0))
        r.connect()
        r.record(RunKind.SPEED_CAL, Maneuver.Cruise(3, 60.0), gear = 3)
        repeat(2) { r.record(RunKind.COASTDOWN, Maneuver.Coast(115.0, 25.0)) }
        repeat(4) { r.record(RunKind.PULL, Maneuver.Pull(3, 1500.0, 6000.0), gear = 3) }
        r.record(RunKind.DIAG_PULL, Maneuver.Pull(3, 1500.0, 6000.0), gear = 3)
        val res = Analysis.analyze(r.session)
        val txt = com.eneko.dyno.core.report.TextReport.build(r.session, res)
        System.getProperty("reportOut")?.let { java.io.File(it).writeText(txt) }
        assertTrue(txt.contains("POTENCIA MÁXIMA"))
        assertEquals(4, res.pulls.count { it.valid })
    }
}

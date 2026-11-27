package com.eneko.dyno.core.sim

import com.eneko.dyno.core.model.Ambient
import com.eneko.dyno.core.model.Ch
import com.eneko.dyno.core.model.Recording
import com.eneko.dyno.core.model.RunKind
import com.eneko.dyno.core.model.Session
import com.eneko.dyno.core.model.Source
import com.eneko.dyno.core.model.VehicleConfig
import com.eneko.dyno.core.obd.ElmIo
import com.eneko.dyno.core.obd.ObdSession
import com.eneko.dyno.core.recorder.SampleMode
import com.eneko.dyno.core.recorder.Sampler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.random.Random

/**
 * Hace una sesión completa contra el coche simulado en tiempo virtual (segundos de cálculo
 * para minutos de "conducción"). Sirve para comprobar el cálculo de punta a punta.
 */
class SimSessionRunner(
    val car: SimCar = SimCar(),
    val can: Boolean = true,
    val vehicle: VehicleConfig,
    val gpsHz: Double = 1.0,
    seed: Int = 11,
) {
    val sim = CarSimulator(car, seed)
    val elm = FakeElm(sim, can, virtualTime = true, seed = seed)
    private val rnd = Random(seed)
    private val io = ElmIo(elm.input, elm.output, elm::clockNs)
    val obd = ObdSession(io)
    val session = Session("sim", 0L, vehicle)
    private lateinit var sampler: Sampler
    private var nextId = 1

    suspend fun connect() {
        session.link = obd.initialize()
        session.ambient = Ambient(sim.ambientC, 1013.25, 50.0, Source.OBD, Source.MANUAL)
        sampler = Sampler(obd, vehicle, elm::clockNs, 0L)
    }

    /** Graba una maniobra con el modo de muestreo correspondiente. */
    suspend fun record(kind: RunKind, m: Maneuver, gear: Int? = null): Recording {
        val rec = Recording(nextId++, kind, elm.clockNs() / 1e9, gear)
        sim.start(m)
        sampler.mode = when (kind) {
            RunKind.SPEED_CAL -> SampleMode.CRUISE
            RunKind.COASTDOWN -> SampleMode.COAST
            RunKind.PULL -> SampleMode.POWER
            RunKind.DIAG_PULL -> SampleMode.DIAG
            RunKind.CHECK -> SampleMode.MONITOR
        }
        sampler.target = rec
        var nextGps = sim.t
        var doneAt = -1.0
        try {
            coroutineScope {
                val job = launch { sampler.loop() }
                sampler.onLive = {
                    while (sim.t >= nextGps) {
                        val tt = nextGps
                        // GPS: velocidad Doppler con ruido de ~0,1 m/s, un poco retrasada
                        rec.series(Ch.GPS_SPEED).add(tt, sim.v + rnd.nextDouble(-0.12, 0.12))
                        rec.series(Ch.GPS_BEARING).add(tt, sim.heading + rnd.nextDouble(-3.0, 3.0))
                        rec.series(Ch.GPS_ACC).add(tt, 4.0)
                        nextGps += 1 / gpsHz
                    }
                    if (sim.maneuverDone && doneAt < 0) doneAt = sim.t
                    if (doneAt >= 0 && sim.t > doneAt + 0.5) job.cancel()
                }
            }
        } catch (_: CancellationException) {
        }
        sampler.target = null
        rec.endT = elm.clockNs() / 1e9
        session.recordings += rec
        return rec
    }
}

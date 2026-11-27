package com.eneko.dyno.core.recorder

import com.eneko.dyno.core.model.Ch
import com.eneko.dyno.core.model.Fuel
import com.eneko.dyno.core.model.Recording
import com.eneko.dyno.core.model.VehicleConfig
import com.eneko.dyno.core.obd.ObdPid
import com.eneko.dyno.core.obd.ObdSession
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive

/** Qué se prioriza al leer la centralita. */
enum class SampleMode {
    /** Entre pasos: un poco de todo para la pantalla. */
    MONITOR,

    /** Calibración a velocidad constante: rpm y velocidad por igual. */
    CRUISE,

    /** Deceleración: sobre todo velocidad. */
    COAST,

    /** Tirón: rpm lo más rápido posible; velocidad y pedal/turbo de vez en cuando. */
    POWER,

    /** Tirón de diagnóstico: todos los sensores, rpm la mitad de las veces. */
    DIAG,
}

/** Últimos valores leídos (para la pantalla). */
data class LiveValues(
    val values: Map<String, Double> = emptyMap(),
    val updatedNs: Long = 0,
    /** Lecturas de rpm por segundo en los últimos ~2 s. */
    val rpmHz: Double = 0.0,
    val requestHz: Double = 0.0,
    val responding: Boolean = true,
) {
    operator fun get(p: ObdPid): Double? = values[p.key]
    val rpm get() = values[ObdPid.RPM.key]
    val speed get() = values[ObdPid.SPEED.key]
}

/**
 * Bucle de lectura OBD. Siempre lee (para mostrar datos en directo) y, si hay una grabación
 * activa, guarda cada valor con su instante en ella.
 */
class Sampler(
    private val obd: ObdSession,
    private val vehicle: VehicleConfig,
    private val clockNs: () -> Long,
    /** Instante (ns) que es t = 0 en la sesión (cambia al empezar una sesión nueva). */
    @Volatile var t0Ns: Long,
    private val log: (String) -> Unit = {},
) {
    @Volatile
    var mode: SampleMode = SampleMode.MONITOR

    @Volatile
    var target: Recording? = null

    var onLive: (LiveValues) -> Unit = {}

    /** Con [paused] el bucle deja libre el enlace (y lo indica con [idle]) para comandos sueltos. */
    @Volatile
    var paused = false

    @Volatile
    var idle = false
        private set

    private val info get() = obd.info
    private val failures = HashMap<ObdPid, Int>()
    private val dropped = HashSet<ObdPid>()
    private val latest = LinkedHashMap<String, Double>()
    private val rpmTimes = ArrayDeque<Long>()
    private val reqTimes = ArrayDeque<Long>()
    private var counter = 0L
    private var auxIdx = 0
    private var lastBatteryNs = 0L

    private fun ok(p: ObdPid) = info.supports(p) && p !in dropped

    /** Sensores secundarios útiles, por orden de prioridad. */
    private fun auxList(all: Boolean): List<ObdPid> {
        val petrol = vehicle.fuel == Fuel.GASOLINA
        val base = buildList {
            add(if (ok(ObdPid.PEDAL_D)) ObdPid.PEDAL_D else ObdPid.THROTTLE)
            add(ObdPid.MAP)
            add(ObdPid.IAT)
            if (all) {
                add(ObdPid.MAF)
                if (petrol) {
                    add(ObdPid.TIMING); add(ObdPid.LAMBDA_CMD); add(ObdPid.STFT1); add(ObdPid.LTFT1)
                } else {
                    add(ObdPid.RAIL_PRESSURE); add(ObdPid.EGR_CMD)
                }
                add(ObdPid.FUEL_RATE); add(ObdPid.TORQUE_ACTUAL); add(ObdPid.LOAD)
                add(ObdPid.COOLANT); add(ObdPid.OIL_TEMP)
            } else {
                add(ObdPid.COOLANT)
            }
        }
        val list = base.filter(::ok).distinct()
        // Sin varios PIDs por petición, el pedal se intercala más a menudo (sirve para saber
        // si de verdad es un tirón a fondo).
        if (!all && !info.multiPid && list.size > 2) {
            val pedal = list.first()
            return list.drop(1).flatMap { listOf(pedal, it) }
        }
        return list
    }

    private val monitorList = listOf(
        ObdPid.COOLANT, ObdPid.IAT, ObdPid.MAP, ObdPid.AMBIENT, ObdPid.BARO, ObdPid.OIL_TEMP,
        ObdPid.LTFT1, ObdPid.PEDAL_D, ObdPid.THROTTLE, ObdPid.TORQUE_REF,
    )

    /** Agrupa PIDs en peticiones que quepan en una trama CAN (6 bytes tras el 0x41). */
    private fun pack(pids: List<ObdPid>, room: Int = 6): List<List<ObdPid>> {
        if (!info.multiPid) return pids.map { listOf(it) }
        val out = mutableListOf<MutableList<ObdPid>>()
        for (p in pids) {
            val g = out.lastOrNull()
            if (g != null && g.size < 3 && g.sumOf { 1 + it.bytes } + 1 + p.bytes <= room) g += p else out += mutableListOf(p)
        }
        return out
    }

    private fun nextAux(list: List<ObdPid>): List<ObdPid> {
        val groups = pack(list)
        if (groups.isEmpty()) return emptyList()
        return groups[(auxIdx++ % groups.size)]
    }

    private val rpmSpeed get() = if (info.multiPid && ok(ObdPid.SPEED)) listOf(ObdPid.RPM, ObdPid.SPEED) else listOf(ObdPid.RPM)

    /** La siguiente petición según el modo. */
    private fun next(): List<ObdPid> {
        val c = counter++
        val hasSpeed = ok(ObdPid.SPEED)
        return when (mode) {
            SampleMode.POWER -> when {
                // CAN: rpm + velocidad en cada petición; 1 de cada 6, pedal/turbo/admisión.
                info.multiPid -> if (c % 6 == 5L) nextAux(auxList(false)).ifEmpty { rpmSpeed } else rpmSpeed
                // Línea K: R R R V R R R X
                else -> when ((c % 8).toInt()) {
                    3 -> if (hasSpeed) listOf(ObdPid.SPEED) else listOf(ObdPid.RPM)
                    7 -> nextAux(auxList(false)).ifEmpty { listOf(ObdPid.RPM) }
                    else -> listOf(ObdPid.RPM)
                }
            }
            SampleMode.DIAG -> if (c % 2 == 0L) rpmSpeed else nextAux(auxList(true)).ifEmpty { rpmSpeed }
            SampleMode.CRUISE -> when {
                info.multiPid -> if (c % 5 == 4L) nextAux(auxList(true)).ifEmpty { rpmSpeed } else rpmSpeed
                else -> when ((c % 5).toInt()) {
                    0, 2 -> listOf(ObdPid.RPM)
                    1, 3 -> if (hasSpeed) listOf(ObdPid.SPEED) else listOf(ObdPid.RPM)
                    else -> nextAux(auxList(true)).ifEmpty { listOf(ObdPid.RPM) }
                }
            }
            SampleMode.COAST -> when {
                info.multiPid -> if (c % 8 == 7L) nextAux(listOf(ObdPid.IAT, ObdPid.COOLANT).filter(::ok)).ifEmpty { rpmSpeed } else listOf(ObdPid.SPEED, ObdPid.RPM).filter(::ok)
                else -> when ((c % 4).toInt()) {
                    3 -> listOf(ObdPid.RPM)
                    else -> if (hasSpeed) listOf(ObdPid.SPEED) else listOf(ObdPid.RPM)
                }
            }
            SampleMode.MONITOR -> when ((c % 3).toInt()) {
                0 -> rpmSpeed
                1 -> if (!info.multiPid && hasSpeed) listOf(ObdPid.SPEED) else nextAux(monitorList.filter(::ok)).ifEmpty { rpmSpeed }
                else -> nextAux(monitorList.filter(::ok)).ifEmpty { rpmSpeed }
            }
        }
    }

    private fun t(ns: Long) = (ns - t0Ns) / 1e9

    private fun rate(q: ArrayDeque<Long>, now: Long): Double {
        while (q.isNotEmpty() && now - q.first() > 2_000_000_000L) q.removeFirst()
        if (q.size < 2) return 0.0
        return (q.size - 1) / ((q.last() - q.first()) / 1e9)
    }

    suspend fun loop() {
        var rpmMisses = 0
        while (currentCoroutineContext().isActive) {
            if (paused) {
                idle = true
                delay(30)
                continue
            }
            idle = false
            val m = mode
            // Batería de vez en cuando, nunca durante un tirón.
            val now0 = clockNs()
            if ((m == SampleMode.MONITOR || m == SampleMode.CRUISE) && now0 - lastBatteryNs > 8_000_000_000L) {
                lastBatteryNs = now0
                obd.voltage()?.let { v ->
                    latest[Ch.BATTERY] = v
                    target?.series(Ch.BATTERY)?.add(t(clockNs()), v)
                }
            }
            val pids = next()
            val r = obd.read(pids)
            val rec = target
            val tt = t(r.tNs)
            for (p in pids) {
                val v = r.values[p]
                if (v == null) {
                    val f = (failures[p] ?: 0) + 1
                    failures[p] = f
                    // Un sensor que nunca contesta se quita de la rotación (menos RPM y velocidad).
                    if (f >= 5 && p != ObdPid.RPM && p != ObdPid.SPEED && dropped.add(p)) log("Sin respuesta de ${p.label}: se deja de pedir")
                    continue
                }
                failures[p] = 0
                latest[p.key] = v
                rec?.series(p.key)?.add(tt, v)
            }
            rec?.series(Ch.LATENCY)?.add(tt, r.latencyMs)
            reqTimes.addLast(r.tNs)
            if (ObdPid.RPM in pids) {
                if (r.values[ObdPid.RPM] != null) {
                    rpmTimes.addLast(r.tNs)
                    rpmMisses = 0
                } else {
                    rpmMisses++
                    if (rpmMisses == 3 && obd.tunedTimeout) obd.relaxTimeout()
                }
            }
            val now = clockNs()
            onLive(
                LiveValues(
                    values = HashMap(latest), updatedNs = now,
                    rpmHz = rate(rpmTimes, now), requestHz = rate(reqTimes, now), responding = rpmMisses < 4,
                ),
            )
            if (rpmMisses >= 4) delay(500)
        }
    }
}

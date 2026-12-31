package com.eneko.toledoobd.engine

import com.eneko.toledoobd.data.EnginePreset
import com.eneko.toledoobd.data.FuelSource
import com.eneko.toledoobd.data.Gearbox
import com.eneko.toledoobd.data.LiveData
import com.eneko.toledoobd.data.TripStats
import com.eneko.toledoobd.obd.Pid
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/** Contador de un recorrido (trayecto o depósito). */
class Counter {
    var km = 0.0
    var timeS = 0.0
    var movingS = 0.0
    var cutKm = 0.0
    var zones = Zones()
    var idle = Zones()
    var maxSpeed = 0.0
    var maxBoost = 0.0
    var maxRpm = 0.0
    var maxCv = 0.0

    fun save(p: Props, k: String) {
        p[k] = doubleArrayOf(km, timeS, movingS, cutKm, maxSpeed, maxBoost, maxRpm, maxCv) + zones.f + idle.f
    }

    fun load(p: Props, k: String) {
        val a = p.arr(k)?.takeIf { it.size == 14 } ?: return
        km = a[0]; timeS = a[1]; movingS = a[2]; cutKm = a[3]
        maxSpeed = a[4]; maxBoost = a[5]; maxRpm = a[6]; maxCv = a[7]
        zones = Zones(a.copyOfRange(8, 11)); idle = Zones(a.copyOfRange(11, 14))
    }
}

/** Lo que se ve del depósito actual. */
data class TankInfo(
    val started: Boolean = false,
    val km: Double = 0.0,
    val usedL: Double = 0.0,
    val leftL: Double? = null,
    val rangeKm: Double? = null,
)

/** Fiabilidad de cada cálculo (márgenes 1σ relativos). */
data class Precision(
    val speedRef: SpeedRef = SpeedRef.FACTORY,
    val speedFactor: Double = 1.0,
    val distanceSd: Double = 0.05,
    val fuelSd: Double = 0.16,
    val fuelFactors: List<Double> = listOf(1.0, 1.0, 1.0),
    val refuels: List<Refuel> = emptyList(),
    val roadKm: Double = 0.0,
    val gpsSamples: Int = 0,
    val gpsFresh: Boolean = false,
    val zeroLoad: Double? = null,
    val baroKpa: Double = 101.3,
    val baroOrigin: String = "estándar",
    val airFactor: Double = 1.0,
    val gearRatios: List<Pair<Double, Boolean>> = emptyList(),
)

data class EngineSnapshot(
    val live: LiveData,
    val lph: Float,
    val l100: Float?,
    val gear: Int?,
    val powerCv: Float?,
    val torqueNm: Float?,
    val cut: Boolean,
    val trip: TripStats,
    val tank: TankInfo,
    val precision: Precision,
)

data class FillResult(val ok: Boolean, val message: String)

/**
 * Motor de cálculo. Recibe cada lectura con su instante (s) y mantiene velocidad, distancia,
 * marcha, consumo y todo lo que se va aprendiendo del coche. Kotlin puro: se prueba sin móvil.
 */
class TelemetryEngine(
    private val preset: EnginePreset,
    private val box: Gearbox,
    source: FuelSource = FuelSource.LOAD,
) {
    val vehicle = preset.vehicle
    var source: FuelSource = source
        @Synchronized set(v) {
            field = v
            cal.source(v)
        }

    val scale = SpeedScale(1.0, 0.05, SpeedRef.FACTORY)
    private var gears = GearTracker(box, scale.k)
    private val motion = MotionFilter()
    private val fuel = FuelEngine(preset)
    private val cal = FuelCalibration(source)
    private val road = RoadLoad(vehicle)
    private val baro = Baro()

    private var live = LiveData()
    private var trip = Counter()
    private var tank = Counter()
    private var tankStarted = false
    private var tankOdo: Double? = null
    private var tankPartial = 0.0
    private var tankMissedKm = 0.0

    // Movimiento
    private var lastMeasT = Double.NaN
    private var lastMeasV = 0.0
    private var lastZ = 0.0
    private var lastZT = Double.NaN
    private var lastRpmT = Double.NaN
    private var zeroHits = 0
    private var odd = 0
    private var gpsT = Double.NaN

    // Combustible
    private var lastFuelT = Double.NaN
    private var raw = RawFuel(0.0, 0.0, 0.0, null, null, false)
    private var gapFrom: Double? = null
    private var mapT = -1e9
    private var mapSteady = false
    private var gapKm0 = 0.0
    private var kmAtFuel = 0.0
    private var smooth = 0.0

    // Altitud y odómetro de la centralita
    private var altitude: Double? = null
    private var altT = Double.NaN
    private var baroAlt = false
    private var ecuOdo: Double? = null
    private var ecuOdoKm = 0.0

    // ------------------------------------------------------------ Entradas

    /** Lectura OBD ya decodificada (unidades del PID) tomada en el instante [t] (s). */
    @Synchronized
    fun onPid(pid: Int, value: Double, t: Double) {
        if (!plausible(pid, value)) return
        when (pid) {
            Pid.SPEED -> onSpeed(value, t)
            Pid.RPM -> onRpm(value, t)
            Pid.LOAD -> live = live.copy(load = value.toFloat())
            Pid.COOLANT -> live = live.copy(coolant = value.toFloat())
            Pid.IAT -> live = live.copy(intakeTemp = value.toFloat())
            Pid.MAF -> live = live.copy(maf = value.toFloat())
            Pid.MAP -> {
                mapSteady = t - mapT < 2.5 && abs(value - (live.mapKpa ?: 0f)) <= 5
                mapT = t
                live = live.copy(mapKpa = value.toFloat())
            }
            Pid.AMBIENT -> live = live.copy(ambient = value.toFloat())
            Pid.BARO -> baro.fromEcu(value, t)
            Pid.FUEL_RATE -> live = live.copy(fuelRateLph = value.toFloat())
            Pid.FUEL_RATE_GS -> live = live.copy(fuelRateLph = FuelEngine.gsToLph(value).toFloat())
            Pid.CYL_FUEL -> live = live.copy(fuelRateLph = FuelEngine.gsToLph(value * live.rpm / 30 / 1000).toFloat())
            in Pid.LAMBDA_ALL -> live = live.copy(lambda = value.toFloat())
            Pid.VOLTAGE, Pid.MODULE_VOLTAGE -> live = live.copy(voltage = value.toFloat())
            Pid.DIST_SINCE_CLEAR, Pid.ODOMETER -> onEcuOdometer(value)
            else -> return
        }
        if (pid == Pid.MAP && live.speed < 1f && (live.rpm < 1100f) && raw.frac < 0.35) baro.fromIdleMap(value, t)
        live = live.copy(baroKpa = baro.kpa.toFloat())
        if (pid == Pid.LOAD) {
            val ms = max(motion.v, 5.0)
            val brake = -(road.dragN(ms) + 0.6 * road.internalW(live.rpm.toDouble()) / ms) / vehicle.massKg
            fuel.zero.feed(value, live, motion.a, brake, gears.gear != null, t)
        }
        integrateFuel(t)
        // Caudalímetro y presión solo se comparan si son del mismo momento y el turbo está estable.
        if (pid == Pid.MAF && mapSteady && t - mapT < 1.2) fuel.learnAir(live, raw.frac)
    }

    private fun plausible(pid: Int, v: Double): Boolean = v.isFinite() && when (pid) {
        Pid.RPM -> v <= 7000 && !(v in 1.0..249.0)
        Pid.SPEED -> v < 255
        Pid.LOAD -> v in 0.0..100.0
        Pid.COOLANT, Pid.IAT, Pid.AMBIENT -> v in -40.0..200.0
        Pid.MAP -> v in 20.0..400.0
        Pid.VOLTAGE, Pid.MODULE_VOLTAGE -> v in 5.0..18.0
        else -> true
    }

    private fun onSpeed(z: Double, t: Double) {
        val wasZ = lastZ
        lastZ = z
        lastZT = t
        if (z <= 0.0) {
            zeroHits++
            if (gap(t)) recoverGap(t, 0.0)
            motion.predict(t)
            // Dos ceros seguidos, o uno al ralentí: parado.
            if (zeroHits >= 2 || live.rpm < 1100f || motion.v < 2) {
                addDistance()
                motion.hold()
                gears.unlock()
            }
            measured(t)
            return
        }
        zeroHits = 0
        val v = scale.real(z) / 3.6
        if (gap(t)) recoverGap(t, v)
        motion.predict(t)
        val sd = sqrt((0.29 * scale.k / 3.6).pow(2) + (0.10 * motion.a).pow(2))
        if (abs(motion.surprise(v, sd)) > 6 && abs(v - motion.v) > 3) {
            // Una sola lectura disparatada se ignora; si se repite, es que el filtro iba mal.
            if (++odd < 2) return
            motion.reset(t, v)
            gears.unlock()
        }
        odd = 0
        // Si las rpm y la velocidad OBD no cuentan lo mismo, el embrague está pisado: manda la velocidad.
        if (gears.gear?.let { gears.learned(it - 1) } == true && abs(v - motion.v) * 3.6 / scale.k > 1.1 + 0.5 * abs(motion.a)) {
            gears.unlock()
            motion.loosen(1.0)
        }
        motion.update(v, sd)
        addDistance()
        measured(t)
        if (gears.gear != null && abs(motion.a) < 0.5 && t - lastRpmT < 0.8 && abs(z - wasZ) <= 2) {
            val rpm = live.rpm * (1 + motion.a * (t - lastRpmT) / max(motion.v, 3.0))
            gears.learn(rpm, z + scale.b)
        }
    }

    private fun onRpm(rpm: Double, t: Double) {
        live = live.copy(rpm = rpm.toFloat())
        lastRpmT = t
        trip.maxRpm = max(trip.maxRpm, rpm)
        if (motion.t.isNaN() || gap(t) || lastZ <= 0) {
            if (rpm < 300) gears.unlock()
            return
        }
        motion.predict(t)
        gears.onRpm(rpm, motion.v * 3.6 / scale.k, motion.vSd * 3.6 / scale.k + 0.15, t)
        val zr = gears.zFromRpm(rpm)
        if (zr != null) {
            val v = scale.k * zr / 3.6
            val sd = sqrt(0.05 * 0.05 + (0.08 * motion.a).pow(2) + (0.5 * v * gears.ratioSd()).pow(2))
            if (abs(motion.surprise(v, sd)) > 4) gears.unlock()
            else {
                motion.update(v, sd)
                measured(t)
            }
        }
        addDistance()
    }

    /** Velocidad Doppler del GPS (m/s) con su precisión, tomada en [t]. */
    @Synchronized
    fun onGps(speedMs: Double, sdMs: Double, t: Double) {
        if (sdMs > 1.5 || speedMs < 0) return
        gpsT = t
        // Sin noticias del OBD desde hace rato (motor apagado) el GPS no suma km.
        if (lastFuelT.isNaN() || t - lastFuelT > MAX_GAP) return
        val steady = abs(motion.a) < 0.25
        if (steady && !lastZT.isNaN() && abs(t - lastZT) < 1.2 && lastZ > 0) {
            scale.addGps(lastZ, speedMs * 3.6, sdMs * 3.6)
            gears.prime(scale.k)
        }
        if (lastZ <= 0 && t - lastZT < 3) return
        if (motion.t.isNaN()) return
        if (gap(t)) recoverGap(t, speedMs)
        motion.predict(t)
        val z = speedMs + motion.a * (motion.t - t).coerceIn(0.0, 1.5)
        val sd = max(sdMs, 0.2) + 0.5 * abs(motion.a)
        if (abs(motion.surprise(z, sd)) > 5 && t - lastZT < 3) return
        motion.update(z, sd)
        addDistance()
        measured(t)
    }

    /** Barómetro del móvil (hPa): presión para el cálculo del aire y desnivel. */
    @Synchronized
    fun onPhonePressure(hPa: Double, t: Double) {
        baro.fromPhone(hPa / 10, t)
        baroAlt = true
        onAltitude(44330.0 * (1 - (hPa / 1013.25).pow(0.1903)), t, 2.0)
    }

    /** Altitud del GPS: solo si el móvil no tiene barómetro. */
    @Synchronized
    fun onGpsAltitude(m: Double, t: Double) {
        if (!baroAlt) onAltitude(m, t, 6.0)
    }

    private fun onAltitude(m: Double, t: Double, tau: Double) {
        val old = altitude
        altitude = if (old == null || t - altT > 30) m else old + (m - old) * (1 - kotlin.math.exp(-(t - altT) / tau))
        altT = t
    }

    /** Cuentakilómetros de la centralita (si lo da): descubre los km hechos sin la app. */
    private fun onEcuOdometer(km: Double) {
        val last = ecuOdo
        if (last != null && km >= last && km - last < 5000) {
            val missed = (km - last) * scale.k - ecuOdoKm
            if (missed < max(1.5, 0.03 * (km - last))) return
            tankMissedKm += missed
        }
        ecuOdo = km
        ecuOdoKm = 0.0
    }

    /** La centralita ha dejado de contestar: motor apagado a efectos de pantalla. */
    @Synchronized
    fun silent() {
        live = live.copy(rpm = 0f, speed = 0f)
        smooth = 0.0
        raw = RawFuel(0.0, 0.0, 0.0, null, null, false)
        gears.unlock()
    }

    // ------------------------------------------------------------ Distancia

    private fun gap(t: Double) = lastMeasT.isNaN() || t - lastMeasT > GAP_S

    private fun measured(t: Double) {
        lastMeasT = t
        lastMeasV = motion.v
        live = live.copy(speed = (motion.v * 3.6).toFloat())
    }

    /** Hueco sin lecturas: se rellena con la media de antes y después si ha sido corto. */
    private fun recoverGap(t: Double, v: Double) {
        if (!lastMeasT.isNaN()) {
            motion.takeDistance()
            val dt = t - lastMeasT
            if (dt <= MAX_GAP && live.rpm > 0) countKm((lastMeasV + v) / 2 * dt / 1000)
        }
        motion.reset(t, v)
        gears.unlock()
    }

    private fun addDistance() = countKm(motion.takeDistance() / 1000)

    private fun countKm(km: Double) {
        trip.km = max(0.0, trip.km + km)
        tank.km = max(0.0, tank.km + km)
        ecuOdoKm += km
        if (raw.cut) {
            trip.cutKm += km
            tank.cutKm += km
        }
    }

    // ------------------------------------------------------------ Combustible

    private fun integrateFuel(t: Double) {
        val prev = raw
        val now = fuel.compute(live, source)
        raw = now
        val dt = t - lastFuelT
        val first = lastFuelT.isNaN()
        lastFuelT = t
        val kmBefore = kmAtFuel
        kmAtFuel = trip.km
        if (first || dt <= 0) return
        if (dt > GAP_S) {
            // Tras un corte, el gasoil de ese hueco se pone cuando se sepan los km recorridos en él.
            if (dt <= MAX_GAP) { gapFrom = t; gapKm0 = kmBefore }
            return
        }
        gapFrom?.let { from ->
            val km = trip.km - gapKm0
            if (!gap(t) && lastMeasT >= from || t - from > 4) {
                val per = if (trip.km > 1) trip.zones.raw / trip.km else 0.055
                if (km > 0.05) addFuel(km * per, 0.35)
                gapFrom = null
            }
        }
        if (now.lph <= 0 && live.rpm < 300f) { smooth = 0.0; return }
        val lph = (prev.lph + now.lph) / 2
        val frac = (prev.frac + now.frac) / 2
        val litres = lph * dt / 3600
        addFuel(litres, frac)
        val moving = motion.v > 1
        for (c in arrayOf(trip, tank)) {
            c.timeS += dt
            if (moving) c.movingS += dt else c.idle.add(litres, frac)
        }
        val rho = baro.kpa * 1000 / (Phys.R_AIR * ((live.ambient ?: 15f) + 273.15))
        val alt = altitude.takeIf { t - altT < 5 }
        road.step(t, dt, motion.v, live.rpm.toDouble(), frac, litres, alt, rho, gears.gear != null)
            ?.let { (z, l, km) -> cal.addRoad(z, l, km) }

        val shown = now.lph * cal.factor(now.frac)
        smooth += (shown - smooth) * (1 - kotlin.math.exp(-dt / 0.6))
        trip.maxSpeed = max(trip.maxSpeed, motion.v * 3.6)
        trip.maxBoost = max(trip.maxBoost, live.boostBar?.toDouble() ?: 0.0)
        trip.maxCv = max(trip.maxCv, road.brakeW(smooth, live.rpm.toDouble()) / W_PER_CV)
    }

    private fun addFuel(litres: Double, frac: Double) {
        trip.zones.add(litres, frac)
        tank.zones.add(litres, frac)
    }

    // ------------------------------------------------------------ Salida

    @Synchronized
    fun snapshot(now: Double): EngineSnapshot {
        val v = motion.v * 3.6
        val l100 = if (v >= 5 && live.rpm > 0) (smooth / v * 100).coerceAtMost(99.9).toFloat() else null
        val w = if (live.rpm > 300f) max(0.0, road.brakeW(smooth, live.rpm.toDouble())) else null
        val tankUsed = cal.litres(tank.zones)
        val per = if (tank.km > 20) tankUsed / tank.km else if (trip.km > 5) cal.litres(trip.zones) / trip.km else null
        val missed = tankMissedKm * (per ?: 0.06)
        val left = if (tankStarted) max(0.0, vehicle.tankL + tankPartial - tankUsed - missed).coerceAtMost(vehicle.tankL) else null
        return EngineSnapshot(
            live = live,
            lph = smooth.toFloat(),
            l100 = l100,
            gear = gears.gear,
            powerCv = w?.let { (it / W_PER_CV).toFloat() },
            torqueNm = w?.let { (it / (live.rpm * 2 * Math.PI / 60)).toFloat() },
            cut = raw.cut && v > 5,
            trip = TripStats(
                distanceKm = trip.km, fuelL = cal.litres(trip.zones), timeS = trip.timeS,
                maxSpeed = trip.maxSpeed.toFloat(), maxBoost = trip.maxBoost.toFloat(), maxRpm = trip.maxRpm.toFloat(),
                movingS = trip.movingS, idleL = cal.litres(trip.idle), cutKm = trip.cutKm, maxPowerCv = trip.maxCv.toFloat(),
                relSd = sqrt(cal.relSd(trip.zones).pow(2) + scale.sd.pow(2)).toFloat(),
            ),
            tank = TankInfo(tankStarted, tank.km + tankMissedKm, tankUsed + missed, left, if (left != null && per != null) left / per else null),
            precision = Precision(
                speedRef = scale.ref, speedFactor = scale.k, distanceSd = scale.sd, fuelSd = cal.relSd(trip.zones),
                fuelFactors = cal.factors().toList(), refuels = cal.refuels.toList(), roadKm = cal.roadKm,
                gpsSamples = scale.samples, gpsFresh = now - gpsT < 5, zeroLoad = fuel.zero.value,
                baroKpa = baro.kpa, baroOrigin = baro.origin, airFactor = fuel.airFactor.mean,
                gearRatios = gears.ratios.mapIndexed { i, r -> r.mean * scale.k to gears.learned(i) },
            ),
        )
    }

    // ------------------------------------------------------------ Acciones

    @Synchronized
    fun resetTrip() {
        trip = Counter()
        kmAtFuel = 0.0
        gapFrom = null
    }

    /** Km reales del trayecto (cuentakilómetros parcial, mapa…): corrige escala y lo ya contado. */
    @Synchronized
    fun calibrateDistance(realKm: Double): Boolean {
        if (trip.km < 5 || realKm <= 0) return false
        val r = realKm / trip.km
        if (scale.k * r !in 0.8..1.3) return false
        scale.setManual(scale.k * r, 0.012)
        gears.prime(scale.k)
        trip.km *= r
        tank.km *= r
        return true
    }

    @Synchronized
    fun setSpeedFactor(k: Double) {
        scale.setManual(k.coerceIn(0.8, 1.3), 0.02)
        gears.prime(scale.k)
    }

    @Synchronized
    fun clearSpeedCalibration() {
        scale.reset(1.0, 0.05, SpeedRef.FACTORY)
        gears.prime(1.0)
    }

    @Synchronized
    fun clearFuelCalibration() = cal.clear()

    @Synchronized
    fun relearnZero() = fuel.zero.restore(null)

    /**
     * Repostaje. [full] = hasta que salta el surtidor. Entre dos llenos se sabe el gasto real; con
     * el cuentakilómetros [odo] se descuentan además los km hechos sin la app conectada.
     */
    @Synchronized
    fun refuel(litres: Double, odo: Double?, full: Boolean, epochMs: Long): FillResult {
        if (litres !in 0.0..150.0) return FillResult(false, "Revisa los litros.")
        if (!full) {
            if (!tankStarted) return FillResult(false, "Llena primero una vez a tope para empezar a contar.")
            tankPartial += litres
            return FillResult(true, "Anotado. Contará en el próximo lleno.")
        }
        val had = tankStarted
        val odo0 = tankOdo
        val total = litres + tankPartial
        val realKm = if (odo != null && odo0 != null) odo - odo0 else null
        if (had && realKm != null && (realKm <= 0 || realKm > 2500)) {
            return FillResult(false, "Los km del cuadro no cuadran con el último lleno (%.0f). Revísalos.".format(odo0))
        }
        val z = tank.zones.copy()
        val km = tank.km
        val missed = tankMissedKm
        val est = cal.litres(z)
        tank = Counter(); tankStarted = true; tankOdo = odo; tankPartial = 0.0; tankMissedKm = 0.0
        if (!had) return FillResult(true, "Depósito lleno: empiezo a contar desde aquí. En el próximo lleno calibraré el consumo.")

        val kmAll = realKm ?: (km + missed)
        val cov = (km / max(kmAll, 0.1)).coerceAtMost(1.0)
        if (km < 50 || total < 4) return FillResult(true, "Pocos km desde el último lleno para calibrar. Empiezo un depósito nuevo.")
        if (cov < 0.6) {
            return FillResult(true, "Real: %.1f L/100. No calibro: la app solo vio el %.0f %% de los km.".format(total / kmAll * 100, cov * 100))
        }
        val ratio = total * cov / z.raw
        if (ratio !in 0.4..2.2) {
            return FillResult(true, "Los litros no cuadran con lo medido (×%.2f): no los uso. ¿Se llenó a tope las dos veces?".format(ratio))
        }
        val before = cal.relSd(z)
        cal.addRefuel(Refuel(epochMs, total, kmAll, cov, z.f, est))
        return FillResult(
            true,
            "Real: %.1f L/100. La app calculaba %.1f L y fueron %.1f. Margen del consumo: ±%.0f %% → ±%.0f %%."
                .format(total / kmAll * 100, est, total * cov, before * 100, cal.relSd(z) * 100),
        )
    }

    // ------------------------------------------------------------ Guardado

    @Synchronized
    fun save(): String {
        val p = Props()
        p["v"] = 1.0
        scale.save(p); gears.save(p); cal.save(p)
        trip.save(p, "trip"); tank.save(p, "tank")
        p["tk"] = doubleArrayOf(if (tankStarted) 1.0 else 0.0, tankPartial, tankMissedKm)
        tankOdo?.let { p["tk.odo"] = it }
        fuel.zero.value?.let { p["zero"] = it }
        p["air"] = doubleArrayOf(fuel.airFactor.mean, fuel.airFactor.info)
        ecuOdo?.let { p["odo"] = doubleArrayOf(it, ecuOdoKm) }
        return p.encode()
    }

    @Synchronized
    fun load(text: String?) {
        val p = Props.decode(text)
        if (p.num("v") == null) return
        scale.load(p)
        gears = GearTracker(box, scale.k)
        gears.load(p); cal.load(p); cal.source(source)
        trip.load(p, "trip"); tank.load(p, "tank")
        p.arr("tk")?.takeIf { it.size == 3 }?.let { tankStarted = it[0] > 0; tankPartial = it[1]; tankMissedKm = it[2] }
        tankOdo = p.num("tk.odo")
        p.num("zero")?.let { fuel.zero.restore(it) }
        p.arr("air")?.takeIf { it.size == 2 }?.let { fuel.airFactor.restore(it[0], it[1]) }
        p.arr("odo")?.takeIf { it.size == 2 }?.let { ecuOdo = it[0]; ecuOdoKm = it[1] }
    }

    /** Pasa lo que ya tenías calibrado en la versión 2.x. */
    @Synchronized
    fun migrate(speedFactor: Double, calibration: Double, zero: Double?, km: Double, litres: Double, timeS: Double, maxSpeed: Double, maxBoost: Double, maxRpm: Double) {
        if (abs(speedFactor - 1) > 1e-4) scale.setManual(speedFactor, 0.015)
        gears = GearTracker(box, scale.k)
        if (abs(calibration - 1) > 1e-4) { cal.base = calibration; cal.baseSd = 0.08; cal.changed() }
        zero?.let { fuel.zero.restore(it) }
        trip.km = km; trip.timeS = timeS; trip.movingS = timeS
        trip.maxSpeed = maxSpeed; trip.maxBoost = maxBoost; trip.maxRpm = maxRpm
        trip.zones.add(litres / calibration, 0.3)
    }

    private companion object {
        const val GAP_S = 3.0
        const val MAX_GAP = 120.0
        const val W_PER_CV = 735.5
    }
}

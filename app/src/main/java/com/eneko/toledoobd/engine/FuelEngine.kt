package com.eneko.toledoobd.engine

import com.eneko.toledoobd.data.EnginePreset
import com.eneko.toledoobd.data.FuelSource
import com.eneko.toledoobd.data.LiveData
import com.eneko.toledoobd.data.Vehicle
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/** Constantes físicas del gasóleo A (EN 590) y del aire. */
object Phys {
    const val DIESEL_G_PER_L = 835.0
    const val DIESEL_MJ_PER_KG = 42.7
    const val AFR_STOICH = 14.5
    const val R_AIR = 287.05
    const val CO2_KG_PER_L = 2.64
    const val G = 9.81
}

/** Interpolación lineal en una tabla. */
internal fun interp(x: FloatArray, y: FloatArray, v: Double): Double {
    if (v <= x.first()) return y.first().toDouble()
    if (v >= x.last()) return y.last().toDouble()
    val i = x.indexOfFirst { it >= v }
    val t = (v - x[i - 1]) / (x[i] - x[i - 1])
    return y[i - 1] + (y[i] - y[i - 1]) * t
}

/** Consumo en bruto (sin calibrar) y en qué zona de carga trabaja el motor. */
data class RawFuel(val lph: Double, val frac: Double, val iqMg: Double, val airMg: Double?, val mafAirMg: Double?, val cut: Boolean)

/**
 * Consumo a partir de los sensores.
 *
 * Diésel sin caudal por OBD (EDC15): el PID 04 es la cantidad inyectada respecto a la máxima
 * permitida en ese instante. Ese máximo es el menor de dos límites:
 *  - humos: aire que cabe en el cilindro (presión, temperatura y llenado según rpm) / 17;
 *  - par: inyección máxima del motor, que baja por encima de 3000 rpm.
 */
class FuelEngine(private val preset: EnginePreset) {
    private val vehicle: Vehicle = preset.vehicle

    /** Aire real / calculado a plena carga (EGR cerrada), según un caudalímetro creíble. */
    val airFactor = Scalar(1.0, 0.08, 0.02)
    var mafHealthy = false
        private set
    val zero = LoadZero()

    fun airMg(d: LiveData): Double? {
        val map = d.mapKpa ?: return null
        val tK = (d.intakeTemp ?: 30f) + 273.15
        val ve = interp(VE_RPM, VE, d.rpm.toDouble())
        return ve * map * 1000.0 * (vehicle.cylVolumeL / 1000.0) / (Phys.R_AIR * tK) * 1e6
    }

    private fun mafMg(d: LiveData): Double? {
        val m = d.maf ?: return null
        if (m < 0.5f || d.rpm < 300f) return null
        return m * 1000.0 / (d.rpm / 30.0)
    }

    fun maxIqMg(d: LiveData): Double {
        val torque = preset.maxIqMg * interp(TORQUE_RPM, TORQUE, d.rpm.toDouble())
        // Sin presión del colector: curva típica de plena carga por rpm.
        val air = airMg(d) ?: return preset.maxIqMg * interp(FULL_RPM, FULL, d.rpm.toDouble())
        return minOf(air * airFactor.mean / SMOKE_AFR, torque)
    }

    /** Aprende el llenado real con el caudalímetro, solo a plena carga y si sus datos son creíbles. */
    fun learnAir(d: LiveData, frac: Double) {
        if (frac < 0.8 || d.rpm !in 1800f..3800f || (d.boostBar ?: 0f) < 0.3f) return
        val r = (mafMg(d) ?: return) / (airMg(d) ?: return)
        // Por debajo del 85 % el caudalímetro está gastado: se ignora y manda la presión.
        mafHealthy = r in 0.85..1.12
        if (mafHealthy) airFactor.add(r, 0.12)
    }

    fun compute(d: LiveData, source: FuelSource): RawFuel {
        val air = airMg(d)
        val maf = mafMg(d)
        if (d.rpm < 300f) return RawFuel(0.0, 0.0, 0.0, air, maf, false)
        val strokes = d.rpm / 30.0 // inyecciones por segundo (4 cil., 4 tiempos)
        val frac = d.load?.let { zero.fraction(it.toDouble()) } ?: 0.4
        val lph = when (source) {
            FuelSource.FUEL_RATE -> d.fuelRateLph?.toDouble() ?: 0.0
            FuelSource.LAMBDA -> {
                val l = d.lambda
                val m = d.maf
                if (l == null || m == null || l < 0.6f) 0.0
                // Con λ muy alta (≥ 7) la sonda está en su tope: motor en retención.
                else if (l >= 7f) 0.0 else gsToLph(m / (Phys.AFR_STOICH * l))
            }
            FuelSource.LOAD -> if (d.load == null) 0.0 else gsToLph(frac * maxIqMg(d) * strokes / 1000)
            FuelSource.MAF -> gsToLph((d.maf ?: 0f) / 22.0)
            FuelSource.NONE -> 0.0
        }
        // Retención: el diésel corta la inyección por completo.
        val cut = source == FuelSource.LOAD && d.speed > 15f && d.rpm > 1150f && frac < 0.015
        val out = if (cut) 0.0 else lph
        val iq = out * Phys.DIESEL_G_PER_L / 3600 * 1000 / strokes
        return RawFuel(out, frac, iq, air, maf, cut || (out < 0.05 && d.speed > 15f))
    }

    companion object {
        /** Relación aire/gasoil mínima que permite el limitador de humos (λ ≈ 1,17). */
        private const val SMOKE_AFR = 17.0
        private val VE_RPM = floatArrayOf(800f, 1500f, 2000f, 2500f, 3000f, 3500f, 4000f, 4500f)
        private val VE = floatArrayOf(0.85f, 0.87f, 0.88f, 0.88f, 0.87f, 0.85f, 0.82f, 0.78f)
        private val TORQUE_RPM = floatArrayOf(2500f, 3000f, 3500f, 4000f, 4500f)
        private val TORQUE = floatArrayOf(1f, 0.96f, 0.86f, 0.75f, 0.60f)
        private val FULL_RPM = floatArrayOf(800f, 1000f, 1250f, 1500f, 1750f, 2000f, 2500f, 3000f, 3500f, 4000f, 4500f)
        private val FULL = floatArrayOf(0.48f, 0.55f, 0.68f, 0.84f, 0.97f, 1.0f, 0.98f, 0.90f, 0.77f, 0.65f, 0.52f)

        fun gsToLph(gs: Double) = gs * 3600 / Phys.DIESEL_G_PER_L

        fun source(sup: Set<Int>, hasLambda: Boolean): FuelSource = when {
            0x5E in sup || 0x9D in sup || 0xA2 in sup -> FuelSource.FUEL_RATE
            hasLambda && 0x10 in sup -> FuelSource.LAMBDA
            0x04 in sup -> FuelSource.LOAD
            0x10 in sup -> FuelSource.MAF
            else -> FuelSource.NONE
        }
    }
}

/**
 * Carga que marca la centralita con inyección cero. Se toma la mediana de cada retención y, de las
 * últimas, el cuartil bajo (algunas serán un gas muy leve cuesta arriba, que marca de más). Una
 * lectura mala suelta no la mueve y, al revés que antes, puede subir o bajar.
 */
class LoadZero {
    var value: Double? = null
        private set
    private val current = ArrayList<Double>()
    private val episodes = ArrayDeque<Double>()
    private var since = 0.0

    fun fraction(load: Double): Double {
        val z = value ?: 0.0
        return ((load - z) / (100 - z)).coerceIn(0.0, 1.0)
    }

    /** Llamar con cada lectura de carga. [drag] = deceleración esperable sin gas (m/s², negativa). */
    fun feed(load: Double, d: LiveData, accel: Double, drag: Double, geared: Boolean, t: Double): Boolean {
        val coasting = geared && d.speed >= 25f && d.rpm >= 1300f && accel < drag && (d.boostBar ?: 0f) < 0.2f && load < 40
        if (!coasting) {
            current.clear()
            return false
        }
        if (current.isEmpty()) since = t
        current += load
        if (t - since < 1.5 || current.size < 4) return false
        val m = median(current.drop(1))
        current.clear()
        episodes.addLast(m)
        while (episodes.size > 9) episodes.removeFirst()
        val old = value
        value = episodes.sorted()[episodes.size / 4]
        return old == null || abs(old - value!!) > 0.3
    }

    fun restore(v: Double?) {
        value = v; current.clear(); episodes.clear()
        if (v != null) repeat(3) { episodes.addLast(v) }
    }
}

internal fun median(v: Collection<Double>): Double {
    val s = v.sorted()
    return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2
}

/** Presión atmosférica: PID 33, barómetro del móvil o, si no hay, el colector al ralentí. */
class Baro {
    var kpa = 101.3
        private set
    var origin = "estándar"
        private set
    private var ecuAt = -1e9
    private var phoneAt = -1e9

    fun fromEcu(v: Double, t: Double) { if (v in 60.0..110.0) { kpa = v; ecuAt = t; origin = "centralita" } }

    fun fromPhone(v: Double, t: Double) {
        if (v !in 60.0..110.0) return
        phoneAt = t
        if (t - ecuAt > 300) { kpa = v; origin = "barómetro del móvil" }
    }

    /** Al ralentí o con el contacto puesto el turbo no sopla: el colector está a presión atmosférica. */
    fun fromIdleMap(map: Double, t: Double) {
        if (map !in 60.0..110.0 || t - ecuAt < 300 || t - phoneAt < 60) return
        kpa += (map - kpa) * 0.2
        origin = "colector al ralentí"
    }
}

/** Litros en bruto repartidos en tres zonas de carga (baja, media, alta). */
class Zones(val f: DoubleArray = DoubleArray(3)) {
    fun add(litres: Double, frac: Double) {
        val w = weights(frac)
        for (i in 0..2) f[i] += litres * w[i]
    }

    val raw get() = f.sum()
    fun copy() = Zones(f.copyOf())

    companion object {
        fun weights(x: Double): DoubleArray = when {
            x <= LOW -> doubleArrayOf(1.0, 0.0, 0.0)
            x <= MID -> ((x - LOW) / (MID - LOW)).let { doubleArrayOf(1 - it, it, 0.0) }
            x <= HIGH -> ((x - MID) / (HIGH - MID)).let { doubleArrayOf(0.0, 1 - it, it) }
            else -> doubleArrayOf(0.0, 0.0, 1.0)
        }
        private const val LOW = 0.15
        private const val MID = 0.40
        private const val HIGH = 0.75
    }
}

/** Un repostaje a tope usado para calibrar. */
data class Refuel(
    val epochMs: Long,
    val litres: Double,
    val km: Double,
    /** Parte del depósito que la app ha visto (1 = todos los km). */
    val coverage: Double,
    val zones: DoubleArray,
    val estimated: Double,
) {
    val l100 get() = if (km > 1) litres / km * 100 else null
}

/**
 * Calibración del consumo: un factor por zona de carga. Junta el valor de fábrica, el balance
 * de energía del coche (peso, aire, rodadura y desnivel) y todos los repostajes, cada uno con el
 * peso que merece su margen de error.
 */
class FuelCalibration(source: FuelSource) {
    val refuels = ArrayList<Refuel>()
    /** Punto de partida: 1, o la calibración que ya tuvieras de versiones anteriores. */
    var base = 1.0
    var baseSd = priorSd(source)
    val roadZones = Zones()
    var roadLitres = 0.0
    var roadKm = 0.0
    private var cache: Bayes? = null

    fun source(s: FuelSource) {
        if (base == 1.0) baseSd = priorSd(s)
        cache = null
    }

    fun changed() { cache = null }

    private fun post(): Bayes = cache ?: run {
        val common = baseSd * baseSd
        val own = (baseSd * 0.55).let { it * it }
        val b = Bayes.prior(DoubleArray(3) { base }, Array(3) { i -> DoubleArray(3) { j -> base * base * (common + if (i == j) own else 0.0) } })
        if (roadKm > 5 && roadLitres > 0) {
            // Error sistemático ~10 % (peso, Cx, rendimiento): por muchos km que haya, cuenta como uno.
            val rel = sqrt(ROAD_SD * ROAD_SD + 0.2 * 0.2 * 5 / roadKm)
            b.add(roadZones.f, roadLitres, rel * roadLitres)
        }
        for (r in refuels) {
            // Corte del surtidor ±0,6 L, y los km sin app añaden duda.
            val y = r.litres * r.coverage
            val sd = sqrt(0.6 * 0.6 + (0.015 * y) * (0.015 * y) + ((1 - r.coverage) * 0.35 * y).let { it * it })
            b.add(r.zones, y, sd)
        }
        cache = b
        b
    }

    fun factors(): DoubleArray = post().mean().map { it.coerceIn(0.4, 2.2) }.toDoubleArray()
    fun factor(frac: Double) = Zones.weights(frac).let { w -> factors().let { f -> (0..2).sumOf { i -> w[i] * f[i] } } }
    fun litres(z: Zones) = factors().let { f -> (0..2).sumOf { z.f[it] * f[it] } }

    /** Margen relativo (1σ) de los litros de [z]. */
    fun relSd(z: Zones): Double {
        val l = litres(z)
        return if (l < 1e-6) post().sd(doubleArrayOf(.3, .5, .2)) else post().sd(z.f) / l
    }

    fun addRoad(z: Zones, litres: Double, km: Double) {
        // Olvida despacio (≈400 km) para seguir cambios del coche.
        val k = max(0.0, 1 - km / 400)
        for (i in 0..2) roadZones.f[i] = roadZones.f[i] * k + z.f[i]
        roadLitres = roadLitres * k + litres
        roadKm = roadKm * k + km
        cache = null
    }

    fun addRefuel(r: Refuel) {
        refuels += r
        while (refuels.size > 15) refuels.removeAt(0)
        cache = null
    }

    fun clear() {
        refuels.clear(); roadZones.f.fill(0.0); roadLitres = 0.0; roadKm = 0.0; base = 1.0; cache = null
    }

    fun save(p: Props) {
        p["fc.base"] = base; p["fc.baseSd"] = baseSd
        p["fc.road"] = roadZones.f + doubleArrayOf(roadLitres, roadKm)
        p["fc.refuels"] = refuels.joinToString(";") { r ->
            (listOf(r.epochMs.toDouble(), r.litres, r.km, r.coverage, r.estimated) + r.zones.toList()).joinToString(",")
        }
    }

    fun load(p: Props) {
        p.num("fc.base")?.let { base = it }
        p.num("fc.baseSd")?.let { baseSd = it }
        p.arr("fc.road")?.takeIf { it.size == 5 }?.let {
            for (i in 0..2) roadZones.f[i] = it[i]
            roadLitres = it[3]; roadKm = it[4]
        }
        refuels.clear()
        p.str("fc.refuels").orEmpty().split(';').forEach { s ->
            val a = s.split(',').mapNotNull { it.toDoubleOrNull() }
            if (a.size == 8) refuels += Refuel(a[0].toLong(), a[1], a[2], a[3], a.subList(5, 8).toDoubleArray(), a[4])
        }
        cache = null
    }

    companion object {
        const val ROAD_SD = 0.10
        fun priorSd(s: FuelSource) = when (s) {
            FuelSource.FUEL_RATE -> 0.04
            FuelSource.LAMBDA -> 0.07
            FuelSource.LOAD -> 0.15
            else -> 0.25
        }
    }
}

/**
 * Consumo que hace falta según la física: energía para mover el coche (aceleración, desnivel,
 * aire y rodadura) más rozamiento interno del motor. No usa la carga de la centralita, así que
 * sirve para comprobar el nivel del consumo antes del primer repostaje.
 */
class RoadLoad(private val v: Vehicle) {
    private var on = false
    private var t0 = 0.0
    private var v0 = 0.0
    private var h0 = 0.0
    private var loss = 0.0
    private var internal = 0.0
    private var km = 0.0
    private var zones = Zones()

    /** Potencia (W) que gasta el propio motor: rozamiento, bombeo y alternador. */
    fun internalW(rpm: Double): Double {
        val fmep = 1.05e5 + 0.27e5 * (rpm / 1000) // Pa
        return fmep * (v.cylVolumeL * 4 / 1000) * rpm / 120 + ACC_W
    }

    /** Potencia al freno (W) con un caudal dado. */
    fun brakeW(lph: Double, rpm: Double): Double =
        lph * Phys.DIESEL_G_PER_L / 3600 * Phys.DIESEL_MJ_PER_KG * 1000 * ETA_IND - internalW(rpm)

    /** Fuerza de avance en llano (N) a velocidad [ms]. */
    fun dragN(ms: Double, rho: Double = 1.2) = 0.5 * rho * v.cdA * ms * ms + v.crr * v.massKg * Phys.G

    /**
     * Añade un tramo de [dt] s. Devuelve (zonas en bruto, litros físicos, km) al cerrar una ventana
     * válida. Solo cuentan tramos con gas y marcha metida, donde no puede haber freno.
     */
    fun step(t: Double, dt: Double, ms: Double, rpm: Double, frac: Double, rawL: Double, altitude: Double?, rho: Double, locked: Boolean): Triple<Zones, Double, Double>? {
        val ok = locked && altitude != null && ms > 8 && frac > 0.12 && dt < 2
        if (!ok) { val r = close(t, ms, altitude); on = false; return r }
        if (!on) {
            on = true; t0 = t; v0 = ms; h0 = altitude!!; loss = 0.0; internal = 0.0; km = 0.0; zones = Zones()
            return null
        }
        loss += dragN(ms, rho) * ms * dt
        internal += internalW(rpm) * dt
        km += ms * dt / 1000
        zones.add(rawL, frac)
        if (t - t0 >= 60) { val r = close(t, ms, altitude); on = false; return r }
        return null
    }

    private fun close(t: Double, ms: Double, altitude: Double?): Triple<Zones, Double, Double>? {
        if (!on || altitude == null || t - t0 < 10) return null
        val m = v.massKg
        val e = 0.5 * m * 1.04 * (ms * ms - v0 * v0) + m * Phys.G * (altitude - h0) + loss
        val fuelJ = (e / ETA_DRIVE + internal) / ETA_IND
        val litres = fuelJ / 1e6 / Phys.DIESEL_MJ_PER_KG / (Phys.DIESEL_G_PER_L / 1000)
        return Triple(zones, litres, km)
    }

    companion object {
        const val ETA_DRIVE = 0.93
        const val ETA_IND = 0.45
        const val ACC_W = 500.0
    }
}

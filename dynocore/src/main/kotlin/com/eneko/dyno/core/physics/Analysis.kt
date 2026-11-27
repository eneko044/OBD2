package com.eneko.dyno.core.physics

import com.eneko.dyno.core.model.Ch
import com.eneko.dyno.core.model.Recording
import com.eneko.dyno.core.model.RunKind
import com.eneko.dyno.core.model.Session
import com.eneko.dyno.core.model.Source
import com.eneko.dyno.core.model.VehicleConfig
import com.eneko.dyno.core.obd.ObdPid
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

// ====================================================================== resultados

/** Relación velocidad/rpm de una marcha medida a velocidad constante. */
data class GearCal(
    val recId: Int,
    val gear: Int?,
    /** m/s por cada rpm. */
    val kMsPerRpm: Double,
    val source: String,
    /** Velocidad real (GPS) / velocidad OBD. null sin GPS. */
    val obdSpeedFactor: Double?,
    val meanKmh: Double,
    val meanRpm: Double,
    val windowS: Double,
    /** Incertidumbre relativa estimada de k. */
    val kUnc: Double,
) {
    val kmhPer1000: Double get() = kMsPerRpm * 3.6 * 1000
}

data class CoastRun(
    val recId: Int,
    val tStart: Double,
    val tEnd: Double,
    val bearing: Double?,
    val vFromKmh: Double,
    val vToKmh: Double,
    /** Deceleración = a + c·v² (m/s², 1/m). */
    val a: Double,
    val c: Double,
    val rms: Double,
    val points: Int,
    val speedSource: String,
    val neutralOk: Boolean,
    /** Puntos (velocidad m/s, deceleración m/s²) para el ajuste conjunto de todas las deceleraciones. */
    val vs: DoubleArray = DoubleArray(0),
    val decs: DoubleArray = DoubleArray(0),
    /** Peso de cada punto (las muestras suavizadas están correlacionadas: valen menos que independientes). */
    val weight: Double = 1.0,
) {
    /** Tramo corto: a y c no se pueden separar con este tramo solo ([c] es NaN y [a] es la deceleración media). */
    val short: Boolean get() = c.isNaN()
}

/** Resistencia al avance F(v) = f0 + f2·v² (N, v en m/s). */
data class RoadLoad(
    val measured: Boolean,
    val paired: Boolean,
    val f0: Double,
    val f2: Double,
    val cdA: Double,
    val crr: Double,
    val note: String,
    /** Masa efectiva en punto muerto y covarianza de (a, c) en unidades de deceleración. */
    val mEff: Double = 1.0,
    val varA: Double = 0.0,
    val varC: Double = 0.0,
    val covAC: Double = 0.0,
) {
    fun force(v: Double) = f0 + f2 * v * v

    /** Incertidumbre relativa (1 sigma) de la resistencia a la velocidad v. */
    fun relUnc(v: Double): Double {
        val v2 = v * v
        val variance = varA + v2 * v2 * varC + 2 * v2 * covAC
        return mEff * kotlin.math.sqrt(kotlin.math.max(0.0, variance)) / force(v)
    }
}

data class PullResult(
    val index: Int,
    val recId: Int,
    val kind: RunKind,
    val tStart: Double,
    val tEnd: Double,
    val gear: Int?,
    val kMsPerRpm: Double,
    val kSource: String,
    val bearing: Double?,
    /** 'A' o 'B' según el sentido de la marcha (para compensar pendiente y viento). */
    var direction: Char = 'A',
    val rateHz: Double,
    val rpm: DoubleArray,
    val wheelKw: DoubleArray,
    val engineKw: DoubleArray,
    /** Partes de la potencia de motor (kW) para el balance: inercia del coche, resistencia, inercia motor. */
    val inertiaKw: DoubleArray,
    val roadKw: DoubleArray,
    val engineInertiaKw: DoubleArray,
    val omegaDot: DoubleArray,
    val accel: DoubleArray,
    val speedKmhFrom: Double,
    val speedKmhTo: Double,
    val pedalMax: Double?,
    val warnings: MutableList<String> = mutableListOf(),
    var excluded: String? = null,
) {
    val valid get() = excluded == null
    private fun idxMax(a: DoubleArray) = a.indices.maxByOrNull { a[it] } ?: 0
    val peakEngineKw get() = engineKw.maxOrNull() ?: 0.0
    val peakEngineRpm get() = rpm.getOrElse(idxMax(engineKw)) { 0.0 }
    val peakWheelKw get() = wheelKw.maxOrNull() ?: 0.0
    fun torqueNm(i: Int) = engineKw[i] * 1000 / Units.rpmToRadS(rpm[i])
    val peakTorqueNm get() = rpm.indices.maxOfOrNull { torqueNm(it) } ?: 0.0
    val peakTorqueRpm get() = rpm.getOrElse(rpm.indices.maxByOrNull { torqueNm(it) } ?: 0) { 0.0 }
    /** Relación total de transmisión (motor/rueda) deducida de k y del radio. */
    fun overallRatio(radius: Double) = Units.rpmToRadS(1.0) * radius / kMsPerRpm
}

data class CurvePoint(
    val rpm: Double,
    val wheelKw: Double,
    val engineKw: Double,
    val engineKwCorr: Double,
    val torqueNm: Double,
    val torqueNmCorr: Double,
    val pulls: Int,
    val balanced: Boolean,
    val spreadKw: Double,
)

enum class Status { OK, INFO, WARN, BAD }

data class DiagItem(val group: String, val title: String, val value: String, val status: Status, val detail: String = "")

data class DynoResult(
    val vehicle: VehicleConfig,
    val gearCals: List<GearCal>,
    val coastRuns: List<CoastRun>,
    val roadLoad: RoadLoad,
    val pulls: List<PullResult>,
    val curve: List<CurvePoint>,
    val cfDin: Double,
    val cfSecondaryName: String,
    val cfSecondary: Double,
    val airDensity: Double,
    val engineInertia: Double,
    val engineInertiaSource: String,
    val drivetrainEff: Double,
    val uncertaintyPct: Double,
    val uncertainty: List<Pair<String, Double>>,
    val directionsBalanced: Boolean,
    val diagnostics: List<DiagItem>,
    val warnings: List<String>,
) {
    val hasPower get() = curve.isNotEmpty()
    private val peakIdx get() = curve.indices.maxByOrNull { curve[it].engineKwCorr } ?: -1
    private val torqueIdx get() = curve.indices.maxByOrNull { curve[it].torqueNmCorr } ?: -1
    val peakCvDin get() = if (peakIdx < 0) 0.0 else Units.kwToCv(curve[peakIdx].engineKwCorr)
    val peakKwDin get() = if (peakIdx < 0) 0.0 else curve[peakIdx].engineKwCorr
    val peakCvRaw get() = curve.maxOfOrNull { Units.kwToCv(it.engineKw) } ?: 0.0
    val peakRpm get() = if (peakIdx < 0) 0.0 else curve[peakIdx].rpm
    val peakTorqueDin get() = if (torqueIdx < 0) 0.0 else curve[torqueIdx].torqueNmCorr
    val peakTorqueRpm get() = if (torqueIdx < 0) 0.0 else curve[torqueIdx].rpm
    val peakWheelCv get() = curve.maxOfOrNull { Units.kwToCv(it.wheelKw) } ?: 0.0
    val peakCvSecondary get() = peakCvRaw * cfSecondary
    val confidence: String
        get() = when {
            !hasPower -> "sin datos"
            uncertaintyPct <= 4.5 -> "alta"
            uncertaintyPct <= 8.0 -> "media"
            else -> "baja"
        }
}

// ====================================================================== análisis

object Analysis {

    private const val GRID_STEP = 50.0

    fun analyze(s: Session, overrides: VehicleConfig? = null): DynoResult {
        val veh = overrides ?: s.vehicle
        val warnings = mutableListOf<String>()
        val amb = s.ambient
        val rho = Corrections.airDensity(amb)

        val cals = s.recordings.filter { it.kind == RunKind.SPEED_CAL }.mapNotNull { calibrate(it) }
        val obdFactor = cals.mapNotNull { it.obdSpeedFactor }.takeIf { it.isNotEmpty() }?.let { Stats.median(it) }

        val coast = s.recordings.filter { it.kind == RunKind.COASTDOWN }.flatMap { coastRuns(it, obdFactor) }
        val road = roadLoad(coast, veh, rho, warnings)

        // --- tirones
        val eta = veh.drivetrainEffUsed
        var je = veh.engineInertiaUsed
        var jeSource = if (veh.engineInertia != null) "introducida a mano" else "valor típico"
        val pullRecs = s.recordings.filter { it.kind == RunKind.PULL || it.kind == RunKind.DIAG_PULL }
        val segments = pullRecs.flatMap { r -> PullDetector.segments(r).map { r to it } }

        fun computeAll(jeNow: Double): List<PullResult> = segments.mapIndexedNotNull { i, (r, seg) ->
            computePull(i + 1, r, seg, veh, road, cals, obdFactor, eta, jeNow)
        }

        var pulls = computeAll(je)
        assignDirections(pulls)

        // Inercia del motor a partir de tirones en dos marchas distintas (si el usuario no la fijó).
        if (veh.engineInertia == null) {
            estimateEngineInertia(pulls.filter { it.valid && it.kind == RunKind.PULL }, eta)?.let { est ->
                je = est
                jeSource = "medida con tirones en dos marchas"
                pulls = computeAll(je)
                assignDirections(pulls)
            }
        }

        rejectOutliers(pulls)
        val usable = pulls.filter { it.valid }
        val directionsBalanced = usable.any { it.direction == 'A' } && usable.any { it.direction == 'B' }

        val cfDin = Corrections.din70020(amb)
        val (secName, secCf) = Corrections.secondary(amb, veh.fuel)
        val curve = combine(usable, cfDin)

        if (pullRecs.isNotEmpty() && segments.isEmpty()) warnings += "No se ha detectado ningún tirón válido en las grabaciones."
        if (usable.isNotEmpty() && !directionsBalanced) {
            warnings += if (usable.all { it.bearing == null }) {
                "Sin GPS no se sabe en qué sentido se hizo cada tirón: una pendiente pequeña puede falsear el resultado."
            } else {
                "Todos los tirones válidos son en el mismo sentido: repite en sentido contrario para anular pendiente y viento."
            }
        }
        if (usable.size in 1..2) warnings += "Con ${usable.size} tirón(es) válido(s) la repetibilidad es poco fiable: lo ideal son 4 (2 en cada sentido)."
        if (cals.isEmpty()) warnings += "No hay calibración de velocidad con GPS: la velocidad sale del OBD (±3 %), y la potencia depende de ella al cuadrado."
        if (amb.tempSource == Source.DEFAULT || amb.pressureSource == Source.DEFAULT) {
            warnings += "Faltan temperatura o presión ambiente medidas: la corrección DIN usa valores estándar."
        }

        val unc = uncertainty(usable, curve, veh, road, cals, amb, directionsBalanced, jeSource)
        val diag = Diagnostics.build(s, veh, usable.ifEmpty { pulls }, cals, road, coast, obdFactor, curve, cfDin)

        return DynoResult(
            vehicle = veh, gearCals = cals, coastRuns = coast, roadLoad = road, pulls = pulls, curve = curve,
            cfDin = cfDin, cfSecondaryName = secName, cfSecondary = secCf, airDensity = rho,
            engineInertia = je, engineInertiaSource = jeSource, drivetrainEff = eta,
            uncertaintyPct = unc.first, uncertainty = unc.second, directionsBalanced = directionsBalanced,
            diagnostics = diag, warnings = warnings + pulls.flatMap { p -> p.warnings.map { "Tirón ${p.index}: $it" } },
        )
    }

    // ------------------------------------------------------------------ calibración de marcha

    fun calibrate(r: Recording): GearCal? {
        val rpm = r.channels[ObdPid.RPM.key] ?: return null
        val rt = rpm.times()
        val rv = rpm.values()
        if (rt.size < 8) return null
        val gps = r.channels[Ch.GPS_SPEED]
        val gt = gps?.times() ?: DoubleArray(0)
        val gv = gps?.values() ?: DoubleArray(0)
        val obd = r.channels[ObdPid.SPEED.key]
        val ot = obd?.times() ?: DoubleArray(0)
        val ov = obd?.values() ?: DoubleArray(0)

        // Busca la ventana más estable de al menos 5 s (rpm casi constantes y por encima de ralentí).
        var best: Triple<Int, Int, Double>? = null
        var j = 0
        for (i in rt.indices) {
            while (j < rt.size && rt[j] - rt[i] < 5.0) j++
            if (j >= rt.size) break
            var lo = i
            // ventana [i, j]: se amplía hasta 12 s mientras siga estable
            var hi = j
            fun cv(a: Int, b: Int): Double {
                var s = 0.0
                var s2 = 0.0
                for (k in a..b) {
                    s += rv[k]; s2 += rv[k] * rv[k]
                }
                val n = (b - a + 1).toDouble()
                val m = s / n
                return sqrt(max(0.0, s2 / n - m * m)) / m
            }
            var c = cv(lo, hi)
            if (c > 0.025) continue
            while (hi + 1 < rt.size && rt[hi + 1] - rt[lo] < 12.0 && cv(lo, hi + 1) < 0.02) hi++
            c = cv(lo, hi)
            val meanRpm = (lo..hi).sumOf { rv[it] } / (hi - lo + 1)
            if (meanRpm < 900) continue
            val dur = rt[hi] - rt[lo]
            val score = dur / (c + 0.003)
            if (best == null || score > best.third) best = Triple(lo, hi, score)
        }
        val (lo, hi, _) = best ?: return null
        val t0 = rt[lo]
        val t1 = rt[hi]
        val meanRpm = (lo..hi).sumOf { rv[it] } / (hi - lo + 1)

        fun avgIn(t: DoubleArray, v: DoubleArray): Pair<Double, Int>? {
            var s = 0.0
            var n = 0
            for (k in t.indices) if (t[k] in t0..t1) {
                s += v[k]; n++
            }
            return if (n == 0) null else s / n to n
        }

        val gpsAvg = avgIn(gt, gv)?.takeIf { it.second >= 3 && it.first > 4.0 }
        val obdAvg = avgIn(ot, ov)?.takeIf { it.second >= 3 && it.first > 10.0 }
        val obdMs = obdAvg?.first?.let(Units::kmhToMs)
        val (k, src, unc) = when {
            gpsAvg != null -> {
                // Estabilidad de la velocidad GPS en la ventana
                val vs = gt.indices.filter { gt[it] in t0..t1 }.map { gv[it] }
                val rel = Stats.std(vs) / gpsAvg.first / sqrt(vs.size.toDouble())
                Triple(gpsAvg.first / meanRpm, "GPS", (0.004 + rel).coerceAtMost(0.02))
            }
            obdMs != null -> Triple(obdMs / meanRpm, "velocidad OBD", 0.025)
            else -> return null
        }
        return GearCal(
            recId = r.id, gear = r.gear, kMsPerRpm = k, source = src,
            obdSpeedFactor = if (gpsAvg != null && obdMs != null) gpsAvg.first / obdMs else null,
            meanKmh = k * meanRpm * 3.6, meanRpm = meanRpm, windowS = t1 - t0, kUnc = unc,
        )
    }

    // ------------------------------------------------------------------ deceleración libre

    /** Velocidad (m/s) de una grabación: GPS si hay bastante, si no OBD corregida. */
    private fun speedSeries(r: Recording, obdFactor: Double?, from: Double = -1e9, to: Double = 1e9): Triple<DoubleArray, DoubleArray, String>? {
        val gps = r.channels[Ch.GPS_SPEED]
        if (gps != null) {
            val t = gps.times()
            val v = gps.values()
            val idx = t.indices.filter { t[it] in from..to }
            val dur = if (idx.size > 1) t[idx.last()] - t[idx.first()] else 0.0
            if (idx.size >= 8 && idx.size / max(dur, 1.0) >= 0.7) {
                return Triple(idx.map { t[it] }.toDoubleArray(), idx.map { v[it] }.toDoubleArray(), "GPS")
            }
        }
        val obd = r.channels[ObdPid.SPEED.key] ?: return null
        val t = obd.times()
        val v = obd.values()
        val f = obdFactor ?: 1.0
        val idx = t.indices.filter { t[it] in from..to }
        if (idx.size < 8) return null
        return Triple(idx.map { t[it] }.toDoubleArray(), idx.map { v[it] / 3.6 * f }.toDoubleArray(), "velocidad OBD")
    }

    fun coastRuns(r: Recording, obdFactor: Double?): List<CoastRun> {
        val (t, v, src) = speedSeries(r, obdFactor) ?: return emptyList()
        val hw = if (src == "GPS") 2.5 else 2.0
        val sm = Smoothing.localPoly(t, v, hw, 1)
        val rpm = r.channels[ObdPid.RPM.key]
        val rpmT = rpm?.times() ?: DoubleArray(0)
        val rpmV = rpm?.values() ?: DoubleArray(0)

        // Tramos seguidos con deceleración suave (sin freno) y sin motor arrastrando.
        val ok = BooleanArray(t.size) { i ->
            val d = -sm.dy[i]
            val n = Stats.nearest(rpmT, rpmV, t[i], 1.5)
            d in 0.03..1.6 && v[i] > 4.0 && (n == null || n < 1500)
        }
        val runs = mutableListOf<CoastRun>()
        var i = 0
        while (i < t.size) {
            if (!ok[i]) {
                i++; continue
            }
            var j = i
            while (j + 1 < t.size && ok[j + 1] && t[j + 1] - t[j] < 3.0) j++
            // Se recortan los bordes (al pisar el embrague o el freno la deceleración cambia).
            val a0 = t[i] + 0.8
            val a1 = t[j] - 0.8
            val idx = (i..j).filter { t[it] in a0..a1 }
            if (idx.size >= 6) {
                val vFrom = sm.y[idx.first()]
                val vTo = sm.y[idx.last()]
                val dur = t[idx.last()] - t[idx.first()]
                // Vale un tramo corto (10 km/h, unos 150-300 m): las deceleraciones se ajustan todas juntas.
                if ((vFrom - vTo) * 3.6 >= 10 && dur >= 4) {
                    val vv = idx.map { sm.y[it] }.toDoubleArray()
                    val dec = idx.map { -sm.dy[it] }.toDoubleArray()
                    val wide = (vFrom - vTo) * 3.6 >= 25
                    val fit = if (wide) Linear.leastSquares(listOf(DoubleArray(vv.size) { 1.0 }, DoubleArray(vv.size) { vv[it] * vv[it] }), dec) else null
                    val aFit = fit?.get(0) ?: dec.average()
                    val cFit = fit?.get(1) ?: Double.NaN
                    val rms = sqrt(dec.indices.sumOf { val e = dec[it] - aFit - (if (cFit.isNaN()) 0.0 else cFit * vv[it] * vv[it]); e * e } / dec.size)
                    // En punto muerto las rpm no siguen a la velocidad
                    val rpmIn = rpmT.indices.filter { rpmT[it] in t[i]..t[j] }.map { rpmV[it] }
                    val neutral = rpmIn.isEmpty() || (Stats.std(rpmIn) < 200 && Stats.mean(rpmIn) < 1400)
                    val rate = (idx.size - 1) / max(dur, 0.1)
                    val sigma = if (src == "GPS") 0.035 else 0.05
                    val corr = max(1.0, 2 * hw * rate)
                    runs += CoastRun(
                        recId = r.id, tStart = t[idx.first()], tEnd = t[idx.last()],
                        bearing = bearingIn(r, t[idx.first()], t[idx.last()]),
                        vFromKmh = vFrom * 3.6, vToKmh = vTo * 3.6, a = aFit, c = cFit, rms = rms,
                        points = idx.size, speedSource = src, neutralOk = neutral,
                        vs = vv, decs = dec, weight = 1 / (sigma * sigma * corr),
                    )
                }
            }
            i = j + 1
        }
        return runs
    }

    private fun bearingIn(r: Recording, t0: Double, t1: Double): Double? {
        val b = r.channels[Ch.GPS_BEARING] ?: return null
        val sp = r.channels[Ch.GPS_SPEED]
        val bt = b.times()
        val bv = b.values()
        val sel = bt.indices.filter { bt[it] in (t0 - 1)..(t1 + 1) }.filter { k ->
            // el rumbo solo vale con el coche en movimiento
            sp == null || (Stats.nearest(sp.times(), sp.values(), bt[k], 1.5) ?: 0.0) > 3.0
        }.map { bv[it] }
        return Stats.meanBearing(sel.toDoubleArray())
    }

    /**
     * Resistencia al avance a partir de todas las deceleraciones juntas. Se parte de valores
     * típicos (Cx·S y rodadura) con su margen, y los datos los corrigen tanto como permitan:
     * con una deceleración larga en los dos sentidos mandan los datos; con tramos cortos se
     * mide bien la resistencia total a esas velocidades y el reparto aire/rodadura sale de lo típico.
     * Si hay tramos en los dos sentidos, se ajusta además la diferencia entre sentidos (pendiente y viento).
     */
    fun roadLoad(runs: List<CoastRun>, veh: VehicleConfig, rho: Double, warnings: MutableList<String>): RoadLoad {
        val mEff = veh.totalMassKg + veh.wheelInertiaMassKg
        val a0 = veh.crrUsed * veh.totalMassKg * Units.G / mEff
        val c0 = 0.5 * rho * veh.cdAUsed / mEff
        val sa = 0.35 * a0
        val sc = 0.30 * c0
        val default = RoadLoad(
            measured = false, paired = false,
            f0 = a0 * mEff, f2 = c0 * mEff,
            cdA = veh.cdAUsed, crr = veh.crrUsed,
            note = "valores típicos (Cx·S ${"%.2f".format(veh.cdAUsed)} m², rodadura ${"%.4f".format(veh.crrUsed)})",
            mEff = mEff, varA = sa * sa, varC = sc * sc, covAC = 0.0,
        )
        val good = runs.filter { it.neutralOk && it.vs.isNotEmpty() && it.decs.average() > 0 }
        if (runs.isNotEmpty() && good.isEmpty()) {
            warnings += "Las deceleraciones grabadas no parecen en punto muerto o dan valores imposibles: se usan valores típicos de resistencia."
        }
        if (good.isEmpty()) return default

        val ref = good.firstOrNull { it.bearing != null }?.bearing
        fun dir(r: CoastRun): Double = when {
            ref == null || r.bearing == null -> 0.0
            Stats.angleDiff(r.bearing, ref) < 90 -> 1.0
            else -> -1.0
        }
        val paired = good.any { dir(it) > 0 } && good.any { dir(it) < 0 }
        val m = if (paired) 3 else 2
        val nm = Array(m) { DoubleArray(m) }
        val rhs = DoubleArray(m)
        for (r in good) {
            val d = dir(r)
            for (k in r.vs.indices) {
                val phi = doubleArrayOf(1.0, r.vs[k] * r.vs[k], d)
                for (x in 0 until m) {
                    rhs[x] += r.weight * phi[x] * r.decs[k]
                    for (y in 0 until m) nm[x][y] += r.weight * phi[x] * phi[y]
                }
            }
        }
        nm[0][0] += 1 / (sa * sa); rhs[0] += a0 / (sa * sa)
        nm[1][1] += 1 / (sc * sc); rhs[1] += c0 / (sc * sc)
        if (paired) nm[2][2] += 1 / (0.1 * 0.1) // diferencia entre sentidos: hasta ~1 % de pendiente
        val sol = Linear.solve(nm, rhs) ?: return default
        val cov = Linear.inverse(nm) ?: return default
        val a = sol[0]
        val c = sol[1]
        val cdA = 2 * c * mEff / rho
        val crr = a * mEff / (veh.totalMassKg * Units.G)
        if (cdA !in 0.3..1.5 || crr !in 0.004..0.03) {
            warnings += "La deceleración da valores raros (Cx·S ${"%.2f".format(cdA)} m², rodadura ${"%.4f".format(crr)}): " +
                "probablemente pendiente, viento o freno. Se usan valores típicos."
            return default
        }
        // En un solo sentido, una pendiente del 0,5 % no se puede separar de la rodadura.
        var varA = cov[0][0]
        if (!paired) {
            val slope = 0.005 * Units.G
            varA += slope * slope
            warnings += "La deceleración se hizo en un solo sentido: la pendiente puede afectar a la resistencia medida."
        }
        val vMin = good.minOf { it.vToKmh }
        val vMax = good.maxOf { it.vFromKmh }
        val shortRange = vMax - vMin < 30
        return RoadLoad(
            measured = true, paired = paired, f0 = a * mEff, f2 = c * mEff, cdA = cdA, crr = crr,
            note = "medida en ${good.size} deceleración(es) de ${vMax.roundToInt()} a ${vMin.roundToInt()} km/h" +
                (if (paired) " en ambos sentidos" else "") +
                (if (shortRange) " (tramo corto: el reparto aire/rodadura se apoya en valores típicos)" else ""),
            mEff = mEff, varA = varA, varC = cov[1][1], covAC = cov[0][1],
        )
    }

    // ------------------------------------------------------------------ tirones

    private fun computePull(
        index: Int,
        r: Recording,
        seg: PullSegment,
        veh: VehicleConfig,
        road: RoadLoad,
        cals: List<GearCal>,
        obdFactor: Double?,
        eta: Double,
        je: Double,
    ): PullResult? {
        val rpm = r.channels[ObdPid.RPM.key] ?: return null
        val rt = rpm.times()
        val rv = rpm.values()
        val warnings = mutableListOf<String>()

        // --- relación velocidad/rpm de este tirón
        val sp = r.channels[ObdPid.SPEED.key]
        var kObd: Double? = null
        if (sp != null) {
            val st = sp.times()
            val sv = sp.values()
            var sxy = 0.0
            var sxx = 0.0
            var n = 0
            val ratios = mutableListOf<Double>()
            for (k in st.indices) {
                if (st[k] !in seg.tStart..seg.tEnd || sv[k] < 8) continue
                val nr = Stats.interp(rt, rv, st[k], 0.8) ?: continue
                val v = sv[k] / 3.6
                sxy += v * nr; sxx += nr * nr; n++
                ratios += v / nr
            }
            if (n >= 3) {
                kObd = sxy / sxx
                // Si la relación crece a lo largo del tirón, el embrague patina o las ruedas deslizan:
                // las rpm suben más que la velocidad.
                if (ratios.size >= 6) {
                    val third = ratios.size / 3
                    val first = Stats.mean(ratios.take(third))
                    val last = Stats.mean(ratios.takeLast(third))
                    if (last / first < 0.965) warnings += "las rpm suben más rápido que la velocidad: posible patinaje de ruedas o de embrague"
                }
            }
        }
        val f = obdFactor ?: 1.0
        val matched = kObd?.let { ko -> cals.filter { c -> abs(c.kMsPerRpm / (ko * f) - 1) < 0.06 }.minByOrNull { abs(it.kMsPerRpm / (ko * f) - 1) } }
            ?: if (kObd == null) cals.firstOrNull { it.gear != null && it.gear == r.gear } ?: cals.singleOrNull() else null
        val (k, kSrc) = when {
            matched != null -> matched.kMsPerRpm to "calibración ${matched.source}" + (matched.gear?.let { " (${it}ª)" } ?: "")
            kObd != null -> kObd * f to if (obdFactor != null) "velocidad OBD corregida con GPS" else "velocidad OBD"
            else -> return null
        }

        // --- suavizado de rpm y derivada
        val idx = rt.indices.filter { rt[it] in (seg.tStart - 1.2)..(seg.tEnd + 0.6) }
        if (idx.size < 8) return null
        val t = idx.map { rt[it] }.toDoubleArray()
        val y = idx.map { rv[it] }.toDoubleArray()
        val inSeg = rt.indices.count { rt[it] in seg.tStart..seg.tEnd }
        val rate = (inSeg - 1) / max(0.1, seg.tEnd - seg.tStart)
        val hw = (5.5 / rate).coerceIn(0.3, 1.1)
        // Se evalúa en una rejilla de tiempo fina, sin pasar del principio/final efectivos.
        val t0 = seg.tEffStart
        val t1 = seg.tEffEnd
        val steps = ((t1 - t0) / 0.02).toInt().coerceAtLeast(2)
        val at = DoubleArray(steps + 1) { t0 + (t1 - t0) * it / steps }
        val sm = Smoothing.localPoly(t, y, hw, 2, at)

        val mInertia = veh.totalMassKg + veh.wheelInertiaMassKg
        val nOut = mutableListOf<Double>()
        val pw = mutableListOf<Double>()
        val pe = mutableListOf<Double>()
        val pIn = mutableListOf<Double>()
        val pRoad = mutableListOf<Double>()
        val pJe = mutableListOf<Double>()
        val wd = mutableListOf<Double>()
        val acc = mutableListOf<Double>()
        for (i in at.indices) {
            val n = sm.y[i]
            val nd = sm.dy[i]
            if (n.isNaN() || nd.isNaN()) continue
            val v = k * n
            val a = k * nd
            val w = Units.rpmToRadS(n)
            val wdot = Units.rpmToRadS(nd)
            val pInertia = mInertia * a * v
            val pR = road.force(v) * v
            val wheel = pInertia + pR
            val pj = je * w * wdot
            val engine = wheel / eta + pj
            nOut += n; pw += wheel / 1000; pe += engine / 1000
            pIn += pInertia / eta / 1000; pRoad += pR / eta / 1000; pJe += pj / 1000
            wd += wdot; acc += a
        }
        if (nOut.size < 5) return null

        // Paso a rejilla de rpm (cada 50 rpm), solo donde las rpm suben.
        val order = nOut.indices.toList()
        val grid = mutableListOf<Double>()
        val gW = mutableListOf<Double>()
        val gE = mutableListOf<Double>()
        val gI = mutableListOf<Double>()
        val gR = mutableListOf<Double>()
        val gJ = mutableListOf<Double>()
        val gWd = mutableListOf<Double>()
        val gA = mutableListOf<Double>()
        var g = ceil(nOut.first() / GRID_STEP) * GRID_STEP
        var p = 0
        val nMax = nOut.maxOrNull() ?: 0.0
        while (g <= nMax) {
            while (p + 1 < order.size && nOut[p + 1] < g) p++
            if (p + 1 >= order.size) break
            val n0 = nOut[p]
            val n1 = nOut[p + 1]
            if (n1 > n0 && g in n0..n1) {
                val fr = (g - n0) / (n1 - n0)
                fun lerp(l: List<Double>) = l[p] + (l[p + 1] - l[p]) * fr
                grid += g; gW += lerp(pw); gE += lerp(pe); gI += lerp(pIn); gR += lerp(pRoad); gJ += lerp(pJe)
                gWd += lerp(wd); gA += lerp(acc)
            }
            g += GRID_STEP
        }
        if (grid.size < 10) return null

        if (rate < 4) warnings += "muestreo de rpm bajo (%.1f lecturas/s): la curva sale muy suavizada".format(rate)
        val pedal = listOf(ObdPid.PEDAL_D.key, ObdPid.THROTTLE.key).firstNotNullOfOrNull { key ->
            r.channels[key]?.let { s ->
                val st = s.times()
                val sv = s.values()
                st.indices.filter { st[it] in seg.tEffStart..seg.tEffEnd }.map { sv[it] }.maxOrNull()
            }
        }
        val res = PullResult(
            index = index, recId = r.id, kind = r.kind, tStart = seg.tEffStart, tEnd = seg.tEffEnd, gear = r.gear ?: matched?.gear,
            kMsPerRpm = k, kSource = kSrc, bearing = bearingIn(r, seg.tStart, seg.tEnd),
            rateHz = rate, rpm = grid.toDoubleArray(), wheelKw = gW.toDoubleArray(), engineKw = gE.toDoubleArray(),
            inertiaKw = gI.toDoubleArray(), roadKw = gR.toDoubleArray(), engineInertiaKw = gJ.toDoubleArray(),
            omegaDot = gWd.toDoubleArray(), accel = gA.toDoubleArray(),
            speedKmhFrom = k * grid.first() * 3.6, speedKmhTo = k * grid.last() * 3.6, pedalMax = pedal,
            warnings = warnings,
        )
        if (r.kind == RunKind.DIAG_PULL) res.excluded = "tirón de diagnóstico (muestreo repartido entre muchos sensores)"
        if (grid.last() - grid.first() < 800) res.excluded = "tramo de rpm demasiado corto (${(grid.last() - grid.first()).roundToInt()} rpm)"
        return res
    }

    private fun assignDirections(pulls: List<PullResult>) {
        val ref = pulls.firstOrNull { it.bearing != null }?.bearing ?: return
        for (p in pulls) p.direction = if (p.bearing == null || Stats.angleDiff(p.bearing, ref) < 90) 'A' else 'B'
    }

    /** Descarta tirones muy distintos de la mediana (un tirón mal hecho no debe arrastrar la media). */
    private fun rejectOutliers(pulls: List<PullResult>) {
        val main = pulls.filter { it.valid }
        if (main.size < 3) return
        val med = Stats.median(main.map { it.peakEngineKw })
        for (p in main) {
            val dev = p.peakEngineKw / med - 1
            if (abs(dev) > 0.08) p.excluded = "se aparta un ${"%.0f".format(abs(dev) * 100)} % de la mediana del resto"
        }
        // Si se ha descartado casi todo, la "mediana" no era representativa: se recuperan.
        if (pulls.count { it.valid } < 2) main.forEach { if (it.excluded?.startsWith("se aparta") == true) it.excluded = null }
        // Dos tirones en marchas distintas con el pedal sin pisar a fondo, etc.: aviso
        for (p in pulls) if (p.pedalMax != null && p.pedalMax < 85) p.warnings += "el pedal no llegó a fondo (máx. ${p.pedalMax.roundToInt()} %)"
    }

    /**
     * Estima la inercia del motor comparando tirones en marchas distintas: a las mismas rpm el
     * motor da la misma potencia, pero en marchas cortas gasta más en acelerar su propia inercia.
     */
    fun estimateEngineInertia(pulls: List<PullResult>, eta: Double): Double? {
        if (pulls.size < 2) return null
        // Agrupa por relación de marcha
        val groups = mutableListOf<MutableList<PullResult>>()
        for (p in pulls.sortedBy { it.kMsPerRpm }) {
            val g = groups.lastOrNull()
            if (g != null && abs(p.kMsPerRpm / g.first().kMsPerRpm - 1) < 0.08) g += p else groups += mutableListOf(p)
        }
        if (groups.size < 2) return null
        val g1 = groups.first()
        val g2 = groups.last()
        if (g2.first().kMsPerRpm / g1.first().kMsPerRpm < 1.2) return null
        // Curvas medias por grupo (potencia en rueda y aceleración angular del motor)
        fun meanAt(g: List<PullResult>, rpm: Double, sel: (PullResult) -> DoubleArray): Double? {
            val vals = g.mapNotNull { p -> Stats.interp(p.rpm, sel(p), rpm) }
            return if (vals.size * 2 >= g.size) Stats.mean(vals) else null
        }
        val lo = max(g1.minOf { it.rpm.first() }, g2.minOf { it.rpm.first() })
        val hi = min(g1.maxOf { it.rpm.last() }, g2.maxOf { it.rpm.last() })
        if (hi - lo < 800) return null
        var num = 0.0
        var den = 0.0
        var rpm = lo
        while (rpm <= hi) {
            val w1 = meanAt(g1, rpm) { it.wheelKw }
            val w2 = meanAt(g2, rpm) { it.wheelKw }
            val d1 = meanAt(g1, rpm) { it.omegaDot }
            val d2 = meanAt(g2, rpm) { it.omegaDot }
            if (w1 != null && w2 != null && d1 != null && d2 != null) {
                val w = Units.rpmToRadS(rpm)
                val x = w * (d1 - d2) // W por kg·m²
                val yv = (w2 - w1) * 1000 / eta // W
                num += x * yv
                den += x * x
            }
            rpm += GRID_STEP
        }
        if (den <= 0) return null
        val je = num / den
        return je.takeIf { it in 0.05..0.9 }
    }

    /** Curva final: media por rpm, equilibrando los dos sentidos de marcha. */
    fun combine(pulls: List<PullResult>, cf: Double): List<CurvePoint> {
        if (pulls.isEmpty()) return emptyList()
        val lo = pulls.minOf { it.rpm.first() }
        val hi = pulls.maxOf { it.rpm.last() }
        val need = max(1, ceil(pulls.size / 2.0).toInt())
        val out = mutableListOf<CurvePoint>()
        var rpm = lo
        while (rpm <= hi + 1e-6) {
            val cover = pulls.filter { rpm >= it.rpm.first() && rpm <= it.rpm.last() }
            if (cover.size >= need) {
                fun value(sel: (PullResult) -> DoubleArray): Pair<Double, Boolean> {
                    val a = cover.filter { it.direction == 'A' }.mapNotNull { Stats.interp(it.rpm, sel(it), rpm) }
                    val b = cover.filter { it.direction == 'B' }.mapNotNull { Stats.interp(it.rpm, sel(it), rpm) }
                    return if (a.isNotEmpty() && b.isNotEmpty()) (Stats.mean(a) + Stats.mean(b)) / 2 to true
                    else Stats.mean(a + b) to false
                }
                val (e, bal) = value { it.engineKw }
                val (w, _) = value { it.wheelKw }
                val all = cover.mapNotNull { Stats.interp(it.rpm, it.engineKw, rpm) }
                val tq = e * 1000 / Units.rpmToRadS(rpm)
                out += CurvePoint(rpm, w, e, e * cf, tq, tq * cf, cover.size, bal, Stats.std(all))
            }
            rpm += GRID_STEP
        }
        return out
    }

    // ------------------------------------------------------------------ incertidumbre

    private fun uncertainty(
        pulls: List<PullResult>,
        curve: List<CurvePoint>,
        veh: VehicleConfig,
        road: RoadLoad,
        cals: List<GearCal>,
        amb: com.eneko.dyno.core.model.Ambient,
        balanced: Boolean,
        jeSource: String,
    ): Pair<Double, List<Pair<String, Double>>> {
        if (pulls.isEmpty() || curve.isEmpty()) return 0.0 to emptyList()
        val peakRpm = curve.maxByOrNull { it.engineKw }!!.rpm
        fun shareAt(sel: (PullResult) -> DoubleArray): Double = Stats.mean(pulls.mapNotNull { p ->
            val e = Stats.interp(p.rpm, p.engineKw, peakRpm) ?: return@mapNotNull null
            (Stats.interp(p.rpm, sel(p), peakRpm) ?: return@mapNotNull null) / e
        })
        val sInertia = shareAt { it.inertiaKw }.takeIf { !it.isNaN() } ?: 0.8
        val sRoad = shareAt { it.roadKw }.takeIf { !it.isNaN() } ?: 0.15
        val sJe = shareAt { it.engineInertiaKw }.takeIf { !it.isNaN() } ?: 0.05
        val accelAtPeak = Stats.mean(pulls.mapNotNull { Stats.interp(it.rpm, it.accel, peakRpm) })

        val items = mutableListOf<Pair<String, Double>>()
        val peaks = pulls.map { it.peakEngineKw }
        // Con tirones en los dos sentidos, la diferencia entre sentidos (pendiente, viento) se anula
        // en la media: la repetibilidad se mide dentro de cada sentido.
        val rep = if (balanced) {
            val groups = pulls.groupBy { it.direction }.values
            val resid = groups.flatMap { g -> val m = Stats.mean(g.map { it.peakEngineKw }); g.map { it.peakEngineKw - m } }
            val dof = (pulls.size - groups.size).coerceAtLeast(1)
            sqrt(resid.sumOf { it * it } / dof) / Stats.mean(peaks) / sqrt(pulls.size.toDouble()) * 100
        } else if (peaks.size >= 2) Stats.std(peaks) / Stats.mean(peaks) / sqrt(peaks.size.toDouble()) * 100 else 3.0
        items += "Repetibilidad entre tirones" to (if (pulls.size < 3) maxOf(rep, 1.5) else rep)
        items += "Masa del coche (±2,5 %)" to 2.5 * sInertia
        val kUnc = cals.minOfOrNull { it.kUnc } ?: 0.03
        items += "Relación velocidad/rpm" to 2 * kUnc * 100 * (sInertia + sRoad)
        items += "Pérdidas de la transmisión" to (if (veh.drivetrainEff != null) 2.0 else 3.0) * (1 - sJe)
        items += "Inercia del motor" to (if (jeSource.startsWith("medida")) 0.25 else 0.4) * sJe * 100
        val vPeak = Stats.mean(pulls.map { it.kMsPerRpm * peakRpm })
        // Mínimo del 6 %: viento racheado, temperatura de neumáticos… que el ajuste no ve.
        items += "Resistencia aerodinámica y rodadura" to maxOf(0.06, road.relUnc(vPeak)) * sRoad * 100
        val slopeShare = if (accelAtPeak > 0) 0.005 * Units.G / accelAtPeak * sInertia else 0.02
        items += "Pendiente de la carretera" to if (balanced) slopeShare * 100 * 0.2 else slopeShare * 100
        val rate = Stats.mean(pulls.map { it.rateHz })
        items += "Muestreo OBD (%.0f Hz)".format(rate) to when {
            rate < 5 -> 3.0
            rate < 10 -> 1.5
            else -> 0.7
        }
        items += "Corrección atmosférica" to if (amb.tempSource == Source.DEFAULT || amb.pressureSource == Source.DEFAULT) 2.0 else 0.5
        val total = sqrt(items.sumOf { it.second * it.second })
        return total to items
    }
}

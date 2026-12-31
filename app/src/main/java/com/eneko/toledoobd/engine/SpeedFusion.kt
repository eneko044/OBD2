package com.eneko.toledoobd.engine

import com.eneko.toledoobd.data.Gearbox
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sqrt

/** Cómo se ha fijado la escala de la velocidad OBD. */
enum class SpeedRef(val label: String) {
    FACTORY("sin calibrar"),
    MANUAL("ajustada con tus km"),
    GPS("calibrada con GPS"),
}

/**
 * Escala de la velocidad del OBD: v_real = k · (z + b).
 *  - k: error del coche (neumáticos, centralita). En el Toledo, ≈1,10.
 *  - b: el OBD solo da km/h enteros; si la centralita trunca en vez de redondear faltan ~0,5 km/h.
 * Con GPS se estiman los dos a la vez comparando en tramos estables.
 */
class SpeedScale(k0: Double, sd0: Double, ref0: SpeedRef) {
    private var reg = prior(k0, sd0)
    var k = k0
        private set
    var b = B0
        private set
    var sd = sd0
        private set
    var ref = ref0
        private set
    var samples = 0
        private set
    private var rejected = 0
    // Sumas suficientes para guardar/recuperar: Σw·z², Σw·z, Σw, Σw·z·g, Σw·g
    private val s = DoubleArray(5)
    private var baseK = k0
    private var baseSd = sd0

    private fun prior(k: Double, sdK: Double) = Bayes.prior(
        // incógnitas: k y c = k·b (km/h)
        doubleArrayOf(k, k * B0),
        arrayOf(doubleArrayOf(sdK * sdK, 0.0), doubleArrayOf(0.0, 0.3 * 0.3)),
    )

    fun real(z: Double) = if (z <= 0.0) 0.0 else k * (z + b)

    /** z = velocidad OBD (km/h); gps = velocidad real (km/h) con su precisión. */
    fun addGps(z: Double, gps: Double, gpsSd: Double) {
        if (z < 20 || gps < 15) return
        val sigma = sqrt(gpsSd * gpsSd + 0.35 * 0.35 + (0.01 * gps) * (0.01 * gps))
        val err = gps - real(z)
        val exp = sqrt(sigma * sigma + reg.variance(doubleArrayOf(z, 1.0)))
        if (abs(err) > 3.5 * exp || gps / z !in 0.8..1.3) {
            // Si casi todo se rechaza, lo que está mal es la escala guardada (otro coche, otras ruedas).
            if (++rejected >= 120 && gps / z in 0.8..1.3) reset(gps / z, 0.05, ref)
            return
        }
        rejected = max(0, rejected - 2)
        // Memoria limitada a ~40 min de muestras: sigue el desgaste de los neumáticos.
        if (samples >= MAX_SAMPLES) for (i in s.indices) s[i] *= 1.0 - 1.0 / MAX_SAMPLES else samples++
        val w = 1.0 / (sigma * sigma)
        s[0] += w * z * z; s[1] += w * z; s[2] += w; s[3] += w * z * gps; s[4] += w * gps
        rebuild()
    }

    private fun rebuild() {
        val p = prior(baseK, baseSd)
        // Reconstruye la regresión a partir de las sumas (dos filas equivalentes por Cholesky 2×2).
        if (s[2] > 0) {
            val l22 = sqrt(s[2])
            val l12 = s[1] / l22
            val l11 = sqrt(max(s[0] - l12 * l12, 1e-9))
            val y2 = s[4] / l22
            val y1 = (s[3] - l12 * y2) / l11
            p.add(doubleArrayOf(l11, 0.0), y1, 1.0)
            p.add(doubleArrayOf(l12, l22), y2, 1.0)
        }
        reg = p
        val m = p.mean()
        k = m[0]
        b = (m[1] / m[0]).coerceIn(-0.2, 0.8)
        // Error relativo a una velocidad típica de 70 km/h; el GPS Doppler no baja del 0,4 %.
        sd = sqrt((p.sd(doubleArrayOf(70.0, 1.0)) / (70 * k)).let { it * it } + if (samples > 0) 0.004 * 0.004 else 0.0)
        if (samples >= 60 && sd < 0.015) ref = SpeedRef.GPS
    }

    fun setManual(k0: Double, sd0: Double) = reset(k0, sd0, SpeedRef.MANUAL)

    fun reset(k0: Double, sd0: Double, r: SpeedRef) {
        baseK = k0; baseSd = sd0; ref = r
        s.fill(0.0); samples = 0; rejected = 0
        reg = prior(k0, sd0)
        k = k0; b = B0; sd = sd0
    }

    fun save(p: Props) {
        p["sp.k0"] = baseK; p["sp.sd0"] = baseSd; p["sp.n"] = samples.toDouble(); p["sp.s"] = s
        p["sp.ref"] = ref.ordinal.toDouble()
    }

    fun load(p: Props) {
        val k0 = p.num("sp.k0") ?: return
        reset(k0, p.num("sp.sd0") ?: 0.05, SpeedRef.entries.getOrElse((p.num("sp.ref") ?: 0.0).toInt()) { SpeedRef.FACTORY })
        p.arr("sp.s")?.takeIf { it.size == 5 }?.copyInto(s)
        samples = (p.num("sp.n") ?: 0.0).toInt()
        if (samples > 0) rebuild()
    }

    companion object {
        const val B0 = 0.25
        private const val MAX_SAMPLES = 2400
    }
}

/**
 * Marcha engranada y desarrollo real de cada marcha (km/h del OBD por 1000 rpm), aprendido
 * sobre la marcha. Con la marcha metida, las rpm (resolución 0,25) dan una velocidad ~50 veces
 * más fina que el km/h entero del OBD.
 */
class GearTracker(private val box: Gearbox, k0: Double) {
    private val n = box.kmhPer1000.size
    val ratios = Array(n) { fresh(it, k0) }

    private fun fresh(i: Int, k: Double) = (box.kmhPer1000[i] / k).let { Scalar(it, it * 0.04, it * 0.0015) }

    fun learned(i: Int) = ratios[i].sd / ratios[i].mean < 0.006

    /** Al cambiar la escala de velocidad, las marchas aún sin aprender parten del valor nuevo. */
    fun prime(k: Double) {
        for (i in 0 until n) if (!learned(i) && abs(ratios[i].prior * k / box.kmhPer1000[i] - 1) > 0.01) ratios[i] = fresh(i, k)
    }

    /** Marcha confirmada (1..n), o null con embrague pisado, punto muerto o cambio. */
    var gear: Int? = null
        private set
    private var cand = 0
    private var candSince = 0.0
    private var candHits = 0
    private var badHits = 0

    private val minStep = (1 until n).minOf { box.kmhPer1000[it] / box.kmhPer1000[it - 1] } - 1f

    fun unlock() {
        gear = null; cand = 0; candHits = 0; badHits = 0
    }

    /** zEq: velocidad en unidades OBD (z + b) en el instante de la lectura de rpm; zSd su error. */
    fun onRpm(rpm: Double, zEq: Double, zSd: Double, t: Double) {
        // Cerca del ralentí las rpm las sujeta la centralita, no las ruedas.
        if (zEq < 4 || rpm < 1050) return unlock()
        val ratio = zEq / (rpm / 1000)
        val best = (0 until n).minByOrNull { abs(ratio - ratios[it].mean) / ratios[it].mean }!!
        val r = ratios[best]
        val err = abs(ratio - r.mean) / r.mean
        val tol = (2.5 * sqrt((r.sd / r.mean).let { it * it } + (zSd / zEq).let { it * it }) + 0.015)
            .coerceAtMost(minOf(0.13, minStep * 0.45))
        if (err > tol) {
            cand = 0; candHits = 0
            if (++badHits >= 2) gear = null
            return
        }
        badHits = 0
        if (best + 1 == gear) return
        if (cand != best + 1) {
            cand = best + 1; candSince = t; candHits = 1
        } else candHits++
        if (candHits >= 3 && t - candSince >= 0.6) gear = cand else if (gear != null) gear = null
    }

    /** Velocidad en unidades OBD (z + b) según las rpm, con marcha confirmada y ya aprendida. */
    fun zFromRpm(rpm: Double): Double? = gear?.takeIf { learned(it - 1) }?.let { ratios[it - 1].mean * rpm / 1000 }

    fun ratioSd(): Double = gear?.let { ratios[it - 1].sd / ratios[it - 1].mean } ?: 1.0

    fun learn(rpm: Double, zEq: Double) {
        val g = gear ?: return
        if (rpm < 1000 || zEq < 12) return
        // El entero de km/h mete un error de ±0,5 repartido: con muchas lecturas se promedia.
        ratios[g - 1].add(zEq / (rpm / 1000), 0.5 / (rpm / 1000))
    }

    fun save(p: Props) {
        p["gr.${box.name}"] = DoubleArray(n * 2) { if (it < n) ratios[it].mean else ratios[it - n].info }
    }

    fun load(p: Props) {
        p.arr("gr.${box.name}")?.takeIf { it.size == n * 2 }?.let { a ->
            for (i in 0 until n) if (a[i] / ratios[i].prior in 0.8..1.25) ratios[i].restore(a[i], a[i + n])
        }
    }
}

/**
 * Filtro de Kalman de distancia, velocidad y aceleración (m, m/s, m/s²). Cada lectura entra con
 * su instante real y su precisión: velocidad OBD, rpm con marcha metida y GPS. Al llegar una
 * medida corrige también la distancia recorrida desde la anterior.
 */
class MotionFilter {
    var v = 0.0
        private set
    var a = 0.0
        private set
    var t = Double.NaN
        private set
    private var d = 0.0
    private val p = Array(3) { DoubleArray(3) }

    val vSd get() = sqrt(max(p[1][1], 0.0))

    fun reset(time: Double, speed: Double) {
        t = time; v = speed; a = 0.0; d = 0.0
        for (r in p) r.fill(0.0)
        p[1][1] = 1.0; p[2][2] = 1.0
    }

    fun predict(time: Double) {
        if (t.isNaN()) return reset(time, 0.0)
        val h = time - t
        if (h <= 0) return
        t = time
        // Entre lecturas la aceleración tiende a apagarse (evita dispararse si falta un dato).
        val f = kotlin.math.exp(-h / 4.0)
        d += v * h + a * h * h / 2
        v += a * h
        a *= f
        if (v < 0) { v = 0.0; a = 0.0 }
        val m = arrayOf(doubleArrayOf(1.0, h, h * h / 2), doubleArrayOf(0.0, 1.0, h), doubleArrayOf(0.0, 0.0, f))
        val mp = Array(3) { i -> DoubleArray(3) { j -> (0..2).sumOf { m[i][it] * p[it][j] } } }
        for (i in 0..2) for (j in 0..2) p[i][j] = (0..2).sumOf { mp[i][it] * m[j][it] }
        val q = JERK
        val h2 = h * h
        val h3 = h2 * h
        p[0][0] += q * h3 * h2 / 20; p[0][1] += q * h2 * h2 / 8; p[0][2] += q * h3 / 6
        p[1][0] += q * h2 * h2 / 8; p[1][1] += q * h3 / 3; p[1][2] += q * h2 / 2
        p[2][0] += q * h3 / 6; p[2][1] += q * h2 / 2; p[2][2] += q * h
    }

    /** Diferencia normalizada entre una medida y lo previsto (en desviaciones típicas). */
    fun surprise(z: Double, sd: Double) = (z - v) / sqrt(p[1][1] + sd * sd)

    fun update(z: Double, sd: Double) {
        val s = p[1][1] + sd * sd
        val y = z - v
        val k = DoubleArray(3) { p[it][1] / s }
        d += k[0] * y; v += k[1] * y; a += k[2] * y
        val row = p[1].copyOf()
        for (i in 0..2) for (j in 0..2) p[i][j] -= k[i] * row[j]
        if (v < 0) v = 0.0
    }

    /** La velocidad actual es dudosa: deja que la próxima medida mande. */
    fun loosen(sd: Double) { p[1][1] += sd * sd }

    /** Coche parado seguro. */
    fun hold() {
        v = 0.0; a = 0.0
        for (r in p) r.fill(0.0)
        p[1][1] = 0.02; p[2][2] = 0.3
    }

    /** Distancia nueva desde la última llamada (m). Puede corregir un poco hacia atrás. */
    fun takeDistance(): Double {
        val r = d
        d = 0.0
        p[0][0] = 0.0
        return r
    }

    private companion object {
        const val JERK = 0.8
    }
}

package com.eneko.dyno.core.physics

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** Valor y derivada de una serie suavizada en cada muestra. */
class Smoothed(val t: DoubleArray, val y: DoubleArray, val dy: DoubleArray)

object Smoothing {

    /**
     * Regresión polinómica local (cuadrática, pesos tricúbicos) en una ventana de ±[halfWindow] s.
     * Da valor y derivada en cada instante sin desfase. Es el método habitual para derivar
     * señales ruidosas y con muestreo irregular como las del OBD.
     */
    fun localPoly(t: DoubleArray, y: DoubleArray, halfWindow: Double, degree: Int = 2, at: DoubleArray = t): Smoothed {
        val n = t.size
        val ys = DoubleArray(at.size)
        val ds = DoubleArray(at.size)
        var lo = 0
        var hi = 0
        for (i in at.indices) {
            val t0 = at[i]
            // Ventana: se amplía si hay pocas muestras (mínimo degree+3 puntos).
            var h = halfWindow
            while (lo < n && t[lo] < t0 - h) lo++
            while (hi < n && t[hi] <= t0 + h) hi++
            var a = lo
            var b = hi
            while (b - a < degree + 3 && (a > 0 || b < n)) {
                h *= 1.25
                while (a > 0 && t[a - 1] >= t0 - h) a--
                while (b < n && t[b] <= t0 + h) b++
                if (h > halfWindow * 4) break
            }
            val fit = weightedPoly(t, y, a, b, t0, h, degree)
            ys[i] = fit?.get(0) ?: (Stats.interp(t, y, t0) ?: Double.NaN)
            ds[i] = fit?.get(1) ?: Double.NaN
        }
        return Smoothed(at, ys, ds)
    }

    /** Ajuste polinómico ponderado centrado en t0; devuelve coeficientes (c0 = valor, c1 = derivada). */
    private fun weightedPoly(t: DoubleArray, y: DoubleArray, from: Int, to: Int, t0: Double, h: Double, degree: Int): DoubleArray? {
        val m = degree + 1
        val ata = Array(m) { DoubleArray(m) }
        val aty = DoubleArray(m)
        var count = 0
        for (k in from until to) {
            val x = t[k] - t0
            val u = abs(x) / (h * 1.0001)
            if (u >= 1) continue
            val w = (1 - u * u * u).pow(3)
            val p = DoubleArray(m)
            p[0] = 1.0
            for (j in 1 until m) p[j] = p[j - 1] * x
            for (r in 0 until m) {
                aty[r] += w * p[r] * y[k]
                for (c in 0 until m) ata[r][c] += w * p[r] * p[c]
            }
            count++
        }
        if (count < m) return null
        return Linear.solve(ata, aty)
    }
}

object Linear {
    /** Resuelve A·x = b (Gauss con pivoteo parcial). null si es singular. */
    fun solve(a0: Array<DoubleArray>, b0: DoubleArray): DoubleArray? {
        val n = b0.size
        val a = Array(n) { a0[it].copyOf() }
        val b = b0.copyOf()
        for (col in 0 until n) {
            var piv = col
            for (r in col + 1 until n) if (abs(a[r][col]) > abs(a[piv][col])) piv = r
            if (abs(a[piv][col]) < 1e-12) return null
            val tmp = a[col]; a[col] = a[piv]; a[piv] = tmp
            val tb = b[col]; b[col] = b[piv]; b[piv] = tb
            for (r in col + 1 until n) {
                val f = a[r][col] / a[col][col]
                for (c in col until n) a[r][c] -= f * a[col][c]
                b[r] -= f * b[col]
            }
        }
        val x = DoubleArray(n)
        for (r in n - 1 downTo 0) {
            var s = b[r]
            for (c in r + 1 until n) s -= a[r][c] * x[c]
            x[r] = s / a[r][r]
        }
        return x
    }

    /** Inversa de una matriz pequeña (null si es singular). */
    fun inverse(a: Array<DoubleArray>): Array<DoubleArray>? {
        val n = a.size
        val out = Array(n) { DoubleArray(n) }
        for (col in 0 until n) {
            val e = DoubleArray(n).also { it[col] = 1.0 }
            val x = solve(a, e) ?: return null
            for (row in 0 until n) out[row][col] = x[row]
        }
        return out
    }

    /** Mínimos cuadrados: columnas [cols] (cada una de tamaño n) frente a y. */
    fun leastSquares(cols: List<DoubleArray>, y: DoubleArray, w: DoubleArray? = null): DoubleArray? {
        val m = cols.size
        val ata = Array(m) { DoubleArray(m) }
        val aty = DoubleArray(m)
        for (k in y.indices) {
            val wk = w?.get(k) ?: 1.0
            for (r in 0 until m) {
                aty[r] += wk * cols[r][k] * y[k]
                for (c in 0 until m) ata[r][c] += wk * cols[r][k] * cols[c][k]
            }
        }
        return solve(ata, aty)
    }
}

object Stats {
    fun mean(x: DoubleArray): Double = if (x.isEmpty()) Double.NaN else x.sum() / x.size
    fun mean(x: List<Double>): Double = if (x.isEmpty()) Double.NaN else x.sum() / x.size
    fun std(x: List<Double>): Double {
        if (x.size < 2) return 0.0
        val m = mean(x)
        return sqrt(x.sumOf { (it - m) * (it - m) } / (x.size - 1))
    }

    fun median(x: List<Double>): Double {
        if (x.isEmpty()) return Double.NaN
        val s = x.sorted()
        return if (s.size % 2 == 1) s[s.size / 2] else (s[s.size / 2 - 1] + s[s.size / 2]) / 2
    }

    /** Interpolación lineal de (t, v) en el instante x (null fuera de rango o con hueco > maxGap). */
    fun interp(t: DoubleArray, v: DoubleArray, x: Double, maxGap: Double = Double.MAX_VALUE): Double? {
        if (t.isEmpty() || x < t[0] || x > t[t.size - 1]) return null
        var lo = 0
        var hi = t.size - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) / 2
            if (t[mid] <= x) lo = mid else hi = mid
        }
        if (t[hi] - t[lo] > maxGap) return null
        if (t[hi] == t[lo]) return v[lo]
        val f = (x - t[lo]) / (t[hi] - t[lo])
        return v[lo] + (v[hi] - v[lo]) * f
    }

    /** Valor más cercano en el tiempo, dentro de [maxDist] s. */
    fun nearest(t: DoubleArray, v: DoubleArray, x: Double, maxDist: Double): Double? {
        if (t.isEmpty()) return null
        var best = -1
        var bd = Double.MAX_VALUE
        // búsqueda binaria + vecinos
        var lo = 0
        var hi = t.size - 1
        while (hi - lo > 1) {
            val mid = (lo + hi) / 2
            if (t[mid] <= x) lo = mid else hi = mid
        }
        for (k in max(0, lo - 1)..min(t.size - 1, hi + 1)) {
            val d = abs(t[k] - x)
            if (d < bd) {
                bd = d
                best = k
            }
        }
        return if (best >= 0 && bd <= maxDist) v[best] else null
    }

    /** Diferencia angular absoluta entre dos rumbos (0-180°). */
    fun angleDiff(a: Double, b: Double): Double {
        val d = abs(((a - b) % 360 + 540) % 360 - 180)
        return d
    }

    /** Media circular de rumbos en grados. */
    fun meanBearing(b: DoubleArray): Double? {
        if (b.isEmpty()) return null
        var sx = 0.0
        var sy = 0.0
        for (x in b) {
            sx += kotlin.math.cos(Math.toRadians(x))
            sy += kotlin.math.sin(Math.toRadians(x))
        }
        if (sx == 0.0 && sy == 0.0) return null
        return (Math.toDegrees(kotlin.math.atan2(sy, sx)) + 360) % 360
    }
}

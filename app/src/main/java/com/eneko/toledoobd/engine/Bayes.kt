package com.eneko.toledoobd.engine

import kotlin.math.sqrt

/**
 * Regresión lineal bayesiana pequeña: estima θ en y = x·θ + ruido, partiendo de unos valores
 * de fábrica con su incertidumbre. Se guarda en forma de información (Λ = Σ⁻¹, η = Λ·θ), así
 * añadir una medida es sumar, y con pocos datos el resultado se queda cerca del valor de partida.
 */
class Bayes private constructor(val n: Int, private val lambda: Array<DoubleArray>, private val eta: DoubleArray) {

    fun copy() = Bayes(n, Array(n) { lambda[it].copyOf() }, eta.copyOf())

    fun add(x: DoubleArray, y: Double, sigma: Double) {
        val w = 1.0 / (sigma * sigma)
        for (i in 0 until n) {
            eta[i] += w * x[i] * y
            for (j in 0 until n) lambda[i][j] += w * x[i] * x[j]
        }
    }

    fun mean(): DoubleArray = solve(lambda, eta)

    /** Varianza de x·θ. */
    fun variance(x: DoubleArray): Double {
        val z = solve(lambda, x)
        var s = 0.0
        for (i in 0 until n) s += x[i] * z[i]
        return s.coerceAtLeast(0.0)
    }

    fun sd(x: DoubleArray) = sqrt(variance(x))

    companion object {
        /** Partida con media [mean] y matriz de covarianzas [cov]. */
        fun prior(mean: DoubleArray, cov: Array<DoubleArray>): Bayes {
            val n = mean.size
            val inv = Array(n) { DoubleArray(n) }
            for (c in 0 until n) {
                val col = solve(cov, DoubleArray(n) { if (it == c) 1.0 else 0.0 })
                for (r in 0 until n) inv[r][c] = col[r]
            }
            val eta = DoubleArray(n) { i -> (0 until n).sumOf { inv[i][it] * mean[it] } }
            return Bayes(n, inv, eta)
        }

        /** Resuelve A·x = b (Gauss con pivote). */
        fun solve(a: Array<DoubleArray>, b: DoubleArray): DoubleArray {
            val n = b.size
            val m = Array(n) { a[it].copyOf() }
            val x = b.copyOf()
            for (c in 0 until n) {
                val p = (c until n).maxByOrNull { kotlin.math.abs(m[it][c]) }!!
                if (p != c) {
                    val t = m[c]; m[c] = m[p]; m[p] = t
                    val tx = x[c]; x[c] = x[p]; x[p] = tx
                }
                for (r in c + 1 until n) {
                    val f = m[r][c] / m[c][c]
                    for (k in c until n) m[r][k] -= f * m[c][k]
                    x[r] -= f * x[c]
                }
            }
            for (r in n - 1 downTo 0) {
                for (k in r + 1 until n) x[r] -= m[r][k] * x[k]
                x[r] /= m[r][r]
            }
            return x
        }
    }
}

/** Media ponderada con valor de partida y memoria limitada (para seguir cambios lentos). */
class Scalar(val prior: Double, val priorSd: Double, private val floorSd: Double) {
    var mean = prior
        private set
    var info = 1.0 / (priorSd * priorSd)
        private set
    val sd get() = sqrt(1.0 / info)

    fun add(obs: Double, sigma: Double) {
        val w = 1.0 / (sigma * sigma)
        mean += (obs - mean) * w / (info + w)
        info = minOf(info + w, 1.0 / (floorSd * floorSd))
    }

    fun restore(m: Double, i: Double) {
        if (m.isFinite() && i.isFinite() && i > 0) {
            mean = m
            info = minOf(i, 1.0 / (floorSd * floorSd))
        }
    }
}

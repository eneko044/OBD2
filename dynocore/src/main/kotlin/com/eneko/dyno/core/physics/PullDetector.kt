package com.eneko.dyno.core.physics

import com.eneko.dyno.core.model.Recording
import com.eneko.dyno.core.obd.ObdPid
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Un tirón dentro de una grabación. [tStart]-[tEnd] es todo el tramo en el que suben las rpm;
 * [tEffStart]-[tEffEnd] la parte que se usa para la potencia (sin el golpe inicial al pisar
 * ni el final al soltar).
 */
data class PullSegment(
    val tStart: Double,
    val tEnd: Double,
    val tEffStart: Double,
    val tEffEnd: Double,
    val rpmStart: Double,
    val rpmEnd: Double,
) {
    val span get() = rpmEnd - rpmStart
}

object PullDetector {

    /** rpm/s mínimas para considerar que el motor está acelerando. */
    private const val RISE = 50.0
    private const val MIN_SPAN = 1000.0
    private const val MIN_DURATION = 1.2

    fun segments(r: Recording, onlyBest: Boolean = true): List<PullSegment> {
        val rpm = r.channels[ObdPid.RPM.key] ?: return emptyList()
        val t = rpm.times()
        val v = rpm.values()
        if (t.size < 8) return emptyList()
        val dur = t.last() - t.first()
        val rate = (t.size - 1) / max(dur, 0.1)
        val sm = Smoothing.localPoly(t, v, (3.0 / rate).coerceIn(0.3, 0.8), 2)

        val out = mutableListOf<PullSegment>()
        var i = 0
        while (i < t.size) {
            if (sm.dy[i].isNaN() || sm.dy[i] < RISE) {
                i++; continue
            }
            var j = i
            // Se toleran bajones muy breves (ruido) dentro de la subida.
            while (j + 1 < t.size) {
                if (sm.dy[j + 1] >= RISE) {
                    j++; continue
                }
                var k = j + 1
                while (k < t.size && sm.dy[k] < RISE && t[k] - t[j] < 0.25) k++
                if (k < t.size && sm.dy[k] >= RISE && t[k] - t[j] < 0.25) j = k else break
            }
            // Fin: el máximo de rpm cerca del final de la subida (al soltar o cambiar baja).
            var end = j
            for (k in j until t.size) {
                if (t[k] - t[j] > 0.5) break
                if (v[k] > v[end]) end = k
            }
            // Principio: el mínimo de rpm justo antes de empezar a subir.
            var start = i
            for (k in i downTo 0) {
                if (t[i] - t[k] > 0.6) break
                if (v[k] < v[start]) start = k
            }
            val span = v[end] - v[start]
            val d = t[end] - t[start]
            var maxGap = 0.0
            for (k in start + 1..end) maxGap = max(maxGap, t[k] - t[k - 1])
            if (span >= MIN_SPAN && d >= MIN_DURATION && span / d >= 80 && maxGap < 1.0 && floored(r, t[start], t[end])) {
                out += effective(r, t[start], t[end], v[start], v[end])
            }
            i = end + 1
        }
        if (onlyBest && out.size > 1) {
            // Una grabación = un intento: se queda el tirón más largo.
            return listOf(out.maxByOrNull { it.span * (it.tEffEnd - it.tEffStart) }!!)
        }
        return out
    }

    /**
     * Si hay dato de pedal o mariposa, un acelerón sin pisar a fondo (al dar la vuelta, al
     * incorporarse…) no es un tirón. Sin dato de pedal se acepta.
     */
    private fun floored(r: Recording, t0: Double, t1: Double): Boolean {
        val p = listOf(ObdPid.PEDAL_D.key, ObdPid.THROTTLE.key).firstNotNullOfOrNull { k -> r.channels[k]?.takeIf { it.size > 0 } } ?: return true
        val pt = p.times()
        val pv = p.values()
        val inSeg = pt.indices.filter { pt[it] in t0..t1 }
        if (inSeg.isEmpty()) return true
        // Mariposas de diésel que siempre marcan poco: se juzga respecto al máximo de toda la grabación.
        val recMax = pv.maxOrNull() ?: return true
        if (recMax < 40) return true
        return inSeg.maxOf { pv[it] } >= minOf(70.0, recMax * 0.85)
    }

    private fun effective(r: Recording, t0: Double, t1: Double, n0: Double, n1: Double): PullSegment {
        var eff0 = t0 + 0.35
        // Hasta que el embrague no agarra del todo la relación velocidad/rpm no es la de la marcha.
        r.channels[ObdPid.SPEED.key]?.let { sp ->
            val st = sp.times()
            val sv = sp.values()
            val rt = r.channels[ObdPid.RPM.key]!!.times()
            val rv = r.channels[ObdPid.RPM.key]!!.values()
            val pts = st.indices.filter { st[it] in t0..t1 && sv[it] >= 8 }
                .mapNotNull { k -> Stats.interp(rt, rv, st[k], 0.8)?.let { n -> st[k] to sv[k] / n } }
            if (pts.size >= 6) {
                val ref = Stats.median(pts.drop(pts.size / 3).map { it.second })
                val firstGood = pts.firstOrNull { abs(it.second / ref - 1) < 0.04 }?.first
                if (firstGood != null) eff0 = max(eff0, firstGood)
            }
        }
        // Con dato de pedal: desde que está a fondo.
        listOf(ObdPid.PEDAL_D.key, ObdPid.THROTTLE.key).firstNotNullOfOrNull { r.channels[it] }?.let { p ->
            val pt = p.times()
            val pv = p.values()
            val inSeg = pt.indices.filter { pt[it] in t0..t1 }
            if (inSeg.isNotEmpty() && inSeg.maxOf { pv[it] } >= 80) {
                val first = inSeg.firstOrNull { pv[it] >= 80 }?.let { pt[it] }
                if (first != null) eff0 = max(eff0, first + 0.2)
            }
        }
        val eff1 = t1 - 0.12
        return PullSegment(t0, t1, min(eff0, eff1 - 0.5), eff1, n0, n1)
    }
}

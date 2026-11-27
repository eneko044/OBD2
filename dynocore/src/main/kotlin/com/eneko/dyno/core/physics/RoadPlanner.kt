package com.eneko.dyno.core.physics

import com.eneko.dyno.core.model.Fuel
import com.eneko.dyno.core.model.VehicleConfig
import kotlin.math.max
import kotlin.math.min

/**
 * Cuánta carretera hace falta para cada prueba, para adaptarlas a la recta que tenga el usuario.
 * Son estimaciones conservadoras (algo más de distancia de la real).
 */
object RoadPlanner {

    private const val RHO = 1.2

    /** Margen para frenar desde [kmh] con calma (frenada suave de 5 m/s² y 1 s de reacción). */
    fun brakingM(kmh: Double): Double {
        val v = kmh / 3.6
        return v * 1.0 + v * v / (2 * 5.0)
    }

    private fun roadForce(veh: VehicleConfig, v: Double) =
        veh.crrUsed * veh.totalMassKg * Units.G + 0.5 * RHO * veh.cdAUsed * v * v

    /** Metros que recorre el coche en punto muerto de [fromKmh] a [toKmh]. */
    fun coastDistanceM(veh: VehicleConfig, fromKmh: Double, toKmh: Double): Double {
        val mEff = veh.totalMassKg + veh.wheelInertiaMassKg
        var v = fromKmh / 3.6
        val end = toKmh / 3.6
        var d = 0.0
        val dt = 0.05
        while (v > end && v > 0.5) {
            d += v * dt
            v -= roadForce(veh, v) / mEff * dt
        }
        return d
    }

    /** Velocidad a la que se llega dejando caer el coche [lengthM] metros desde [fromKmh]. */
    fun coastEndKmh(veh: VehicleConfig, fromKmh: Double, lengthM: Double): Double {
        val mEff = veh.totalMassKg + veh.wheelInertiaMassKg
        var v = fromKmh / 3.6
        var d = 0.0
        val dt = 0.05
        while (d < lengthM && v > 0.5) {
            d += v * dt
            v -= roadForce(veh, v) / mEff * dt
        }
        return v * 3.6
    }

    /**
     * Metros que ocupa un tirón de [rpmFrom] a [rpmTo] con la relación [k] (m/s por rpm).
     * Potencia supuesta: la oficial (o 90 CV si no se sabe) con una curva que sube hasta el
     * 82 % del corte, y un 15 % menos por pérdidas y por prudencia.
     */
    fun pullDistanceM(veh: VehicleConfig, k: Double, rpmFrom: Double, rpmTo: Double): Double {
        val pMax = (veh.ratedPowerCv ?: 90.0) * Units.KW_PER_CV * 1000 * 0.85
        val nPeak = veh.redlineRpm * if (veh.fuel == Fuel.DIESEL) 0.82 else 0.85
        val jRef = veh.engineInertiaUsed * (Units.rpmToRadS(1.0) / k) * (Units.rpmToRadS(1.0) / k)
        val mEff = veh.totalMassKg + veh.wheelInertiaMassKg + jRef
        var v = k * rpmFrom
        val vEnd = k * rpmTo
        var d = 0.0
        val dt = 0.02
        var t = 0.0
        while (v < vEnd && t < 60) {
            val n = v / k
            val p = pMax * min(1.0, max(0.25, n / nPeak))
            val a = (p / v - roadForce(veh, v)) / mEff
            if (a <= 0.05) break
            v += a * dt
            d += v * dt
            t += dt
        }
        return d
    }

    data class PullPlan(
        val rpmFrom: Double,
        val rpmTo: Double,
        val kmhFrom: Double,
        val kmhTo: Double,
        val pullM: Double,
        val brakeM: Double,
        /** Por qué se recortó el final del tirón (null si cabe entero). */
        val limitedBy: String?,
    ) {
        val totalM get() = pullM + brakeM
    }

    /**
     * Ajusta el final del tirón para que no se pase de [maxKmh] y quepa (con la frenada) en
     * [lengthM] metros de recta.
     */
    fun planPull(veh: VehicleConfig, k: Double, rpmFrom: Double, rpmToWanted: Double, maxKmh: Double, lengthM: Double): PullPlan {
        var rpmTo = rpmToWanted
        var limited: String? = null
        val bySpeed = maxKmh / 3.6 / k
        if (bySpeed < rpmTo) {
            rpmTo = bySpeed
            limited = "la velocidad máxima"
        }
        // Recorta de 100 en 100 rpm hasta que quepa en la recta
        while (rpmTo - rpmFrom > 1000 && pullDistanceM(veh, k, rpmFrom, rpmTo) + brakingM(k * rpmTo * 3.6) > lengthM) {
            rpmTo -= 100
            limited = "la longitud de la recta"
        }
        rpmTo = (rpmTo / 100).toInt() * 100.0
        val d = pullDistanceM(veh, k, rpmFrom, rpmTo)
        return PullPlan(rpmFrom, rpmTo, k * rpmFrom * 3.6, k * rpmTo * 3.6, d, brakingM(k * rpmTo * 3.6), limited)
    }

    data class CoastPlan(val fromKmh: Double, val toKmh: Double, val distanceM: Double, val fits: Boolean)

    /** Deceleración que cabe en la recta: desde la velocidad máxima hasta donde llegue (mínimo 15 km/h de caída). */
    fun planCoast(veh: VehicleConfig, maxKmh: Double, lengthM: Double): CoastPlan {
        // Se deja sitio para acelerar antes y frenar al final.
        val usable = max(0.0, lengthM - 60)
        val from = maxKmh
        val end = coastEndKmh(veh, from, usable)
        val to = max(20.0, (kotlin.math.ceil(end / 5) * 5))
        val dist = coastDistanceM(veh, from, to)
        return CoastPlan(from, to, dist, from - to >= 15)
    }
}

package com.eneko.dyno.core.physics

import com.eneko.dyno.core.model.Ambient
import com.eneko.dyno.core.model.Fuel
import kotlin.math.exp
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Factores de corrección atmosférica: llevan la potencia medida a condiciones de referencia,
 * para poder compararla con la de fábrica y con otros días.
 */
object Corrections {

    /** Presión de vapor de saturación del agua (hPa), fórmula de Magnus. */
    fun saturationVaporHpa(tC: Double) = 6.1094 * exp(17.625 * tC / (tC + 243.04))

    fun vaporHpa(a: Ambient) = saturationVaporHpa(a.tempC) * (a.humidityPct / 100.0).coerceIn(0.0, 1.0)

    /** Densidad del aire húmedo (kg/m³). */
    fun airDensity(a: Ambient): Double {
        val tK = a.tempC + 273.15
        val pv = vaporHpa(a) * 100
        val pd = a.pressureHpa * 100 - pv
        return pd / (287.058 * tK) + pv / (461.495 * tK)
    }

    /** DIN 70020 (referencia 1013 hPa y 20 °C). Es la que suelen dar los bancos en Europa ("CV DIN"). */
    fun din70020(a: Ambient): Double = (1013.0 / a.pressureHpa) * sqrt((a.tempC + 273.15) / 293.15)

    /** SAE J1349 (2004, motores de gasolina): 990 hPa de aire seco y 25 °C, rendimiento mecánico 85 %. */
    fun saeJ1349(a: Ambient): Double {
        val pd = a.pressureHpa - vaporHpa(a)
        return 1.180 * ((990.0 / pd) * sqrt((a.tempC + 273.15) / 298.15)) - 0.18
    }

    /**
     * ISO 1585 / CEE 80/1269 para diésel turbo: fa = (99/pd)^0,7 · (T/298)^1,5 y factor de motor
     * fm ≈ 1,1 (valor típico a plena carga de un turbodiésel de turismo).
     */
    fun iso1585Diesel(a: Ambient, fm: Double = 1.1): Double {
        val pdKpa = (a.pressureHpa - vaporHpa(a)) / 10
        val fa = (99.0 / pdKpa).pow(0.7) * ((a.tempC + 273.15) / 298.0).pow(1.5)
        return fa.pow(fm)
    }

    /** ISO 1585 / CEE 80/1269 para gasolina: (99/pd)^1,2 · (T/298)^0,6. */
    fun iso1585Petrol(a: Ambient): Double {
        val pdKpa = (a.pressureHpa - vaporHpa(a)) / 10
        return (99.0 / pdKpa).pow(1.2) * ((a.tempC + 273.15) / 298.0).pow(0.6)
    }

    /** Norma secundaria según el combustible (SAE para gasolina, ISO 1585 para diésel). */
    fun secondary(a: Ambient, fuel: Fuel): Pair<String, Double> =
        if (fuel == Fuel.DIESEL) "ISO 1585" to iso1585Diesel(a) else "SAE J1349" to saeJ1349(a)
}

object Units {
    const val KW_PER_CV = 0.73549875
    const val G = 9.80665
    fun kwToCv(kw: Double) = kw / KW_PER_CV
    fun wToCv(w: Double) = w / 1000.0 / KW_PER_CV
    fun kmhToMs(v: Double) = v / 3.6
    fun rpmToRadS(n: Double) = n * 2 * Math.PI / 60
}

package com.eneko.dyno.core.model

import com.eneko.dyno.core.json.JObj
import kotlin.math.PI
import kotlin.math.pow

enum class Drive(val label: String) { FWD("Delantera"), RWD("Trasera"), AWD("Total 4x4") }

enum class Transmission(val label: String) {
    MANUAL("Manual"),
    AUTO("Automática (convertidor de par)"),
    DCT("Doble embrague (DSG…)"),
}

enum class Fuel(val label: String) { GASOLINA("Gasolina"), DIESEL("Diésel") }

/** Neumático en formato europeo, p. ej. 205/55 R16. */
data class TireSize(val widthMm: Int = 205, val aspect: Int = 55, val rimIn: Int = 16) {
    val diameterM: Double get() = (rimIn * 25.4 + 2.0 * widthMm * aspect / 100.0) / 1000.0

    /** Radio dinámico (bajo carga), ~3 % menor que el teórico. */
    val dynamicRadiusM: Double get() = diameterM / 2 * 0.97
    val circumferenceM: Double get() = diameterM * PI

    override fun toString() = "$widthMm/$aspect R$rimIn"

    companion object {
        private val re = Regex("""(\d{3})\s*/\s*(\d{2})\s*Z?R?\s*(\d{2})""", RegexOption.IGNORE_CASE)
        fun parse(s: String): TireSize? = re.find(s)?.destructured?.let { (w, a, r) ->
            TireSize(w.toInt(), a.toInt(), r.toInt()).takeIf { it.widthMm in 125..355 && it.aspect in 25..85 && it.rimIn in 12..23 }
        }
    }
}

/**
 * Datos del coche que necesita el cálculo. Lo más importante es la masa: la potencia que se
 * mide es fuerza × velocidad y la fuerza sale de masa × aceleración.
 */
data class VehicleConfig(
    val id: String = "coche",
    val name: String = "Mi coche",
    /** Masa en orden de marcha de la ficha técnica (campo G: incluye 75 kg de conductor y el 90 % de combustible). */
    val massKg: Double = 1300.0,
    /** Lo que va de más: acompañantes, carga, diferencia de combustible… */
    val extraKg: Double = 0.0,
    val tire: TireSize = TireSize(),
    val drive: Drive = Drive.FWD,
    val transmission: Transmission = Transmission.MANUAL,
    val fuel: Fuel = Fuel.GASOLINA,
    val turbo: Boolean = false,
    val displacementCc: Int? = null,
    /** Potencia y par oficiales (opcional, solo para comparar). */
    val ratedPowerCv: Double? = null,
    val ratedTorqueNm: Double? = null,
    val redlineRpm: Double = 6000.0,
    // --- Avanzado (null = valor típico calculado) ---
    /** Inercia de motor, volante, embrague y primario de caja (kg·m²). */
    val engineInertia: Double? = null,
    /** Inercia de cada rueda completa con su disco (kg·m²). */
    val wheelInertiaEach: Double? = null,
    /** Rendimiento de la transmisión (caja + diferencial) con el motor a plena carga. */
    val drivetrainEff: Double? = null,
    /** Aerodinámica y rodadura si no se hace la prueba de deceleración. */
    val cdA: Double? = null,
    val crr: Double? = null,
) {
    val totalMassKg: Double get() = massKg + extraKg

    val engineInertiaUsed: Double
        get() = engineInertia ?: when {
            transmission == Transmission.AUTO -> if (fuel == Fuel.DIESEL) 0.32 else 0.24
            fuel == Fuel.DIESEL -> 0.24 // volante bimasa
            else -> 0.16
        }

    /** Rueda de 16" (≈632 mm) completa con disco ≈ 1,05 kg·m²; escala con el diámetro al cubo. */
    val wheelInertiaUsed: Double get() = wheelInertiaEach ?: (1.05 * (tire.diameterM / 0.632).pow(3))

    /**
     * Pérdidas de la transmisión sin contar los neumáticos (la rodadura ya está en la deceleración).
     * Valores típicos de caja + diferencial a plena carga.
     */
    val drivetrainEffUsed: Double
        get() = drivetrainEff ?: (
            when (drive) {
                Drive.FWD -> 0.94
                Drive.RWD -> 0.925
                Drive.AWD -> 0.89
            } - when (transmission) {
                Transmission.MANUAL -> 0.0
                Transmission.DCT -> 0.01
                Transmission.AUTO -> 0.035
            }
            )

    val cdAUsed: Double get() = cdA ?: 0.68
    val crrUsed: Double get() = crr ?: 0.0115

    /** Masa equivalente de las 4 ruedas girando (kg). */
    val wheelInertiaMassKg: Double get() = 4 * wheelInertiaUsed / (tire.dynamicRadiusM * tire.dynamicRadiusM)

    fun toJson(): Map<String, Any?> = linkedMapOf(
        "id" to id, "name" to name, "massKg" to massKg, "extraKg" to extraKg,
        "tire" to tire.toString(), "drive" to drive.name, "transmission" to transmission.name,
        "fuel" to fuel.name, "turbo" to turbo, "displacementCc" to displacementCc,
        "ratedPowerCv" to ratedPowerCv, "ratedTorqueNm" to ratedTorqueNm, "redlineRpm" to redlineRpm,
        "engineInertia" to engineInertia, "wheelInertiaEach" to wheelInertiaEach,
        "drivetrainEff" to drivetrainEff, "cdA" to cdA, "crr" to crr,
        // valores efectivos, para quien lea el informe
        "used" to linkedMapOf(
            "totalMassKg" to totalMassKg, "engineInertia" to engineInertiaUsed,
            "wheelInertiaEach" to wheelInertiaUsed, "drivetrainEff" to drivetrainEffUsed,
            "dynamicRadiusM" to tire.dynamicRadiusM, "cdA" to cdAUsed, "crr" to crrUsed,
        ),
    )

    companion object {
        fun fromJson(o: JObj) = VehicleConfig(
            id = o.str("id") ?: "coche",
            name = o.str("name") ?: "Mi coche",
            massKg = o.num("massKg") ?: 1300.0,
            extraKg = o.num("extraKg") ?: 0.0,
            tire = o.str("tire")?.let(TireSize::parse) ?: TireSize(),
            drive = o.str("drive")?.let { runCatching { Drive.valueOf(it) }.getOrNull() } ?: Drive.FWD,
            transmission = o.str("transmission")?.let { runCatching { Transmission.valueOf(it) }.getOrNull() } ?: Transmission.MANUAL,
            fuel = o.str("fuel")?.let { runCatching { Fuel.valueOf(it) }.getOrNull() } ?: Fuel.GASOLINA,
            turbo = o.bool("turbo") ?: false,
            displacementCc = o.int("displacementCc"),
            ratedPowerCv = o.num("ratedPowerCv"),
            ratedTorqueNm = o.num("ratedTorqueNm"),
            redlineRpm = o.num("redlineRpm") ?: 6000.0,
            engineInertia = o.num("engineInertia"),
            wheelInertiaEach = o.num("wheelInertiaEach"),
            drivetrainEff = o.num("drivetrainEff"),
            cdA = o.num("cdA"),
            crr = o.num("crr"),
        )
    }
}

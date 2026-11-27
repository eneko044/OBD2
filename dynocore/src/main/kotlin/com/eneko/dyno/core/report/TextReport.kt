package com.eneko.dyno.core.report

import com.eneko.dyno.core.model.Session
import com.eneko.dyno.core.physics.DynoResult
import com.eneko.dyno.core.physics.Status
import com.eneko.dyno.core.physics.Units
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Informe legible (texto) de una sesión, para leerlo o compartirlo junto al JSON con los datos brutos. */
object TextReport {

    private fun f0(x: Double) = "%.0f".format(Locale("es", "ES"), x)
    private fun f1(x: Double) = "%.1f".format(Locale("es", "ES"), x)
    private fun f2(x: Double) = "%.2f".format(Locale("es", "ES"), x)

    fun build(s: Session, r: DynoResult): String = buildString {
        val v = r.vehicle
        val date = SimpleDateFormat("dd/MM/yyyy HH:mm", Locale("es", "ES")).format(Date(s.createdAtMs))
        appendLine("INFORME DE POTENCIA — DYNO OBD")
        appendLine("$date · ${v.name}")
        appendLine("=".repeat(48))
        appendLine()
        if (r.hasPower) {
            appendLine("POTENCIA MÁXIMA (DIN 70020): ${f1(r.peakCvDin)} CV (${f1(r.peakKwDin)} kW) a ${f0(r.peakRpm)} rpm")
            appendLine("  Incertidumbre estimada: ±${f1(r.uncertaintyPct)} % (±${f0(r.peakCvDin * r.uncertaintyPct / 100)} CV) · fiabilidad ${r.confidence}")
            appendLine("PAR MÁXIMO (DIN 70020):      ${f0(r.peakTorqueDin)} Nm a ${f0(r.peakTorqueRpm)} rpm")
            appendLine("Potencia sin corregir:       ${f1(r.peakCvRaw)} CV")
            appendLine("Potencia ${r.cfSecondaryName}:${" ".repeat(maxOf(1, 19 - r.cfSecondaryName.length))}${f1(r.peakCvSecondary)} CV")
            appendLine("Potencia en rueda:           ${f1(r.peakWheelCv)} CV")
            v.ratedPowerCv?.let { appendLine("Potencia oficial:            ${f0(it)} CV") }
        } else {
            appendLine("No hay tirones válidos: no se ha podido calcular la potencia.")
        }
        appendLine()
        appendLine("CONDICIONES")
        appendLine("  Ambiente: ${f1(s.ambient.tempC)} °C (${s.ambient.tempSource.label}), ${f0(s.ambient.pressureHpa)} hPa (${s.ambient.pressureSource.label}), humedad ${f0(s.ambient.humidityPct)} %")
        appendLine("  Densidad del aire ${f2(r.airDensity)} kg/m³ · factor DIN ${"%.3f".format(r.cfDin)} · ${r.cfSecondaryName} ${"%.3f".format(r.cfSecondary)}")
        appendLine("  Coche: ${f0(v.totalMassKg)} kg en la prueba (${f0(v.massKg)} + ${f0(v.extraKg)}), neumático ${v.tire}, ${v.fuel.label.lowercase()}${if (v.turbo) " turbo" else ""}, tracción ${v.drive.label.lowercase()}, cambio ${v.transmission.label.lowercase()}")
        appendLine("  Rendimiento de transmisión ${f0(r.drivetrainEff * 100)} % · inercia de motor ${f2(r.engineInertia)} kg·m² (${r.engineInertiaSource}) · ruedas ${f2(v.wheelInertiaUsed)} kg·m² c/u")
        appendLine("  Resistencia al avance: ${r.roadLoad.note}: F = ${f0(r.roadLoad.f0)} N + ${"%.3f".format(r.roadLoad.f2)}·v² (Cx·S ${f2(r.roadLoad.cdA)} m², rodadura ${"%.4f".format(r.roadLoad.crr)})")
        appendLine("  OBD: ${s.link.protocol} · ${s.link.adapter} · ${f1(s.link.rpmRateHz)} lecturas de rpm/s al conectar" +
            (if (s.link.multiPid) " · varios PIDs por petición" else ""))
        appendLine()

        if (r.gearCals.isNotEmpty()) {
            appendLine("CALIBRACIÓN DE VELOCIDAD")
            for (c in r.gearCals) {
                appendLine("  ${c.gear?.let { "${it}ª" } ?: "Marcha"}: ${f2(c.kmhPer1000)} km/h cada 1000 rpm (${c.source}, ${f0(c.meanKmh)} km/h, ${f1(c.windowS)} s estables)" +
                    (c.obdSpeedFactor?.let { " · velocidad OBD ×${"%.3f".format(it)}" } ?: ""))
            }
            appendLine()
        }
        if (r.coastRuns.isNotEmpty()) {
            appendLine("DECELERACIONES EN PUNTO MUERTO")
            for (c in r.coastRuns) {
                appendLine("  ${f0(c.vFromKmh)}→${f0(c.vToKmh)} km/h, rumbo ${c.bearing?.let { f0(it) + "°" } ?: "?"}: ${if (c.short) "deceleración media ${"%.3f".format(c.a)} m/s² (tramo corto)" else "a=${"%.4f".format(c.a)} m/s², c=${"%.6f".format(c.c)} 1/m"} (${c.speedSource}${if (!c.neutralOk) ", NO parece punto muerto" else ""})")
            }
            appendLine()
        }

        appendLine("TIRONES")
        if (r.pulls.isEmpty()) appendLine("  (ninguno)")
        for (p in r.pulls) {
            appendLine(
                "  ${p.index}. ${p.gear?.let { "${it}ª" } ?: "?"} sentido ${p.direction}: ${f1(Units.kwToCv(p.peakEngineKw) * r.cfDin)} CV DIN a ${f0(p.peakEngineRpm)} rpm, " +
                    "${f0(p.peakTorqueNm * r.cfDin)} Nm a ${f0(p.peakTorqueRpm)} rpm · ${f0(p.rpm.first())}-${f0(p.rpm.last())} rpm, " +
                    "${f0(p.speedKmhFrom)}-${f0(p.speedKmhTo)} km/h, ${f1(p.rateHz)} lecturas/s" +
                    (p.excluded?.let { " · DESCARTADO: $it" } ?: ""),
            )
        }
        appendLine()

        if (r.uncertainty.isNotEmpty()) {
            appendLine("DE DÓNDE SALE LA INCERTIDUMBRE (% de la potencia)")
            for ((k, x) in r.uncertainty.sortedByDescending { it.second }) appendLine("  ${f1(x).padStart(5)}  $k")
            appendLine()
        }

        if (r.curve.isNotEmpty()) {
            appendLine("CURVA (DIN 70020)")
            appendLine("    rpm      CV     Nm   CV rueda")
            val step = if (r.curve.size > 60) 4 else 2 // cada 200 o 100 rpm
            r.curve.filterIndexed { i, _ -> i % step == 0 }.forEach { c ->
                appendLine("  ${f0(c.rpm).padStart(5)}  ${f1(Units.kwToCv(c.engineKwCorr)).padStart(6)}  ${f0(c.torqueNmCorr).padStart(5)}  ${f1(Units.kwToCv(c.wheelKw)).padStart(6)}")
            }
            appendLine()
        }

        appendLine("DIAGNÓSTICO")
        var group = ""
        for (d in r.diagnostics) {
            if (d.group != group) {
                group = d.group
                appendLine("  [$group]")
            }
            val mark = when (d.status) {
                Status.OK -> "OK "
                Status.INFO -> " · "
                Status.WARN -> "(!)"
                Status.BAD -> "(X)"
            }
            appendLine("   $mark ${d.title}: ${d.value}")
            if (d.detail.isNotBlank()) d.detail.lines().forEach { appendLine("       $it") }
        }
        appendLine()
        if (r.warnings.isNotEmpty()) {
            appendLine("AVISOS")
            r.warnings.forEach { appendLine("  - $it") }
            appendLine()
        }
        appendLine("Método: potencia = fuerza × velocidad, con la fuerza de acelerar la masa del coche y sus piezas que giran,")
        appendLine("más la resistencia al avance medida en punto muerto; las rpm se suavizan con regresión local.")
        appendLine("Los datos brutos completos van en el archivo .json de la sesión.")
    }
}

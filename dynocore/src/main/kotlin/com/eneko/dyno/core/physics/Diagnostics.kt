package com.eneko.dyno.core.physics

import com.eneko.dyno.core.model.Ch
import com.eneko.dyno.core.model.Fuel
import com.eneko.dyno.core.model.Recording
import com.eneko.dyno.core.model.RunKind
import com.eneko.dyno.core.model.Session
import com.eneko.dyno.core.model.VehicleConfig
import com.eneko.dyno.core.obd.ObdPid
import kotlin.math.abs
import kotlin.math.roundToInt

/** Diagnóstico del motor a partir de todo lo grabado en la sesión. */
object Diagnostics {

    private fun Recording.values(p: ObdPid, from: Double = -1e9, to: Double = 1e9): List<Pair<Double, Double>> {
        val s = channels[p.key] ?: return emptyList()
        val t = s.times()
        val v = s.values()
        return t.indices.filter { t[it] in from..to }.map { t[it] to v[it] }
    }

    private fun f0(x: Double) = "%.0f".format(x)
    private fun f1(x: Double) = "%.1f".format(x)
    private fun f2(x: Double) = "%.2f".format(x)

    fun build(
        s: Session,
        veh: VehicleConfig,
        pulls: List<PullResult>,
        cals: List<GearCal>,
        road: RoadLoad,
        coast: List<CoastRun>,
        obdFactor: Double?,
        curve: List<CurvePoint>,
        cfDin: Double,
    ): List<DiagItem> {
        val out = mutableListOf<DiagItem>()
        val recs = s.recordings
        val pullRecs = recs.filter { it.kind == RunKind.PULL || it.kind == RunKind.DIAG_PULL }
        val baroKpa = s.ambient.pressureHpa / 10

        // Tramos de plena carga (todos los tirones detectados)
        val wot: List<Pair<Recording, PullResult>> = pulls.mapNotNull { p -> recs.firstOrNull { it.id == p.recId }?.let { it to p } }

        fun wotValues(p: ObdPid): List<Triple<Double, Double, Double>> = wot.flatMap { (r, pr) ->
            val rpm = r.channels[ObdPid.RPM.key]
            r.values(p, pr.tStart, pr.tEnd).mapNotNull { (t, v) ->
                val n = rpm?.let { Stats.interp(it.times(), it.values(), t, 1.0) } ?: return@mapNotNull null
                Triple(t, n, v)
            }
        }

        // ---------------------------------------------------------------- estado previo
        val group0 = "Estado del coche"
        if (s.dtcs.isEmpty() && s.pendingDtcs.isEmpty()) {
            out += DiagItem(group0, "Códigos de avería", "ninguno", Status.OK)
        } else {
            if (s.dtcs.isNotEmpty()) out += DiagItem(group0, "Códigos de avería", s.dtcs.joinToString(), Status.BAD, s.dtcs.joinToString("\n") { "$it: ${DtcText.describe(it)}" })
            if (s.pendingDtcs.isNotEmpty()) out += DiagItem(group0, "Códigos pendientes", s.pendingDtcs.joinToString(), Status.WARN, s.pendingDtcs.joinToString("\n") { "$it: ${DtcText.describe(it)}" })
        }
        val coolantAtPulls = pullRecs.mapNotNull { r -> r.values(ObdPid.COOLANT).minByOrNull { it.first }?.second }
        if (coolantAtPulls.isNotEmpty()) {
            val m = coolantAtPulls.minOrNull()!!
            out += DiagItem(
                group0, "Temperatura de motor en los tirones", "${f0(m)}-${f0(coolantAtPulls.maxOrNull()!!)} °C",
                if (m < 75) Status.WARN else Status.OK,
                if (m < 75) "Algún tirón se hizo con el motor frío: la centralita puede limitar potencia y el aceite está espeso." else "",
            )
        }
        recs.flatMap { it.values(ObdPid.OIL_TEMP) }.maxByOrNull { it.second }?.let {
            out += DiagItem(group0, "Temperatura de aceite (máx.)", "${f0(it.second)} °C", if (it.second > 135) Status.WARN else Status.INFO)
        }
        recs.mapNotNull { it.channels[Ch.BATTERY] }.flatMap { it.values().toList() }.takeIf { it.isNotEmpty() }?.let { v ->
            val mx = v.maxOrNull()!!
            val st = when {
                mx < 13.0 -> Status.WARN
                mx > 15.0 -> Status.WARN
                else -> Status.OK
            }
            out += DiagItem(
                group0, "Tensión de batería con motor en marcha", "${f2(v.minOrNull()!!)}-${f2(mx)} V", st,
                if (mx < 13.0) "Por debajo de 13 V con el motor en marcha el alternador no carga bien." else if (mx > 15) "Tensión de carga alta: revisa el regulador del alternador." else "",
            )
        }

        // ---------------------------------------------------------------- velocidad y transmisión
        val group1 = "Transmisión y velocidad"
        obdFactor?.let { f ->
            val pct = (1 / f - 1) * 100
            out += DiagItem(
                group1, "Velocidad OBD frente a GPS", "${if (pct >= 0) "+" else ""}${f1(pct)} %",
                if (abs(pct) > 6) Status.WARN else Status.INFO,
                "La velocidad que da la centralita marca un ${f1(abs(pct))} % ${if (pct >= 0) "más" else "menos"} que la real (GPS). " +
                    "Neumáticos de otra medida o gastados cambian esta cifra.",
            )
        }
        val r = veh.tire.dynamicRadiusM
        for (c in cals) {
            val ratio = Units.rpmToRadS(1.0) * r / c.kMsPerRpm
            out += DiagItem(
                group1, "Relación de ${c.gear?.let { "${it}ª" } ?: "la marcha calibrada"}",
                "${f2(c.kmhPer1000)} km/h cada 1000 rpm", Status.INFO,
                "Desmultiplicación total ≈ ${f2(ratio)}:1 con neumático ${veh.tire} (medida con ${c.source} a ${f0(c.meanKmh)} km/h).",
            )
        }
        if (wot.any { (_, p) -> p.warnings.any { "patinaje" in it } }) {
            out += DiagItem(group1, "Patinaje", "detectado", Status.WARN, "En algún tirón las rpm subieron más que la velocidad: ruedas que patinan o embrague que resbala.")
        }

        // ---------------------------------------------------------------- resistencia al avance
        val group2 = "Resistencia al avance"
        if (road.measured) {
            out += DiagItem(group2, "Aerodinámica (Cx·S)", "${f2(road.cdA)} m²", if (road.cdA in 0.45..1.1) Status.INFO else Status.WARN, road.note)
            out += DiagItem(
                group2, "Rodadura (coef.)", "%.4f".format(road.crr),
                if (road.crr > 0.018) Status.WARN else Status.INFO,
                if (road.crr > 0.018) "Rodadura alta: presión de neumáticos baja, frenos que rozan o rodamientos." else "Incluye neumáticos, rodamientos y arrastre de la transmisión.",
            )
            val f100 = road.force(100 / 3.6)
            out += DiagItem(group2, "Potencia necesaria a 100 km/h", "${f1(Units.wToCv(f100 * 100 / 3.6))} CV en rueda", Status.INFO)
        } else {
            out += DiagItem(group2, "Resistencia al avance", "no medida", Status.INFO, "Se han usado ${road.note}. Hacer la deceleración en punto muerto mejora la precisión.")
        }

        // ---------------------------------------------------------------- admisión y turbo
        val group3 = "Admisión y sobrealimentación"
        val map = wotValues(ObdPid.MAP)
        if (map.isNotEmpty()) {
            val mx = map.maxByOrNull { it.third }!!
            val boost = (mx.third - baroKpa) / 100
            val st = when {
                veh.turbo && boost < 0.3 -> Status.BAD
                veh.turbo && boost < 0.6 -> Status.WARN
                !veh.turbo && boost > 0.08 -> Status.INFO
                else -> Status.OK
            }
            out += DiagItem(
                group3, if (veh.turbo) "Presión de turbo máxima" else "Presión en el colector a fondo",
                if (veh.turbo) "${f2(boost)} bar a ${f0(mx.second)} rpm" else "${f0(mx.third)} kPa (atmósfera ${f0(baroKpa)})",
                st,
                when {
                    veh.turbo && boost < 0.3 -> "El turbo apenas sopla: manguitos rotos, geometría variable agarrotada, válvula de descarga o sensor."
                    veh.turbo && boost < 0.6 -> "Presión de turbo baja para un motor moderno: revisa fugas de admisión y el actuador del turbo."
                    !veh.turbo && boost > 0.08 -> "Hay sobrepresión en el colector: ¿el coche es turbo? Márcalo en el perfil."
                    else -> ""
                },
            )
            // Presión que cae a altas rpm (turbo pequeño o limitado)
            if (veh.turbo) {
                val top = map.filter { it.second > mx.second + 800 }.map { (it.third - baroKpa) / 100 }
                if (top.isNotEmpty()) {
                    val endBoost = top.takeLast(maxOf(1, top.size / 3)).average()
                    out += DiagItem(group3, "Turbo en la zona alta", "${f2(endBoost)} bar al final", Status.INFO, "Es normal que la presión baje algo a altas vueltas.")
                }
            }
        }
        val iat = wot.flatMap { (r, p) -> r.values(ObdPid.IAT, p.tStart - 5, p.tEnd + 2) }
        if (iat.isNotEmpty()) {
            val mx = iat.maxOf { it.second }
            val rise = mx - s.ambient.tempC
            out += DiagItem(
                group3, "Aire de admisión (máx. en tirones)", "${f0(mx)} °C (+${f0(rise)} sobre ambiente)",
                if (veh.turbo && rise > 30 || !veh.turbo && rise > 20) Status.WARN else Status.OK,
                if (veh.turbo && rise > 30) "El intercooler no enfría lo suficiente o hay calor acumulado: deja rodar suave 1-2 min entre tirones." else "",
            )
        }
        val maf = wotValues(ObdPid.MAF)
        if (maf.isNotEmpty()) {
            val mx = maf.maxByOrNull { it.third }!!
            val detail = StringBuilder("Caudal máximo de aire medido por el caudalímetro.")
            var status = Status.INFO
            if (veh.fuel == Fuel.GASOLINA && curve.isNotEmpty()) {
                // Gasolina a plena carga: ~1,3 CV por cada g/s de aire (λ≈0,85, consumo específico ≈ 0,29 kg/kWh).
                val est = mx.third * 1.30
                val meas = curve.maxOf { it.engineKwCorr } / Units.KW_PER_CV
                detail.append(" Estimación independiente por aire: ≈${f0(est)} CV (±12 %), frente a ${f0(meas)} CV medidos.")
                if (abs(est / meas - 1) > 0.2) {
                    status = Status.WARN
                    detail.append(" La diferencia es grande: caudalímetro sucio o la masa del perfil no es correcta.")
                }
            }
            out += DiagItem(group3, "Caudal de aire máximo", "${f0(mx.third)} g/s a ${f0(mx.second)} rpm", status, detail.toString())
        }

        // ---------------------------------------------------------------- combustible y encendido
        val group4 = "Combustible y encendido"
        if (veh.fuel == Fuel.GASOLINA) {
            val timing = wotValues(ObdPid.TIMING)
            if (timing.size >= 4) {
                // Caídas bruscas de avance a plena carga = la centralita retrasa por picado.
                var drops = 0
                for (k in 1 until timing.size) if (timing[k - 1].third - timing[k].third > 4 && timing[k].first - timing[k - 1].first < 1.0) drops++
                out += DiagItem(
                    group4, "Avance de encendido a fondo", "${f1(timing.minOf { it.third })}…${f1(timing.maxOf { it.third })}°",
                    if (drops >= 2) Status.WARN else Status.OK,
                    if (drops >= 2) "Hay $drops caídas bruscas de avance: posible picado (gasolina de menos octanos, carbonilla, sensor de picado)." else "Sin caídas bruscas de avance.",
                )
            }
            val lam = wotValues(ObdPid.LAMBDA_CMD)
            if (lam.isNotEmpty()) {
                val mn = lam.minOf { it.third }
                out += DiagItem(group4, "Lambda a plena carga", "λ ${f2(mn)}", if (mn > 0.95) Status.WARN else Status.OK, if (mn > 0.95) "A fondo debería enriquecer (λ 0,80-0,90)." else "")
            }
            val ltft = recs.flatMap { it.values(ObdPid.LTFT1) }.map { it.second }
            if (ltft.isNotEmpty()) {
                val m = ltft.average()
                out += DiagItem(
                    group4, "Corrección de mezcla a largo plazo", "${if (m >= 0) "+" else ""}${f1(m)} %",
                    if (abs(m) > 10) Status.WARN else Status.OK,
                    if (m > 10) "Mezcla pobre corregida: toma de aire, caudalímetro o presión de gasolina baja." else if (m < -10) "Mezcla rica corregida: inyector que gotea, sonda o presión alta." else "",
                )
            }
        }
        val rail = wotValues(ObdPid.RAIL_PRESSURE)
        if (rail.isNotEmpty()) out += DiagItem(group4, "Presión de rail máxima", "${f0(rail.maxOf { it.third })} bar", Status.INFO)
        val fuelRate = wotValues(ObdPid.FUEL_RATE)
        if (fuelRate.isNotEmpty() && curve.isNotEmpty()) {
            val mx = fuelRate.maxOf { it.third }
            val bsfc = if (veh.fuel == Fuel.DIESEL) 0.215 else 0.29
            val dens = if (veh.fuel == Fuel.DIESEL) 0.835 else 0.745
            val est = mx * dens / bsfc / Units.KW_PER_CV
            out += DiagItem(group4, "Caudal de combustible máximo", "${f1(mx)} L/h", Status.INFO, "Estimación por combustible: ≈${f0(est)} CV (±15 %).")
        }

        // ---------------------------------------------------------------- par según la centralita
        val tqPct = wotValues(ObdPid.TORQUE_ACTUAL)
        val tqRef = recs.flatMap { it.values(ObdPid.TORQUE_REF) }.lastOrNull()?.second
        if (tqPct.isNotEmpty() && tqRef != null && tqRef > 0) {
            val mx = tqPct.maxByOrNull { it.third }!!
            val ecuNm = mx.third / 100 * tqRef
            val measured = curve.maxOfOrNull { it.torqueNmCorr }
            out += DiagItem(
                "Datos de la centralita", "Par máximo según la centralita", "${f0(ecuNm)} Nm a ${f0(mx.second)} rpm", Status.INFO,
                "Es el par que la centralita cree que da (no se mide). " + (measured?.let { "Par medido: ${f0(it)} Nm." } ?: ""),
            )
        }

        // ---------------------------------------------------------------- pedal y conducción
        val pedal = wot.mapNotNull { it.second.pedalMax }
        if (pedal.isNotEmpty()) {
            val mn = pedal.minOrNull()!!
            out += DiagItem(
                "Ejecución de los tirones", "Pedal a fondo", "mín. ${mn.roundToInt()} %",
                if (mn < 85) Status.WARN else Status.OK,
                if (mn < 85) "En algún tirón no se pisó a fondo." else "",
            )
        }
        if (pulls.isNotEmpty()) {
            val rate = pulls.map { it.rateHz }.average()
            out += DiagItem(
                "Ejecución de los tirones", "Lecturas de rpm por segundo", "${f1(rate)} Hz",
                when {
                    rate < 4 -> Status.WARN
                    else -> Status.OK
                },
                if (rate < 4) "El enlace OBD es lento (típico de línea K): haz los tirones en una marcha larga para que duren más." else "",
            )
        }

        // ---------------------------------------------------------------- comparación con la ficha
        veh.ratedPowerCv?.takeIf { curve.isNotEmpty() }?.let { rated ->
            val meas = curve.maxOf { it.engineKwCorr } / Units.KW_PER_CV
            val pct = (meas / rated - 1) * 100
            out += DiagItem(
                "Comparación", "Frente a la potencia oficial", "${if (pct >= 0) "+" else ""}${f1(pct)} % (${f0(meas)} / ${f0(rated)} CV)",
                when {
                    pct < -15 -> Status.BAD
                    pct < -8 -> Status.WARN
                    else -> Status.OK
                },
                when {
                    pct < -15 -> "Bastante por debajo de lo oficial: revisa avisos del diagnóstico, masa del perfil y condiciones de la prueba."
                    pct < -8 -> "Algo por debajo de lo oficial. Es normal perder un 3-8 % con los años; más puede indicar un problema."
                    pct > 10 -> "Por encima de lo oficial: ¿reprogramación? Revisa también la masa y la calibración."
                    else -> "Dentro de lo esperable."
                },
            )
        }
        veh.ratedTorqueNm?.takeIf { curve.isNotEmpty() }?.let { rated ->
            val meas = curve.maxOf { it.torqueNmCorr }
            val pct = (meas / rated - 1) * 100
            out += DiagItem("Comparación", "Frente al par oficial", "${if (pct >= 0) "+" else ""}${f1(pct)} % (${f0(meas)} / ${f0(rated)} Nm)", if (pct < -12) Status.WARN else Status.OK)
        }
        return out
    }
}

object DtcText {
    private val known = mapOf(
        "P0100" to "Caudalímetro (MAF): circuito", "P0101" to "Caudalímetro (MAF): rango/rendimiento",
        "P0102" to "Caudalímetro: señal baja", "P0103" to "Caudalímetro: señal alta",
        "P0105" to "Sensor presión colector (MAP)", "P0106" to "Sensor MAP: rango/rendimiento",
        "P0110" to "Sensor temperatura aire admisión", "P0115" to "Sensor temperatura refrigerante",
        "P0128" to "Termostato: el motor no llega a temperatura", "P0171" to "Mezcla pobre (banco 1)",
        "P0172" to "Mezcla rica (banco 1)", "P0234" to "Sobrepresión del turbo", "P0299" to "Presión de turbo insuficiente",
        "P0300" to "Fallos de encendido aleatorios", "P0301" to "Fallo de encendido cilindro 1", "P0302" to "Fallo de encendido cilindro 2",
        "P0303" to "Fallo de encendido cilindro 3", "P0304" to "Fallo de encendido cilindro 4", "P0325" to "Sensor de picado",
        "P0335" to "Sensor de cigüeñal", "P0340" to "Sensor de árbol de levas", "P0380" to "Calentadores",
        "P0400" to "EGR: caudal", "P0401" to "EGR: caudal insuficiente", "P0402" to "EGR: caudal excesivo",
        "P0420" to "Catalizador: eficiencia baja", "P0500" to "Sensor de velocidad", "P0562" to "Tensión baja",
        "P0087" to "Presión de rail baja", "P0088" to "Presión de rail alta", "P0093" to "Fuga de combustible",
        "P1550" to "Presión de turbo: desviación (VAG)", "P2002" to "Filtro de partículas: eficiencia",
        "P2463" to "Filtro de partículas: exceso de hollín", "P0045" to "Actuador del turbo",
    )

    fun describe(code: String): String = known[code] ?: when (code.firstOrNull()) {
        'P' -> "Motor / transmisión"
        'C' -> "Chasis"
        'B' -> "Carrocería"
        'U' -> "Red de comunicación"
        else -> ""
    }
}

package com.eneko.dyno.core.obd

import kotlinx.coroutines.delay

/** Una lectura: valores decodificados y el instante (ns) en el que se tomaron. */
class ObdReading(val tNs: Long, val latencyMs: Double, val values: Map<ObdPid, Double>)

/** Lo que se sabe del adaptador y del enlace tras conectar (va al informe). */
data class LinkInfo(
    val adapter: String = "",
    val protocol: String = "",
    val protocolNumber: String = "",
    val isCan: Boolean = false,
    val supported: Set<Int> = emptySet(),
    val fastReplies: Boolean = false,
    val multiPid: Boolean = false,
    val engineHeader: Boolean = false,
    val timeoutMs: Int = 200,
    /** Lecturas de rpm por segundo medidas al conectar (solo rpm). */
    val rpmRateHz: Double = 0.0,
    /** Lecturas por segundo pidiendo rpm + velocidad. */
    val rpmSpeedRateHz: Double = 0.0,
    val vin: String? = null,
) {
    fun supports(p: ObdPid) = p.pid in supported
}

/**
 * Sesión OBD sobre un ELM327 pensada para muestrear lo más rápido posible:
 * - cabecera física a la centralita de motor en CAN (no esperan respuesta otras centralitas),
 * - sufijo de número de respuestas ("010C1") para que el ELM no espere de más,
 * - varios PIDs por petición en CAN ("010C0D"),
 * - tiempo de espera ajustado al mínimo fiable.
 */
class ObdSession(private val io: ElmIo, private val log: (String) -> Unit = {}) {

    var info = LinkInfo()
        private set

    suspend fun initialize(onStep: (String) -> Unit = {}): LinkInfo {
        onStep("Reiniciando ELM327…")
        io.send("ATZ", 4000)
        delay(600)
        for (c in listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATAT2")) io.send(c, 1500)
        val adapter = io.send("ATI", 1500).text.lines().lastOrNull { it.isNotBlank() }?.trim().orEmpty()
        log("Adaptador: $adapter")

        val protocols = listOf(
            "0" to "Automático", "6" to "CAN 11 bit 500k", "8" to "CAN 11 bit 250k",
            "3" to "ISO 9141-2", "5" to "KWP2000 rápido", "4" to "KWP2000 5 baudios",
            "7" to "CAN 29 bit 500k", "1" to "J1850 PWM", "2" to "J1850 VPW",
        )
        val supported = mutableSetOf<Int>()
        var ok = false
        for ((code, name) in protocols) {
            onStep("Buscando protocolo: $name…")
            io.send("ATSP$code", 1500)
            val found = ObdParser.parseSupportedAll(io.send("0100", 20000).text, 0x00)
            if (found != null) {
                supported += found
                ok = true
                break
            }
        }
        if (!ok) throw EcuSilentException("La centralita no responde. ¿Contacto puesto o motor en marcha?")

        val dpn = io.send("ATDPN", 1500).text.uppercase().replace("A", "").trim()
        val pnum = dpn.firstOrNull()?.toString() ?: ""
        val isCan = dpn.firstOrNull()?.let { it in '6'..'9' || it in 'A'..'C' } ?: false
        val protocol = io.send("ATDP", 1500).text.replace("AUTO,", "").trim()

        onStep("Leyendo sensores disponibles…")
        var base = 0x00
        while (supported.contains(base + 0x20) && base < 0xA0) {
            base += 0x20
            supported += ObdParser.parseSupportedAll(io.send("01%02X".format(base), 4000).text, base) ?: break
        }
        log("PIDs soportados: " + supported.sorted().joinToString { "%02X".format(it) })
        info = LinkInfo(adapter = adapter, protocol = protocol, protocolNumber = pnum, isCan = isCan, supported = supported)

        // CAN 11 bit: preguntar solo al motor (7E0) evita esperar a caja, ABS…
        if (isCan && (pnum == "6" || pnum == "8")) {
            onStep("Hablando solo con la centralita de motor…")
            io.send("ATSH7E0", 1500)
            if (ObdParser.parsePid(io.send("010C", 2000).text, 0x0C) != null) {
                info = info.copy(engineHeader = true)
                log("Cabecera física 7E0: OK")
            } else {
                io.send("ATSH7DF", 1500)
                log("Cabecera física 7E0: no responde, se usa la funcional 7DF")
            }
        }

        onStep("Optimizando velocidad de lectura…")
        val tNormal = timeRead("010C")
        val tQuick = timeRead("010C1")
        val fast = tQuick != null && (tNormal == null || tQuick < tNormal * 0.75)
        info = info.copy(fastReplies = fast)
        log("Lectura normal: ${tNormal ?: "-"} ms · con sufijo: ${tQuick ?: "-"} ms · modo rápido: ${if (fast) "sí" else "no"}")

        // ¿Acepta la centralita varios PIDs en una sola petición?
        if (info.supports(ObdPid.SPEED)) {
            val r = io.send(cmd(listOf(ObdPid.RPM, ObdPid.SPEED)), 2000).text
            val m = ObdParser.parseMulti(r, listOf(ObdPid.RPM, ObdPid.SPEED))
            info = info.copy(multiPid = m.size == 2)
            log("Varios PIDs por petición: ${if (info.multiPid) "sí" else "no"}")
        }

        tuneTimeout(onStep)

        onStep("Midiendo velocidad de muestreo…")
        info = info.copy(
            rpmRateHz = measureRate(listOf(ObdPid.RPM)),
            rpmSpeedRateHz = if (info.supports(ObdPid.SPEED)) measureRate(listOf(ObdPid.RPM, ObdPid.SPEED)) else 0.0,
        )
        log("Muestreo: rpm %.1f Hz · rpm+velocidad %.1f ciclos/s".format(info.rpmRateHz, info.rpmSpeedRateHz))
        return info
    }

    private fun cmd(pids: List<ObdPid>): String {
        val body = "01" + pids.joinToString("") { "%02X".format(it.pid) }
        return if (info.fastReplies) body + "1" else body
    }

    private suspend fun timeRead(cmd: String): Long? {
        val r = io.send(cmd, 2000)
        return if (ObdParser.parsePid(r.text, 0x0C) != null) ((r.receivedNs - r.sentNs) / 1_000_000) else null
    }

    private suspend fun measureRate(pids: List<ObdPid>): Double {
        val verbose = io.verbose
        io.verbose = false
        try {
            var n = 0
            var t0 = 0L
            var t1 = 0L
            repeat(12) {
                val r = read(pids)
                if (t0 == 0L) t0 = r.tNs
                t1 = r.tNs
                if (ObdPid.RPM in r.values) n++
            }
            return if (n < 3 || t1 <= t0) 0.0 else (n - 1) / ((t1 - t0) / 1e9)
        } finally {
            io.verbose = verbose
        }
    }

    var tunedTimeout = false
        private set

    /**
     * Tras la respuesta de la ECU el ELM espera por si llegan más (≈200 ms por defecto).
     * Se elige la espera más corta con la que la ECU responde siempre, con un escalón de margen.
     */
    private suspend fun tuneTimeout(onStep: (String) -> Unit) {
        onStep("Ajustando tiempos de respuesta…")
        io.send("ATAT0", 1500)
        val candidates = listOf(0x06, 0x0A, 0x0F, 0x14, 0x1C, 0x28) // ×4 ms
        for ((i, st) in candidates.withIndex()) {
            io.send("ATST%02X".format(st), 1500)
            var ok = true
            repeat(6) { if (timeRead(cmd(listOf(ObdPid.RPM))) == null) ok = false }
            log("ATST ${st * 4} ms → ${if (ok) "OK" else "falla"}")
            if (ok) {
                val chosen = candidates.getOrElse(i + 1) { st }
                io.send("ATST%02X".format(chosen), 1500)
                tunedTimeout = true
                info = info.copy(timeoutMs = chosen * 4)
                log("Tiempo de espera fijado en ${chosen * 4} ms")
                return
            }
        }
        relaxTimeout()
    }

    suspend fun relaxTimeout() {
        io.send("ATST32", 1500)
        io.send("ATAT1", 1500)
        tunedTimeout = false
        info = info.copy(timeoutMs = 200)
        log("Temporización estándar (ATST 200 ms, ATAT1)")
    }

    /** Cuántos PIDs caben en una trama CAN simple (7 bytes: 0x41 + PID+datos de cada uno). */
    private fun fitsSingleFrame(pids: List<ObdPid>) = 1 + pids.sumOf { 1 + it.bytes } <= 7

    /**
     * Lee [pids] en una petición si la centralita lo admite, o una a una. El instante de cada
     * valor es el punto medio de su petición.
     */
    suspend fun read(pids: List<ObdPid>, timeoutMs: Long = 1500): ObdReading {
        if (pids.size > 1 && info.multiPid && fitsSingleFrame(pids)) {
            val r = io.send(cmd(pids), timeoutMs)
            val vals = ObdParser.parseMulti(r.text, pids).mapValues { (p, b) -> p.decode(b) }
            return ObdReading(r.midNs, r.latencyMs, vals)
        }
        if (pids.size == 1) {
            val p = pids[0]
            val r = io.send(cmd(pids), timeoutMs)
            val b = ObdParser.parsePid(r.text, p.pid)
            val vals = if (b != null && b.size >= p.bytes) mapOf(p to p.decode(b)) else emptyMap()
            return ObdReading(r.midNs, r.latencyMs, vals)
        }
        // Varias peticiones seguidas: se devuelve el instante de la primera (las separa poco).
        val vals = LinkedHashMap<ObdPid, Double>()
        var t = 0L
        var lat = 0.0
        for (p in pids) {
            val one = read(listOf(p), timeoutMs)
            if (t == 0L) t = one.tNs
            lat += one.latencyMs
            vals += one.values
        }
        return ObdReading(t, lat, vals)
    }

    suspend fun voltage(): Double? = ObdParser.parseVoltage(io.send("ATRV", 1500).text)

    suspend fun readDtcs(pending: Boolean = false): List<String> {
        val r = io.send(if (pending) "07" else "03", 6000).text
        val mode = if (pending) "47" else "43"
        if (ObdParser.isError(r) && !r.contains(mode)) return emptyList()
        return ObdParser.parseDtcs(r, info.isCan, mode)
    }

    suspend fun readVin(): String? {
        val r = io.send("0902", 5000).text
        val hex = ObdParser.lines(r).joinToString("") { l ->
            when {
                l.length >= 2 && l[1] == ':' -> l.substring(2)
                else -> l
            }
        }
        val idx = hex.indexOf("4902")
        if (idx < 0) return null
        val chars = hex.substring(idx + 6).chunked(2).mapNotNull { it.toIntOrNull(16) }
            .filter { it in 0x30..0x5A }.map { it.toChar() }.joinToString("")
        return chars.takeLast(17).takeIf { it.length == 17 }?.also { info = info.copy(vin = it) }
    }
}

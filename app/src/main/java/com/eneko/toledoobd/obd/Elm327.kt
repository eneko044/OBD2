package com.eneko.toledoobd.obd

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Canal de texto con el adaptador ELM327: envía un comando y lee hasta el prompt '>'. */
class ElmIo(
    private val input: InputStream,
    private val output: OutputStream,
    private val log: (String) -> Unit,
) {
    suspend fun send(cmd: String, timeoutMs: Long = 3000): String = withContext(Dispatchers.IO) {
        while (input.available() > 0) input.read()
        log("> $cmd")
        output.write("$cmd\r".toByteArray(Charsets.US_ASCII))
        output.flush()

        val sb = StringBuilder()
        val deadline = System.currentTimeMillis() + timeoutMs
        var done = false
        while (!done) {
            val n = input.available()
            if (n > 0) {
                val buf = ByteArray(n)
                val read = input.read(buf)
                if (read < 0) throw IOException("Conexión cerrada")
                for (i in 0 until read) {
                    val ch = (buf[i].toInt() and 0xFF).toChar()
                    if (ch == '>') {
                        done = true
                        break
                    }
                    sb.append(ch)
                }
            } else {
                if (System.currentTimeMillis() > deadline) {
                    log("! sin respuesta a $cmd")
                    break
                }
                delay(4)
            }
        }
        val resp = sb.toString().replace("\u0000", "").trim()
        log("< " + resp.replace('\r', ' ').replace('\n', ' '))
        resp
    }
}

/** El adaptador responde, pero la centralita del coche no (contacto quitado, protocolo…). */
class EcuSilentException(msg: String) : IOException(msg)

/** Sesión OBD sobre un ELM327: inicialización, PIDs soportados y lecturas. */
class ObdSession(private val io: ElmIo, private val log: (String) -> Unit) {

    var protocol: String = ""
        private set
    var isCan = false
        private set
    val supported = mutableSetOf<Int>()

    /**
     * Si el adaptador acepta el sufijo "1" (número de respuestas esperadas) contesta nada más
     * llegar la respuesta de la ECU, sin esperar su tiempo de espera. En línea K ahorra ~100-200 ms
     * por lectura.
     */
    var fastReplies = false
        private set

    suspend fun initialize(onStep: (String) -> Unit) {
        onStep("Reiniciando ELM327…")
        io.send("ATZ", 4000)
        delay(600)
        for (c in listOf("ATE0", "ATL0", "ATS0", "ATH0", "ATAT2")) io.send(c, 1500)
        val version = io.send("ATI", 1500)
        log("Adaptador: $version")

        // Automático primero; si falla, protocolos típicos de VAG 2000-2004 (K-Line).
        val protocols = listOf("0" to "Automático", "3" to "ISO 9141-2", "5" to "KWP2000 rápido", "4" to "KWP2000 5 baudios")
        var ok = false
        for ((code, name) in protocols) {
            onStep("Buscando protocolo: $name…")
            io.send("ATSP$code", 1500)
            val r = io.send("0100", 20000)
            val found = ObdParser.parseSupportedAll(r, 0x00)
            if (found != null) {
                supported += found
                ok = true
                break
            }
        }
        if (!ok) throw EcuSilentException("La centralita no responde. ¿Contacto puesto?")

        val dpn = io.send("ATDPN", 1500).uppercase().replace("A", "").trim()
        isCan = dpn.firstOrNull()?.let { it in '6'..'9' || it in 'A'..'C' } ?: false
        protocol = io.send("ATDP", 1500).replace("AUTO,", "").trim()

        onStep("Leyendo sensores disponibles…")
        var base = 0x00
        while (supported.contains(base + 0x20) && base < 0xA0) {
            base += 0x20
            supported += ObdParser.parseSupportedAll(io.send("01%02X".format(base), 4000), base) ?: break
        }
        log("PIDs soportados: " + supported.sorted().joinToString { "%02X".format(it) })

        if (isCan) prepareCan(dpn)

        onStep("Optimizando velocidad de lectura…")
        val tNormal = timeRead("010C")
        val tQuick = timeRead("010C1")
        // Solo vale la pena si el adaptador lo entiende y de verdad contesta antes.
        fastReplies = tQuick != null && (tNormal == null || tQuick < tNormal * 0.75)
        log("Lectura normal: ${tNormal ?: "-"} ms · con sufijo: ${tQuick ?: "-"} ms · modo rápido: ${if (fastReplies) "sí" else "no"}")
        tuneTimeout(onStep)
        if (isCan) {
            val r = queryMany(listOf(Pid.RPM, Pid.SPEED, Pid.LOAD).filter { it in supported }, force = true)
            batch = if (r.size >= 2) 6 else 1
            log("Varios sensores por petición: ${if (batch > 1) "sí" else "no"}")
        }
    }

    /** Cuántos PID caben en una petición (6 en CAN si la centralita lo admite; 1 en línea K). */
    var batch = 1
        private set

    /** En CAN se habla solo con el motor (7E0): sin respuestas cruzadas de la caja de cambios. */
    private suspend fun prepareCan(dpn: String) {
        if (dpn != "6" && dpn != "8") return
        io.send("ATSH7E0", 1500)
        val own = ObdParser.parseSupportedAll(io.send("0100", 4000), 0x00)
        if (own == null || Pid.RPM !in own) {
            io.send("ATSH7DF", 1500)
            io.send("ATAR", 1500)
        }
    }

    suspend fun queryMany(pids: List<Int>, force: Boolean = false): Map<Int, IntArray> {
        if (pids.size > 1 && (batch > 1 || force)) {
            return ObdParser.parseMany(io.send("01" + pids.joinToString("") { "%02X".format(it) }, 2000), pids.toSet())
        }
        val out = mutableMapOf<Int, IntArray>()
        for (p in pids) query(p)?.let { out[p] = it }
        return out
    }

    /** Milisegundos que tarda una lectura de rpm, o null si no hay respuesta válida. */
    private suspend fun timeRead(cmd: String): Long? {
        val t = System.currentTimeMillis()
        val ok = ObdParser.parsePid(io.send(cmd, 2000), 0x0C) != null
        return if (ok) System.currentTimeMillis() - t else null
    }

    private val rpmCmd get() = if (fastReplies) "010C1" else "010C"

    /** true cuando se ha fijado un tiempo de espera recortado a mano. */
    var tunedTimeout = false
        private set

    /**
     * El ELM327, tras la respuesta de la ECU, espera un tiempo de seguridad (≈200 ms por defecto)
     * por si llegan más respuestas. Se prueba con esperas cada vez mayores y se elige la más
     * corta con la que la ECU responde siempre, con un margen de seguridad.
     */
    private suspend fun tuneTimeout(onStep: (String) -> Unit) {
        onStep("Ajustando tiempos de la línea K…")
        io.send("ATAT0", 1500)
        val candidates = listOf(0x0A, 0x0F, 0x14, 0x1C, 0x28) // ×4 ms: 40, 60, 80, 112, 160 ms
        for ((i, st) in candidates.withIndex()) {
            io.send("ATST%02X".format(st), 1500)
            var worst = 0L
            var ok = true
            repeat(5) {
                val t = timeRead(rpmCmd)
                if (t == null) ok = false else worst = maxOf(worst, t)
            }
            log("ATST ${st * 4} ms → ${if (ok) "OK, peor lectura $worst ms" else "falla"}")
            if (ok) {
                // Un escalón de margen para no perder respuestas en marcha.
                val chosen = candidates.getOrElse(i + 1) { st }
                io.send("ATST%02X".format(chosen), 1500)
                tunedTimeout = true
                log("Tiempo de espera fijado en ${chosen * 4} ms")
                return
            }
        }
        relaxTimeout()
    }

    /** Vuelve a la temporización estándar del ELM327 (si la ECU empieza a no contestar). */
    suspend fun relaxTimeout() {
        io.send("ATST32", 1500)
        io.send("ATAT1", 1500)
        tunedTimeout = false
        log("Temporización estándar (ATST 200 ms, ATAT1)")
    }

    suspend fun query(pid: Int, timeoutMs: Long = 2000): IntArray? {
        val cmd = if (fastReplies) "01%02X1".format(pid) else "01%02X".format(pid)
        return ObdParser.parsePid(io.send(cmd, timeoutMs), pid)
    }

    suspend fun voltage(): Float? = ObdParser.parseVoltage(io.send("ATRV", 1500))

    suspend fun readDtcs(): List<String> {
        val r = io.send("03", 6000)
        if (ObdParser.isError(r) && !r.contains("43")) return emptyList()
        return ObdParser.parseDtcs(r, isCan)
    }

    suspend fun clearDtcs(): Boolean {
        val r = io.send("04", 6000)
        return r.replace(" ", "").contains("44")
    }
}

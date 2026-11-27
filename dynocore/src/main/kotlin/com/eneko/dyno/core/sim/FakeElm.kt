package com.eneko.dyno.core.sim

import java.io.InputStream
import java.io.OutputStream
import kotlin.random.Random

/**
 * ELM327 simulado conectado a un [CarSimulator]. Responde a los comandos AT y a las peticiones
 * del modo 01 con latencias realistas de CAN o de línea K.
 *
 * Con [virtualTime] el tiempo no es real: cada petición adelanta el reloj lo que tardaría
 * (para los tests). Sin él, la petición espera de verdad (modo demostración).
 */
class FakeElm(
    val sim: CarSimulator,
    val can: Boolean = true,
    private val virtualTime: Boolean = true,
    private val realClockNs: () -> Long = System::nanoTime,
    seed: Int = 3,
) {
    private val rnd = Random(seed)
    private val startReal = realClockNs()
    private var virtualNs = 0L
    private var timeoutMs = 200
    private var headerEngine = false
    private val pending = ArrayDeque<Byte>()
    private val cmd = StringBuilder()

    /** Reloj que deben usar ElmIo y la sesión. */
    fun clockNs(): Long = if (virtualTime) virtualNs else realClockNs()

    private fun simTime(ns: Long) = if (virtualTime) ns / 1e9 else (ns - startReal) / 1e9

    val input: InputStream = object : InputStream() {
        override fun read(): Int = synchronized(pending) { if (pending.isEmpty()) -1 else pending.removeFirst().toInt() and 0xFF }
        override fun available(): Int = synchronized(pending) { pending.size }
        override fun read(b: ByteArray, off: Int, len: Int): Int = synchronized(pending) {
            var n = 0
            while (n < len && pending.isNotEmpty()) b[off + n++] = pending.removeFirst()
            n
        }
    }

    val output: OutputStream = object : OutputStream() {
        override fun write(b: Int) {
            val c = b.toChar()
            if (c == '\r') {
                val line = cmd.toString().trim().uppercase().replace(" ", "")
                cmd.clear()
                handle(line)
            } else {
                cmd.append(c)
            }
        }
    }

    private fun reply(text: String, latencyMs: Double) {
        if (virtualTime) {
            // El dato se toma a mitad de la petición
            sim.advanceTo(simTime(virtualNs + (latencyMs * 0.5e6).toLong()))
            virtualNs += (latencyMs * 1e6).toLong()
            sim.advanceTo(simTime(virtualNs))
        } else {
            Thread.sleep((latencyMs * 0.5).toLong())
            sim.advanceTo(simTime(realClockNs()))
            Thread.sleep((latencyMs * 0.5).toLong())
        }
        synchronized(pending) { for (ch in "$text\r\r>") pending.addLast(ch.code.toByte()) }
    }

    private fun handle(c: String) {
        if (c.startsWith("AT")) {
            val r = when {
                c == "ATZ" -> "ELM327 v1.5"
                c == "ATI" -> "ELM327 v1.5"
                c == "ATRV" -> "%.1fV".format(java.util.Locale.ROOT, if (sim.rpm > 500) 14.1 else 12.5)
                c == "ATDPN" -> if (can) "A6" else "A5"
                c == "ATDP" -> if (can) "AUTO, ISO 15765-4 (CAN 11/500)" else "AUTO, ISO 14230-4 (KWP FAST)"
                c.startsWith("ATST") -> {
                    timeoutMs = (c.substring(4).toIntOrNull(16) ?: 50) * 4
                    "OK"
                }
                c.startsWith("ATSH") -> {
                    headerEngine = c == "ATSH7E0"
                    "OK"
                }
                else -> "OK"
            }
            reply(r, 3.0)
            return
        }
        // Modo 01
        if (c.startsWith("01")) {
            var body = c.substring(2)
            val suffix = body.length % 2 == 1
            if (suffix) body = body.dropLast(1)
            val pids = body.chunked(2).mapNotNull { it.toIntOrNull(16) }
            val p2 = if (can) 12.0 else 35.0 // lo que tarda la ECU en contestar
            val base = if (can) 14.0 + rnd.nextDouble(0.0, 10.0) else 100.0 + rnd.nextDouble(0.0, 35.0)
            // Sin el sufijo el ELM espera su tiempo de espera por si hay más respuestas.
            val wait = if (suffix) 0.0 else timeoutMs.toDouble().coerceAtMost(200.0)
            if (timeoutMs < p2 && !suffix) {
                reply("NO DATA", base + timeoutMs)
                return
            }
            val sb = StringBuilder()
            if (pids.isNotEmpty() && pids.all { it % 0x20 == 0 }) {
                // máscaras de PIDs soportados
                val base0 = pids[0]
                var mask = 0L
                for (p in sim.supportedPids) if (p in (base0 + 1)..(base0 + 32)) mask = mask or (1L shl (32 - (p - base0)))
                if (base0 == 0) mask = mask or 1L // existe 0120
                if (base0 > 0x20) {
                    reply("NO DATA", base + wait)
                    return
                }
                sb.append("41%02X%08X".format(base0, mask))
            } else {
                val use = if (can) pids else pids.take(1)
                sb.append("41")
                var any = false
                for (p in use) {
                    val b = sim.obdBytes(p) ?: continue
                    any = true
                    sb.append("%02X".format(p))
                    for (x in b) sb.append("%02X".format(x))
                }
                if (!any) {
                    reply("NO DATA", base + wait)
                    return
                }
            }
            reply(sb.toString(), base + wait + (pids.size - 1) * 2.0)
            return
        }
        when {
            c.startsWith("03") -> reply(if (can) "4300" else "43000000000000", 60.0)
            c.startsWith("07") -> reply(if (can) "4700" else "47000000000000", 60.0)
            else -> reply("NO DATA", 50.0)
        }
    }
}

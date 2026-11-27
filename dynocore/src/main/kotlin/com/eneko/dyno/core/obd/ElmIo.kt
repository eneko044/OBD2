package com.eneko.dyno.core.obd

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream

/** Respuesta de texto del ELM327 con el instante de envío y de recepción (ns del reloj de la sesión). */
class ElmReply(val text: String, val sentNs: Long, val receivedNs: Long) {
    /** Instante más probable de la medida en la centralita: el punto medio de la petición. */
    val midNs: Long get() = (sentNs + receivedNs) / 2
    val latencyMs: Double get() = (receivedNs - sentNs) / 1e6
}

/**
 * Canal de texto con el adaptador ELM327: envía un comando y lee hasta el prompt '>'.
 * [clockNs] es el reloj común de toda la sesión (en Android, elapsedRealtimeNanos), para que
 * OBD, GPS y acelerómetro compartan la misma base de tiempos.
 */
class ElmIo(
    private val input: InputStream,
    private val output: OutputStream,
    private val clockNs: () -> Long = System::nanoTime,
    private val log: (String) -> Unit = {},
) {
    /** Registrar cada comando (útil al conectar, demasiado ruido durante las medidas). */
    var verbose = true

    suspend fun send(cmd: String, timeoutMs: Long = 3000): ElmReply = withContext(Dispatchers.IO) {
        while (input.available() > 0) input.read()
        if (verbose) log("> $cmd")
        val sent = clockNs()
        output.write("$cmd\r".toByteArray(Charsets.US_ASCII))
        output.flush()

        val sb = StringBuilder()
        val deadline = sent + timeoutMs * 1_000_000
        var received = 0L
        var buf = ByteArray(256)
        while (received == 0L) {
            val n = input.available()
            if (n > 0) {
                if (n > buf.size) buf = ByteArray(n)
                val read = input.read(buf, 0, n)
                if (read < 0) throw IOException("Conexión cerrada")
                for (i in 0 until read) {
                    val ch = (buf[i].toInt() and 0xFF).toChar()
                    if (ch == '>') {
                        received = clockNs()
                        break
                    }
                    sb.append(ch)
                }
            } else {
                if (clockNs() > deadline) {
                    log("! sin respuesta a $cmd")
                    received = clockNs()
                    break
                }
                delay(1)
            }
        }
        val resp = sb.toString().replace("\u0000", "").trim()
        if (verbose) log("< " + resp.replace('\r', ' ').replace('\n', ' '))
        ElmReply(resp, sent, received)
    }
}

/** El adaptador responde, pero la centralita del coche no (contacto quitado, protocolo…). */
class EcuSilentException(msg: String) : IOException(msg)

package com.eneko.dyno.core.obd

/**
 * Interpretación de las respuestas de texto de un ELM327 (con ATS0/ATH0, pero se toleran espacios).
 */
object ObdParser {

    private fun isHex(c: Char) = c in '0'..'9' || c in 'A'..'F'

    fun lines(raw: String): List<String> =
        raw.split('\r', '\n')
            .map { it.replace(" ", "").uppercase().trim() }
            .filter { it.isNotEmpty() }

    fun isError(raw: String): Boolean {
        val r = raw.uppercase().replace(" ", "")
        return r.isBlank() || r.contains("NODATA") || r.contains("ERROR") ||
            r.contains("UNABLE") || r.contains("STOPPED") || r.trim() == "?"
    }

    /** Bytes de datos de la respuesta a "01 PID" (modo 41), o null. */
    fun parsePid(raw: String, pid: Int): IntArray? {
        val header = "41%02X".format(pid)
        for (line in lines(raw)) {
            val idx = line.indexOf(header)
            if (idx < 0) continue
            val bytes = hexBytes(line.substring(idx + header.length))
            if (bytes.isNotEmpty()) return bytes
        }
        return null
    }

    private fun hexBytes(s: String): IntArray = s.chunked(2)
        .takeWhile { it.length == 2 && isHex(it[0]) && isHex(it[1]) }
        .map { it.toInt(16) }
        .toIntArray()

    /**
     * Respuesta a una petición de varios PIDs a la vez ("010C0D"): en CAN la ECU contesta
     * "41 0C AA BB 0D CC" en una trama, o en varias tramas numeradas ("0:", "1:") si no cabe.
     * Si contestan varias centralitas, se juntan; para cada PID manda la primera respuesta.
     */
    fun parseMulti(raw: String, pids: List<ObdPid>): Map<ObdPid, IntArray> {
        val out = LinkedHashMap<ObdPid, IntArray>()
        val ls = lines(raw)
        // Las tramas numeradas de una respuesta larga se juntan en una sola cadena.
        val payloads = mutableListOf<String>()
        val multi = StringBuilder()
        for (l in ls) {
            if (l.length >= 2 && l[1] == ':' && isHex(l[0])) {
                if (l[0] == '0' && multi.isNotEmpty()) {
                    payloads += multi.toString()
                    multi.clear()
                }
                multi.append(l.substring(2))
            } else if (l.length <= 3 && l.all(::isHex)) {
                // longitud de una respuesta multitrama ("00A"): se ignora
                continue
            } else {
                if (multi.isNotEmpty()) {
                    payloads += multi.toString()
                    multi.clear()
                }
                payloads += l
            }
        }
        if (multi.isNotEmpty()) payloads += multi.toString()

        val want = pids.associateBy { it.pid }
        for (p in payloads) {
            val idx = p.indexOf("41")
            if (idx < 0) continue
            val bytes = hexBytes(p.substring(idx + 2))
            var i = 0
            while (i < bytes.size) {
                val pid = want[bytes[i]] ?: break
                val end = i + 1 + pid.bytes
                if (end > bytes.size) break
                if (pid !in out) out[pid] = bytes.copyOfRange(i + 1, end)
                i = end
            }
        }
        return out
    }

    /** PIDs soportados sumando las respuestas de todas las centralitas. */
    fun parseSupportedAll(raw: String, base: Int): Set<Int>? {
        val header = "41%02X".format(base)
        var found = false
        val out = mutableSetOf<Int>()
        for (line in lines(raw)) {
            if (line.indexOf(header) < 0) continue
            val bytes = parsePid(line, base) ?: continue
            if (bytes.size < 4) continue
            found = true
            out += parseSupported(bytes, base)
        }
        return if (found) out else null
    }

    fun parseSupported(bytes: IntArray, base: Int): Set<Int> {
        val out = mutableSetOf<Int>()
        for (i in 0 until minOf(4, bytes.size)) {
            for (bit in 0 until 8) {
                if (bytes[i] and (0x80 shr bit) != 0) out += base + i * 8 + bit + 1
            }
        }
        return out
    }

    fun parseVoltage(raw: String): Double? =
        Regex("""(\d{1,2}(?:\.\d{1,2})?)\s*V""", RegexOption.IGNORE_CASE)
            .find(raw)?.groupValues?.get(1)?.toDoubleOrNull()

    /** Códigos de avería de una respuesta al modo 03 (o 07 con [mode] = "47"). */
    fun parseDtcs(raw: String, isCan: Boolean, mode: String = "43"): List<String> {
        if (isCan) {
            val payload = StringBuilder()
            for (l in lines(raw)) {
                if (l.length <= 3 && l.all(::isHex)) continue
                payload.append(if (l.length > 2 && l[1] == ':') l.substring(2) else l)
            }
            val s = payload.toString()
            val out = mutableListOf<String>()
            // Puede contestar más de una centralita: cada respuesta empieza por el modo y el número de códigos.
            var idx = s.indexOf(mode)
            while (idx >= 0 && idx + 4 <= s.length) {
                val n = s.substring(idx + 2, idx + 4).toIntOrNull(16) ?: break
                val start = idx + 4
                val end = minOf(s.length, start + n * 4)
                out += decodePairs(s.substring(start, end))
                idx = s.indexOf(mode, end)
            }
            return out.distinct()
        }
        val codes = mutableListOf<String>()
        for (l in lines(raw)) {
            val idx = l.indexOf(mode)
            if (idx < 0) continue
            codes += decodePairs(l.substring(idx + 2))
        }
        return codes.distinct()
    }

    private fun decodePairs(hex: String): List<String> {
        val clean = hex.takeWhile(::isHex)
        val out = mutableListOf<String>()
        var i = 0
        while (i + 4 <= clean.length) {
            val a = clean.substring(i, i + 2).toInt(16)
            val b = clean.substring(i + 2, i + 4).toInt(16)
            i += 4
            if (a == 0 && b == 0) continue
            val type = "PCBU"[a shr 6]
            out += "%c%d%X%02X".format(type, (a shr 4) and 0x3, a and 0xF, b)
        }
        return out
    }
}

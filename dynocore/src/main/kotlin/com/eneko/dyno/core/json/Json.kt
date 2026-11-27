package com.eneko.dyno.core.json

/**
 * JSON mínimo sin dependencias: los informes de sesión se guardan y se exportan en JSON
 * para poder volver a analizarlos (en la app o fuera de ella).
 */
object Json {

    // ------------------------------------------------------------------ escritura

    fun write(value: Any?, pretty: Boolean = false): String {
        val sb = StringBuilder()
        write(sb, value, if (pretty) 0 else -1)
        return sb.toString()
    }

    private fun indent(sb: StringBuilder, level: Int) {
        if (level < 0) return
        sb.append('\n')
        repeat(level) { sb.append("  ") }
    }

    private fun write(sb: StringBuilder, v: Any?, level: Int) {
        val next = if (level < 0) -1 else level + 1
        when (v) {
            null -> sb.append("null")
            is String -> string(sb, v)
            is Boolean -> sb.append(v)
            is Int, is Long -> sb.append(v)
            is Float -> number(sb, v.toDouble())
            is Double -> number(sb, v)
            is Number -> number(sb, v.toDouble())
            is DoubleArray -> {
                // Las series de datos van en una sola línea aunque el resto vaya indentado.
                sb.append('[')
                v.forEachIndexed { i, d ->
                    if (i > 0) sb.append(',')
                    number(sb, d)
                }
                sb.append(']')
            }
            is IntArray -> sb.append(v.joinToString(",", "[", "]"))
            is Map<*, *> -> {
                sb.append('{')
                var first = true
                for ((k, value) in v) {
                    if (!first) sb.append(',')
                    first = false
                    indent(sb, next)
                    string(sb, k.toString())
                    sb.append(if (level < 0) ":" else ": ")
                    write(sb, value, next)
                }
                if (!first) indent(sb, level)
                sb.append('}')
            }
            is Iterable<*> -> {
                sb.append('[')
                var first = true
                for (item in v) {
                    if (!first) sb.append(',')
                    first = false
                    indent(sb, next)
                    write(sb, item, next)
                }
                if (!first) indent(sb, level)
                sb.append(']')
            }
            is Array<*> -> write(sb, v.toList(), level)
            else -> string(sb, v.toString())
        }
    }

    private fun number(sb: StringBuilder, d: Double) {
        if (d.isNaN() || d.isInfinite()) {
            sb.append("null")
            return
        }
        if (d == Math.rint(d) && kotlin.math.abs(d) < 1e15) {
            sb.append(d.toLong())
            return
        }
        // 6 cifras significativas bastan para todos los datos (y el archivo pesa la mitad).
        var s = "%.6g".format(java.util.Locale.ROOT, d)
        if ('e' !in s && '.' in s) s = s.trimEnd('0').trimEnd('.')
        sb.append(s)
    }

    private fun string(sb: StringBuilder, s: String) {
        sb.append('"')
        for (c in s) {
            when (c) {
                '"' -> sb.append("\\\"")
                '\\' -> sb.append("\\\\")
                '\n' -> sb.append("\\n")
                '\r' -> sb.append("\\r")
                '\t' -> sb.append("\\t")
                else -> if (c < ' ') sb.append("\\u%04x".format(c.code)) else sb.append(c)
            }
        }
        sb.append('"')
    }

    // ------------------------------------------------------------------ lectura

    fun parse(text: String): Any? {
        val p = Parser(text)
        p.ws()
        val v = p.value()
        p.ws()
        if (p.i != text.length) throw IllegalArgumentException("JSON: texto sobrante en ${p.i}")
        return v
    }

    private class Parser(val s: String) {
        var i = 0

        fun ws() {
            while (i < s.length && s[i].isWhitespace()) i++
        }

        fun value(): Any? {
            ws()
            if (i >= s.length) throw IllegalArgumentException("JSON incompleto")
            return when (val c = s[i]) {
                '{' -> obj()
                '[' -> arr()
                '"' -> str()
                't' -> lit("true", true)
                'f' -> lit("false", false)
                'n' -> lit("null", null)
                else -> if (c == '-' || c.isDigit()) num() else throw IllegalArgumentException("JSON: '$c' en $i")
            }
        }

        fun lit(word: String, v: Any?): Any? {
            if (!s.startsWith(word, i)) throw IllegalArgumentException("JSON: se esperaba $word en $i")
            i += word.length
            return v
        }

        fun num(): Double {
            val start = i
            while (i < s.length && (s[i].isDigit() || s[i] in "+-.eE")) i++
            return s.substring(start, i).toDouble()
        }

        fun str(): String {
            i++ // comilla
            val sb = StringBuilder()
            while (true) {
                if (i >= s.length) throw IllegalArgumentException("JSON: cadena sin cerrar")
                val c = s[i++]
                when (c) {
                    '"' -> return sb.toString()
                    '\\' -> {
                        when (val e = s[i++]) {
                            'n' -> sb.append('\n')
                            'r' -> sb.append('\r')
                            't' -> sb.append('\t')
                            'b' -> sb.append('\b')
                            'f' -> sb.append('\u000c')
                            'u' -> {
                                sb.append(s.substring(i, i + 4).toInt(16).toChar())
                                i += 4
                            }
                            else -> sb.append(e)
                        }
                    }
                    else -> sb.append(c)
                }
            }
        }

        fun obj(): Map<String, Any?> {
            i++
            val m = LinkedHashMap<String, Any?>()
            ws()
            if (s[i] == '}') {
                i++
                return m
            }
            while (true) {
                ws()
                val k = str()
                ws()
                if (s[i++] != ':') throw IllegalArgumentException("JSON: falta ':' en $i")
                m[k] = value()
                ws()
                when (s[i++]) {
                    ',' -> continue
                    '}' -> return m
                    else -> throw IllegalArgumentException("JSON: se esperaba ',' o '}' en $i")
                }
            }
        }

        fun arr(): List<Any?> {
            i++
            val l = ArrayList<Any?>()
            ws()
            if (s[i] == ']') {
                i++
                return l
            }
            while (true) {
                l += value()
                ws()
                when (s[i++]) {
                    ',' -> continue
                    ']' -> return l
                    else -> throw IllegalArgumentException("JSON: se esperaba ',' o ']' en $i")
                }
            }
        }
    }
}

/** Ayudas para leer mapas JSON con tipos. */
@Suppress("UNCHECKED_CAST")
class JObj(val m: Map<String, Any?>) {
    fun str(k: String): String? = m[k] as? String
    fun num(k: String): Double? = (m[k] as? Number)?.toDouble()
    fun int(k: String): Int? = num(k)?.toInt()
    fun bool(k: String): Boolean? = m[k] as? Boolean
    fun obj(k: String): JObj? = (m[k] as? Map<String, Any?>)?.let(::JObj)
    fun list(k: String): List<Any?> = (m[k] as? List<Any?>).orEmpty()
    fun objs(k: String): List<JObj> = list(k).mapNotNull { (it as? Map<String, Any?>)?.let(::JObj) }
    fun doubles(k: String): DoubleArray =
        list(k).map { (it as? Number)?.toDouble() ?: Double.NaN }.toDoubleArray()
    fun keys(): Set<String> = m.keys

    companion object {
        fun parse(text: String): JObj = JObj(Json.parse(text) as Map<String, Any?>)
    }
}

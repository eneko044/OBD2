package com.eneko.toledoobd.engine

/** Almacén clave=valor en texto, para guardar lo aprendido sin depender de Android. */
class Props(private val m: MutableMap<String, String> = linkedMapOf()) {
    operator fun set(k: String, v: Double) { m[k] = v.toString() }
    operator fun set(k: String, v: DoubleArray) { m[k] = v.joinToString(",") }
    operator fun set(k: String, v: String) { m[k] = v.replace('\n', ' ') }
    fun num(k: String): Double? = m[k]?.toDoubleOrNull()?.takeIf { it.isFinite() }
    fun str(k: String): String? = m[k]
    fun arr(k: String): DoubleArray? = m[k]?.split(',')?.map { it.toDoubleOrNull()?.takeIf(Double::isFinite) ?: return null }?.toDoubleArray()
    fun encode() = m.entries.joinToString("\n") { "${it.key}=${it.value}" }

    companion object {
        fun decode(s: String?) = Props(
            s.orEmpty().lineSequence().filter { '=' in it }
                .associateTo(linkedMapOf()) { it.substringBefore('=') to it.substringAfter('=') },
        )
    }
}

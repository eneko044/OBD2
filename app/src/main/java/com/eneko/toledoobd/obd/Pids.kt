package com.eneko.toledoobd.obd

object Pid {
    const val LOAD = 0x04
    const val COOLANT = 0x05
    const val MAP = 0x0B
    const val RPM = 0x0C
    const val SPEED = 0x0D
    const val IAT = 0x0F
    const val MAF = 0x10
    const val DIST_SINCE_CLEAR = 0x31
    const val BARO = 0x33
    const val MODULE_VOLTAGE = 0x42
    const val AMBIENT = 0x46
    const val FUEL_RATE = 0x5E
    const val FUEL_RATE_GS = 0x9D
    const val CYL_FUEL = 0xA2
    const val ODOMETER = 0xA6
    /** Sondas de banda ancha (mezcla medida). */
    val LAMBDA_ALL = (0x24..0x2B) + (0x34..0x3B)
    /** Voltaje leído por el propio adaptador (ATRV), sin preguntar a la centralita. */
    const val VOLTAGE = -1
}

/** Cómo se lee cada PID: nombre, unidad, bytes que manda la centralita y fórmula (SAE J1979). */
class PidInfo(val pid: Int, val name: String, val unit: String, val bytes: Int, val decimals: Int = 0, val f: (IntArray) -> Double)

object PidCatalog {
    private fun w(b: IntArray, i: Int = 0) = (b[i] * 256 + b[i + 1]).toDouble()
    private fun pct(b: IntArray) = b[0] * 100.0 / 255
    private fun temp(b: IntArray) = b[0] - 40.0

    private val list = buildList {
        fun add(pid: Int, name: String, unit: String, bytes: Int, dec: Int = 0, f: (IntArray) -> Double) = add(PidInfo(pid, name, unit, bytes, dec, f))
        add(0x04, "Carga del motor", "%", 1, 1, ::pct)
        add(0x05, "Refrigerante", "°C", 1, 0, ::temp)
        for ((i, n) in listOf("corto B1", "largo B1", "corto B2", "largo B2").withIndex())
            add(0x06 + i, "Ajuste combustible $n", "%", 1, 1) { it[0] * 100.0 / 128 - 100 }
        add(0x0A, "Presión de combustible", "kPa", 1) { it[0] * 3.0 }
        add(0x0B, "Presión del colector", "kPa", 1) { it[0].toDouble() }
        add(0x0C, "Régimen", "rpm", 2) { w(it) / 4 }
        add(0x0D, "Velocidad (centralita)", "km/h", 1) { it[0].toDouble() }
        add(0x0E, "Avance", "°", 1, 1) { it[0] / 2.0 - 64 }
        add(0x0F, "Aire de admisión", "°C", 1, 0, ::temp)
        add(0x10, "Caudalímetro", "g/s", 2, 1) { w(it) / 100 }
        add(0x11, "Mariposa / acelerador", "%", 1, 1, ::pct)
        add(0x1F, "Tiempo desde el arranque", "s", 2) { w(it) }
        add(0x21, "Km con la luz de avería", "km", 2) { w(it) }
        add(0x22, "Presión rail (relativa)", "kPa", 2) { w(it) * 0.079 }
        add(0x23, "Presión del rail", "bar", 2) { w(it) / 10 }
        for (i in 0..7) add(0x24 + i, "Lambda sonda ${i + 1} (V)", "λ", 4, 2) { w(it) * 2 / 65536 }
        add(0x2C, "EGR mandada", "%", 1, 1, ::pct)
        add(0x2D, "Error de EGR", "%", 1, 1) { it[0] * 100.0 / 128 - 100 }
        add(0x2F, "Nivel de combustible", "%", 1, 0, ::pct)
        add(0x30, "Arranques desde el borrado", "", 1) { it[0].toDouble() }
        add(0x31, "Km desde el borrado de averías", "km", 2) { w(it) }
        add(0x33, "Presión atmosférica", "kPa", 1) { it[0].toDouble() }
        for (i in 0..7) add(0x34 + i, "Lambda sonda ${i + 1} (I)", "λ", 4, 2) { w(it) * 2 / 65536 }
        for ((i, n) in listOf("B1S1", "B2S1", "B1S2", "B2S2").withIndex())
            add(0x3C + i, "Temperatura catalizador $n", "°C", 2) { w(it) / 10 - 40 }
        add(0x42, "Tensión de la centralita", "V", 2, 1) { w(it) / 1000 }
        add(0x43, "Carga absoluta", "%", 2, 1) { w(it) * 100 / 255 }
        add(0x44, "Lambda mandada", "λ", 2, 2) { w(it) * 2 / 65536 }
        add(0x45, "Mariposa relativa", "%", 1, 1, ::pct)
        add(0x46, "Temperatura exterior", "°C", 1, 0, ::temp)
        for ((i, n) in listOf("Mariposa B", "Mariposa C", "Pedal D", "Pedal E", "Pedal F", "Mariposa mandada").withIndex())
            add(0x47 + i, n, "%", 1, 1, ::pct)
        add(0x4D, "Minutos con avería", "min", 2) { w(it) }
        add(0x4E, "Minutos desde el borrado", "min", 2) { w(it) }
        add(0x59, "Presión absoluta del rail", "bar", 2) { w(it) / 10 }
        add(0x5A, "Pedal relativo", "%", 1, 1, ::pct)
        add(0x5C, "Temperatura del aceite", "°C", 1, 0, ::temp)
        add(0x5D, "Avance de inyección", "°", 2, 1) { w(it) / 128 - 210 }
        add(0x5E, "Caudal de combustible", "L/h", 2, 2) { w(it) / 20 }
        add(0x61, "Par pedido", "%", 1) { it[0] - 125.0 }
        add(0x62, "Par real", "%", 1) { it[0] - 125.0 }
        add(0x63, "Par de referencia", "Nm", 2) { w(it) }
        add(0x9D, "Caudal de combustible (masa)", "g/s", 4, 2) { w(it) / 50 }
        add(0xA2, "Inyección por cilindro", "mg", 2, 1) { w(it) / 32 }
        add(0xA6, "Cuentakilómetros", "km", 4, 1) { (it[0].toLong() * 16777216 + it[1] * 65536 + it[2] * 256 + it[3]) / 10.0 }
    }
    private val map = list.associateBy { it.pid }

    operator fun get(pid: Int): PidInfo? = map[pid]
    val all: Collection<PidInfo> get() = list

    /** Valor del PID, o null si la respuesta llegó cortada (antes se tomaba por buena). */
    fun decode(pid: Int, b: IntArray): Double? = map[pid]?.let { if (b.size >= it.bytes) it.f(b) else null }
}

/**
 * Decide qué preguntar en cada momento. La línea K del Toledo solo da ~5 respuestas por segundo,
 * así que se pregunta siempre lo más atrasado respecto a la frecuencia que necesita.
 */
class PidScheduler(supported: Set<Int>, private val fuelPid: Int?, lambdaPid: Int?) {
    private class Item(val pid: Int, val base: Double) {
        var last = -1e9
        var fails = 0
    }

    private val items: List<Item> = buildList {
        val fast = mutableMapOf(Pid.RPM to 0.45, Pid.SPEED to 0.9)
        fuelPid?.let { fast[it] = 0.45 }
        lambdaPid?.let { fast[it] = 0.6 }
        if (fuelPid == Pid.LOAD) fast[Pid.MAP] = 0.9
        val slow = mapOf(
            Pid.LOAD to 1.5, Pid.MAP to 2.0, Pid.MAF to 4.0, Pid.IAT to 8.0, Pid.COOLANT to 12.0, Pid.BARO to 60.0,
            Pid.AMBIENT to 60.0, Pid.ODOMETER to 60.0, Pid.DIST_SINCE_CLEAR to 60.0, Pid.VOLTAGE to 10.0,
        )
        for ((p, s) in fast) if (p in supported || p == Pid.RPM || p == Pid.SPEED) add(Item(p, s))
        for ((p, s) in slow) if (p !in fast && (p in supported || p == Pid.VOLTAGE)) add(Item(p, s))
        for (i in PidCatalog.all) if (i.pid in supported && i.pid !in fast && i.pid !in slow) add(Item(i.pid, 45.0))
    }
    val pids get() = items.map { it.pid }

    /** Hay marcha confirmada: las rpm ya dan la velocidad y se puede preguntar menos por ella. */
    var geared = false
    /** Pantalla de sensores abierta: refrescar todo más a menudo. */
    var showAll = false
    var diagnostic = false
    var stopped = false

    private fun period(i: Item): Double {
        var p = i.base
        when (i.pid) {
            Pid.SPEED -> p = if (geared) 1.3 else 0.5
            fuelPid -> if (stopped) p = 0.9
            Pid.MAP -> if (stopped) p = max(p, 2.0)
        }
        if (diagnostic && i.pid in DIAG) p = 0.45
        if (showAll) p = minOf(p, 4.0)
        // Un sensor que no contesta se deja casi de preguntar, pero no del todo.
        if (i.fails >= 5 && i.pid != Pid.RPM) p = max(p * 10, 60.0)
        return p
    }

    private fun max(a: Double, b: Double) = if (a > b) a else b

    /** Los [n] PID más urgentes en el instante [t]. En CAN se piden varios de una vez. */
    fun next(t: Double, n: Int = 1): List<Int> {
        val order = items.sortedByDescending { (t - it.last) / period(it) }
        if (n == 1 || order.first().pid == Pid.VOLTAGE) return listOf(order.first().pid)
        return order.filter { it.pid != Pid.VOLTAGE && (t - it.last) / period(it) > 0.4 }.take(n).map { it.pid }
            .ifEmpty { listOf(order.first().pid) }
    }

    fun done(pid: Int, t: Double, ok: Boolean) {
        val i = items.firstOrNull { it.pid == pid } ?: return
        i.last = t
        i.fails = if (ok) 0 else i.fails + 1
    }

    private companion object {
        val DIAG = setOf(Pid.MAF, Pid.MAP, Pid.LOAD)
    }
}

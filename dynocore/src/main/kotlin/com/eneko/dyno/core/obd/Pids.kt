package com.eneko.dyno.core.obd

/**
 * PIDs del modo 01 que usa el banco. [bytes] es la longitud de los datos (necesaria para
 * separar las respuestas cuando se piden varios PIDs en una sola petición, en CAN).
 */
enum class ObdPid(
    val pid: Int,
    val bytes: Int,
    val key: String,
    val label: String,
    val unit: String,
    val decode: (IntArray) -> Double,
) {
    LOAD(0x04, 1, "load", "Carga calculada", "%", { it[0] * 100.0 / 255 }),
    COOLANT(0x05, 1, "coolant", "Temperatura refrigerante", "°C", { it[0] - 40.0 }),
    STFT1(0x06, 1, "stft", "Corrección corto plazo (banco 1)", "%", { (it[0] - 128) * 100.0 / 128 }),
    LTFT1(0x07, 1, "ltft", "Corrección largo plazo (banco 1)", "%", { (it[0] - 128) * 100.0 / 128 }),
    MAP(0x0B, 1, "map", "Presión colector admisión", "kPa", { it[0].toDouble() }),
    RPM(0x0C, 2, "rpm", "Régimen", "rpm", { (it[0] * 256 + it[1]) / 4.0 }),
    SPEED(0x0D, 1, "speed", "Velocidad (OBD)", "km/h", { it[0].toDouble() }),
    TIMING(0x0E, 1, "timing", "Avance de encendido", "°", { it[0] / 2.0 - 64 }),
    IAT(0x0F, 1, "iat", "Temperatura aire admisión", "°C", { it[0] - 40.0 }),
    MAF(0x10, 2, "maf", "Caudal de aire (MAF)", "g/s", { (it[0] * 256 + it[1]) / 100.0 }),
    THROTTLE(0x11, 1, "throttle", "Mariposa", "%", { it[0] * 100.0 / 255 }),
    RAIL_PRESSURE(0x23, 2, "rail", "Presión rail combustible", "bar", { (it[0] * 256 + it[1]) * 10.0 / 100 }),
    EGR_CMD(0x2C, 1, "egr", "EGR comandada", "%", { it[0] * 100.0 / 255 }),
    BARO(0x33, 1, "baro", "Presión atmosférica (OBD)", "kPa", { it[0].toDouble() }),
    MODULE_VOLTAGE(0x42, 2, "ecuVolt", "Tensión centralita", "V", { (it[0] * 256 + it[1]) / 1000.0 }),
    LAMBDA_CMD(0x44, 2, "lambdaCmd", "Lambda comandada", "λ", { (it[0] * 256 + it[1]) * 2.0 / 65536 }),
    AMBIENT(0x46, 1, "ambient", "Temperatura ambiente (OBD)", "°C", { it[0] - 40.0 }),
    PEDAL_D(0x49, 1, "pedal", "Pedal acelerador", "%", { it[0] * 100.0 / 255 }),
    OIL_TEMP(0x5C, 1, "oil", "Temperatura aceite", "°C", { it[0] - 40.0 }),
    FUEL_RATE(0x5E, 2, "fuelRate", "Caudal combustible", "L/h", { (it[0] * 256 + it[1]) / 20.0 }),
    TORQUE_ACTUAL(0x62, 1, "torquePct", "Par real (% del de referencia)", "%", { it[0] - 125.0 }),
    TORQUE_REF(0x63, 2, "torqueRef", "Par de referencia", "Nm", { (it[0] * 256 + it[1]).toDouble() }),
    TORQUE_FRICTION(0x8E, 1, "frictionPct", "Par de fricción (%)", "%", { it[0] - 125.0 }),
    ;

    companion object {
        private val byPid = entries.associateBy { it.pid }
        private val byKey = entries.associateBy { it.key }
        fun of(pid: Int): ObdPid? = byPid[pid]
        fun ofKey(key: String): ObdPid? = byKey[key]
    }
}

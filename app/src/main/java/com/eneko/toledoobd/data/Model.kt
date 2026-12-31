package com.eneko.toledoobd.data

/** Lectura instantánea de la centralita (null = no disponible). */
data class LiveData(
    val rpm: Float = 0f,
    val speed: Float = 0f,
    val load: Float? = null,
    val coolant: Float? = null,
    val intakeTemp: Float? = null,
    val mapKpa: Float? = null,
    val baroKpa: Float? = null,
    val maf: Float? = null,
    val fuelRateLph: Float? = null,
    val voltage: Float? = null,
    /** Mezcla medida por la sonda de banda ancha (1 = estequiométrica). */
    val lambda: Float? = null,
    val ambient: Float? = null,
) {
    /** Presión de turbo relativa en bar. */
    val boostBar: Float?
        get() = mapKpa?.let { ((it - (baroKpa ?: 101.3f)) / 100f).coerceAtLeast(0f) }
}

enum class FuelSource(val label: String) {
    NONE("Sin datos"),
    FUEL_RATE("PID caudal combustible"),
    LOAD("Estimado por carga motor"),
    LAMBDA("Caudalímetro + sonda lambda"),
    MAF("Estimado por caudalímetro"),
}

/** Coches para los que está preparada la app. */
enum class Vehicle(
    val title: String,
    val shortTitle: String,
    val rpmMax: Float,
    val rpmRed: Float,
    val speedMax: Float,
    /** Cilindrada de cada cilindro (L). */
    val cylVolumeL: Float,
    /** Ralentí normal con el motor caliente. */
    val idleRpm: Float,
    /** Fondo de escala del reloj del turbo y presión a partir de la que se avisa (bar relativos). */
    val boostGaugeMax: Float,
    val overboostBar: Float,
    /** Consumo por debajo del cual se pinta verde y a partir del cual rojo (L/100 km). */
    val ecoGood: Float,
    val ecoBad: Float,
    /** Datos para el balance de energía: masa en marcha con conductor (kg), Cx·S (m²), rodadura. */
    val massKg: Double,
    val cdA: Double,
    val crr: Double,
    val tankL: Double,
) {
    // 1.9 TDI VE: ralentí ~900, turbo de serie ~1,0 bar (Stage 1 ~1,3)
    TOLEDO("SEAT TOLEDO 1.9 TDI", "TOLEDO TDI", 5000f, 4500f, 220f, 0.4745f, 900f, 2.0f, 1.6f, 5.5f, 9f, 1400.0, 0.64, 0.0105, 55.0),

    // M47N2/N47 common rail: ralentí ~780, turbo de geometría variable hasta ~1,5 bar de serie
    BMW_E60("BMW 520d E60", "BMW 520d", 5000f, 4500f, 260f, 0.4988f, 780f, 2.5f, 1.9f, 6.5f, 10f, 1660.0, 0.63, 0.0105, 70.0),
}

/** Motores de cada coche. maxIqMg ≈ inyección máxima por cilindro y ciclo (orientativa). */
enum class EnginePreset(val vehicle: Vehicle, val label: String, val maxIqMg: Float) {
    ALH(Vehicle.TOLEDO, "1.9 TDI 90 CV (ALH/AGR)", 45f),
    ASV(Vehicle.TOLEDO, "1.9 TDI 110 CV (ASV/AHF)", 52f),
    ASV_STAGE1(Vehicle.TOLEDO, "1.9 TDI 110 CV Stage 1 (~140 CV)", 61f),
    ASZ(Vehicle.TOLEDO, "1.9 TDI 130 CV (ASZ)", 58f),
    ARL(Vehicle.TOLEDO, "1.9 TDI 150 CV (ARL)", 63f),
    BMW_M47(Vehicle.BMW_E60, "2.0d 163 CV (M47N2, hasta 09/2007)", 68f),
    BMW_N47(Vehicle.BMW_E60, "2.0d 177 CV (N47, desde 09/2007)", 72f),
    ;

    companion object {
        fun defaultFor(v: Vehicle) = if (v == Vehicle.TOLEDO) ASV_STAGE1 else BMW_M47
        fun of(v: Vehicle) = entries.filter { it.vehicle == v }
    }
}

/**
 * Cajas de cambio: km/h por cada 1000 rpm en cada marcha.
 * Toledo: 02J con 205/55 R16. BMW: neumático de ~2,03 m de circunferencia (225/55 R16,
 * 225/50 R17, 245/45 R17…) y grupo final estimado, por eso la marcha del BMW es orientativa.
 */
enum class Gearbox(val vehicle: Vehicle, val label: String, val kmhPer1000: FloatArray) {
    TOLEDO_02J(Vehicle.TOLEDO, "Manual 5 velocidades (02J)", floatArrayOf(9.3f, 16.6f, 25.8f, 36.2f, 46.2f)),

    // 5,14 · 2,83 · 1,79 · 1,26 · 1,00 · 0,83 con grupo ≈2,64
    BMW_MANUAL(
        Vehicle.BMW_E60, "Manual 6 velocidades (ZF S6-37)",
        floatArrayOf(8.98f, 16.30f, 25.78f, 36.62f, 46.14f, 55.59f),
    ),

    // 4,17 · 2,34 · 1,52 · 1,14 · 0,87 · 0,69 con grupo ≈2,81
    BMW_AUTO(
        Vehicle.BMW_E60, "Automática 6 velocidades (ZF 6HP)",
        floatArrayOf(10.40f, 18.52f, 28.52f, 38.02f, 49.82f, 62.82f),
    ),
    ;

    companion object {
        fun defaultFor(v: Vehicle) = entries.first { it.vehicle == v }
        fun of(v: Vehicle) = entries.filter { it.vehicle == v }
    }
}

/** Tamaño en dp de la ventana pequeña superpuesta según lo que muestra y la escala elegida. */
fun overlaySizeDp(mode: FloatMode, scale: Float): Pair<Float, Float> {
    val w = if (mode == FloatMode.BOTH) 168f else 92f
    return w * scale to 54f * scale
}

/** Qué muestra la ventana flotante al salir de la app. */
enum class FloatMode(val label: String) {
    OFF("Desactivada"),
    INSTANT("Solo consumo instantáneo"),
    BOTH("Instantáneo + media"),
}

data class Settings(
    val engine: EnginePreset = EnginePreset.ASV_STAGE1,
    val floatMode: FloatMode = FloatMode.BOTH,
    /** Tamaño de la ventana pequeña superpuesta (1 = normal). */
    val overlayScale: Float = 1f,
    val gearbox: Gearbox = Gearbox.TOLEDO_02J,
    val fuelPrice: Float = 1.55f,
    val lastDevice: String? = null,
    /** Usar el GPS del móvil para calibrar velocidad y distancia. */
    val gps: Boolean = false,
    /** Android Auto: consumo también como "mensaje" en la tarjeta de encima de la música (experimental). */
    val aaMessage: Boolean = false,
) {
    val vehicle: Vehicle get() = engine.vehicle
}

/** Aire que entra en cada cilindro por ciclo (mg), con llenado fijo. Lo usa el diagnóstico de EGR. */
object FuelModel {
    private const val VOLUMETRIC_EFF = 0.85f

    fun airPerStrokeMg(d: LiveData, cylVolumeL: Float = Vehicle.TOLEDO.cylVolumeL): Float? {
        val map = d.mapKpa ?: return null
        val tK = (d.intakeTemp ?: 30f) + 273.15f
        return VOLUMETRIC_EFF * map * 1000f * (cylVolumeL / 1000f) / (287f * tK) * 1_000_000f
    }
}

data class TripStats(
    val distanceKm: Double = 0.0,
    val fuelL: Double = 0.0,
    val timeS: Double = 0.0,
    val maxSpeed: Float = 0f,
    val maxBoost: Float = 0f,
    val maxRpm: Float = 0f,
    /** Segundos en movimiento, litros gastados parado y km en retención (consumo cero). */
    val movingS: Double = 0.0,
    val idleL: Double = 0.0,
    val cutKm: Double = 0.0,
    val maxPowerCv: Float = 0f,
    /** Margen relativo (1σ) del consumo medio: 0,05 = ±5 %. */
    val relSd: Float = 0f,
) {
    val avgL100: Float? get() = if (distanceKm > 0.3) (fuelL / distanceKm * 100).toFloat() else null
    val avgSpeed: Float? get() = if (timeS > 30) (distanceKm / (timeS / 3600)).toFloat() else null
}

/** Descripción breve de códigos genéricos habituales en el 1.9 TDI. */
object DtcInfo {
    private val known = mapOf(
        "P0100" to "Caudalímetro (MAF): fallo de circuito",
        "P0101" to "Caudalímetro (MAF): rango/rendimiento",
        "P0102" to "Caudalímetro (MAF): señal baja",
        "P0103" to "Caudalímetro (MAF): señal alta",
        "P0105" to "Sensor presión colector (MAP): circuito",
        "P0110" to "Sensor temperatura aire admisión",
        "P0115" to "Sensor temperatura refrigerante",
        "P0116" to "Sensor temperatura refrigerante: rango",
        "P0170" to "Ajuste de combustible",
        "P0180" to "Sensor temperatura combustible",
        "P0190" to "Sensor presión combustible",
        "P0216" to "Control de avance de inyección",
        "P0234" to "Sobrepresión del turbo",
        "P0235" to "Sensor presión turbo: circuito",
        "P0299" to "Presión de turbo insuficiente",
        "P0335" to "Sensor de régimen (cigüeñal)",
        "P0380" to "Calentadores: circuito",
        "P0400" to "EGR: caudal",
        "P0401" to "EGR: caudal insuficiente",
        "P0402" to "EGR: caudal excesivo",
        "P0403" to "EGR: circuito de control",
        "P0500" to "Sensor de velocidad del vehículo",
        "P0501" to "Sensor de velocidad: rango",
        "P0560" to "Tensión del sistema",
        "P0562" to "Tensión del sistema baja",
        "P0563" to "Tensión del sistema alta",
        "P0605" to "Error interno de la centralita",
        "P0670" to "Relé de calentadores",
        "P1403" to "EGR: desviación de regulación (VAG)",
        "P1550" to "Presión de turbo: desviación de regulación (VAG)",
        "P0045" to "Actuador del turbo: circuito",
        "P0087" to "Presión del rail de combustible demasiado baja",
        "P0088" to "Presión del rail de combustible demasiado alta",
        "P0093" to "Fuga de combustible detectada",
        "P2002" to "Filtro de partículas (DPF): eficiencia baja",
        "P2452" to "Sensor presión diferencial del DPF",
        "P2453" to "Sensor presión diferencial del DPF: rango",
        "P2463" to "Filtro de partículas (DPF): exceso de hollín",
    )

    fun describe(code: String): String = known[code] ?: when (code.firstOrNull()) {
        'P' -> "Motor / transmisión"
        'C' -> "Chasis"
        'B' -> "Carrocería"
        'U' -> "Red de comunicación"
        else -> ""
    }
}

package com.eneko.dyno.core.model

import com.eneko.dyno.core.json.JObj
import com.eneko.dyno.core.json.Json
import com.eneko.dyno.core.obd.LinkInfo

/** Serie temporal (t en s desde el inicio de la sesión). Se escribe desde un hilo y se lee desde otros. */
class Series(val name: String) {
    private var t = DoubleArray(256)
    private var v = DoubleArray(256)
    var size = 0
        private set

    @Synchronized
    fun add(time: Double, value: Double) {
        if (size == t.size) {
            t = t.copyOf(size * 2)
            v = v.copyOf(size * 2)
        }
        t[size] = time
        v[size] = value
        size++
    }

    @Synchronized
    fun times(): DoubleArray = t.copyOf(size)

    @Synchronized
    fun values(): DoubleArray = v.copyOf(size)

    @Synchronized
    fun last(): Pair<Double, Double>? = if (size == 0) null else t[size - 1] to v[size - 1]

    /** Copia de las muestras con t ≥ from. */
    @Synchronized
    fun since(from: Double): Pair<DoubleArray, DoubleArray> {
        var i = size
        while (i > 0 && t[i - 1] >= from) i--
        return t.copyOfRange(i, size) to v.copyOfRange(i, size)
    }

    companion object {
        fun of(name: String, t: DoubleArray, v: DoubleArray): Series {
            val s = Series(name)
            for (i in t.indices) if (!v[i].isNaN()) s.add(t[i], v[i])
            return s
        }
    }
}

enum class RunKind(val label: String) {
    CHECK("Comprobaciones"),
    SPEED_CAL("Calibración de velocidad"),
    COASTDOWN("Deceleración en punto muerto"),
    PULL("Tirones de potencia"),
    DIAG_PULL("Tirón de diagnóstico"),
}

/** Nombres de las series que no vienen del OBD. */
object Ch {
    const val GPS_SPEED = "gpsSpeed" // m/s
    const val GPS_BEARING = "gpsBearing" // grados
    const val GPS_ALT = "gpsAlt" // m
    const val GPS_ACC = "gpsAcc" // precisión horizontal, m
    const val GPS_SPEED_ACC = "gpsSpeedAcc" // precisión de velocidad, m/s
    const val ACC_X = "accX" // m/s², ejes del móvil
    const val ACC_Y = "accY"
    const val ACC_Z = "accZ"
    const val LATENCY = "latency" // ms de cada petición OBD
    const val BATTERY = "battery" // V, ATRV
    const val PHONE_BARO = "phoneBaro" // hPa
}

/**
 * Grabación continua de un paso del protocolo. Los datos brutos se guardan enteros: el análisis
 * (detectar los tirones, calcular la potencia…) se rehace siempre a partir de ellos.
 */
class Recording(
    val id: Int,
    val kind: RunKind,
    val startT: Double,
    /** Marcha que dijo el usuario (solo etiqueta: la relación real se mide). */
    val gear: Int? = null,
) {
    var endT: Double = startT
    val channels = LinkedHashMap<String, Series>()

    @Synchronized
    fun series(name: String): Series = channels.getOrPut(name) { Series(name) }

    fun has(name: String) = (channels[name]?.size ?: 0) > 0

    fun toJson(): Map<String, Any?> = linkedMapOf(
        "id" to id,
        "kind" to kind.name,
        "gear" to gear,
        "startT" to startT,
        "endT" to endT,
        "channels" to channels.filterValues { it.size > 0 }.mapValues { (_, s) ->
            linkedMapOf("t" to s.times(), "v" to s.values())
        },
    )

    companion object {
        fun fromJson(o: JObj): Recording {
            val r = Recording(
                id = o.int("id") ?: 0,
                kind = runCatching { RunKind.valueOf(o.str("kind") ?: "") }.getOrDefault(RunKind.PULL),
                startT = o.num("startT") ?: 0.0,
                gear = o.int("gear"),
            )
            r.endT = o.num("endT") ?: r.startT
            o.obj("channels")?.let { ch ->
                for (k in ch.keys()) {
                    val c = ch.obj(k) ?: continue
                    r.channels[k] = Series.of(k, c.doubles("t"), c.doubles("v"))
                }
            }
            return r
        }
    }
}

enum class Source(val label: String) {
    MANUAL("introducido a mano"),
    PHONE("barómetro del móvil"),
    OBD("centralita (OBD)"),
    IAT("aire de admisión a ralentí (aproximado)"),
    DEFAULT("valor estándar (no medido)"),
}

data class Ambient(
    val tempC: Double = 20.0,
    val pressureHpa: Double = 1013.25,
    val humidityPct: Double = 50.0,
    val tempSource: Source = Source.DEFAULT,
    val pressureSource: Source = Source.DEFAULT,
) {
    fun toJson() = linkedMapOf(
        "tempC" to tempC, "pressureHpa" to pressureHpa, "humidityPct" to humidityPct,
        "tempSource" to tempSource.name, "pressureSource" to pressureSource.name,
    )

    companion object {
        fun fromJson(o: JObj?) = if (o == null) Ambient() else Ambient(
            tempC = o.num("tempC") ?: 20.0,
            pressureHpa = o.num("pressureHpa") ?: 1013.25,
            humidityPct = o.num("humidityPct") ?: 50.0,
            tempSource = runCatching { Source.valueOf(o.str("tempSource")!!) }.getOrDefault(Source.DEFAULT),
            pressureSource = runCatching { Source.valueOf(o.str("pressureSource")!!) }.getOrDefault(Source.DEFAULT),
        )
    }
}

/** Una sesión de medida completa: lo que se exporta y se analiza. */
class Session(
    val id: String,
    /** Fecha (ms de época) para mostrarla; los tiempos de las series son relativos. */
    val createdAtMs: Long,
    var vehicle: VehicleConfig,
) {
    var link: LinkInfo = LinkInfo()
    var ambient: Ambient = Ambient()
    val recordings = mutableListOf<Recording>()
    var dtcs: List<String> = emptyList()
    var pendingDtcs: List<String> = emptyList()
    /** Comprobaciones marcadas por el usuario (presiones, A/C apagado…). */
    var checklist: Map<String, Boolean> = emptyMap()
    var notes: String = ""
    var appVersion: String = ""
    var phone: String = ""

    fun toJson(): Map<String, Any?> = linkedMapOf(
        "format" to "dyno-obd-session",
        "formatVersion" to 1,
        "id" to id,
        "createdAtMs" to createdAtMs,
        "appVersion" to appVersion,
        "phone" to phone,
        "vehicle" to vehicle.toJson(),
        "ambient" to ambient.toJson(),
        "link" to linkedMapOf(
            "adapter" to link.adapter, "protocol" to link.protocol, "protocolNumber" to link.protocolNumber,
            "isCan" to link.isCan, "supported" to link.supported.sorted().map { "%02X".format(it) },
            "fastReplies" to link.fastReplies, "multiPid" to link.multiPid, "engineHeader" to link.engineHeader,
            "timeoutMs" to link.timeoutMs, "rpmRateHz" to link.rpmRateHz, "rpmSpeedRateHz" to link.rpmSpeedRateHz,
            "vin" to link.vin,
        ),
        "dtcs" to dtcs,
        "pendingDtcs" to pendingDtcs,
        "checklist" to checklist,
        "notes" to notes,
        "recordings" to recordings.map { it.toJson() },
    )

    fun toJsonText(pretty: Boolean = true): String = Json.write(toJson(), pretty)

    companion object {
        fun fromJson(text: String): Session {
            val o = JObj.parse(text)
            val s = Session(
                id = o.str("id") ?: "sesion",
                createdAtMs = o.num("createdAtMs")?.toLong() ?: 0L,
                vehicle = o.obj("vehicle")?.let(VehicleConfig::fromJson) ?: VehicleConfig(),
            )
            s.appVersion = o.str("appVersion").orEmpty()
            s.phone = o.str("phone").orEmpty()
            s.ambient = Ambient.fromJson(o.obj("ambient"))
            o.obj("link")?.let { l ->
                s.link = LinkInfo(
                    adapter = l.str("adapter").orEmpty(),
                    protocol = l.str("protocol").orEmpty(),
                    protocolNumber = l.str("protocolNumber").orEmpty(),
                    isCan = l.bool("isCan") ?: false,
                    supported = l.list("supported").mapNotNull { (it as? String)?.toIntOrNull(16) }.toSet(),
                    fastReplies = l.bool("fastReplies") ?: false,
                    multiPid = l.bool("multiPid") ?: false,
                    engineHeader = l.bool("engineHeader") ?: false,
                    timeoutMs = l.int("timeoutMs") ?: 200,
                    rpmRateHz = l.num("rpmRateHz") ?: 0.0,
                    rpmSpeedRateHz = l.num("rpmSpeedRateHz") ?: 0.0,
                    vin = l.str("vin"),
                )
            }
            s.dtcs = o.list("dtcs").filterIsInstance<String>()
            s.pendingDtcs = o.list("pendingDtcs").filterIsInstance<String>()
            s.checklist = o.obj("checklist")?.let { c -> c.keys().associateWith { c.bool(it) ?: false } } ?: emptyMap()
            s.notes = o.str("notes").orEmpty()
            s.recordings += o.objs("recordings").map(Recording::fromJson)
            return s
        }
    }
}

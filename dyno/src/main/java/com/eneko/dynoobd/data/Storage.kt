package com.eneko.dynoobd.data

import android.content.Context
import com.eneko.dyno.core.json.JObj
import com.eneko.dyno.core.json.Json
import com.eneko.dyno.core.model.Session
import com.eneko.dyno.core.model.VehicleConfig
import java.io.File

/** Resumen de una sesión guardada (para la lista, sin leer el archivo entero). */
data class SessionMeta(
    val id: String,
    val createdAtMs: Long,
    val vehicleName: String,
    val peakCv: Double?,
    val peakTorque: Double?,
    val pulls: Int,
    val uncertaintyPct: Double?,
)

/** Perfiles de coche y sesiones, en archivos JSON dentro de la app. */
class Storage(ctx: Context) {
    private val dir = File(ctx.filesDir, "sessions").apply { mkdirs() }
    private val profilesFile = File(ctx.filesDir, "vehicles.json")
    private val prefs = ctx.getSharedPreferences("dyno", Context.MODE_PRIVATE)

    // ------------------------------------------------------------ perfiles

    fun loadProfiles(): List<VehicleConfig> = try {
        if (!profilesFile.exists()) emptyList()
        else JObj.parse(profilesFile.readText()).objs("vehicles").map(VehicleConfig::fromJson)
    } catch (e: Exception) {
        emptyList()
    }

    fun saveProfiles(list: List<VehicleConfig>) {
        atomicWrite(profilesFile, Json.write(mapOf("vehicles" to list.map { it.toJson() }), pretty = true))
    }

    var selectedProfile: String?
        get() = prefs.getString("profile", null)
        set(v) = prefs.edit().putString("profile", v).apply()

    var lastDevice: String?
        get() = prefs.getString("device", null)
        set(v) = prefs.edit().putString("device", v).apply()

    var wifiHost: String
        get() = prefs.getString("wifiHost", "192.168.0.10:35000") ?: "192.168.0.10:35000"
        set(v) = prefs.edit().putString("wifiHost", v).apply()

    /** Velocidad máxima segura del tramo que eligió el usuario (para las instrucciones). */
    var maxKmh: Int
        get() = prefs.getInt("maxKmh", 100)
        set(v) = prefs.edit().putInt("maxKmh", v).apply()

    /** Metros de recta llana de los que dispone el usuario. */
    var roadLengthM: Int
        get() = prefs.getInt("roadLength", 400)
        set(v) = prefs.edit().putInt("roadLength", v).apply()

    var voice: Boolean
        get() = prefs.getBoolean("voice", true)
        set(v) = prefs.edit().putBoolean("voice", v).apply()

    // ------------------------------------------------------------ sesiones

    fun saveSession(s: Session, meta: SessionMeta) {
        atomicWrite(File(dir, "${s.id}.json"), s.toJsonText(pretty = false))
        atomicWrite(
            File(dir, "${s.id}.meta"),
            Json.write(
                mapOf(
                    "id" to meta.id, "createdAtMs" to meta.createdAtMs, "vehicleName" to meta.vehicleName,
                    "peakCv" to meta.peakCv, "peakTorque" to meta.peakTorque, "pulls" to meta.pulls,
                    "uncertaintyPct" to meta.uncertaintyPct,
                ),
            ),
        )
    }

    fun listSessions(): List<SessionMeta> = dir.listFiles { f -> f.name.endsWith(".meta") }.orEmpty().mapNotNull { f ->
        try {
            val o = JObj.parse(f.readText())
            SessionMeta(
                id = o.str("id") ?: return@mapNotNull null,
                createdAtMs = o.num("createdAtMs")?.toLong() ?: 0,
                vehicleName = o.str("vehicleName").orEmpty(),
                peakCv = o.num("peakCv"),
                peakTorque = o.num("peakTorque"),
                pulls = o.int("pulls") ?: 0,
                uncertaintyPct = o.num("uncertaintyPct"),
            )
        } catch (e: Exception) {
            null
        }
    }.sortedByDescending { it.createdAtMs }

    fun loadSession(id: String): Session? = try {
        Session.fromJson(File(dir, "$id.json").readText())
    } catch (e: Exception) {
        null
    }

    fun deleteSession(id: String) {
        File(dir, "$id.json").delete()
        File(dir, "$id.meta").delete()
    }

    private fun atomicWrite(f: File, text: String) {
        val tmp = File(f.parentFile, f.name + ".tmp")
        tmp.writeText(text)
        if (!tmp.renameTo(f)) {
            f.delete()
            tmp.renameTo(f)
        }
    }
}

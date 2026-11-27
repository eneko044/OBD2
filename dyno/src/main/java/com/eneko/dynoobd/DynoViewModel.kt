package com.eneko.dynoobd

import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.location.Location
import android.os.Build
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.eneko.dyno.core.model.Ambient
import com.eneko.dyno.core.model.Fuel
import com.eneko.dyno.core.model.Recording
import com.eneko.dyno.core.model.RunKind
import com.eneko.dyno.core.model.Session
import com.eneko.dyno.core.model.Source
import com.eneko.dyno.core.model.TireSize
import com.eneko.dyno.core.model.VehicleConfig
import com.eneko.dyno.core.obd.EcuSilentException
import com.eneko.dyno.core.obd.ElmIo
import com.eneko.dyno.core.obd.LinkInfo
import com.eneko.dyno.core.obd.ObdPid
import com.eneko.dyno.core.obd.ObdSession
import com.eneko.dyno.core.physics.Analysis
import com.eneko.dyno.core.physics.CoastRun
import com.eneko.dyno.core.physics.DynoResult
import com.eneko.dyno.core.physics.GearCal
import com.eneko.dyno.core.physics.PullDetector
import com.eneko.dyno.core.physics.RoadPlanner
import com.eneko.dyno.core.physics.Units
import com.eneko.dyno.core.recorder.LiveValues
import com.eneko.dyno.core.recorder.SampleMode
import com.eneko.dyno.core.recorder.Sampler
import com.eneko.dyno.core.report.TextReport
import com.eneko.dyno.core.sim.CarSimulator
import com.eneko.dyno.core.sim.FakeElm
import com.eneko.dyno.core.sim.Maneuver
import com.eneko.dyno.core.sim.SimCar
import com.eneko.dynoobd.data.SessionMeta
import com.eneko.dynoobd.data.Storage
import com.eneko.dynoobd.sensors.GpsFix
import com.eneko.dynoobd.sensors.PhoneSensors
import com.eneko.dynoobd.sensors.Voice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt

data class BtDevice(val name: String, val address: String)

sealed class Conn {
    object Idle : Conn()
    data class Connecting(val msg: String) : Conn()
    data class Connected(val name: String, val info: LinkInfo, val demo: Boolean) : Conn()
    data class Error(val msg: String) : Conn()
}

enum class Step(val title: String) {
    PREP("Preparación"),
    AMBIENT("Condiciones"),
    CALIBRATE("Calibración"),
    COAST("Deceleración"),
    PULLS("Tirones"),
    DIAG("Diagnóstico"),
}

/** Resultado rápido de un intento de tirón (para la lista de la pantalla). */
data class PullQuick(
    val recId: Int,
    val ok: Boolean,
    val cv: Double?,
    val rpmFrom: Double?,
    val rpmTo: Double?,
    val direction: Char?,
    val note: String,
    val diag: Boolean,
)

data class SessionUi(
    val active: Boolean = false,
    val step: Step = Step.PREP,
    val recordingKind: RunKind? = null,
    val status: String = "",
    /** Algo que está pasando ahora mismo (midiendo, acelera…) para resaltarlo. */
    val hot: Boolean = false,
    val gear: Int = 3,
    val rpmStart: Int = 1500,
    val rpmEnd: Int = 5500,
    val coastFrom: Int = 100,
    val coastTo: Int = 30,
    /** Metros de recta llana disponibles (para adaptar las pruebas). */
    val roadLength: Int = 400,
    val cals: List<GearCal> = emptyList(),
    val coasts: List<CoastRun> = emptyList(),
    val pulls: List<PullQuick> = emptyList(),
    val autoRearm: Boolean = true,
    val dtcs: List<String>? = null,
    val pendingDtcs: List<String>? = null,
    val readingDtcs: Boolean = false,
    val checklist: Map<String, Boolean> = emptyMap(),
    val ambient: Ambient = Ambient(),
    val extraKg: Double = 0.0,
    val analyzing: Boolean = false,
)

data class ResultUi(val session: Session, val result: DynoResult, val report: String)

class DynoViewModel(app: Application) : AndroidViewModel(app) {

    val storage = Storage(app)
    val sensors = PhoneSensors(app)
    private val voice = Voice(app).also { it.enabled = storage.voice }

    private val _conn = MutableStateFlow<Conn>(Conn.Idle)
    val conn: StateFlow<Conn> = _conn
    private val _live = MutableStateFlow(LiveValues())
    val live: StateFlow<LiveValues> = _live
    private val _gps = MutableStateFlow<GpsFix?>(null)
    val gps: StateFlow<GpsFix?> = _gps
    private val _profiles = MutableStateFlow(storage.loadProfiles())
    val profiles: StateFlow<List<VehicleConfig>> = _profiles
    private val _selected = MutableStateFlow(storage.selectedProfile)
    val selected: StateFlow<String?> = _selected
    private val _sessions = MutableStateFlow(storage.listSessions())
    val sessions: StateFlow<List<SessionMeta>> = _sessions
    private val _ui = MutableStateFlow(SessionUi(coastFrom = storage.maxKmh))
    val ui: StateFlow<SessionUi> = _ui
    private val _result = MutableStateFlow<ResultUi?>(null)
    val result: StateFlow<ResultUi?> = _result
    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log
    private val _voiceOn = MutableStateFlow(storage.voice)
    val voiceOn: StateFlow<Boolean> = _voiceOn

    private var connJob: Job? = null
    private var monitorJob: Job? = null
    private var demoGpsJob: Job? = null
    private var link: Closeable? = null
    private var obd: ObdSession? = null
    private var sampler: Sampler? = null
    private var sim: CarSimulator? = null
    private var session: Session? = null
    private var current: Recording? = null
    private var nextRecId = 1

    private val clock: () -> Long = SystemClock::elapsedRealtimeNanos

    init {
        viewModelScope.launch {
            while (isActive) {
                _gps.value = sensors.fix()
                delay(500)
            }
        }
    }

    private fun log(s: String) {
        val stamp = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date())
        _log.update { (it + "$stamp $s").takeLast(400) }
    }

    fun setVoice(on: Boolean) {
        storage.voice = on
        voice.enabled = on
        _voiceOn.value = on
    }

    fun startSensors(locationAllowed: Boolean) = sensors.start(locationAllowed)

    override fun onCleared() {
        sensors.stop()
        voice.shutdown()
        closeLink()
        super.onCleared()
    }

    // ================================================================= perfiles

    val selectedProfile: VehicleConfig?
        get() = _profiles.value.firstOrNull { it.id == _selected.value } ?: _profiles.value.firstOrNull()

    fun saveProfile(v: VehicleConfig) {
        val list = _profiles.value.toMutableList()
        val i = list.indexOfFirst { it.id == v.id }
        if (i >= 0) list[i] = v else list += v
        storage.saveProfiles(list)
        _profiles.value = list
        selectProfile(v.id)
    }

    fun deleteProfile(id: String) {
        val list = _profiles.value.filter { it.id != id }
        storage.saveProfiles(list)
        _profiles.value = list
        if (_selected.value == id) selectProfile(list.firstOrNull()?.id)
    }

    fun selectProfile(id: String?) {
        storage.selectedProfile = id
        _selected.value = id
    }

    fun newProfileId() = "v" + UUID.randomUUID().toString().take(8)

    // ================================================================= conexión

    @SuppressLint("MissingPermission")
    fun pairedDevices(): List<BtDevice> = try {
        val mgr = getApplication<Application>().getSystemService(BluetoothManager::class.java)
        mgr?.adapter?.bondedDevices.orEmpty()
            .map { BtDevice(it.name ?: it.address, it.address) }
            .sortedByDescending { d -> OBD_HINTS.any { d.name.contains(it, ignoreCase = true) } }
    } catch (e: SecurityException) {
        emptyList()
    }

    fun isBluetoothEnabled(): Boolean = try {
        getApplication<Application>().getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true
    } catch (e: SecurityException) {
        false
    }

    val lastDevice get() = storage.lastDevice
    val wifiHost get() = storage.wifiHost

    /** Transporte abierto: flujos de entrada/salida y cómo cerrarlo. */
    private class Transport(val name: String, val input: InputStream, val output: OutputStream, val closer: Closeable)

    @SuppressLint("MissingPermission")
    fun connectBluetooth(address: String) {
        storage.lastDevice = address
        connect {
            val mgr = getApplication<Application>().getSystemService(BluetoothManager::class.java)
            val adapter = mgr?.adapter ?: throw IOException("Este móvil no tiene Bluetooth")
            val device = adapter.getRemoteDevice(address)
            val s = openSocket(device, it)
            Transport(device.name ?: address, s.inputStream, s.outputStream, s)
        }
    }

    fun connectWifi(hostPort: String) {
        storage.wifiHost = hostPort
        connect {
            val host = hostPort.substringBefore(':').trim()
            val port = hostPort.substringAfter(':', "35000").trim().toIntOrNull() ?: 35000
            val s = Socket()
            s.tcpNoDelay = true
            s.connect(InetSocketAddress(host, port), 5000)
            Transport("Wi-Fi $host:$port", s.getInputStream(), s.getOutputStream(), s)
        }
    }

    fun startDemo() {
        val car = SimCar()
        val simulator = CarSimulator(car, seed = (System.nanoTime() % 1000).toInt())
        val elm = FakeElm(simulator, can = true, virtualTime = false, realClockNs = clock)
        // Perfil del coche simulado
        if (_profiles.value.none { it.id == DEMO_ID }) {
            saveProfile(
                VehicleConfig(
                    id = DEMO_ID, name = "Coche de demostración", massKg = car.massKg, tire = TireSize(205, 55, 16),
                    fuel = Fuel.GASOLINA, turbo = true, ratedPowerCv = 150.0, ratedTorqueNm = 235.0, redlineRpm = 6200.0,
                ),
            )
        } else {
            selectProfile(DEMO_ID)
        }
        connect(demo = true) {
            Transport("Simulador", elm.input, elm.output, Closeable { })
        }
        sim = simulator
        sensors.simulated = true
        demoGpsJob?.cancel()
        demoGpsJob = viewModelScope.launch {
            while (isActive) {
                delay(1000)
                val l = Location("demo").apply {
                    speed = simulator.v.toFloat()
                    bearing = simulator.heading.toFloat()
                    accuracy = 4f
                    altitude = 120.0
                    time = System.currentTimeMillis()
                    elapsedRealtimeNanos = clock()
                    if (Build.VERSION.SDK_INT >= 26) speedAccuracyMetersPerSecond = 0.2f
                }
                sensors.onLocation(l)
            }
        }
    }

    private fun connect(demo: Boolean = false, open: suspend (attempt: Int) -> Transport) {
        disconnect()
        if (!demo) {
            sensors.simulated = false
            sim = null
        }
        connJob = viewModelScope.launch(Dispatchers.IO) {
            var attempt = 0
            while (isActive) {
                try {
                    _conn.value = Conn.Connecting(if (attempt == 0) "Conectando…" else "Reintentando ($attempt/3)…")
                    val t = open(attempt)
                    link = t.closer
                    delay(400)
                    val io = ElmIo(t.input, t.output, clock, ::log)
                    val obdSession = ObdSession(io, ::log)
                    val info = obdSession.initialize { step -> _conn.value = Conn.Connecting(step) }
                    io.verbose = false
                    obd = obdSession
                    attempt = 0
                    log("Conectado: ${info.protocol} · rpm ${"%.1f".format(info.rpmRateHz)} Hz")
                    _conn.value = Conn.Connected(t.name, info, demo)
                    this@DynoViewModel.session?.link = info
                    runSampler(obdSession)
                    // El bucle solo termina por error o cancelación
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("Error: ${e.message}")
                    obd = null
                    if (current != null) withContext(Dispatchers.Main) { stopRecording(keep = true, reason = "se cortó la conexión") }
                    closeLink()
                    attempt++
                    if (e is EcuSilentException || attempt > 3) {
                        _conn.value = Conn.Error(friendlyError(e))
                        break
                    }
                    delay(1500)
                }
            }
        }
    }

    private suspend fun runSampler(o: ObdSession) {
        val veh = session?.vehicle ?: selectedProfile ?: VehicleConfig()
        val s = Sampler(o, veh, clock, session?.let { t0Of(it) } ?: clock(), ::log)
        s.onLive = { _live.value = it }
        s.target = current
        s.mode = modeFor(current?.kind)
        sampler = s
        s.loop()
    }

    private val t0Map = HashMap<String, Long>()
    private fun t0Of(s: Session) = t0Map.getOrPut(s.id) { clock() }

    private fun friendlyError(e: Exception): String {
        val m = e.message.orEmpty().lowercase()
        return when {
            e is EcuSilentException -> e.message ?: "La centralita no responde"
            "broken pipe" in m || "reset" in m || "closed" in m || "socket" in m ->
                "Se cortó la conexión con el adaptador. Desenchúfalo 10 s, cierra otras apps OBD y vuelve a conectar."
            "timeout" in m || "timed out" in m -> "El adaptador no contesta. ¿Está enchufado y con el contacto puesto?"
            else -> e.message ?: "Error de conexión"
        }
    }

    @SuppressLint("MissingPermission")
    private fun openSocket(device: BluetoothDevice, rotate: Int): BluetoothSocket {
        try {
            getApplication<Application>().getSystemService(BluetoothManager::class.java)?.adapter?.cancelDiscovery()
        } catch (_: SecurityException) {
        }
        val attempts: List<Pair<String, () -> BluetoothSocket>> = listOf(
            "SPP seguro" to { device.createRfcommSocketToServiceRecord(SPP_UUID) },
            "SPP inseguro" to { device.createInsecureRfcommSocketToServiceRecord(SPP_UUID) },
            "canal 1" to {
                device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType).invoke(device, 1) as BluetoothSocket
            },
        )
        var last: Exception? = null
        for (k in attempts.indices) {
            val (label, make) = attempts[(k + rotate) % attempts.size]
            var s: BluetoothSocket? = null
            try {
                s = make()
                s.connect()
                log("Socket abierto ($label)")
                return s
            } catch (e: Exception) {
                log("Fallo $label: ${e.message}")
                last = e
                try {
                    s?.close()
                } catch (_: IOException) {
                }
            }
        }
        throw IOException("No se pudo abrir el enlace Bluetooth (${last?.message ?: "?"})")
    }

    private fun closeLink() {
        try {
            link?.close()
        } catch (_: Exception) {
        }
        link = null
    }

    fun disconnect() {
        if (current != null) stopRecording(keep = true, reason = null)
        sim = null
        sensors.simulated = false
        connJob?.cancel()
        connJob = null
        demoGpsJob?.cancel()
        demoGpsJob = null
        sampler = null
        obd = null
        closeLink()
        _conn.value = Conn.Idle
        _live.value = LiveValues()
    }

    /** Ejecuta comandos sueltos (códigos de avería…) con el muestreo en pausa. */
    private suspend fun <T> exclusive(block: suspend (ObdSession) -> T): T? {
        val o = obd ?: return null
        val s = sampler ?: return null
        return withContext(Dispatchers.IO) {
            s.paused = true
            try {
                var waited = 0
                while (!s.idle && waited < 4000) {
                    delay(20)
                    waited += 20
                }
                block(o)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                log("Error: ${e.message}")
                null
            } finally {
                s.paused = false
            }
        }
    }

    // ================================================================= sesión

    fun startSession(): Boolean {
        val veh = selectedProfile ?: return false
        val now = System.currentTimeMillis()
        val id = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date(now))
        val s = Session(id, now, veh)
        s.appVersion = BuildInfo.VERSION
        s.phone = "${Build.MANUFACTURER} ${Build.MODEL} (Android ${Build.VERSION.RELEASE})"
        (conn.value as? Conn.Connected)?.let { s.link = it.info }
        session = s
        nextRecId = 1
        val t0 = t0Of(s)
        sensors.t0Ns = t0
        sampler?.t0Ns = t0
        _result.value = null
        val redline = veh.redlineRpm.roundToInt()
        _ui.value = SessionUi(
            active = true,
            step = Step.PREP,
            gear = 3,
            rpmStart = if (veh.fuel == Fuel.DIESEL) 1300 else 1500,
            rpmEnd = ((redline - 300) / 100) * 100,
            coastFrom = storage.maxKmh,
            coastTo = 30,
            roadLength = storage.roadLengthM,
            extraKg = veh.extraKg,
            autoRearm = true,
        )
        readDtcs()
        return true
    }

    fun leaveSession() {
        if (current != null) stopRecording(keep = true, reason = null)
        session?.let { if (it.recordings.isNotEmpty()) saveCurrent(null) }
        session = null
        _ui.value = SessionUi()
    }

    fun goTo(step: Step) {
        if (current != null) stopRecording(keep = true, reason = null)
        _ui.update { it.copy(step = step, status = "", hot = false) }
        if (step == Step.AMBIENT) fillAmbient()
        if (step == Step.COAST) applyCoastPlan()
    }

    fun setChecklist(key: String, value: Boolean) = _ui.update { it.copy(checklist = it.checklist + (key to value)) }
    fun setGear(g: Int) = _ui.update { it.copy(gear = g) }
    fun setRpmRange(start: Int, end: Int) = _ui.update { it.copy(rpmStart = start, rpmEnd = end) }
    fun setCoast(from: Int, to: Int) {
        storage.maxKmh = from
        _ui.update { it.copy(coastFrom = from, coastTo = to) }
        applyCoastPlan()
    }

    fun setCoastTo(to: Int) = _ui.update { it.copy(coastTo = to) }

    fun setRoadLength(m: Int) {
        storage.roadLengthM = m
        _ui.update { it.copy(roadLength = m) }
        applyCoastPlan()
    }

    private fun planVehicle(): VehicleConfig = session?.vehicle ?: selectedProfile ?: VehicleConfig()

    /** Deceleración que cabe en la recta del usuario. */
    fun coastPlan(): RoadPlanner.CoastPlan {
        val u = _ui.value
        return RoadPlanner.planCoast(planVehicle(), u.coastFrom.toDouble(), u.roadLength.toDouble())
    }

    private fun applyCoastPlan() {
        val p = coastPlan()
        _ui.update { it.copy(coastTo = p.toKmh.roundToInt()) }
    }

    /** Tirón que cabe en la recta y no pasa de la velocidad máxima (null sin calibrar la marcha). */
    fun pullPlan(): RoadPlanner.PullPlan? {
        val u = _ui.value
        val cal = u.cals.firstOrNull { it.gear == u.gear } ?: return null
        return RoadPlanner.planPull(planVehicle(), cal.kMsPerRpm, u.rpmStart.toDouble(), u.rpmEnd.toDouble(), u.coastFrom.toDouble(), u.roadLength.toDouble())
    }

    fun setAutoRearm(on: Boolean) = _ui.update { it.copy(autoRearm = on) }

    fun setAmbient(a: Ambient, extraKg: Double) {
        _ui.update { it.copy(ambient = a, extraKg = extraKg) }
        session?.let {
            it.ambient = a
            it.vehicle = it.vehicle.copy(extraKg = extraKg)
        }
    }

    private fun fillAmbient() {
        val s = session ?: return
        if (s.ambient.tempSource != Source.DEFAULT && s.ambient.pressureSource != Source.DEFAULT) {
            _ui.update { it.copy(ambient = s.ambient) }
            return
        }
        val l = _live.value
        val amb = l[ObdPid.AMBIENT]
        val iat = l[ObdPid.IAT]
        val coolant = l[ObdPid.COOLANT]
        val (t, ts) = when {
            amb != null -> amb to Source.OBD
            iat != null && coolant != null && coolant < 45 -> iat to Source.IAT
            else -> 20.0 to Source.DEFAULT
        }
        val phone = sensors.pressureHpa
        val baro = l[ObdPid.BARO]
        val (p, ps) = when {
            phone != null -> phone to Source.PHONE
            baro != null -> baro * 10 to Source.OBD
            else -> 1013.25 to Source.DEFAULT
        }
        val a = Ambient(t, p, s.ambient.humidityPct, ts, ps)
        s.ambient = a
        _ui.update { it.copy(ambient = a) }
    }

    fun readDtcs() {
        viewModelScope.launch {
            _ui.update { it.copy(readingDtcs = true) }
            val r = exclusive { o -> o.readDtcs() to o.readDtcs(pending = true) }
            val (d, p) = r ?: (null to null)
            session?.let {
                it.dtcs = d.orEmpty()
                it.pendingDtcs = p.orEmpty()
            }
            _ui.update { it.copy(dtcs = d, pendingDtcs = p, readingDtcs = false) }
        }
    }

    // ================================================================= grabaciones

    private fun modeFor(kind: RunKind?) = when (kind) {
        RunKind.SPEED_CAL -> SampleMode.CRUISE
        RunKind.COASTDOWN -> SampleMode.COAST
        RunKind.PULL -> SampleMode.POWER
        RunKind.DIAG_PULL -> SampleMode.DIAG
        else -> SampleMode.MONITOR
    }

    private fun nowT(): Double = session?.let { (clock() - t0Of(it)) / 1e9 } ?: 0.0

    fun startRecording(kind: RunKind) {
        val s = session ?: return
        if (current != null) stopRecording(keep = true, reason = null)
        if (obd == null) {
            _ui.update { it.copy(status = "Conecta el OBD primero") }
            return
        }
        val ui = _ui.value
        val rec = Recording(nextRecId++, kind, nowT(), ui.gear)
        s.recordings += rec
        current = rec
        activeSampler()?.let {
            it.mode = modeFor(kind)
            it.target = rec
        }
        sensors.target = rec
        _ui.update { it.copy(recordingKind = kind, hot = false) }
        sim?.let { sm ->
            viewModelScope.launch {
                delay(1500)
                sm.start(
                    when (kind) {
                        RunKind.SPEED_CAL -> Maneuver.Cruise(ui.gear.coerceIn(1, 6), 60.0)
                        RunKind.COASTDOWN -> Maneuver.Coast(ui.coastFrom + 8.0, ui.coastTo - 5.0)
                        RunKind.PULL, RunKind.DIAG_PULL -> Maneuver.Pull(ui.gear.coerceIn(1, 6), ui.rpmStart.toDouble(), ui.rpmEnd.toDouble())
                        RunKind.CHECK -> Maneuver.Idle
                    },
                )
            }
        }
        monitorJob?.cancel()
        monitorJob = viewModelScope.launch {
            when (kind) {
                RunKind.SPEED_CAL -> monitorCalibration(rec)
                RunKind.COASTDOWN -> monitorCoast(rec)
                RunKind.PULL, RunKind.DIAG_PULL -> monitorPull(rec)
                RunKind.CHECK -> {}
            }
        }
    }

    private fun activeSampler(): Sampler? = sampler

    fun stopRecording(keep: Boolean, reason: String?) {
        val rec = current ?: return
        current = null
        rec.endT = nowT()
        activeSampler()?.let {
            it.target = null
            it.mode = SampleMode.MONITOR
        }
        sensors.target = null
        monitorJob?.cancel()
        monitorJob = null
        if (!keep) session?.recordings?.remove(rec)
        _ui.update { it.copy(recordingKind = null, hot = false, status = reason ?: it.status) }
        if (keep) saveCurrent(null)
    }

    fun cancelRecording() {
        stopRecording(keep = false, reason = "Cancelado")
        voice.say("Cancelado")
    }

    private fun liveSpeedKmh(): Double? {
        val g = _gps.value
        if (g != null && g.ageS < 2.5 && g.accuracyM < 25) return g.speedMs * 3.6
        return _live.value.speed
    }

    private suspend fun monitorCalibration(rec: Recording) {
        val gear = _ui.value.gear
        voice.say("Calibración en $gear. Mantén una velocidad constante.")
        val start = SystemClock.elapsedRealtime()
        while (true) {
            delay(700)
            val elapsed = (SystemClock.elapsedRealtime() - start) / 1000
            val cal = withContext(Dispatchers.Default) { Analysis.calibrate(rec) }
            val hasGps = rec.has(com.eneko.dyno.core.model.Ch.GPS_SPEED)
            val v = liveSpeedKmh()
            if (cal != null && cal.windowS >= 6 && (cal.source == "GPS" || elapsed > 25)) {
                stopRecording(keep = true, reason = null)
                _ui.update { u ->
                    u.copy(
                        cals = u.cals.filter { it.gear != cal.gear } + cal,
                        status = "Calibrada la ${cal.gear ?: gear}ª: %.2f km/h cada 1000 rpm (%s)".format(cal.kmhPer1000, cal.source),
                    )
                }
                // El final del tirón se adapta a la velocidad máxima y a la recta disponible.
                val plan = pullPlan()
                if (plan != null && plan.rpmTo < _ui.value.rpmEnd) {
                    _ui.update { it.copy(rpmEnd = plan.rpmTo.roundToInt()) }
                    voice.say("Calibración hecha. Por ${plan.limitedBy}, el tirón terminará a ${plan.rpmTo.roundToInt()} vueltas, a ${plan.kmhTo.roundToInt()} por hora.")
                } else {
                    val top = cal.kmhPer1000 * _ui.value.rpmEnd / 1000
                    voice.say("Calibración hecha. A ${_ui.value.rpmEnd} vueltas irás a ${top.roundToInt()} kilómetros por hora.")
                }
                return
            }
            _ui.update {
                it.copy(
                    status = buildString {
                        append("Mantén ${v?.let { "${it.roundToInt()} km/h" } ?: "la velocidad"} constante en $gear.ª… ${elapsed} s")
                        if (!hasGps) append(" · sin GPS (se usará la velocidad OBD)")
                    },
                    hot = true,
                )
            }
            if (elapsed > 90) {
                stopRecording(keep = true, reason = "No se consiguió un tramo estable de 6 s. Inténtalo con el acelerador más quieto.")
                voice.say("No he podido calibrar. Inténtalo otra vez.")
                return
            }
        }
    }

    private suspend fun monitorCoast(rec: Recording) {
        val from = _ui.value.coastFrom
        val to = _ui.value.coastTo
        voice.say("Acelera hasta $from y pon punto muerto.")
        var reached = false
        var saidStop = false
        val start = SystemClock.elapsedRealtime()
        while (true) {
            delay(500)
            val v = liveSpeedKmh() ?: 0.0
            val rpm = _live.value.rpm ?: 0.0
            if (!reached && v >= from - 2) {
                reached = true
                voice.say("Punto muerto. Suelta todo.")
            }
            if (reached && rpm > 1700) {
                _ui.update { it.copy(status = "Las rpm suben: ¿has metido marcha? Tiene que ser en punto muerto.", hot = true) }
            } else {
                _ui.update {
                    it.copy(
                        status = if (!reached) "Acelera hasta $from km/h (ahora ${v.roundToInt()})" else "En punto muerto, sin frenar… ${v.roundToInt()} km/h → $to",
                        hot = reached,
                    )
                }
            }
            if (reached && v <= to && !saidStop) {
                saidStop = true
                val runs = withContext(Dispatchers.Default) {
                    Analysis.coastRuns(rec, _ui.value.cals.mapNotNull { it.obdSpeedFactor }.firstOrNull())
                }
                val best = runs.maxByOrNull { it.vFromKmh - it.vToKmh }
                stopRecording(keep = true, reason = null)
                if (best != null) {
                    _ui.update { u -> u.copy(coasts = u.coasts + best, status = "Deceleración registrada: ${best.vFromKmh.roundToInt()} → ${best.vToKmh.roundToInt()} km/h") }
                    val n = _ui.value.coasts.size
                    voice.say(if (n % 2 == 1) "Registrada. Ahora repite en sentido contrario." else "Registrada. Ya tienes las dos.")
                } else {
                    _ui.update { it.copy(status = "No se ha detectado una deceleración válida (¿freno o marcha metida?). Repite.") }
                    voice.say("No ha valido. Repite sin frenar y en punto muerto.")
                }
                return
            }
            if ((SystemClock.elapsedRealtime() - start) > 240_000) {
                stopRecording(keep = true, reason = "Tiempo agotado")
                return
            }
        }
    }

    private suspend fun monitorPull(rec: Recording) {
        val ui0 = _ui.value
        val diag = rec.kind == RunKind.DIAG_PULL
        val cal = ui0.cals.firstOrNull { it.gear == ui0.gear }
        val n = _ui.value.pulls.count { !it.diag } + 1
        voice.say(
            if (diag) "Tirón de diagnóstico. En ${ui0.gear}, a fondo cuando quieras."
            else "Tirón $n. En ${ui0.gear}, desde ${ui0.rpmStart} vueltas, a fondo cuando quieras.",
        )
        var saidRelease = false
        var saidSpeed = false
        var measuring = false
        val start = SystemClock.elapsedRealtime()
        val maxKmh = storage.maxKmh
        while (true) {
            delay(250)
            val l = _live.value
            val rpm = l.rpm ?: 0.0
            val v = liveSpeedKmh() ?: 0.0
            if (!saidRelease && rpm >= ui0.rpmEnd - 150) {
                saidRelease = true
                voice.say("Suelta")
            }
            if (!saidSpeed && v > maxKmh) {
                saidSpeed = true
                voice.say("Velocidad máxima. Suelta.")
            }
            val seg = withContext(Dispatchers.Default) { PullDetector.segments(rec).firstOrNull() }
            val lastT = rec.channels[ObdPid.RPM.key]?.last()?.first ?: 0.0
            if (seg != null && lastT - seg.tEnd > 1.0 && (rpm < seg.rpmEnd - 300 || lastT - seg.tEnd > 2.5)) {
                stopRecording(keep = true, reason = null)
                quickResult(rec, diag)
                return
            }
            val rising = rpm > ui0.rpmStart + 300 && !saidRelease
            if (rising != measuring) measuring = rising
            _ui.update {
                it.copy(
                    status = when {
                        measuring -> "Midiendo… ${rpm.roundToInt()} rpm · ${v.roundToInt()} km/h"
                        else -> "Esperando el tirón: ${ui0.gear}.ª a ~${ui0.rpmStart} rpm" +
                            (cal?.let { c -> " (${(c.kmhPer1000 * ui0.rpmStart / 1000).roundToInt()} km/h)" } ?: "") + " y a fondo"
                    },
                    hot = measuring,
                )
            }
            if (SystemClock.elapsedRealtime() - start > 180_000) {
                stopRecording(keep = false, reason = "No se detectó ningún tirón en 3 minutos")
                return
            }
        }
    }

    private suspend fun quickResult(rec: Recording, diag: Boolean) {
        val s = session ?: return
        val res = withContext(Dispatchers.Default) { Analysis.analyze(s) }
        val p = res.pulls.firstOrNull { it.recId == rec.id }
        val q = if (p == null) {
            PullQuick(rec.id, false, null, null, null, null, "no se ha podido calcular (¿muy corto o sin velocidad?)", diag)
        } else {
            val cv = Units.kwToCv(p.peakEngineKw) * res.cfDin
            PullQuick(rec.id, p.valid || diag, cv, p.rpm.first(), p.rpm.last(), p.direction, p.excluded ?: p.warnings.joinToString(), diag)
        }
        // Al recalcular, los tirones anteriores pueden cambiar de sentido asignado o de validez: se actualizan todos.
        val updated = _ui.value.pulls.map { old ->
            val pp = res.pulls.firstOrNull { it.recId == old.recId }
            if (pp == null) old else old.copy(
                cv = Units.kwToCv(pp.peakEngineKw) * res.cfDin, direction = pp.direction,
                ok = pp.valid || old.diag, note = pp.excluded ?: pp.warnings.joinToString(),
            )
        } + q
        _ui.update { it.copy(pulls = updated, status = if (q.cv != null) "Tirón: ${q.cv.roundToInt()} CV" else "Tirón no válido: ${q.note}") }
        voice.say(
            when {
                q.cv == null -> "No ha valido."
                !q.ok -> "${q.cv.roundToInt()} caballos, pero no vale: ${q.note}"
                diag -> "Diagnóstico registrado."
                else -> "${q.cv.roundToInt()} caballos."
            },
        )
        if (!diag && _ui.value.autoRearm && _ui.value.step == Step.PULLS) {
            delay(2500)
            if (current == null && _ui.value.step == Step.PULLS && session === s) {
                val n = updated.count { it.ok && !it.diag }
                voice.say(if (n % 2 == 1) "Da la vuelta y repite en sentido contrario." else "Listo para el siguiente.", flush = false)
                startRecording(RunKind.PULL)
            }
        }
    }

    // ================================================================= resultados

    fun finish() {
        val s = session ?: return
        if (current != null) stopRecording(keep = true, reason = null)
        _ui.update { it.copy(analyzing = true) }
        viewModelScope.launch {
            val r = withContext(Dispatchers.Default) { Analysis.analyze(s) }
            val text = TextReport.build(s, r)
            _result.value = ResultUi(s, r, text)
            saveCurrent(r)
            _ui.update { it.copy(analyzing = false) }
            if (r.hasPower) voice.say("Resultado: ${r.peakCvDin.roundToInt()} caballos a ${r.peakRpm.roundToInt()} vueltas.")
        }
    }

    private fun saveCurrent(r: DynoResult?) {
        val s = session ?: _result.value?.session ?: return
        viewModelScope.launch(Dispatchers.IO) {
            val res = r ?: runCatching { Analysis.analyze(s) }.getOrNull()
            storage.saveSession(
                s,
                SessionMeta(
                    s.id, s.createdAtMs, s.vehicle.name,
                    res?.takeIf { it.hasPower }?.peakCvDin, res?.takeIf { it.hasPower }?.peakTorqueDin,
                    res?.pulls?.count { it.valid } ?: 0, res?.takeIf { it.hasPower }?.uncertaintyPct,
                ),
            )
            _sessions.value = storage.listSessions()
        }
    }

    fun openSession(id: String) {
        viewModelScope.launch {
            val s = withContext(Dispatchers.IO) { storage.loadSession(id) } ?: return@launch
            val r = withContext(Dispatchers.Default) { Analysis.analyze(s) }
            _result.value = ResultUi(s, r, TextReport.build(s, r))
        }
    }

    /** Recalcula con otros parámetros del coche (masa, rendimiento…) y lo guarda en la sesión. */
    fun reanalyze(v: VehicleConfig) {
        val cur = _result.value ?: return
        viewModelScope.launch {
            cur.session.vehicle = v
            val r = withContext(Dispatchers.Default) { Analysis.analyze(cur.session) }
            _result.value = ResultUi(cur.session, r, TextReport.build(cur.session, r))
            val s = cur.session
            withContext(Dispatchers.IO) {
                storage.saveSession(
                    s,
                    SessionMeta(s.id, s.createdAtMs, s.vehicle.name, r.takeIf { it.hasPower }?.peakCvDin, r.takeIf { it.hasPower }?.peakTorqueDin, r.pulls.count { it.valid }, r.takeIf { it.hasPower }?.uncertaintyPct),
                )
            }
            _sessions.value = storage.listSessions()
        }
    }

    fun closeResult() {
        _result.value = null
    }

    fun deleteSession(id: String) {
        storage.deleteSession(id)
        _sessions.value = storage.listSessions()
    }

    /** Escribe el informe y los datos en la caché para compartirlos. */
    fun exportFiles(r: ResultUi): List<File> {
        val dir = File(getApplication<Application>().cacheDir, "export").apply {
            deleteRecursively()
            mkdirs()
        }
        val base = "dyno-${r.session.id}"
        val txt = File(dir, "$base-informe.txt").apply { writeText(r.report) }
        val json = File(dir, "$base-datos.json").apply { writeText(r.session.toJsonText(pretty = false)) }
        return listOf(txt, json)
    }

    fun exportLog(): File {
        val f = File(getApplication<Application>().cacheDir, "dyno-registro.txt")
        f.writeText(_log.value.joinToString("\n"))
        return f
    }

    companion object {
        const val DEMO_ID = "demo"
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        private val OBD_HINTS = listOf("OBD", "ELM", "V-LINK", "VLINK", "VGATE", "ICAR", "KONNWEI", "VEEPEAK", "OBDLINK")
    }
}

package com.eneko.toledoobd

import android.annotation.SuppressLint
import android.app.Application
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.eneko.toledoobd.data.DemoSimulator
import com.eneko.toledoobd.data.DiagState
import com.eneko.toledoobd.data.Diagnostics
import com.eneko.toledoobd.data.EnginePreset
import com.eneko.toledoobd.data.FloatMode
import com.eneko.toledoobd.data.FuelSource
import com.eneko.toledoobd.data.Gearbox
import com.eneko.toledoobd.data.LiveData
import com.eneko.toledoobd.data.Settings
import com.eneko.toledoobd.data.TripStats
import com.eneko.toledoobd.data.Vehicle
import com.eneko.toledoobd.engine.EngineSnapshot
import com.eneko.toledoobd.engine.FillResult
import com.eneko.toledoobd.engine.FuelEngine
import com.eneko.toledoobd.engine.Precision
import com.eneko.toledoobd.engine.TankInfo
import com.eneko.toledoobd.engine.TelemetryEngine
import com.eneko.toledoobd.obd.EcuSilentException
import com.eneko.toledoobd.obd.PidCatalog
import com.eneko.toledoobd.obd.PidScheduler
import com.eneko.toledoobd.sensors.PhoneSensors
import com.eneko.toledoobd.obd.ElmIo
import com.eneko.toledoobd.obd.ObdSession
import com.eneko.toledoobd.obd.Pid
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import com.eneko.toledoobd.overlay.OverlayBus
import com.eneko.toledoobd.auto.ConsumoMessenger
import com.eneko.toledoobd.diag.ConnectionWatcher
import com.eneko.toledoobd.diag.EventLog
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

sealed interface ConnState {
    data object Idle : ConnState
    data class Connecting(val step: String) : ConnState
    data class Connected(val device: String, val protocol: String) : ConnState
    data class Error(val message: String) : ConnState
}

data class DashState(
    val conn: ConnState = ConnState.Idle,
    val demo: Boolean = false,
    val live: LiveData = LiveData(),
    val instLph: Float = 0f,
    /** null cuando el coche está parado (se muestra L/h). */
    val instL100: Float? = null,
    val trip: TripStats = TripStats(),
    val history: List<Float> = emptyList(),
    val gear: Int? = null,
    val fuelSource: FuelSource = FuelSource.NONE,
    val ecuResponding: Boolean = true,
    /** Lecturas completas (rpm + velocidad + consumo) por segundo. */
    val updateHz: Float = 0f,
    val powerCv: Float? = null,
    val torqueNm: Float? = null,
    /** Retención: el motor no gasta nada. */
    val cut: Boolean = false,
    val tank: TankInfo = TankInfo(),
    val precision: Precision = Precision(),
    val introKey: Int = 0,
)

sealed interface DtcState {
    data object Idle : DtcState
    data object Loading : DtcState
    data class Result(val codes: List<String>, val note: String? = null) : DtcState
    data class Failed(val message: String) : DtcState
}

/** Un sensor de la centralita con su último valor. */
data class SensorValue(val pid: Int, val name: String, val text: String, val ageS: Int)

data class BtDevice(val name: String, val address: String)

class DashboardViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = app.getSharedPreferences("toledo", Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(loadSettings())
    val settings: StateFlow<Settings> = _settings.asStateFlow()

    /** Motor de cálculo del coche elegido, y el del modo demo (no mezcla sus datos con los reales). */
    @Volatile private var engine = loadEngine(_settings.value)
    @Volatile private var demoEngine: TelemetryEngine? = null
    private val active get() = demoEngine ?: engine

    private val _state = MutableStateFlow(DashState().with(engine.snapshot(now())))
    val state: StateFlow<DashState> = _state.asStateFlow()

    private val _log = MutableStateFlow<List<String>>(emptyList())
    val log: StateFlow<List<String>> = _log.asStateFlow()

    private val _dtc = MutableStateFlow<DtcState>(DtcState.Idle)
    val dtc: StateFlow<DtcState> = _dtc.asStateFlow()

    private var job: Job? = null
    private var socket: BluetoothSocket? = null
    private var session: ObdSession? = null
    private val ioLock = Mutex()

    private var lastHistoryAt = 0L
    private var lastSaveAt = 0L
    private var lastPublishAt = 0L
    private var lastDiagAt = 0.0
    private var autoConnectTried = false
    private val csv = ArrayDeque<String>()
    @Volatile private var supportedInfo = "sin conexión OBD"

    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    private val messenger = ConsumoMessenger(app).also { it.start() }
    private val watcher = ConnectionWatcher(app).also {
        EventLog.init(app)
        it.start()
    }
    private val phone = PhoneSensors(
        app,
        onSpeed = { v, sd, t -> if (demoEngine == null) engine.onGps(v, sd, t) },
        onAltitude = { m, t -> if (demoEngine == null) engine.onGpsAltitude(m, t) },
        onPressure = { p, t -> if (demoEngine == null) engine.onPhonePressure(p, t) },
    )

    private val sensorValues = java.util.concurrent.ConcurrentHashMap<Int, Pair<Double, Double>>()
    private val _sensors = MutableStateFlow<List<SensorValue>>(emptyList())
    val sensors: StateFlow<List<SensorValue>> = _sensors.asStateFlow()
    @Volatile private var sensorsOpen = false

    private var lastConnKey: String? = null
    private var lastBeatAt = 0L

    init {
        // La ventana pequeña superpuesta y Android Auto leen de aquí cuando la app está en segundo plano.
        viewModelScope.launch {
            combine(_state, _settings) { s, st -> s to st }.collect {
                OverlayBus.data.value = it
                messenger.update(it.first, it.second)
                trackConnection(it.first)
            }
        }
    }

    private fun log(msg: String) {
        val line = "${timeFmt.format(Date())}  $msg"
        _log.update { (it + line).takeLast(250) }
        // Las preguntas y respuestas al ELM327 no van al registro de conexiones: lo llenaban sin aportar.
        if (!msg.startsWith("> ") && !msg.startsWith("< ")) EventLog.add("OBD", msg)
    }

    /** Registro de conexiones: cambios de estado del OBD y un "sigo vivo" cada 30 s con el voltaje. */
    private fun trackConnection(s: DashState) {
        val key = when (val c = s.conn) {
            ConnState.Idle -> "sin conectar"
            is ConnState.Connecting -> "conectando: ${c.step}"
            is ConnState.Connected -> "CONECTADO a ${c.device} (${c.protocol})"
            is ConnState.Error -> "ERROR: ${c.message}"
        } + if (s.conn is ConnState.Connected && !s.ecuResponding) " · la centralita NO RESPONDE" else ""
        if (key != lastConnKey) {
            lastConnKey = key
            EventLog.add("OBD", "Estado: $key")
        }
        val now = System.currentTimeMillis()
        if (s.conn is ConnState.Connected && now - lastBeatAt >= 30_000) {
            lastBeatAt = now
            EventLog.add("OBD", "Sigue conectado · %.1f lecturas/s · %s · %d rpm".format(
                s.updateHz, s.live.voltage?.let { "%.1f V".format(it) } ?: "voltaje ?", s.live.rpm.toInt(),
            ))
        }
    }

    /** Marca en el registro el momento del fallo, con lo que se sabe en ese instante. */
    fun markFailure() {
        val s = _state.value
        EventLog.add("MARCA", "######## FALLO MARCADO POR EL USUARIO ######## OBD: ${lastConnKey ?: "?"} · " +
            "%.1f lecturas/s · %s".format(s.updateHz, s.live.voltage?.let { "%.1f V".format(it) } ?: "voltaje ?"))
    }

    fun exportEvents(): File? = EventLog.exportTo(getApplication<Application>().cacheDir)
    fun clearEvents() = EventLog.clear()

    // ---------------------------------------------------------------- Bluetooth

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

    fun autoConnectIfPossible() {
        if (autoConnectTried) return
        autoConnectTried = true
        val last = _settings.value.lastDevice ?: return
        if (isBluetoothEnabled() && pairedDevices().any { it.address == last }) connect(last)
    }

    @SuppressLint("MissingPermission")
    fun connect(address: String) {
        stop()
        saveSettings(_settings.value.copy(lastDevice = address))
        job = viewModelScope.launch(Dispatchers.IO) {
            // Los ELM327 clon a veces cortan el enlace nada más conectar ("Broken pipe") o en marcha:
            // se reintenta solo, cambiando el tipo de socket en cada intento.
            var attempt = 0
            while (isActive) {
                var s: BluetoothSocket? = null
                try {
                    _state.update {
                        it.copy(conn = ConnState.Connecting(if (attempt == 0) "Conectando por Bluetooth…" else "Reintentando conexión ($attempt/$MAX_RETRIES)…"))
                    }
                    val mgr = getApplication<Application>().getSystemService(BluetoothManager::class.java)
                    val adapter = mgr?.adapter ?: throw IOException("Este móvil no tiene Bluetooth")
                    val device = adapter.getRemoteDevice(address)
                    val name = device.name ?: address
                    log("Conectando a $name ($address), intento ${attempt + 1}")
                    s = openSocket(device, attempt)
                    socket = s
                    delay(400) // algunos clones necesitan un momento antes del primer comando
                    val obd = ObdSession(ElmIo(s.inputStream, s.outputStream, ::log), ::log)
                    ioLock.withLock {
                        obd.initialize { step -> _state.update { it.copy(conn = ConnState.Connecting(step)) } }
                    }
                    session = obd
                    attempt = 0
                    val lambda = Pid.LAMBDA_ALL.firstOrNull { it in obd.supported }
                    val source = FuelEngine.source(obd.supported, lambda != null)
                    engine.source = source
                    withContext(Dispatchers.Main) { phone.start(_settings.value.gps) }
                    supportedInfo = "Protocolo ${obd.protocol} · PIDs soportados: " +
                        obd.supported.sorted().joinToString(" ") { "%02X".format(it) }
                    log("Protocolo: ${obd.protocol} · consumo: ${source.label}")
                    _state.update {
                        it.copy(
                            conn = ConnState.Connected(name, obd.protocol),
                            fuelSource = source,
                            introKey = it.introKey + 1,
                        )
                    }
                    pollLoop(obd, source, lambda)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    log("Error: ${e.message}")
                    attempt++
                    if (e is EcuSilentException || attempt > MAX_RETRIES) {
                        _state.update { it.copy(conn = ConnState.Error(friendlyError(e))) }
                        break
                    }
                } finally {
                    try {
                        s?.close()
                    } catch (_: IOException) {
                    }
                    if (socket === s) {
                        socket = null
                        session = null
                    }
                    withContext(NonCancellable) { saveEngine() }
                }
                delay(2000)
            }
        }
    }

    private fun friendlyError(e: Exception): String {
        val m = e.message.orEmpty().lowercase()
        return when {
            e is EcuSilentException -> e.message ?: "La centralita no responde"
            "broken pipe" in m || "reset" in m || "closed" in m || "socket" in m ->
                "Se cortó la conexión con el adaptador. Desenchúfalo 10 s del conector OBD, " +
                    "cierra otras apps OBD y vuelve a conectar."
            "timeout" in m || "timed out" in m -> "El adaptador no contesta. ¿Está enchufado y con el contacto puesto?"
            else -> e.message ?: "Error de conexión"
        }
    }

    @SuppressLint("MissingPermission")
    private fun openSocket(device: BluetoothDevice, rotate: Int = 0): BluetoothSocket {
        try {
            getApplication<Application>().getSystemService(BluetoothManager::class.java)?.adapter?.cancelDiscovery()
        } catch (_: SecurityException) {
        }
        val attempts: List<Pair<String, () -> BluetoothSocket>> = listOf(
            "SPP seguro" to { device.createRfcommSocketToServiceRecord(SPP_UUID) },
            "SPP inseguro" to { device.createInsecureRfcommSocketToServiceRecord(SPP_UUID) },
            "canal 1" to {
                device.javaClass.getMethod("createRfcommSocket", Int::class.javaPrimitiveType)
                    .invoke(device, 1) as BluetoothSocket
            },
        )
        var last: Exception? = null
        val order = attempts.indices.map { attempts[(it + rotate) % attempts.size] }
        for ((label, make) in order) {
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

    private suspend fun pollLoop(obd: ObdSession, source: FuelSource, lambda: Int?) {
        val sup = obd.supported
        val fuelPid = when (source) {
            FuelSource.FUEL_RATE -> listOf(Pid.FUEL_RATE, Pid.FUEL_RATE_GS, Pid.CYL_FUEL).first { it in sup }
            FuelSource.LAMBDA, FuelSource.MAF -> Pid.MAF
            FuelSource.LOAD -> Pid.LOAD
            FuelSource.NONE -> null
        }
        val sched = PidScheduler(sup, fuelPid, lambda.takeIf { source == FuelSource.LAMBDA })
        log("Sensores que se leen: " + sched.pids.filter { it > 0 }.joinToString { PidCatalog[it]?.name ?: "%02X".format(it) })
        sensorValues.clear()
        var rpmMisses = 0
        var lastGood = now()
        var lastRpm = 0.0
        var hz = 0f

        while (currentCoroutineContext().isActive) {
            val snap = engine.snapshot(now())
            sched.geared = snap.gear != null
            sched.stopped = snap.live.speed < 1f
            sched.showAll = sensorsOpen
            sched.diagnostic = _diag.value.active
            val pids = sched.next(now(), obd.batch)
            val t0 = now()
            val got: Map<Int, Double> = ioLock.withLock {
                if (pids[0] == Pid.VOLTAGE) {
                    obd.voltage()?.let { mapOf(Pid.VOLTAGE to it.toDouble()) }.orEmpty()
                } else {
                    obd.queryMany(pids).mapNotNull { (p, b) -> PidCatalog.decode(p, b)?.let { p to it } }.toMap()
                }
            }
            val t1 = now()
            // La centralita mide hacia la mitad del intervalo entre pregunta y respuesta.
            val t = (t0 + t1) / 2
            for (p in pids) sched.done(p, t1, p in got)
            for ((p, x) in got) {
                sensorValues[p] = x to t
                // Con dos fuentes de tensión manda la del adaptador; con varias lambdas, la primera.
                if (p == Pid.MODULE_VOLTAGE && sensorValues.containsKey(Pid.VOLTAGE)) continue
                if (p in Pid.LAMBDA_ALL && p != lambda) continue
                engine.onPid(p, x, t)
            }
            if (Pid.RPM in pids) {
                if (Pid.RPM in got) {
                    rpmMisses = 0
                    if (lastRpm > 0) {
                        val f = (1 / (t - lastRpm).coerceAtLeast(0.02)).toFloat()
                        hz = if (hz == 0f) f else hz + (f - hz) * 0.15f
                    }
                    lastRpm = t
                } else rpmMisses++
            }
            if (got.isNotEmpty() && Pid.VOLTAGE !in got) lastGood = t1
            // Con el tiempo de espera recortado la ECU ha dejado de contestar: volver al estándar.
            if (rpmMisses == 2 && obd.tunedTimeout) ioLock.withLock { obd.relaxTimeout() }
            val responding = rpmMisses < 4
            // Un corte corto en marcha no es que el coche se pare: se mantienen los últimos valores
            // y el motor de cálculo rellena el hueco cuando vuelven los datos.
            if (!responding && t1 - lastGood > SILENT_S) engine.silent()
            if (Pid.MAF in got || (Pid.MAF !in sup && Pid.RPM in got)) feedDiagnostics(t)
            if (Pid.RPM in got || !responding || SystemClock.elapsedRealtime() - lastPublishAt > 250) {
                _state.update { it.copy(ecuResponding = responding, updateHz = hz) }
                publish()
            }
            if (!responding) delay(800)
        }
    }

    private fun feedDiagnostics(t: Double) {
        val dt = (t - lastDiagAt).coerceIn(0.0, 5.0)
        lastDiagAt = t
        if (!_diag.value.active) return
        val live = active.snapshot(t).live
        _diag.update { Diagnostics.feed(it, live, dt.toFloat(), _settings.value.vehicle.cylVolumeL) }
    }

    // ---------------------------------------------------------------- Demo

    fun startDemo() {
        stop()
        val st = _settings.value
        val e = TelemetryEngine(st.engine, st.gearbox)
        demoEngine = e
        job = viewModelScope.launch {
            val sim = DemoSimulator(st.gearbox.kmhPer1000, st.vehicle.cylVolumeL, st.vehicle.idleRpm)
            _state.update {
                it.copy(
                    history = emptyList(),
                    conn = ConnState.Connected("Simulador", "Modo demostración"),
                    demo = true,
                    fuelSource = FuelSource.LOAD,
                    ecuResponding = true,
                    introKey = it.introKey + 1,
                )
            }
            sensorValues.clear()
            while (isActive) {
                delay(200)
                val d = sim.step(0.2f)
                val t = now()
                for ((p, x) in listOf(
                    Pid.SPEED to d.speed, Pid.RPM to d.rpm, Pid.MAP to d.mapKpa, Pid.IAT to d.intakeTemp, Pid.MAF to d.maf,
                    Pid.COOLANT to d.coolant, Pid.VOLTAGE to d.voltage, Pid.LOAD to d.load,
                )) if (x != null) {
                    sensorValues[p] = x.toDouble() to t
                    e.onPid(p, x.toDouble(), t)
                }
                feedDiagnostics(t)
                publish()
            }
        }
    }

    fun disconnect() {
        stop()
        _state.update { it.copy(conn = ConnState.Idle, live = LiveData(), instLph = 0f, instL100 = null, gear = null, powerCv = null, torqueNm = null, cut = false) }
    }

    private fun stop() {
        job?.cancel()
        job = null
        closeSocket()
        phone.stop()
        if (demoEngine != null) {
            // Lo del simulador no se mezcla con lo real.
            demoEngine = null
            _state.update { it.copy(demo = false, history = emptyList()).with(engine.snapshot(now())) }
        } else {
            saveEngine()
        }
    }

    private fun closeSocket() {
        try {
            socket?.close()
        } catch (_: IOException) {
        }
        socket = null
    }

    // ---------------------------------------------------------------- Cálculos

    private fun now() = SystemClock.elapsedRealtimeNanos() / 1e9

    private fun DashState.with(s: EngineSnapshot) = copy(
        live = s.live, instLph = s.lph, instL100 = s.l100, gear = s.gear, trip = s.trip,
        powerCv = s.powerCv, torqueNm = s.torqueNm, cut = s.cut, tank = s.tank, precision = s.precision,
    )

    /** Pasa a la pantalla el estado del motor de cálculo y, una vez por segundo, lo registra. */
    private fun publish() {
        val ms = SystemClock.elapsedRealtime()
        lastPublishAt = ms
        val s = active.snapshot(now())
        val tick = ms - lastHistoryAt >= 1000
        if (tick) lastHistoryAt = ms
        _state.update {
            it.with(s).copy(history = if (tick) (it.history + (s.l100 ?: Float.NaN)).takeLast(HISTORY_POINTS) else it.history)
        }
        if (ms - lastSaveAt > 15_000) {
            lastSaveAt = ms
            saveEngine()
        }
        if (tick) {
            if (sensorsOpen) publishSensors()
            logRow(s)
        }
    }

    private fun publishSensors() {
        val t = now()
        _sensors.value = sensorValues.entries.sortedBy { it.key }.mapNotNull { (pid, v) ->
            val i = PidCatalog[pid]
            when {
                pid == Pid.VOLTAGE -> SensorValue(pid, "Batería (adaptador)", "%.1f V".format(v.first), (t - v.second).toInt())
                i == null -> null
                else -> SensorValue(pid, i.name, "%.${i.decimals}f %s".format(v.first, i.unit).trim(), (t - v.second).toInt())
            }
        }
    }

    fun setSensorsOpen(open: Boolean) {
        sensorsOpen = open
        if (open) publishSensors()
    }

    private fun logRow(s: EngineSnapshot) {
        val l = s.live
        fun n(v: Number?, d: Int) = v?.let { "%.${d}f".format(Locale.US, it.toDouble()) } ?: ""
        val row = listOf(
            timeFmt.format(Date()), n(l.rpm, 0), n(l.speed, 1), n(l.load, 1), n(l.boostBar, 2), n(l.maf, 1), n(l.coolant, 0),
            n(s.lph, 2), n(s.l100, 1), s.gear?.toString() ?: "", n(l.intakeTemp, 0),
            n(l.maf?.takeIf { l.rpm > 300f }?.let { it * 1000f / (l.rpm / 30f) }, 0),
            n(com.eneko.toledoobd.data.FuelModel.airPerStrokeMg(l, _settings.value.vehicle.cylVolumeL), 0),
            n(sensorValues[Pid.SPEED]?.first, 0), n(l.mapKpa, 0), n(l.baroKpa, 1), n(s.powerCv, 0), if (s.cut) "1" else "0",
            n(s.trip.distanceKm, 3), n(s.trip.fuelL, 3),
        ).joinToString(",")
        synchronized(csv) {
            csv.addLast(row)
            while (csv.size > CSV_MAX_ROWS) csv.removeFirst()
        }
    }

    /** Escribe los datos registrados (hasta 2 h, 1 por segundo) en un CSV para compartir. */
    fun exportCsv(): File? {
        val rows = synchronized(csv) { csv.toList() }
        if (rows.isEmpty()) return null
        val f = File(getApplication<Application>().cacheDir, "toledo_obd_datos.csv")
        f.bufferedWriter().use { w ->
            val st = _settings.value
            w.appendLine("# ${st.vehicle.title} · motor: ${st.engine.label} · caja: ${st.gearbox.label} · " + _state.value.precision.let { "velocidad ×%.4f (%s) · consumo por zonas %s · carga retención %s".format(Locale.US, it.speedFactor, it.speedRef.label, it.fuelFactors.joinToString("/") { f -> "%.3f".format(Locale.US, f) }, it.zeroLoad) })
            w.appendLine("# ${supportedInfo}")
            w.appendLine("hora,rpm,kmh,carga_pct,turbo_bar,maf_gs,refrigerante_c,l_h,l_100km,marcha,admision_c,aire_maf_mg,aire_map_mg,kmh_centralita,colector_kpa,atmosfera_kpa,potencia_cv,retencion,km,litros")
            rows.forEach { w.appendLine(it) }
        }
        return f
    }

    fun relearnLoadOffset() = onEngine { relearnZero() }

    /** Aplica un cambio al motor de cálculo, lo guarda y refresca la pantalla. */
    private fun <T> onEngine(block: TelemetryEngine.() -> T): T {
        val r = active.block()
        saveEngine()
        _state.update { it.with(active.snapshot(now())) }
        return r
    }

    // ---------------------------------------------------------------- Diagnóstico

    private val _diag = MutableStateFlow(DiagState())
    val diag: StateFlow<DiagState> = _diag.asStateFlow()

    fun startDiagnostics() {
        _diag.value = Diagnostics.start(_state.value.live)
        log("Modo diagnóstico iniciado")
    }

    fun stopDiagnostics() {
        _diag.update { it.copy(active = false) }
    }

    fun resetTrip() {
        onEngine { resetTrip() }
        _state.update { it.copy(history = emptyList()) }
    }

    // ---------------------------------------------------------------- Averías

    fun readDtcs() {
        if (_state.value.demo) {
            _dtc.value = DtcState.Result(listOf("P0401"), "Ejemplo del modo demostración")
            return
        }
        val obd = session ?: run {
            _dtc.value = DtcState.Failed("Conéctate primero al adaptador OBD")
            return
        }
        _dtc.value = DtcState.Loading
        viewModelScope.launch(Dispatchers.IO) {
            _dtc.value = try {
                DtcState.Result(ioLock.withLock { obd.readDtcs() })
            } catch (e: Exception) {
                DtcState.Failed(e.message ?: "Error leyendo averías")
            }
        }
    }

    fun clearDtcs() {
        if (_state.value.demo) {
            _dtc.value = DtcState.Result(emptyList(), "Borrado (demo)")
            return
        }
        val obd = session ?: return
        _dtc.value = DtcState.Loading
        viewModelScope.launch(Dispatchers.IO) {
            _dtc.value = try {
                val ok = ioLock.withLock { obd.clearDtcs() }
                val codes = ioLock.withLock { obd.readDtcs() }
                DtcState.Result(codes, if (ok) "Memoria de averías borrada" else "La centralita no confirmó el borrado")
            } catch (e: Exception) {
                DtcState.Failed(e.message ?: "Error borrando averías")
            }
        }
    }

    // ---------------------------------------------------------------- Ajustes

    fun setEngine(e: EnginePreset) {
        if (e.vehicle != _settings.value.vehicle) setVehicle(e.vehicle)
        if (e == _settings.value.engine) return
        rebuildEngine(_settings.value.copy(engine = e))
        // Los factores de consumo dependen del motor elegido: se empieza a calibrar de nuevo.
        engine.clearFuelCalibration()
        saveEngine()
        if (demoEngine == null) publish()
    }

    fun setGearbox(g: Gearbox) = rebuildEngine(_settings.value.copy(gearbox = g))

    private fun rebuildEngine(s: Settings) {
        engine = TelemetryEngine(s.engine, s.gearbox, engine.source).apply { load(engine.save()) }
        saveSettings(s)
    }

    /**
     * Cambia de coche. Cada coche guarda su propio trayecto, calibración, cero de carga, motor
     * y caja, así que al cambiar se guarda lo del coche actual y se carga lo del nuevo.
     */
    fun setVehicle(v: Vehicle) {
        if (v == _settings.value.vehicle) return
        // Si hay una sesión abierta es del otro coche: se corta para no mezclar datos.
        stop()
        prefs.edit().putString("vehicle", v.name).apply()
        val s = loadSettings()
        _settings.value = s
        engine = loadEngine(s)
        _state.update { it.copy(conn = ConnState.Idle, history = emptyList()).with(engine.snapshot(now())) }
        log("Coche seleccionado: ${v.title}")
    }

    fun setFuelPrice(p: Float) = saveSettings(_settings.value.copy(fuelPrice = p.coerceIn(0.5f, 4f)))

    fun setFloatMode(m: FloatMode) = saveSettings(_settings.value.copy(floatMode = m))
    fun setAaMessage(on: Boolean) = saveSettings(_settings.value.copy(aaMessage = on))
    fun setOverlayScale(s: Float) = saveSettings(_settings.value.copy(overlayScale = s.coerceIn(0.6f, 1.6f)))

    fun setGps(on: Boolean) {
        saveSettings(_settings.value.copy(gps = on))
        if (_state.value.conn is ConnState.Connected && !_state.value.demo) phone.start(on)
    }

    fun setSpeedFactor(f: Float) = onEngine { setSpeedFactor(f.toDouble()) }
    fun clearSpeedCalibration() = onEngine { clearSpeedCalibration() }
    fun clearFuelCalibration() = onEngine { clearFuelCalibration() }

    /** Ajusta la velocidad/distancia con los km reales (cuentakilómetros o mapa) del trayecto actual. */
    fun calibrateDistance(realKm: Float): Boolean = onEngine { calibrateDistance(realKm.toDouble()) }

    fun refuel(litres: Float, odo: Float?, full: Boolean): FillResult =
        onEngine { refuel(litres.toDouble(), odo?.toDouble(), full, System.currentTimeMillis()) }.also { log("Repostaje: ${it.message}") }

    private fun currentVehicle(): Vehicle =
        Vehicle.entries.firstOrNull { it.name == prefs.getString("vehicle", null) } ?: Vehicle.TOLEDO

    /** Clave de ajustes propia de cada coche. El Toledo usa las claves de siempre (compatibles). */
    private fun vk(v: Vehicle, name: String) = if (v == Vehicle.TOLEDO) name else "${v.name}_$name"

    private fun loadSettings(): Settings {
        val v = currentVehicle()
        return Settings(
            engine = EnginePreset.of(v).firstOrNull { it.name == prefs.getString(vk(v, "engineName"), null) }
                ?: EnginePreset.defaultFor(v),
            gearbox = Gearbox.of(v).firstOrNull { it.name == prefs.getString(vk(v, "gearbox"), null) }
                ?: Gearbox.defaultFor(v),
            fuelPrice = prefs.getFloat("fuelPrice", 1.55f),
            lastDevice = prefs.getString("lastDevice", null),
            gps = prefs.getBoolean("gps", false),
            floatMode = FloatMode.entries.firstOrNull { it.name == prefs.getString("floatMode", null) } ?: FloatMode.BOTH,
            overlayScale = prefs.getFloat("overlayScale", 1f),
            aaMessage = prefs.getBoolean("aaMessage", false),
        )
    }

    private fun saveSettings(s: Settings) {
        _settings.value = s
        val v = s.vehicle
        prefs.edit()
            .putString("vehicle", v.name)
            .putString(vk(v, "engineName"), s.engine.name)
            .putString(vk(v, "gearbox"), s.gearbox.name)
            .putFloat("fuelPrice", s.fuelPrice)
            .putString("lastDevice", s.lastDevice)
            .putBoolean("gps", s.gps)
            .putString("floatMode", s.floatMode.name)
            .putFloat("overlayScale", s.overlayScale)
            .putBoolean("aaMessage", s.aaMessage)
            .apply()
    }

    private fun loadEngine(s: Settings): TelemetryEngine {
        val v = s.vehicle
        val e = TelemetryEngine(s.engine, s.gearbox)
        val saved = prefs.getString(vk(v, "engineState"), null)
        if (saved != null) e.load(saved)
        else {
            // Primera vez con la 3.0: se aprovecha lo calibrado y el trayecto de las versiones 2.x.
            fun f(k: String, d: Float) = prefs.getFloat(vk(v, k), d).toDouble()
            e.migrate(
                speedFactor = f("speedFactor", 1f), calibration = f("calibration", 1f), zero = f("loadOffset", -1f).takeIf { it >= 0 },
                km = f("tripKm", 0f), litres = f("tripFuel", 0f), timeS = f("tripTime", 0f),
                maxSpeed = f("tripMax", 0f), maxBoost = f("tripMaxBoost", 0f), maxRpm = f("tripMaxRpm", 0f),
            )
        }
        return e
    }

    private fun saveEngine() {
        if (demoEngine != null) return
        // El coche sale del propio motor de cálculo: así nunca se guarda lo de un coche en el otro.
        val e = engine
        prefs.edit().putString(vk(e.vehicle, "engineState"), e.save()).apply()
    }

    override fun onCleared() {
        stop()
        // Sin panel no hay datos: que Android Auto y la ventana pequeña no enseñen valores viejos.
        OverlayBus.data.value = null
        messenger.stop()
        watcher.stop()
        EventLog.add("INFO", "App cerrada")
        super.onCleared()
    }

    companion object {
        private val SPP_UUID: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        const val HISTORY_POINTS = 120
        private const val CSV_MAX_ROWS = 7200
        private const val MAX_RETRIES = 3
        // Una reconexión por línea K (ATZ + búsqueda de protocolo + ajuste de tiempos) puede tardar ~30 s.
        private const val SILENT_S = 45.0
        private val OBD_HINTS = listOf("OBD", "ELM", "V-LINK", "VLINK", "KONNWEI", "VGATE", "ICAR", "CAR")
    }
}

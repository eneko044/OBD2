package com.eneko.toledoobd

import android.Manifest
import android.app.PictureInPictureParams
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.res.Configuration
import android.net.Uri
import android.util.Rational
import com.eneko.toledoobd.overlay.OverlayService
import com.eneko.toledoobd.auto.MediaAccessService
import com.eneko.toledoobd.auto.MusicMirror
import com.eneko.toledoobd.diag.EventLog
import android.content.ComponentName
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.eneko.toledoobd.data.FloatMode
import com.eneko.toledoobd.data.Gearbox
import com.eneko.toledoobd.ui.DashboardScreen
import com.eneko.toledoobd.ui.PipView
import com.eneko.toledoobd.ui.DevicePickerSheet
import com.eneko.toledoobd.ui.DiagnosticSheet
import com.eneko.toledoobd.sensors.PhoneSensors
import com.eneko.toledoobd.ui.DtcSheet
import com.eneko.toledoobd.ui.PrecisionSheet
import com.eneko.toledoobd.ui.RefuelSheet
import com.eneko.toledoobd.ui.SensorsSheet
import com.eneko.toledoobd.ui.SettingsSheet
import com.eneko.toledoobd.ui.theme.ToledoTheme

class MainActivity : ComponentActivity() {

    private val vm: DashboardViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        WindowCompat.getInsetsController(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

        setContent {
            ToledoTheme {
                val state by vm.state.collectAsStateWithLifecycle()
                val settings by vm.settings.collectAsStateWithLifecycle()
                val log by vm.log.collectAsStateWithLifecycle()
                val dtc by vm.dtc.collectAsStateWithLifecycle()
                val events by EventLog.lines.collectAsStateWithLifecycle()

                var showPicker by remember { mutableStateOf(false) }
                var showSettings by remember { mutableStateOf(false) }
                var showDtc by remember { mutableStateOf(false) }
                var showDiag by remember { mutableStateOf(false) }
                var showRefuel by remember { mutableStateOf(false) }
                var showPrecision by remember { mutableStateOf(false) }
                var showSensors by remember { mutableStateOf(false) }
                val sensors by vm.sensors.collectAsStateWithLifecycle()
                val diag by vm.diag.collectAsStateWithLifecycle()
                var devices by remember { mutableStateOf(emptyList<BtDevice>()) }

                val openPicker = {
                    devices = vm.pairedDevices()
                    showPicker = true
                }
                val enableBt = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                    if (vm.isBluetoothEnabled()) openPicker()
                    else Toast.makeText(this, "Activa el Bluetooth para conectar", Toast.LENGTH_SHORT).show()
                }
                val afterPermission = {
                    if (vm.isBluetoothEnabled()) openPicker()
                    else enableBt.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                }
                val askPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                    if (granted) afterPermission()
                    else Toast.makeText(this, "Sin permiso de Bluetooth no puedo leer el OBD", Toast.LENGTH_LONG).show()
                }
                val askNotify = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                    if (!granted) Toast.makeText(this, "Sin permiso de notificaciones no sale en Android Auto", Toast.LENGTH_LONG).show()
                }
                val askLocation = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { r ->
                    if (r[Manifest.permission.ACCESS_FINE_LOCATION] == true) vm.setGps(true)
                    else Toast.makeText(this, "Hace falta la ubicación precisa para medir la velocidad real", Toast.LENGTH_LONG).show()
                }
                val onGps = { on: Boolean ->
                    if (!on || PhoneSensors.granted(this)) vm.setGps(on)
                    else askLocation.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                }
                val onAaMessage = { on: Boolean ->
                    vm.setAaMessage(on)
                    if (on && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                    ) askNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
                }
                val onConnect = {
                    if (hasBtPermission()) afterPermission()
                    else askPermission.launch(Manifest.permission.BLUETOOTH_CONNECT)
                }

                LaunchedEffect(Unit) {
                    if (hasBtPermission()) vm.autoConnectIfPossible()
                }

                // Ventana flotante: solo con el OBD (o la demo) conectado y si el usuario la tiene activada.
                val connected = state.conn is ConnState.Connected
                LaunchedEffect(settings.floatMode, connected, overlayGranted) {
                    overlayWanted = connected && settings.floatMode != FloatMode.OFF
                    // Con permiso para "mostrar sobre otras apps" se usa la ventana pequeña propia;
                    // si no, la de imagen en imagen del sistema.
                    updatePip(
                        allowed = overlayWanted && !overlayGranted,
                        // Android fija el lado corto de la ventana; la proporción decide el ancho.
                        // Solo instantáneo: 4:3, lo justo para el número.
                        ratio = if (settings.floatMode == FloatMode.BOTH) Rational(2, 1) else Rational(4, 3),
                    )
                }
                LaunchedEffect(inPip) {
                    if (inPip) {
                        showPicker = false
                        showSettings = false
                        showDtc = false
                        showDiag = false
                        showRefuel = false
                        showPrecision = false
                        showSensors = false
                        vm.setSensorsOpen(false)
                    }
                }

                if (inPip) {
                    PipView(state, settings)
                    return@ToledoTheme
                }

                DashboardScreen(
                    s = state,
                    settings = settings,
                    onConnect = onConnect,
                    onDemo = vm::startDemo,
                    onDisconnect = vm::disconnect,
                    onSettings = { showSettings = true },
                    onDtc = { showDtc = true },
                    onDiag = { showDiag = true },
                    onResetTrip = vm::resetTrip,
                    onRefuel = { showRefuel = true },
                    onPrecision = { showPrecision = true },
                    onSensors = { showSensors = true; vm.setSensorsOpen(true) },
                )

                if (showPicker) {
                    DevicePickerSheet(
                        devices = devices,
                        lastDevice = settings.lastDevice,
                        onPick = { showPicker = false; vm.connect(it.address) },
                        onDemo = { showPicker = false; vm.startDemo() },
                        onDismiss = { showPicker = false },
                    )
                }
                if (showSettings) {
                    SettingsSheet(
                        settings = settings,
                        log = log,
                        onVehicle = vm::setVehicle,
                        onEngine = vm::setEngine,
                        onGearbox = vm::setGearbox,
                        onFuelPrice = vm::setFuelPrice,
                        onPrecision = { showSettings = false; showPrecision = true },
                        onShareCsv = { shareCsv() },
                        hasPip = hasPip,
                        onFloatMode = vm::setFloatMode,
                        overlayGranted = overlayGranted,
                        onRequestOverlay = {
                            startActivity(
                                Intent(
                                    android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                    Uri.parse("package:$packageName"),
                                ),
                            )
                        },
                        onOverlayScale = vm::setOverlayScale,
                        musicGranted = musicGranted,
                        onRequestMusic = ::openMusicAccess,
                        onAaMessage = onAaMessage,
                        events = events,
                        onMarkFailure = {
                            vm.markFailure()
                            Toast.makeText(this, "Fallo marcado en el registro", Toast.LENGTH_SHORT).show()
                        },
                        onShareEvents = { shareEvents() },
                        onClearEvents = vm::clearEvents,
                        onAppInfo = {
                            startActivity(
                                Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")),
                            )
                        },
                        onDismiss = { showSettings = false },
                    )
                }
                if (showDiag) {
                    DiagnosticSheet(
                        diag = diag,
                        live = state.live,
                        connected = state.conn is ConnState.Connected,
                        automatic = settings.gearbox == Gearbox.BMW_AUTO,
                        onStart = vm::startDiagnostics,
                        onStop = vm::stopDiagnostics,
                        onDismiss = { showDiag = false },
                    )
                }
                if (showRefuel) {
                    RefuelSheet(state.tank, state.precision.refuels, vm::refuel, onDismiss = { showRefuel = false })
                }
                if (showPrecision) {
                    PrecisionSheet(
                        s = state,
                        settings = settings,
                        onGps = onGps,
                        onRealKm = vm::calibrateDistance,
                        onSpeedFactor = vm::setSpeedFactor,
                        onClearSpeed = vm::clearSpeedCalibration,
                        onClearFuel = vm::clearFuelCalibration,
                        onRelearn = vm::relearnLoadOffset,
                        onRefuel = { showPrecision = false; showRefuel = true },
                        onDismiss = { showPrecision = false },
                    )
                }
                if (showSensors) {
                    SensorsSheet(sensors, onDismiss = { showSensors = false; vm.setSensorsOpen(false) })
                }
                if (showDtc) {
                    DtcSheet(
                        state = dtc,
                        onRead = vm::readDtcs,
                        onClear = vm::clearDtcs,
                        onDismiss = { showDtc = false },
                    )
                }
            }
        }
    }

    // ---------------------------------------------------------------- Imagen en imagen

    private var inPip by mutableStateOf(false)
    private var pipAllowed = false
    private var pipRatio = Rational(2, 1)

    private val hasPip by lazy { packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE) }

    private fun pipParams(): PictureInPictureParams = PictureInPictureParams.Builder()
        .setAspectRatio(pipRatio)
        .apply {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // Android 12+: entra solo al ir a inicio o cambiar de app, con animación del sistema.
                setAutoEnterEnabled(pipAllowed)
                setSeamlessResizeEnabled(false)
            }
        }
        .build()

    private fun updatePip(allowed: Boolean, ratio: Rational) {
        pipAllowed = allowed
        pipRatio = ratio
        if (hasPip) runCatching { setPictureInPictureParams(pipParams()) }
    }

    // ---------------------------------------------------------------- Ventana pequeña superpuesta

    private var overlayGranted by mutableStateOf(false)
    private var overlayWanted = false

    override fun onStart() {
        super.onStart()
        // De vuelta en la app: fuera la ventana pequeña.
        OverlayService.stop(this)
    }

    override fun onResume() {
        super.onResume()
        overlayGranted = android.provider.Settings.canDrawOverlays(this)
        musicGranted = MusicMirror.granted(this)
    }

    // ---------------------------------------------------------------- Android Auto: música + consumo

    private var musicGranted by mutableStateOf(false)

    private fun openMusicAccess() {
        val direct = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_DETAIL_SETTINGS).putExtra(
                android.provider.Settings.EXTRA_NOTIFICATION_LISTENER_COMPONENT_NAME,
                ComponentName(this, MediaAccessService::class.java).flattenToString(),
            )
        } else null
        val list = Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
        runCatching { startActivity(direct ?: list) }.onFailure { runCatching { startActivity(list) } }
    }

    override fun onDestroy() {
        if (isFinishing) OverlayService.stop(this)
        super.onDestroy()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (overlayWanted && overlayGranted) {
            OverlayService.start(this)
            return
        }
        // En Android 8-11 la imagen en imagen hay que pedirla a mano al salir de la app.
        if (hasPip && pipAllowed && Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            runCatching { enterPictureInPictureMode(pipParams()) }
        }
    }

    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPip = isInPictureInPictureMode
    }

    private fun shareEvents() {
        val file = vm.exportEvents()
        if (file == null) {
            Toast.makeText(this, "El registro está vacío", Toast.LENGTH_SHORT).show()
            return
        }
        val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Registro de conexiones Toledo OBD")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, "Compartir registro de conexiones"))
    }

    private fun shareCsv() {
        val file = vm.exportCsv()
        if (file == null) {
            Toast.makeText(this, "Aún no hay datos registrados: conéctate y conduce un rato", Toast.LENGTH_LONG).show()
            return
        }
        val uri = FileProvider.getUriForFile(this, "$packageName.files", file)
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/csv"
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Datos OBD Toledo")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        startActivity(Intent.createChooser(send, "Compartir datos del viaje"))
    }

    private fun hasBtPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
}

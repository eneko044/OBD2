package com.eneko.dynoobd

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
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
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.eneko.dyno.core.model.VehicleConfig
import com.eneko.dynoobd.ui.HomeScreen
import com.eneko.dynoobd.ui.ResultScreen
import com.eneko.dynoobd.ui.SessionScreen
import com.eneko.dynoobd.ui.VehicleScreen
import com.eneko.dynoobd.ui.theme.Dash
import com.eneko.dynoobd.ui.theme.DynoTheme
import java.io.File

class MainActivity : ComponentActivity() {

    private val vm: DynoViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Durante la medición la pantalla no se apaga (la app debe seguir leyendo).
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        setContent {
            DynoTheme {
                val conn by vm.conn.collectAsStateWithLifecycle()
                val live by vm.live.collectAsStateWithLifecycle()
                val profiles by vm.profiles.collectAsStateWithLifecycle()
                val selectedId by vm.selected.collectAsStateWithLifecycle()
                val sessions by vm.sessions.collectAsStateWithLifecycle()
                val ui by vm.ui.collectAsStateWithLifecycle()
                val result by vm.result.collectAsStateWithLifecycle()
                val voiceOn by vm.voiceOn.collectAsStateWithLifecycle()

                // Perfil en edición: null = no se edita; con id nuevo = perfil nuevo
                var editing by remember { mutableStateOf<Pair<VehicleConfig, Boolean>?>(null) }
                var pendingBt by remember { mutableStateOf<(() -> Unit)?>(null) }

                val askLocation = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { granted ->
                    val ok = granted[Manifest.permission.ACCESS_FINE_LOCATION] == true
                    vm.startSensors(ok)
                    if (!ok) Toast.makeText(this, "Sin GPS la medida es menos precisa (velocidad del OBD)", Toast.LENGTH_LONG).show()
                }
                val enableBt = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
                    if (vm.isBluetoothEnabled()) pendingBt?.invoke()
                    else Toast.makeText(this, "Activa el Bluetooth para conectar", Toast.LENGTH_SHORT).show()
                }
                val askBt = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
                    if (granted) {
                        if (vm.isBluetoothEnabled()) pendingBt?.invoke() else enableBt.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                    } else {
                        Toast.makeText(this, "Sin permiso de Bluetooth no puedo leer el OBD", Toast.LENGTH_LONG).show()
                    }
                }

                LaunchedEffect(Unit) {
                    if (hasLocation()) vm.startSensors(true)
                    else askLocation.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                }

                Box(Modifier.fillMaxSize().background(Dash.Bg)) {
                    val r = result
                    val ed = editing
                    when {
                        ed != null -> VehicleScreen(
                            initial = ed.first,
                            isNew = ed.second,
                            onSave = {
                                vm.saveProfile(it)
                                editing = null
                            },
                            onDelete = if (ed.second) null else ({
                                vm.deleteProfile(ed.first.id)
                                editing = null
                            }),
                            onCancel = { editing = null },
                        )
                        r != null -> ResultScreen(
                            r = r,
                            onBack = {
                                vm.closeResult()
                            },
                            onShare = { share(vm.exportFiles(r)) },
                            onReanalyze = vm::reanalyze,
                        )
                        ui.active -> SessionScreen(vm)
                        else -> HomeScreen(
                            conn = conn,
                            rpmHz = live.rpmHz,
                            profiles = profiles,
                            selected = profiles.firstOrNull { it.id == selectedId } ?: profiles.firstOrNull(),
                            sessions = sessions,
                            voiceOn = voiceOn,
                            devices = vm::pairedDevices,
                            lastDevice = vm.lastDevice,
                            wifiHost = vm.wifiHost,
                            onBluetooth = { ready ->
                                pendingBt = ready
                                when {
                                    !hasBtPermission() -> askBt.launch(Manifest.permission.BLUETOOTH_CONNECT)
                                    !vm.isBluetoothEnabled() -> enableBt.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE))
                                    else -> ready()
                                }
                            },
                            onConnectBt = vm::connectBluetooth,
                            onConnectWifi = vm::connectWifi,
                            onDemo = vm::startDemo,
                            onDisconnect = vm::disconnect,
                            onSelectProfile = vm::selectProfile,
                            onEditProfile = { p ->
                                editing = if (p == null) VehicleConfig(id = vm.newProfileId(), name = "") to true else p to false
                            },
                            onStart = {
                                if (!vm.startSession()) Toast.makeText(this@MainActivity, "Crea antes el perfil del coche", Toast.LENGTH_SHORT).show()
                            },
                            onOpenSession = vm::openSession,
                            onDeleteSession = vm::deleteSession,
                            onVoice = vm::setVoice,
                            onShareLog = { share(listOf(vm.exportLog())) },
                        )
                    }
                }
            }
        }
    }

    private fun hasLocation() =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun hasBtPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED

    private fun share(files: List<File>) {
        val uris = ArrayList<Uri>(files.map { FileProvider.getUriForFile(this, "$packageName.files", it) })
        val intent = if (uris.size == 1) {
            Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uris[0])
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = "*/*"
                putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
            }
        }
        intent.putExtra(Intent.EXTRA_SUBJECT, "Informe Dyno OBD")
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        startActivity(Intent.createChooser(intent, "Compartir"))
    }
}

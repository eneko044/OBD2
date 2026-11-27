package com.eneko.dynoobd.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.eneko.dyno.core.model.VehicleConfig
import com.eneko.dynoobd.BtDevice
import com.eneko.dynoobd.Conn
import com.eneko.dynoobd.data.SessionMeta
import com.eneko.dynoobd.ui.theme.Dash
import com.eneko.dynoobd.ui.theme.Orbitron
import com.eneko.dynoobd.ui.theme.Rajdhani
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun HomeScreen(
    conn: Conn,
    rpmHz: Double,
    profiles: List<VehicleConfig>,
    selected: VehicleConfig?,
    sessions: List<SessionMeta>,
    voiceOn: Boolean,
    devices: () -> List<BtDevice>,
    lastDevice: String?,
    wifiHost: String,
    onBluetooth: (onReady: () -> Unit) -> Unit,
    onConnectBt: (String) -> Unit,
    onConnectWifi: (String) -> Unit,
    onDemo: () -> Unit,
    onDisconnect: () -> Unit,
    onSelectProfile: (String) -> Unit,
    onEditProfile: (VehicleConfig?) -> Unit,
    onStart: () -> Unit,
    onOpenSession: (String) -> Unit,
    onDeleteSession: (String) -> Unit,
    onVoice: (Boolean) -> Unit,
    onShareLog: () -> Unit,
) {
    var showDevices by remember { mutableStateOf(false) }
    var deviceList by remember { mutableStateOf(emptyList<BtDevice>()) }
    var showWifi by remember { mutableStateOf(false) }
    var showProfiles by remember { mutableStateOf(false) }
    var showHelp by remember { mutableStateOf(false) }
    var toDelete by remember { mutableStateOf<SessionMeta?>(null) }

    Column(
        Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column {
            Text("DYNO OBD", color = Dash.Text, fontFamily = Orbitron, fontWeight = FontWeight.Black, fontSize = 28.sp, letterSpacing = 2.sp)
            Dim("Banco de potencia con tu adaptador OBD2", size = 15)
        }

        // ---------------------------------------------------------- conexión
        Panel(title = "Adaptador OBD") {
            when (conn) {
                is Conn.Idle -> Dim("Sin conectar. Enchufa el adaptador, pon el contacto (mejor con el motor en marcha) y conecta.")
                is Conn.Connecting -> Body(conn.msg, color = Dash.Amber)
                is Conn.Error -> Body(conn.msg, color = Dash.RedSoft)
                is Conn.Connected -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Dot(Dash.Green)
                        Spacer(Modifier.width(8.dp))
                        Body(conn.name + if (conn.demo) " (demostración)" else "", weight = FontWeight.Bold)
                    }
                    Dim(conn.info.protocol)
                    Dim(
                        "%.1f lecturas de rpm/s".format(if (rpmHz > 0) rpmHz else conn.info.rpmRateHz) +
                            (if (conn.info.multiPid) " · varios datos por petición" else "") +
                            (if (conn.info.rpmRateHz < 6) " · enlace lento: usa una marcha larga" else ""),
                    )
                }
            }
            Spacer(Modifier.height(10.dp))
            if (conn is Conn.Connected) {
                SecondaryButton("Desconectar", onDisconnect)
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryButton("Bluetooth", {
                        onBluetooth {
                            deviceList = devices()
                            showDevices = true
                        }
                    }, enabled = conn !is Conn.Connecting)
                    SecondaryButton("Wi-Fi", { showWifi = true }, enabled = conn !is Conn.Connecting)
                    SecondaryButton("Demo", onDemo, enabled = conn !is Conn.Connecting)
                }
            }
        }

        // ---------------------------------------------------------- coche
        Panel(title = "Coche") {
            if (selected == null) {
                Dim("Crea el perfil de tu coche: lo más importante es la masa.")
                Spacer(Modifier.height(8.dp))
                SecondaryButton("Crear perfil", { onEditProfile(null) })
            } else {
                Body(selected.name, weight = FontWeight.Bold, size = 18)
                Dim(
                    "${fmt(selected.massKg)} kg · ${selected.tire} · ${selected.fuel.label}${if (selected.turbo) " turbo" else ""} · " +
                        "${selected.drive.label.lowercase()} · ${selected.transmission.label.substringBefore(" (").lowercase()}" +
                        (selected.ratedPowerCv?.let { " · ${fmt(it)} CV oficiales" } ?: ""),
                )
                Spacer(Modifier.height(8.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SecondaryButton("Editar", { onEditProfile(selected) })
                    if (profiles.size > 1) SecondaryButton("Cambiar", { showProfiles = true })
                    SecondaryButton("Nuevo", { onEditProfile(null) })
                }
            }
        }

        PrimaryButton(
            "Empezar medición",
            onStart,
            enabled = conn is Conn.Connected && selected != null,
        )
        if (conn !is Conn.Connected) Dim("Conecta el OBD (o la demo) para empezar.")

        // ---------------------------------------------------------- ayuda
        Panel(title = "Cómo funciona") {
            Body(
                "La app mide lo rápido que acelera el coche en una marcha a fondo y, con la masa del coche, calcula la fuerza y la potencia " +
                    "(potencia = fuerza × velocidad), igual que un banco de inercia. Antes mide la resistencia del aire y la rodadura " +
                    "dejando caer el coche en punto muerto, y calibra la velocidad con el GPS.",
                size = 14,
            )
            if (showHelp) {
                Spacer(Modifier.height(6.dp))
                Body(
                    "Precisión: con todo bien hecho, ±3-6 %. Lo que más influye es la masa (pesa el coche o usa la de la ficha técnica y suma " +
                        "lo que lleves), hacer los tirones en los dos sentidos (anula pendiente y viento) y que el OBD lea rápido.\n\n" +
                        "Seguridad: hazlo en un circuito o vía cerrada, o en un tramo recto sin tráfico y SIN pasar los límites de velocidad. " +
                        "Elige la marcha para que el tirón termine por debajo de la velocidad permitida. El móvil en un soporte: la app te " +
                        "habla para que no tengas que mirarla.",
                    size = 14, color = Dash.TextDim,
                )
            }
            TextButton(onClick = { showHelp = !showHelp }) { Text(if (showHelp) "Menos" else "Precisión y seguridad", fontFamily = Rajdhani, color = Dash.RedSoft) }
        }

        // ---------------------------------------------------------- sesiones
        if (sessions.isNotEmpty()) {
            Panel(title = "Mediciones guardadas") {
                val df = SimpleDateFormat("dd/MM/yy HH:mm", Locale("es", "ES"))
                sessions.forEach { m ->
                    Row(
                        Modifier.fillMaxWidth().clickable { onOpenSession(m.id) }.padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Body(
                                (m.peakCv?.let { "${fmt(it)} CV" } ?: "sin resultado") +
                                    (m.peakTorque?.let { " · ${fmt(it)} Nm" } ?: "") +
                                    (m.uncertaintyPct?.let { " (±${fmt(it, 1)} %)" } ?: ""),
                                weight = FontWeight.Bold,
                            )
                            Dim("${df.format(Date(m.createdAtMs))} · ${m.vehicleName} · ${m.pulls} tirones")
                        }
                        IconButton(onClick = { toDelete = m }) { Icon(Icons.Default.Delete, "Borrar", tint = Dash.TextFaint) }
                    }
                }
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Body("Indicaciones por voz", modifier = Modifier.weight(1f))
            Switch(checked = voiceOn, onCheckedChange = onVoice, colors = SwitchDefaults.colors(checkedTrackColor = Dash.Red))
        }
        TextButton(onClick = onShareLog) { Text("Compartir registro de conexión OBD", fontFamily = Rajdhani, color = Dash.TextDim) }
        Spacer(Modifier.height(20.dp))
    }

    if (showDevices) {
        AlertDialog(
            onDismissRequest = { showDevices = false },
            title = { Text("Adaptadores emparejados", fontFamily = Rajdhani, fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    if (deviceList.isEmpty()) Dim("No hay dispositivos emparejados. Empareja el adaptador en Ajustes → Bluetooth (PIN 1234 o 0000).")
                    deviceList.forEach { d ->
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                showDevices = false
                                onConnectBt(d.address)
                            }.padding(vertical = 10.dp),
                        ) {
                            Column {
                                Body(d.name + if (d.address == lastDevice) "  (último)" else "", weight = FontWeight.Bold)
                                Dim(d.address)
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showDevices = false }) { Text("Cerrar") } },
        )
    }

    if (showWifi) {
        var host by remember { mutableStateOf(wifiHost) }
        AlertDialog(
            onDismissRequest = { showWifi = false },
            title = { Text("Adaptador Wi-Fi", fontFamily = Rajdhani, fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    Dim("Conecta el móvil a la red Wi-Fi del adaptador y escribe su dirección (normalmente 192.168.0.10:35000).")
                    Spacer(Modifier.height(8.dp))
                    LabeledField("Dirección:puerto", host, { host = it })
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showWifi = false
                    onConnectWifi(host)
                }) { Text("Conectar") }
            },
            dismissButton = { TextButton(onClick = { showWifi = false }) { Text("Cancelar") } },
        )
    }

    if (showProfiles) {
        AlertDialog(
            onDismissRequest = { showProfiles = false },
            title = { Text("Elegir coche", fontFamily = Rajdhani, fontWeight = FontWeight.Bold) },
            text = {
                Column {
                    profiles.forEach { p ->
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                showProfiles = false
                                onSelectProfile(p.id)
                            }.padding(vertical = 10.dp),
                        ) { Body(p.name + if (p.id == selected?.id) "  ✓" else "", weight = FontWeight.Bold) }
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showProfiles = false }) { Text("Cerrar") } },
        )
    }

    toDelete?.let { m ->
        AlertDialog(
            onDismissRequest = { toDelete = null },
            title = { Text("¿Borrar la medición?", fontFamily = Rajdhani, fontWeight = FontWeight.Bold) },
            text = { Dim("Se borran también los datos grabados. Si quieres conservarlos, compártelos antes.") },
            confirmButton = {
                TextButton(onClick = {
                    onDeleteSession(m.id)
                    toDelete = null
                }) { Text("Borrar", color = Dash.RedSoft) }
            },
            dismissButton = { TextButton(onClick = { toDelete = null }) { Text("Cancelar") } },
        )
    }
}

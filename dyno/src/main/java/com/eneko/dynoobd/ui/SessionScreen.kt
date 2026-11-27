package com.eneko.dynoobd.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.eneko.dyno.core.model.Fuel
import com.eneko.dyno.core.model.RunKind
import com.eneko.dyno.core.model.Source
import com.eneko.dyno.core.obd.ObdPid
import com.eneko.dyno.core.physics.DtcText
import com.eneko.dyno.core.recorder.LiveValues
import com.eneko.dynoobd.Conn
import com.eneko.dynoobd.DynoViewModel
import com.eneko.dynoobd.SessionUi
import com.eneko.dynoobd.Step
import com.eneko.dynoobd.sensors.GpsFix
import com.eneko.dynoobd.ui.theme.Dash
import com.eneko.dynoobd.ui.theme.Orbitron
import com.eneko.dynoobd.ui.theme.Rajdhani
import kotlin.math.roundToInt

@Composable
fun SessionScreen(vm: DynoViewModel) {
    val ui by vm.ui.collectAsStateWithLifecycle()
    val live by vm.live.collectAsStateWithLifecycle()
    val gps by vm.gps.collectAsStateWithLifecycle()
    val conn by vm.conn.collectAsStateWithLifecycle()
    var confirmLeave by remember { mutableStateOf(false) }
    BackHandler { confirmLeave = true }

    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()) {
        // Pasos
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            TextButton(onClick = { confirmLeave = true }) { Text("‹ Salir", fontFamily = Rajdhani, fontWeight = FontWeight.Bold, color = Dash.TextDim) }
            Step.entries.forEach { st ->
                val done = when (st) {
                    Step.PREP -> ui.step.ordinal > 0
                    Step.AMBIENT -> ui.ambient.tempSource != Source.DEFAULT || ui.step.ordinal > 1
                    Step.CALIBRATE -> ui.cals.isNotEmpty()
                    Step.COAST -> ui.coasts.size >= 2
                    Step.PULLS -> ui.pulls.count { it.ok && !it.diag } >= 2
                    Step.DIAG -> ui.pulls.any { it.diag }
                }
                val sel = st == ui.step
                Box(
                    Modifier
                        .background(if (sel) Dash.Red else if (done) Dash.PanelHi else Dash.Panel, RoundedCornerShape(10.dp))
                        .clickable(enabled = ui.recordingKind == null) { vm.goTo(st) }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                ) {
                    Text(
                        "${st.ordinal + 1}. ${st.title}" + if (done && !sel) " ✓" else "",
                        color = if (sel) Color.White else if (done) Dash.Green else Dash.TextDim,
                        fontFamily = Rajdhani, fontWeight = FontWeight.Bold, fontSize = 14.sp,
                    )
                }
            }
        }

        LiveStrip(live, gps, conn)

        Column(
            Modifier.weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (conn !is Conn.Connected) {
                StatusBanner(
                    when (val c = conn) {
                        is Conn.Connecting -> "Conectando con el OBD… ${c.msg}"
                        is Conn.Error -> "OBD desconectado: ${c.msg}. Sal y vuelve a conectar; lo grabado se conserva."
                        else -> "OBD desconectado."
                    },
                    hot = false,
                )
            }
            when (ui.step) {
                Step.PREP -> PrepStep(vm, ui, live, gps)
                Step.AMBIENT -> AmbientStep(vm, ui)
                Step.CALIBRATE -> CalibrateStep(vm, ui)
                Step.COAST -> CoastStep(vm, ui)
                Step.PULLS -> PullsStep(vm, ui, diag = false)
                Step.DIAG -> PullsStep(vm, ui, diag = true)
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    if (confirmLeave) {
        AlertDialog(
            onDismissRequest = { confirmLeave = false },
            title = { Text("¿Salir de la medición?", fontFamily = Rajdhani, fontWeight = FontWeight.Bold) },
            text = { Dim("Lo grabado hasta ahora se guarda y podrás ver el resultado en la lista de mediciones.") },
            confirmButton = {
                TextButton(onClick = {
                    confirmLeave = false
                    vm.leaveSession()
                }) { Text("Salir") }
            },
            dismissButton = { TextButton(onClick = { confirmLeave = false }) { Text("Seguir") } },
        )
    }
}

@Composable
private fun LiveStrip(l: LiveValues, gps: GpsFix?, conn: Conn) {
    Row(
        Modifier.fillMaxWidth().background(Dash.Panel).padding(horizontal = 16.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column {
            Text(l.rpm?.roundToInt()?.toString() ?: "--", color = Dash.Text, fontFamily = Orbitron, fontWeight = FontWeight.Black, fontSize = 30.sp)
            Dim("rpm · ${"%.0f".format(l.rpmHz)} lect/s", size = 12)
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(l.speed?.roundToInt()?.toString() ?: "--", color = Dash.Text, fontFamily = Orbitron, fontWeight = FontWeight.Bold, fontSize = 22.sp)
            Dim("km/h OBD", size = 12)
        }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            val ok = gps != null && gps.ageS < 3 && gps.accuracyM < 25
            Text(if (ok) (gps!!.speedMs * 3.6).roundToInt().toString() else "--", color = if (ok) Dash.Text else Dash.TextFaint, fontFamily = Orbitron, fontWeight = FontWeight.Bold, fontSize = 22.sp)
            Dim(if (ok) "km/h GPS ±${gps!!.accuracyM.roundToInt()} m" else "GPS sin señal", size = 12)
        }
        Column(horizontalAlignment = Alignment.End) {
            val c = l[ObdPid.COOLANT]
            Text(c?.let { "${it.roundToInt()}°" } ?: "--", color = if (c != null && c < 75) Dash.Amber else Dash.Text, fontFamily = Orbitron, fontWeight = FontWeight.Bold, fontSize = 20.sp)
            Dim(if (conn is Conn.Connected && !l.responding) "ECU no contesta" else "motor", size = 12)
        }
    }
}

// =================================================================== 1. preparación

private val CHECKS = listOf(
    "road" to "Tramo llano y recto, sin tráfico, que puedas recorrer en los dos sentidos (mejor un circuito o vía cerrada)",
    "tires" to "Neumáticos a la presión correcta",
    "loads" to "Aire acondicionado, luneta térmica y luces largas apagados; ventanillas subidas",
    "mount" to "Móvil sujeto en un soporte (no en la mano ni suelto)",
    "wind" to "Sin viento fuerte",
    "esp" to "Si el coche patina al acelerar en 2.ª o 3.ª, usa una marcha más larga",
)

@Composable
private fun PrepStep(vm: DynoViewModel, ui: SessionUi, live: LiveValues, gps: GpsFix?) {
    var maxKmh by remember { mutableStateOf(ui.coastFrom.toDouble()) }
    Panel(title = "Antes de empezar") {
        Body("La medición tiene 4 pruebas cortas: calibrar la velocidad, dejar caer el coche en punto muerto, los tirones de potencia y (opcional) uno de diagnóstico. La app te va diciendo por voz qué hacer.", size = 15)
        Spacer(Modifier.height(8.dp))
        CHECKS.forEach { (k, t) -> CheckRow(t, ui.checklist[k] == true) { vm.setChecklist(k, it) } }
    }
    var length by remember { mutableStateOf(ui.roadLength.toDouble()) }
    Panel(title = "Tu tramo") {
        NumberField("Velocidad máxima segura y legal", maxKmh, { it?.let { v -> maxKmh = v; vm.setCoast(v.roundToInt().coerceIn(40, 250), ui.coastTo) } }, Modifier.fillMaxWidth(), suffix = "km/h")
        Dim("La app la usa para elegir las pruebas y te avisa por voz si la pasas.", size = 13)
        Spacer(Modifier.height(8.dp))
        NumberField("Metros de recta llana que tienes", length, { it?.let { m -> length = m; vm.setRoadLength(m.roundToInt().coerceIn(80, 5000)) } }, Modifier.fillMaxWidth(), suffix = "m")
        Dim(
            "Mídelo con Google Maps (clic derecho o mantener pulsado → «Medir distancia»). Las pruebas se adaptan: " +
                "con 250-400 m basta para hacer los tirones en 2.ª y deceleraciones cortas.",
            size = 13,
        )
    }
    Panel(title = "Comprobaciones automáticas") {
        val coolant = live[ObdPid.COOLANT]
        CheckLine(
            "Motor caliente", coolant?.let { "${it.roundToInt()} °C" } ?: "sin dato",
            when {
                coolant == null -> Dash.TextFaint
                coolant >= 80 -> Dash.Green
                else -> Dash.Amber
            },
            if (coolant != null && coolant < 80) "Conduce suave hasta que pase de 80 °C (y unos km más para el aceite)." else null,
        )
        val gpsOk = gps != null && gps.ageS < 3 && gps.accuracyM < 15
        CheckLine(
            "GPS", if (gps == null) "sin señal" else "±${gps.accuracyM.roundToInt()} m · ${"%.0f".format(gps.hz)} Hz",
            if (gpsOk) Dash.Green else Dash.Amber,
            if (!gpsOk) "Sin GPS la velocidad sale del OBD (menos precisa) y no se sabe el sentido de cada tirón." else null,
        )
        val hz = live.rpmHz
        CheckLine(
            "Lecturas OBD", "${"%.1f".format(hz)} rpm/s",
            when {
                hz >= 10 -> Dash.Green
                hz >= 4 -> Dash.Amber
                else -> Dash.RedSoft
            },
            if (hz in 0.1..9.9) "Enlace lento: haz los tirones en una marcha larga para que duren más." else null,
        )
        when {
            ui.readingDtcs -> CheckLine("Códigos de avería", "leyendo…", Dash.TextDim, null)
            ui.dtcs == null -> CheckLine("Códigos de avería", "no leídos", Dash.TextFaint, null)
            ui.dtcs.isEmpty() && ui.pendingDtcs.isNullOrEmpty() -> CheckLine("Códigos de avería", "ninguno", Dash.Green, null)
            else -> CheckLine(
                "Códigos de avería", (ui.dtcs + ui.pendingDtcs.orEmpty()).joinToString(), Dash.RedSoft,
                (ui.dtcs + ui.pendingDtcs.orEmpty()).joinToString("\n") { "$it: ${DtcText.describe(it)}" } +
                    "\nCon averías la centralita puede limitar la potencia.",
            )
        }
        TextButton(onClick = vm::readDtcs, enabled = !ui.readingDtcs) { Text("Leer códigos otra vez", fontFamily = Rajdhani, color = Dash.RedSoft) }
    }
    PrimaryButton("Siguiente", { vm.goTo(Step.AMBIENT) })
}

@Composable
private fun CheckLine(title: String, value: String, color: Color, detail: String?) {
    Column(Modifier.padding(vertical = 3.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Dot(color)
            Spacer(Modifier.width(8.dp))
            Body(title, modifier = Modifier.weight(1f))
            Body(value, weight = FontWeight.Bold, color = color)
        }
        if (detail != null) Dim(detail, size = 13, modifier = Modifier.padding(start = 18.dp))
    }
}

// =================================================================== 2. condiciones

@Composable
private fun AmbientStep(vm: DynoViewModel, ui: SessionUi) {
    var a by remember(ui.ambient) { mutableStateOf(ui.ambient) }
    var extra by remember { mutableStateOf(ui.extraKg) }
    Panel(title = "Aire") {
        Dim("Sirven para la corrección DIN, que deja la potencia como si se midiera a 20 °C y 1013 hPa.", size = 13)
        Spacer(Modifier.height(8.dp))
        NumberField("Temperatura ambiente", a.tempC, { it?.let { t -> a = a.copy(tempC = t, tempSource = Source.MANUAL) } }, Modifier.fillMaxWidth(), decimals = 1, suffix = "°C")
        Dim("Origen: ${a.tempSource.label}" + if (a.tempSource == Source.DEFAULT) ". Mírala en el termómetro del coche o en el tiempo." else "", size = 13)
        Spacer(Modifier.height(6.dp))
        NumberField("Presión atmosférica", a.pressureHpa, { it?.let { p -> a = a.copy(pressureHpa = p, pressureSource = Source.MANUAL) } }, Modifier.fillMaxWidth(), suffix = "hPa")
        Dim(
            "Origen: ${a.pressureSource.label}" + if (a.pressureSource == Source.DEFAULT) ". Ojo: es la presión del lugar (no la «a nivel del mar» del parte del tiempo)." else "",
            size = 13,
        )
        Spacer(Modifier.height(6.dp))
        NumberField("Humedad", a.humidityPct, { it?.let { h -> a = a.copy(humidityPct = h.coerceIn(0.0, 100.0)) } }, Modifier.fillMaxWidth(), suffix = "%")
    }
    Panel(title = "Peso de hoy") {
        NumberField("Peso extra en esta medición", extra, { extra = it ?: 0.0 }, Modifier.fillMaxWidth(), suffix = "kg")
        Dim("Lo que va además del coche en orden de marcha (que ya cuenta 75 kg de conductor): acompañantes, maletero, diferencia de conductor…", size = 13)
    }
    PrimaryButton("Siguiente", {
        vm.setAmbient(a, extra)
        vm.goTo(Step.CALIBRATE)
    })
}

// =================================================================== 3. calibración

@Composable
private fun CalibrateStep(vm: DynoViewModel, ui: SessionUi) {
    val recording = ui.recordingKind == RunKind.SPEED_CAL
    Panel(title = "Marcha de los tirones") {
        ChoiceRow((1..6).toList(), ui.gear, { "${it}ª" }) { vm.setGear(it) }
        Spacer(Modifier.height(6.dp))
        Dim(
            "Con poca recta o límite de 80-90 km/h, la 2.ª. Si tienes sitio (circuito), la 3.ª mide algo mejor. " +
                "La app ajusta el final del tirón para no pasar de ${ui.coastFrom} km/h y que quepa en tus ${ui.roadLength} m.",
            size = 13,
        )
    }
    Panel(title = "Calibrar la velocidad") {
        Steps(
            "Mete la ${ui.gear}.ª y ve a velocidad constante, entre 30 y 70 km/h, en llano.",
            "Pulsa EMPEZAR y mantén el acelerador quieto unos 10 segundos.",
            "La app avisa cuando lo tenga. Así sabe la velocidad exacta (GPS) a cada rpm en esa marcha.",
        )
    }
    StatusBanner(ui.status, ui.hot && recording)
    if (recording) {
        PrimaryButton("Cancelar", vm::cancelRecording, color = Dash.PanelHi)
    } else {
        PrimaryButton("Empezar calibración en ${ui.gear}ª", { vm.startRecording(RunKind.SPEED_CAL) })
    }
    if (ui.cals.isNotEmpty()) {
        Panel(title = "Calibraciones") {
            ui.cals.forEach { c ->
                val top = c.kmhPer1000 * ui.rpmEnd / 1000
                KeyValue("${c.gear ?: "?"}ª (${c.source})", "${fmt(c.kmhPer1000, 2)} km/h /1000 rpm")
                Dim("A ${ui.rpmEnd} rpm: ${top.roundToInt()} km/h" + if (top > ui.coastFrom) " — más que tu máximo: usa una marcha más corta o termina antes" else "", size = 13)
            }
            vm.pullPlan()?.let { p -> PullPlanText(p, ui.roadLength) }
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SecondaryButton("Saltar", { vm.goTo(Step.COAST) }, enabled = !recording)
        if (ui.cals.isNotEmpty()) PrimaryButton("Siguiente", { vm.goTo(Step.COAST) }, enabled = !recording)
    }
}

// =================================================================== 4. deceleración

@Composable
private fun CoastStep(vm: DynoViewModel, ui: SessionUi) {
    val recording = ui.recordingKind == RunKind.COASTDOWN
    var from by remember { mutableStateOf(ui.coastFrom.toDouble()) }
    var to by remember(ui.coastTo) { mutableStateOf(ui.coastTo.toDouble()) }
    val plan = vm.coastPlan()
    Panel(title = "Deceleración en punto muerto") {
        Body("Mide cuánto frenan el aire y los neumáticos. Hace falta para saber cuánta potencia se va en vencerlos durante el tirón.", size = 14)
        Spacer(Modifier.height(8.dp))
        Body(
            if (plan.fits) "En tus ${ui.roadLength} m cabe de ${ui.coastFrom} a ${ui.coastTo} km/h (unos ${plan.distanceM.roundToInt()} m). " +
                "Con tramos cortos haz 4 (2 en cada sentido): se suman todos."
            else "Tu recta es muy corta para esto. Puedes saltarlo (se usan valores típicos y el margen de error sube un poco) o hacerlo en otra carretera.",
            color = if (plan.fits) Dash.Text else Dash.Amber, size = 14,
        )
        Spacer(Modifier.height(8.dp))
        Steps(
            "Pulsa EMPEZAR y acelera hasta pasar de ${ui.coastFrom} km/h.",
            "Cuando la app diga «punto muerto», pon punto muerto (N) y suelta embrague, gas y freno. Volante recto.",
            "Deja que el coche baje solo hasta ${ui.coastTo} km/h (la app avisa). Entonces ya puedes frenar.",
            "Repite en sentido contrario por el mismo tramo.",
        )
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NumberField("Desde", from, { it?.let { v -> from = v; vm.setCoast(v.roundToInt().coerceIn(30, 250), ui.coastTo) } }, Modifier.weight(1f), suffix = "km/h")
            NumberField("Hasta", to, { it?.let { v -> to = v; vm.setCoastTo(v.roundToInt().coerceIn(10, 200)) } }, Modifier.weight(1f), suffix = "km/h")
        }
        Dim("Cuanto más rango de velocidad, mejor se separan aire y rodadura. Sin pasar el límite.", size = 13)
    }
    StatusBanner(ui.status, ui.hot && recording)
    if (recording) {
        PrimaryButton("Cancelar", vm::cancelRecording, color = Dash.PanelHi)
    } else {
        PrimaryButton(if (ui.coasts.isEmpty()) "Empezar deceleración" else "Otra deceleración (${ui.coasts.size + 1})", { vm.startRecording(RunKind.COASTDOWN) })
    }
    if (ui.coasts.isNotEmpty()) {
        Panel(title = "Registradas") {
            ui.coasts.forEachIndexed { i, c ->
                KeyValue(
                    "${i + 1}. ${c.vFromKmh.roundToInt()} → ${c.vToKmh.roundToInt()} km/h" + (c.bearing?.let { " · rumbo ${it.roundToInt()}°" } ?: ""),
                    if (c.neutralOk) "OK" else "¿en marcha?",
                    if (c.neutralOk) Dash.Green else Dash.Amber,
                )
            }
            if (ui.coasts.size == 1) Dim("Falta la de sentido contrario.", size = 13)
        }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        SecondaryButton("Saltar (usar valores típicos)", { vm.goTo(Step.PULLS) }, enabled = !recording)
    }
    if (ui.coasts.isNotEmpty()) PrimaryButton("Siguiente", { vm.goTo(Step.PULLS) }, enabled = !recording)
}

// =================================================================== 5/6. tirones

@Composable
private fun PullsStep(vm: DynoViewModel, ui: SessionUi, diag: Boolean) {
    val kind = if (diag) RunKind.DIAG_PULL else RunKind.PULL
    val recording = ui.recordingKind == kind
    val list = ui.pulls.filter { it.diag == diag }
    val validMain = ui.pulls.count { it.ok && !it.diag }
    var rpmStart by remember { mutableStateOf(ui.rpmStart.toDouble()) }
    var rpmEnd by remember(ui.rpmEnd) { mutableStateOf(ui.rpmEnd.toDouble()) }
    val cal = ui.cals.firstOrNull { it.gear == ui.gear }
    val diesel = vm.selectedProfile?.fuel == Fuel.DIESEL

    Panel(title = if (diag) "Tirón de diagnóstico (opcional)" else "Tirones de potencia") {
        if (diag) {
            Body("Igual que los anteriores, pero leyendo todos los sensores (turbo, temperaturas, mezcla, avance…). La potencia de este tirón no cuenta.", size = 14)
            Spacer(Modifier.height(8.dp))
        }
        Steps(
            "Rueda en ${ui.gear}.ª a unas ${ui.rpmStart} rpm" + (cal?.let { " (${(it.kmhPer1000 * ui.rpmStart / 1000).roundToInt()} km/h)" } ?: "") + ", en llano.",
            "Pisa el acelerador A FONDO de golpe y mantenlo.",
            "Cuando la app diga «suelta» (${ui.rpmEnd} rpm" + (cal?.let { ", ${(it.kmhPer1000 * ui.rpmEnd / 1000).roundToInt()} km/h" } ?: "") + "), suelta y frena con normalidad.",
            if (diag) "Con uno basta." else "Da la vuelta y repite en sentido contrario. Lo ideal son 4 (2 en cada sentido).",
        )
        if (!diag) {
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NumberField("Desde", rpmStart, { it?.let { r -> rpmStart = r; vm.setRpmRange(r.roundToInt(), ui.rpmEnd) } }, Modifier.weight(1f), suffix = "rpm")
                NumberField("Hasta", rpmEnd, { it?.let { r -> rpmEnd = r; vm.setRpmRange(ui.rpmStart, r.roundToInt()) } }, Modifier.weight(1f), suffix = "rpm")
            }
            Dim(
                if (diesel) "En diésel empieza hacia 1200-1400 rpm (antes de que sople el turbo) y termina un poco antes del corte."
                else "Empieza bajo (1500 rpm) para tener toda la curva y termina 200-300 rpm antes del corte.",
                size = 13,
            )
            vm.pullPlan()?.let { p -> PullPlanText(p, ui.roadLength) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Body("Preparar el siguiente solo (sin tocar el móvil)", modifier = Modifier.weight(1f), size = 14)
                Switch(checked = ui.autoRearm, onCheckedChange = vm::setAutoRearm, colors = SwitchDefaults.colors(checkedTrackColor = Dash.Red))
            }
        }
    }

    StatusBanner(ui.status, ui.hot && recording)
    if (recording) {
        PrimaryButton("Cancelar", vm::cancelRecording, color = Dash.PanelHi)
    } else {
        PrimaryButton(if (diag) "Preparado (diagnóstico)" else if (list.isEmpty()) "Preparado" else "Preparado: tirón ${list.size + 1}", { vm.startRecording(kind) })
    }

    if (list.isNotEmpty()) {
        Panel(title = if (diag) "Registrados" else "Tirones") {
            list.forEachIndexed { i, p ->
                Column(Modifier.padding(vertical = 3.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Dot(if (p.ok) Dash.Green else Dash.Amber)
                        Spacer(Modifier.width(8.dp))
                        Body("${i + 1}." + (p.direction?.let { " sentido $it" } ?: ""), modifier = Modifier.weight(1f))
                        Body(p.cv?.let { "${it.roundToInt()} CV" } ?: "—", weight = FontWeight.Bold, color = if (p.ok) Dash.Text else Dash.TextDim)
                    }
                    val range = if (p.rpmFrom != null && p.rpmTo != null) "${p.rpmFrom.roundToInt()}-${p.rpmTo.roundToInt()} rpm" else ""
                    Dim(listOf(range, p.note).filter { it.isNotBlank() }.joinToString(" · "), size = 13, modifier = Modifier.padding(start = 18.dp))
                }
            }
            if (!diag) {
                val dirs = list.filter { it.ok }.mapNotNull { it.direction }.toSet()
                if (validMain in 1..3 || dirs.size < 2) {
                    Dim(
                        when {
                            dirs.size < 2 && validMain > 0 -> "Falta algún tirón en sentido contrario."
                            else -> "Con ${4 - validMain} más tendrás 4."
                        },
                        size = 13,
                    )
                }
            }
        }
    }

    if (!diag) {
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (validMain >= 1) SecondaryButton("Diagnóstico (opcional)", { vm.goTo(Step.DIAG) }, enabled = !recording)
        }
    }
    if (validMain >= 1) {
        PrimaryButton(if (ui.analyzing) "Calculando…" else "Ver resultado", vm::finish, enabled = !recording && !ui.analyzing, color = Dash.Green.copy(alpha = 0.85f))
    }
}

/** Cuánta recta ocupa el tirón planeado. */
@Composable
private fun PullPlanText(p: com.eneko.dyno.core.physics.RoadPlanner.PullPlan, roadLength: Int) {
    val fits = p.totalM <= roadLength
    Body(
        "Tirón de ${p.rpmFrom.roundToInt()} a ${p.rpmTo.roundToInt()} rpm (${p.kmhFrom.roundToInt()}→${p.kmhTo.roundToInt()} km/h): " +
            "unos ${p.pullM.roundToInt()} m + ${p.brakeM.roundToInt()} m para frenar = ${p.totalM.roundToInt()} m de tus $roadLength m." +
            (p.limitedBy?.let { " Recortado por $it." } ?: ""),
        color = if (fits) Dash.Green else Dash.Amber, size = 14,
    )
}

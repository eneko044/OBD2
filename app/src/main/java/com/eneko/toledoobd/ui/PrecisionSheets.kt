package com.eneko.toledoobd.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.eneko.toledoobd.DashState
import com.eneko.toledoobd.SensorValue
import com.eneko.toledoobd.data.FuelSource
import com.eneko.toledoobd.data.Settings
import com.eneko.toledoobd.engine.FillResult
import com.eneko.toledoobd.engine.Refuel
import com.eneko.toledoobd.engine.SpeedRef
import com.eneko.toledoobd.engine.TankInfo
import com.eneko.toledoobd.ui.components.BigNumber
import com.eneko.toledoobd.ui.components.Caption
import com.eneko.toledoobd.ui.theme.Dash
import com.eneko.toledoobd.ui.theme.Rajdhani
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
private fun NumberField(value: String, label: String, modifier: Modifier = Modifier, onChange: (String) -> Unit) {
    OutlinedTextField(
        value = value, onValueChange = { onChange(it.replace(',', '.')) }, label = { Text(label) }, singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal), modifier = modifier, colors = fieldColors(),
    )
}

@Composable
private fun RedButton(text: String, modifier: Modifier = Modifier, onClick: () -> Unit) {
    Button(onClick, modifier, colors = ButtonDefaults.buttonColors(containerColor = Dash.Red, contentColor = Color.White)) {
        Text(text, fontFamily = Rajdhani, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun LinkButton(text: String, onClick: () -> Unit) {
    TextButton(onClick) { Text(text, color = Dash.Red, fontFamily = Rajdhani, fontWeight = FontWeight.Bold) }
}

@Composable
private fun ValueRow(label: String, value: String) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp)) {
        Text(label, style = dim, modifier = Modifier.weight(1f))
        Text(value, style = body.copy(fontWeight = FontWeight.SemiBold))
    }
}

@Composable
fun RefuelSheet(tank: TankInfo, refuels: List<Refuel>, onRefuel: (Float, Float?, Boolean) -> FillResult, onDismiss: () -> Unit) {
    var litres by remember { mutableStateOf("") }
    var odo by remember { mutableStateOf("") }
    var result by remember { mutableStateOf<FillResult?>(null) }
    fun send(full: Boolean) {
        val l = litres.toFloatOrNull()
        // Un cuentakilómetros mal escrito no se ignora en silencio.
        val o = odo.trim().takeIf { it.isNotEmpty() }?.let { it.toFloatOrNull() ?: -1f }
        result = when {
            l == null || l <= 0f -> FillResult(false, "Escribe los litros del tique.")
            o != null && o < 0f -> FillResult(false, "Revisa los km del cuadro (sin puntos de millar).")
            else -> onRefuel(l, o, full).also { if (it.ok) { litres = ""; odo = "" } }
        }
    }
    DashSheet(onDismiss) {
        SheetTitle("He repostado")
        Text(
            if (tank.started) "Desde el último lleno la app ha contado %.0f km y %.1f L.".format(tank.km, tank.usedL)
            else "Primer lleno: solo marca el punto de partida. La calibración llega en el siguiente.",
            style = dim,
        )
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            NumberField(litres, "Litros", Modifier.weight(1f)) { litres = it }
            NumberField(odo, "Km totales del cuadro", Modifier.weight(1.4f)) { odo = it }
        }
        Text(
            "Los km del cuadro son opcionales, pero ponlos siempre: así la app descuenta lo que hayas conducido sin ella.",
            style = dim, modifier = Modifier.padding(top = 4.dp),
        )
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            RedButton("LLENO A TOPE", Modifier.weight(1f)) { send(true) }
            OutlinedButton(onClick = { send(false) }, modifier = Modifier.weight(1f)) {
                Text("SOLO UN POCO", fontFamily = Rajdhani, fontWeight = FontWeight.Bold, color = Dash.Text)
            }
        }
        result?.let { Text(it.message, style = body.copy(color = if (it.ok) Dash.Green else Dash.Amber), modifier = Modifier.padding(top = 10.dp)) }
        if (refuels.isNotEmpty()) {
            Spacer(Modifier.height(18.dp))
            Caption("Llenos usados para calibrar")
            val fmt = remember { SimpleDateFormat("d MMM", Locale.getDefault()) }
            refuels.asReversed().forEach { r ->
                Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("${fmt.format(Date(r.epochMs))} · %.1f L · %.0f km".format(r.litres, r.km), style = body)
                        Text(
                            "la app calculaba %.1f L de %.1f".format(r.estimated, r.litres * r.coverage) +
                                if (r.coverage < 0.97) " · vio el %.0f %% de los km".format(r.coverage * 100) else "",
                            style = dim,
                        )
                    }
                    BigNumber(r.l100?.let { "%.1f".format(it) } ?: "--", 18)
                }
            }
        }
    }
}

@Composable
fun PrecisionSheet(
    s: DashState,
    settings: Settings,
    onGps: (Boolean) -> Unit,
    onRealKm: (Float) -> Boolean,
    onSpeedFactor: (Float) -> Unit,
    onClearSpeed: () -> Unit,
    onClearFuel: () -> Unit,
    onRelearn: () -> Unit,
    onRefuel: () -> Unit,
    onDismiss: () -> Unit,
) {
    val p = s.precision
    DashSheet(onDismiss) {
        SheetTitle("Precisión")

        Caption("Velocidad y kilómetros")
        ValueRow("Corrección de la velocidad OBD", "×%.3f".format(p.speedFactor))
        ValueRow("Origen", p.speedRef.label)
        ValueRow("Margen", "±%.1f %%".format(p.distanceSd * 100))
        Row(Modifier.fillMaxWidth().clickable { onGps(!settings.gps) }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Calibrar con el GPS del móvil", style = body)
                Text(
                    "Compara la velocidad real con la del OBD y la corrige sola en unos minutos de carretera. Después puedes " +
                        "quitarlo. También cubre los km si se corta el OBD. No guarda por dónde vas.",
                    style = dim,
                )
            }
            Spacer(Modifier.width(8.dp))
            Switch(checked = settings.gps, onCheckedChange = onGps, colors = SwitchDefaults.colors(checkedTrackColor = Dash.Red, checkedThumbColor = Dash.Text))
        }
        if (settings.gps) ValueRow("GPS", if (p.gpsFresh) "recibiendo · ${p.gpsSamples} muestras" else "sin señal · ${p.gpsSamples} muestras")

        var realKm by remember { mutableStateOf("") }
        var kmMsg by remember { mutableStateOf<String?>(null) }
        Text("Sin GPS: escribe los km reales de este trayecto (cuentakilómetros parcial o mapa).", style = dim, modifier = Modifier.padding(top = 8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            NumberField(realKm, "Km reales (la app lleva %.1f)".format(s.trip.distanceKm), Modifier.weight(1f)) { realKm = it }
            Spacer(Modifier.width(10.dp))
            RedButton("AJUSTAR") {
                val km = realKm.toFloatOrNull()
                kmMsg = if (km != null && onRealKm(km)) "Corregido, también lo ya contado en el trayecto."
                else "Hacen falta al menos 5 km y que la diferencia sea razonable."
            }
        }
        kmMsg?.let { Text(it, style = dim.copy(color = Dash.Amber), modifier = Modifier.padding(top = 4.dp)) }
        if (p.speedRef != SpeedRef.GPS) {
            var f by remember(p.speedFactor) { mutableFloatStateOf(p.speedFactor.toFloat()) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("A mano", style = body, modifier = Modifier.width(64.dp))
                Slider(
                    value = f, onValueChange = { f = it }, onValueChangeFinished = { onSpeedFactor(f) }, valueRange = 0.85f..1.25f, modifier = Modifier.weight(1f),
                    colors = SliderDefaults.colors(thumbColor = Dash.Red, activeTrackColor = Dash.Red, inactiveTrackColor = Dash.Stroke),
                )
                Text("×%.3f".format(f), style = body)
            }
        }
        LinkButton("QUITAR CORRECCIÓN DE VELOCIDAD", onClearSpeed)
        ValueRow(
            "Marchas aprendidas (km/h a 1000 rpm)",
            p.gearRatios.joinToString(" · ") { (r, ok) -> if (ok) "%.1f".format(r) else "–" },
        )

        Spacer(Modifier.height(18.dp))
        Caption("Consumo")
        ValueRow("Método", s.fuelSource.label)
        ValueRow("Margen en este trayecto", "±%.0f %%".format(p.fuelSd * 100))
        ValueRow("Factor gas suave / medio / a fondo", p.fuelFactors.joinToString(" / ") { "%.2f".format(it) })
        ValueRow("Llenos anotados", "${p.refuels.size}")
        ValueRow("Balance de energía", if (p.roadKm > 5) "%.0f km analizados".format(p.roadKm) else "reuniendo datos (%.0f de 5 km)".format(p.roadKm))
        Text(
            "El margen baja con cada lleno anotado. El balance de energía calcula el gasoil necesario según peso, aire, " +
                "rodadura y desnivel, y corrige el valor de fábrica desde el primer día.",
            style = dim,
        )
        Row {
            LinkButton("ANOTAR LLENO", onRefuel)
            LinkButton("BORRAR CALIBRACIÓN", onClearFuel)
        }

        Spacer(Modifier.height(18.dp))
        Caption("Lo que ha aprendido del motor")
        if (s.fuelSource == FuelSource.LOAD || s.fuelSource == FuelSource.NONE) {
            ValueRow("Carga con inyección cero", p.zeroLoad?.let { "%.1f %%".format(it) } ?: "sin aprender")
            Text("Se aprende sola al soltar el gas con la marcha metida unos segundos.", style = dim)
            LinkButton("VOLVER A APRENDER", onRelearn)
        }
        ValueRow("Presión atmosférica", "%.1f kPa".format(p.baroKpa))
        ValueRow("Medida con", p.baroOrigin)
        ValueRow("Llenado de los cilindros", "×%.2f".format(p.airFactor))
    }
}

@Composable
fun SensorsSheet(sensors: List<SensorValue>, onDismiss: () -> Unit) {
    DashSheet(onDismiss) {
        SheetTitle("Sensores de la centralita")
        Text(
            if (sensors.isEmpty()) "Conéctate para ver los sensores."
            else "Todo lo que tu centralita ofrece por OBD (${sensors.size}). Con esta pantalla abierta los relojes van algo más lentos.",
            style = dim,
        )
        Spacer(Modifier.height(8.dp))
        sensors.forEach { v ->
            Row(Modifier.fillMaxWidth().padding(vertical = 5.dp)) {
                Text(v.name, style = body, modifier = Modifier.weight(1f))
                Text(v.text, style = body.copy(fontWeight = FontWeight.Bold, color = if (v.ageS > 90) Dash.TextFaint else Dash.Text))
            }
        }
    }
}

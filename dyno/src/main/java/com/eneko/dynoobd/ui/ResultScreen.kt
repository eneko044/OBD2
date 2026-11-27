package com.eneko.dynoobd.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.eneko.dyno.core.model.VehicleConfig
import com.eneko.dyno.core.physics.Units
import com.eneko.dynoobd.ResultUi
import com.eneko.dynoobd.ui.theme.Dash
import com.eneko.dynoobd.ui.theme.Orbitron
import com.eneko.dynoobd.ui.theme.Rajdhani
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@Composable
fun ResultScreen(
    r: ResultUi,
    onBack: () -> Unit,
    onShare: () -> Unit,
    onReanalyze: (VehicleConfig) -> Unit,
) {
    BackHandler(onBack = onBack)
    val res = r.result
    val v = res.vehicle
    var showPulls by remember { mutableStateOf(true) }
    var showAdjust by remember { mutableStateOf(false) }
    var showText by remember { mutableStateOf(false) }

    Column(
        Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().verticalScroll(rememberScrollState()).padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ Volver", fontFamily = Rajdhani, fontWeight = FontWeight.Bold, color = Dash.TextDim) }
            Spacer(Modifier.weight(1f))
            Dim(SimpleDateFormat("dd/MM/yyyy HH:mm", Locale("es", "ES")).format(Date(r.session.createdAtMs)))
        }
        Text(v.name.uppercase(), color = Dash.Text, fontFamily = Orbitron, fontWeight = FontWeight.Black, fontSize = 20.sp)

        if (!res.hasPower) {
            Panel {
                Body("No hay tirones válidos, así que no se puede calcular la potencia.", weight = FontWeight.Bold)
                res.pulls.forEach { p -> Dim("Tirón ${p.index}: ${p.excluded ?: "?"}") }
                res.warnings.forEach { Dim("• $it") }
            }
        } else {
            Panel {
                Row(verticalAlignment = Alignment.Bottom) {
                    Column(Modifier.weight(1f)) {
                        BigNumber(fmt(res.peakCvDin, 1), "CV", Dash.Red, 40)
                        Dim("a ${res.peakRpm.roundToInt()} rpm · DIN 70020", size = 14)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        BigNumber(fmt(res.peakTorqueDin), "Nm", Dash.Text, 30)
                        Dim("a ${res.peakTorqueRpm.roundToInt()} rpm", size = 14)
                    }
                }
                Spacer(Modifier.height(6.dp))
                val unc = res.peakCvDin * res.uncertaintyPct / 100
                Body(
                    "± ${fmt(unc)} CV (±${fmt(res.uncertaintyPct, 1)} %) · fiabilidad ${res.confidence}",
                    color = when (res.confidence) {
                        "alta" -> Dash.Green
                        "media" -> Dash.Amber
                        else -> Dash.RedSoft
                    },
                    weight = FontWeight.Bold,
                )
                Spacer(Modifier.height(6.dp))
                KeyValue("Potencia en rueda", "${fmt(res.peakWheelCv, 1)} CV")
                KeyValue("Sin corregir", "${fmt(res.peakCvRaw, 1)} CV")
                KeyValue(res.cfSecondaryName, "${fmt(res.peakCvSecondary, 1)} CV")
                v.ratedPowerCv?.let { rated ->
                    val pct = (res.peakCvDin / rated - 1) * 100
                    KeyValue("Oficial", "${fmt(rated)} CV (${if (pct >= 0) "+" else ""}${fmt(pct, 1)} %)", if (pct < -8) Dash.Amber else Dash.Text)
                }
            }

            Panel(title = "Curvas") {
                DynoChart(res, showPulls)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Legend(Dash.Red, "Potencia (CV)")
                    Spacer(Modifier.width(10.dp))
                    Legend(Dash.Text, "Par (Nm)")
                    if (showPulls) {
                        Spacer(Modifier.width(10.dp))
                        Legend(Dash.Amber, "Rueda")
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Dim("Ver cada tirón y la potencia en rueda", modifier = Modifier.weight(1f))
                    Switch(checked = showPulls, onCheckedChange = { showPulls = it }, colors = SwitchDefaults.colors(checkedTrackColor = Dash.Red))
                }
            }
        }

        if (res.pulls.isNotEmpty()) {
            Panel(title = "Tirones") {
                res.pulls.forEach { p ->
                    Column(Modifier.padding(vertical = 3.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Dot(if (p.valid) Dash.Green else Dash.TextFaint)
                            Spacer(Modifier.width(8.dp))
                            Body("${p.index}. ${p.gear?.let { "${it}ª" } ?: ""} sentido ${p.direction}", modifier = Modifier.weight(1f))
                            Body("${fmt(Units.kwToCv(p.peakEngineKw) * res.cfDin, 1)} CV", weight = FontWeight.Bold, color = if (p.valid) Dash.Text else Dash.TextDim)
                        }
                        Dim(
                            "${p.rpm.first().roundToInt()}-${p.rpm.last().roundToInt()} rpm · ${p.speedKmhFrom.roundToInt()}-${p.speedKmhTo.roundToInt()} km/h · " +
                                "${fmt(p.rateHz, 1)} lect/s" + (p.excluded?.let { " · descartado: $it" } ?: "") +
                                (if (p.warnings.isNotEmpty()) " · " + p.warnings.joinToString() else ""),
                            size = 13, modifier = Modifier.padding(start = 18.dp),
                        )
                    }
                }
            }
        }

        if (res.uncertainty.isNotEmpty()) {
            Panel(title = "De dónde sale el margen de error") {
                val max = res.uncertainty.maxOf { it.second }.coerceAtLeast(0.1)
                res.uncertainty.sortedByDescending { it.second }.forEach { (k, x) ->
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(vertical = 2.dp)) {
                        Dim(k, size = 13, modifier = Modifier.weight(1f))
                        Box(Modifier.width(80.dp).height(8.dp).background(Dash.PanelHi, RoundedCornerShape(4.dp))) {
                            Box(Modifier.fillMaxHeight().fillMaxWidth((x / max).toFloat().coerceIn(0.02f, 1f)).background(Dash.RedSoft, RoundedCornerShape(4.dp)))
                        }
                        Spacer(Modifier.width(6.dp))
                        Body("${fmt(x, 1)} %", size = 13, modifier = Modifier.width(48.dp))
                    }
                }
                Dim("Lo que más pesa es lo que más conviene mejorar: pesar el coche, más tirones en los dos sentidos, la deceleración…", size = 13)
            }
        }

        if (res.diagnostics.isNotEmpty()) {
            Panel(title = "Diagnóstico") {
                var group = ""
                res.diagnostics.forEach { d ->
                    if (d.group != group) {
                        group = d.group
                        Spacer(Modifier.height(6.dp))
                        Text(group, color = Dash.TextDim, fontFamily = Rajdhani, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    }
                    Column(Modifier.padding(vertical = 3.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Dot(statusColor(d.status))
                            Spacer(Modifier.width(8.dp))
                            Body(d.title, modifier = Modifier.weight(1f), size = 14)
                            Body(d.value, weight = FontWeight.Bold, size = 14)
                        }
                        if (d.detail.isNotBlank()) Dim(d.detail, size = 13, modifier = Modifier.padding(start = 18.dp))
                    }
                }
            }
        }

        if (res.warnings.isNotEmpty()) {
            Panel(title = "Avisos") {
                res.warnings.forEach { Body("• $it", size = 14, color = Dash.Amber) }
            }
        }

        Panel(title = "Datos usados") {
            KeyValue("Masa en la prueba", "${fmt(v.totalMassKg)} kg")
            KeyValue("Rendimiento transmisión", "${fmt(res.drivetrainEff * 100)} %")
            KeyValue("Inercia motor", "${fmt(res.engineInertia, 2)} kg·m² (${res.engineInertiaSource})")
            KeyValue("Resistencia", if (res.roadLoad.measured) "medida" else "típica")
            KeyValue("Cx·S / rodadura", "${fmt(res.roadLoad.cdA, 2)} m² / ${"%.4f".format(res.roadLoad.crr)}")
            KeyValue("Ambiente", "${fmt(r.session.ambient.tempC, 1)} °C · ${fmt(r.session.ambient.pressureHpa)} hPa")
            KeyValue("Factor DIN", "%.3f".format(res.cfDin))
            Spacer(Modifier.height(6.dp))
            SecondaryButton("Ajustar masa / transmisión y recalcular", { showAdjust = true })
        }

        PrimaryButton("Compartir informe y datos", onShare)
        Dim(
            "Se comparten dos archivos: el informe en texto y los datos brutos (.json) con todas las lecturas. " +
                "Con el .json se puede rehacer el cálculo con más detalle.",
            size = 13,
        )
        TextButton(onClick = { showText = !showText }) { Text(if (showText) "Ocultar informe en texto" else "Ver informe en texto", fontFamily = Rajdhani, color = Dash.RedSoft) }
        if (showText) {
            Text(r.report, color = Dash.TextDim, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, fontSize = 10.sp, lineHeight = 13.sp)
        }
        Spacer(Modifier.height(30.dp))
    }

    if (showAdjust) {
        var mass by remember { mutableStateOf(v.massKg) }
        var extra by remember { mutableStateOf(v.extraKg) }
        var eff by remember { mutableStateOf(v.drivetrainEff?.times(100)) }
        var je by remember { mutableStateOf(v.engineInertia) }
        AlertDialog(
            onDismissRequest = { showAdjust = false },
            title = { Text("Recalcular", fontFamily = Rajdhani, fontWeight = FontWeight.Bold) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    NumberField("Masa en orden de marcha", mass, { it?.let { m -> mass = m } }, Modifier.fillMaxWidth(), suffix = "kg")
                    NumberField("Peso extra", extra, { extra = it ?: 0.0 }, Modifier.fillMaxWidth(), suffix = "kg")
                    NumberField("Rendimiento transmisión", eff, { eff = it }, Modifier.fillMaxWidth(), placeholder = "auto (${fmt(v.copy(drivetrainEff = null).drivetrainEffUsed * 100)})", suffix = "%")
                    NumberField("Inercia motor", je, { je = it }, Modifier.fillMaxWidth(), decimals = 2, placeholder = "auto", suffix = "kg·m²")
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    showAdjust = false
                    onReanalyze(
                        v.copy(
                            massKg = mass.coerceIn(400.0, 4000.0), extraKg = extra,
                            drivetrainEff = eff?.div(100)?.takeIf { it in 0.6..1.0 },
                            engineInertia = je?.takeIf { it in 0.02..2.0 },
                        ),
                    )
                }) { Text("Recalcular") }
            },
            dismissButton = { TextButton(onClick = { showAdjust = false }) { Text("Cancelar") } },
        )
    }
}

@Composable
private fun Legend(color: androidx.compose.ui.graphics.Color, text: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(14.dp).height(3.dp).background(color))
        Spacer(Modifier.width(4.dp))
        Dim(text, size = 12)
    }
}

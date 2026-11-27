package com.eneko.dynoobd.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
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
import com.eneko.dyno.core.model.Drive
import com.eneko.dyno.core.model.Fuel
import com.eneko.dyno.core.model.TireSize
import com.eneko.dyno.core.model.Transmission
import com.eneko.dyno.core.model.VehicleConfig
import com.eneko.dynoobd.ui.theme.Dash
import com.eneko.dynoobd.ui.theme.Orbitron
import com.eneko.dynoobd.ui.theme.Rajdhani

/** Edición del perfil del coche. */
@Composable
fun VehicleScreen(
    initial: VehicleConfig,
    isNew: Boolean,
    onSave: (VehicleConfig) -> Unit,
    onDelete: (() -> Unit)?,
    onCancel: () -> Unit,
) {
    BackHandler(onBack = onCancel)
    var v by remember { mutableStateOf(initial) }
    var tireText by remember { mutableStateOf(initial.tire.toString()) }
    var showAdvanced by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    val tireOk = TireSize.parse(tireText) != null

    Column(
        Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .verticalScroll(rememberScrollState())
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(if (isNew) "NUEVO COCHE" else "PERFIL DEL COCHE", color = Dash.Text, fontFamily = Orbitron, fontWeight = FontWeight.Black, fontSize = 20.sp)

        Panel(title = "Datos básicos") {
            LabeledField("Nombre", v.name, { v = v.copy(name = it) }, Modifier.fillMaxWidth())
            Spacer(Modifier.height(8.dp))
            NumberField("Masa en orden de marcha", v.massKg, { it?.let { m -> v = v.copy(massKg = m) } }, Modifier.fillMaxWidth(), suffix = "kg")
            Dim(
                "La de la ficha técnica o el permiso de circulación (campo G). Ya incluye 75 kg de conductor y el depósito casi lleno. " +
                    "Si puedes pesar el coche en una báscula, mejor: es el dato que más influye.",
                size = 13,
            )
            Spacer(Modifier.height(8.dp))
            NumberField("Peso extra habitual (más conductor, acompañantes, carga)", v.extraKg, { v = v.copy(extraKg = it ?: 0.0) }, Modifier.fillMaxWidth(), suffix = "kg")
            Dim("Se puede cambiar en cada medición.", size = 13)
            Spacer(Modifier.height(8.dp))
            LabeledField("Neumáticos", tireText, {
                tireText = it
                TireSize.parse(it)?.let { t -> v = v.copy(tire = t) }
            }, Modifier.fillMaxWidth(), placeholder = "205/55 R16")
            if (!tireOk) Body("Formato: ancho/perfil Rllanta, p. ej. 205/55 R16", color = Dash.Amber, size = 13)
        }

        Panel(title = "Motor") {
            Dim("Combustible")
            ChoiceRow(Fuel.entries.toList(), v.fuel, { it.label }) { v = v.copy(fuel = it) }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Body("Turbo", modifier = Modifier.weight(1f))
                Switch(checked = v.turbo, onCheckedChange = { v = v.copy(turbo = it) }, colors = SwitchDefaults.colors(checkedTrackColor = Dash.Red))
            }
            NumberField("Régimen máximo (corte)", v.redlineRpm, { it?.let { r -> v = v.copy(redlineRpm = r) } }, Modifier.fillMaxWidth(), suffix = "rpm")
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                NumberField("Potencia oficial", v.ratedPowerCv, { v = v.copy(ratedPowerCv = it) }, Modifier.weight(1f), suffix = "CV")
                NumberField("Par oficial", v.ratedTorqueNm, { v = v.copy(ratedTorqueNm = it) }, Modifier.weight(1f), suffix = "Nm")
            }
            Dim("Opcional: solo para comparar el resultado.", size = 13)
        }

        Panel(title = "Transmisión") {
            Dim("Tracción")
            ChoiceRow(Drive.entries.toList(), v.drive, { it.label }) { v = v.copy(drive = it) }
            Spacer(Modifier.height(6.dp))
            Dim("Cambio")
            ChoiceRow(Transmission.entries.toList(), v.transmission, { it.label.substringBefore(" (") }) { v = v.copy(transmission = it) }
        }

        Panel(title = "Avanzado") {
            if (!showAdvanced) {
                Dim("Valores que la app estima sola. Cámbialos solo si los conoces.", size = 13)
                TextButton(onClick = { showAdvanced = true }) { Text("Mostrar", fontFamily = Rajdhani, color = Dash.RedSoft) }
            } else {
                NumberField(
                    "Rendimiento transmisión", v.drivetrainEff?.times(100), { v = v.copy(drivetrainEff = it?.div(100)?.takeIf { e -> e in 0.6..1.0 }) },
                    Modifier.fillMaxWidth(), placeholder = fmt(v.copy(drivetrainEff = null).drivetrainEffUsed * 100), suffix = "%",
                )
                Dim("Caja y diferencial (la rodadura de los neumáticos ya se mide aparte). Típico: 94 % delantera manual, 89 % 4x4.", size = 13)
                Spacer(Modifier.height(6.dp))
                NumberField(
                    "Inercia del motor y volante", v.engineInertia, { v = v.copy(engineInertia = it?.takeIf { j -> j in 0.02..2.0 }) },
                    Modifier.fillMaxWidth(), decimals = 2, placeholder = fmt(v.copy(engineInertia = null).engineInertiaUsed, 2), suffix = "kg·m²",
                )
                Dim("Si haces tirones en dos marchas distintas, la app la mide sola.", size = 13)
                Spacer(Modifier.height(6.dp))
                NumberField(
                    "Inercia de cada rueda", v.wheelInertiaEach, { v = v.copy(wheelInertiaEach = it?.takeIf { j -> j in 0.2..5.0 }) },
                    Modifier.fillMaxWidth(), decimals = 2, placeholder = fmt(v.copy(wheelInertiaEach = null).wheelInertiaUsed, 2), suffix = "kg·m²",
                )
                Spacer(Modifier.height(6.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    NumberField("Cx·S", v.cdA, { v = v.copy(cdA = it?.takeIf { c -> c in 0.2..2.0 }) }, Modifier.weight(1f), decimals = 2, placeholder = "0,68", suffix = "m²")
                    NumberField("Rodadura", v.crr, { v = v.copy(crr = it?.takeIf { c -> c in 0.003..0.04 }) }, Modifier.weight(1f), decimals = 4, placeholder = "0,0115")
                }
                Dim("Solo se usan si no haces la prueba de deceleración.", size = 13)
            }
        }

        PrimaryButton("Guardar", { onSave(v) }, enabled = v.name.isNotBlank() && v.massKg in 400.0..4000.0 && tireOk)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            SecondaryButton("Cancelar", onCancel)
            if (onDelete != null) SecondaryButton("Borrar perfil", { confirmDelete = true })
        }
        if (confirmDelete && onDelete != null) {
            Body("¿Seguro? Pulsa otra vez para borrar.", color = Dash.Amber)
            SecondaryButton("Sí, borrar", onDelete)
        }
        Spacer(Modifier.height(30.dp))
    }
}

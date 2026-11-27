package com.eneko.dynoobd.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CheckboxDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.eneko.dyno.core.physics.Status
import com.eneko.dynoobd.ui.theme.Dash
import com.eneko.dynoobd.ui.theme.Orbitron
import com.eneko.dynoobd.ui.theme.Rajdhani
import java.util.Locale

val PanelShape = RoundedCornerShape(16.dp)

@Composable
fun Panel(modifier: Modifier = Modifier, title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier
            .fillMaxWidth()
            .background(Dash.Panel, PanelShape)
            .border(1.dp, Dash.Stroke, PanelShape)
            .padding(14.dp),
    ) {
        if (title != null) {
            Text(title.uppercase(), color = Dash.TextDim, fontFamily = Orbitron, fontWeight = FontWeight.Bold, fontSize = 11.sp, letterSpacing = 1.5.sp)
            Spacer(Modifier.height(8.dp))
        }
        content()
    }
}

@Composable
fun Body(text: String, color: Color = Dash.Text, size: Int = 15, weight: FontWeight = FontWeight.Medium, modifier: Modifier = Modifier) {
    Text(text, color = color, fontFamily = Rajdhani, fontWeight = weight, fontSize = size.sp, lineHeight = (size * 1.3).sp, modifier = modifier)
}

@Composable
fun Dim(text: String, size: Int = 13, modifier: Modifier = Modifier) = Body(text, Dash.TextDim, size, modifier = modifier)

@Composable
fun BigNumber(value: String, unit: String, color: Color = Dash.Text, size: Int = 34) {
    Row(verticalAlignment = Alignment.Bottom) {
        Text(value, color = color, fontFamily = Orbitron, fontWeight = FontWeight.Black, fontSize = size.sp)
        Spacer(Modifier.width(4.dp))
        Text(unit, color = Dash.TextDim, fontFamily = Rajdhani, fontWeight = FontWeight.SemiBold, fontSize = (size * 0.45).sp, modifier = Modifier.padding(bottom = 4.dp))
    }
}

@Composable
fun PrimaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true, color: Color = Dash.Red) {
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.fillMaxWidth().height(54.dp),
        shape = RoundedCornerShape(14.dp),
        colors = ButtonDefaults.buttonColors(containerColor = color, contentColor = Color.White, disabledContainerColor = Dash.PanelHi),
    ) {
        Text(text.uppercase(), fontFamily = Orbitron, fontWeight = FontWeight.Bold, fontSize = 14.sp, letterSpacing = 1.sp)
    }
}

@Composable
fun SecondaryButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    OutlinedButton(onClick = onClick, enabled = enabled, modifier = modifier, shape = RoundedCornerShape(12.dp)) {
        Text(text, fontFamily = Rajdhani, fontWeight = FontWeight.Bold, fontSize = 15.sp, color = if (enabled) Dash.Text else Dash.TextFaint)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun <T> ChoiceRow(options: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())) {
        options.forEach { o ->
            FilterChip(
                selected = o == selected,
                onClick = { onSelect(o) },
                label = { Text(label(o), fontFamily = Rajdhani, fontWeight = FontWeight.Bold, fontSize = 14.sp) },
                colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Dash.RedDeep, selectedLabelColor = Color.White),
            )
        }
    }
}

@Composable
fun CheckRow(text: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier.fillMaxWidth().clickable { onChange(!checked) }.padding(vertical = 2.dp),
    ) {
        Checkbox(checked = checked, onCheckedChange = onChange, colors = CheckboxDefaults.colors(checkedColor = Dash.Red))
        Body(text, size = 15)
    }
}

/** Campo numérico que acepta coma o punto. */
@Composable
fun NumberField(
    label: String,
    value: Double?,
    onValue: (Double?) -> Unit,
    modifier: Modifier = Modifier,
    decimals: Int = 0,
    placeholder: String? = null,
    suffix: String? = null,
) {
    var text by remember(value == null) { mutableStateOf(value?.let { fmt(it, decimals) } ?: "") }
    OutlinedTextField(
        value = text,
        onValueChange = { t ->
            text = t
            onValue(t.replace(',', '.').trim().toDoubleOrNull())
        },
        label = { Text(label, fontFamily = Rajdhani) },
        placeholder = if (placeholder != null) {
            { Text(placeholder, fontFamily = Rajdhani, color = Dash.TextFaint) }
        } else {
            null
        },
        suffix = if (suffix != null) {
            { Text(suffix, fontFamily = Rajdhani, color = Dash.TextDim) }
        } else {
            null
        },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        textStyle = TextStyle(fontFamily = Rajdhani, fontWeight = FontWeight.Bold, fontSize = 17.sp, color = Dash.Text),
        modifier = modifier,
    )
}

@Composable
fun LabeledField(label: String, value: String, onValue: (String) -> Unit, modifier: Modifier = Modifier, placeholder: String? = null) {
    OutlinedTextField(
        value = value,
        onValueChange = onValue,
        label = { Text(label, fontFamily = Rajdhani) },
        placeholder = if (placeholder != null) {
            { Text(placeholder, fontFamily = Rajdhani, color = Dash.TextFaint) }
        } else {
            null
        },
        singleLine = true,
        textStyle = TextStyle(fontFamily = Rajdhani, fontWeight = FontWeight.Bold, fontSize = 17.sp, color = Dash.Text),
        modifier = modifier,
    )
}

fun fmt(x: Double, decimals: Int = 0): String = if (decimals == 0) "%.0f".format(Locale.ROOT, x) else "%.${decimals}f".format(Locale("es", "ES"), x)

fun statusColor(s: Status) = when (s) {
    Status.OK -> Dash.Green
    Status.INFO -> Dash.Blue
    Status.WARN -> Dash.Amber
    Status.BAD -> Dash.Red
}

@Composable
fun Dot(color: Color, size: Int = 10) {
    Box(Modifier.size(size.dp).background(color, CircleShape))
}

/** Línea de instrucciones numerada. */
@Composable
fun Steps(vararg lines: String) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        lines.forEachIndexed { i, l ->
            Row {
                Text("${i + 1}", color = Dash.Red, fontFamily = Orbitron, fontWeight = FontWeight.Bold, fontSize = 14.sp, modifier = Modifier.width(22.dp))
                Body(l, size = 15)
            }
        }
    }
}

/** Banner del estado en curso (grande, para leerlo de un vistazo). */
@Composable
fun StatusBanner(text: String, hot: Boolean) {
    if (text.isBlank()) return
    Box(
        Modifier
            .fillMaxWidth()
            .background(if (hot) Dash.RedDeep else Dash.PanelHi, PanelShape)
            .padding(14.dp),
    ) {
        Body(text, size = if (hot) 20 else 16, weight = FontWeight.Bold)
    }
}

@Composable
fun KeyValue(key: String, value: String, color: Color = Dash.Text) {
    Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
        Dim(key, size = 14, modifier = Modifier.weight(1f))
        Body(value, color = color, size = 15, weight = FontWeight.Bold)
    }
}

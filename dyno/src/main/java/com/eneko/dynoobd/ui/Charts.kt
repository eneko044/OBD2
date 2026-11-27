package com.eneko.dynoobd.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.eneko.dyno.core.physics.DynoResult
import com.eneko.dyno.core.physics.Units
import com.eneko.dynoobd.ui.theme.Dash
import com.eneko.dynoobd.ui.theme.Rajdhani
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max

/**
 * Hoja de banco: potencia (rojo, eje izquierdo, CV) y par (blanco, eje derecho, Nm) frente a rpm.
 * Con [showPulls] se dibuja cada tirón en tenue y la potencia en rueda en discontinua.
 */
@Composable
fun DynoChart(r: DynoResult, showPulls: Boolean, modifier: Modifier = Modifier) {
    val tm = rememberTextMeasurer()
    Canvas(modifier.fillMaxWidth().height(280.dp)) {
        val curve = r.curve
        if (curve.isEmpty()) return@Canvas
        val left = 44.dp.toPx()
        val right = size.width - 44.dp.toPx()
        val top = 12.dp.toPx()
        val bottom = size.height - 26.dp.toPx()

        val rpmMin = floor(curve.first().rpm / 500) * 500
        val rpmMax = ceil(curve.last().rpm / 500) * 500
        val pulls = r.pulls.filter { it.valid }
        val cvMaxData = max(curve.maxOf { Units.kwToCv(it.engineKwCorr) }, if (showPulls) pulls.maxOfOrNull { Units.kwToCv(it.peakEngineKw) * r.cfDin } ?: 0.0 else 0.0)
        val cvMax = ceil(cvMaxData * 1.1 / 20) * 20
        val nmMax = ceil(curve.maxOf { it.torqueNmCorr } * 1.15 / 50) * 50

        fun x(rpm: Double) = (left + (rpm - rpmMin) / (rpmMax - rpmMin) * (right - left)).toFloat()
        fun yCv(cv: Double) = (bottom - cv / cvMax * (bottom - top)).toFloat()
        fun yNm(nm: Double) = (bottom - nm / nmMax * (bottom - top)).toFloat()

        val label = TextStyle(color = Dash.TextDim, fontFamily = Rajdhani, fontWeight = FontWeight.SemiBold, fontSize = 11.sp)

        // Rejilla
        val gridColor = Color.White.copy(alpha = 0.07f)
        var rpm = rpmMin
        while (rpm <= rpmMax + 1) {
            drawLine(gridColor, Offset(x(rpm), top), Offset(x(rpm), bottom), 1f)
            if (((rpm - rpmMin) / 500).toInt() % 2 == 0 || rpmMax - rpmMin <= 3000) {
                text(tm, "%.0f".format(rpm), x(rpm), bottom + 4.dp.toPx(), label, center = true)
            }
            rpm += 500
        }
        val steps = 5
        for (i in 0..steps) {
            val cv = cvMax * i / steps
            val y = yCv(cv)
            drawLine(gridColor, Offset(left, y), Offset(right, y), 1f)
            text(tm, "%.0f".format(cv), left - 6.dp.toPx(), y - 7.dp.toPx(), label.copy(color = Dash.RedSoft), alignRight = true)
            text(tm, "%.0f".format(nmMax * i / steps), right + 6.dp.toPx(), y - 7.dp.toPx(), label)
        }
        text(tm, "CV", left - 6.dp.toPx(), top - 2.dp.toPx(), label.copy(color = Dash.RedSoft, fontWeight = FontWeight.Bold), alignRight = true)
        text(tm, "Nm", right + 6.dp.toPx(), top - 2.dp.toPx(), label.copy(fontWeight = FontWeight.Bold))

        // Tirones individuales
        if (showPulls) {
            for (p in pulls) {
                val pathP = Path()
                val pathT = Path()
                for (i in p.rpm.indices) {
                    val xx = x(p.rpm[i])
                    val cv = Units.kwToCv(p.engineKw[i]) * r.cfDin
                    val nm = p.torqueNm(i) * r.cfDin
                    if (i == 0) {
                        pathP.moveTo(xx, yCv(cv)); pathT.moveTo(xx, yNm(nm))
                    } else {
                        pathP.lineTo(xx, yCv(cv)); pathT.lineTo(xx, yNm(nm))
                    }
                }
                drawPath(pathP, Dash.Red.copy(alpha = 0.28f), style = Stroke(1.5.dp.toPx()))
                drawPath(pathT, Color.White.copy(alpha = 0.18f), style = Stroke(1.5.dp.toPx()))
            }
            // Potencia en rueda
            val w = Path()
            curve.forEachIndexed { i, c ->
                val xx = x(c.rpm)
                val yy = yCv(Units.kwToCv(c.wheelKw))
                if (i == 0) w.moveTo(xx, yy) else w.lineTo(xx, yy)
            }
            drawPath(w, Dash.Amber.copy(alpha = 0.8f), style = Stroke(1.5.dp.toPx(), pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f))))
        }

        // Curvas finales
        val pw = Path()
        val tq = Path()
        curve.forEachIndexed { i, c ->
            val xx = x(c.rpm)
            if (i == 0) {
                pw.moveTo(xx, yCv(Units.kwToCv(c.engineKwCorr))); tq.moveTo(xx, yNm(c.torqueNmCorr))
            } else {
                pw.lineTo(xx, yCv(Units.kwToCv(c.engineKwCorr))); tq.lineTo(xx, yNm(c.torqueNmCorr))
            }
        }
        drawPath(tq, Dash.Text, style = Stroke(2.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))
        drawPath(pw, Dash.Red, style = Stroke(3.5.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round))

        // Máximos
        drawCircle(Dash.Red, 5.dp.toPx(), Offset(x(r.peakRpm), yCv(r.peakCvDin)))
        drawCircle(Dash.Text, 4.dp.toPx(), Offset(x(r.peakTorqueRpm), yNm(r.peakTorqueDin)))
    }
}

private fun DrawScope.text(tm: TextMeasurer, s: String, x: Float, y: Float, style: TextStyle, center: Boolean = false, alignRight: Boolean = false) {
    val layout = tm.measure(s, style)
    val dx = when {
        center -> -layout.size.width / 2f
        alignRight -> -layout.size.width.toFloat()
        else -> 0f
    }
    drawText(layout, topLeft = Offset(x + dx, y))
}

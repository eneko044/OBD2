package com.eneko.toledoobd.obd

import com.eneko.toledoobd.data.EnginePreset
import com.eneko.toledoobd.data.Gearbox
import com.eneko.toledoobd.engine.TelemetryEngine
import com.eneko.toledoobd.engine.VirtualCar
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.InputStream
import java.io.OutputStream

/** ELM327 de mentira delante del coche virtual: prueba el camino completo, de texto a kilómetros. */
class FakeElmTest {
    private class Elm(val can: Boolean, val car: VirtualCar) {
        private val out = ArrayDeque<Int>()
        private val cmd = StringBuilder()
        val input = object : InputStream() {
            override fun available() = synchronized(out) { out.size }
            override fun read() = synchronized(out) { out.removeFirstOrNull() ?: -1 }
        }
        val output = object : OutputStream() {
            override fun write(b: Int) {
                if (b.toChar() == '\r') { val c = cmd.toString(); cmd.clear(); val r = answer(c) + "\r\r>"; synchronized(out) { r.forEach { out += it.code } } } else cmd.append(b.toChar())
            }
        }

        private fun bytes(pid: Int): String? {
            if (pid == 0) return "183B8000".takeIf { !can } ?: "183B8000"
            val x = car.read(pid) ?: return null
            return when (pid) {
                Pid.RPM -> "%04X".format((x * 4).toInt())
                Pid.MAF -> "%04X".format((x * 100).toInt())
                Pid.LOAD -> "%02X".format(Math.round(x * 2.55).toInt())
                Pid.IAT, Pid.COOLANT -> "%02X".format((x + 40).toInt())
                else -> "%02X".format(x.toInt())
            }
        }

        private fun answer(c: String): String = when {
            c == "ATDPN" -> if (can) "A6" else "A5"
            c == "ATDP" -> if (can) "AUTO,ISO 15765-4" else "AUTO,ISO 14230-4 (KWP FAST)"
            c == "ATRV" -> "14.1V"
            c.startsWith("AT") -> "OK"
            c.startsWith("01") -> {
                val pids = c.drop(2).let { if (it.length % 2 == 1) it.dropLast(1) else it }.chunked(2).map { it.toInt(16) }
                if (pids.size > 1 && !can) "NO DATA"
                else {
                    val body = pids.mapNotNull { p -> bytes(p)?.let { "%02X".format(p) + it } }.joinToString("")
                    val p = "41$body"
                    if (body.isEmpty()) "NO DATA"
                    else if (p.length <= 14) p
                    else "%03X\r".format(p.length / 2) + (listOf(p.take(12)) + p.drop(12).chunked(14).map { it.padEnd(14, '0') }).withIndex().joinToString("\r") { "%X:%s".format(it.index, it.value) }
                }
            }
            else -> "?"
        }
    }

    private fun run(can: Boolean) = runBlocking {
        val car = VirtualCar(9); car.profile = VirtualCar.ROAD
        repeat(3000) { car.step(0.02) }
        val elm = Elm(can, car)
        val s = ObdSession(ElmIo(elm.input, elm.output) {}) {}
        s.initialize {}
        assertEquals(can, s.isCan)
        assertEquals(if (can) 6 else 1, s.batch)
        assertTrue(VirtualCar.SUP.all { it in s.supported })
        val e = TelemetryEngine(EnginePreset.ASV_STAGE1, Gearbox.TOLEDO_02J); e.setSpeedFactor(1 / 0.91)
        val sched = PidScheduler(s.supported, Pid.LOAD, null)
        val d0 = car.d; val f0 = car.fuelL
        repeat(2500) {
            val pids = sched.next(car.t, s.batch)
            val got = if (pids[0] == Pid.VOLTAGE) { s.voltage(); emptyMap() } else s.queryMany(pids)
            for (p in pids) sched.done(p, car.t, p in got || p == Pid.VOLTAGE)
            for ((p, b) in got) PidCatalog.decode(p, b)?.let { e.onPid(p, it, car.t) }
            repeat(10) { car.step(0.02) }
        }
        val t = e.snapshot(car.t).trip
        assertEquals(1.0, t.distanceKm / ((car.d - d0) / 1000), 0.015)
        assertEquals(1.0, t.fuelL / (car.fuelL - f0), 0.25)
    }

    @Test fun kLineEndToEnd() = run(can = false)
    @Test fun canEndToEnd() = run(can = true)
}

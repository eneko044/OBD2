package com.eneko.dyno.core

import com.eneko.dyno.core.json.JObj
import com.eneko.dyno.core.json.Json
import com.eneko.dyno.core.model.Ambient
import com.eneko.dyno.core.model.TireSize
import com.eneko.dyno.core.obd.ObdParser
import com.eneko.dyno.core.obd.ObdPid
import com.eneko.dyno.core.physics.Corrections
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ParserTest {
    @Test
    fun singlePid() {
        assertArrayEquals(intArrayOf(0x1A, 0xF8), ObdParser.parsePid("410C1AF8\r\r", 0x0C))
        assertArrayEquals(intArrayOf(0x1A, 0xF8), ObdParser.parsePid("41 0C 1A F8 \r", 0x0C))
        assertNull(ObdParser.parsePid("NO DATA\r", 0x0C))
    }

    @Test
    fun multiPidSingleFrame() {
        val m = ObdParser.parseMulti("410C1AF80D32\r", listOf(ObdPid.RPM, ObdPid.SPEED))
        assertEquals(0x1AF8 / 4.0, ObdPid.RPM.decode(m[ObdPid.RPM]!!), 0.01)
        assertEquals(50.0, ObdPid.SPEED.decode(m[ObdPid.SPEED]!!), 0.01)
    }

    @Test
    fun multiPidMultiFrameAndTwoEcus() {
        val raw = "00A\r0:410C1AF80D32\r1:0B650F4400\r410D33\r"
        val pids = listOf(ObdPid.RPM, ObdPid.SPEED, ObdPid.MAP, ObdPid.IAT)
        val m = ObdParser.parseMulti(raw, pids)
        assertEquals(4, m.size)
        assertEquals(50.0, ObdPid.SPEED.decode(m[ObdPid.SPEED]!!), 0.01) // manda la primera
        assertEquals(0x65.toDouble(), ObdPid.MAP.decode(m[ObdPid.MAP]!!), 0.01)
        assertEquals(0x44 - 40.0, ObdPid.IAT.decode(m[ObdPid.IAT]!!), 0.01)
    }

    @Test
    fun supportedMask() {
        val sup = ObdParser.parseSupportedAll("SEARCHING...\r4100BE3FA813\r", 0)!!
        assertTrue(0x0C in sup && 0x0D in sup && 0x20 in sup)
    }

    @Test
    fun dtcsCanAndKline() {
        assertEquals(listOf("P0133", "P0420"), ObdParser.parseDtcs("43020133042000\r", true))
        assertEquals(listOf("P0101"), ObdParser.parseDtcs("43010100000000\r", false))
        assertEquals(emptyList<String>(), ObdParser.parseDtcs("4300\r", true))
    }

    @Test
    fun tireAndCorrections() {
        val t = TireSize.parse("205/55 R16")!!
        assertEquals(0.632, t.diameterM, 0.001)
        assertEquals(1.0, Corrections.din70020(Ambient(20.0, 1013.0)), 1e-6)
        assertTrue(Corrections.din70020(Ambient(30.0, 980.0)) > 1.04)
        assertEquals(1.0, Corrections.saeJ1349(Ambient(25.0, 990.0 + Corrections.vaporHpa(Ambient(25.0, 1000.0, 50.0)), 50.0)), 0.002)
        assertEquals(1.204, Corrections.airDensity(Ambient(20.0, 1013.25, 0.0)), 0.003)
    }

    @Test
    fun jsonRoundTrip() {
        val m = mapOf("a" to 1.5, "b" to listOf(1, 2, "x\"y"), "c" to doubleArrayOf(0.1, 2.0, 1e-7), "d" to null, "e" to true)
        val o = JObj.parse(Json.write(m, pretty = true))
        assertEquals(1.5, o.num("a")!!, 0.0)
        assertEquals("x\"y", o.list("b")[2])
        assertEquals(1e-7, o.doubles("c")[2], 1e-12)
        assertTrue(o.bool("e")!!)
    }
}

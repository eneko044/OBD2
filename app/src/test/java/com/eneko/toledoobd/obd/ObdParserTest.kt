package com.eneko.toledoobd.obd

import com.eneko.toledoobd.data.FuelModel
import com.eneko.toledoobd.data.LiveData
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ObdParserTest {

    @Test
    fun parsesRpmWithAndWithoutSpaces() {
        assertArrayEquals(intArrayOf(0x1A, 0xF8), ObdParser.parsePid("410C1AF8\r\r", 0x0C))
        assertArrayEquals(intArrayOf(0x1A, 0xF8), ObdParser.parsePid("41 0C 1A F8 \r", 0x0C))
    }

    @Test
    fun ignoresSearchingAndBusInit() {
        val raw = "SEARCHING...\rBUS INIT: ...OK\r41 00 98 18 80 01\r"
        val bytes = ObdParser.parsePid(raw, 0x00)!!
        val sup = ObdParser.parseSupported(bytes, 0)
        assertTrue(0x01 in sup)
        assertTrue(0x04 in sup)
        assertTrue(0x05 in sup)
        assertTrue(0x0C in sup)
        assertTrue(0x0D in sup)
        assertTrue(0x11 in sup)
        assertTrue(0x20 in sup)
    }

    @Test
    fun noDataIsNull() {
        assertNull(ObdParser.parsePid("NO DATA\r", 0x5E))
        assertTrue(ObdParser.isError("NO DATA"))
    }

    @Test
    fun parsesVoltage() {
        assertEquals(12.6f, ObdParser.parseVoltage("12.6V")!!, 0.001f)
    }

    @Test
    fun decodesDtcsKLine() {
        val codes = ObdParser.parseDtcs("43 04 01 01 00 00 00\r", isCan = false)
        assertEquals(listOf("P0401", "P0100"), codes)
    }

    @Test
    fun decodesDtcsCan() {
        val codes = ObdParser.parseDtcs("43 02 02 99 C1 23\r", isCan = true)
        assertEquals(listOf("P0299", "U0123"), codes)
    }

    @Test
    fun diagnosticDetectsActiveEgr() {
        fun maf(air: Float, rpm: Float) = air * rpm / 30f / 1000f
        var st = com.eneko.toledoobd.data.Diagnostics.start(LiveData(coolant = 80f))
        assertEquals(com.eneko.toledoobd.data.DiagStep.IDLE, st.step)
        // Ralentí real del coche: ~280 mg de caudalímetro frente a ~435 esperados
        repeat(25) {
            st = com.eneko.toledoobd.data.Diagnostics.feed(
                st, LiveData(rpm = 903f, load = 21f, mapKpa = 101f, intakeTemp = 35f, coolant = 80f, maf = maf(280f, 903f)), 0.8f,
            )
        }
        assertEquals(com.eneko.toledoobd.data.DiagStep.ROAD, st.step)
        // A plena carga el caudalímetro mide lo esperado (EGR cerrada)
        repeat(8) {
            val d = LiveData(rpm = 2800f, speed = 60f, load = 95f, mapKpa = 220f, baroKpa = 101f, intakeTemp = 40f, coolant = 85f)
            val expected = FuelModel.airPerStrokeMg(d)!!
            st = com.eneko.toledoobd.data.Diagnostics.feed(st, d.copy(maf = maf(expected * 0.97f, 2800f)), 0.8f)
        }
        assertEquals(com.eneko.toledoobd.data.DiagStep.DONE, st.step)
        val v = com.eneko.toledoobd.data.Diagnostics.verdicts(st)
        assertTrue(v.any { it.title == "EGR ACTIVA" })
        assertTrue(v.any { it.title == "Caudalímetro correcto" })
    }

    @Test
    fun supportedPidsFromSeveralCanEcus() {
        // Motor (7E8) y caja (7E9) contestan a 0100: se suman los dos.
        val raw = "4100BE3EB811\r4100 80 00 00 01\r"
        val sup = ObdParser.parseSupportedAll(raw, 0)!!
        assertTrue(0x0C in sup)
        assertTrue(0x0D in sup)
        assertTrue(0x20 in sup) // solo lo anuncia la segunda centralita
    }

}

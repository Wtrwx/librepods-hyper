package me.kavishdevar.librepods.milink

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MiLinkBatteryPolicyTest {
    private val address = "AA:BB:CC:DD:EE:FF"

    @Test fun `persisted connected state cannot replace native battery before live reply`() {
        assertFalse(MiLinkBatteryPolicy.owns(false, true, address, address))
    }

    @Test fun `reopening card for live device can replace native unknown battery`() {
        repeat(5) { assertTrue(MiLinkBatteryPolicy.owns(true, true, address, address.lowercase())) }
    }

    @Test fun `disconnect releases native query even when last address remains cached`() {
        assertFalse(MiLinkBatteryPolicy.owns(true, false, address, address))
    }

    @Test fun `switching headset cannot reuse previous headset battery`() {
        assertFalse(MiLinkBatteryPolicy.owns(true, true, address, "00:11:22:33:44:55"))
    }

    @Test fun `unidentified device never receives a battery override`() {
        listOf(null, "", " ").forEach {
            assertFalse(MiLinkBatteryPolicy.owns(true, true, address, it))
        }
        assertFalse(MiLinkBatteryPolicy.owns(true, true, "", address))
    }

    @Test fun `legacy battery values are padded only for six field consumers`() {
        val input = intArrayOf(100, 0, 45)
        assertEquals(listOf(100, 0, 45), MiLinkBatteryPolicy.normalizeBatteries(input, false))
        assertEquals(listOf(100, 0, 45, 0, 0, 0), MiLinkBatteryPolicy.normalizeBatteries(input, true))
    }

    @Test fun `six field data preserves order and truncates for legacy consumers`() {
        val input = intArrayOf(40, 67, 23, 1, 0, 1)
        assertEquals(listOf(40, 67, 23, 1, 0, 1), MiLinkBatteryPolicy.normalizeBatteries(input, true))
        assertEquals(listOf(40, 67, 23), MiLinkBatteryPolicy.normalizeBatteries(input, false))
    }

    @Test fun `unknown levels and invalid flags cannot report charging`() {
        assertEquals(listOf(-1, -1, -1, 0, 0, 0),
            MiLinkBatteryPolicy.normalizeBatteries(intArrayOf(-1, 101, 255, 1, 1, 1), true))
        assertEquals(listOf(0, 55, 100, 1, 0, 0),
            MiLinkBatteryPolicy.normalizeBatteries(intArrayOf(0, 55, 100, 1, 2, -1), true))
    }

    @Test fun `unknown battery layouts are rejected`() {
        val inputs = listOf(null, IntArray(0), IntArray(2), IntArray(4), IntArray(5), IntArray(7))
        inputs.forEach { input ->
            assertNull(MiLinkBatteryPolicy.normalizeBatteries(input, true))
            assertNull(MiLinkBatteryPolicy.normalizeBatteries(input, false))
        }
    }
}

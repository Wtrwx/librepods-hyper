package me.kavishdevar.librepods.utils

import org.junit.Assert.*
import org.junit.Test

class XiaomiExactBatteryTest {
    @Test fun preservesModelWearChargingAndConnectionFields() {
        val original = arrayOf<String?>("true", "90", "false", "90", "50", "false", "true", "false", "2720", "true")
        val result = XiaomiExactBattery("AA", true, 93, 94, 47).overlay(original)
        assertArrayEquals(arrayOf("true", "93", "false", "94", "47", "false", "true", "false", "2720", "true"), result)
        assertEquals("90", original[1])
        assertNotSame(original, result)
    }

    @Test fun unknownBatteryPreservesNativeValueButZeroIsValid() {
        val original = Array<String?>(10) { "native-$it" }
        val battery = XiaomiExactBattery("AA", true, -1, 255, 0)
        val result = battery.overlay(original)
        assertEquals("native-1", result[1])
        assertEquals("native-3", result[3])
        assertEquals("0", result[4])
        assertEquals(mapOf("boxBattery" to "0"), battery.fields())
    }

    @Test fun neverOverlaysAnUnidentifiedDifferentOrDisconnectedDevice() {
        val battery = XiaomiExactBattery("AA:BB", true, 93, 94, 47)
        assertTrue(battery.matches("aa:bb"))
        assertFalse(battery.matches(null))
        assertFalse(battery.matches(""))
        assertFalse(battery.matches("AA:CC"))
        assertFalse(battery.copy(connected = false).matches("AA:BB"))
    }

    @Test fun preservesUnknownArraySchemas() {
        for (size in listOf(0, 9, 11)) {
            val original = Array<String?>(size) { "native-$it" }
            assertSame(original, XiaomiExactBattery("AA", true, 1, 2, 3).overlay(original))
        }
    }

    @Test fun synthesizesKnownOs4DisplaySchema() {
        val battery = XiaomiExactBattery("AA", true, 93, 94, 47,
            leftCharging = true, caseCharging = true, rightWearing = true)
        assertArrayEquals(
            arrayOf("false", "93", "true", "94", "47", "true", "false", "true", "2720", "true"),
            battery.synthesizeOs4State("2720"),
        )
    }

    @Test fun unknownLevelsCannotAppearAsCharging() {
        val battery = XiaomiExactBattery("AA", true, -1, 255, 0,
            leftCharging = true, rightCharging = true, caseCharging = true)
        assertArrayEquals(
            arrayOf("false", "-", "false", "-", "0", "false", "false", "true", "2720", "true"),
            battery.synthesizeOs4State("2720"),
        )
    }

    @Test fun synthesisRequiresLiveBatteryAndRealProductType() {
        val battery = XiaomiExactBattery("AA", true, 93, 94, 47)
        assertNull(battery.copy(connected = false).synthesizeOs4State("2720"))
        assertNull(battery.synthesizeOs4State(null))
        assertNull(battery.synthesizeOs4State(" "))
        assertNull(battery.copy(left = -1, right = 101, case = 255).synthesizeOs4State("2720"))
    }

    @Test fun wearRequiresTwoValidReportBytes() {
        val battery = XiaomiExactBattery("AA", true, 93, 94, 47)
        mapOf("0000" to "02", "0001" to "01", "0200" to "01", "0202" to "00").forEach { (raw, formatted) ->
            assertEquals(raw, XiaomiExactBattery.validRawWear(raw))
            assertEquals(formatted, battery.copy(wearRaw = raw).formattedWear())
        }
        listOf(null, "", "00", "000000", "0300", "0003", "00ff", " 000").forEach { raw ->
            assertNull(XiaomiExactBattery.validRawWear(raw))
            assertNull(battery.copy(wearRaw = raw).formattedWear())
        }
    }

    @Test fun stockAncProjectionRequiresAValidReport() {
        val battery = XiaomiExactBattery("AA", true, 93, 94, 47)
        mapOf(1 to "01", 2 to "02", 3 to "03", 4 to "02").forEach { (raw, projected) ->
            assertEquals(projected, battery.copy(reportedAnc = raw).airRepositoryAncValue())
        }
        listOf(null, -1, 0, 5).forEach { raw ->
            assertNull(battery.copy(reportedAnc = raw).airRepositoryAncValue())
        }
    }
}

package com.safeshot.app.bypass

import org.junit.Assert.assertEquals
import org.junit.Test

class DumpsysBatteryParserTest {

    @Test
    fun parsesHexMiscAndPtModeAndCounters() {
        val sample = """
            Current Battery Service state:
              AC powered: true
              level: 78
              charge counter: 3263080
              current now: -8000
              misc: 0x2010000
              direct_charging_chg_status: PT_MODE
        """.trimIndent()

        val snapshot = DumpsysBatteryParser.parse(sample)
        assertEquals(0x2010000, snapshot.miscEvent)
        assertEquals("PT_MODE", snapshot.directChargingStatus)
        assertEquals(3263080L, snapshot.chargeCounterMicroAh)
        assertEquals(-8000L, snapshot.currentNowMicroAmps)
    }

    @Test
    fun parsesNormalHexMiscAndDecimalMiscEvent() {
        val normalSample = """
            misc: 0x10000
            direct_charging_chg_status: CV_MODE
        """.trimIndent()
        val normalSnapshot = DumpsysBatteryParser.parse(normalSample)
        assertEquals(0x10000, normalSnapshot.miscEvent)
        assertEquals("CV_MODE", normalSnapshot.directChargingStatus)

        val decimalSample = """
            misc_event: 33619968
            PTMODE_CHANGE
        """.trimIndent()
        val decimalSnapshot = DumpsysBatteryParser.parse(decimalSample)
        assertEquals(33619968, decimalSnapshot.miscEvent)
        assertEquals("PTMODE_CHANGE", decimalSnapshot.directChargingStatus)
    }

    @Test
    fun parsesOneUi9BatteryMiscEventField() {
        val oneUi9Sample = """
            Current Battery Service state:
              AC powered: true
              Charge counter: 1548120
              status: 2
              level: 40
              batteryMiscEvent: 33619968
              current now: -8000
              charge counter: 1548120
            01-02 09:46:44.195  Sending ACTION_BATTERY_CHANGED: level:40, status:2, misc:0x10000, cc:1548120
        """.trimIndent()

        val snapshot = DumpsysBatteryParser.parse(oneUi9Sample)
        assertEquals(0x2010000, snapshot.miscEvent)
        assertEquals(1548120L, snapshot.chargeCounterMicroAh)
        assertEquals(-8000L, snapshot.currentNowMicroAmps)
    }
}

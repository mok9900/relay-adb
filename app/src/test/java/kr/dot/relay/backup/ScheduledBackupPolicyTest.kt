package kr.dot.relay.backup

import org.junit.Assert.*
import org.junit.Test

class ScheduledBackupPolicyTest {
    @Test fun cadenceIsDailyOrWeekly() {
        assertEquals(24L*60*60*1000,ScheduledFrequency.DAILY.millis)
        assertEquals(7L*24*60*60*1000,ScheduledFrequency.WEEKLY.millis)
    }
    @Test fun wifiPolicyRejectsCellularAndMeteredWifi() {
        val p=ScheduledBackupPolicy(ScheduledFrequency.DAILY,true,true,1024)
        assertFalse(p.networkAllowed(false,true))
        assertFalse(p.networkAllowed(true,false))
        assertFalse(p.networkAllowed(false,false))
        assertTrue(p.networkAllowed(true,true))
        assertTrue(p.copy(wifiOnly=false).networkAllowed(false,false))
    }
    @Test fun explicitPositiveBudgetRequired() {
        assertThrows(IllegalArgumentException::class.java){ScheduledBackupPolicy(ScheduledFrequency.DAILY,true,true,0)}
        assertThrows(IllegalArgumentException::class.java){ScheduledBackupPolicy(ScheduledFrequency.WEEKLY,false,false,-1)}
    }
}

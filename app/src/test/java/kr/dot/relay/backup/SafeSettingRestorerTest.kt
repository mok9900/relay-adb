package kr.dot.relay.backup

import org.junit.Assert.*
import org.junit.Test

class SafeSettingRestorerTest {
    private class Backend(var value:String?="1",var granted:Boolean=true,var writeResult:Boolean=true,var actualWrite:Boolean=true):CurrentUserSettingBackend {
        var writes=0
        override fun permitted()=granted
        override fun read(setting:SafeEnvironmentSetting)=value
        override fun write(setting:SafeEnvironmentSetting,value:String):Boolean {
            writes++
            if(actualWrite)this.value=value
            return writeResult
        }
    }
    @Test fun strictAllowlistAndValues() {
        val b=Backend("1")
        assertEquals(1,SafeSettingRestorer.plan(b,mapOf("fontScale" to "1.20","accessibilityEnabled" to "1","accelerometerRotation" to "2")).size)
        for(raw in listOf("NaN","1e0","0.5","3","1;settings put secure","1.0\n","-1"))
            assertNull(SafeEnvironmentSetting.FONT_SCALE.normalize(raw))
        assertEquals("1.2",SafeEnvironmentSetting.FONT_SCALE.normalize("1.20"))
    }
    @Test fun confirmsAndChecksStaleAndPermission() {
        val b=Backend()
        val p=SafeSettingPlan(SafeEnvironmentSetting.AUTO_ROTATE,"0","1")
        assertEquals(SettingRestoreStatus.APPROVAL_REQUIRED,SafeSettingRestorer.apply(b,p,false).state)
        b.granted=false
        assertEquals(SettingRestoreStatus.APPROVAL_REQUIRED,SafeSettingRestorer.apply(b,p,true).state)
        b.granted=true; b.value="0"
        assertEquals(SettingRestoreStatus.STALE,SafeSettingRestorer.apply(b,p,true).state)
        assertEquals(0,b.writes)
    }
    @Test fun successRequiresReadback() {
        val p=SafeSettingPlan(SafeEnvironmentSetting.FONT_SCALE,"1.2","1")
        val b=Backend(actualWrite=false)
        assertEquals(SettingRestoreStatus.READBACK_MISMATCH,SafeSettingRestorer.apply(b,p,true).state)
        b.actualWrite=true
        val result=SafeSettingRestorer.apply(b,p,true)
        assertEquals(SettingRestoreStatus.VERIFIED,result.state);assertEquals("1",result.previous);assertEquals("1.2",result.observed)
    }
    @Test fun refusedWriteAndUnknownPriorNeverClaimRestored() {
        val p=SafeSettingPlan(SafeEnvironmentSetting.AUTO_ROTATE,"0","1")
        val b=Backend(writeResult=false,actualWrite=false)
        assertEquals(SettingRestoreStatus.WRITE_REFUSED,SafeSettingRestorer.apply(b,p,true).state)
        b.value=null
        assertEquals(SettingRestoreStatus.UNSUPPORTED,SafeSettingRestorer.apply(b,p,true).state)
        assertEquals(1,b.writes)
    }
}

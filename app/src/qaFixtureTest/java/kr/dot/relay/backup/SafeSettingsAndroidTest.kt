package kr.dot.relay.backup

import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SafeSettingsAndroidTest {
    private val inst get()=InstrumentationRegistry.getInstrumentation()
    private val ctx get()=inst.targetContext
    private val ui get()=inst.uiAutomation
    private fun shell(command:String):String=android.os.ParcelFileDescriptor.AutoCloseInputStream(ui.executeShellCommand(command)).bufferedReader().use{it.readText()}
    private fun waitFor(ms:Long=15_000,check:()->Boolean):Boolean {
        val end=SystemClock.elapsedRealtime()+ms
        do{if(check())return true;Thread.sleep(200)}while(SystemClock.elapsedRealtime()<end)
        return false
    }
    private fun showGrantScreen(){
        // Launch the official Settings UI on the disposable emulator; permissions are still granted
        // only by the explicit system switch, never by appops or an adb permission grant.
        val reply=shell("am start -W -a "+Settings.ACTION_MANAGE_WRITE_SETTINGS+" -d package:"+ctx.packageName)
        check(reply.contains("Status: ok") || reply.contains("Activity: com.android.settings")){"Settings screen launch did not succeed: "+reply.take(500)}
    }
    private fun nodes():List<AccessibilityNodeInfo>{
        val root=ui.rootInActiveWindow ?: return emptyList()
        val queue=java.util.ArrayDeque<AccessibilityNodeInfo>();queue.add(root)
        val out=mutableListOf<AccessibilityNodeInfo>()
        while(queue.isNotEmpty()){val n=queue.removeFirst();out.add(n);for(i in 0 until n.childCount)n.getChild(i)?.let(queue::addLast)}
        return out
    }
    private fun observedUi()=nodes().take(100).joinToString(" | "){n->"["+n.packageName+" "+n.className+" "+n.viewIdResourceName+" "+n.text+" "+n.contentDescription+" click="+n.isClickable+" checked="+n.isChecked+"]"}
    private fun toggleSystemSwitch():Boolean=waitFor{
        val all=nodes().filter{it.packageName?.toString()=="com.android.settings"}
        if(all.none{it.text?.toString()?.contains("Relay ADB",ignoreCase=true)==true})return@waitFor false
        val candidates=all.filter{n->
            n.isEnabled && (n.className?.toString() in setOf("android.widget.Switch","android.widget.CheckBox") ||
                n.viewIdResourceName?.substringAfterLast('/') in setOf("switch_widget","switchWidget","switch_bar") ||
                n.text?.toString()?.let{it.equals("Allow modifying system settings",true)||it.equals("Allow modify system settings",true)}==true)
        }
        for(candidate in candidates){
            var n:AccessibilityNodeInfo?=candidate
            repeat(5){
                val cur=n ?: return@repeat
                if(cur.isEnabled && cur.isClickable && cur.performAction(AccessibilityNodeInfo.ACTION_CLICK))return@waitFor true
                n=cur.parent
            }
        }
        false
    }
    @Test fun realSystemPermissionAndRotationReadBack(){
        assumeTrue(InstrumentationRegistry.getArguments().getString("relaySettingsFixture")=="1")
        assumeTrue(shell("getprop ro.kernel.qemu").trim()=="1")
        val backend=NativeCurrentUserSettings(ctx)
        val key=SafeEnvironmentSetting.AUTO_ROTATE
        val old=requireNotNull(key.normalize(backend.read(key))){"Synthetic emulator rotation state unavailable"}
        val desired=if(old=="1")"0" else "1"
        assertFalse("Disposable fixture must begin without special access",backend.permitted())
        val initial=SafeSettingPlan(key,desired,old)
        assertEquals(SettingRestoreStatus.APPROVAL_REQUIRED,SafeSettingRestorer.apply(backend,initial,true).state)
        assertEquals(old,key.normalize(backend.read(key)))
        showGrantScreen()
        val clicked=toggleSystemSwitch()
        assertTrue("Android special permission switch not found: "+observedUi(),clicked)
        assertTrue("Android did not grant write-settings permission",waitFor{backend.permitted()})
        try{
            assertEquals(SettingRestoreStatus.APPROVAL_REQUIRED,SafeSettingRestorer.apply(backend,initial,false).state)
            val changed=SafeSettingRestorer.apply(backend,initial,true)
            assertEquals(SettingRestoreStatus.VERIFIED,changed.state)
            assertEquals(desired,key.normalize(backend.read(key)))
            val rolled=SafeSettingRestorer.apply(backend,SafeSettingPlan(key,old,desired),true)
            assertEquals(SettingRestoreStatus.VERIFIED,rolled.state)
            assertEquals(old,key.normalize(backend.read(key)))
        }finally{
            // If assertion fails after a synthetic write, restore only the observed fixture value.
            val current=key.normalize(backend.read(key))
            if(current==desired&&backend.permitted())SafeSettingRestorer.apply(backend,SafeSettingPlan(key,old,desired),true)
            showGrantScreen()
            if(backend.permitted()){val revoked=toggleSystemSwitch();assertTrue("System revoke switch not found: "+observedUi(),revoked)}
            assertTrue("Special access was not revoked",waitFor{!backend.permitted()})
        }
    }
}

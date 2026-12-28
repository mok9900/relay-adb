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
        ctx.startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS,Uri.parse("package:"+ctx.packageName)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
    private fun toggleSystemSwitch():Boolean=waitFor{
        val root=ui.rootInActiveWindow ?: return@waitFor false
        val nodes=java.util.ArrayDeque<AccessibilityNodeInfo>();nodes.add(root)
        while(nodes.isNotEmpty()){
            val n=nodes.removeFirst()
            if(n.packageName?.toString()=="com.android.settings" && n.className?.toString()=="android.widget.Switch" && n.isEnabled){
                if(n.isClickable && n.performAction(AccessibilityNodeInfo.ACTION_CLICK))return@waitFor true
                val parent=n.parent
                if(parent!=null&&parent.isClickable&&parent.performAction(AccessibilityNodeInfo.ACTION_CLICK))return@waitFor true
            }
            for(i in 0 until n.childCount)n.getChild(i)?.let(nodes::addLast)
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
        assertTrue("Android special permission switch not found",toggleSystemSwitch())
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
            if(backend.permitted())assertTrue("System revoke switch not found",toggleSystemSwitch())
            assertTrue("Special access was not revoked",waitFor{!backend.permitted()})
        }
    }
}

package kr.dot.relay.backup

import android.content.Intent
import android.provider.DocumentsContract
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

@RunWith(AndroidJUnit4::class)
class ScheduledBackupAndroidTest {
    private val instrumentation get()=InstrumentationRegistry.getInstrumentation()
    private val automation get()=instrumentation.uiAutomation
    private val ctx get()=instrumentation.targetContext
    private fun shell(command:String):String =
        android.os.ParcelFileDescriptor.AutoCloseInputStream(automation.executeShellCommand(command)).bufferedReader().use{it.readText()}
    private fun waitFor(timeout:Long=15_000,condition:()->Boolean):Boolean{
        val until=SystemClock.elapsedRealtime()+timeout
        do{if(condition())return true;Thread.sleep(200)}while(SystemClock.elapsedRealtime()<until)
        return false
    }
    private fun pickerNodes():List<AccessibilityNodeInfo> {
        val root=automation.rootInActiveWindow ?: return emptyList()
        val work=java.util.ArrayDeque<AccessibilityNodeInfo>();work.add(root)
        val result=mutableListOf<AccessibilityNodeInfo>()
        while(work.isNotEmpty()){
            val info=work.removeFirst()
            val pkg=info.packageName?.toString().orEmpty()
            if((pkg=="com.android.documentsui"||pkg=="com.google.android.documentsui") && info.isVisibleToUser)
                result.add(info)
            for(i in 0 until info.childCount)info.getChild(i)?.let(work::addLast)
        }
        return result
    }
    private fun matching(label:String)=pickerNodes().filter{it.text?.toString()?.equals(label,true)==true||it.contentDescription?.toString()?.equals(label,true)==true}
    private fun pickerNode(label:String)=matching(label).firstOrNull()
    private fun pickerEvidence():String = "active="+automation.rootInActiveWindow?.packageName+"; "+
        pickerNodes().joinToString(" | "){ n->
            listOf(n.className,n.viewIdResourceName,n.text,n.contentDescription,"clickable="+n.isClickable).joinToString("/")
        }.take(5000)
    // API30 DocumentsUI can expose its RecyclerView document row as non-clickable even
    // though ordinary physical taps work. Only tap the verified fixture title inside
    // the current DocumentsUI item_root; never use the preview icon or a fixed point.
    private fun tapFixtureTitle(label:String,candidate:AccessibilityNodeInfo):Boolean {
        if(label !in setOf(ScheduledFixtureProvider.FIXTURE,"QA Source","QA Destination","Download") &&
            !label.matches(Regex("RelayScheduleFixture-[0-9a-f-]{36}")))return false
        if(candidate.text?.toString()!=label || candidate.viewIdResourceName?.endsWith(":id/title")!=true ||
            candidate.className?.toString()!="android.widget.TextView" ||
            !candidate.isVisibleToUser || !candidate.isEnabled)return false
        val pkg=candidate.packageName?.toString()
        if(pkg!="com.android.documentsui" && pkg!="com.google.android.documentsui")return false
        var item:AccessibilityNodeInfo?=candidate.parent
        while(item!=null && item.viewIdResourceName!=pkg+":id/item_root")item=item.parent
        if(item==null || item.packageName?.toString()!=pkg || !item.isVisibleToUser || !item.isEnabled)return false
        val root=automation.rootInActiveWindow ?: return false
        if(root.packageName?.toString()!=pkg)return false
        val titleBounds=android.graphics.Rect().also(candidate::getBoundsInScreen)
        val itemBounds=android.graphics.Rect().also(item::getBoundsInScreen)
        val windowBounds=android.graphics.Rect().also(root::getBoundsInScreen)
        if(titleBounds.isEmpty || itemBounds.isEmpty || windowBounds.isEmpty)return false
        val x=titleBounds.centerX();val y=titleBounds.centerY()
        val metrics=ctx.resources.displayMetrics
        if(!titleBounds.contains(x,y)||!itemBounds.contains(x,y)||!windowBounds.contains(x,y)||
            x !in 0 until metrics.widthPixels||y !in 0 until metrics.heightPixels)return false
        // The disposable emulator's normal input command supplies a genuine touchscreen
        // gesture with system timing/device routing, unlike synthetic zero-duration events.
        // No app-op, URI permission, picker result or provider contents are modified here.
        val response=shell("input touchscreen tap $x $y")
        return response.isBlank()
    }
    private fun clickNow(label:String):Boolean{
        for(candidate in matching(label)){
            var node:AccessibilityNodeInfo?=candidate
            while(node!=null){
                val current=node
                if(current.isClickable && current.isEnabled && current.performAction(AccessibilityNodeInfo.ACTION_CLICK))return true
                node=current.parent
            }
            if(tapFixtureTitle(label,candidate))return true
        }
        return false
    }
    private fun click(label:String,timeout:Long=10_000):Boolean = waitFor(timeout){clickNow(label)}

    private fun focusAndOpenFixture():Boolean {
        fun exactFocused():Boolean{
            val root=automation.rootInActiveWindow ?:return false
            val pkg=root.packageName?.toString()
            if(pkg!="com.android.documentsui" && pkg!="com.google.android.documentsui")return false
            val f=root.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)?:return false
            if(!f.isVisibleToUser||!f.isEnabled||f.packageName?.toString()!=pkg)return false
            if(f.text?.toString()==ScheduledFixtureProvider.FIXTURE && f.viewIdResourceName?.endsWith(":id/title")==true)return true
            return f.viewIdResourceName==pkg+":id/item_root" &&
                f.findAccessibilityNodeInfosByText(ScheduledFixtureProvider.FIXTURE).any{
                    it.text?.toString()==ScheduledFixtureProvider.FIXTURE && it.viewIdResourceName?.endsWith(":id/title")==true
                }
        }
        // Use ordinary focus movement only. Never activate a toolbar/preview or a different file.
        repeat(12){
            if(exactFocused()){
                shell("input keyevent KEYCODE_ENTER")
                return true
            }
            if(automation.rootInActiveWindow?.packageName?.toString() !in setOf("com.android.documentsui","com.google.android.documentsui")
                ||pickerNode(ScheduledFixtureProvider.FIXTURE)==null)return false
            shell("input keyevent KEYCODE_TAB")
            Thread.sleep(180)
        }
        return false
    }
    private fun pick(tree:Boolean,fixtureName:String):ScheduledFixturePicker.Pick {
        ScheduledFixturePicker.result=null;ScheduledFixturePicker.finished=false;ScheduledFixturePicker.error=null
        instrumentation.runOnMainSync {
            ctx.startActivity(Intent(ctx,ScheduledFixturePicker::class.java).putExtra("tree",tree).putExtra("fixtureName",fixtureName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        fun atDestination()=pickerNode("QA Destination")!=null && pickerNode("QA Source")==null && pickerNode("Use this folder")!=null
        fun ready()=if(tree) atDestination() else pickerNode(ScheduledFixtureProvider.FIXTURE)!=null
        fun folderVisible()=pickerNode(if(tree)"QA Destination" else "QA Source")!=null
        if(!waitFor{ready()||folderVisible()}){
            // Built-in primary ExternalStorageProvider handles the exact initial URI.
            // If Android ignores it, navigate the known synthetic folder from the real storage root.
            check(click("Show roots",3_000)||click("Open navigation drawer",3_000)){"DocumentsUI roots menu missing: "+pickerEvidence()}
            val rootLabel=listOf("Internal shared storage",android.os.Build.MODEL).firstOrNull{pickerNode(it)!=null}
                ?:error("Primary storage root unavailable: "+pickerEvidence())
            check(click(rootLabel)){"Primary storage root not opened: "+pickerEvidence()}
            check(click("Download")){"Download folder missing: "+pickerEvidence()}
            check(click(fixtureName)){"Exact fresh fixture folder missing: "+pickerEvidence()}
        }
        // DocumentsUI updates the file list asynchronously. Wait for either the final fixture
        // or the directory row; do not insist on a directory click if it already opened it.
        check(waitFor{ready()||folderVisible()}){"Synthetic provider content missing: "+pickerEvidence()}
        // A folder title can appear before its listing; give the direct initial URI time
        // to settle. Then accept a folder click OR arrival at the intended target.
        if(!waitFor(3_000){ready()}){
            check(waitFor{ready()||clickNow(if(tree)"QA Destination" else "QA Source")}){"Synthetic folder missing: "+pickerEvidence()}
        }
        check(waitFor{ready()}){"Exact synthetic target not visible: "+pickerEvidence()}
        if(tree){
            check(click("Use this folder")){"Tree selection missing: "+pickerEvidence()}
            check(click("Allow")){"System tree grant dialog missing: "+pickerEvidence()}
        } else {
            // Grid display exposes a separate preview button and a non-clickable card.
            // Switch to the actual system list layout before issuing a label-bound tap.
            if(pickerNode("List view")!=null){
                check(click("List view")){"DocumentsUI list-layout switch failed: "+pickerEvidence()}
                check(waitFor{pickerNode("Grid view")!=null && pickerNode(ScheduledFixtureProvider.FIXTURE)!=null}){"List layout not confirmed: "+pickerEvidence()}
            }
            check(pickerNode("Grid view")!=null){"DocumentsUI list layout unavailable: "+pickerEvidence()}
            check(click(ScheduledFixtureProvider.FIXTURE)){"Synthetic list row could not be tapped: "+pickerEvidence()}
            // Some DocumentsUI releases present a final Open control when one document is selected.
            // Accept only that verified system control, never a preview action.
            if(!waitFor(5_000){ScheduledFixturePicker.finished} && pickerNode(ScheduledFixtureProvider.FIXTURE)!=null){
                if(pickerNode("Open")!=null)check(click("Open")){"System Open control failed: "+pickerEvidence()}
                else focusAndOpenFixture()
            }
        }
        check(waitFor{ScheduledFixturePicker.finished}){"Picker did not return: "+pickerEvidence()}
        return requireNotNull(ScheduledFixturePicker.result){"Picker returned no URI grant: "+ScheduledFixturePicker.error}
    }

    @Test fun realPickerJobAndReadBack() {
        assumeTrue("Explicit disposable emulator fixture only",InstrumentationRegistry.getArguments().getString("relayScheduleFixture")=="1")
        assumeTrue("QEMU emulator required",shell("getprop ro.kernel.qemu").trim()=="1")
        val resolver=ctx.contentResolver
        val authority=ScheduledFixturePicker.EXTERNAL_AUTHORITY
        val initialStatus=ScheduledBackup.isEnabled(ctx)
        assertFalse("Do not modify an existing schedule",initialStatus)
        // Provision only new synthetic bytes, as the shell of the disposable emulator.
        // No grantUriPermission, app-op, all-files access, or existing user files involved.
        val fixtureName="RelayScheduleFixture-"+java.util.UUID.randomUUID()
        val base="/sdcard/Download/"+fixtureName
        val creation=shell("test ! -e '$base' && mkdir -p '$base/QA Source' '$base/QA Destination' && printf '%s\\n' 'Relay scheduled synthetic fixture' > '$base/QA Source/relay-fixture.txt' && echo RELAY_FIXTURE_CREATED")
        assertTrue("Synthetic fixture creation failed: "+creation,creation.contains("RELAY_FIXTURE_CREATED"))
        val password="scheduled-synthetic-fixture-only".toCharArray()
        var source:android.net.Uri?=null
        var tree:android.net.Uri?=null
        val stage=File(ctx.cacheDir,"scheduled-restore-"+java.util.UUID.randomUUID()).apply{check(mkdir())}
        var enabled=false
        try{
            val sourceResult=pick(false,fixtureName)
            val sourceUri=sourceResult.uri
            assertEquals(authority,sourceUri.authority)
            assertEquals(ScheduledFixturePicker.folderId(fixtureName,false)+"/"+ScheduledFixtureProvider.FIXTURE,DocumentsContract.getDocumentId(sourceUri))
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION,sourceResult.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
            assertTrue(resolver.persistedUriPermissions.any{it.uri==sourceUri&&it.isReadPermission});source=sourceUri
            val treeResult=pick(true,fixtureName)
            val treeUri=treeResult.uri
            assertEquals(authority,treeUri.authority)
            assertEquals(ScheduledFixturePicker.folderId(fixtureName,true),DocumentsContract.getTreeDocumentId(treeUri))
            val grant=Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            assertEquals(grant,treeResult.flags and grant)
            assertTrue(resolver.persistedUriPermissions.any{it.uri==treeUri&&it.isReadPermission&&it.isWritePermission});tree=treeUri
            val children=DocumentsContract.buildChildDocumentsUriUsingTree(treeUri,DocumentsContract.getTreeDocumentId(treeUri))
            fun outputs():List<String> = resolver.query(children,arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID),null,null,null)?.use{c->
                buildList{while(c.moveToNext())add(c.getString(0))}
            }?:error("Provider output listing unavailable")
            val before=outputs().toSet()
            val fixture=resolver.openInputStream(sourceUri)!!.use{it.readBytes()}
            assertArrayEquals(ScheduledFixtureProvider.bytes,fixture)
            ScheduledBackup.enable(ctx,ScheduledBackupPolicy(ScheduledFrequency.DAILY,false,false,1024*1024),listOf(sourceUri),treeUri,password)
            enabled=true
            assertTrue(ScheduledBackup.isEnabled(ctx))
            // Force only the due-time on a disposable emulator, with charging and Wifi policy disabled.
            // This uses the real Android JobService; SAF permissions came solely from the real picker.
            if(ScheduledBackup.status(ctx).state==ScheduledBackupState.WAITING){
                val run=shell("cmd jobscheduler run -f "+ctx.packageName+" "+0x52424b)
                assertTrue("JobScheduler did not run requested job: "+run,run.contains("Running job",ignoreCase=true))
            }else assertTrue(ScheduledBackup.status(ctx).state in setOf(ScheduledBackupState.RUNNING,ScheduledBackupState.VERIFIED))
            assertTrue("Job failed to verify; status="+ScheduledBackup.status(ctx).state,waitFor(120_000){
                ScheduledBackup.status(ctx).state==ScheduledBackupState.VERIFIED
            })
            val newOutputs=(outputs().toSet()-before)
            assertEquals(1,newOutputs.size)
            val outputId=newOutputs.single()
            assertTrue(outputId.startsWith(ScheduledFixturePicker.folderId(fixtureName,true)+"/")&&outputId.endsWith(".relaybackup"))
            val saved=DocumentsContract.buildDocumentUriUsingTree(treeUri,outputId)
            val entries=resolver.openInputStream(saved)!!.use{PortableBackup.restore(it,password,stage,16*1024*1024)}
            assertTrue(entries.any{it.path=="manifest.json"})
            assertTrue(entries.any{it.path=="environment.json"})
            assertTrue(entries.any{it.path=="apps-index.json"})
            val selected=entries.single{it.path.startsWith("files/")}
            assertArrayEquals(fixture,File(stage,selected.path).readBytes())
            assertArrayEquals(fixture,resolver.openInputStream(sourceUri)!!.use{it.readBytes()})
            ScheduledBackup.disable(ctx);enabled=false
            assertFalse(ScheduledBackup.isEnabled(ctx))
            assertEquals(ScheduledBackupState.OFF,ScheduledBackup.status(ctx).state)
            assertTrue(outputs().contains(outputId))
            // Explicitly keep published synthetic backup in the disposable emulator until job teardown.
        }finally{
            if(enabled)ScheduledBackup.disable(ctx)
            source?.let{runCatching{resolver.releasePersistableUriPermission(it,Intent.FLAG_GRANT_READ_URI_PERMISSION)}}
            tree?.let{runCatching{resolver.releasePersistableUriPermission(it,Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)}}
            password.fill('\u0000');stage.deleteRecursively()
        }
    }
}

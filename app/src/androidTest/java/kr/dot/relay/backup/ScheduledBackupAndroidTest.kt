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
    private fun pickerNode(label:String):AccessibilityNodeInfo? {
        val root=automation.rootInActiveWindow ?: return null
        val work=java.util.ArrayDeque<AccessibilityNodeInfo>();work.add(root)
        while(work.isNotEmpty()){
            val info=work.removeFirst()
            val pkg=info.packageName?.toString().orEmpty()
            if((pkg=="com.android.documentsui"||pkg=="com.google.android.documentsui") &&
                (info.text?.toString()?.equals(label,true)==true||info.contentDescription?.toString()?.equals(label,true)==true))
                return info
            for(i in 0 until info.childCount)info.getChild(i)?.let(work::addLast)
        }
        return null
    }
    private fun click(label:String,timeout:Long=10_000):Boolean = waitFor(timeout){
        var node=pickerNode(label)
        while(node!=null){
            val current=node
            if(current.isClickable && current.isEnabled && current.performAction(AccessibilityNodeInfo.ACTION_CLICK))return@waitFor true
            node=current.parent
        }
        false
    }

    private fun pick(tree:Boolean):ScheduledFixturePicker.Pick {
        ScheduledFixturePicker.result=null;ScheduledFixturePicker.finished=false
        instrumentation.runOnMainSync {
            ctx.startActivity(Intent(ctx,ScheduledFixturePicker::class.java).putExtra("tree",tree).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
        val label=if(tree)"QA Destination" else ScheduledFixtureProvider.FIXTURE
        if(!waitFor{pickerNode(label)!=null}){
            // EXTRA_INITIAL_URI is not guaranteed. Navigate only verified synthetic provider labels.
            if(pickerNode(ScheduledFixtureProvider.TITLE)==null){
                assertTrue("DocumentsUI roots menu not found",click("Show roots",3_000)||click("Open navigation drawer",3_000))
            }
            assertTrue("Synthetic provider not found",click(ScheduledFixtureProvider.TITLE))
        }
        if(tree){
            if(pickerNode("Use this folder")==null||pickerNode("QA Destination")==null){
                assertTrue("Synthetic output folder missing",click("QA Destination"))
            } else if(pickerNode("QA Source")!=null) {
                assertTrue("Select exact synthetic folder",click("QA Destination"))
            }
            assertTrue("Expected synthetic destination not selected",waitFor{pickerNode("QA Destination")!=null})
            assertTrue("Tree-selection control not visible",click("Use this folder"))
            assertTrue("System tree grant dialog not visible",click("Allow"))
        }else{
            if(pickerNode(ScheduledFixtureProvider.FIXTURE)==null)assertTrue("Synthetic source folder missing",click("QA Source"))
            assertTrue("Synthetic file not found",click(ScheduledFixtureProvider.FIXTURE))
        }
        assertTrue("Picker did not return",waitFor{ScheduledFixturePicker.finished})
        return requireNotNull(ScheduledFixturePicker.result){"Picker returned no granted document"}
    }

    @Test fun realPickerJobAndReadBack() {
        assumeTrue("Explicit disposable emulator fixture only",InstrumentationRegistry.getArguments().getString("relayScheduleFixture")=="1")
        assumeTrue("QEMU emulator required",shell("getprop ro.kernel.qemu").trim()=="1")
        val resolver=ctx.contentResolver
        val authority=ctx.packageName+".qa.documents"
        val initialStatus=ScheduledBackup.isEnabled(ctx)
        assertFalse("Do not modify an existing schedule",initialStatus)
        val password="scheduled-synthetic-fixture-only".toCharArray()
        var source:android.net.Uri?=null
        var tree:android.net.Uri?=null
        val stage=File(ctx.cacheDir,"scheduled-restore-"+java.util.UUID.randomUUID()).apply{check(mkdir())}
        var enabled=false
        try{
            val sourceResult=pick(false)
            val sourceUri=sourceResult.uri
            assertEquals(authority,sourceUri.authority)
            assertEquals("source/"+ScheduledFixtureProvider.FIXTURE,DocumentsContract.getDocumentId(sourceUri))
            assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION,sourceResult.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION)
            resolver.takePersistableUriPermission(sourceUri,Intent.FLAG_GRANT_READ_URI_PERMISSION);source=sourceUri
            val treeResult=pick(true)
            val treeUri=treeResult.uri
            assertEquals(authority,treeUri.authority)
            assertEquals(ScheduledFixtureProvider.DESTINATION,DocumentsContract.getTreeDocumentId(treeUri))
            val grant=Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            assertEquals(grant,treeResult.flags and grant)
            resolver.takePersistableUriPermission(treeUri,grant);tree=treeUri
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
            assertTrue(outputId.endsWith(".relaybackup"))
            val saved=DocumentsContract.buildDocumentUriUsingTree(treeUri,outputId)
            val entries=resolver.openInputStream(saved)!!.use{PortableBackup.restore(it,password,stage,16*1024*1024)}
            assertTrue(entries.any{it.path=="manifest.json"})
            assertTrue(entries.any{it.path=="environment.json"})
            assertTrue(entries.any{it.path=="apps-index.json"})
            val selected=entries.single{it.path.startsWith("selected/")}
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

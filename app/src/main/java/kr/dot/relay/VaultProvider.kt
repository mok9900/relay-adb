package kr.dot.relay

import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.core.content.FileProvider
import java.io.File

class VaultProvider: FileProvider() {
    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor {
        require(mode=="r" && uri.lastPathSegment?.endsWith(".relayenv")==true)
        return requireNotNull(super.openFile(uri,"r"))
    }
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int =
        throw SecurityException("Read only")
}
internal fun vaultUri(context: Context, file: File): Uri {
    require(file.extension=="relayenv" && file.canonicalFile.parentFile==File(context.filesDir,"verified-backups").canonicalFile)
    return FileProvider.getUriForFile(context,context.packageName+".vault",file)
}
internal fun shareVault(context: Context,file: File,driveApp:Boolean=false) {
    val uri=vaultUri(context,file)
    val send=Intent(Intent.ACTION_SEND).apply {
        type="application/octet-stream"
        putExtra(Intent.EXTRA_STREAM,uri)
        clipData=ClipData.newRawUri("Relay",uri)
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    if(driveApp) {
        try {
            context.startActivity(Intent(send).setPackage("com.google.android.apps.docs"))
            return
        } catch (_: android.content.ActivityNotFoundException) {
            android.widget.Toast.makeText(context,"Drive 앱이 없습니다. 다른 저장 앱을 선택하세요.",android.widget.Toast.LENGTH_LONG).show()
        } catch (_: SecurityException) {
            android.widget.Toast.makeText(context,"Drive 앱을 직접 열 수 없습니다. 공유 목록을 사용하세요.",android.widget.Toast.LENGTH_LONG).show()
        }
    }
    runCatching { context.startActivity(Intent.createChooser(send,"암호화 백업 공유")) }.onFailure {
        android.widget.Toast.makeText(context,"공유할 앱을 열 수 없습니다.",android.widget.Toast.LENGTH_LONG).show()
    }
}

package kr.dot.relay.backup

import android.content.Context
import android.provider.Settings

class NativeCurrentUserSettings(context:Context):CurrentUserSettingBackend {
    private val app=context.applicationContext
    override fun permitted():Boolean = Settings.System.canWrite(app)
    override fun read(setting:SafeEnvironmentSetting):String? =
        Settings.System.getString(app.contentResolver,setting.androidKey)
    override fun write(setting:SafeEnvironmentSetting,value:String):Boolean {
        require(setting.normalize(value)==value)
        check(permitted())
        return Settings.System.putString(app.contentResolver,setting.androidKey,value)
    }
}

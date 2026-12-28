package kr.dot.relay.backup

import java.math.BigDecimal

/** Only these non-security, current-user preferences may be restored. No arbitrary settings keys. */
enum class SafeEnvironmentSetting(val metadataField:String,val androidKey:String,val title:String) {
    FONT_SCALE("fontScale","font_scale","글자 크기"),
    AUTO_ROTATE("accelerometerRotation","accelerometer_rotation","자동 회전");
    fun normalize(raw:String?):String? {
        if(raw==null || raw.length !in 1..16) return null
        return when(this) {
            AUTO_ROTATE -> raw.takeIf { it=="0" || it=="1" }
            FONT_SCALE -> {
                if(!Regex("[0-9]{1,2}(\\.[0-9]{1,6})?").matches(raw)) return null
                val n=raw.toBigDecimalOrNull() ?: return null
                if(n < BigDecimal("0.85") || n > BigDecimal("1.30")) null else n.stripTrailingZeros().toPlainString()
            }
        }
    }
}
data class SafeSettingPlan(val setting:SafeEnvironmentSetting,val desired:String,val observed:String)
interface CurrentUserSettingBackend {
    fun permitted():Boolean
    fun read(setting:SafeEnvironmentSetting):String?
    fun write(setting:SafeEnvironmentSetting,value:String):Boolean
}
enum class SettingRestoreStatus { VERIFIED, ALREADY_MATCHES, APPROVAL_REQUIRED, STALE, UNSUPPORTED, WRITE_REFUSED, READBACK_MISMATCH }
data class SettingRestoreResult(val state:SettingRestoreStatus,val previous:String?,val observed:String?)
object SafeSettingRestorer {
    fun plan(backend:CurrentUserSettingBackend, metadata:Map<String,String>):List<SafeSettingPlan> =
        SafeEnvironmentSetting.entries.mapNotNull { setting ->
            val desired=setting.normalize(metadata[setting.metadataField]) ?: return@mapNotNull null
            val current=setting.normalize(backend.read(setting)) ?: return@mapNotNull null
            SafeSettingPlan(setting,desired,current)
        }
    /** An explicit, per-setting approval is mandatory. Revalidate the current value just before any write.
     * No permission elevation or automatic rollback. Read back even if API reports success or failure. */
    fun apply(backend:CurrentUserSettingBackend,plan:SafeSettingPlan,explicitlyApproved:Boolean):SettingRestoreResult {
        val key=plan.setting
        val target=key.normalize(plan.desired)
        val before=key.normalize(backend.read(key))
        fun result(state:SettingRestoreStatus,after:String?=before)=SettingRestoreResult(state,before,after)
        if(target==null || before==null || key.normalize(plan.observed)==null) return result(SettingRestoreStatus.UNSUPPORTED)
        if(!explicitlyApproved) return result(SettingRestoreStatus.APPROVAL_REQUIRED)
        if(before!=key.normalize(plan.observed)) return result(SettingRestoreStatus.STALE)
        if(before==target) return result(SettingRestoreStatus.ALREADY_MATCHES)
        if(!backend.permitted()) return result(SettingRestoreStatus.APPROVAL_REQUIRED)
        val ok=backend.write(key,target)
        val after=key.normalize(backend.read(key))
        return result(if(ok && after==target) SettingRestoreStatus.VERIFIED
            else if(!ok) SettingRestoreStatus.WRITE_REFUSED else SettingRestoreStatus.READBACK_MISMATCH, after)
    }
}

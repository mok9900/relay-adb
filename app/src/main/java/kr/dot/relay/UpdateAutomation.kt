package kr.dot.relay

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.util.concurrent.TimeUnit

internal class UpdatePolicy(context: Context) {
    private val app = context.applicationContext
    val prefs = app.getSharedPreferences("relay-update-policy", Context.MODE_PRIVATE)
    var channel: UpdateChannel
        get() = runCatching { UpdateChannel.valueOf(prefs.getString("channel","STABLE") ?: "") }.getOrDefault(UpdateChannel.STABLE)
        set(value) { prefs.edit().putString("channel",value.name).apply() }
    var auto: Boolean
        get() = prefs.getBoolean("auto",false)
        set(value) { prefs.edit().putBoolean("auto",value).apply() }
    var wifi: Boolean
        get() = prefs.getBoolean("wifi",true)
        set(value) { prefs.edit().putBoolean("wifi",value).apply() }
    var minutes: Int
        get() = prefs.getInt("minutes",360).takeIf { it in intervals } ?: 360
        set(value) { require(value in intervals); prefs.edit().putInt("minutes",value).apply() }
    fun selected() = if (app.getSharedPreferences("relay", Context.MODE_PRIVATE).getBoolean("expert",false))
        channel else UpdateChannel.STABLE
    fun networkAllowed(): Boolean {
        val manager = app.getSystemService(ConnectivityManager::class.java) ?: return false
        val caps = manager.getNetworkCapabilities(manager.activeNetwork) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            (!wifi || caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI))
    }
    fun setCheck(result: String) {
        prefs.edit().putLong("last",System.currentTimeMillis()).putString("result",result.take(320)).apply()
    }
    fun setInstall(info: String) { prefs.edit().putString("install",info.take(320)).apply() }
    companion object { val intervals = listOf(15,60,360,1440) }
}

internal object UpdateAutomation {
    private const val JOB_ID = 611264
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    fun reschedule(context: Context) {
        val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
        val policy = UpdatePolicy(context)
        scheduler.cancel(JOB_ID)
        if (!policy.auto) return
        scheduler.schedule(JobInfo.Builder(JOB_ID, ComponentName(context, RelayUpdateJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .setPersisted(true)
            .setPeriodic(TimeUnit.MINUTES.toMillis(policy.minutes.toLong()))
            .build())
    }
    fun checkAtLaunch(context: Context) {
        val app = context.applicationContext
        val policy = UpdatePolicy(app)
        if (!policy.auto || !policy.networkAllowed()) return
        if (System.currentTimeMillis() - policy.prefs.getLong("last",0L) < TimeUnit.MINUTES.toMillis(15)) return
        scope.launch { perform(app) }
    }
    suspend fun perform(context: Context) {
        val policy = UpdatePolicy(context)
        if (!policy.auto || !policy.networkAllowed()) return
        try {
            val available = UpdateCoordinator.operation(context,UpdateCoordinator.Phase.CHECKING) {
                UpdateRepository(context).check(policy.selected())
            }
            UpdateCoordinator.record(context,UpdateCoordinator.Phase.AVAILABLE,available.offer.id)
            policy.setCheck("서명 확인: ${available.offer.id}. 적용하려면 업데이트 센터를 열어 주세요.")
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) { policy.setCheck(e.message ?: e.javaClass.simpleName) }
    }
}

class RelayUpdateJob : JobService() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var work: Job? = null
    override fun onStartJob(params: JobParameters): Boolean {
        work?.cancel()
        work = scope.launch {
            UpdateAutomation.perform(applicationContext)
            jobFinished(params,false)
        }
        return true
    }
    override fun onStopJob(params: JobParameters): Boolean { work?.cancel(); work = null; return false }
    override fun onDestroy() { scope.cancel(); super.onDestroy() }
}

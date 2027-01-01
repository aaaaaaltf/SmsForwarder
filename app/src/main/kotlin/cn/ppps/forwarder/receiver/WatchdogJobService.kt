package cn.ppps.forwarder.receiver

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import cn.ppps.forwarder.relay.TrackDebugLog
import cn.ppps.forwarder.service.LocationService
import cn.ppps.forwarder.service.RelayServerService
import cn.ppps.forwarder.utils.Log
import cn.ppps.forwarder.utils.RelaySettings
import cn.ppps.forwarder.utils.SettingUtils

/**
 * ★★★ 2026-12-31【无通知保活加固·第二条恢复通道】
 *   背景：12-30 23:07 系统"清理后台"把本应用前台服务一起停掉、进程死亡，看门狗闹钟也随之失效，
 *        12-31 00:00–17:47 全程无轨迹。
 *   约束：用户不要出现任何通知。
 *   做法：除了 AlarmManager 15 分钟看门狗（ACTION_WATCHDOG_CHECK）外，再挂一个 JobScheduler 周期任务
 *        （15 分钟、persisted）。JobScheduler 会把任务持久化在系统里，进程被杀/被清后系统仍会拉起本服务；
 *        触发时只做一件事：检查并拉起中继 + 定位服务（定位服务已是前台服务，通知不可见）。
 *   注意：若用户主动"停止服务"（RelaySettings.userStoppedServer=true）则什么都不做；
 *        若系统把应用"强行停止"（清理工具一键清理），系统会同时清掉闹钟和 Job，这是 Android 设计限制，
 *        只能靠系统设置里的"自启动/后台活动"白名单避免被强行停止。
 */
class WatchdogJobService : JobService() {

    override fun onStartJob(params: JobParameters?): Boolean {
        try {
            val userStopped = RelaySettings.userStoppedServer
            val locRunning = LocationService.isRunning
            TrackDebugLog.event(
                "WATCHDOG_JOB_EXEC",
                "userStopped" to userStopped,
                "locRunning" to locRunning,
                "enableLocation" to SettingUtils.enableLocation
            )
            if (!userStopped) {
                try {
                    RelayServerService.start(this)
                } catch (t: Throwable) {
                    Log.w(TAG, "Job 拉起中继服务失败: ${t.message}")
                }
                if (SettingUtils.enableLocation) {
                    if (!LocationService.isRunning) {
                        LocationService.startServiceFromBackground(this, "WatchdogJob")
                    }
                    LocationService.scheduleWatchdog(this)
                } else {
                    // ★ 2027-01-01 定位总开关关闭：本 Job 只保活中继，不再排定位看门狗闹钟
                    LocationService.cancelAlarmWatchdog(this)
                }
            }
        } catch (t: Throwable) {
            Log.w(TAG, "onStartJob 异常: ${t.message}")
        }
        jobFinished(params, false)
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false

    companion object {
        private const val TAG = "WatchdogJobService"
        private const val JOB_ID = 0x1D2E
        private const val INTERVAL_MS = 15 * 60 * 1000L

        fun schedule(ctx: Context) {
            try {
                val js = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
                val comp = ComponentName(ctx.applicationContext, WatchdogJobService::class.java)
                val info = JobInfo.Builder(JOB_ID, comp)
                    .setPeriodic(INTERVAL_MS)
                    .setPersisted(true)
                    .build()
                js.schedule(info)
            } catch (t: Throwable) {
                Log.w(TAG, "schedule 失败: ${t.message}")
            }
        }

        fun cancel(ctx: Context) {
            try {
                val js = ctx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
                js.cancel(JOB_ID)
            } catch (t: Throwable) {
                Log.w(TAG, "cancel 失败: ${t.message}")
            }
        }
    }
}

package cn.ppps.forwarder.receiver

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import cn.ppps.forwarder.relay.TrackDebugLog
import cn.ppps.forwarder.service.LocationService
import cn.ppps.forwarder.service.RelayServerService
import cn.ppps.forwarder.utils.Log
import cn.ppps.forwarder.utils.RelaySettings
import cn.ppps.forwarder.utils.SettingUtils

@Suppress("PrivatePropertyName")
class BootCompletedReceiver : BroadcastReceiver() {

    private val TAG: String = BootCompletedReceiver::class.java.simpleName

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val isBoot = action == Intent.ACTION_BOOT_COMPLETED || action == Intent.ACTION_LOCKED_BOOT_COMPLETED
        val isSelfRecover = action == Intent.ACTION_MY_PACKAGE_REPLACED
                || action == Intent.ACTION_PACKAGE_RESTARTED
                || action == Intent.ACTION_USER_PRESENT
        // ★★★ 2026-12-27【进程被杀看门狗】15 分钟一次的闹钟（见 LocationService.scheduleWatchdog）：
        //   闹钟到达时若进程已被系统清理，系统会先创建进程（App.onCreate 自动拉起服务），
        //   再执行这里；所以本分支只需续排闹钟并对定位服务做一次兜底启动。
        val isWatchdog = action == LocationService.ACTION_WATCHDOG_CHECK
        if (!isBoot && !isSelfRecover && !isWatchdog) return

        // ★ 2027-01-01【定位关闭·省电】定位总开关关闭时，解锁广播不再做任何动作（不拉起中继、不写日志、
        //   不排任务），避免每次解锁都唤醒进程；保活交给已运行的前台服务 + 15 分钟 JobScheduler。
        if (action == Intent.ACTION_USER_PRESENT && !SettingUtils.enableLocation) return

        try {
            // ★★★ 2026-11-08【不再依赖「开机自启」开关】
            //   用户明确：不要求应用内的「开机自启」开关，只要自动授权时能导航到系统自启动设置页。
            //   因此开机/覆盖安装/进程重启一律拉起服务，仅尊重用户在图里主动点过「停止服务」的意图。
            //   没有服务就没有 :56786 监听，也没有 relayst 开关状态同步通道 → 直连必然全 RST。
            if (RelaySettings.userStoppedServer) {
                Log.i(TAG, "收到 $action → 用户曾主动停止服务，不自动拉起")
                if (isWatchdog) LocationService.cancelWatchdog(context)
                return
            }
            Log.i(TAG, "收到广播 $action → 拉起被控端中继服务")
            RelayServerService.start(context)

            // ★★★ 2026-12-31【无通知保活加固】
            //   12-30 23:07 一次"清理后台"同时停掉了本应用的 RelayServerService 与 ScreenProjectionService，
            //   进程随后死亡、看门狗闹钟也被清掉 → 12-31 00:00–17:47 全程无轨迹（直到手动打开应用）。
            //   现在：① 任何恢复广播（开机/覆盖安装/USER_PRESENT 解锁/看门狗）都兜底检查定位服务并拉起；
            //         ② 走 startForegroundService + 服务内部立刻 startForeground（通知不可见，见 LocationService 注释）；
            //         ③ 同时续排 AlarmManager 看门狗和 JobScheduler 周期任务（两条独立恢复通道）；
            //         ④ 每次恢复动作写 REVIVE_ACTION 日志，便于事后核对是哪个广播把进程拉起来的。
            val locRunning = LocationService.isRunning
            if (SettingUtils.enableLocation) {
                if (!locRunning) {
                    Log.i(TAG, "★ 自恢复($action)：定位服务未运行 → 兜底启动")
                    LocationService.startServiceFromBackground(context, "Receiver:$action")
                }
                LocationService.scheduleWatchdog(context)
            } else {
                // ★ 2027-01-01 定位总开关关闭：不拉起定位，同时取消 15 分钟 AlarmManager 唤醒闹钟（省电）
                LocationService.cancelAlarmWatchdog(context)
            }
            // JobScheduler 保留：系统调度、仅保活中继（关闭定位时不会拉起定位）
            WatchdogJobService.schedule(context)
            TrackDebugLog.event(
                "REVIVE_ACTION",
                "action" to action,
                "locRunning" to locRunning,
                "enableLocation" to SettingUtils.enableLocation,
                "watchdog" to isWatchdog
            )
        } catch (e: Exception) {
            e.printStackTrace()
            Log.e(TAG, "广播自恢复启动失败($action):${e.message}")
            try { TrackDebugLog.event("REVIVE_ACTION_FAILED", "action" to action, "error" to e.message) } catch (_: Throwable) {}
        }
    }
}

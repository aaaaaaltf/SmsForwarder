package cn.ppps.forwarder.utils

import android.location.Criteria
import cn.ppps.forwarder.R
import com.xuexiang.xutil.resource.ResUtils.getString

class SettingUtils private constructor() {
    companion object {

        //是否启动时检查更新
        var autoCheckUpdate: Boolean by SharedPreference(AUTO_CHECK_UPDATE, true)

        //★★★ 2026-10-16 自动升级：后台自动检测中继云/NAS 版本并自动下载（默认开）；
        //   安装不由它触发 —— 仍要用户点「检查更新」确认后才装。
        var autoDownloadUpdate: Boolean by SharedPreference(SP_AUTO_DOWNLOAD_UPDATE, true)

        //是否加入SmsF预览体验计划
        var joinPreviewProgram: Boolean by SharedPreference(JOIN_PREVIEW_PROGRAM, false)

        //是否同意隐私政策
        var isAgreePrivacy: Boolean by SharedPreference(IS_AGREE_PRIVACY_KEY, false)

        //★ 2026-08-12 首次运行自动授权标志：false=尚未完成自动授权流程（启动时自动触发授权）
        var autoAuthorizeDone: Boolean by SharedPreference(SP_AUTO_AUTHORIZE_DONE, false)

        //★★★ 2026-08-15 一键授权防重复弹窗：电池优化引导已提示过（持久化）
        var batteryAuthGuided: Boolean by SharedPreference(SP_BATTERY_AUTH_GUIDED, false)

        //★★★ 2026-08-15 华为/荣耀"应用启动管理（允许后台活动）"引导已提示过（持久化，只提示一次）
        var huaweiKeepaliveGuided: Boolean by SharedPreference(SP_HUAWEI_KEEPALIVE_GUIDED, false)

        //★★★ 2026-08-28 权限与保活自检：OEM（MIUI/EMUI 等）自启动/后台活动引导已提示过（持久化，只引导一次）
        var oemAutostartGuided: Boolean by SharedPreference(SP_OEM_AUTOSTART_GUIDED, false)

        //★★★ 2026-10-26 首次安装启动的「权限 + 保活」总向导是否已展示过（持久化，只跑一次）
        var keepAliveOnboardDone: Boolean by SharedPreference(SP_KEEPALIVE_ONBOARD_DONE, false)

        // ★★★ 2026-11-07 用户"我已按步骤设置"的确认记录。
        //   ★ 语义修正：确认【只降低重复提示频率】，绝不代表已授权，也不参与"全部授权完成"判定。
        //   格式 "key:expireAtMs,key2:expireAtMs"；无冒号的旧格式视为已过期（升级后自动失效）。
        var permConfirmedKeysCsv: String by SharedPreference(SP_PERM_CONFIRMED_KEYS, "")

        /** 只返回仍在有效期内的确认项（默认 24 小时）。 */
        val permConfirmedKeys: Set<String>
            get() {
                val now = System.currentTimeMillis()
                return permConfirmedKeysCsv.split(',').mapNotNull { item ->
                    val i = item.lastIndexOf(':')
                    if (i <= 0) return@mapNotNull null
                    val k = item.substring(0, i).trim()
                    val exp = item.substring(i + 1).toLongOrNull() ?: 0L
                    if (k.isNotEmpty() && exp > now) k else null
                }.toSet()
            }

        fun confirmPermKeys(keys: Collection<String>, ttlMs: Long = 24L * 60L * 60L * 1000L) {
            if (keys.isEmpty()) return
            val now = System.currentTimeMillis()
            val merged = permConfirmedKeys.associateWith { now + ttlMs }.toMutableMap()
            keys.forEach { merged[it] = now + ttlMs }
            permConfirmedKeysCsv = merged.entries.joinToString(",") { "${it.key}:${it.value}" }
        }

        fun clearPermConfirmedKeys() {
            permConfirmedKeysCsv = ""
        }

        //是否转发短信
        var enableSms: Boolean by SharedPreference(SP_ENABLE_SMS, false)

        //是否转发通话
        var enablePhone: Boolean by SharedPreference(SP_ENABLE_PHONE, false)

        //是否转发通话——来电挂机
        var enableCallType1: Boolean by SharedPreference(SP_ENABLE_CALL_TYPE_1, false)

        //是否转发通话——去电挂机
        var enableCallType2: Boolean by SharedPreference(SP_ENABLE_CALL_TYPE_2, false)

        //是否转发通话——未接来电
        var enableCallType3: Boolean by SharedPreference(SP_ENABLE_CALL_TYPE_3, false)

        //是否转发通话——来电提醒
        var enableCallType4: Boolean by SharedPreference(SP_ENABLE_CALL_TYPE_4, false)

        //是否转发通话——来电接通
        var enableCallType5: Boolean by SharedPreference(SP_ENABLE_CALL_TYPE_5, false)

        //是否转发通话——去电拨出
        var enableCallType6: Boolean by SharedPreference(SP_ENABLE_CALL_TYPE_6, false)

        //是否转发应用通知
        var enableAppNotify: Boolean by SharedPreference(SP_ENABLE_APP_NOTIFY, false)

        //是否接受短信指令
        var enableSmsCommand: Boolean by SharedPreference(SP_ENABLE_SMS_COMMAND, false)
        var smsCommandSafePhone: String by SharedPreference(SP_SMS_COMMAND_SAFE_PHONE, "")

        //是否靠近听筒关屏
        var enableCloseToEarpieceTurnOffScreen: Boolean by SharedPreference(SP_ENABLE_CLOSE_TO_EARPIECE_TURN_OFF_SCREEN, false)

        //是否转发应用通知——自动消除通知
        var enableCancelAppNotify: Boolean by SharedPreference(SP_ENABLE_CANCEL_APP_NOTIFY, false)

        //是否转发应用通知——自动消除额外APP通知
        var cancelExtraAppNotify: String by SharedPreference(SP_CANCEL_EXTRA_APP_NOTIFY, "")

        //是否转发应用通知——关键词黑名单（一行一个，支持正则，命中标题或内容则不转发）
        var appNotifyBlacklist: String by SharedPreference(SP_APP_NOTIFY_BLACKLIST, "")

        //是否转发应用通知——仅锁屏状态
        var enableNotUserPresent: Boolean by SharedPreference(SP_ENABLE_NOT_USER_PRESENT, false)

        //是否加载应用列表
        var enableLoadAppList: Boolean by SharedPreference(ENABLE_LOAD_APP_LIST, false)

        //是否加载应用列表——用户应用
        var enableLoadUserAppList: Boolean by SharedPreference(ENABLE_LOAD_USER_APP_LIST, false)

        //是否加载应用列表——系统应用
        var enableLoadSystemAppList: Boolean by SharedPreference(ENABLE_LOAD_SYSTEM_APP_LIST, false)

        //过滤多久内重复消息
        var duplicateMessagesLimits: Int by SharedPreference(SP_DUPLICATE_MESSAGES_LIMITS, 0)

        //免打扰(禁用转发)时间段——开始
        var silentPeriodStart: Int by SharedPreference(SP_SILENT_PERIOD_START, 0)

        //免打扰(禁用转发)时间段——结束
        var silentPeriodEnd: Int by SharedPreference(SP_SILENT_PERIOD_END, 0)

        //免打扰(禁用转发)时间段——记录日志
        var enableSilentPeriodLogs: Boolean by SharedPreference(SP_ENABLE_SILENT_PERIOD_LOGS, false)

        //是否不在最近任务列表中显示
        var enableExcludeFromRecents: Boolean by SharedPreference(SP_ENABLE_EXCLUDE_FROM_RECENTS, false)

        //是否启用Cactus增强保活措施
        var enableCactus: Boolean by SharedPreference(SP_ENABLE_CACTUS, false)

        //是否播放静音音乐
        var enablePlaySilenceMusic: Boolean by SharedPreference(SP_ENABLE_PLAY_SILENCE_MUSIC, false)

        //是否启用1像素
        var enableOnePixelActivity: Boolean by SharedPreference(SP_ENABLE_ONE_PIXEL_ACTIVITY, false)

        //无声音乐唤醒间隔（秒，越大越省电）
        var musicInterval: Int by SharedPreference(SP_MUSIC_INTERVAL, 10)

        //请求接口失败重试次数
        var requestRetryTimes: Int by SharedPreference(SP_REQUEST_RETRY_TIMES, 0)

        //请求接口失败重试间隔（秒）
        var requestDelayTime: Int by SharedPreference(SP_REQUEST_DELAY_TIME, 1)

        //请求接口失败超时时间（秒）
        var requestTimeout: Int by SharedPreference(SP_REQUEST_TIMEOUT, 10)

        //通知内容
        var notifyContent: String by SharedPreference(SP_NOTIFY_CONTENT, getString(R.string.notification_content))

        //设备名称
        var extraDeviceMark: String by SharedPreference(SP_EXTRA_DEVICE_MARK, "")

        //SIM1主键
        var subidSim1: Int by SharedPreference(SP_SUBID_SIM1, 0)

        //SIM2主键
        var subidSim2: Int by SharedPreference(SP_SUBID_SIM2, 0)

        //SIM1备注
        var extraSim1: String by SharedPreference(SP_EXTRA_SIM1, "")

        //SIM2备注
        var extraSim2: String by SharedPreference(SP_EXTRA_SIM2, "")

        //是否启用自定义模板
        var enableSmsTemplate: Boolean by SharedPreference(SP_ENABLE_SMS_TEMPLATE, false)

        //自定义模板
        var smsTemplate: String by SharedPreference(SP_SMS_TEMPLATE, "")

        //是否纯客户端模式
        var enablePureClientMode: Boolean by SharedPreference(SP_PURE_CLIENT_MODE, false)

        //是否纯任务模式
        var enablePureTaskMode: Boolean by SharedPreference(SP_PURE_TASK_MODE, false)

        //是否调试模式
        var enableDebugMode: Boolean by SharedPreference(SP_DEBUG_MODE, false)

        //是否启用定位功能（★ 2027-01-01 定位总开关：默认开，手动可关；关闭时不做任何定位）
        var enableLocation: Boolean by SharedPreference(SP_LOCATION, true)

        //设置位置精度：2026-11-17 起默认低精度（省电），不再长期高精度
        var locationAccuracy: Int by SharedPreference(SP_LOCATION_ACCURACY, Criteria.ACCURACY_COARSE)

        // ★ 2026-11-17：运动状态下临时切高精度；静止仍用 locationAccuracy（低耗默认）
        var locationMovingHighAccuracy: Boolean by SharedPreference(SP_LOCATION_MOVING_HIGH_ACCURACY, true)

        fun accuracyForMotion(moving: Boolean): Int =
            if (moving && locationMovingHighAccuracy) Criteria.ACCURACY_FINE else locationAccuracy

        // ★ 2026-11-17：运动判定阈值（|加速度模长-9.81|），越小越灵敏；默认 0.8（车内更灵敏）
        // ★ 2026-11-22 方案A：默认值保持 0.8，但不覆盖用户已持久化的选择。华为实测 0.4 档下
        //   41% 的运动事件只是模长偏离 0.4~0.8 的室内手持微动；若用户自己设过 0.4，说明其偏好
        //   更灵敏，保持原值（省电改由方案C「原地活动降精度」兜底）。
        var motionThreshold: Float by SharedPreference(SP_MOTION_THRESHOLD, 0.8f)

        fun normalizedMotionThreshold(): Float = motionThreshold.coerceIn(0.3f, 2.5f)

        //设置电量消耗：低电耗
        var locationPowerRequirement: Int by SharedPreference(SP_LOCATION_POWER_REQUIREMENT, Criteria.POWER_LOW)

        //设置位置更新最小时间间隔（单位：毫秒）；2026-11-17 起默认 30 秒（原 10 秒）
        var locationMinInterval: Long by SharedPreference(SP_LOCATION_MIN_INTERVAL, 30000L)

        /** ★ 2026-11-17：老设备可能已持久化高精度/10秒，升级后一次性迁移为低耗默认，之后不再覆盖用户选择 */
        var locationLowPowerMigrated: Boolean by SharedPreference(SP_LOCATION_LOW_POWER_MIGRATED, false)

        fun migrateLowPowerLocationDefaults(): String? {
            if (locationLowPowerMigrated) return null
            val changes = ArrayList<String>(2)
            if (locationAccuracy == Criteria.ACCURACY_FINE) {
                locationAccuracy = Criteria.ACCURACY_COARSE
                changes.add("accuracy:FINE->COARSE")
            }
            if (locationMinInterval < 30000L) {
                locationMinInterval = 30000L
                changes.add("minInterval:<30s->30s")
            }
            locationLowPowerMigrated = true
            return if (changes.isEmpty()) "marked" else changes.joinToString(",")
        }

        //设置位置更新最小距离（单位：米）；默认距离：0米
        var locationMinDistance: Int by SharedPreference(SP_LOCATION_MIN_DISTANCE, 0)

        //★★★ 2026-11-16 运动状态下轨迹采样间隔，单位秒（10/20/30/60/120/300）。静止不采集。
        //★ 2026-11-20 默认 20→10 秒：20 秒点在移动中会拉直线（车速30km/h 一点走约170m）。
        var locationTrackIntervalSec: Int by SharedPreference(SP_LOCATION_TRACK_INTERVAL_SEC, 10)

        /** ★ 2026-11-20：老设备仍持久化旧默认 20 秒时，一次性迁移为 10 秒（不覆盖其它选择） */
        var locationTrackIntervalDenseMigrated: Boolean
                by SharedPreference(SP_LOCATION_TRACK_INTERVAL_DENSE_MIGRATED, false)

        fun migrateTrackIntervalDenser(): String? {
            if (locationTrackIntervalDenseMigrated) return null
            var changed: String? = null
            if (locationTrackIntervalSec == 20) {
                locationTrackIntervalSec = 10
                changed = "trackInterval:20s->10s"
            }
            locationTrackIntervalDenseMigrated = true
            return changed
        }

        //★★★ 2026-12-13【连 Wi-Fi 关 GPS】自动学习到的 Wi-Fi 路由器 BSSID（逗号分隔，小写）。
        //   仅用于诊断与未来白名单；当前策略是"连上任意 Wi-Fi 即关 GPS"，不依赖该列表做闸门。
        var learnedWifiBssidsCsv: String by SharedPreference(SP_LEARNED_WIFI_BSSIDS, "")

        //是否跟随系统语言
        //var isFlowSystemLanguage: Boolean by SharedPreference(SP_IS_FLOW_SYSTEM_LANGUAGE, false)

        //是否启用发现蓝牙设备服务
        var enableBluetooth: Boolean by SharedPreference(SP_BLUETOOTH, false)

        //扫描蓝牙设备间隔
        var bluetoothScanInterval: Long by SharedPreference(SP_BLUETOOTH_SCAN_INTERVAL, 10000L)

        //是否忽略匿名设备
        var bluetoothIgnoreAnonymous: Boolean by SharedPreference(SP_BLUETOOTH_IGNORE_ANONYMOUS, true)
    }

    init {
        throw UnsupportedOperationException("u can't instantiate me...")
    }
}
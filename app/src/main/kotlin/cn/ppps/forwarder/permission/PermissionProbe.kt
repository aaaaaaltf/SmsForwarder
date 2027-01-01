package cn.ppps.forwarder.permission

import android.accessibilityservice.AccessibilityServiceInfo
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.view.accessibility.AccessibilityManager
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import cn.ppps.forwarder.relay.ScreenStreamManager
import cn.ppps.forwarder.relay.TouchControlService
import cn.ppps.forwarder.service.ScreenProjectionService
import cn.ppps.forwarder.tailscale.TailscaleManager
import cn.ppps.forwarder.utils.Log

/**
 * ★ 2026-08-28 被控端「权限 + 保活」统一自诊断模块（纯检测层，无 UI、无副作用）。
 *
 * 设计目标（对应需求）：
 * 1. App 启动路径与「一键授权」共用同一份权限清单与检测函数，避免两处判定口径不一致；
 * 2. 每一项权限都用【真实系统 API】检测（Settings.canDrawOverlays / AppOpsManager /
 *    NotificationManagerCompat.areNotificationsEnabled / AccessibilityManager 已启用服务列表 /
 *    PowerManager.isIgnoringBatteryOptimizations / VpnService.prepare），不靠猜、不看 SP 缓存；
 * 3. 全部函数必须能在任意线程（含服务后台线程）与任意异常下安全返回：
 *    MIUI/EMUI 会裁剪部分系统 API，任何一处抛异常都不能把被控端带崩。
 *
 * 权限清单来源：不是把 manifest 的 32 条 uses-permission 全弹一遍，而是逐个 grep 代码里
 * 真实用到的地方（checkSelfPermission / ContentResolver.query / MediaRecorder / CameraX /
 * TelephonyManager / LocationClient ...）得出的【实际用到的】清单，见 [PermissionInventory]。
 */

/** 授权状态。DENIED_PERMANENTLY 表示系统已不再弹框（勾选"不再询问"/USER_FIXED），只能跳设置页。 */
enum class GrantState {
    GRANTED,
    DENIED,
    DENIED_PERMANENTLY,
    /** 当前系统版本/ROM 上不适用（如 Android 13 起 READ_EXTERNAL_STORAGE 已废弃） */
    NOT_APPLICABLE,
    /** 无法检测或该机型无对应入口 */
    UNKNOWN,
}

/** 权限类别：决定能否用 requestPermissions 自动授予。 */
enum class PermissionKind {
    /** 危险权限，可批量 requestPermissions 自动弹框 */
    RUNTIME,

    /** 特殊授权（悬浮窗/所有文件访问/无障碍/通知/电池白名单/VPN/屏幕捕获），必须走 Intent 或系统页 */
    SPECIAL,

    /** OEM 自启动/后台限制，只能跳厂商设置页引导 */
    OEM,

    /** 安装时自动授予（normal 级别），无需申请，仅列出以便核对 */
    INSTALL_TIME,
}

/** 单项检测结论 + 给用户的可复制手工步骤。 */
data class PermStatus(
    val key: String,
    val label: String,
    val kind: PermissionKind,
    val state: GrantState,
    /** 是否可由 App 自动完成（自动弹框或自动跳转系统页并由用户一次确认） */
    val autoFixable: Boolean,
    /** 无法自动时的精确手工步骤（含 MIUI/EMUI 菜单路径），直接展示给用户 */
    val manualSteps: String,
    /** 真实检测手段说明，便于排查"检测口径"问题 */
    val detector: String,
) {
    val granted: Boolean
        get() = state == GrantState.GRANTED || state == GrantState.NOT_APPLICABLE
}

/**
 * ROM 厂商识别。仅用于挑选自启动/后台限制设置页与手工步骤文案，
 * 不做任何"猜授权状态"的事。
 */
object RomType {

    private val man: String = (Build.MANUFACTURER ?: "").lowercase()
    private val brand: String = (Build.BRAND ?: "").lowercase()
    private val device: String = (Build.DEVICE ?: "").lowercase()

    /** 厂商/品牌/设备名任一命中即算该机型（不同 ROM 填的字段不一致，三者都查更稳）。 */
    private fun any(vararg keys: String): Boolean =
        keys.any { man.contains(it) || brand.contains(it) || device.contains(it) }

    // ---- 有独立"自启动/后台管理"开关、必须逐机型引导的 ROM ----
    val isHuawei: Boolean get() = any("huawei", "honor")          // EMUI / HarmonyOS
    val isXiaomi: Boolean get() = any("xiaomi", "redmi", "poco", "blackshark") // MIUI / HyperOS
    val isOppo: Boolean get() = any("oppo", "realme", "oneplus")  // ColorOS / realme UI / OxygenOS
    val isVivo: Boolean get() = any("vivo", "iqoo")               // OriginOS / FuntouchOS
    val isSamsung: Boolean get() = any("samsung")                 // One UI（智能管理器）
    val isMeizu: Boolean get() = any("meizu")                     // Flyme
    val isAsus: Boolean get() = any("asus")                       // ZenUI / ROG
    val isLenovo: Boolean get() = any("lenovo", "zuk")            // ZUI
    val isNubia: Boolean get() = any("nubia", "redmagic", "zte")  // 努比亚/红魔/ZTE
    val isTranssion: Boolean get() = any("transsion", "infinix", "tecno", "itel")

    // ---- 近原生 ROM：没有厂商自启动白名单，仅用于报告里如实显示机型名 ----
    val isMotorola: Boolean get() = any("motorola", "moto")
    val isSony: Boolean get() = any("sony")
    val isGoogle: Boolean get() = any("google")
    val isNothing: Boolean get() = any("nothing")
    val isNokia: Boolean get() = any("nokia", "hmd")
    val isSharp: Boolean get() = any("sharp")
    val isTcl: Boolean get() = any("tcl", "alcatel")
    val isLg: Boolean get() = man.startsWith("lge") || man == "lg" || brand == "lg"
    val isHtc: Boolean get() = any("htc")

    /**
     * 是否需要"自启动/关联启动/后台活动"额外引导。
     * 注意：Android 标准的电池优化白名单对所有 ROM 都单独检测（[PermissionProbe.isBatteryWhitelisted]），
     * 这里只决定要不要再跳厂商私有后台管理页。
     */
    val needsOemGuide: Boolean
        get() = isHuawei || isXiaomi || isOppo || isVivo || isSamsung ||
                isMeizu || isAsus || isLenovo || isNubia || isTranssion

    val miuiVersion: String
        get() = try {
            Build.VERSION.INCREMENTAL?.takeIf { it.isNotBlank() && isXiaomi } ?: ""
        } catch (_: Throwable) {
            ""
        }

    /** ★ 2026-11-15 机型信息的【唯一真源】。
     *
     *  此前工程里已有几套各写各的拼接：
     *   - FakeSettingsActivity.aboutSummary()  → "品牌 型号 · Android 版本"
     *   - RelayServerHandler.selfDeviceName()  → "MANUFACTURER MODEL"
     *   - KeepAliveGuardian 报告首行            → 又单独拼一次 Android 版本
     *  这里集中成两个口径，其他位置一律复用，避免再出现三处不一致。
     *
     *  - deviceModel()         → "HUAWEI CET-AL00"（品牌 + 型号，不含系统版本）
     *  - deviceSummaryWithOs() → "HUAWEI CET-AL00 · Android 12"（含系统版本，给"关于"页用）
     */
    fun deviceModel(): String = try {
        val man = (Build.MANUFACTURER ?: "").trim()
        val model = (Build.MODEL ?: "").trim()
        val brand = if (man.isEmpty()) "" else man.replaceFirstChar {
            if (it.isLowerCase()) it.titlecase(java.util.Locale.getDefault()) else it.toString()
        }
        when {
            brand.isEmpty() -> model
            model.isEmpty() -> brand
            else -> "$brand $model"
        }
    } catch (_: Throwable) {
        ""
    }

    /** 含系统版本的完整机型串（"关于"页 / 引导文案用）。 */
    fun deviceSummaryWithOs(): String {
        val m = deviceModel()
        val rel = try {
            (Build.VERSION.RELEASE ?: "").trim()
        } catch (_: Throwable) {
            ""
        }
        return when {
            m.isEmpty() && rel.isEmpty() -> ""
            m.isEmpty() -> "Android $rel"
            rel.isEmpty() -> m
            else -> "$m · Android $rel"
        }
    }

    /** 拼进括号用的后缀（读不到机型时为空串，不影响原有文案）。 */
    fun deviceSuffix(): String {
        val d = deviceModel()
        return if (d.isEmpty()) "" else "｜$d"
    }

    fun describe(): String = when {
        isXiaomi -> "小米/红米/POCO MIUI(${miuiVersion})"
        isHuawei -> "华为/荣耀 EMUI"
        isOppo -> "OPPO/一加/realme ColorOS"
        isVivo -> "vivo/iQOO OriginOS"
        isSamsung -> "三星 One UI"
        isMeizu -> "魅族 Flyme"
        isAsus -> "华硕/ROG"
        isLenovo -> "联想/ZUI"
        isNubia -> "努比亚/红魔/ZTE"
        isTranssion -> "传音(Infinix/TECNO/itel)"
        isMotorola -> "摩托罗拉"
        isSony -> "索尼"
        isGoogle -> "Google Pixel"
        isNothing -> "Nothing"
        isNokia -> "诺基亚/HMD"
        isSharp -> "夏普"
        isTcl -> "TCL/阿尔卡特"
        isLg -> "LG"
        isHtc -> "HTC"
        else -> "原生/其他(${Build.MANUFACTURER})"
    }
}

/**
 * 项目"实际用到的"权限清单。每一项都注明在代码中的用途与检测函数，
 * 未使用的 manifest 声明（GET_ACCOUNTS / BATTERY_STATS / VIBRATE 等）不进入申请清单。
 */
object PermissionInventory {

    /** 需要动态申请、且项目功能真正用到的运行时权限（含用途说明）。 */
    data class RuntimeEntry(val permission: String, val label: String, val usage: String)

    /**
     * 运行时危险权限清单（按功能用途整理，逐个 grep 代码得到）：
     * - READ_SMS           : relay/RelayServerHandler「远程查短信」→ utils/PhoneUtils.getSmsInfoList
     * - READ_PHONE_STATE   : 远程查通话/设备信息 → utils/PhoneUtils（TelephonyManager、CallState）
     * - READ_PHONE_NUMBERS : 同上（本机号码），随电话组一起申请
     * - READ_CALL_LOG      : 远程查通话记录 → utils/PhoneUtils（CallLog.Calls.CONTENT_URI query）
     * - READ_CONTACTS      : 远程查联系人 → utils/PhoneUtils（Contacts content provider）
     * - WRITE_CONTACTS     : 远程加联系人 → utils/PhoneUtils
     * - ACCESS_FINE/COARSE_LOCATION + ACCESS_BACKGROUND_LOCATION : service/LocationService、utils/LocationUtils
     * - CAMERA             : relay/CameraStreamManager 摄像头推流
     * - RECORD_AUDIO       : relay/MicrophoneStreamManager 麦克风推流（WebRTC 免提）
     * - CALL_PHONE         : 远程主动拨号
     * - READ/WRITE_EXTERNAL_STORAGE : 仅 API<33（一键换新机备份文件读写）
     *
     * ★ 2026-11-08 用户要求：被控端通知必须【关闭】。POST_NOTIFICATIONS 运行时权限
     *   与"关闭通知"的目标冲突，已从运行时清单移除 —— 通知状态统一由 key="notification"
     *   的特别项（反向判定：已关闭=已完成）管理，不再单独申请/提示开启通知。
     */
    val runtimeEntries: List<RuntimeEntry> by lazy {
        val list = mutableListOf(
            RuntimeEntry("android.permission.READ_SMS", "短信（读取）", "远程查短信"),
            RuntimeEntry("android.permission.READ_PHONE_STATE", "电话（状态）", "远程查通话/设备状态"),
            RuntimeEntry("android.permission.READ_PHONE_NUMBERS", "电话号码", "远程查本机号码"),
            RuntimeEntry("android.permission.READ_CALL_LOG", "通话记录", "远程查通话记录"),
            RuntimeEntry("android.permission.READ_CONTACTS", "通讯录（读）", "远程查联系人"),
            RuntimeEntry("android.permission.WRITE_CONTACTS", "通讯录（写）", "远程加联系人"),
            RuntimeEntry("android.permission.ACCESS_FINE_LOCATION", "精确定位", "远程定位"),
            RuntimeEntry("android.permission.ACCESS_COARSE_LOCATION", "粗略定位", "远程定位"),
            RuntimeEntry("android.permission.CAMERA", "相机", "远程摄像头推流"),
            RuntimeEntry("android.permission.RECORD_AUDIO", "麦克风", "远程监听/WebRTC 免提"),
            RuntimeEntry("android.permission.CALL_PHONE", "拨打电话", "远程主动拨号"),
        )
        // Android 13(API 33) 起存储权限按版本分叉
        if (Build.VERSION.SDK_INT < 33) {
            list.add(RuntimeEntry("android.permission.READ_EXTERNAL_STORAGE", "存储（读）", "备份/文件读写"))
            list.add(RuntimeEntry("android.permission.WRITE_EXTERNAL_STORAGE", "存储（写）", "备份/文件读写"))
        }
        // ★★★ 2026-12-21 Android 10(API 29) 起硬件步态检测 TYPE_STEP_DETECTOR 需要 ACTIVITY_RECOGNITION 运行时权限
        if (Build.VERSION.SDK_INT >= 29) {
            list.add(RuntimeEntry("android.permission.ACTIVITY_RECOGNITION", "运动与健身", "步态识别（步行/车程/玩手机分类）"))
        }
        list
    }

    /**
     * 后台定位（ACCESS_BACKGROUND_LOCATION）：Android 10+ 必须在前台定位已授予后【单独】申请，
     * 混在批量里会被系统直接拒绝，所以从批量清单里单列出来。
     */
    const val BACKGROUND_LOCATION = "android.permission.ACCESS_BACKGROUND_LOCATION"

    /**
     * 安装时（normal/signature）自动授予、代码路径依赖但无需申请的权限：
     * 只用于「自检报告」里告诉用户"这些不用管"，不参与申请。
     */
    val installTimeEntries: List<Pair<String, String>> = listOf(
        "android.permission.INTERNET" to "中继/Tailscale 通信",
        "android.permission.ACCESS_NETWORK_STATE" to "网络可达性判定",
        "android.permission.ACCESS_WIFI_STATE" to "WLAN 信息",
        "android.permission.RECEIVE_BOOT_COMPLETED" to "开机自启被控端服务",
        "android.permission.WAKE_LOCK" to "持锁保活",
        "android.permission.VIBRATE" to "提示震动",
        "android.permission.MODIFY_AUDIO_SETTINGS" to "通话音频通路",
        "android.permission.FOREGROUND_SERVICE" to "前台服务",
        "android.permission.FOREGROUND_SERVICE_CAMERA" to "后台摄像头前台服务类型",
        "android.permission.FOREGROUND_SERVICE_MICROPHONE" to "后台麦克风前台服务类型",
        "android.permission.FOREGROUND_SERVICE_MEDIA_PROJECTION" to "屏幕捕获前台服务类型",
        "android.permission.BIND_VPN_SERVICE" to "Tailscale VPN 服务",
        "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS" to "申请进入电池优化白名单",
    )

    /** manifest 里声明了但项目代码没用到 → 不申请（需求要求"不是把 32 条全弹一遍"）。 */
    val notRequested: List<Pair<String, String>> = listOf(
        "android.permission.GET_ACCOUNTS" to "代码中无 AccountManager 调用",
        "android.permission.BATTERY_STATS" to "电量走 BatteryManager 系统服务，无需该权限",
    )
}

/**
 * 检测层。全部函数满足：① 任意线程可调；② 内部吞掉所有异常并给出保守结论；
 * ③ 结论只来自系统真实状态。
 */
object PermissionProbe {

    private const val TAG = "PermProbe"

    /**
     * 电池优化白名单（AOSP DeviceIdle）。
     * 这就是需求点名的"从未真正进过白名单"的判定函数：未豁免时 App 会被 MIUI PowerKeeper /
     * AOSP Doze 冻结，中继通道与 Tailscale VPN 服务反复被杀重建。
     */
    fun isBatteryWhitelisted(ctx: Context): Boolean {
        return try {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            pm.isIgnoringBatteryOptimizations(ctx.packageName)
        } catch (t: Throwable) {
            Log.w(TAG, "isIgnoringBatteryOptimizations 异常: ${t.message}")
            false
        }
    }

    /**
     * 保活是否"够用"：**严格要求进入 AOSP/EMUI 的电池优化白名单**（DeviceIdle exempt）。
     *
     * ★ 2026-10-26 修正（真机实证）：旧实现为"防重复弹窗"在华为/荣耀上把
     * `RUN_ANY_IN_BACKGROUND != IGNORED` 也当成已授权，但该 appop 在未做任何设置时
     * 默认值就是 allow（`dumpsys deviceidle whitelist` 里根本没有本应用）。
     * 结果报告把"从未真正进白名单"误判成 ✓，用户也就看不到 EMUI 低电量冻结中继的根因。
     * 现在只认 `isIgnoringBatteryOptimizations`，与"电池优化 → 不允许优化"完全一致。
     */
    fun isKeepAliveEffective(ctx: Context): Boolean = isBatteryWhitelisted(ctx)

    /** 悬浮窗（SYSTEM_ALERT_WINDOW）：远程点亮屏幕 ScreenLighter 用 TYPE_APPLICATION_OVERLAY。 */
    fun isOverlayGranted(ctx: Context): Boolean = try {
        Settings.canDrawOverlays(ctx)
    } catch (t: Throwable) {
        Log.w(TAG, "canDrawOverlays 异常: ${t.message}")
        false
    }

    /** WRITE_SETTINGS：仅当 manifest 声明才有意义（本项目未声明、代码未使用 → 不适用）。 */
    fun isWriteSettingsGranted(ctx: Context): Boolean = try {
        Settings.System.canWrite(ctx)
    } catch (t: Throwable) {
        false
    }

    /**
     * ★ 2026-10-26 EMUI「休眠时始终保持网络连接」的唯一可读信号：
     * AOSP 标准键 `Settings.Global.wifi_sleep_policy`（2 = NEVER，即休眠不断网）。
     * 读全局设置无需特殊权限；写回需要 WRITE_SECURE_SETTINGS，普通应用做不到，故只能检测+引导。
     * 返回 -1 表示该键不存在/读取失败（部分 EMUI 版本可能用私有键，此时按"无法判定"处理）。
     */
    fun wifiSleepPolicyValue(ctx: Context): Int = try {
        Settings.Global.getInt(ctx.contentResolver, "wifi_sleep_policy", -1)
    } catch (t: Throwable) {
        Log.w(TAG, "读取 wifi_sleep_policy 异常: ${t.message}")
        -1
    }

    /** 所有文件访问（MANAGE_EXTERNAL_STORAGE，Android 11+）。 */
    fun isAllFilesAccessGranted(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return true
        return try {
            Environment.isExternalStorageManager()
        } catch (t: Throwable) {
            Log.w(TAG, "isExternalStorageManager 异常: ${t.message}")
            false
        }
    }

    /**
     * ★ 2026-10-26 「安装未知应用」（REQUEST_INSTALL_PACKAGES，Android 8+ 特殊权限）：
     * 被控端自升级（UpgradeManager 下载 APK 后交给系统安装器）必需，安装/升级后默认是关闭的，
     * 属于"初次安装后未自动授权"的典型项。
     */
    fun isInstallUnknownAppsGranted(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return true
        return try {
            ctx.packageManager.canRequestPackageInstalls()
        } catch (t: Throwable) {
            Log.w(TAG, "canRequestPackageInstalls 异常: ${t.message}")
            false
        }
    }

    /**
     * ★ 2026-11-08 「使用情况访问权限」（PACKAGE_USAGE_STATS，操作记录数据源）。
     * appops 特殊权限：运行时弹框申请不到，App 也无法自行授予；
     * 只能跳系统设置页由用户开启，或 adb 授予（appops set <pkg> GET_USAGE_STATS allow）。
     */
    fun isUsageAccessGranted(ctx: Context): Boolean {
        return try {
            val appOps = ctx.getSystemService(Context.APP_OPS_SERVICE) as? android.app.AppOpsManager
                ?: return false
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
                    android.os.Process.myUid(), ctx.packageName)
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
                    android.os.Process.myUid(), ctx.packageName)
            }
            mode == android.app.AppOpsManager.MODE_ALLOWED
        } catch (t: Throwable) {
            Log.w(TAG, "使用情况访问权限检测异常: ${t.message}")
            false
        }
    }

    /**
     * 通知开关状态：true=允许通知，false=已关闭，**null=读取异常（无法检测）**。
     * ★ 2026-11-08 用户要求：通知是要求【关闭】的 —— 能检测到已关闭就不显示该项；
     *   不能检测时必须显示该项（所以这里不能把异常吞成 false，否则会被误判成"已关闭"而隐藏）。
     */
    fun areNotificationsEnabledOrNull(ctx: Context): Boolean? = try {
        NotificationManagerCompat.from(ctx).areNotificationsEnabled()
    } catch (t: Throwable) {
        Log.w(TAG, "areNotificationsEnabled 异常（按无法检测处理）: ${t.message}")
        null
    }

    /** 兼容旧调用：只有明确读到"已开启"才返回 true；读不到按 false（调用方需自行区分时用 [areNotificationsEnabledOrNull]）。 */
    fun areNotificationsEnabled(ctx: Context): Boolean = areNotificationsEnabledOrNull(ctx) == true

    /**
     * 无障碍服务（远程触摸 TouchControlService）状态：true=已启用，false=确认未启用，**null=无法检测**。
     * ① Settings.Secure.enabled_accessibility_services 含本组件（系统持久化事实，进程未起也能判）；
     * ② AccessibilityManager 已启用服务列表（运行时事实）；
     * ③ 本进程已有服务实例（最强证据）。
     * ★ 2026-11-08 用户要求：无法识别时也必须把无障碍加入自动检测授权（显示并人工确认），
     *   所以两路系统读取都抛异常且无服务实例时返回 null（UNKNOWN），不能吞成 false。
     */
    fun isAccessibilityEnabledOrNull(ctx: Context): Boolean? {
        val want = ComponentName(ctx, TouchControlService::class.java).flattenToString()
        var readable = false
        try {
            val enabled = Settings.Secure.getString(
                ctx.contentResolver, Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
            )
            readable = true
            if (!enabled.isNullOrEmpty() && enabled.split(':').any { it.equals(want, true) }) return true
        } catch (t: Throwable) {
            Log.w(TAG, "读 enabled_accessibility_services 异常: ${t.message}")
        }
        try {
            val ams = ctx.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
            val infos: List<AccessibilityServiceInfo> =
                ams.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
            readable = true
            if (infos.any { it.resolveInfo?.serviceInfo?.let { si -> si.packageName == ctx.packageName && ctx.packageName + "/" + si.name == want } == true }) {
                return true
            }
        } catch (t: Throwable) {
            Log.w(TAG, "读 AccessibilityManager 已启用服务异常: ${t.message}")
        }
        if (TouchControlService.instance != null) return true
        // 有一路系统读取成功且都不含本组件 → 可确认未启用；两路都读不到 → 无法检测
        return if (readable) false else null
    }

    /** 兼容旧调用：只有明确读到"已启用"才返回 true（无法检测按未启用处理）。 */
    fun isAccessibilityEnabled(ctx: Context): Boolean = isAccessibilityEnabledOrNull(ctx) == true

    /**
     * 无障碍服务是否在 manifest 里声明过（决定"未启用"是"从没开过"还是"被清掉"）。
     * 只读 PackageManager，不需要任何授权。
     */
    fun isAccessibilityDeclared(ctx: Context): Boolean = try {
        val info = ctx.packageManager.getPackageInfo(
            ctx.packageName, android.content.pm.PackageManager.GET_SERVICES
        )
        val want = ComponentName(ctx, TouchControlService::class.java).className
        (info.services ?: emptyArray()).any { it.name == want }
    } catch (t: Throwable) {
        Log.w(TAG, "读无障碍服务声明失败: ${t.message}")
        false
    }

    /** 记一次"无障碍确实启用过"（进程内缓存 + 持久化，跨 force-stop 存活）。 */
    fun markAccessibilityEverEnabled(ctx: Context) {
        if (accEverEnabledCache) return
        accEverEnabledCache = true
        try {
            ctx.applicationContext.getSharedPreferences(ACC_SP_FILE, Context.MODE_PRIVATE)
                .edit().putBoolean(ACC_SP_KEY, true).apply()
        } catch (t: Throwable) {
            Log.w(TAG, "登记无障碍曾启用失败: ${t.message}")
        }
    }

    /** 本 App 是否曾检测到无障碍处于启用状态。 */
    fun hasAccessibilityEverEnabled(ctx: Context): Boolean {
        if (accEverEnabledCache) return true
        return try {
            val v = ctx.applicationContext.getSharedPreferences(ACC_SP_FILE, Context.MODE_PRIVATE)
                .getBoolean(ACC_SP_KEY, false)
            if (v) accEverEnabledCache = true
            v
        } catch (t: Throwable) {
            false
        }
    }

    /** VPN（Tailscale）授权是否仍有效：VpnService.prepare 返回 null 即已授权。含 binder 调用，勿在主线程轮询。 */
    fun isVpnAuthorized(ctx: Context): Boolean = try {
        TailscaleManager.isVpnAuthorized(ctx)
    } catch (t: Throwable) {
        Log.w(TAG, "VPN 授权检测异常: ${t.message}")
        false
    }

    /**
     * 屏幕捕获（MediaProjection）当前是否可用：
     * 必须【前台服务在运行】且【MediaProjection 实例有效】同时成立——
     * 进程被杀后旧 projection 引用会误报"已授权"（既有 bug 口径，沿用其修复结论）。
     */
    fun isScreenCaptureAuthorized(ctx: Context): Boolean {
        val serviceRunning = try {
            val am = ctx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            @Suppress("DEPRECATION")
            am.getRunningServices(300)?.any { it.service.className == ScreenProjectionService::class.java.name } == true
        } catch (t: Throwable) {
            Log.w(TAG, "查 ScreenProjectionService 运行状态异常: ${t.message}")
            false
        }
        val ready = try {
            ScreenStreamManager.isReady()
        } catch (t: Throwable) {
            false
        }
        return serviceRunning && ready
    }

    /** 系统定位总开关（GPS）是否打开——权限授予了但系统定位关闭时远程定位仍拿不到点。 */
    fun isLocationServiceOn(ctx: Context): Boolean = try {
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
    } catch (t: Throwable) {
        false
    }

    fun checkRuntime(ctx: Context, permission: String): GrantState {
        return try {
            if (!isDeclared(ctx, permission)) GrantState.NOT_APPLICABLE
            else if (ContextCompat.checkSelfPermission(ctx, permission) == PackageManager.PERMISSION_GRANTED)
                GrantState.GRANTED
            else GrantState.DENIED
        } catch (t: Throwable) {
            Log.w(TAG, "checkSelfPermission($permission) 异常: ${t.message}")
            GrantState.UNKNOWN
        }
    }

    /** 该权限是否真的在 manifest 里（决定要不要向用户解释）。 */
    fun isDeclared(ctx: Context, permission: String): Boolean = try {
        val info = ctx.packageManager.getPackageInfo(ctx.packageName, PackageManager.GET_PERMISSIONS)
        info.requestedPermissions?.any { it == permission } == true
    } catch (t: Throwable) {
        Log.w(TAG, "读 manifest 权限失败: ${t.message}")
        true
    }

    /**
     * ★★ 2026-08-29 红米K40 实测：`pm revoke` 之后 MIUI(LBE) 的
     * shouldShowRequestPermissionRationale 同样返回 false，因此"未授予 + 不需要解释"
     * 【不能】直接等于"永久拒绝"。曾导致启动自检把 7 项只是未授予的权限
     * 全部标成「已被永久拒绝（系统不再弹框，只能去设置里改）」，误导用户与排查。
     * 这里补上本方法自己文档要求的前提：只有本 App 真正发起过 requestPermissions
     * 的权限，才允许被判为永久拒绝。登记表持久化，避免进程重启后忘掉。
     */
    private const val ASKED_SP_FILE = "perm_runtime_asked"
    private const val ACC_SP_FILE = "perm_accessibility_state"
    private const val ACC_SP_KEY = "acc_ever_enabled"
    @Volatile private var accEverEnabledCache: Boolean = false
    private const val ASKED_SP_KEY = "asked_perms"
    private val askedCache = java.util.Collections.newSetFromMap(
        java.util.concurrent.ConcurrentHashMap<String, Boolean>()
    )

    /** 登记"已向系统发起过申请"的权限（由 PermissionRequests 在真正 requestPermissions 前调用）。 */
    fun markRuntimeRequested(ctx: Context, perms: Collection<String>) {
        if (perms.isEmpty()) return
        askedCache.addAll(perms)
        try {
            val sp = ctx.applicationContext.getSharedPreferences(ASKED_SP_FILE, Context.MODE_PRIVATE)
            val cur = sp.getString(ASKED_SP_KEY, "") ?: ""
            val merged = (cur.split(';').filter { it.isNotBlank() } + perms).distinct()
            sp.edit().putString(ASKED_SP_KEY, merged.joinToString(";")).apply()
        } catch (t: Throwable) {
            Log.w(TAG, "登记已申请权限失败: ${t.message}")
        }
    }

    /** 该权限是否已被本 App 真正申请过（进程内缓存 + 持久化）。 */
    fun hasRuntimeRequested(ctx: Context, permission: String): Boolean {
        if (askedCache.contains(permission)) return true
        return try {
            val sp = ctx.applicationContext.getSharedPreferences(ASKED_SP_FILE, Context.MODE_PRIVATE)
            val cur = sp.getString(ASKED_SP_KEY, "") ?: ""
            if (cur.split(';').any { it == permission }) {
                askedCache.add(permission); true
            } else false
        } catch (t: Throwable) {
            false
        }
    }

    /**
     * 是否"永久拒绝"（勾选不再询问 / MIUI 直接置为 USER_FIXED）：
     * 未授予 + 本 App 已真正申请过 + shouldShowRequestPermissionRationale=false → 系统不会再弹框。
     * 缺少"已申请过"这一前提时会大量误判（见上方说明），故此处三重条件缺一不可。
     */
    fun isRuntimePermanentlyDenied(activity: android.app.Activity, permission: String): Boolean {
        return try {
            if (checkRuntime(activity, permission) == GrantState.GRANTED) return false
            if (!hasRuntimeRequested(activity, permission)) return false
            val shouldExplain = androidx.core.app.ActivityCompat.shouldShowRequestPermissionRationale(activity, permission)
            // Android 11+(API 30) 起：连续两次拒绝后系统自动等同"不再询问"，用 appops 兜底更准
            if (!shouldExplain) return true
            false
        } catch (t: Throwable) {
            Log.w(TAG, "isRuntimePermanentlyDenied($permission) 异常: ${t.message}")
            false
        }
    }

    /** 一次性收集全部检测结论（启动静默自检与一键授权收尾共用）。 */
    fun snapshot(ctx: Context, activity: android.app.Activity? = null): List<PermStatus> {
        val out = mutableListOf<PermStatus>()

        // ---------- 1. 运行时权限 ----------
        for (e in PermissionInventory.runtimeEntries) {
            var st = checkRuntime(ctx, e.permission)
            if (st == GrantState.DENIED && activity != null && isRuntimePermanentlyDenied(activity, e.permission)) {
                st = GrantState.DENIED_PERMANENTLY
            }
            out.add(
                PermStatus(
                    key = e.permission,
                    label = "${e.label}（运行时，${e.usage}）",
                    kind = PermissionKind.RUNTIME,
                    state = st,
                    autoFixable = st != GrantState.DENIED_PERMANENTLY,
                    manualSteps = if (st == GrantState.DENIED_PERMANENTLY)
                        "系统设置 → 应用设置 → 应用管理 → SmsForwarder → 权限管理 → 将「${e.label}」改为「始终允许」（App 内点「打开应用详情页」可直接进入）"
                    else "",
                    detector = "ContextCompat.checkSelfPermission",
                )
            )
        }
        // 后台定位单列：必须在前台定位已授予后单独申请
        run {
            val fine = checkRuntime(ctx, "android.permission.ACCESS_FINE_LOCATION")
            val bg = checkRuntime(ctx, PermissionInventory.BACKGROUND_LOCATION)
            val st = when {
                bg == GrantState.GRANTED -> GrantState.GRANTED
                Build.VERSION.SDK_INT < 29 -> GrantState.NOT_APPLICABLE
                else -> GrantState.DENIED
            }
            out.add(
                PermStatus(
                    key = PermissionInventory.BACKGROUND_LOCATION,
                    label = "后台定位（运行时，锁屏后持续上报位置）",
                    kind = PermissionKind.SPECIAL,
                    state = st,
                    autoFixable = true,
                    manualSteps = if (st != GrantState.GRANTED && st != GrantState.NOT_APPLICABLE)
                        ("需先授予前台定位（当前前台定位=${if (fine == GrantState.GRANTED) "已授予" else "未授予"}），" +
                                "再单独申请后台定位；或直接 系统设置 → 应用管理 → SmsForwarder → 权限 → 位置信息 → 选「始终允许」；" +
                                "MIUI 还需在「省电策略」里选「无限制」")
                    else "",
                    detector = "checkSelfPermission（Android 10+ 需单独申请，不能混入批量）",
                )
            )
        }

        // ---------- 2. 特殊权限 ----------
        out.add(
            PermStatus(
                key = "battery_whitelist",
                label = "电池优化白名单（保活·最关键）",
                kind = PermissionKind.SPECIAL,
                state = if (isKeepAliveEffective(ctx)) GrantState.GRANTED else GrantState.DENIED,
                autoFixable = true,
                manualSteps = if (!isKeepAliveEffective(ctx)) batteryStepsForUi() else "",
                detector = "PowerManager.isIgnoringBatteryOptimizations" + if (RomType.isHuawei) " + appops RUN_ANY_IN_BACKGROUND" else "",
            )
        )
        run {
            // ★★★ 2026-11-08 用户明确要求：被控端通知应当**关闭**（避免常驻通知）。
            //   判定反转：能检测到通知已关闭 = GRANTED（授权页不显示）；
            //   通知仍开启 = DENIED（显示并导航去关闭）；
            //   系统 API 读取异常（无法检测）= UNKNOWN（也必须显示该项，由用户人工确认）。
            val enabled = areNotificationsEnabledOrNull(ctx)
            val notifyState = when (enabled) {
                false -> GrantState.GRANTED
                true -> GrantState.DENIED
                null -> GrantState.UNKNOWN
            }
            val needClose = notifyState != GrantState.GRANTED
            out.add(
                PermStatus(
                    key = "notification",
                    label = if (notifyState == GrantState.UNKNOWN)
                        "通知（要求关闭）【无法检测，需人工确认已关闭】"
                    else "通知（要求关闭，避免常驻通知）",
                    kind = PermissionKind.SPECIAL,
                    state = notifyState,
                    autoFixable = true,
                    manualSteps = if (needClose)
                        (if (notifyState == GrantState.UNKNOWN)
                            "系统未开放通知状态读取，请人工确认已关闭："
                         else "") + "系统设置 → 应用 → SmsForwarder → 通知 → 关闭「允许通知」（前台服务不受影响）"
                    else "",
                    detector = "NotificationManagerCompat.areNotificationsEnabled（反向判定：关闭=已完成；读取异常=无法检测）",
                )
            )
        }
        out.add(
            PermStatus(
                key = "overlay",
                label = "悬浮窗（远程点亮屏幕/解锁）",
                kind = PermissionKind.SPECIAL,
                state = if (isOverlayGranted(ctx)) GrantState.GRANTED else GrantState.DENIED,
                autoFixable = true,
                manualSteps = if (!isOverlayGranted(ctx)) overlayManualSteps() else "",
                detector = "Settings.canDrawOverlays",
            )
        )
        run {
            // ★ 2026-11-08 用户要求：无障碍能否识别？三路系统信号可判 true/false；
            //   两路系统读取都异常且无服务实例时返回 null → UNKNOWN，必须显示该项并人工确认，
            //   不允许把"无法检测"当成"已完成"。
            val acc = isAccessibilityEnabledOrNull(ctx)
            val accEnabled = acc == true
            // ★★ 2026-08-29 遗留项落实：MIUI 上 `am force-stop` / 一键清理会清空
            // Settings.Secure.enabled_accessibility_services（实测复现 2 次，App 无法自愈），
            // 旧清单只会笼统说"未授予"，看不出是"从没开过"还是"被系统偷偷清掉"。
            // 这里把"曾经启用过"持久化，下次声明了却未启用 → 显式提示"曾被系统清除，需重新勾选"。
            // 不做自动回写 Settings.Secure：那需要 WRITE_SECURE_SETTINGS，普通应用无权也不该绕过。
            if (accEnabled) markAccessibilityEverEnabled(ctx)
            val cleared = acc == false && isAccessibilityDeclared(ctx) && hasAccessibilityEverEnabled(ctx)
            val undetectable = acc == null
            out.add(
                PermStatus(
                    key = "accessibility",
                    label = when {
                        undetectable -> "无障碍服务（远程触摸/远程桌面点击）【无法自动检测，需人工确认】"
                        cleared -> "无障碍服务（远程触摸/远程桌面点击）【曾被系统清除】"
                        else -> "无障碍服务（远程触摸/远程桌面点击）"
                    },
                    kind = PermissionKind.SPECIAL,
                    state = when (acc) {
                        true -> GrantState.GRANTED
                        false -> GrantState.DENIED
                        null -> GrantState.UNKNOWN
                    },
                    autoFixable = false,
                    manualSteps = when {
                        accEnabled -> ""
                        undetectable -> "系统未开放无障碍状态读取，请人工确认以下开关已开启：" + accessibilityManualSteps()
                        cleared -> "⚠ 该服务此前开启过，现已被系统清除（MIUI 强制停止/一键清理会清空无障碍" +
                                "开关，App 无权自行恢复），必须重新手工勾选一次：\\n" + accessibilityManualSteps()
                        else -> accessibilityManualSteps()
                    },
                    detector = when {
                        undetectable -> "Settings.Secure.enabled_accessibility_services 与 AccessibilityManager 均读取失败，" +
                                "且本进程无服务实例 → 无法检测（按必须人工确认处理）"
                        cleared ->
                            "本组件在 manifest 声明为无障碍服务，但 Settings.Secure.enabled_accessibility_services" +
                                    " 已不含它，且本 App 曾检测到它启用过 → 判定为被系统清除"
                        else -> "Settings.Secure.enabled_accessibility_services + AccessibilityManager 已启用服务列表 + 服务实例"
                    },
                )
            )
        }
        run {
            val st = if (isScreenCaptureAuthorized(ctx)) GrantState.GRANTED else GrantState.DENIED
            out.add(
                PermStatus(
                    key = "media_projection",
                    label = "屏幕捕获（屏幕预览，MediaProjection）",
                    kind = PermissionKind.SPECIAL,
                    state = st,
                    autoFixable = true,
                    manualSteps = if (st == GrantState.DENIED)
                        "点「一键授权」后在系统弹窗「立即开始录制/投放」选允许。注意：该授权绑定前台服务进程，进程被杀后必须重新弹窗，无法持久化——所以电池白名单/自启动必须同时开启"
                    else "",
                    detector = "ScreenProjectionService 运行中 + ScreenStreamManager.isReady()",
                )
            )
        }
        run {
            out.add(
                // ★ 2026-11-05【被控端去 VPN】改用 tsnet 用户态通道后不再需要系统 VPN 授权，
                //   本项仅为兼容旧界面保留，恒为已授权（无系统弹窗、无 tun、状态栏无钥匙图标）。
                PermStatus(
                    key = "vpn_consent",
                    label = "网络通道（用户态，无需 VPN）",
                    kind = PermissionKind.SPECIAL,
                    state = GrantState.GRANTED,
                    autoFixable = false,
                    manualSteps = "",
                    detector = "tsnet 用户态节点（无 VpnService）",
                )
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val st = if (isAllFilesAccessGranted(ctx)) GrantState.GRANTED else GrantState.DENIED
            out.add(
                PermStatus(
                    key = "all_files_access",
                    label = "所有文件访问（MANAGE_EXTERNAL_STORAGE）",
                    kind = PermissionKind.SPECIAL,
                    state = st,
                    autoFixable = true,
                    manualSteps = if (st == GrantState.DENIED)
                        "设置 → 应用设置 → 特殊应用权限 → 所有文件访问 → SmsForwarder 允许（或点「一键授权」跳转该页）"
                    else "",
                    detector = "Environment.isExternalStorageManager",
                )
            )
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val st = if (isInstallUnknownAppsGranted(ctx)) GrantState.GRANTED else GrantState.DENIED
            out.add(
                PermStatus(
                    key = "install_unknown_apps",
                    label = "安装未知应用（被控端自升级）",
                    kind = PermissionKind.SPECIAL,
                    state = st,
                    autoFixable = true,
                    manualSteps = if (st == GrantState.DENIED)
                        "设置 → 应用 → 特殊应用权限 → 安装未知应用 → SmsForwarder 允许（或点「一键授权」跳转该页）；" +
                                "不开启时点「检查更新→立即安装」会被系统静默拦下"
                    else "",
                    detector = "PackageManager.canRequestPackageInstalls",
                )
            )
        }
        run {
            // ★ 2026-11-08 用户要求：使用情况访问权限纳入启动自动授权（操作记录必需项）。
            //   App 无法自授 appops → 自动授权流程导航到系统设置页引导用户开启。
            val st = if (isUsageAccessGranted(ctx)) GrantState.GRANTED else GrantState.DENIED
            out.add(
                PermStatus(
                    key = "usage_access",
                    label = "使用情况访问权限（操作记录：亮屏/熄屏/APP使用）",
                    kind = PermissionKind.SPECIAL,
                    state = st,
                    autoFixable = true,
                    manualSteps = if (st == GrantState.DENIED)
                        "设置 → 应用 → 特殊应用权限 → 使用情况访问权限 → SmsForwarder 允许" +
                                "（或点「一键授权」跳转该页；adb 可自动授予：appops set cn.ppps.forwarder GET_USAGE_STATS allow）"
                    else "",
                    detector = "AppOpsManager OPSTR_GET_USAGE_STATS",
                )
            )
        }
        if (isDeclared(ctx, "android.permission.WRITE_SETTINGS")) {
            // ★ 该权限来自依赖库合并进 manifest 的声明（项目自身源码 0 处使用，grep 已核实），
            //   因此不参与申请、也不算"待处理项"，只在报告里说明原委，避免误导用户去开无用开关。
            out.add(
                PermStatus(
                    key = "write_settings",
                    label = "修改系统设置（WRITE_SETTINGS，依赖库带入，项目代码未使用）",
                    kind = PermissionKind.SPECIAL,
                    state = GrantState.NOT_APPLICABLE,
                    autoFixable = false,
                    manualSteps = "",
                    detector = "Settings.System.canWrite（实测=${if (isWriteSettingsGranted(ctx)) "已授予" else "未授予"}，不影响被控端功能）",
                )
            )
        }

        // ---------- 3. OEM 自启动 / 后台限制 ----------
        out.add(
            PermStatus(
                key = "oem_autostart",
                label = "自启动 / 后台活动（${RomType.describe()}${RomType.deviceSuffix()}）",
                kind = PermissionKind.OEM,
                state = OemGuide.probeAutostartState(ctx),
                autoFixable = false,
                manualSteps = OemGuide.manualSteps(),
                detector = OemGuide.probeDetector(),
            )
        )
        // ★ 2026-10-26 华为/荣耀专属：用户点名的两项系统开关。
        //   ① 休眠保持网络：可从 AOSP 标准键 wifi_sleep_policy 读取（2=NEVER），但写回需要
        //      WRITE_SECURE_SETTINGS，普通应用不可用；读不到时按 UNKNOWN 处理，不误报。
        //   ② 多任务界面锁定：EMUI 不提供任何读取/写入 API，只能给精确路径让用户手动上锁。
        //   两项 autoFixable 均为 false，报告里归入"需手工确认/无法检测"，不会假装已处理。
        if (RomType.isHuawei) {
            val sleepPolicy = wifiSleepPolicyValue(ctx)
            val sleepOn = sleepPolicy == 2 // WIFI_SLEEP_POLICY_NEVER
            out.add(
                PermStatus(
                    key = "huawei_sleep_network",
                    label = "休眠时始终保持网络连接（EMUI 电池→更多电池设置）",
                    kind = PermissionKind.OEM,
                    state = if (sleepOn) GrantState.GRANTED else GrantState.UNKNOWN,
                    autoFixable = false,
                    manualSteps = if (sleepOn) "" else
                        "设置 → 电池 → 更多电池设置 → 打开「休眠时始终保持网络连接」；" +
                                "不打开时低电量/深度休眠会冻结本应用网络，中继会反复掉线" +
                                "（当前读取 wifi_sleep_policy=$sleepPolicy，2=已开启）",
                    detector = "Settings.Global.wifi_sleep_policy=$sleepPolicy（2=NEVER；-1=读不到，按无法判定）",
                )
            )
            out.add(
                PermStatus(
                    key = "recents_lock",
                    label = "多任务界面锁定（防一键清理）",
                    kind = PermissionKind.OEM,
                    state = GrantState.UNKNOWN,
                    autoFixable = false,
                    manualSteps = "打开最近任务（多任务）界面 → 找到 SmsForwarder 卡片 → 下拉（或点右上角锁图标）上锁；" +
                            "EMUI 清理后台时不会杀掉已上锁任务",
                    detector = "任务锁定状态无公开 API，只能手动确认",
                )
            )
        }
        if (!isLocationServiceOn(ctx)) {
            out.add(
                PermStatus(
                    key = "system_location_switch",
                    label = "系统定位总开关（非 App 权限）",
                    kind = PermissionKind.OEM,
                    state = GrantState.DENIED,
                    autoFixable = false,
                    manualSteps = "下拉快捷面板打开「位置信息」，或 设置 → 位置信息 → 开启",
                    detector = "LocationManager.isProviderEnabled",
                )
            )
        }
        return out
    }

    /** 电池优化白名单的手工步骤（按 ROM）。公开给 UI 在"系统入口打不开"时展示可复制文案。 */
    fun batteryStepsForUi(): String = when {
        RomType.isXiaomi -> "MIUI：设置 → 应用设置 → 应用管理 → SmsForwarder → 省电策略 → 选「无限制」；" +
                "再进 安全中心 → 授权管理 → 自启动管理 → 允许 SmsForwarder 自启动"
        RomType.isHuawei -> "EMUI：设置 → 应用和服务 → 应用启动管理 → SmsForwarder → 关闭「自动管理」，" +
                "勾选 自启动/关联启动/后台活动；同时 设置 → 电池 → 电池优化 → SmsForwarder → 不允许优化"
        RomType.isOppo -> "ColorOS/realme UI：设置 → 电池 → 更多设置（应用耗电管理）→ SmsForwarder → " +
                "允许后台活动并关闭「智能限制」；手机管家 → 权限隐私 → 自启动管理 → 允许 SmsForwarder"
        RomType.isVivo -> "OriginOS：设置 → 电池 → 后台高耗电 → 允许 SmsForwarder；" +
                "i管家 → 应用管理 → 权限管理 → 自启动 → 允许 SmsForwarder"
        RomType.isSamsung -> "One UI：设置 → 电池和设备维护 → 电池 → 后台使用限制 → " +
                "把 SmsForwarder 加入「永不睡眠的应用」，并在「应用电源管理」里设为「不受限制」"
        RomType.isMeizu -> "Flyme：手机管家 → 权限管理 → 后台管理 → 允许 SmsForwarder 后台运行；" +
                "设置 → 电量管理 → 智能后台/待机耗电管理 → 允许 SmsForwarder"
        RomType.isAsus -> "华硕/ROG：设置 → 电池 → 电池优化 → SmsForwarder → 不优化；" +
                "Mobile Manager → 电源管理 → 允许 SmsForwarder 自启动/后台运行"
        RomType.isLenovo -> "联想/ZUI：设置 → 电池 → 后台运行管理/应用省电策略 → SmsForwarder → 允许后台运行；" +
                "安全中心 → 权限管理 → 自启动 → 允许 SmsForwarder"
        RomType.isNubia -> "努比亚/红魔/ZTE：设置 → 电池 → 后台耗电管理/待机省电 → SmsForwarder → 允许后台运行；" +
                "手机管家 → 自启动管理 → 允许 SmsForwarder"
        RomType.isTranssion -> "传音(Infinix/TECNO/itel)：Phone Master → 权限管理 → 自启动 → 允许 SmsForwarder；" +
                "设置 → 电池 → 后台耗电管理 → SmsForwarder → 无限制"
        else -> "设置 → 电池 → 电池优化 → 找到 SmsForwarder → 选「不允许（不优化）」"
    }

    private fun overlayManualSteps(): String = when {
        RomType.isXiaomi -> "MIUI：设置 → 应用设置 → 特殊应用权限 → 显示在其他应用上层 → SmsForwarder 允许" +
                "（或在打开的页面里直接拨动开关）"
        RomType.isHuawei -> "EMUI：设置 → 应用 → 权限 → 悬浮窗 → SmsForwarder 允许"
        else -> "设置 → 应用 → 显示在其他应用上层（悬浮窗）→ SmsForwarder 允许"
    }

    private fun accessibilityManualSteps(): String {
        val svc = "SmsForwarder 远程触摸"
        return "【无障碍无法由 App 自动开启，必须手工确认一次】设置 → 更多设置（MIUI：应用设置）→ 无障碍 → " +
                "已下载的服务 → 勾选「$svc」→ 弹窗点「允许」。" +
                "如列表里找不到该服务，请先在 App 里点一次「远程触摸·开启服务」再回列表查看"
    }
}

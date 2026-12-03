package cn.ppps.forwarder.permission

import android.app.Activity
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import cn.ppps.forwarder.utils.Log

/**
 * ★ 2026-08-28 OEM（MIUI / EMUI 等）自启动与后台限制引导 + 各类跳转结果。
 *
 * 硬要求：任何一步都不得抛异常到调用方（国产 ROM 会裁剪/改系统设置页组件名，
 * 直接 startActivity 常见 ActivityNotFoundException / SecurityException），
 * 找不到组件时退回"给出可复制的手工步骤文案"，绝不崩。
 */

/** 一次跳转的结果，用于把"是否真的打开了对应设置页"如实反馈到 UI。 */
enum class OpenResult {
    /** 已成功拉起系统页面 */
    OPENED,

    /** 系统里找不到对应组件（该 ROM 无此入口或已改名） */
    COMPONENT_MISSING,

    /** 拉起时抛异常（权限受限，如 EMUI 启动管理页需要系统权限） */
    FAILED,

    /** 无需跳转（已授予 / 当前版本不适用） */
    NOT_NEEDED,
}

/**
 * OEM 自启动 / 后台活动管理页。
 * 第三方应用【读不到】MIUI 的自启动开关状态（系统未暴露任何公开 API），
 * 因此检测口径保持诚实：能读到就用真实 API（EMUI 用 appops RUN_ANY_IN_BACKGROUND），
 * 读不到就返回 UNKNOWN 并在 UI 上要求手工确认一次，绝不谎称"已自动授权"。
 */
object OemGuide {

    private const val TAG = "OemGuide"

    /** 各 ROM 的候选设置页（按优先级尝试，全部先经 resolveActivity 校验，避免抛异常）。 */
    private fun candidates(): List<Pair<String, String>> = when {
        RomType.isXiaomi -> listOf(
            "com.miui.securitycenter" to "com.miui.permcenter.autostart.AutoStartManagementActivity",
            "com.miui.securitycenter" to "com.miui.permcenter.permissions.PermissionsEditorActivity",
            "com.miui.safecenter" to "com.miui.permcenter.autostart.AutoStartManagementActivity",
        )
        RomType.isHuawei -> listOf(
            // EMUI/Android 12 起这两个 Activity 需要系统权限，第三方跳会 SecurityException，
            // 仍保留作为老版本可直达的兜底
            "com.huawei.systemmanager" to "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity",
            "com.huawei.systemmanager" to "com.huawei.systemmanager.appcontrol.activity.StartupAppControlActivity",
            "com.huawei.systemmanager" to "com.huawei.systemmanager.optimize.process.ProtectActivity",
        )
        RomType.isOppo -> listOf(
            "com.coloros.safecenter" to "com.coloros.safecenter.permission.startup.StartupAppListActivity",
            "com.oplus.safecenter" to "com.oplus.safecenter.permission.startup.StartupAppListActivity",
        )
        RomType.isVivo -> listOf(
            "com.vivo.permissionmanager" to "com.vivo.permissionmanager.activity.BgStartUpManagerActivity",
            "com.iqoo.secure" to "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager",
        )
        RomType.isSamsung -> listOf(
            "com.samsung.android.sm_cn" to "com.samsung.android.sm.ui.ram.AutoRunActivity",
            "com.samsung.android.sm" to "com.samsung.android.sm.ui.ram.AutoRunActivity",
            "com.samsung.android.lool" to "com.samsung.android.sm.ui.ram.AutoRunActivity",
            "com.samsung.android.lool" to "com.samsung.android.sm.ui.battery.BatteryActivity",
            "com.samsung.android.sm_cn" to "com.samsung.android.sm.ui.battery.BatteryActivity",
        )
        RomType.isMeizu -> listOf(
            "com.meizu.safe" to "com.meizu.safe.permission.SmartBGActivity",
            "com.meizu.safe" to "com.meizu.safe.permission.PermissionMainActivity",
            "com.meizu.safe" to "com.meizu.safe.powerui.PowerAppPermissionActivity",
        )
        RomType.isAsus -> listOf(
            "com.asus.mobilemanager" to "com.asus.mobilemanager.autostart.AutoStartActivity",
            "com.asus.mobilemanager" to "com.asus.mobilemanager.powersaver.PowerSaverSettings",
            "com.asus.mobilemanager" to "com.asus.mobilemanager.MainActivity",
        )
        RomType.isLenovo -> listOf(
            "com.lenovo.powersetting" to "com.lenovo.powersetting.ui.PowerSettingActivity",
            "com.lenovo.security" to "com.lenovo.security.power.BatteryActivity",
            "com.zui.safecenter" to "com.zui.safecenter.MainActivity",
        )
        RomType.isNubia -> listOf(
            "cn.nubia.powercenter" to "cn.nubia.powercenter.ui.PowerCenterActivity",
            "com.zte.heartyservice" to "com.zte.heartyservice.setting.HintDeskSetActivity",
            "com.zte.heartyservice" to "com.zte.heartyservice.setting.ClearMemoryActivity",
        )
        RomType.isTranssion -> listOf(
            "com.transsion.phonemaster" to "com.transsion.phonemaster.activity.PermissionManagerActivity",
            "com.transsion.phonemaster" to "com.transsion.phonemaster.activity.PowerSavingActivity",
            "com.transsion.phonemaster" to "com.cyin.himgr.autostart.AutoStartActivity",
            "com.transsion.phonemaster" to "com.transsion.phonemaster.activity.MainActivity",
        )
        else -> emptyList()
    }

    /** 找到第一个真实存在且可拉起的组件（只查询，不启动）。 */
    fun resolveComponent(ctx: Context): ComponentName? {
        val pm = ctx.packageManager
        for ((pkg, cls) in candidates()) {
            try {
                val intent = Intent().setComponent(ComponentName(pkg, cls))
                if (pm.resolveActivity(intent, 0) != null) return ComponentName(pkg, cls)
            } catch (t: Throwable) {
                Log.w(TAG, "resolveActivity($pkg/$cls) 异常: ${t.message}")
            }
        }
        return null
    }

    /** 该 ROM 是否有可直达的自启动/后台管理页（用于报告里区分"可跳转引导"与"仅手工步骤"）。 */
    fun hasJumpEntry(ctx: Context): Boolean = resolveComponent(ctx) != null

    /** 检测口径描述（展示在报告里，说明结论怎么来的）。 */
    fun probeDetector(): String = when {
        !RomType.needsOemGuide -> "原生/其他 ROM，无厂商后台管控"
        RomType.isHuawei -> "appops RUN_ANY_IN_BACKGROUND（EMUI 后台活动开关）+ 组件可达性探测"
        else -> "厂商自启动开关无公开读取 API → 只能手工确认（组件可达性已探测）"
    }

    /**
     * 自启动/后台限制状态：
     * - 非国产 ROM → NOT_APPLICABLE
     * - 华为 → 读 appops RUN_ANY_IN_BACKGROUND，但 **只有 MODE_ALLOWED / MODE_FOREGROUND 才算已放行**
     * - 其他国产 ROM → UNKNOWN（系统不暴露，如实标注"需手工确认"）
     *
     * ★★★ 2026-11-15【华为自启动被误判为已授权，整条引导被跳过】真机取证：
     *   华为 CET-AL00（Android 12）执行 `appops get cn.ppps.forwarder RUN_ANY_IN_BACKGROUND`
     *   返回 `No operations. Default mode: allow` —— checkOpNoThrow 得到 MODE_DEFAULT(3)。
     *   旧实现 `else -> GRANTED` 把 MODE_DEFAULT 当成"已授权"，于是
     *   ServerFragment.checkManualPermissions 第 5 步 `!= GRANTED` 不成立，
     *   **连应用信息页都不打开**，用户永远看不到"应用启动管理/手动管理（自启动·关联启动·后台活动）"。
     *   MODE_DEFAULT 的语义是"系统未给结论"，不能当作已放行 → 归为 UNKNOWN，让引导与报告照常出现。
     */
    fun probeAutostartState(ctx: Context): GrantState {
        if (!RomType.needsOemGuide) return GrantState.NOT_APPLICABLE
        if (RomType.isHuawei) {
            return try {
                val am = ctx.getSystemService(Context.APP_OPS_SERVICE) as android.app.AppOpsManager
                @Suppress("UNCHECKED_CAST")
                val mode = am.javaClass.getMethod(
                    "checkOpNoThrow", String::class.java, Int::class.javaPrimitiveType, String::class.java
                ).invoke(am, "android:run_any_in_background", ctx.applicationInfo.uid, ctx.packageName) as? Int
                when {
                    mode == null -> GrantState.UNKNOWN
                    mode == android.app.AppOpsManager.MODE_IGNORED -> GrantState.DENIED
                    mode == android.app.AppOpsManager.MODE_ALLOWED ||
                            mode == android.app.AppOpsManager.MODE_FOREGROUND -> GrantState.GRANTED
                    // MODE_DEFAULT 等"系统没给结论"的情况一律 UNKNOWN，绝不冒充已授权
                    else -> GrantState.UNKNOWN
                }
            } catch (t: Throwable) {
                Log.w(TAG, "EMUI 后台活动 appops 读取失败: ${t.message}")
                GrantState.UNKNOWN
            }
        }
        return GrantState.UNKNOWN
    }

    fun manualSteps(): String {
        val body = when {
        RomType.isXiaomi ->
            "MIUI 自启动（无读取 API，必须手工确认一次）：\n" +
                    "① 安全中心 → 授权管理 → 自启动管理 → 允许「SmsForwarder」自启动；\n" +
                    "② 设置 → 应用设置 → 应用管理 → SmsForwarder → 省电策略 → 选「无限制」；\n" +
                    "③ 最近任务里给 SmsForwarder 下拉加锁（防止一键清理杀掉）；\n" +
                    "④ 如仍被杀：设置 → 电池与性能 → 关闭「智能省电」对该应用的作用"
        RomType.isHuawei ->
            "EMUI / HarmonyOS 保活四步（缺一不可）：\n" +
                    "① 应用启动管理：设置 → 应用和服务 → 应用启动管理 → 找到「SmsForwarder」→ 关闭「自动管理」，" +
                    "在弹窗「手动管理」里把 自启动 / 关联启动 / 后台活动 三项全部打开 → 点「确定」；\n" +
                    "   · EMUI 9/10 在「手机管家 → 应用启动管理」；\n" +
                    "   · HarmonyOS 2/3 在「设置 → 应用 → 应用启动管理」，找不到时在设置里搜索「应用启动管理」；\n" +
                    "② 电池优化：设置 → 电池 → 电池优化 → 右上角切换「所有应用」→ SmsForwarder → 选「不允许优化」；\n" +
                    "③ 休眠保持网络：设置 → 电池 → 更多电池设置 → 打开「休眠时始终保持网络连接」；\n" +
                    "④ 多任务锁定：打开最近任务 → 下拉 SmsForwarder 卡片（或点右上角锁图标）上锁，防一键清理杀掉"
        RomType.isOppo ->
            "ColorOS / realme UI / OxygenOS 保活三步：\n" +
                    "① 手机管家 → 权限隐私 → 自启动管理 → 允许「SmsForwarder」；\n" +
                    "② 设置 → 电池 → 更多设置（应用耗电管理）→ SmsForwarder → 允许后台活动，关闭「智能限制」；\n" +
                    "③ 最近任务 → SmsForwarder 卡片右上角菜单 → 锁定"
        RomType.isVivo ->
            "OriginOS / FuntouchOS 保活三步：\n" +
                    "① i管家 → 应用管理 → 权限管理 → 自启动 → 允许「SmsForwarder」；\n" +
                    "② 设置 → 电池 → 后台高耗电 → 允许「SmsForwarder」；\n" +
                    "③ 最近任务 → 下拉卡片锁定"
        RomType.isSamsung ->
            "One UI 保活四步：\n" +
                    "① 设置 → 电池和设备维护 → 电池 → 后台使用限制 → 将 SmsForwarder 加入「永不睡眠的应用」；\n" +
                    "② 同一页进入「应用电源管理」→ SmsForwarder → 设为「不受限制」；\n" +
                    "③ 设置 → 应用 → SmsForwarder → 电池 → 允许后台活动；\n" +
                    "④ 最近任务 → 长按 SmsForwarder 图标 → 锁定"
        RomType.isMeizu ->
            "Flyme 保活三步：\n" +
                    "① 手机管家 → 权限管理 → 后台管理 → 允许「SmsForwarder」后台运行；\n" +
                    "② 设置 → 电量管理 → 智能后台 / 待机耗电管理 → 允许「SmsForwarder」；\n" +
                    "③ 最近任务 → 下拉卡片锁定"
        RomType.isAsus ->
            "华硕/ROG 保活三步：\n" +
                    "① 设置 → 电池 → 电池优化 → SmsForwarder → 不优化；\n" +
                    "② Mobile Manager（华硕手机管家）→ 电源管理 → 自启动 / 后台限制 → 允许「SmsForwarder」；\n" +
                    "③ 最近任务 → 锁定 SmsForwarder"
        RomType.isLenovo ->
            "联想/ZUI 保活三步：\n" +
                    "① 设置 → 电池 → 后台运行管理 / 应用省电策略 → SmsForwarder → 允许后台运行；\n" +
                    "② 安全中心 → 权限管理 → 自启动 → 允许「SmsForwarder」；\n" +
                    "③ 最近任务 → 锁定 SmsForwarder"
        RomType.isNubia ->
            "努比亚/红魔/ZTE 保活三步：\n" +
                    "① 设置 → 电池 → 后台耗电管理 / 待机省电 → SmsForwarder → 允许后台运行；\n" +
                    "② 手机管家 → 自启动管理 → 允许「SmsForwarder」；\n" +
                    "③ 最近任务 → 锁定 SmsForwarder"
        RomType.isTranssion ->
            "传音(Infinix/TECNO/itel) 保活三步：\n" +
                    "① Phone Master（手机管家）→ 权限管理 → 自启动 → 允许「SmsForwarder」；\n" +
                    "② 设置 → 电池 → 后台耗电管理 / 省电模式 → SmsForwarder → 无限制；\n" +
                    "③ 最近任务 → 锁定 SmsForwarder"
            else -> "当前 ROM 无厂商自启动入口，仅需保证电池优化白名单即可"
        }
        // ★ 2026-11-15：被控端可能装在任何机型上，步骤开头点名本机型号，
        //   避免用户照着别的机型的菜单路径去找（EMUI/ColorOS/OriginOS 菜单差异很大）。
        val dev = RomType.deviceModel()
        return if (dev.isEmpty()) body else "当前机型：$dev\n$body"
    }

    /**
     * 跳转自启动/后台管理页。
     * ★★★ 2026-11-07【"发现未授权也不导航"修复】：
     *   旧实现先 `resolveActivity`，targetSdk 33 的包可见性下若 `<queries>` 未声明厂商包，
     *   即使系统里真有"自启动管理"页也返回 null → COMPONENT_MISSING → 直接放弃跳转。
     *   现在：① 已在 Manifest `<queries>` 声明各厂商包；② 即便 resolve 不到，也逐个
     *   `startActivity` 尝试（显式组件，失败只捕获异常）；③ 全部失败才退回应用详情页。
     */
    fun openAutostartPage(ctx: Context): OpenResult {
        // ★★★ 2026-11-08 华为/荣耀（EMUI / HarmonyOS）：启动管理页受系统级权限保护
        //   （requires com.huawei.permission.external_app_settings.USE_COMPONENT，第三方 startActivity
        //   实测抛 SecurityException，StartupNormalAppListActivity / StartupAppControlActivity
        //   均无法打开，ProtectActivity 在 HarmonyOS 上已不存在）。
        //   这里直接打开【应用信息页】（内含「耗电管理 → 允许后台活动」入口），保证点击必有响应，
        //   不再连续尝试 3 个受限组件、也不再把用户丢回原页面。
        val mfr = (android.os.Build.MANUFACTURER ?: "").lowercase()
        if (mfr.contains("huawei") || mfr.contains("honor")) {
            // ★★★ 2026-11-30 真机取证（CET-AL00 / HarmonyOS 12，日志 OemGuide 18:56）：
            //   旧逻辑先 startActivity(StartupNormalAppListActivity)。该组件在鸿蒙上**不抛异常**，
            //   只是界面根本打不开（系统静默拒绝），代码却据此 `return OPENED` 并打出
            //   "已直达启动管理页（老版本 EMUI）" —— 于是永远走不到后面的手机管家分支，
            //   用户点击"去开启"后什么都看不到。这里不再尝试受限子页，直接打开手机管家主界面。
            if (PermissionRequests.openHuaweiSystemManager(ctx)) {
                Log.i(TAG, "华为/荣耀：已打开手机管家主界面（应用启动管理入口）")
                return OpenResult.OPENED
            }
            Log.w(TAG, "华为/荣耀：手机管家打不开，退回应用详情页")
            PermissionRequests.openAppDetails(ctx)
            return OpenResult.FAILED
        }
        val all = candidates().map { ComponentName(it.first, it.second) }
        val resolved = resolveComponent(ctx)
        val order = if (resolved != null) listOf(resolved) + all.filter { it != resolved } else all
        for (comp in order) {
            try {
                val intent = Intent().setComponent(comp)
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(intent)
                Log.i(TAG, "已打开 ${RomType.describe()} 自启动/后台管理页: ${comp.flattenToShortString()}")
                return OpenResult.OPENED
            } catch (t: Throwable) {
                Log.w(TAG, "拉起 ${comp.flattenToShortString()} 失败: ${t.message}")
            }
        }
        // 全部直达失败（EMUI 新版本会 SecurityException）→ 所有 ROM 统一退回应用详情页，
        // 调用方会同时弹出该 ROM 的精确手工步骤。
        Log.w(TAG, "未找到可直达的 ${RomType.describe()} 自启动页，退回应用详情页")
        PermissionRequests.openAppDetails(ctx)
        // 注意：这里返回 FAILED（不是 OPENED）——打开的只是详情页，调用方必须弹出精确步骤，
        // 不能误报“请在打开的页面里允许自启动”。
        return OpenResult.FAILED
    }
}

/**
 * 申请/引导层：所有需要 Activity 或系统设置页的动作集中在这里，
 * 让「启动路径」与「一键授权」两条入口复用同一实现。
 */
object PermissionRequests {

    private const val TAG = "PermRequest"

    /** 批量运行时权限的申请码（与 Fragment 里 onActivityResult/onRequestPermissionsResult 对齐） */
    const val REQ_BATCH_RUNTIME = 0x5A01
    const val REQ_BACKGROUND_LOCATION = 0x5A02

    /**
     * ★ 电池优化白名单：先弹系统"忽略电池优化？"确认框（ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
     * + package: data），MIUI/EMUI 上该 Intent 常被裁剪而抛 ActivityNotFoundException，
     * 因此必须逐级兜底：通用电池优化列表页 → 机型省电策略页 → 本应用详情页。
     * 已豁免时由调用方先判断并静默跳过，不在这里重复弹窗。
     */
    fun requestBatteryWhitelist(ctx: Context): OpenResult {
        if (PermissionProbe.isBatteryWhitelisted(ctx)) return OpenResult.NOT_NEEDED
        // 1) 首选：发起系统级"忽略电池优化"请求
        //    ★ 2026-08-29 实测措辞修正：原生 ROM 上是"忽略电池优化？"确认框；
        //      MIUI(V816) 会把该 Intent 重定向到 com.miui.powerkeeper 的后台应用配置页
        //      （HiddenAppsConfigActivity，即"省电策略"列表），需要用户再点一次"无限制"，
        //      并不会出现确认框。日志只描述"已发起跳转"，落到哪种界面由 ROM 决定，
        //      免得排查时误以为确认框被吞了。
        try {
            val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            intent.data = Uri.parse("package:" + ctx.packageName)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            Log.i(TAG, "★ 已发起「忽略电池优化」请求：原生 ROM 为系统确认框；" +
                    "MIUI 实测会重定向到 com.miui.powerkeeper 后台配置页（需再选手动限制→无限制），" +
                    "并非弹确认框")
            return OpenResult.OPENED
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS 不可用，走兜底: ${e.message}")
        } catch (t: Throwable) {
            Log.w(TAG, "请求电池优化白名单异常，走兜底: ${t.message}")
        }
        // 2) 通用电池优化列表页（用户在其中把本应用改为"不优化"）
        try {
            val intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            Log.i(TAG, "★ 已打开通用电池优化列表页")
            return OpenResult.OPENED
        } catch (t: Throwable) {
            Log.w(TAG, "通用电池优化列表页打不开: ${t.message}")
        }
        // 3) 机型省电策略/后台管理页
        val oem = OemGuide.openAutostartPage(ctx)
        if (oem == OpenResult.OPENED) {
            Log.i(TAG, "★ 已按机型(${RomType.describe()})打开后台/省电管理页")
            return OpenResult.OPENED
        }
        // 4) 本应用详情页兜底
        if (openAppDetails(ctx) == OpenResult.OPENED) return OpenResult.OPENED
        return OpenResult.FAILED
    }

    /**
     * ★★★ 2026-11-30 打开华为「手机管家」主界面。
     *   背景：HarmonyOS 上「自启动管理/应用启动管理」子页要求系统权限，第三方 App 直接
     *   startActivity 会抛 SecurityException；「省电模式」子页在不同版本也被裁剪。
     *   手机管家主界面是导出的 launcher 页，稳定可用——用户在主界面点「应用启动管理」或
     *   「省电」即可，因此两项设置统一先落到这里。
     *   先试显式 MainScreenActivity（EMUI / HarmonyOS 通用），失败再用系统 launcher intent。
     */
    fun openHuaweiSystemManager(ctx: Context): Boolean {
        val pkg = "com.huawei.systemmanager"
        val candidates = listOf(
            "com.huawei.systemmanager.mainscreen.MainScreenActivity",
            "com.huawei.systemmanager.MainActivity",
        )
        for (cls in candidates) {
            try {
                val intent = Intent().setComponent(ComponentName(pkg, cls))
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                if (ctx.packageManager.resolveActivity(intent, 0) != null) {
                    ctx.startActivity(intent)
                    Log.i(TAG, "★ 已打开华为手机管家: $pkg/$cls")
                    return true
                }
            } catch (t: Throwable) {
                Log.w(TAG, "打开华为手机管家 $pkg/$cls 失败: ${t.message}")
            }
        }
        return try {
            val launch = ctx.packageManager.getLaunchIntentForPackage(pkg)
            if (launch != null) {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(launch)
                Log.i(TAG, "★ 已通过 launcher intent 打开华为手机管家")
                true
            } else {
                Log.w(TAG, "华为手机管家无 launcher intent")
                false
            }
        } catch (t: Throwable) {
            Log.w(TAG, "launcher intent 打开华为手机管家失败: ${t.message}")
            false
        }
    }

    /**
     * ★ 2026-10-26 华为/荣耀「电池 → 更多电池设置」页。
     * 用户点名的"休眠时始终保持网络连接"就在该页，但 EMUI 没有公开 API 供三方应用读写，
     * 只能尽力把用户送到最接近的系统页（组件名逐级探测，全部失败退回应用详情页）。
     */
    fun openHuaweiBatterySettings(ctx: Context): OpenResult {
        if (RomType.isHuawei) {
            // ★★★ 2026-11-30 用户要求：省电项在华为系统下先打开「手机管家」。
            //   电源子页在 HarmonyOS 上同样可能"resolve 得到但打不开"（与自启动页一致），
            //   只有手机管家主界面稳定可用，用户在主界面点「省电」即可。
            if (openHuaweiSystemManager(ctx)) {
                Log.i(TAG, "★ 已打开华为手机管家主界面（省电入口）")
                return OpenResult.OPENED
            }
            val candidates = listOf(
                "com.huawei.systemmanager" to "com.huawei.systemmanager.power.ui.HwPowerManagerActivity",
                "com.huawei.systemmanager" to "com.huawei.systemmanager.power.ui.PowerMainActivity",
                "com.huawei.systemmanager" to "com.huawei.systemmanager.optimize.process.ProtectActivity",
            )
            for ((pkg, cls) in candidates) {
                try {
                    val intent = Intent().setComponent(ComponentName(pkg, cls))
                    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    if (ctx.packageManager.resolveActivity(intent, 0) != null) {
                        ctx.startActivity(intent)
                        Log.i(TAG, "★ 已打开 EMUI 电池/电源管理页: $pkg/$cls")
                        return OpenResult.OPENED
                    }
                } catch (t: Throwable) {
                    Log.w(TAG, "打开 EMUI 电池页 $pkg/$cls 失败: ${t.message}")
                }
            }
        }
        // 通用电池设置页兜底（原生 ROM 直接可用；EMUI 上通常也能落到电池设置）
        try {
            val intent = Intent(Settings.ACTION_BATTERY_SAVER_SETTINGS)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            Log.i(TAG, "★ 已打开通用电池设置页（休眠网络开关所在页的入口）")
            return OpenResult.OPENED
        } catch (t: Throwable) {
            Log.w(TAG, "通用电池设置页打不开: ${t.message}")
        }
        return openAppDetails(ctx)
    }

    /** 「安装未知应用」设置页（REQUEST_INSTALL_PACKAGES，Android 8+ 被控端自升级必需）。 */
    fun openUnknownAppSources(ctx: Context): OpenResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return OpenResult.NOT_NEEDED
        if (PermissionProbe.isInstallUnknownAppsGranted(ctx)) return OpenResult.NOT_NEEDED
        try {
            val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
            intent.data = Uri.parse("package:" + ctx.packageName)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            return OpenResult.OPENED
        } catch (t: Throwable) {
            Log.w(TAG, "打开安装未知应用设置失败: ${t.message}")
        }
        return openAppDetails(ctx)
    }

    /**
     * ★ 一次性批量申请"项目实际用到的"未授予运行时权限。
     *
     * ★★ 2026-08-29 红米K40(MIUI V816 / API33) 端到端实测结论：
     *  1) 一次 requestPermissions 传 7 项【是有效的】，系统侧只拉起一个
     *     com.lbe.security.miui/...GrantPermissionsActivity（整个流程 START 计数=1），
     *     由 ROM 自己串行翻页逐项确认（实测 7 项全部走到、全部授予）。
     *     即"一次覆盖多个权限"＝一个入口队列，而不是一个界面里放 7 个勾。
     *  2) 【不剔除】可疑的"永久拒绝"项：实测 `pm revoke` 之后
     *     shouldShowRequestPermissionRationale 同样返回 false，若据此把权限从批量里剔掉，
     *     MIUI 上会变成"一项都不申请"，用户只能去设置页手点。是否真为永久拒绝，
     *     改由申请结果回调（onRequestPermissionsResult）配合"已申请过"登记来判定，
     *     见 PermissionProbe.isRuntimePermanentlyDenied。
     *  3) 后台定位 ACCESS_BACKGROUND_LOCATION 不进批量（混在批量里会被系统直接拒绝），
     *     仍由 requestBackgroundLocation 单独发起。
     *
     * @return 实际发起申请的权限列表（空表示无需申请）
     */
    fun requestMissingRuntimeBatch(activity: Activity, requestCode: Int = REQ_BATCH_RUNTIME): List<String> {
        val missing = missingRuntimePermissions(activity)
        if (missing.isEmpty()) {
            Log.i(TAG, "★ 批量运行时权限：全部已授予，无需申请")
            return emptyList()
        }
        PermissionProbe.markRuntimeRequested(activity, missing)
        try {
            androidx.core.app.ActivityCompat.requestPermissions(
                activity, missing.toTypedArray(), requestCode
            )
            Log.i(TAG, "★ 批量申请 ${missing.size} 项运行时权限: $missing")
        } catch (t: Throwable) {
            Log.e(TAG, "批量申请运行时权限异常: ${t.message}")
        }
        return missing
    }

    /**
     * ★★ 2026-08-29 修复"批量申请没有结果收口"：必须用 Fragment.requestPermissions 发起，
     * 结果才会带 Fragment 的 pending 标记回到 Fragment.onRequestPermissionsResult。
     * 旧写法 ActivityCompat.requestPermissions(requireActivity(), …) 的 requestCode 不属于任何
     * Fragment，androidx FragmentActivity.onRequestPermissionsResult 里 findRequestPending 命中不了，
     * ServerFragment 中 REQ_BATCH_RUNTIME 分支（统计授予数 / 引导永久拒绝项）实测从未执行过。
     */
    fun requestMissingRuntimeBatch(fragment: androidx.fragment.app.Fragment, requestCode: Int = REQ_BATCH_RUNTIME): List<String> {
        val activity = fragment.activity ?: return emptyList()
        val missing = missingRuntimePermissions(activity)
        if (missing.isEmpty()) {
            Log.i(TAG, "★ 批量运行时权限：全部已授予，无需申请")
            return emptyList()
        }
        PermissionProbe.markRuntimeRequested(activity, missing)
        return try {
            fragment.requestPermissions(missing.toTypedArray(), requestCode)
            Log.i(TAG, "★ 批量申请 ${missing.size} 项运行时权限(Fragment 通道，有结果回调): $missing")
            missing
        } catch (t: Throwable) {
            Log.e(TAG, "批量申请运行时权限异常(Fragment 通道): ${t.message}")
            // 兜底退回 Activity 通道：至少把框弹出来，只是没有结果回调
            requestMissingRuntimeBatch(activity, requestCode)
        }
    }

    /** 批量清单：项目用到、manifest 已声明、当前未授予的运行时权限（后台定位除外）。 */
    fun missingRuntimePermissions(ctx: Context): List<String> {
        val missing = mutableListOf<String>()
        for (e in PermissionInventory.runtimeEntries) {
            if (PermissionProbe.checkRuntime(ctx, e.permission) != GrantState.GRANTED) {
                if (PermissionProbe.isDeclared(ctx, e.permission).not()) continue
                missing.add(e.permission)
            }
        }
        return missing
    }

    /** 需要用户去应用详情页处理的"永久拒绝"权限（requestPermissions 已无效）。 */
    fun permanentlyDeniedRuntimePermissions(activity: Activity): List<String> {
        val out = mutableListOf<String>()
        for (e in PermissionInventory.runtimeEntries) {
            if (PermissionProbe.checkRuntime(activity, e.permission) == GrantState.DENIED &&
                PermissionProbe.isRuntimePermanentlyDenied(activity, e.permission)
            ) {
                out.add(e.permission)
            }
        }
        return out
    }

    /** 单独申请后台定位（Android 10+ 必须在前台定位授予后单独发起）。 */
    fun requestBackgroundLocation(activity: Activity) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        if (PermissionProbe.checkRuntime(activity, PermissionInventory.BACKGROUND_LOCATION) == GrantState.GRANTED) return
        if (PermissionProbe.checkRuntime(activity, "android.permission.ACCESS_FINE_LOCATION") != GrantState.GRANTED) return
        try {
            androidx.core.app.ActivityCompat.requestPermissions(
                activity, arrayOf(PermissionInventory.BACKGROUND_LOCATION), REQ_BACKGROUND_LOCATION
            )
        } catch (t: Throwable) {
            Log.w(TAG, "申请后台定位异常: ${t.message}")
        }
    }

    /** ★★★ 2026-11-15【后台定位永远授不上】Fragment 通道重载。
     *
     *  真机实测（撤权后一键授权）：批量列表 11 项不含 background location；
     *  批量发出后调用 Activity 版 requestBackgroundLocation，但此时前台定位尚未授予
     *  ⇒ 首行直接 return，整份日志里没有任何后台定位申请记录（静默失败）。
     *  即使已授予，Activity 通道的 requestCode 也不属于任何 Fragment，
     *  Fragment.onRequestPermissionsResult 里的 REQ_BACKGROUND_LOCATION 分支永远收不到。
     *  因此必须在 REQ_BATCH_RUNTIME 结果回调里用本重载（Fragment 通道）单独发起。
     */
    fun requestBackgroundLocation(fragment: androidx.fragment.app.Fragment): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return false
        val ctx = try {
            fragment.requireContext()
        } catch (t: Throwable) {
            return false
        }
        if (PermissionProbe.checkRuntime(ctx, PermissionInventory.BACKGROUND_LOCATION) == GrantState.GRANTED) return false
        if (PermissionProbe.checkRuntime(ctx, "android.permission.ACCESS_FINE_LOCATION") != GrantState.GRANTED) return false
        return try {
            fragment.requestPermissions(
                arrayOf(PermissionInventory.BACKGROUND_LOCATION), REQ_BACKGROUND_LOCATION
            )
            Log.i(TAG, "★ 批量结果后单独申请后台定位（Fragment 通道）")
            true
        } catch (t: Throwable) {
            Log.w(TAG, "申请后台定位异常: ${t.message}")
            false
        }
    }

    /** 悬浮窗授权页（ACTION_MANAGE_OVERLAY_PERMISSION + package: data）。 */
    fun openOverlaySettings(ctx: Context): OpenResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return OpenResult.NOT_NEEDED
        if (PermissionProbe.isOverlayGranted(ctx)) return OpenResult.NOT_NEEDED
        try {
            val intent = Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
            intent.data = Uri.parse("package:" + ctx.packageName)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            return OpenResult.OPENED
        } catch (t: Throwable) {
            Log.w(TAG, "打开悬浮窗设置失败: ${t.message}")
        }
        return openAppDetails(ctx)
    }

    /** 「所有文件访问」设置页（Android 11+）。 */
    fun openAllFilesAccess(ctx: Context): OpenResult {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return OpenResult.NOT_NEEDED
        if (PermissionProbe.isAllFilesAccessGranted(ctx)) return OpenResult.NOT_NEEDED
        try {
            val intent = Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
            intent.data = Uri.parse("package:" + ctx.packageName)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            return OpenResult.OPENED
        } catch (t: Throwable) {
            Log.w(TAG, "打开应用级所有文件访问失败: ${t.message}")
        }
        try {
            val intent = Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            return OpenResult.OPENED
        } catch (t: Throwable) {
            Log.w(TAG, "打开通用所有文件访问页失败: ${t.message}")
        }
        return openAppDetails(ctx)
    }

    /** 无障碍设置页（只能引导用户手动勾选，系统不允许第三方程序化开启）。 */
    fun openAccessibilitySettings(ctx: Context): OpenResult {
        try {
            val intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            return OpenResult.OPENED
        } catch (t: Throwable) {
            Log.w(TAG, "打开无障碍设置失败: ${t.message}")
        }
        return openAppDetails(ctx)
    }

    /** 通知设置页（Android 8+ 支持直接带 EXTRA_APP_PACKAGE）。 */
    fun openNotificationSettings(ctx: Context): OpenResult {
        try {
            val intent = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
            } else {
                @Suppress("DEPRECATION")
                Intent("android.settings.APP_NOTIFICATION_SETTINGS")
                    .putExtra("app_package", ctx.packageName)
                    .putExtra("app_uid", ctx.applicationInfo.uid)
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            return OpenResult.OPENED
        } catch (t: Throwable) {
            Log.w(TAG, "打开通知设置失败: ${t.message}")
        }
        return openAppDetails(ctx)
    }

    /** 修改系统设置（WRITE_SETTINGS）授权页 —— 仅在 manifest 声明时才有意义。 */
    fun openWriteSettings(ctx: Context): OpenResult {
        if (!PermissionProbe.isDeclared(ctx, "android.permission.WRITE_SETTINGS")) return OpenResult.NOT_NEEDED
        if (PermissionProbe.isWriteSettingsGranted(ctx)) return OpenResult.NOT_NEEDED
        try {
            val intent = Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS)
            intent.data = Uri.parse("package:" + ctx.packageName)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            return OpenResult.OPENED
        } catch (t: Throwable) {
            Log.w(TAG, "打开修改系统设置页失败: ${t.message}")
        }
        return openAppDetails(ctx)
    }

    /** 本应用详情页（MIUI/EMUI 上从这里能进到省电策略/启动管理/权限管理）。 */
    fun openAppDetails(ctx: Context): OpenResult {
        try {
            val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
            intent.data = Uri.fromParts("package", ctx.packageName, null)
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(intent)
            return OpenResult.OPENED
        } catch (t: Throwable) {
            Log.w(TAG, "打开应用详情页失败: ${t.message}")
        }
        return OpenResult.FAILED
    }
}

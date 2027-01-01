package cn.ppps.forwarder.service

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.location.Criteria
import android.location.Location
import android.location.LocationManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import cn.ppps.forwarder.App
import cn.ppps.forwarder.R
import cn.ppps.forwarder.entity.LocationInfo
import cn.ppps.forwarder.relay.TrackDebugLog
import cn.ppps.forwarder.utils.ACTION_RESTART
import cn.ppps.forwarder.utils.ACTION_START
import cn.ppps.forwarder.utils.ACTION_STOP
import cn.ppps.forwarder.utils.HttpServerUtils
import cn.ppps.forwarder.utils.LocationUtils
import cn.ppps.forwarder.utils.Log
import cn.ppps.forwarder.utils.SettingUtils
import com.king.location.LocationErrorCode
import com.king.location.OnExceptionListener
import com.king.location.OnLocationListener
import com.xuexiang.xaop.util.PermissionUtils
import java.util.Date

@SuppressLint("SimpleDateFormat")
@Suppress("PrivatePropertyName", "DEPRECATION")
class LocationService : Service() {

    private val TAG: String = LocationService::class.java.simpleName

    /**
     * ★ 2026-08-28 省电：触发一次地理编码反查的最小位移（度）。
     *   0.0003° ≈ 30 米，远小于"街道级地址"会变化的尺度，所以复用上次地址不会带来任何可见差异；
     *   目的只是把静止时每次定位（默认 10 秒一次）都发一次同步网络反查的浪费去掉。
     */
    private val GEOCODE_MOVE_DEG = 0.0003

    /**
     * ★ 2026-11-24 省电：巡检 10 秒 → 30 秒，心跳 60 秒 → 5 分钟。
     *   巡检只负责"静止停 SDK / 精度匹配"，30 秒精度足够；心跳日志按"只记关键节点"要求放慢。
     */
    private val LOCATION_IDLE_STOP_MS = 60_000L

    /**
     * ★★★ 2026-12-15【冻结检测提前】锚点"纹丝不动"的判定窗口 2 分钟 → 45 秒。
     *   12-15 真机：出发后断档只有 3m46s~6m24s（16:55:04→16:58:50 等），都卡在旧阈值下面，
     *   自愈从没触发过；等冻结自己解除时坐标已跳 1.1~1.3km，地图上就是一条直线。
     */
    private val STUCK_ANCHOR_MS = 45_000L

    /**
     * ★★★ 2026-12-22【零速冻结误触发】12-22 真机 7 次 GPS_STUCK_RESTART 全部是 FROZEN_ZERO_SPEED，
     *   而且都是"车真的停着"（等红灯 54s、停车 111s、停车 152s/288s、到家停车 52s），
     *   speed=0、锚点位移 3~34m。零速帧本身分不清"卡死"和"停着"，所以给这一支单独用
     *   120 秒锚点窗口（红灯一般不超过 2 分钟），并额外要求最近 90 秒内真的跑过（>1m/s）。
     *   SPEED / STALE_FRAME 两支仍用 45 秒，真正的行驶中冻结照旧很快自愈。
     */
    /**
     * ★★★ 2026-12-27 零速冻结锚点窗口 120s → 180s。
     *   12-26 的 4 次 FROZEN_ZERO_SPEED 锚点分别是 125.9s / 122.8s / 123.0s / 122.9s，
     *   全部只比 120s 早一点点，且都发生在商场里走路（hAcc=3.79 的漂移解）——属于
     *   "位置本来就不动"的正常情况，重启 GPS 纯属空转。真正的冻结会持续 3~6 分钟，
     *   180s 仍能自愈。
     */
    private val STUCK_ZERO_ANCHOR_MS = 180_000L
    /** ★★★ 2026-12-23 SPEED 模式锚点窗口 45s → 90s：避免停车场小范围折返走路被误判冻结 */
    private val STUCK_SPEED_ANCHOR_MS = 90_000L
    /** 零速冻结分支要求"最近 90 秒内有 >1m/s 的速度证据"，否则视为真的停着 */
    private val STUCK_ZERO_SPEED_EVIDENCE_MS = 90_000L
    /** 最近一次 GPS 速度 >1m/s 的时刻（0 表示本次启动后还没有） */
    private var lastGpsSpeedAbove1At = 0L

    /**
     * ★ 2026-12-15 判定卡死后强制 GPS 的保持时长（90 秒）：
     *   原来一次保持 3 分钟，长时间常开 GPS 太耗电；60~120 秒足以覆盖重新捕获 + 头几个 fix。
     */
    /** ★★★ 2026-12-22 刚确认运动后的保护窗：这期间 VERIFY_TIMEOUT 不判 INDOOR */
    private val DEPARTURE_GRACE_MS = 120_000L
    private val STUCK_FORCE_GPS_MS = 90_000L
    private val IDLE_WATCH_INTERVAL_MS = 30_000L
    private val HEARTBEAT_INTERVAL_MS = 300_000L
    private val MOTION_WAKE_COOLDOWN_MS = 10_000L
    private val ACCURACY_SWITCH_COOLDOWN_MS = 10_000L
    /** ★★★ 2026-11-27【BUG1】已启动会话里"升级到 GPS"的最短间隔（配合 30s 连续运动探测窗口）。 */
    private val MOTION_ACCURACY_UPGRADE_COOLDOWN_MS = 20_000L
    /** ★ 2026-11-20 运动态 GPS 回调间隔：5 秒（原 30 秒太稀，移动中轨迹会拉直线） */
    // ★ 2026-12-07 高速段取样加密：3 秒请求（原 5 秒），配合轨迹按速度动态间隔（最密 3 秒）
    private val MOTION_MIN_TIME_MS = 3_000L
    /**
     * ★ 2026-11-22 方案C：运动持续该时长仍没有 ≥25 米真实位移 ⇒ 判为「原地活动」，
     *   从高精度 GPS 退回低精度（不停 SDK，仍能感知真实移动后自动升回 GPS）。
     * ★ 2026-12-03【零产点 GPS】原为 120 秒：每次无位移重试都要空转 2 分钟 GPS（12-03 实测
     *   90 个 GPS 会话里 65 个零产点、共 96 分钟）。
     * ★ 2026-12-11【车程盲区】75 秒对「停车等红灯 / 上车后起步前」太短：12-11 08:35:18、
     *   19:33:56 都是在车刚起步（只走了 19m）时触发降精度，之后要等 ACC 再次唤醒（2m45s）
     *   才升回 GPS，直接丢了 615m / 514m 轨迹。放宽到 120 秒后，正常起步 25 米即可刷新锚点，
     *   代价只是每次「原地活动」多空转 45 秒。
     */
    private val MOVING_NO_DISPLACE_DOWNGRADE_MS = 120_000L

    /**
     * ★ 2026-11-22：降精度后必须周期性回到 GPS 试探，否则华为 network 只给恒定兜底点
     *   （hAcc=500 被精度过滤拒绝）⇒ noteLocationMoved 永不触发 ⇒ 高精度永久锁死。
     * ★ 2026-12-02【指数退避】原来的固定 3 分钟会让"长时间原地活动"每小时开 20 次 GPS
     *   （12-02 真机：83/107 个 GPS 会话零产点、空转 153 分钟）。
     *   改为 3 → 6 → 12 → 30 分钟逐级退避，一旦真实走出 25 米立即复位到 3 分钟。
     */
    private val HIGH_ACCURACY_RETRY_MS = 180_000L
    private val HIGH_ACCURACY_RETRY_MAX_MS = 1_800_000L
    /** 当前退避间隔（真实位移后复位为 HIGH_ACCURACY_RETRY_MS） */
    private var highAccuracyRetryMs = 180_000L

    /**
     * ★★★ 2026-12-16【起步低速保护】
     *   12-16 08:30:54 车刚起步（每 3 秒 2~4 米、约 3km/h，出小区/堵车），单帧位移永远够不到
     *   25 米判重阈值，被"运动但无位移"判成原地活动 → 精度 1 降到 2 并重启客户端，
     *   GPS 重捕获花了 134 秒 ⇒ 287 米直线。降精度前追加两道闸门，任一不满足就保持高精度。
     */
    /** 累计位移的统计窗口：最近 5 分钟 */
    private val SLOW_MOVE_WINDOW_MS = 300_000L
    /** 窗口内累计位移达到该值 ⇒ 认为在真实移动（不是原地活动） */
    private val SLOW_MOVE_SUM_M = 40f
    /** 连续这么多帧"GPS 有效且 speed≈0"才允许按无位移降精度 */
    private val STILL_GPS_FRAMES_TO_DOWNGRADE = 3
    /**
     * ★★★ 2026-12-17【退避上限分级】12-17 真机：把上限统一压到 3 分钟导致室内静止时段
     *   每 3 分钟拉起一次 GPS 验证（9/10/12/14/15/18 点共 185 次 LOCATION_START、轨迹点为 0）。
     *   改为：运动/未知态（UNKNOWN）保持 3 分钟，稳定 INDOOR 放宽回 30 分钟（沿用原 10/30 退避）。
     */
    private val VERIFY_MAX_BACKOFF_MOTION_MS = 180_000L
    private val VERIFY_MAX_BACKOFF_INDOOR_MS = 1_800_000L

    /**
     * ★★★ 2026-12-18【锚点净位移】原实现把逐帧位移累加：室内 GPS 每帧漂 1~3m，5 分钟能累到
     *   60~100m，导致 recentNetMoveM≥40m 闸门在家也被满足（12-18 家里仍触发 10 次重启）。
     *   改为存位置样本、算"离窗口起点的最大位移"（净位移），并且只采信 GPS 帧中
     *   speed>1m/s 或 hAcc<15 的高可信帧。附近漂移最大 25~30m，过不了 40m。
     */
    private class MoveSample(val t: Long, val lat: Double, val lng: Double)
    private val slowMoveSamples = java.util.ArrayDeque<MoveSample>()
    private var slowMoveLastLat = Double.NaN
    private var slowMoveLastLng = Double.NaN
    private var slowMoveLastAt = 0L
    /** 连续"有效 GPS + 速度≈0 + 无位移"帧数，用于判断是否真的原地活动 */
    private var stillGpsFrames = 0
    /** ★ 2026-12-18【红灯保护】最近一次 GPS 速度 >5m/s 的时刻，用于 idle-stop 后多保留 90 秒 GPS */
    private var lastFastSpeedAt = 0L
    private var idleGraceUsedAt = 0L
    private val IDLE_FAST_SPEED_MPS = 5.0f
    private val IDLE_FAST_LOOKBACK_MS = 90_000L
    private val IDLE_GRACE_MS = 90_000L

    /**
     * ★★★ 2026-12-28【Geocoder 主线程 ANR】12-28 真机：高速上每 3 秒一帧、每帧位移 100m+，
     *   旧逻辑在 onLocationChanged（主线程）同步调 Geocoder.getFromLocation()，
     *   网络抖动时被阻塞 20s+ 触发 ANR（17:16/17:24/17:34/17:52 共 4 次，4 份堆栈全在 Geocoder），
     *   进程被杀后 GPS 重捕获丢轨迹约 21.7km。
     *   改为后台单线程反查：主线程只用上一次结果（lastResolvedAddress）兜底、绝不阻塞；
     *   同一时间最多 1 个请求在途，并按时间（≥30s）或距离（≥500m）节流。
     */
    private val geocodeExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "loc-geocode").apply { isDaemon = true }
    }
    @Volatile private var geocodeInFlight = false
    @Volatile private var lastResolvedAddress = ""
    private var geocodeLastLat = Double.NaN
    private var geocodeLastLng = Double.NaN
    private var geocodeLastReqAt = 0L
    private val GEOCODE_MIN_INTERVAL_MS = 30_000L
    private val GEOCODE_FORCE_DEG = 0.0045

    /**
     * ★★★ 2026-12-28【无回调看门狗】12-28 真机 17:08:21→17:15:16（14.5km / 126km/h）：
     *   进程存活、clientStarted=1、moving=1、传感器事件照常，但 7 分钟没有任何定位回调
     *   （高速隧道群/遮挡或华为定位服务短暂停更）。detectStuckFix 只在"有回调"时生效，
     *   完全没有回调时无人处理。这里记录最后一次回调时间：客户端已启动 + 运动中 +
     *   超过 120 秒没有任何回调 ⇒ 记 GPS_NO_FIX_RESTART 并强制重启客户端（两次至少间隔 180 秒，
     *   与 STUCK 重启共用每小时 3 次上限）。
     */
    private var lastLocationCallbackAt = 0L
    private val NO_FIX_RESTART_MS = 120_000L
    private val NO_FIX_MIN_GAP_MS = 180_000L
    private var lastNoFixRestartAt = 0L

    private val mainHandler = Handler(Looper.getMainLooper())
    /** ★ 2027-01-01 停止清理幂等标记（stopService / onDestroy / onStartCommand 可能重复触发） */
    private var cleanedUp = false
    private var idleWatchPosted = false
    private var heartbeatTicks = 0
    private var lastMotionWakeStartAt = 0L
    /** ★ 2026-11-27【BUG1】最近一次定位精度切换时刻，用于抑制运动事件引起的 2 秒级抖动升级。 */
    private var lastAccuracyChangeAt = 0L
    private var lastAccuracySwitchAt = 0L
    /** 当前已下发给 LocationClient 的精度；-1 表示尚未启动/未知 */
    /** 当前客户端精度；读写都走 companion 的 currentAccuracy，供状态查询实时读取 */
    private var clientAccuracy: Int
        get() = currentAccuracy
        set(value) { currentAccuracy = value }
    /** ★ 2026-11-22 方案C：原地活动降精度的起始时间；0 表示当前未处于降精度状态 */
    private var downgradeStartedAt = 0L

    // ★★★ 2026-11-30【冻结定位检测】真机 11-29 18:36~19:05 连续 30 分钟回调同一坐标、
    //   hAcc=25、motionSensor 一直报 moving —— 位置被"冻住"，整段车程只剩一条直线。
    //   这里跟踪回调坐标：运动中长时间（≥2 分钟）纹丝不动 ⇒ 判定定位卡死，强制重启一次客户端。
    //   ★ 2026-12-01 真机 08:18~08:28 再次复现：10 分钟里坐标只在 ~15m 内抖动（GPS 噪声），
    //   "相邻两次是否移动 5m"的旧判定每次都被抖动重置，永远触发不了。改为"锚点位移"判定：
    //   只要相对锚点 <40m 持续 2 分钟且确实在动 ⇒ 判定卡死。
    private var lastFixLat = 0.0
    private var lastFixLng = 0.0
    private var lastFixAt = 0L
    private var fixStuckSince = 0L
    private var lastStuckRestartAt = 0L
    /**
     * ★★ 2026-12-17【重启每小时上限 3 次】12-17 全天 STUCK 重启 60 次，其中室内误触发占多数。
     *   即使条件已收紧，再加一道硬上限：滚动 1 小时窗口内最多重启 3 次，超限直接放弃本轮。
     */
    private var stuckRestartHourStart = 0L
    private var stuckRestartCountHour = 0
    private val STUCK_RESTART_MAX_PER_HOUR = 3
    private val STUCK_RESTART_HOUR_WINDOW_MS = 3_600_000L
    /** 卡死判定锚点（相对它判断是否原地打转） */
    private var anchorLat = 0.0
    private var anchorLng = 0.0
    private var anchorAt = 0L
    /** 卡死重启后强制 GPS 保持到该时刻（期间 highAccuracyActive 强制为 true） */
    private var forceGpsUntil = 0L

    // ★ 2026-12-08【阶段2】原「连续零产点抑制 / GPS_FRUITLESS_SUPPRESS」逻辑已由三态状态机取代，
    //   这里只保留判定"本轮 GPS 会话是否产出 ≥25m 位移"所需的会话锚点（供 MEDIUM 证据使用）。
    private var gpsSessionHadFix = false
    /** ★ 2026-12-13【规则2】本会话第一个 GPS fix：只用于建锚点，不作 OUTDOOR 证据 */
    private var gpsSessionFirstFix = false
    private var gpsSessionMoved = false
    private var gpsSessionAnchorLat = 0.0
    private var gpsSessionAnchorLng = 0.0
    /** 低精度位移触发阈值（米）：任一 provider 相对锚点移动该距离即开始验证 */
    private val LOW_DISPLACE_TRIGGER_DIST_M = 50f
    /** ★ 2026-12-07 小位移锚点（≥12 米即刷新无位移计时，防止起步被误降精度） */
    private var minorAnchorLat = 0.0
    private var minorAnchorLng = 0.0
    private var minorAnchorAt = 0L
    /** ★ 2026-12-07 低精度期间的位移锚点（≥50 米立即升 GPS） */
    private var lowMoveAnchorLat = 0.0
    private var lowMoveAnchorLng = 0.0
    private var lowMoveAnchorAt = 0L
    // ★★★ 2026-12-08【方案3】低精度下"运动传感器在动 + 网络坐标冻结"探测：
    //   12-08 13:00~13:06 连续移动时网络点一直停在同坐标，位移升级无法触发，
    //   只能等 6 分钟后的 ACC 唤醒。这里按"坐标 2 分钟不变 + 确实在动"主动开一次 GPS。
    // ★ 2026-12-09【M3】限频 5 → 10 分钟：12-09 室内传感器误报时该探针 45 分钟触发 6 次，
    //   每次都空转 40 秒 GPS，且失败计入常规退避 ⇒ 退避被推到 30 分钟。改为强证据独立预算后，
    //   限频同步放宽到 10 分钟，避免室内反复空转。
    private var staleAnchorLat = 0.0
    private var staleAnchorLng = 0.0
    private var staleAnchorAt = 0L
    private var lastStaleProbeAt = 0L
    private val STALE_NETWORK_MS = 120_000L
    private val STALE_PROBE_RATE_MS = 600_000L
    /** ★ 2026-12-08【方案2】位移升级只采信 hAcc < 50 的定位帧，剔除 550/601 米兜底点的假位移 */
    private val LOW_DISPLACE_MIN_HACC = 50f

    // ★★★ 2026-12-09【M2】网络位移证据：华为车内网络点 hAcc 常为 200~550 米，
    //   被上面的 hAcc<50 门槛全部忽略（12-09 17:20~17:44 共 12 个网络点被丢弃，
    //   其中 17:37:41→17:39:39 实际位移约 565 米/118 秒）。
    // ★ 2026-12-11【M2 放宽】低精度期间网络点非常稀疏：12-11 19:33:56→19:35:47 只有
    //   2 个点、相距 102 米；08:35:18→08:37:32 只有 2 个点、相距约 450 米。原「3 点 + 400 米」
    //   全天 0 次触发，车程起步盲区没人兜底。改为「2 点 + 100 米」即可：
    //   OUTDOOR 时直接把 GPS 拉回来，非 OUTDOOR 时触发一次验证窗口，均不产生轨迹点。
    private val netDispLats = DoubleArray(3)
    private val netDispLngs = DoubleArray(3)
    private val netDispAts = LongArray(3)
    private var netDispCount = 0
    private var lastNetDispProbeAt = 0L
    private val NET_DISPLACE_MAX_HACC = 600f
    private val NET_DISPLACE_MAX_GAP_MS = 180_000L
    private val NET_DISPLACE_MAX_TOTAL_MS = 300_000L
    private val NET_DISPLACE_MIN_DIST_M = 100f
    private val NET_DISPLACE_MAX_LEG_M = 2_000f
    private val NET_DISPLACE_RATE_MS = 300_000L

    // ★★★ 2026-12-08【阶段2·三态状态机】用显式 OUTDOOR/INDOOR/UNKNOWN 收敛原来零散的
    //   零产点抑制、退避、位移升级逻辑：
    //   UNKNOWN：40 秒验证窗口（开 GPS），窗口内拿到 STRONG/MEDIUM 证据即转 OUTDOOR；
    //   OUTDOOR：GPS 常开（运动时），传感器判运动/静止；最后一次证据后 10 分钟内仍算室外；
    //   INDOOR ：关 GPS，只留传感器，按 1→3→10→30 分钟退避做下一次验证。
    private enum class LocationState { UNKNOWN, OUTDOOR, INDOOR }

    private var locationState = LocationState.UNKNOWN
        set(value) {
            field = value
            // ★ 2026-12-18 供 LocationTrackStore 判断室内闸门（INDOOR 时禁止 preciseMoving 绕过）
            indoorNow = value == LocationState.INDOOR
        }
    private var outdoorConfirmedAt = 0L
    private var verifyStartedAt = 0L
    /** ★ 2026-12-09【M3】当前验证窗口的触发来源，用于区分"常规失败"与"强证据失败"的预算 */
    private var verifyTrigger = ""
    private var verifyFailStreak = 0
    private var nextVerifyAt = 0L
    private val OUTDOOR_TTL_MS = 10 * 60_000L
    private val VERIFY_WINDOW_MS = 40_000L
    private val VERIFY_BACKOFF_MS = longArrayOf(60_000L, 180_000L, 600_000L, 1_800_000L)
    /** ★ 2026-12-09【M3】强证据失败后的最小冷却，避免连续 ACC 唤醒造成背靠背空转 */
    private val VERIFY_MIN_COOLDOWN_MS = 60_000L
    private var strongCooldownUntil = 0L

    // ★★★ 2026-12-09【M1】运动态周期性验证：GPS 关闭（非 OUTDOOR）但传感器持续判运动时，
    //   用独立于常规退避的短验证窗口探测是否已出门。12-09 17:20~17:44 的 112 次 ACC 唤醒
    //   全部被 30 分钟退避拦截，导致去食堂、回家两段车程零记录；该调度器专门解决此场景。
    // ★ 2026-12-10【M1 调参】12-10 17:19~17:29 步行去食堂仍整段漏记：当时 gapIndex 已到 3（15 分钟），
    //   而常规退避又锁到 17:37，形成 21 分钟 GPS 死区。运动持续时 15 分钟间隔太长，
    //   改为 2→3→3→3 分钟（上限 3 分钟），并把每小时上限保持 8 次以约束功耗。
    //   窗口 30 秒（实测室外 TTFF 0.8~15 秒），成功确认 OUTDOOR 或静止 ≥3 分钟即复位。
    private val MOTION_VERIFY_GAPS_MS = longArrayOf(120_000L, 180_000L, 180_000L, 180_000L)
    private val MOTION_VERIFY_WINDOW_MS = 30_000L
    private val MOTION_VERIFY_MIN_ANY_GAP_MS = 90_000L
    private val MOTION_VERIFY_MAX_PER_HOUR = 8
    /** ★ 2026-12-10【第2条】静止 ≥3 分钟后重新运动视为新的出发，间隔复位、可立即验证 */
    private val MOTION_VERIFY_IDLE_RESET_MS = 3 * 60_000L
    private var motionVerifyGapIndex = 0
    private var lastMotionVerifyAt = 0L
    private var lastMotionWakeSeenAt = 0L
    private var motionVerifyCountHour = 0
    private var motionVerifyHourStart = 0L
    /** 任意来源最近一次验证的发起时刻（保证两次验证至少间隔 90 秒） */
    private var lastAnyVerifyStartedAt = 0L
    /** 当前验证窗口的截止时刻（普通 40 秒 / 运动验证 30 秒） */
    private var verifyDeadlineAt = 0L
    /**
     * ★ 2026-12-10【第4条】验证窗口内首个 fix 的锚点：仅凭 hAcc≤50 不再确认 OUTDOOR，
     *   还要有真实位移（窗口内 ≥25 米）或真实速度，否则室内靠窗的好精度 fix 也会被当成室外。
     */
    private var verifyAnchorLat = 0.0
    private var verifyAnchorLng = 0.0
    private var verifyAnchorAt = 0L
    private var verifyAnchorAcc = 0f
    private var verifyAnchorSet = false
    /** 验证窗口内"离锚点 ≥8 米"的帧数：只有 1 帧说明是单次跳变，不是持续移动 */
    private var verifyStepCount = 0

    /**
     * ★ 2026-12-11【修复B】真实位移判定：室内多径的典型形态是"同一坐标停很久 → 单帧跳 30~50 米"
     *   或"南北来回折返"；真实步行/行车是连续多帧单调远离一个锚点。
     *   这里维护一个固定锚点，只有距离连续两次各增加 ≥5 米（mvRiseStreak≥2）且累计 ≥25 米，
     *   才算 sustainedMove。12-11 18:16:15 的 43.6 米跳变、15:56:29 的 27.7 米/3 秒跳变都会因此被拒。
     */
    private var mvAnchorLat = 0.0
    private var mvAnchorLng = 0.0
    private var mvAnchorAt = 0L
    private var mvLastDist = 0f
    private var mvRiseStreak = 0
    private var mvSustained = false

    private val idleWatchRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) {
                idleWatchPosted = false
                return
            }
            try {
                tickStateMachine()
                ensureAccuracyMatchesMotion("IDLE_WATCH")
                checkIdleStop()
                // ★ 2026-12-28 无回调看门狗：运动中但长时间没有定位回调 ⇒ 重启客户端
                checkNoFixWatchdog()
                heartbeatTicks++
                if (heartbeatTicks * IDLE_WATCH_INTERVAL_MS >= HEARTBEAT_INTERVAL_MS) {
                    heartbeatTicks = 0
                    writeHeartbeat()
                }
            } finally {
                if (isRunning) {
                    mainHandler.postDelayed(this, IDLE_WATCH_INTERVAL_MS)
                } else {
                    idleWatchPosted = false
                }
            }
        }
    }

    private val locationStatusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == LocationManager.PROVIDERS_CHANGED_ACTION) {
                handleLocationStatusChanged()
            }
        }
    }

    /** ★ 2026-12-13【连 Wi-Fi 关 GPS】监听 Wi-Fi 连接/断开：连上立即关 GPS，断开立即恢复。 */
    private val wifiStateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == WifiManager.NETWORK_STATE_CHANGED_ACTION) {
                mainHandler.post { onWifiStateChanged() }
            }
        }
    }
    private var wifiReceiverRegistered = false

    companion object {
        var isRunning = false

        /**
         * ★ 2026-12-07 当前定位精度目标（1=精确定位/GPS，2=低精度，-1=未启动）。
         *   供被控端状态查询（轨迹接口）回传给控制端显示。
         */
        @Volatile var currentAccuracy = -1

        /** ★ 2026-12-18 当前是否处于 INDOOR 状态（LocationTrackStore 的 preciseMoving 室内闸门） */
        @Volatile var indoorNow = false
            private set

        fun isHighAccuracyNow(): Boolean =
            currentAccuracy == android.location.Criteria.ACCURACY_FINE

        /** ★ 2026-11-28【BUG B】Doze 后备巡检：闹钟到点唤醒服务做一次"静止即停"检查。 */
        private const val ACTION_IDLE_CHECK = "cn.ppps.forwarder.action.LOCATION_IDLE_CHECK"
        private const val IDLE_ALARM_REQUEST_CODE = 0x1D1E

        /**
         * ★★★ 2026-12-27【进程被杀自恢复·看门狗】
         *   12-27 真机：12:36 起应用进程被系统清理，直到 16:43 手动启动才恢复，
         *   期间 15:00–15:35 的 30km 车程完全没有记录（日志整段空白 4 小时）。
         *   单靠 Handler/前台服务都挡不住厂商清理，这里加一个 15 分钟一次的
         *   setAndAllowWhileIdle 闹钟（Doze 下仍会唤醒），指向 BootCompletedReceiver；
         *   进程被杀后由闹钟重新创建进程 → App.onCreate 自动拉起中继与定位服务。
         *   PendingIntent 用 broadcast，不依赖进程存活。
         */
        const val ACTION_WATCHDOG_CHECK = "cn.ppps.forwarder.action.WATCHDOG_CHECK"
        private const val WATCHDOG_ALARM_REQUEST_CODE = 0x1D2D
        private const val WATCHDOG_INTERVAL_MS = 15 * 60 * 1000L

        private fun watchdogPendingIntent(ctx: Context): PendingIntent? = try {
            PendingIntent.getBroadcast(
                ctx, WATCHDOG_ALARM_REQUEST_CODE,
                Intent(ctx, cn.ppps.forwarder.receiver.BootCompletedReceiver::class.java)
                    .setAction(ACTION_WATCHDOG_CHECK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
        } catch (e: Exception) {
            Log.w("LocationService", "watchdogPendingIntent: ${e.message}")
            null
        }

        /** 排下一次看门狗；只负责"叫醒进程"，具体拉起逻辑在 BootCompletedReceiver / App.onCreate。 */
        fun scheduleWatchdog(ctx: Context) {
            try {
                val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                val pi = watchdogPendingIntent(ctx) ?: return
                am.setAndAllowWhileIdle(
                    AlarmManager.RTC_WAKEUP,
                    System.currentTimeMillis() + WATCHDOG_INTERVAL_MS,
                    pi
                )
            } catch (e: Exception) {
                Log.w("LocationService", "scheduleWatchdog: ${e.message}")
            }
        }

        /** ★ 2027-01-01 只取消 15 分钟 AlarmManager 看门狗闹钟（保留 JobScheduler 保活中继）。 */
        fun cancelAlarmWatchdog(ctx: Context) {
            try {
                val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
                val pi = watchdogPendingIntent(ctx) ?: return
                am.cancel(pi)
            } catch (e: Exception) {
                Log.w("LocationService", "cancelAlarmWatchdog: ${e.message}")
            }
        }

        fun cancelWatchdog(ctx: Context) {
            cancelAlarmWatchdog(ctx)
            try { cn.ppps.forwarder.receiver.WatchdogJobService.cancel(ctx) } catch (_: Throwable) {}
        }

        /**
         * ★ 2027-01-01【定位总开关·关闭】取消 15 分钟定位看门狗闹钟并销毁定位服务。
         *   服务销毁时 onDestroy → cleanupOnStop 会停止定位 SDK、注销加速度/步态传感器、
         *   停 ActivityClassifier 定时器、撤掉静止巡检闹钟并清除定位缓存。
         *   JobScheduler 保活任务保留（系统调度，仅拉起中继，不会拉起定位）。
         */
        fun stopBySwitch(ctx: Context) {
            cancelAlarmWatchdog(ctx)
            try {
                ctx.stopService(Intent(ctx, LocationService::class.java))
            } catch (t: Throwable) {
                Log.w("LocationService", "stopBySwitch: ${t.message}")
            }
        }

        /**
         * ★★★ 2026-12-31【无通知保活加固】
         *   12-30 23:07 一次"清理后台"把 RelayServerService 的前台服务停掉后，同进程的 LocationService
         *   失去任何前台保护被系统收走；系统还把看门狗闹钟一并清掉 → 12-31 00:00–17:47 全程无轨迹。
         *   约束：用户要求不出现任何通知。做法：
         *   1) LocationService 自己也调用 startForeground，但通知走 IMPORTANCE_MIN 的静音通道，
         *      且本应用在系统里通知已被关闭（AppSettings importance=NONE）→ 通知不会显示；
         *   2) 从后台（闹钟/广播）拉起定位服务统一走 startForegroundService，立刻 startForeground，
         *      不被 Android 12 的后台启动限制拦下；
         *   3) 恢复入口从「仅看门狗」扩大到 开机/覆盖安装/USER_PRESENT 解锁/看门狗 + 15 分钟 JobScheduler。
         */
        private const val LOC_NOTIFY_ID = 0x1D3E
        internal const val LOC_CHANNEL_ID = "cn.ppps.forwarder.location"
        private const val LOC_CHANNEL_NAME = "定位服务"

        /**
         * 12-31 加固：统一入口，从后台（闹钟/广播/JobService）拉起定位服务。
         * 用 startForegroundService，服务进程 onCreate/onStartCommand 内会立刻 ensureForeground()，
         * 满足 5 秒内 startForeground 的要求；失败回退 startService 并写日志。
         */
        fun startServiceFromBackground(ctx: Context, from: String): Boolean {
            // ★ 2027-01-01 双保险：内部运行标记与「定位」总开关任一关闭都不启动
            if (!SettingUtils.enableLocation || !HttpServerUtils.enableApiLocation) return false
            val intent = Intent(ctx, LocationService::class.java).setAction(ACTION_START)
            return try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(intent)
                } else {
                    ctx.startService(intent)
                }
                TrackDebugLog.event("LOC_SERVICE_KICK", "from" to from, "ok" to true)
                true
            } catch (t: Throwable) {
                Log.w("LocationService", "startServiceFromBackground($from) 失败: ${t.message}")
                TrackDebugLog.event("LOC_SERVICE_KICK", "from" to from, "ok" to false, "error" to t.message)
                try {
                    ctx.startService(intent)
                    true
                } catch (t2: Throwable) {
                    Log.w("LocationService", "startServiceFromBackground($from) 回退失败: ${t2.message}")
                    false
                }
            }
        }
    }

    override fun onBind(p0: Intent?): IBinder? {
        return null
    }

    override fun onCreate() {
        Log.i(TAG, "onCreate: ")
        super.onCreate()

        if (!SettingUtils.enableLocation) return

        // ★★★ 2026-12-31【加固】用 startForegroundService 拉起时必须在 5 秒内 startForeground
        ensureForeground()

        //注册广播接收器
        registerReceiver(locationStatusReceiver, IntentFilter(LocationManager.PROVIDERS_CHANGED_ACTION))
        startService()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent == null) return START_NOT_STICKY
        Log.i(TAG, "onStartCommand: ${intent.action}")
        // ★ 2027-01-01【定位总开关】关闭时不进行任何定位：不置前台、不做任何启动动作，直接结束服务
        if (!SettingUtils.enableLocation) {
            try { stopForeground(true) } catch (_: Throwable) {}
            cleanupOnStop()
            stopSelf()
            return START_NOT_STICKY
        }
        ensureForeground()

        when {
            intent.action == ACTION_START && !isRunning -> startService()
            intent.action == ACTION_STOP -> stopService()
            intent.action == ACTION_RESTART -> restartLocation()
            // ★ 2026-11-28【BUG B】AlarmManager 后备巡检（Doze 下 Handler 会被冻结）
            intent.action == ACTION_IDLE_CHECK -> mainHandler.post { onIdleAlarm() }
        }
        return START_STICKY
    }

    /**
     * ★★★ 2026-12-31【无通知前台服务】把定位服务提升为 FGS，防止同进程的 Relay 前台服务被停后
     *   定位服务跟着被系统收走。通知走 IMPORTANCE_MIN 静音通道且本应用通知在系统里是关闭状态，
     *   不会显示任何通知/横幅/响铃。见 companion 注释。
     */
    private fun ensureForeground() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val nm = getSystemService(NotificationManager::class.java)
                if (nm != null && nm.getNotificationChannel(LOC_CHANNEL_ID) == null) {
                    val ch = NotificationChannel(
                        LOC_CHANNEL_ID, LOC_CHANNEL_NAME, NotificationManager.IMPORTANCE_MIN
                    )
                    ch.setShowBadge(false)
                    ch.lockscreenVisibility = Notification.VISIBILITY_SECRET
                    ch.setSound(null, null)
                    ch.enableVibration(false)
                    nm.createNotificationChannel(ch)
                }
            }
            val flags = if (Build.VERSION.SDK_INT >= 30) {
                PendingIntent.FLAG_IMMUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getActivity(
                this, 0,
                Intent(this, cn.ppps.forwarder.activity.MainActivity::class.java),
                flags
            )
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, LOC_CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }
            val notification = builder
                .setContentTitle(getString(R.string.app_name))
                .setContentText("定位服务运行中")
                .setSmallIcon(R.drawable.ic_forwarder)
                .setContentIntent(pi)
                .setOngoing(true)
                .build()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(LOC_NOTIFY_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            } else {
                startForeground(LOC_NOTIFY_ID, notification)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "ensureForeground 失败: ${t.message}")
        }
    }

    override fun onDestroy() {
        Log.i(TAG, "onDestroy: ")
        super.onDestroy()

        // ★ 2027-01-01 无论定位总开关开/关，服务销毁都必须彻底清理（停定位 SDK、注销传感器/定时器/广播）
        try {
            cleanupOnStop()
        } catch (t: Throwable) {
            Log.w(TAG, "onDestroy cleanup: ${t.message}")
        }
        //在 Service 销毁时记得注销广播接收器（可能因 onCreate 提前 return 从未注册，需 try/catch）
        try {
            unregisterReceiver(locationStatusReceiver)
        } catch (_: Throwable) {
        }
    }

    private fun startService() {
        try {
            cleanedUp = false
            //清空缓存
            HttpServerUtils.apiLocationCache = LocationInfo()
            lastResolvedAddress = ""
            geocodeLastLat = Double.NaN
            geocodeLastLng = Double.NaN
            geocodeLastReqAt = 0L

            if (SettingUtils.enableLocation && PermissionUtils.isGranted(android.Manifest.permission.ACCESS_COARSE_LOCATION, android.Manifest.permission.ACCESS_FINE_LOCATION)) {

                //设置定位监听
                App.LocationClient.setOnLocationListener(object : OnLocationListener() {
                    override fun onLocationChanged(location: Location) {
                        //位置信息
                        Log.d(TAG, "onLocationChanged(location = ${location})")
                        val hAcc = if (location.hasAccuracy()) location.accuracy else -1f
                        val provider = location.provider ?: ""
                        lastLocationCallbackAt = System.currentTimeMillis()
                        TrackDebugLog.event(
                            "LOCATION_CALLBACK",
                            "lng" to String.format("%.7f", location.longitude),
                            "lat" to String.format("%.7f", location.latitude),
                            "hAcc" to hAcc,
                            "provider" to provider,
                            "screenOn" to isScreenOn(),
                            "moving" to cn.ppps.forwarder.relay.MotionDetector.isMoving(),
                            "motionSensor" to cn.ppps.forwarder.relay.MotionDetector.isSensorAvailable(),
                            "motionAgeMs" to if (cn.ppps.forwarder.relay.MotionDetector.lastMotionAtMs() <= 0L) -1L
                                             else System.currentTimeMillis() - cn.ppps.forwarder.relay.MotionDetector.lastMotionAtMs(),
                            "clientStarted" to App.LocationClient.isStarted(),
                            "clientAccuracy" to clientAccuracy,
                            "baseAccuracy" to SettingUtils.locationAccuracy,
                            "targetAccuracy" to effectiveAccuracy(),
                            "movingHighAccuracy" to SettingUtils.locationMovingHighAccuracy
                        )
                        // ★★★ 2026-12-21 把 GPS 速度传给被动活动分类器（仅用于特征标注/区分车程，不改变定位策略）
                        try {
                            cn.ppps.forwarder.relay.MotionDetector.noteGpsSpeed(
                                location.hasSpeed(), location.speed, provider)
                        } catch (e: Exception) {
                            Log.w(TAG, "noteGpsSpeed failed: ${e.message}")
                        }
                        // ★★★ 2026-12-22【零速冻结闸门】记录"最近一次真的有速度"的时刻：
                        //   GPS 冻结帧自身 speed=0，无法区分"卡死"和"停着等红灯"，
                        //   只能用"停车前是否在跑"作为前置证据（见 FROZEN_ZERO_SPEED 分支）。
                        try {
                            if (provider != "network" && location.hasSpeed() && location.speed > 1.0f) {
                                lastGpsSpeedAbove1At = System.currentTimeMillis()
                            }
                        } catch (e: Exception) {
                            Log.w(TAG, "note gps speed failed: ${e.message}")
                        }

                        val locationInfoNew = LocationInfo(
                            location.longitude, location.latitude, "", App.DateFormat.format(Date(location.time)), location.provider.toString()
                        )

                        // ★★★ 2026-12-28【Geocoder 改后台】原实现在这里同步调 Geocoder.getFromLocation()，
                        //   高速 3 秒一帧、每帧位移 100m+ ⇒ 每帧都要做一次同步网络反查；网络抖动时主线程被卡
                        //   20s+ 触发 ANR（12-28 共 4 次，进程被杀后丢轨迹约 21.7km）。
                        //   现在主线程只复用上次解析结果（lastResolvedAddress / 缓存地址），
                        //   反查丢给后台线程（见 maybeRequestGeocode），返回后回填缓存。
                        val prev = HttpServerUtils.apiLocationCache
                        locationInfoNew.address = if (lastResolvedAddress.isNotEmpty()) lastResolvedAddress else prev.address
                        HttpServerUtils.apiLocationCache = locationInfoNew
                        maybeRequestGeocode(location.latitude, location.longitude)

                        // ★★★ 2026-11-16 全新设计：运动/静止状态机。静止时 MotionDetector 判定为
                        //   静止，LocationTrackStore 直接不采集；运动时按所选档位（10~300 秒）采样，
                        //   位移 ≥25 米才落盘，只保留最近 6 个月。
                        try {
                            cn.ppps.forwarder.relay.LocationTrackStore.onLocation(
                                this@LocationService, location.longitude, location.latitude, hAcc, provider,
                                location.hasSpeed(), location.speed)
                        } catch (e: Exception) {
                            Log.w(TAG, "记录轨迹异常: ${e.message}")
                        }
                        // ★ 2026-11-30 冻结定位检测：运动中坐标长期不变 ⇒ 重启定位客户端
                        detectStuckFix(location, hAcc)
                        // ★ 2026-12-06 零产点统计 / 位移解除抑制
                        trackGpsSessionProgress(location)
                        trackMinorMovement(location)
                        maybeClearFruitlessSuppression(location)
                        maybeProbeNetworkDisplacement(location)
                        maybeProbeStaleNetwork(location)
                        noteOutdoorEvidence(location)
                        tickStateMachine()
                        // ★★★ 2026-12-03【停采延迟】真机 12-03 有 8 次停采延迟 >120 秒（最大 196 秒）：
                        //   30 秒巡检在 Doze/主线程繁忙时被推迟，静止后要等很久才停 SDK。
                        //   这里在每帧定位回调上顺手检查一次（仅当已静止达标），
                        //   把延迟压到"下一帧到达即停"，正常情况下 60~75 秒内完成。
                        if (cn.ppps.forwarder.relay.MotionDetector.isIdleFor(LOCATION_IDLE_STOP_MS)) {
                            mainHandler.post { checkIdleStop() }
                        }
                    }
                })

                //设置异常监听
                App.LocationClient.setOnExceptionListener(object : OnExceptionListener {
                    override fun onException(@LocationErrorCode errorCode: Int, e: Exception) {
                        //定位出现异常 && 尝试重启定位
                        Log.w(TAG, "onException(errorCode = $errorCode, e = ${e})")
                        restartLocation("EXCEPTION_$errorCode")
                    }
                })

                // ★ 2026-11-17 运动唤醒：运动检测/threshold sensor 触发后重新拉起定位 SDK
                cn.ppps.forwarder.relay.MotionDetector.setMotionListener { source ->
                    mainHandler.post { onWakeByMotion(source) }
                }
                // ★ 运动检测常驻（比 GPS 低功耗）；静止时只停定位 SDK，不清空当前位置缓存
                cn.ppps.forwarder.relay.MotionDetector.start(this@LocationService)
                isRunning = true
                // ★ 2026-12-13 注册 Wi-Fi 连接变化广播：连上立即关 GPS、断开立即恢复
                if (!wifiReceiverRegistered) {
                    try {
                        registerReceiver(wifiStateReceiver, IntentFilter(WifiManager.NETWORK_STATE_CHANGED_ACTION))
                        wifiReceiverRegistered = true
                    } catch (e: Exception) {
                        Log.w(TAG, "注册Wi-Fi广播失败: ${e.message}")
                    }
                }
                startLocationClient("SERVICE_START", force = true)
                scheduleIdleWatch()
                // ★★★ 2026-12-27【进程被杀自恢复】排看门狗闹钟（见 scheduleWatchdog 注释）
                scheduleWatchdog(this@LocationService)
                // ★★★ 2026-12-31【加固】第二条恢复通道：JobScheduler 15 分钟周期任务（进程被杀后静默拉起）
                try { cn.ppps.forwarder.receiver.WatchdogJobService.schedule(this@LocationService) } catch (_: Throwable) {}
                TrackDebugLog.event(
                    "LOCATION_SERVICE_START",
                    "idleStopMs" to LOCATION_IDLE_STOP_MS,
                    "baseAccuracy" to SettingUtils.locationAccuracy,
                    "movingHighAccuracy" to SettingUtils.locationMovingHighAccuracy,
                    "targetAccuracy" to effectiveAccuracy(),
                    "minIntervalMs" to SettingUtils.locationMinInterval
                )
            } else if (!SettingUtils.enableLocation && App.LocationClient.isStarted()) {
                Log.d(TAG, "stopLocation")
                App.LocationClient.stopLocation()
                clientAccuracy = -1
                isRunning = false
            }
        } catch (e: Exception) {
            e.printStackTrace()
            Log.e(TAG, "startService: ${e.message}")
            TrackDebugLog.event("SERVICE_START_ERROR", "error" to e.message)
            isRunning = false
        }
    }

    private fun stopService() {
        cleanupOnStop()
        try {
            stopForeground(true)
            stopSelf()
        } catch (e: Exception) {
            e.printStackTrace()
            Log.e(TAG, "stopService: ${e.message}")
        }
    }

    /**
     * ★ 2027-01-01 定位服务彻底停止时的统一清理：取消所有定时/闹钟、注销传感器与广播、
     *   清除缓存，并【无条件】停止定位 SDK。
     *   原实现 stopLocation() 带 `SettingUtils.enableLocation &&` 条件：关闭定位总开关时
     *   该值已先被置 false，会导致 LocationClient 未被停止、GPS/网络定位请求残留。
     *   幂等：可被 stopService()/onDestroy()/onStartCommand(!enableLocation) 重复调用。
     */
    private fun cleanupOnStop() {
        if (cleanedUp) return
        cleanedUp = true
        cancelIdleWatch()
        // 移除主线程 Handler 上所有待执行/延迟的定位相关任务
        mainHandler.removeCallbacksAndMessages(null)
        if (wifiReceiverRegistered) {
            try { unregisterReceiver(wifiStateReceiver) } catch (_: Exception) {}
            wifiReceiverRegistered = false
        }
        // ★ 2026-11-28【BUG B】服务彻底停止时撤掉 Doze 后备闹钟，避免无谓唤醒/复活
        cancelIdleAlarm()
        TrackDebugLog.event(
            "LOCATION_SERVICE_STOP",
            "clientStarted" to App.LocationClient.isStarted(),
            "screenOn" to isScreenOn()
        )
        // 注销加速度计 / significant motion / 步态传感器（含 ActivityClassifier 定时器与探测）
        cn.ppps.forwarder.relay.MotionDetector.setMotionListener(null)
        cn.ppps.forwarder.relay.MotionDetector.stop()

        //清空当前位置缓存（仅真正的服务停止；静止停定位不清缓存）
        HttpServerUtils.apiLocationCache = LocationInfo()
        // ★ 2026-12-28 同步清掉异步 Geocoder 的缓存与节流状态
        lastResolvedAddress = ""
        geocodeLastLat = Double.NaN
        geocodeLastLng = Double.NaN
        geocodeLastReqAt = 0L
        lastLocationCallbackAt = 0L
        try {
            if (App.LocationClient.isStarted()) {
                App.LocationClient.stopLocation()
            }
            clientAccuracy = -1
        } catch (e: Exception) {
            Log.e(TAG, "cleanupOnStop stopLocation: ${e.message}")
        }
        isRunning = false
        locationState = LocationState.UNKNOWN
    }

    private fun scheduleIdleWatch() {
        if (idleWatchPosted) return
        idleWatchPosted = true
        mainHandler.removeCallbacks(idleWatchRunnable)
        mainHandler.postDelayed(idleWatchRunnable, IDLE_WATCH_INTERVAL_MS)
    }

    private fun cancelIdleWatch() {
        idleWatchPosted = false
        mainHandler.removeCallbacks(idleWatchRunnable)
    }

    /**
     * ★★★ 2026-12-28 后台 Geocoder（见 geocodeExecutor 注释）。
     *   同一时间只允许 1 个请求在途；位移 <30m 且已有地址不请求；
     *   距上次请求 <30s 且位移 <500m 也不请求。结果写入 lastResolvedAddress 供后续回调复用。
     */
    private fun maybeRequestGeocode(lat: Double, lng: Double) {
        try {
            if (geocodeInFlight) return
            val now = System.currentTimeMillis()
            val noAddressYet = lastResolvedAddress.isEmpty()
            val dLat = if (geocodeLastLat.isNaN()) Double.MAX_VALUE else Math.abs(lat - geocodeLastLat)
            val dLng = if (geocodeLastLng.isNaN()) Double.MAX_VALUE else Math.abs(lng - geocodeLastLng)
            val moved = dLat > GEOCODE_MOVE_DEG || dLng > GEOCODE_MOVE_DEG
            if (!moved && !noAddressYet) return
            val far = dLat > GEOCODE_FORCE_DEG || dLng > GEOCODE_FORCE_DEG
            if (!far && geocodeLastReqAt > 0L && now - geocodeLastReqAt < GEOCODE_MIN_INTERVAL_MS) return
            geocodeInFlight = true
            geocodeLastLat = lat
            geocodeLastLng = lng
            geocodeLastReqAt = now
            geocodeExecutor.execute {
                try {
                    val list = App.Geocoder.getFromLocation(lat, lng, 1)
                    val addr = if (list?.isNotEmpty() == true) list[0].getAddressLine(0) else null
                    if (!addr.isNullOrEmpty()) {
                        lastResolvedAddress = addr
                        // 若当前缓存仍是这一帧坐标，立即回填地址；否则等下一帧回调自然带上
                        val cur = HttpServerUtils.apiLocationCache
                        if (cur.latitude == lat && cur.longitude == lng) cur.address = addr
                        Log.d(TAG, "geocode ok lat=$lat lng=$lng addr=$addr")
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "geocode failed: ${e.message}")
                } finally {
                    geocodeInFlight = false
                }
            }
        } catch (e: Exception) {
            geocodeInFlight = false
            Log.w(TAG, "maybeRequestGeocode: ${e.message}")
        }
    }

    /**
     * ★★★ 2026-12-28【无回调看门狗】见 lastLocationCallbackAt 注释。
     *   只在"客户端已启动 + 运动中 + 非 INDOOR"且超过 120 秒没有任何回调时强制重启一次；
     *   两次至少间隔 180 秒，并与 STUCK 重启共用每小时 3 次上限。
     */
    private fun checkNoFixWatchdog() {
        try {
            if (!isRunning || !SettingUtils.enableLocation) return
            if (!App.LocationClient.isStarted()) return
            if (!cn.ppps.forwarder.relay.MotionDetector.isMoving()) return
            if (locationState == LocationState.INDOOR) return
            if (lastLocationCallbackAt <= 0L) return
            val now = System.currentTimeMillis()
            val noFixMs = now - lastLocationCallbackAt
            if (noFixMs < NO_FIX_RESTART_MS) return
            if (lastNoFixRestartAt > 0L && now - lastNoFixRestartAt < NO_FIX_MIN_GAP_MS) return
            if (stuckRestartHourStart == 0L || now - stuckRestartHourStart >= STUCK_RESTART_HOUR_WINDOW_MS) {
                stuckRestartHourStart = now
                stuckRestartCountHour = 0
            }
            if (stuckRestartCountHour >= STUCK_RESTART_MAX_PER_HOUR) {
                TrackDebugLog.event(
                    "GPS_NO_FIX_RESTART_SKIPPED",
                    "noFixMs" to noFixMs, "reason" to "HOURLY_LIMIT",
                    "hourCount" to stuckRestartCountHour
                )
                return
            }
            stuckRestartCountHour++
            lastNoFixRestartAt = now
            lastLocationCallbackAt = now
            forceGpsUntil = now + STUCK_FORCE_GPS_MS
            TrackDebugLog.event(
                "GPS_NO_FIX_RESTART",
                "noFixMs" to noFixMs,
                "clientAccuracy" to clientAccuracy,
                "moving" to true,
                "hourCount" to stuckRestartCountHour
            )
            Log.w(TAG, "★ 已 ${noFixMs}ms 无定位回调（moving=1），强制 GPS 重启")
            startLocationClient("GPS_NO_FIX_RESTART", force = true, forceHighAccuracy = true)
        } catch (e: Exception) {
            Log.w(TAG, "checkNoFixWatchdog: ${e.message}")
        }
    }

    /**
     * ★★★ 2026-11-28【BUG B】Doze 后备巡检。
     *   真机实测：05:01:15 启动低精度定位后，mainHandler 的 30 秒巡检在 Doze 下被冻结，
     *   直到 06:01:16 才执行（整整 60 分钟），期间手机完全静止、没有任何回调。
     *   这里用 setAndAllowWhileIdle 排一个"静止检查"闹钟：Doze 下系统仍会唤醒进程执行
     *   （允许的后备间隔约 9 分钟），静止后最晚约 9 分钟内停掉定位。
     *   每次启动定位都会重排，所以运动期间这个闹钟不会造成额外唤醒。
     */
    private fun scheduleIdleAlarm(delayMs: Long = LOCATION_IDLE_STOP_MS + 5_000L) {
        try {
            val am = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = idleCheckPendingIntent() ?: return
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, System.currentTimeMillis() + delayMs, pi)
        } catch (e: Exception) {
            Log.w(TAG, "scheduleIdleAlarm: ${e.message}")
        }
    }

    private fun cancelIdleAlarm() {
        try {
            val am = getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = idleCheckPendingIntent() ?: return
            am.cancel(pi)
        } catch (e: Exception) {
            Log.w(TAG, "cancelIdleAlarm: ${e.message}")
        }
    }

    private fun idleCheckPendingIntent(): PendingIntent? = try {
        PendingIntent.getService(
            this, IDLE_ALARM_REQUEST_CODE,
            Intent(this, LocationService::class.java).setAction(ACTION_IDLE_CHECK),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    } catch (e: Exception) {
        Log.w(TAG, "idleCheckPendingIntent: ${e.message}")
        null
    }

    /** 闹钟到点：做一次静止检查；仍在动则续排下一次。 */
    private fun onIdleAlarm() {
        if (!isRunning || !SettingUtils.enableLocation) {
            cancelIdleAlarm()
            return
        }
        TrackDebugLog.event(
            "IDLE_ALARM_CHECK",
            "clientStarted" to App.LocationClient.isStarted(),
            "moving" to cn.ppps.forwarder.relay.MotionDetector.isMoving()
        )
        checkIdleStop()
        if (isRunning && App.LocationClient.isStarted()) {
            scheduleIdleAlarm(IDLE_WATCH_INTERVAL_MS)
        }
    }

    /** 静止超过门限：只停定位 SDK；MotionDetector 和位置缓存继续保留。 */
    /**
     * ★★★ 2026-11-30 / 2026-12-01【冻结定位检测 + 自愈】
     *   现场 1：11-29 18:36~19:05 连续 30 分钟回调同一坐标（hAcc=25、motionSensor 一直 moving），
     *   所有点 DIST_TOO_SMALL 被拒，最后一段 770m 直接"跳"过去 —— 地图上一条直线。
     *   现场 2：12-01 08:18~08:28 坐标只在 ~15m 内抖动，旧判定（相邻 5m）被抖动不断重置，
     *   2 分钟/3 分钟的兜底一次都没触发；08:28:50 恢复时直接跳出 318m。
     *
     *   判定：相对锚点位移 <40m 持续 ≥2 分钟，且 fix 新鲜（≤30 秒）并自带速度 >2m/s。
     *   ★ 2026-12-02：不再用运动传感器兜底（12-02 夜间/桌面误触发 30 次）；速度缺失或为 0
     *   一律不自救，避免"静止被拿起"也开 GPS。
     *   自愈：强制以【高精度 GPS】重启定位客户端，并把「强制 GPS」保持 3 分钟。
     *   3 分钟内最多重启一次，静止/隧道无回调时不会空转。
     */
    private fun detectStuckFix(location: Location, hAcc: Float) {
        try {
            // ★ 2026-12-13 连着 Wi-Fi 时不开 GPS，自然不会有"卡死"需要自愈
            if (onAnyWifi()) return
            val now = System.currentTimeMillis()
            val lat = location.latitude
            val lng = location.longitude
            // fix 自带的定位时间：缓存帧的 time 会是旧的，不能拿它的 speed 当"没在动"
            val fixAgeMs = if (location.time > 0L) now - location.time else -1L
            if (anchorAt <= 0L) {
                anchorLat = lat; anchorLng = lng; anchorAt = now
                lastFixLat = lat; lastFixLng = lng; lastFixAt = now
                return
            }
            val d = FloatArray(1)
            Location.distanceBetween(anchorLat, anchorLng, lat, lng, d)
            if (d[0] > 40f) {
                // 真移动了：锚点前移，重新计时
                anchorLat = lat; anchorLng = lng; anchorAt = now
                fixStuckSince = 0L
                lastFixLat = lat; lastFixLng = lng; lastFixAt = now
                return
            }
            lastFixLat = lat; lastFixLng = lng; lastFixAt = now
            val anchorMs = now - anchorAt
            if (anchorMs < STUCK_ANCHOR_MS) return
            // ★★ 2026-12-17【重启冷却 180s → 600s】12-17 室内静止时 GPS 冻结帧每 45s 命中，
            //   冷却一过就重启，19:16~19:31 连续 6 次、全天 60 次，耗电且刷屏日志。
            if (now - lastStuckRestartAt < 600_000L) return
            // ★ 2026-12-02 强条件：新鲜 fix 且速度 >2m/s（真正开车）。
            // ★ 2026-12-07 弱条件：缓存/陈旧帧（fix 时间 >30 秒）且运动传感器在动、锚点 90 秒未变。
            //   12-07 08:13~08:15 的 GPS 坐标长时间停在同一点且不带速度，强条件永远不触发，
            //   整段起步被拖到 08:17 才恢复；弱条件专门覆盖这种"冻结帧"。
            val speed = if (location.hasSpeed() && fixAgeMs in 0..30_000L) location.speed else -1f
            // ★ 2026-12-15 冻结检测窗口由 2 分钟提前到 45 秒（见 STUCK_ANCHOR_MS）：
            //   12-15 的断档只有 3~6 分钟，旧阈值永远等不到自愈。
            //   ★ 冻结帧（坐标不变 + speed=0）不得被当成"静止证据"：这里只做自愈触发，
            //   不向 MotionDetector 回报"静止"；轨迹侧同坐标冻结帧由 LocationTrackStore
            //   的 FROZEN_SAME_POINT 统一拒收。
            val mode = when {
                // ★★★ 2026-12-23【走路误触发】12-23 18:08:01 / 18:30:42 在停车场里来回走路
                //   （锚点 77s/67s、位移 17m/34m、GPS 速度噪声 2.9/2.36）时被 SPEED 模式判成冻结。
                //   走路速度上限约 2.5m/s，且"小范围折返"会让锚点一直冻着，故 SPEED 分支改用
                //   90 秒窗口；真正行驶中冻结仍会在 90 秒内自愈。
                // ★★★ 2026-12-27【阈值 2.0 → 4.0 m/s（14.4km/h）】12-26/12-27 实测：人在商场里
                //   走路，GPS 速度噪声 2.09/2.18/2.51m/s，锚点 2.5~17 分钟没变（位移仅 6~25m），
                //   连续误判成 SPEED 冻结并重启 GPS（12-26 17:42/18:41、12-27 11:51/12:28）。
                //   步行不可能超过 4m/s，真正的行车冻结速度在 10~30m/s，阈值抬高即可分离。
                speed > 4.0f && anchorMs >= STUCK_SPEED_ANCHOR_MS -> "SPEED"
                // ★★★ 2026-12-15【冻结零速帧】12-15 真机：冻结帧 hAcc=3.79m、speedMps=0.0、
                //   加速度计 moving=1、经纬度连续完全相同。速度字段"存在但为 0"，上面两个条件
                //   都不命中（SPEED 要求 >2m/s，STALE_FRAME 要求无速度字段），自愈永远不触发。
                //   这里补一条：速度≈0 + 运动中 + 锚点 45 秒未变 ⇒ 判定位卡死。
                // ★★ 2026-12-17【防室内误触发】12-17 静止在家/办公室时加速度计误报 moving=1，
                //   GPS 冻结帧 speed≈0.27、坐标不变 → 45s 后误判卡死并重启（全天 60 次，多在室内）。
                //   追加两个闸门：① INDOOR 状态禁用；② 最近 5 分钟累计位移 ≥40m 才认为真在移动。
                speed in 0f..0.5f && anchorMs >= STUCK_ZERO_ANCHOR_MS &&
                        locationState != LocationState.INDOOR &&
                        cn.ppps.forwarder.relay.MotionDetector.isMoving() &&
                        recentNetMoveM(now) >= SLOW_MOVE_SUM_M &&
                        lastGpsSpeedAbove1At > 0L &&
                        now - lastGpsSpeedAbove1At <= STUCK_ZERO_SPEED_EVIDENCE_MS -> "FROZEN_ZERO_SPEED"
                speed < 0f && fixAgeMs > 60_000L && anchorMs >= STUCK_ANCHOR_MS &&
                        cn.ppps.forwarder.relay.MotionDetector.isMoving() -> "STALE_FRAME"
                else -> null
            } ?: return
            // ★★ 2026-12-17【硬上限】滚动 1 小时内最多重启 3 次，防止任何异常场景下的重启风暴
            if (stuckRestartHourStart == 0L || now - stuckRestartHourStart >= STUCK_RESTART_HOUR_WINDOW_MS) {
                stuckRestartHourStart = now
                stuckRestartCountHour = 0
            }
            if (stuckRestartCountHour >= STUCK_RESTART_MAX_PER_HOUR) {
                TrackDebugLog.event(
                    "GPS_STUCK_RESTART_SKIPPED",
                    "mode" to mode, "reason" to "HOURLY_LIMIT",
                    "hourCount" to stuckRestartCountHour, "anchorMs" to anchorMs
                )
                return
            }
            stuckRestartCountHour++
            lastStuckRestartAt = now
            fixStuckSince = 0L
            anchorLat = lat; anchorLng = lng; anchorAt = now
            forceGpsUntil = now + STUCK_FORCE_GPS_MS
            TrackDebugLog.event(
                "GPS_STUCK_RESTART",
                "mode" to mode,
                "lat" to lat, "lng" to lng, "anchorMs" to anchorMs,
                "distM" to d[0], "fixAgeMs" to fixAgeMs, "speed" to speed, "hAcc" to hAcc,
                "hourCount" to stuckRestartCountHour
            )
            Log.w(TAG, "定位 ${anchorMs}ms 内位移仅 ${d[0]}m(fixAge=${fixAgeMs}ms speed=$speed hAcc=$hAcc)，强制 GPS 重启")
            mainHandler.post {
                startLocationClient("GPS_STUCK_RESTART", force = true, forceHighAccuracy = true)
            }
        } catch (e: Exception) {
            Log.w(TAG, "detectStuckFix: ${e.message}")
        }
    }

    private fun checkIdleStop() {
        if (!isRunning || !SettingUtils.enableLocation) return
        if (!App.LocationClient.isStarted()) return
        if (!cn.ppps.forwarder.relay.MotionDetector.isIdleFor(LOCATION_IDLE_STOP_MS)) return
        // ★★ 2026-12-18【红灯保护】12-18 08:34:42→08:35:36 等红灯 60 秒被 idle-stop 停掉 GPS，
        //   起步后重启客户端形成 348m/54s 直线。若最近 90 秒内 GPS 速度曾 >5m/s（≈18km/h），
        //   停机后额外保留 1 个 90 秒窗口再停（期间速度再次 >5m/s 会自然延续）。
        val nowIdle = System.currentTimeMillis()
        if (lastFastSpeedAt > 0L && nowIdle - lastFastSpeedAt <= IDLE_FAST_LOOKBACK_MS &&
            nowIdle - idleGraceUsedAt > IDLE_GRACE_MS
        ) {
            idleGraceUsedAt = nowIdle
            TrackDebugLog.event(
                "LOC_IDLE_STOP_DEFERRED",
                "reason" to "RECENT_FAST_SPEED",
                "fastAgoMs" to (nowIdle - lastFastSpeedAt),
                "graceMs" to IDLE_GRACE_MS,
                "clientAccuracy" to clientAccuracy
            )
            return
        }
        val cache = HttpServerUtils.apiLocationCache
        val md = cn.ppps.forwarder.relay.MotionDetector
        val anchor = if (md.lastMotionAtMs() > md.idleAnchorAtMs()) md.lastMotionAtMs() else md.idleAnchorAtMs()
        TrackDebugLog.event(
            "LOCATION_STOP_IDLE",
            "idleStopMs" to LOCATION_IDLE_STOP_MS,
            "idleAnchorMs" to anchor,
            "idleAgeMs" to (System.currentTimeMillis() - anchor),
            "motionAgeMs" to if (md.lastMotionAtMs() <= 0L) -1L else System.currentTimeMillis() - md.lastMotionAtMs(),
            "screenOn" to isScreenOn(),
            "cacheLng" to cache.longitude,
            "cacheLat" to cache.latitude,
            "cacheTime" to cache.time,
            "clientAccuracy" to clientAccuracy
        )
        Log.i(TAG, "★ 静止 ${LOCATION_IDLE_STOP_MS}ms，停止定位SDK（保留运动检测和位置缓存）")
        finalizeGpsSession()
        App.LocationClient.stopLocation()
        clientAccuracy = -1
        // ★ 2026-11-28【BUG B】已经停采，撤掉 Doze 后备闹钟
        cancelIdleAlarm()
    }

    /** 加速度 / trigger sensor 检测到运动：重新拉起定位，并确保切到运动态精度。 */
    private fun onWakeByMotion(source: String) {
        if (!isRunning || !SettingUtils.enableLocation) return
        // ★ 2026-12-08【阶段2】非 OUTDOOR：不再按位移直接升 GPS，只走 40 秒验证窗口
        if (locationState != LocationState.OUTDOOR) {
            tickStateMachine()
            if (locationState != LocationState.OUTDOOR) {
                val now = System.currentTimeMillis()
                // 验证窗口进行中：不做任何额外的拉起/降精度，等窗口结果
                if (locationState == LocationState.UNKNOWN && now < verifyDeadlineAt) return
                // ★ 2026-12-09【M1】运动态周期性验证：不受常规退避限制，成功即转 OUTDOOR
                if (maybeStartMotionVerification(source, now)) return
                // 退避期内冷启动：只拉低精度让网络数据流动（不占 GPS），
                // 否则 SDK 停着时连"网络位移/冻结"证据都拿不到，可能一直等到 30 分钟退避结束。
                if (!App.LocationClient.isStarted() && !verificationDue(now)) {
                    TrackDebugLog.event(
                        "LOC_VERIFY_SKIPPED",
                        "reason" to source,
                        "detail" to "BACKOFF_LOW_ACCURACY_START",
                        "remainMs" to (nextVerifyAt - now)
                    )
                    startLocationClient("INDOOR_LOW_$source", force = true)
                    return
                }
                beginVerification(source)
                return
            }
        }
        val moving = cn.ppps.forwarder.relay.MotionDetector.isMoving()
        val high = highAccuracyActive()
        val target = if (high) Criteria.ACCURACY_FINE else SettingUtils.locationAccuracy
        val started = App.LocationClient.isStarted()
        if (started && clientAccuracy == target) {
            TrackDebugLog.event(
                "MOTION_WAKE_SKIPPED",
                "source" to source,
                "reason" to "ALREADY_TARGET_ACCURACY",
                "targetAccuracy" to target,
                "clientAccuracy" to clientAccuracy
            )
            return
        }
        val now = System.currentTimeMillis()
        // ★★★ 2026-11-27【BUG1】已启动且本轮不需要升 GPS：不在这里重启。
        //   降精度/停 SDK 交给 30 秒巡检 ensureAccuracyMatchesMotion，避免"拿起手机 →
        //   低精度重启 → 30 秒后升 GPS → 放下再拿起"的 stop/start 抖动（真机 14 时 10 次切换）。
        if (started && target != Criteria.ACCURACY_FINE) {
            TrackDebugLog.event(
                "MOTION_WAKE_SKIPPED",
                "source" to source,
                "reason" to "NO_UPGRADE_NEEDED",
                "targetAccuracy" to target,
                "clientAccuracy" to clientAccuracy
            )
            return
        }
        // ★★★ 2026-11-27【BUG1】刚切过精度 20 秒内不再升级：杀掉 2 秒级的 GPS/低精度来回切换
        //   （真机日志 14:22:43 auto → 14:22:45 gps）。
        if (started && now - lastAccuracyChangeAt < MOTION_ACCURACY_UPGRADE_COOLDOWN_MS) {
            TrackDebugLog.event(
                "MOTION_WAKE_SKIPPED",
                "source" to source,
                "reason" to "ACCURACY_UPGRADE_COOLDOWN",
                "gapMs" to (now - lastAccuracyChangeAt)
            )
            return
        }
        if (!started && now - lastMotionWakeStartAt < MOTION_WAKE_COOLDOWN_MS) {
            TrackDebugLog.event(
                "MOTION_WAKE_SKIPPED",
                "source" to source,
                "reason" to "COOLDOWN",
                "gapMs" to (now - lastMotionWakeStartAt)
            )
            return
        }
        lastMotionWakeStartAt = now
        TrackDebugLog.event(
            "MOTION_WAKE_START",
            "source" to source,
            "screenOn" to isScreenOn(),
            "moving" to moving,
            "targetAccuracy" to target,
            "clientAccuracy" to clientAccuracy,
            "motionAgeMs" to if (cn.ppps.forwarder.relay.MotionDetector.lastMotionAtMs() <= 0L) -1L
                             else now - cn.ppps.forwarder.relay.MotionDetector.lastMotionAtMs()
        )
        val reason = if (target == Criteria.ACCURACY_FINE)
            "MOTION_HIGH_ACCURACY_$source" else "MOTION_LOW_ACCURACY_$source"
        startLocationClient(reason, force = started)
    }

    /** 巡检兜底：运动态高精度 / 运动结束低精度，防止 listener 漏掉时精度长期不切回。 */
    private fun ensureAccuracyMatchesMotion(reason: String) {
        if (!isRunning || !SettingUtils.enableLocation) return
        if (!App.LocationClient.isStarted()) return
        val moving = cn.ppps.forwarder.relay.MotionDetector.isMoving()
        val high = highAccuracyActive()
        val target = if (high) Criteria.ACCURACY_FINE else SettingUtils.locationAccuracy
        if (clientAccuracy == target) return
        val now = System.currentTimeMillis()
        if (now - lastAccuracySwitchAt < ACCURACY_SWITCH_COOLDOWN_MS) return
        lastAccuracySwitchAt = now
        val noDisplace = moving && !high && SettingUtils.locationMovingHighAccuracy
        val switchReason = when {
            high -> "MOTION_HIGH_ACCURACY_$reason"
            noDisplace -> "MOTION_NO_DISPLACE_LOW_POWER_$reason"
            else -> "MOTION_END_LOW_POWER_$reason"
        }
        TrackDebugLog.event(
            "ACCURACY_SWITCH",
            "reason" to switchReason,
            "moving" to moving,
            "noDisplace" to noDisplace,
            "from" to clientAccuracy,
            "to" to target
        )
        startLocationClient(switchReason, force = true)
    }

    /**
     * ★ 2026-11-22 方案C：是否应使用运动态高精度。
     *   除「运动中 + 允许运动高精度」外，还要求最近 [MOVING_NO_DISPLACE_DOWNGRADE_MS] 内
     *   真的走出过 25 米。室内手持/滑动屏幕只会持续命中运动事件而没有位移，不应占用 GPS。
     */
    /**
     * ★ 2026-12-07【起步不被误降精度】
     *   出发时坐标往往先跨 10~24 米、还没达到记录的 25 米判重阈值。
     *   这里对高精度（hAcc<25）的定位帧按锚点累计位移，达到判重阈值就刷新"最后位移时间"，
     *   使 75 秒无位移降级不会在刚起步时误触发。只影响精度决策，不影响轨迹入库。
     * ★ 2026-12-09【阈值修复】原 12 米低于室内 GPS 噪声（12-09 18:48 在家里记录到 12.4 米
     *   "位移"，hAcc=10~18），漂移会反复续期高精度窗口，造成"GPS 模式自持"。
     *   提高到 25 米（与轨迹判重一致），室内漂移不再被当作位移。
     */
    private fun trackMinorMovement(location: Location) {
        if (location.accuracy >= 25f) return
        val lat = location.latitude
        val lng = location.longitude
        if (minorAnchorAt <= 0L) {
            minorAnchorLat = lat; minorAnchorLng = lng; minorAnchorAt = System.currentTimeMillis()
            return
        }
        val d = FloatArray(1)
        Location.distanceBetween(minorAnchorLat, minorAnchorLng, lat, lng, d)
        if (d[0] >= 25f) {
            cn.ppps.forwarder.relay.MotionDetector.noteMinorMoved(d[0].toDouble(), location.provider)
            minorAnchorLat = lat; minorAnchorLng = lng; minorAnchorAt = System.currentTimeMillis()
        }
    }

    /**
     * ★★★ 2026-12-16【起步低速保护】按帧累计"最近 5 分钟位移"，并统计"连续静止 GPS 帧"。
     *   低速爬行时单帧位移 2~5 米，25 米判重阈值永远触发不了，旧的
     *   isMovingWithoutDisplacement 会误判成"原地活动"而降精度；这里用累计位移兜底。
     */
    private fun noteSlowMoveSample(location: Location, now: Long) {
        // 只用可信帧参与位移统计（网络点会大幅抬高累计值）
        if (location.accuracy >= 25f) return
        val lat = location.latitude
        val lng = location.longitude
        val isGps = !location.provider.equals("network", ignoreCase = true)
        // ★ 2026-12-18【红灯保护】记录最近一次真实高速（>5m/s ≈18km/h）时刻
        if (isGps && location.hasSpeed() && location.speed > IDLE_FAST_SPEED_MPS) {
            lastFastSpeedAt = now
        }
        if (slowMoveLastAt <= 0L) {
            slowMoveLastLat = lat; slowMoveLastLng = lng; slowMoveLastAt = now
            if (isGps) slowMoveSamples.addLast(MoveSample(now, lat, lng))
            return
        }
        val d = FloatArray(1)
        Location.distanceBetween(slowMoveLastLat, slowMoveLastLng, lat, lng, d)
        // 连续"GPS 有效 + 速度≈0 + 本帧几乎没动"的计数
        stillGpsFrames = if (isGps && location.hasSpeed() && location.speed < 1.0f && d[0] < 40f) {
            stillGpsFrames + 1
        } else {
            0
        }
        // ★ 2026-12-18【锚点净位移】只采信 GPS 帧中 speed>1m/s 或 hAcc<15 的高可信帧；
        //   单帧跳变过大（多径/重捕获）不入窗口。
        val reliable = isGps && d[0] <= 200f &&
                ((location.hasSpeed() && location.speed > 1.0f) || location.accuracy < 15f)
        if (reliable) {
            slowMoveSamples.addLast(MoveSample(now, lat, lng))
        }
        slowMoveLastLat = lat; slowMoveLastLng = lng; slowMoveLastAt = now
        recentNetMoveM(now)
    }

    /**
     * ★ 2026-12-18 最近 [SLOW_MOVE_WINDOW_MS] 内离窗口起点的最大位移（净位移，米）。
     *   启动时删掉过期样本；窗口内样本按到达顺序排列，取离首个样本的最大距离。
     */
    private fun recentNetMoveM(now: Long): Float {
        while (slowMoveSamples.isNotEmpty() &&
            now - slowMoveSamples.peekFirst()!!.t > SLOW_MOVE_WINDOW_MS
        ) {
            slowMoveSamples.removeFirst()
        }
        if (slowMoveSamples.isEmpty()) return 0f
        val anchor = slowMoveSamples.peekFirst()!!
        var maxD = 0f
        val d = FloatArray(1)
        for (s in slowMoveSamples) {
            Location.distanceBetween(anchor.lat, anchor.lng, s.lat, s.lng, d)
            if (d[0] > maxD) maxD = d[0]
            if (maxD >= 200f) break
        }
        return maxD
    }

    /**
     * ★ 2026-12-08【阶段1】室外证据分级 —— 统一入口，后续"三态状态机"直接复用。
     *   STRONG：GPS 且 hAcc≤50 且 fix 新鲜（≤30 秒）        → 可确认室外
     *   MEDIUM：GPS 且 hAcc≤150 且（速度>2m/s 或本会话位移≥25m）→ 弱信号开车/骑楼
     *   WEAK  ：network 且 hAcc≤30                          → 只作"可能离楼"的触发线索，不作为记录依据
     *   NONE  ：其它（含 hAcc 550/601 兜底点）
     */
    private enum class OutdoorEvidence { NONE, WEAK, MEDIUM, STRONG }

    private var lastOutdoorEvidence = OutdoorEvidence.NONE

    private fun classifyOutdoorEvidence(location: Location, fixAgeMs: Long): OutdoorEvidence {
        val isGps = !location.provider.equals("network", ignoreCase = true)
        if (!isGps) {
            return if (location.accuracy <= 30f) OutdoorEvidence.WEAK else OutdoorEvidence.NONE
        }
        return when {
            // ★ 2026-12-08【阶段2修正】华为 GPS 的 location.time 会落后/超前系统时钟约 0.7 秒
            //   （19:50/19:52 实测 fixAgeMs = +652 / -715），旧条件 `in 0..30000` 把负值判为
            //   "不新鲜"，导致 hAcc=10~13 的真实 GPS 点也无法确认室外，40 秒后被误判 INDOOR。
            //   这里只保留上限，负偏斜最多容忍 5 秒（超过视为时间异常，不接受）。
            location.accuracy <= 50f && fixAgeMs <= 30_000L && fixAgeMs >= -5_000L ->
                OutdoorEvidence.STRONG
            location.accuracy <= 150f &&
                    ((location.hasSpeed() && location.speed > 2f) || gpsSessionMoved) -> OutdoorEvidence.MEDIUM
            else -> OutdoorEvidence.NONE
        }
    }

    /** 记录室外证据等级变化；确认 STRONG 时解除零产点抑制，避免"刚出门还被压着" */
    private fun noteOutdoorEvidence(location: Location) {
        val now = System.currentTimeMillis()
        val fixAge = if (location.time > 0L) now - location.time else -1L
        // ★ 2026-12-11【修复B】每帧维护"连续远离锚点"的位移证据
        updateMovementEvidence(location, now)
        // ★ 2026-12-16 每帧维护"最近 5 分钟累计位移"与"连续静止 GPS 帧"计数
        noteSlowMoveSample(location, now)
        // ★ 2026-12-10【第4条】记录验证窗口首个 fix 锚点，用于判断窗口内真实位移
        var windowMove = 0f
        var windowMoveSpeed = 0f
        if (locationState == LocationState.UNKNOWN) {
            if (!verifyAnchorSet) {
                // ★ 2026-12-12【规则3】验证窗口锚点只接受 hAcc<25 的帧。12-11~12 的
                //   "首帧 hAcc=32 的缓存坐标"一旦当锚点，后面真实 fix 的 25~80 米差值
                //   就会被当成移动证据，把室内误判为 OUTDOOR（00:46:28、10:31:08）。
                if (location.accuracy <= 25f) {
                    verifyAnchorLat = location.latitude
                    verifyAnchorLng = location.longitude
                    verifyAnchorAt = now
                    verifyAnchorAcc = location.accuracy
                    verifyAnchorSet = true
                    verifyStepCount = 0
                }
            } else {
                windowMove = distanceMeters(
                    verifyAnchorLat, verifyAnchorLng, location.latitude, location.longitude)
                if (windowMove >= 8f) verifyStepCount++
                val sec = (now - verifyAnchorAt) / 1000f
                if (sec > 0.5f) windowMoveSpeed = windowMove / sec
            }
        }
        // ★ 2026-12-13【规则2】会话首帧只用于建立锚点，不作 OUTDOOR 证据（不确认、不续期）。
        //   12-13 10:01:52 首帧 speedMps=1.94 的假速度直接确认了 OUTDOOR；首帧也是缓存帧/
        //   重捕获最集中的一帧。从第二帧起才参与证据判定。
        if (gpsSessionFirstFix) {
            TrackDebugLog.event(
                "OUTDOOR_FIRST_FIX_SKIP",
                "provider" to location.provider,
                "hAcc" to location.accuracy,
                "hasSpeed" to location.hasSpeed(),
                "speedMps" to location.speed,
                "state" to locationState.name
            )
            return
        }
        var ev = classifyOutdoorEvidence(location, fixAge)
        // ★ 2026-12-10【第4条】hAcc≤50 不再单独确认 OUTDOOR：室内靠窗同样能拿到 hAcc<50 的 fix。
        // ★ 2026-12-11【修复A】续期同样要求真实移动：12-11 12:00~13:15 室内连续 92 分钟被判
        //   OUTDOOR，就是每个 hAcc<50 的 fix 都在无条件续期 TTL。现在 STRONG/MEDIUM 都必须带
        //   真实位移证据，否则降级为 WEAK（不确认、不续期），10 分钟后自然回 INDOOR 关 GPS。
        if ((ev == OutdoorEvidence.STRONG || ev == OutdoorEvidence.MEDIUM) &&
            !hasOutdoorMovementEvidence(location, windowMove, windowMoveSpeed)
        ) {
            ev = OutdoorEvidence.WEAK
        }
        val old = lastOutdoorEvidence
        // ★ 2026-12-08【阶段2修正】不能因"等级没变"就整体 return：持续 STRONG 证据时也要
        //   续期 outdoorConfirmedAt，否则静止室外 10 分钟后被 TTL 误判 INDOOR，且去重会让
        //   同一等级证据无法再次确认。这里只对日志去重。
        if (ev != old) {
            lastOutdoorEvidence = ev
            // 只在涉及 STRONG/MEDIUM 的变化时落日志，避免 WEAK↔NONE 在网络抖动时刷屏
            if (ev == OutdoorEvidence.STRONG || ev == OutdoorEvidence.MEDIUM ||
                old == OutdoorEvidence.STRONG || old == OutdoorEvidence.MEDIUM
            ) {
                TrackDebugLog.event(
                    "OUTDOOR_EVIDENCE",
                    "from" to old.name,
                    "to" to ev.name,
                    "provider" to location.provider,
                    "hAcc" to location.accuracy,
                    "fixAgeMs" to fixAge,
                    "gpsMoved" to gpsSessionMoved,
                    "hasSpeed" to location.hasSpeed(),
                    "speedMps" to if (location.hasSpeed()) location.speed else -1f,
                    "windowMoveM" to windowMove,
                    "windowSpeed" to windowMoveSpeed,
                    "windowSteps" to verifyStepCount,
                    "anchorAcc" to verifyAnchorAcc,
                    "sustained" to mvSustained
                )
            }
        }
        if (ev == OutdoorEvidence.STRONG || ev == OutdoorEvidence.MEDIUM) {
            // ★ 阶段2：拿到室外证据即确认 OUTDOOR，并清空验证退避
            markOutdoor(ev.name)
        }
    }

    /**
     * ★ 2026-12-10【第4条】STRONG/MEDIUM 之外的"真实移动"要求。
     *   速度阈值取 1.0 m/s（3.6km/h）：正常步行约 1.1~1.5m/s，
     *   若按建议的 2m/s 会把步行首点全部拒掉，故按实测取 1.0。
     * ★ 2026-12-11【修复B】删掉"gpsSessionMoved / windowMove≥25 单独成立"：
     *   室内多径一次 27~44 米的跳变就能同时满足这两条（15:56:29、18:16:15 实测）。
     * ★ 2026-12-12【规则3】删掉"首个 fix 距上次入库 ≥25m 且 hAcc<40"这条单帧规则：
     *   12-12 02:01:13、10:06:47 的室内 OUTDOOR 就是它放行的（缓存首帧与真实位置差 33~39 米）。
     *   现在只认：定位帧自带速度、连续多帧单调远离（sustainedMove）、
     *   或窗口内 ≥25m 且至少 2 个不同位置的帧且平均速度 ≤4m/s（锚点必须是 hAcc<25 的帧）。
     */
    private fun hasOutdoorMovementEvidence(
        location: Location, windowMoveM: Float, windowMoveSpeed: Float
    ): Boolean {
        if (location.hasSpeed() && location.speed > 1.0f) return true
        if (mvSustained) return true
        if (windowMoveM >= 25f && verifyStepCount >= 2 && windowMoveSpeed <= 4f) return true
        return false
    }

    /**
     * ★ 2026-12-11【修复B】连续远离判定：以固定锚点为基准，距离必须连续两次各增加 ≥5 米，
     *   且累计 ≥25 米，才算真实移动。单帧跳变（只增加一次）和折返（距离回落）都不算。
     *   锚点每 90 秒或 300 米重置，避免长距离行车后"永远满足"。
     */
    private fun updateMovementEvidence(location: Location, now: Long) {
        mvSustained = false
        val lat = location.latitude
        val lng = location.longitude
        if (mvAnchorAt <= 0L) {
            mvAnchorLat = lat
            mvAnchorLng = lng
            mvAnchorAt = now
            mvLastDist = 0f
            mvRiseStreak = 0
            return
        }
        val d = distanceMeters(mvAnchorLng, mvAnchorLat, lng, lat)
        if (d >= mvLastDist + 5f) {
            mvRiseStreak++
        } else if (d + 5f < mvLastDist) {
            mvRiseStreak = 0
        }
        mvLastDist = d
        val elapsed = now - mvAnchorAt
        if (mvRiseStreak >= 2 && d >= 25f && elapsed <= 90_000L) mvSustained = true
        if (elapsed > 90_000L || d > 300f) {
            mvAnchorLat = lat
            mvAnchorLng = lng
            mvAnchorAt = now
            mvLastDist = 0f
            mvRiseStreak = 0
        }
    }

    /** 记录本轮 GPS 会话是否产生过 ≥25m 位移（用于零产点会话统计） */
    private fun trackGpsSessionProgress(location: Location) {
        if (clientAccuracy != Criteria.ACCURACY_FINE) return
        val lat = location.latitude
        val lng = location.longitude
        if (!gpsSessionHadFix) {
            gpsSessionHadFix = true
            gpsSessionFirstFix = true
            gpsSessionMoved = false
            gpsSessionAnchorLat = lat
            gpsSessionAnchorLng = lng
            return
        }
        gpsSessionFirstFix = false
        val d = FloatArray(1)
        Location.distanceBetween(gpsSessionAnchorLat, gpsSessionAnchorLng, lat, lng, d)
        if (d[0] >= 25f) gpsSessionMoved = true
    }

    /** GPS 会话结束：只重置会话统计；零产点抑制已由三态状态机取代 */
    private fun finalizeGpsSession() {
        gpsSessionHadFix = false
        gpsSessionFirstFix = false
        gpsSessionMoved = false
    }

    /** 低精度期间任一 provider 位移 ≥50m ⇒ 作为"可能离楼"证据，立即开始一次 GPS 验证 */
    private fun maybeClearFruitlessSuppression(location: Location) {
        if (clientAccuracy == Criteria.ACCURACY_FINE) {
            lowMoveAnchorAt = 0L
            return
        }
        // ★ 2026-12-13 连着 Wi-Fi 时不开 GPS 验证
        if (onAnyWifi()) return
        // ★ 2026-12-08【方案2】只采信 hAcc<50 的帧；hAcc≥50（常见 550/601 兜底点）误差可达数百米，
        //   12-08 12:53:40 就是被 hAcc=550、109 米的假位移误触发。噪声帧直接忽略且不动锚点。
        if (location.accuracy >= LOW_DISPLACE_MIN_HACC) return
        val lat = location.latitude
        val lng = location.longitude
        if (lowMoveAnchorAt <= 0L) {
            lowMoveAnchorLat = lat
            lowMoveAnchorLng = lng
            lowMoveAnchorAt = System.currentTimeMillis()
            return
        }
        val d = FloatArray(1)
        Location.distanceBetween(lowMoveAnchorLat, lowMoveAnchorLng, lat, lng, d)
        if (d[0] < LOW_DISPLACE_TRIGGER_DIST_M) return
        lowMoveAnchorLat = lat
        lowMoveAnchorLng = lng
        lowMoveAnchorAt = System.currentTimeMillis()
        TrackDebugLog.event(
            "LOW_ACCURACY_DISPLACEMENT",
            "reason" to "DISPLACEMENT",
            "distM" to d[0],
            "hAcc" to location.accuracy
        )
        // ★ 阶段2：位移证据只触发"验证"，是否升 GPS 交由状态机决定；强证据可越过退避
        beginVerification("DISPLACEMENT", bypassBackoff = true)
    }

    private fun distanceMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Float {
        val d = FloatArray(1)
        Location.distanceBetween(lat1, lng1, lat2, lng2, d)
        return d[0]
    }

    /**
     * ★ 2026-12-09【M2】网络位移证据：低精度期间用网络点判断是否真的在移动。
     * ★ 2026-12-11【M2 放宽】原「3 个点、每段 ≥100m、首末 ≥400m」在真机上几乎不可能满足：
     *   12-11 19:33:56→19:35:47 只有 2 个网络点、相距 102 米；08:35:18→08:37:32 只有 2 个点、
     *   相距约 450 米。这两段车程起步都因此丢了 500~600 米轨迹（M2 全天 0 次触发）。
     *   现在改为「2 个点 + ≥100 米」即可，并区分两种用途：
     *   - 已是 OUTDOOR 但被「无位移降精度」降回低精度：直接用网络位移把 GPS 拉回来；
     *   - 非 OUTDOOR：触发一次验证窗口（不产生轨迹点）。
     *   仅当正在移动时才判断，限频 5 分钟；误判成本最多 30~40 秒 GPS。
     */
    private fun maybeProbeNetworkDisplacement(location: Location) {
        if (clientAccuracy == Criteria.ACCURACY_FINE) {
            netDispCount = 0
            return
        }
        // ★ 2026-12-13 连着 Wi-Fi 时不开 GPS（含 REUPGRADE 直接拉 GPS 的路径）
        if (onAnyWifi()) {
            netDispCount = 0
            return
        }
        if (location.accuracy <= 0f || location.accuracy > NET_DISPLACE_MAX_HACC) return
        // 静止时偶发的网络跳点不算位移，避免室内反复空转 GPS
        if (!cn.ppps.forwarder.relay.MotionDetector.isMoving()) {
            netDispCount = 0
            return
        }
        val now = System.currentTimeMillis()
        // 间隔过大 ⇒ 视为新的位移序列
        if (netDispCount > 0 && now - netDispAts[netDispCount - 1] > NET_DISPLACE_MAX_GAP_MS) {
            netDispCount = 0
        }
        if (netDispCount == 0) {
            netDispLats[0] = location.latitude
            netDispLngs[0] = location.longitude
            netDispAts[0] = now
            netDispCount = 1
            return
        }
        val d = distanceMeters(netDispLats[0], netDispLngs[0], location.latitude, location.longitude)
        // 异常跳点（>2 公里）⇒ 以当前点为新起点
        if (d > NET_DISPLACE_MAX_LEG_M) {
            netDispLats[0] = location.latitude
            netDispLngs[0] = location.longitude
            netDispAts[0] = now
            netDispCount = 1
            return
        }
        // 没到阈值就保留最老的锚点，让距离继续累积（网络点很稀疏，不能丢起点）
        if (d < NET_DISPLACE_MIN_DIST_M) return
        // 跨度超过 5 分钟 ⇒ 证据过期，重新起算
        if (now - netDispAts[0] > NET_DISPLACE_MAX_TOTAL_MS) {
            netDispLats[0] = location.latitude
            netDispLngs[0] = location.longitude
            netDispAts[0] = now
            netDispCount = 1
            return
        }
        if (now - lastNetDispProbeAt < NET_DISPLACE_RATE_MS) return
        val spanMs = now - netDispAts[0]
        if (locationState == LocationState.OUTDOOR) {
            // 已经确认室外，只是被「无位移」降成了低精度：网络位移说明车在动，立刻升回 GPS
            lastNetDispProbeAt = now
            forceGpsUntil = now + 90_000L
            downgradeStartedAt = 0L
            highAccuracyRetryMs = HIGH_ACCURACY_RETRY_MS
            TrackDebugLog.event(
                "NETWORK_DISPLACEMENT",
                "mode" to "REUPGRADE",
                "distM" to d,
                "spanMs" to spanMs,
                "hAcc" to location.accuracy
            )
            mainHandler.post {
                startLocationClient("NETWORK_DISPLACEMENT", force = true, forceHighAccuracy = true)
            }
            netDispCount = 0
            return
        }
        beginVerification("NETWORK_DISPLACEMENT", bypassBackoff = true)
        // 只有真正发起了窗口才消费限频与记录证据，避免被冷却拦截时误报
        if (locationState == LocationState.UNKNOWN && verifyTrigger == "NETWORK_DISPLACEMENT") {
            lastNetDispProbeAt = now
            TrackDebugLog.event(
                "NETWORK_DISPLACEMENT",
                "mode" to "VERIFY",
                "distM" to d,
                "spanMs" to spanMs,
                "hAcc" to location.accuracy,
                "windowMs" to VERIFY_WINDOW_MS
            )
        }
        netDispCount = 0
    }

    /**
     * ★ 2026-12-08【方案3】低精度下"运动传感器在动 + 网络坐标冻结 ≥2 分钟" ⇒ 主动开一次 GPS。
     *   覆盖 12-08 13:00~13:06 那种"连续移动、网络点不更新"的出发场景
     *   （位移升级没有证据、运动段探针又可能被抑制挡住）。
     *   限频 10 分钟（★ 2026-12-09【M3】由 5 分钟放宽），失败不再计入常规退避。
     */
    private fun maybeProbeStaleNetwork(location: Location) {
        if (clientAccuracy == Criteria.ACCURACY_FINE) {
            staleAnchorAt = 0L
            return
        }
        // ★ 2026-12-13 连着 Wi-Fi 时不开 GPS 验证
        if (onAnyWifi()) return
        val lat = location.latitude
        val lng = location.longitude
        if (staleAnchorAt <= 0L) {
            staleAnchorLat = lat
            staleAnchorLng = lng
            staleAnchorAt = System.currentTimeMillis()
            return
        }
        val d = FloatArray(1)
        Location.distanceBetween(staleAnchorLat, staleAnchorLng, lat, lng, d)
        // 坐标抖动容忍 30 米；超过说明网络在更新，交给正常的位移升级逻辑
        if (d[0] > 30f) {
            staleAnchorLat = lat
            staleAnchorLng = lng
            staleAnchorAt = System.currentTimeMillis()
            return
        }
        val now = System.currentTimeMillis()
        val staleMs = now - staleAnchorAt
        if (staleMs < STALE_NETWORK_MS) return
        if (now - lastStaleProbeAt < STALE_PROBE_RATE_MS) return
        if (!cn.ppps.forwarder.relay.MotionDetector.isMoving()) return
        lastStaleProbeAt = now
        TrackDebugLog.event(
            "GPS_STALE_NETWORK_PROBE",
            "staleMs" to staleMs,
            "distM" to d[0],
            "hAcc" to location.accuracy,
            "windowMs" to VERIFY_WINDOW_MS,
            "lat" to lat,
            "lng" to lng
        )
        Log.w(TAG, "网络坐标 ${staleMs}ms 未变化且仍在运动，开始 GPS 验证 ${VERIFY_WINDOW_MS / 1000} 秒")
        // ★ 阶段2：网络冻结只触发验证窗口，由状态机决定是否确认室外；强证据可越过退避
        beginVerification("STALE_NETWORK", bypassBackoff = true)
    }

    // ==================== ★ 2026-12-08【阶段2】三态状态机 ====================

    /**
     * ★ 2026-12-09【M1】运动态周期性验证。
     *   非 OUTDOOR 且传感器仍在运动时，按 2→3 分钟间隔（上限 3 分钟）发起一次 30 秒 GPS 验证，
     *   不受常规 1/3/10/30 分钟退避限制。用于覆盖"室内久坐后临时出门"：
     *   12-09 17:20~17:44 的 112 次 ACC 唤醒全部被退避跳过，两段车程零记录。
     *   返回 true 表示已成功发起验证窗口。
     */
    private fun maybeStartMotionVerification(source: String, now: Long): Boolean {
        if (locationState == LocationState.OUTDOOR) return false
        if (!cn.ppps.forwarder.relay.MotionDetector.isMoving()) return false
        // ★ 2026-12-10【第2条】静止 ≥3 分钟后再运动 ⇒ 视为新的出发：
        //   间隔档位复位并允许立即验证（仍受 90 秒最小间隔与每小时 8 次配额约束）。
        if (lastMotionWakeSeenAt > 0L && now - lastMotionWakeSeenAt >= MOTION_VERIFY_IDLE_RESET_MS) {
            motionVerifyGapIndex = 0
            lastMotionVerifyAt = 0L
        }
        lastMotionWakeSeenAt = now
        // 任意两次验证至少间隔 90 秒，避免连续唤醒造成背靠背空转
        if (lastAnyVerifyStartedAt > 0L &&
            now - lastAnyVerifyStartedAt < MOTION_VERIFY_MIN_ANY_GAP_MS
        ) return false
        if (lastMotionVerifyAt > 0L &&
            now - lastMotionVerifyAt < MOTION_VERIFY_GAPS_MS[motionVerifyGapIndex]
        ) return false
        if (motionVerifyHourStart <= 0L || now - motionVerifyHourStart >= 3_600_000L) {
            motionVerifyHourStart = now
            motionVerifyCountHour = 0
        }
        if (motionVerifyCountHour >= MOTION_VERIFY_MAX_PER_HOUR) return false
        // GPS 已经在跑就不需要再验证
        if (App.LocationClient.isStarted() && clientAccuracy == Criteria.ACCURACY_FINE) return false
        beginVerification("MOTION_BREAK", bypassBackoff = true, windowMs = MOTION_VERIFY_WINDOW_MS)
        if (locationState == LocationState.UNKNOWN && verifyTrigger == "MOTION_BREAK" &&
            now < verifyDeadlineAt
        ) {
            lastMotionVerifyAt = now
            motionVerifyCountHour++
            return true
        }
        return false
    }

    /**
     * ★ 2026-12-13【连 Wi-Fi 关 GPS】连着任意 Wi-Fi 期间的状态处理：
     *   强制 INDOOR（不确认室外、不开 GPS 验证窗口），若 GPS 还开着就降回低精度。
     *   离开 Wi-Fi 后 nextVerifyAt=0，下一次运动可立即验证，恢复正常追踪。
     */
    private fun applyOnWifiSuppression(now: Long) {
        if (locationState != LocationState.INDOOR) {
            locationState = LocationState.INDOOR
            verifyStartedAt = 0L
            verifyDeadlineAt = 0L
            verifyTrigger = ""
            verifyAnchorSet = false
            forceGpsUntil = 0L
            nextVerifyAt = 0L
            TrackDebugLog.event(
                "LOC_STATE_INDOOR",
                "reason" to "ON_WIFI",
                "bssid" to (cn.ppps.forwarder.relay.LocationTrackStore.wifiSnapshot(this).bssid ?: "-"),
                "outdoorAgeMs" to if (outdoorConfirmedAt > 0L) (now - outdoorConfirmedAt) else -1L
            )
        }
        if (App.LocationClient.isStarted() && clientAccuracy == Criteria.ACCURACY_FINE) {
            mainHandler.post {
                startLocationClient("ON_WIFI_DOWNGRADE", force = true)
            }
        }
    }

    /** 30 秒巡检/每帧回调调用：处理验证超时与 OUTDOOR 状态过期 */
    private fun tickStateMachine() {
        val now = System.currentTimeMillis()
        // ★ 2026-12-13 连着任意 Wi-Fi 时强制关 GPS、不跑常规状态流转（见 applyOnWifiSuppression）
        if (onAnyWifi()) {
            applyOnWifiSuppression(now)
            return
        }
        finishVerificationIfExpired(now)
        if (locationState == LocationState.OUTDOOR && outdoorConfirmedAt > 0L &&
            now - outdoorConfirmedAt > OUTDOOR_TTL_MS
        ) {
            locationState = LocationState.INDOOR
            verifyFailStreak = 0
            // 室外证据过期后，下一次运动应立即验证一次，不必等退避
            nextVerifyAt = 0L
            TrackDebugLog.event(
                "LOC_STATE_INDOOR",
                "reason" to "OUTDOOR_TTL",
                "outdoorAgeMs" to (now - outdoorConfirmedAt)
            )
        }
    }

    /** 是否已到允许开始验证的时刻（窗口去重 + 失败退避） */
    private fun verificationDue(now: Long): Boolean {
        if (locationState == LocationState.OUTDOOR) return false
        if (locationState == LocationState.UNKNOWN && now < verifyDeadlineAt) return false
        return now >= nextVerifyAt
    }

    /** 开始一次 GPS 验证窗口（默认 40 秒；运动验证 30 秒。bypassBackoff 用于位移/冻结等强证据） */
    private fun beginVerification(
        reason: String,
        bypassBackoff: Boolean = false,
        windowMs: Long = VERIFY_WINDOW_MS
    ) {
        if (!isRunning || !SettingUtils.enableLocation) return
        // ★ 2026-12-13 连着任意 Wi-Fi 时不发起 GPS 验证窗口（M1/M2/M3/位移/冻结 全部拦住）
        if (onAnyWifi()) {
            TrackDebugLog.event("LOC_VERIFY_SKIPPED", "reason" to reason, "detail" to "ON_WIFI")
            return
        }
        val now = System.currentTimeMillis()
        if (locationState == LocationState.OUTDOOR) return
        if (locationState == LocationState.UNKNOWN && now < verifyDeadlineAt) return
        if (now < strongCooldownUntil) {
            TrackDebugLog.event(
                "LOC_VERIFY_SKIPPED",
                "reason" to reason,
                "detail" to "STRONG_COOLDOWN",
                "remainMs" to (strongCooldownUntil - now)
            )
            return
        }
        if (!bypassBackoff && now < nextVerifyAt) {
            TrackDebugLog.event(
                "LOC_VERIFY_SKIPPED",
                "reason" to reason,
                "remainMs" to (nextVerifyAt - now),
                "failStreak" to verifyFailStreak
            )
            return
        }
        locationState = LocationState.UNKNOWN
        verifyStartedAt = now
        verifyTrigger = reason
        verifyDeadlineAt = now + windowMs
        verifyAnchorSet = false
        verifyAnchorAcc = 0f
        verifyStepCount = 0
        // ★ 2026-12-11【修复B】验证窗口内重新积累"连续远离"证据，避免拿窗口外的旧帧凑数
        mvAnchorAt = 0L
        mvLastDist = 0f
        mvRiseStreak = 0
        mvSustained = false
        lastAnyVerifyStartedAt = now
        forceGpsUntil = verifyDeadlineAt
        lastMotionWakeStartAt = now
        TrackDebugLog.event(
            "LOC_VERIFY_START",
            "reason" to reason,
            "failStreak" to verifyFailStreak,
            "windowMs" to windowMs,
            "screenOn" to isScreenOn()
        )
        mainHandler.post {
            startLocationClient("VERIFY_$reason", force = true, forceHighAccuracy = true)
        }
    }

    /** 强证据来源（冻结/位移）：失败只影响自身限频，不推高常规退避 */
    private fun isStrongTrigger(reason: String): Boolean =
        reason == "STALE_NETWORK" || reason == "DISPLACEMENT" || reason == "NETWORK_DISPLACEMENT"

    /**
     * 窗口内没拿到 STRONG/MEDIUM 证据 ⇒ 判 INDOOR。
     * ★ 2026-12-09【M3】预算分离：
     *   - 常规来源（ACC/静默巡检）：verifyFailStreak++，按 1/3/10/30 分钟退避（不变）；
     *   - 强证据来源（STALE_NETWORK/DISPLACEMENT）：不递增 failStreak、不改既有退避计划，
     *     只保证至少 60 秒冷却。12-09 室内 6 次冻结探针把 failStreak 推到 8（30 分钟）就是
     *     因为两者共用了同一个失败预算。
     * ★ 2026-12-09【M1】MOTION_BREAK 失败：只递增自己的间隔档位（2→5→10→15 分钟），
     *   同样不触碰常规退避。
     */
    private fun finishVerificationIfExpired(now: Long) {
        if (locationState != LocationState.UNKNOWN) return
        if (verifyStartedAt <= 0L) return
        if (now < verifyDeadlineAt) return
        val motionTrigger = verifyTrigger == "MOTION_BREAK"
        // ★★★ 2026-12-22【刚起步保护】12-22 08:29:17 刚确认运动、08:29:48 拿到首点，08:29:57 就
        //   VERIFY_TIMEOUT 判 INDOOR → GPS 关掉 60 秒，08:29:48→08:31:43 空档 115 秒。
        //   出门前几十秒本来就常常还看不到强证据，改判 UNKNOWN 并保持 90 秒 GPS 继续观测。
        val latchedAgeMs = cn.ppps.forwarder.relay.MotionDetector.latchedAgeMs()
        val departTrigger = !motionTrigger && latchedAgeMs <= DEPARTURE_GRACE_MS
        // ★★★ 2026-12-16【运动中不再判 INDOOR】12-16 17:21:28 VERIFY_TIMEOUT_MOTION 直接判 INDOOR
        //   后，随后的长退避让 GPS 整整 3 分半没开（17:21:26→17:24:56 丢了 157 米）。
        //   运动中本来就无法确认"室内稳定态"，改判 UNKNOWN，并保持 90 秒 GPS 继续观测。
        locationState = if (motionTrigger || departTrigger) LocationState.UNKNOWN else LocationState.INDOOR
        forceGpsUntil = if (motionTrigger || departTrigger) now + STUCK_FORCE_GPS_MS else 0L
        if (motionTrigger || departTrigger) {
            // 清掉已到期的验证窗口，避免下一次帧回调再次走进本函数
            verifyStartedAt = 0L
            verifyDeadlineAt = 0L
        }
        if (motionTrigger) {
            if (motionVerifyGapIndex < MOTION_VERIFY_GAPS_MS.size - 1) motionVerifyGapIndex++
            lastMotionVerifyAt = now
            if (nextVerifyAt < now + VERIFY_MIN_COOLDOWN_MS) {
                nextVerifyAt = now + VERIFY_MIN_COOLDOWN_MS
            }
            strongCooldownUntil = now + VERIFY_MIN_COOLDOWN_MS
            TrackDebugLog.event(
                "LOC_STATE_UNKNOWN",
                "reason" to "VERIFY_TIMEOUT_MOTION",
                "gapIndex" to motionVerifyGapIndex,
                "nextMotionInMs" to MOTION_VERIFY_GAPS_MS[motionVerifyGapIndex],
                "failStreak" to verifyFailStreak,
                "forceGpsMs" to STUCK_FORCE_GPS_MS
            )
        } else if (departTrigger) {
            // 刚起步：不推高退避，只做最短冷却，让 GPS 继续观测
            if (nextVerifyAt < now + VERIFY_MIN_COOLDOWN_MS) {
                nextVerifyAt = now + VERIFY_MIN_COOLDOWN_MS
            }
            strongCooldownUntil = now + VERIFY_MIN_COOLDOWN_MS
            TrackDebugLog.event(
                "LOC_STATE_UNKNOWN",
                "reason" to "VERIFY_TIMEOUT_DEPARTURE",
                "latchedAgeMs" to latchedAgeMs,
                "failStreak" to verifyFailStreak,
                "nextVerifyInMs" to (nextVerifyAt - now),
                "forceGpsMs" to STUCK_FORCE_GPS_MS
            )
        } else if (isStrongTrigger(verifyTrigger)) {
            if (nextVerifyAt < now + VERIFY_MIN_COOLDOWN_MS) {
                nextVerifyAt = now + VERIFY_MIN_COOLDOWN_MS
            }
            strongCooldownUntil = now + VERIFY_MIN_COOLDOWN_MS
            TrackDebugLog.event(
                "LOC_STATE_INDOOR",
                "reason" to "VERIFY_TIMEOUT_STRONG",
                "trigger" to verifyTrigger,
                "failStreak" to verifyFailStreak,
                "nextVerifyInMs" to (nextVerifyAt - now)
            )
        } else {
            verifyFailStreak++
            val idx = Math.min(verifyFailStreak - 1, VERIFY_BACKOFF_MS.size - 1)
            nextVerifyAt = now + VERIFY_BACKOFF_MS[idx]
            // ★★★ 2026-12-17【日志如实打印】先套用分级上限再打日志：旧代码打印的是上限前的
            //   原始退避（如 nextVerifyInMs=1800000），实际已被压到 180000，看日志会误判。
            val capMs = if (motionTrigger) VERIFY_MAX_BACKOFF_MOTION_MS else VERIFY_MAX_BACKOFF_INDOOR_MS
            if (nextVerifyAt > now + capMs) nextVerifyAt = now + capMs
            TrackDebugLog.event(
                "LOC_STATE_INDOOR",
                "reason" to "VERIFY_TIMEOUT",
                "failStreak" to verifyFailStreak,
                "nextVerifyInMs" to (nextVerifyAt - now)
            )
        }
        // ★ 2026-12-17 分级上限已在分支内应用；这里只兜底强证据分支，避免 nextVerifyAt 过长
        val capMs = if (motionTrigger) VERIFY_MAX_BACKOFF_MOTION_MS else VERIFY_MAX_BACKOFF_INDOOR_MS
        if (nextVerifyAt > now + capMs) nextVerifyAt = now + capMs
        if (App.LocationClient.isStarted()) {
            mainHandler.post {
                startLocationClient("VERIFY_TIMEOUT_LOW_POWER", force = true)
            }
        }
    }

    /** 确认室外：清零退避；后续由 highAccuracyActive() 按运动状态决定 GPS 开关 */
    private fun markOutdoor(evidence: String) {
        outdoorConfirmedAt = System.currentTimeMillis()
        if (locationState == LocationState.OUTDOOR) return
        locationState = LocationState.OUTDOOR
        verifyFailStreak = 0
        nextVerifyAt = 0L
        strongCooldownUntil = 0L
        verifyTrigger = ""
        // ★ M1：确认室外后运动验证间隔复位，下次室内唤醒重新从 2 分钟开始
        motionVerifyGapIndex = 0
        lastMotionVerifyAt = 0L
        motionVerifyCountHour = 0
        motionVerifyHourStart = 0L
        // ★ M2：网络位移序列复位，避免把跨状态的点拼成一条证据
        netDispCount = 0
        TrackDebugLog.event(
            "LOC_STATE_OUTDOOR",
            "evidence" to evidence,
            "verifyWindowMs" to if (verifyStartedAt > 0L)
                (System.currentTimeMillis() - verifyStartedAt) else -1L
        )
    }

    /** ★ 2026-12-13【连 Wi-Fi 关 GPS】当前是否连着任意 Wi-Fi。
     *  ★ 2026-12-14：要求 BSSID 且 RSSI 均有效，排除过渡态（RSSI=-127）误关 GPS。 */
    private fun onAnyWifi(): Boolean =
        cn.ppps.forwarder.relay.LocationTrackStore.isConnectedToWifi(this)

    private fun highAccuracyActive(): Boolean {
        // ★ 2026-12-13 连着任意 Wi-Fi 期间一律不开 GPS（运动传感器误报也不开）
        if (onAnyWifi()) return false
        // ★ 2026-12-01 卡死自愈后的 5 分钟内强制保持 GPS，避免刚重启又被降回 network
        if (System.currentTimeMillis() < forceGpsUntil) return true
        // ★ 阶段2：INDOOR 状态一律不开 GPS（验证窗口通过 forceGpsUntil 放行）
        if (locationState == LocationState.INDOOR) return false
        if (!SettingUtils.locationMovingHighAccuracy) return false
        val md = cn.ppps.forwarder.relay.MotionDetector
        if (!md.isMoving()) {
            downgradeStartedAt = 0L
            return false
        }
        if (!md.isMovingWithoutDisplacement(MOVING_NO_DISPLACE_DOWNGRADE_MS)) {
            downgradeStartedAt = 0L
            // 真实位移已发生：退避复位，下一次无位移再从头 3 分钟开始
            highAccuracyRetryMs = HIGH_ACCURACY_RETRY_MS
            return true
        }
        val now = System.currentTimeMillis()
        // ★★★ 2026-12-16【起步低速保护】低速爬行/堵车时单帧位移只有 2~5 米，永远够不到 25 米
        //   判重阈值，isMovingWithoutDisplacement 会误判"原地活动"。这里按最近 5 分钟累计位移
        //   兜底：累计 ≥40 米即认定在真实移动，不降精度。
        if (recentNetMoveM(now) >= SLOW_MOVE_SUM_M) {
            downgradeStartedAt = 0L
            return true
        }
        // 只有连续多帧"GPS 有效且 speed≈0"才承认是原地活动，单帧不降精度
        if (stillGpsFrames < STILL_GPS_FRAMES_TO_DOWNGRADE) {
            downgradeStartedAt = 0L
            return true
        }
        if (downgradeStartedAt <= 0L) downgradeStartedAt = now
        // ★ 降精度已持续当前退避间隔：重新开一轮 GPS 观察窗口，并把间隔翻倍（上限 30 分钟）。
        //   若人确实走动了，2 分钟内会拿到 ≥25 米位移并通过 noteLocationMoved 复位退避。
        val retryMs = highAccuracyRetryMs
        if (now - downgradeStartedAt >= retryMs) {
            md.restartDisplacementWindow()
            downgradeStartedAt = 0L
            highAccuracyRetryMs = Math.min(highAccuracyRetryMs * 2, HIGH_ACCURACY_RETRY_MAX_MS)
            return true
        }
        return false
    }

    private fun effectiveAccuracy(): Int =
        if (highAccuracyActive()) Criteria.ACCURACY_FINE else SettingUtils.locationAccuracy

    private fun startLocationClient(reason: String, force: Boolean = false, forceHighAccuracy: Boolean = false) {
        val migrated = SettingUtils.migrateLowPowerLocationDefaults()
        if (migrated != null) {
            TrackDebugLog.event("LOW_POWER_MIGRATION", "changes" to migrated)
            Log.i(TAG, "★ 低耗定位配置迁移: $migrated")
        }
        if (!SettingUtils.enableLocation) return
        if (!LocationUtils.isLocationEnabled(App.context) || !LocationUtils.hasLocationCapability(App.context)) {
            Log.w(TAG, "onException: GPS未开启")
            TrackDebugLog.event("LOCATION_START_SKIPPED", "reason" to reason, "detail" to "LOCATION_DISABLED")
            return
        }
        val wasStarted = App.LocationClient.isStarted()
        if (wasStarted) {
            if (!force) {
                TrackDebugLog.event("LOCATION_START_SKIPPED", "reason" to reason, "detail" to "ALREADY_STARTED")
                return
            }
            App.LocationClient.stopLocation()
            finalizeGpsSession()
            clientAccuracy = -1
        }
        try {
            val denseMigrated = SettingUtils.migrateTrackIntervalDenser()
            if (denseMigrated != null) {
                TrackDebugLog.event("TRACK_INTERVAL_MIGRATION", "changes" to denseMigrated)
                Log.i(TAG, "★ 轨迹采样间隔加密迁移: $denseMigrated")
            }
            val moving = cn.ppps.forwarder.relay.MotionDetector.isMoving()
            // ★ 2026-11-22 方案C：运动中但连续 2 分钟没有 25 米位移 ⇒ 视为原地活动，不开 GPS。
            // ★ 2026-12-01 卡死自愈需要"强制 GPS"，否则重启后仍沿用低精度（真机 08:18:12 就是这样白重启）。
            val highAccuracy = highAccuracyActive() ||
                    (forceHighAccuracy && SettingUtils.locationMovingHighAccuracy)
            val noDisplace = moving && !highAccuracy && SettingUtils.locationMovingHighAccuracy
            val accuracy = if (highAccuracy) Criteria.ACCURACY_FINE else SettingUtils.locationAccuracy
            // ★★★ 2026-11-19【让GPS真正生效】：底层 com.github.pppscn:location 用
            //   locationManager.getBestProvider(criteria, enabledOnly=true) 只注册【单个】provider。
            //   之前 criteria 是 accuracy=FINE 但仍带 POWER_LOW + costAllowed=false（库默认），
            //   getBestProvider 会判定 GPS「高耗电/付费、不满足条件」而排除，永远只返回 network ⇒
            //   全程 provider=network、hAcc 数百米、轨迹被 HACC_TOO_LARGE 丢弃（开车没轨迹根因）。
            //   方案A：运动态且允许高精度时，放开为 POWER_HIGH + costAllowed=true，让 GPS 入选；
            //   静止态维持原低耗配置（POWER_LOW + costAllowed=false，仍选 network 省电）。
            //   option 对象是复用的，两个字段每次都显式写，避免运动→静止后 cost 残留。
            val power = if (highAccuracy) Criteria.POWER_HIGH else SettingUtils.locationPowerRequirement
            val costAllowed = highAccuracy
            // ★★★ 2026-11-20【运动态强制 GPS + 加密回调，解决"拉直线"】：
            //   实测方案A（FINE+HIGH+cost=true）在华为上 getBestProvider 仍返回 network、GPS 从未被请求；
            //   network 基站定位只在基站切换时更新、不连续，叠加 minTime=30s 使点位更稀，
            //   地图上稀疏点被连成直线、弯道全丢。这里运动态直接 setProvider("gps") 绕过
            //   getBestProvider 强制卫星定位，并把回调间隔降到 5 秒；静止态传 null 走 getBestProvider
            //   （仍选 network 省电）且维持低耗间隔。库 setProvider 参数为 @Nullable，可传 null。
            val provider = if (highAccuracy) LocationManager.GPS_PROVIDER else null
            val minTime = if (highAccuracy) MOTION_MIN_TIME_MS else SettingUtils.locationMinInterval
            val locationOption = App.LocationClient.getLocationOption()
                .setAccuracy(accuracy)
                .setPowerRequirement(power)
                .setCostAllowed(costAllowed)
                .setProvider(provider)
                .setMinTime(minTime)
                .setMinDistance(SettingUtils.locationMinDistance)
                .setOnceLocation(false)
                .setLastKnownLocation(false)
            App.LocationClient.setLocationOption(locationOption)
            App.LocationClient.startLocation()
            clientAccuracy = accuracy
            lastAccuracyChangeAt = System.currentTimeMillis()
            // ★ 2026-12-28 无回调看门狗从"本次启动时刻"开始计时，给新会话 120 秒搜星时间
            lastLocationCallbackAt = System.currentTimeMillis()
            // ★★★ 2026-11-28【BUG C】每次启动（冷启动 + 精度切换重启）都开 20 秒热身期：
            //   期间只接受 hAcc<50m 的点，挡住重启瞬间的缓存帧与 hAcc=100 的坏首点。
            cn.ppps.forwarder.relay.LocationTrackStore.onClientStarted()
            // ★★★ 2026-11-28【BUG B】排 Doze 后备闹钟（每次启动重排，运动期间不会触发）
            scheduleIdleAlarm()
            TrackDebugLog.event(
                "LOCATION_START",
                "reason" to reason,
                "accuracy" to accuracy,
                "baseAccuracy" to SettingUtils.locationAccuracy,
                "movingHighAccuracy" to SettingUtils.locationMovingHighAccuracy,
                "moving" to moving,
                "highAccuracy" to highAccuracy,
                "noDisplace" to noDisplace,
                "power" to power,
                "costAllowed" to costAllowed,
                "provider" to (provider ?: "auto"),
                "minTimeMs" to minTime,
                "minDistanceM" to SettingUtils.locationMinDistance,
                "screenOn" to isScreenOn()
            )
        } catch (e: Exception) {
            Log.e(TAG, "startLocationClient: ${e.message}")
            TrackDebugLog.event("LOCATION_START_ERROR", "reason" to reason, "error" to e.message)
        }
    }

    private fun restartLocation(reason: String = "RESTART") {
        startLocationClient(reason, force = true)
    }

    private fun isScreenOn(): Boolean {
        return try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.isInteractive == true
        } catch (_: Exception) {
            true
        }
    }

    private fun writeHeartbeat() {
        val cache = HttpServerUtils.apiLocationCache
        val wifiSnap = cn.ppps.forwarder.relay.LocationTrackStore.wifiSnapshot(this)
        cn.ppps.forwarder.relay.LocationTrackStore.noteLearnedBssid(this, wifiSnap.bssid)
        TrackDebugLog.event(
            "HEARTBEAT",
            "serviceRunning" to isRunning,
            "clientStarted" to App.LocationClient.isStarted(),
            "clientAccuracy" to clientAccuracy,
            "targetAccuracy" to effectiveAccuracy(),
            "moving" to cn.ppps.forwarder.relay.MotionDetector.isMoving(),
            "motionSensor" to cn.ppps.forwarder.relay.MotionDetector.isSensorAvailable(),
            "motionAgeMs" to if (cn.ppps.forwarder.relay.MotionDetector.lastMotionAtMs() <= 0L) -1L
                             else System.currentTimeMillis() - cn.ppps.forwarder.relay.MotionDetector.lastMotionAtMs(),
            "screenOn" to isScreenOn(),
            "cacheLng" to cache.longitude,
            "cacheLat" to cache.latitude,
            "cacheTime" to cache.time,
            "trackPoints" to cn.ppps.forwarder.relay.LocationTrackStore.count(this),
            "wifiSsid" to (wifiSnap.ssid ?: "-"),
            "wifiRssi" to wifiSnap.rssi,
            "wifiBssid" to (wifiSnap.bssid ?: "-"),
            "onWifi" to (wifiSnap.bssid != null),
            "homeWifi" to cn.ppps.forwarder.relay.LocationTrackStore.isOnHomeWifi(this)
        )
    }

    /**
     * ★ 2026-12-13【连 Wi-Fi 关 GPS】Wi-Fi 连接/断开变化回调（由 wifiStateReceiver 触发）。
     *   连上新 Wi-Fi → tickStateMachine 走 applyOnWifiSuppression 关 GPS；
     *   断开 Wi-Fi → 若正在运动立即发起验证，否则拉低精度网络重新感知，确保离家后尽快恢复记录。
     */
    private fun onWifiStateChanged() {
        if (!isRunning || !SettingUtils.enableLocation) return
        tickStateMachine()
        if (onAnyWifi()) return
        if (locationState != LocationState.OUTDOOR) {
            if (cn.ppps.forwarder.relay.MotionDetector.isMoving()) {
                beginVerification("WIFI_DISCONNECT")
            } else if (!App.LocationClient.isStarted()) {
                startLocationClient("WIFI_DISCONNECT", force = true)
            }
        }
    }

    private fun handleLocationStatusChanged() {
        //处理状态变化
        if (LocationUtils.isLocationEnabled(App.context) && LocationUtils.hasLocationCapability(App.context)) {
            //已启用
            Log.d(TAG, "handleLocationStatusChanged: 已启用")
            if (SettingUtils.enableLocation && !App.LocationClient.isStarted()) {
                startLocationClient("PROVIDER_ENABLED", force = false)
            }
        } else {
            //已停用
            Log.d(TAG, "handleLocationStatusChanged: 已停用")
            if (SettingUtils.enableLocation && App.LocationClient.isStarted()) {
                App.LocationClient.stopLocation()
                clientAccuracy = -1
                TrackDebugLog.event("LOCATION_STOP_PROVIDER_DISABLED", "screenOn" to isScreenOn())
            }
        }
    }

}

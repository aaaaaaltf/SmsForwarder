package cn.ppps.forwarder.relay

import android.content.Context
import android.location.Location
import android.util.Log
import cn.ppps.forwarder.utils.SettingUtils
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.locks.ReentrantLock

/**
 * 位置轨迹存储（★ 2026-11-16 全新设计：运动/静止状态机）
 *
 * 采集规则：
 * - 静止状态：完全不采集（不写盘），由 [MotionDetector] 依据加速度计 / trigger sensor 判定。
 * - 运动状态：按控制端下发的间隔采样（10/20/30/60/120/300 秒，默认 20 秒）。
 * - 位移判重：上一条位置位移小于 [MIN_MOVE_METERS] 时不记录，避免 GPS 抖动产生垃圾点。
 * - 精度过滤：hAcc ≥ MAX_HACC_METERS 的粗定位点不记录；hAcc < 0（未知精度）单独拒绝（2026-11-21）。
 * - ★2026-11-18「移动即记录」：加速度判不出匀速行车/手持稳定，故用"与上次记录点的实际位移"
 *   反向续期 MotionDetector（noteLocationMoved）：位移超过判重阈值即视为移动，既让本点可记录，
 *   也防止 LocationService 在 60s 后误判静止停掉定位 SDK。GPS 静止漂移 < MIN_MOVE_METERS 不误触发。
 * - 决策日志：每次回调的触发/拒绝原因写入 TrackDebugLog 专用文件；日志翻页保留最近 4 份。
 *
 * 其它约束（保持不变）：
 * - 文件位于 App 私有目录 files/location_track.jsonl，每行一条 JSON，追加写。
 * - 只保留最近 6 个月（180 天），超期在下一次整理时丢弃；[MAX_LINES] 为异常高频兜底。
 * - 坐标为定位 SDK 原始坐标（WGS-84），控制端绘制高德地图时做 WGS-84 -> GCJ-02 转换。
 * - 进程重启后从文件末行恢复"上一次位置/时间"，避免重启即重复记录同一个点。
 */
object LocationTrackStore {
    private const val TAG = "LocationTrack"
    private const val FILE_NAME = "location_track.jsonl"

    /**
     * 采集间隔可选档位（秒），与手机控制端历史轨迹页下拉选项一一对应：
     * 10 / 20 / 30 / 60 / 120 / 300 秒（即 10 秒 ~ 5 分钟）。仅在运动状态生效。
     */
    val TRACK_INTERVAL_SECONDS: IntArray = intArrayOf(10, 20, 30, 60, 120, 300)

    /** 默认采集间隔：10 秒（2026-11-20 由 20 秒改：20秒点在移动中会拉直线） */
    const val DEFAULT_INTERVAL_SEC = 10

    /** 校验并纠正配置：不在可选档位内时退回默认 10 秒 */
    fun normalizeIntervalSec(sec: Int): Int =
        if (sec in TRACK_INTERVAL_SECONDS) sec else DEFAULT_INTERVAL_SEC

    /**
     * ★ 2026-12-07 按实时速度动态调整采样间隔（仅在用户设置为 ≤10 秒时启用）。
     * ★ 2026-12-17 简化为三档：≥15km/h→3s、5~15km/h→5s、<5km/h→10s。
     *   最密 3 秒（SDK 高精度请求间隔同为 3 秒），每分钟最多 20 点。
     */
    /**
     * ★ 2026-12-18【preciseMoving 净位移】记录本帧 GPS 位置进最近 30 秒窗口，返回当前帧与
     *   窗口内任一帧的最大距离（净位移，米）。用"净位移"而不是逐帧步长累加：室内 1~3m 漂移
     *   来回抖动，累加能到 60m+，但离锚点的最大距离始终 ≤25m，不会误判成移动。
     */
    /** ★ 2026-12-19 preciseMoving 判定所需的窗口统计 */
    private class NetMoveInfo(val meters: Double, val farFrames: Int, val moved10sM: Double)

    private fun notePreciseFixAndGetNetMove(now: Long, lat: Double, lng: Double,
                                           hAcc: Float, provider: String?): NetMoveInfo {
        val isGps = provider == null || !provider.equals("network", ignoreCase = true)
        while (preciseFixWindow.isNotEmpty() &&
            now - preciseFixWindow.peekFirst()!![0].toLong() > PRECISE_NET_WINDOW_MS
        ) {
            preciseFixWindow.removeFirst()
        }
        var net = 0.0
        var farFrames = 0
        var moved10s = 0.0
        if (isGps && hAcc < 50f) {
            if (preciseFixWindow.isNotEmpty()) {
                val anchor = preciseFixWindow.peekFirst()!!
                // ① 锚点净位移 + 离锚点 ≥8m 的帧数（含当前帧）
                for (s in preciseFixWindow) {
                    val d = distanceMeters(anchor[2], anchor[1], s[2].toDouble(), s[1])
                    if (d > net) net = d
                    if (d >= PRECISE_NET_ANCHOR_M) farFrames++
                }
                val dCur = distanceMeters(anchor[2], anchor[1], lat, lng)
                if (dCur > net) net = dCur
                if (dCur >= PRECISE_NET_ANCHOR_M) farFrames++
                // ② 最近 10 秒相对当前帧的最大距离（Wi-Fi 闸门解除条件）
                for (s in preciseFixWindow) {
                    if (now - s[0].toLong() <= WIFI_GATE_MOVE10_MS) {
                        val d = distanceMeters(s[2], s[1], lat, lng)
                        if (d > moved10s) moved10s = d
                    }
                }
            }
            preciseFixWindow.addLast(doubleArrayOf(now.toDouble(), lng, lat))
            if (preciseFixWindow.size > 30) preciseFixWindow.removeFirst()
        }
        return NetMoveInfo(net, farFrames, moved10s)
    }

    private fun dynamicIntervalMs(speedKmh: Double): Long = when {
        // ★★★ 2026-12-17【速度分档采样】简化为三档：驾车/快速骑行 ≥15km/h→3s；骑行/慢速行驶
        //   5~15km/h→5s；步行 <5km/h→10s。原 7/8/15 秒多档在 12-17 实测中既没有减少多少电量
        //   （真正费电的是室内验证/重启空转），反而让慢速段点位过稀、转弯细节丢失。
        speedKmh >= 15.0 -> 3_000L
        speedKmh >= 5.0 -> 5_000L
        else -> 10_000L
    }

    /** 判重阈值（米）：小于该位移视为"位置未变化"，不记录 */
    private const val MIN_MOVE_METERS = 25.0

    /**
     * 精度阈值（米）：hAcc ≥ 该值的粗定位点直接拒绝（2026-11-17，2026-11-21 由 > 改为 ≥）。
     * 华为实测中 SDK 会返回 hAcc 恰好 500.0、坐标恒定的兜底点，用 > 会把它放行并污染轨迹。
     * 2026-11-25 由 500 收紧到 200；2026-11-28 再收紧到 60：
     *   ★【BUG A】实测手机静止时会在两个相距 60.7m 的坐标间来回跳，其中一端 hAcc=100。
     *   只要噪声 >25m 就会被"判重"放行、还会通过 noteLocationMoved 反向续期"运动"状态，
     *   形成"漂移自持"（GPS 反复开、假轨迹）。
     *   ★ 2026-11-30 起改为按来源/运动状态分级（见 onLocation 中的 maxHacc），
     *   常量仅保留作为"静止 GPS"的基准值。
     */
    const val MAX_HACC_METERS = 60.0f

    /** 静止 GPS 点的精度上限（米）。 */
    private const val STATIC_MAX_HACC = 50.0f
    /** 运动中 GPS 点的精度上限（米）：车内遮挡常见 80~120m，但位移真实，拒掉会画成直线。 */
    /**
     * ★★★ 2026-12-23 150 → 100：12-23 08:50:38 一帧 hAcc=105.9 在运动态下被放行，
     *   造成 199m 跳点。100~150m 的帧在实际轨迹里没有可用精度，拒掉更安全。
     */
    private const val MOVING_MAX_HACC = 100.0f

    /**
     * ★★★ 2026-11-28【BUG C】每次定位启动后的"热身期"：该窗口内只接受 hAcc < 50m 的点。
     *   实测精度切换重启后，LocationClient 会先回一帧**缓存旧坐标**（hAcc 与重启前完全相同），
     *   随后才是精度很差的真实 fix（hAcc=100、与旧点差 56.9m）—— 旧版"首个合格点即关门"
     *   会被缓存帧绕过。改为固定时间窗口，既能挡住坏点，又不影响运动中的正常取点。
     */
    private const val FIRST_FIX_MAX_HACC = 50.0f
    private const val STARTUP_GATE_MS = 20_000L

    /**
     * ★★★ 2026-12-12【规则1·静止不记录】定位帧自带速度（多普勒）低于该值 ⇒ 手机静止。
     *   12-12 全天 12 个"家里"轨迹点，所在会话的 speedMps 全是 0.0，坐标却跳了 25~80 米；
     *   而 12-11 18:20 真实走动时该字段是 1.23~1.6 m/s。故用速度而不是距离/精度判断。
     * ★ 2026-12-13 阈值 0.5 → 1.0：12-12 23:05:32 静止时上报 speedMps=0.65 漏网；
     *   步行实测 1.2~1.6 m/s，1.0 以下只有静止/极慢漂移。
     */
    private const val STATIONARY_SPEED_MPS = 1.0f

    /**
     * ★★★ 2026-12-15【多帧确认】判定"冻结/静止"所需的连续同坐标帧数。
     *   12-15 真机 8 处直线断档（如 11:43:42→11:49:21、16:55:04→16:58:50）期间 GPS 一直在回调
     *   （hAcc=3.79m、每 3~5 秒一帧），但每帧 speedMps=0.0 且经纬度完全相同 —— 华为在
     *   室内→室外 / GPS 重捕获时回的是冻结缓存帧。旧规则"单帧 speedMps<1.0 即整帧拒收"
     *   把这些帧全部丢掉，等冻结解除后坐标直接跳 1.1~1.3km，地图上就是一条直线。
     *   改为：连续 [STILL_CONFIRM_FRAMES] 帧"低速 + 同坐标"才认定为冻结；前两帧照常记录。
     */
    private const val STILL_CONFIRM_FRAMES = 3

    /** ★ 2026-12-15 同坐标判定阈值（米）：冻结帧经纬度通常完全一致，留 1 米容差防抖。 */
    private const val SAME_POINT_METERS = 1.0

    /**
     * ★★★ 2026-12-15【高精度运动帧强制落盘】hAcc < 20m 且运动中 ⇒ 绕过采样间隔/位移判重直接入库。
     *   这类帧本身就是最可信的定位证据（12-15 断档期间 hAcc 一直是 3.79m），此前却被
     *   INTERVAL_NOT_DUE / DIST_TOO_SMALL 挡掉，白白丢掉可用点。
     */
    private const val PRECISE_MOVING_HACC = 20.0f

    /** ★ 2026-12-15 高精度帧的唯一去重规则：同一位置 30 秒内只留 1 个点。 */
    private const val PRECISE_DUP_WINDOW_MS = 30_000L

    /**
     * ★★★ 2026-12-18【preciseMoving 加位移证据与室内闸门】12-18 在家玩手机（ACC 反复 latch）
     *   时，室内 GPS 窗边锁定 hAcc 3.8~19.8、坐标每 3~6 秒漂 1~3m，preciseMoving 绕过采样间隔
     *   和 25m 判重，家里 30 分钟刷出 104 个假点（凌晨 91 个）。收紧为：
     *   ① hAcc < 15m；
     *   ② 最近 30 秒净位移 ≥5m，或本帧 GPS 速度 ≥0.5m/s；
     *   ③ 非 INDOOR 状态（LocationService.indoorNow）。
     */
    private const val PRECISE_MOVING_STRICT_HACC = 15.0f
    private const val PRECISE_NET_WINDOW_MS = 30_000L
    /**
     * ★★★ 2026-12-19【净位移门槛 5m → 10m + 持续位移】12-19 纯室内仍产出 28 个假点，
     *   其中 24 个来自 preciseMoving：窗边 GPS 单帧漂 7.5m 就能让 30 秒净位移 ≥5m，之后
     *   同片 1~2m 漂移每 3 秒落一点。收紧为：
     *   ① 最近 30 秒锚点净位移 ≥10m，且窗口内至少 2 帧离锚点 ≥8m（排除单帧跳一下又回原地）；
     *   ② 或本帧 GPS 速度 ≥0.8m/s（≈2.9km/h，步行/慢骑即可满足）；
     *   ★ 注意：hAcc<10 只作为 AND 条件（PRECISE_MOVING_STRICT_HACC=15），不能写成"hAcc<10 就放行"，
     *   否则室内冻结帧 hAcc=3.79 会重新漏进来。
     */
    private const val PRECISE_NET_MIN_M = 10.0
    private const val PRECISE_NET_ANCHOR_M = 8.0
    private const val PRECISE_NET_ANCHOR_FRAMES = 2
    private const val PRECISE_SPEED_MIN_MPS = 0.8f

    /**
     * ★★★ 2026-12-19【轨迹层 Wi-Fi 室内闸门】连任意 Wi-Fi（BSSID+RSSI 有效）且相对最后
     *   落盘锚点位移 <15m、本帧 GPS 速度 ≤2m/s、最近 10 秒位移 ≤5m ⇒ 视为室内静止，
     *   禁止 preciseMoving 绕过（不改 LocationService 状态机，仅影响落盘）。
     *   一旦位移 ≥15m 或速度 >2m/s 立即解除；Wi-Fi 断开时 isConnectedToWifi 返回 false 直接解除。
     */
    private const val WIFI_GATE_ANCHOR_M = 15.0
    private const val WIFI_GATE_MAX_SPEED_MPS = 2.0f
    private const val WIFI_GATE_MOVE10_M = 5.0
    private const val WIFI_GATE_MOVE10_MS = 10_000L

    /**
     * ★★★ 2026-12-19【弱信号孤立漂移点】hAcc>25 且单步 25~40m 且本帧无速度或速度<1m/s：
     *   12-19 室内 10:12:55（hAcc=30、步长 27m）、10:15:55（hAcc=47.9、步长 28m）被常规
     *   25m 规则收进来。挂起（DRIFT_PENDING）不落盘，20 秒内下一帧与挂起点相距 ≤60m 且
     *   相对挂起点移动 ≥5m（或挂起帧速度≥1m/s、或当前帧速度≥1m/s）才确认补落；
     *   下一帧原地冻结（位移≈0）则丢弃。真实行驶中 hAcc>25 的点只需等 3 秒下一帧确认。
     */
    private const val DRIFT_HACC_OVER = 25.0f
    private const val DRIFT_STEP_MIN_M = 25.0
    private const val DRIFT_STEP_MAX_M = 40.0
    private const val DRIFT_FRAME_MAX_SPEED = 1.0f
    private const val DRIFT_CONFIRM_MAX_MS = 20_000L
    private const val DRIFT_CONFIRM_TOLERANCE_M = 60.0
    private const val DRIFT_CONFIRM_MIN_MOVE_M = 5.0
    private const val DRIFT_CONFIRM_SPEED_MPS = 1.0f

    /**
     * ★★★ 2026-12-17【每分钟最多 20 点】配合"高精度运动帧强制落盘"防止刷屏：
     *   最密 3 秒一个点 ≈ 20 点/分钟，滚动 60 秒窗口超过该数直接拒收（RATE_LIMIT_PER_MIN）。
     */
    private const val MAX_POINTS_PER_MINUTE = 20
    private const val RATE_WINDOW_MS = 60_000L

    /**
     * ★★★ 2026-12-17【跳点保护】单步 >300m 且（Δt<15s 或 本帧无 ≥3m/s 的真实速度）视为可疑跳点：
     *   12-17 15:27:28 一个 hAcc=25、speed=0.27 的 463m 假 fix 被直接接受，画出一条 463m 直线。
     *   处理：先挂起（JUMP_PENDING）不落盘；60 秒内下一帧与挂起点相距 ≤150m 且
     *   （相对挂起点移动 ≥3m 或挂起帧自带速度 ≥2m/s）才确认，同时补落挂起点与当前帧；
     *   否则丢弃挂起，按原规则处理当前帧。
     */
    private const val JUMP_GUARD_DISTANCE_M = 300.0
    private const val JUMP_GUARD_FAST_MS = 15_000L
    private const val JUMP_CONFIRM_MAX_MS = 60_000L
    private const val JUMP_CONFIRM_TOLERANCE_M = 150.0
    private const val JUMP_CONFIRM_MIN_MOVE_M = 3.0

    /**
     * ★★★ 2026-12-27【锚点过期自动换锚】
     *   12-27 真机：12:36~16:43 应用进程被系统杀掉（4 小时无任何日志），
     *   期间 15:00–15:35 的 30km 车程完全没记录；17:24 重启后锚点还停在
     *   16.7km 外的旧位置，连续 29 帧被判 JUMP_PENDING 丢弃，地图上多出一条 16.7km 直线。
     *   判据：锚点已 ≥10 分钟没有入库点（进程重启/长时间无定位）时，新位置只要
     *   "连续两帧相互一致（≤150m）且两帧 hAcc 都 <25"，就直接以新位置为锚点补落，
     *   不再按跳点丢弃。锚点新鲜时规则不变，真实的 300m 假点仍会被拦。
     */
    private const val JUMP_REANCHOR_ANCHOR_AGE_MS = 600_000L
    private const val JUMP_REANCHOR_MAX_HACC = 25.0f

    /** 轨迹数据最长保留 6 个月（180 天） */
    private const val MAX_AGE_MS = 180L * 24 * 60 * 60 * 1000L

    /** 清理节流：最多每 6 小时检查一次过期数据 */
    private const val PURGE_INTERVAL_MS = 6L * 60 * 60 * 1000L

    /** 行数兜底上限 */
    private const val MAX_LINES = 60000

    // ★★★ 2026-12-25【线状往返抑制】参数
    // ★ 2026-12-27 调参（12-26 实测）：室内漂移段线带宽 1.7~19.4m，真实户外步行 40~117m，
    //   分界清晰；但 500m/6min 的入口太晚，12-26 12:08–12:16 有 159 点 498m 在
    //   "已解除→再次进入"之间漏掉。改为 300m/4min/30m，并把解除条件放宽到
    //   净位移 250m、离质心 300m，避免漂移自己扫出 166m 就误解除。
    // ★ 2026-12-28 再调参：18:12:04–18:16:02 室内步行时的线状漂移（69 点 301m 线宽 1.5m）
    //   在 ENTER 之前已入库 4 分钟。线宽区分度足够（室内漂移 1.5~19m，户外步行 40~117m），
    //   入口收紧为 150m / 2 分钟，让抑制提前约一半时间生效。
    private const val LOITER_WINDOW_MS = 600_000L
    private const val LOITER_MIN_SPAN_MS = 120_000L
    private const val LOITER_MIN_PATH_M = 150.0
    private const val LOITER_MAX_NET_M = 120.0
    private const val LOITER_MAX_BAND_STD_M = 30.0
    private const val LOITER_MAX_SPEED_MPS = 2.2f
    private const val LOITER_RELEASE_NET_M = 250.0
    private const val LOITER_RELEASE_CENTROID_M = 300.0
    /**
     * ★★★ 2026-12-29【修复 LOITER 误伤真实步行】12-29 真机：17:27–17:37 走去食堂再回办公室、
     *   18:06:45–18:10:29 步行，两段都被 LOITER 判成"线状往返"没有入库。
     *   根因：真实"走出去再走回来"的路线净位移同样很小（<120m），路径/主轴长只有 1.5~2.5、
     *   沿主轴只回头 1 次；而真正的原地 GPS 漂移会在同一条线上来回扫很多趟
     *   （12-25 实测 路径/主轴长 4.8~6.8、穿越中心 3~7 次；12-28 18:16 漂移 穿越 4）。
     *   因此追加"多次往返"判据：沿主轴方向的中心穿越次数 ≥3 且 路径/主轴长 ≥2.5 才算漂移。
     *   代价：真正漂移要多等约 2~3 分钟（多入库 150~200m）才会被抑制。
     */
    private const val LOITER_MIN_CROSSINGS = 3
    private const val LOITER_MIN_PATH_EXTENT_RATIO = 2.5
    /**
     * ★★★ 2026-12-30【LOITER 两处修复】12-30 真机：分类器 WALKING 的 11:30、11:45–12:07、
     *   17:46–17:58 三段真实步行被 LOITER 吞掉，且 loiterActive 从 10:30:56 卡到 17:34:17（7 小时）。
     *   1) 真实步行不抑制：MotionDetector.isWalking() 为真时复位 LOITER 并放行（见 loiterCheck 开头）。
     *   2) 修卡死：窗口被静止/长间隔清空后原实现直接 return false 但 active 仍为 true，
     *      窗口重新攒满就跳过入口判定一直抑制；现在窗口不足 8 点时一并复位 active。
     *   3) 最长持有 3 分钟：超过后接受一帧并让窗口重新评估，避免任何路径下长期卡死。
     */
    private const val LOITER_MAX_HOLD_MS = 180_000L

    private val lock = ReentrantLock()

    private var lastPurgeAt = 0L
    private var lastSampleAt = 0L
    private var lastLng = Double.NaN
    private var lastLat = Double.NaN
    /** ★ 2026-11-28【BUG C】启动热身期截止时刻（ms）；期间 hAcc≥50 的点一律拒绝。 */
    @Volatile private var startupGateUntilMs = 0L
    /** ★ 2026-12-12【规则2】本次定位客户端启动时刻（ms）与"是否已见过本会话第一个 GPS fix"。 */
    @Volatile private var clientStartedAtMs = 0L
    @Volatile private var firstGpsFixSeen = false

    /**
     * ★ 2026-12-15【多帧确认】连续"低速帧"的累计状态：
     *   上一帧低速坐标与已累计的连续同坐标帧数，用于区分"真的静止/冻结"与"刚起步的单帧低速"。
     */
    private var stillLng = Double.NaN
    private var stillLat = Double.NaN
    private var stillFrames = 0

    /** ★ 2026-12-17【跳点保护】挂起待确认的可疑跳点及其原始信息 */
    private var pendingJumpAt = 0L
    private var pendingJumpLng = Double.NaN
    private var pendingJumpLat = Double.NaN
    private var pendingJumpHAcc = 0f
    private var pendingJumpProvider: String? = null
    private var pendingJumpSpeed = -1f
    /** ★ 2026-12-19 挂起类型："JUMP"（>300m 跳点）或 "DRIFT"（hAcc>25 的 25~40m 孤立点） */
    private var pendingJumpReason = "JUMP"

    /** ★ 2026-12-17【每分钟最多 20 点】最近 60 秒已落盘点的时间戳 */
    private val recentAcceptTimes = java.util.ArrayDeque<Long>()

    /** ★ 2026-12-18【preciseMoving 净位移】最近 30 秒的 GPS 帧（t, lng, lat），用于算净位移 */
    private val preciseFixWindow = java.util.ArrayDeque<DoubleArray>()

    /**
     * ★★★ 2026-12-25【线状往返抑制 LOITER】
     *   12-25 真机：11:50–12:07（17 分钟）与 17:54–18:21（27 分钟）人在楼里走动，
     *   步数是真实的（每 6 秒 8.9 步），但 GPS 没有真实解、芯片给的是缓慢漂移的多径解，
     *   且自报 hAcc≈3.8 的"完美精度"：轨迹在 lng 115.8340↔115.8351（约 110m）这条线上
     *   来回扫了 8~10 遍，每帧只走 4~8m，单帧位移规则永远触发不了，全部入库成"室内长直线"。
     *   判据（四条同时满足，考察最近 10 分钟的候选点）：
     *     · 时间跨度 ≥6 分钟；
     *     · 累计路径 ≥500m，但首末净位移 ≤120m（没有实际进展）；
     *     · 轨迹是"线状"的（PCA 次轴标准差 ≤25m，即带宽 ≤50m，排除绕圈这类二维轨迹）；
     *     · 当前帧无速度或速度 <2.2m/s（排除车程）。
     *   命中即不入库（LOITER_OSCILLATION），但把锚点推进到当前位置，避免下一帧被
     *   "运动态 150m / 跳点保护"误判；真离开（净位移 >150m 或离质心 >250m 或开始行驶）自动解除。
     */
    private val loiterWindow = java.util.ArrayDeque<DoubleArray>()  // [tMs, lng, lat] 候选点
    private var loiterActive = false
    private var loiterSinceAt = 0L

    private fun file(ctx: Context): File = File(ctx.filesDir, FILE_NAME)

    /**
     * ★ 2026-11-28【BUG C】每次定位客户端启动（含冷启动与精度切换重启）后调用，
     *   开启固定 20 秒的"热身期"：只接受 hAcc<50m 的点，避免重启瞬间的缓存帧/坏点入库。
     * ★ 2026-12-12【规则2】同时重置"会话首帧"标记，首个 GPS fix 见 onLocation。
     * ★ 2026-12-13 起首帧一律只当锚点、不入库。
     */
    fun onClientStarted() {
        val now = System.currentTimeMillis()
        startupGateUntilMs = now + STARTUP_GATE_MS
        clientStartedAtMs = now
        firstGpsFixSeen = false
        stillFrames = 0
        stillLng = Double.NaN
        stillLat = Double.NaN
        pendingJumpAt = 0L
        pendingJumpLng = Double.NaN
        pendingJumpLat = Double.NaN
        pendingJumpReason = "JUMP"
    }

    /**
     * ★★★ 2026-12-13【在家不记录】家里 Wi-Fi 的 SSID（不含引号）。
     *   GPS 无法判断室内/室外，但"连上家里 Wi-Fi"是明确的在家证据：
     *   此时一切 GPS 点（含多径漂移、假速度）都不入库，直接拒收 HOME_WIFI。
     *   出门后 Wi-Fi 断开，检测不到该 SSID，自动恢复正常记录。
     *   注意：若别处恰好有同名 SSID，也会被视为在家；必要时可再加 BSSID 白名单。
     */
    private val HOME_WIFI_SSIDS = setOf("Xiaomi_BA00")

    /**
     * ★★★ 2026-12-13【信号不足视为无 Wi-Fi】家里 Wi-Fi 的最低信号强度（dBm）。
     *   本机不支持 Wi-Fi RTT（802.11mc，pm list features 无 android.hardware.wifi.rtt），
     *   路由器也不支持，因此无法直接测量"手机离路由器多少米"，只能用 RSSI 近似：
     *   2.4GHz 自由空间 RSSI≈-40-20·log10(d米)，-75dBm 约等于空旷环境 50 米；
     *   室内每堵墙再衰减 5~15dB，所以实际判据是"信号偏弱就当作已经离开家"。
     *   实测家里正常使用时 RSSI≈-65dBm；低于 -75 就恢复记录，避免出门后还被当成在家。
     */
    private const val HOME_WIFI_MIN_RSSI_DBM = -75

    /** 当前 Wi-Fi 连接快照：ssid 已去引号；rssi 单位 dBm，无效值为 -200；
     *  bssid 为路由器 MAC（小写），读不到 / 占位(02:00:00:00:00:00)时为 null */
    data class WifiSnapshot(val ssid: String?, val rssi: Int, val bssid: String?)

    fun wifiSnapshot(ctx: Context): WifiSnapshot {
        return try {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE)
                    as android.net.wifi.WifiManager
            val info = wm.connectionInfo ?: return WifiSnapshot(null, -200, null)
            val ssid = info.ssid?.removePrefix("\"")?.removeSuffix("\"")
            // Android 8+ 无定位权限或系统定位关闭时，getBSSID() 返回占位 "02:00:00:00:00:00"，
            // 视为"读不到"，避免把占位误当成真实连接。
            val bssid = info.bssid?.takeIf {
                it.isNotBlank() && !it.equals("02:00:00:00:00:00", ignoreCase = true)
            }?.lowercase()
            WifiSnapshot(
                if (ssid.isNullOrBlank() || ssid == "<unknown ssid>") null else ssid,
                info.rssi,
                bssid
            )
        } catch (e: Exception) {
            WifiSnapshot(null, -200, null)
        }
    }

    /** RSSI 是否为有效读数：Android 无效值为 -127 / INT_MAX 等，合法范围约 [-100, 0] dBm。 */
    fun isWiFiRssiValid(rssi: Int): Boolean = rssi in -100..0

    /**
     * 是否当前连着任意 Wi-Fi：BSSID 有效且 RSSI 有效。
     * ★ 2026-12-14：新增 RSSI 有效性要求，排除途经公共热点时 Wi-Fi 刚连/断开过渡态
     *   （BSSID 有值但 RSSI=-127）被误判为"已连接"而关掉 GPS，造成路上漏点；
     *   真正连上（RSSI 有效）时仍照常关 GPS（见 LocationService.onAnyWifi 闸门）。
     */
    fun isConnectedToWifi(ctx: Context): Boolean {
        val w = wifiSnapshot(ctx)
        return w.bssid != null && isWiFiRssiValid(w.rssi)
    }

    /**
     * 是否应当按"在家"处理：连上家里 SSID 且信号足够强。
     * 读不到 SSID、RSSI 无效（<-100）或信号偏弱时一律返回 false（不抑制记录，避免出门后漏记）。
     */
    fun isOnHomeWifi(ctx: Context): Boolean = isHomeWifi(wifiSnapshot(ctx))

    fun isHomeWifi(w: WifiSnapshot): Boolean {
        if (w.ssid == null || !HOME_WIFI_SSIDS.contains(w.ssid)) return false
        if (!isWiFiRssiValid(w.rssi)) return false
        return w.rssi >= HOME_WIFI_MIN_RSSI_DBM
    }

    /** ★ 2026-12-13 已学习到的 Wi-Fi BSSID（内存缓存，避免每次回调都读 SP） */
    private val learnedBssids = java.util.Collections.synchronizedSet(HashSet<String>())
    @Volatile private var learnedBssidsLoaded = false

    /**
     * ★ 2026-12-13 学习当前连接的路由器 BSSID（去重后持久化），便于日志核对与未来白名单。
     *   当前"连上任意 Wi-Fi 即关 GPS"的策略不依赖该列表，但保留学习结果可在日后切回
     *   "仅家里路由器关 GPS"时直接使用，无需重新采集。
     */
    fun noteLearnedBssid(ctx: Context, bssid: String?) {
        if (bssid.isNullOrBlank()) return
        if (!learnedBssidsLoaded) {
            synchronized(learnedBssids) {
                if (!learnedBssidsLoaded) {
                    try {
                        learnedBssids.addAll(
                            SettingUtils.learnedWifiBssidsCsv.split(',')
                                .map { it.trim().lowercase() }.filter { it.isNotEmpty() }
                        )
                    } catch (_: Exception) {
                    }
                    learnedBssidsLoaded = true
                }
            }
        }
        val key = bssid.lowercase()
        if (learnedBssids.add(key)) {
            try {
                SettingUtils.learnedWifiBssidsCsv = learnedBssids.joinToString(",")
            } catch (_: Exception) {
            }
            TrackDebugLog.event("WIFI_BSSID_LEARNED", "bssid" to key, "total" to learnedBssids.size)
        }
    }

    /**
     * 定位回调入口：由 LocationService 每次定位成功时调用。
     * 所有拒绝原因写入 TrackDebugLog，便于连续几天核对是否真的由运动触发。
     */
    fun onLocation(
        ctx: Context, lng: Double, lat: Double, hAcc: Float, provider: String?,
        hasSpeed: Boolean = false, speedMps: Float = 0f
    ) {
        val nowIn = System.currentTimeMillis()
        val motionAge = if (MotionDetector.lastMotionAtMs() <= 0L) -1L
                        else nowIn - MotionDetector.lastMotionAtMs()
        fun reject(reason: String, dist: Double = -1.0, intervalMs: Long = -1L, extra: String = "") {
            TrackDebugLog.event(
                "TRACK_REJECT",
                "reason" to reason,
                "lng" to String.format("%.7f", lng),
                "lat" to String.format("%.7f", lat),
                "hAcc" to hAcc,
                "provider" to provider,
                "moving" to MotionDetector.isMoving(),
                "motionSensor" to MotionDetector.isSensorAvailable(),
                "motionAgeMs" to motionAge,
                "distM" to dist,
                "intervalMs" to intervalMs,
                "extra" to extra
            )
        }
        if (lng.isNaN() || lat.isNaN()) {
            reject("INVALID_COORD")
            return
        }
        if (lng == 0.0 || lat == 0.0) {
            reject("ZERO_COORD")
            return
        }
        // 精度过滤：未知精度（无 accuracy 字段，SDK 用负数表示）与粗定位分开记原因，便于日志核对。
        if (hAcc.isNaN() || hAcc < 0f) {
            reject("HACC_UNKNOWN", extra = "hAcc=" + hAcc)
            return
        }
        // ★★★ 2026-11-30【动态精度门槛】固定 60m 会把"开车时 hAcc 84~86m"的点全拒掉，
        //   导致整段车程只剩起终点，地图上画成一条长直线（真机 11-30 08:14→09:33 的 1.86km 直线）。
        //   按来源/运动状态分级：
        //     network → 30m：华为网络定位上报 hAcc=50.0 但实际偏差约 150m，曾造成静止往复假轨迹；
        //     运动中 GPS → 150m：车内遮挡时精度 80~120m，但位移是真实的大尺度移动，值得记录；
        //     静止 GPS → 50m：静止时只信高精度点，避免漂移入库。
        val isNetwork = provider.equals("network", ignoreCase = true)
        // ★ 2026-12-08【阶段1·无 GPS 即不记录】网络定位一律不入库。
        //   只作为 LocationService 的位移/离楼触发证据（LOW_ACCURACY_DISPLACEMENT、网络冻结探测），
        //   从根源上消除网络漂移造成的往复假轨迹。
        if (isNetwork) {
            reject("NETWORK_NOT_RECORDED", extra = "hAcc=" + hAcc + " provider=network")
            return
        }
        // ★★★ 2026-12-13【连上任意 Wi-Fi 即关 GPS / 不记录】连上任意 Wi-Fi 期间 LocationService
        //   不会开 GPS（onAnyWifi 闸门），网络点本就不入库，故 Wi-Fi 期间正常不会有轨迹点。
        //   这里再兜底拦一次：即便有 GPS 帧漏过来，只要还连着 Wi-Fi（BSSID + RSSI 均有效）就拒收，
        //   杜绝多径漂移 / 假速度污染轨迹；离开 Wi-Fi 后自动恢复记录。
        // ★ 2026-12-14：增加 RSSI 有效性判断，RSSI=-127 等无效态（刚连/断开过渡）不再触发拒收，
        //   避免途经公共热点时误关 GPS 造成的路上漏点。
        val wifi = wifiSnapshot(ctx)
        noteLearnedBssid(ctx, wifi.bssid)
        if (wifi.bssid != null && isWiFiRssiValid(wifi.rssi)) {
            reject(
                "ON_WIFI",
                extra = "ssid=" + wifi.ssid + " bssid=" + wifi.bssid + " rssi=" + wifi.rssi +
                        " hAcc=" + hAcc + " provider=" + provider +
                        " hasSpeed=" + hasSpeed + " speedMps=" + speedMps
            )
            return
        }
        // ★★★ 2026-12-13【规则2·会话首帧只当锚点】每次定位客户端启动后的第一个 GPS fix 一律不入库，
        //   只供 LocationService 建立验证锚点。首帧是缓存帧/重捕获/假速度最集中的一帧：
        //   12-12 22:47:12 首帧无速度字段（hasSpeed=0）漏网、23:05:32 首帧 speedMps=0.65 漏网、
        //   12-13 10:01:52 首帧 speedMps=1.94 假速度漏网。从第二帧起按正常规则记录，
        //   代价只是每次起步晚 3~15 秒记第一个点。
        //   标记必须在任何 return 之前设置，否则静止首帧会让第二帧被误判成"首帧"。
        val sessionFirstFix = !firstGpsFixSeen
        firstGpsFixSeen = true
        if (sessionFirstFix) {
            // ★★★ 2026-12-16【首帧不再一律跳过】12-16 08:33:10 重捕获后的首个 GPS 帧
            //   hAcc=3.79、speedMps=5.08（明确在动），本来可以直接入库，却因"会话首帧"被丢弃，
            //   又要再等 4 秒才恢复记录。改为：hAcc<20 且 speed>1 的首帧直接放行。
            val preciseMovingFirstFix = hAcc < PRECISE_MOVING_HACC && hasSpeed && speedMps > 1.0f
            if (!preciseMovingFirstFix) {
                reject(
                    "SESSION_FIRST_FIX",
                    extra = "hAcc=" + hAcc + " hasSpeed=" + hasSpeed + " speedMps=" + speedMps +
                            " sessionAgeMs=" + (System.currentTimeMillis() - clientStartedAtMs)
                )
                return
            }
        }
        // ★★★ 2026-12-12【规则1·静止不记录】定位帧自带速度≈0 ⇒ 手机没动。
        //   12-12 家里记录的 12 个点，所在会话 speedMps 全是 0.0，坐标却跳了 25~80 米
        //   （43/25/28/12/68 km/h），都是多径/重捕获，不是真实位移。直接拒收。
        // ★ 2026-12-13 阈值提高到 1.0 m/s（0.65 的静止假速度曾漏网）。
        // ★★★ 2026-12-15【运动中不停采 + 多帧确认】12-15 真机复盘：8 处直线断档期间 GPS 正常
        //   （hAcc=3.79m、3~5 秒一帧），但每帧 speedMps=0.0 且经纬度完全相同（华为冻结帧），
        //   旧规则把整段全拒（全天 STATIONARY_SPEED 拒收 590 次）⇒ 出发后 4~6 分钟无点，
        //   冻结解除后坐标跳 1.1~1.3km ⇒ 地图上一条直线。
        //   改法：① 加速度计判定"运动中"时不再按速度整帧拒收（起步/堵车/地库出库速度天然低于 1m/s）；
        //        ② 只有"连续 STILL_CONFIRM_FRAMES 帧低速且同坐标"才认定为冻结并去重；
        //        ③ 静止（moving=false）保持原语义：低速帧一律不记录，继续挡住家里漂移点。
        val movingNow = MotionDetector.isMoving()
        val lowSpeedFrame = hasSpeed && speedMps < STATIONARY_SPEED_MPS
        if (lowSpeedFrame) {
            val samePoint = stillFrames > 0 && !stillLng.isNaN() &&
                    distanceMeters(stillLat, stillLng, lat, lng) < SAME_POINT_METERS
            if (samePoint) {
                stillFrames++
            } else {
                stillFrames = 1
                stillLng = lng
                stillLat = lat
            }
            val frozenConfirmed = stillFrames >= STILL_CONFIRM_FRAMES
            if (!movingNow) {
                reject(
                    "STATIONARY_SPEED",
                    extra = "hasSpeed=true speedMps=" + speedMps + " hAcc=" + hAcc + " provider=" + provider +
                            " stillFrames=" + stillFrames + " moving=false"
                )
                return
            }
            if (frozenConfirmed) {
                reject(
                    "FROZEN_SAME_POINT",
                    extra = "hasSpeed=true speedMps=" + speedMps + " hAcc=" + hAcc + " provider=" + provider +
                            " stillFrames=" + stillFrames + " moving=true"
                )
                return
            }
        } else {
            stillFrames = 0
            stillLng = Double.NaN
            stillLat = Double.NaN
        }
        val maxHacc = if (movingNow) MOVING_MAX_HACC else STATIC_MAX_HACC
        // ★ 2026-12-07 网络点门槛改为"包含边界"：华为网络定位恰好上报 hAcc=30.0，
        //   旧条件 hAcc>=30 会把它判为过大而拒收（12-07 08:16:28 已离上一点 290 米仍被弃）。
        //   GPS 点维持 >= 的严格语义。
        if (hAcc >= maxHacc) {
            reject("HACC_TOO_LARGE", extra = "limit=" + maxHacc + " provider=" + provider + " moving=" + movingNow)
            return
        }
        // ★★★ 2026-11-28【BUG C】启动热身期（每次定位启动后 20 秒）：只接受 hAcc<50m 的点。
        //   实测精度切换重启后先是"缓存旧坐标帧"，紧接着才是 hAcc=100 的坏 fix；旧版"首个合格点
        //   即关门"会被缓存帧绕过。改成固定时间窗口后，坏点窗口内的点一律拒绝，窗口外恢复常态。
        if (System.currentTimeMillis() < startupGateUntilMs && hAcc >= FIRST_FIX_MAX_HACC) {
            reject("FIRST_FIX_LOW_ACCURACY", extra = "limit=" + FIRST_FIX_MAX_HACC)
            return
        }
        try {
            lock.lock()
            if (!ensureLoaded(ctx)) {
                reject("LOAD_FAILED")
                return
            }
            val now = System.currentTimeMillis()
            val baseIntervalMs = normalizeIntervalSec(SettingUtils.locationTrackIntervalSec) * 1000L
            val dist = if (!lastLng.isNaN() && !lastLat.isNaN())
                distanceMeters(lastLat, lastLng, lat, lng) else -1.0
            // ★★★ 2026-12-17【跳点保护·确认】上一帧 >300m 的可疑跳点，60 秒内收到"离开挂起点 ≥3m"
            //   的下一帧（或挂起帧自带 ≥2m/s 速度）才确认入库；与挂起点完全一样（冻结假点）则丢弃。
            if (pendingJumpAt > 0L) {
                val dtPending = now - pendingJumpAt
                val pReason = pendingJumpReason
                val isDrift = pReason == "DRIFT"
                val maxWait = if (isDrift) DRIFT_CONFIRM_MAX_MS else JUMP_CONFIRM_MAX_MS
                val tol = if (isDrift) DRIFT_CONFIRM_TOLERANCE_M else JUMP_CONFIRM_TOLERANCE_M
                val minMove = if (isDrift) DRIFT_CONFIRM_MIN_MOVE_M else JUMP_CONFIRM_MIN_MOVE_M
                val speedNeed = if (isDrift) DRIFT_CONFIRM_SPEED_MPS else 2.0f
                val sincePending = if (!pendingJumpLng.isNaN())
                    distanceMeters(pendingJumpLat, pendingJumpLng, lat, lng) else Double.MAX_VALUE
                // ★ 2026-12-19 DRIFT 模式：下一帧须离开挂起点 ≥5m（冻结帧原地 0m 不确认），
                //   或挂起/当前帧自带真实速度 ≥1m/s；20 秒内有效。
                val confirmed = dtPending <= maxWait && sincePending <= tol &&
                        (sincePending >= minMove || pendingJumpSpeed >= speedNeed ||
                                (hasSpeed && speedMps >= speedNeed))
                // ★★★ 2026-12-27【锚点过期自动换锚】详见 JUMP_REANCHOR_ANCHOR_AGE_MS 注释。
                //   进程被杀后重启、或长时间没有入库点时，锚点已不可信：新位置只要与挂起点
                //   相互一致（同一簇）且两帧精度都好，就直接换锚点补落，不再要求"移动 ≥3m"。
                val anchorStale = lastSampleAt > 0L && now - lastSampleAt >= JUMP_REANCHOR_ANCHOR_AGE_MS
                val reanchor = !confirmed && !isDrift && anchorStale &&
                        dtPending <= JUMP_CONFIRM_MAX_MS && sincePending <= tol &&
                        hAcc < JUMP_REANCHOR_MAX_HACC && pendingJumpHAcc < JUMP_REANCHOR_MAX_HACC
                if (reanchor) {
                    val pT = pendingJumpAt; val pLng = pendingJumpLng; val pLat = pendingJumpLat
                    val pHAcc = pendingJumpHAcc; val pProv = pendingJumpProvider
                    val anchorAgeMs = now - lastSampleAt
                    pendingJumpAt = 0L
                    loiterWindow.clear()
                    append(ctx, pT, pLng, pLat, pHAcc, pProv)
                    append(ctx, now, lng, lat, hAcc, provider)
                    recentAcceptTimes.addLast(pT)
                    recentAcceptTimes.addLast(now)
                    lastSampleAt = now
                    lastLng = lng
                    lastLat = lat
                    MotionDetector.noteLocationMoved(sincePending, provider)
                    Log.i(TAG, "★ 锚点过期换锚($pReason) anchorAgeMs=$anchorAgeMs sincePending=$sincePending")
                    TrackDebugLog.event(
                        "TRACK_ACCEPT",
                        "t" to pT,
                        "lng" to String.format("%.7f", pLng),
                        "lat" to String.format("%.7f", pLat),
                        "hAcc" to pHAcc,
                        "provider" to pProv,
                        "jumpReanchored" to true,
                        "anchorAgeMs" to anchorAgeMs,
                        "pairT" to now,
                        "pairDistM" to sincePending
                    )
                    TrackDebugLog.event(
                        "TRACK_ACCEPT",
                        "t" to now,
                        "lng" to String.format("%.7f", lng),
                        "lat" to String.format("%.7f", lat),
                        "hAcc" to hAcc,
                        "provider" to provider,
                        "jumpReanchored" to true,
                        "anchorAgeMs" to anchorAgeMs,
                        "pairT" to pT,
                        "pairDistM" to sincePending
                    )
                    return
                }
                if (confirmed) {
                    val pT = pendingJumpAt; val pLng = pendingJumpLng; val pLat = pendingJumpLat
                    val pHAcc = pendingJumpHAcc; val pProv = pendingJumpProvider
                    pendingJumpAt = 0L
                    append(ctx, pT, pLng, pLat, pHAcc, pProv)
                    append(ctx, now, lng, lat, hAcc, provider)
                    recentAcceptTimes.addLast(pT)
                    recentAcceptTimes.addLast(now)
                    lastSampleAt = now
                    lastLng = lng
                    lastLat = lat
                    MotionDetector.noteLocationMoved(sincePending, provider)
                    Log.i(TAG, "★ 挂起确认入库($pReason) t=$pT/$now sincePending=$sincePending")
                    TrackDebugLog.event(
                        "TRACK_ACCEPT",
                        "t" to pT,
                        "lng" to String.format("%.7f", pLng),
                        "lat" to String.format("%.7f", pLat),
                        "hAcc" to pHAcc,
                        "provider" to pProv,
                        "jumpConfirmed" to true,
                        "pendingReason" to pReason,
                        "pairT" to now,
                        "pairDistM" to sincePending
                    )
                    TrackDebugLog.event(
                        "TRACK_ACCEPT",
                        "t" to now,
                        "lng" to String.format("%.7f", lng),
                        "lat" to String.format("%.7f", lat),
                        "hAcc" to hAcc,
                        "provider" to provider,
                        "jumpConfirmed" to true,
                        "pendingReason" to pReason,
                        "pairT" to pT,
                        "pairDistM" to sincePending
                    )
                    return
                } else {
                    TrackDebugLog.event(
                        "JUMP_DROPPED",
                        "pendingReason" to pReason,
                        "pendingAt" to pendingJumpAt,
                        "pendingLng" to String.format("%.7f", pendingJumpLng),
                        "pendingLat" to String.format("%.7f", pendingJumpLat),
                        "dtMs" to dtPending,
                        "sincePendingM" to sincePending
                    )
                    pendingJumpAt = 0L
                }
            }
            // ★ 2026-12-10【第3条·孤立坏点过滤】hAcc≥50 的点必须满足其一才入库：
            //   (a) 距上次入库 <2 分钟且位移 ≥25 米（连续点列）；或
            //   (b) 定位帧自带真实速度 ≥2.5 m/s（车程起步第一点也能通过）。
            //   12-10 室内静止时 13:55(hAcc=50)、15:19(hAcc=93/88) 等孤立点被
            //   运动态 150 米门槛放行，画出了不存在的轨迹。
            // ★★★ 2026-12-23【失锁恢复坏点】(a) 分支被删除：12-23 08:45:46 进楼后 GPS 失锁 4 分钟，
            //   08:49:53 恢复帧 hAcc=52.5 却自带速度≥2.5m/s，08:50:38 又来 hAcc=105.9 靠
            //   "近 2 分钟 + 位移≥25m" 放行，直接画出 350m 假位移和 146m/199m 跳点。
            //   连续点列豁免只在"上一点精度良好"时才成立，失锁恢复时恰恰相反，故不再豁免：
            //   hAcc≥50 一律只认"自带真实速度≥2.5m/s"。
            if (hAcc >= 50f) {
                val realSpeed = hasSpeed && speedMps >= 2.5f
                if (!realSpeed) {
                    reject(
                        "ISOLATED_LOW_ACCURACY", dist,
                        extra = "hAcc=" + hAcc +
                                " hasSpeed=" + hasSpeed + " speedMps=" + speedMps
                    )
                    return
                }
            }
            // ★ 2026-12-07【按实时速度动态调整采样间隔】用户设置为 ≤10 秒时启用：
            //   速度用"上次成功记录点 → 本次 fix"的平均速度推算（对网络漂移不敏感，且会自我校正）。
            //   ★ 2026-12-17 简化为三档：≥15km/h→3s、5~15km/h→5s、<5km/h→10s。
            val speedKmh = if (lastSampleAt > 0L && !lastLat.isNaN() && !lastLng.isNaN()) {
                val dtSec = (now - lastSampleAt) / 1000.0
                if (dtSec in 1.0..600.0) distanceMeters(lastLat, lastLng, lat, lng) / dtSec * 3.6 else 0.0
            } else 0.0
            val intervalMs =
                if (baseIntervalMs <= 10_000L) dynamicIntervalMs(speedKmh) else baseIntervalMs

            // ★★★ 2026-11-18「移动即记录」核心：位置真的变了就是移动的最可靠证据。
            //   匀速行车+手持稳定时加速度几乎无变化，若只看 isMoving() 会把车程整段判为静止，
            //   既拒绝记录、又导致 LocationService 60s 停 SDK 再也拿不到回调。
            //   这里用"与上一次记录点的实际位移"反向续期 MotionDetector：位移超过判重阈值即视为
            //   移动，使下面的 isMoving() 成立；同时刷新 idleAnchor 防止刚记一个点就被停 SDK。
            //   注意：GPS 静止漂移通常 < 判重阈值(MIN_MOVE_METERS=25m)，不会误触发。
            if (dist >= MIN_MOVE_METERS) {
                MotionDetector.noteLocationMoved(dist, provider)
            }

            if (!MotionDetector.isMoving()) {
                reject("NOT_MOVING", dist, intervalMs)
                return
            }
            // ★★★ 2026-12-15【高精度运动帧强制落盘】hAcc<20m 且运动中：只保留"同坐标 30 秒内去重"
            //   这一条最小值过滤，其余采样间隔/位移判重全部让路。理由：12-15 断档期间
            //   GPS 帧的 hAcc 一直是 3.79m，却被 INTERVAL_NOT_DUE / DIST_TOO_SMALL 挡在门外。
            // ★★★ 2026-12-18 收紧：hAcc<15 + 净位移/速度 + 非 INDOOR。
            // ★★★ 2026-12-19 净位移门槛 5→10m 且要求窗口内≥2帧离锚点≥8m，或 GPS 速度 ≥0.8m/s；
            //   另加轨迹层 Wi-Fi 室内闸门（连 Wi-Fi + 锚点位移<15m + 10 秒位移≤5m + 速度≤2m/s）。
            val netInfo = notePreciseFixAndGetNetMove(now, lat, lng, hAcc, provider)
            val gpsSpeedOk = hasSpeed && speedMps >= PRECISE_SPEED_MIN_MPS
            val netOk = netInfo.meters >= PRECISE_NET_MIN_M &&
                    netInfo.farFrames >= PRECISE_NET_ANCHOR_FRAMES
            val anchorNear = lastSampleAt > 0L && dist >= 0.0 && dist < WIFI_GATE_ANCHOR_M
            val wifiGate = anchorNear && isConnectedToWifi(ctx) &&
                    netInfo.moved10sM <= WIFI_GATE_MOVE10_M &&
                    !(hasSpeed && speedMps > WIFI_GATE_MAX_SPEED_MPS)
            val preciseMoving = movingNow && hAcc < PRECISE_MOVING_STRICT_HACC &&
                    !cn.ppps.forwarder.service.LocationService.indoorNow &&
                    !wifiGate && (netOk || gpsSpeedOk)
            // 采样节流：未到下一次采样点直接返回（不改 lastSampleAt，保持周期稳定）
            if (!preciseMoving && lastSampleAt != 0L && now - lastSampleAt < intervalMs) {
                reject("INTERVAL_NOT_DUE", dist, intervalMs, "gap=" + (now - lastSampleAt))
                return
            }
            // 位置判重
            if (!preciseMoving && dist >= 0.0 && dist < MIN_MOVE_METERS) {
                reject("DIST_TOO_SMALL", dist, intervalMs)
                return
            }
            // 高精度帧的同坐标去重：同一位置 30 秒内只留 1 个点
            if (preciseMoving && dist >= 0.0 && dist < SAME_POINT_METERS.toDouble() && lastSampleAt > 0L &&
                    now - lastSampleAt < PRECISE_DUP_WINDOW_MS
            ) {
                reject("DUP_SAME_POINT_30S", dist, intervalMs, "gap=" + (now - lastSampleAt))
                return
            }
            // ★★★ 2026-12-17【跳点保护·挂起】单步 >300m 且（与上次落盘间隔 <15s 或 本帧无 ≥3m/s
            //   真实速度）→ 可疑跳点，先挂起不落盘，等下一帧确认（见函数前部）。
            val dtSinceLast = if (lastSampleAt > 0L) now - lastSampleAt else -1L
            val realSpeedNow = hasSpeed && speedMps >= 3.0f
            if (lastSampleAt > 0L && dist > JUMP_GUARD_DISTANCE_M &&
                (dtSinceLast < JUMP_GUARD_FAST_MS || !realSpeedNow)
            ) {
                pendingJumpAt = now
                pendingJumpLng = lng
                pendingJumpLat = lat
                pendingJumpHAcc = hAcc
                pendingJumpProvider = provider
                pendingJumpSpeed = if (hasSpeed) speedMps else -1f
                pendingJumpReason = "JUMP"
                reject(
                    "JUMP_PENDING", dist, intervalMs,
                    "dtMs=" + dtSinceLast + " hasSpeed=" + hasSpeed + " speedMps=" + speedMps +
                            " prevT=" + lastSampleAt + " prevLng=" + String.format("%.7f", lastLng) +
                            " prevLat=" + String.format("%.7f", lastLat)
                )
                return
            }
            // ★★★ 2026-12-19【弱信号孤立漂移点·挂起】hAcc>25 且单步 25~40m 且本帧无速度或速度<1m/s：
            //   正常落盘前先挂起，下一帧（20 秒内）离开挂起点 ≥5m 或速度≥1m/s 才确认补落；
            //   室内冻结帧下一帧原地不动 → JUMP_DROPPED 丢弃。真实行驶中下一帧 3 秒即确认。
            val lowSpeedOrNone = !hasSpeed || speedMps < DRIFT_FRAME_MAX_SPEED
            if (lastSampleAt > 0L && pendingJumpAt == 0L && hAcc > DRIFT_HACC_OVER &&
                dist >= DRIFT_STEP_MIN_M && dist <= DRIFT_STEP_MAX_M && lowSpeedOrNone
            ) {
                pendingJumpAt = now
                pendingJumpLng = lng
                pendingJumpLat = lat
                pendingJumpHAcc = hAcc
                pendingJumpProvider = provider
                pendingJumpSpeed = if (hasSpeed) speedMps else -1f
                pendingJumpReason = "DRIFT"
                reject(
                    "DRIFT_PENDING", dist, intervalMs,
                    "hAcc=" + hAcc + " hasSpeed=" + hasSpeed + " speedMps=" + speedMps +
                            " dtMs=" + dtSinceLast
                )
                return
            }
            // ★★★ 2026-12-17【每分钟最多 20 点】滚动 60 秒窗口限流，防止高精度帧刷屏
            while (recentAcceptTimes.isNotEmpty() &&
                now - recentAcceptTimes.peekFirst()!! >= RATE_WINDOW_MS
            ) {
                recentAcceptTimes.removeFirst()
            }
            if (recentAcceptTimes.size >= MAX_POINTS_PER_MINUTE) {
                reject("RATE_LIMIT_PER_MIN", dist, intervalMs, "count=" + recentAcceptTimes.size)
                return
            }
            // ★★★ 2026-12-25【线状往返抑制】室内 GPS 漂移 + 真实走路时，每帧只走几米，
            //   单帧规则看不到"绕了 1000m 却原地没动"，这里用 10 分钟窗口的路径/净位移/线宽度拦截。
            if (loiterCheck(now, lng, lat, hasSpeed, speedMps)) {
                // 不入库，但推进锚点：否则下一帧会被 150m 运动门槛或跳点保护误判
                lastSampleAt = now
                lastLng = lng
                lastLat = lat
                reject("LOITER_OSCILLATION", dist, intervalMs, "hAcc=" + hAcc + " loiterMs=" + (now - loiterSinceAt))
                return
            }
            lastSampleAt = now
            append(ctx, now, lng, lat, hAcc, provider)
            recentAcceptTimes.addLast(now)
            lastLng = lng
            lastLat = lat
            Log.i(TAG, "★ 记录轨迹点(运动) t=$now lng=$lng lat=$lat hAcc=$hAcc")
            TrackDebugLog.event(
                "TRACK_ACCEPT",
                "t" to now,
                "lng" to String.format("%.7f", lng),
                "lat" to String.format("%.7f", lat),
                "hAcc" to hAcc,
                "provider" to provider,
                "moving" to MotionDetector.isMoving(),
                "motionSensor" to MotionDetector.isSensorAvailable(),
                "motionAgeMs" to (now - MotionDetector.lastMotionAtMs()),
                "distM" to dist,
                "intervalMs" to intervalMs,
                "speedKmh" to String.format("%.1f", speedKmh),
                "hasSpeed" to hasSpeed,
                "speedMps" to speedMps,
                "sessionFirst" to sessionFirstFix
            )
        } catch (e: Exception) {
            Log.w(TAG, "记录轨迹失败: ${e.message}")
            TrackDebugLog.event("TRACK_ERROR", "error" to e.message)
        } finally {
            if (lock.isHeldByCurrentThread) lock.unlock()
        }
    }

    /**
     * ★★★ 2026-12-25【线状往返抑制】判据与解除条件见 loiterWindow 注释。
     * @return true 表示本帧属于"原地线状往返"（室内 GPS 漂移），应抑制入库。
     */
    private fun loiterCheck(
        now: Long, lng: Double, lat: Double, hasSpeed: Boolean, speedMps: Float
    ): Boolean {
        loiterWindow.addLast(doubleArrayOf(now.toDouble(), lng, lat))
        while (loiterWindow.isNotEmpty() &&
            now - loiterWindow.peekFirst()!![0].toLong() > LOITER_WINDOW_MS
        ) {
            loiterWindow.removeFirst()
        }
        // ★★★ 2026-12-30【真实步行不抑制】分类器处于 WALKING（有硬件步数证据）时一律放行：
        //   12-30 实测 11:30/11:45–12:07/17:46–17:58 三段真实步行被几何判据判成漂移整段吞掉。
        //   用户已确认：真实步行必须记录，室内走动时 GPS 线条漂移可以接受。
        if (MotionDetector.isWalking()) {
            if (loiterActive) {
                loiterActive = false
                TrackDebugLog.event(
                    "TRACK_LOITER_EXIT",
                    "reason" to "WALKING",
                    "heldMs" to (now - loiterSinceAt),
                    "points" to loiterWindow.size
                )
            }
            loiterWindow.clear()
            return false
        }
        if (loiterWindow.size < 8) {
            // ★★★ 2026-12-30【修 7 小时卡死】窗口被静止/长间隔清空后原实现直接 return false，
            //   但 loiterActive 仍为 true；窗口重新攒满就会跳过入口判定、一直返回 true 抑制。
            if (loiterActive) {
                loiterActive = false
                TrackDebugLog.event(
                    "TRACK_LOITER_EXIT",
                    "reason" to "WINDOW_RESET",
                    "heldMs" to (now - loiterSinceAt),
                    "points" to loiterWindow.size
                )
            }
            return false
        }
        val first = loiterWindow.peekFirst() ?: return false
        val spanMs = now - first[0].toLong()
        var path = 0.0
        var px = Double.NaN
        var py = Double.NaN
        var sumX = 0.0
        var sumY = 0.0
        var sumXX = 0.0
        var sumXY = 0.0
        var sumYY = 0.0
        val cosLat = Math.cos(Math.toRadians(first[2]))
        for (p in loiterWindow) {
            if (!px.isNaN()) path += distanceMeters(py, px, p[2], p[1])
            px = p[1]
            py = p[2]
            // 以窗口首点为原点的局部平面坐标（米），用于 PCA 求线带宽
            val mx = (p[1] - first[1]) * 111320.0 * cosLat
            val my = (p[2] - first[2]) * 111320.0
            sumX += mx
            sumY += my
            sumXX += mx * mx
            sumXY += mx * my
            sumYY += my * my
        }
        val n = loiterWindow.size.toDouble()
        val meanX = sumX / n
        val meanY = sumY / n
        val varX = Math.max(0.0, sumXX / n - meanX * meanX)
        val varY = Math.max(0.0, sumYY / n - meanY * meanY)
        val covXY = sumXY / n - meanX * meanY
        val half = (varX - varY) / 2.0
        val disc = Math.max(0.0, half * half + covXY * covXY)
        // 次轴标准差 = 轨迹离"主运动方向"的平均垂直距离，线状往返时很小
        val bandStd = Math.sqrt(Math.max(0.0, (varX + varY) / 2.0 - Math.sqrt(disc)))
        // ★★★ 2026-12-29【多次往返判据】见 LOITER_MIN_CROSSINGS 注释：
        //   把点投影到主轴，统计穿越质心（正负变号）次数与“路径/主轴长度”。
        //   真实去食堂再回来只回头 1 次（ratio 1.5~2.5）；原地漂移来回扫 3 次以上（ratio≥3）。
        val axisAngle = 0.5 * Math.atan2(2.0 * covXY, varX - varY)
        val ux = Math.cos(axisAngle)
        val uy = Math.sin(axisAngle)
        var minProj = Double.MAX_VALUE
        var maxProj = -Double.MAX_VALUE
        var crossings = 0
        var lastSign = 0
        for (p in loiterWindow) {
            val proj = ((p[1] - first[1]) * 111320.0 * cosLat - meanX) * ux +
                        ((p[2] - first[2]) * 111320.0 - meanY) * uy
            if (proj < minProj) minProj = proj
            if (proj > maxProj) maxProj = proj
            val sign = if (proj > 0.0) 1 else -1
            if (lastSign != 0 && sign != lastSign) crossings++
            lastSign = sign
        }
        val extent = Math.max(1.0, maxProj - minProj)
        val pathExtentRatio = path / extent
        val net = distanceMeters(first[2], first[1], lat, lng)
        val centLng = first[1] + meanX / (111320.0 * cosLat)
        val centLat = first[2] + meanY / 111320.0
        val centroidDist = distanceMeters(centLat, centLng, lat, lng)
        val driving = hasSpeed && speedMps >= LOITER_MAX_SPEED_MPS
        if (!loiterActive) {
            if (!driving && spanMs >= LOITER_MIN_SPAN_MS && path >= LOITER_MIN_PATH_M &&
                net <= LOITER_MAX_NET_M && bandStd <= LOITER_MAX_BAND_STD_M &&
                crossings >= LOITER_MIN_CROSSINGS && pathExtentRatio >= LOITER_MIN_PATH_EXTENT_RATIO
            ) {
                loiterActive = true
                loiterSinceAt = now
                TrackDebugLog.event(
                    "TRACK_LOITER_ENTER",
                    "pathM" to path.toInt(),
                    "netM" to net.toInt(),
                    "bandStdM" to String.format("%.1f", bandStd),
                    "spanMs" to spanMs,
                    "points" to loiterWindow.size,
                    "crossings" to crossings,
                    "pathExtentRatio" to String.format("%.2f", pathExtentRatio),
                    "extentM" to extent.toInt()
                )
                return true
            }
            return false
        }
        // ★★★ 2026-12-30【最长持有 3 分钟】兜底：任何路径下都不允许长期卡在抑制态
        if (now - loiterSinceAt > LOITER_MAX_HOLD_MS) {
            loiterActive = false
            TrackDebugLog.event(
                "TRACK_LOITER_EXIT",
                "reason" to "MAX_HOLD",
                "heldMs" to (now - loiterSinceAt),
                "points" to loiterWindow.size
            )
            return false
        }
        if (driving || net > LOITER_RELEASE_NET_M || centroidDist > LOITER_RELEASE_CENTROID_M) {
            loiterActive = false
            // ★ 2026-12-29：退出时清空窗口，避免旧窗口（含出发段）让刚刚起步/继续走的帧立刻再次误入 LOITER
            loiterWindow.clear()
            TrackDebugLog.event(
                "TRACK_LOITER_EXIT",
                "netM" to net.toInt(),
                "centroidDistM" to centroidDist.toInt(),
                "driving" to driving,
                "heldMs" to (now - loiterSinceAt),
                "pathM" to path.toInt(),
                "points" to loiterWindow.size
            )
            return false
        }
        return true
    }

    /** 按时间范围查询轨迹点（含两端）。 */
    fun query(ctx: Context, startMs: Long, endMs: Long, maxPoints: Int): JSONArray {
        val out = JSONArray()
        try {
            lock.lock()
            val f = file(ctx)
            if (!f.exists()) return out
            val all = ArrayList<JSONObject>(256)
            val effStart = maxOf(startMs, System.currentTimeMillis() - MAX_AGE_MS)
            f.bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.forEach { line ->
                    if (line.isBlank()) return@forEach
                    try {
                        val o = JSONObject(line)
                        val t = o.optLong("t", 0)
                        if (t in effStart..endMs) all.add(o)
                    } catch (_: Exception) {
                    }
                }
            }
            if (all.isEmpty()) return out
            all.sortBy { it.optLong("t", 0) }
            val limit = if (maxPoints <= 0) all.size else maxPoints
            if (all.size <= limit) {
                all.forEach { out.put(it) }
                return out
            }
            val step = (all.size - 1).toDouble() / (limit - 1).toDouble()
            for (i in 0 until limit) {
                val idx = Math.round(i * step).toInt().coerceIn(0, all.size - 1)
                out.put(all[idx])
            }
        } catch (e: Exception) {
            Log.w(TAG, "查询轨迹失败: ${e.message}")
        } finally {
            if (lock.isHeldByCurrentThread) lock.unlock()
        }
        return out
    }

    /** 当前文件中的轨迹总条数（诊断用） */
    fun count(ctx: Context): Int {
        val f = file(ctx)
        if (!f.exists()) return 0
        return try {
            var n = 0
            f.bufferedReader(Charsets.UTF_8).useLines { lines -> lines.forEach { if (it.isNotBlank()) n++ } }
            n
        } catch (_: Exception) {
            0
        }
    }

    // ------------------------------------------------------------------ 内部

    private fun ensureLoaded(ctx: Context): Boolean {
        if (lastSampleAt != 0L || !lastLng.isNaN()) return true
        val f = file(ctx)
        if (!f.exists() || f.length() == 0L) {
            lastSampleAt = 0L
            return true
        }
        var lastLine: String? = null
        try {
            f.bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.forEach { if (it.isNotBlank()) lastLine = it }
            }
        } catch (_: Exception) {
        }
        val line = lastLine ?: return true
        try {
            val o = JSONObject(line)
            lastLng = o.optDouble("lng", Double.NaN)
            lastLat = o.optDouble("lat", Double.NaN)
            lastSampleAt = o.optLong("t", 0L)
        } catch (_: Exception) {
        }
        return true
    }

    private fun append(ctx: Context, t: Long, lng: Double, lat: Double,
                       hAcc: Float = -1f, provider: String? = null) {
        val f = file(ctx)
        val obj = JSONObject().put("t", t).put("lng", lng).put("lat", lat)
        // ★ 2026-12-17【落盘补字段】便于事后区分 GPS/网络、按精度回放与渲染端过滤低置信点
        if (hAcc >= 0f) obj.put("hAcc", Math.round(hAcc * 10.0) / 10.0)
        if (!provider.isNullOrBlank()) obj.put("provider", provider)
        FileOutputStream(f, true).use { os ->
            os.write((obj.toString() + "\n").toByteArray(Charsets.UTF_8))
        }
        purgeIfNeeded(f, t)
    }

    private fun purgeIfNeeded(f: File, now: Long) {
        try {
            if (lastPurgeAt != 0L && now - lastPurgeAt < PURGE_INTERVAL_MS) {
                trimByLines(f)
                return
            }
            lastPurgeAt = now
            val cutoff = now - MAX_AGE_MS
            val kept = ArrayList<String>(512)
            var dropped = 0
            f.bufferedReader(Charsets.UTF_8).useLines { lines ->
                lines.forEach { line ->
                    if (line.isBlank()) return@forEach
                    val t = try {
                        JSONObject(line).optLong("t", 0L)
                    } catch (_: Exception) {
                        0L
                    }
                    if (t in 1..cutoff) dropped++ else kept.add(line)
                }
            }
            if (dropped > 0) {
                f.writeText(kept.joinToString("\n") + if (kept.isEmpty()) "" else "\n", Charsets.UTF_8)
                Log.i(TAG, "★ 已覆盖删除 $dropped 条超过 6 个月的轨迹，保留 ${kept.size} 条")
            }
            trimByLines(f)
        } catch (e: Exception) {
            Log.w(TAG, "清理过期轨迹失败: ${e.message}")
        }
    }

    private fun trimByLines(f: File) {
        try {
            val lines = f.bufferedReader(Charsets.UTF_8).readLines()
            if (lines.size <= MAX_LINES) return
            val keep = lines.subList(lines.size - MAX_LINES / 2, lines.size)
            f.writeText(keep.joinToString("\n") + "\n", Charsets.UTF_8)
            Log.i(TAG, "轨迹文件行数超限，已裁剪为最新 ${keep.size} 条")
        } catch (e: Exception) {
            Log.w(TAG, "裁剪轨迹文件失败: ${e.message}")
        }
    }

    private fun distanceMeters(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val r = FloatArray(1)
        Location.distanceBetween(lat1, lng1, lat2, lng2, r)
        return r[0].toDouble()
    }
}

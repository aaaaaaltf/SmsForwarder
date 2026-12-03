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
    private const val MOVING_MAX_HACC = 150.0f
    /** network 点精度上限（米）：华为网络定位 hAcc=50 时实际偏差可达 150m。 */
    private const val NETWORK_MAX_HACC = 30.0f

    /**
     * ★★★ 2026-11-28【BUG C】每次定位启动后的"热身期"：该窗口内只接受 hAcc < 50m 的点。
     *   实测精度切换重启后，LocationClient 会先回一帧**缓存旧坐标**（hAcc 与重启前完全相同），
     *   随后才是精度很差的真实 fix（hAcc=100、与旧点差 56.9m）—— 旧版"首个合格点即关门"
     *   会被缓存帧绕过。改为固定时间窗口，既能挡住坏点，又不影响运动中的正常取点。
     */
    private const val FIRST_FIX_MAX_HACC = 50.0f
    private const val STARTUP_GATE_MS = 20_000L

    /** 轨迹数据最长保留 6 个月（180 天） */
    private const val MAX_AGE_MS = 180L * 24 * 60 * 60 * 1000L

    /** 清理节流：最多每 6 小时检查一次过期数据 */
    private const val PURGE_INTERVAL_MS = 6L * 60 * 60 * 1000L

    /** 行数兜底上限 */
    private const val MAX_LINES = 60000

    private val lock = ReentrantLock()

    private var lastPurgeAt = 0L
    private var lastSampleAt = 0L
    private var lastLng = Double.NaN
    private var lastLat = Double.NaN
    /** ★ 2026-11-28【BUG C】启动热身期截止时刻（ms）；期间 hAcc≥50 的点一律拒绝。 */
    @Volatile private var startupGateUntilMs = 0L

    private fun file(ctx: Context): File = File(ctx.filesDir, FILE_NAME)

    /**
     * ★ 2026-11-28【BUG C】每次定位客户端启动（含冷启动与精度切换重启）后调用，
     *   开启固定 20 秒的"热身期"：只接受 hAcc<50m 的点，避免重启瞬间的缓存帧/坏点入库。
     */
    fun onClientStarted() {
        startupGateUntilMs = System.currentTimeMillis() + STARTUP_GATE_MS
    }

    /**
     * 定位回调入口：由 LocationService 每次定位成功时调用。
     * 所有拒绝原因写入 TrackDebugLog，便于连续几天核对是否真的由运动触发。
     */
    fun onLocation(ctx: Context, lng: Double, lat: Double, hAcc: Float, provider: String?) {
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
        val movingNow = MotionDetector.isMoving()
        val maxHacc = when {
            isNetwork -> NETWORK_MAX_HACC
            movingNow -> MOVING_MAX_HACC
            else -> STATIC_MAX_HACC
        }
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
            val intervalMs = normalizeIntervalSec(SettingUtils.locationTrackIntervalSec) * 1000L
            val dist = if (!lastLng.isNaN() && !lastLat.isNaN())
                distanceMeters(lastLat, lastLng, lat, lng) else -1.0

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
            // 采样节流：未到下一次采样点直接返回（不改 lastSampleAt，保持周期稳定）
            if (lastSampleAt != 0L && now - lastSampleAt < intervalMs) {
                reject("INTERVAL_NOT_DUE", dist, intervalMs, "gap=" + (now - lastSampleAt))
                return
            }
            // 位置判重
            if (dist >= 0.0 && dist < MIN_MOVE_METERS) {
                reject("DIST_TOO_SMALL", dist, intervalMs)
                return
            }
            lastSampleAt = now
            append(ctx, now, lng, lat)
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
                "intervalMs" to intervalMs
            )
        } catch (e: Exception) {
            Log.w(TAG, "记录轨迹失败: ${e.message}")
            TrackDebugLog.event("TRACK_ERROR", "error" to e.message)
        } finally {
            if (lock.isHeldByCurrentThread) lock.unlock()
        }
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

    private fun append(ctx: Context, t: Long, lng: Double, lat: Double) {
        val f = file(ctx)
        val obj = JSONObject().put("t", t).put("lng", lng).put("lat", lat)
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

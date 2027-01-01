package cn.ppps.forwarder.relay

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import cn.ppps.forwarder.utils.Log
import cn.ppps.forwarder.utils.SettingUtils
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Motion detector for location track sampling.
 *
 * Design (2026-11-16, extended 2026-11-17 for battery saving):
 * - Uses the accelerometer to tell moving from stationary. Both test devices keep
 *   emitting accelerometer events with the screen off, so this works in background.
 * - Low-power trigger sensors (SIGNIFICANT_MOTION / MOTION_DETECT) are armed as one-shot
 *   wake sources so the location SDK can be restarted without polling it continuously.
 * - Moving detection runs four parallel signals on the accelerometer (any one triggers):
 *   gravity deviation, discrete jerk (sample-to-sample 3-axis delta), short-window
 *   jitter stddev, and gravity-direction tilt (EMA-smoothed angle change). The tilt channel
 *   covers "magnitude unchanged but direction changed" (phone picked up / turned / body roll),
 *   so any real movement is recognised even at the 0.4 sensitivity tier.
 * - isMoving() is true for MOTION_HOLD_MS after any motion event. Once the phone stays
 *   still for that long, track sampling stops and LocationService may stopLocation().
 * - If no motion sensor is available, degrade to "always moving" so track recording
 *   still works (never silently disable the feature).
 */
object MotionDetector {
    private const val TAG = "MotionDetector"
    private const val GRAVITY = 9.81f
    private const val MOTION_HOLD_MS = 30_000L
    /**
     * ★★★ 2026-12-17【运动判定滞回】12-17 真机：室内手拿/翻手机就 moving=1（全天 1477 次
     *   GPS 回调挂着 moving=1），导致降精度、冻结重启、验证排队 300 次空转。
     *   改为滞回：
     *     进入 moving：最近 30 秒窗口内"有运动的秒桶" ≥8 个，且跨度 ≥15 秒（≈连续走动/骑行）；
     *                  低功耗 TRIGGER 传感器命中直接进入。
     *     退出 moving：连续 60 秒无有效运动（原 30 秒）。
     * ★★★ 2026-12-18【按秒去重】12-18 真机：07:50:06 在家拿起手机，5 秒内原始运动回调
     *   达 584 次（span 5003ms），旧条件"≥8 次命中 + 跨度≥5s"被瞬间满足，全天 MOTION_LATCHED
     *   55 次，家里误开高精度 GPS 产生 195 个漂移假点。改为按"不同的秒"计数：同一秒内再多
     *   回调只算 1 次，30 秒内至少 8 个不同秒有运动、且首尾跨度 ≥15 秒才确认 moving。
     */
    private const val MOTION_EXIT_MS = 60_000L
    private const val MOTION_ENTER_SECONDS = 8
    private const val MOTION_ENTER_SPAN_MS = 15_000L
    private const val MOTION_HIT_WINDOW_MS = 30_000L
    /**
     * ★★★ 2026-11-27【BUG1】连续运动满该时长才算"一段真实行程"，才给一次 GPS 探测窗口。
     *   原实现只要"距上次运动 ≥30s"就把无位移窗口重置成 2 分钟，室内拿起/放下手机
     *   会反复触发高精度 GPS（真机 14 时 30.7 分钟 GPS、0 个轨迹点）。
     *   真实出行是连续运动，30 秒内即可升到 GPS；零散微动只维持低精度。
     */
    private const val MOTION_SEGMENT_PROBE_MS = 30_000L

    /**
     * 可调灵敏度阈值（越小越灵敏）。三路检测共用同一档位，避免用户要记多套数值：
     * - 重力偏离：|模长 - 9.81| > threshold  （起步/急刹/颠簸）
     * - 离散 jerk：相邻采样三轴矢量变化量 > threshold * JERK_FACTOR （加速/换挡/方向变化）
     * - 抖动标准差：短窗内模长 stddev > threshold * STDDEV_FACTOR （持续路面/发动机振动）
     */
    private fun threshold(): Float = SettingUtils.normalizedMotionThreshold()
    private const val MOTION_WAKE_THROTTLE_MS = 5_000L
    private const val MOTION_DEBUG_THROTTLE_MS = 1_000L
    /** ★ 2026-11-24 传感器批处理最大延迟：1 秒内攒够数据再上报，降低息屏唤醒频率 */
    private const val SENSOR_BATCH_LATENCY_US = 1_000_000
    /**
     * ★ 2026-11-20 TILT 独立日志节流：路1 与路4 常在同一帧同时命中，共用 1 秒节流会把
     *   TILT 全部吞掉（只剩 GRAVITY 记录），无法确认方向检测是否真的在执行。
     */
    private const val MOTION_TILT_DEBUG_THROTTLE_MS = 5_000L
    /** 离散 jerk 阈值倍数（与 threshold 同量纲 m/s²，直觉一致）。 */
    private const val JERK_FACTOR = 1.0f
    /** 抖动标准差阈值倍数；0.4 档≈0.20、0.8 档≈0.40 m/s²，静止噪声远低于此。 */
    private const val STDDEV_FACTOR = 0.5f
    /** 小于该间隔的相邻样本跳过，避免高采样率下噪声被放大成 jerk。 */
    private const val MIN_SAMPLE_INTERVAL_MS = 10L
    private const val WINDOW_SIZE = 24
    private const val WINDOW_WARMUP = 8
    /**
     * ★ 2026-11-20 重力方向阈值倍数（度）：threshold * 4，即 0.4档≈1.6°、0.8档≈3.2°、2.0档≈8°。
     *   补"加速度模长几乎不变、但重力方向变了"的漏判（手机被拿起、转向、车身侧倾/上下坡）。
     *   用户要求"只要手机发生任何移动就触发"，故该路灵敏度最高。
     */
    private const val TILT_DEG_FACTOR = 4.0f
    /** 方向检测 EMA 平滑系数：越小越平滑，抑制静止时逐帧 1~3° 的加速度计方向噪声导致误触发。 */
    private const val TILT_EMA_ALPHA = 0.2f

    private var sensorManager: SensorManager? = null
    /** 真实运动事件时间；0 表示启动后尚未检测到运动，不能当成 moving。 */
    private var lastMotionAt = 0L
    /** 静止计时锚点：真实运动时间优先，否则用服务启动时间。 */
    private var idleAnchorAt = 0L
    /** ★ 2026-11-22 方案C：最后一次「实际位移 ≥25 米」的时间；0 表示本次启动后尚未验证过位移。 */
    private var lastMovedAt = 0L
    /**
     * ★ 2026-12-07：最后一次「小位移 ≥25 米」的时间（2026-12-09 由 12 米提高，避免室内 GPS 漂移续期）。
     *   用途：出发起步时坐标往往先跨 10~24 米、还没到记录的 25 米，
     *   旧逻辑据此判"原地活动"把 GPS 降掉（12-07 08:14:53 断档 305 米的直接原因）。
     *   小位移只用于"别误降精度"，不参与轨迹入库判定。
     */
    private var lastMinorMovedAt = 0L
    /** ★ 2026-11-22 方案C：本段连续运动的起始时间，用于识别「一直在动但原地没挪窝」。 */
    private var motionSegmentStartAt = 0L
    /** ★ 2026-11-27 BUG1：当前运动段的起点（连续运动开始时间，仅用于判定是否已持续 30s）。 */
    private var segmentStartAt = 0L
    /** ★ 2026-11-27 BUG1：本段是否已获得 GPS 探测窗口（连续运动满 30s 或已确认 ≥25m 位移）。 */
    private var segmentProbeGranted = false
    private var lastWakeNotifyAt = 0L
    private var lastDebugAt = 0L
    /** TILT 专用日志时间戳，避免被 GRAVITY 的同帧记录节流吞掉 */
    private var lastTiltDebugAt = 0L
    private var started = false
    private var sensorAvailable = false
    private var motionListener: ((String) -> Unit)? = null
    private val triggerSensors = ArrayList<Sensor>(2)

    // ★ 2026-12-17【运动判定滞回】是否已确认进入 moving，以及最近 30 秒内有运动的"秒桶"(epochSecond)
    private var movingLatched = false
    /** ★ 2026-12-22 确认进入 moving 的时刻；LocationService 用它识别"刚起步"的 2 分钟保护窗 */
    private var movingLatchedAt = 0L
    private val recentMotionHits = java.util.ArrayDeque<Long>()

    // 三路检测用的采样状态
    private var prevX = 0f
    private var prevY = 0f
    private var prevZ = 0f
    private var prevTsNs = 0L
    private var hasPrev = false
    private val magWindow = FloatArray(WINDOW_SIZE)
    private var windowCount = 0
    private var windowIndex = 0

    // 第四路：重力方向（EMA 平滑后的三轴矢量）——检测倾斜/转向/被拿起
    private var tiltX = 0f
    private var tiltY = 0f
    private var tiltZ = 0f
    private var tiltInit = false

    private val listener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val v = e.values
            if (v.size < 3) return
            val x = v[0]
            val y = v[1]
            val z = v[2]
            val magnitude = sqrt(x * x + y * y + z * z)
            val tsNs = e.timestamp
            val t = threshold()

            // 路1：重力偏离（原逻辑，捕捉起步/急刹/颠簸的大幅动作）
            // ★ 2026-11-20 修复「TILT 被路1 短路」：原先命中即 return，本帧直接跳过路2~路4。
            //   实际拿起/走动/骑行时绝大多数帧都会命中路1（今天 18:49 后 87 条运动事件中
            //   62 条是 GRAVITY），导致重力方向检测几乎从未执行。现在路1 只标记运动，不再
            //   提前返回；后续通道照常评估（路2/3 仍跳过以免同帧重复上报，路4 必须执行）。
            val gravityHit = abs(magnitude - GRAVITY) > t
            if (gravityHit) {
                onMotion("ACC", magnitude, "GRAVITY")
            }

            // 路2：离散 jerk —— 相邻两次采样的三轴矢量变化量
            var jerk = 0f
            if (!gravityHit && hasPrev && tsNs - prevTsNs >= MIN_SAMPLE_INTERVAL_MS * 1_000_000L) {
                val dx = x - prevX
                val dy = y - prevY
                val dz = z - prevZ
                jerk = sqrt(dx * dx + dy * dy + dz * dz)
                if (jerk > t * JERK_FACTOR) {
                    onMotion("ACC", magnitude, "JERK", jerk = jerk)
                }
            }
            updateSamples(x, y, z, magnitude, tsNs)
            // ★★★ 2026-12-20 被动活动分类器：只用主回调做重力姿态追踪（低采样，几乎零开销）
            ActivityClassifier.onAccelSample(x, y, z)

            // 路3：短窗抖动标准差 —— 匀速行车时靠持续微振动识别
            if (!gravityHit && windowCount >= WINDOW_WARMUP) {
                val stddev = windowStddev()
                if (stddev > t * STDDEV_FACTOR) {
                    onMotion("ACC", magnitude, "JITTER", stddev = stddev)
                }
            }

            // 路4：重力方向变化 —— 模长几乎不变、但重力方向变了（拿起/转向/车身侧倾/上下坡）
            //   ★ 不受路1 影响：即使本帧已判 GRAVITY 也照常计算方向角，保证"任何方向变化"都能被看到。
            val tiltDeg = updateTiltAngle(x, y, z)
            if (tiltDeg > t * TILT_DEG_FACTOR) {
                onMotion("ACC", magnitude, "TILT", tiltDeg = tiltDeg)
            }
        }

        override fun onAccuracyChanged(s: Sensor?, a: Int) { }
    }

    private fun updateSamples(x: Float, y: Float, z: Float, magnitude: Float, tsNs: Long) {
        prevX = x
        prevY = y
        prevZ = z
        prevTsNs = tsNs
        hasPrev = true
        magWindow[windowIndex] = magnitude
        windowIndex = (windowIndex + 1) % WINDOW_SIZE
        if (windowCount < WINDOW_SIZE) windowCount++
    }

    /**
     * ★ 2026-11-20 重力方向检测：三轴做 EMA 低通平滑后，计算本帧相对上帧的方向夹角（度）。
     * 用 EMA 抑制静止时逐帧 1~3° 的方向噪声，只保留真实倾斜/转向；首帧只建基线返回 0。
     */
    private fun updateTiltAngle(x: Float, y: Float, z: Float): Float {
        if (!tiltInit) {
            tiltX = x; tiltY = y; tiltZ = z
            tiltInit = true
            return 0f
        }
        val preX = tiltX; val preY = tiltY; val preZ = tiltZ
        tiltX += TILT_EMA_ALPHA * (x - tiltX)
        tiltY += TILT_EMA_ALPHA * (y - tiltY)
        tiltZ += TILT_EMA_ALPHA * (z - tiltZ)
        val m1 = sqrt(preX * preX + preY * preY + preZ * preZ)
        val m2 = sqrt(tiltX * tiltX + tiltY * tiltY + tiltZ * tiltZ)
        if (m1 < 1f || m2 < 1f) return 0f
        val dot = (preX * tiltX + preY * tiltY + preZ * tiltZ) / (m1 * m2)
        return acos(dot.coerceIn(-1f, 1f)) * 180f / PI.toFloat()
    }

    private fun resetSamplingState() {
        prevX = 0f
        prevY = 0f
        prevZ = 0f
        prevTsNs = 0L
        hasPrev = false
        magWindow.fill(0f)
        windowCount = 0
        windowIndex = 0
        tiltX = 0f
        tiltY = 0f
        tiltZ = 0f
        tiltInit = false
    }

    private fun windowStddev(): Float {
        if (windowCount <= 0) return 0f
        var sum = 0.0
        for (i in 0 until windowCount) sum += magWindow[i]
        val mean = sum / windowCount
        var varSum = 0.0
        for (i in 0 until windowCount) {
            val d = magWindow[i] - mean
            varSum += d * d
        }
        return sqrt(varSum / windowCount).toFloat()
    }

    private val triggerListener = object : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent) {
            val sensor = event.sensor
            onMotion("TRIGGER_" + sensor.type, 0f, "TRIGGER")
            armTrigger(sensor)
        }
    }

    /** Called by LocationService; source is ACC / TRIGGER_xxx. */
    fun setMotionListener(listener: ((String) -> Unit)?) {
        motionListener = listener
    }

    /** Start listening. Safe to call repeatedly. */
    fun start(ctx: Context) {
        if (started) return
        val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
        if (sm == null) {
            sensorAvailable = false
            Log.w(TAG, "★ no sensor manager, degrade to always-moving")
            return
        }
        sensorManager = sm
        if (idleAnchorAt <= 0L) idleAnchorAt = System.currentTimeMillis()
        // ★ 2026-11-27【BUG1】新进程/新服务从"无运动段"开始，避免残留上一轮的探测资格。
        segmentStartAt = 0L
        segmentProbeGranted = false
        movingLatched = false
        movingLatchedAt = 0L
        recentMotionHits.clear()
        resetSamplingState()

        val acc = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        if (acc != null) {
            // ★ 2026-11-24 省电：优先用批处理模式，让传感器硬件攒 1 秒再批量上报，
            //   减少息屏静止时 CPU 被 5Hz 回调频繁唤醒（对应系统"后台频繁刷新、耗电过快"提示）。
            //   设备不支持批处理时回退到普通注册，运动判定最多延迟 1 秒。
            val batched = try {
                sm.registerListener(listener, acc, SensorManager.SENSOR_DELAY_NORMAL, SENSOR_BATCH_LATENCY_US)
            } catch (e: Exception) {
                false
            }
            if (!batched) {
                sm.registerListener(listener, acc, SensorManager.SENSOR_DELAY_NORMAL)
            }
            sensorAvailable = true
            Log.i(TAG, "★ motion detector started batched=$batched")
        } else {
            Log.w(TAG, "★ no accelerometer, try trigger sensors")
        }

        armTriggerSensor(sm, Sensor.TYPE_SIGNIFICANT_MOTION)
        armTriggerSensor(sm, Sensor.TYPE_MOTION_DETECT)

        started = true
        TrackDebugLog.event(
            "MOTION_DETECTOR_START",
            "acc" to (acc != null),
            "triggerCount" to triggerSensors.size,
            "sensorAvailable" to sensorAvailable,
            "lastMotionAt" to lastMotionAt,
            "idleAnchorAt" to idleAnchorAt
        )
        // ★★★ 2026-12-20 被动活动分类器（只做特征日志与三态标注，不接管任何 GPS 策略）
        ActivityClassifier.start(ctx, sm)
    }

    /** Stop listening. */
    fun stop() {
        if (!started) return
        try {
            sensorManager?.unregisterListener(listener)
            triggerSensors.forEach { sensorManager?.cancelTriggerSensor(triggerListener, it) }
        } catch (e: Exception) {
            Log.w(TAG, "unregister failed: ${e.message}")
        }
        triggerSensors.clear()
        started = false
        ActivityClassifier.stop()
        movingLatched = false
        recentMotionHits.clear()
        motionListener = null
        Log.i(TAG, "★ motion detector stopped")
        TrackDebugLog.event("MOTION_DETECTOR_STOP", "sensorAvailable" to sensorAvailable)
    }

    /** True while moving (or shortly after motion), false when stationary. */
    fun isMoving(): Boolean {
        if (!sensorAvailable) return true
        if (lastMotionAt <= 0L) return false
        val now = System.currentTimeMillis()
        // ★ 2026-12-17【滞回】未确认进入 moving 前一律 false；确认后连续 60 秒无运动才退出
        if (!movingLatched) return false
        if (now - lastMotionAt >= MOTION_EXIT_MS) {
            movingLatched = false
            movingLatchedAt = 0L
            recentMotionHits.clear()
            return false
        }
        return true
    }

    /** LocationService uses this to decide whether the location SDK may be stopped. */
    fun isIdleFor(ms: Long): Boolean {
        if (!sensorAvailable) return false
        if (isMoving()) return false
        val anchor = if (lastMotionAt > idleAnchorAt) lastMotionAt else idleAnchorAt
        if (anchor <= 0L) return false
        return System.currentTimeMillis() - anchor >= ms
    }

    fun lastMotionAtMs(): Long = lastMotionAt

    /**
     * ★★★ 2026-12-22 距"确认进入运动"过去了多久（毫秒）。
     *   用途：12-22 08:29:57 刚出门就 VERIFY_TIMEOUT 被判 INDOOR，GPS 直接关掉 60 秒，
     *   08:29:48→08:31:43 空档 115 秒。LocationService 用这个年龄识别"刚起步"，超时改判 UNKNOWN。
     *   从未 latch 过返回 Long.MAX_VALUE。
     */
    fun latchedAgeMs(): Long =
        if (!movingLatched || movingLatchedAt <= 0L) Long.MAX_VALUE
        else System.currentTimeMillis() - movingLatchedAt

    fun idleAnchorAtMs(): Long = idleAnchorAt

    fun lastMovedAtMs(): Long = lastMovedAt

    /**
     * ★ 2026-11-22 方案C：本次运动已持续 [ms]，但期间没有任何「≥25 米」的真实位移。
     *
     * 用途：室内手持、滑动屏幕、把手机从桌上拿起都会持续命中运动事件，但它们并不构成移动。
     * 这种情况下没必要开高精度 GPS（5 秒一次），应退回低精度/省电，等真的走出 25 米再升回来。
     * 运动段刚开始时返回 false，给 GPS 留出 [ms] 的试探窗口，避免起步就降精度。
     */
    fun isMovingWithoutDisplacement(ms: Long): Boolean {
        if (!isMoving()) return false
        // ★★★ 2026-11-27【BUG1】本段还没有获得 GPS 探测窗口（连续运动不足 30s、也没有确认位移）
        //   ⇒ 一律视为"无位移"，不升 GPS。否则拿起手机 1~2 秒就能把精度抬到 FINE，
        //   随后降级、再拿起再升，形成 14 时那种 30 分钟 GPS 空转。
        if (!segmentProbeGranted) return true
        // ★ 2026-12-07 小位移（≥25 米）也算"位置在变"，防止起步阶段被误降精度
        var base = motionSegmentStartAt
        if (lastMovedAt > base) base = lastMovedAt
        if (lastMinorMovedAt > base) base = lastMinorMovedAt
        if (base <= 0L) return false
        return System.currentTimeMillis() - base >= ms
    }

    /** ★ 2026-12-07 定位回调检测到 ≥25 米位移时调用（2026-12-09 由 12 米提高）：仅用于阻止"无位移降级"，不入库。 */
    fun noteMinorMoved(distMeters: Double, provider: String?) {
        lastMinorMovedAt = System.currentTimeMillis()
        TrackDebugLog.event(
            "LOCATION_MINOR_MOVED",
            "distM" to String.format("%.1f", distMeters),
            "provider" to provider
        )
    }

    /**
     * ★ 2026-11-22：重新开始一轮「是否有真实位移」的观察窗口。
     *   原因：降为低精度后华为 network 只返回恒定兜底点（hAcc=500）并被精度过滤拒绝，
     *   noteLocationMoved 永远不会触发，高精度会永久锁死。LocationService 据此周期性
     *   用 GPS 重新试探一轮，真正走动了就能自动恢复。
     */
    fun restartDisplacementWindow() {
        motionSegmentStartAt = System.currentTimeMillis()
        // ★ 2026-11-27【BUG1】这是 LocationService 主动发起的 GPS 试探，必须同时授予探测窗口，
        //   否则 isMovingWithoutDisplacement() 会一直返回 true，试探永远升不到高精度。
        segmentProbeGranted = true
    }

    fun isSensorAvailable(): Boolean = sensorAvailable

    /**
     * ★ 2026-11-18「移动即记录」：由定位回调在检测到【位置确实变化】时反向调用。
     *
     * 背景：匀速行车 + 手持稳定时加速度计几乎读不到变化，单靠加速度会得到两条误判：
     *   ① LocationTrackStore 因 !isMoving() 直接 NOT_MOVING 拒绝记录；
     *   ② LocationService 判静止 60 秒后停掉定位 SDK，连回调都没有。
     * 位置变化是"手机真的在动"最可靠的证据，因此这里把运动状态续期，使 isMoving() 为真、
     * 且 idleAnchor 同步刷新，避免刚记一个点就被判静止停 SDK。不触发 wake listener
     * （避免精度切换/重启 SDK 的重入），只做状态续期 + 留痕。
     */
    fun noteLocationMoved(distMeters: Double, provider: String?) {
        val now = System.currentTimeMillis()
        // ★ 2026-12-17 真实位移 ≥25m 是比加速度计更可靠的移动证据，直接确认 moving
        if (!movingLatched) {
            movingLatched = true
            movingLatchedAt = now
            TrackDebugLog.event("MOTION_LATCHED", "source" to (provider ?: "location"), "reason" to "LOCATION_MOVED")
        }
        lastMotionAt = now
        idleAnchorAt = now
        // ★ 2026-11-22 方案C：位置确实挪了 ≥25 米，重置"无位移"计时，允许继续使用高精度 GPS。
        lastMovedAt = now
        // ★ 2026-11-27【BUG1】已确认真实位移 ⇒ 本段获得探测资格（后续保持高精度，直到下一段）。
        segmentProbeGranted = true
        TrackDebugLog.event(
            "LOCATION_MOVED_WAKE",
            "distM" to String.format("%.1f", distMeters),
            "provider" to provider,
            "lastMotionAt" to lastMotionAt
        )
    }

    /**
     * ★★★ 2026-12-21 把定位帧的 GPS 速度传给被动分类器：
     *   仅用于 ACTIVITY_FEATURE 标注 / 排除车程（speed>2.2m/s 不判 WALKING），
     *   不影响原有运动判定与定位策略。
     */
    fun noteGpsSpeed(hasSpeed: Boolean, speedMps: Float, provider: String?) {
        ActivityClassifier.onGpsSpeed(hasSpeed, speedMps, provider)
    }

    /**
     * ★★★ 2026-12-30【LOITER 放行真实步行】供 LocationTrackStore 查询被动分类器当前状态。
     *   WALKING（有硬件步数证据）时轨迹必须入库，不得被 LOITER 线状往返抑制吞掉：
     *   12-29 的 17:33/18:06 与 12-30 的 11:30、11:45–12:07、17:46–17:58 都是真实步行却
     *   被几何判据判成"漂移"。用户已确认：真实步行一律记录，室内漂移线条可以接受。
     */
    fun isWalking(): Boolean = ActivityClassifier.stateName() == "WALKING"

    private fun onMotion(source: String, magnitude: Float,
                         reason: String = "GRAVITY",
                         jerk: Float = 0f, stddev: Float = 0f, tiltDeg: Float = 0f) {
        val now = System.currentTimeMillis()
        // ★★★ 2026-12-20 被动活动分类器：任何运动事件仅触发一次探测窗（不改变原有运动/定位逻辑）
        ActivityClassifier.onMotion(reason)
        // ★ 2026-12-18【滞回·按秒去重】30 秒窗口内"有运动的秒桶" ≥8 个且跨度 ≥15 秒才确认 moving；
        //   同一秒内无论回调多少次只计 1 次。低功耗 TRIGGER 传感器命中直接确认。
        if (source.startsWith("TRIGGER_")) {
            if (!movingLatched) {
                movingLatched = true
                movingLatchedAt = now
                TrackDebugLog.event("MOTION_LATCHED", "source" to source, "reason" to "TRIGGER")
            }
        } else {
            val sec = now / 1000L
            if (recentMotionHits.isEmpty() || recentMotionHits.peekLast() != sec) {
                recentMotionHits.addLast(sec)
            }
            while (recentMotionHits.isNotEmpty() &&
                now - recentMotionHits.peekFirst()!! * 1000L > MOTION_HIT_WINDOW_MS) {
                recentMotionHits.removeFirst()
            }
            if (!movingLatched && recentMotionHits.size >= MOTION_ENTER_SECONDS &&
                now - recentMotionHits.peekFirst()!! * 1000L >= MOTION_ENTER_SPAN_MS) {
                movingLatched = true
                movingLatchedAt = now
                val span = now - recentMotionHits.peekFirst()!! * 1000L
                TrackDebugLog.event(
                    "MOTION_LATCHED",
                    "source" to source,
                    "seconds" to recentMotionHits.size,
                    "spanMs" to span
                )
            }
        }
        // ★★★ 2026-11-27【BUG1】新运动段不再立即重置"无位移"窗口（原实现在这里写
        //   motionSegmentStartAt = now，等于每次拿起手机都发一张 2 分钟的 GPS 通行证）。
        //   现在只记录段起点，等"连续运动满 30 秒"才授予探测窗口；零散微动维持低精度。
        val newSegment = lastMotionAt <= 0L || now - lastMotionAt >= MOTION_HOLD_MS
        if (newSegment) {
            segmentStartAt = now
            segmentProbeGranted = false
        }
        lastMotionAt = now
        idleAnchorAt = now
        if (!segmentProbeGranted && segmentStartAt > 0L
            && now - segmentStartAt >= MOTION_SEGMENT_PROBE_MS) {
            segmentProbeGranted = true
            motionSegmentStartAt = now
            TrackDebugLog.event(
                "MOTION_SEGMENT_PROBE",
                "source" to source,
                "segmentMs" to (now - segmentStartAt),
                "lastMovedAt" to lastMovedAt
            )
            // 主动通知一次（不受 5 秒节流限制）：让 LocationService 立即升到 GPS，
            // 而不是等到下一帧永远命中不了的运动事件或 30 秒巡检。
            val probeListener = motionListener
            if (probeListener != null) {
                lastWakeNotifyAt = now
                try {
                    probeListener(source + "_SEGMENT")
                } catch (e: Exception) {
                    Log.w(TAG, "motion listener failed: ${e.message}")
                }
            }
        }
        val listener = motionListener
        if (listener != null && movingLatched && now - lastWakeNotifyAt >= MOTION_WAKE_THROTTLE_MS) {
            lastWakeNotifyAt = now
            try {
                listener(source)
            } catch (e: Exception) {
                Log.w(TAG, "motion listener failed: ${e.message}")
            }
        }
        // ★ 2026-11-20 TILT 走独立 5 秒窗口：它与 GRAVITY 常在同一帧命中，若共用 1 秒节流，
        //   日志里只会看到 GRAVITY，TILT 永远"不出现"，无法判断方向检测是否生效。
        val tiltLogDue = reason == "TILT" && now - lastTiltDebugAt >= MOTION_TILT_DEBUG_THROTTLE_MS
        if (tiltLogDue) lastTiltDebugAt = now
        if (tiltLogDue || now - lastDebugAt >= MOTION_DEBUG_THROTTLE_MS) {
            lastDebugAt = now
            TrackDebugLog.event(
                "MOTION_EVENT",
                "source" to source,
                "reason" to reason,
                "magnitude" to String.format("%.3f", magnitude),
                "jerk" to String.format("%.3f", jerk),
                "jitterStd" to String.format("%.3f", stddev),
                "tiltDeg" to String.format("%.2f", tiltDeg),
                "threshold" to threshold(),
                "moving" to isMoving(),
                "sensorAvailable" to sensorAvailable
            )
        }
    }

    private fun armTriggerSensor(sm: SensorManager, type: Int) {
        try {
            val sensor = sm.getSensorList(type).firstOrNull { it.isWakeUpSensor }
                ?: sm.getDefaultSensor(type)
                ?: return
            if (armTrigger(sm, sensor) && !triggerSensors.contains(sensor)) {
                triggerSensors.add(sensor)
            }
        } catch (e: Exception) {
            Log.w(TAG, "arm trigger $type failed: ${e.message}")
        }
    }

    private fun armTrigger(sm: SensorManager, sensor: Sensor): Boolean = try {
        sm.requestTriggerSensor(triggerListener, sensor)
    } catch (e: Exception) {
        Log.w(TAG, "requestTriggerSensor failed: ${e.message}")
        false
    }

    private fun armTrigger(sensor: Sensor) {
        val sm = sensorManager ?: return
        armTrigger(sm, sensor)
    }

    /**
     * ★★★ 2026-12-20【ActivityClassifier · 被动采集版】
     *   目的：区分 WALKING（步行）/ PHONE_USE（拿着手机躺着/坐着玩）/ STILL（静止），
     *   为后续是否接管 MOTION_LATCHED / preciseMoving 闸门采集两天区分度数据。
     *   ★ 本阶段只读、不写：不改动任何现有 GPS 策略、不参与 isMoving()/isIdleFor() 判定。
     *
     *   采样策略（省电）：
     *     - 平时主加速度计仍是 NORMAL(≈5Hz)+1s 批处理，只顺带做重力姿态追踪（1Hz 取样存 12s）。
     *     - 触发 6 秒探测窗时才临时注册 GAME(50Hz) 监听，窗结束后立即注销：
     *         1) 任何运动事件后（步行/手持时按状态冷却 2s/5s/15s）；
     *         2) WALKING 状态下连续探测（间隔 2s）；
     *         3) 亮屏期间每 60 秒一次；息屏静止每 10 分钟一次基线。
     *     - 步态：优先硬件 TYPE_STEP_DETECTOR（若注册成功），否则用 50Hz 加速度做软件峰值计步；
     *       两者都记进日志（stepsHw/stepsSw）便于校准。
     *     - 周期性：6 秒加速度模长去均值后做 1.20~2.50Hz DFT，取最大幅度/能量比。
     *     - 姿态：EMA 重力方向每秒取样，最近 10 秒相对平均方向的 RMS 夹角（度）。
     *   判定（滑窗 6s，状态切换需连续 2 个窗口）：
     *     WALKING  : (steps>=6 且步间隔 CV<0.35) 或 (periodicRatio>=0.35 且 peakAmp>=0.30)
     *     PHONE_USE: screenOn 且 (steps<=1 且 periodicRatio<0.20 且 10s 重力 RMS 变化 <3°)
     *     其余      : STILL
     *   日志：
     *     ACTIVITY_CLASSIFIER_START / ACTIVITY_CLASSIFIER_STOP
     *     ACTIVITY_FEATURE（每个探测窗一行，含全部特征 + 当前状态）
     *     ACTIVITY_STATE（状态切换时一行）
     */
    private object ActivityClassifier {
        private const val TAG_C = "ActivityClassifier"
        private const val PROBE_WINDOW_MS = 6_000L
        private const val PROBE_TIMEOUT_MS = 6_600L
        private const val PROBE_MIN_SAMPLES = 80
        private const val PROBE_MIN_SPAN_MS = 4_000L
        private const val MAX_PROBE_SAMPLES = 700
        private const val SCHEDULER_TICK_MS = 2_000L
        private const val WALK_MIN_STEPS = 6
        private const val WALK_MAX_CV = 0.35f
        /**
         * ★★★ 2026-12-21 首日数据校准（12-21 1055 窗）：
         *   软件计步 stepsSw 在真实步行(中位 9)与车程(中位 8)完全重叠（车/电动车路面振动被当步频），
         *   原规则 walkEvidence 命中 步行 44% / 车程 45%。改为：
         *   - 有硬件 STEP_DETECTOR 时：steps>=6 且 CV<0.35（硬件已滤车辆振动）；
         *   - 无硬件权限时：在上式基础上再加 peakAmp>=0.8 且 periodicRatio>=0.15（压低车程误报到 ~7%）；
         *   - 另保留高置信度周期分支：periodicRatio>=0.35 且 peakAmp>=1.0；
         *   - 车速排除：最近 30 秒内 GPS speed>2.2m/s(≈8km/h) 直接判 VEHICLE，不判 WALKING。
         */
        private const val HW_WALK_MAX_CV = 0.35f
        private const val SW_WALK_PEAK_AMP_MIN = 0.8f
        private const val SW_WALK_PERIODIC_MIN = 0.15f
        private const val HIGH_CONF_PERIODIC_MIN = 0.35f
        private const val HIGH_CONF_PEAK_AMP_MIN = 1.0f
        private const val PHONE_PERIODIC_RATIO_MAX = 0.20f
        private const val PHONE_MAX_HW_STEPS = 1
        private const val GRAVITY_STABLE_DEG = 3.0f
        private const val GRAVITY_HISTORY_MS = 10_000L
        private const val VEHICLE_SPEED_MPS = 2.2f
        private const val GPS_SPEED_FRESH_MS = 30_000L
        /**
         * ★★★ 2026-12-22【车程滞回】12-22 真机：08:38:23 等红灯 54 秒、20:01/20:05 各停 38 秒，
         *   一停车 GPS 速度归 0 就从 VEHICLE 掉到 PHONE_USE/STILL，一天掉 4 次（VEHICLE 只认出 12.9 分钟）。
         *   进入 VEHICLE 后，只要最近 [VEHICLE_HOLD_MS] 内出现过 >2.2m/s 的速度就保持车程，
         *   连续 2 分钟没有速度证据才退出；若当前窗口出现明确步行证据则立即让位。
         */
        private const val VEHICLE_HOLD_MS = 120_000L
        private const val WALK_HITS_ENTER = 2
        private const val PHONE_HITS_ENTER = 2
        private const val STILL_HITS_ENTER = 2
        private const val VEHICLE_HITS_ENTER = 2
        /**
         * ★★★ 2026-12-22【步行滑窗确认】12-22 真机：19:24–19:40 真实步行 16 分钟（1278m 往返），
         *   84 个探测窗里只有 13 个 stepsHw>=6，旧的"连续 2 窗"要求把稀疏证据全滤掉，
         *   全天只认出 20 秒 WALKING。改为滑窗多数表决：
         *     进入：最近 3 窗中 ≥2 窗有步行证据；
         *     退出：连续 3 窗无步行证据。
         */
        private const val WALK_WINDOW_SIZE = 3
        private const val WALK_ENTER_HITS = 2
        private const val WALK_EXIT_MISSES = 3
        /** 累计步数（TYPE_STEP_COUNTER）样本保留时长与最小折算跨度 */
        private const val STEP_COUNTER_KEEP_MS = 60_000L
        private const val STEP_RATE_MIN_SPAN_MS = 6_000L
        /**
         * ★ 2026-12-23 最后一个计步样本的最大年龄：超过它说明"最近没在计步"（传感器有变化才上报），
         *   不能再拿旧样本折算，否则静止时会被判成步行。
         */
        private const val STEP_SAMPLE_FRESH_MS = 10_000L
        private const val COOLDOWN_WALK_MS = 2_000L
        private const val COOLDOWN_MOVING_MS = 5_000L
        private const val COOLDOWN_IDLE_MS = 15_000L
        private const val SCREEN_ON_INTERVAL_MS = 60_000L
        private const val IDLE_INTERVAL_MS = 600_000L
        private const val GRAVITY_SAMPLE_INTERVAL_MS = 1_000L
        private const val MAX_STEP_HISTORY_MS = 60_000L

        private var handler: Handler? = null
        private var appCtx: Context? = null
        private var sm: SensorManager? = null
        private var started = false
        private var probing = false
        private var finishPosted = false
        private var probeTrigger = ""
        private var probeStartElapsed = 0L
        private var lastProbeEndElapsed = 0L
        private var pendingMotion = false
        private var pendingMotionReason = ""
        private val probeSamples = ArrayList<FloatArray>(MAX_PROBE_SAMPLES)

        @Volatile private var state = "STILL"
        private var walkHits = 0
        private var phoneHits = 0
        private var stillHits = 0
        private var vehicleHits = 0
        @Volatile private var lastGpsSpeedMps = -1f
        @Volatile private var lastGpsSpeedAtElapsed = 0L

        // 重力姿态追踪（来自主加速度计低采样回调）
        private var gravityInit = false
        private var gxS = 0f
        private var gyS = 0f
        private var gzS = 0f
        private var lastGravitySampleElapsed = 0L
        /** [tElapsedMs, ux, uy, uz] 单位重力向量，最多 12 秒 */
        private val gravityHistory = java.util.ArrayDeque<FloatArray>()

        // 硬件步态检测（可选；未授权时注册失败自动退回软件计步）
        private var stepSensorRegistered = false
        private val stepTimes = java.util.ArrayDeque<Long>()
        /**
         * ★★★ 2026-12-22【累计计步】事件型 STEP_DETECTOR 在华为上按批下发，探测窗内经常读到 0 步
         *   （12-22：80.6% 窗口 stepsHw=0）。STEP_COUNTER 返回"开机以来累计步数"，批处理不丢步：
         *   用最近 60 秒的累计增量折算步频，再乘以探测窗长度得到窗口步数。
         */
        private var stepCounterRegistered = false
        private var stepCounterPrimed = false
        private var stepCounterBase = 0f
        /** [elapsedMs, 相对基线的累计步数]，最多保留 60 秒 */
        private val stepCounterSamples = java.util.ArrayDeque<FloatArray>()
        /** 最近 3 个探测窗的步行证据，用于滑窗多数表决 */
        private val walkRecent = java.util.ArrayDeque<Boolean>()
        /** 最近一次"GPS 速度 > 车程阈值"的时刻，用于车程滞回 */
        private var lastVehicleSpeedAtElapsed = 0L

        private val stepListener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (!started) return
                val v = event.values
                if (v.isEmpty()) return
                val n = if (v[0] >= 0.5f) v[0].toInt().coerceIn(1, 5) else 1
                val nowEl = SystemClock.elapsedRealtime()
                for (i in 0 until n) stepTimes.addLast(nowEl)
                trimStepTimes(nowEl)
            }

            override fun onAccuracyChanged(s: Sensor?, a: Int) {}
        }

        /**
         * ★★★ 2026-12-22 累计步数监听：只记录 (时刻, 累计步数) 样本，窗口步数由 [hwStepsEstimate] 折算。
         *   首个样本只建立基线（否则会把"开机以来"的总步数当成这段时间的步数）。
         */
        private val stepCounterListener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (!started) return
                val v = event.values
                if (v.isEmpty()) return
                val nowEl = SystemClock.elapsedRealtime()
                if (!stepCounterPrimed) {
                    stepCounterPrimed = true
                    stepCounterBase = v[0]
                }
                stepCounterSamples.addLast(floatArrayOf(nowEl.toFloat(), v[0] - stepCounterBase))
                while (stepCounterSamples.isNotEmpty() &&
                    nowEl - stepCounterSamples.peekFirst()!![0].toLong() > STEP_COUNTER_KEEP_MS
                ) {
                    stepCounterSamples.removeFirst()
                }
            }

            override fun onAccuracyChanged(s: Sensor?, a: Int) {}
        }

        private val probeListener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                if (!probing) return
                val v = event.values
                if (v.size < 3) return
                val t = SystemClock.elapsedRealtime() - probeStartElapsed
                if (t > PROBE_WINDOW_MS + 400L) {
                    scheduleFinish()
                    return
                }
                if (probeSamples.size < MAX_PROBE_SAMPLES) {
                    probeSamples.add(floatArrayOf(t.toFloat(), v[0], v[1], v[2]))
                }
                if (t >= PROBE_WINDOW_MS) scheduleFinish()
            }

            override fun onAccuracyChanged(s: Sensor?, a: Int) {}
        }

        private val timeoutRunnable = Runnable {
            if (probing) finishProbe()
        }

        private val schedulerRunnable = object : Runnable {
            override fun run() {
                if (!started) return
                try {
                    tick()
                } catch (e: Exception) {
                    Log.w(TAG_C, "tick failed: ${e.message}")
                }
                handler?.postDelayed(this, SCHEDULER_TICK_MS)
            }
        }

        fun stateName(): String = state

        fun start(ctx: Context, sensorManager: SensorManager) {
            if (started) return
            appCtx = ctx.applicationContext
            sm = sensorManager
            started = true
            state = "STILL"
            walkHits = 0
            phoneHits = 0
            stillHits = 0
            vehicleHits = 0
            lastGpsSpeedMps = -1f
            lastGpsSpeedAtElapsed = 0L
            probing = false
            finishPosted = false
            probeTrigger = ""
            probeStartElapsed = 0L
            lastProbeEndElapsed = 0L
            pendingMotion = false
            pendingMotionReason = ""
            probeSamples.clear()
            gravityHistory.clear()
            stepTimes.clear()
            stepCounterSamples.clear()
            walkRecent.clear()
            gravityInit = false
            lastGravitySampleElapsed = 0L
            lastVehicleSpeedAtElapsed = 0L
            val h = Handler(Looper.getMainLooper())
            handler = h

            stepSensorRegistered = false
            try {
                val stepSensor = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_DETECTOR)
                if (stepSensor != null) {
                    stepSensorRegistered = try {
                        sensorManager.registerListener(stepListener, stepSensor, SensorManager.SENSOR_DELAY_NORMAL)
                    } catch (t: Throwable) {
                        Log.w(TAG_C, "step detector register failed: ${t.message}")
                        false
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG_C, "step detector lookup failed: ${t.message}")
            }

            stepCounterRegistered = false
            stepCounterPrimed = false
            stepCounterBase = 0f
            try {
                val counterSensor = sensorManager.getDefaultSensor(Sensor.TYPE_STEP_COUNTER)
                if (counterSensor != null) {
                    stepCounterRegistered = try {
                        sensorManager.registerListener(
                            stepCounterListener, counterSensor, SensorManager.SENSOR_DELAY_NORMAL
                        )
                    } catch (t: Throwable) {
                        Log.w(TAG_C, "step counter register failed: ${t.message}")
                        false
                    }
                }
            } catch (t: Throwable) {
                Log.w(TAG_C, "step counter lookup failed: ${t.message}")
            }

            TrackDebugLog.event(
                "ACTIVITY_CLASSIFIER_START",
                "windowMs" to PROBE_WINDOW_MS,
                "probeRate" to "GAME",
                "stepSensor" to stepSensorRegistered,
                "stepCounter" to stepCounterRegistered,
                "state" to state,
                "marginWalkHw" to "steps>=$WALK_MIN_STEPS+cv<$HW_WALK_MAX_CV",
                "marginWalkSw" to "steps>=$WALK_MIN_STEPS+cv<$HW_WALK_MAX_CV+amp>=$SW_WALK_PEAK_AMP_MIN+per>=$SW_WALK_PERIODIC_MIN",
                "marginVehicle" to "gpsSpeed>$VEHICLE_SPEED_MPS m/s hold=${VEHICLE_HOLD_MS / 1000}s",
                "marginWalkWindow" to "enter=2of$WALK_WINDOW_SIZE exit=${WALK_EXIT_MISSES}miss",
                "marginPhone" to "screenOn+noWalk+per<$PHONE_PERIODIC_RATIO_MAX"
            )
            h.removeCallbacks(schedulerRunnable)
            h.postDelayed(schedulerRunnable, 500L)
        }

        fun stop() {
            if (!started) return
            started = false
            val h = handler
            h?.removeCallbacks(schedulerRunnable)
            h?.removeCallbacks(timeoutRunnable)
            if (probing) {
                probing = false
                try {
                    sm?.unregisterListener(probeListener)
                } catch (e: Exception) {
                    Log.w(TAG_C, "probe unregister failed: ${e.message}")
                }
            }
            if (stepSensorRegistered) {
                try {
                    sm?.unregisterListener(stepListener)
                } catch (e: Exception) {
                    Log.w(TAG_C, "step unregister failed: ${e.message}")
                }
            }
            stepSensorRegistered = false
            if (stepCounterRegistered) {
                try {
                    sm?.unregisterListener(stepCounterListener)
                } catch (e: Exception) {
                    Log.w(TAG_C, "step counter unregister failed: ${e.message}")
                }
            }
            stepCounterRegistered = false
            TrackDebugLog.event("ACTIVITY_CLASSIFIER_STOP", "state" to state)
            probeSamples.clear()
            gravityHistory.clear()
            stepTimes.clear()
            stepCounterSamples.clear()
            walkRecent.clear()
            pendingMotion = false
            handler = null
            appCtx = null
            sm = null
        }

        fun onMotion(reason: String) {
            if (!started) return
            pendingMotion = true
            pendingMotionReason = reason
        }

        /**
         * ★★★ 2026-12-21 定位回调传进来的 GPS 速度（来自 LocationService.onLocationChanged）。
         *   只在 provider 非 network 且速度字段有效时记录；用于排除车程（>2.2m/s 不判 WALKING）。
         */
        fun onGpsSpeed(hasSpeed: Boolean, speedMps: Float, provider: String?) {
            if (!started) return
            if (!hasSpeed || speedMps < 0f) return
            if (provider != null && provider.equals("network", ignoreCase = true)) return
            lastGpsSpeedMps = speedMps
            lastGpsSpeedAtElapsed = SystemClock.elapsedRealtime()
        }

        /** 主加速度计（NORMAL 低采样）回调：只用于姿态/重力追踪，1Hz 取样 */
        fun onAccelSample(x: Float, y: Float, z: Float) {
            if (!started) return
            if (!gravityInit) {
                gxS = x
                gyS = y
                gzS = z
                gravityInit = true
            } else {
                gxS += 0.2f * (x - gxS)
                gyS += 0.2f * (y - gyS)
                gzS += 0.2f * (z - gzS)
            }
            val nowEl = SystemClock.elapsedRealtime()
            if (nowEl - lastGravitySampleElapsed >= GRAVITY_SAMPLE_INTERVAL_MS) {
                lastGravitySampleElapsed = nowEl
                val m = sqrt(gxS * gxS + gyS * gyS + gzS * gzS)
                if (m > 1f && m < 40f) {
                    gravityHistory.addLast(floatArrayOf(nowEl.toFloat(), gxS / m, gyS / m, gzS / m))
                }
                val keepMs = GRAVITY_HISTORY_MS + 2_000L
                while (gravityHistory.isNotEmpty() &&
                    nowEl - gravityHistory.peekFirst()!![0].toLong() > keepMs
                ) {
                    gravityHistory.removeFirst()
                }
            }
        }

        private fun trimStepTimes(nowEl: Long) {
            while (stepTimes.isNotEmpty() && nowEl - stepTimes.peekFirst()!! > MAX_STEP_HISTORY_MS) {
                stepTimes.removeFirst()
            }
        }

        private fun isScreenOn(): Boolean {
            val ctx = appCtx ?: return false
            return try {
                val pm = ctx.getSystemService(Context.POWER_SERVICE) as? PowerManager
                pm?.isInteractive ?: false
            } catch (e: Exception) {
                false
            }
        }

        private fun tick() {
            if (probing) return
            val nowEl = SystemClock.elapsedRealtime()
            val sinceEnd = if (lastProbeEndElapsed <= 0L) Long.MAX_VALUE else nowEl - lastProbeEndElapsed
            val screenOn = isScreenOn()
            val movingNow = MotionDetector.isMoving()
            when {
                pendingMotion -> {
                    val cd = when {
                        state == "WALKING" -> COOLDOWN_WALK_MS
                        movingNow -> COOLDOWN_MOVING_MS
                        else -> COOLDOWN_IDLE_MS
                    }
                    if (sinceEnd >= cd) {
                        val reason = pendingMotionReason
                        pendingMotion = false
                        pendingMotionReason = ""
                        startProbe("MOTION:$reason")
                    }
                }
                state == "WALKING" && sinceEnd >= COOLDOWN_WALK_MS -> startProbe("WALKING_CONT")
                screenOn && sinceEnd >= SCREEN_ON_INTERVAL_MS -> startProbe("SCREEN_ON")
                !screenOn && sinceEnd >= IDLE_INTERVAL_MS -> startProbe("IDLE_PERIODIC")
            }
        }

        private fun startProbe(trigger: String) {
            if (probing || !started) return
            val s = sm ?: return
            val acc = s.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
            probeSamples.clear()
            probeTrigger = trigger
            finishPosted = false
            probeStartElapsed = SystemClock.elapsedRealtime()
            var ok = false
            try {
                ok = s.registerListener(probeListener, acc, SensorManager.SENSOR_DELAY_GAME)
            } catch (e: Exception) {
                Log.w(TAG_C, "probe GAME register failed: ${e.message}")
            }
            if (!ok) {
                try {
                    ok = s.registerListener(probeListener, acc, SensorManager.SENSOR_DELAY_UI)
                } catch (e: Exception) {
                    Log.w(TAG_C, "probe UI register failed: ${e.message}")
                }
            }
            if (!ok) {
                TrackDebugLog.event("ACTIVITY_PROBE_FAILED", "trigger" to trigger)
                return
            }
            probing = true
            val h = handler
            h?.removeCallbacks(timeoutRunnable)
            h?.postDelayed(timeoutRunnable, PROBE_TIMEOUT_MS)
        }

        private fun scheduleFinish() {
            if (finishPosted) return
            finishPosted = true
            handler?.post {
                if (probing) finishProbe()
            }
        }

        private fun finishProbe() {
            if (!probing) return
            probing = false
            val h = handler
            h?.removeCallbacks(timeoutRunnable)
            try {
                sm?.unregisterListener(probeListener)
            } catch (e: Exception) {
                Log.w(TAG_C, "probe unregister failed: ${e.message}")
            }
            val nowEl = SystemClock.elapsedRealtime()
            lastProbeEndElapsed = nowEl
            val trigger = probeTrigger
            val n = probeSamples.size
            val spanMs = if (n >= 2) probeSamples[n - 1][0] - probeSamples[0][0] else 0f
            val sampleHz = if (spanMs > 0f) n.toFloat() * 1000f / spanMs else 0f
            val screenOn = isScreenOn()
            val valid = n >= PROBE_MIN_SAMPLES && spanMs >= PROBE_MIN_SPAN_MS

            var variance = 0f
            var periodicRatio = 0f
            var peakAmp = 0f
            var domFreq = 0f
            var swSteps = 0
            var swCadence = 0f
            var swCv = -1f

            if (valid) {
                val mag = FloatArray(n)
                var mean = 0f
                for (i in 0 until n) {
                    val v = probeSamples[i]
                    val m = sqrt(v[1] * v[1] + v[2] * v[2] + v[3] * v[3])
                    mag[i] = m
                    mean += m
                }
                mean /= n
                var varSum = 0f
                for (i in 0 until n) {
                    val d = mag[i] - mean
                    mag[i] = d
                    varSum += d * d
                }
                variance = varSum / n
                if (variance > 1e-6f) {
                    var maxPower = 0.0
                    var f = 1.20f
                    while (f <= 2.501f) {
                        var re = 0.0
                        var im = 0.0
                        for (i in 0 until n) {
                            val tSec = probeSamples[i][0] / 1000.0
                            val w = 2.0 * PI * f * tSec
                            re += mag[i] * cos(w)
                            im += mag[i] * sin(w)
                        }
                        val amp = (2.0 / n) * sqrt(re * re + im * im)
                        val power = amp * amp / 2.0
                        if (power > maxPower) {
                            maxPower = power
                            domFreq = f
                            peakAmp = amp.toFloat()
                        }
                        f += 0.05f
                    }
                    periodicRatio = (maxPower / variance.toDouble()).toFloat().coerceIn(0f, 1f)

                    // 软件峰值计步：带通近似（去均值后 > max(0.25, 0.5*主峰幅值)），峰间隔 ≥280ms
                    val thresh = maxOf(0.25f, peakAmp * 0.5f)
                    var lastPeakAt = -10_000f
                    val intervals = ArrayList<Float>()
                    for (i in 1 until n - 1) {
                        if (mag[i] > thresh && mag[i] >= mag[i - 1] && mag[i] > mag[i + 1]) {
                            val t = probeSamples[i][0]
                            if (t - lastPeakAt >= 280f) {
                                swSteps++
                                if (lastPeakAt >= 0f) intervals.add(t - lastPeakAt)
                                lastPeakAt = t
                            }
                        }
                    }
                    if (intervals.isNotEmpty()) {
                        var sum = 0f
                        for (d in intervals) sum += d
                        val avg = sum / intervals.size
                        swCadence = if (avg > 0f) 1000f / avg else 0f
                        if (intervals.size >= 2) {
                            var vs = 0f
                            for (d in intervals) {
                                val dd = d - avg
                                vs += dd * dd
                            }
                            swCv = sqrt(vs / intervals.size) / avg
                        }
                    }
                }
            }

            // 硬件步态事件（探测窗内）
            val hwIn = ArrayList<Long>()
            for (t in stepTimes) {
                if (t >= probeStartElapsed && t <= nowEl) hwIn.add(t)
            }
            val hwStepsEv = hwIn.size
            var hwCadence = 0f
            var hwCv = -1f
            if (hwIn.size >= 2) {
                val avg = (hwIn[hwIn.size - 1] - hwIn[0]).toFloat() / (hwIn.size - 1)
                if (avg > 0f) {
                    hwCadence = 1000f / avg
                    if (hwIn.size >= 3) {
                        var vs = 0f
                        for (i in 1 until hwIn.size) {
                            val dd = (hwIn[i] - hwIn[i - 1]) - avg
                            vs += dd * dd
                        }
                        hwCv = sqrt(vs / (hwIn.size - 1)) / avg
                    }
                }
            }
            // ★★★ 2026-12-22 累计计步折算：批处理不丢步，事件型窗口为 0 时用它兜底
            val winSec = spanMs / 1000f
            val hwStepsEst = hwStepsEstimate(probeStartElapsed, nowEl)
            var hwSteps = hwStepsEv
            if (hwStepsEst > hwSteps) {
                hwSteps = hwStepsEst
                if (winSec > 0f) hwCadence = hwSteps / winSec
                hwCv = -1f
            }

            var steps = swSteps
            var stepSrc = "sw"
            var cadenceHz = swCadence
            var cadenceCv = swCv
            if (stepSensorRegistered || stepCounterRegistered) {
                steps = hwSteps
                stepSrc = "hw"
                cadenceHz = hwCadence
                cadenceCv = hwCv
            }

            val gRms = gravityRmsDeg()
            val gravityStable = gRms >= 0f && gRms < GRAVITY_STABLE_DEG
            val gpsSpeedAge = if (lastGpsSpeedAtElapsed > 0L) nowEl - lastGpsSpeedAtElapsed else Long.MAX_VALUE
            val gpsSpeedFresh = if (gpsSpeedAge <= GPS_SPEED_FRESH_MS) lastGpsSpeedMps else -1f
            if (gpsSpeedFresh > VEHICLE_SPEED_MPS) lastVehicleSpeedAtElapsed = nowEl
            val vehicleRecent = lastVehicleSpeedAtElapsed > 0L &&
                    nowEl - lastVehicleSpeedAtElapsed <= VEHICLE_HOLD_MS

            var walkEvidence = false
            var phoneCond = false
            var vehicleCond = gpsSpeedFresh > VEHICLE_SPEED_MPS
            if (valid) {
                // ★★★ 2026-12-21 校准：硬件步态优先；无硬件时加 amp/per 双门槛；车速>2.2m/s 判车程
                // ★★★ 2026-12-22：累计计步折算出步数时 CV 未知，不再把 CV 当成否决条件；
                //   累计型分支额外要求软件计步同向佐证（stepsSw>=4），避免车内偶发振动被判成步行。
                val stepCvOk = steps >= WALK_MIN_STEPS && (cadenceCv < 0f || cadenceCv < HW_WALK_MAX_CV)
                val hwBeat = (stepSensorRegistered || stepCounterRegistered) && stepCvOk &&
                        (!stepCounterRegistered || hwStepsEv > 0 || swSteps >= 4)
                val swWalk = !stepSensorRegistered && !stepCounterRegistered && stepCvOk &&
                        peakAmp >= SW_WALK_PEAK_AMP_MIN && periodicRatio >= SW_WALK_PERIODIC_MIN
                val periodicHighConf = periodicRatio >= HIGH_CONF_PERIODIC_MIN &&
                        peakAmp >= HIGH_CONF_PEAK_AMP_MIN
                val walkRaw = hwBeat || swWalk || periodicHighConf
                // ★ 车程滞回：进入后 2 分钟内有过 >2.2m/s 速度就保持；若本窗有明确步行证据立即让位
                vehicleCond = gpsSpeedFresh > VEHICLE_SPEED_MPS ||
                        (vehicleRecent && state == "VEHICLE" && !walkRaw)
                walkEvidence = !vehicleCond && walkRaw
                // PHONE_USE 稳定化：screenOn + 非步行 + 周期性低；软件步数/重力晃动不再作为排除条件
                phoneCond = !vehicleCond && screenOn && !walkEvidence &&
                        periodicRatio < PHONE_PERIODIC_RATIO_MAX &&
                        (!(stepSensorRegistered || stepCounterRegistered) || hwSteps <= PHONE_MAX_HW_STEPS)

                // ★★★ 2026-12-22 步行滑窗：最近 3 窗 ≥2 窗为步行才进入，连续 3 窗无证据才退出
                walkRecent.addLast(walkEvidence)
                while (walkRecent.size > WALK_WINDOW_SIZE) walkRecent.removeFirst()
                var walkHitsInWindow = 0
                for (b in walkRecent) if (b) walkHitsInWindow++
                val walkEnter = walkRecent.size >= WALK_ENTER_HITS && walkHitsInWindow >= WALK_ENTER_HITS
                val walkMissStreak = walkRecent.size >= WALK_EXIT_MISSES && walkHitsInWindow == 0

                val prev = state
                if (vehicleCond) {
                    vehicleHits++
                    walkHits = 0
                    phoneHits = 0
                    stillHits = 0
                } else if (walkEvidence) {
                    vehicleHits = 0
                    walkHits++
                    phoneHits = 0
                    stillHits = 0
                } else if (phoneCond) {
                    vehicleHits = 0
                    walkHits = 0
                    phoneHits++
                    stillHits = 0
                } else {
                    vehicleHits = 0
                    walkHits = 0
                    phoneHits = 0
                    stillHits++
                }
                if (vehicleCond && vehicleHits >= VEHICLE_HITS_ENTER && state != "VEHICLE") {
                    state = "VEHICLE"
                } else if (walkEnter && state != "WALKING") {
                    state = "WALKING"
                } else if (state == "WALKING" && !walkMissStreak) {
                    // 仍在步行段：需连续 WALK_EXIT_MISSES 个窗口无步行证据才允许退出
                } else if (phoneCond && phoneHits >= PHONE_HITS_ENTER && state != "PHONE_USE") {
                    state = "PHONE_USE"
                } else if (!vehicleCond && !walkEvidence && !phoneCond &&
                    stillHits >= STILL_HITS_ENTER && state != "STILL"
                ) {
                    state = "STILL"
                }
                if (state != prev) {
                    TrackDebugLog.event(
                        "ACTIVITY_STATE",
                        "from" to prev,
                        "to" to state,
                        "trigger" to trigger,
                        "steps" to steps,
                        "stepSrc" to stepSrc,
                        "cadenceHz" to String.format("%.2f", cadenceHz),
                        "cadenceCv" to String.format("%.2f", cadenceCv),
                        "periodicRatio" to String.format("%.2f", periodicRatio),
                        "peakAmp" to String.format("%.3f", peakAmp),
                        "gpsSpeedMps" to String.format("%.2f", gpsSpeedFresh),
                        "vehicleCond" to vehicleCond,
                        "walkWin" to "$walkHitsInWindow/$WALK_WINDOW_SIZE",
                        "gravityRmsDeg" to String.format("%.2f", gRms),
                        "screenOn" to screenOn
                    )
                }
            }

            TrackDebugLog.event(
                "ACTIVITY_FEATURE",
                "state" to state,
                "trigger" to trigger,
                "valid" to valid,
                "spanMs" to spanMs.toInt(),
                "samples" to n,
                "sampleHz" to String.format("%.1f", sampleHz),
                "steps" to steps,
                "stepSrc" to stepSrc,
                "stepsHw" to hwSteps,
                "stepsHwEv" to hwStepsEv,
                "stepsHwEst" to hwStepsEst,
                "stepsSw" to swSteps,
                "cadenceHz" to String.format("%.2f", cadenceHz),
                "cadenceCv" to String.format("%.2f", cadenceCv),
                "periodicRatio" to String.format("%.2f", periodicRatio),
                "peakAmp" to String.format("%.3f", peakAmp),
                "domFreqHz" to String.format("%.2f", domFreq),
                "accelVar" to String.format("%.3f", variance),
                "gravityRmsDeg" to String.format("%.2f", gRms),
                "gravityStable" to gravityStable,
                "gpsSpeedMps" to String.format("%.2f", gpsSpeedFresh),
                "screenOn" to screenOn,
                "walkEvidence" to walkEvidence,
                "phoneCond" to phoneCond,
                "vehicleCond" to vehicleCond,
                "hits" to "w$walkHits/p$phoneHits/s$stillHits/v$vehicleHits",
                "stepSensor" to stepSensorRegistered,
                "stepCounter" to stepCounterRegistered
            )
        }

        /**
         * ★★★ 2026-12-22 用 TYPE_STEP_COUNTER 的累计增量折算 [startEl, endEl] 窗口内的步数。
         *   累计值单调递增且不受批处理影响，因此按最近 60 秒样本的步频折算即可；
         *   样本跨度不足 STEP_RATE_MIN_SPAN_MS 时返回 0（宁缺勿滥）。
         * ★★★ 2026-12-23【过期样本】12-23 真机：STEP_COUNTER 是"有变化才上报"的传感器，
         *   停步后不再产生新样本，旧样本永远留在队列里 ⇒ 走完一次后 est 一直停在 6~7，
         *   整天 561 个"几乎绝对静止(amp=0.001)"的窗口被判成 WALKING（占全天 44%）。
         *   改为：查询时按当前时刻剔除过期样本，且最后一个样本必须在 STEP_SAMPLE_FRESH_MS 内，
         *   否则视为"没有在计步"返回 0。
         */
        private fun hwStepsEstimate(startEl: Long, endEl: Long): Int {
            if (!stepCounterPrimed) return 0
            while (stepCounterSamples.isNotEmpty() &&
                endEl - stepCounterSamples.peekFirst()!![0].toLong() > STEP_COUNTER_KEEP_MS
            ) {
                stepCounterSamples.removeFirst()
            }
            if (stepCounterSamples.size < 2) return 0
            val last = stepCounterSamples.peekLast() ?: return 0
            if (endEl - last[0].toLong() > STEP_SAMPLE_FRESH_MS) return 0
            val first = stepCounterSamples.peekFirst() ?: return 0
            val spanMs = last[0] - first[0]
            if (spanMs < STEP_RATE_MIN_SPAN_MS) return 0
            val stepsTotal = last[1] - first[1]
            if (stepsTotal <= 0f) return 0
            val winSec = (endEl - startEl) / 1000f
            if (winSec <= 0f) return 0
            val rate = stepsTotal / (spanMs / 1000f)
            return (rate * winSec).toInt()
        }


        /** 最近 10 秒重力方向相对平均方向的 RMS 夹角（度）；样本不足返回 -1 */
        private fun gravityRmsDeg(): Float {
            val nowEl = SystemClock.elapsedRealtime()
            var n = 0
            var mx = 0.0
            var my = 0.0
            var mz = 0.0
            for (s in gravityHistory) {
                if (nowEl - s[0].toLong() <= GRAVITY_HISTORY_MS) {
                    mx += s[1]
                    my += s[2]
                    mz += s[3]
                    n++
                }
            }
            if (n < 3) return -1f
            val mm = sqrt(mx * mx + my * my + mz * mz)
            if (mm < 1e-6) return -1f
            val ux = mx / mm
            val uy = my / mm
            val uz = mz / mm
            var sumDeg2 = 0.0
            var cnt = 0
            for (s in gravityHistory) {
                if (nowEl - s[0].toLong() <= GRAVITY_HISTORY_MS) {
                    val dot = (s[1] * ux + s[2] * uy + s[3] * uz).coerceIn(-1.0, 1.0)
                    val deg = acos(dot.toFloat()) * 180.0 / PI
                    sumDeg2 += deg * deg
                    cnt++
                }
            }
            return if (cnt > 0) sqrt((sumDeg2 / cnt).toFloat()) else -1f
        }
    }
}

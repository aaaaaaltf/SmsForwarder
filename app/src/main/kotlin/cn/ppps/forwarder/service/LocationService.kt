package cn.ppps.forwarder.service

import android.annotation.SuppressLint
import android.app.AlarmManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.location.Criteria
import android.location.Location
import android.location.LocationManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import cn.ppps.forwarder.App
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
    private val IDLE_WATCH_INTERVAL_MS = 30_000L
    private val HEARTBEAT_INTERVAL_MS = 300_000L
    private val MOTION_WAKE_COOLDOWN_MS = 10_000L
    private val ACCURACY_SWITCH_COOLDOWN_MS = 10_000L
    /** ★★★ 2026-11-27【BUG1】已启动会话里"升级到 GPS"的最短间隔（配合 30s 连续运动探测窗口）。 */
    private val MOTION_ACCURACY_UPGRADE_COOLDOWN_MS = 20_000L
    /** ★ 2026-11-20 运动态 GPS 回调间隔：5 秒（原 30 秒太稀，移动中轨迹会拉直线） */
    private val MOTION_MIN_TIME_MS = 5_000L
    /**
     * ★ 2026-11-22 方案C：运动持续该时长仍没有 ≥25 米真实位移 ⇒ 判为「原地活动」，
     *   从高精度 GPS 退回低精度（不停 SDK，仍能感知真实移动后自动升回 GPS）。
     * ★ 2026-12-03【零产点 GPS】原为 120 秒：每次无位移重试都要空转 2 分钟 GPS（12-03 实测
     *   90 个 GPS 会话里 65 个零产点、共 96 分钟）。正常步行 25 米只需 15~20 秒，
     *   75 秒足以覆盖慢走；把观察窗口缩短到 75 秒，每次空转少 45 秒。
     */
    private val MOVING_NO_DISPLACE_DOWNGRADE_MS = 75_000L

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

    private val mainHandler = Handler(Looper.getMainLooper())
    private var idleWatchPosted = false
    private var heartbeatTicks = 0
    private var lastMotionWakeStartAt = 0L
    /** ★ 2026-11-27【BUG1】最近一次定位精度切换时刻，用于抑制运动事件引起的 2 秒级抖动升级。 */
    private var lastAccuracyChangeAt = 0L
    private var lastAccuracySwitchAt = 0L
    /** 当前已下发给 LocationClient 的精度；-1 表示尚未启动/未知 */
    private var clientAccuracy = -1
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
    /** 卡死判定锚点（相对它判断是否原地打转） */
    private var anchorLat = 0.0
    private var anchorLng = 0.0
    private var anchorAt = 0L
    /** 卡死重启后强制 GPS 保持到该时刻（期间 highAccuracyActive 强制为 true） */
    private var forceGpsUntil = 0L

    private val idleWatchRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) {
                idleWatchPosted = false
                return
            }
            try {
                ensureAccuracyMatchesMotion("IDLE_WATCH")
                checkIdleStop()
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

    companion object {
        var isRunning = false

        /** ★ 2026-11-28【BUG B】Doze 后备巡检：闹钟到点唤醒服务做一次"静止即停"检查。 */
        private const val ACTION_IDLE_CHECK = "cn.ppps.forwarder.action.LOCATION_IDLE_CHECK"
        private const val IDLE_ALARM_REQUEST_CODE = 0x1D1E
    }

    override fun onBind(p0: Intent?): IBinder? {
        return null
    }

    override fun onCreate() {
        Log.i(TAG, "onCreate: ")
        super.onCreate()

        if (!SettingUtils.enableLocation) return

        //注册广播接收器
        registerReceiver(locationStatusReceiver, IntentFilter(LocationManager.PROVIDERS_CHANGED_ACTION))
        startService()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        if (intent == null) return START_NOT_STICKY
        Log.i(TAG, "onStartCommand: ${intent.action}")

        when {
            intent.action == ACTION_START && !isRunning -> startService()
            intent.action == ACTION_STOP && isRunning -> stopService()
            intent.action == ACTION_RESTART -> restartLocation()
            // ★ 2026-11-28【BUG B】AlarmManager 后备巡检（Doze 下 Handler 会被冻结）
            intent.action == ACTION_IDLE_CHECK -> mainHandler.post { onIdleAlarm() }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        Log.i(TAG, "onDestroy: ")
        super.onDestroy()

        if (!SettingUtils.enableLocation) return
        stopService()
        //在 Service 销毁时记得注销广播接收器
        unregisterReceiver(locationStatusReceiver)
    }

    private fun startService() {
        try {
            //清空缓存
            HttpServerUtils.apiLocationCache = LocationInfo()

            if (SettingUtils.enableLocation && PermissionUtils.isGranted(android.Manifest.permission.ACCESS_COARSE_LOCATION, android.Manifest.permission.ACCESS_FINE_LOCATION)) {

                //设置定位监听
                App.LocationClient.setOnLocationListener(object : OnLocationListener() {
                    override fun onLocationChanged(location: Location) {
                        //位置信息
                        Log.d(TAG, "onLocationChanged(location = ${location})")
                        val hAcc = if (location.hasAccuracy()) location.accuracy else -1f
                        val provider = location.provider ?: ""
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

                        val locationInfoNew = LocationInfo(
                            location.longitude, location.latitude, "", App.DateFormat.format(Date(location.time)), location.provider.toString()
                        )

                        // ★★★ 2026-08-28 省电：坐标没动就不做【同步网络反查】。
                        //   依据：本回调按 locationMinInterval（2026-11-17 起默认 30 秒）持续触发，旧代码每次都无条件
                        //   调 Geocoder.getFromLocation() —— 那是一次同步的地理编码网络往返（还跑在
                        //   定位回调线程上，顺带是 ANR 风险）。手机静置在桌上时每次拿到的经纬度几乎相同，
                        //   地址字符串也必然相同 → 每小时约 360 次毫无产出的网络请求 + 唤醒基带/Wi-Fi。
                        //   现在只在位移超过 GEOCODE_MOVE_DEG（≈30 米，市/区级地址在这个量级内不会变化）
                        //   或缓存里还没有地址时才反查；返回给控制端的字段、语义、精度完全不变。
                        val prev = HttpServerUtils.apiLocationCache
                        val moved = prev.address.isEmpty() ||
                            Math.abs(prev.latitude - location.latitude) > GEOCODE_MOVE_DEG ||
                            Math.abs(prev.longitude - location.longitude) > GEOCODE_MOVE_DEG
                        if (moved) {
                            //根据坐标经纬度获取位置地址信息（WGS-84坐标系）
                            val list = App.Geocoder.getFromLocation(location.latitude, location.longitude, 1)
                            if (list?.isNotEmpty() == true) {
                                locationInfoNew.address = list[0].getAddressLine(0)
                            }
                            Log.d(TAG, "locationInfoNew = $locationInfoNew")
                        } else {
                            // 复用上次解析结果：地址与旧值一致，因此不再打日志（旧实现每 10 秒写 5 行日志文件）
                            locationInfoNew.address = prev.address
                        }
                        HttpServerUtils.apiLocationCache = locationInfoNew

                        // ★★★ 2026-11-16 全新设计：运动/静止状态机。静止时 MotionDetector 判定为
                        //   静止，LocationTrackStore 直接不采集；运动时按所选档位（10~300 秒）采样，
                        //   位移 ≥25 米才落盘，只保留最近 6 个月。
                        try {
                            cn.ppps.forwarder.relay.LocationTrackStore.onLocation(
                                this@LocationService, location.longitude, location.latitude, hAcc, provider)
                        } catch (e: Exception) {
                            Log.w(TAG, "记录轨迹异常: ${e.message}")
                        }
                        // ★ 2026-11-30 冻结定位检测：运动中坐标长期不变 ⇒ 重启定位客户端
                        detectStuckFix(location, hAcc)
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
                startLocationClient("SERVICE_START", force = true)
                scheduleIdleWatch()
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
        cancelIdleWatch()
        // ★ 2026-11-28【BUG B】服务彻底停止时撤掉 Doze 后备闹钟，避免无谓唤醒/复活
        cancelIdleAlarm()
        TrackDebugLog.event(
            "LOCATION_SERVICE_STOP",
            "clientStarted" to App.LocationClient.isStarted(),
            "screenOn" to isScreenOn()
        )
        cn.ppps.forwarder.relay.MotionDetector.setMotionListener(null)
        cn.ppps.forwarder.relay.MotionDetector.stop()

        //清空当前位置缓存（仅真正的服务停止；静止停定位不清缓存）
        HttpServerUtils.apiLocationCache = LocationInfo()

        isRunning = try {
            if (SettingUtils.enableLocation && App.LocationClient.isStarted()) {
                App.LocationClient.stopLocation()
                clientAccuracy = -1
            }
            stopForeground(true)
            stopSelf()
            false
        } catch (e: Exception) {
            e.printStackTrace()
            Log.e(TAG, "stopService: ${e.message}")
            true
        }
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
            if (anchorMs < 120_000L) return
            if (now - lastStuckRestartAt < 180_000L) return
            // ★ 2026-12-02【只在真正开车/快走时才自救】12-02 实测 30 次卡死重启里，
            //   夜间 3 次是"静止 + 运动传感器误报"触发的（每次强制 GPS 5 分钟，纯浪费）。
            //   现在要求 fix 新鲜（≤30 秒）且自带速度 >2m/s；没有速度值的缓存帧一律不自救
            //   （速度缺失时无法区分"在开车"与"在桌上被拿起"，宁可不开 GPS）。
            val speed = if (location.hasSpeed() && fixAgeMs in 0..30_000L) location.speed else -1f
            if (speed < 0f) return
            if (speed <= 2.0f) return
            lastStuckRestartAt = now
            fixStuckSince = 0L
            anchorLat = lat; anchorLng = lng; anchorAt = now
            forceGpsUntil = now + 3 * 60_000L
            TrackDebugLog.event(
                "GPS_STUCK_RESTART",
                "lat" to lat, "lng" to lng, "anchorMs" to anchorMs,
                "distM" to d[0], "fixAgeMs" to fixAgeMs, "speed" to speed, "hAcc" to hAcc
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
        App.LocationClient.stopLocation()
        clientAccuracy = -1
        // ★ 2026-11-28【BUG B】已经停采，撤掉 Doze 后备闹钟
        cancelIdleAlarm()
    }

    /** 加速度 / trigger sensor 检测到运动：重新拉起定位，并确保切到运动态精度。 */
    private fun onWakeByMotion(source: String) {
        if (!isRunning || !SettingUtils.enableLocation) return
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
    private fun highAccuracyActive(): Boolean {
        // ★ 2026-12-01 卡死自愈后的 5 分钟内强制保持 GPS，避免刚重启又被降回 network
        if (System.currentTimeMillis() < forceGpsUntil) return true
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
        if (downgradeStartedAt <= 0L) downgradeStartedAt = now
        // ★ 降精度已持续当前退避间隔：重新开一轮 GPS 观察窗口，并把间隔翻倍（上限 30 分钟）。
        //   若人确实走动了，2 分钟内会拿到 ≥25 米位移并通过 noteLocationMoved 复位退避。
        if (now - downgradeStartedAt >= highAccuracyRetryMs) {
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
            "trackPoints" to cn.ppps.forwarder.relay.LocationTrackStore.count(this)
        )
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

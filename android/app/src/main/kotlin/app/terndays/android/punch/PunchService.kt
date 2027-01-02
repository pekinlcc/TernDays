package app.terndays.android.punch

import android.Manifest
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.terndays.android.DataBus
import app.terndays.android.Prefs
import app.terndays.android.R
import app.terndays.android.TernDaysApp
import app.terndays.android.db.PunchDb
import app.terndays.android.geo.Cities
import app.terndays.android.util.Intents
import app.terndays.android.util.Perms
import app.terndays.android.widget.TernDaysWidgetProvider
import app.terndays.core.CityResolver
import app.terndays.core.Punch
import app.terndays.core.PunchRules
import app.terndays.core.PendingPunch
import app.terndays.core.TravelRules
import app.terndays.core.TravelRules.Reason
import app.terndays.core.Slot
import java.lang.ref.WeakReference
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * 前台服务：取一次定位 → 离线解析城市 → 落库 → 退出。
 * 由精确闹钟（PunchReceiver）、重试闹钟、开机/时区变更补打（BootReceiver）或打开应用补打触发。
 *
 * 状态按**请求**管理:一轮定位期间又来的请求(例如首点还在定位时 17:00 晚点闹钟到了)排进
 * [pending],拿到定位后为每个待决请求各落一条;落库期间才到的请求,落库后再开新一轮。
 * 此前整个服务共用一份「已交付」标记且永不复位,后到的请求会被静默吞掉。
 */
class PunchService : Service() {

    private val handler = Handler(Looper.getMainLooper())

    /** 等这一轮定位的请求(同一个定位可以同时满足首点与正式时段)。以下字段只在主线程读写。 */
    private val pending = ArrayList<Decision>()
    private var locating = false
    private var writing = 0
    /** 每轮定位的代次:过期的超时、迟到的回调一律作废 */
    private var generation = 0
    private val listeners = ArrayList<LocationListener>()
    private var bestFix: Location? = null
    private var airborne = false
    private var settleScheduled = false
    private var startedElapsed = 0L
    private var timeoutStamp: Long? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastStartId = 0

    /**
     * 一次打卡的「决策上下文」:归属日期、时段、是否延迟,都在决定打这一次时就定下来。
     * 拿到定位后再重算会踩跨零点竞态——23:59 触发的晚点若 00:01 才拿到定位,
     * 会被写成第二天并占掉次日的晚点槽。
     */
    private data class Decision(
        val date: LocalDate, val slot: Slot, val delayed: Boolean,
        val previous: PendingPunch?, val zone: ZoneId,
    )

    /** 一轮定位拿不到位置的原因:决定提醒文案、以及要不要排重试。 */
    private enum class Failure { NO_FIX, LOCATION_OFF, PERMISSION }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId
        try {
            ServiceCompat.startForeground(
                this, NOTIF_ID, buildNotification(),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else 0,
            )
        } catch (e: RuntimeException) {
            // 系统既可能拒绝启动，也可能在服务升为前台时才拒绝。
            if (e !is SecurityException && e !is IllegalStateException) throw e
            handleUnavailable(intent, e)
            stopIfIdle()
            return START_NOT_STICKY
        }
        // 暂停期间来的请求(已经排上的闹钟、通知里的按钮)一律不打
        if (Prefs.punchPaused(this)) {
            recordAttempt(null, "paused", "自动打卡已暂停")
            stopIfIdle()
            return START_NOT_STICKY
        }

        val now = ZonedDateTime.now()
        val requested = intent?.requestedSlot()
        val isRetry = intent?.getBooleanExtra(PunchScheduler.EXTRA_RETRY, false) == true
        val fromForeground = intent?.getBooleanExtra(EXTRA_FOREGROUND, false) == true
        val inWindow = PunchRules.slotInWindow(now.toLocalTime())
        val date = intent?.getStringExtra(PunchScheduler.EXTRA_DATE)
        if (requested != Slot.EXTRA && requested != null &&
            ((date != null && date != now.toLocalDate().toString()) || (inWindow != null && requested != inWindow))
        ) {
            if (fromForeground) notifyRemind("打卡时间已过", "请在首页确认原时段的城市")
            stopIfIdle()
            return START_NOT_STICKY
        }
        val slot = when {
            inWindow != null -> inWindow
            requested == Slot.EXTRA -> Slot.EXTRA // 首点：首次安装立即记录，不限时段
            else -> {
                // 用户在通知里点「立即打卡」时这个时段的窗口已经关了:说清楚,别悄无声息
                // (通知按钮不会自动收起,不说的话用户会一直对着一个点了没反应的按钮)
                if (fromForeground && requested != null) {
                    recordAttempt(requested, "late", "打卡时间已过")
                    notifyRemind(
                        "${slotLabel(requested)}的打卡时间已过",
                        "这个时段已经不能自动记录了，可在首页点「纠正」手动指定城市",
                    )
                    stopIfIdle()
                    return START_NOT_STICKY
                }
                // 闹钟(或重试)被系统推迟到窗口外：本时段作废。重试落到窗口外同样要说一声,不能静默
                if (requested != null) reportLateAlarm(intent, requested, now)
                stopIfIdle()
                return START_NOT_STICKY
            }
        }

        val db = PunchDb.get(this)
        val previous = db.reviews().firstOrNull { it.date == now.toLocalDate() && it.slot == slot }
        if (isRetry && !TravelRules.acceptsRetry(
                previous, date, requested, PunchScheduler.attemptMs(intent), now.toLocalDateTime(),
            )) {
            stopIfIdle()
            return START_NOT_STICKY
        }
        val decision = Decision(
            date = now.toLocalDate(),
            slot = slot,
            delayed = PunchRules.isDelayed(now.toLocalTime(), slot),
            previous = previous, zone = now.zone,
        )

        if (db.isSettled(decision.date, slot) ||
            pending.any { it.date == decision.date && it.slot == slot }
        ) {
            stopIfIdle()
            return START_NOT_STICKY
        }
        // 用户选「大致位置」时只有 COARSE:精度差但仍能判到城市(误差圈规则会兜底)
        if (!hasLocationPermission()) {
            recordAttempt(slot, "permission", "缺定位权限")
            remindOnce(decision.date, slot, "perm", PERM_TITLE, PERM_TEXT)
            stopIfIdle()
            return START_NOT_STICKY
        }
        // 后台触发(闹钟/开机/时区变化/重试)而定位只是「仅使用期间」:拿不到位置,
        // 不必白等 90 秒再报一个错的原因
        if (!fromForeground && !Perms.backgroundLocation(this)) {
            recordAttempt(slot, "needs_always", "需要「始终允许」定位")
            remindOnce(decision.date, slot, "bg", BG_TITLE, BG_TEXT)
            stopIfIdle()
            return START_NOT_STICKY
        }

        pending.add(decision)
        if (locating && slot != Slot.EXTRA) armTimeout(decision)
        if (!locating && writing == 0) requestLocation()
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (active?.get() === this) active = null
        stopLocationUpdates()
        handler.removeCallbacksAndMessages(null)
        releaseWakeLock()
        super.onDestroy()
    }

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) ==
            PackageManager.PERMISSION_GRANTED

    private fun armTimeout(d: Decision) {
        val stamp = System.currentTimeMillis()
        timeoutStamp = stamp
        active = WeakReference(this)
        PunchScheduler.armTimeout(this, d.date.toString(), d.slot, stamp)
    }

    private fun disarmTimeout() {
        timeoutStamp?.let { PunchScheduler.cancelTimeout(this, it) }
        timeoutStamp = null
    }

    private fun requestLocation() {
        val lm = getSystemService(LocationManager::class.java)
        generation++
        val gen = generation
        locating = true
        bestFix = null
        airborne = false
        settleScheduled = false
        startedElapsed = SystemClock.elapsedRealtime()
        // 息屏后进程、唤醒锁和 Handler 都可能被暂停，因此还要由独立系统闹钟兜底。
        acquireWakeLock()
        pending.firstOrNull { it.slot != Slot.EXTRA }?.let { armTimeout(it) }
        PunchLog.record(this, pending.firstOrNull()?.slot, PunchLog.Event.START)

        // 开关可能在启动服务期间变化。关闭时不读取旧位置，改由闹钟复查。
        if (!Perms.locationServicesEnabled(this)) {
            deliver(gen, null, fromCache = false, failure = Failure.LOCATION_OFF)
            return
        }

        val providers = buildList {
            if (Build.VERSION.SDK_INT >= 31 &&
                lm.allProviders.contains(LocationManager.FUSED_PROVIDER) &&
                lm.isProviderEnabled(LocationManager.FUSED_PROVIDER)
            ) {
                add(LocationManager.FUSED_PROVIDER)
            }
            if (lm.isProviderEnabled(LocationManager.GPS_PROVIDER)) add(LocationManager.GPS_PROVIDER)
            if (lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)) add(LocationManager.NETWORK_PROVIDER)
        }
        for (p in providers) {
            try {
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) = onCandidate(gen, location)
                    @Deprecated("Android 10 起不再调用")
                    override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) = Unit
                    override fun onProviderEnabled(provider: String) = Unit
                    override fun onProviderDisabled(provider: String) {
                        if (!Perms.locationServicesEnabled(this@PunchService)) {
                            deliver(gen, null, fromCache = false, failure = Failure.LOCATION_OFF)
                        }
                    }
                }
                lm.requestLocationUpdates(p, 1_000L, 0f, listener, Looper.getMainLooper())
                listeners.add(listener)
            } catch (_: SecurityException) {
                // 单个来源被拒时仍可从其他来源取得位置。
            } catch (_: IllegalArgumentException) {
                // 系统可能刚刚移除了这个定位源。
            }
        }
        if (listeners.isEmpty()) {
            val failure = when {
                !hasLocationPermission() -> Failure.PERMISSION
                !Perms.locationServicesEnabled(this) -> Failure.LOCATION_OFF
                else -> Failure.NO_FIX
            }
            deliver(gen, if (failure == Failure.NO_FIX) bestCached(lm) else null, true, failure)
            return
        }

        handler.postDelayed({ timeOut(gen) }, TravelRules.TIMEOUT_MS)
    }

    private fun timeOut(gen: Int) {
        if (!locating || gen != generation) return
        PunchLog.record(this, pending.firstOrNull()?.slot, PunchLog.Event.TIMEOUT)
        if (!Perms.locationServicesEnabled(this)) {
            deliver(gen, null, fromCache = false, failure = Failure.LOCATION_OFF)
            return
        }
        val cached = bestCached(getSystemService(LocationManager::class.java))
        val useCache = cached != null && isBetter(cached, bestFix)
        deliver(gen, if (useCache) cached else bestFix, fromCache = useCache, failure = Failure.NO_FIX)
    }

    /**
     * 收到一个候选定位。**不谁先回调就用谁**——NETWORK 往往最先回来但误差上千米，
     * 正是边界城市误判的上游。够准就立即采用，否则再给更准的定位源一小段时间。
     */
    private fun onCandidate(gen: Int, loc: Location?) {
        if (loc == null || gen != generation || !locating) return
        val airplane = PunchScheduler.airplaneMode(this)
        val fix = loc.fix()
        if (pending.any { d -> d.previous?.let { System.currentTimeMillis() - fix.ageMs <= it.lastAttemptMs } == true }) return
        val assessment = TravelRules.assess(fix, airplane)
        if (fix.ageMs in 0..TravelRules.FRESH_MS && TravelRules.airborne(fix, airplane)) {
            airborne = true
            deliver(gen, loc, fromCache = false, failure = Failure.NO_FIX)
            return
        }
        if (assessment == Reason.NO_FIX) return
        if (isBetter(loc, bestFix)) bestFix = loc
        if (assessment != null) return // 不让旧的高精度点提前结束本轮定位
        if (!settleScheduled) PunchLog.record(this, pending.firstOrNull()?.slot, PunchLog.Event.CANDIDATE)
        val acc = bestFix?.takeIf { it.hasAccuracy() }?.accuracy
        val delay = TravelRules.settleDelayMs(SystemClock.elapsedRealtime() - startedElapsed)
        if (delay == 0L || (acc != null && acc <= GOOD_ACCURACY_M && loc.provider == LocationManager.GPS_PROVIDER && !airplane)) {
            deliver(gen, bestFix, fromCache = false, failure = Failure.NO_FIX)
            return
        }
        if (!settleScheduled) {
            settleScheduled = true
            handler.postDelayed({
                deliver(gen, bestFix, fromCache = false, failure = Failure.NO_FIX)
            }, delay)
        }
    }

    private fun Location.fix() = TravelRules.Fix(
        ageMs = TravelRules.ageMs(SystemClock.elapsedRealtimeNanos(), elapsedRealtimeNanos, System.currentTimeMillis(), time),
        accuracyM = if (hasAccuracy()) accuracy.toDouble() else null,
        speedMps = if (hasSpeed() && (!hasSpeedAccuracy() || speedAccuracyMetersPerSecond < 20)) speed.toDouble() else null,
        altitudeM = if (hasAltitude() && (!hasVerticalAccuracy() || verticalAccuracyMeters < 500)) altitude else null,
    )

    private fun isBetter(candidate: Location, current: Location?): Boolean {
        if (current == null) return true
        val airplane = PunchScheduler.airplaneMode(this)
        val valid = TravelRules.assess(candidate.fix(), airplane) == null
        if (valid != (TravelRules.assess(current.fix(), airplane) == null)) return valid
        if (!candidate.hasAccuracy()) return false
        if (!current.hasAccuracy()) return true
        return candidate.accuracy < current.accuracy
    }

    private fun bestCached(lm: LocationManager): Location? = try {
        lm.allProviders
            .mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }
            .filter { it.fix().ageMs in 0..TravelRules.MAX_CACHE_MS }
            .minByOrNull { it.fix().ageMs }
    } catch (_: SecurityException) {
        null
    }

    private fun stopLocationUpdates() {
        val lm = getSystemService(LocationManager::class.java)
        listeners.forEach { runCatching { lm.removeUpdates(it) } }
        listeners.clear()
    }

    /** 空中坐标、过期缓存和不可靠的定位只生成待确认项，不参与城市匹配和统计。 */
    private fun deliver(gen: Int, location: Location?, fromCache: Boolean, failure: Failure) {
        if (gen != generation || !locating) return
        locating = false
        handler.removeCallbacksAndMessages(null)
        stopLocationUpdates()
        val decisions = pending.toList()
        pending.clear()

        val airplane = PunchScheduler.airplaneMode(this)
        if (failure != Failure.NO_FIX) {
            decisions.forEach { d ->
                if (failure == Failure.LOCATION_OFF) {
                    waitForLocation(d.date.toString(), d.slot, expected = d.previous, newAttempt = true)
                } else {
                    recordAttempt(d.slot, "permission", "缺定位权限")
                    remindOnce(d.date, d.slot, "perm", PERM_TITLE, PERM_TEXT)
                }
            }
            disarmTimeout()
            stopIfIdle()
            return
        }

        val fix = location?.fix()
        val flightSignal = airborne
        val received = ZonedDateTime.now()
        writing++
        val app = applicationContext
        Thread {
            var saved = false
            try {
                // 交叉验证：top-3 候选 + 行程连续性锚点 + 定位误差圈，
                // 消掉真实边界（深圳/香港、珠海/澳门…）附近的最近邻模糊。
                // 锚点 = 最近一条非改判打卡(当日有手动更正则以更正为准),防粘滞链自续期。
                val db = PunchDb.get(app)
                val accuracy = fix?.accuracyM
                val candidates by lazy {
                    requireNotNull(location)
                    Cities.get(app).nearestByCity(location.latitude, location.longitude, 3)
                }
                // 锚点只取不晚于现在的记录(系统时间被拨到未来时打下的那条不能当锚)
                val prev = db.latestAnchorPunch(System.currentTimeMillis())?.let { anchor ->
                    val key = db.overrideFor(anchor.localDate)?.cityKey ?: anchor.cityKey
                    CityResolver.Prev(
                        cityKey = key,
                        ageHours = (System.currentTimeMillis() - anchor.epochMs) / 3_600_000.0,
                    )
                }
                val resolution by lazy { CityResolver.resolve(candidates, accuracy, prev) }
                val nowMs = received.toInstant().toEpochMilli()
                for (d in decisions) {
                    if (Prefs.punchPaused(app) || db.isSettled(d.date, d.slot)) continue
                    val shiftedSlot = d.slot != Slot.EXTRA && PunchRules.slotInWindow(received.toLocalTime()) != d.slot
                    val reason = TravelRules.reviewReason(
                        fix, airplane, flightSignal, d.previous, nowMs, received.toLocalDate() != d.date || shiftedSlot,
                    )
                    if (reason != null) {
                        if (d.slot == Slot.EXTRA) {
                            recordAttempt(d.slot, "no_fix", "首点定位不可靠，稍后打开应用再试")
                            continue
                        }
                        val suggestion = if (location != null && fix != null && fix.ageMs in 0..TravelRules.MAX_CACHE_MS &&
                            (reason == Reason.CACHE || reason == Reason.POOR)) resolution?.match else null
                        val review = PendingPunch(
                            d.date, d.slot, reason, (d.previous?.attempts ?: 0) + 1, nowMs,
                            suggestion?.cityKey, suggestion?.cityName,
                        )
                        if (db.saveAttempt(null, review)) {
                            val retry = PunchScheduler.scheduleRetry(app, review)
                            PunchScheduler.watchNetwork(app, review)
                            val detail = when (reason) {
                                Reason.FLIGHT -> "疑似在途，等待落地"
                                Reason.CACHE -> "缓存位置待确认"
                                Reason.POOR -> "定位精度不足"
                                Reason.NO_FIX -> "未取得可靠位置"
                            }
                            val event = when (reason) {
                                Reason.FLIGHT -> PunchLog.Event.FLIGHT
                                Reason.CACHE -> PunchLog.Event.CACHE
                                Reason.POOR -> PunchLog.Event.POOR
                                Reason.NO_FIX -> PunchLog.Event.NO_FIX
                            }
                            PunchLog.record(app, d.slot, event, retry)
                            recordAttempt(d.slot, "review", detail, retry)
                            if (retry == null) remindOnce(
                                d.date, d.slot, "review", "${slotLabel(d.slot)}的城市待确认",
                                "请打开首页确认城市，跨日后不会用新位置补记前一天。",
                                punchAction = review.inWindow(LocalDateTime.now()),
                            )
                        }
                        continue
                    }
                    requireNotNull(location)
                    val match = resolution?.match
                    val punch = Punch(
                        // 归属日期/时段/延迟一律取决策时刻:跨零点拿到的定位不会跑到第二天去
                        localDate = d.date,
                        slot = d.slot,
                        epochMs = nowMs,
                        zoneId = d.zone.id,
                        lat = location.latitude,
                        lng = location.longitude,
                        accuracyM = accuracy,
                        cityKey = match?.cityKey ?: "unknown",
                        cityName = match?.cityName ?: "未知位置",
                        delayed = d.delayed,
                        fromCache = fromCache,
                        viaContext = resolution?.viaContext == true,
                        recoveredFrom = d.previous?.reason,
                    )
                    if (db.saveAttempt(punch, null)) {
                        saved = true
                        recordAttempt(d.slot, "ok", punch.cityName + if (fromCache) " · 缓存位置" else "")
                    }
                }
                if (saved) {
                    // 天数变了:看看有没有阈值接近 / 达到(同一窗口期只提醒一次)
                    runCatching { ThresholdAlerts.check(app) }
                }
            } catch (_: Exception) {
                // 落库线程不允许把整个进程带崩;失败提醒用户
                decisions.firstOrNull()?.let { recordAttempt(it.slot, "failed", "保存失败") }
                runCatching { notifyRemind("打卡保存失败", FAIL_TEXT) }
            } finally {
                handler.post {
                    // 在落库或排好重试后才撤掉闹钟，避免中途进程退出后无人接手。
                    disarmTimeout()
                    writing--
                    if (saved) {
                        // 打上了:撤掉这个时段的重试与旧的失败提醒,别留着和首页矛盾的通知
                        PunchScheduler.cancelRetry(this)
                        getSystemService(NotificationManager::class.java).cancel(NOTIF_REMIND_ID)
                    }
                    if (pending.isNotEmpty() && !locating) requestLocation() else stopIfIdle()
                }
            }
        }.start()
    }

    /** 没有进行中的定位、落库与待决请求时才真正退出。 */
    private fun stopIfIdle() {
        if (locating || writing > 0 || pending.isNotEmpty()) return
        releaseWakeLock()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelfResult(lastStartId)
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        wakeLock = runCatching {
            getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "TernDays:punch")
                .apply { acquire(TravelRules.TIMEOUT_MS + 30_000L) }
        }.getOrNull()
    }

    private fun releaseWakeLock() {
        wakeLock?.let { if (it.isHeld) runCatching { it.release() } }
        wakeLock = null
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, TernDaysApp.CHANNEL_PUNCH)
            .setSmallIcon(R.drawable.ic_stat_tern)
            .setContentTitle("正在记录当前城市…")
            .setContentIntent(Intents.openApp(this))
            .setOngoing(true)
            .build()

    companion object {
        private const val NOTIF_ID = 10
        const val NOTIF_REMIND_ID = 11
        // 只在主线程访问，广播不需要再启动一个前台服务。
        private var active: WeakReference<PunchService>? = null

        internal fun finishTimeout(stamp: Long): Boolean {
            val service = active?.get() ?: return false
            if (service.timeoutStamp != stamp) return false
            // Handler 可能已先触发，不能让超时广播再消耗一次重试。
            if (service.locating) service.timeOut(service.generation)
            return service.writing > 0
        }

        internal fun recoverInterrupted(context: Context, date: String, slot: Slot, stamp: Long) {
            if (!Prefs.onboardingDone(context) || Prefs.punchPaused(context)) return
            val now = ZonedDateTime.now()
            val db = PunchDb.get(context)
            if (db.isSettled(now.toLocalDate(), slot)) return
            val previous = db.reviews().firstOrNull { it.inWindow(now.toLocalDateTime()) }
            val review = TravelRules.interruptedAttempt(date, slot, stamp, previous, now) ?: return
            if (Perms.missing(context) == Perms.Missing.LOCATION_SERVICES) {
                context.waitForLocation(date, slot, expected = previous, newAttempt = true)
                return
            }
            if (!db.saveAttempt(null, review)) return
            val retry = if (Perms.missing(context) == null) PunchScheduler.scheduleRetry(context, review) else null
            if (retry != null) PunchScheduler.watchNetwork(context, review)
            PunchLog.record(context, slot, PunchLog.Event.WATCHDOG_LOST, retry)
            context.recordAttempt(slot, "review", "后台定位中断", retry)
            if (retry == null) context.remindOnce(review.date, slot, "review",
                "${slotLabel(slot)}的城市待确认", "定位中断，请打开首页确认城市。")
        }
        /** GPS 误差小于此值即视为够准,不再等待 */
        private const val GOOD_ACCURACY_M = 80f

        /** 由用户在前台触发(打开应用):此时「仅使用期间」的定位权限也够用 */
        const val EXTRA_FOREGROUND = "foreground"

        // 提醒文案统一在这里(此前三处各写一份,还混着半角逗号)
        private const val PERM_TITLE = "定位权限被关闭"
        private const val PERM_TEXT = "打卡需要「始终允许」定位权限，请到设置中重新开启"
        private const val BG_TITLE = "后台打卡需要「始终允许」"
        private const val BG_TEXT = "定位权限现在是「仅使用期间」，到点时应用在后台拿不到位置。请在系统设置里改为「始终允许」"
        private const val OFF_TITLE = "系统定位服务已关闭"
        private const val OFF_TEXT = "定位仍不可用，请检查系统定位和睡眠省电设置。可在首页确认这次的城市。"
        private const val FAIL_TEXT = "没拿到定位。打开应用会立即补打；已过窗口的日子可在首页点「纠正」手动指定城市"
        private const val LATE_TEXT = "系统把这次打卡推迟到了窗口之外。打开应用可查看，可在首页点「纠正」手动指定城市"

        /**
         * 失败提醒。punchAction:带一个「立即打卡」按钮——从通知交互启动的前台服务
         * 不受后台启动限制,也能拿到「仅使用期间」的定位,应用被杀之后也能一键补上。
         */
        private fun remindNotification(context: Context, title: String, text: String, punchSlot: Slot?): Notification {
            val b = NotificationCompat.Builder(context, TernDaysApp.CHANNEL_REMIND)
                .setSmallIcon(R.drawable.ic_stat_tern)
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(NotificationCompat.BigTextStyle().bigText(text))
                .setContentIntent(Intents.openApp(context))
                .setOnlyAlertOnce(true)
                .setAutoCancel(true)
            if (punchSlot != null) {
                val intent = Intent(context, PunchService::class.java)
                    .putExtra(EXTRA_FOREGROUND, true)
                    .putExtra(PunchScheduler.EXTRA_SLOT, punchSlot.name)
                    .putExtra(PunchScheduler.EXTRA_DATE, LocalDate.now().toString())
                val pi = PendingIntent.getForegroundService(
                    context, REQUEST_PUNCH_NOW, intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                )
                b.addAction(0, "立即打卡", pi)
            }
            return b.build()
        }

        /** 今日卡片的「最近一次尝试」 */
        private fun Context.recordAttempt(slot: Slot?, result: String, detail: String, retryAtMs: Long? = null) {
            runCatching {
                val event = when (result) {
                    "ok" -> PunchLog.Event.SAVED
                    "no_fix" -> PunchLog.Event.NO_FIX
                    "blocked" -> PunchLog.Event.BLOCKED
                    "failed", "late" -> PunchLog.Event.FAILED
                    "location_off" -> PunchLog.Event.LOCATION_OFF
                    "permission", "needs_always" -> PunchLog.Event.PERMISSION
                    else -> null
                }
                if (event != null) PunchLog.record(this, slot, event, retryAtMs)
                Prefs.setLastAttempt(
                    applicationContext,
                    Prefs.Attempt(System.currentTimeMillis(), slot?.name ?: "", result, detail, retryAtMs),
                )
                DataBus.bump()
                if (Looper.myLooper() == Looper.getMainLooper()) TernDaysWidgetProvider.updateAll(this)
                else TernDaysWidgetProvider.pushAllSync(this)
            }
        }

        /**
         * 同一天同一时段同一类原因只提醒一次:此前定位总开关关着时每 10 分钟响一次铃。
         */
        private fun Context.remindOnce(
            date: LocalDate, slot: Slot?, kind: String, title: String, text: String, punchAction: Boolean = false,
        ) {
            val key = "$date|${slot?.name ?: "-"}|$kind"
            if (Prefs.lastRemindKey(this) == key) return
            Prefs.setLastRemindKey(this, key)
            notifyRemind(title, text, if (punchAction) slot else null)
        }

        /** punchSlot 非空时带「立即打卡」按钮,并记下是哪个时段(窗口关了再点要能说清楚) */
        private fun Context.notifyRemind(title: String, text: String, punchSlot: Slot? = null) {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIF_REMIND_ID, remindNotification(this, title, text, punchSlot))
        }

        private const val REQUEST_PUNCH_NOW = 3001

        private fun slotLabel(slot: Slot) = when (slot) {
            Slot.MORNING -> "早上 7 点"
            Slot.EVENING -> "下午 5 点"
            Slot.EXTRA -> "首点"
        }

        fun start(
            context: Context, slot: Slot?, isRetry: Boolean = false, fromForeground: Boolean = false,
            date: String? = LocalDate.now().toString(), attemptMs: Long? = null,
        ) {
            val intent = Intent(context, PunchService::class.java)
            intent.putExtra(PunchScheduler.EXTRA_DATE, date)
            if (slot != null) intent.putExtra(PunchScheduler.EXTRA_SLOT, slot.name)
            if (isRetry) intent.putExtra(PunchScheduler.EXTRA_RETRY, true)
            if (attemptMs != null) intent.putExtra(PunchScheduler.EXTRA_ATTEMPT_MS, attemptMs)
            if (fromForeground) intent.putExtra(EXTRA_FOREGROUND, true)
            if (Prefs.punchPaused(context)) return
            // 部分设备在系统定位关闭时连定位前台服务都不允许启动。
            if (slot != null && slot != Slot.EXTRA && !Perms.locationServicesEnabled(context)) {
                context.applicationContext.handleUnavailable(intent, cause = null)
                return
            }
            try {
                checkNotNull(context.startForegroundService(intent))
            } catch (e: Exception) {
                context.applicationContext.handleUnavailable(intent, e)
            }
        }

        private fun Intent.requestedSlot() = getStringExtra(PunchScheduler.EXTRA_SLOT)
            ?.let { runCatching { Slot.valueOf(it) }.getOrNull() }

        /** 同日闹钟拖过中午时仍告知用户。已确认的记录和被替换的旧重试不提醒。 */
        private fun Context.reportLateAlarm(intent: Intent, slot: Slot, now: ZonedDateTime) {
            val date = now.toLocalDate()
            val requestedDate = intent.getStringExtra(PunchScheduler.EXTRA_DATE)
            if (requestedDate != null && requestedDate != date.toString()) return
            if (slot != Slot.MORNING || now.toLocalTime() < PunchRules.MORNING_WINDOW_END) return
            val db = PunchDb.get(this)
            if (db.isSettled(date, slot)) return
            if (intent.getBooleanExtra(PunchScheduler.EXTRA_RETRY, false)) {
                val previous = db.reviews().firstOrNull { it.date == date && it.slot == slot }
                if (!TravelRules.matchesRetry(previous, requestedDate, slot, PunchScheduler.attemptMs(intent))) return
            }
            recordAttempt(slot, "late", "被系统推迟到了窗口之外")
            remindOnce(date, slot, "late", "${slotLabel(slot)}没能按时记录", LATE_TEXT)
        }

        /** 预检不通过和系统拒绝启动走同一条路径。开关关闭不等于权限被收回。 */
        private fun Context.handleUnavailable(intent: Intent?, cause: Exception?) {
            if (cause != null) android.util.Log.w("PunchService", "无法启动定位服务", cause)
            if (intent == null || !Prefs.onboardingDone(this) || Prefs.punchPaused(this)) return
            val now = ZonedDateTime.now()
            val date = now.toLocalDate()
            val slot = intent.requestedSlot() ?: return
            if (slot != Slot.EXTRA && PunchRules.slotInWindow(now.toLocalTime()) == null) {
                reportLateAlarm(intent, slot, now)
                return
            }
            val requestedDate = intent.getStringExtra(PunchScheduler.EXTRA_DATE)
            val retry = intent.getBooleanExtra(PunchScheduler.EXTRA_RETRY, false)
            val db = PunchDb.get(this)
            if (db.isSettled(date, slot)) return
            val previous = db.reviews().firstOrNull { it.date == date && it.slot == slot }
            if (retry && !TravelRules.acceptsRetry(
                    previous, requestedDate, slot, PunchScheduler.attemptMs(intent), now.toLocalDateTime(),
                )) return
            val review = TravelRules.blockedAttempt(requestedDate, slot, previous, now)
            if (review == null && slot != Slot.EXTRA) return
            if (cause != null) PunchLog.record(this, slot, PunchLog.Event.START_FAILED)
            // 若开关恰在预检之后恢复，仍先登记待补打，再按恢复事件提前重试。
            val missing = Perms.missing(this) ?: Perms.Missing.LOCATION_SERVICES.takeIf { cause == null }
            if (previous != null && (missing == Perms.Missing.LOCATION || missing == Perms.Missing.BACKGROUND)) {
                PunchScheduler.cancelRetry(this)
            }
            when (missing) {
                Perms.Missing.LOCATION_SERVICES -> {
                    waitForLocation(requestedDate, slot, expected = previous, newAttempt = retry)
                }
                Perms.Missing.LOCATION -> {
                    recordAttempt(slot, "permission", "缺定位权限")
                    remindOnce(date, slot, "perm", PERM_TITLE, PERM_TEXT)
                }
                Perms.Missing.BACKGROUND -> {
                    recordAttempt(slot, "needs_always", "需要「始终允许」定位")
                    remindOnce(date, slot, "bg", BG_TITLE, BG_TEXT)
                }
                null -> {
                    if (cause !is SecurityException && cause !is IllegalStateException) {
                        recordAttempt(slot, "failed", "定位服务启动失败")
                        remindOnce(date, slot, "failed", "定位服务启动失败", "请打开应用重试。")
                        return
                    }
                    if (review != null && !db.saveAttempt(null, review)) return
                    val at = review?.let { PunchScheduler.scheduleRetry(this, it) }
                    recordAttempt(slot, "blocked", "后台启动受限", at)
                    val message = if (review == null) "打开应用即可重新尝试记录首点。"
                        else "系统限制了后台定位。可在本时段内点「立即打卡」补打，过期后请打开应用确认城市。"
                    remindOnce(date, slot, "blocked", "${slotLabel(slot)}打卡受限", message, punchAction = review != null)
                }
            }
        }

        /** 只排复查，不用旧坐标补打。与恢复广播、手动确认共用锁，避免覆盖刚提前的闹钟。 */
        private fun Context.waitForLocation(
            date: String?, slot: Slot, expected: PendingPunch?, newAttempt: Boolean,
        ) = synchronized(PunchScheduler) {
            if (Prefs.punchPaused(this)) return
            val now = ZonedDateTime.now()
            val db = PunchDb.get(this)
            if (db.isSettled(now.toLocalDate(), slot)) return
            if (slot == Slot.EXTRA) {
                recordAttempt(slot, "location_off", "系统定位服务已关闭")
                remindOnce(now.toLocalDate(), slot, "off", OFF_TITLE, "请开启系统定位后重新打开应用记录首点。")
                return
            }
            val previous = db.reviews().firstOrNull { it.slot == slot && it.date == now.toLocalDate() }
            if (previous != expected) return
            val next = TravelRules.blockedAttempt(date, slot, previous, now) ?: return
            val last = Prefs.lastAttempt(this)?.takeIf {
                previous != null && it.atMs >= previous.lastAttemptMs && it.activeReview(listOf(previous), now) != null
            }
            val due = if (!newAttempt && previous != null) {
                TravelRules.pendingCheck(previous, now, last?.retryAtMs)
            } else null
            // 打开应用、开机或重复广播不消耗未到期的复查，也不重置用尽的次数。
            val review = when {
                previous != null && !newAttempt && TravelRules.keepWaiting(previous, due) -> previous
                previous == null && PunchScheduler.airplaneMode(this) -> next.copy(reason = Reason.FLIGHT)
                else -> next
            }
            if (review != previous && !db.saveAttempt(null, review)) return
            val at = PunchScheduler.scheduleRetry(this, review, due)
            if (review != previous || last?.result != "location_off" || last.retryAtMs != at) {
                recordAttempt(slot, "location_off", "系统定位暂时关闭", at)
            }
            if (Perms.locationServicesEnabled(this)) {
                // 预检到落库之间可能已经收到过恢复广播。
                PunchScheduler.expediteRetry(this, locationRestored = true)
            } else if (at == null) {
                remindOnce(review.date, slot, "off", OFF_TITLE, OFF_TEXT)
            }
        }

        /**
         * 打开应用/开机/时区变化时调用：
         *  1. 处于打卡窗口内且该时段缺记录 → 补打该时段；
         *  2. 否则若从未有过任何记录（首次安装）→ 立即打一个「首点」（EXTRA），
         *     不占早/晚槽，只作所在半天的兜底样本。
         * @param fromForeground 用户打开应用时为 true(「仅使用期间」的定位也能用)
         */
        fun maybeBackfill(context: Context, fromForeground: Boolean = false) {
            if (!Prefs.onboardingDone(context) || Prefs.punchPaused(context)) return
            val app = context.applicationContext
            // DB 查询(首次含建库)不占主线程
            Thread { backfillNow(app, fromForeground) }.apply { isDaemon = true }.start()
        }

        /** 由后台线程调用。广播接收器应等到重排复查完成再结束。 */
        internal fun backfillNow(app: Context, fromForeground: Boolean = false) {
            if (!Prefs.onboardingDone(app) || Prefs.punchPaused(app)) return
            try {
                val db = PunchDb.get(app)
                val now = LocalDateTime.now()
                val slot = PunchRules.slotToBackfill(
                    now,
                    hasMorning = db.isSettled(now.toLocalDate(), Slot.MORNING),
                    hasEvening = db.isSettled(now.toLocalDate(), Slot.EVENING),
                )
                when {
                    slot != null -> {
                        val current = db.reviews().firstOrNull { it.inWindow(now) }
                        if (fromForeground || current == null || TravelRules.canRetry(current)) {
                            start(app, slot, fromForeground = fromForeground, date = now.toLocalDate().toString())
                        }
                    }
                    !db.hasAnyPunch() && db.recordCount() == 0 -> start(app, Slot.EXTRA, fromForeground = fromForeground)
                }
            } catch (_: Exception) {
                // 补打检查失败不影响主流程,下次打开再试
            }
        }
    }
}

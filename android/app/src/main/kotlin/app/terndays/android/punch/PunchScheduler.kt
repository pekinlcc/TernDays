package app.terndays.android.punch

import android.app.AlarmManager
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.provider.Settings
import app.terndays.android.DataBus
import app.terndays.android.Prefs
import app.terndays.android.db.PunchDb
import app.terndays.android.util.Intents
import app.terndays.android.util.Perms
import app.terndays.android.widget.TernDaysWidgetProvider
import app.terndays.core.PendingPunch
import app.terndays.core.PunchRules
import app.terndays.core.Slot
import app.terndays.core.TravelRules
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZonedDateTime

/**
 * 用 AlarmManager 精确闹钟驱动每天两次打卡。
 * 每次只排「下一次」，触发后（或时区/时间变更后）再排下一次。
 */
object PunchScheduler {

    const val ACTION_PUNCH = "app.terndays.action.PUNCH"
    const val ACTION_RETRY = "app.terndays.action.PUNCH_RETRY"
    const val ACTION_TIMEOUT = "app.terndays.action.PUNCH_TIMEOUT"
    const val EXTRA_SLOT = "slot"
    const val EXTRA_RETRY = "retry"
    const val EXTRA_DATE = "date"
    const val EXTRA_ATTEMPT_MS = "attempt_ms"
    const val ACTION_NETWORK = "app.terndays.action.PUNCH_NETWORK"
    private const val REQUEST_CODE = 1001
    private const val REQUEST_CODE_RETRY = 1002
    private const val REQUEST_CODE_NETWORK = 1003
    private const val REQUEST_CODE_TIMEOUT = 1004

    fun attemptMs(intent: Intent?): Long? =
        if (intent?.hasExtra(EXTRA_ATTEMPT_MS) == true) intent.getLongExtra(EXTRA_ATTEMPT_MS, 0L) else null

    fun scheduleNext(context: Context) {
        // 暂停自动打卡时不排闹钟,并撤掉已经排上的(开机 / 时区变化 / 回到应用都会走到这里)
        if (Prefs.punchPaused(context)) {
            cancelAll(context)
            return
        }
        val next = PunchRules.nextPunchTime(ZonedDateTime.now())
        val slot = if (next.hour < 12) Slot.MORNING else Slot.EVENING

        val intent = Intent(context, PunchReceiver::class.java)
            .setAction(ACTION_PUNCH)
            .putExtra(EXTRA_SLOT, slot.name)
            .putExtra(EXTRA_DATE, next.toLocalDate().toString())
        val pi = PendingIntent.getBroadcast(
            context, REQUEST_CODE, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        setWakeAlarm(context, next.toInstant().toEpochMilli(), pi)
    }

    fun airplaneMode(context: Context): Boolean =
        Settings.Global.getInt(context.contentResolver, Settings.Global.AIRPLANE_MODE_ON, 0) == 1

    /** 正常重试按已用次数退避，恢复广播或重启可指定同一时段内的复查时间。 */
    @Synchronized
    fun scheduleRetry(context: Context, review: PendingPunch, atMs: Long? = null): Long? {
        if (Prefs.punchPaused(context)) return null
        val zone = ZoneId.systemDefault()
        val now = LocalDateTime.now(zone)
        if (!review.inWindow(now)) return null
        val ms = atMs ?: TravelRules.nextRetry(review, now)?.atZone(zone)?.toInstant()?.toEpochMilli()
        if (ms == null) {
            // 前台提前尝试也可能用尽次数，此时上轮的闹钟可能还没响。
            cancelRetry(context)
            return null
        }
        if (!review.inWindow(java.time.Instant.ofEpochMilli(ms).atZone(zone).toLocalDateTime())) return null
        return runCatching {
            setWakeAlarm(context, ms, retryIntent(context, review))
            ms
        }.onFailure { PunchLog.record(context, review.slot, PunchLog.Event.RETRY_FAILED) }.getOrNull()
    }

    /** 重新读取当前开关和待确认项。已经完成、手动确认或正在定位时不另外启动服务。 */
    @Synchronized
    fun expediteRetry(context: Context, locationRestored: Boolean) {
        if (!Prefs.onboardingDone(context) || Prefs.punchPaused(context) ||
            airplaneMode(context) || Perms.missing(context) != null) return
        val now = ZonedDateTime.now()
        val review = PunchDb.get(context).reviews().firstOrNull { it.inWindow(now.toLocalDateTime()) } ?: return
        val started = Prefs.punchStart(context)
        if (started != null && started > review.lastAttemptMs &&
            now.toInstant().toEpochMilli() - started in 0..TravelRules.TIMEOUT_MS) return
        val last = Prefs.lastAttempt(context)?.takeIf { it.activeReview(listOf(review), now) != null }
        if (locationRestored && last?.result != "location_off") return
        val requested = TravelRules.earlierRetry(review, now, last?.retryAtMs, locationRestored) ?: return
        val at = scheduleRetry(context, review, requested) ?: return
        if (locationRestored) PunchLog.record(context, review.slot, PunchLog.Event.LOCATION_RESTORED, at)
        if (last != null) {
            Prefs.setLastAttempt(context, last.copy(retryAtMs = at))
            DataBus.bump()
            TernDaysWidgetProvider.updateAll(context)
        }
    }

    // 进程内的 Handler 会随应用一起暂停。独立闹钟只负责结束这一轮，不替换主闹钟或重试。
    private fun timeoutIntent(context: Context, intent: Intent = Intent()): PendingIntent =
        PendingIntent.getBroadcast(
            context, REQUEST_CODE_TIMEOUT, intent.setClass(context, PunchReceiver::class.java).setAction(ACTION_TIMEOUT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

    @Synchronized
    fun armTimeout(context: Context, date: String, slot: Slot, startedMs: Long) {
        if (slot == Slot.EXTRA || Prefs.punchPaused(context)) return
        val intent = Intent().putExtra(EXTRA_SLOT, slot.name).putExtra(EXTRA_DATE, date)
            .putExtra(EXTRA_ATTEMPT_MS, startedMs)
        runCatching {
            setWakeAlarm(context, startedMs + TravelRules.TIMEOUT_MS, timeoutIntent(context, intent))
            Prefs.setPunchStart(context, startedMs)
        }.onFailure { PunchLog.record(context, slot, PunchLog.Event.WATCHDOG_FAILED) }
    }

    @Synchronized
    fun cancelTimeout(context: Context, startedMs: Long? = null): Boolean {
        val active = Prefs.punchStart(context) ?: return false
        if (startedMs != null && active != startedMs) return false
        Prefs.setPunchStart(context, null)
        runCatching { context.getSystemService(AlarmManager::class.java).cancel(timeoutIntent(context)) }
        return true
    }

    /** 手动确认当前时段后立即撤销提醒，撤销更正时按原来的尝试次数恢复。 */
    @Synchronized
    fun onReviewChanged(context: Context, before: PendingPunch?, after: PendingPunch?) {
        if (before == after) return
        val last = Prefs.lastAttempt(context)
        if (before != null) {
            cancelRetry(context)
            context.getSystemService(NotificationManager::class.java).cancel(PunchService.NOTIF_REMIND_ID)
        }
        val at = after?.takeIf { Perms.anyLocation(context) && Perms.backgroundLocation(context) }
            ?.let { scheduleRetry(context, it, TravelRules.pendingCheck(it, ZonedDateTime.now(), null)) }
        val review = after ?: before ?: return
        if (last != null && last.activeReview(listOf(review), ZonedDateTime.now()) != null) {
            Prefs.setLastAttempt(context, last.copy(retryAtMs = at))
        }
    }

    /** 只在待确认且离线时等网络恢复。使用系统回调，无需常驻服务或实际联网。 */
    fun watchNetwork(context: Context, review: PendingPunch) {
        stopWatching(context)
        if (Prefs.punchPaused(context) ||
            TravelRules.recoveryTime(review, LocalDateTime.now(), System.currentTimeMillis()) == null) return
        runCatching {
            val cm = context.getSystemService(ConnectivityManager::class.java)
            if (cm.activeNetwork == null) {
                val request = NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build()
                cm.registerNetworkCallback(request, networkIntent(context))
            }
        }
    }

    private fun networkIntent(context: Context) = PendingIntent.getBroadcast(
        context, REQUEST_CODE_NETWORK, Intent(context, PunchReceiver::class.java).setAction(ACTION_NETWORK),
        PendingIntent.FLAG_IMMUTABLE,
    )

    fun stopWatching(context: Context) {
        runCatching { context.getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(networkIntent(context)) }
    }

    /**
     * 打卡与重试一律用「闹钟时钟」(setAlarmClock)排,不用 setExactAndAllowWhileIdle。
     * 部分国产 ROM 会在应用退到后台约 1 分钟后冻结进程,并把它的普通精确闹钟一并挂起,直到用户
     * 再打开应用——电池优化白名单、自启动全开也照样挂(实测 nubia MyOS 16 的 FEAT_POWER_NF:
     * 日志 "powerSaver restricted",闹钟被推到一年后;同一时刻排的闹钟时钟不受限,到点照常唤醒)。
     * 代价是状态栏出现闹钟图标、「下一个闹钟」可能显示 07:00 / 17:00;点它打开应用首页。
     */
    private fun setWakeAlarm(context: Context, atMs: Long, pi: PendingIntent) {
        val am = context.getSystemService(AlarmManager::class.java)
        if (canExact(context)) {
            am.setAlarmClock(AlarmManager.AlarmClockInfo(atMs, Intents.openApp(context)), pi)
        } else {
            // 没有精确闹钟权限时降级为非精确（设置页会提示用户开启）
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi)
        }
    }

    /** 暂停自动打卡时撤掉定时打卡、超时检查和重试闹钟。 */
    fun cancelAll(context: Context) {
        cancelTimeout(context)
        runCatching {
            val am = context.getSystemService(AlarmManager::class.java)
            val punch = Intent(context, PunchReceiver::class.java).setAction(ACTION_PUNCH)
            am.cancel(
                PendingIntent.getBroadcast(
                    context, REQUEST_CODE, punch,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                ),
            )
        }
        cancelRetry(context)
    }

    /** 该时段已经打上:撤掉还没触发的重试,免得到点又闪一次前台通知。 */
    @Synchronized
    fun cancelRetry(context: Context) {
        stopWatching(context)
        runCatching {
            context.getSystemService(AlarmManager::class.java).cancel(retryIntent(context, null))
        }
    }

    private fun retryIntent(context: Context, review: PendingPunch?): PendingIntent {
        val intent = Intent(context, PunchReceiver::class.java)
            .setAction(ACTION_RETRY)
            .putExtra(EXTRA_SLOT, review?.slot?.name)
            .putExtra(EXTRA_DATE, review?.date?.toString())
            .putExtra(EXTRA_ATTEMPT_MS, review?.lastAttemptMs ?: 0L)
            .putExtra(EXTRA_RETRY, true)
        // 同一个 requestCode + FLAG_UPDATE_CURRENT:任何时刻最多只有一个重试在排队
        return PendingIntent.getBroadcast(
            context, REQUEST_CODE_RETRY, intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun canExact(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 31) return true
        return context.getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
    }
}

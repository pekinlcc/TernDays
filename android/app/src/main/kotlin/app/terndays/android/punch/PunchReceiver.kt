package app.terndays.android.punch

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.terndays.android.DataBus
import app.terndays.android.Prefs
import app.terndays.android.db.PunchDb
import app.terndays.android.util.Perms
import app.terndays.android.widget.TernDaysWidgetProvider
import app.terndays.core.Slot
import java.time.ZonedDateTime

class PunchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == PunchScheduler.ACTION_TIMEOUT) {
            val stamp = PunchScheduler.attemptMs(intent) ?: return
            if (!PunchScheduler.cancelTimeout(context, stamp)) return
            val slot = intent.getStringExtra(PunchScheduler.EXTRA_SLOT)
                ?.let { runCatching { Slot.valueOf(it) }.getOrNull() } ?: return
            val date = intent.getStringExtra(PunchScheduler.EXTRA_DATE) ?: return
            PunchLog.record(context, slot, PunchLog.Event.WATCHDOG)
            // 同进程的 Service 和广播都在主线程，仍存活时让原服务只交付一次。
            if (PunchService.finishTimeout(stamp)) return
            val result = goAsync()
            Thread {
                try {
                    PunchService.recoverInterrupted(context.applicationContext, date, slot, stamp)
                } finally {
                    result.finish()
                }
            }.start()
            return
        }
        if (intent.action == PunchScheduler.ACTION_NETWORK || intent.action == Intent.ACTION_AIRPLANE_MODE_CHANGED) {
            if (intent.action == PunchScheduler.ACTION_NETWORK) PunchScheduler.stopWatching(context)
            if (!Prefs.onboardingDone(context) || Prefs.punchPaused(context) ||
                PunchScheduler.airplaneMode(context) || Perms.missing(context) != null) return
            val result = goAsync()
            Thread {
                try {
                    val now = ZonedDateTime.now()
                    val review = PunchDb.get(context).reviews().firstOrNull { it.inWindow(now.toLocalDateTime()) }
                    if (review != null) {
                        val at = PunchScheduler.scheduleRetry(context, review, recovery = true)
                        val last = Prefs.lastAttempt(context)
                        if (at != null && last != null && last.activeReview(listOf(review), now) != null) {
                            Prefs.setLastAttempt(context, last.copy(retryAtMs = at))
                            DataBus.bump()
                            runCatching { TernDaysWidgetProvider.pushAllSync(context) }
                        }
                    }
                } finally {
                    result.finish()
                }
            }.start()
            return
        }
        val isRetry = intent.action == PunchScheduler.ACTION_RETRY
        if (intent.action != PunchScheduler.ACTION_PUNCH && !isRetry) return
        // 先排下一次，保证链条不中断（重试不动主链条）
        val slot = intent.getStringExtra(PunchScheduler.EXTRA_SLOT)
            ?.let { runCatching { Slot.valueOf(it) }.getOrNull() }
        val date = intent.getStringExtra(PunchScheduler.EXTRA_DATE)
        if (!isRetry) PunchScheduler.scheduleNext(context)
        val attemptMs = PunchScheduler.attemptMs(intent)
        // 启动被系统拒绝时，保住进程直到待补打记录、重试闹钟和小组件都已更新。
        val result = goAsync()
        Thread {
            try {
                PunchLog.record(context, slot, if (isRetry) PunchLog.Event.RETRY else PunchLog.Event.ALARM)
                PunchService.start(context, slot, isRetry = isRetry, date = date, attemptMs = attemptMs)
            } finally {
                result.finish()
            }
        }.start()
    }
}

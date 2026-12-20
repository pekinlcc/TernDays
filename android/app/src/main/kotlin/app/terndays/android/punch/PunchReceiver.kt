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
                PunchService.start(context, slot, isRetry = isRetry, date = date, attemptMs = attemptMs)
            } finally {
                result.finish()
            }
        }.start()
    }
}

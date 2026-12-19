package app.terndays.android.punch

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import app.terndays.android.DataBus
import app.terndays.android.Prefs
import app.terndays.android.db.PunchDb
import app.terndays.android.widget.TernDaysWidgetProvider
import app.terndays.core.Slot
import java.time.LocalDateTime

class PunchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == PunchScheduler.ACTION_NETWORK || intent.action == Intent.ACTION_AIRPLANE_MODE_CHANGED) {
            if (intent.action == PunchScheduler.ACTION_NETWORK) PunchScheduler.stopWatching(context)
            if (!Prefs.onboardingDone(context) || Prefs.punchPaused(context) || PunchScheduler.airplaneMode(context)) return
            val result = goAsync()
            Thread {
                try {
                    val now = LocalDateTime.now()
                    val review = PunchDb.get(context).reviews().firstOrNull { it.inWindow(now) }
                    if (review != null) {
                        val at = PunchScheduler.scheduleRetry(context, review, recovery = true)
                        val last = Prefs.lastAttempt(context)
                        if (at != null && last?.result == "review" && last.slot == review.slot.name) {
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
        PunchService.start(context, slot, isRetry = isRetry, date = date)
    }
}

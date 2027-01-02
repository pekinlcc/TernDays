package app.terndays.android

import android.app.Application
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.location.LocationManager
import androidx.core.content.ContextCompat
import app.terndays.android.punch.PunchReceiver
import app.terndays.android.punch.PunchScheduler
import app.terndays.android.widget.TernDaysWidgetProvider

class TernDaysApp : Application() {

    private var fontScale = 1f

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (fontScale != newConfig.fontScale) {
            fontScale = newConfig.fontScale
            TernDaysWidgetProvider.updateAll(this)
        }
    }

    override fun onCreate() {
        super.onCreate()
        fontScale = resources.configuration.fontScale
        createChannels()
        // 广播用于提前补打。进程被回收或系统延迟广播时，仍由已安排的闹钟复查。
        ContextCompat.registerReceiver(
            this, PunchReceiver(), IntentFilter(Intent.ACTION_AIRPLANE_MODE_CHANGED).apply {
                addAction(LocationManager.MODE_CHANGED_ACTION)
            },
            ContextCompat.RECEIVER_NOT_EXPORTED,
        )
        if (Prefs.onboardingDone(this)) {
            PunchScheduler.scheduleNext(this)
        }
    }

    private fun createChannels() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_PUNCH, "定位打卡", NotificationManager.IMPORTANCE_LOW).apply {
                description = "每天 07:00 / 17:00 打卡时短暂显示"
                setShowBadge(false)
            },
        )
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_REMIND, "打卡提醒", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "打卡失败或需要补打时提醒"
            },
        )
    }

    companion object {
        const val CHANNEL_PUNCH = "punch"
        const val CHANNEL_REMIND = "remind"
    }
}

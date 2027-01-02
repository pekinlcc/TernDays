package app.terndays.android.punch

import android.content.Context
import android.content.SharedPreferences
import app.terndays.core.Slot
import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 只接收固定事件，避免把定位、城市名或系统异常内容写进诊断记录。 */
object PunchLog {
    enum class Event(val label: String) {
        ALARM("收到定时打卡闹钟"), RETRY("收到重试闹钟"), START("开始定位"),
        CANDIDATE("收到合格位置"), TIMEOUT("定位超时"), WATCHDOG("检查打卡进度"),
        WATCHDOG_LOST("上次打卡未完成"), WATCHDOG_FAILED("未能安排打卡检查"),
        RETRY_FAILED("未能安排重试"), BLOCKED("后台启动受限"), NO_FIX("未取得可靠位置"),
        FLIGHT("疑似在途"), POOR("定位精度不足"), CACHE("位置过旧"),
        LOCATION_OFF("系统定位关闭"), LOCATION_RESTORED("系统定位已恢复"),
        START_FAILED("定位服务启动失败"), SAVED("打卡成功"), FAILED("打卡失败"), PERMISSION("定位权限不足"),
    }

    const val LIMIT = 50
    private const val KEY = "events"
    private val stamp = DateTimeFormatter.ofPattern("MM-dd HH:mm:ss", Locale.ROOT)
    private val clock = DateTimeFormatter.ofPattern("HH:mm:ss", Locale.ROOT)
    private fun prefs(context: Context) = context.getSharedPreferences("punch_log", Context.MODE_PRIVATE)

    @Synchronized
    fun record(context: Context, slot: Slot?, event: Event, retryAtMs: Long? = null) {
        // 日志写入失败不能阻断打卡。按发生时的当地时间显示，跨时区后仍能核对原定时刻。
        runCatching {
            val now = ZonedDateTime.now()
            val period = when (slot) {
                Slot.MORNING -> " · 早间"
                Slot.EVENING -> " · 晚间"
                Slot.EXTRA -> " · 首点"
                null -> ""
            }
            val action = if (event == Event.LOCATION_OFF) "复查" else "重试"
            val retry = retryAtMs?.let { " · 预计 ${clock.format(Instant.ofEpochMilli(it).atZone(now.zone))} $action" }.orEmpty()
            val line = "${stamp.format(now)}$period\t${event.label}$retry"
            val log = prefs(context)
            val recent = log.getString(KEY, null).orEmpty().lineSequence().filter { it.isNotBlank() }
            val text = (sequenceOf(line) + recent).take(LIMIT).joinToString("\n")
            log.edit().putString(KEY, text).apply()
        }
    }

    /** 返回取消监听的函数。弹窗打开时也能看到后续定位和补打结果。 */
    fun observe(context: Context, onChange: (List<String>) -> Unit): () -> Unit {
        val log = prefs(context)
        fun refresh() = onChange(log.getString(KEY, null)?.lines().orEmpty())
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> refresh() }
        log.registerOnSharedPreferenceChangeListener(listener)
        refresh()
        return { log.unregisterOnSharedPreferenceChangeListener(listener) }
    }

    @Synchronized
    fun clear(context: Context) = prefs(context).edit().remove(KEY).apply()
}

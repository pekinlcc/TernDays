package app.terndays.core

import java.time.Instant
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 桌面和设置预览共用的年度排行及当日打卡状态。 */
object WidgetSummary {

    data class CityLine(val name: String, val days: String, val key: String)

    data class Today(
        val status: String,
        val morning: String,
        val evening: String,
        val morningTime: String,
        val eveningTime: String,
        val hint: String?,
        val complete: Boolean,
        val pending: Boolean, // 需要用户处理，等待自动复查的时段不标为待确认。
    ) {
        val morningWaiting get() = morning in waitingLabels
        val eveningWaiting get() = evening in waitingLabels
    }

    private const val WAITING = "待打卡"
    private const val LOCATING = "待定位"
    private const val RECOVERING = "待补打"
    private val waitingLabels = setOf(WAITING, LOCATING, RECOVERING)
    private val clock = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

    fun today(
        now: ZonedDateTime, punches: List<Punch>, overrides: List<DayOverride>,
        reviews: List<PendingPunch>, paused: Boolean, retryAtMs: Long? = null,
        setup: Boolean = true, settingsHint: String? = null, blockedSlot: Slot? = null,
        locationOff: Boolean = false, locationSlot: Slot? = null,
    ): Today {
        val date = now.toLocalDate()
        fun sample(slot: Slot) = punches.firstOrNull { it.localDate == date && it.slot == slot }
        val (am, pm) = DayCounting.halfSamples(
            sample(Slot.MORNING), sample(Slot.EVENING), sample(Slot.EXTRA),
            overrides.filter { it.localDate == date },
        )
        val awaiting = reviews.filter { review ->
            review.date == date && sample(review.slot) == null &&
                overrides.none { it.localDate == date && (it.scope == OverrideScope.FULL || it.scope == review.scope) }
        }
        val current = awaiting.firstOrNull { it.inWindow(now.toLocalDateTime()) }
            ?.takeIf { setup && !paused && settingsHint == null }
        val retry = if (current != null && retryAtMs != null) {
            TravelRules.pendingCheck(current, now, retryAtMs)?.let { Instant.ofEpochMilli(it).atZone(now.zone) }
        } else null
        val waiting = locationSlot?.takeIf { it == current?.slot && retry != null }
        val settings = settingsHint ?: "请开启定位服务".takeIf { locationOff && waiting == null }
        val blocked = blockedSlot?.takeIf { !locationOff && it == current?.slot }
        val pending = awaiting.any { it.slot != waiting }
        val pendingSlots = PunchRules.pendingSlots(now.hour)
        fun label(slot: Slot, value: DayCounting.HalfSample?): String = when {
            slot == waiting -> if (locationOff) LOCATING else RECOVERING
            slot == blocked -> "点击补打"
            awaiting.any { it.slot == slot } -> "待确认"
            value != null -> value.cityName
            !setup -> "未开启"
            paused -> "已暂停"
            slot !in pendingSlots -> "未记录"
            else -> WAITING
        }
        fun time(slot: Slot, value: DayCounting.HalfSample?, target: String): String {
            if (value == null || value.manual || awaiting.any { it.slot == slot }) return target
            return value.punch?.let(Fmt::clock) ?: target
        }
        val firstPoint = listOfNotNull(am, pm).any { !it.manual && it.punch?.slot == Slot.EXTRA }
        val complete = am != null && pm != null && !firstPoint
        val status = when {
            !setup -> "待设置"
            paused -> "已暂停"
            settings != null && (!complete || awaiting.isNotEmpty()) -> "需处理"
            blocked != null -> "后台受限"
            pending -> "待确认"
            waiting != null -> if (locationOff) "等待定位" else "等待补打"
            complete -> "已打卡"
            firstPoint -> "含首点"
            am != null -> "已记早间"
            pm != null -> "已记晚间"
            now.hour >= 12 -> "早间漏记"
            else -> WAITING
        }
        // 宽版只在需要关注时补充提示。正常时只展示早晚两条记录。
        val hint = when {
            !setup -> "请打开应用"
            paused -> "已暂停"
            settings != null && (!complete || awaiting.isNotEmpty()) -> settings
            retry != null -> clock.format(retry) + if (locationOff) " 复查" else " 重试"
            blocked != null -> null
            awaiting.isNotEmpty() -> "请确认城市"
            else -> null
        }
        return Today(status, label(Slot.MORNING, am), label(Slot.EVENING, pm),
            time(Slot.MORNING, am, "07:00"), time(Slot.EVENING, pm, "17:00"), hint,
            complete && setup && !paused && awaiting.isEmpty(), pending)
    }

    /** 宽版标题下的早晚记录作为一组居中。行间距取可用留白的三分之一，最多 16dp。 */
    fun punchGap(contentHeightDp: Int, scale: Float, hasHint: Boolean): Int {
        val title = 20 * scale
        val row = maxOf(20f, 20 * scale) // 日出、日落图标固定 20dp
        val hint = if (hasHint) 17 * scale else 0f
        return ((contentHeightDp - title - 2 * row - hint) / 3).toInt().coerceIn(0, 16)
    }

    /** 极窄或大字号时优先保证城市与天数完整，退回单列。 */
    fun wide(widthDp: Int, heightDp: Int, scale: Float): Boolean =
        widthDp >= 250 + 80 * (scale - 1).coerceAtLeast(0f) &&
            (heightDp <= 0 || heightDp >= 28 + 76 * scale)

    /** 宽版只有一两行时与早晚记录共用行。按实际可见的行数判断，兼顾缩短组件和大字号。 */
    fun pairWithPunches(wide: Boolean, cityCount: Int, maxRows: Int): Boolean =
        wide && minOf(cityCount, maxRows) in 1..2

    data class Model(
        val yearLabel: String,          // "2026 年"
        val topCities: List<CityLine>,  // 按天数降序，最多 topN 个
        /** 今年还空着、但往年有记录(典型:元旦凌晨):空态要说「今年的第一条会在下次打卡后出现」 */
        val newYearEmpty: Boolean = false,
    )

    fun build(stats: YearStats, topN: Int = 3): Model = Model(
        yearLabel = "${stats.year} 年",
        topCities = stats.cities.take(topN).map {
            CityLine(it.cityName, DayCounting.formatDays(it.days), it.cityKey)
        },
        newYearEmpty = stats.cities.isEmpty() && (stats.trackingSince?.let { it.year < stats.year } == true),
    )

    /**
     * 小组件竖向放得下几行城市(1–3)。与 tools/gen_widget_layouts.py 的布局一致:
     * 预算按上下内边距 32dp、年份后 8dp 和行间 6dp 估算，实际剩余空间由布局均分。
     * 年份约 14dp 行高，天数约 22dp 行高，随系统字号缩放。
     * 此前把整个阈值乘 fontScale,连不随字号变的边距也一起放大,大字号下平白少一行。
     *
     * @param heightDp 启动器给的可用高度;0 = 没给尺寸,按标准 2×2 放满 3 行
     * @param fontScale 文字缩放(Android 14+ 为非线性缩放,调用方按 19sp 实测换算)
     */
    fun maxRows(heightDp: Int, fontScale: Float): Int {
        if (heightDp <= 0) return 3
        val s = fontScale.coerceIn(0.85f, 2f)
        fun need(n: Int) = 32 + 8 + 6 * (n - 1) + 14 * s + 22 * s * n
        return when {
            heightDp >= need(3) -> 3
            heightDp >= need(2) -> 2
            else -> 1
        }
    }
}

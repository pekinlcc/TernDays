package app.terndays.core

import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZonedDateTime

/** 待确认信息与打卡分开保存，不生成虚构坐标，也不占正式打卡的唯一键。 */
data class PendingPunch(
    val date: LocalDate,
    val slot: Slot,
    val reason: TravelRules.Reason,
    val attempts: Int,
    val lastAttemptMs: Long,
    val cityKey: String? = null,
    val cityName: String? = null,
) {
    val scope: OverrideScope
        get() = if (slot == Slot.MORNING) OverrideScope.MORNING else OverrideScope.EVENING

    fun inWindow(now: LocalDateTime): Boolean =
        now.toLocalDate() == date && PunchRules.slotInWindow(now.toLocalTime()) == slot
}

object TravelRules {
    enum class Reason { FLIGHT, CACHE, POOR, NO_FIX }

    data class Fix(
        val ageMs: Long,
        val accuracyM: Double?,
        val speedMps: Double? = null,
        val altitudeM: Double? = null,
    )

    const val FRESH_MS = 5 * 60_000L
    const val MAX_CACHE_MS = 30 * 60_000L
    const val TIMEOUT_MS = 90_000L
    private const val SETTLE_MS = 3_000L
    private const val EARLY_FINISH_MS = 6_000L
    private val retryMinutes = listOf(PunchRules.RETRY_DELAY.toMinutes(), 30L, 60L, 120L)

    // 四轮定时重试用完后，长航班落地仍有一次恢复事件触发的机会。
    fun canRetry(p: PendingPunch) = p.attempts in 1..(retryMinutes.size + 1)

    /** 打开应用不是一次重试。已有复查尚未到期或只剩恢复事件时，保留原有次数。 */
    fun keepWaiting(p: PendingPunch, pendingMs: Long?): Boolean =
        pendingMs != null || p.attempts > retryMinutes.size

    /** 合格位置才进入短暂择优。晚到的合格点立即交付，不把弱信号当成合格点。 */
    fun settleDelayMs(elapsedMs: Long): Long =
        (EARLY_FINISH_MS - elapsedMs.coerceAtLeast(0)).coerceIn(0, SETTLE_MS)

    /** 进程退出后系统闹钟接手超时。已落库、已过时段或新一轮已处理时不再消费次数。 */
    fun interruptedAttempt(
        date: String?, slot: Slot?, startedMs: Long, previous: PendingPunch?, now: ZonedDateTime,
    ): PendingPunch? {
        if (startedMs <= 0 || startedMs > now.toInstant().toEpochMilli() ||
            (previous != null && previous.lastAttemptMs >= startedMs)) return null
        val start = Instant.ofEpochMilli(startedMs).atZone(now.zone)
        if (start.toLocalDate() != now.toLocalDate() || PunchRules.slotInWindow(start.toLocalTime()) != slot) return null
        return blockedAttempt(date, slot, previous, now)
    }

    /** 重试只属于排它的那次尝试。旧版闹钟没有时间戳，仍须匹配日期、时段和未确认记录。 */
    fun matchesRetry(previous: PendingPunch?, date: String?, slot: Slot?, attemptMs: Long?): Boolean =
        previous != null && previous.date.toString() == date && previous.slot == slot &&
            canRetry(previous) && (attemptMs == null || attemptMs == previous.lastAttemptMs)

    fun acceptsRetry(
        previous: PendingPunch?, date: String?, slot: Slot?, attemptMs: Long?, now: LocalDateTime,
    ): Boolean = previous?.inWindow(now) == true && matchesRetry(previous, date, slot, attemptMs)

    /** 启动被拒、定位关闭或进程中断时没有新定位。保留之前的航班证据和候选城市。 */
    fun blockedAttempt(date: String?, slot: Slot?, previous: PendingPunch?, now: ZonedDateTime): PendingPunch? {
        if (slot == null || date != now.toLocalDate().toString() ||
            slot != PunchRules.slotInWindow(now.toLocalTime())) return null
        val ms = now.toInstant().toEpochMilli()
        if (previous == null) return PendingPunch(now.toLocalDate(), slot, Reason.NO_FIX, 1, ms)
        if (!previous.inWindow(now.toLocalDateTime())) return null
        return previous.copy(attempts = previous.attempts + 1, lastAttemptMs = ms)
    }

    /** 优先使用开机后的时钟。部分定位源把纪元时间写进了开机时间字段，仅这种情况退回定位时间。 */
    fun ageMs(nowNanos: Long, fixNanos: Long, nowMs: Long, fixMs: Long): Long {
        if (fixNanos <= 0 || fixNanos / 1_000_000 > 1_000_000_000_000L) {
            return if (fixMs in 1..nowMs) nowMs - fixMs else -1
        }
        if (fixNanos > nowNanos) return -1
        return (nowNanos - fixNanos) / 1_000_000
    }

    fun airborne(fix: Fix, airplaneMode: Boolean): Boolean {
        val speed = fix.speedMps ?: 0.0
        val altitude = fix.altitudeM ?: 0.0
        return speed >= 125 || altitude >= 7000 || (speed >= 55 && altitude >= 3500) ||
            (airplaneMode && speed >= 45)
    }

    /** null 表示可信。飞行模式本身不否决地面实测点；高原、高铁也不单凭海拔或一般车速判飞行。 */
    fun assess(fix: Fix?, airplaneMode: Boolean, afterFlight: Boolean = false): Reason? {
        if (fix == null || fix.ageMs !in 0..MAX_CACHE_MS) {
            return if (airplaneMode || afterFlight) Reason.FLIGHT else Reason.NO_FIX
        }
        if (airborne(fix, airplaneMode)) return Reason.FLIGHT
        if (fix.ageMs > FRESH_MS) return if (airplaneMode || afterFlight) Reason.FLIGHT else Reason.CACHE
        // 机上 Wi-Fi 也可能返回看似精确的网络点，飞行模式下需要地面信号佐证。
        if (airplaneMode && fix.speedMps == null && fix.altitudeM == null) return Reason.FLIGHT
        if (fix.accuracyM == null || !fix.accuracyM.isFinite() || fix.accuracyM !in 0.0..1500.0) {
            return if (airplaneMode || afterFlight) Reason.FLIGHT else Reason.POOR
        }
        return null
    }

    /** 若同轮中收到了高速或高空的证据，即使另一路返回了更精确的旧机场位置，也要等下一轮。 */
    fun reviewReason(
        fix: Fix?, airplaneMode: Boolean, airborne: Boolean, previous: PendingPunch?,
        nowMs: Long, crossedDate: Boolean,
    ): Reason? {
        val flight = previous?.reason == Reason.FLIGHT
        if (airborne) return Reason.FLIGHT
        if (crossedDate) return previous?.reason ?: Reason.NO_FIX
        val reason = assess(fix, airplaneMode, flight)
        if (reason != null) return reason
        // 补打必须拿到上次尝试之后的新位置。
        if (previous != null && nowMs - requireNotNull(fix).ageMs <= previous.lastAttemptMs) return previous.reason
        return null
    }

    /** 只有原打卡时段仍开放时才可补打。跨时区、隔日或重试太迟都不能冒充另一次打卡。 */
    fun nextRetry(p: PendingPunch, now: LocalDateTime): LocalDateTime? {
        val delay = retryMinutes.getOrNull(p.attempts - 1) ?: return null
        return PunchRules.retryAt(p.date, p.slot, now, Duration.ofMinutes(delay))
    }

    /** 打开应用、重启或升级时按原时间恢复复查，不因刷新界面推迟闹钟或消耗次数。 */
    fun pendingCheck(p: PendingPunch, now: ZonedDateTime, scheduledMs: Long?): Long? {
        if (!p.inWindow(now.toLocalDateTime()) || !canRetry(p)) return null
        val started = Instant.ofEpochMilli(p.lastAttemptMs).atZone(now.zone).toLocalDateTime()
        val due = scheduledMs ?: nextRetry(p, started)?.atZone(now.zone)?.toInstant()?.toEpochMilli() ?: return null
        return due.takeIf { it > now.toInstant().toEpochMilli() &&
            p.inWindow(Instant.ofEpochMilli(it).atZone(now.zone).toLocalDateTime()) }
    }

    /** 定位开关恢复后给系统几秒钟启用定位源。同一轮的多次广播只允许提前已有闹钟。 */
    fun earlierRetry(p: PendingPunch, now: ZonedDateTime, scheduledMs: Long?, locationRestored: Boolean): Long? {
        val local = now.toLocalDateTime()
        if (!p.inWindow(local) || !canRetry(p)) return null
        val candidate = if (locationRestored) now.plusSeconds(5).takeIf { p.inWindow(it.toLocalDateTime()) }
            else recoveryTime(p, local, now.toInstant().toEpochMilli())?.atZone(now.zone)
        val ms = candidate?.toInstant()?.toEpochMilli() ?: return null
        return ms.takeIf { scheduledMs == null || scheduledMs <= now.toInstant().toEpochMilli() || ms < scheduledMs }
    }

    /** 网络恢复可以提前重试或触发最后一次补打，反复切网不会重新计数。 */
    fun recoveryTime(p: PendingPunch, now: LocalDateTime, nowMs: Long): LocalDateTime? {
        if (!p.inWindow(now) || !canRetry(p)) return null
        val delay = (p.lastAttemptMs + 60_000 - nowMs).coerceIn(15_000L, 60_000L)
        return now.plusSeconds(delay / 1000).takeIf { p.inWindow(it) }
    }
}

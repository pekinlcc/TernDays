package app.terndays.core

import app.terndays.core.TravelRules.Fix
import app.terndays.core.TravelRules.Reason
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TravelRulesTest {
    private val day = LocalDate.of(2026, 12, 31)
    private val ground = Fix(15_000, 8.0, 0.1, 18.0)
    private val waiting = PendingPunch(day, Slot.EVENING, Reason.FLIGHT, 1, 1_000_000L)
    private val morning = Punch(day, Slot.MORNING, 1, "Asia/Shanghai", 23.1, 113.2, 10.0, "CN:广州", "广州")

    @Test
    fun acquisitionAgeAndClockChanges() {
        assertEquals(120_000L, TravelRules.ageMs(180_000_000_000, 60_000_000_000, 1000, 1))
        assertEquals(-1L, TravelRules.ageMs(10, 11, 1000, 1))
        assertEquals(500L, TravelRules.ageMs(10, 1_790_000_000_000_000_000, 1000, 500))
        assertEquals(-1L, TravelRules.ageMs(10, 0, 1000, 2000))
    }

    @Test
    fun firstPointDoesNotSubstituteForUnconfirmedTravel() {
        val extra = morning.copy(slot = Slot.EXTRA, epochMs = day.atTime(16, 0).toInstant(java.time.ZoneOffset.ofHours(8)).toEpochMilli())
        val stats = DayCounting.computeRangeStats(day, day, day, listOf(morning, extra), emptyList(), reviews = listOf(waiting))
        assertEquals(0.5, stats.recordedDays)
    }

    @Test
    fun airAndGround() {
        assertEquals(Reason.FLIGHT, TravelRules.assess(ground.copy(speedMps = 230.0), false))
        assertEquals(Reason.FLIGHT, TravelRules.assess(ground.copy(altitudeM = 9700.0), false))
        assertEquals(Reason.FLIGHT, TravelRules.assess(null, true))
        assertNull(TravelRules.assess(ground, true))
        assertEquals(Reason.FLIGHT, TravelRules.assess(Fix(10_000, 20.0), true))
        assertNull(TravelRules.assess(ground.copy(altitudeM = 3700.0), false))
        assertNull(TravelRules.assess(ground.copy(speedMps = 90.0), false))
        assertEquals(Reason.POOR, TravelRules.assess(ground.copy(accuracyM = 3000.0), false))
        assertEquals(Reason.NO_FIX, TravelRules.assess(null, false))
    }

    @Test
    fun cacheBoundaries() {
        for ((age, reason) in listOf(
            -1L to Reason.NO_FIX, 300_000L to null, 300_001L to Reason.CACHE,
            1_800_000L to Reason.CACHE, 1_800_001L to Reason.NO_FIX,
        )) assertEquals(reason, TravelRules.assess(ground.copy(ageMs = age), false))
        assertEquals(Reason.FLIGHT, TravelRules.assess(ground.copy(ageMs = 600_000), true))
    }

    @Test
    fun recoveryRequiresNewGroundFix() {
        assertEquals(Reason.FLIGHT, TravelRules.reviewReason(ground, false, true, null, 1_040_000, false))
        assertEquals(Reason.FLIGHT, TravelRules.reviewReason(ground, false, false, waiting, 1_005_000, false))
        assertEquals(Reason.FLIGHT, TravelRules.reviewReason(ground, false, false, waiting, 1_040_000, true))
        assertNull(TravelRules.reviewReason(ground, false, false, waiting, 1_040_000, false))
    }

    @Test
    fun retriesStopAtWindowAndCount() {
        val now = day.atTime(17, 0)
        for ((index, delay) in listOf(10L, 30L, 60L, 120L).withIndex()) {
            assertEquals(now.plusMinutes(delay), TravelRules.nextRetry(waiting.copy(attempts = index + 1), now))
        }
        assertNull(TravelRules.nextRetry(waiting.copy(attempts = 5), now))
        assertNull(TravelRules.nextRetry(waiting, day.atTime(23, 50)))
        assertNull(TravelRules.nextRetry(waiting, day.plusDays(1).atTime(17, 0)))
        assertNull(TravelRules.nextRetry(waiting.copy(slot = Slot.MORNING), day.atTime(11, 50)))
        assertNull(TravelRules.nextRetry(waiting, day.atTime(10, 0)))
        assertEquals(now.plusSeconds(15), TravelRules.recoveryTime(waiting, now, 1_090_000))
        assertNull(TravelRules.recoveryTime(waiting, day.atTime(23, 59, 59), 1_090_000))
        assertNull(TravelRules.recoveryTime(waiting.copy(attempts = 6), now, 1_090_000))
    }

    @Test
    fun reliablePositionSettlesBeforeShortBackgroundSuspension() {
        assertEquals(3_000L, TravelRules.settleDelayMs(0))
        assertEquals(3_000L, TravelRules.settleDelayMs(2_500))
        assertEquals(1_000L, TravelRules.settleDelayMs(5_000))
        assertEquals(0L, TravelRules.settleDelayMs(6_000))
        assertEquals(0L, TravelRules.settleDelayMs(8_900))
        assertEquals(0L, TravelRules.settleDelayMs(90_000))
    }

    @Test
    fun interruptedLocationRestartsBoundedRetriesWithoutLosingFlightEvidence() {
        val at = day.atTime(17, 1, 30).atZone(java.time.ZoneId.of("Asia/Shanghai"))
        val ms = at.toInstant().toEpochMilli()
        val start = ms - TravelRules.TIMEOUT_MS
        val first = requireNotNull(TravelRules.interruptedAttempt(day.toString(), Slot.EVENING, start, null, at))
        assertEquals(PendingPunch(day, Slot.EVENING, Reason.NO_FIX, 1, ms), first)
        assertEquals(at.toLocalDateTime().plusMinutes(10), TravelRules.nextRetry(first, at.toLocalDateTime()))
        val old = waiting.copy(lastAttemptMs = start - 600_000)
        val next = requireNotNull(TravelRules.interruptedAttempt(day.toString(), old.slot, start, old, at))
        assertEquals(old.copy(attempts = 2, lastAttemptMs = ms), next)
        assertEquals(at.toLocalDateTime().plusMinutes(30), TravelRules.nextRetry(next, at.toLocalDateTime()))
        val last = requireNotNull(TravelRules.interruptedAttempt(day.toString(), old.slot, start, old.copy(attempts = 4), at))
        assertNull(TravelRules.nextRetry(last, at.toLocalDateTime()))
    }

    @Test
    fun expiredOrDuplicateTimeoutCannotStartAnotherPunch() {
        val at = day.atTime(11, 59).atZone(java.time.ZoneId.of("Asia/Shanghai"))
        val start = at.toInstant().toEpochMilli() - TravelRules.TIMEOUT_MS
        fun lost(now: java.time.ZonedDateTime, previous: PendingPunch? = null) =
            TravelRules.interruptedAttempt(day.toString(), Slot.MORNING, start, previous, now)
        val p = requireNotNull(lost(at))
        assertNull(TravelRules.nextRetry(p, at.toLocalDateTime()))
        assertNull(lost(at, p))
        assertNull(lost(at.plusMinutes(1)))
        assertNull(lost(at.plusDays(1)))
        assertNull(lost(at.minusMinutes(5)))
        assertNull(TravelRules.interruptedAttempt(day.toString(), Slot.MORNING, start - 86_400_000, null, at))
        assertNull(TravelRules.interruptedAttempt(day.toString(), Slot.EVENING, start, null, at.plusHours(6)))
        assertNull(TravelRules.interruptedAttempt(day.toString(), Slot.EXTRA, start, null, at))
    }

    @Test
    fun blockedStartBacksOffWithinOriginalSlotOnly() {
        val start = day.atTime(7, 0).atZone(java.time.ZoneId.of("Asia/Shanghai"))
        var at = start
        var last: PendingPunch? = null
        for ((index, minutes) in listOf(10L, 30L, 60L, 120L).withIndex()) {
            val p = requireNotNull(TravelRules.blockedAttempt(day.toString(), Slot.MORNING, last, at))
            assertEquals(index + 1, p.attempts)
            assertEquals(Reason.NO_FIX, p.reason)
            assertNull(p.cityKey)
            val next = TravelRules.nextRetry(p, at.toLocalDateTime())
            at = at.plusMinutes(minutes)
            assertEquals(at.toLocalDateTime(), next)
            last = p
        }
        val exhausted = requireNotNull(TravelRules.blockedAttempt(day.toString(), Slot.MORNING, last, at))
        assertNull(TravelRules.nextRetry(exhausted, at.toLocalDateTime()))
        assertNull(TravelRules.blockedAttempt(day.toString(), Slot.MORNING, last, start.withHour(12)))
        assertNull(TravelRules.blockedAttempt(day.toString(), Slot.EXTRA, null, start))
        assertNull(TravelRules.blockedAttempt(day.toString(), Slot.EVENING, null, start))
        assertNull(TravelRules.blockedAttempt(day.toString(), Slot.MORNING, null, start.plusDays(1)))
        assertNull(TravelRules.blockedAttempt(null, Slot.MORNING, null, start))
    }

    @Test
    fun locationOffKeepsOriginalCheckUntilRestored() {
        val alarm = day.atTime(7, 0).atZone(java.time.ZoneId.of("Asia/Shanghai"))
        val first = requireNotNull(TravelRules.blockedAttempt(day.toString(), Slot.MORNING, null, alarm))
        val check = alarm.plusMinutes(10)
        val due = check.toInstant().toEpochMilli()
        assertEquals(due, TravelRules.pendingCheck(first, alarm.plusMinutes(3), null))
        assertEquals(due, TravelRules.pendingCheck(first, alarm.plusMinutes(9), due))
        assertNull(TravelRules.pendingCheck(first, check, due))

        val second = requireNotNull(TravelRules.blockedAttempt(day.toString(), Slot.MORNING, first, check))
        val fallback = alarm.plusMinutes(40).toInstant().toEpochMilli()
        val restored = alarm.plusMinutes(38).plusSeconds(14)
        assertEquals(fallback, TravelRules.pendingCheck(second, restored, null))
        val earlier = restored.plusSeconds(5).toInstant().toEpochMilli()
        assertEquals(earlier, TravelRules.earlierRetry(second, restored, fallback, locationRestored = true))
        val reopened = restored.plusSeconds(1)
        assertEquals(earlier, TravelRules.pendingCheck(second, reopened, earlier))
        assertNull(TravelRules.earlierRetry(second, reopened, earlier, locationRestored = true))
        assertNull(TravelRules.earlierRetry(second, reopened, earlier, locationRestored = false))
        assertNull(TravelRules.earlierRetry(second, alarm.plusMinutes(40).minusSeconds(4), fallback, locationRestored = true))
    }

    @Test
    fun openingWhileLocationOffPreservesFinalRecoveryOpportunity() {
        val now = day.atTime(10, 40).atZone(java.time.ZoneId.of("Asia/Shanghai"))
        val exhausted = waiting.copy(slot = Slot.MORNING, attempts = 5, lastAttemptMs = now.toInstant().toEpochMilli())
        assertNull(TravelRules.pendingCheck(exhausted, now, null))
        assertTrue(TravelRules.keepWaiting(exhausted, null))
        assertTrue(TravelRules.canRetry(exhausted))
        assertTrue(TravelRules.keepWaiting(exhausted.copy(attempts = 2), exhausted.lastAttemptMs + 5000))
        assertFalse(TravelRules.keepWaiting(exhausted.copy(attempts = 2), null))
        assertFalse(TravelRules.canRetry(exhausted.copy(attempts = 6)))
    }

    @Test
    fun recoveryCannotMoveChecksPastNoonOrMidnight() {
        for (hour in listOf(11, 23)) {
            val now = day.atTime(hour, 59, 55).atZone(java.time.ZoneId.of("Asia/Shanghai"))
            val slot = if (hour == 11) Slot.MORNING else Slot.EVENING
            val p = requireNotNull(TravelRules.blockedAttempt(day.toString(), slot, null, now))
            val cutoff = now.plusSeconds(5).toInstant().toEpochMilli()
            assertNull(TravelRules.pendingCheck(p, now, null))
            assertNull(TravelRules.pendingCheck(p, now, cutoff))
            assertNull(TravelRules.earlierRetry(p, now, null, locationRestored = true))
            assertNull(TravelRules.earlierRetry(p, now.plusDays(1).minusHours(1), null, locationRestored = true))
        }
    }

    @Test
    fun locationAndNetworkShareFinalRecoveryWithoutLosingCandidate() {
        val now = day.atTime(20, 40).atZone(java.time.ZoneId.of("Asia/Shanghai"))
        val ms = now.toInstant().toEpochMilli()
        val prior = waiting.copy(reason = Reason.CACHE, cityName = "广州", cityKey = "CN:广州", attempts = 4)
        val last = requireNotNull(TravelRules.blockedAttempt(day.toString(), prior.slot, prior, now))
        assertEquals(prior.copy(attempts = 5, lastAttemptMs = ms), last)
        assertNull(TravelRules.pendingCheck(last, now, null))
        val network = TravelRules.earlierRetry(last, now, null, locationRestored = false)
        assertEquals(ms + 60_000, network)
        assertEquals(ms + 5_000, TravelRules.earlierRetry(last, now, network, locationRestored = true))
        val exhausted = requireNotNull(TravelRules.blockedAttempt(day.toString(), last.slot, last, now.plusSeconds(5)))
        assertNull(TravelRules.pendingCheck(exhausted, now.plusSeconds(6), network))
        assertNull(TravelRules.earlierRetry(exhausted, now.plusSeconds(6), null, locationRestored = true))
        assertNull(TravelRules.earlierRetry(exhausted, now.plusSeconds(6), null, locationRestored = false))
    }

    @Test
    fun blockedTravelRetryKeepsEvidenceAndRequiresNewFix() {
        val now = day.atTime(17, 10).atZone(java.time.ZoneId.of("Asia/Shanghai"))
        val ms = now.toInstant().toEpochMilli()
        val cached = waiting.copy(reason = Reason.CACHE, cityName = "广州", cityKey = "CN:广州")
        for (old in listOf(waiting, cached)) {
            val result = TravelRules.blockedAttempt(day.toString(), old.slot, old, now)
            assertEquals(old.copy(attempts = 2, lastAttemptMs = ms), result)
            assertEquals(old.reason, TravelRules.reviewReason(ground, false, false, result, ms + 100, false))
            assertNull(TravelRules.reviewReason(ground, false, false, result, ms + 16_000, false))
        }
        assertNull(TravelRules.blockedAttempt(day.toString(), Slot.EVENING, waiting.copy(date = day.minusDays(1)), now))
    }

    @Test
    fun missedAlarmCanBeIdentifiedWithoutAllowingALatePunch() {
        val p = waiting.copy(slot = Slot.MORNING)
        val date = day.toString()
        assertTrue(TravelRules.matchesRetry(p, date, p.slot, p.lastAttemptMs))
        assertFalse(TravelRules.acceptsRetry(p, date, p.slot, p.lastAttemptMs, day.atTime(12, 0)))
        assertFalse(TravelRules.matchesRetry(p, date, p.slot, p.lastAttemptMs - 1))
        assertFalse(TravelRules.matchesRetry(null, date, p.slot, p.lastAttemptMs))
    }

    @Test
    fun staleRetryCannotConsumeAnotherAttempt() {
        val now = day.atTime(17, 10)
        fun accept(p: PendingPunch?, slot: Slot = Slot.EVENING, stamp: Long? = waiting.lastAttemptMs) =
            TravelRules.acceptsRetry(p, day.toString(), slot, stamp, now)
        assertTrue(accept(waiting))
        assertTrue(accept(waiting, stamp = null))
        assertFalse(accept(null))
        assertFalse(accept(waiting, Slot.MORNING))
        assertFalse(accept(waiting.copy(lastAttemptMs = waiting.lastAttemptMs + 1)))
        assertFalse(accept(waiting.copy(attempts = 6)))
        assertFalse(TravelRules.acceptsRetry(waiting, null, waiting.slot, null, now))
        assertFalse(TravelRules.acceptsRetry(waiting, day.toString(), waiting.slot, null, now.plusDays(1)))
    }

    @Test
    fun longFlightHasOneRecoveryAfterLastTimer() {
        val late = day.atTime(22, 45)
        val longFlight = waiting.copy(attempts = 5)
        assertNull(TravelRules.nextRetry(longFlight, late))
        assertEquals(late.plusSeconds(15), TravelRules.recoveryTime(longFlight, late, 2_000_000))
        assertNull(TravelRules.recoveryTime(longFlight, day.plusDays(1).atTime(0, 1), 2_000_000))
        assertFalse(TravelRules.canRetry(longFlight.copy(attempts = 6)))
    }

    @Test
    fun pendingOvernightDoesNotGiveDepartureCityAFullDay() {
        val stats = DayCounting.computeYearStats(day.year, day.plusDays(1), listOf(morning), emptyList(), reviews = listOf(waiting))
        assertEquals(0.5, stats.recordedDays)
        assertEquals(0.5, stats.cities.single().days)
        assertEquals(setOf(Slot.EVENING), stats.days.getValue(day).awaiting)
        val csv = Exporter.exportCsv(stats, listOf(morning), true, true)
        assertTrue(csv.contains("下半天待确认"))
        assertFalse(csv.contains("今天进行中"))
        val none = DayCounting.computeRangeStats(day, day, day, emptyList(), emptyList(), reviews = listOf(waiting))
        assertEquals(0.0, none.recordedDays)
        assertTrue(none.unrecordedDates.isEmpty())
    }

    @Test
    fun manualAndRecoveredPunchWinOverPendingReview() {
        val landing = morning.copy(slot = Slot.EVENING, cityName = "北京", cityKey = "CN:北京", recoveredFrom = Reason.FLIGHT)
        val override = DayOverride(day, "CN:深圳", "深圳", OverrideScope.EVENING)
        fun count(punches: List<Punch>, edits: List<DayOverride>) =
            DayCounting.computeRangeStats(day, day, day, punches, edits, reviews = listOf(waiting)).days.getValue(day)
        val recovered = count(listOf(morning, landing), emptyList())
        assertEquals(listOf("广州", "北京"), recovered.shares.map { it.cityName })
        assertTrue(recovered.awaiting.isEmpty())
        for (punches in listOf(listOf(morning, landing), listOf(morning))) {
            val manual = count(punches, listOf(override))
            assertEquals(listOf("广州", "深圳"), manual.shares.map { it.cityName })
            assertTrue(manual.awaiting.isEmpty())
        }
        assertEquals(1.0, count(listOf(morning), listOf(override.copy(scope = OverrideScope.FULL))).shares.single().weight)
    }

    @Test
    fun backupRetainsPendingAndRecoveredButDoesNotTransferTimers() {
        val cached = waiting.copy(reason = Reason.CACHE, cityName = "广州", cityKey = "CN:广州")
        val recovered = morning.copy(recoveredFrom = Reason.FLIGHT)
        val payload = MigrationCodec.parse(MigrationCodec.toJson(1, 1, listOf(recovered), emptyList(), listOf(cached)))
        assertEquals(recovered, payload.punches.single())
        assertEquals(cached.copy(attempts = 0, lastAttemptMs = 0), payload.reviews.single())
        assertEquals(emptyList(), MigrationCodec.parse(MigrationCodec.toJson(1, 1, listOf(morning), emptyList())).reviews)
    }
}

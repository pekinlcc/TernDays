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

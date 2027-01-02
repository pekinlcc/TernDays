package app.terndays.core

import java.time.LocalDate
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WidgetSummaryTest {

    private fun punch(date: String, slot: Slot, city: String) = Punch(
        localDate = LocalDate.parse(date), slot = slot, epochMs = 0, zoneId = "Asia/Shanghai",
        lat = 0.0, lng = 0.0, accuracyM = null, cityKey = "CN:$city", cityName = city,
    )

    @Test
    fun `Top 城市按天数降序且带半天格式`() {
        val punches = listOf(
            punch("2026-08-29", Slot.MORNING, "上海"), punch("2026-08-29", Slot.EVENING, "上海"),
            punch("2026-08-30", Slot.MORNING, "上海"), punch("2026-08-30", Slot.EVENING, "上海"),
            punch("2026-08-31", Slot.MORNING, "北京"), punch("2026-08-31", Slot.EVENING, "北京"),
            punch("2026-09-01", Slot.MORNING, "北京"), punch("2026-09-01", Slot.EVENING, "杭州"),
        )
        val today = LocalDate.parse("2026-09-01")
        val stats = DayCounting.computeYearStats(2026, today, punches, emptyList())
        val m = WidgetSummary.build(stats)

        assertEquals("2026 年", m.yearLabel)
        assertEquals(listOf("CN:上海", "CN:北京", "CN:杭州"), m.topCities.map { it.key })
        assertEquals(
            listOf("上海" to "2", "北京" to "1.5", "杭州" to "0.5"),
            m.topCities.map { it.name to it.days },
        )
    }

    @Test
    fun `空数据与 topN 截断`() {
        val today = LocalDate.parse("2026-09-01")
        val empty = WidgetSummary.build(DayCounting.computeYearStats(2026, today, emptyList(), emptyList()))
        assertTrue(empty.topCities.isEmpty())

        val punches = (1..5).flatMap { i ->
            listOf(
                punch("2026-03-0$i", Slot.MORNING, "城$i"),
                punch("2026-03-0$i", Slot.EVENING, "城$i"),
            )
        }
        val stats = DayCounting.computeYearStats(2026, today, punches, emptyList())
        assertEquals(3, WidgetSummary.build(stats).topCities.size)
        assertEquals(5, WidgetSummary.build(stats, topN = 10).topCities.size)
    }

    @Test
    fun `小组件行数只放大随字号变的部分`() {
        assertEquals(3, WidgetSummary.maxRows(134, 1.0f))
        assertEquals(2, WidgetSummary.maxRows(106, 1.0f))
        assertEquals(1, WidgetSummary.maxRows(80, 1.0f))
        // 旧算法把整个阈值 ×1.3 → 174,160dp 只给 2 行;实际放得下 3 行
        assertEquals(3, WidgetSummary.maxRows(160, 1.3f))
        assertEquals(2, WidgetSummary.maxRows(170, 2.0f))
        assertEquals(1, WidgetSummary.maxRows(120, 2.0f))
        // 启动器没给尺寸:按标准 2×2
        assertEquals(3, WidgetSummary.maxRows(0, 2.0f))
    }

    private val now = ZonedDateTime.parse("2026-12-19T18:00:00+08:00")
    private val date = now.toLocalDate()
    private val am = punch(date.toString(), Slot.MORNING, "北京")
        .copy(epochMs = now.withHour(7).toInstant().toEpochMilli())
    private val pm = punch(date.toString(), Slot.EVENING, "盐城")
        .copy(epochMs = now.withMinute(15).toInstant().toEpochMilli(), delayed = true)
    private val review = PendingPunch(date, Slot.EVENING, TravelRules.Reason.FLIGHT, 1, now.toInstant().toEpochMilli())

    @Test
    fun `拉宽显示今日记录并为短屏和大字号保留空间`() {
        assertFalse(WidgetSummary.wide(166, 166, 1f))
        assertTrue(WidgetSummary.wide(250, 110, 1f))
        assertTrue(WidgetSummary.wide(340, 166, 1f))
        assertFalse(WidgetSummary.wide(340, 95, 1f))
        assertFalse(WidgetSummary.wide(260, 160, 1.5f))
        assertTrue(WidgetSummary.wide(350, 160, 1.5f))
    }

    @Test
    fun `宽版一两城与早晚对齐，三城和单栏仍用排行`() {
        assertFalse(WidgetSummary.pairWithPunches(true, 0, 3))
        assertTrue(WidgetSummary.pairWithPunches(true, 1, 3))
        assertTrue(WidgetSummary.pairWithPunches(true, 2, 3))
        assertFalse(WidgetSummary.pairWithPunches(true, 3, 3))
        for (count in 0..3) assertFalse(WidgetSummary.pairWithPunches(false, count, 3))
    }

    @Test
    fun `字号或尺寸限制显示行数时按实际行数对齐`() {
        val rows = WidgetSummary.maxRows(160, 1.5f)
        assertEquals(2, rows)
        assertTrue(WidgetSummary.pairWithPunches(WidgetSummary.wide(350, 160, 1.5f), 3, rows))
        assertFalse(WidgetSummary.pairWithPunches(WidgetSummary.wide(260, 160, 1.5f), 3, rows))
    }

    @Test
    fun `早晚间距有上限，短组件和大字号优先留出提示空间`() {
        assertEquals(16, WidgetSummary.punchGap(128, 1f, false))
        assertEquals(16, WidgetSummary.punchGap(210, 1f, false))
        assertEquals(11, WidgetSummary.punchGap(94, 1f, false))
        assertEquals(5, WidgetSummary.punchGap(94, 1f, true))
        assertEquals(6, WidgetSummary.punchGap(128, 1.4f, true))
        assertEquals(0, WidgetSummary.punchGap(90, 1.5f, true))
    }

    @Test
    fun `正常打卡时不重复显示下一次计划时间`() {
        fun today(hour: Int, vararg punches: Punch) =
            WidgetSummary.today(now.withHour(hour), punches.toList(), emptyList(), emptyList(), false)

        assertNull(today(6).hint)
        val early = today(10, am)
        assertFalse(early.morningWaiting)
        assertTrue(early.eveningWaiting)
        assertEquals("待打卡", early.evening)
        assertNull(early.hint)
        val finished = today(19, am, pm)
        assertTrue(finished.complete)
        assertNull(finished.hint)
    }

    @Test
    fun `半天纠正只替换对应城市，撤销恢复定位和实际补打时间`() {
        val punches = listOf(am, pm)
        val fix = DayOverride(date, "CN:杭州", "杭州", OverrideScope.EVENING)
        val corrected = WidgetSummary.today(now, punches, listOf(fix), emptyList(), false)
        assertTrue(corrected.complete)
        assertEquals("北京", corrected.morning)
        assertEquals("杭州", corrected.evening)
        assertEquals("17:00", corrected.eveningTime)
        val restored = WidgetSummary.today(now, punches, emptyList(), emptyList(), false)
        assertEquals("盐城", restored.evening)
        assertEquals("18:15", restored.eveningTime)
        assertEquals("已打卡", restored.status)
        val full = WidgetSummary.today(now, punches, listOf(fix.copy(scope = OverrideScope.FULL)), emptyList(), false)
        assertEquals("杭州", full.morning)
        assertEquals("杭州", full.evening)
    }

    @Test
    fun `飞行中不把首点当作晚间确认，重试不能越过零点`() {
        val punches = listOf(am, pm.copy(slot = Slot.EXTRA))
        fun today(at: ZonedDateTime) = WidgetSummary.today(
            now, punches, emptyList(), listOf(review), false, at.toInstant().toEpochMilli(),
        )
        val state = today(now.plusMinutes(15))
        assertTrue(state.pending)
        assertFalse(state.complete)
        assertEquals("待确认", state.evening)
        assertEquals("18:15 重试", state.hint)
        assertEquals("请确认城市", today(now.plusHours(6)).hint)
        assertEquals("请确认城市", today(now.minusMinutes(5)).hint)
        val nextDay = WidgetSummary.today(now.plusHours(6), punches, emptyList(), listOf(review), false)
        assertFalse(nextDay.pending)
        assertEquals("待打卡", nextDay.status)
        assertNull(nextDay.hint)
    }

    @Test
    fun `午间截止后不再提示重试早间定位`() {
        val at = now.withHour(11).withMinute(58)
        val morning = review.copy(slot = Slot.MORNING)
        val state = WidgetSummary.today(at, emptyList(), emptyList(), listOf(morning), false,
            at.plusMinutes(2).toInstant().toEpochMilli())
        assertEquals("请确认城市", state.hint)
        assertEquals("待确认", state.morning)
        assertEquals("待打卡", state.evening)
    }

    @Test
    fun `暂停与权限异常保留已有城市且不误报下次打卡`() {
        val paused = WidgetSummary.today(now, listOf(am), emptyList(), emptyList(), true)
        assertEquals("北京", paused.morning)
        assertEquals("已暂停", paused.evening)
        assertEquals("已暂停", paused.hint)
        val missing = WidgetSummary.today(now, listOf(am), emptyList(), emptyList(), false, settingsHint = "请开启定位服务")
        assertEquals("需处理", missing.status)
        assertEquals("请开启定位服务", missing.hint)
        val fresh = WidgetSummary.today(now, emptyList(), emptyList(), emptyList(), false, setup = false)
        assertEquals("待设置", fresh.status)
        assertEquals("未开启", fresh.morning)
        assertEquals("请打开应用", fresh.hint)
    }

    @Test
    fun `定位开关关闭只在有效复查期间温和提示，恢复后等待补打`() {
        val start = now.withHour(7)
        val morning = review.copy(slot = Slot.MORNING, reason = TravelRules.Reason.NO_FIX)
        fun state(
            off: Boolean = true, after: Long? = 10, slot: Slot = Slot.MORNING,
            paused: Boolean = false, missing: String? = null,
        ) = WidgetSummary.today(start, emptyList(), emptyList(), listOf(morning), paused,
            after?.let { start.plusMinutes(it).toInstant().toEpochMilli() },
            settingsHint = missing, locationOff = off, locationSlot = slot)

        val waiting = state()
        assertEquals("等待定位", waiting.status)
        assertEquals("待定位", waiting.morning)
        assertTrue(waiting.morningWaiting)
        assertFalse(waiting.pending)
        assertFalse(waiting.complete)
        assertEquals("07:10 复查", waiting.hint)
        val restored = state(off = false)
        assertEquals("等待补打", restored.status)
        assertEquals("待补打", restored.morning)
        assertEquals("07:10 重试", restored.hint)
        assertEquals("已暂停", state(paused = true).hint)
        assertEquals("请始终允许定位", state(missing = "请始终允许定位").hint)

        for (invalid in listOf(state(after = null), state(after = 0), state(after = 300), state(slot = Slot.EVENING))) {
            assertEquals("需处理", invalid.status)
            assertEquals("请开启定位服务", invalid.hint)
            assertTrue(invalid.pending)
        }
    }

    @Test
    fun `定位复查不得覆盖已补打或手动确认的时段`() {
        val edit = DayOverride(date, "CN:杭州", "杭州", OverrideScope.EVENING)
        for (manual in listOf(true, false)) {
            val state = WidgetSummary.today(now, if (manual) listOf(am) else listOf(am, pm),
                if (manual) listOf(edit) else emptyList(), listOf(review), false,
                now.plusMinutes(2).toInstant().toEpochMilli(), locationOff = true, locationSlot = Slot.EVENING)
            assertEquals("已打卡", state.status)
            assertEquals(if (manual) "杭州" else "盐城", state.evening)
            assertFalse(state.pending)
            assertNull(state.hint)
        }
    }

    @Test
    fun `后台受限区分权限缺失和真正的待确认`() {
        fun state(paused: Boolean = false, missing: String? = null, delay: Long? = 10) =
            WidgetSummary.today(now, listOf(am), emptyList(), listOf(review), paused,
                delay?.let { now.plusMinutes(it).toInstant().toEpochMilli() },
                settingsHint = missing, blockedSlot = Slot.EVENING)
        assertEquals("后台受限", state().status)
        assertEquals("北京", state().morning)
        assertEquals("点击补打", state().evening)
        assertFalse(state().eveningWaiting)
        assertEquals("18:10 重试", state().hint)
        assertNull(state(delay = null).hint)
        assertNull(state(delay = -1).hint)
        assertEquals("请始终允许定位", state(missing = "请始终允许定位").hint)
        assertEquals("已暂停", state(paused = true).status)
        assertEquals("已暂停", state(paused = true).hint)
    }

    @Test
    fun `早间过期及手动确认或补打后不再引导补打`() {
        val morning = review.copy(slot = Slot.MORNING)
        val expired = WidgetSummary.today(now, emptyList(), emptyList(), listOf(morning), false, blockedSlot = Slot.MORNING)
        assertEquals("待确认", expired.status)
        assertEquals("请确认城市", expired.hint)
        val edit = DayOverride(date, "CN:杭州", "杭州", OverrideScope.EVENING)
        for (manual in listOf(true, false)) {
            val state = WidgetSummary.today(now, if (manual) listOf(am) else listOf(am, pm),
                if (manual) listOf(edit) else emptyList(), listOf(review), false,
                now.plusMinutes(2).toInstant().toEpochMilli(), blockedSlot = Slot.EVENING)
            assertEquals("已打卡", state.status)
            assertFalse(state.pending)
            assertNull(state.hint)
            assertEquals(if (manual) "杭州" else "盐城", state.evening)
        }
    }

    @Test
    fun `首次定位可以展示城市但不算两次正常打卡`() {
        val state = WidgetSummary.today(now, listOf(am, pm.copy(slot = Slot.EXTRA)), emptyList(), emptyList(), false)
        assertEquals("盐城", state.evening)
        assertEquals("含首点", state.status)
        assertFalse(state.complete)
    }
}

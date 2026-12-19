package app.terndays.core

import java.time.LocalDate
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
        assertEquals("明早 07:00", restored.next)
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
        assertEquals("18:15 重试", state.next)
        assertEquals("请确认城市", today(now.plusHours(6)).next)
        assertEquals("请确认城市", today(now.minusMinutes(5)).next)
        val nextDay = WidgetSummary.today(now.plusHours(6), punches, emptyList(), listOf(review), false)
        assertFalse(nextDay.pending)
        assertEquals("待打卡", nextDay.status)
        assertEquals("下次 07:00", nextDay.next)
    }

    @Test
    fun `午间截止后不再提示重试早间定位`() {
        val at = now.withHour(11).withMinute(58)
        val morning = review.copy(slot = Slot.MORNING)
        val state = WidgetSummary.today(at, emptyList(), emptyList(), listOf(morning), false,
            at.plusMinutes(2).toInstant().toEpochMilli())
        assertEquals("请确认城市", state.next)
        assertEquals("待确认", state.morning)
        assertEquals("待打卡", state.evening)
    }

    @Test
    fun `暂停与权限异常保留已有城市且不误报下次打卡`() {
        val paused = WidgetSummary.today(now, listOf(am), emptyList(), emptyList(), true)
        assertEquals("北京", paused.morning)
        assertEquals("已暂停", paused.evening)
        assertEquals("已暂停", paused.next)
        val blocked = WidgetSummary.today(now, listOf(am), emptyList(), emptyList(), false, needsAttention = true)
        assertEquals("需处理", blocked.status)
        assertEquals("请检查设置", blocked.next)
        val fresh = WidgetSummary.today(now, emptyList(), emptyList(), emptyList(), false, setup = false)
        assertEquals("待设置", fresh.status)
        assertEquals("未开启", fresh.morning)
    }

    @Test
    fun `首次定位可以展示城市但不算两次正常打卡`() {
        val early = WidgetSummary.today(now.withHour(10), listOf(am), emptyList(), emptyList(), false)
        assertEquals("下次 17:00", early.next)
        assertEquals("待打卡", early.evening)
        val state = WidgetSummary.today(now, listOf(am, pm.copy(slot = Slot.EXTRA)), emptyList(), emptyList(), false)
        assertEquals("盐城", state.evening)
        assertEquals("含首点", state.status)
        assertFalse(state.complete)
    }
}

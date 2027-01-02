package app.terndays.android.widget

import android.app.AlarmManager
import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.util.Log
import android.util.TypedValue
import android.view.View
import android.widget.RemoteViews
import app.terndays.android.Prefs
import app.terndays.android.R
import app.terndays.android.db.PunchDb
import app.terndays.android.ui.MainActivity
import app.terndays.android.util.Perms
import app.terndays.core.DayCounting
import app.terndays.core.PunchRules
import app.terndays.core.Slot
import app.terndays.core.WidgetStyle
import app.terndays.core.WidgetSummary
import java.time.ZonedDateTime
import kotlin.math.roundToInt

/** 两个选择器入口，拖动宽度可在单栏和双栏间切换。 */
class WideWidgetProvider : TernDaysWidgetProvider()

open class TernDaysWidgetProvider : AppWidgetProvider() {

    internal data class Snapshot(val year: Int, val rank: WidgetSummary.Model, val today: WidgetSummary.Today)

    private fun runAsync(block: () -> Unit) {
        val pending = goAsync()
        Thread {
            try {
                block()
            } catch (e: Exception) {
                Log.w("TernDaysWidget", "刷新失败", e)
            } finally {
                pending.finish()
            }
        }.start()
    }

    override fun onUpdate(context: Context, manager: AppWidgetManager, ids: IntArray) =
        runAsync { refresh(context, manager, ids) }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action == ACTION_MIDNIGHT) {
            runAsync { refresh(context) }
        } else {
            super.onReceive(context, intent)
        }
    }

    override fun onEnabled(context: Context) {
        scheduleBoundaryRefresh(context)
    }

    override fun onDisabled(context: Context) {
        scheduleBoundaryRefresh(context)
    }

    /** 用户拖拽改尺寸后按新高度决定显示几行。 */
    override fun onAppWidgetOptionsChanged(
        context: Context, manager: AppWidgetManager, appWidgetId: Int, newOptions: Bundle,
    ) = runAsync {
        refresh(context, manager, intArrayOf(appWidgetId))
    }

    companion object {
        private val CITY_ROW_IDS = intArrayOf(R.id.widget_row_1, R.id.widget_row_2, R.id.widget_row_3)
        private val CITY_NAME_IDS = intArrayOf(R.id.widget_city_1, R.id.widget_city_2, R.id.widget_city_3)
        private val CITY_DAYS_IDS = intArrayOf(R.id.widget_days_1, R.id.widget_days_2, R.id.widget_days_3)

        private val CITY_GAP_IDS = intArrayOf(R.id.widget_gap_1, R.id.widget_gap_2, R.id.widget_gap_3)
        private val UNIT_IDS = intArrayOf(R.id.widget_unit_1, R.id.widget_unit_2, R.id.widget_unit_3)

        private fun allIds(context: Context, manager: AppWidgetManager) =
            manager.getAppWidgetIds(ComponentName(context, TernDaysWidgetProvider::class.java)) +
                manager.getAppWidgetIds(ComponentName(context, WideWidgetProvider::class.java))

        const val ACTION_MIDNIGHT = "app.terndays.action.WIDGET_MIDNIGHT"
        private const val MIDNIGHT_REQUEST_CODE = 2001

        private fun midnightIntent(context: Context) = PendingIntent.getBroadcast(
            context, MIDNIGHT_REQUEST_CODE,
            Intent(context, TernDaysWidgetProvider::class.java).setAction(ACTION_MIDNIGHT),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )

        /**
         * 早间待补打时先在中午刷新，避免时段结束后还显示「点击补打」。之后照常排零点。
         * v0.9 起天数会随时间变化(进行中的今天先算 0.5,过了零点补满),
         * 而刷新一直是纯打卡驱动的——不排这一次,凌晨到次日首次打卡之间小组件会一直少半天,
         * 元旦凌晨甚至还写着去年。用 10 分钟的窗口闹钟:setAndAllowWhileIdle 在 Android 8–11
         * 上可能被推迟好几个小时,窗口闹钟既准又不需要精确闹钟权限。
         */
        private fun scheduleBoundaryRefresh(context: Context) {
            val app = context.applicationContext
            val manager = AppWidgetManager.getInstance(app)
            if (allIds(app, manager).isEmpty()) return cancelMidnightRefresh(app)
            val now = ZonedDateTime.now()
            val last = Prefs.lastAttempt(app)
            val morning = PunchRules.slotInWindow(now.toLocalTime()) == Slot.MORNING &&
                last?.slot == Slot.MORNING.name && last.tracksReview
            val boundary = if (morning) now.with(PunchRules.MORNING_WINDOW_END)
                else now.toLocalDate().plusDays(1).atStartOfDay(now.zone)
            val at = boundary.toInstant().toEpochMilli() + 5_000
            runCatching {
                app.getSystemService(AlarmManager::class.java)
                    .setWindow(AlarmManager.RTC, at, 10 * 60_000L, midnightIntent(app))
            }
        }

        private fun cancelMidnightRefresh(context: Context) {
            runCatching {
                context.getSystemService(AlarmManager::class.java).cancel(midnightIntent(context.applicationContext))
            }
        }

        private val executor = java.util.concurrent.Executors.newSingleThreadExecutor()
        private val queued = java.util.concurrent.atomic.AtomicBoolean()

        /** 合并并发刷新。运行中又有新数据时排在本轮之后，避免旧榜单覆盖新榜单。 */
        fun updateAll(context: Context) {
            val app = context.applicationContext
            if (queued.getAndSet(true)) return
            executor.execute {
                queued.set(false)
                runCatching { refresh(app) }.onFailure { Log.w("TernDaysWidget", "刷新失败", it) }
            }
        }

        fun pushAllSync(context: Context) = refresh(context.applicationContext)

        @Synchronized
        private fun refresh(
            context: Context, manager: AppWidgetManager = AppWidgetManager.getInstance(context),
            ids: IntArray = allIds(context, manager),
        ) {
            if (ids.isEmpty()) return
            try {
                val model = loadModel(context)
                val style = Prefs.widgetStyle(context)
                ids.forEach { id ->
                    runCatching {
                        val opts = manager.getAppWidgetOptions(id)
                        val wide = manager.getAppWidgetInfo(id)?.provider?.className == WideWidgetProvider::class.java.name
                        fun size(key: String, fallback: Int) = opts.getInt(key).takeIf { it > 0 } ?: fallback
                        val width = size(AppWidgetManager.OPTION_APPWIDGET_MIN_WIDTH, if (wide) 340 else 166)
                        val height = size(AppWidgetManager.OPTION_APPWIDGET_MAX_HEIGHT, 158)
                        val landscapeWidth = size(AppWidgetManager.OPTION_APPWIDGET_MAX_WIDTH, width)
                        val landscapeHeight = size(AppWidgetManager.OPTION_APPWIDGET_MIN_HEIGHT, height)
                        val portrait = buildViews(context, model, style, width, height)
                        val views = if (landscapeWidth == width && landscapeHeight == height) portrait
                        else RemoteViews(buildViews(context, model, style, landscapeWidth, landscapeHeight), portrait)
                        manager.updateAppWidget(id, views)
                    }.onFailure { Log.w("TernDaysWidget", "组件刷新失败", it) }
                }
            } finally {
                scheduleBoundaryRefresh(context)
            }
        }

        internal fun loadModel(context: Context): Snapshot {
            val now = ZonedDateTime.now()
            val date = now.toLocalDate()
            val db = PunchDb.get(context)
            val punches = db.punchesForYear(now.year)
            val overrides = db.overridesForYear(now.year)
            val reviews = db.reviews()
            val stats = DayCounting.computeYearStats(now.year, date, punches, overrides,
                now.hour, db.earliestRecordDate(), reviews)
            val attempt = Prefs.lastAttempt(context)
            val active = attempt?.activeReview(reviews, now)
            val missing = Perms.missing(context)
            val settingsHint = when (missing) {
                Perms.Missing.LOCATION -> "请允许定位"
                Perms.Missing.BACKGROUND -> "请始终允许定位"
                Perms.Missing.LOCATION_SERVICES, null -> null
            }
            val today = WidgetSummary.today(now, punches, overrides, reviews, Prefs.punchPaused(context),
                retryAtMs = attempt?.retryAtMs?.takeIf { active != null },
                setup = Prefs.onboardingDone(context), settingsHint = settingsHint,
                blockedSlot = active?.slot?.takeIf { attempt.result == "blocked" },
                locationOff = missing == Perms.Missing.LOCATION_SERVICES,
                locationSlot = active?.slot?.takeIf { attempt.result == "location_off" })
            return Snapshot(now.year, WidgetSummary.build(stats), today)
        }

        private fun layoutFor(style: WidgetStyle, paired: Boolean): Int = when (style) {
            WidgetStyle.PLAIN -> if (paired) R.layout.widget_paired_plain else R.layout.widget_style_plain
            WidgetStyle.MATERIAL -> if (paired) R.layout.widget_paired_material else R.layout.widget_style_material
            WidgetStyle.GRADIENT -> if (paired) R.layout.widget_paired_gradient else R.layout.widget_style_gradient
        }

        private fun open(context: Context, year: Int, city: String? = null): PendingIntent {
            val data = Uri.Builder().scheme("terndays").authority("widget").appendPath(year.toString())
            if (city != null) data.appendPath(city)
            val intent = Intent(context, MainActivity::class.java).setData(data.build())
                .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            return PendingIntent.getActivity(context, 0, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        }

        internal fun buildViews(
            context: Context, model: Snapshot, style: WidgetStyle, width: Int, height: Int, preview: Boolean = false,
        ): RemoteViews {
            val dm = context.resources.displayMetrics
            val scale = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, 19f, dm) / (19f * dm.density)
            val wide = WidgetSummary.wide(width, height, scale)
            val column = if (wide) (width - 21) / 2 else width
            val pad = if (column < 142) 10 else 14
            val inner = column - 2 * pad
            val narrow = inner < 102 * scale
            val rows = WidgetSummary.maxRows(height, scale)
            val paired = WidgetSummary.pairWithPunches(wide, model.rank.topCities.size, rows)
            val status = model.today
            val views = RemoteViews(context.packageName, layoutFor(style, paired))
            fun show(id: Int, visible: Boolean) = views.setViewVisibility(id, if (visible) View.VISIBLE else View.GONE)
            fun size(id: Int, sp: Int) = views.setTextViewTextSize(id, TypedValue.COMPLEX_UNIT_SP, sp.toFloat())
            fun px(dp: Int) = (dp * dm.density).roundToInt()
            // 高桌面网格留出更多上下边距，避免最后一行贴住圆角。
            val vertical = ((height - (96 * scale).roundToInt()) / 4).coerceIn(8, 28)
            views.setViewPadding(R.id.widget_root, px(pad), px(vertical), px(pad), px(vertical))
            if (!paired) {
                show(R.id.widget_today, wide)
                show(R.id.widget_rule, wide)
            }
            val check = !wide && status.complete && !narrow
            show(R.id.widget_check, check)
            show(R.id.widget_today_check, wide && status.complete && inner >= 65 * scale + 23)
            val statusInHeader = !wide || !status.complete
            show(R.id.widget_status, statusInHeader && !status.pending)
            show(R.id.widget_pending, status.pending)
            views.setTextViewText(R.id.widget_pending, status.status)
            views.setTextViewText(R.id.widget_status, status.status)
            size(R.id.widget_pending, if (narrow) 10 else 11)
            size(R.id.widget_status, if (narrow) 10 else 11)
            val room = inner - (if (check) 17 else 0)
            val shortYear = statusInHeader && room < (65 + status.status.length * 11) * scale
            size(R.id.widget_year, if (narrow || room < 105 * scale) 12 else 13)
            views.setTextViewText(R.id.widget_year, if (shortYear) model.year.toString() else "${model.year} · 累计")
            if (wide) {
                val longest = maxOf(status.morning.length, status.evening.length)
                val icons = inner >= (if (longest >= 4) 104 else 80) * scale + 24
                show(R.id.widget_am_icon, icons)
                show(R.id.widget_pm_icon, icons)
                val tight = inner - (if (icons) 24 else 0) < 93 * scale
                size(R.id.widget_today_title, if (narrow) 14 else 15)
                size(R.id.widget_hint, if (narrow) 11 else 13)
                size(R.id.widget_am_time, if (tight) 12 else 14)
                size(R.id.widget_pm_time, if (tight) 12 else 14)
                size(R.id.widget_am, if (tight) 14 else 15)
                size(R.id.widget_pm, if (tight) 14 else 15)
                views.setTextViewText(R.id.widget_am_time, status.morningTime)
                views.setTextViewText(R.id.widget_pm_time, status.eveningTime)
                views.setTextViewText(R.id.widget_am, status.morning)
                views.setTextViewText(R.id.widget_pm, status.evening)
                val muted = when (style) {
                    WidgetStyle.PLAIN -> R.color.widgetSecondary
                    WidgetStyle.MATERIAL -> R.color.widgetMaterialSecondary
                    WidgetStyle.GRADIENT -> R.color.widgetOnBrandFaint
                }
                val ink = if (style == WidgetStyle.GRADIENT) R.color.widgetOnBrand else R.color.widgetPrimary
                views.setTextColor(R.id.widget_am, context.getColor(if (status.morningWaiting) muted else ink))
                views.setTextColor(R.id.widget_pm, context.getColor(if (status.eveningWaiting) muted else ink))
                val gap = WidgetSummary.punchGap(height - 2 * vertical, scale, status.hint != null)
                views.setViewPadding(R.id.widget_punch_gap, 0, px(gap), 0, 0)
                show(R.id.widget_hint, status.hint != null)
                views.setTextViewText(R.id.widget_hint, status.hint.orEmpty())
                val morning = "${status.morningTime} ${status.morning}"
                val evening = "${status.eveningTime} ${status.evening}"
                if (paired) {
                    views.setContentDescription(R.id.widget_punch_1, morning)
                    views.setContentDescription(R.id.widget_punch_2, evening)
                } else {
                    views.setContentDescription(R.id.widget_today,
                        listOfNotNull("今日打卡", morning, evening, status.hint).joinToString("，"))
                }
            }
            views.setContentDescription(R.id.widget_header, "${model.rank.yearLabel}累计，今日${status.status}")
            if (!preview) views.setOnClickPendingIntent(R.id.widget_root, open(context, model.year))
            val unit = context.getString(R.string.widget_unit_day)
            val rowCount = if (paired) 2 else CITY_ROW_IDS.size
            for (i in 0 until rowCount) {
                val line = model.rank.topCities.getOrNull(i)?.takeIf { i < rows }
                val row = CITY_ROW_IDS[i]
                if (paired) {
                    // 单城时保留晚间右侧的宽度和行高，不展示或响应原来第二城的点击。
                    views.setViewVisibility(row, if (line == null) View.INVISIBLE else View.VISIBLE)
                    if (line == null && !preview) views.setOnClickPendingIntent(row, null)
                } else {
                    show(row, line != null)
                    show(CITY_GAP_IDS[i], line != null)
                }
                if (line == null) continue
                val compact = narrow || (line.days.length >= 5 && column < 170)
                size(CITY_NAME_IDS[i], if (compact || line.name.length > 3) 14 else 16)
                size(CITY_DAYS_IDS[i], if (compact) 16 else if (wide) 18 else 20)
                size(UNIT_IDS[i], if (compact) 10 else 12)
                views.setTextViewText(CITY_NAME_IDS[i], line.name)
                views.setTextViewText(CITY_DAYS_IDS[i], line.days)
                views.setContentDescription(row, "${line.name} ${line.days} $unit")
                if (!preview) views.setOnClickPendingIntent(row, open(context, model.year, line.key))
            }
            if (paired) return views
            show(R.id.widget_empty, model.rank.topCities.isEmpty())
            val empty = when {
                status.pending -> "确认城市后计入天数"
                model.rank.newYearEmpty -> context.getString(R.string.widget_empty_new_year, model.year)
                else -> context.getString(R.string.widget_empty)
            }
            views.setTextViewText(R.id.widget_empty, empty)
            return views
        }
    }
}

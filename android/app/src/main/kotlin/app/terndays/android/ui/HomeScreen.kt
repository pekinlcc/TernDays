package app.terndays.android.ui

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.lifecycle.compose.LifecycleResumeEffect
import app.terndays.android.DataBus
import app.terndays.android.Prefs
import app.terndays.android.R
import app.terndays.android.db.PunchDb
import app.terndays.android.punch.PunchScheduler
import app.terndays.android.punch.PunchService
import app.terndays.android.punch.ThresholdAlerts
import app.terndays.android.util.Perms
import app.terndays.android.widget.TernDaysWidgetProvider
import app.terndays.core.DayCounting
import app.terndays.core.DayOverride
import app.terndays.core.Fmt
import app.terndays.core.OverrideScope
import app.terndays.core.PendingPunch
import app.terndays.core.Punch
import app.terndays.core.PunchRules
import app.terndays.core.Regions
import app.terndays.core.Slot
import app.terndays.core.Stays
import app.terndays.core.Thresholds
import app.terndays.core.TravelRules
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun HomeScreen(
    onOpenCity: (String, Int) -> Unit,
    onExport: (Int) -> Unit,
    onSettings: () -> Unit,
    onBackfill: (Int) -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var tick by remember { mutableIntStateOf(0) }
    LifecycleResumeEffect(Unit) {
        tick++
        onPauseOrDispose { }
    }
    // 页面一直开着时也要跨过打卡窗口和午夜。只在时间边界唤醒。
    LaunchedEffect(tick, DataBus.version.intValue) {
        val now = ZonedDateTime.now()
        val retryAt = Prefs.lastAttempt(context)?.retryAtMs?.takeIf { it > now.toInstant().toEpochMilli() }
        val boundary = listOf(7, 12, 17).map { now.toLocalDate().atTime(it, 0).atZone(now.zone) }
            .firstOrNull { it.isAfter(now) } ?: now.toLocalDate().plusDays(1).atStartOfDay(now.zone)
        val next = minOf(retryAt ?: Long.MAX_VALUE, boundary.toInstant().toEpochMilli())
        kotlinx.coroutines.delay((next - System.currentTimeMillis()).coerceAtLeast(0) + 250)
        tick++
    }
    // 只记「用户主动切到的往年」;没切过就跟着当前年走——跨过元旦回到前台自动换到新年,
    // 不会停在去年(此前 rememberSaveable 存的是具体年份)
    var pinnedYear by rememberSaveable { mutableStateOf<Int?>(null) }
    val currentYear = remember(tick) { LocalDate.now().year }
    val year = pinnedYear ?: currentYear
    val isCurrentYear = year == currentYear
    val load = rememberYearData(year, tick)
    val data = load.data
    // 旋转 / 切深浅色不丢正在进行的更正
    var correctingDate by rememberSaveable { mutableStateOf<LocalDate?>(null) }
    var correctScope by rememberSaveable { mutableStateOf<OverrideScope?>(null) }
    var showAllCities by rememberSaveable(year) { mutableStateOf(false) }
    val listState = rememberLazyListState()
    var reviewing by rememberSaveable { mutableStateOf<Pair<LocalDate, Slot>?>(null) }
    var showPastReviews by rememberSaveable { mutableStateOf(false) }
    val past = data?.reviews.orEmpty().filter { it.date < LocalDate.now() }
    val dataVersion = DataBus.version.intValue
    val paused = remember(tick, dataVersion) { Prefs.punchPaused(context) }
    val attempt = remember(tick, dataVersion) { Prefs.lastAttempt(context) }
    val missing = remember(tick, dataVersion) { Perms.missing(context) }
    val reviewState = ReviewState(data?.reviews.orEmpty(), attempt, paused, missing)
    val issue = remember(tick, dataVersion) { Health.firstIssue(context, missing) }
        .takeUnless {
            it == Health.Issue.LOCATION_SERVICES && (reviewState.waiting != null || (data == null && !load.failed))
        }
    var future by remember { mutableStateOf(emptyList<Punch>()) }
    var thresholdStatus by remember { mutableStateOf(emptyList<Thresholds.Status>()) }
    LaunchedEffect(tick, dataVersion) {
        future = withContext(Dispatchers.IO) {
            runCatching { PunchDb.get(context).futurePunches() }.getOrDefault(emptyList())
        }
        thresholdStatus = withContext(Dispatchers.IO) {
            runCatching { ThresholdAlerts.statuses(context) }.getOrDefault(emptyList())
        }
    }
    var confirmDeleteFuture by remember { mutableStateOf(false) }
    // 「当前连续第 N 天」和「最近 3 天漏记」要跨年看:只看今年的话元旦一过就从头数、
    // 12 月底的漏记在 1 月初也看不见(与 iOS 同为最近 400 天)
    var recent by remember { mutableStateOf<YearData?>(null) }
    LaunchedEffect(tick, dataVersion) {
        val t = LocalDate.now()
        recent = loadCatching { loadRangeData(context, t.minusDays(400), t) }.getOrNull()
    }

    Column(
        Modifier.fillMaxSize().background(Td.Bg).statusBarsPadding()
            .padding(horizontal = 18.dp),
    ) {
        Spacer(Modifier.height(10.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(Td.AccentDeep),
                contentAlignment = Alignment.Center,
            ) {
                Icon(painterResource(R.drawable.ic_tern), null, Modifier.size(26.dp), tint = Td.OnAccent)
            }
            Spacer(Modifier.width(10.dp))
            Text("TernDays", fontSize = 22.sp, fontWeight = FontWeight.Bold, color = Td.Ink)
            Spacer(Modifier.weight(1f))
            IconSquare(R.drawable.ic_share, "导出数据") { onExport(year) }
            Spacer(Modifier.width(8.dp))
            IconSquare(R.drawable.ic_sliders, "设置") { onSettings() }
        }
        Spacer(Modifier.height(14.dp))

        val d = data
        val today = LocalDate.now()
        // 最近 3 天(不含今天)出现过无记录日:多半是被系统限制了后台
        val recentGaps = recent?.stats?.unrecordedDates
            ?.count { !it.isBefore(today.minusDays(3)) && it.isBefore(today) } ?: 0
        val stays = remember(d) { d?.let { Stays.fold(it.stats.days) } ?: emptyList() }
        val currentStay = remember(recent, today) {
            recent?.takeUnless { it.reviews.any { r -> r.date == today } }
                ?.let { Stays.current(Stays.fold(it.stats.days), today) }?.takeIf { it.to == today }
        }
        val regions = remember(d) { d?.let { Regions.summarize(it.stats) } ?: emptyList() }
        val rankIndex = (if (paused || issue != null || recentGaps > 0) 1 else 0) +
            (if (future.isNotEmpty()) 1 else 0) + (if (load.failed) 1 else 0) + 1 +
            (if (isCurrentYear) 1 else 0) + (if (isCurrentYear && past.isNotEmpty()) 1 else 0)
        LazyColumn(
            state = listState,
            verticalArrangement = Arrangement.spacedBy(13.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            when {
                paused -> item {
                    NoticeCard(
                        title = "自动打卡已暂停",
                        text = "不会再定时记录位置；手动补记和更正照常可用",
                        critical = false,
                        actions = listOf(
                            "恢复" to {
                                Prefs.setPunchPaused(context, false)
                                TernDaysWidgetProvider.updateAll(context)
                                PunchScheduler.scheduleNext(context)
                                PunchService.maybeBackfill(context, fromForeground = true)
                                tick += 1
                            },
                        ),
                    )
                }
                issue != null && issue.critical -> item { IssueCard(issue, onSettings) }
                recentGaps > 0 -> item {
                    NoticeCard(
                        title = "最近 $recentGaps 天没有自动记录",
                        text = "可能被系统限制了后台运行，检查一下打卡保障；漏掉的日子可以补记",
                        critical = true,
                        // 漏记总是最近几天的事:补记要打开最近这段所在的年份,而不是首页正在看的往年(与 iOS 一致)
                        actions = listOf(
                            "检查打卡保障" to onSettings,
                            "去补记" to { onBackfill(LocalDate.now().minusDays(1).year) },
                        ),
                    )
                }
                issue != null -> item { IssueCard(issue, onSettings) }
            }
            if (future.isNotEmpty()) {
                item {
                    NoticeCard(
                        title = "有 ${future.size} 条记录的时间晚于现在",
                        text = "系统时间可能被调过。这些记录不会再被当作行程参照；确认有误可以删掉",
                        critical = false,
                        actions = listOf("删除这些记录" to { confirmDeleteFuture = true }),
                    )
                }
            }
            if (load.failed) item { LoadErrorCard(load.retry) }
            item {
                SummaryCard(
                    year, d,
                    onYearChange = { pinnedYear = it.takeIf { y -> y != LocalDate.now().year } },
                    onBackfill = { onBackfill(year) },
                    onCities = {
                        showAllCities = true
                        scope.launch { listState.animateScrollToItem(rankIndex) }
                    },
                )
            }
            if (isCurrentYear) {
                item {
                    TodayCard(d, attempt, paused, reviewState, onCorrect = { correctScope = it; correctingDate = today }) {
                        reviewing = it.date to it.slot
                    }
                }
                if (past.isNotEmpty()) {
                    val r = past.first()
                    item {
                        NoticeCard(
                            title = "${r.date} ${r.halfLabel()}待确认",
                            text = "未用今天的位置补记之前的行程。" +
                                if (past.size > 1) "还有 ${past.size - 1} 个时段待确认。" else "",
                            critical = true,
                            actions = buildList {
                                add("确认城市" to { reviewing = r.date to r.slot })
                                if (past.size > 1) add("查看全部" to { showPastReviews = true })
                            },
                        )
                    }
                }
            }
            item(key = "rank") {
                CityListCard(d, showAllCities, onToggle = { showAllCities = !showAllCities }) { onOpenCity(it, year) }
            }
            if (stays.isNotEmpty() || (isCurrentYear && currentStay != null)) {
                item { StaysCard(stays, if (isCurrentYear) currentStay else null) }
            }
            if (regions.size >= 2 || (isCurrentYear && thresholdStatus.isNotEmpty())) {
                item { RegionCard(regions, if (isCurrentYear) thresholdStatus else emptyList()) }
            }
            item {
                Text(
                    "每天 07:00 / 17:00 自动定位打卡\n所有数据仅保存在本机",
                    fontSize = 11.sp, color = Td.Faint, textAlign = TextAlign.Center, lineHeight = 18.sp,
                    modifier = Modifier.fillMaxWidth().padding(top = 6.dp, bottom = 72.dp).navigationBarsPadding(),
                )
            }
        }
    }

    if (confirmDeleteFuture) {
        ConfirmDialog(
            title = "删除 ${future.size} 条「未来」记录？",
            text = future.take(5).joinToString("\n") { "${it.localDate} ${Fmt.clock(it)} ${it.cityName}" } +
                if (future.size > 5) "\n…" else "",
            confirm = "删除",
            onDismiss = { confirmDeleteFuture = false },
            onConfirm = {
                confirmDeleteFuture = false
                val list = future
                scope.launch {
                    withContext(Dispatchers.IO) { PunchDb.get(context).deletePunches(list) }
                    TernDaysWidgetProvider.updateAll(context)
                    DataBus.bump()
                    UndoCenter.show("已删除 ${list.size} 条记录")
                }
            },
        )
    }

    if (showPastReviews && past.isNotEmpty()) {
        Dialog(onDismissRequest = { showPastReviews = false }) {
            TdCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(18.dp)) {
                    Text("选择待确认时段", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Td.Ink)
                    LazyColumn(Modifier.heightIn(max = 320.dp)) {
                        items(past.size) { i ->
                            val r = past[i]
                            TdTextButton("${r.date}  ${r.halfLabel()}", modifier = Modifier.fillMaxWidth()) {
                                showPastReviews = false
                                reviewing = r.date to r.slot
                            }
                        }
                    }
                    TdTextButton("取消", modifier = Modifier.align(Alignment.End)) { showPastReviews = false }
                }
            }
        }
    }
    val review = data?.reviews?.find { reviewing == (it.date to it.slot) }
    if (review != null) {
        Dialog(onDismissRequest = { reviewing = null }) {
            TdCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("确认 ${review.date} ${review.halfLabel()}", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Td.Ink)
                    Text("请选择实际停留的城市。只改这个半天，另一半天不变。", fontSize = 13.sp, color = Td.Muted)
                    val suggested = buildList {
                        review.cityKey?.let { key -> review.cityName?.let { name -> add(key to name) } }
                        addAll(data.stats.cities.map { it.cityKey to it.cityName })
                    }.distinctBy { it.first }
                    CityPicker(suggested, suggestionTitle = "候选城市和常去城市", maxHeight = 208.dp) { key, name ->
                        reviewing = null
                        Corrections.scope.launch {
                            Corrections.apply(context, listOf(DayOverride(review.date, key, name, review.scope)),
                                "${review.halfLabel()}已确认为 $name")
                        }
                    }
                    TdTextButton("取消", modifier = Modifier.align(Alignment.End)) { reviewing = null }
                }
            }
        }
    }

    val target = correctingDate
    if (target != null) {
        val current = data?.stats?.days?.get(target)
        val todayPunches = data?.punches?.filter { it.localDate == target } ?: emptyList()
        // 只要有半天样本就允许半天更正:进行中的今天只打了早点时,整天更正会把还没到的
        // 晚点那半天一起吞掉;上午窗口已关、上午又没样本时,也允许只补那一半
        val (hasM, hasE) = DayCounting.halfSampleFlags(
            todayPunches.firstOrNull { it.slot == Slot.MORNING },
            todayPunches.firstOrNull { it.slot == Slot.EVENING },
            todayPunches.firstOrNull { it.slot == Slot.EXTRA },
        )
        CityCorrectDialog(
            date = target,
            initialScope = correctScope,
            crossCity = (current?.shares?.size ?: 0) > 1,
            currentCityName = current?.shares?.joinToString(" + ") { it.cityName },
            recentCities = data?.stats?.cities?.map { it.cityKey to it.cityName } ?: emptyList(),
            allowHalfScope = hasM || hasE || LocalTime.now().hour >= 12 || !current?.awaiting.isNullOrEmpty(),
            existing = data?.overrides?.filter { it.localDate == target } ?: emptyList(),
            hasPunches = todayPunches.isNotEmpty(),
            onDismiss = { correctingDate = null },
            onPick = { key, name, scope0 ->
                correctingDate = null
                Corrections.scope.launch {
                    Corrections.apply(context, listOf(DayOverride(target, key, name, scope0)), "已改为 $name")
                }
            },
            onRestoreAuto = if (data?.overrides?.any { it.localDate == target } == true) {
                {
                    correctingDate = null
                    Corrections.scope.launch { Corrections.restoreAuto(context, target) }
                }
            } else {
                null
            },
        )
    }
}

private fun PendingPunch.halfLabel() = if (slot == Slot.MORNING) "上半天" else "下半天"

/**
 * 首页警示按优先级只挑第一个没满足的项:定位权限 → 后台定位 → 系统定位 → 通知 → 电池优化。
 * 前三项直接决定能不能打卡(醒目样式),后两项影响可靠性(弱一级样式)。
 */
private object Health {
    enum class Issue(val critical: Boolean) {
        LOCATION_SERVICES(true), LOCATION(true), BACKGROUND(true), NOTIFICATIONS(false), BATTERY(false), COARSE(false)
    }

    fun firstIssue(context: Context, missing: Perms.Missing?): Issue? = when (missing) {
        Perms.Missing.LOCATION_SERVICES -> Issue.LOCATION_SERVICES
        Perms.Missing.LOCATION -> Issue.LOCATION
        Perms.Missing.BACKGROUND -> Issue.BACKGROUND
        null -> when {
            !Perms.notifications(context) -> Issue.NOTIFICATIONS
            !Perms.ignoringBatteryOptimizations(context) -> Issue.BATTERY
            !Perms.fineLocation(context) -> Issue.COARSE
            else -> null
        }
    }
}

@Composable
private fun IssueCard(issue: Health.Issue, onSettings: () -> Unit) {
    val context = LocalContext.current
    // 按真正缺的那一项说原因,并直接跳到能修好它的地方
    val (title, text, action) = when (issue) {
        Health.Issue.LOCATION_SERVICES ->
            Triple("自动打卡还没就绪", "系统定位服务已关闭，点击打开", { Perms.openLocationSettings(context) })
        Health.Issue.LOCATION -> Triple("自动打卡还没就绪", "还没有定位权限，点击去授权", onSettings)
        Health.Issue.BACKGROUND -> Triple("自动打卡还没就绪", "定位权限未设为「始终允许」，点击去完成设置", onSettings)
        Health.Issue.NOTIFICATIONS -> Triple("通知已关闭", "打卡失败时没法提醒你补打，点击去打开", onSettings)
        Health.Issue.BATTERY -> Triple("电池优化可能拦下打卡", "把 TernDays 设为「不优化」更稳，点击去设置", onSettings)
        Health.Issue.COARSE -> Triple("只有「大致位置」", "城市交界处可能判错，改为「精确位置」更准", { Perms.openAppSettings(context) })
    }
    val bg = if (issue.critical) Td.WarmSoft else Td.NeutralSoft
    val fg = if (issue.critical) Td.WarmDeep else Td.Muted
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .clickable(role = Role.Button, onClick = action)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(painterResource(R.drawable.ic_pin), null, Modifier.size(18.dp), tint = fg)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = fg)
            Text(text, fontSize = 11.sp, color = fg)
        }
        Icon(painterResource(R.drawable.ic_chev_right), null, Modifier.size(14.dp), tint = fg)
    }
}

/** 带若干按钮的提示卡(暂停中、最近漏记、未来记录)。 */
@Composable
private fun NoticeCard(title: String, text: String, critical: Boolean, actions: List<Pair<String, () -> Unit>>) {
    val bg = if (critical) Td.WarmSoft else Td.NeutralSoft
    val fg = if (critical) Td.WarmDeep else Td.Ink
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(bg)
            .padding(start = 14.dp, end = 6.dp, top = 12.dp, bottom = 4.dp),
    ) {
        Text(title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = fg)
        Spacer(Modifier.height(2.dp))
        Text(text, fontSize = 11.sp, color = if (critical) Td.WarmDeep else Td.Muted, lineHeight = 16.sp,
            modifier = Modifier.padding(end = 8.dp))
        Row(horizontalArrangement = Arrangement.End, modifier = Modifier.fillMaxWidth()) {
            actions.forEach { (label, onClick) ->
                TdTextButton(label, color = if (critical) Td.WarmDeep else Td.AccentDeep, fontSize = 13.sp, onClick = onClick)
            }
        }
    }
}

@Composable
internal fun ConfirmDialog(
    title: String,
    text: String,
    confirm: String,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    danger: Boolean = true,
) {
    Dialog(onDismissRequest = onDismiss) {
        TdCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(start = 20.dp, end = 12.dp, top = 20.dp, bottom = 8.dp)) {
                Text(title, fontSize = 16.sp, fontWeight = FontWeight.Bold, color = Td.Ink)
                Spacer(Modifier.height(8.dp))
                Text(text, fontSize = 13.sp, color = Td.Muted, lineHeight = 20.sp, modifier = Modifier.padding(end = 8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                    TdTextButton("取消", color = Td.Muted, onClick = onDismiss)
                    TdTextButton(confirm, color = if (danger) Td.Danger else Td.AccentDeep, onClick = onConfirm)
                }
            }
        }
    }
}

@Composable
internal fun IconSquare(
    iconRes: Int,
    contentDescription: String,
    tint: Color = Td.Ink,
    onClick: () -> Unit,
) {
    // 触摸目标 48dp(可视方块 40dp),满足无障碍最小尺寸
    Box(
        Modifier.size(48.dp).clickable(onClick = onClick).semantics { role = Role.Button },
        contentAlignment = Alignment.Center,
    ) {
        Box(
            Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(Td.Surface),
            contentAlignment = Alignment.Center,
        ) {
            Icon(painterResource(iconRes), contentDescription, Modifier.size(19.dp), tint = tint)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SummaryCard(year: Int, data: YearData?, onYearChange: (Int) -> Unit, onBackfill: () -> Unit, onCities: () -> Unit) {
    TdCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                var menuOpen by remember { mutableStateOf(false) }
                Row(
                    Modifier.clip(RoundedCornerShape(8.dp)).clickable { menuOpen = true },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("$year 年", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Td.Ink)
                    Spacer(Modifier.width(4.dp))
                    Icon(painterResource(R.drawable.ic_chev_down), null, Modifier.size(15.dp), tint = Td.Faint)
                    DropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                        (data?.years ?: listOf(year)).forEach { y ->
                            DropdownMenuItem(
                                text = { Text("$y 年") },
                                onClick = { menuOpen = false; onYearChange(y) },
                            )
                        }
                    }
                }
                Spacer(Modifier.weight(1f))
                // 年中才开始用的:写「3月15日起」,别让人以为 1 月到 3 月也统计过
                val range = data?.stats?.let {
                    val since = it.trackingSince
                    val start = if (since != null && since.year == year && since.isAfter(it.firstDate)) {
                        "${Fmt.monthDay(since)}起"
                    } else {
                        Fmt.monthDay(it.firstDate)
                    }
                    "$start – ${Fmt.monthDay(it.lastDate)}"
                } ?: ""
                Text(range, fontSize = 12.sp, color = Td.Muted)
            }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(26.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                BigStat(data?.stats?.let { DayCounting.formatDays(it.recordedDays) } ?: "–", "天已记录")
                Box(Modifier.clickable(role = Role.Button, onClickLabel = "查看城市排行", onClick = onCities)) {
                    BigStat(data?.stats?.cities?.size?.toString() ?: "–", "个城市")
                }
                val missing = data?.stats?.unrecordedDates?.size ?: 0
                if (missing > 0) {
                    // 可点:跳设置去补记(样式上明确可点,不再是灰色死文字)
                    TdTextButton("另有 $missing 天可补记", fontSize = 12.sp, onClick = onBackfill)
                }
            }
        }
    }
}

@Composable
private fun BigStat(value: String, label: String) {
    Row(verticalAlignment = Alignment.Bottom) {
        Text(value, fontSize = 36.sp, fontWeight = FontWeight.Bold, color = Td.AccentDeep, lineHeight = 40.sp)
        Spacer(Modifier.width(4.dp))
        Text(label, fontSize = 14.sp, color = Td.Muted, modifier = Modifier.padding(bottom = 4.dp))
    }
}

/** 定位开关恢复后，可能还在等已安排的补打。用当前开关状态区分这两个阶段。 */
private class ReviewState(
    reviews: List<PendingPunch>, attempt: Prefs.Attempt?, paused: Boolean, missing: Perms.Missing?,
) {
    private val now = ZonedDateTime.now()
    private val active = attempt?.activeReview(reviews, now)?.takeUnless { paused }
    val locationOff = missing == Perms.Missing.LOCATION_SERVICES
    val retry = attempt?.retryAtMs?.let { scheduled ->
        if (active != null && (missing == null || (locationOff && attempt.result == "location_off"))) {
            TravelRules.pendingCheck(active, now, scheduled)
        } else null
    }
    val waiting = active?.takeIf { retry != null && attempt?.result == "location_off" }
    val blocked = active?.takeIf { missing == null && attempt?.result == "blocked" }
}

@Composable
private fun TodayCard(
    data: YearData?, attempt: Prefs.Attempt?, paused: Boolean, state: ReviewState,
    onCorrect: (OverrideScope?) -> Unit, onReview: (PendingPunch) -> Unit,
) {
    val today = LocalDate.now()
    val context = LocalContext.current
    val reviews = data?.reviews.orEmpty().filter { it.date == today }
    val punches = data?.punches?.filter { it.localDate == today } ?: emptyList()
    val extra = punches.firstOrNull { it.slot == Slot.EXTRA }
    val (morning, evening) = DayCounting.halfSamples(
        punches.firstOrNull { it.slot == Slot.MORNING },
        punches.firstOrNull { it.slot == Slot.EVENING },
        extra,
        data?.overrides?.filter { it.localDate == today } ?: emptyList(),
    )
    val hasToday = morning != null || evening != null

    TdCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 17.dp, vertical = 13.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("今日打卡", fontSize = 17.sp, color = Td.Ink, fontWeight = FontWeight.Bold)
                Text(" · ${Fmt.monthDay(today)} ${Fmt.weekdayCn(today)}", fontSize = 14.sp, color = Td.Muted,
                    modifier = Modifier.weight(1f))
                if (hasToday) {
                    TdTextButton("纠正", fontSize = 13.sp) { onCorrect(null) }
                }
            }
            val pending = PunchRules.pendingSlots(LocalTime.now().hour)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                PunchCell(R.drawable.ic_sun, Td.Sunrise, "07:00", morning, Slot.MORNING in pending,
                    Modifier.weight(1f), reviews.find { it.slot == Slot.MORNING }, paused, state) {
                    onCorrect(OverrideScope.MORNING)
                }
                Box(Modifier.width(1.dp).height(48.dp).background(Td.Border))
                PunchCell(R.drawable.ic_sunset, Td.Muted, "17:00", evening, Slot.EVENING in pending,
                    Modifier.weight(1f).padding(start = 20.dp), reviews.find { it.slot == Slot.EVENING }, paused, state) {
                    onCorrect(OverrideScope.EVENING)
                }
            }
            for (r in reviews) {
                val active = r.inWindow(LocalDateTime.now()) && !paused
                val title = when (r) {
                    state.waiting -> if (state.locationOff) "等待定位服务恢复" else "等待自动补打"
                    state.blocked -> "${r.halfLabel()}后台打卡受限"
                    else -> "${r.halfLabel()}待确认"
                }
                val detail = when {
                    !active -> "这个时段尚未计入统计，请确认停留城市。"
                    r == state.waiting && state.locationOff -> "系统定位暂时关闭，若在本时段内恢复，会尝试自动补打。"
                    r == state.waiting -> "系统定位已恢复，也可以立即补打或确认城市。"
                    r == state.blocked -> "系统拦截了后台定位。现在可以补打，也可以直接确认城市。"
                    r.reason == TravelRules.Reason.FLIGHT -> "疑似在途中，落地后可重新定位。"
                    r.reason == TravelRules.Reason.CACHE -> "仅有较早的位置，暂不计入统计。"
                    else -> "没有可靠的位置，暂不计入统计。"
                }
                val actions = buildList<Pair<String, () -> Unit>> {
                    if (active && state.locationOff) {
                        add("开启定位" to { Perms.openLocationSettings(context) })
                    } else if (active) {
                        val label = if (r == state.blocked || r == state.waiting) "立即补打" else "重新定位"
                        add(label to {
                            PunchService.start(context, r.slot, fromForeground = true, date = r.date.toString())
                            UndoCenter.show("正在重新定位…")
                        })
                    }
                    add("确认城市" to { onReview(r) })
                }
                NoticeCard(title, detail, r != state.waiting, actions)
            }
            if (extra != null) {
                Text(
                    "原始首点 ${Fmt.clock(extra)} · ${extra.cityName}",
                    fontSize = 11.sp, color = Td.Faint,
                )
            }
            // 今天还没打完:单个样本先算 0.5 天,说明清楚免得以为少算了
            val todayAttr = data?.stats?.days?.get(today)
            if (todayAttr != null && todayAttr.provisional && todayAttr.shares.isNotEmpty()) {
                Text(
                    if (evening == null) "今天先算半天 · 晚点打上后补满一天" else "今天先算半天 · 早点补上后补满一天",
                    fontSize = 11.sp, color = Td.Faint,
                )
            }
            AttemptLine(attempt?.takeUnless { it.tracksReview }, paused, state)
        }
    }
}

/** 定位尝试保留原始结果，与上方手动更正后的有效城市区分。 */
@Composable
private fun AttemptLine(attempt: Prefs.Attempt?, paused: Boolean, state: ReviewState) {
    val zone = ZoneId.systemDefault()
    fun hm(ms: Long) = Instant.ofEpochMilli(ms).atZone(zone).toLocalTime().let { "%02d:%02d".format(it.hour, it.minute) }
    // 成功的时刻和城市已在卡片上方显示，失败时保留最近一次尝试。
    val last = attempt?.takeUnless { it.result == "ok" || paused }?.let { a ->
        val day = Instant.ofEpochMilli(a.atMs).atZone(zone).toLocalDate()
        val today = LocalDate.now()
        val dayPrefix = when (day) {
            today -> ""
            today.minusDays(1) -> "昨天 "
            else -> Fmt.monthDay(day) + " "
        }
        val slot = when (a.slot) {
            Slot.MORNING.name -> " · 早点"
            Slot.EVENING.name -> " · 晚点"
            Slot.EXTRA.name -> " · 首点"
            else -> ""
        }
        val result = when (a.result) {
            "no_fix" -> a.detail + (a.retryAtMs?.let { " · ${hm(it)} 再试一次" } ?: "")
            else -> a.detail
        }
        "最近定位尝试 $dayPrefix${hm(a.atMs)}$slot · $result"
    }
    val next = if (paused) {
        "自动打卡已暂停"
    } else if (state.retry != null) {
        val action = if (state.locationOff) "复查定位服务" else "自动重试"
        "预计 ${hm(state.retry)} $action"
    } else {
        val n = PunchRules.nextPunchTime(ZonedDateTime.now())
        (if (n.toLocalDate() == LocalDate.now()) "下次打卡   " else "下次打卡   明早 ") + "%02d:%02d".format(n.hour, n.minute)
    }
    Text(
        listOfNotNull(last, next).joinToString("\n"),
        fontSize = 14.sp, color = Td.Muted, lineHeight = 20.sp, modifier = Modifier.padding(top = 6.dp),
    )
}

@Composable
private fun PunchCell(
    iconRes: Int,
    iconTint: Color,
    label: String,
    sample: DayCounting.HalfSample?,
    stillPossible: Boolean,
    modifier: Modifier,
    review: PendingPunch?,
    paused: Boolean,
    state: ReviewState,
    onCorrect: () -> Unit,
) {
    val punch = sample?.punch
    val waiting = review != null && review == state.waiting
    val blocked = review != null && review == state.blocked
    val time = if (sample?.manual == true || review != null || punch == null) label else Fmt.clock(punch)
    val canEdit = review == null && (sample != null || !stillPossible)
    Column(modifier.clip(RoundedCornerShape(10.dp)).clickable(enabled = canEdit, role = Role.Button,
        onClickLabel = "纠正此时段", onClick = onCorrect).heightIn(min = 52.dp)) {
        Text(time, fontSize = 14.sp, color = Td.Muted, modifier = Modifier.padding(start = 36.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(painterResource(iconRes), null, Modifier.size(26.dp), tint = iconTint)
            Spacer(Modifier.width(10.dp))
            when {
                waiting -> Text(if (state.locationOff) "待定位" else "待补打", fontSize = 16.sp, color = Td.Muted)
                blocked -> Text("待补打", fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Td.WarmDeep)
                review != null -> Text(review.cityName ?: if (review.reason == TravelRules.Reason.FLIGHT) "疑似在途" else "待确认",
                    fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Td.WarmDeep)
                sample != null -> {
                    Text(sample.cityName, fontSize = 19.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.weight(1f, fill = false), color = Td.Ink)
                    Spacer(Modifier.width(4.dp))
                    Icon(painterResource(R.drawable.ic_check), "已记录", Modifier.size(18.dp), tint = Td.AccentDeep)
                }
                else -> Text(if (paused) "已暂停" else if (stillPossible) "待记录" else "未记录",
                    fontSize = 16.sp, color = Td.Muted)
            }
        }
        val marks = when {
            waiting -> ""
            review != null -> when {
                paused || !review.inWindow(LocalDateTime.now()) -> "待手动确认"
                blocked -> "后台受限"
                review.reason == TravelRules.Reason.FLIGHT -> "等待落地"
                review.reason == TravelRules.Reason.CACHE -> "缓存 · 待确认"
                else -> "待重新定位"
            }
            sample?.manual == true -> "手动更正" + (punch?.let { " · 原定位 ${it.cityName}" } ?: "")
            punch != null -> listOfNotNull(
                "首点".takeIf { punch.slot == Slot.EXTRA },
                when {
                    punch.recoveredFrom == TravelRules.Reason.FLIGHT -> "落地补打"
                    punch.recoveredFrom != null -> "已补打"
                    punch.delayed -> "延迟"
                    else -> null
                },
                "缓存位置".takeIf { punch.fromCache },
            ).joinToString(" · ")
            else -> ""
        }
        if (marks.isNotEmpty()) Text(marks, fontSize = 12.sp,
            color = if (review == null) Td.AccentDeep else Td.WarmDeep, modifier = Modifier.padding(start = 36.dp))
    }
}

/** 按国家 / 地区汇总;设了天数上限的地区显示还剩多少天。 */
@Composable
private fun RegionCard(regions: List<Regions.RegionStat>, statuses: List<Thresholds.Status>) {
    TdCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text("按国家 / 地区", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = Td.Muted)
            val codes = (regions.map { it.code } + statuses.map { it.threshold.regionCode }).distinct()
            codes.forEach { code ->
                val r = regions.firstOrNull { it.code == code }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(Regions.nameOf(code), fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Td.Ink)
                    if (r != null) {
                        Spacer(Modifier.width(6.dp))
                        Text("${r.cities} 城", fontSize = 11.sp, color = Td.Faint)
                    }
                    Spacer(Modifier.weight(1f))
                    Text(
                        DayCounting.formatDays(r?.days ?: 0.0) + " 天",
                        fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Td.AccentDeep,
                    )
                }
                statuses.filter { it.threshold.regionCode == code }.forEach { st ->
                    val color = when (st.level) {
                        Thresholds.Level.OK -> Td.Muted
                        Thresholds.Level.NEAR -> Td.WarmDeep
                        Thresholds.Level.REACHED -> Td.Danger
                    }
                    Text(ThresholdAlerts.describe(st), fontSize = 11.sp, color = color, lineHeight = 16.sp)
                }
            }
        }
    }
}

@Composable
private fun StaysCard(stays: List<Stays.Stay>, current: Stays.Stay?) {
    var expanded by rememberSaveable { mutableStateOf(false) }
    val newest = stays.asReversed()
    TdCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 17.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("最近行程", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Td.Ink, modifier = Modifier.weight(1f))
                if (stays.size > 2) {
                    TdTextButton(if (expanded) "收起" else "全部 ${stays.size} 段", fontSize = 13.sp) { expanded = !expanded }
                }
            }
            (if (expanded) newest else newest.take(2)).forEachIndexed { i, st ->
                if (i > 0) HorizontalDivider(color = Td.Divider)
                Row(Modifier.padding(vertical = 9.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(st.cityName, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Td.Ink)
                        val dates = if (st.from == st.to) Fmt.monthDay(st.from) else "${Fmt.monthDay(st.from)} – ${Fmt.monthDay(st.to)}"
                        val active = i == 0 && current?.cityKey == st.cityKey && current.spanDays > 1
                        Text(if (active) "$dates · 连续第 ${current?.spanDays} 天" else dates, fontSize = 13.sp, color = Td.Muted)
                    }
                    DayValue(st.days)
                }
            }
        }
    }
}

@Composable
private fun DayValue(days: Double) {
    Row(verticalAlignment = Alignment.Bottom) {
        Text(DayCounting.formatDays(days), fontSize = 20.sp, fontWeight = FontWeight.Bold, color = Td.AccentDeep)
        Text(" 天", fontSize = 13.sp, color = Td.Muted, modifier = Modifier.padding(bottom = 2.dp))
    }
}

@Composable
private fun CityListCard(data: YearData?, expanded: Boolean, onToggle: () -> Unit, onOpenCity: (String) -> Unit) {
    val cities = data?.stats?.cities.orEmpty()
    TdCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(horizontal = 17.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.heightIn(min = 36.dp)) {
                Text("城市排行", fontSize = 17.sp, fontWeight = FontWeight.Bold, color = Td.Ink, modifier = Modifier.weight(1f))
                if (cities.size > 3) {
                    Row(Modifier.clickable(role = Role.Button, onClick = onToggle).heightIn(min = 40.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(if (expanded) "收起" else "全部 ${cities.size} 城", fontSize = 14.sp,
                            fontWeight = FontWeight.Medium, color = Td.AccentDeep)
                        Icon(painterResource(if (expanded) R.drawable.ic_chev_down else R.drawable.ic_chev_right),
                            null, Modifier.size(16.dp), tint = Td.AccentDeep)
                    }
                }
            }
            if (data != null && cities.isEmpty()) {
                val waiting = data.stats.days.values.any { it.awaiting.isNotEmpty() }
                Text(if (waiting) "确认城市后计入排行" else "${data.stats.year} 年还没有打卡记录",
                    fontSize = 14.sp, color = Td.Muted, modifier = Modifier.padding(vertical = 18.dp))
            }
            val total = data?.stats?.recordedDays ?: 0.0
            (if (expanded) cities else cities.take(3)).forEach { c ->
                Column(
                    Modifier.fillMaxWidth().clickable(role = Role.Button) { onOpenCity(c.cityKey) }
                        .padding(vertical = 7.dp),
                    verticalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(c.cityName, fontSize = 17.sp, fontWeight = FontWeight.SemiBold,
                            color = Td.Ink, modifier = Modifier.weight(1f))
                        DayValue(c.days)
                    }
                    val ratio = if (total > 0) (c.days / total).toFloat().coerceIn(0f, 1f) else 0f
                    val rounded = RoundedCornerShape(6.dp)
                    Box(Modifier.fillMaxWidth().height(7.dp).clip(rounded).background(Td.AccentFaintBg)
                        .clearAndSetSemantics { contentDescription = "占已记录天数的 ${(ratio * 1000).toInt() / 10.0}%" }) {
                        Box(Modifier.fillMaxWidth(ratio).height(7.dp).clip(rounded).background(Td.Progress))
                    }
                }
            }
        }
    }
}

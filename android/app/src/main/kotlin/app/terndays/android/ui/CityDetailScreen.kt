package app.terndays.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.terndays.android.R
import app.terndays.core.DayCounting
import app.terndays.core.DayOverride
import app.terndays.core.Fmt
import app.terndays.core.Punch
import app.terndays.core.Slot
import java.time.LocalDate
import java.time.YearMonth
import kotlinx.coroutines.launch

/** manual:这座城市这天的份额来自手动更正;provisional:进行中的今天,先算半天 */
private data class CityDay(
    val weight: Double, val manual: Boolean, val provisional: Boolean, val route: String, val awaiting: Set<Slot>,
)

@Composable
fun CityDetailScreen(cityKey: String, year: Int, onBack: () -> Unit) {
    val context = LocalContext.current
    // 写库后 DataBus 会触发重读,不再需要本地 tick
    val load = rememberYearData(year, cityKey)
    val d = load.data
    val scope = rememberCoroutineScope()
    // 旋转 / 切深浅色不丢正在更正的那一天和当前月份
    var correcting by rememberSaveable { mutableStateOf<LocalDate?>(null) }

    // 该城市在本年已无任何记录(如最后一天被更正走):自动返回列表,不停留在空页
    LaunchedEffect(d) {
        if (d != null && d.stats.cities.none { it.cityKey == cityKey }) onBack()
    }

    val cityDays: Map<LocalDate, CityDay> = remember(d) {
        d?.stats?.days?.mapNotNull { (date, attr) ->
            attr.shares.firstOrNull { it.cityKey == cityKey }
                ?.let { date to CityDay(it.weight, it.manual, attr.provisional, attr.shares.joinToString(" → ") { s -> s.cityName }, attr.awaiting) }
        }?.toMap() ?: emptyMap()
    }
    // 月历上别的日子也要画出来:记在其他城市的淡底,开始记录之后的无记录日空心描边
    val today = LocalDate.now()
    val otherDays: Set<LocalDate> = remember(d) {
        d?.stats?.days?.filter { (_, a) -> a.shares.isNotEmpty() && a.shares.none { it.cityKey == cityKey } }
            ?.keys ?: emptySet()
    }
    val missingDays: Set<LocalDate> = remember(d) { d?.stats?.unrecordedDates?.toSet() ?: emptySet() }
    val awaitingDays = remember(d) { d?.stats?.days?.filterValues { it.awaiting.isNotEmpty() }?.keys.orEmpty() }
    val stat = d?.stats?.cities?.firstOrNull { it.cityKey == cityKey }
    val cityName = stat?.cityName ?: ""

    var allMonths by rememberSaveable { mutableStateOf(false) }
    var month by rememberSaveable { mutableIntStateOf(0) }
    LaunchedEffect(d) {
        if (month == 0 && d != null) {
            month = cityDays.keys.maxOrNull()?.monthValue
                ?: if (year == LocalDate.now().year) LocalDate.now().monthValue else 12
        }
    }

    val punchesByDate = remember(d) { (d?.punches ?: emptyList()).groupBy { it.localDate } }

    Column(Modifier.fillMaxSize().background(Td.Bg).statusBarsPadding().padding(horizontal = 16.dp)) {
        Spacer(Modifier.height(10.dp))
        ScreenHeader(cityName, onBack)
        Spacer(Modifier.height(12.dp))

        LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.fillMaxSize()) {
            if (load.failed) item { LoadErrorCard(load.retry) }
            item {
                Row(Modifier.padding(horizontal = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stat?.let { DayCounting.formatDays(it.days) } ?: "0",
                        fontSize = 38.sp, fontWeight = FontWeight.Bold, color = Td.AccentDeep, lineHeight = 42.sp,
                    )
                    Spacer(Modifier.width(4.dp))
                    Text("天", fontSize = 15.sp, color = Td.Muted, modifier = Modifier.padding(end = 8.dp))
                    val provisional = if ((stat?.provisionalHalf ?: 0) > 0) "\n今天暂计 0.5 天" else ""
                    Text(
                        "全天 ${stat?.fullDays ?: 0} 天 · 半天 ${stat?.halfDays ?: 0} 次$provisional",
                        fontSize = 14.sp, color = Td.Muted, modifier = Modifier.weight(1f),
                        textAlign = androidx.compose.ui.text.style.TextAlign.End,
                    )
                }
            }
            if (month != 0) {
                item {
                    CalendarCard(
                        year = year, month = month, cityDays = cityDays,
                        otherDays = otherDays, missingDays = missingDays, awaitingDays = awaitingDays, today = today,
                        onPrev = {
                            month--
                            allMonths = false
                        },
                        onNext = {
                            month++
                            allMonths = false
                        },
                        onDayClick = { correcting = it },
                    )
                }
            }
            if (month != 0) item {
                Row(Modifier.padding(horizontal = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(if (allMonths) "$year 年明细" else "${month}月明细", fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold, color = Td.Muted, modifier = Modifier.weight(1f))
                    TdTextButton(if (allMonths) "查看本月" else "查看全年", fontSize = 13.sp) { allMonths = !allMonths }
                }
            }
            if (month != 0) item {
                val shown = if (allMonths) cityDays else cityDays.filterKeys { it.monthValue == month }
                DetailListCard(shown, punchesByDate, today, onRowClick = { correcting = it })
            }
            item { Spacer(Modifier.navigationBarsPadding().height(8.dp)) }
        }
    }

    val target = correcting
    if (target != null) {
        val current = d?.stats?.days?.get(target)
        val dayPunches = punchesByDate[target] ?: emptyList()
        CityCorrectDialog(
            date = target,
            crossCity = (current?.shares?.size ?: 0) > 1,
            currentCityName = current?.shares?.joinToString(" + ") { it.cityName },
            // 在城市详情里点开的:本城排第一
            recentCities = listOf(cityKey to cityName).filter { it.second.isNotEmpty() } +
                (d?.stats?.cities?.map { it.cityKey to it.cityName } ?: emptyList()),
            allowHalfScope = DayCounting.halfSampleFlags(
                dayPunches.firstOrNull { it.slot == Slot.MORNING },
                dayPunches.firstOrNull { it.slot == Slot.EVENING },
                dayPunches.firstOrNull { it.slot == Slot.EXTRA },
            ).let { it.first || it.second } || !current?.awaiting.isNullOrEmpty() ||
                (target == today && java.time.LocalTime.now().hour >= 12),
            existing = d?.overrides?.filter { it.localDate == target } ?: emptyList(),
            hasPunches = dayPunches.isNotEmpty(),
            onDismiss = { correcting = null },
            onPick = { key, name, scope0 ->
                correcting = null
                Corrections.scope.launch {
                    Corrections.apply(
                        context, listOf(DayOverride(target, key, name, scope0)),
                        "${Fmt.monthDay(target)} 已改为 $name",
                    )
                }
            },
            onRestoreAuto = if (d?.overrides?.any { it.localDate == target } == true) {
                {
                    correcting = null
                    Corrections.scope.launch { Corrections.restoreAuto(context, target) }
                }
            } else {
                null
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun CalendarCard(
    year: Int,
    month: Int,
    cityDays: Map<LocalDate, CityDay>,
    otherDays: Set<LocalDate>,
    missingDays: Set<LocalDate>,
    awaitingDays: Set<LocalDate>,
    today: LocalDate,
    onPrev: () -> Unit,
    onNext: () -> Unit,
    onDayClick: (LocalDate) -> Unit,
) {
    val ym = YearMonth.of(year, month)
    val monthSum = cityDays.entries.filter { it.key.monthValue == month }.sumOf { it.value.weight }

    TdCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(48.dp).clickable(enabled = month > 1, onClick = onPrev),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier.size(32.dp).clip(RoundedCornerShape(10.dp)).background(Td.Bg),
                        contentAlignment = Alignment.Center,
                    ) { Icon(painterResource(R.drawable.ic_chev_left), "上个月", Modifier.size(16.dp), tint = Td.Ink) }
                }
                Text(
                    "$year 年 $month 月", fontSize = 18.sp, fontWeight = FontWeight.SemiBold, color = Td.Ink,
                    modifier = Modifier.weight(1f), textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                )
                Box(
                    Modifier.size(48.dp).clickable(enabled = month < 12, onClick = onNext),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        Modifier.size(32.dp).clip(RoundedCornerShape(10.dp)).background(Td.Bg),
                        contentAlignment = Alignment.Center,
                    ) { Icon(painterResource(R.drawable.ic_chev_right), "下个月", Modifier.size(16.dp), tint = Td.Ink) }
                }
            }
            Row {
                for (w in listOf("一", "二", "三", "四", "五", "六", "日")) {
                    Text(
                        w, fontSize = 13.sp, color = Td.Faint, modifier = Modifier.weight(1f),
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center,
                    )
                }
            }
            val leading = ym.atDay(1).dayOfWeek.value - 1
            val cells: List<LocalDate?> = List(leading) { null } + (1..ym.lengthOfMonth()).map { ym.atDay(it) }
            cells.chunked(7).forEach { week ->
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    week.forEach { date ->
                        DayCell(
                            date, date?.let { cityDays[it] },
                            other = date != null && date in otherDays,
                            missing = date != null && date in missingDays,
                            isToday = date == today, awaiting = date != null && date in awaitingDays,
                            // 过去的每一天都能点:补记 / 改到本城,不必先回设置页
                            clickable = date != null && !date.isAfter(today),
                            modifier = Modifier.weight(1f), onClick = onDayClick,
                        )
                    }
                    repeat(7 - week.size) { Spacer(Modifier.weight(1f)) }
                }
            }
            FlowRow(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Legend(LegendKind.FULL, "全天")
                Legend(LegendKind.HALF, "半天")
                if (awaitingDays.any { it.monthValue == month }) Legend(LegendKind.AWAITING, "待确认")
                if (cityDays.any { it.key.monthValue == month && it.value.provisional }) Legend(LegendKind.PROVISIONAL, "进行中")
                if (otherDays.any { it.monthValue == month }) Legend(LegendKind.OTHER, "其他城市")
                if (missingDays.any { it.monthValue == month }) Legend(LegendKind.MISSING, "无记录")
                Text("本月 ${DayCounting.formatDays(monthSum)} 天", fontSize = 13.sp, color = Td.AccentDeep,
                    fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f),
                    textAlign = androidx.compose.ui.text.style.TextAlign.End)
            }
        }
    }
}

/** 半天:左上三角填色(与导出、iOS 同一个视觉语言) */
private fun Modifier.halfFill(color: androidx.compose.ui.graphics.Color, shape: RoundedCornerShape) =
    clip(shape).border(1.dp, color, shape).drawBehind {
        val p = Path().apply {
            moveTo(0f, 0f)
            lineTo(size.width, 0f)
            lineTo(0f, size.height)
            close()
        }
        drawPath(p, color)
    }

@Composable
private fun DayCell(
    date: LocalDate?,
    day: CityDay?,
    other: Boolean,
    missing: Boolean,
    clickable: Boolean,
    isToday: Boolean,
    awaiting: Boolean,
    modifier: Modifier,
    onClick: (LocalDate) -> Unit,
) {
    val shape = if (isToday) RoundedCornerShape(50) else RoundedCornerShape(10.dp)
    val base = if (date != null && clickable) {
        modifier.height(39.dp).clip(shape).clickable(role = Role.Button) { onClick(date) }
    } else {
        modifier.height(39.dp)
    }
    val styled = when {
        date == null -> base
        awaiting -> base.clip(shape).background(Td.WarmSoft)
        day != null && day.provisional -> base.halfFill(Td.WarmSoft, shape)
        day != null && day.weight >= 1.0 -> base.clip(shape).background(Td.AccentSoft)
        day != null -> base.halfFill(Td.AccentSoft, shape)
        other -> base.clip(shape).background(Td.NeutralSoft)
        missing -> base.clip(shape).border(1.dp, Td.Border, shape)
        else -> base
    }
    val ring = if (isToday) styled.border(1.5.dp, Td.AccentDeep, shape) else styled
    val label = when {
        awaiting -> "待确认"
        day?.provisional == true -> "暂计半天"
        day != null -> "${day.route}，计 ${DayCounting.formatDays(day.weight)} 天"
        other -> "其他城市"
        missing -> "无记录"
        else -> ""
    }
    Box(ring.semantics {
        if (date != null) contentDescription = "${Fmt.monthDay(date)} $label"
    }, contentAlignment = Alignment.Center) {
        if (date != null) {
            Text(
                date.dayOfMonth.toString(),
                fontSize = 14.sp,
                fontWeight = if (day != null) FontWeight.SemiBold else FontWeight.Normal,
                color = when {
                    awaiting -> Td.WarmDeep
                    day == null -> Td.Faint
                    day.provisional -> Td.WarmDeep
                    day.weight >= 1.0 -> Td.AccentDeep
                    else -> Td.Ink
                },
            )
        }
    }
}

private enum class LegendKind { FULL, HALF, PROVISIONAL, OTHER, MISSING, AWAITING }

@Composable
private fun Legend(kind: LegendKind, label: String) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        val shape = RoundedCornerShape(4.dp)
        val m = Modifier.size(16.dp)
        when (kind) {
            LegendKind.AWAITING -> Box(m.clip(shape).background(Td.WarmSoft))
            LegendKind.FULL -> Box(m.clip(shape).background(Td.AccentSoft))
            LegendKind.HALF -> Box(m.halfFill(Td.AccentSoft, shape))
            LegendKind.PROVISIONAL -> Box(m.halfFill(Td.WarmSoft, shape))
            LegendKind.OTHER -> Box(m.clip(shape).background(Td.NeutralSoft))
            LegendKind.MISSING -> Box(m.clip(shape).border(1.dp, Td.Border, shape))
        }
        Spacer(Modifier.width(5.dp))
        Text(label, fontSize = 12.sp, color = Td.Muted)
        Spacer(Modifier.width(12.dp))
    }
}

@Composable
private fun DetailListCard(
    cityDays: Map<LocalDate, CityDay>,
    punchesByDate: Map<LocalDate, List<Punch>>,
    today: LocalDate,
    onRowClick: (LocalDate) -> Unit,
) {
    val dates = cityDays.keys.sortedDescending()
    TdCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(8.dp)) {
            if (dates.isEmpty()) {
                Text("暂无记录", fontSize = 14.sp, color = Td.Muted,
                    modifier = Modifier.fillMaxWidth().padding(vertical = 20.dp),
                    textAlign = androidx.compose.ui.text.style.TextAlign.Center)
            }
            dates.forEachIndexed { i, date ->
                if (i > 0) HorizontalDivider(color = Td.Divider)
                val day = cityDays.getValue(date)
                val punches = punchesByDate[date].orEmpty().sortedBy { it.epochMs }
                var expanded by rememberSaveable(date) { mutableStateOf(false) }
                Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                    .background(if (date == today) Td.AccentFaintBg else Td.Surface)
                    .clickable(role = Role.Button, onClickLabel = "更正城市") { onRowClick(date) }
                    .padding(horizontal = 10.dp, vertical = 9.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                            Text(Fmt.monthDay(date), fontSize = 16.sp, fontWeight = FontWeight.SemiBold, color = Td.Ink)
                            Text(day.route, fontSize = 14.sp, color = Td.Muted)
                            val notes = buildList {
                                if (day.provisional) add("今天暂计")
                                if (Slot.MORNING in day.awaiting) add("上半天待确认")
                                if (Slot.EVENING in day.awaiting) add("下半天待确认")
                                if (day.manual) add("手动更正")
                                if (punches.any { it.recoveredFrom != null }) add("已补打")
                            }
                            if (notes.isNotEmpty()) Text(notes.joinToString(" · "), fontSize = 12.sp, color = Td.WarmDeep)
                        }
                        Row(verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.heightIn(min = 48.dp).clickable(enabled = punches.isNotEmpty(),
                                onClickLabel = if (expanded) "收起原始打卡" else "查看原始打卡") { expanded = !expanded }) {
                            Text("${DayCounting.formatDays(day.weight)} 天", fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold, color = Td.AccentDeep,
                                modifier = Modifier.clip(RoundedCornerShape(999.dp)).background(Td.AccentSoft)
                                    .padding(horizontal = 10.dp, vertical = 5.dp))
                            if (punches.isNotEmpty()) Icon(painterResource(R.drawable.ic_chev_down),
                                if (expanded) "收起" else "展开", Modifier.size(16.dp).rotate(if (expanded) 180f else 0f), tint = Td.Muted)
                        }
                    }
                    if (expanded) {
                        Text("原始打卡  " + punches.joinToString(" · ") { "${Fmt.clock(it)} ${it.cityName}" },
                            fontSize = 13.sp, color = Td.Muted, modifier = Modifier.padding(top = 8.dp))
                    }
                }
            }
        }
    }
}

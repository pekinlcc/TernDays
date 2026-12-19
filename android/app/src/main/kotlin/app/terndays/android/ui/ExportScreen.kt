package app.terndays.android.ui

import android.content.Context
import android.content.Intent
import android.widget.Toast
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import app.terndays.android.R
import app.terndays.core.DayCounting
import app.terndays.core.Exporter
import app.terndays.core.Slot
import app.terndays.core.Thresholds
import java.io.File
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun ExportScreen(initialYear: Int, onBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var year by rememberSaveable { mutableIntStateOf(initialYear) }
    var useXlsx by rememberSaveable { mutableStateOf(true) }
    var incSummary by rememberSaveable { mutableStateOf(true) }
    var incDaily by rememberSaveable { mutableStateOf(true) }
    var incStays by rememberSaveable { mutableStateOf(false) }
    // 导出范围:按自然年 / 最近 180 天(滚动) / 自定义区间
    var mode by rememberSaveable { mutableStateOf(RangeMode.YEAR) }
    val today = LocalDate.now()
    var customFrom by rememberSaveable { mutableStateOf(today.withDayOfYear(1)) }
    var customTo by rememberSaveable { mutableStateOf(today) }
    var picking by remember { mutableStateOf<String?>(null) }
    // 不能用 rememberSaveable:旋转屏幕会把「正在生成」状态复活,按钮永久卡死
    var busy by remember { mutableStateOf(false) }

    // 与首页同一读取入口:打卡 / 更正后(DataBus)预览与导出内容自动跟上
    val yearLoad = rememberYearData(year)
    val range: Pair<LocalDate, LocalDate>? = when (mode) {
        RangeMode.YEAR -> null
        RangeMode.ROLLING -> Thresholds.range(Thresholds.Window.ROLLING_180, today)
        RangeMode.CUSTOM -> customFrom to customTo
    }
    val rangeLoad = rememberRangeData(range)
    val load = if (mode == RangeMode.YEAR) yearLoad else rangeLoad
    val data = load.data
    // 没选任何内容、数据还没读到时按钮置灰,文案说清原因
    val canExport = !busy && data != null && (incSummary || incDaily || incStays)

    Column(Modifier.fillMaxSize().background(Td.Bg).statusBarsPadding().padding(horizontal = 20.dp)) {
        Spacer(Modifier.height(10.dp))
        ScreenHeader("导出数据", onBack)
        Spacer(Modifier.height(12.dp))

        LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp), modifier = Modifier.weight(1f)) {
            if (load.failed) item { LoadErrorCard(load.retry) }
            item { SectionLabel("导出范围") }
            item {
                Row(Modifier.selectableGroup(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ScopeChip("按年", mode == RangeMode.YEAR) { mode = RangeMode.YEAR }
                    ScopeChip("最近 180 天", mode == RangeMode.ROLLING) { mode = RangeMode.ROLLING }
                    ScopeChip("自定义", mode == RangeMode.CUSTOM) { mode = RangeMode.CUSTOM }
                }
            }
            if (mode == RangeMode.CUSTOM) {
                item {
                    TdCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(horizontal = 16.dp)) {
                            DateRow("开始", customFrom) { picking = "from" }
                            HorizontalDivider(color = Td.Divider, thickness = 1.dp)
                            DateRow("结束", customTo) { picking = "to" }
                        }
                    }
                }
            }
            if (mode == RangeMode.ROLLING) {
                item {
                    val (f, t) = Thresholds.range(Thresholds.Window.ROLLING_180, today)
                    Text(
                        "${f} 至 ${t}（含今天，共 180 天）", fontSize = 12.sp, color = Td.Muted,
                        modifier = Modifier.padding(start = 2.dp),
                    )
                }
            }
            if (mode == RangeMode.YEAR) item {
                // 年份多了要能横向滚动,不然早期年份点不到
                Row(
                    Modifier.horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    (yearLoad.data?.years ?: listOf(year)).forEach { y ->
                        val selected = y == year
                        Row(
                            Modifier.clip(RoundedCornerShape(12.dp))
                                .background(if (selected) Td.AccentFaintBg else Td.Surface)
                                .border(
                                    if (selected) 1.5.dp else 1.dp,
                                    if (selected) Td.Accent else Td.Border,
                                    RoundedCornerShape(12.dp),
                                )
                                .clickable { year = y }
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                "$y 年", fontSize = 14.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (selected) Td.AccentDeep else Td.Muted,
                            )
                        }
                    }
                }
            }
            item { SectionLabel("文件格式") }
            item {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    FormatCard("Excel", ".xlsx · 分表：汇总 + 明细", useXlsx, Modifier.weight(1f)) { useXlsx = true }
                    FormatCard("CSV", ".csv · 通用纯文本格式", !useXlsx, Modifier.weight(1f)) { useXlsx = false }
                }
            }
            item { SectionLabel("导出内容") }
            item {
                TdCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(horizontal = 16.dp)) {
                        CheckRow("城市汇总", "每个城市的累计天数", incSummary) { incSummary = it }
                        HorizontalDivider(color = Td.Divider, thickness = 1.dp)
                        CheckRow("每日明细", "每天早 / 晚打卡的时间、城市、时区与计天结果", incDaily) { incDaily = it }
                        HorizontalDivider(color = Td.Divider, thickness = 1.dp)
                        CheckRow("行程段", "同城连续的日子合成一段：城市、起止日期、天数", incStays) { incStays = it }
                    }
                }
            }
            item {
                // 有任何内容的日子都能预览:首装当天只有首点、纯手动补记的日子此前被滤掉,
                // 导出页会完全没有预览
                val rows = data?.takeIf { incDaily }?.let { Exporter.dailyRows(it.stats, it.punches) }
                    ?.filter { it.attribution.shares.isNotEmpty() || it.attribution.awaiting.isNotEmpty() }
                    ?.takeLast(3)
                if (!rows.isNullOrEmpty()) {
                    TdCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text("预览 · 每日明细", fontSize = 12.sp, color = Td.Faint)
                            PreviewRow(listOf("日期", "早7点", "晚5点", "计入"), header = true)
                            rows.forEach { r ->
                                val (am, pm) = DayCounting.halfSamples(r.morning, r.evening, r.extra, emptyList())
                                PreviewRow(
                                    listOf(
                                        "%02d-%02d".format(r.date.monthValue, r.date.dayOfMonth),
                                        if (Slot.MORNING in r.attribution.awaiting) "待确认" else am?.cityName ?: "–",
                                        if (Slot.EVENING in r.attribution.awaiting) "待确认" else pm?.cityName ?: "–",
                                        r.attribution.shares.joinToString("\n") {
                                            it.cityName + (if (it.weight >= 1.0) " +1" else " +0.5")
                                        }.ifEmpty { "待确认" },
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }

        Column(Modifier.padding(vertical = 10.dp).navigationBarsPadding()) {
            Box(
                Modifier.fillMaxWidth().height(52.dp).clip(RoundedCornerShape(14.dp))
                    .background(if (canExport) Td.Accent else Td.Faint)
                    .clickable(enabled = canExport) {
                        val snapshot = data ?: return@clickable
                        busy = true
                        scope.launch {
                            try {
                                // 导出的就是页面上预览的这一份,不再另读一次
                                shareExport(context, snapshot, mode != RangeMode.YEAR, useXlsx, incSummary, incDaily, incStays)
                            } catch (e: Exception) {
                                Toast.makeText(context, "导出失败：${e.message}", Toast.LENGTH_LONG).show()
                            } finally {
                                busy = false
                            }
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(painterResource(R.drawable.ic_share), null, Modifier.size(18.dp), tint = Td.OnAccent)
                    Spacer(Modifier.width(8.dp))
                    Text(
                        when {
                            busy -> "正在生成…"
                            !incSummary && !incDaily && !incStays -> "请至少选择一项导出内容"
                            data == null -> "正在读取…"
                            else -> "生成文件并分享"
                        },
                        fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = Td.OnAccent,
                    )
                }
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "通过系统分享面板保存到手机或发送给其他 App\n文件在本机生成，不经过网络",
                fontSize = 11.sp, color = Td.Faint, textAlign = TextAlign.Center, lineHeight = 17.sp,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    picking?.let { which ->
        DatePick(initial = if (which == "from") customFrom else customTo, max = today, onDismiss = { picking = null }) { d ->
            picking = null
            if (which == "from") {
                customFrom = d
                if (customTo.isBefore(d)) customTo = d
            } else {
                customTo = d
                if (customFrom.isAfter(d)) customFrom = d
            }
        }
    }
}

@Composable
private fun SectionLabel(text: String) {
    Text(
        text, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = Td.Muted,
        modifier = Modifier.padding(start = 2.dp, top = 4.dp),
    )
}

@Composable
private fun FormatCard(title: String, sub: String, selected: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(14.dp)
    Box(
        modifier.clip(shape)
            .background(if (selected) Td.AccentFaintBg else Td.Surface)
            .border(if (selected) 1.5.dp else 1.dp, if (selected) Td.Accent else Td.Border, shape)
            .clickable(onClick = onClick)
            .padding(14.dp),
    ) {
        Column(verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Text(
                title, fontSize = 15.sp, fontWeight = FontWeight.Bold,
                color = if (selected) Td.AccentDeep else Td.Ink,
            )
            Text(sub, fontSize = 11.sp, color = if (selected) Td.Muted else Td.Faint)
        }
        if (selected) {
            Box(
                Modifier.align(Alignment.TopEnd).size(18.dp).clip(RoundedCornerShape(9.dp)).background(Td.Accent),
                contentAlignment = Alignment.Center,
            ) {
                Icon(painterResource(R.drawable.ic_check), null, Modifier.size(11.dp), tint = Td.OnAccent)
            }
        }
    }
}

@Composable
private fun CheckRow(title: String, sub: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth()
            .toggleable(value = checked, role = Role.Checkbox, onValueChange = onChange)
            .padding(vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.size(20.dp).clip(RoundedCornerShape(6.dp))
                .background(if (checked) Td.Accent else Td.Surface)
                .border(if (checked) 0.dp else 1.5.dp, if (checked) Td.Accent else Td.Border, RoundedCornerShape(6.dp)),
            contentAlignment = Alignment.Center,
        ) {
            if (checked) Icon(painterResource(R.drawable.ic_check), null, Modifier.size(12.dp), tint = Td.OnAccent)
        }
        Spacer(Modifier.width(12.dp))
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Td.Ink)
            Text(sub, fontSize = 12.sp, color = Td.Muted)
        }
    }
}

@Composable
private fun PreviewRow(cells: List<String>, header: Boolean = false) {
    Row {
        cells.forEachIndexed { i, c ->
            Text(
                c, fontSize = 11.sp, fontFamily = FontFamily.Monospace,
                color = if (header) Td.Faint else Td.Ink,
                modifier = Modifier.weight(if (i == 3) 1.4f else 1f),
                softWrap = true,
            )
        }
    }
}

private enum class RangeMode { YEAR, ROLLING, CUSTOM }

private suspend fun shareExport(
    context: Context,
    data: YearData,
    isRange: Boolean,
    useXlsx: Boolean,
    incSummary: Boolean,
    incDaily: Boolean,
    incStays: Boolean,
) {
    val name = if (isRange) "${data.stats.firstDate}至${data.stats.lastDate}" else data.stats.year.toString()
    val uri = withContext(Dispatchers.IO) {
        val now = java.time.LocalDateTime.now()
        val dir = File(context.cacheDir, "exports").apply { mkdirs() }
        val file: File
        if (useXlsx) {
            file = File(dir, "TernDays-$name.xlsx")
            file.writeBytes(Exporter.exportXlsx(data.stats, data.punches, incSummary, incDaily, now, incStays))
        } else {
            file = File(dir, "TernDays-$name.csv")
            file.writeText(Exporter.exportCsv(data.stats, data.punches, incSummary, incDaily, now, incStays))
        }
        FileProvider.getUriForFile(context, context.packageName + ".files", file)
    }
    val mime = if (useXlsx) {
        "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"
    } else {
        "text/csv"
    }
    val send = Intent(Intent.ACTION_SEND)
        .setType(mime)
        .putExtra(Intent.EXTRA_STREAM, uri)
        .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    context.startActivity(Intent.createChooser(send, "导出 TernDays 数据"))
}

package app.terndays.android.ui

import android.content.Context
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.terndays.android.DataBus
import app.terndays.android.db.PunchDb
import app.terndays.core.DayCounting
import app.terndays.core.DayOverride
import app.terndays.core.Punch
import app.terndays.core.PendingPunch
import app.terndays.core.YearStats
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalTime

data class YearData(
    val stats: YearStats,
    val punches: List<Punch>,
    val overrides: List<DayOverride>,
    val years: List<Int>,
    val reviews: List<PendingPunch>,
)

suspend fun loadYearData(context: Context, year: Int): YearData = withContext(Dispatchers.IO) {
    val db = PunchDb.get(context)
    val punches = db.punchesForYear(year)
    val overrides = db.overridesForYear(year)
    val reviews = db.reviews()
    // nowHour:今天还没打完的半天不算漏记,单点先按 0.5 天计
    // (导出走的是同一份统计,所以导出里的今天也是 0.5,并在备注里标「今天进行中」)
    // earliestRecordDate:跨年后 1 月初的漏记要靠全库最早记录才认得出来
    val stats = DayCounting.computeYearStats(
        year, LocalDate.now(), punches, overrides,
        nowHour = LocalTime.now().hour,
        earliestRecordDate = db.earliestRecordDate(),
        reviews = reviews,
    )
    YearData(stats, punches, overrides, db.yearsWithData(LocalDate.now().year), reviews)
}

/**
 * 读库,把异常收成 Result——但**不吞协程取消**。
 * produceState 的 key(DataBus 版本、重试…)一变,上一轮读取就被取消。此前直接用 runCatching 包挂起调用,
 * 被取消的那一轮会把 CancellationException 当成「读取失败」写进同一个 state:打开应用时补打落库会连着
 * bump 几次,首页就闪「读取失败」;旧的一轮若比新的一轮晚收尾,还会一直停在失败卡片上直到点重试。
 */
suspend fun <T> loadCatching(block: suspend () -> T): Result<T> = try {
    Result.success(block())
} catch (e: CancellationException) {
    throw e
} catch (e: Throwable) {
    Result.failure(e)
}

/**
 * 一年数据的读取状态。data == null && !failed 是加载中。
 * 读库异常(存储损坏、磁盘满…)此前会直接抛到协程里把应用带崩;现在变成可重试的错误态。
 */
class YearDataState(val data: YearData?, val failed: Boolean, val retry: () -> Unit)

/** 四个页面共用的读取入口:数据变更(DataBus)、重试、调用方给的 keys 都会触发重读。 */
@Composable
fun rememberYearData(year: Int, vararg keys: Any?): YearDataState {
    val context = LocalContext.current
    var attempt by remember { mutableIntStateOf(0) }
    val dataVersion = DataBus.version.intValue
    val result by produceState<Result<YearData>?>(null, year, dataVersion, attempt, *keys) {
        value = loadCatching { loadYearData(context, year) }
    }
    return YearDataState(
        data = result?.getOrNull()?.takeIf { it.stats.year == year },
        failed = result?.isFailure == true,
        retry = { attempt++ },
    )
}

/** 读取失败的卡片:说明 + 重试。 */
@Composable
fun LoadErrorCard(onRetry: () -> Unit) {
    TdCard(Modifier.fillMaxWidth()) {
        Row(
            Modifier.clickable(role = Role.Button, onClick = onRetry)
                .heightIn(min = 48.dp).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("读取失败", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Td.WarmDeep)
            Spacer(Modifier.weight(1f))
            Text("重试", fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = Td.AccentDeep)
        }
    }
}

/** 任意区间(最近 180 天、自定义区间)的数据,口径与年度统计相同(:core computeRangeStats)。 */
suspend fun loadRangeData(context: Context, from: LocalDate, to: LocalDate): YearData = withContext(Dispatchers.IO) {
    val db = PunchDb.get(context)
    val punches = db.allPunches().filter { !it.localDate.isBefore(from) && !it.localDate.isAfter(to) }
    val overrides = db.allOverrides().filter { !it.localDate.isBefore(from) && !it.localDate.isAfter(to) }
    val reviews = db.reviews()
    val today = LocalDate.now()
    val stats = DayCounting.computeRangeStats(
        from, minOf(to, today), today, punches, overrides,
        nowHour = LocalTime.now().hour,
        earliestRecordDate = db.earliestRecordDate(),
        reviews = reviews,
    )
    YearData(stats, punches, overrides, db.yearsWithData(today.year), reviews)
}

/** range 为 null 时不读库(调用方此时用的是按年的数据)。 */
@Composable
fun rememberRangeData(range: Pair<LocalDate, LocalDate>?): YearDataState {
    val context = LocalContext.current
    var attempt by remember { mutableIntStateOf(0) }
    val dataVersion = DataBus.version.intValue
    var result by remember(range) { mutableStateOf<Result<YearData>?>(null) }
    LaunchedEffect(range, dataVersion, attempt) {
        val r = range ?: return@LaunchedEffect
        result = loadCatching { loadRangeData(context, r.first, r.second) }
    }
    return YearDataState(result?.getOrNull(), result?.isFailure == true, retry = { attempt++ })
}

package app.terndays.android.ui

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import app.terndays.android.Prefs
import app.terndays.android.geo.Cities
import app.terndays.android.punch.PunchScheduler
import app.terndays.android.punch.PunchService
import app.terndays.android.punch.ThresholdAlerts
import app.terndays.android.widget.TernDaysWidgetProvider

class MainActivity : ComponentActivity() {
    private val widget = mutableStateOf<Uri?>(null)

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        widget.value = intent.data
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (savedInstanceState == null) widget.value = intent.data
        setContent {
            TernDaysTheme {
                AppRoot(widget.value) { widget.value = null }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (Prefs.onboardingDone(this)) {
            PunchScheduler.scheduleNext(this)
            PunchService.maybeBackfill(this, fromForeground = true)
            // 改了系统字号 / 时区后回到应用,小组件按新条件重排(行数阈值随字号变)
            TernDaysWidgetProvider.updateAll(this)
            // 手动补记 / 恢复备份之后也要检查阈值(打卡落库时另有一次)
            val app = applicationContext
            Thread { runCatching { ThresholdAlerts.check(app) } }.apply { isDaemon = true }.start()
            Cities.reResolveHistoryIfNeeded(this) { changed ->
                runOnUiThread {
                    Toast.makeText(this, "城市库已更新，自动修正了 $changed 条历史记录", Toast.LENGTH_LONG).show()
                }
            }
        }
    }
}

@Composable
private fun AppRoot(widget: Uri?, consumed: () -> Unit) {
    val nav = rememberNavController()
    val context = androidx.compose.ui.platform.LocalContext.current
    val start = if (Prefs.onboardingDone(context)) "home" else "onboarding"

    Box(Modifier.fillMaxSize()) {
    NavHost(
        navController = nav,
        startDestination = start,
        modifier = Modifier.fillMaxSize().background(Td.Bg),
    ) {
        composable("onboarding") {
            OnboardingScreen(
                onDone = {
                    Prefs.setOnboardingDone(context)
                    TernDaysWidgetProvider.updateAll(context)
                    PunchScheduler.scheduleNext(context)
                    PunchService.maybeBackfill(context, fromForeground = true)
                    nav.navigate("home") { popUpTo("onboarding") { inclusive = true } }
                },
            )
        }
        composable("home") {
            HomeScreen(
                onOpenCity = { key, year -> nav.navigate("city/${Uri.encode(key)}/$year") },
                onExport = { year -> nav.navigate("export/$year") },
                onSettings = { nav.navigate("settings") },
                onBackfill = { year -> nav.navigate("settings?year=$year&backfill=true") },
            )
        }
        composable(
            "city/{key}/{year}",
            arguments = listOf(
                navArgument("key") { type = NavType.StringType },
                navArgument("year") { type = NavType.IntType },
            ),
        ) { entry ->
            // Navigation 取参时已做过一次 URI 解码,这里不能再 decode(含 % 的 key 会失真)
            CityDetailScreen(
                cityKey = entry.arguments!!.getString("key")!!,
                year = entry.arguments!!.getInt("year"),
                onBack = { nav.popBackStack() },
            )
        }
        composable(
            "export/{year}",
            arguments = listOf(navArgument("year") { type = NavType.IntType }),
        ) { entry ->
            ExportScreen(
                initialYear = entry.arguments!!.getInt("year"),
                onBack = { nav.popBackStack() },
            )
        }
        composable(
            "settings?year={year}&backfill={backfill}",
            arguments = listOf(
                navArgument("year") { type = NavType.IntType; defaultValue = -1 },
                navArgument("backfill") { type = NavType.BoolType; defaultValue = false },
            ),
        ) { entry ->
            SettingsScreen(
                initialYear = entry.arguments?.getInt("year")?.takeIf { it > 0 },
                openBackfill = entry.arguments?.getBoolean("backfill") == true,
                onBack = { nav.popBackStack() },
                onMigrate = { nav.navigate("migrate") },
            )
        }
        composable("migrate") {
            MigrateSendScreen(onBack = { nav.popBackStack() })
        }
    }
    // 更正 / 补记 / 备份等操作的轻提示与「撤销」,浮在所有页面之上
    UndoHost(Modifier.align(Alignment.BottomCenter))
    }
    LaunchedEffect(widget) {
        if (widget == null) return@LaunchedEffect
        consumed()
        if (widget.scheme != "terndays" || widget.host != "widget" || !Prefs.onboardingDone(context)) return@LaunchedEffect
        val year = widget.pathSegments.firstOrNull()?.toIntOrNull()?.takeIf { it in 1900..9999 } ?: return@LaunchedEffect
        val key = widget.pathSegments.getOrNull(1)
        nav.navigate("home") { popUpTo("home") { inclusive = true } }
        if (!key.isNullOrBlank()) nav.navigate("city/${Uri.encode(key)}/$year")
    }
}

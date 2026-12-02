package com.example.carwithin

import android.Manifest
import android.app.Activity
import android.app.StatusBarManager
import android.graphics.drawable.Icon
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.widget.Toast
import android.content.pm.PackageManager
import android.content.pm.ActivityInfo
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import android.view.MotionEvent
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.runtime.remember
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.carwithin.ui.theme.CarWithinTheme
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.ArrowForward
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Build
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DateRange
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.vectorResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Slider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import kotlin.math.roundToInt
import androidx.compose.material3.TextButton
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color as UiColor
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    private var projection by mutableStateOf<ProjectionService?>(null)
    private var bound = false
    private var resumed by mutableStateOf(false)
    /** Set when the Quick Settings tile asked for a start; consumed once the service is bound. */
    private var pendingAutoStart = false
    /** 悬浮窗点全屏时置位，由 Compose 侧消费后跳到全屏横屏页。 */
    private var pendingFullscreen by mutableStateOf(false)
    /** 刚从悬浮窗授权页跳出去，回来要自动把悬浮窗打开。 */
    private var overlayPermissionAsked = false
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val service = (binder as ProjectionService.LocalBinder).service
            projection = service
            if (pendingAutoStart) startProjectionChain(service)
        }

        override fun onServiceDisconnected(name: ComponentName) {
            projection = null
        }
    }
    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (hasWifiPermission()) projection?.scan()
        else projection?.record("请授予附近 Wi-Fi 设备或精确位置权限，然后重新扫描")
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        pendingAutoStart = intent?.getBooleanExtra(EXTRA_AUTO_START, false) == true
        pendingFullscreen = intent?.getBooleanExtra(EXTRA_FULLSCREEN, false) == true
        bound = bindService(Intent(this, ProjectionService::class.java), connection, Context.BIND_AUTO_CREATE)
        setContent { CarWithinTheme { Interface() } }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(EXTRA_AUTO_START, false)) {
            pendingAutoStart = true
            projection?.let { startProjectionChain(it) }
        }
        if (intent.getBooleanExtra(EXTRA_FULLSCREEN, false)) pendingFullscreen = true
    }

    /**
     * Tile start. Identical to the in-app button: start the CarLife session first, then bring the
     * CarWith host activity forward so its listeners come up. Background services cannot launch
     * activities, so this has to happen in the foreground activity.
     */
    private fun startProjectionChain(service: ProjectionService) {
        pendingAutoStart = false
        if (service.state.value.carLifeRunning) {
            service.record("快捷磁贴：投屏已在运行（${service.appVersion()}）")
            return
        }
        startCarLifeAndHost(service, "快捷磁贴：从通知栏开始投屏")
    }

    /**
     * Start CarLife, then bring the CarWith host activity forward. Some CarWith builds only open
     * their listeners once that activity has actually resumed, so if no keyframe arrives within
     * eight seconds the entry is opened once more instead of leaving the user at 等待手机端监听.
     */
    private fun startCarLifeAndHost(service: ProjectionService, reason: String) {
        service.record(reason)
        service.startCarLife(withInstrument = true, canReconnect = hasWifiPermission())
        openCarPlus(this, service)
        lifecycleScope.launch {
            delay(8_000)
            if (service.state.value.carLifeRunning && !service.carLifeReady()) {
                service.record("8 秒仍未出画面，重新打开车联入口")
                openCarPlus(this@MainActivity, service)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        // 刚从「显示在其他应用上层」授权页回来：给了权限就把悬浮窗打开，不用再点一次开关。
        if (overlayPermissionAsked) {
            overlayPermissionAsked = false
            if (android.provider.Settings.canDrawOverlays(this)) projection?.setOverlayEnabled(true)
        }
    }

    /**
     * 悬浮窗要 SYSTEM_ALERT_WINDOW 权限。各家 ROM 的这个页面长得不一样，
     * 但都是同一个 Settings action，带 package: 的 uri 能直接落到本应用那一项。
     */
    private fun requestOverlayPermission() {
        overlayPermissionAsked = true
        Toast.makeText(this, "请允许 CarWithin 显示在其他应用上层，返回后自动打开悬浮窗", Toast.LENGTH_LONG).show()
        val uri = android.net.Uri.parse("package:$packageName")
        val direct = Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION, uri)
        try {
            startActivity(direct)
        } catch (error: Throwable) {
            try {
                startActivity(Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            } catch (ignored: Throwable) {
                Toast.makeText(this, "这台设备没有悬浮窗设置页，请到系统设置里手动授权", Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onPause() {
        resumed = false
        super.onPause()
    }

    /** The handlebar joystick may arrive as a KeyEvent, not a PXC frame. */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (projection?.onSystemKey(event) == true) return true
        return super.dispatchKeyEvent(event)
    }

    /** A joystick/hat reports direction as a MotionEvent, so record that path too. */
    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        projection?.onSystemMotion(event)
        return super.dispatchGenericMotionEvent(event)
    }

    /** Ask the system to place the projection tile in the Quick Settings panel (Android 13+). */
    private fun requestProjectionTile() {
        if (Build.VERSION.SDK_INT >= 33) {
            val manager = getSystemService(StatusBarManager::class.java)
            manager.requestAddTileService(
                ComponentName(this, ProjectionTileService::class.java),
                "CarWithin 投屏",
                Icon.createWithResource(this, R.drawable.ic_output_screen),
                mainExecutor,
            ) { result ->
                val text = if (result == StatusBarManager.TILE_ADD_REQUEST_RESULT_TILE_ADDED)
                    "已添加投屏磁贴" else "请到快捷设置编辑页手动添加 CarWithin"
                Toast.makeText(this, text, Toast.LENGTH_LONG).show()
            }
        } else {
            Toast.makeText(this, "请到快捷设置编辑页手动添加 CarWithin", Toast.LENGTH_LONG).show()
        }
    }

    private enum class Page { HOME, SETTINGS, OUTPUT, ABOUT, HISTORY, DIAGNOSTICS, CAPTURE, FULLSCREEN }

    @Composable
    private fun Interface() {
        var page by rememberSaveable { mutableStateOf(Page.HOME) }
        var outputParent by rememberSaveable { mutableStateOf(Page.HOME) }
        fun showOutput(parent: Page) {
            outputParent = parent
            page = Page.OUTPUT
        }
        fun depth(destination: Page) = when (destination) {
            Page.HOME -> 0
            Page.OUTPUT -> if (outputParent == Page.SETTINGS) 2 else 1
            Page.SETTINGS, Page.FULLSCREEN -> 1
            Page.ABOUT, Page.DIAGNOSTICS, Page.CAPTURE -> 2
            Page.HISTORY -> 3
        }
        var automatic by remember {
            mutableStateOf(getSharedPreferences("android_updates", MODE_PRIVATE).getBoolean("enabled", true))
        }
        var checking by remember { mutableStateOf(false) }
        var result by remember { mutableStateOf<UpdateResult?>(null) }
        val service = projection
        val state = service?.state?.collectAsState()?.value ?: ProjectionState()
        val idle = service != null && !state.carLifeRunning && !state.outputRunning && !state.connecting
        fun check(manual: Boolean) {
            if (checking) return
            checking = true
            lifecycleScope.launch {
                try {
                    val update = AndroidUpdates.inspect()
                    AndroidUpdates.markChecked(this@MainActivity, true)
                    val current = projection?.state?.value
                    val stillIdle = current != null && !current.carLifeRunning && !current.outputRunning && !current.connecting
                    if (manual || (resumed && stillIdle && automatic && update != null &&
                            update.build > BuildConfig.VERSION_CODE && update.minSdk <= Build.VERSION.SDK_INT)) {
                        val title = when {
                            update == null -> "尚无 Android 发布"
                            update.build <= BuildConfig.VERSION_CODE -> "已是最新版本"
                            update.minSdk > Build.VERSION.SDK_INT -> "发现更新 · 系统版本不兼容"
                            else -> "发现 Android 更新"
                        }
                        result = UpdateResult(title, update?.notes.orEmpty().ifBlank {
                            if (update == null) "公开发布后，可在这里查看版本与下载入口。" else update.release.name
                        }, update)
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    AndroidUpdates.markChecked(this@MainActivity, false)
                    if (manual) result = UpdateResult("检查更新失败", failure.message ?: "请稍后重试")
                } finally {
                    checking = false
                }
            }
        }
        LaunchedEffect(resumed, idle, automatic, checking, page) {
            if (resumed && idle && automatic && !checking && page == Page.HOME && AndroidUpdates.isDue(this@MainActivity)) {
                delay(2_000)
                check(false)
            }
        }
        fun back() {
            page = when (page) {
                Page.ABOUT, Page.DIAGNOSTICS, Page.CAPTURE -> Page.SETTINGS
                Page.HISTORY -> Page.ABOUT
                Page.OUTPUT -> outputParent
                else -> Page.HOME
            }
        }
        BackHandler(page != Page.HOME) { back() }
        // 悬浮窗的「⛶」靠 Intent 跳进来，绑定服务后这里消费掉。
        LaunchedEffect(pendingFullscreen, service) {
            if (pendingFullscreen && service != null) {
                pendingFullscreen = false
                page = Page.FULLSCREEN
            }
        }
        // 全屏页 = 横屏 + 隐藏系统栏：车机画面是 2.1:1 的长条，竖屏放着太小。
        LaunchedEffect(page) {
            val full = page == Page.FULLSCREEN
            requestedOrientation = if (full) {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            } else {
                ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            if (full) controller.hide(WindowInsetsCompat.Type.systemBars())
            else controller.show(WindowInsetsCompat.Type.systemBars())
            // 从全屏退回来，如果悬浮窗开关还开着就把它浮回去。
            if (!full) service?.restoreOverlay()
        }
        if (page == Page.FULLSCREEN && service != null) {
            Box(Modifier.fillMaxSize().background(UiColor(0xFF030819))) {
                AndroidView(
                    modifier = Modifier.align(Alignment.Center).fillMaxWidth()
                        .aspectRatio(state.width.toFloat() / state.height),
                    factory = { PreviewView(it, service) },
                )
                TextButton(onClick = { back() }, modifier = Modifier.align(Alignment.TopStart).statusBarsPadding()) {
                    Text("‹ 完成", color = UiColor.White)
                }
            }
        } else {
            Scaffold(
                containerColor = MaterialTheme.colorScheme.background,
                topBar = {
                    Box(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)
                        .statusBarsPadding().heightIn(min = 58.dp).padding(horizontal = 16.dp)) {
                        val title = when (page) {
                            Page.HOME -> "CarWithin"
                            Page.SETTINGS -> "设置"
                            Page.OUTPUT -> "仪表投屏"
                            Page.ABOUT -> "关于"
                            Page.HISTORY -> "版本记录"
                            Page.DIAGNOSTICS -> "诊断与实验"
                            Page.CAPTURE -> "极核按键采集"
                            Page.FULLSCREEN -> "CarLife"
                        }
                        Text(
                            title,
                            modifier = Modifier.align(if (page == Page.HOME) Alignment.CenterStart else Alignment.Center),
                            style = if (page == Page.HOME) MaterialTheme.typography.headlineSmall else MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                        )
                        if (page != Page.HOME && page != Page.ABOUT) {
                            IconButton(onClick = { back() }, modifier = Modifier.align(Alignment.CenterStart)) {
                                Icon(Icons.AutoMirrored.Outlined.ArrowBack, "返回", tint = MaterialTheme.colorScheme.primary)
                            }
                        }
                        if (page == Page.ABOUT) {
                            TextButton(onClick = { back() }, modifier = Modifier.align(Alignment.CenterEnd)) { Text("完成") }
                        } else if (page == Page.HOME) {
                            IconButton(onClick = { page = Page.SETTINGS }, modifier = Modifier.align(Alignment.CenterEnd)) {
                                Icon(Icons.Outlined.Settings, "设置", tint = MaterialTheme.colorScheme.primary)
                            }
                        }
                    }
                },
            ) { padding ->
                AnimatedContent(
                    targetState = page,
                    modifier = Modifier.fillMaxSize().padding(padding).clipToBounds(),
                    transitionSpec = {
                        val direction = if (depth(targetState) >= depth(initialState)) 1 else -1
                        (slideInHorizontally(tween(250, easing = FastOutSlowInEasing)) { direction * it / 5 } +
                            fadeIn(tween(200))) togetherWith
                            (slideOutHorizontally(tween(220, easing = FastOutSlowInEasing)) { -direction * it / 7 } +
                                fadeOut(tween(140)))
                    },
                    label = "CarWithin page transition",
                ) { visiblePage ->
                    Column(
                        Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(22.dp),
                    ) {
                        when (visiblePage) {
                            Page.HOME -> {
                                if (service == null) Text("正在启动投屏服务…")
                                else Home(service, state, { showOutput(Page.HOME) }, { page = Page.FULLSCREEN }, visiblePage == page)
                            }
                            Page.OUTPUT -> if (service != null) Output(service, state)
                            Page.SETTINGS -> {
                                Group("本机互联") {
                                    var linkExpanded by remember { mutableStateOf(false) }
                                    Box {
                                        Setting(Icons.Outlined.Share, Blue, "互联类型", state.linkKind.short,
                                            enabled = idle) { linkExpanded = true }
                                        DropdownMenu(linkExpanded, { linkExpanded = false }) {
                                            LinkKind.entries.forEach { kind ->
                                                DropdownMenuItem(text = { Text(kind.title) }, onClick = {
                                                    service?.selectLinkKind(kind)
                                                    linkExpanded = false
                                                })
                                            }
                                        }
                                    }
                                    Text("只决定手机这一侧用哪套 CarLife 握手、打开哪个车联入口：OPPO Car+ 是原版流程，小米 CarWith 是 4.1 握手（统计包 / 准入 / 功能表 / RSA+AES）。它与下面“仪表输出”是两个独立开关——选 OPPO 也能投我们这台极核，选 CarWith 也能投九号／台铃。",
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Setting(Icons.Outlined.Info, Indigo, "握手流程", state.linkKind.handshake,
                                        enabled = false)
                                }
                                Group("连接与画面") {
                                    Setting(Icons.Outlined.Share, Blue, "当前输出", state.model.title) { showOutput(Page.SETTINGS) }
                                    Rule()
                                    var expanded by remember { mutableStateOf(false) }
                                    Box {
                                        Setting(ImageVector.vectorResource(R.drawable.ic_frame_speed), Indigo, "画面帧率", "${state.fps} FPS",
                                            enabled = idle) { expanded = true }
                                        DropdownMenu(expanded, { expanded = false }) {
                                            listOf(20, 25, 30).forEach { fps ->
                                                DropdownMenuItem(text = { Text("$fps FPS") }, onClick = {
                                                    service?.selectFps(fps)
                                                    expanded = false
                                                })
                                            }
                                        }
                                    }
                                    Text("用于本机 CarLife 预览与九号 5 寸。选择极核 AE4i Pro+ 时以“仪表帧率”为准，其他仪表使用各自的投屏预设。",
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Rule()
                                    Setting(Icons.Outlined.Info, Indigo, "实际生效参数", "随开关实时计算")
                                    Text(service?.effectiveConfig().orEmpty(),
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    Rule()
                                    Setting(ImageVector.vectorResource(R.drawable.ic_output_screen), Indigo,
                                        "快捷设置磁贴", "一键开始 / 结束投屏") { requestProjectionTile() }
                                    Text("添加后从屏幕顶部下拉，点「开始投屏」即可在后台连接上次的仪表和 CarLife；再点一次结束。首次连接若需要 CarWith 授权，仍会打开相应界面。",
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Group("导航方式（CarWith 车机界面）") {
                                    var naviExpanded by remember { mutableStateOf(false) }
                                    Box {
                                        Setting(Icons.Outlined.Settings, Blue, "导航方式",
                                            "${state.naviMode.title} · ${state.naviMode.summary}") {
                                            naviExpanded = true
                                        }
                                        DropdownMenu(naviExpanded, { naviExpanded = false }) {
                                            NaviMode.entries.forEach { mode ->
                                                DropdownMenuItem(text = {
                                                    Text("${mode.title} · ${mode.summary}")
                                                }, onClick = {
                                                    service?.selectNaviMode(mode)
                                                    naviExpanded = false
                                                })
                                            }
                                        }
                                    }
                                    Text("这一项向 CarWith 的 CarLife 引擎声明「车机是两轮车」（NAVI_TYPE=1 / BIKE_NAVI=1），引擎侧会切到 Bike。但仪表上那张导航卡来自百度地图 HiCar 页面，它自己也读路线类型，只改 CarWith 声明还不够。\n配套的 LSPosed 模块（CarWithin 骑行模块）已挂钩百度地图 HiCarRoutePageCommand.c()，把路线类型强制改成 ride（骑行）；LSPosed 日志里能看到「强制返回 3（骑行）」。这样手机地图开始导航后再投屏，CarWith 的骑行路线页就会按骑行算路。\n模块更新后要重启作用域内的应用/服务（百度地图、CarWith 车机端、CarWith 引擎）才会生效；车型在握手时一次性声明，改完也要重开一次投屏。",
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Group("连上后自动打开地图") {
                                    var autoMapExpanded by remember { mutableStateOf(false) }
                                    Box {
                                        Setting(Icons.Outlined.Search, Blue, "自动打开百度地图",
                                            "${state.autoMap.title} · ${state.autoMap.summary}") {
                                            autoMapExpanded = true
                                        }
                                        DropdownMenu(autoMapExpanded, { autoMapExpanded = false }) {
                                            AutoMap.entries.forEach { mode ->
                                                DropdownMenuItem(text = {
                                                    Text("${mode.title} · ${mode.summary}")
                                                }, onClick = {
                                                    service?.selectAutoMap(mode)
                                                    autoMapExpanded = false
                                                })
                                            }
                                        }
                                    }
                                    Text("确认过的目标状态是：界面保持 CarWith，导航方式切到骑行。\n· 关闭（推荐）：连上后什么都不额外打开，CarWith 桌面和它自己的导航卡保持原样；骑行导航由「导航方式」那一档负责。\n· 手机端打开：只在手机上把百度地图拉到前台；百度/CarWith 会弹「打开手机端会断开车机端」，需要你手动确认，确认后车机端会停止展示。\n之前试过把手机版地图全屏起在车机屏上，结果会把 CarWith 桌面整个盖住且地图被拉伸，所以这一档已移除。",
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Group("导航（在手机上打开）") {
                                    Setting(Icons.Outlined.Search, Blue, "高德地图 · 骑行导航",
                                        "在手机上打开骑行路线规划") {
                                        openNavigation(this@MainActivity, amap = true)
                                    }
                                    Rule()
                                    Setting(Icons.Outlined.Search, Indigo, "百度地图 · 骑行导航",
                                        "在手机上打开骑行路线规划") {
                                        openNavigation(this@MainActivity, amap = false)
                                    }
                                    Text("这两项只在手机上打开高德 / 百度地图的骑行路线规划。建议流程：先在手机百度地图里选好「公司」并把方式切到「骑行 · 电动车」，点开始导航，再回来启动投屏；仪表上的 CarWith 导航页由 LSPosed 模块强制按骑行算路。CarWith 自带的「地图应用手机版」开关也能让仪表直接显示手机版地图，但那不是 CarWith 原生导航卡片。",
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                if (state.model == InstrumentModel.ZEEHO_AE4I) {
                                    Group("极核 AE4i Pro+ 输出") {
                                        Setting(Icons.Outlined.Settings, Indigo, "CarLife 画布跟随仪表",
                                            if (state.carlifeNativeCanvas) "同比例（消除黑边）" else "标准 848×480",
                                            enabled = idle, trailing = {
                                                Switch(checked = state.carlifeNativeCanvas, onCheckedChange = {
                                                    service?.selectCarlifeNativeCanvas(it)
                                                })
                                            })
                                        Text("开启后向 CarWith 申请仪表同比例画布（AE4i 为 1024×484，放大 2 倍到 2048×968 正好无黑边，负载仅 1/4）。若帧率仍低，再开下面的原生全尺寸档尝试。",
                                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Rule()
                                        Setting(Icons.Outlined.Settings, Indigo, "原生全尺寸画布",
                                            if (state.carlifeFullNative) "2048×968（高负载）" else "同比例减半（推荐）",
                                            enabled = idle && state.carlifeNativeCanvas, trailing = {
                                                Switch(checked = state.carlifeFullNative, onCheckedChange = {
                                                    service?.selectCarlifeFullNative(it)
                                                })
                                            })
                                        Text("仅在“画布跟随仪表”开启时有效。开启后直接申请 2048×968，画面最清晰但 CarWith 渲染负载大，实测可能只有 5–6 帧。",
                                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Rule()
                                        var rateExpanded by remember { mutableStateOf(false) }
                                        Box {
                                            Setting(ImageVector.vectorResource(R.drawable.ic_frame_speed), Indigo,
                                                "仪表帧率", "${state.zeehoFps} FPS", enabled = !state.outputRunning) { rateExpanded = true }
                                            DropdownMenu(rateExpanded, { rateExpanded = false }) {
                                                listOf(30, 45, 60, 25).forEach { value ->
                                                    DropdownMenuItem(text = { Text("$value FPS") }, onClick = {
                                                        service?.selectZeehoFps(value); rateExpanded = false
                                                    })
                                                }
                                            }
                                        }
                                        Text("30 是本版的最低保证帧率：手机端 CarLife 画布、手机编码、仪表逐帧拉取都按 30 走，画面里每帧都是新内容。45/60 会把帧率一起写进 CarLife 画布申请——手机若支持就真的 60 帧，若不支持，日志里 VIDEO_INIT_DONE 会回报实际协商值，不会像旧版那样直接启动失败（旧版是代码把上限写死在 30 才报错的）。",
                                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Rule()
                                        var bitrateExpanded by remember { mutableStateOf(false) }
                                        Box {
                                            Setting(Icons.Outlined.Share, Indigo, "视频码率",
                                                if (state.zeehoBitrate == 0) "自动（${(if (state.zeehoLowLoad) minOf(StreamProfile.automaticBitrate(state.zeehoFps), 12_000_000) else StreamProfile.automaticBitrate(state.zeehoFps)) / 1_000_000} Mbit/s）"
                                                else "${state.zeehoBitrate} Mbit/s", enabled = !state.outputRunning) { bitrateExpanded = true }
                                            DropdownMenu(bitrateExpanded, { bitrateExpanded = false }) {
                                                listOf(0, 12, 15, 18, 24, 30).forEach { value ->
                                                    DropdownMenuItem(text = {
                                                        Text(if (value == 0) "自动（随帧率，上限 24）" else "$value Mbit/s")
                                                    }, onClick = { service?.selectZeehoBitrate(value); bitrateExpanded = false })
                                                }
                                            }
                                        }
                                        Rule()
                                        var codecExpanded by remember { mutableStateOf(false) }
                                        Box {
                                            Setting(Icons.Outlined.Settings, Indigo, "H.264 档位",
                                                com.example.carwithin.vendor.media.AvcProfile.label(
                                                    if (state.zeehoMainProfile) com.example.carwithin.vendor.media.AvcProfile.MAIN
                                                    else com.example.carwithin.vendor.media.AvcProfile.BASELINE),
                                                enabled = !state.outputRunning) { codecExpanded = true }
                                            DropdownMenu(codecExpanded, { codecExpanded = false }) {
                                                listOf(false, true).forEach { main ->
                                                    DropdownMenuItem(text = {
                                                        Text(com.example.carwithin.vendor.media.AvcProfile.label(
                                                            if (main) com.example.carwithin.vendor.media.AvcProfile.MAIN
                                                            else com.example.carwithin.vendor.media.AvcProfile.BASELINE))
                                                    }, onClick = { service?.selectZeehoMainProfile(main); codecExpanded = false })
                                                }
                                            }
                                        }
                                        Rule()
                                        Setting(Icons.Outlined.Settings, Indigo, "低负载输出",
                                            if (state.zeehoLowLoad) "1024×484（推荐）" else "2048×968（高负载）",
                                            enabled = !state.outputRunning, trailing = {
                                                Switch(checked = state.zeehoLowLoad, onCheckedChange = {
                                                    service?.selectZeehoLowLoad(it)
                                                })
                                            })
                                        Text("低负载档让媒体协商和 H.264 编码都用 1024×484（与仪表 2048×968 同比例，放大 2 倍正好满屏）。像素量只有 1/4，帧率明显更高；关闭则回到 2048×968 原生分辨率。",
                                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Rule()
                                        Setting(Icons.Outlined.Settings, Indigo, "GPU 直出通道",
                                            if (state.zeehoDirect) "已开启（硬件解码直通编码器）" else "已关闭（位图中转）",
                                            enabled = !state.outputRunning && !state.carLifeRunning, trailing = {
                                                Switch(checked = state.zeehoDirect, onCheckedChange = {
                                                    service?.selectZeehoDirect(it)
                                                })
                                            })
                                        Text("开启后 CarLife 的 H.264 直接硬解到编码器的 Surface，GL 采样时顺便上屏，全链路不碰 CPU 像素。这是本版提帧率的关键：旧版每帧要做 YUV→int[]→Bitmap→Canvas→纹理四步，1024×484 每帧吃掉 15–25 ms，所以只有 15–25 帧。若画面异常（比如上下颠倒），把这一项关掉即可回到旧路径。",
                                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    }
                                    Group("声音与按键") {
                                        Setting(ImageVector.vectorResource(R.drawable.ic_output_screen), Indigo,
                                            "投送音频到车机端",
                                            if (state.forwardAudio) "开（手机音频 → 车机端，从${state.audioRoute.title}播出）"
                                            else "关（声音留在手机，按系统路由外放/蓝牙；不投车机端与仪表）",
                                            trailing = {
                                                Switch(checked = state.forwardAudio, onCheckedChange = {
                                                    service?.selectForwardAudio(it)
                                                })
                                            })
                                        Text("声音走三段，本应用是中间那段：\n① 手机本机音频（原生） → ② 手机模拟的 CarWith 车机端 → ③ 车机仪表。\n\n这一项只管 ①→②：开着，手机的声音交给车机端，由车机端当作自己的声音播出来（实际还是从手机的喇叭出）；连了真实仪表且它有蓝牙音频通道时，声音跟着画面一起走仪表，手机外放自动安静。\n\n关掉：模块会让 CarWith 停掉自己的音频通道（`close_carwith_audio_channel`），声音回到手机，按系统路由从外放或已连蓝牙播出——这才是真正的“手机原生发声”，音质和音量键都跟平时一样。CarWith 的音频通道是投屏开始时建的，所以改完要重新开始一次投屏。\n\n万一这台 CarWith 不认这个开关（关了还在往 MEDIA 通道送 PCM），本应用会自动补放，日志里会写明，绝不会出现两端都没声。",
                                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Rule()
                                        var routeExpanded by remember { mutableStateOf(false) }
                                        Box {
                                            Setting(Icons.Outlined.Settings, Indigo, "车机端喇叭",
                                                "${state.audioRoute.title}（${state.audioRoute.summary}）",
                                                enabled = state.forwardAudio) {
                                                routeExpanded = true
                                            }
                                            DropdownMenu(routeExpanded, { routeExpanded = false }) {
                                                AudioRoute.entries.forEach { route ->
                                                    DropdownMenuItem(text = {
                                                        Text("${route.title} · ${route.summary}")
                                                    }, onClick = {
                                                        service?.selectAudioRoute(route)
                                                        routeExpanded = false
                                                    })
                                                }
                                            }
                                        }
                                        Text("车机长在手机上，所以「车机端喇叭」实际就是手机的扬声器或已连接的蓝牙设备：\n· 跟随系统（默认）：有蓝牙音频就走蓝牙，没有就外放；\n· 手机外放：固定从手机扬声器播出；\n· 蓝牙设备：优先走已连接的蓝牙音频设备——仪表连上后，它就是仪表喇叭。\n任何档位在目标设备不在时都回退手机扬声器，绝不静音。\n\n仪表是第 ③ 层，不在这里选：它连上后作为蓝牙音频设备出现，画面和声音由「仪表投屏」一起再投一次。\n当前第 ③ 层：" + (if (state.connected) "仪表已连接，投屏时画面与声音会一起投出去" else "仪表未连接，第 ③ 层不生效"),
                                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        Rule()
                                        Setting(Icons.Outlined.PlayArrow, Indigo, "试听一声",
                                            "放 1.5 秒 440Hz，走的是媒体通道同一套音轨：听得见说明手机输出来路正常，听不见就是音量/路由/喇叭的问题") {
                                            service?.playTestTone()
                                        }
                                        Rule()
                                        var audioText by remember { mutableStateOf("") }
                                        Setting(Icons.Outlined.Refresh, Indigo, "音频状态",
                                            if (audioText.isEmpty()) "查看当前声音走哪条路" else "重新读取") {
                                            audioText = service?.audioSnapshot().orEmpty()
                                        }
                                        if (audioText.isNotEmpty()) {
                                            Text(audioText, modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                                style = MaterialTheme.typography.bodySmall,
                                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        }
                                        Rule()
                                        Text("按键映射（实验）：摇杆按键可能以 Android 系统按键到达手机。先在“极核按键采集”里按一遍，导出后把 keycode 发回；映射只在手机端合成 CarLife 触控，不向仪表发指令。",
                                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                                        var mapping by remember { mutableStateOf(ZeehoInputBridge.load(this@MainActivity)) }
                                        ZeehoInputBridge.actions().forEach { action ->
                                            var keyExpanded by remember { mutableStateOf(false) }
                                            val bound = mapping.entries.firstOrNull { it.value == action }?.key ?: 0
                                            Box {
                                                Setting(Icons.Outlined.Settings, Indigo,
                                                    ZeehoInputBridge.actionName(action),
                                                    if (bound == 0) "未映射" else "按键码 $bound") { keyExpanded = true }
                                                DropdownMenu(keyExpanded, { keyExpanded = false }) {
                                                    val candidates = (listOf(4, 19, 20, 21, 22, 23, 24, 25, 66, 82,
                                                        85, 86, 87, 127) + (0..32)).distinct().sorted()
                                                    candidates.forEach { candidate ->
                                                        DropdownMenuItem(text = {
                                                            Text(if (candidate == 0) "未映射"
                                                            else "$candidate ${KeyEvent.keyCodeToString(candidate)}")
                                                        }, onClick = {
                                                            val next = LinkedHashMap(mapping)
                                                            next.entries.removeIf { it.value == action }
                                                            if (candidate > 0) next[candidate] = action
                                                            ZeehoInputBridge.save(this@MainActivity, next)
                                                            mapping = next
                                                            keyExpanded = false
                                                        })
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                Group("媒体播放控制（非 root）") {
                                    Setting(Icons.AutoMirrored.Outlined.ArrowBack, Indigo,
                                        "上一首", "发送媒体键给当前播放器") {
                                        service?.mediaPrevious()
                                    }
                                    Rule()
                                    Setting(Icons.Outlined.PlayArrow, Blue,
                                        "播放 / 暂停", "发送媒体键给当前播放器") {
                                        service?.mediaPlayPause()
                                    }
                                    Rule()
                                    Setting(Icons.AutoMirrored.Outlined.ArrowForward, Indigo,
                                        "下一首", "发送媒体键给当前播放器") {
                                        service?.mediaNext()
                                    }
                                    Text("这里控制的是手机上的媒体播放器（QQ 音乐、网易云、抖音等），不需要 root，也不依赖 CarWith 是否连接。车把上的键如果能以系统媒体键到达，会自动转交给当前播放器；如果只能从 PXC 帧里读出按键码，就在上面把对应动作绑定到「上一首 / 播放暂停 / 下一首」。",
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                                Group("更新") {
                                    Setting(Icons.Outlined.Refresh, Blue, "自动检查更新", trailing = {
                                        Switch(automatic, onCheckedChange = {
                                            automatic = it
                                            getSharedPreferences("android_updates", MODE_PRIVATE).edit()
                                                .putBoolean("enabled", it).apply()
                                        })
                                    })
                                }
                                Group("项目与支持") {
                                    Setting(Icons.Outlined.Share, Blue, "原作者仓库", "xmz28/CarWithin · 上游", external = true) {
                                        open(AndroidUpdates.REPO)
                                    }
                                    Rule()
                                    Setting(Icons.Outlined.Share, Indigo, "我的仓库", "littleming1025/CarWithin · 本适配", external = true) {
                                        open(AndroidUpdates.FORK)
                                    }
                                    Rule()
                                    Setting(Icons.Outlined.Build, Indigo, "诊断与实验") { page = Page.DIAGNOSTICS }
                                    Rule()
                                    if (state.model == InstrumentModel.ZEEHO_AE4I) {
                                        Setting(ImageVector.vectorResource(R.drawable.ic_output_screen), Indigo, "极核按键采集") { page = Page.CAPTURE }
                                    }
                                    Rule()
                                    Setting(Icons.Outlined.Info, Blue, "关于", BuildConfig.VERSION_NAME) { page = Page.ABOUT }
                                }
                            }
                            Page.ABOUT -> {
                                Group {
                                    Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                                        ) {
                                            Image(painterResource(R.drawable.carwithin_ios_icon), null,
                                                Modifier.size(60.dp).clip(RoundedCornerShape(16.dp)))
                                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                                Text("CarWithin", style = MaterialTheme.typography.titleLarge,
                                                    fontWeight = FontWeight.Bold)
                                                Text("Android ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）",
                                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                    style = MaterialTheme.typography.bodyMedium)
                                            }
                                        }
                                        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .65f))
                                        Text("在安卓手机上运行本机 CarLife，并把画面投送到兼容仪表。",
                                            style = MaterialTheme.typography.bodyMedium)
                                    }
                                }
                                Group("项目") {
                                    Setting(Icons.Outlined.Share, Indigo, "原作者仓库", "xmz28/CarWithin · 上游", external = true) {
                                        open(AndroidUpdates.REPO)
                                    }
                                    Rule()
                                    Setting(Icons.Outlined.Share, Blue, "我的仓库", "littleming1025/CarWithin · 本适配", external = true) {
                                        open(AndroidUpdates.FORK)
                                    }
                                    Rule()
                                    Setting(Icons.Outlined.Info, Indigo, "第三方许可") {
                                        val text = listOf("CarNine-NOTICE.txt", "KCP-LICENSE.txt").joinToString("\n\n") { file ->
                                            assets.open("licenses/$file").bufferedReader().use { it.readText() }
                                        }
                                        result = UpdateResult("第三方许可", text, url = "https://github.com/xiaolu5hao/CarNine-Ninebot/blob/main/LICENSE")
                                    }
                                }
                                Group("更新") {
                                    Setting(Icons.Outlined.Refresh, Blue, "检查更新", if (checking) "正在检查" else null,
                                        enabled = !checking) { check(true) }
                                    Rule()
                                    Setting(Icons.Outlined.DateRange, Indigo, "版本记录") { page = Page.HISTORY }
                                }
                                Text("Copyright © 2026 xmz28 · 本适配 fork：littleming1025/CarWithin", Modifier.padding(horizontal = 8.dp),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                            Page.HISTORY -> History { release ->
                                result = UpdateResult(release.name, release.notes.ifBlank { release.tag }, url = release.url)
                            }
                            Page.DIAGNOSTICS -> {
                                Group("CarLife") {
                                    Setting(Icons.AutoMirrored.Outlined.ArrowForward, Blue, "仅连接 CarLife", enabled = !state.carLifeRunning && service != null) {
                                        service?.startCarLife()
                                    }
                                }
                                Group("连接日志") {
                                    val context = LocalContext.current
                                    Button(onClick = {
                                        val text = service?.exportLogs().orEmpty()
                                        val clipboard = context.getSystemService(ClipboardManager::class.java)
                                        clipboard.setPrimaryClip(ClipData.newPlainText("CarWithin 连接日志", text))
                                        Toast.makeText(context, "日志已复制（${text.length} 字）", Toast.LENGTH_SHORT).show()
                                    }, modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp)) {
                                        Text("复制全部日志")
                                    }
                                    Text("最新 80 条，重复行自动合并，复制上限 9000 字，可直接粘贴发送。",
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                                    if (state.logs.isEmpty()) Text("暂无日志", Modifier.padding(16.dp))
                                    else state.logs.forEach { Text(it, Modifier.padding(horizontal = 16.dp, vertical = 7.dp),
                                        style = MaterialTheme.typography.bodySmall) }
                                }
                            }
                            Page.CAPTURE -> if (service != null) KeyCapture(service, state)
                            Page.FULLSCREEN -> Unit
                        }
                    }
                }
            }
        }
        result?.let { detail ->
            AlertDialog(
                onDismissRequest = { result = null },
                title = { Text(detail.title) },
                text = {
                    Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        detail.update?.let { Text("Android ${it.version}（${it.build}）", fontWeight = FontWeight.Bold) }
                        Text(detail.message)
                    }
                },
                confirmButton = {
                    val update = detail.update
                    when {
                        update != null && update.build > BuildConfig.VERSION_CODE && update.minSdk <= Build.VERSION.SDK_INT ->
                            TextButton(onClick = { result = null; open(update.download) }) { Text("下载 APK") }
                        update != null -> TextButton(onClick = { result = null; open(update.release.url) }) { Text("发布详情") }
                        detail.url != null -> TextButton(onClick = { result = null; open(detail.url) }) { Text("打开链接") }
                        else -> TextButton(onClick = { result = null }) { Text("完成") }
                    }
                },
                dismissButton = if (detail.update != null || detail.url != null) {
                    { TextButton(onClick = { result = null }) { Text("关闭") } }
                } else null,
            )
        }
    }

    private data class UpdateResult(
        val title: String,
        val message: String,
        val update: AndroidUpdates.Update? = null,
        val url: String? = null,
    )

    @Composable
    private fun History(show: (AndroidUpdates.Release) -> Unit) {
        var items by remember { mutableStateOf<List<AndroidUpdates.Release>?>(null) }
        var failed by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            try {
                items = AndroidUpdates.history()
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed = true
            }
        }
        Group {
            when {
                failed -> Text("加载失败，请稍后重试", Modifier.padding(16.dp))
                items == null -> Text("正在读取 Android 发布…", Modifier.padding(16.dp))
                items.orEmpty().isEmpty() -> Text("暂无 Android 发布记录", Modifier.padding(16.dp))
                else -> items.orEmpty().forEachIndexed { index, release ->
                    if (index > 0) Rule()
                    Setting(Icons.Outlined.DateRange, Blue, release.name) { show(release) }
                }
            }
            Rule()
            Setting(Icons.Outlined.Share, Indigo, "在 GitHub 查看", external = true) { open(AndroidUpdates.REPO + "/releases") }
        }
    }

    @Composable
    private fun KeyCapture(service: ProjectionService, state: ProjectionState) {
        val capture by ZeehoKeyCapture.state.collectAsState()
        val context = LocalContext.current
        Group {
            Text("连上极核 AE4i 仪表并开始投屏后，依次点各个按键、按下车把上对应的键。记录会一直累积（切换按键不会清空），采完点“导出并复制”。下面“入站帧普查”显示仪表实际发来的每一类命令，按键若走 PXC 一定会在那里冒出来。",
                Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("当前状态：${if (state.connected) "仪表已连接" else "仪表未连接"} · ${if (state.outputRunning) "投屏进行中" else "投屏未开始"} · 原始帧钩子已见 ${service.rawFrameCount()} 帧 · 摇杆 MotionEvent ${capture.motions} 个",
                Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("按键到达：应用窗口 ${capture.activityKeys} 次 · 无障碍 ${capture.accessibilityKeys} 次" +
                if (capture.recentKeys.isEmpty()) "" else " · 最近 ${capture.recentKeys.first().substringAfter(' ')}",
                Modifier.padding(horizontal = 16.dp, vertical = 4.dp), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Group("全屏按键监听（推荐）") {
            Setting(Icons.Outlined.Settings, Blue, "进入全屏监听页", "占住前台并阻止息屏") {
                startActivity(Intent(this@MainActivity, KeyCaptureActivity::class.java))
            }
            Text("仪表是蓝牙 HID 键盘（清单里 #170 ZEEHO-039419）。按键只会送到当前前台窗口，CarWith 投屏页常把焦点抢走，所以在本页按车把键可能一个都收不到。全屏监听页会一直留在前台、拦下所有按键，页内点选按键再按车把即可。若这一页的计数也是 0，说明按键被 CarWith 独占读取，应用层无法截获。",
                Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        val accessibility = if (resumed) service.accessibilityCaptureEnabled() else false
        val accessibilityLive = ZeehoKeyAccessibilityService.connected
        Group("全局按键采集（可选）") {
            Setting(Icons.Outlined.Settings, if (accessibility) Blue else Indigo,
                "无障碍按键监听",
                when {
                    accessibilityLive -> "已启用并在运行"
                    accessibility -> "已开启但服务未连接 · 点此重开"
                    else -> "未启用 · 点此开启"
                }) {
                startActivity(Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS))
            }
            Text("Activity 只能收到本应用窗口聚焦时的按键。若车把按键没有出现在下面的“系统按键”分组，开启这项后即使 CarWith 在前台也能捕获 keycode；采集期间会拦截按键，避免返回键退出或断开投屏。只记录按键，不读取屏幕内容，采集完可在系统设置关闭。",
                Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        var deviceTick by remember { mutableStateOf(0) }
        val inventory = remember(deviceTick) { InputInventory.describe() }
        val pads = remember(deviceTick) { InputInventory.pads().size }
        val remotes = remember(deviceTick) { InputInventory.remoteKeyboards().size }
        Group("输入设备（诊断）") {
            Text(inventory.trimEnd(), Modifier.padding(16.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Rule()
            Setting(Icons.Outlined.Refresh, Indigo, "刷新输入设备",
                "摇杆 $pads 个 · 极核键盘 $remotes 个") { deviceTick++ }
            Text("极核仪表是作为蓝牙 HID 键盘出现在系统里的（名称含 ZEEHO，标注 ★按键候选）。它存在只说明“配对成功”，不代表按键送到我们——按键会先给当前前台窗口。若这里能看到 ZEEHO 键盘但按键计数一直是 0，请改用上面的全屏监听页再试。",
                Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        var hidText by remember { mutableStateOf("") }
        var capsText by remember { mutableStateOf("") }
        var mediaOn by remember { mutableStateOf(MediaKeys.isRunning()) }
        val hidPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
            hidText = BluetoothHid.describe(this@MainActivity)
        }
        Group("蓝牙 HID 连接状态") {
            Text(if (hidText.isEmpty()) "按键只可能走三条路：蓝牙 HID、媒体键（AVRCP/消费类 HID）、或 PXC 反控帧。入站普查已经证明 PXC 里没有按键，所以只剩前两条。这里先看仪表到底“已连接”还是只“已配对”，再看它声明了哪些键。"
                else hidText,
                Modifier.padding(16.dp), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Rule()
            Setting(Icons.Outlined.Refresh, Indigo, "读取蓝牙 HID 状态",
                if (BluetoothHid.needsPermission(this@MainActivity)) "需要授权" else "立即检查") {
                if (BluetoothHid.needsPermission(this@MainActivity))
                    hidPermission.launch(BluetoothHid.PERMISSION)
                else hidText = BluetoothHid.describe(this@MainActivity)
            }
            Rule()
            Setting(Icons.Outlined.Build, Indigo, "读取 HID 按键能力",
                if (capsText.isEmpty()) "看仪表到底声明了哪些键" else "重新读取") {
                capsText = runCatching { HidCapabilities.describe() }.getOrDefault("读取失败")
            }
            Rule()
            Setting(Icons.Outlined.PlayArrow, if (mediaOn) Blue else Indigo, "媒体键通道",
                if (mediaOn) "正在监听（媒体会话 + 音量）" else "未开启（采集时会自动开启）") {
                mediaOn = MediaKeys.toggle(this@MainActivity)
            }
        }
        if (capsText.isNotEmpty() || mediaOn) {
            Group("HID 按键能力与媒体键") {
                if (capsText.isNotEmpty()) {
                    Text(capsText, Modifier.padding(16.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (mediaOn) {
                    Rule()
                    Text("媒体键通道已开启：现在按车把上的键，若“按键到达”里的「媒体会话」变成非 0，说明仪表发的是播放/音量这类消费类按键；音量键只会在系统音量变化时被记到「音量变化」。注意：如果手机正在放音乐，媒体键会优先给播放器而不是本应用，采集时先暂停音乐。", 
                        Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Group("选择要采集的按键") {
            ZeehoKeyCapture.KEYS.forEachIndexed { index, key ->
                if (index > 0) Rule()
                val count = capture.samples.count { it.key == key }
                val armed = capture.active && capture.armedKey == key
                Setting(
                    if (armed) Icons.Outlined.CheckCircle else Icons.Outlined.Settings,
                    if (armed) Blue else Indigo,
                    key,
                    when {
                        armed && count > 0 -> "采集中 · 已收到 $count 帧"
                        armed -> "采集中 · 等待按键"
                        count > 0 -> "$count 帧"
                        else -> "点此开始采集"
                    },
                ) { service.armCapture(key) }
            }
        }
        Group("入站帧普查（实时）") {
            var tick by remember { mutableStateOf(0) }
            LaunchedEffect(Unit) {
                while (true) {
                    kotlinx.coroutines.delay(1000)
                    tick++
                }
            }
            val summary = remember(tick) { ZeehoKeyCapture.censusSummary() }
            val lines = remember(tick) { ZeehoKeyCapture.censusLines(8) }
            Text(summary, Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                style = MaterialTheme.typography.bodySmall)
            lines.forEach { line ->
                Text(line, Modifier.padding(horizontal = 16.dp, vertical = 1.dp),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Text("按车把按键时，这里若冒出新的一行、或某行计数突增，就是按键帧；全程只有 0x70000001 / 0x70000000 / 0x40 / 0x72 这四种周期性命令，则说明仪表根本没有把按键下发到手机。",
                Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        Group("采集到的帧") {
            if (capture.samples.isEmpty()) {
                Text("暂无事件帧（已过滤心跳 ${capture.ignoredHeartbeats} 个）", Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            } else {
                Text("已过滤心跳 ${capture.ignoredHeartbeats} 个", Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                capture.samples.take(40).forEach { frame ->
                    Text("+${frame.elapsedMs}ms ${frame.channel} · 0x${Integer.toHexString(frame.command)} · ${frame.length}字节",
                        Modifier.padding(horizontal = 16.dp, vertical = 2.dp), style = MaterialTheme.typography.bodySmall)
                    Text(frame.detail.ifEmpty { frame.hex }, Modifier.padding(horizontal = 16.dp, vertical = 2.dp),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (capture.samples.size > 40) Text("仅显示最近 40 帧，导出包含全部",
                    Modifier.padding(horizontal = 16.dp, vertical = 6.dp), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Button(onClick = {
                val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                val text = service.captureText()
                clipboard.setPrimaryClip(ClipData.newPlainText("极核按键采集", text))
                Toast.makeText(context, "采集数据已复制（${text.length} 字）", Toast.LENGTH_SHORT).show()
            }, modifier = Modifier.weight(1f)) { Text("导出并复制") }
            Button(onClick = { service.stopCapture() }, enabled = capture.active, modifier = Modifier.weight(1f)) { Text("停止采集") }
            Button(onClick = { service.clearCapture() }, modifier = Modifier.weight(1f)) { Text("清空") }
        }
    }

    @Composable
    private fun Home(
        service: ProjectionService, state: ProjectionState, showOutput: () -> Unit, fullScreen: () -> Unit, showLiveSurface: Boolean,
    ) {
        Group {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.weight(1f)) {
                        Text("本机 CarLife", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                        Text(service.hostLabel(), color = MaterialTheme.colorScheme.onSurfaceVariant,
                            style = MaterialTheme.typography.bodySmall)
                    }
                    if (state.carLifeRunning) TextButton(onClick = fullScreen) { Text("全屏") }
                }
                Box(
                    Modifier.fillMaxWidth().aspectRatio(state.width.toFloat() / state.height)
                        .clip(RoundedCornerShape(14.dp)).background(UiColor(0xFF080F24)),
                    contentAlignment = Alignment.Center,
                ) {
                    if (state.carLifeRunning && showLiveSurface && !state.overlayShowing) {
                        AndroidView(modifier = Modifier.fillMaxSize(), factory = { PreviewView(it, service) })
                    } else if (state.overlayShowing) {
                        // 同一时刻画面只能喂一块 Surface，悬浮窗拿着，这里就只放个提示，
                        // 免得显示一块永远不更新的黑画面。
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Image(painterResource(R.drawable.carwithin_ios_icon), null,
                                Modifier.size(46.dp).clip(RoundedCornerShape(12.dp)))
                            Text("画面在悬浮窗里", Modifier.padding(top = 10.dp),
                                style = MaterialTheme.typography.bodySmall, color = UiColor(0xFF8FA3C8))
                        }
                    } else {
                        Image(painterResource(R.drawable.carwithin_ios_icon), null,
                            Modifier.size(62.dp).clip(RoundedCornerShape(14.dp)))
                    }
                }
                Text(state.source, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Button(
                    onClick = {
                        if (state.carLifeRunning) service.stopCarLife()
                        else startCarLifeAndHost(service, "启动本机 CarLife")
                    },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp),
                    shape = RoundedCornerShape(12.dp),
                ) { Text(if (state.carLifeRunning) "停止 CarLife" else "启动本机 CarLife") }
            }
        }
        Group("悬浮窗") {
            val context = LocalContext.current
            var overlayWanted by remember { mutableStateOf(state.overlayEnabled) }
            LaunchedEffect(state.overlayEnabled) { overlayWanted = state.overlayEnabled }
            Setting(
                Icons.Outlined.Share, Blue, "悬浮窗投屏",
                if (state.overlayEnabled) {
                    "画中画形式浮在其他应用上面。画面区单指操作车机、双指等比缩放；" +
                        "按住把手条左侧的四向箭头可拖动窗口；⛶ 进全屏横屏，全屏里用返回手势退回小窗。"
                } else {
                    "把 CarLife 画面浮在其他应用上面；需要「显示在其他应用上层」权限。"
                },
                trailing = {
                    Switch(overlayWanted, onCheckedChange = { wanted ->
                        overlayWanted = wanted
                        if (!wanted) {
                            service?.setOverlayEnabled(false)
                        } else if (android.provider.Settings.canDrawOverlays(context)) {
                            service?.setOverlayEnabled(true)
                        } else {
                            overlayWanted = false
                            requestOverlayPermission()
                        }
                    })
                },
            )
            if (state.overlayEnabled) {
                Rule()
                Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("悬浮窗大小", style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                        Text("${(state.overlayScale * 100).roundToInt()}%",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Slider(
                        value = state.overlayScale,
                        onValueChange = { service?.setOverlayScale(it) },
                        valueRange = MirrorOverlay.MIN_SCALE..MirrorOverlay.MAX_SCALE,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text("等比例放大缩小；也可以在悬浮窗画面里双指捏合，或用把手条上的 − / +。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        Group("导航接续") {
            val context = LocalContext.current
            var handoff by remember { mutableStateOf(NaviHandoff.isEnabled(context)) }
            Setting(
                Icons.Outlined.PlayArrow, Indigo, "连上后接着导航",
                "CarWith 连上后只会停在巡航页。开着这个，投屏一连上就把手机上这次导航的目的地补进车机，"
                    + "车机直接从巡航切进导航（目的地由模块在百度地图里记下）。",
                trailing = {
                    Switch(handoff, onCheckedChange = {
                        handoff = it
                        NaviHandoff.setEnabled(context, it)
                    })
                },
            )
        }
        Group("输出") {
            Setting(Icons.Outlined.Share, Indigo, "当前输出", state.model.title) { showOutput() }
            if (state.carLifeRunning || state.connected || state.outputRunning) {
                Rule()
                val status = when {
                    state.outputRunning -> "仪表投屏中"
                    state.carLifeRunning -> state.output
                    else -> "仪表已连接"
                }
                Setting(ImageVector.vectorResource(R.drawable.ic_output_screen), Blue, status) { showOutput() }
            }
        }
    }

    @Composable
    private fun Output(service: ProjectionService, state: ProjectionState) {
        var showModels by remember { mutableStateOf(false) }
        Group("输出设置") {
            Box {
                Setting(Icons.Outlined.Share, Indigo, "当前输出", state.model.title,
                    enabled = !state.connected && !state.connecting) { showModels = true }
                DropdownMenu(showModels, { showModels = false }) {
                    InstrumentModel.entries.forEach { model ->
                        DropdownMenuItem(text = { Text(model.title) }, onClick = {
                            service.selectModel(model)
                            showModels = false
                        })
                    }
                }
            }
            Rule()
            Setting(Icons.Outlined.CheckCircle, Blue, state.connection)
            if (!state.connected && !state.connecting) {
                Rule()
                Setting(Icons.Outlined.Search, Blue, "扫描仪表", onClick = ::scan)
                state.peers.filter { state.model.matches(it.deviceName) }
                    .sortedBy { it.deviceName.orEmpty() }.forEach { device ->
                        Rule()
                        Setting(ImageVector.vectorResource(R.drawable.ic_output_screen), Indigo, device.deviceName.orEmpty(), device.deviceAddress.orEmpty()) {
                            service.connect(device)
                        }
                    }
            }
            if (state.connected || state.connecting) {
                Rule()
                Setting(Icons.Outlined.Close, Red, "断开仪表", onClick = service::disconnect)
            }
        }
        Group("投屏") {
            Text(state.output, Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
            Rule()
            if (state.outputRunning) {
                Setting(ImageVector.vectorResource(R.drawable.ic_stop_screen), Red, "停止仪表投屏") { service.pauseOutput() }
            } else {
                Setting(Icons.Outlined.PlayArrow, Blue, "投送 CarLife", enabled = state.connected && state.carLifeRunning) {
                    service.startOutput(false)
                }
                Rule()
                Setting(ImageVector.vectorResource(R.drawable.ic_test_grid), Orange, "动态测试图", enabled = state.connected) { service.startOutput(true) }
            }
        }
        Text("让仪表进入投屏模式，再扫描并选择对应设备。", Modifier.padding(horizontal = 8.dp),
            color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
    }

    private fun open(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, android.net.Uri.parse(url))) }
            .onFailure { android.widget.Toast.makeText(this, "找不到可打开此链接的应用", android.widget.Toast.LENGTH_SHORT).show() }
    }


    private fun hasWifiPermission(): Boolean {
        val permission = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
        else Manifest.permission.ACCESS_FINE_LOCATION
        return checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    private fun scan() {
        if (hasWifiPermission()) projection?.scan()
        else permissions.launch(
            if (Build.VERSION.SDK_INT >= 33) arrayOf(Manifest.permission.NEARBY_WIFI_DEVICES)
            else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
        )
    }

    override fun onDestroy() {
        if (bound) unbindService(connection)
        super.onDestroy()
    }

    private fun openCarPlus(activity: Activity, service: ProjectionService) {
        // 入口跟「本机互联」选择走：选 OPPO 就只找 Car+，选 CarWith 就只找 CarWith。
        CarLifeHosts.launch(activity, service.state.value.linkKind) { service.record(it) }
    }

    /**
     * Open phone-side riding navigation.
     *
     * The instrument only ever shows whatever CarWith casts, so the useful action is to prepare
     * the phone screen: launch the map app straight into bicycle routing, then the user picks
     * CarWith's mirror mode. Falls back to the app's launcher intent when the URI scheme is not
     * registered (older builds), and to the store when the app is missing.
     */
    private fun openNavigation(activity: Activity, amap: Boolean) {
        val uri = if (amap)
            "androidamap://route?sourceApplication=CarWithin&dev=1&t=3"
        else
            "baidumap://map/direction?origin=我的位置&destination=公司&mode=riding" +
                "&riding_type=1&vehicle=1&src=CarWithin"
        val pkg = if (amap) "com.autonavi.minimap" else "com.baidu.BaiduMap"
        val direct = Intent(Intent.ACTION_VIEW, android.net.Uri.parse(uri))
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val launched = runCatching { activity.startActivity(direct) }.isSuccess ||
            runCatching {
                activity.startActivity(
                    activity.packageManager.getLaunchIntentForPackage(pkg)
                        ?.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                        ?: throw IllegalStateException("not installed"),
                )
            }.isSuccess
        if (!launched) {
            runCatching {
                activity.startActivity(
                    Intent(Intent.ACTION_VIEW, android.net.Uri.parse("market://search?q=$pkg"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                )
            }
            Toast.makeText(activity, "未安装${if (amap) "高德" else "百度"}地图", Toast.LENGTH_SHORT).show()
        } else {
            Toast.makeText(activity, "已在手机上打开骑行路线；要投到仪表请把「导航方式」设为骑行",
                Toast.LENGTH_LONG).show()
        }
    }

    companion object {
        /** Quick Settings tile -> activity hand-off for a foreground-safe start. */
        const val EXTRA_AUTO_START = "com.example.carwithin.AUTO_START"
        /** 悬浮窗点 ⛶ 时用：直接进全屏横屏页。 */
        const val EXTRA_FULLSCREEN = "com.example.carwithin.FULLSCREEN"
    }
}


private val Blue = UiColor(0xFF1575D4)
private val Indigo = UiColor(0xFF5759D4)
private val Orange = UiColor(0xFFAC5314)
private val Red = UiColor(0xFFBE3854)

@Composable
private fun Group(title: String? = null, content: @Composable ColumnScope.() -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (title != null) Text(title, Modifier.padding(horizontal = 12.dp),
            style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Surface(shape = RoundedCornerShape(20.dp), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxWidth(), content = content)
        }
    }
}

@Composable
private fun Rule() = HorizontalDivider(Modifier.padding(start = 66.dp, end = 16.dp), color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = .65f))

@Composable
private fun Setting(
    icon: ImageVector, accent: UiColor, label: String, detail: String? = null,
    enabled: Boolean = true, external: Boolean = false, trailing: (@Composable () -> Unit)? = null, onClick: (() -> Unit)? = null,
) {
    val action = if (onClick == null) Modifier else Modifier.clickable(enabled = enabled, onClick = onClick)
    Row(
        Modifier.fillMaxWidth().then(action).heightIn(min = 62.dp)
            .padding(horizontal = 16.dp, vertical = 11.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        val tileColor = if (enabled) accent else accent.copy(alpha = .48f)
        Box(Modifier.size(36.dp).background(tileColor, RoundedCornerShape(10.dp)), contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = null, tint = UiColor.White, modifier = Modifier.size(22.dp))
        }
        // 标签与说明纵向堆叠：说明常常很长（例如握手流程），并排会让标签被挤成一字一行的竖排。
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            Text(label, style = MaterialTheme.typography.bodyMedium,
                color = if (enabled) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant)
            if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        if (trailing != null) trailing()
        else if (onClick != null && enabled) Icon(
            if (external) ImageVector.vectorResource(R.drawable.ic_external_link)
            else Icons.AutoMirrored.Outlined.KeyboardArrowRight,
            contentDescription = null,
            tint = if (external) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp),
        )
    }
}

private class PreviewView(context: Context, private val service: ProjectionService) :
    SurfaceView(context), SurfaceHolder.Callback {
    private var surface: android.view.Surface? = null
    private var dragging = false
    private var lastX = 0f
    private var lastY = 0f

    init {
        holder.addCallback(this)
        contentDescription = "CarLife 画面与触控区域"
    }

    override fun surfaceCreated(holder: SurfaceHolder) {
        surface = holder.surface
        service.attachPreview(holder.surface)
    }

    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit

    override fun surfaceDestroyed(holder: SurfaceHolder) {
        cancelTouch()
        surface?.let(service::detachPreview)
        surface = null
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                dragging = send(event, MotionEvent.ACTION_DOWN)
                if (dragging) parent.requestDisallowInterceptTouchEvent(true)
                return dragging
            }
            MotionEvent.ACTION_MOVE -> if (dragging) send(event, MotionEvent.ACTION_MOVE)
            MotionEvent.ACTION_UP -> {
                if (!dragging) return false
                send(event, MotionEvent.ACTION_UP)
                dragging = false
                parent.requestDisallowInterceptTouchEvent(false)
                performClick()
                return true
            }
            MotionEvent.ACTION_CANCEL -> {
                cancelTouch()
                return true
            }
        }
        return dragging
    }

    override fun performClick(): Boolean = super.performClick()

    private fun send(event: MotionEvent, action: Int): Boolean {
        if (width <= 0 || height <= 0) return false
        lastX = (event.x / width).coerceIn(0f, 1f)
        lastY = (event.y / height).coerceIn(0f, 1f)
        return service.touch(action, lastX, lastY)
    }

    private fun cancelTouch() {
        if (dragging) {
            service.touch(MotionEvent.ACTION_UP, lastX, lastY)
            parent?.requestDisallowInterceptTouchEvent(false)
            dragging = false
        }
    }
}

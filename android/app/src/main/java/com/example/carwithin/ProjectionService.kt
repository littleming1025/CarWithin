package com.example.carwithin

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.net.wifi.p2p.WifiP2pDevice
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.view.KeyEvent
import android.view.InputDevice
import android.view.MotionEvent
import android.view.Surface
import com.example.carwithin.vendor.carlife.CarLifeLink
import com.example.carwithin.vendor.carlife.CarLifeProfile
import com.example.carwithin.vendor.media.H264Decoder
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs

internal data class ProjectionState(
    val source: String = "CarLife 未连接",
    val connection: String = "仪表未连接",
    val output: String = "投屏未开始",
    val peers: List<WifiP2pDevice> = emptyList(),
    val connected: Boolean = false,
    val connecting: Boolean = false,
    val carLifeRunning: Boolean = false,
    val width: Int = InstrumentOutput.WIDTH,
    val height: Int = InstrumentOutput.HEIGHT,
    val outputRunning: Boolean = false,
    val testPattern: Boolean = false,
    val fps: Int = 20,
    /** 手机侧互联实现，独立于 [model]（仪表侧实现）由用户选择。 */
    val linkKind: LinkKind = LinkKind.OPPO,
    val zeehoFps: Int = 30,
    val zeehoBitrate: Int = 0,
    val zeehoMainProfile: Boolean = false,
    /** AE4i: encode/negotiate 1024×484 instead of 2048×968 (four times fewer pixels). */
    val zeehoLowLoad: Boolean = true,
    /** GPU 直出：硬件解码直接进编码器，关掉可回到位图路径做对比。 */
    val zeehoDirect: Boolean = true,
    /** 模拟车机端（第 ② 层）自己的喇叭出口：默认跟随手机，有蓝牙音频就走蓝牙，否则外放。 */
    val audioRoute: AudioRoute = AudioRoute.SYSTEM,
    /**
     * 第 ①→② 段：手机本机音频要不要投送给「手机模拟的 CarWith 车机端」。
     *
     * 开（默认）：CarWith 把手机媒体声音抓进 remote-submix，经 MEDIA 通道送过来，由本应用
     * 当作车机自己的声音播出来；仪表只是再把这幅画面和声音投一次（第 ②→③ 段）。
     * 关：这一段不投，②③ 全都没有声音，手机恢复本机原生发声（外放或已连蓝牙，由系统决定）。
     *
     * 注意媒体通道在握手时确定，关掉后要重新开始一次投屏，手机才真正回到本机发声。
     */
    val forwardAudio: Boolean = true,
    val carlifeNativeCanvas: Boolean = true,
    val carlifeFullNative: Boolean = false,
    /**
     * 车机端向 CarWith 声明的车型，决定 CarWith 车机界面里的导航方式。
     *
     * 骑行时 CarWith 自己按骑行路线规划，画面仍走 CarLife 协议通道，
     * 所以不需要手机镜像投屏。改动要重新握手才生效。
     */
    val naviMode: NaviMode = NaviMode.DRIVE,
    /** 连上之后要不要顺手把百度地图拉起来（手机端 / 车机全屏）。 */
    val autoMap: AutoMap = AutoMap.OFF,
    val model: InstrumentModel = InstrumentModel.NINEBOT_FIVE,
    /** 「悬浮窗投屏」开关：把 CarLife 画面浮在其他应用上面。 */
    val overlayEnabled: Boolean = false,
    /** 悬浮窗缩放（1.0 = 默认大小，按屏幕宽度 88% 算），等比放大缩小。 */
    val overlayScale: Float = 1f,
    /** 悬浮窗此刻是不是真的浮在屏幕上（权限没给就不会是 true）。 */
    val overlayShowing: Boolean = false,
    val logs: List<String> = emptyList(),
)

class ProjectionService : Service() {
    internal inner class LocalBinder : Binder() {
        val service get() = this@ProjectionService
    }

    private val main = Handler(Looper.getMainLooper())
    private val receiver = Executors.newSingleThreadExecutor()
    private val sender = Executors.newSingleThreadExecutor()
    /** 拉起外部应用 / 发广播这些旁路动作单独一条线程，别卡住收帧。 */
    private val sidecar = Executors.newSingleThreadExecutor()
    private val mutableState = MutableStateFlow(ProjectionState())
    internal val state = mutableState.asStateFlow()
    private val preview = VideoPreview()
    private var previewSurface: Surface? = null
    /** 应用内预览那块 Surface（主页小卡片 / 全屏页）。 */
    private var appPreviewSurface: Surface? = null
    /** 悬浮窗那块 Surface。两块同时存在时悬浮窗优先，另一块会黑，所以按优先级只喂一块。 */
    private var overlaySurface: Surface? = null
    private var overlay: MirrorOverlay? = null
    private lateinit var p2p: P2pController
    internal lateinit var vehicleBle: NinebotVehicleBle
        private set
    private var route: P2pController.Route? = null
    private var source: CarLifeSession? = null
    private var output: InstrumentOutput? = null
    private var foreground = false
    private var autoOutput = false
    /** 一次会话只自动开一次地图。 */
    private var autoMapFired = false
    private var needsVehicleNavigation = false
    private var vehicleNavigationReady = false
    private var canReconnectVehicleWifi = false
    private var pendingVehicleTarget: Target? = null

    private val settings by lazy { getSharedPreferences("projection", MODE_PRIVATE) }
    private val carLifeProfile: CarLifeProfile get() = state.value.linkKind.profile

    override fun onCreate() {
        super.onCreate()
        instance = this
        // Version banner first: every exported log must show which build produced it.
        record("CarWithin ${appVersion()} 启动（包 ${buildStamp()}，Android ${Build.VERSION.SDK_INT}）")
        // CarLifeLink 的握手/帧级日志接入应用内连接日志，便于导出分析。
        CarLifeLink.setSink { message -> record("[CarLife] $message") }

        val savedModel = InstrumentModel.entries.find { it.name == settings.getString("model", null) }
        mutableState.update {
            it.copy(fps = settings.getInt("fps", 20).takeIf { fps -> fps in listOf(20, 25, 30) } ?: 20,
                zeehoFps = settings.getInt("zeeho_fps", 30).takeIf { fps -> fps in listOf(25, 30, 45, 60) } ?: 30,
                zeehoBitrate = settings.getInt("zeeho_bitrate", 0).takeIf { it in listOf(0, 12, 15, 18, 24, 30) } ?: 0,
                zeehoMainProfile = settings.getBoolean("zeeho_main_profile", false),
                zeehoLowLoad = settings.getBoolean("zeeho_low_load", true),
                zeehoDirect = settings.getBoolean("zeeho_direct", true),
                // 车机喇叭默认跟随手机：有蓝牙音频就走蓝牙（真连上仪表时就是它），否则外放。
                // 旧版默认「仪表」并把它当成车机喇叭，仪表没连就进了黑洞，这里纠正。
                audioRoute = AudioRoute.of(settings.getString("audio_route", AudioRoute.SYSTEM.key)),
                carlifeNativeCanvas = settings.getBoolean("carlife_native_canvas", true),
                forwardAudio = settings.getBoolean("audio_forward", true),
                carlifeFullNative = settings.getBoolean("carlife_full_native", false),
                naviMode = NaviMode.of(settings.getString("navi_mode", null)),
                autoMap = AutoMap.of(settings.getString("auto_map", null)),
                linkKind = LinkKind.of(settings.getString("link_kind", null)),
                overlayEnabled = settings.getBoolean("overlay_enabled", false),
                overlayScale = settings.getFloat("overlay_scale", 1f).coerceIn(
                    MirrorOverlay.MIN_SCALE, MirrorOverlay.MAX_SCALE),
                model = savedModel ?: it.model)
        }
        vehicleBle = NinebotVehicleBle(this, ::record, ::vehicleNavigationChanged)
        p2p = P2pController(this, object : P2pController.Listener {
            override fun log(message: String) = record(message)
            override fun peers(peers: List<WifiP2pDevice>) = mutableState.update { it.copy(peers = peers) }
            override fun route(next: P2pController.Route?) {
                if (next != route) stopOutput()
                route = next
                mutableState.update { it.copy(
                    connected = next != null,
                    connecting = false,
                    connection = next?.let { "已连接 " + it.target().name() } ?: it.connection,
                    output = if (next == null && autoOutput) "等待连接仪表" else it.output,
                ) }
                if (next != null) {
                    val key = state.value.model.name
                    settings.edit().putString("target_name_" + key, next.target().name())
                        .putString("target_mac_" + key, next.target().mac()).apply()
                    if (needsVehicleNavigation && vehicleNavigationReady && pendingVehicleTarget == next.target()) {
                        bindVehicleTarget(next.target())
                    }
                    pendingVehicleTarget = null
                    if (autoOutput) startOutput(false)
                }
            }
            override fun connectionStatus(message: String, connecting: Boolean) {
                mutableState.update { it.copy(connection = message, connecting = connecting) }
            }
        })
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL, "投屏会话", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onBind(intent: Intent): IBinder = LocalBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            STOP -> {
                stopOutput()
                stopCarLife()
            }
            ACTION_TOGGLE -> toggleProjection()
        }
        return START_NOT_STICKY
    }

    /** Quick Settings tile: one tap starts the full chain, the next tap stops it. */
    private fun toggleProjection() {
        // Tile taps enter through startForegroundService; post the notification before any work.
        keepRunning()
        if (output != null || source != null) {
            record("快捷磁贴：结束投屏")
            stopOutput("已通过快捷磁贴结束投屏")
            stopCarLife()
            if (output == null && source == null) setTileActive(false)
        } else {
            record("快捷磁贴：开始投屏")
            startCarLife(withInstrument = true, canReconnect = true)
        }
    }

    internal fun scan() = p2p.scan()

    internal fun selectModel(model: InstrumentModel) {
        if (state.value.connecting || route != null || needsVehicleNavigation) return
        mutableState.update { it.copy(model = model) }
        settings.edit().putString("model", model.name).apply()
    }

    /**
     * 手机侧互联类型。它只影响 CarLife 握手与车联入口；仪表侧逻辑由 [selectModel] 单独决定。
     * 会话进行中不允许切换，避免握手参数与已建立的链路不一致。
     */
    internal fun selectLinkKind(kind: LinkKind) {
        if (source != null || output != null || state.value.connecting) return
        mutableState.update { it.copy(linkKind = kind) }
        settings.edit().putString("link_kind", kind.name).apply()
        record("本机互联已切换：${kind.title}")
    }

    internal fun connect(device: WifiP2pDevice) {
        if (!state.value.model.matches(device.deviceName)) return
        runCatching { Target(device.deviceName.orEmpty(), device.deviceAddress.orEmpty()) }
            .onSuccess {
                if (needsVehicleNavigation && vehicleNavigationReady) pendingVehicleTarget = it
                p2p.connect(it, false)
            }
            .onFailure { record("设备缺少完整名称或地址") }
    }

    internal fun disconnect() = p2p.disconnect()

    private fun vehicleTargetKey(): String? = vehicleBle.state.value.saved?.let {
        "vehicle_route_${it.address}_${state.value.model.name}"
    }

    private fun pairedVehicleTarget(): Target? {
        val key = vehicleTargetKey() ?: return null
        val name = settings.getString(key + "_name", null) ?: return null
        val mac = settings.getString(key + "_mac", null) ?: return null
        return runCatching { Target(name, mac) }.getOrNull()
    }

    internal fun bindConnectedVehicleTarget() {
        val active = route?.target() ?: return
        if (!state.value.model.supportsVehicleBle || source != null) return
        bindVehicleTarget(active)
        record("已为当前车辆保存仪表 ${active.name()}")
    }

    private fun bindVehicleTarget(target: Target) {
        val key = vehicleTargetKey() ?: return
        settings.edit().putString(key + "_name", target.name()).putString(key + "_mac", target.mac()).apply()
    }

    internal fun selectFps(fps: Int) {
        if (source != null || output != null || fps !in listOf(20, 25, 30)) return
        mutableState.update { it.copy(fps = fps) }
        settings.edit().putInt("fps", fps).apply()
    }

    internal fun selectZeehoFps(fps: Int) {
        // 45/60 会同时写进 CarLife 画布申请；手机若只给 30，日志里的 VIDEO_INIT_DONE 会回报实际值，
        // 不会像旧版那样直接抛异常导致“无法启动投屏”（旧版把上限写死在 30）。
        if (output != null || fps !in listOf(25, 30, 45, 60)) return
        mutableState.update { it.copy(zeehoFps = fps) }
        settings.edit().putInt("zeeho_fps", fps).apply()
    }

    /**
     * 选择车机端（第 ② 层）自己的喇叭。目标设备不在时 [CarLifeAudio] 会自动回退手机扬声器，
     * 所以选任何档位都不会静音。档位与「投不投音频」是两回事，不再互相绑定。
     */
    internal fun selectAudioRoute(route: AudioRoute) {
        val previous = state.value.audioRoute
        mutableState.update { it.copy(audioRoute = route) }
        settings.edit().putString("audio_route", route.key).apply()
        record("车机端喇叭：${route.title}（${route.summary}）")
        applyLiveAudio(route, state.value.forwardAudio)
        if (source != null && previous != route) {
            record("出口立即生效，无需重开投屏")
        }
    }

    /**
     * 第 ①→② 段总开关：手机本机音频要不要投给「手机模拟的车机端」。
     *
     * 关：②③ 都没有声音，手机恢复本机原生发声（外放或已连蓝牙，由系统决定）。
     * 开：车机端把收到的音频当作车机自己的声音放出来，仪表再把它投一次（第 ③ 层）。
     *
     * 媒体通道在握手时确定，彻底回到本机发声需要重新开始一次投屏；当前会话会立即静音。
     */
    internal fun selectForwardAudio(enabled: Boolean) {
        if (state.value.forwardAudio == enabled) return
        mutableState.update { it.copy(forwardAudio = enabled) }
        settings.edit().putBoolean("audio_forward", enabled).apply()
        record(
            if (enabled) "投送音频：开（手机音频 → 车机端，从${state.value.audioRoute.title}播出）"
            else "投送音频：关（声音留在手机，按系统路由外放/蓝牙；不再投给车机端和仪表）"
        )
        // 关掉时必须让 CarWith 停掉它自己的音频通道，否则它仍然把手机媒体抓进 remote-submix，
        // 手机这边就是静音的（本应用不放 = 彻底没声）。开则把通道还回去。
        CarAudioMode.request(this, !enabled)
        applyLiveAudio(state.value.audioRoute, enabled)
        if (source != null) record("音频通道在投屏开始时就建好了，建议重新开始一次投屏让改动彻底生效")
    }

    /** 在不结束当前会话的前提下，让已经开着的播放器/守护按新设置工作。 */
    private fun applyLiveAudio(route: AudioRoute, forward: Boolean) {
        if (forward) {
            if (CarLifeAudio.isRunning()) CarLifeAudio.setRoute(route)
            else CarLifeAudio.start(this, route) { record(it) }
            // 车机端就长在手机上：车机要发声，就得把被 CarWith 抢走的通话/外放路由钉回来。
            // 这一步跟仪表连没连无关——仪表只是第 ③ 层。
            if (source != null) AudioKeeper.start(this, route) { record(it) }
        } else {
            CarLifeAudio.stop(announce = false)
            AudioKeeper.stop(announce = false)
        }
    }

    internal fun audioSnapshot(): String = AudioKeeper.snapshot(this) + "\n" + CarLifeAudio.snapshot()

    /**
     * 试听一声：用和媒体通道完全相同的音轨放 1.5 秒 440Hz。
     *
     * 投屏没声音时，这是最快的分界线——听得见说明手机的输出来路是通的，问题在
     * 「送来的数据」；听不见就是音量/路由/喇叭这一段没出声。
     */
    internal fun playTestTone() {
        record("试听：用媒体通道同一套属性放 1.5 秒 440Hz（音量请先调到一半以上）")
        CarLifeAudio.playTestTone(this, state.value.audioRoute) { record(it) }
    }

    /**
     * 车型 / 导航方式。CarWith 在功能表同步时才读这两个键，所以必须重开一次投屏，
     * 这里只落库并提示，不打断当前会话。
     */
    internal fun selectNaviMode(mode: NaviMode) {
        if (state.value.naviMode == mode) return
        mutableState.update { it.copy(naviMode = mode) }
        settings.edit().putString("navi_mode", mode.key).apply()
        record("导航方式：${mode.title}（${mode.summary}）")
        if (source != null) record("这项改动在下次开始投屏时生效（车型在握手时声明）")
    }

    internal fun selectAutoMap(mode: AutoMap) {
        if (state.value.autoMap == mode) return
        mutableState.update { it.copy(autoMap = mode) }
        settings.edit().putString("auto_map", mode.key).apply()
        record("连上后自动打开地图：${mode.title}（${mode.summary}）")
    }

    /**
     * 连上之后把百度地图拉起来。仪表上的导航是 CarWith 的百度 HiCar 页面，
     * 它不会自己弹出来，只能连上后再点一下；这里留 3 秒让 CarWith 先画出桌面。
     */
    private fun scheduleAutoMap() {
        val mode = state.value.autoMap
        if (mode == AutoMap.OFF || autoMapFired) return
        autoMapFired = true
        main.postDelayed({
            if (source == null) return@postDelayed
            sidecar.execute {
                val message = when (mode) {
                    AutoMap.PHONE -> MapLauncher.launchPhone(this)
                    AutoMap.OFF -> null
                }
                if (message != null) main.post { record(message) }
            }
        }, 3_000)
    }

    internal fun selectZeehoDirect(enabled: Boolean) {
        if (output != null || source != null) return
        mutableState.update { it.copy(zeehoDirect = enabled) }
        settings.edit().putBoolean("zeeho_direct", enabled).apply()
    }

    internal fun selectZeehoBitrate(mbps: Int) {
        if (output != null || mbps !in listOf(0, 12, 15, 18, 24, 30)) return
        mutableState.update { it.copy(zeehoBitrate = mbps) }
        settings.edit().putInt("zeeho_bitrate", mbps).apply()
    }

    internal fun selectZeehoMainProfile(enabled: Boolean) {
        if (output != null) return
        mutableState.update { it.copy(zeehoMainProfile = enabled) }
        settings.edit().putBoolean("zeeho_main_profile", enabled).apply()
    }

    /** 1024×484 keeps the same aspect ratio as the instrument and cuts encoder load by 4x. */
    internal fun selectZeehoLowLoad(enabled: Boolean) {
        if (output != null) return
        mutableState.update { it.copy(zeehoLowLoad = enabled) }
        settings.edit().putBoolean("zeeho_low_load", enabled).apply()
    }

    /** 大尺寸仪表（AE4i）向 CarWith 申请与仪表同比例的画布，消除左右黑边；关闭时回落到 848×480。 */
    internal fun selectCarlifeNativeCanvas(enabled: Boolean) {
        if (source != null || output != null) return
        mutableState.update { it.copy(carlifeNativeCanvas = enabled) }
        settings.edit().putBoolean("carlife_native_canvas", enabled).apply()
    }

    /** 高性能档：直接申请仪表原生 2048×968 画布；默认关闭（同比例减半更流畅）。 */
    internal fun selectCarlifeFullNative(enabled: Boolean) {
        if (source != null || output != null) return
        mutableState.update { it.copy(carlifeFullNative = enabled) }
        settings.edit().putBoolean("carlife_full_native", enabled).apply()
    }

    /**
     * AE4i 画布尺寸策略：向 CarWith 申请多大画布由这里决定。
     * 2048×968 会让 CarWith 端按 200 万像素渲染+编码，实测帧率掉到 5–6。
     * 1024×484 与 2048×968 完全同比例，像素量仅 1/4，FIT 到仪表正好 2 倍放大，
     * 既保留无黑边又把负载降下来。fullNative 档保留 2048×968 供高性能手机尝试。
     */
    private fun requestedCanvas(): Pair<Int, Int> {
        val state = state.value
        // 仅适配版仪表（极核 AE4i Pro+）会改变 CarLife 画布；其余输出保持原版 848×480。
        if (state.model != InstrumentModel.ZEEHO_AE4I) return InstrumentOutput.WIDTH to InstrumentOutput.HEIGHT
        if (!state.carlifeNativeCanvas || state.model.profile.width() <= InstrumentOutput.WIDTH)
            return InstrumentOutput.WIDTH to InstrumentOutput.HEIGHT
        val w = state.model.profile.width()
        val h = state.model.profile.height()
        // 同比例减半：仅在宽高都为偶数且减半后仍 > 标准画布时使用。
        val halfW = w / 2
        val halfH = h / 2
        return if (state.carlifeFullNative || halfW < InstrumentOutput.WIDTH || halfH < InstrumentOutput.HEIGHT)
            w to h
        else halfW to halfH
    }

    internal fun displayArea(model: InstrumentModel) =
        OutputDisplayArea.decode(settings.getString("output_area_${model.name}", null))
            .bounded(model.profile.width(), model.profile.height())

    internal fun saveDisplayArea(model: InstrumentModel, area: OutputDisplayArea) {
        if (output != null || state.value.model != model) return
        val bounded = area.bounded(model.profile.width(), model.profile.height())
        settings.edit().putString("output_area_${model.name}", bounded.encode()).apply()

    }

    internal fun startCarLife(withInstrument: Boolean = false, canReconnect: Boolean = false) {
        if (source != null) return
        if (state.value.testPattern) stopOutput()
        keepRunning()
        record("CarLife 模式：${profileLabel(carLifeProfile)} · 仪表 ${state.value.model.title}")
        val (canvasWidth, canvasHeight) = requestedCanvas()
        // CarLife 画布帧率就是手机端的出帧上限：仪表帧率设 45/60 时必须一起申请，否则手机只发 30 帧，
        // 仪表端再怎么加档也只是重复帧。手机若拒绝更高帧率，VIDEO_INIT_DONE 会回报实际值。
        val canvasFps = if (state.value.model == InstrumentModel.ZEEHO_AE4I) state.value.zeehoFps else state.value.fps
        record("请求 CarLife 画布：${canvasWidth}×${canvasHeight}@${canvasFps}" +
            (if (canvasWidth > InstrumentOutput.WIDTH)
                "（同比例适配仪表，FIT 放大消除黑边，负载更低）" else "（标准 848×480）"))
        val session = CarLifeSession(canvasFps, carLifeProfile, canvasWidth, canvasHeight)
        source = session
        // 第 ①→② 段：投送音频时，车机端（本应用）把收到的 PCM 当作自己的声音播出，
        // 并把被 CarWith 抢走的通话/外放路由钉回车机喇叭。仪表连没连都不影响这一步。
        // 关掉时反过来：先让 CarWith 把它的音频通道关掉（声音才能留在手机上按原生路由走），
        // 本应用既不播也不钉路由。
        CarAudioMode.request(this, !state.value.forwardAudio)
        if (state.value.forwardAudio) {
            CarLifeAudio.start(this, state.value.audioRoute) { message -> record(message) }
            AudioKeeper.start(this, state.value.audioRoute) { message -> record(message) }
        } else {
            CarLifeAudio.stop(announce = false)
            AudioKeeper.stop(announce = false)
        }
        autoOutput = withInstrument
        needsVehicleNavigation = withInstrument && state.value.model.supportsVehicleBle && vehicleBle.state.value.saved != null
        vehicleNavigationReady = false
        canReconnectVehicleWifi = canReconnect
        pendingVehicleTarget = null
        session.attach(previewSurface)
        mutableState.update { it.copy(carLifeRunning = true, source = "等待 Car+ 的本机 CarLife 连接") }
        // 悬浮窗要等会话真的起来（有 Source 才能算宽高比、才收得到帧）再浮。
        if (state.value.overlayEnabled) {
            main.postDelayed({ if (source === session) showOverlay() }, 1_200)
        }
        receiver.execute { session.link.connect(45_000) }
        // 投屏连上后把手机上那次导航接过来：CarWith 只会把车机停在巡航页，
        // 这里补一条导航指令让它切进导航（目的地由模块在百度地图进程里记下并发过来）。
        // 为什么要重试：CarWith 一连接百度地图会被系统重启，它的 CarLife 会话要几十秒才
        // 重新就绪，早发的指令会被直接丢掉。
        // 但重试是有副作用的：导航已经在跑的时候再补一条 navi 指令，百度会把这次导航整个
        // 退掉重新算路（实测第二轮补发触发 goBack，车机从导航退回了巡航页）。
        // 所以两次补发之间必须拉开够长（前一条要算完路、把导航页真正拉起来），
        // 并且一收到「车机已进导航」就立刻停手。
        val startedAt = System.currentTimeMillis()
        for (delay in longArrayOf(18_000, 65_000, 120_000)) {
            main.postDelayed({
                if (source !== session) return@postDelayed
                if (NaviHandoff.carAlreadyNavigating(startedAt)) return@postDelayed
                record(NaviHandoff.resume(this))
            }, delay)
        }
        if (needsVehicleNavigation) {
            if (vehicleBle.startNavigation()) mutableState.update { it.copy(output = "正在通过蓝牙唤醒九号仪表…") }
            else mutableState.update { it.copy(output = vehicleBle.state.value.status) }
        } else if (autoOutput) prepareInstrument(canReconnect)

        main.postDelayed({
            if (source === session && !session.hasPicture) {
                receiver.execute { session.link.requestKeyframe() }
            }
        }, 50_000)
        main.postDelayed({
            if (source === session && !session.hasPicture) {
                finishSource(session, "等待 CarLife 首帧超时，请检查 Car+ 版本和车联界面")
            }
        }, 75_000)
    }

    private fun vehicleNavigationChanged(ready: Boolean, message: String) {
        if (!needsVehicleNavigation || !autoOutput || source == null) return
        vehicleNavigationReady = ready
        if (ready) {
            prepareInstrument(canReconnectVehicleWifi)
        } else {
            stopOutput(message)
            mutableState.update { it.copy(output = message) }
        }
    }

    private fun prepareInstrument(canReconnect: Boolean) {
        val vehicleTarget = if (needsVehicleNavigation) pairedVehicleTarget() else null
        if (route != null && (!needsVehicleNavigation || route?.target() == vehicleTarget)) {
            startOutput(false)
            return
        }
        val model = state.value.model
        val key = model.name
        val name = settings.getString("target_name_" + key, null)
        val mac = settings.getString("target_mac_" + key, null)
        val target = if (needsVehicleNavigation) vehicleTarget
        else if (name != null && mac != null && model.matches(name)) {
            runCatching { Target(name, mac) }.getOrNull()
        } else null
        val message = when {
            needsVehicleNavigation && route != null -> "当前 Wi-Fi 仪表未与此车辆关联，请断开后重新选择仪表"
            state.value.connecting -> "等待连接仪表"
            target == null && needsVehicleNavigation -> "导航已开启，请扫描并选择这辆车的 Wi-Fi 仪表"
            target == null -> "请在当前输出中选择仪表"
            !canReconnect -> "请在当前输出中授权并连接仪表"
            else -> "正在重连上次的仪表"
        }
        mutableState.update { it.copy(output = message) }
        record("CarLife 自动输出 · " + message)
        if (route == null && target != null && canReconnect && !state.value.connecting) p2p.connect(target, true)
    }

    internal fun stopCarLife() {
        source?.let { finishSource(it, "CarLife 已停止") }
    }

    private fun finishSource(session: CarLifeSession, message: String) {
        if (source !== session) return
        source = null
        autoOutput = false
        autoMapFired = false
        hideOverlay()
        CarLifeAudio.stop()
        endVehicleNavigation()

        if (!state.value.testPattern) {
            stopOutput()
            mutableState.update { it.copy(output = "投屏已停止") }
        }
        session.close()
        mutableState.update { it.copy(carLifeRunning = false, source = message) }
        record(message)
        releaseForegroundIfIdle()
    }

    /** 仪表侧实际使用的编码档位：只有适配版 AE4i 使用本项目的低负载/帧率/码率策略。 */
    private fun outputProfile(settings: ProjectionState): StreamProfile {
        val model = settings.model
        return when (model) {
            InstrumentModel.NINEBOT_FIVE -> StreamProfile(model.profile.width(), model.profile.height(), settings.fps,
                model.profile.bitrate(), 0, StreamProfile.Scale.FIT)
            InstrumentModel.ZEEHO_AE4I -> {
                // 1024×484 does not need the full 18 Mbps automatic rate; a lower rate leaves
                // headroom on Wi-Fi Direct and makes the 20–60 FPS range less bursty.
                val bitrate = if (settings.zeehoBitrate == 0) {
                    val auto = StreamProfile.automaticBitrate(settings.zeehoFps)
                    if (settings.zeehoLowLoad) minOf(auto, 12_000_000) else auto
                } else settings.zeehoBitrate * 1_000_000
                val avc = if (settings.zeehoMainProfile) com.example.carwithin.vendor.media.AvcProfile.MAIN
                else com.example.carwithin.vendor.media.AvcProfile.BASELINE
                val base = model.profile
                // 低负载档：媒体协商和编码都用 1024×484（与仪表 2048×968 同比例，1/4 像素）。
                val sized = if (settings.zeehoLowLoad && base.width() > InstrumentOutput.WIDTH)
                    base.withDimensions(base.width() / 2, base.height() / 2) else base
                sized.withVideo(settings.zeehoFps, bitrate, avc, true)
            }
            else -> model.profile
        }
    }

    /**
     * 界面上展示的「真实生效参数」：与 [startCarLife] / [startOutput] 用的是同一套计算，
     * 不是另一份文案，所以改开关后这里显示什么，投屏时就是什么。
     */
    internal fun effectiveConfig(): String {
        val settings = state.value
        val (canvasW, canvasH) = requestedCanvas()
        val canvasFps = if (settings.model == InstrumentModel.ZEEHO_AE4I) settings.zeehoFps else settings.fps
        val profile = outputProfile(settings)
        val adapted = settings.model == InstrumentModel.ZEEHO_AE4I
        return buildString {
            append("手机互联：").append(settings.linkKind.title)
            append("（").append(settings.linkKind.handshake).append("）\n")
            append("仪表输出：").append(settings.model.title)
            append(if (adapted) "（适配版流程）" else "（原版流程）").append('\n')
            append("CarLife 画布：").append(canvasW).append('×').append(canvasH)
            append('@').append(canvasFps).append(" FPS")
            if (settings.carLifeRunning && settings.width > 0 && settings.height > 0)
                append("（手机已协商 ").append(settings.width).append('×').append(settings.height).append("）")
            append(if (adapted) "" else "（原版固定值）").append('\n')
            append("仪表编码：").append(profile.width()).append('×').append(profile.height())
            append('@').append(profile.fps()).append(" FPS · ")
            if (profile.codec() == StreamProfile.Codec.JPEG)
                append("JPEG（质量 ").append(profile.jpegQuality()).append("）")
            else append("H.264 ").append(com.example.carwithin.vendor.media.AvcProfile.label(profile.avcProfile()))
                .append(" / L").append(profile.avcLevel())
            append(" · ").append(profile.bitrate() / 1000).append(" kbps · ").append(profile.label()).append('\n')
            if (adapted) {
                append("取帧方式：")
                append(if (settings.zeehoDirect) "硬件解码直通编码器（GPU 直出）" else "位图中转")
                append("\n投送音频：").append(
                    if (settings.forwardAudio) "开（手机音频 → 车机端，从" + settings.audioRoute.title + "播出）"
                    else "关（声音留在手机，按系统路由外放/蓝牙；不投车机端和仪表）"
                )
            } else {
                append("取帧方式：位图中转（原版）")
            }
            append("\n导航方式：").append(settings.naviMode.title)
            append("（车型码 ").append(settings.naviMode.naviType).append("）")
            append("\n自动打开地图：").append(settings.autoMap.title)
        }
    }

    internal fun startOutput(testPattern: Boolean) {
        val target = route ?: return
        if (needsVehicleNavigation && (!vehicleNavigationReady || target.target() != pairedVehicleTarget())) return
        if ((!testPattern && source == null) || output != null) return
        keepRunning()
        lateinit var session: InstrumentOutput
        val settings = state.value
        val model = settings.model
        val adapted = model == InstrumentModel.ZEEHO_AE4I
        val profile = outputProfile(settings)
        val inputHook: (String, Int, ByteArray) -> Unit = if (adapted) {
            { channel, command, payload -> main.post { handleZeehoInput(channel, command, payload) } }
        } else { _, _, _ -> }
        val rawHook: (String, Int, ByteArray) -> Unit = if (adapted) {
            { channel, command, payload -> main.post { handleRawFrame(channel, command, payload) } }
        } else { _, _, _ -> }
        val countedHook: (String, Int, ByteArray) -> Unit = if (adapted) {
            { channel, command, payload -> ZeehoKeyCapture.censusFrame(channel, command, payload) }
        } else { _, _, _ -> }
        var failed: String? = null
        session = InstrumentOutput(
            this, target, profile, if (testPattern) null else preview, displayArea(model),
            onStatus = { status ->
                main.post {
                    if (output === session) mutableState.update { it.copy(output = status) }
                }
            },
            onLog = { message ->
                main.post {
                    if (output === session) {
                        if (message.contains("失败")) failed = message
                        record(message)
                    }
                }
            },
            onFinished = { reason ->
                main.post {
                    if (output === session) {
                        stopOutput(reason ?: failed ?: "仪表投屏会话已结束")
                        if (needsVehicleNavigation) {
                            autoOutput = false
                            endVehicleNavigation()
                        }
                    }
                }
            },
            // 以下都是适配版仪表（AE4i）专用的旁路：其它输出保持原版，回调为空实现。
            onInput = inputHook,
            onRawFrame = rawHook,
            onCounted = countedHook,
            videoTarget = if (adapted && settings.zeehoDirect)
                ({ surface -> source?.attachInstrumentSurface(surface) }) else null,
            grantedFps = if (adapted) ({ source?.link?.canvasFps() ?: -1 }) else null,
        )
        output = session
        // 第 ③ 层（仪表投屏）开始时的声音归属：
        //   仪表连着蓝牙音频 → 声音跟着画面一起从仪表出来，手机外放必须安静；
        //   仪表只连了数据通道 → 没有地方能放，就仍然由手机外放出声，绝不静音。
        // 两种情况下都要把被 CarWith 抢走的通话/外放路由钉回来，否则手机这边会彻底没声。
        if (adapted && settings.forwardAudio) {
            val bluetooth = CarLifeAudio.bluetoothSinkName(this)
            record(
                if (bluetooth != null)
                    "第 ③ 层：声音改由仪表播放（$bluetooth），手机外放保持安静"
                else
                    "第 ③ 层：仪表没有蓝牙音频通道，声音仍从" +
                        settings.audioRoute.title + "播出"
            )
            AudioKeeper.start(this, settings.audioRoute) { message -> record(message) }
        } else {
            AudioKeeper.stop(announce = false)
        }
        if (!testPattern) source?.enableInstrument(true)
        mutableState.update { it.copy(
            outputRunning = true,
            testPattern = testPattern,
            output = when {
                model == InstrumentModel.NINEBOT_JPEG -> "等待九号 4.3 寸仪表回应…"
                testPattern -> "正在发送动态测试图"
                else -> "等待 CarLife 画面"
            },
        ) }
        sender.execute { session.run() }
    }

    internal fun pauseOutput() {
        autoOutput = false
        endVehicleNavigation()
        stopOutput()
    }

    private fun endVehicleNavigation() {
        if (needsVehicleNavigation) vehicleBle.stopNavigation()
        needsVehicleNavigation = false
        vehicleNavigationReady = false
        pendingVehicleTarget = null
    }

    private fun stopOutput(message: String = "投屏已停止") {
        val session = output ?: return
        output = null
        session.stop()
        AudioKeeper.stop()
        source?.enableInstrument(false)
        mutableState.update { it.copy(outputRunning = false, testPattern = false, output = message) }
        releaseForegroundIfIdle()
    }

    internal fun attachPreview(surface: Surface, overlay: Boolean = false) {
        if (overlay) overlaySurface = surface else appPreviewSurface = surface
        applyPreviewSurface()
    }

    internal fun detachPreview(surface: Surface) {
        if (overlaySurface === surface) overlaySurface = null
        if (appPreviewSurface === surface) appPreviewSurface = null
        applyPreviewSurface()
    }

    /**
     * 同一时刻只有一块 Surface 能收到视频帧（解码器只往一个 surface 上画），
     * 所以这里按优先级挑一块：悬浮窗 > 应用内预览。挑不出来就 detach。
     */
    private fun applyPreviewSurface() {
        val target = overlaySurface ?: appPreviewSurface
        if (target === previewSurface) return
        previewSurface = target
        source?.let { session ->
            session.attach(target)
            if (target != null) receiver.execute { session.requestFrame() }
        }
        overlay?.updateAspect()
    }

    internal fun touch(action: Int, x: Float, y: Float): Boolean {
        val session = source ?: return false
        val width = session.link.canvasWidth
        val height = session.link.canvasHeight
        if (!session.hasPicture || width <= 0 || height <= 0) return false
        return session.link.touch(action, (x * width).toInt(), (y * height).toInt())
    }

    // ---------------------------------------------------------------- 悬浮窗

    /** 当前画面宽高比（宽 / 高），悬浮窗按它算高度，保证不变形。 */
    internal fun carLifeAspect(): Float {
        val link = source?.link
        val w = if (link != null && link.canvasWidth > 0) link.canvasWidth else state.value.width
        val h = if (link != null && link.canvasHeight > 0) link.canvasHeight else state.value.height
        return if (w > 0 && h > 0) w.toFloat() / h else 1024f / 484f
    }

    internal fun overlayScale(): Float = state.value.overlayScale

    /** 悬浮窗自己改了缩放（把手条 ± 或双指捏合）后回写。 */
    internal fun persistOverlayScale(value: Float) {
        val clamped = value.coerceIn(MirrorOverlay.MIN_SCALE, MirrorOverlay.MAX_SCALE)
        if (abs(clamped - state.value.overlayScale) < 0.001f) return
        mutableState.update { it.copy(overlayScale = clamped) }
        settings.edit().putFloat("overlay_scale", clamped).apply()
    }

    internal fun setOverlayScale(value: Float) {
        val clamped = value.coerceIn(MirrorOverlay.MIN_SCALE, MirrorOverlay.MAX_SCALE)
        mutableState.update { it.copy(overlayScale = clamped) }
        settings.edit().putFloat("overlay_scale", clamped).apply()
        overlay?.applyScale(clamped)
    }

    /**
     * 开关悬浮窗。
     *
     * <p>悬浮窗要的是「显示在其他应用上层」权限（SYSTEM_ALERT_WINDOW），没有权限时
     * 这里只记一条日志，界面负责去引导授权。
     */
    internal fun setOverlayEnabled(enabled: Boolean) {
        mutableState.update { it.copy(overlayEnabled = enabled) }
        settings.edit().putBoolean("overlay_enabled", enabled).apply()
        if (enabled) {
            if (!state.value.carLifeRunning) {
                record("悬浮窗：等 CarLife 连上后再浮出来")
                return
            }
            showOverlay()
        } else {
            hideOverlay()
        }
    }

    private fun showOverlay() {
        val view = overlay ?: MirrorOverlay(this, this).also { overlay = it }
        view.applyScale(state.value.overlayScale)
        view.show()
        mutableState.update { it.copy(overlayShowing = view.isShowing) }
        if (view.isShowing) {
            record("悬浮窗：画面已浮出；单指操作车机、双指缩放、拖左侧箭头移动、⛶ 进全屏")
            // 从全屏横屏退回来那一瞬间屏幕还在横屏，按当时的方向算出来的窗口会又宽又矮。
            // 等转屏动画走完再按新方向校一次，这一步是幂等的。
            main.postDelayed({ if (overlay === view && view.isShowing) view.settle() }, 800)
        }
    }

    /**
     * 屏幕转方向：悬浮窗要跟着重算宽高。
     *
     * <p>Service 也会收到配置变化（它自己实现 ComponentCallbacks），
     * 比挂在上面的 View 更早、更稳，两边各算一次没有副作用。
     */
    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        main.post { overlay?.settle() }
    }

    private fun hideOverlay() {
        overlay?.hide()
        if (state.value.overlayShowing) mutableState.update { it.copy(overlayShowing = false) }
    }

    /** 悬浮窗把手条上的「⛶」：收起悬浮窗，进应用内的全屏横屏页（返回手势退回小窗）。 */
    internal fun enterFullscreenFromOverlay() {
        if (!state.value.carLifeRunning) return
        hideOverlay()
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra(MainActivity.EXTRA_FULLSCREEN, true)
        }
        try {
            startActivity(intent)
        } catch (error: Throwable) {
            record("进全屏失败：" + (error.message ?: error.javaClass.simpleName))
        }
    }

    /** 从全屏页退回来时用：开关还开着就把悬浮窗重新浮出来。 */
    internal fun restoreOverlay() {
        if (state.value.overlayEnabled && state.value.carLifeRunning) showOverlay()
    }

    private var lastInputCode = -1
    private var lastInputAt = 0L

    internal fun mediaPrevious() {
        MediaControl.previous(this)
        record("媒体控制：上一首")
    }

    internal fun mediaPlayPause() {
        MediaControl.playPause(this)
        record("媒体控制：播放 / 暂停")
    }

    internal fun mediaNext() {
        MediaControl.next(this)
        record("媒体控制：下一首")
    }

    internal fun armCapture(key: String) {
        rawFrameLogged = false
        ZeehoKeyCapture.arm(key)
        // 媒体键不会经过窗口与无障碍，采集期间必须一直有活跃的媒体会话才可能被看到。
        MediaKeys.start(this)
        main.post {
            record("按键采集已就绪：$key，现在按车上对应的键（媒体键通道已自动开启）")
        }
    }

    internal fun stopCapture() {
        ZeehoKeyCapture.disarm()
        MediaKeys.stop()
        main.post { record("按键采集已停止，媒体键通道已释放") }
    }

    /**
     * Handle hardware keys arriving through Android (the AE4i joystick reports
     * supportHID=true / supportScreenTouch=false). While capturing, every key is recorded and
     * consumed so pressing BACK cannot leave the page or stop mirroring. Outside capture, only
     * explicitly bound controller keys are mapped to CarLife taps.
     */
    internal fun onSystemKey(event: KeyEvent, viaAccessibility: Boolean = false): Boolean {
        // 原版流程不接管任何按键；只有适配版仪表才做采集与映射。
        if (state.value.model != InstrumentModel.ZEEHO_AE4I) return false
        // Count first: this is the only way to tell "keys never arrive" from "keys arrived unarmed".
        ZeehoKeyCapture.noteKey(event, viaAccessibility)
        if (ZeehoKeyCapture.recordSystemKey(event)) {
            record("系统按键：keycode=${event.keyCode} ${KeyEvent.keyCodeToString(event.keyCode)} " +
                "action=${event.action} source=0x${Integer.toHexString(event.source)} " +
                "device=${event.device?.name.orEmpty()}")
            return true
        }
        if (!state.value.outputRunning) return false
        // 车把上的媒体键如果直接以 Android KeyEvent 到达，直接转交给当前播放器。
        if (MediaControl.handle(this, event)) {
            record("媒体键 ${KeyEvent.keyCodeToString(event.keyCode)} → 已转交当前播放器")
            return true
        }
        val controller = (event.source and (InputDevice.SOURCE_DPAD or InputDevice.SOURCE_GAMEPAD or
            InputDevice.SOURCE_JOYSTICK)) != 0
        val action = ZeehoInputBridge.load(this)[event.keyCode] ?: return false
        if (!controller && event.keyCode != KeyEvent.KEYCODE_BACK) return false
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            record("极核系统按键 keycode=${event.keyCode} → ${ZeehoInputBridge.actionName(action)}")
            injectZeehoAction(action)
        }
        return true
    }

    /** Joystick/hat direction arrives as a MotionEvent, not a KeyEvent. */
    internal fun onSystemMotion(event: MotionEvent): Boolean {
        if (state.value.model != InstrumentModel.ZEEHO_AE4I) return false
        if (ZeehoKeyCapture.recordMotion(event)) {
            record("摇杆 MotionEvent：action=${event.actionMasked} device=${event.device?.name.orEmpty()}")
            return false
        }
        return false
    }

    /** Whether the opt-in global key listener is enabled in system settings. */
    internal fun accessibilityCaptureEnabled(): Boolean {
        val enabled = android.provider.Settings.Secure.getString(
            contentResolver, android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
        val expected = android.content.ComponentName(this, ZeehoKeyAccessibilityService::class.java)
        return enabled.split(':').any {
            it.equals(expected.flattenToString(), true) ||
                it.equals(expected.flattenToShortString(), true) ||
                it.endsWith("/.ZeehoKeyAccessibilityService")
        }
    }

    internal fun clearCapture() {
        ZeehoKeyCapture.clear()
        main.post { record("按键采集数据已清空") }
    }

    internal fun captureText(): String = ZeehoKeyCapture.exportText(
        "${android.os.Build.MODEL} · Android ${android.os.Build.VERSION.RELEASE} · CarWithin ${hostLabel()}",
        accessibility = accessibilityCaptureEnabled(),
        inputDevices = InputInventory.describe(),
        rawFrames = rawFrameSeen,
        bluetooth = runCatching { BluetoothHid.describe(this) }.getOrDefault(""),
        hidCaps = runCatching { HidCapabilities.describe() }.getOrDefault(""),
    )

    private var rawFrameSeen = 0L
    private var rawFrameLogged = false

    internal fun rawFrameCount(): Long = rawFrameSeen

    /** True once CarLife has delivered a decodable keyframe. */
    internal fun carLifeReady(): Boolean = source?.hasPicture == true

    /** Installed version, read from the package so it can never drift from the build file. */
    internal fun appVersion(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionName
    }.getOrNull() ?: "unknown"

    /**
     * Build identity for local debugging, without touching the version number.
     *
     * 版本号只在推送发版时递增，本地每次调试都改版本号会让「装的是哪一版」失去意义。所以本地
     * 调试用一个不占版本的标识：安装时间（点号精确到分钟）+ 构建类型。日志和设置页都带上它，
     * 同一版本号下的多次调试包也能分清。
     */
    internal fun buildStamp(): String = runCatching {
        val info = packageManager.getPackageInfo(packageName, 0)
        val at = SimpleDateFormat("MM-dd HH:mm", Locale.US).format(Date(info.lastUpdateTime))
        val kind = if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0) "debug" else "release"
        "$at·$kind"
    }.getOrNull() ?: "unknown"

    /** Every inbound instrument frame, verbatim. This is the key-capture source of truth. */
    private fun handleRawFrame(channel: String, command: Int, payload: ByteArray) {
        rawFrameSeen++
        if (ZeehoKeyCapture.record(channel, command, payload) && !rawFrameLogged) {
            // One confirmation per capture session; per-frame logging would flood the export.
            rawFrameLogged = true
            record("原始帧钩子：采集期间已收到第 $rawFrameSeen 帧入站（总计 $rawFrameSeen）")
        }
    }

    private fun handleZeehoInput(channel: String, command: Int, payload: ByteArray) {
        // While capturing, suppress touch injection so pressing keys cannot drive the phone UI.
        if (ZeehoKeyCapture.state.value.active) return
        val code = ZeehoInputBridge.code(payload)
        if (code < 0) return
        val now = SystemClock.elapsedRealtime()
        if (code == lastInputCode && now - lastInputAt < 180) return
        lastInputCode = code
        lastInputAt = now
        val action = ZeehoInputBridge.load(this)[code] ?: run {
            record("极核按键码 $code（$channel 0x${Integer.toHexString(command)}）未映射，可在设置中绑定")
            return
        }
        val edge = ZeehoInputBridge.edge(payload)
        if (edge == 0) return
        record("极核按键 $code → ${ZeehoInputBridge.actionName(action)}")
        injectZeehoAction(action)
    }

    /** Synthesise a CarLife touch gesture. The instrument never receives a control command. */
    private fun injectZeehoAction(action: Int) {
        val link = source?.link ?: run {
            record("CarLife 未连接，按键映射仅记录不执行")
            return
        }
        // 坐标按实际协商画布等比缩放，2048×968 与 848×480 都能落在正确位置。
        val cw = link.canvasWidth.takeIf { it > 0 } ?: InstrumentOutput.WIDTH
        val ch = link.canvasHeight.takeIf { it > 0 } ?: InstrumentOutput.HEIGHT
        fun tap(x: Int, y: Int) {
            val px = (x.toFloat() / InstrumentOutput.WIDTH * cw).toInt()
            val py = (y.toFloat() / InstrumentOutput.HEIGHT * ch).toInt()
            link.touch(android.view.MotionEvent.ACTION_DOWN, px, py)
            link.touch(android.view.MotionEvent.ACTION_UP, px, py)
        }
        when (action) {
            ZeehoInputBridge.UP -> { tap(300, 120); tap(300, 320) }
            ZeehoInputBridge.DOWN -> { tap(300, 360); tap(300, 160) }
            ZeehoInputBridge.LEFT -> tap(80, 240)
            ZeehoInputBridge.RIGHT -> tap(520, 240)
            ZeehoInputBridge.CONFIRM -> tap(424, 240)
            ZeehoInputBridge.BACK -> tap(40, 440)
            ZeehoInputBridge.MEDIA_PLAY_PAUSE -> {
                MediaControl.playPause(this)
                record("极核按键 $action → 播放 / 暂停")
            }
            ZeehoInputBridge.MEDIA_NEXT -> {
                MediaControl.next(this)
                record("极核按键 $action → 下一首")
            }
            ZeehoInputBridge.MEDIA_PREVIOUS -> {
                MediaControl.previous(this)
                record("极核按键 $action → 上一首")
            }
        }
    }

    private val logClock = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)

    private var lastLogMessage = ""
    private var lastLogStamp = ""
    private var lastLogRepeats = 1

    @Synchronized internal fun record(message: String) {
        if (message.isBlank()) return
        android.util.Log.i("CarWithin", message)
        val stamp = logClock.format(java.util.Date())
        // Consecutive identical messages (repeated exception dumps, per-frame stats) collapse into
        // one line with a counter: the exported log has to stay small enough to paste in one go.
        if (message == lastLogMessage) {
            lastLogRepeats++
            val collapsed = "$lastLogStamp $lastLogMessage （同上，累计 ×$lastLogRepeats）"
            mutableState.update { it.copy(logs = (listOf(collapsed) + it.logs.drop(1)).take(LOG_LIMIT)) }
            return
        }
        lastLogMessage = message
        lastLogStamp = stamp
        lastLogRepeats = 1
        // Multi-line messages (stack traces, media config) get one stamp per line, but each line is
        // clipped so a single giant line cannot eat the whole export budget.
        val stamped = message.lineSequence()
            .map { "$stamp ${if (it.length > LOG_LINE_MAX) it.take(LOG_LINE_MAX) + "…" else it}" }
            .joinToString("\n")
        mutableState.update { it.copy(logs = (listOf(stamped) + it.logs).take(LOG_LIMIT)) }
    }

    /**
     * Copy-to-clipboard export. Chat messages cap out around 10k characters, so the newest lines
     * win a fixed budget instead of dumping the whole buffer.
     */
    internal fun exportLogs(): String {
        val all = state.value.logs
        val picked = ArrayList<String>(all.size)
        var used = 0
        for (line in all) {
            if (used + line.length + 1 > LOG_EXPORT_MAX) break
            picked.add(line)
            used += line.length + 1
        }
        val header = "CarWithin ${appVersion()} 连接日志（包 ${buildStamp()}，缓冲 ${all.size} 条，本次导出 ${picked.size} 条）\n"
        return header + picked.asReversed().joinToString("\n")
    }

    internal fun hostLabel(): String = when (carLifeProfile) {
        CarLifeProfile.XIAOMI -> "小米 CarWith"
        CarLifeProfile.OPPO -> "OPPO Car+"
        CarLifeProfile.GENERIC -> "通用 CarLife"
    }

    private fun profileLabel(profile: CarLifeProfile): String = when (profile) {
        CarLifeProfile.XIAOMI -> "小米 CarWith 4.1"
        CarLifeProfile.OPPO -> "OPPO Car+ 兼容"
        CarLifeProfile.GENERIC -> "通用兼容"
    }

    private fun keepRunning() {
        if (foreground) return
        startService(Intent(this, ProjectionService::class.java))
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 0, Intent(this, ProjectionService::class.java).setAction(STOP), PendingIntent.FLAG_IMMUTABLE)
        val notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.ic_menu_slideshow)
            .setContentTitle("CarWithin")
            .setContentText("车联会话运行中")
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "停止", stop).build())
            .build()
        startForeground(1, notification)
        foreground = true
        setTileActive(true)
        watchThermal()
    }

    private var thermalTick: Runnable? = null
    private var lastThermalStatus = Int.MIN_VALUE

    /**
     * The first projection after a cold start often runs at 40–50 fps and drops to ~15 after a
     * reconnect. Sustained hardware encoding is the usual suspect, so surface the system thermal
     * state in the log: if it climbs to MODERATE/SEVERE at the same time the frame rate falls,
     * the decoder/encoder is being clock-limited rather than the link stalling.
     */
    private fun watchThermal() {
        if (thermalTick != null) return
        val tick = object : Runnable {
            override fun run() {
                if (Build.VERSION.SDK_INT >= 29) {
                    val power = getSystemService(PowerManager::class.java)
                    val status = runCatching { power?.currentThermalStatus ?: -1 }.getOrDefault(-1)
                    if (status != lastThermalStatus) {
                        lastThermalStatus = status
                        record("系统温控：${thermalLabel(status)}" +
                            if (status >= PowerManager.THERMAL_STATUS_MODERATE)
                                "（持续编码可能被降频，帧率会明显下降）" else "")
                    }
                }
                main.postDelayed(this, 15_000)
            }
        }
        thermalTick = tick
        main.postDelayed(tick, 5_000)
    }

    private fun thermalLabel(status: Int): String = when (status) {
        PowerManager.THERMAL_STATUS_NONE -> "正常"
        PowerManager.THERMAL_STATUS_LIGHT -> "轻度"
        PowerManager.THERMAL_STATUS_MODERATE -> "中度限频"
        PowerManager.THERMAL_STATUS_SEVERE -> "重度限频"
        PowerManager.THERMAL_STATUS_CRITICAL -> "临界"
        PowerManager.THERMAL_STATUS_EMERGENCY -> "紧急"
        PowerManager.THERMAL_STATUS_SHUTDOWN -> "即将关机"
        else -> "未知($status)"
    }

    private fun setTileActive(active: Boolean) {
        if (settings.getBoolean(KEY_TILE_ACTIVE, false) == active) return
        settings.edit().putBoolean(KEY_TILE_ACTIVE, active).apply()
        ProjectionTileService.requestUpdate(this)
    }

    private fun releaseForegroundIfIdle() {
        if (source == null && output == null) {
            setTileActive(false)
            if (foreground) {
                foreground = false
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }
    }

    override fun onDestroy() {
        if (instance === this) instance = null
        setTileActive(false)
        hideOverlay()
        overlay = null
        AudioKeeper.stop()
        output?.stop()
        output = null
        val session = source
        source = null
        session?.close()
        vehicleBle.close()
        p2p.close()
        receiver.shutdownNow()
        sender.shutdown()
        main.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private inner class CarLifeSession(fps: Int, profile: CarLifeProfile, canvasW: Int, canvasH: Int) : CarLifeLink.Callback, H264Decoder.Listener {
        val link = CarLifeLink(this, profile, canvasW, canvasH, fps, state.value.forwardAudio,
            state.value.naviMode.naviType)
        private val surfaceDecoder = SurfaceAvcDecoder(main)
        private var instrumentDecoder: H264Decoder? = null
        private var instrumentWaitingForKey = false
        private var sps: ByteArray? = null
        private var pps: ByteArray? = null
        private var received = 0L
        private var lastReceived = 0L
        private var lastRendered = 0L
        private var lastRequested = 0L
        private var width = canvasW
        private var height = canvasH
        private var lastPts = 0L
        private var lastReport = 0L
        /** 关掉投送音频后仍然收到的媒体帧数（判断 CarWith 有没有真的停掉音频通道）。 */
        private var strayAudioFrames = 0L
        private var closed = false
        @Volatile var hasPicture = false
            private set

        override fun onState(message: String) = dispatch {
            mutableState.update { it.copy(source = message) }
            record(message)
        }

        @Synchronized
        override fun onVideoInit(width: Int, height: Int, fps: Int) {
            if (width !in 16..3840 || height !in 16..2160) {
                dispatch { finishSource(this, "收到不支持的 CarLife 画布 " + width + "×" + height) }
                return
            }
            this.width = width
            this.height = height
            dispatch {
                mutableState.update { it.copy(width = width, height = height) }
                scheduleAutoMap()
            }
            onState("CarLife 已协商 " + width + "×" + height + " · " + fps + " FPS，等待画面")
        }

        @Synchronized
        override fun onVideoFrame(data: ByteArray, timestampSec: Long) {
            if (closed) return
            try {
                val bytes = Avc.annexB(data)
                lastPts = maxOf(lastPts + 1, SystemClock.elapsedRealtimeNanos() / 1000)
                received++
                val key = Avc.hasNal(bytes, 5)
                sps = Avc.parameterSet(bytes, 7) ?: sps
                pps = Avc.parameterSet(bytes, 8) ?: pps
                if (key && sps != null && pps != null && !hasPicture) {
                    hasPicture = true
                    dispatch { record("CarLife 已接收首个完整关键帧") }
                }
                surfaceDecoder.feed(bytes, key, sps, pps, lastPts, width, height)
                feedInstrument(bytes, key)
                report()
            } catch (error: Exception) {
                dispatch { finishSource(this, "CarLife 视频格式异常 · " + error.message) }
            }
        }

        /**
         * 手机端送来的媒体音频（已解密）。这条流以前是被直接丢弃的，所以投屏一开始两边都没声；
         * 现在交给 [CarLifeAudio] 播放，出口按「声音输出」档位选。
         *
         * 关掉「投送音频」后，正常情况这条通道应该一帧都没有（CarWith 的音频通道已被关掉，
         * 声音留在手机上按原生路由播）。如果还在源源不断地送，说明这台 CarWith 没听那个开关，
         * 而它的 loopback 抓取又已经让手机自己静音了——这时候再不补放，用户就是彻底没声。
         * 所以只在「明明关了却还在送」时才由本机接管，正常关闭不会被这条兜底打扰。
         */
        override fun onAudio(data: ByteArray, timestamp: Int) {
            if (closed) return
            if (state.value.forwardAudio) {
                CarLifeAudio.feed(data)
                return
            }
            strayAudioFrames++
            if (!CarLifeAudio.isRunning()) {
                // 抓取已经让手机静音，补放不会和原生输出叠音；攒够约 2 秒再动手，避免偶发帧误判。
                if (strayAudioFrames < 120) return
                CarLifeAudio.start(this@ProjectionService, AudioRoute.SYSTEM) { record(it) }
                record(
                    "投送音频已关，但 CarWith 仍在送 PCM（已 $strayAudioFrames 帧）：这台 CarWith 没接受" +
                        "「关掉音频通道」，声音改由本机补放（否则两端都静音）"
                )
            }
            CarLifeAudio.feed(data)
        }

        override fun onClosed(reason: String) = dispatch { finishSource(this, reason) }

        override fun onDecoderReady(width: Int, height: Int) = Unit
        override fun onDecoderError(message: String) = dispatch {
            stopOutput("仪表转码失败 · " + message)
            record(message)
        }

        override fun onBitmap(bitmap: Bitmap) = preview.update(bitmap)
        override fun onFrameRendered(totalFrames: Long, luminance: Int) = Unit

        @Synchronized
        fun attach(surface: Surface?) {
            if (!closed) surfaceDecoder.attach(surface)
        }

        fun requestFrame() {
            if (!link.isClosed) link.requestKeyframe()
        }

        @Volatile private var instrumentEnabled = false
        private var instrumentSurface: Surface? = null
        private var instrumentSurfaceDecoder: SurfaceAvcDecoder? = null
        private var instrumentDropped = 0L

        /**
         * 直出模式：仪表会话把自己的编码器 Surface 交过来，CarLife 的 H.264 直接硬解到这块
         * Surface，再由 GL 采样进编码器。省掉「YUV→int[]→Bitmap→Canvas→纹理」四步 CPU 拷贝，
         * 1024×484 每帧约省 15–25 ms，这是之前只有 15–25 FPS 的根因。
         * 传 null 表示回退位图模式（直出初始化失败或会话结束）。
         */
        @Synchronized
        fun attachInstrumentSurface(surface: Surface?) {
            if (closed || instrumentSurface === surface) return
            instrumentSurface = surface
            instrumentSurfaceDecoder?.attach(null)
            instrumentSurfaceDecoder = null
            instrumentDropped = 0
            preview.clear()
            if (surface != null) {
                instrumentEnabled = true
                instrumentDecoder?.release()
                instrumentDecoder = null
                val direct = SurfaceAvcDecoder(main)
                direct.attach(surface)
                instrumentSurfaceDecoder = direct
                receiver.execute { requestFrame() }
                dispatch { record("仪表直出通道已挂载（硬件解码 → 编码器），已请求关键帧") }
            } else if (instrumentEnabled && instrumentDecoder == null) {
                // 直出初始化失败：回退位图模式。投屏已停止时不再重建解码器。
                instrumentDecoder = H264Decoder(this)
                instrumentWaitingForKey = true
                receiver.execute { requestFrame() }
            }
        }

        private fun requestFrameSoon() {
            val now = SystemClock.elapsedRealtime()
            if (now - lastRequested < 1500) return
            lastRequested = now
            receiver.execute { requestFrame() }
        }

        @Synchronized
        fun enableInstrument(enabled: Boolean) {
            instrumentEnabled = enabled
            if (instrumentSurfaceDecoder != null) return
            instrumentDecoder?.release()
            instrumentDecoder = if (enabled) H264Decoder(this) else null
            instrumentWaitingForKey = enabled
            preview.clear()
            if (enabled) receiver.execute { requestFrame() }
        }

        private fun feedInstrument(bytes: ByteArray, key: Boolean) {
            val direct = instrumentSurfaceDecoder
            if (direct != null) {
                if (direct.needsKeyFrame && !key) return
                val serial = sps
                val picture = pps
                direct.feed(bytes, key, serial, picture, lastPts, width, height)
                if (direct.dropped > instrumentDropped) {
                    instrumentDropped = direct.dropped
                    requestFrameSoon()
                }
                return
            }
            val decoder = instrumentDecoder ?: return
            var frame = bytes
            if (instrumentWaitingForKey) {
                if (!key) return
                val serial = sps ?: return
                val picture = pps ?: return
                frame = Avc.join(Avc.join(serial, picture), bytes)
                instrumentWaitingForKey = false
            }
            decoder.feed(frame, 0, frame.size, lastPts, width, height)
        }

        private fun report() {
            val now = SystemClock.elapsedRealtime()
            if (lastReport == 0L) {
                lastReport = now
                return
            }
            val duration = now - lastReport
            if (duration < 1000) return
            val rendered = surfaceDecoder.framesRendered
            val actualWidth = surfaceDecoder.width.takeIf { it > 0 } ?: width
            val actualHeight = surfaceDecoder.height.takeIf { it > 0 } ?: height
            val description = String.format(
                java.util.Locale.ROOT,
                "CarLife %d×%d · 接收 %.1f / 预览 %.1f FPS · 解码丢帧 %d · 仪表直出丢帧 %d · 位图丢帧 %d",
                actualWidth, actualHeight,
                (received - lastReceived) * 1000.0 / duration,
                (rendered - lastRendered) * 1000.0 / duration,
                surfaceDecoder.dropped,
                instrumentSurfaceDecoder?.dropped ?: 0L,
                instrumentDecoder?.dropped ?: 0L,
            )
            lastReport = now
            lastReceived = received
            lastRendered = rendered
            android.util.Log.i("CarWithinPreview", description + " · 解码输入丢帧 " + surfaceDecoder.dropped)
            dispatch { mutableState.update { it.copy(source = description, width = actualWidth, height = actualHeight) } }
            // 画布真实尺寸要等首帧解码出来才知道，悬浮窗的高度按它算，这里顺手同步一次（切回主线程改视图）。
            main.post { overlay?.updateAspect() }
            if (surfaceDecoder.needsKeyFrame && now - lastRequested >= 3000) {
                lastRequested = now
                receiver.execute { requestFrame() }
            }
        }

        private fun dispatch(block: () -> Unit) {
            main.post { if (source === this) block() }
        }

        @Synchronized
        fun close() {
            closed = true
            link.stop()
            surfaceDecoder.closeCodec()
            instrumentSurfaceDecoder?.attach(null)
            instrumentSurfaceDecoder = null
            instrumentDecoder?.release()
            instrumentDecoder = null
            preview.clear()
        }
    }

    companion object {
        private const val CHANNEL = "projection"
        private const val STOP = "com.example.carwithin.STOP_PROJECTION"
        internal const val ACTION_TOGGLE = "com.example.carwithin.TOGGLE_PROJECTION"
        internal const val KEY_TILE_ACTIVE = "tile_active"

        /** Log buffer stays small: a chat message can only carry ~10k characters. */
        private const val LOG_LIMIT = 80
        private const val LOG_LINE_MAX = 180
        private const val LOG_EXPORT_MAX = 9_000

        /** Accessibility key capture needs the live service to reuse mapping and touch injection. */
        @Volatile internal var instance: ProjectionService? = null
            private set
    }
}

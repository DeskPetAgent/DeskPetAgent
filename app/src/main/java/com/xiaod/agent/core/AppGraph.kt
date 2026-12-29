package com.xiaod.agent.core

import android.annotation.SuppressLint
import android.content.Context
import com.xiaod.agent.core.data.XiaoDDatabase
import com.xiaod.agent.core.engine.SimulatedAgentExecutor
import com.xiaod.agent.core.llm.DeepSeekAgentExecutor
import com.xiaod.agent.core.llm.DeepSeekClient
import com.xiaod.agent.core.llm.LlmRepository
import com.xiaod.agent.core.llm.WarmPrefixTracker
import com.xiaod.agent.core.state.TaskStateRepository
import com.xiaod.agent.core.voice.VoiceStandbyController
import com.xiaod.agent.notify.NotificationChannels
import com.xiaod.agent.notify.NotificationController
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 进程级依赖容器：Room → Repository → 模拟/DeepSeek 执行器 → Engine。
 * 原生超级岛与通知都从同一份 TaskSnapshot 驱动。
 */
object AppGraph {
    private val exceptionHandler = CoroutineExceptionHandler { _, throwable ->
        android.util.Log.e("XiaoDGraph", "uncaught coroutine failure", throwable)
    }
    private val appScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Default + exceptionHandler,
    )
    private val voiceScope = CoroutineScope(
        SupervisorJob() + Dispatchers.Main.immediate + exceptionHandler,
    )

    lateinit var appContext: Context
        private set
    lateinit var prefs: AppPreferences
        private set
    lateinit var database: XiaoDDatabase
        private set
    lateinit var repository: TaskStateRepository
        private set
    lateinit var executor: SimulatedAgentExecutor
        private set
    lateinit var llm: LlmRepository
        private set
    lateinit var deepSeekClient: DeepSeekClient
        private set
    lateinit var deepSeek: DeepSeekAgentExecutor
        private set
    // 仅持有 ApplicationContext（init 内已取 applicationContext），不持有 Activity，进程级单例常驻安全。
    @SuppressLint("StaticFieldLeak")
    lateinit var notifications: NotificationController
        private set
    // 仅持有 ApplicationContext，不持有 Activity，进程级单例常驻安全。
    @SuppressLint("StaticFieldLeak")
    lateinit var engine: AgentEngine
        private set
    // 仅持有 ApplicationContext，不持有 Activity，进程级单例常驻安全。
    @SuppressLint("StaticFieldLeak")
    lateinit var voice: VoiceStandbyController
        private set
    lateinit var cuaOrchestrator: com.xiaod.agent.core.cua.CuaTurnOrchestrator
        private set

    @Volatile
    private var initialized = false

    @Synchronized
    fun init(context: Context) {
        if (initialized) return
        val app = context.applicationContext
        appContext = app
        prefs = AppPreferences(app)
        // 隐私阻断持久化（P2-2）与令牌交接盒清理（P3-19）：仅普通布尔/原因字符串入 SharedPreferences，令牌只清内存交接盒。
        com.xiaod.agent.core.cua.VisionStreamRuntimeRegistry.attachBlockPersistence(
            loader = { prefs.cuaImageEgressBlocked to prefs.cuaImageEgressBlockReason },
            writer = { blocked, reason -> prefs.setCuaImageEgressBlock(blocked, reason) },
        )
        com.xiaod.agent.core.cua.VisionStreamRuntimeRegistry.setTokenHandoffClearer {
            com.xiaod.agent.service.MediaProjectionTokenHandoff.clearAllExplicitUserStop()
        }
        database = XiaoDDatabase.create(app)
        repository = TaskStateRepository(database = database, scope = appScope)
        llm = LlmRepository(database = database, scope = appScope)
        deepSeekClient = DeepSeekClient()
        executor = SimulatedAgentExecutor(repository = repository, scope = appScope)
        // 方向三跨机型升级：先装配 CUA 动态应用目录与真实编排器，再注入统一 DeepSeek 主大脑工具回调。
        // 常驻目标窗口核验帧源：所有外发给视觉模型的图像都经此窗口截屏通道（高速流仅在本机做变化检测）。
        val accessibilityVisionBridge = com.xiaod.agent.core.cua.CuaRuntimeBridge()
        val compositeVisionProvider = com.xiaod.agent.core.cua.CompositeVisionFrameProvider(
            accessibilityProvider = accessibilityVisionBridge,
            channelSelector = { prefs.cuaVisionCaptureChannel },
            streamActiveChecker = { com.xiaod.agent.core.cua.VisionStreamRuntimeRegistry.isStreamActive() },
            onTrace = { message ->
                android.util.Log.i("XiaoDCuaVision", message)
                appScope.launch { repository.logSystem(message) }
            },
        )
        val cuaBridge = com.xiaod.agent.core.cua.CuaRuntimeBridge(
            postActionStabilityHook = com.xiaod.agent.core.cua.StreamPostActionStabilityHook { quietWindowMs, maxWaitMs ->
                // 轻量读非凭据布尔/通道枚举，避免每 100ms 触发 Keystore AES 解密（P3-17）。
                if (!compositeVisionProvider.isStreamActiveNow(prefs.cuaVisionEnabled, prefs.cuaVisionCaptureChannel)) {
                    false
                } else {
                    // 高速流只在本机做变化检测：从动作下发起按透传的 quietWindowMs（默认 350ms）计静默，超时未确认或 meta==null 返回 false
                    // 回落无障碍窗口稳定等待（不虚报已稳定）；模型外发图仍由窗口截屏通道独立获取。
                    com.xiaod.agent.core.cua.awaitLocalStreamVisualSettled(
                        latestMetaProvider = { compositeVisionProvider.latestStreamMeta() },
                        isStillActive = {
                            compositeVisionProvider.isStreamActiveNow(
                                prefs.cuaVisionEnabled,
                                prefs.cuaVisionCaptureChannel,
                            )
                        },
                        clockMs = { android.os.SystemClock.elapsedRealtime() },
                        quietWindowMs = quietWindowMs,
                        maxWaitMs = minOf(
                            maxWaitMs,
                            com.xiaod.agent.core.cua.StreamDHashStabilityPolicy.MAX_WAIT_MS,
                        ),
                    )
                }
            },
        )
        val cuaPackageResolver = com.xiaod.agent.core.cua.AndroidPackageResolver(app)
        val cuaLauncher = com.xiaod.agent.core.cua.AppLaunchExecutor(
            resolver = cuaPackageResolver,
            driver = com.xiaod.agent.core.cua.AndroidAppLaunchDriver(app),
            probe = com.xiaod.agent.core.cua.AccessibilityForegroundProbe(),
        )
        val cuaPipeline = com.xiaod.agent.core.cua.CuaPipelineExecutor(
            screenProvider = cuaBridge,
            driver = cuaBridge,
            guide = cuaBridge,
            ledger = com.xiaod.agent.core.cua.RepositoryCuaLedgerSink(repository),
            appLauncher = cuaLauncher,
        )
        val textRilClient = com.xiaod.agent.core.cua.DeepSeekCuaRilClient(
            client = deepSeekClient,
            configProvider = { prefs.deepSeekConfig() },
        )
        val visionRilClient = com.xiaod.agent.core.cua.VisionCuaRilClient(
            client = DeepSeekClient(serviceLabel = com.xiaod.agent.core.cua.VisionCuaRilClient.SERVICE_LABEL),
            visionConfigProvider = { prefs.cuaVisionConfig() },
        )
        val hybridRilClient = com.xiaod.agent.core.cua.HybridCuaRilClient(
            visionClient = visionRilClient,
            textClient = textRilClient,
            visionConfigProvider = { prefs.cuaVisionConfig() },
            onFallback = { message ->
                android.util.Log.w("XiaoDCuaVision", message)
                appScope.launch { repository.logSystem(message) }
            },
        )
        val orchestrator = com.xiaod.agent.core.cua.CuaTurnOrchestrator(
            screenProvider = cuaBridge,
            guide = cuaBridge,
            pipeline = cuaPipeline,
            appLauncher = cuaLauncher,
            packageResolver = cuaPackageResolver,
            modelClient = hybridRilClient,
            taskHost = com.xiaod.agent.core.cua.RepositoryCuaTaskHost(repository),
            scope = appScope,
            visionConfigProvider = { prefs.cuaVisionConfig() },
            visionFrameProvider = compositeVisionProvider,
        )
        deepSeek = DeepSeekAgentExecutor(
            repository = repository,
            llm = llm,
            client = deepSeekClient,
            configProvider = { prefs.deepSeekConfig() },
            scope = appScope,
            allowCrossTaskContextProvider = { prefs.allowCrossTaskContext },
            warmPrefixTracker = WarmPrefixTracker(),
            installedAppsProvider = { cuaPackageResolver.installedLaunchableApps() },
            accessibilityReadyProvider = { com.xiaod.agent.core.cua.XiaoDAccessibilityService.isConnected() },
            phoneControlDispatcher = { request -> orchestrator.dispatchFromMainBrain(request) },
        )
        NotificationChannels.ensure(app)
        notifications = NotificationController(app, prefs)
        engine = AgentEngine(
            context = app,
            repository = repository,
            executor = executor,
            deepSeek = deepSeek,
            llm = llm,
            prefs = prefs,
            notifications = notifications,
            scope = appScope,
        )
        voice = VoiceStandbyController(
            context = app,
            prefs = prefs,
            repository = repository,
            submitUserMessage = engine::submitUserMessage,
            scope = voiceScope,
        )
        cuaOrchestrator = orchestrator
        engine.cuaExecutor = cuaPipeline
        engine.cuaOrchestrator = orchestrator
        com.xiaod.agent.core.cua.XiaoDAccessibilityService.onHardStopListener = { trigger ->
            orchestrator.onHardStop(trigger)
        }
        llm.start()
        repository.start()
        engine.start()
        initialized = true
        // 冷启动零同步扫包：真实本机应用数量在后台异步热身刷新，不阻塞主线程。
        orchestrator.refreshInstalledAppIndexAsync()
    }
}

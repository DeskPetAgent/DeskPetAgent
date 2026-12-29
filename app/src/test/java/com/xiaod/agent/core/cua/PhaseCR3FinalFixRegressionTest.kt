package com.xiaod.agent.core.cua

import android.content.Intent
import com.xiaod.agent.core.llm.DeepSeekApiException
import com.xiaod.agent.core.llm.DeepSeekClient
import com.xiaod.agent.core.llm.DeepSeekConfig
import com.xiaod.agent.core.llm.DeepSeekMessage
import com.xiaod.agent.core.llm.DeepSeekRequest
import com.xiaod.agent.core.llm.redactSecrets
import com.xiaod.agent.service.MediaProjectionTokenHandoff
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.lang.reflect.Proxy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * Codex R3 独立终审（master@26c09a5）三项定点 P2 回归测试：
 * - R3-FINAL-P2-01：真实 `CuaTurnOrchestrator.emergencyStop()` 作废急停前已签发及已领取未注册的投屏令牌，
 *   且不误删普通清帧、切干跑、旧会话停流及急停后的重新授权；
 * - R3-FINAL-P2-02：统一锁边界下「创建中撤销 / 重授权 / 迟到回调与迟到释放闭包」的精确单次释放与零残留；
 * - R3-FINAL-P2-03：HTTP 400/402/透传错误码中的 JSON/转义/多段/未闭合敏感字段完整脱敏与固定文案兜底。
 */
class PhaseCR3FinalFixRegressionTest {

    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        VisionStreamRuntimeRegistry.resetForTests()
        MediaProjectionTokenHandoff.clockElapsedMs = { 1_000L }
        MediaProjectionTokenHandoff.clearAllExplicitUserStop()
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
        MediaProjectionTokenHandoff.clearAllExplicitUserStop()
        VisionStreamRuntimeRegistry.resetForTests()
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> noopProxy(clazz: Class<T>): T = Proxy.newProxyInstance(
        clazz.classLoader,
        arrayOf(clazz),
    ) { _, method, _ ->
        when (method.returnType) {
            Boolean::class.javaPrimitiveType -> false
            Int::class.javaPrimitiveType -> 0
            Long::class.javaPrimitiveType -> 0L
            else -> null
        }
    } as T

    private fun buildProductionOrchestrator(): Pair<CuaTurnOrchestrator, CompositeVisionFrameProvider> {
        VisionStreamRuntimeRegistry.setTokenHandoffClearer {
            MediaProjectionTokenHandoff.clearAllExplicitUserStop()
        }
        val provider = CompositeVisionFrameProvider(
            accessibilityProvider = noopProxy(CuaVisionFrameProvider::class.java),
            channelSelector = { CuaVisionCaptureChannel.MEDIA_PROJECTION_STREAM },
            streamActiveChecker = { VisionStreamRuntimeRegistry.isStreamActive() },
        )
        val resolver = noopProxy(PackageResolver::class.java)
        val launcher = AppLaunchExecutor(
            resolver = resolver,
            driver = noopProxy(AppLaunchDriver::class.java),
            probe = noopProxy(ForegroundProbe::class.java),
            timeoutMs = 8_000L,
            pollIntervalMs = 150L,
            sleeper = { },
        )
        val screen = noopProxy(CuaScreenProvider::class.java)
        val guide = noopProxy(CuaGuideRenderer::class.java)
        val pipeline = CuaPipelineExecutor(
            screenProvider = screen,
            driver = noopProxy(CuaActionDriver::class.java),
            guide = guide,
            ledger = noopProxy(CuaLedgerSink::class.java),
            appLauncher = launcher,
        )
        val orchestrator = CuaTurnOrchestrator(
            screenProvider = screen,
            guide = guide,
            pipeline = pipeline,
            appLauncher = launcher,
            packageResolver = resolver,
            modelClient = noopProxy(CuaRilModelClient::class.java),
            taskHost = noopProxy(CuaTaskHost::class.java),
            scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined),
            maxTurns = 8,
            accessibilityConnectedProvider = { false },
            visionConfigProvider = { CuaVisionConfig() },
            visionFrameProvider = provider,
        )
        return orchestrator to provider
    }

    // =========================================================================
    // R3-FINAL-P2-01：显式急停作废待领取 & 已领取未注册令牌，同时保护普通路径
    // =========================================================================

    @Test
    fun `R3-FINAL-P2-01 real emergencyStop revokes pending token and allows fresh offer afterwards`() {
        val (orchestrator, provider) = buildProductionOrchestrator()

        // 1) 对照：普通清帧（切干跑/打断）保留待领取授权令牌
        MediaProjectionTokenHandoff.offer(-1, Intent())
        provider.clearStreamFramesNow("切换干跑预览")
        assertTrue("普通清帧绝不能清掉待领取令牌", MediaProjectionTokenHandoff.hasPendingToken())
        assertNotNull(MediaProjectionTokenHandoff.takeEntry())

        // 2) 先发后急停：真实 orchestrator.emergencyStop() 必须作废待领取令牌
        MediaProjectionTokenHandoff.offer(-1, Intent())
        assertTrue(MediaProjectionTokenHandoff.hasPendingToken())
        orchestrator.emergencyStop()
        assertFalse("急停后 hasPendingToken 必须为 false", MediaProjectionTokenHandoff.hasPendingToken())
        assertNull("急停后 takeEntry 必须返回 null", MediaProjectionTokenHandoff.takeEntry())

        // 3) 先急停再重新授权：新令牌获得更高急停代次，可正常领取恰好一次
        val freshSeq = MediaProjectionTokenHandoff.offer(-1, Intent())
        assertTrue(MediaProjectionTokenHandoff.hasPendingToken())
        val taken = MediaProjectionTokenHandoff.takeEntry()
        assertNotNull("急停后重新授权必须可领取", taken)
        assertEquals(freshSeq, taken!!.offerSeq)
        assertEquals(VisionStreamRuntimeRegistry.emergencyStopGeneration(), taken.offeredAtEmergencyStopGen)
        assertNull("单次令牌不可二次领取", MediaProjectionTokenHandoff.takeEntry())
    }

    @Test
    fun `R3-FINAL-P2-01 emergencyStop during taken-but-unregistered startup window blocks activation`() {
        val (orchestrator, _) = buildProductionOrchestrator()

        // 模拟服务已从交接盒 takeEntry()，正卡在注册活跃会话之前的启动窗口
        val offerSeq = MediaProjectionTokenHandoff.offer(-1, Intent())
        val taken = requireNotNull(MediaProjectionTokenHandoff.takeEntry())
        assertEquals(offerSeq, taken.offerSeq)

        // 窗口内用户触发真实急停
        orchestrator.emergencyStop()

        // 启动线程走到注册点：registerActiveIfCurrent 必须拒绝且绝不发布 running=true
        val handle = object : CuaStreamRuntimeHandle {
            override fun isStreamSessionActive(): Boolean = true
            override fun latestStreamFrameMeta(): StreamFrameMeta? = null
            override fun clearStreamFramesNow(reason: String) = Unit
            override fun stopStreamAndReleaseProjection(reason: String) = Unit
        }
        val registered = VisionStreamRuntimeRegistry.registerActiveIfCurrent(
            handle = handle,
            intervalMs = 200L,
            message = "running",
            expectedEmergencyStopGen = taken.offeredAtEmergencyStopGen,
        )
        assertFalse("启动窗口内发生急停，绝不可注册为活跃会话", registered)
        assertFalse("绝不可发布 running=true 状态", VisionStreamRuntimeRegistry.uiStatus.value.running)
        assertFalse("绝不可发布 sessionActive=true 状态", VisionStreamRuntimeRegistry.uiStatus.value.sessionActive)
        assertFalse(VisionStreamRuntimeRegistry.isStreamActive())

        // 随后用户重新授权：新代次注册应恢复正常
        MediaProjectionTokenHandoff.offer(-1, Intent())
        val freshTaken = requireNotNull(MediaProjectionTokenHandoff.takeEntry())
        val registeredFresh = VisionStreamRuntimeRegistry.registerActiveIfCurrent(
            handle = handle,
            intervalMs = 200L,
            message = "fresh running",
            expectedEmergencyStopGen = freshTaken.offeredAtEmergencyStopGen,
        )
        assertTrue(registeredFresh)
        assertTrue(VisionStreamRuntimeRegistry.uiStatus.value.running)
    }

    @Test
    fun `R3-FINAL-P2-01 old session stop and dry-run switch still preserve newer pending authorization`() {
        val (orchestrator, provider) = buildProductionOrchestrator()
        val oldSeq = MediaProjectionTokenHandoff.offer(-1, Intent())
        assertNotNull(MediaProjectionTokenHandoff.takeEntry())

        // 用户刚重新授权，新令牌进入交接盒
        val newSeq = MediaProjectionTokenHandoff.offer(-1, Intent())
        assertTrue(newSeq > oldSeq)

        // 模拟切干跑（clearStreamFramesNow）与旧会话本地停流（clearBefore(oldSeq + 1) + stopStreamSession）
        orchestrator.onHardStop(CuaLifecycleGuard.Trigger.TASK_CANCELLED)
        provider.stopStreamSession("旧会话异常停流")
        MediaProjectionTokenHandoff.clearBefore(oldSeq + 1)

        assertTrue("切干跑与旧会话停流绝不能误删更新序号的新授权", MediaProjectionTokenHandoff.hasPendingToken())
        val taken = MediaProjectionTokenHandoff.takeEntry()
        assertNotNull(taken)
        assertEquals(newSeq, taken!!.offerSeq)
    }

    // =========================================================================
    // R3-FINAL-P2-02：统一锁边界创建中撤销、重授权与迟到回调/闭包交错验证
    // =========================================================================

    private class FakeResource(val tag: String) {
        val releaseCount = AtomicInteger(0)
        fun release() {
            releaseCount.incrementAndGet()
        }
    }

    private class SessionSlot {
        val lock = Any()
        var destroyed = false
        var guard = ScreenVisionStreamSessionGuard()
        var projection: FakeResource? = null
        var reader: FakeResource? = null
        var display: FakeResource? = null

        data class Snapshot(
            val projection: FakeResource?,
            val reader: FakeResource?,
            val display: FakeResource?,
        )

        fun detachIfCurrent(expectedGuard: ScreenVisionStreamSessionGuard?): Snapshot? = synchronized(lock) {
            if (expectedGuard != null && guard !== expectedGuard) return null
            if (projection == null && reader == null && display == null) return null
            val snap = Snapshot(projection, reader, display)
            projection = null
            reader = null
            display = null
            snap
        }

        fun releaseSnapshot(snap: Snapshot) {
            snap.display?.release()
            snap.reader?.release()
            snap.projection?.release()
        }
    }

    @Test
    fun `R3-FINAL-P2-02 revocation during display creation releases projection reader display once each with zero residue`() {
        val slot = SessionSlot()
        val g1 = slot.guard
        assertTrue(g1.onForegroundEntered())
        assertTrue(g1.consumeTokenForProjection())
        val p1 = FakeResource("proj-1")
        synchronized(slot.lock) { slot.projection = p1 }
        assertTrue(g1.onCallbackRegistered())

        val displayCreatedLatch = CountDownLatch(1)
        val stopCompletedLatch = CountDownLatch(1)
        val deferredClosures = ArrayList<() -> Unit>()
        var createdReader: FakeResource? = null
        var createdDisplay: FakeResource? = null

        val stopThread = Thread {
            assertTrue(displayCreatedLatch.await(5, TimeUnit.SECONDS))
            // 模拟系统 onStop 在 display 创建完成、尚未发布写回字段时触发
            val accepted = synchronized(slot.lock) {
                if (StreamCallbackIdentityGuard.shouldIgnore(
                        destroyed = slot.destroyed,
                        currentGuard = slot.guard,
                        callbackGuard = g1,
                        currentProjection = slot.projection,
                        callbackProjection = p1,
                        currentGuardStopped = slot.guard.isTerminalStopped(),
                    )
                ) {
                    false
                } else {
                    g1.stop()
                    true
                }
            }
            assertTrue(accepted)
            DeferredReleaseScheduler.detachAndSchedule(
                lock = slot.lock,
                detach = { slot.detachIfCurrent(g1) },
                release = { slot.releaseSnapshot(it) },
                onCurrentThread = false,
                post = { block -> synchronized(deferredClosures) { deferredClosures.add(block) } },
            )
            stopCompletedLatch.countDown()
        }
        stopThread.start()

        val published = StreamSessionDisplayPublisher.createAndPublish(
            lock = slot.lock,
            isEligibleBeforeCreate = {
                !slot.destroyed &&
                    slot.projection === p1 &&
                    slot.guard.currentState() == ScreenVisionStreamSessionGuard.State.CALLBACK_REGISTERED &&
                    !slot.guard.isTerminalStopped()
            },
            createReader = { FakeResource("reader-1").also { createdReader = it } },
            createDisplay = { _ ->
                FakeResource("display-1").also { createdDisplay = it }.also {
                    displayCreatedLatch.countDown()
                    assertTrue(stopCompletedLatch.await(5, TimeUnit.SECONDS))
                }
            },
            tryPublishLocked = { r, d ->
                val ok = !slot.destroyed &&
                    slot.guard === g1 &&
                    slot.projection === p1 &&
                    slot.guard.currentState() == ScreenVisionStreamSessionGuard.State.CALLBACK_REGISTERED &&
                    !slot.guard.isTerminalStopped()
                if (ok) {
                    slot.reader = r
                    slot.display = d
                }
                ok
            },
            releaseReader = { it.release() },
            releaseDisplay = { it.release() },
        )
        stopThread.join(5_000L)

        // 模拟后续 init-failed 停止与 onDestroy 以及排队的释放闭包执行
        assertFalse("创建期间已被撤销，绝不得发布到共享字段", published)
        assertFalse("onVirtualDisplayReady 必须返回 false，不出现假运行态", g1.onVirtualDisplayReady())
        DeferredReleaseScheduler.detachAndSchedule(
            lock = slot.lock,
            detach = { slot.detachIfCurrent(g1) },
            release = { slot.releaseSnapshot(it) },
            onCurrentThread = true,
            post = null,
        )
        synchronized(deferredClosures) { deferredClosures.toList() }.forEach { it() }
        synchronized(slot.lock) { slot.destroyed = true }
        DeferredReleaseScheduler.detachAndSchedule(
            lock = slot.lock,
            detach = { slot.detachIfCurrent(null) },
            release = { slot.releaseSnapshot(it) },
            onCurrentThread = true,
            post = null,
        )

        assertEquals("projection 恰好释放 1 次", 1, p1.releaseCount.get())
        assertEquals("reader 恰好释放 1 次", 1, createdReader!!.releaseCount.get())
        assertEquals("display 恰好释放 1 次", 1, createdDisplay!!.releaseCount.get())
        synchronized(slot.lock) {
            assertNull("projection 字段归空", slot.projection)
            assertNull("reader 字段归空", slot.reader)
            assertNull("display 字段归空", slot.display)
        }
    }

    @Test
    fun `R3-FINAL-P2-02 re-authorization after old revocation is immune to late callback and late release closure`() {
        val slot = SessionSlot()
        val g1 = slot.guard
        val p1 = FakeResource("proj-1")
        val r1 = FakeResource("reader-1")
        val d1 = FakeResource("display-1")
        assertTrue(g1.onForegroundEntered())
        assertTrue(g1.consumeTokenForProjection())
        assertTrue(g1.onCallbackRegistered())
        synchronized(slot.lock) {
            slot.projection = p1
            slot.reader = r1
            slot.display = d1
        }
        assertTrue(g1.onVirtualDisplayReady())

        // 旧会话触发停止并把释放闭包排到主线程队列（尚未执行）
        val queuedOldClosures = ArrayList<() -> Unit>()
        synchronized(slot.lock) { g1.stop() }
        val scheduled = DeferredReleaseScheduler.detachAndSchedule(
            lock = slot.lock,
            detach = { slot.detachIfCurrent(g1) },
            release = { slot.releaseSnapshot(it) },
            onCurrentThread = false,
            post = { queuedOldClosures.add(it) },
        )
        assertTrue(scheduled)

        // 在旧释放闭包执行前，用户重新授权并建立全新会话 g2
        val g2 = ScreenVisionStreamSessionGuard()
        val p2 = FakeResource("proj-2")
        val r2 = FakeResource("reader-2")
        val d2 = FakeResource("display-2")
        assertTrue(g2.onForegroundEntered())
        assertTrue(g2.consumeTokenForProjection())
        assertTrue(g2.onCallbackRegistered())
        synchronized(slot.lock) {
            slot.guard = g2
            slot.projection = p2
            slot.reader = r2
            slot.display = d2
        }
        assertTrue(g2.onVirtualDisplayReady())

        // ① 旧会话迟到 onStop 回调到达：身份守卫必须忽略，绝不触碰 g2
        val staleIgnored = synchronized(slot.lock) {
            StreamCallbackIdentityGuard.shouldIgnore(
                destroyed = slot.destroyed,
                currentGuard = slot.guard,
                callbackGuard = g1,
                currentProjection = slot.projection,
                callbackProjection = p1,
                currentGuardStopped = slot.guard.isTerminalStopped(),
            )
        }
        assertTrue("旧会话迟到回调必须被忽略", staleIgnored)
        assertNull("旧 guard 不可摘取新会话对象", slot.detachIfCurrent(g1))

        // ② 旧会话排队中的释放闭包此时才执行：只释放 p1/r1/d1，新会话 p2/r2/d2 完好无损
        queuedOldClosures.forEach { it() }
        assertEquals(1, p1.releaseCount.get())
        assertEquals(1, r1.releaseCount.get())
        assertEquals(1, d1.releaseCount.get())
        assertEquals(0, p2.releaseCount.get())
        assertEquals(0, r2.releaseCount.get())
        assertEquals(0, d2.releaseCount.get())
        synchronized(slot.lock) {
            assertSame(g2, slot.guard)
            assertSame(p2, slot.projection)
            assertSame(r2, slot.reader)
            assertSame(d2, slot.display)
        }
        assertFalse(g2.isTerminalStopped())
    }

    // =========================================================================
    // R3-FINAL-P2-03：HTTP 错误链与敏感字段完整值脱敏（含转义、多段、未闭合兜底）
    // =========================================================================

    private fun testClientConfig(apiKey: String = "DUMMY_REDACT_CONTROL"): DeepSeekConfig = DeepSeekConfig(
        apiKey = apiKey,
        baseUrl = server.url("/").toString().trimEnd('/'),
        model = "deepseek-chat",
        offlineMode = false,
    )

    private fun runHttpErrorThroughChat(statusCode: Int, rawErrorMessage: String, apiKey: String = "DUMMY_REDACT_CONTROL"): String {
        val body = JSONObject()
            .put("error", JSONObject().put("message", rawErrorMessage))
            .toString()
        server.enqueue(
            MockResponse()
                .setResponseCode(statusCode)
                .setHeader("Content-Type", "application/json")
                .setBody(body),
        )
        val err = assertThrows(DeepSeekApiException::class.java) {
            runBlocking {
                DeepSeekClient().chat(
                    testClientConfig(apiKey),
                    DeepSeekRequest("deepseek-chat", listOf(DeepSeekMessage("user", "ping"))),
                )
            }
        }
        assertEquals(statusCode, err.statusCode)
        // 模拟 DeepSeekAgentExecutor failTask 路径再次调用 redactSecrets
        return redactSecrets(err.userMessage)
    }

    @Test
    fun `R3-FINAL-P2-03 http 400 402 and passthrough codes completely redact quoted sensitive values with delimiters and escapes`() {
        val key = "DUMMY_REDACT_CONTROL"
        val payloads = listOf(
            """{"password":"sampleFORMARKER"}""",
            """{"password":"sample FORMARKER"}""",
            """{"pwd":"sample,FORMARKER"}""",
            """{"passwd":"sample&FORMARKER"}""",
            """{"password":"sample;FORMARKER"}""",
            """{"password":"sample\"FORMARKER"}""",
            """{"password":"$key"}""",
            """{\"password\":\"sample\\\"FORMARKER\"}""",
            """{\"token\":\"Bearer part1 part2 FORMARKER\"}""",
            """{'secret':'single quote FORMARKER'}""",
            """{"password":["part1","FORMARKER"]}""",
        )
        val codes = listOf(400, 402, 418)
        for (code in codes) {
            for (payload in payloads) {
                val redacted = runHttpErrorThroughChat(code, payload, apiKey = key)
                assertFalse("code=$code payload=$payload leaked marker in: $redacted", redacted.contains("FORMARKER"))
                assertFalse("code=$code payload=$payload leaked key in: $redacted", redacted.contains(key))
                assertTrue("code=$code payload=$payload missing mask in: $redacted", redacted.contains("****"))
            }
        }
    }

    @Test
    fun `R3-FINAL-P2-03 unclosed sensitive field quote falls back to fixed status message with zero leaked tail`() {
        val unclosedCases = listOf(
            400 to """{"password":"truncated secret FORMARKER""",
            402 to """{"pwd":"part1,part2 FORMARKER""",
            422 to """{\"passwd\":\"nested unclosed FORMARKER""",
        )
        for ((code, payload) in unclosedCases) {
            val out = runHttpErrorThroughChat(code, payload)
            assertFalse("unclosed payload must not leak marker: $out", out.contains("FORMARKER"))
            assertFalse("unclosed payload must omit upstream diagnostic fragment: $out", out.contains("truncated"))
            assertFalse("unclosed payload must omit ambiguous raw JSON: $out", out.contains("{"))
        }
        // 直接调用 redactSecrets 也必须 fail-closed 掩码至串尾，不残留任何字符
        val direct = redactSecrets("""{"password":"unclosed tail FORMARKER""")
        assertFalse(direct.contains("FORMARKER"))
        assertTrue(direct.contains("****"))
    }

    @Test
    fun `R3-FINAL-P2-03 preserves normal prose, safe sibling fields, data uri priority, and linear time`() {
        // 1) 普通自然语言句子不误伤
        val prose1 = "invalid password format, please retry"
        assertEquals(prose1, redactSecrets(prose1))
        val prose2 = "The secret token expired before verification"
        assertEquals(prose2, redactSecrets(prose2))

        // 2) 以转义反斜线 \\ 结尾的引号值后紧跟安全字段：安全字段保留，敏感值清空
        val sibling = redactSecrets("""{"password":"secret\\","detail":"SAFE_DETAIL"}""")
        assertFalse(sibling.contains("secret"))
        assertTrue(sibling.contains("SAFE_DETAIL"))

        // 3) data:image URI 与完整配置 Key 优先脱敏不退化
        val key = "custom.key:with/specials#99"
        val combined = """{"img":"data:image/jpeg;base64,QUJDREVGR0hJSktMTU5P","password":"$key FORMARKER"}"""
        val out = runHttpErrorThroughChat(400, combined, apiKey = key)
        assertTrue(out.contains("[REDACTED_IMAGE_DATA]"))
        assertFalse(out.contains("QUJDREVGR0hJSktMTU5P"))
        assertFalse(out.contains(key))
        assertFalse(out.contains("FORMARKER"))

        // 4) 200KB 对抗重复转义引号线性耗时验证（无 ReDoS / 无 SOE）
        val huge = """{"password":"${"a\\\"".repeat(50_000)}FORMARKER"}"""
        val started = System.nanoTime()
        val hugeRedacted = redactSecrets(huge)
        val elapsedMs = (System.nanoTime() - started) / 1_000_000L
        assertEquals("""{"password":"****"}""", hugeRedacted)
        assertTrue("linear scanner took ${elapsedMs}ms", elapsedMs < 2_000L)
    }
}

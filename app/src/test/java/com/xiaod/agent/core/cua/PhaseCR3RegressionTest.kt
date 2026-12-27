package com.xiaod.agent.core.cua

import android.content.Intent
import com.xiaod.agent.core.llm.DeepSeekClient
import com.xiaod.agent.core.llm.LlmMessage
import com.xiaod.agent.core.llm.redactSecrets
import com.xiaod.agent.core.model.ActionSource
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.service.MediaProjectionTokenHandoff
import com.xiaod.agent.ui.VisionStreamUiPolicy
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Round 3 全量开放审计整改（R3）新增 JVM 回归测试：
 * - P2-1 冷启动恢复核对卡保留 / 普通无凭证 CUA 卡仍取消（`CuaTaskRecoveryPolicy.decideResume` 决策层）；
 * - P2-2 中断核对核实成功后的宽判据路由（`UncertainRecoveryRouting`，CUA 来源绝不进游标恢复/模拟器）；
 * - P2-4 令牌交接盒归属化（offerSeq / clearBefore / TTL / 清帧与停流不误删新令牌 / 并发不丢最新令牌）；
 * - P3-01 确认凭证只读预判不消费；P3-07 权限包厂商前缀；P3-08 扫描器畸形参数/逗号值脱敏与线性；
 * - P3-10 redactSecrets 覆盖 password/passwd/pwd；P3-13 已停流阻断态不再显示停止按钮。
 */
class PhaseCR3RegressionTest {

    @Before
    fun setUp() {
        CuaConfirmationRegistry.clear()
        VisionStreamRuntimeRegistry.resetForTests()
        MediaProjectionTokenHandoff.clearAllExplicitUserStop()
        MediaProjectionTokenHandoff.clockElapsedMs = { 1_000L }
    }

    @After
    fun tearDown() {
        CuaConfirmationRegistry.clear()
        VisionStreamRuntimeRegistry.resetForTests()
        MediaProjectionTokenHandoff.clearAllExplicitUserStop()
        MediaProjectionTokenHandoff.clockElapsedMs = { android.os.SystemClock.elapsedRealtime() }
    }

    // ------------------------------------------------------------------
    // P2-1：冷启动恢复核对卡保留 vs 普通 CUA 卡仍诚实取消
    // ------------------------------------------------------------------

    @Test
    fun `R3 P2-1 decideResume preserves uncertainRecovery card while normal stale CUA card is still cancelled`() {
        // 恢复流程建出的核对卡（uncertainRecovery=true，不写内存 Registry）：冷启动 ensureExecution 必须原地保留。
        assertEquals(
            CuaTaskRecoveryPolicy.Action.KEEP_UNCERTAIN_VERIFICATION,
            CuaTaskRecoveryPolicy.decideResume(
                phase = TaskPhase.WAITING_CONFIRMATION,
                isCuaTask = true,
                orchestratorActiveForTask = false,
                hasLiveCuaPending = false,
                activeConfirmationUncertainRecovery = true,
            ),
        )
        // 即便阶段/标记都看似普通 CUA 卡，只要当前卡是 uncertainRecovery，也绝不走 CANCEL_STALE_CUA。
        assertEquals(
            CuaTaskRecoveryPolicy.Action.KEEP_UNCERTAIN_VERIFICATION,
            CuaTaskRecoveryPolicy.decideResume(
                phase = TaskPhase.RUNNING_BACKGROUND,
                isCuaTask = false,
                orchestratorActiveForTask = false,
                hasLiveCuaPending = false,
                activeConfirmationUncertainRecovery = true,
            ),
        )
        // 阶段 A 安全策略不破：普通无内存凭证的 CUA 卡（非 uncertainRecovery）重启后仍诚实取消，绝不交模拟器。
        assertEquals(
            CuaTaskRecoveryPolicy.Action.CANCEL_STALE_CUA,
            CuaTaskRecoveryPolicy.decideResume(
                phase = TaskPhase.WAITING_CONFIRMATION,
                isCuaTask = true,
                orchestratorActiveForTask = false,
                hasLiveCuaPending = false,
                activeConfirmationUncertainRecovery = false,
            ),
        )
        // 普通 CUA 卡带活凭证仍保持等待；编排器活跃仍归编排器；非 CUA 任务仍走普通恢复。
        assertEquals(
            CuaTaskRecoveryPolicy.Action.KEEP_WAITING_CONFIRMATION,
            CuaTaskRecoveryPolicy.decideResume(
                phase = TaskPhase.WAITING_CONFIRMATION,
                isCuaTask = true,
                orchestratorActiveForTask = false,
                hasLiveCuaPending = true,
                activeConfirmationUncertainRecovery = false,
            ),
        )
        assertEquals(
            CuaTaskRecoveryPolicy.Action.OWNED_BY_ORCHESTRATOR,
            CuaTaskRecoveryPolicy.decideResume(
                phase = TaskPhase.RUNNING_BACKGROUND,
                isCuaTask = true,
                orchestratorActiveForTask = true,
                hasLiveCuaPending = false,
                activeConfirmationUncertainRecovery = false,
            ),
        )
        assertEquals(
            CuaTaskRecoveryPolicy.Action.FALLBACK_NORMAL,
            CuaTaskRecoveryPolicy.decideResume(
                phase = TaskPhase.RUNNING_BACKGROUND,
                isCuaTask = false,
                orchestratorActiveForTask = false,
                hasLiveCuaPending = false,
                activeConfirmationUncertainRecovery = false,
            ),
        )
    }

    // ------------------------------------------------------------------
    // P2-2：核实成功后的宽判据路由
    // ------------------------------------------------------------------

    @Test
    fun `R3 P2-2 UncertainRecoveryRouting closes CUA sources honestly and never sends them to simulator or cleared cursor`() {
        // CUA 标记任务（标题/步骤命中 CuaTaskMarker）。
        assertEquals(
            UncertainRecoveryRouting.Route.CUA_HONEST_CLOSE,
            UncertainRecoveryRouting.decide(
                isCuaMarkerTask = true,
                cardStepIdIsCua = false,
                hasHandoverRecord = false,
                deepSeekSession = false,
                hasConfirmation = true,
            ),
        )
        // 核对卡 stepId 为 cua_ 前缀（重启后内存登记表丢失仍可凭 DB 卡识别），即便存在 DeepSeek 会话也绝不走工具游标恢复。
        assertEquals(
            UncertainRecoveryRouting.Route.CUA_HONEST_CLOSE,
            UncertainRecoveryRouting.decide(
                isCuaMarkerTask = false,
                cardStepIdIsCua = true,
                hasHandoverRecord = false,
                deepSeekSession = true,
                hasConfirmation = true,
            ),
        )
        // 主对话 operate_phone 已移交任务（游标已清空、标题/步骤不命中 CUA 标记）：靠 dispatched_to_cua 记录识别为 CUA 来源。
        assertEquals(
            UncertainRecoveryRouting.Route.CUA_HONEST_CLOSE,
            UncertainRecoveryRouting.decide(
                isCuaMarkerTask = false,
                cardStepIdIsCua = false,
                hasHandoverRecord = true,
                deepSeekSession = true,
                hasConfirmation = true,
            ),
        )
        // 普通 DeepSeek 外部动作（仍有完整游标）保持既有 launchConfirmedTool / start 路径。
        assertEquals(
            UncertainRecoveryRouting.Route.DEEPSEEK_CONFIRMED_TOOL,
            UncertainRecoveryRouting.decide(
                isCuaMarkerTask = false,
                cardStepIdIsCua = false,
                hasHandoverRecord = false,
                deepSeekSession = true,
                hasConfirmation = true,
            ),
        )
        assertEquals(
            UncertainRecoveryRouting.Route.DEEPSEEK_START,
            UncertainRecoveryRouting.decide(
                isCuaMarkerTask = false,
                cardStepIdIsCua = false,
                hasHandoverRecord = false,
                deepSeekSession = true,
                hasConfirmation = false,
            ),
        )
        assertEquals(
            UncertainRecoveryRouting.Route.SIMULATED_START,
            UncertainRecoveryRouting.decide(
                isCuaMarkerTask = false,
                cardStepIdIsCua = false,
                hasHandoverRecord = false,
                deepSeekSession = false,
                hasConfirmation = false,
            ),
        )
        // 三个 CUA 来源分支全部映射到 CUA_HONEST_CLOSE，绝不会是 SIMULATED_START 或 DEEPSEEK_CONFIRMED_TOOL。
        assertFalse(UncertainRecoveryRouting.Route.CUA_HONEST_CLOSE == UncertainRecoveryRouting.Route.SIMULATED_START)
    }

    private fun llmMessage(role: String, content: String?, name: String? = null): LlmMessage = LlmMessage(
        id = 0L,
        taskId = "TASK-R3",
        seq = 0,
        role = role,
        content = content,
        toolCallsJson = null,
        toolCallId = null,
        name = name,
        compacted = false,
        createdAt = 0L,
    )

    @Test
    fun `R3 P2-2 handover record detector recognizes dispatched operate_phone tool result only after last user`() {
        val dispatched = llmMessage(
            role = "tool",
            content = "{\"status\":\"dispatched_to_cua\",\"summary\":\"已移交\"}",
            name = "operate_phone",
        )
        val user = llmMessage(role = "user", content = "帮我点外卖")
        assertTrue(CuaTaskRecoveryPolicy.hasDispatchedPhoneControlSinceLastUser(listOf(user, dispatched)))
        // 之后用户又发了新消息：旧移交记录不再误判为新回合的 CUA 来源。
        val newerUser = llmMessage(role = "user", content = "算了，聊点别的")
        assertFalse(CuaTaskRecoveryPolicy.hasDispatchedPhoneControlSinceLastUser(listOf(user, dispatched, newerUser)))
        // 普通 external_action 工具结果不命中。
        val external = llmMessage(
            role = "tool",
            content = "{\"status\":\"sent\"}",
            name = "execute_external_action",
        )
        assertFalse(CuaTaskRecoveryPolicy.hasDispatchedPhoneControlSinceLastUser(listOf(user, external)))
    }

    // ------------------------------------------------------------------
    // P2-4：令牌交接盒归属化（offerSeq / TTL / clearBefore / 显式全清）
    // ------------------------------------------------------------------

    @Test
    fun `R3 P2-4 fresh token survives frame clear registry stop and older session clearBefore`() {
        // 按生产 AppGraph 绑定方式接入「显式用户停止全清」回调，验证清帧与本地停流不再误触它。
        VisionStreamRuntimeRegistry.setTokenHandoffClearer {
            MediaProjectionTokenHandoff.clearAllExplicitUserStop()
        }
        val oldSeq = MediaProjectionTokenHandoff.offer(-1, Intent())
        val consumed = MediaProjectionTokenHandoff.takeEntry()
        assertNotNull("旧会话必须先消费到自己的令牌", consumed)
        assertEquals(oldSeq, consumed!!.offerSeq)

        // 用户刚重新授权：新令牌已 offer，但 AMS 尚未投递 onStartCommand。
        val newSeq = MediaProjectionTokenHandoff.offer(-1, Intent())
        assertTrue("每次 offer 分配单调递增序号", newSeq > oldSeq)

        // ① 切干跑 / 硬停清帧：绝不清授权令牌。
        VisionStreamRuntimeRegistry.clearStreamFramesNow("已切换干跑预览，已清空高速画面流缓存帧")
        assertTrue("clearStreamFramesNow 绝不清掉刚授权的新令牌", MediaProjectionTokenHandoff.hasPendingToken())

        // ② 旧会话本地异常停流（经 Registry 停流句柄）：同样不清新令牌。
        var handleStopped = false
        VisionStreamRuntimeRegistry.registerActive(
            handle = object : CuaStreamRuntimeHandle {
                override fun isStreamSessionActive(): Boolean = true
                override fun latestStreamFrameMeta(): StreamFrameMeta? = null
                override fun clearStreamFramesNow(reason: String) = Unit
                override fun stopStreamAndReleaseProjection(reason: String) {
                    handleStopped = true
                }
            },
            intervalMs = 200L,
            message = "running",
        )
        VisionStreamRuntimeRegistry.stopStreamAndReleaseProjection("旧会话异常停流")
        assertTrue(handleStopped)
        assertTrue("本地旧会话停流绝不清掉新令牌", MediaProjectionTokenHandoff.hasPendingToken())

        // ③ 旧会话自己的 clearBefore(oldSeq + 1) 只清旧批次残留，不动序号更大的新令牌。
        MediaProjectionTokenHandoff.clearBefore(oldSeq + 1)
        assertTrue("clearBefore(旧会话序号+1) 不得清掉新授权令牌", MediaProjectionTokenHandoff.hasPendingToken())

        // ④ 新会话 onStartCommand 能取到刚授权的令牌（非 null）。
        val fresh = MediaProjectionTokenHandoff.takeEntry()
        assertNotNull("新令牌必须被服务成功取走，杜绝授权成功但流未启动", fresh)
        assertEquals(newSeq, fresh!!.offerSeq)
        assertFalse(MediaProjectionTokenHandoff.hasPendingToken())

        // ⑤ 只有显式用户停止路径 clearPendingTokenHandoff() 才全清交接盒。
        MediaProjectionTokenHandoff.offer(-1, Intent())
        VisionStreamRuntimeRegistry.clearPendingTokenHandoff()
        assertFalse("显式用户停止必须全清未消费令牌", MediaProjectionTokenHandoff.hasPendingToken())
        assertNull(MediaProjectionTokenHandoff.take())
    }

    @Test
    fun `R3 P2-4 clearBefore only drops older offers and keeps newer or equal seq token`() {
        val s1 = MediaProjectionTokenHandoff.offer(-1, Intent())
        // seq == seqExclusive 的令牌保留（clearBefore 为严格小于）。
        MediaProjectionTokenHandoff.clearBefore(s1)
        assertTrue(MediaProjectionTokenHandoff.hasPendingToken())
        // seq < seqExclusive 的旧令牌被清。
        MediaProjectionTokenHandoff.clearBefore(s1 + 1)
        assertFalse(MediaProjectionTokenHandoff.hasPendingToken())
        // 更新序号令牌不受旧阈值清理影响。
        val s2 = MediaProjectionTokenHandoff.offer(-1, Intent())
        assertTrue(s2 > s1)
        MediaProjectionTokenHandoff.clearBefore(s1 + 1)
        assertTrue(MediaProjectionTokenHandoff.hasPendingToken())
        val taken = MediaProjectionTokenHandoff.takeEntry()
        assertEquals(s2, taken?.offerSeq)
        // take 后单次契约：第二次 take 必为 null。
        assertNull(MediaProjectionTokenHandoff.take())
    }

    @Test
    fun `R3 P2-4 token expires after ttl and explicit user stop clears all`() {
        var now = 5_000L
        MediaProjectionTokenHandoff.clockElapsedMs = { now }
        MediaProjectionTokenHandoff.offer(-1, Intent())
        now += MediaProjectionTokenHandoff.TOKEN_TTL_MS
        assertTrue("TTL 边界内仍有效", MediaProjectionTokenHandoff.hasPendingToken())
        now += 1L
        assertFalse("超过 TTL 自动作废", MediaProjectionTokenHandoff.hasPendingToken())
        assertNull("过期令牌不得被服务消费", MediaProjectionTokenHandoff.take())

        // 过期条目残留不阻塞后续新授权覆盖。
        MediaProjectionTokenHandoff.offer(-1, Intent())
        now += 1L
        val freshSeq = MediaProjectionTokenHandoff.offer(-1, Intent())
        val fresh = MediaProjectionTokenHandoff.takeEntry()
        assertEquals(freshSeq, fresh?.offerSeq)

        // 显式全清。
        MediaProjectionTokenHandoff.offer(-1, Intent())
        MediaProjectionTokenHandoff.clearAllExplicitUserStop()
        assertFalse(MediaProjectionTokenHandoff.hasPendingToken())
    }

    @Test
    fun `R3 P2-4 concurrent offers are never wiped by stale session clearBefore`() {
        val baseSeq = MediaProjectionTokenHandoff.offer(-1, Intent())
        // 模拟旧会话已消费 baseSeq 后，其本地停流反复执行 clearBefore(baseSeq + 1)，与用户新授权并发。
        MediaProjectionTokenHandoff.takeEntry()
        val lastOffered = AtomicLong(baseSeq)
        val failure = AtomicReference<Throwable?>(null)
        val gun = CountDownLatch(1)
        val offerer = Thread({
            try {
                gun.await()
                repeat(4_000) {
                    lastOffered.set(MediaProjectionTokenHandoff.offer(-1, Intent()))
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }, "r3-token-offerer")
        val staleClearer = Thread({
            try {
                gun.await()
                repeat(4_000) {
                    MediaProjectionTokenHandoff.clearBefore(baseSeq + 1)
                }
            } catch (t: Throwable) {
                failure.compareAndSet(null, t)
            }
        }, "r3-token-stale-clearer")
        offerer.start()
        staleClearer.start()
        gun.countDown()
        offerer.join(10_000L)
        staleClearer.join(10_000L)
        assertFalse("并发令牌压测线程不得超时", offerer.isAlive || staleClearer.isAlive)
        failure.get()?.let { throw AssertionError("并发令牌压测子线程异常", it) }
        val entry = MediaProjectionTokenHandoff.takeEntry()
        assertNotNull("旧会话清理绝不能清掉新授权令牌（最新 offer 必须仍可取到）", entry)
        assertEquals(lastOffered.get(), entry!!.offerSeq)
    }

    // ------------------------------------------------------------------
    // P2-5：旧释放闭包只关锁内摘出的旧快照，绝不误拆重授权后的新会话
    // ------------------------------------------------------------------

    @Test
    fun `R3 P2-5 deferred release closure captured old snapshot never tears down newly installed session`() {
        class SessionObj(val id: String)
        val lock = Any()
        val sharedSlot = java.util.concurrent.atomic.AtomicReference<SessionObj?>(null)
        val released = java.util.concurrent.CopyOnWriteArrayList<String>()
        val posted = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

        // 旧会话 A 已安装。
        sharedSlot.set(SessionObj("A"))
        // 旧会话在子线程停服：锁内摘出 A 并清空共享槽位，闭包只捕获旧快照 A，投递到主线程队列（尚未执行）。
        val detached = DeferredReleaseScheduler.detachAndSchedule(
            lock = lock,
            detach = { sharedSlot.getAndSet(null) },
            release = { obj -> released.add(obj.id) },
            onCurrentThread = false,
            post = { runnable -> posted.add(runnable) },
        )
        assertTrue(detached)
        assertNull("摘出后共享槽位必须立即清空", sharedSlot.get())
        assertTrue("闭包尚未执行前不得释放旧对象", released.isEmpty())

        // 主线程先处理了用户重授权 onStartCommand：新会话 B 安装进同一共享槽位。
        sharedSlot.set(SessionObj("B"))

        // 随后主线程才执行旧闭包：只释放 A，绝不能碰新会话 B（否则出现「状态运行中但流已废」的假活流）。
        assertEquals(1, posted.size)
        posted.single().invoke()
        assertEquals(listOf("A"), released.toList())
        assertEquals("新会话对象必须完好", "B", sharedSlot.get()?.id)

        // 槽位为空时不投递空闭包。
        sharedSlot.set(null)
        assertFalse(
            DeferredReleaseScheduler.detachAndSchedule(
                lock = lock,
                detach = { sharedSlot.getAndSet(null) },
                release = { obj -> released.add(obj.id) },
                onCurrentThread = false,
                post = { runnable -> posted.add(runnable) },
            ),
        )
        assertEquals(1, posted.size)

        // 主线程直接停服：同步释放、不投递闭包。
        sharedSlot.set(SessionObj("C"))
        assertTrue(
            DeferredReleaseScheduler.detachAndSchedule(
                lock = lock,
                detach = { sharedSlot.getAndSet(null) },
                release = { obj -> released.add(obj.id) },
                onCurrentThread = true,
                post = null,
            ),
        )
        assertEquals(listOf("A", "C"), released.toList())
        assertNull(sharedSlot.get())
    }

    // ------------------------------------------------------------------
    // P3-01：确认凭证只读预判不消费
    // ------------------------------------------------------------------

    private fun pendingCredential(taskId: String, stepId: String = "cua_turn_0"): CuaConfirmationRegistry.Pending {
        val snapshot = UiScreenSnapshot(
            packageName = "com.demo.shop",
            screenRevision = ScreenRevision(1L),
            nodes = listOf(UiNodeItem(id = 1, text = "发送", clickable = true, bounds = IntBounds(0, 0, 200, 100))),
            screenWidth = 1080,
            screenHeight = 2400,
        )
        val action = RilAction.TapNode(1)
        val ctx = RiskContext(
            screen = snapshot,
            expectedRevision = snapshot.screenRevision,
            expectedPackageName = snapshot.normalizedPackage,
            mode = ExecutionMode.LIVE,
        )
        val grant = requireNotNull(
            CuaRiskGate.issueConfirmationGrant(CuaRiskGate.assess(action, ctx), action, ctx, ActionSource.IN_APP),
        )
        return CuaConfirmationRegistry.Pending(
            action = action,
            grant = grant,
            expectedPackageName = snapshot.normalizedPackage,
            taskId = taskId,
            stepId = stepId,
            mode = ExecutionMode.LIVE,
        )
    }

    @Test
    fun `R3 P3-01 registry get peeks route without consuming credential and take stays one-shot`() {
        val pending = pendingCredential("TASK-R3")
        CuaConfirmationRegistry.register("CFM-R3", pending)

        // 只读预判：get 不消费凭证，路由判定仍为 RunRealCua。
        val peeked = CuaConfirmationRegistry.get("CFM-R3")
        assertNotNull(peeked)
        val route = decideConfirmRoute(
            taskId = "TASK-R3",
            confirmationId = "CFM-R3",
            stepId = "cua_turn_0",
            pending = peeked,
            pipelineAvailable = true,
        )
        assertTrue(route is CuaConfirmRoute.RunRealCua)
        assertTrue("get 预判后凭证必须仍在登记表（DB 未生效时可重试）", CuaConfirmationRegistry.contains("CFM-R3"))

        // DB 落库成功后才 take：一次性取出。
        val taken = CuaConfirmationRegistry.take("CFM-R3")
        assertNotNull(taken)
        assertFalse(CuaConfirmationRegistry.contains("CFM-R3"))
        assertNull(CuaConfirmationRegistry.take("CFM-R3"))
        assertNull(CuaConfirmationRegistry.get("CFM-R3"))
    }

    // ------------------------------------------------------------------
    // P3-07：权限弹窗厂商前缀补齐
    // ------------------------------------------------------------------

    @Test
    fun `R3 P3-07 permission package prefixes cover honor oplus realme oneplus without false positives`() {
        assertTrue(CuaVisionFallbackPolicy.isSystemPermissionPackage("com.hihonor.permissioncontroller"))
        assertTrue(CuaVisionFallbackPolicy.isSystemPermissionPackage("com.oplus.permissioncontroller"))
        assertTrue(CuaVisionFallbackPolicy.isSystemPermissionPackage("com.realme.packageinstaller"))
        assertTrue(CuaVisionFallbackPolicy.isSystemPermissionPackage("com.oneplus.permissioncontroller"))
        // 目标真机小米既有覆盖保持不变。
        assertTrue(CuaVisionFallbackPolicy.isSystemPermissionPackage("com.lbe.security.miui"))
        assertTrue(CuaVisionFallbackPolicy.isSystemPermissionPackage("com.android.permissioncontroller"))
        // 仍受 permissioncontroller/packageinstaller 后缀限制，不误伤同厂商普通应用与第三方仿冒包。
        assertFalse(CuaVisionFallbackPolicy.isSystemPermissionPackage("com.hihonor.magic.launcher"))
        assertFalse(CuaVisionFallbackPolicy.isSystemPermissionPackage("com.oplus.camera"))
        assertFalse(CuaVisionFallbackPolicy.isSystemPermissionPackage("com.example.permissioncontroller"))
    }

    // ------------------------------------------------------------------
    // P3-08：脱敏扫描器逗号参数 / 畸形参数 / 线性
    // ------------------------------------------------------------------

    @Test
    fun `R3 P3-08 scanner redacts data uri with comma values and malformed mime params`() {
        val client = DeepSeekClient(serviceLabel = "视觉模型")
        val b64 = "QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVo0NTY3ODkwMTIzNDU2Nzg5MA=="
        val vectors = listOf(
            // 无引号参数值内逗号 / %2C：旧实现遇逗号结束参数头并 break 放弃整头，整段 base64 漏洗。
            "err data:image/png;foo=bar,baz;base64,$b64 end",
            "err data:image/png;foo=bar%2Cbaz;base64,$b64 end",
            // 畸形参数名 / 缺等号 / 特殊字符：旧实现直接 break，后续 ;base64, 与载荷原样残留。
            "err data:image/png; =bar;base64,$b64 end",
            "err data:image/png;=bar;base64,$b64 end",
            "err data:image/png;@;base64,$b64 end",
            "err data:image/png;foo:bar;base64,$b64 end",
            // 无引号值后接空白再续普通参数。
            "err data:image/png;foo=bar baz;base64,$b64 end",
        )
        vectors.forEach { raw ->
            val sanitized = client.sanitizeMessage(raw, "k-secret-987654")
            assertEquals("向量必须整段脱敏且保留尾部正文: $raw", "err [REDACTED_IMAGE_DATA] end", sanitized)
            assertFalse(sanitized.contains(b64.take(24)))
        }
    }

    @Test
    fun `R3 P3-08 scanner stays linear on repeated malformed data uri params`() {
        val b64 = "QUJDREVGR0hJSktMTU5PUFFSU1RVVldYWVo0NTY3ODkwMTIzNDU2Nzg5MA=="
        val repeatedMalformed = "data:image/png;@".repeat(20_000)
        val repeatedWithPayload = "data:image/png;@".repeat(2_000) + "data:image/png;=bar;base64,$b64 tail"
        val t0 = System.nanoTime()
        assertTrue(DeepSeekClient.findImageDataUriRanges(repeatedMalformed).isEmpty())
        val elapsedMs = (System.nanoTime() - t0) / 1_000_000L
        assertTrue("畸形参数跳过路径不得退化为 O(n²)，实际耗时=${elapsedMs}ms", elapsedMs < 3_000L)
        // 畸形参数之后真正的 ;base64, 载荷必须仍被识别并脱敏（正控）。
        val sanitized = DeepSeekClient(serviceLabel = "视觉模型").sanitizeMessage(repeatedWithPayload, "k-secret-987654")
        assertTrue("畸形参数后的真实载荷必须脱敏: ${sanitized.takeLast(60)}", sanitized.endsWith("[REDACTED_IMAGE_DATA] tail"))
        assertFalse(sanitized.contains(b64.take(24)))
    }

    // ------------------------------------------------------------------
    // P3-10：redactSecrets 覆盖 password/passwd/pwd
    // ------------------------------------------------------------------

    @Test
    fun `R3 P3-10 redactSecrets masks password passwd pwd keys in json query and key value text`() {
        val json = redactSecrets("""{"user":"alice","password":"hunter2-secret","pwd":"p@ss-999"}""")
        assertFalse(json.contains("hunter2-secret"))
        assertFalse(json.contains("p@ss-999"))
        assertTrue(json.contains("****"))

        val query = redactSecrets("https://api.example.test/login?user=alice&password=topsecret123&passwd=abc456&pwd=xyz789")
        assertFalse(query.contains("topsecret123"))
        assertFalse(query.contains("abc456"))
        assertFalse(query.contains("xyz789"))

        val plain = redactSecrets("passwd=plainpass pwd = shortpwd password: cfgpass")
        assertFalse(plain.contains("plainpass"))
        assertFalse(plain.contains("shortpwd"))
        assertFalse(plain.contains("cfgpass"))

        // 普通英文句子不含键值分隔符，不得误伤。
        val prose = "please reset your password soon; the pwd field is optional"
        assertEquals(prose, redactSecrets(prose))
    }

    // ------------------------------------------------------------------
    // P3-13：已停流且仅阻断态不再显示「停止画面流」
    // ------------------------------------------------------------------

    @Test
    fun `R3 P3-13 stop button policy requires active session and blocked stopped state shows neither button`() {
        assertFalse(VisionStreamUiPolicy.showStopButton(false))
        assertTrue(VisionStreamUiPolicy.showStopButton(true))
        // 拒绝授权后：sessionActive=false, imageEgressBlocked=true → 授权按钮与停止按钮都不显示（只剩恢复窗口级视觉）。
        assertFalse(VisionStreamUiPolicy.showAuthButton(false, imageEgressBlocked = true))
        assertFalse(VisionStreamUiPolicy.showStopButton(false))
        // 未阻断且无会话：显示授权按钮、不显示停止按钮。
        assertTrue(VisionStreamUiPolicy.showAuthButton(false, imageEgressBlocked = false))
        // 暂停态会话仍在：显示停止按钮、不显示授权按钮。
        assertTrue(VisionStreamUiPolicy.showStopButton(true))
        assertFalse(VisionStreamUiPolicy.showAuthButton(true, imageEgressBlocked = false))
    }
}

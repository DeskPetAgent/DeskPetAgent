package com.xiaod.agent.core.cua

import android.database.sqlite.SQLiteException
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xiaod.agent.core.AgentEngine
import com.xiaod.agent.core.AppPreferences
import com.xiaod.agent.core.data.AgentDao
import com.xiaod.agent.core.data.TaskEntity
import com.xiaod.agent.core.data.TaskEventEntity
import com.xiaod.agent.core.data.XiaoDDatabase
import com.xiaod.agent.core.engine.SimulatedAgentExecutor
import com.xiaod.agent.core.llm.DeepSeekAgentExecutor
import com.xiaod.agent.core.llm.DeepSeekClient
import com.xiaod.agent.core.llm.DeepSeekConfig
import com.xiaod.agent.core.llm.LlmRepository
import com.xiaod.agent.core.model.ActionSource
import com.xiaod.agent.core.model.ConfirmationActionType
import com.xiaod.agent.core.model.ConfirmationStatus
import com.xiaod.agent.core.model.PlannedStep
import com.xiaod.agent.core.model.TaskAction
import com.xiaod.agent.core.model.TaskPhase
import com.xiaod.agent.core.state.TaskStateRepository
import com.xiaod.agent.notify.NotificationController
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.isActive
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** 只在内存库注入故障。引擎使用测试协程作用域，退出前等待所有确认回调，避免延时猜测。 */
@RunWith(AndroidJUnit4::class)
class RecoveryReadFailureInstrumentedTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    private fun database() = Room.inMemoryDatabaseBuilder(context, XiaoDDatabase::class.java).build()

    private fun engine(repo: TaskStateRepository, llm: LlmRepository, scope: CoroutineScope): AgentEngine {
        val prefs = AppPreferences(context)
        return AgentEngine(
            context, repo, SimulatedAgentExecutor(repo, scope),
            DeepSeekAgentExecutor(repo, llm, DeepSeekClient(), { DeepSeekConfig(offlineMode = true) }, scope),
            llm, prefs, NotificationController(context, prefs), scope,
        )
    }

    private suspend fun ready(db: XiaoDDatabase, dao: AgentDao = db.agentDao()): TaskStateRepository {
        val observers = SupervisorJob()
        val repo = TaskStateRepository(db, CoroutineScope(observers + Dispatchers.IO), dao = dao)
        try {
            repo.start()
            withTimeout(10_000L) { repo.awaitReady() }
            return repo
        } finally {
            // 停止长期观察，注入故障时只保留待测的引擎路径。
            observers.cancelAndJoin()
        }
    }

    @Test
    fun failedHandoverReadKeepsLedgerAndCardPendingAndAllowsManualAbort() = runBlocking {
        val db = database()
        val llmDb = database()
        try {
            val seed = TaskStateRepository(db, this)
            val task = seed.createTask("合成请求", "普通对话", listOf(PlannedStep("普通操作", "测试", true)))
            val stepId = seed.stepsForTask(task.id).single().id
            val original = requireNotNull(seed.requestConfirmation(
                task.id, stepId, actionId = "call_read_failure", title = "测试",
                actionSummary = "合成动作", detail = "合成数据",
                actionType = ConfirmationActionType.EXTERNAL_ACTION,
            ))
            assertTrue(seed.reserveExternalAction(
                task.id, stepId, original.id, "DEEPSEEK_EXTERNAL_ACTION",
                actionId = original.actionId, actionFingerprint = original.actionFingerprint,
            ).created)

            val repo = ready(db)
            val card = requireNotNull(repo.pendingConfirmation(task.id))
            assertTrue(card.uncertainRecovery)
            assertFalse(CuaConfirmationRegistry.isCuaStepId(card.stepId))
            val ledger = requireNotNull(repo.latestLedgerForAction(task.id, original.actionId))
            assertTrue(ledger.status.isUncertain)
            val llm = LlmRepository(llmDb, this)
            llm.activeMessages(task.id) // 先实际打开第二个内存库，再隔离注入读失败。
            llmDb.openHelper.writableDatabase.execSQL("ALTER TABLE llm_messages RENAME TO unavailable_messages")
            val failure = runCatching { llm.activeMessages(task.id) }.exceptionOrNull()
            assertTrue("预期移交消息查询发生 SQL 异常，实际为 $failure", failure is SQLiteException)

            suspend fun resolve(verified: Boolean): List<Boolean> {
                val results = mutableListOf<Boolean>()
                withTimeout(10_000L) {
                    engine(repo, llm, this).resolveUncertainRecovery(task.id, card.id, verified, ActionSource.IN_APP) {
                        results.add(it)
                    }
                }
                return results
            }

            assertEquals(listOf(false), resolve(true))
            assertEquals(TaskPhase.WAITING_CONFIRMATION, repo.getTask(task.id)?.phase)
            assertEquals(card.id, repo.pendingConfirmation(task.id)?.id)
            assertEquals(ConfirmationStatus.PENDING, repo.getConfirmation(card.id)?.status)
            assertEquals(ledger, repo.latestLedgerForAction(task.id, original.actionId))

            assertEquals(listOf(true), resolve(false))
            assertEquals(TaskPhase.REJECTED, repo.getTask(task.id)?.phase)
            assertEquals(ConfirmationStatus.REJECTED, repo.getConfirmation(card.id)?.status)
            assertEquals(ledger, repo.latestLedgerForAction(task.id, original.actionId))
        } finally {
            llmDb.close()
            db.close()
        }
    }

    @Test
    fun deniedVoiceConfirmationStillReportsFalseOnceWhenAuditLogCannotBeWritten() = runBlocking {
        val db = database()
        try {
            val repo = ready(db)
            val llm = LlmRepository(db, this)
            val results = mutableListOf<Boolean>()
            withTimeout(10_000L) {
                val engine = engine(repo, llm, this)
                db.openHelper.writableDatabase.execSQL(
                    "CREATE TRIGGER reject_audit BEFORE INSERT ON task_events " +
                        "BEGIN SELECT RAISE(ABORT, 'synthetic audit error'); END",
                )
                val failure = runCatching { repo.logSystem("probe") }.exceptionOrNull()
                assertTrue("预期审计写入发生 SQL 异常，实际为 $failure", failure is SQLiteException)
                val job = engine.resolveTaskAction(TaskAction.CONFIRM, "synthetic", "card", ActionSource.VOICE) {
                    results.add(it)
                }
                job.join()
                assertFalse(job.isCancelled)
            }
            assertEquals(listOf(false), results)
        } finally {
            db.close()
        }
    }

    @Test
    fun dependencyCancellationResetsBothCardsAndRejectsVoiceWithoutSwallowingCancellation() = runBlocking {
        val db = database()
        try {
            // 精确模拟 Room 子依赖取消。关库的异常类型取决于 Room 版本，不能当成稳定的注入手段。
            var cancelAudit = false
            var cancelledWrites = 0
            val dao = object : AgentDao by db.agentDao() {
                override suspend fun task(taskId: String): TaskEntity? {
                    if (taskId == "cancel-read") throw CancellationException("cancelled task query")
                    return db.agentDao().task(taskId)
                }

                override suspend fun insertEvent(event: TaskEventEntity): Long {
                    if (cancelAudit) {
                        cancelledWrites++
                        throw CancellationException("cancelled audit write")
                    }
                    return db.agentDao().insertEvent(event)
                }
            }
            val repo = ready(db, dao)
            val results = mutableListOf<Boolean>()
            withTimeout(10_000L) {
                val engine = engine(repo, LlmRepository(db, this), this)
                engine.resolveUncertainRecovery("cancel-read", "card", true, ActionSource.IN_APP) {
                    results.add(it)
                }
            }
            assertEquals(listOf(false), results)
            for (source in listOf(ActionSource.IN_APP, ActionSource.VOICE)) {
                results.clear()
                cancelAudit = source == ActionSource.VOICE
                withTimeout(10_000L) {
                    val engine = engine(repo, LlmRepository(db, this), this)
                    val job = engine.resolveTaskAction(TaskAction.CONFIRM, "cancel-read", "card", source) {
                        results.add(it)
                    }
                    job.join()
                    assertTrue("依赖取消必须继续传播", job.isCancelled)
                    assertTrue("调用方仍应存活", isActive)
                }
                assertEquals(listOf(false), results)
            }
            assertEquals("语音确认只尝试写一次拒绝审计，不应进入任务读取", 1, cancelledWrites)
        } finally {
            db.close()
        }
    }

    @Test
    fun parentCancellationDuringCardReadDoesNotDeliverLateResult() = runBlocking {
        val db = database()
        val parent = Job(coroutineContext[Job])
        try {
            val readStarted = CompletableDeferred<Unit>()
            val dao = object : AgentDao by db.agentDao() {
                override suspend fun task(taskId: String): TaskEntity? {
                    if (taskId == "blocked-read") {
                        readStarted.complete(Unit)
                        awaitCancellation()
                    }
                    return db.agentDao().task(taskId)
                }
            }
            val repo = ready(db, dao)
            val engineScope = CoroutineScope(coroutineContext + parent)
            val engine = engine(repo, LlmRepository(db, engineScope), engineScope)
            val results = mutableListOf<Boolean>()
            val job = engine.resolveTaskAction(TaskAction.CONFIRM, "blocked-read", "card", ActionSource.IN_APP) {
                results.add(it)
            }
            withTimeout(10_000L) {
                readStarted.await()
                parent.cancelAndJoin()
            }
            assertTrue(job.isCancelled)
            assertTrue(results.isEmpty())
        } finally {
            parent.cancelAndJoin()
            db.close()
        }
    }
}

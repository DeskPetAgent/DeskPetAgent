package com.xiaod.agent.core.data

import androidx.room.Room
import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.xiaod.agent.core.model.ConfirmationStatus
import com.xiaod.agent.core.model.LedgerStatus
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class XiaoDDatabaseMigrationTest {

    @get:Rule
    val helper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        XiaoDDatabase::class.java,
    )

    @Test
    fun migrate3To4_backfillsEmptyFingerprintsAndMarksPendingUncertainRecovery() {
        helper.createDatabase(TEST_DB, 3).use { db ->
            db.execSQL(
                """
                INSERT INTO `tasks` (`id`, `title`, `prompt`, `phase`, `progress`, `currentStepIndex`, `stepCount`, `completedStepCount`, `headline`, `detail`, `activeConfirmationId`, `createdAt`, `updatedAt`, `finishedAt`, `interruptionReason`, `isTestTask`)
                VALUES ('task-v3', '给妈妈发微信', '帮我给妈妈发微信，说吃过了', 'WAITING_CONFIRMATION', 60, 1, 2, 1, '等待确认', '详情', 'conf-empty', 1000, 1000, NULL, NULL, 0)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO `confirmations` (`id`, `taskId`, `stepId`, `actionId`, `toolCallId`, `title`, `actionSummary`, `detail`, `actionType`, `actionTarget`, `actionContent`, `actionFingerprint`, `uncertainRecovery`, `status`, `createdAt`, `resolvedAt`, `supersededBy`)
                VALUES ('conf-empty', 'task-v3', 'step-1', '', NULL, '需要确认', '向妈妈发送吃过了', '详情', 'SEND_MESSAGE', '妈妈', '吃过了', '', 0, 'PENDING', 1000, NULL, NULL)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO `confirmations` (`id`, `taskId`, `stepId`, `actionId`, `toolCallId`, `title`, `actionSummary`, `detail`, `actionType`, `actionTarget`, `actionContent`, `actionFingerprint`, `uncertainRecovery`, `status`, `createdAt`, `resolvedAt`, `supersededBy`)
                VALUES ('conf-valid', 'task-v3', 'step-2', 'act-2', NULL, '已确认', '打开美团', '详情', 'OPEN_APP', '美团', '', 'fp-valid', 0, 'CONFIRMED', 1000, 1100, NULL)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO `execution_ledger` (`id`, `idempotencyKey`, `taskId`, `stepId`, `confirmationId`, `actionId`, `toolCallId`, `actionFingerprint`, `actionType`, `status`, `summary`, `startedAt`, `finishedAt`)
                VALUES ('ledger-empty', 'idem-1', 'task-v3', 'step-1', 'conf-empty', '', NULL, '', 'SEND_MESSAGE', 'STARTED', '写入中', 1000, NULL)
                """.trimIndent(),
            )
        }

        helper.runMigrationsAndValidate(
            TEST_DB,
            4,
            true,
            XiaoDDatabase.MIGRATION_3_4,
        ).use { db ->
            db.query(
                "SELECT `actionId`, `actionFingerprint`, `uncertainRecovery` FROM `confirmations` WHERE `id` = 'conf-empty'",
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("step-1", cursor.getString(0))
                assertEquals("legacy:step-1", cursor.getString(1))
                assertEquals(1, cursor.getInt(2))
            }

            db.query(
                "SELECT `actionId`, `actionFingerprint`, `uncertainRecovery` FROM `confirmations` WHERE `id` = 'conf-valid'",
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("act-2", cursor.getString(0))
                assertEquals("fp-valid", cursor.getString(1))
                assertEquals(0, cursor.getInt(2))
            }

            db.query(
                "SELECT `actionId`, `actionFingerprint` FROM `execution_ledger` WHERE `id` = 'ledger-empty'",
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("step-1", cursor.getString(0))
                assertEquals("legacy:step-1", cursor.getString(1))
            }
        }

        // 领域回读：迁移后的行经 Room DAO + toDomain() 必须解析为真实枚举而非抛异常。
        val room = openMigratedRoom()
        try {
            runBlocking {
                val pending = room.agentDao().confirmation("conf-empty")
                assertNotNull(pending)
                assertEquals(ConfirmationStatus.PENDING, pending!!.toDomain().status)
                val confirmed = room.agentDao().confirmation("conf-valid")
                assertNotNull(confirmed)
                assertEquals(ConfirmationStatus.CONFIRMED, confirmed!!.toDomain().status)
                val ledger = room.agentDao().ledger("ledger-empty")
                assertNotNull(ledger)
                assertEquals(LedgerStatus.STARTED, ledger!!.toDomain().status)
            }
        } finally {
            room.close()
        }
    }

    @Test
    fun migrate1To4_createsLlmTablesAndBackfillsLegacyIdentitiesPerRow() {
        helper.createDatabase(TEST_DB, 1).use { db ->
            db.execSQL(
                """
                INSERT INTO `tasks` (`id`, `title`, `prompt`, `phase`, `progress`, `currentStepIndex`, `stepCount`, `completedStepCount`, `headline`, `detail`, `activeConfirmationId`, `createdAt`, `updatedAt`, `finishedAt`, `interruptionReason`)
                VALUES ('task-v1', '旧版任务', '给妈妈发微信', 'WAITING_CONFIRMATION', 50, 0, 2, 0, '等待', '详情', 'c-step', 1000, 1000, NULL, NULL)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO `tasks` (`id`, `title`, `prompt`, `phase`, `progress`, `currentStepIndex`, `stepCount`, `completedStepCount`, `headline`, `detail`, `activeConfirmationId`, `createdAt`, `updatedAt`, `finishedAt`, `interruptionReason`)
                VALUES ('task-v1b', '旧版任务2', '整理待办', 'COMPLETED', 100, 0, 1, 1, '完成', '详情', NULL, 1000, 1000, 1200, NULL)
                """.trimIndent(),
            )
            // 同一任务：两条不同 stepId + 一条 stepId 为 NULL，回填不得串用。
            db.execSQL(
                """
                INSERT INTO `confirmations` (`id`, `taskId`, `stepId`, `title`, `actionSummary`, `detail`, `actionType`, `status`, `createdAt`, `resolvedAt`, `supersededBy`)
                VALUES ('c-step', 'task-v1', 'step-1', '确认', '给妈妈发微信', '详情', 'SEND_MESSAGE', 'PENDING', 1000, NULL, NULL)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO `confirmations` (`id`, `taskId`, `stepId`, `title`, `actionSummary`, `detail`, `actionType`, `status`, `createdAt`, `resolvedAt`, `supersededBy`)
                VALUES ('c-other', 'task-v1', 'step-2', '确认2', '打开美团', '详情', 'OPEN_APP', 'CONFIRMED', 1000, 1100, NULL)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO `confirmations` (`id`, `taskId`, `stepId`, `title`, `actionSummary`, `detail`, `actionType`, `status`, `createdAt`, `resolvedAt`, `supersededBy`)
                VALUES ('c-null-step', 'task-v1', NULL, '确认3', '外部动作', '详情', 'EXTERNAL_ACTION', 'CANCELLED', 1000, 1100, NULL)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO `execution_ledger` (`id`, `idempotencyKey`, `taskId`, `stepId`, `confirmationId`, `actionType`, `status`, `summary`, `startedAt`, `finishedAt`)
                VALUES ('ledger-v1', 'idem-v1', 'task-v1', 'step-1', 'c-step', 'SEND_MESSAGE', 'SUCCEEDED', '完成', 1000, 1200)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO `execution_ledger` (`id`, `idempotencyKey`, `taskId`, `stepId`, `confirmationId`, `actionType`, `status`, `summary`, `startedAt`, `finishedAt`)
                VALUES ('ledger-v1-null', 'idem-v1-null', 'task-v1', NULL, 'c-null-step', 'EXTERNAL_ACTION', 'FAILED', '失败', 1000, 1200)
                """.trimIndent(),
            )
        }

        helper.runMigrationsAndValidate(
            TEST_DB,
            4,
            true,
            XiaoDDatabase.MIGRATION_1_2,
            XiaoDDatabase.MIGRATION_2_3,
            XiaoDDatabase.MIGRATION_3_4,
        ).use { db ->
            // MIGRATION_1_2 建的三张表与关键索引真实存在。
            listOf("llm_sessions", "llm_messages", "llm_usage_records").forEach { table ->
                db.query(
                    "SELECT COUNT(*) FROM sqlite_master WHERE type = 'table' AND name = ?",
                    arrayOf(table),
                ).use { cursor ->
                    assertTrue(cursor.moveToFirst())
                    assertEquals(1, cursor.getInt(0))
                }
            }
            db.query(
                "SELECT COUNT(*) FROM sqlite_master WHERE type = 'index' AND name = 'index_llm_messages_taskId_seq'",
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals(1, cursor.getInt(0))
            }
            // MIGRATION_2_3 加的 credentialFingerprint 列存在。
            db.query("PRAGMA table_info(`llm_sessions`)").use { cursor ->
                var found = false
                while (cursor.moveToNext()) {
                    if (cursor.getString(1) == "credentialFingerprint") found = true
                }
                assertTrue(found)
            }
            // 指纹逐行回填：不同 stepId 不串用；stepId 为 NULL 的行回退到自身 id。
            db.query(
                "SELECT `actionId`, `actionFingerprint` FROM `confirmations` WHERE `id` = 'c-step'",
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("step-1", cursor.getString(0))
                assertEquals("legacy:step-1", cursor.getString(1))
            }
            db.query(
                "SELECT `actionId`, `actionFingerprint` FROM `confirmations` WHERE `id` = 'c-other'",
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("step-2", cursor.getString(0))
                assertEquals("legacy:step-2", cursor.getString(1))
            }
            db.query(
                "SELECT `actionId`, `actionFingerprint` FROM `confirmations` WHERE `id` = 'c-null-step'",
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("c-null-step", cursor.getString(0))
                assertEquals("legacy:c-null-step", cursor.getString(1))
            }
            db.query(
                "SELECT `actionId`, `actionFingerprint` FROM `execution_ledger` WHERE `id` = 'ledger-v1-null'",
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("ledger-v1-null", cursor.getString(0))
                assertEquals("legacy:ledger-v1-null", cursor.getString(1))
            }
        }

        // 迁移后按生产真实枚举值写入 LLM 表并通过 DAO 回读，确保枚举/列类型自洽。
        val room = openMigratedRoom()
        try {
            runBlocking {
                val agentDao = room.agentDao()
                val llmDao = room.llmDao()
                assertEquals(ConfirmationStatus.PENDING, agentDao.confirmation("c-step")!!.toDomain().status)
                assertEquals(ConfirmationStatus.CONFIRMED, agentDao.confirmation("c-other")!!.toDomain().status)
                assertEquals(ConfirmationStatus.CANCELLED, agentDao.confirmation("c-null-step")!!.toDomain().status)
                assertEquals(LedgerStatus.SUCCEEDED, agentDao.ledger("ledger-v1")!!.toDomain().status)
                assertEquals(LedgerStatus.FAILED, agentDao.ledger("ledger-v1-null")!!.toDomain().status)

                llmDao.insertSession(
                    LlmSessionEntity(
                        taskId = "task-v1",
                        mode = "DEEPSEEK",
                        model = "deepseek-chat",
                        baseUrl = "https://api.deepseek.com",
                        credentialFingerprint = "fp-test",
                        roundIndex = 0,
                        pendingToolCallsJson = null,
                        pendingToolIndex = 0,
                        pendingConfirmationId = null,
                        contextSummary = null,
                        lastCompactedAt = null,
                        postCompactionPending = false,
                        createdAt = 1000,
                        updatedAt = 1000,
                    ),
                )
                llmDao.insertMessage(
                    LlmMessageEntity(
                        taskId = "task-v1",
                        seq = 1,
                        role = "user",
                        content = "你好",
                        toolCallsJson = null,
                        toolCallId = null,
                        name = null,
                        compacted = false,
                        createdAt = 1000,
                    ),
                )
                llmDao.insertUsage(
                    LlmUsageEntity(
                        taskId = "task-v1",
                        createdAt = 1000,
                        model = "deepseek-chat",
                        roundIndex = 0,
                        stageTag = "TASK_FIRST_TURN",
                        promptTokens = 10,
                        completionTokens = 5,
                        cacheHitTokens = 0,
                        cacheMissTokens = 10,
                        latencyMs = 100,
                        compacted = false,
                        finishReason = "stop",
                        note = null,
                    ),
                )
                assertEquals("DEEPSEEK", llmDao.session("task-v1")!!.mode)
                assertEquals(1, llmDao.messages("task-v1").size)
                assertEquals(1, llmDao.usageForTask("task-v1").size)
            }
        } finally {
            room.close()
        }
    }

    @Test
    fun migrate2To3_backfillsNonEmptyLegacyData() {
        helper.createDatabase(TEST_DB, 2).use { db ->
            db.execSQL(
                """
                INSERT INTO `tasks` (`id`, `title`, `prompt`, `phase`, `progress`, `currentStepIndex`, `stepCount`, `completedStepCount`, `headline`, `detail`, `activeConfirmationId`, `createdAt`, `updatedAt`, `finishedAt`, `interruptionReason`)
                VALUES ('task-v2', '旧版任务', '给妈妈发微信', 'WAITING_CONFIRMATION', 50, 0, 1, 0, '等待', '详情', 'conf-v2', 1000, 1000, NULL, NULL)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO `confirmations` (`id`, `taskId`, `stepId`, `title`, `actionSummary`, `detail`, `actionType`, `status`, `createdAt`, `resolvedAt`, `supersededBy`)
                VALUES ('conf-v2', 'task-v2', 'step-v2', '确认', '给妈妈发微信', '详情', 'SEND_MESSAGE', 'PENDING', 1000, NULL, NULL)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO `execution_ledger` (`id`, `idempotencyKey`, `taskId`, `stepId`, `confirmationId`, `actionType`, `status`, `summary`, `startedAt`, `finishedAt`)
                VALUES ('ledger-v2', 'idem-v2', 'task-v2', 'step-v2', 'conf-v2', 'SEND_MESSAGE', 'SUCCEEDED', '完成', 1000, 1200)
                """.trimIndent(),
            )
        }

        helper.runMigrationsAndValidate(
            TEST_DB,
            3,
            true,
            XiaoDDatabase.MIGRATION_2_3,
        ).use { db ->
            db.query(
                "SELECT `actionId`, `actionFingerprint`, `uncertainRecovery` FROM `confirmations` WHERE `id` = 'conf-v2'",
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("step-v2", cursor.getString(0))
                assertEquals("legacy:step-v2", cursor.getString(1))
                assertEquals(1, cursor.getInt(2))
            }
            db.query(
                "SELECT `actionId`, `actionFingerprint` FROM `execution_ledger` WHERE `id` = 'ledger-v2'",
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("step-v2", cursor.getString(0))
                assertEquals("legacy:step-v2", cursor.getString(1))
            }
            db.query("SELECT `credentialFingerprint` FROM `llm_sessions` LIMIT 1").use { cursor ->
                // 空表也不应抛异常，证明列存在。
                assertTrue(cursor.count <= 1)
            }
        }
    }

    @Test
    fun migrate2To4_runsSequentialMigrationsCleanly() {
        helper.createDatabase(TEST_DB, 2).use { db ->
            db.execSQL(
                """
                INSERT INTO `tasks` (`id`, `title`, `prompt`, `phase`, `progress`, `currentStepIndex`, `stepCount`, `completedStepCount`, `headline`, `detail`, `activeConfirmationId`, `createdAt`, `updatedAt`, `finishedAt`, `interruptionReason`)
                VALUES ('task-v2', '旧版任务', '给妈妈发微信', 'WAITING_CONFIRMATION', 50, 0, 1, 0, '等待', '详情', 'conf-v2', 1000, 1000, NULL, NULL)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO `confirmations` (`id`, `taskId`, `stepId`, `title`, `actionSummary`, `detail`, `actionType`, `status`, `createdAt`, `resolvedAt`, `supersededBy`)
                VALUES ('conf-v2', 'task-v2', 'step-v2', '确认', '给妈妈发微信', '详情', 'SEND_MESSAGE', 'PENDING', 1000, NULL, NULL)
                """.trimIndent(),
            )
            db.execSQL(
                """
                INSERT INTO `execution_ledger` (`id`, `idempotencyKey`, `taskId`, `stepId`, `confirmationId`, `actionType`, `status`, `summary`, `startedAt`, `finishedAt`)
                VALUES ('ledger-v2', 'idem-v2', 'task-v2', 'step-v2', 'conf-v2', 'SEND_MESSAGE', 'SUCCEEDED', '完成', 1000, 1200)
                """.trimIndent(),
            )
        }

        helper.runMigrationsAndValidate(
            TEST_DB,
            4,
            true,
            XiaoDDatabase.MIGRATION_2_3,
            XiaoDDatabase.MIGRATION_3_4,
        ).use { db ->
            db.query(
                "SELECT `actionFingerprint`, `uncertainRecovery` FROM `confirmations` WHERE `id` = 'conf-v2'",
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("legacy:step-v2", cursor.getString(0))
                assertEquals(1, cursor.getInt(1))
            }
            db.query(
                "SELECT `actionFingerprint` FROM `execution_ledger` WHERE `id` = 'ledger-v2'",
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("legacy:step-v2", cursor.getString(0))
            }
        }
    }

    private fun openMigratedRoom(): XiaoDDatabase = Room.databaseBuilder(
        InstrumentationRegistry.getInstrumentation().targetContext,
        XiaoDDatabase::class.java,
        TEST_DB,
    )
        .allowMainThreadQueries()
        .build()

    private companion object {
        const val TEST_DB = "xiaod-migration-test"
    }
}

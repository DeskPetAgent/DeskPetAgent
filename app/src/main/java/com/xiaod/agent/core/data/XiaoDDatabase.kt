package com.xiaod.agent.core.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [
        TaskEntity::class,
        TaskStepEntity::class,
        ConfirmationEntity::class,
        TaskEventEntity::class,
        ExecutionLedgerEntity::class,
        ChatMessageEntity::class,
        LlmSessionEntity::class,
        LlmMessageEntity::class,
        LlmUsageEntity::class,
    ],
    version = 4,
    exportSchema = true,
)
abstract class XiaoDDatabase : RoomDatabase() {
    abstract fun agentDao(): AgentDao
    abstract fun llmDao(): LlmDao

    companion object {
        const val NAME = "xiaod_agent.db"

        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `llm_sessions` (
                        `taskId` TEXT NOT NULL,
                        `mode` TEXT NOT NULL,
                        `model` TEXT NOT NULL,
                        `baseUrl` TEXT NOT NULL,
                        `roundIndex` INTEGER NOT NULL,
                        `pendingToolCallsJson` TEXT,
                        `pendingToolIndex` INTEGER NOT NULL,
                        `pendingConfirmationId` TEXT,
                        `contextSummary` TEXT,
                        `lastCompactedAt` INTEGER,
                        `postCompactionPending` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        `updatedAt` INTEGER NOT NULL,
                        PRIMARY KEY(`taskId`),
                        FOREIGN KEY(`taskId`) REFERENCES `tasks`(`id`)
                            ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_llm_sessions_taskId` " +
                        "ON `llm_sessions` (`taskId`)",
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `llm_messages` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `taskId` TEXT NOT NULL,
                        `seq` INTEGER NOT NULL,
                        `role` TEXT NOT NULL,
                        `content` TEXT,
                        `toolCallsJson` TEXT,
                        `toolCallId` TEXT,
                        `name` TEXT,
                        `compacted` INTEGER NOT NULL,
                        `createdAt` INTEGER NOT NULL,
                        FOREIGN KEY(`taskId`) REFERENCES `tasks`(`id`)
                            ON UPDATE NO ACTION ON DELETE CASCADE
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_llm_messages_taskId` " +
                        "ON `llm_messages` (`taskId`)",
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_llm_messages_taskId_seq` " +
                        "ON `llm_messages` (`taskId`, `seq`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_llm_messages_toolCallId` " +
                        "ON `llm_messages` (`toolCallId`)",
                )
                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `llm_usage_records` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `taskId` TEXT,
                        `createdAt` INTEGER NOT NULL,
                        `model` TEXT NOT NULL,
                        `roundIndex` INTEGER NOT NULL,
                        `stageTag` TEXT NOT NULL,
                        `promptTokens` INTEGER NOT NULL,
                        `completionTokens` INTEGER NOT NULL,
                        `cacheHitTokens` INTEGER NOT NULL,
                        `cacheMissTokens` INTEGER NOT NULL,
                        `latencyMs` INTEGER NOT NULL,
                        `compacted` INTEGER NOT NULL,
                        `finishReason` TEXT,
                        `note` TEXT
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_llm_usage_records_createdAt` " +
                        "ON `llm_usage_records` (`createdAt`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_llm_usage_records_taskId` " +
                        "ON `llm_usage_records` (`taskId`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_llm_usage_records_stageTag` " +
                        "ON `llm_usage_records` (`stageTag`)",
                )
            }
        }

        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `tasks` ADD COLUMN `isTestTask` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `confirmations` ADD COLUMN `actionId` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `confirmations` ADD COLUMN `toolCallId` TEXT")
                db.execSQL("ALTER TABLE `confirmations` ADD COLUMN `actionTarget` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `confirmations` ADD COLUMN `actionContent` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `confirmations` ADD COLUMN `actionFingerprint` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `confirmations` ADD COLUMN `uncertainRecovery` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `execution_ledger` ADD COLUMN `actionId` TEXT NOT NULL DEFAULT ''")
                db.execSQL("ALTER TABLE `execution_ledger` ADD COLUMN `toolCallId` TEXT")
                db.execSQL("ALTER TABLE `execution_ledger` ADD COLUMN `actionFingerprint` TEXT NOT NULL DEFAULT ''")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_execution_ledger_taskId_actionId` " +
                        "ON `execution_ledger` (`taskId`, `actionId`)",
                )
                db.execSQL("ALTER TABLE `llm_sessions` ADD COLUMN `credentialFingerprint` TEXT NOT NULL DEFAULT ''")
                backfillLegacyIdentities(db)
            }
        }

        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                backfillLegacyIdentities(db)
            }
        }

        private fun backfillLegacyIdentities(db: SupportSQLiteDatabase) {
            db.execSQL("UPDATE `confirmations` SET `actionId` = COALESCE(NULLIF(`stepId`, ''), `id`) WHERE `actionId` = ''")
            db.execSQL("UPDATE `execution_ledger` SET `actionId` = COALESCE(NULLIF(`stepId`, ''), `id`) WHERE `actionId` = ''")
            db.execSQL(
                "UPDATE `confirmations` SET " +
                    "`actionFingerprint` = 'legacy:' || COALESCE(NULLIF(`actionId`, ''), `stepId`, `id`), " +
                    "`uncertainRecovery` = CASE WHEN `status` = 'PENDING' THEN 1 ELSE `uncertainRecovery` END " +
                    "WHERE `actionFingerprint` = ''",
            )
            db.execSQL(
                "UPDATE `execution_ledger` SET " +
                    "`actionFingerprint` = 'legacy:' || COALESCE(NULLIF(`actionId`, ''), `stepId`, `id`) " +
                    "WHERE `actionFingerprint` = ''",
            )
        }

        fun create(context: Context): XiaoDDatabase = Room.databaseBuilder(
            context.applicationContext,
            XiaoDDatabase::class.java,
            NAME,
        )
            .addMigrations(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4)
            .build()
    }
}

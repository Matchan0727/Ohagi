package jp.simplespace.db

import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update

enum class AiTaskType(
    val configKey: String,
    val displayName: String,
    val defaultThinkingLevel: String,
    val defaultMaxOutputTokens: Int,
) {
    MODERATION("moderation", "通常監視判定", "LOW", 1024),
    VC_MODERATION("vc_moderation", "VC音声監視判定", "LOW", 1024),
    APPEAL("appeal", "異議申し立て審査", "MEDIUM", 1536),
    CHAT("chat", "通常AIチャット", "LOW", 1024),
    LIVE_CHAT("live", "VCリアルタイムAI会話", "MINIMAL", 1024);

    companion object {
        fun fromString(v: String?): AiTaskType? =
            entries.firstOrNull {
                it.name.equals(v, ignoreCase = true) || it.configKey.equals(v, ignoreCase = true)
            }
    }
}

@Serializable
data class WatchAiTaskConfig(
    val guildId: String,
    val taskType: AiTaskType,
    val modelName: String?,
    val thinkingLevel: String?,
    val updatedAt: Long,
)

enum class AiRuleType(val displayName: String) {
    VIOLATION("違反ルール (NG傾向)"),
    ALLOW("許容ルール (身内ネタ等)");

    companion object {
        fun fromString(v: String?): AiRuleType =
            entries.firstOrNull { it.name.equals(v, ignoreCase = true) } ?: VIOLATION
    }
}

enum class AiWeightHint(val displayName: String) {
    LOW("軽度"),
    MEDIUM("中度"),
    HIGH("重度");

    companion object {
        fun fromString(v: String?): AiWeightHint =
            entries.firstOrNull { it.name.equals(v, ignoreCase = true) } ?: MEDIUM
    }
}

enum class AiFeedbackVerdict(val displayName: String) {
    CORRECT("適正判定"),
    FALSE_POSITIVE("過剰判定 (誤爆)"),
    UNDERESTIMATED("甘すぎた"),
    MISSED("見逃し");

    companion object {
        fun fromString(v: String?): AiFeedbackVerdict =
            entries.firstOrNull { it.name.equals(v, ignoreCase = true) } ?: FALSE_POSITIVE
    }
}

enum class AppealDecision(val displayName: String) {
    EXPLAIN_ONLY("罰則理由の説明"),
    UPHELD("異議棄却（罰則維持）"),
    REDUCED("異議一部容認（罰則軽減）"),
    REVOKED("異議容認（違反撤回）"),
    ESCALATED("異議棄却＋加重ペナルティ");

    val isFinalizedReview: Boolean
        get() = this != EXPLAIN_ONLY

    companion object {
        fun fromString(v: String?): AppealDecision =
            entries.firstOrNull { it.name.equals(v, ignoreCase = true) } ?: UPHELD
    }
}

@Serializable
data class WatchAppeal(
    val id: Long,
    val guildId: String,
    val targetId: Long,
    val cycleId: Long,
    val scoreEventId: Long?,
    val appealChannelId: String,
    val appealMessageId: String,
    val appealContent: String,
    val decision: AppealDecision,
    val appliedDelta: Double,
    val botReply: String,
    val createdAt: Long,
)

@Serializable
data class WatchAiRule(
    val id: Long,
    val guildId: String,
    val targetId: Long?,
    val ruleType: AiRuleType,
    val description: String,
    val weightHint: AiWeightHint,
    val createdBy: String,
    val createdAt: Long,
)

@Serializable
data class WatchAiFeedback(
    val id: Long,
    val guildId: String,
    val targetId: Long?,
    val scoreEventId: Long?,
    val messageContent: String,
    val contextExcerpt: String?,
    val originalDelta: Double,
    val expectedDelta: Double,
    val verdict: AiFeedbackVerdict,
    val note: String?,
    val reviewerUserId: String,
    val createdAt: Long,
)

class WatchAiService(private val database: Database) {
    object WatchAiRules : Table("watch_ai_rules") {
        val id = long("id").autoIncrement()
        val guildId = varchar("guild_id", 64).index("idx_watch_ai_rules_guild")
        val targetId = long("target_id").nullable()
        val ruleType = varchar("rule_type", 16)
        val description = text("description")
        val weightHint = varchar("weight_hint", 16).default(AiWeightHint.MEDIUM.name)
        val createdBy = varchar("created_by", 64)
        val createdAt = long("created_at")

        override val primaryKey = PrimaryKey(id)
    }

    object WatchAiFeedbacks : Table("watch_ai_feedbacks") {
        val id = long("id").autoIncrement()
        val guildId = varchar("guild_id", 64).index("idx_watch_ai_feedbacks_guild")
        val targetId = long("target_id").nullable()
        val scoreEventId = long("score_event_id").nullable()
        val messageContent = text("message_content")
        val contextExcerpt = text("context_excerpt").nullable()
        val originalDelta = double("original_delta")
        val expectedDelta = double("expected_delta")
        val verdict = varchar("verdict", 24)
        val note = text("note").nullable()
        val reviewerUserId = varchar("reviewer_user_id", 64)
        val createdAt = long("created_at")

        override val primaryKey = PrimaryKey(id)
    }

    object WatchAppeals : Table("watch_appeals") {
        val id = long("id").autoIncrement()
        val guildId = varchar("guild_id", 64).index("idx_watch_appeals_guild")
        val targetId = long("target_id").index("idx_watch_appeals_target")
        val cycleId = long("cycle_id")
        val scoreEventId = long("score_event_id").nullable().index("idx_watch_appeals_event")
        val appealChannelId = varchar("appeal_channel_id", 64)
        val appealMessageId = varchar("appeal_message_id", 64)
        val appealContent = text("appeal_content")
        val decision = varchar("decision", 24)
        val appliedDelta = double("applied_delta").default(0.0)
        val botReply = text("bot_reply")
        val createdAt = long("created_at")

        override val primaryKey = PrimaryKey(id)
    }

    object WatchAiTaskConfigs : Table("watch_ai_task_configs") {
        val guildId = varchar("guild_id", 64)
        val taskType = varchar("task_type", 24)
        val modelName = varchar("model_name", 128).nullable()
        val thinkingLevel = varchar("thinking_level", 16).nullable()
        val updatedAt = long("updated_at")

        override val primaryKey = PrimaryKey(guildId, taskType)
    }

    init {
        transaction(database) {
            SchemaUtils.create(WatchAiRules, WatchAiFeedbacks, WatchAppeals, WatchAiTaskConfigs)
        }
    }

    fun addRule(
        guildId: String,
        targetId: Long?,
        ruleType: AiRuleType,
        description: String,
        weightHint: AiWeightHint,
        createdBy: String,
    ): WatchAiRule = transaction(database) {
        val now = System.currentTimeMillis()
        val id = WatchAiRules.insert {
            it[WatchAiRules.guildId] = guildId
            it[WatchAiRules.targetId] = targetId
            it[WatchAiRules.ruleType] = ruleType.name
            it[WatchAiRules.description] = description
            it[WatchAiRules.weightHint] = weightHint.name
            it[WatchAiRules.createdBy] = createdBy
            it[WatchAiRules.createdAt] = now
        }[WatchAiRules.id]
        WatchAiRule(id, guildId, targetId, ruleType, description, weightHint, createdBy, now)
    }

    fun listRulesForEvaluation(guildId: String, targetId: Long?): List<WatchAiRule> = transaction(database) {
        WatchAiRules.selectAll()
            .where {
                val scope = if (targetId != null) {
                    (WatchAiRules.targetId eq targetId) or WatchAiRules.targetId.isNull()
                } else {
                    WatchAiRules.targetId.isNull()
                }
                (WatchAiRules.guildId eq guildId) and scope
            }
            .orderBy(WatchAiRules.createdAt, SortOrder.ASC)
            .map { it.toRule() }
    }

    fun listRulesByGuild(guildId: String): List<WatchAiRule> = transaction(database) {
        WatchAiRules.selectAll()
            .where { WatchAiRules.guildId eq guildId }
            .orderBy(WatchAiRules.id, SortOrder.ASC)
            .map { it.toRule() }
    }

    fun getRuleById(guildId: String, ruleId: Long): WatchAiRule? = transaction(database) {
        WatchAiRules.selectAll()
            .where { (WatchAiRules.guildId eq guildId) and (WatchAiRules.id eq ruleId) }
            .singleOrNull()
            ?.toRule()
    }

    fun updateRule(
        guildId: String,
        ruleId: Long,
        ruleType: AiRuleType? = null,
        description: String? = null,
        weightHint: AiWeightHint? = null,
    ): WatchAiRule? = transaction(database) {
        val current = WatchAiRules.selectAll()
            .where { (WatchAiRules.guildId eq guildId) and (WatchAiRules.id eq ruleId) }
            .singleOrNull()
            ?.toRule() ?: return@transaction null

        val newType = ruleType ?: current.ruleType
        val newDesc = description?.trim()?.takeIf { it.isNotEmpty() } ?: current.description
        val newWeight = weightHint ?: current.weightHint

        WatchAiRules.update({ (WatchAiRules.guildId eq guildId) and (WatchAiRules.id eq ruleId) }) {
            it[WatchAiRules.ruleType] = newType.name
            it[WatchAiRules.description] = newDesc
            it[WatchAiRules.weightHint] = newWeight.name
        }

        current.copy(
            ruleType = newType,
            description = newDesc,
            weightHint = newWeight,
        )
    }

    fun removeRule(guildId: String, ruleId: Long): Boolean = transaction(database) {
        WatchAiRules.deleteWhere {
            (WatchAiRules.guildId eq guildId) and (WatchAiRules.id eq ruleId)
        } > 0
    }

    fun addFeedback(
        guildId: String,
        targetId: Long?,
        scoreEventId: Long?,
        messageContent: String,
        contextExcerpt: String?,
        originalDelta: Double,
        expectedDelta: Double,
        verdict: AiFeedbackVerdict,
        note: String?,
        reviewerUserId: String,
    ): WatchAiFeedback = transaction(database) {
        val now = System.currentTimeMillis()
        val id = WatchAiFeedbacks.insert {
            it[WatchAiFeedbacks.guildId] = guildId
            it[WatchAiFeedbacks.targetId] = targetId
            it[WatchAiFeedbacks.scoreEventId] = scoreEventId
            it[WatchAiFeedbacks.messageContent] = messageContent.take(500)
            it[WatchAiFeedbacks.contextExcerpt] = contextExcerpt?.take(1000)
            it[WatchAiFeedbacks.originalDelta] = originalDelta
            it[WatchAiFeedbacks.expectedDelta] = expectedDelta
            it[WatchAiFeedbacks.verdict] = verdict.name
            it[WatchAiFeedbacks.note] = note
            it[WatchAiFeedbacks.reviewerUserId] = reviewerUserId
            it[WatchAiFeedbacks.createdAt] = now
        }[WatchAiFeedbacks.id]
        WatchAiFeedback(
            id = id,
            guildId = guildId,
            targetId = targetId,
            scoreEventId = scoreEventId,
            messageContent = messageContent.take(500),
            contextExcerpt = contextExcerpt?.take(1000),
            originalDelta = originalDelta,
            expectedDelta = expectedDelta,
            verdict = verdict,
            note = note,
            reviewerUserId = reviewerUserId,
            createdAt = now,
        )
    }

    /**
     * 対象者専用のフィードバックを優先し、合計 limit 件まで最新順で取得する（Few-shotプロンプト注入用）。
     */
    fun getFewShotFeedbacks(guildId: String, targetId: Long?, limit: Int = 12): List<WatchAiFeedback> =
        transaction(database) {
            val targetSpecific = if (targetId != null) {
                WatchAiFeedbacks.selectAll()
                    .where { (WatchAiFeedbacks.guildId eq guildId) and (WatchAiFeedbacks.targetId eq targetId) }
                    .orderBy(WatchAiFeedbacks.createdAt, SortOrder.DESC)
                    .limit(limit)
                    .map { it.toFeedback() }
            } else {
                emptyList()
            }

            if (targetSpecific.size >= limit) return@transaction targetSpecific

            val remaining = limit - targetSpecific.size
            val guildWide = WatchAiFeedbacks.selectAll()
                .where { (WatchAiFeedbacks.guildId eq guildId) and WatchAiFeedbacks.targetId.isNull() }
                .orderBy(WatchAiFeedbacks.createdAt, SortOrder.DESC)
                .limit(remaining)
                .map { it.toFeedback() }

            targetSpecific + guildWide
        }

    fun hasFinalizedAppealForEvent(scoreEventId: Long): Boolean = transaction(database) {
        WatchAppeals.selectAll()
            .where { WatchAppeals.scoreEventId eq scoreEventId }
            .any { AppealDecision.fromString(it[WatchAppeals.decision]).isFinalizedReview }
    }

    fun hasAlreadyRefundedAppealForEvent(scoreEventId: Long): Boolean = transaction(database) {
        WatchAppeals.selectAll()
            .where { WatchAppeals.scoreEventId eq scoreEventId }
            .any {
                val dec = AppealDecision.fromString(it[WatchAppeals.decision])
                dec == AppealDecision.REVOKED || dec == AppealDecision.REDUCED
            }
    }

    fun getLastAppealTimestamp(guildId: String, targetId: Long): Long? = transaction(database) {
        WatchAppeals.selectAll()
            .where { (WatchAppeals.guildId eq guildId) and (WatchAppeals.targetId eq targetId) }
            .orderBy(WatchAppeals.createdAt, SortOrder.DESC)
            .limit(1)
            .singleOrNull()
            ?.get(WatchAppeals.createdAt)
    }

    fun recordAppeal(
        guildId: String,
        targetId: Long,
        cycleId: Long,
        scoreEventId: Long?,
        appealChannelId: String,
        appealMessageId: String,
        appealContent: String,
        decision: AppealDecision,
        appliedDelta: Double,
        botReply: String,
    ): WatchAppeal = transaction(database) {
        val now = System.currentTimeMillis()
        val id = WatchAppeals.insert {
            it[WatchAppeals.guildId] = guildId
            it[WatchAppeals.targetId] = targetId
            it[WatchAppeals.cycleId] = cycleId
            it[WatchAppeals.scoreEventId] = scoreEventId
            it[WatchAppeals.appealChannelId] = appealChannelId
            it[WatchAppeals.appealMessageId] = appealMessageId
            it[WatchAppeals.appealContent] = appealContent.take(1000)
            it[WatchAppeals.decision] = decision.name
            it[WatchAppeals.appliedDelta] = appliedDelta
            it[WatchAppeals.botReply] = botReply.take(2000)
            it[WatchAppeals.createdAt] = now
        }[WatchAppeals.id]

        WatchAppeal(
            id = id,
            guildId = guildId,
            targetId = targetId,
            cycleId = cycleId,
            scoreEventId = scoreEventId,
            appealChannelId = appealChannelId,
            appealMessageId = appealMessageId,
            appealContent = appealContent.take(1000),
            decision = decision,
            appliedDelta = appliedDelta,
            botReply = botReply.take(2000),
            createdAt = now,
        )
    }

    fun getTaskConfig(guildId: String, taskType: AiTaskType): WatchAiTaskConfig? = transaction(database) {
        WatchAiTaskConfigs.selectAll()
            .where { (WatchAiTaskConfigs.guildId eq guildId) and (WatchAiTaskConfigs.taskType eq taskType.name) }
            .singleOrNull()
            ?.let {
                WatchAiTaskConfig(
                    guildId = it[WatchAiTaskConfigs.guildId],
                    taskType = AiTaskType.fromString(it[WatchAiTaskConfigs.taskType]) ?: taskType,
                    modelName = it[WatchAiTaskConfigs.modelName],
                    thinkingLevel = it[WatchAiTaskConfigs.thinkingLevel],
                    updatedAt = it[WatchAiTaskConfigs.updatedAt],
                )
            }
    }

    fun listTaskConfigsByGuild(guildId: String): Map<AiTaskType, WatchAiTaskConfig> = transaction(database) {
        WatchAiTaskConfigs.selectAll()
            .where { WatchAiTaskConfigs.guildId eq guildId }
            .mapNotNull { row ->
                val task = AiTaskType.fromString(row[WatchAiTaskConfigs.taskType]) ?: return@mapNotNull null
                task to WatchAiTaskConfig(
                    guildId = row[WatchAiTaskConfigs.guildId],
                    taskType = task,
                    modelName = row[WatchAiTaskConfigs.modelName],
                    thinkingLevel = row[WatchAiTaskConfigs.thinkingLevel],
                    updatedAt = row[WatchAiTaskConfigs.updatedAt],
                )
            }
            .toMap()
    }

    fun upsertTaskConfig(
        guildId: String,
        taskType: AiTaskType,
        modelName: String?,
        thinkingLevel: String?,
        updateModel: Boolean,
        updateThinking: Boolean,
    ): WatchAiTaskConfig = transaction(database) {
        val now = System.currentTimeMillis()
        val existing = getTaskConfig(guildId, taskType)
        val newModel = if (updateModel) modelName else existing?.modelName
        val newThinking = if (updateThinking) thinkingLevel else existing?.thinkingLevel

        if (existing != null) {
            WatchAiTaskConfigs.update({
                (WatchAiTaskConfigs.guildId eq guildId) and (WatchAiTaskConfigs.taskType eq taskType.name)
            }) {
                it[WatchAiTaskConfigs.modelName] = newModel
                it[WatchAiTaskConfigs.thinkingLevel] = newThinking
                it[WatchAiTaskConfigs.updatedAt] = now
            }
        } else {
            WatchAiTaskConfigs.insert {
                it[WatchAiTaskConfigs.guildId] = guildId
                it[WatchAiTaskConfigs.taskType] = taskType.name
                it[WatchAiTaskConfigs.modelName] = newModel
                it[WatchAiTaskConfigs.thinkingLevel] = newThinking
                it[WatchAiTaskConfigs.updatedAt] = now
            }
        }
        WatchAiTaskConfig(guildId, taskType, newModel, newThinking, now)
    }

    private fun ResultRow.toRule(): WatchAiRule = WatchAiRule(
        id = this[WatchAiRules.id],
        guildId = this[WatchAiRules.guildId],
        targetId = this[WatchAiRules.targetId],
        ruleType = AiRuleType.fromString(this[WatchAiRules.ruleType]),
        description = this[WatchAiRules.description],
        weightHint = AiWeightHint.fromString(this[WatchAiRules.weightHint]),
        createdBy = this[WatchAiRules.createdBy],
        createdAt = this[WatchAiRules.createdAt],
    )

    private fun ResultRow.toFeedback(): WatchAiFeedback = WatchAiFeedback(
        id = this[WatchAiFeedbacks.id],
        guildId = this[WatchAiFeedbacks.guildId],
        targetId = this[WatchAiFeedbacks.targetId],
        scoreEventId = this[WatchAiFeedbacks.scoreEventId],
        messageContent = this[WatchAiFeedbacks.messageContent],
        contextExcerpt = this[WatchAiFeedbacks.contextExcerpt],
        originalDelta = this[WatchAiFeedbacks.originalDelta],
        expectedDelta = this[WatchAiFeedbacks.expectedDelta],
        verdict = AiFeedbackVerdict.fromString(this[WatchAiFeedbacks.verdict]),
        note = this[WatchAiFeedbacks.note],
        reviewerUserId = this[WatchAiFeedbacks.reviewerUserId],
        createdAt = this[WatchAiFeedbacks.createdAt],
    )
}

package jp.simplespace.db

import kotlinx.serialization.Serializable
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction

@Serializable
data class AiApiUsageRecord(
    val id: Long,
    val guildId: String?,
    val taskType: String,
    val modelName: String,
    val thinkingLevel: String?,
    val inputTokens: Long,
    val outputTokens: Long,
    val thinkingTokens: Long,
    val cachedTokens: Long,
    val estimatedCostUsd: Double,
    val note: String?,
    val createdAt: Long,
)

data class AiUsageBreakdownItem(
    val key: String,
    val calls: Long,
    val inputTokens: Long,
    val outputTokens: Long,
    val thinkingTokens: Long,
    val cachedTokens: Long,
    val estimatedCostUsd: Double,
)

data class AiUsageSummary(
    val totalCalls: Long,
    val totalInputTokens: Long,
    val totalOutputTokens: Long,
    val totalThinkingTokens: Long,
    val totalCachedTokens: Long,
    val totalEstimatedCostUsd: Double,
    val byModel: List<AiUsageBreakdownItem>,
    val byTask: List<AiUsageBreakdownItem>,
)

object AiModelPricing {
    const val JPY_PER_USD = 150.0

    data class ModelRates(
        val inputUsdPerMillion: Double,
        val outputUsdPerMillion: Double,
        val cachedInputUsdPerMillion: Double,
    )

    fun resolveRates(modelName: String): ModelRates {
        val m = modelName.lowercase()
        return when {
            m.contains("live") -> ModelRates(
                inputUsdPerMillion = 3.00,
                outputUsdPerMillion = 12.00,
                cachedInputUsdPerMillion = 0.30,
            )
            m.contains("carbon") || m.contains("pro") -> ModelRates(
                inputUsdPerMillion = 2.00,
                outputUsdPerMillion = 12.00,
                cachedInputUsdPerMillion = 0.20,
            )
            m.contains("hydrogen") || m.contains("flash-lite") || m.contains("lite") -> ModelRates(
                inputUsdPerMillion = 0.25,
                outputUsdPerMillion = 1.50,
                cachedInputUsdPerMillion = 0.025,
            )
            m.contains("argon") || m.contains("neon") || m.contains("flash") -> ModelRates(
                inputUsdPerMillion = 0.50,
                outputUsdPerMillion = 3.00,
                cachedInputUsdPerMillion = 0.05,
            )
            else -> ModelRates(
                inputUsdPerMillion = 0.50,
                outputUsdPerMillion = 3.00,
                cachedInputUsdPerMillion = 0.05,
            )
        }
    }

    fun estimateCostUsd(
        modelName: String,
        inputTokens: Long,
        outputTokens: Long,
        thinkingTokens: Long = 0L,
        cachedTokens: Long = 0L,
    ): Double {
        val rates = resolveRates(modelName)
        val nonCachedInput = (inputTokens - cachedTokens).coerceAtLeast(0L)
        val totalOutput = (outputTokens + thinkingTokens).coerceAtLeast(0L)
        return (nonCachedInput / 1_000_000.0) * rates.inputUsdPerMillion +
            (cachedTokens.coerceAtLeast(0L) / 1_000_000.0) * rates.cachedInputUsdPerMillion +
            (totalOutput / 1_000_000.0) * rates.outputUsdPerMillion
    }

    fun formatUsdAndJpy(usd: Double): String {
        val jpy = usd * JPY_PER_USD
        return if (usd < 0.01) {
            String.format(java.util.Locale.US, "約%.2f円 ($%.4f)", jpy, usd)
        } else {
            String.format(java.util.Locale.US, "約%.1f円 ($%.3f)", jpy, usd)
        }
    }
}

class AiUsageService(private val database: Database) {
    object AiApiUsageLogs : Table("ai_api_usage_logs") {
        val id = long("id").autoIncrement()
        val guildId = varchar("guild_id", 64).nullable()
        val taskType = varchar("task_type", 32)
        val modelName = varchar("model_name", 128)
        val thinkingLevel = varchar("thinking_level", 32).nullable()
        val inputTokens = long("input_tokens").default(0L)
        val outputTokens = long("output_tokens").default(0L)
        val thinkingTokens = long("thinking_tokens").default(0L)
        val cachedTokens = long("cached_tokens").default(0L)
        val estimatedCostUsd = double("estimated_cost_usd").default(0.0)
        val note = varchar("note", 256).nullable()
        val createdAt = long("created_at")

        override val primaryKey = PrimaryKey(id)
    }

    init {
        transaction(database) {
            SchemaUtils.create(AiApiUsageLogs)
        }
    }

    fun recordUsage(
        guildId: String?,
        taskType: String,
        modelName: String,
        thinkingLevel: String? = null,
        inputTokens: Long = 0L,
        outputTokens: Long = 0L,
        thinkingTokens: Long = 0L,
        cachedTokens: Long = 0L,
        estimatedCostUsd: Double? = null,
        note: String? = null,
        createdAt: Long = System.currentTimeMillis(),
    ): Long {
        val cost = estimatedCostUsd ?: AiModelPricing.estimateCostUsd(
            modelName = modelName,
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            thinkingTokens = thinkingTokens,
            cachedTokens = cachedTokens,
        )
        return transaction(database) {
            AiApiUsageLogs.insert {
                it[AiApiUsageLogs.guildId] = guildId?.take(64)
                it[AiApiUsageLogs.taskType] = taskType.take(32)
                it[AiApiUsageLogs.modelName] = modelName.take(128)
                it[AiApiUsageLogs.thinkingLevel] = thinkingLevel?.take(32)
                it[AiApiUsageLogs.inputTokens] = inputTokens.coerceAtLeast(0L)
                it[AiApiUsageLogs.outputTokens] = outputTokens.coerceAtLeast(0L)
                it[AiApiUsageLogs.thinkingTokens] = thinkingTokens.coerceAtLeast(0L)
                it[AiApiUsageLogs.cachedTokens] = cachedTokens.coerceAtLeast(0L)
                it[AiApiUsageLogs.estimatedCostUsd] = cost.coerceAtLeast(0.0)
                it[AiApiUsageLogs.note] = note?.take(256)
                it[AiApiUsageLogs.createdAt] = createdAt
            }[AiApiUsageLogs.id]
        }
    }

    fun summarize(sinceMs: Long? = null, guildId: String? = null): AiUsageSummary {
        val rows = transaction(database) {
            val base = AiApiUsageLogs.selectAll()
            val query = when {
                sinceMs != null && guildId != null -> base.where {
                    (AiApiUsageLogs.createdAt greaterEq sinceMs) and (AiApiUsageLogs.guildId eq guildId)
                }
                sinceMs != null -> base.where { AiApiUsageLogs.createdAt greaterEq sinceMs }
                guildId != null -> base.where { AiApiUsageLogs.guildId eq guildId }
                else -> base
            }
            query.map { it.toRecord() }
        }

        val byModel = rows.groupBy { it.modelName }.map { (model, list) ->
            AiUsageBreakdownItem(
                key = model,
                calls = list.size.toLong(),
                inputTokens = list.sumOf { it.inputTokens },
                outputTokens = list.sumOf { it.outputTokens },
                thinkingTokens = list.sumOf { it.thinkingTokens },
                cachedTokens = list.sumOf { it.cachedTokens },
                estimatedCostUsd = list.sumOf { it.estimatedCostUsd },
            )
        }.sortedByDescending { it.estimatedCostUsd }

        val byTask = rows.groupBy { it.taskType }.map { (task, list) ->
            AiUsageBreakdownItem(
                key = task,
                calls = list.size.toLong(),
                inputTokens = list.sumOf { it.inputTokens },
                outputTokens = list.sumOf { it.outputTokens },
                thinkingTokens = list.sumOf { it.thinkingTokens },
                cachedTokens = list.sumOf { it.cachedTokens },
                estimatedCostUsd = list.sumOf { it.estimatedCostUsd },
            )
        }.sortedByDescending { it.estimatedCostUsd }

        return AiUsageSummary(
            totalCalls = rows.size.toLong(),
            totalInputTokens = rows.sumOf { it.inputTokens },
            totalOutputTokens = rows.sumOf { it.outputTokens },
            totalThinkingTokens = rows.sumOf { it.thinkingTokens },
            totalCachedTokens = rows.sumOf { it.cachedTokens },
            totalEstimatedCostUsd = rows.sumOf { it.estimatedCostUsd },
            byModel = byModel,
            byTask = byTask,
        )
    }

    fun listRecent(
        limit: Int = 15,
        guildId: String? = null,
        modelFilter: String? = null,
        taskFilter: String? = null,
    ): List<AiApiUsageRecord> = transaction(database) {
        val safeLimit = limit.coerceIn(1, 50)
        val rows = AiApiUsageLogs.selectAll()
            .orderBy(AiApiUsageLogs.id, SortOrder.DESC)
            .limit(safeLimit * 6)
            .map { it.toRecord() }

        rows.asSequence()
            .filter { r -> guildId == null || r.guildId == guildId }
            .filter { r -> modelFilter.isNullOrBlank() || r.modelName.contains(modelFilter, ignoreCase = true) }
            .filter { r -> taskFilter.isNullOrBlank() || r.taskType.equals(taskFilter, ignoreCase = true) }
            .take(safeLimit)
            .toList()
    }

    private fun ResultRow.toRecord(): AiApiUsageRecord = AiApiUsageRecord(
        id = this[AiApiUsageLogs.id],
        guildId = this[AiApiUsageLogs.guildId],
        taskType = this[AiApiUsageLogs.taskType],
        modelName = this[AiApiUsageLogs.modelName],
        thinkingLevel = this[AiApiUsageLogs.thinkingLevel],
        inputTokens = this[AiApiUsageLogs.inputTokens],
        outputTokens = this[AiApiUsageLogs.outputTokens],
        thinkingTokens = this[AiApiUsageLogs.thinkingTokens],
        cachedTokens = this[AiApiUsageLogs.cachedTokens],
        estimatedCostUsd = this[AiApiUsageLogs.estimatedCostUsd],
        note = this[AiApiUsageLogs.note],
        createdAt = this[AiApiUsageLogs.createdAt],
    )
}

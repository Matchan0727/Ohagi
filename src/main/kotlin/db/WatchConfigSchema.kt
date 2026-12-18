package jp.simplespace.db

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.SchemaUtils
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import org.jetbrains.exposed.v1.jdbc.update

enum class WatchMessageType(
    val key: String,
    val displayName: String,
) {
    STATUS_BOARD("status_board", "ステータスカード新規投稿"),
    VOTE_BAN_START("vote_ban_start", "メンバー投票BAN開始"),
    REPORT_VOTE_START("report_vote_start", "違反報告・処罰投票開始"),
    BAN_WARNING("ban_warning", "処刑宣告・遺言待機通知"),
    BAN_EXECUTED("ban_executed", "BAN執行完了通知"),
    BAN_ERROR("ban_error", "BAN執行エラー通知"),
    REJOIN_RESTORE("rejoin_restore", "再参加＆ロール復元通知"),
    TICKET_SUGGESTION("ticket_suggestion", "AI処刑チケット承認提案"),
    TICKET_ISSUED("ticket_issued", "処刑チケット発行通知（全体／DM不可時）"),
    TICKET_EXECUTED("ticket_executed", "処刑チケット行使通知"),
    APPEAL_REPLY("appeal_reply", "異議申し立て・第三者再審査の返信");

    companion object {
        fun fromKey(key: String?): WatchMessageType? =
            entries.firstOrNull { it.key.equals(key?.trim(), ignoreCase = true) || it.name.equals(key?.trim(), ignoreCase = true) }
    }
}

enum class AiAutoTicketMode {
    OFF,
    APPROVAL,
    AUTO;

    companion object {
        fun fromString(value: String?): AiAutoTicketMode =
            entries.firstOrNull { it.name.equals(value, ignoreCase = true) } ?: APPROVAL
    }
}

@Serializable
data class WatchGuildConfig(
    val guildId: String,
    val defaultChannelId: String? = null,
    val approvalChannelId: String? = null,
    val managerRoleId: String? = null,
    val banGraceSeconds: Int = 60,
    val aiEnabled: Boolean = true,
    val aiSensitivity: Double = 1.0,
    val aiMaxDeltaPerEval: Double = 25.0,
    val aiAutoTicketMode: AiAutoTicketMode = AiAutoTicketMode.APPROVAL,
    val excludedChannelIds: List<String> = emptyList(),
    val decayEnabled: Boolean = true,
    val decayGraceHours: Int = 24,
    val decayIntervalHours: Int = 6,
    val decayAmount: Double = 2.0,
    val decayCalmBonusMultiplier: Double = 1.5,
    val voteEnabled: Boolean = true,
    val voteDurationMinutes: Int = 15,
    val voteMinYesVotes: Int = 3,
    val votePassRatio: Double = 0.6,
    val voteCooldownMinutes: Int = 360,
    val voteUseLastWords: Boolean = true,
    val ticketUseLastWords: Boolean = true,
    val updatedAt: Long = System.currentTimeMillis(),
)

@Serializable
data class WatchTarget(
    val id: Long,
    val guildId: String,
    val userId: String,
    val dedicatedChannelId: String?,
    val personaNote: String?,
    val active: Boolean,
    val currentCycleId: Long?,
    val createdBy: String,
    val createdAt: Long,
)

@Serializable
data class WatchGraveyardConfig(
    val guildId: String,
    val isPublic: Boolean = false,
    val updatedAt: Long = System.currentTimeMillis(),
)

@Serializable
data class WatchViolationReactionConfig(
    val guildId: String,
    val enabled: Boolean = false,
    val lowEmoji: String? = DEFAULT_LOW_EMOJI,
    val mediumEmoji: String? = DEFAULT_MEDIUM_EMOJI,
    val highEmoji: String? = DEFAULT_HIGH_EMOJI,
    val mediumThreshold: Double = DEFAULT_MEDIUM_THRESHOLD,
    val highThreshold: Double = DEFAULT_HIGH_THRESHOLD,
    val updatedAt: Long = System.currentTimeMillis(),
) {
    /**
     * 違反度増分（%）に応じたリアクション絵文字を返す。
     * 無効または該当絵文字なしの場合は null。
     */
    fun resolveEmojiForDelta(delta: Double): String? {
        if (!enabled || delta <= 0.0) return null
        val chosen = when {
            delta >= highThreshold -> highEmoji
            delta >= mediumThreshold -> mediumEmoji
            else -> lowEmoji
        }
        return chosen?.trim()?.takeIf { it.isNotEmpty() }
    }

    companion object {
        const val DEFAULT_LOW_EMOJI = "⚠️"
        const val DEFAULT_MEDIUM_EMOJI = "🚨"
        const val DEFAULT_HIGH_EMOJI = "💀"
        const val DEFAULT_MEDIUM_THRESHOLD = 6.0
        const val DEFAULT_HIGH_THRESHOLD = 13.0
    }
}

@Serializable
data class WatchVcConfig(
    val guildId: String,
    val enabled: Boolean = false,
    val autoJoin: Boolean = false,
    val minSpeechMs: Int = DEFAULT_MIN_SPEECH_MS,
    val silenceFlushMs: Int = DEFAULT_SILENCE_FLUSH_MS,
    val maxChunkSeconds: Int = DEFAULT_MAX_CHUNK_SECONDS,
    val rmsThreshold: Double = DEFAULT_RMS_THRESHOLD,
    val updatedAt: Long = System.currentTimeMillis(),
) {
    companion object {
        const val DEFAULT_MIN_SPEECH_MS = 250
        const val DEFAULT_SILENCE_FLUSH_MS = 3500
        const val DEFAULT_MAX_CHUNK_SECONDS = 20
        const val DEFAULT_RMS_THRESHOLD = 220.0
    }
}

@Serializable
data class WatchPrefilterConfig(
    val guildId: String,
    val minLength: Int = DEFAULT_MIN_LENGTH,
    val ignoreWords: List<String> = DEFAULT_IGNORE_WORDS,
    val updatedAt: Long = System.currentTimeMillis(),
) {
    companion object {
        const val DEFAULT_MIN_LENGTH = 2
        val DEFAULT_IGNORE_WORDS = listOf(
            "草", "w", "ww", "www", "ok", "おk", "おけ",
            "了解", "りょ", "はい", "うん", "わかる", "なるほど",
            "ありがとう", "あざす", "おつ", "おつかれ", "おやすみ",
            "おはよ", "おはよう", "ただいま", "おかえり",
        )
    }
}

@Serializable
data class WatchTargetReportConfig(
    val targetId: Long,
    val guildId: String,
    val preset1: Double = DEFAULT_PRESET_1,
    val preset2: Double = DEFAULT_PRESET_2,
    val preset3: Double = DEFAULT_PRESET_3,
    val allowNegativeDelta: Boolean = DEFAULT_ALLOW_NEGATIVE,
    val updatedAt: Long = System.currentTimeMillis(),
) {
    fun presets(): List<Double> = listOf(preset1, preset2, preset3)

    companion object {
        const val DEFAULT_PRESET_1 = 5.0
        const val DEFAULT_PRESET_2 = 10.0
        const val DEFAULT_PRESET_3 = 15.0
        const val DEFAULT_ALLOW_NEGATIVE = true
    }
}

@Serializable
data class WatchRoleCounter(
    val id: Long,
    val guildId: String,
    val targetId: Long,
    val roleId: String,
    val nameTemplate: String,
    val currentNumber: Int,
    val step: Int,
    val updatedAt: Long,
) {
    fun nextNumber(): Int = currentNumber + step

    fun renderName(number: Int = currentNumber): String =
        nameTemplate.replace(PLACEHOLDER, number.toString()).take(100)

    companion object {
        const val PLACEHOLDER = "{n}"
        private val LAST_NUMBER_REGEX = Regex("""(\d+)(?!.*\d)""")

        /**
         * 既存ロール名（例: "sasalive 9期生"）の末尾の数値からテンプレートと現在値を自動推定する。
         */
        fun inferFromRoleName(roleName: String): Pair<String, Int>? {
            val match = LAST_NUMBER_REGEX.find(roleName) ?: return null
            val num = match.value.toIntOrNull() ?: return null
            val template = roleName.substring(0, match.range.first) + PLACEHOLDER + roleName.substring(match.range.last + 1)
            return template to num
        }
    }
}

class WatchConfigService(private val database: Database) {
    private val json = Json { ignoreUnknownKeys = true }
    private val hiddenTargetCache = java.util.concurrent.ConcurrentHashMap<Long, Boolean>()
    private val messageMentionCache = java.util.concurrent.ConcurrentHashMap<Pair<String, String>, String>()
    private val prefilterCache = java.util.concurrent.ConcurrentHashMap<String, WatchPrefilterConfig>()
    private val vcConfigCache = java.util.concurrent.ConcurrentHashMap<String, WatchVcConfig>()
    private val reactionConfigCache = java.util.concurrent.ConcurrentHashMap<String, WatchViolationReactionConfig>()
    private val graveyardConfigCache = java.util.concurrent.ConcurrentHashMap<String, WatchGraveyardConfig>()

    object WatchGuildConfigs : Table("watch_guild_configs") {
        val guildId = varchar("guild_id", 64)
        val defaultChannelId = varchar("default_channel_id", 64).nullable()
        val approvalChannelId = varchar("approval_channel_id", 64).nullable()
        val managerRoleId = varchar("manager_role_id", 64).nullable()
        val banGraceSeconds = integer("ban_grace_seconds").default(60)
        val aiEnabled = bool("ai_enabled").default(true)
        val aiSensitivity = double("ai_sensitivity").default(1.0)
        val aiMaxDeltaPerEval = double("ai_max_delta_per_eval").default(25.0)
        val aiAutoTicketMode = varchar("ai_auto_ticket_mode", 16).default(AiAutoTicketMode.APPROVAL.name)
        val excludedChannelIdsJson = text("excluded_channel_ids_json").default("[]")
        val decayEnabled = bool("decay_enabled").default(true)
        val decayGraceHours = integer("decay_grace_hours").default(24)
        val decayIntervalHours = integer("decay_interval_hours").default(6)
        val decayAmount = double("decay_amount").default(2.0)
        val decayCalmBonusMultiplier = double("decay_calm_bonus_multiplier").default(1.5)
        val voteEnabled = bool("vote_enabled").default(true)
        val voteDurationMinutes = integer("vote_duration_minutes").default(15)
        val voteMinYesVotes = integer("vote_min_yes_votes").default(3)
        val votePassRatio = double("vote_pass_ratio").default(0.6)
        val voteCooldownMinutes = integer("vote_cooldown_minutes").default(360)
        val voteUseLastWords = bool("vote_use_last_words").default(true)
        val ticketUseLastWords = bool("ticket_use_last_words").default(true)
        val updatedAt = long("updated_at")

        override val primaryKey = PrimaryKey(guildId)
    }

    object WatchTargets : Table("watch_targets") {
        val id = long("id").autoIncrement()
        val guildId = varchar("guild_id", 64)
        val userId = varchar("user_id", 64)
        val dedicatedChannelId = varchar("dedicated_channel_id", 64).nullable()
        val personaNote = text("persona_note").nullable()
        val active = bool("active").default(true)
        val currentCycleId = long("current_cycle_id").nullable()
        val createdBy = varchar("created_by", 64)
        val createdAt = long("created_at")

        override val primaryKey = PrimaryKey(id)

        init {
            uniqueIndex("uq_watch_targets_guild_user", guildId, userId)
        }
    }

    object WatchTargetRoleCounters : Table("watch_target_role_counters") {
        val id = long("id").autoIncrement()
        val guildId = varchar("guild_id", 64).index("idx_watch_role_counters_guild")
        val targetId = long("target_id").index("idx_watch_role_counters_target")
        val roleId = varchar("role_id", 64)
        val nameTemplate = varchar("name_template", 120)
        val currentNumber = integer("current_number")
        val step = integer("step").default(1)
        val updatedAt = long("updated_at")

        override val primaryKey = PrimaryKey(id)

        init {
            uniqueIndex("uq_watch_role_counter_target_role", targetId, roleId)
        }
    }

    object WatchTargetReportConfigs : Table("watch_target_report_configs") {
        val targetId = long("target_id")
        val guildId = varchar("guild_id", 64).index("idx_watch_target_report_cfg_guild")
        val preset1 = double("preset_1").default(WatchTargetReportConfig.DEFAULT_PRESET_1)
        val preset2 = double("preset_2").default(WatchTargetReportConfig.DEFAULT_PRESET_2)
        val preset3 = double("preset_3").default(WatchTargetReportConfig.DEFAULT_PRESET_3)
        val allowNegativeDelta = bool("allow_negative_delta").default(WatchTargetReportConfig.DEFAULT_ALLOW_NEGATIVE)
        val updatedAt = long("updated_at")

        override val primaryKey = PrimaryKey(targetId)
    }

    object WatchTargetModes : Table("watch_target_modes") {
        val targetId = long("target_id")
        val guildId = varchar("guild_id", 64).index("idx_watch_target_modes_guild")
        val hidden = bool("hidden").default(false)
        val updatedAt = long("updated_at")

        override val primaryKey = PrimaryKey(targetId)
    }

    object WatchMessageMentions : Table("watch_message_mentions") {
        val guildId = varchar("guild_id", 64)
        val messageType = varchar("message_type", 32)
        val mentionText = varchar("mention_text", 256)
        val updatedAt = long("updated_at")

        override val primaryKey = PrimaryKey(guildId, messageType)
    }

    object WatchPrefilterConfigs : Table("watch_prefilter_configs") {
        val guildId = varchar("guild_id", 64)
        val minLength = integer("min_length").default(WatchPrefilterConfig.DEFAULT_MIN_LENGTH)
        val ignoreWordsJson = text("ignore_words_json")
        val updatedAt = long("updated_at")

        override val primaryKey = PrimaryKey(guildId)
    }

    object WatchVcConfigs : Table("watch_vc_configs") {
        val guildId = varchar("guild_id", 64)
        val enabled = bool("enabled").default(false)
        val autoJoin = bool("auto_join").default(false)
        val minSpeechMs = integer("min_speech_ms").default(WatchVcConfig.DEFAULT_MIN_SPEECH_MS)
        val silenceFlushMs = integer("silence_flush_ms").default(WatchVcConfig.DEFAULT_SILENCE_FLUSH_MS)
        val maxChunkSeconds = integer("max_chunk_seconds").default(WatchVcConfig.DEFAULT_MAX_CHUNK_SECONDS)
        val rmsThreshold = double("rms_threshold").default(WatchVcConfig.DEFAULT_RMS_THRESHOLD)
        val updatedAt = long("updated_at")

        override val primaryKey = PrimaryKey(guildId)
    }

    object WatchViolationReactionConfigs : Table("watch_violation_reaction_configs") {
        val guildId = varchar("guild_id", 64)
        val enabled = bool("enabled").default(false)
        val lowEmoji = varchar("low_emoji", 128).nullable()
        val mediumEmoji = varchar("medium_emoji", 128).nullable()
        val highEmoji = varchar("high_emoji", 128).nullable()
        val mediumThreshold = double("medium_threshold").default(WatchViolationReactionConfig.DEFAULT_MEDIUM_THRESHOLD)
        val highThreshold = double("high_threshold").default(WatchViolationReactionConfig.DEFAULT_HIGH_THRESHOLD)
        val updatedAt = long("updated_at")

        override val primaryKey = PrimaryKey(guildId)
    }

    object WatchGraveyardConfigs : Table("watch_graveyard_configs") {
        val guildId = varchar("guild_id", 64)
        val isPublic = bool("is_public").default(false)
        val updatedAt = long("updated_at")

        override val primaryKey = PrimaryKey(guildId)
    }

    init {
        transaction(database) {
            SchemaUtils.create(
                WatchGuildConfigs,
                WatchTargets,
                WatchTargetRoleCounters,
                WatchTargetReportConfigs,
                WatchTargetModes,
                WatchMessageMentions,
                WatchPrefilterConfigs,
                WatchVcConfigs,
                WatchViolationReactionConfigs,
                WatchGraveyardConfigs,
            )
        }
    }

    fun getOrCreateConfig(guildId: String): WatchGuildConfig = transaction(database) {
        WatchGuildConfigs.selectAll()
            .where { WatchGuildConfigs.guildId eq guildId }
            .singleOrNull()
            ?.toConfig()
            ?: run {
                val now = System.currentTimeMillis()
                WatchGuildConfigs.insert {
                    it[WatchGuildConfigs.guildId] = guildId
                    it[WatchGuildConfigs.updatedAt] = now
                }
                WatchGuildConfig(guildId = guildId, updatedAt = now)
            }
    }

    fun updateConfig(guildId: String, transform: (WatchGuildConfig) -> WatchGuildConfig): WatchGuildConfig {
        val current = getOrCreateConfig(guildId)
        val updated = transform(current).copy(guildId = guildId, updatedAt = System.currentTimeMillis())
        val excludedJson = json.encodeToString(updated.excludedChannelIds.distinct())
        transaction(database) {
            WatchGuildConfigs.update({ WatchGuildConfigs.guildId eq guildId }) {
                it[defaultChannelId] = updated.defaultChannelId
                it[approvalChannelId] = updated.approvalChannelId
                it[managerRoleId] = updated.managerRoleId
                it[banGraceSeconds] = updated.banGraceSeconds
                it[aiEnabled] = updated.aiEnabled
                it[aiSensitivity] = updated.aiSensitivity
                it[aiMaxDeltaPerEval] = updated.aiMaxDeltaPerEval
                it[aiAutoTicketMode] = updated.aiAutoTicketMode.name
                it[excludedChannelIdsJson] = excludedJson
                it[decayEnabled] = updated.decayEnabled
                it[decayGraceHours] = updated.decayGraceHours
                it[decayIntervalHours] = updated.decayIntervalHours
                it[decayAmount] = updated.decayAmount
                it[decayCalmBonusMultiplier] = updated.decayCalmBonusMultiplier
                it[voteEnabled] = updated.voteEnabled
                it[voteDurationMinutes] = updated.voteDurationMinutes
                it[voteMinYesVotes] = updated.voteMinYesVotes
                it[votePassRatio] = updated.votePassRatio
                it[voteCooldownMinutes] = updated.voteCooldownMinutes
                it[voteUseLastWords] = updated.voteUseLastWords
                it[ticketUseLastWords] = updated.ticketUseLastWords
                it[updatedAt] = updated.updatedAt
            }
        }
        return updated
    }

    fun upsertTarget(
        guildId: String,
        userId: String,
        dedicatedChannelId: String?,
        personaNote: String?,
        createdBy: String,
    ): WatchTarget = transaction(database) {
        val existing = WatchTargets.selectAll()
            .where { (WatchTargets.guildId eq guildId) and (WatchTargets.userId eq userId) }
            .singleOrNull()
            ?.toTarget()

        if (existing != null) {
            WatchTargets.update({ WatchTargets.id eq existing.id }) {
                it[WatchTargets.dedicatedChannelId] = dedicatedChannelId ?: existing.dedicatedChannelId
                it[WatchTargets.personaNote] = personaNote ?: existing.personaNote
                it[WatchTargets.active] = true
            }
            existing.copy(
                dedicatedChannelId = dedicatedChannelId ?: existing.dedicatedChannelId,
                personaNote = personaNote ?: existing.personaNote,
                active = true,
            )
        } else {
            val now = System.currentTimeMillis()
            val id = WatchTargets.insert {
                it[WatchTargets.guildId] = guildId
                it[WatchTargets.userId] = userId
                it[WatchTargets.dedicatedChannelId] = dedicatedChannelId
                it[WatchTargets.personaNote] = personaNote
                it[WatchTargets.active] = true
                it[WatchTargets.currentCycleId] = null
                it[WatchTargets.createdBy] = createdBy
                it[WatchTargets.createdAt] = now
            }[WatchTargets.id]
            WatchTarget(
                id = id,
                guildId = guildId,
                userId = userId,
                dedicatedChannelId = dedicatedChannelId,
                personaNote = personaNote,
                active = true,
                currentCycleId = null,
                createdBy = createdBy,
                createdAt = now,
            )
        }
    }

    fun getTargetById(targetId: Long): WatchTarget? = transaction(database) {
        WatchTargets.selectAll()
            .where { WatchTargets.id eq targetId }
            .singleOrNull()
            ?.toTarget()
    }

    fun getTarget(guildId: String, userId: String, activeOnly: Boolean = true): WatchTarget? = transaction(database) {
        WatchTargets.selectAll()
            .where {
                val base = (WatchTargets.guildId eq guildId) and (WatchTargets.userId eq userId)
                if (activeOnly) base and (WatchTargets.active eq true) else base
            }
            .singleOrNull()
            ?.toTarget()
    }

    fun listTargets(guildId: String, activeOnly: Boolean = true): List<WatchTarget> = transaction(database) {
        WatchTargets.selectAll()
            .where {
                if (activeOnly) (WatchTargets.guildId eq guildId) and (WatchTargets.active eq true)
                else WatchTargets.guildId eq guildId
            }
            .map { it.toTarget() }
    }

    fun listActiveTargetsByUserId(userId: String): List<WatchTarget> = transaction(database) {
        WatchTargets.selectAll()
            .where { (WatchTargets.userId eq userId) and (WatchTargets.active eq true) }
            .map { it.toTarget() }
    }

    fun updateTargetCurrentCycle(targetId: Long, cycleId: Long?) {
        transaction(database) {
            WatchTargets.update({ WatchTargets.id eq targetId }) {
                it[WatchTargets.currentCycleId] = cycleId
            }
        }
    }

    fun updateTargetChannelAndNote(targetId: Long, dedicatedChannelId: String?, personaNote: String?, updateChannel: Boolean, updateNote: Boolean) {
        transaction(database) {
            WatchTargets.update({ WatchTargets.id eq targetId }) {
                if (updateChannel) it[WatchTargets.dedicatedChannelId] = dedicatedChannelId
                if (updateNote) it[WatchTargets.personaNote] = personaNote
            }
        }
    }

    fun deactivateTarget(targetId: Long) {
        transaction(database) {
            WatchTargets.update({ WatchTargets.id eq targetId }) {
                it[WatchTargets.active] = false
            }
        }
    }

    fun resolveStatusChannelId(target: WatchTarget, config: WatchGuildConfig): String? =
        target.dedicatedChannelId ?: config.defaultChannelId

    fun isDedicatedChannel(guildId: String, channelId: String): Boolean {
        val config = getOrCreateConfig(guildId)
        if (config.defaultChannelId == channelId || config.approvalChannelId == channelId) return true
        return listTargets(guildId, activeOnly = true).any { it.dedicatedChannelId == channelId }
    }

    fun upsertRoleCounter(
        guildId: String,
        targetId: Long,
        roleId: String,
        nameTemplate: String,
        currentNumber: Int,
        step: Int = 1,
    ): WatchRoleCounter = transaction(database) {
        val now = System.currentTimeMillis()
        val existing = WatchTargetRoleCounters.selectAll()
            .where { (WatchTargetRoleCounters.targetId eq targetId) and (WatchTargetRoleCounters.roleId eq roleId) }
            .singleOrNull()
            ?.toRoleCounter()

        if (existing != null) {
            WatchTargetRoleCounters.update({ WatchTargetRoleCounters.id eq existing.id }) {
                it[WatchTargetRoleCounters.nameTemplate] = nameTemplate.take(120)
                it[WatchTargetRoleCounters.currentNumber] = currentNumber
                it[WatchTargetRoleCounters.step] = step
                it[WatchTargetRoleCounters.updatedAt] = now
            }
            existing.copy(
                nameTemplate = nameTemplate.take(120),
                currentNumber = currentNumber,
                step = step,
                updatedAt = now,
            )
        } else {
            val id = WatchTargetRoleCounters.insert {
                it[WatchTargetRoleCounters.guildId] = guildId
                it[WatchTargetRoleCounters.targetId] = targetId
                it[WatchTargetRoleCounters.roleId] = roleId
                it[WatchTargetRoleCounters.nameTemplate] = nameTemplate.take(120)
                it[WatchTargetRoleCounters.currentNumber] = currentNumber
                it[WatchTargetRoleCounters.step] = step
                it[WatchTargetRoleCounters.updatedAt] = now
            }[WatchTargetRoleCounters.id]
            WatchRoleCounter(id, guildId, targetId, roleId, nameTemplate.take(120), currentNumber, step, now)
        }
    }

    fun listRoleCountersByTarget(targetId: Long): List<WatchRoleCounter> = transaction(database) {
        WatchTargetRoleCounters.selectAll()
            .where { WatchTargetRoleCounters.targetId eq targetId }
            .map { it.toRoleCounter() }
    }

    fun listRoleCountersByGuild(guildId: String): List<WatchRoleCounter> = transaction(database) {
        WatchTargetRoleCounters.selectAll()
            .where { WatchTargetRoleCounters.guildId eq guildId }
            .map { it.toRoleCounter() }
    }

    fun updateRoleCounterNumber(counterId: Long, newNumber: Int) {
        transaction(database) {
            WatchTargetRoleCounters.update({ WatchTargetRoleCounters.id eq counterId }) {
                it[WatchTargetRoleCounters.currentNumber] = newNumber
                it[WatchTargetRoleCounters.updatedAt] = System.currentTimeMillis()
            }
        }
    }

    fun removeRoleCounter(targetId: Long, roleId: String): Boolean = transaction(database) {
        WatchTargetRoleCounters.deleteWhere {
            (WatchTargetRoleCounters.targetId eq targetId) and (WatchTargetRoleCounters.roleId eq roleId)
        } > 0
    }

    private fun ResultRow.toRoleCounter(): WatchRoleCounter = WatchRoleCounter(
        id = this[WatchTargetRoleCounters.id],
        guildId = this[WatchTargetRoleCounters.guildId],
        targetId = this[WatchTargetRoleCounters.targetId],
        roleId = this[WatchTargetRoleCounters.roleId],
        nameTemplate = this[WatchTargetRoleCounters.nameTemplate],
        currentNumber = this[WatchTargetRoleCounters.currentNumber],
        step = this[WatchTargetRoleCounters.step],
        updatedAt = this[WatchTargetRoleCounters.updatedAt],
    )

    private fun ResultRow.toConfig(): WatchGuildConfig {
        val excluded = runCatching {
            json.decodeFromString<List<String>>(this[WatchGuildConfigs.excludedChannelIdsJson])
        }.getOrDefault(emptyList())
        return WatchGuildConfig(
            guildId = this[WatchGuildConfigs.guildId],
            defaultChannelId = this[WatchGuildConfigs.defaultChannelId],
            approvalChannelId = this[WatchGuildConfigs.approvalChannelId],
            managerRoleId = this[WatchGuildConfigs.managerRoleId],
            banGraceSeconds = this[WatchGuildConfigs.banGraceSeconds],
            aiEnabled = this[WatchGuildConfigs.aiEnabled],
            aiSensitivity = this[WatchGuildConfigs.aiSensitivity],
            aiMaxDeltaPerEval = this[WatchGuildConfigs.aiMaxDeltaPerEval],
            aiAutoTicketMode = AiAutoTicketMode.fromString(this[WatchGuildConfigs.aiAutoTicketMode]),
            excludedChannelIds = excluded,
            decayEnabled = this[WatchGuildConfigs.decayEnabled],
            decayGraceHours = this[WatchGuildConfigs.decayGraceHours],
            decayIntervalHours = this[WatchGuildConfigs.decayIntervalHours],
            decayAmount = this[WatchGuildConfigs.decayAmount],
            decayCalmBonusMultiplier = this[WatchGuildConfigs.decayCalmBonusMultiplier],
            voteEnabled = this[WatchGuildConfigs.voteEnabled],
            voteDurationMinutes = this[WatchGuildConfigs.voteDurationMinutes],
            voteMinYesVotes = this[WatchGuildConfigs.voteMinYesVotes],
            votePassRatio = this[WatchGuildConfigs.votePassRatio],
            voteCooldownMinutes = this[WatchGuildConfigs.voteCooldownMinutes],
            voteUseLastWords = this[WatchGuildConfigs.voteUseLastWords],
            ticketUseLastWords = this[WatchGuildConfigs.ticketUseLastWords],
            updatedAt = this[WatchGuildConfigs.updatedAt],
        )
    }

    fun getTargetReportConfig(guildId: String, targetId: Long): WatchTargetReportConfig = transaction(database) {
        WatchTargetReportConfigs.selectAll()
            .where { WatchTargetReportConfigs.targetId eq targetId }
            .singleOrNull()
            ?.toTargetReportConfig()
            ?: WatchTargetReportConfig(targetId = targetId, guildId = guildId)
    }

    fun upsertTargetReportConfig(
        guildId: String,
        targetId: Long,
        preset1: Double? = null,
        preset2: Double? = null,
        preset3: Double? = null,
        allowNegativeDelta: Boolean? = null,
    ): WatchTargetReportConfig = transaction(database) {
        val now = System.currentTimeMillis()
        val current = WatchTargetReportConfigs.selectAll()
            .where { WatchTargetReportConfigs.targetId eq targetId }
            .singleOrNull()
            ?.toTargetReportConfig()
        val nextP1 = preset1 ?: current?.preset1 ?: WatchTargetReportConfig.DEFAULT_PRESET_1
        val nextP2 = preset2 ?: current?.preset2 ?: WatchTargetReportConfig.DEFAULT_PRESET_2
        val nextP3 = preset3 ?: current?.preset3 ?: WatchTargetReportConfig.DEFAULT_PRESET_3
        val nextAllowNeg = allowNegativeDelta ?: current?.allowNegativeDelta ?: WatchTargetReportConfig.DEFAULT_ALLOW_NEGATIVE

        if (current != null) {
            WatchTargetReportConfigs.update({ WatchTargetReportConfigs.targetId eq targetId }) {
                it[WatchTargetReportConfigs.preset1] = nextP1
                it[WatchTargetReportConfigs.preset2] = nextP2
                it[WatchTargetReportConfigs.preset3] = nextP3
                it[WatchTargetReportConfigs.allowNegativeDelta] = nextAllowNeg
                it[WatchTargetReportConfigs.updatedAt] = now
            }
        } else {
            WatchTargetReportConfigs.insert {
                it[WatchTargetReportConfigs.targetId] = targetId
                it[WatchTargetReportConfigs.guildId] = guildId
                it[WatchTargetReportConfigs.preset1] = nextP1
                it[WatchTargetReportConfigs.preset2] = nextP2
                it[WatchTargetReportConfigs.preset3] = nextP3
                it[WatchTargetReportConfigs.allowNegativeDelta] = nextAllowNeg
                it[WatchTargetReportConfigs.updatedAt] = now
            }
        }
        WatchTargetReportConfig(
            targetId = targetId,
            guildId = guildId,
            preset1 = nextP1,
            preset2 = nextP2,
            preset3 = nextP3,
            allowNegativeDelta = nextAllowNeg,
            updatedAt = now,
        )
    }

    fun resetTargetReportConfig(targetId: Long) {
        transaction(database) {
            WatchTargetReportConfigs.deleteWhere { WatchTargetReportConfigs.targetId eq targetId }
        }
    }

    fun isHiddenTarget(targetId: Long): Boolean {
        return hiddenTargetCache.computeIfAbsent(targetId) {
            transaction(database) {
                WatchTargetModes.selectAll()
                    .where { WatchTargetModes.targetId eq targetId }
                    .singleOrNull()
                    ?.get(WatchTargetModes.hidden)
                    ?: false
            }
        }
    }

    fun setTargetHidden(guildId: String, targetId: Long, hidden: Boolean) {
        val now = System.currentTimeMillis()
        transaction(database) {
            val exists = !WatchTargetModes.selectAll()
                .where { WatchTargetModes.targetId eq targetId }
                .empty()
            if (exists) {
                WatchTargetModes.update({ WatchTargetModes.targetId eq targetId }) {
                    it[WatchTargetModes.hidden] = hidden
                    it[WatchTargetModes.updatedAt] = now
                }
            } else {
                WatchTargetModes.insert {
                    it[WatchTargetModes.targetId] = targetId
                    it[WatchTargetModes.guildId] = guildId
                    it[WatchTargetModes.hidden] = hidden
                    it[WatchTargetModes.updatedAt] = now
                }
            }
        }
        hiddenTargetCache[targetId] = hidden
    }

    fun getMessageMention(guildId: String, type: WatchMessageType): String? {
        val cached = messageMentionCache.computeIfAbsent(guildId to type.key) {
            transaction(database) {
                WatchMessageMentions.selectAll()
                    .where {
                        (WatchMessageMentions.guildId eq guildId) and
                            (WatchMessageMentions.messageType eq type.key)
                    }
                    .singleOrNull()
                    ?.get(WatchMessageMentions.mentionText)
                    ?.trim()
                    .orEmpty()
            }
        }
        return cached.takeIf { it.isNotEmpty() }
    }

    fun setMessageMention(guildId: String, type: WatchMessageType, mentionText: String?) {
        val cleaned = mentionText?.trim()?.take(256).orEmpty()
        val now = System.currentTimeMillis()
        transaction(database) {
            if (cleaned.isEmpty()) {
                WatchMessageMentions.deleteWhere {
                    (WatchMessageMentions.guildId eq guildId) and
                        (WatchMessageMentions.messageType eq type.key)
                }
            } else {
                val exists = !WatchMessageMentions.selectAll()
                    .where {
                        (WatchMessageMentions.guildId eq guildId) and
                            (WatchMessageMentions.messageType eq type.key)
                    }
                    .empty()
                if (exists) {
                    WatchMessageMentions.update({
                        (WatchMessageMentions.guildId eq guildId) and
                            (WatchMessageMentions.messageType eq type.key)
                    }) {
                        it[WatchMessageMentions.mentionText] = cleaned
                        it[WatchMessageMentions.updatedAt] = now
                    }
                } else {
                    WatchMessageMentions.insert {
                        it[WatchMessageMentions.guildId] = guildId
                        it[WatchMessageMentions.messageType] = type.key
                        it[WatchMessageMentions.mentionText] = cleaned
                        it[WatchMessageMentions.updatedAt] = now
                    }
                }
            }
        }
        messageMentionCache[guildId to type.key] = cleaned
    }

    fun listMessageMentions(guildId: String): Map<WatchMessageType, String> = transaction(database) {
        WatchMessageMentions.selectAll()
            .where { WatchMessageMentions.guildId eq guildId }
            .mapNotNull { row ->
                val type = WatchMessageType.fromKey(row[WatchMessageMentions.messageType]) ?: return@mapNotNull null
                val text = row[WatchMessageMentions.mentionText].trim().takeIf { it.isNotEmpty() } ?: return@mapNotNull null
                type to text
            }
            .toMap()
    }

    fun getPrefilterConfig(guildId: String): WatchPrefilterConfig {
        return prefilterCache.computeIfAbsent(guildId) {
            transaction(database) {
                WatchPrefilterConfigs.selectAll()
                    .where { WatchPrefilterConfigs.guildId eq guildId }
                    .singleOrNull()
                    ?.let { row ->
                        val words = runCatching {
                            json.decodeFromString<List<String>>(row[WatchPrefilterConfigs.ignoreWordsJson])
                        }.getOrDefault(WatchPrefilterConfig.DEFAULT_IGNORE_WORDS)
                        WatchPrefilterConfig(
                            guildId = row[WatchPrefilterConfigs.guildId],
                            minLength = row[WatchPrefilterConfigs.minLength].coerceIn(1, 10),
                            ignoreWords = words,
                            updatedAt = row[WatchPrefilterConfigs.updatedAt],
                        )
                    }
                    ?: WatchPrefilterConfig(guildId = guildId)
            }
        }
    }

    fun updatePrefilterConfig(
        guildId: String,
        updater: (WatchPrefilterConfig) -> WatchPrefilterConfig,
    ): WatchPrefilterConfig {
        val current = getPrefilterConfig(guildId)
        val now = System.currentTimeMillis()
        val updated = updater(current).copy(
            guildId = guildId,
            minLength = updater(current).minLength.coerceIn(1, 10),
            updatedAt = now,
        )
        val wordsJson = json.encodeToString(updated.ignoreWords)
        transaction(database) {
            val exists = !WatchPrefilterConfigs.selectAll()
                .where { WatchPrefilterConfigs.guildId eq guildId }
                .empty()
            if (exists) {
                WatchPrefilterConfigs.update({ WatchPrefilterConfigs.guildId eq guildId }) {
                    it[WatchPrefilterConfigs.minLength] = updated.minLength
                    it[WatchPrefilterConfigs.ignoreWordsJson] = wordsJson
                    it[WatchPrefilterConfigs.updatedAt] = now
                }
            } else {
                WatchPrefilterConfigs.insert {
                    it[WatchPrefilterConfigs.guildId] = guildId
                    it[WatchPrefilterConfigs.minLength] = updated.minLength
                    it[WatchPrefilterConfigs.ignoreWordsJson] = wordsJson
                    it[WatchPrefilterConfigs.updatedAt] = now
                }
            }
        }
        prefilterCache[guildId] = updated
        return updated
    }

    fun resetPrefilterConfig(guildId: String): WatchPrefilterConfig {
        transaction(database) {
            WatchPrefilterConfigs.deleteWhere { WatchPrefilterConfigs.guildId eq guildId }
        }
        val defaults = WatchPrefilterConfig(guildId = guildId)
        prefilterCache[guildId] = defaults
        return defaults
    }

    fun getVcConfig(guildId: String): WatchVcConfig {
        return vcConfigCache.computeIfAbsent(guildId) {
            transaction(database) {
                WatchVcConfigs.selectAll()
                    .where { WatchVcConfigs.guildId eq guildId }
                    .singleOrNull()
                    ?.let { row ->
                        WatchVcConfig(
                            guildId = row[WatchVcConfigs.guildId],
                            enabled = row[WatchVcConfigs.enabled],
                            autoJoin = row[WatchVcConfigs.autoJoin],
                            minSpeechMs = row[WatchVcConfigs.minSpeechMs].coerceIn(150, 3000),
                            silenceFlushMs = row[WatchVcConfigs.silenceFlushMs].coerceIn(1500, 8000),
                            maxChunkSeconds = row[WatchVcConfigs.maxChunkSeconds].coerceIn(8, 30),
                            rmsThreshold = row[WatchVcConfigs.rmsThreshold].coerceIn(50.0, 2000.0),
                            updatedAt = row[WatchVcConfigs.updatedAt],
                        )
                    }
                    ?: WatchVcConfig(guildId = guildId)
            }
        }
    }

    fun updateVcConfig(
        guildId: String,
        updater: (WatchVcConfig) -> WatchVcConfig,
    ): WatchVcConfig {
        val current = getVcConfig(guildId)
        val now = System.currentTimeMillis()
        val next = updater(current)
        val updated = next.copy(
            guildId = guildId,
            minSpeechMs = next.minSpeechMs.coerceIn(150, 3000),
            silenceFlushMs = next.silenceFlushMs.coerceIn(1500, 8000),
            maxChunkSeconds = next.maxChunkSeconds.coerceIn(8, 30),
            rmsThreshold = next.rmsThreshold.coerceIn(50.0, 2000.0),
            updatedAt = now,
        )
        transaction(database) {
            val exists = !WatchVcConfigs.selectAll()
                .where { WatchVcConfigs.guildId eq guildId }
                .empty()
            if (exists) {
                WatchVcConfigs.update({ WatchVcConfigs.guildId eq guildId }) {
                    it[WatchVcConfigs.enabled] = updated.enabled
                    it[WatchVcConfigs.autoJoin] = updated.autoJoin
                    it[WatchVcConfigs.minSpeechMs] = updated.minSpeechMs
                    it[WatchVcConfigs.silenceFlushMs] = updated.silenceFlushMs
                    it[WatchVcConfigs.maxChunkSeconds] = updated.maxChunkSeconds
                    it[WatchVcConfigs.rmsThreshold] = updated.rmsThreshold
                    it[WatchVcConfigs.updatedAt] = now
                }
            } else {
                WatchVcConfigs.insert {
                    it[WatchVcConfigs.guildId] = guildId
                    it[WatchVcConfigs.enabled] = updated.enabled
                    it[WatchVcConfigs.autoJoin] = updated.autoJoin
                    it[WatchVcConfigs.minSpeechMs] = updated.minSpeechMs
                    it[WatchVcConfigs.silenceFlushMs] = updated.silenceFlushMs
                    it[WatchVcConfigs.maxChunkSeconds] = updated.maxChunkSeconds
                    it[WatchVcConfigs.rmsThreshold] = updated.rmsThreshold
                    it[WatchVcConfigs.updatedAt] = now
                }
            }
        }
        vcConfigCache[guildId] = updated
        return updated
    }

    fun getViolationReactionConfig(guildId: String): WatchViolationReactionConfig {
        return reactionConfigCache.computeIfAbsent(guildId) {
            transaction(database) {
                WatchViolationReactionConfigs.selectAll()
                    .where { WatchViolationReactionConfigs.guildId eq guildId }
                    .singleOrNull()
                    ?.let { row ->
                        val med = row[WatchViolationReactionConfigs.mediumThreshold].coerceIn(0.1, 100.0)
                        val high = row[WatchViolationReactionConfigs.highThreshold].coerceIn(med, 100.0)
                        WatchViolationReactionConfig(
                            guildId = row[WatchViolationReactionConfigs.guildId],
                            enabled = row[WatchViolationReactionConfigs.enabled],
                            lowEmoji = row[WatchViolationReactionConfigs.lowEmoji],
                            mediumEmoji = row[WatchViolationReactionConfigs.mediumEmoji],
                            highEmoji = row[WatchViolationReactionConfigs.highEmoji],
                            mediumThreshold = med,
                            highThreshold = high,
                            updatedAt = row[WatchViolationReactionConfigs.updatedAt],
                        )
                    }
                    ?: WatchViolationReactionConfig(guildId = guildId)
            }
        }
    }

    fun updateViolationReactionConfig(
        guildId: String,
        updater: (WatchViolationReactionConfig) -> WatchViolationReactionConfig,
    ): WatchViolationReactionConfig {
        val current = getViolationReactionConfig(guildId)
        val now = System.currentTimeMillis()
        val next = updater(current)
        val med = next.mediumThreshold.coerceIn(0.1, 100.0)
        val high = next.highThreshold.coerceIn(med, 100.0)
        val updated = next.copy(
            guildId = guildId,
            lowEmoji = next.lowEmoji?.trim()?.take(128)?.takeIf { it.isNotEmpty() },
            mediumEmoji = next.mediumEmoji?.trim()?.take(128)?.takeIf { it.isNotEmpty() },
            highEmoji = next.highEmoji?.trim()?.take(128)?.takeIf { it.isNotEmpty() },
            mediumThreshold = med,
            highThreshold = high,
            updatedAt = now,
        )
        transaction(database) {
            val exists = !WatchViolationReactionConfigs.selectAll()
                .where { WatchViolationReactionConfigs.guildId eq guildId }
                .empty()
            if (exists) {
                WatchViolationReactionConfigs.update({ WatchViolationReactionConfigs.guildId eq guildId }) {
                    it[WatchViolationReactionConfigs.enabled] = updated.enabled
                    it[WatchViolationReactionConfigs.lowEmoji] = updated.lowEmoji
                    it[WatchViolationReactionConfigs.mediumEmoji] = updated.mediumEmoji
                    it[WatchViolationReactionConfigs.highEmoji] = updated.highEmoji
                    it[WatchViolationReactionConfigs.mediumThreshold] = updated.mediumThreshold
                    it[WatchViolationReactionConfigs.highThreshold] = updated.highThreshold
                    it[WatchViolationReactionConfigs.updatedAt] = now
                }
            } else {
                WatchViolationReactionConfigs.insert {
                    it[WatchViolationReactionConfigs.guildId] = guildId
                    it[WatchViolationReactionConfigs.enabled] = updated.enabled
                    it[WatchViolationReactionConfigs.lowEmoji] = updated.lowEmoji
                    it[WatchViolationReactionConfigs.mediumEmoji] = updated.mediumEmoji
                    it[WatchViolationReactionConfigs.highEmoji] = updated.highEmoji
                    it[WatchViolationReactionConfigs.mediumThreshold] = updated.mediumThreshold
                    it[WatchViolationReactionConfigs.highThreshold] = updated.highThreshold
                    it[WatchViolationReactionConfigs.updatedAt] = now
                }
            }
        }
        reactionConfigCache[guildId] = updated
        return updated
    }

    fun resetViolationReactionConfig(guildId: String): WatchViolationReactionConfig {
        transaction(database) {
            WatchViolationReactionConfigs.deleteWhere { WatchViolationReactionConfigs.guildId eq guildId }
        }
        val defaults = WatchViolationReactionConfig(guildId = guildId)
        reactionConfigCache[guildId] = defaults
        return defaults
    }

    fun getGraveyardConfig(guildId: String): WatchGraveyardConfig {
        return graveyardConfigCache.computeIfAbsent(guildId) {
            transaction(database) {
                WatchGraveyardConfigs.selectAll()
                    .where { WatchGraveyardConfigs.guildId eq guildId }
                    .singleOrNull()
                    ?.let { row ->
                        WatchGraveyardConfig(
                            guildId = row[WatchGraveyardConfigs.guildId],
                            isPublic = row[WatchGraveyardConfigs.isPublic],
                            updatedAt = row[WatchGraveyardConfigs.updatedAt],
                        )
                    }
                    ?: WatchGraveyardConfig(guildId = guildId, isPublic = false)
            }
        }
    }

    fun setGraveyardPublic(guildId: String, isPublic: Boolean): WatchGraveyardConfig {
        val now = System.currentTimeMillis()
        val updated = WatchGraveyardConfig(guildId = guildId, isPublic = isPublic, updatedAt = now)
        transaction(database) {
            val exists = !WatchGraveyardConfigs.selectAll()
                .where { WatchGraveyardConfigs.guildId eq guildId }
                .empty()
            if (exists) {
                WatchGraveyardConfigs.update({ WatchGraveyardConfigs.guildId eq guildId }) {
                    it[WatchGraveyardConfigs.isPublic] = isPublic
                    it[WatchGraveyardConfigs.updatedAt] = now
                }
            } else {
                WatchGraveyardConfigs.insert {
                    it[WatchGraveyardConfigs.guildId] = guildId
                    it[WatchGraveyardConfigs.isPublic] = isPublic
                    it[WatchGraveyardConfigs.updatedAt] = now
                }
            }
        }
        graveyardConfigCache[guildId] = updated
        return updated
    }

    private fun ResultRow.toTargetReportConfig(): WatchTargetReportConfig = WatchTargetReportConfig(
        targetId = this[WatchTargetReportConfigs.targetId],
        guildId = this[WatchTargetReportConfigs.guildId],
        preset1 = this[WatchTargetReportConfigs.preset1],
        preset2 = this[WatchTargetReportConfigs.preset2],
        preset3 = this[WatchTargetReportConfigs.preset3],
        allowNegativeDelta = this[WatchTargetReportConfigs.allowNegativeDelta],
        updatedAt = this[WatchTargetReportConfigs.updatedAt],
    )

    private fun ResultRow.toTarget(): WatchTarget = WatchTarget(
        id = this[WatchTargets.id],
        guildId = this[WatchTargets.guildId],
        userId = this[WatchTargets.userId],
        dedicatedChannelId = this[WatchTargets.dedicatedChannelId],
        personaNote = this[WatchTargets.personaNote],
        active = this[WatchTargets.active],
        currentCycleId = this[WatchTargets.currentCycleId],
        createdBy = this[WatchTargets.createdBy],
        createdAt = this[WatchTargets.createdAt],
    )
}

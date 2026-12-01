package jp.simplespace.watch

import jp.simplespace.ai.AiChatService
import jp.simplespace.ai.AppealReviewRequest
import jp.simplespace.ai.ContextMessage
import jp.simplespace.db.AiTaskType
import jp.simplespace.db.AppealDecision
import jp.simplespace.db.WatchCycleStatus
import jp.simplespace.db.WatchScoreEvent
import jp.simplespace.db.WatchScoreEventType
import jp.simplespace.discord.OhagiBot
import jp.simplespace.discord.utils.simpleTitleAndDescriptionContainer
import jp.simplespace.watchAiService
import jp.simplespace.watchConfigService
import jp.simplespace.watchCycleService
import net.dv8tion.jda.api.entities.Message
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel
import java.awt.Color
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

object WatchAppealService {
    private const val APPEAL_COOLDOWN_MILLIS = 30_000L
    private const val THIRD_PARTY_COOLDOWN_MILLIS = 15_000L
    private const val THIRD_PARTY_LOOKBACK_MILLIS = 60L * 60_000L
    private const val APPEAL_REPLY_TTL_MILLIS = 24L * 60L * 60_000L
    private val EVENT_ID_REGEX = Regex("""#(\d{1,12})""")
    private val APPEAL_INTENT_KEYWORDS = listOf(
        "異議", "不服", "違反", "罰則", "処罰", "ペナルティ", "スコア", "減点", "減額", "撤回",
        "取り消", "取消", "誤爆", "誤判定", "見直", "再審査", "審査", "納得いか", "納得でき",
        "なんで増", "なぜ増", "増えた理由", "減らして", "下げて", "ban", "バン", "プログレスバー",
        "違反度", "許して", "冗談だった", "ネタだった", "引用", "冤罪",
        "typo", "タイポ", "誤字", "打ち間違", "誤変換", "変換ミス",
    )
    private val THIRD_PARTY_OBJECTION_KEYWORDS = APPEAL_INTENT_KEYWORDS + listOf(
        "違うよ", "ちがうよ", "違うだろ", "ちがうだろ", "厳しすぎ", "やりすぎ", "やり過ぎ",
        "かわいそう", "可哀想", "勘違い", "ミス", "判定", "セーフ", "問題ない", "悪くない",
        "大丈夫", "不快じゃない", "不快ではない", "冗談", "ネタ",
    )

    private data class AppealReplyMeta(
        val targetId: Long,
        val eventId: Long?,
        val createdAt: Long = System.currentTimeMillis(),
    )

    private val appealBotReplies = ConcurrentHashMap<String, AppealReplyMeta>()
    private val lastThirdPartyAppealByUser = ConcurrentHashMap<String, Long>()

    internal fun rememberAppealBotReply(messageId: String, targetId: Long, eventId: Long?) {
        val now = System.currentTimeMillis()
        if (appealBotReplies.size > 1000) {
            appealBotReplies.entries.removeIf { now - it.value.createdAt > APPEAL_REPLY_TTL_MILLIS }
        }
        appealBotReplies[messageId] = AppealReplyMeta(targetId = targetId, eventId = eventId, createdAt = now)
    }

    internal fun getAppealBotReplyMeta(messageId: String?): Pair<Long, Long?>? {
        if (messageId.isNullOrBlank()) return null
        val meta = appealBotReplies[messageId] ?: return null
        if (System.currentTimeMillis() - meta.createdAt > APPEAL_REPLY_TTL_MILLIS) {
            appealBotReplies.remove(messageId)
            return null
        }
        return meta.targetId to meta.eventId
    }

    internal fun looksLikeThirdPartyObjection(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        if (extractMentionedEventId(trimmed) != null) return true
        val lower = trimmed.lowercase()
        return THIRD_PARTY_OBJECTION_KEYWORDS.any { lower.contains(it) }
    }

    fun isAddressedToBot(message: Message): Boolean {
        val selfUser = message.jda.selfUser
        if (message.mentions.isMentioned(selfUser, Message.MentionType.USER)) {
            return true
        }
        val refAuthorId = message.referencedMessage?.author?.id
        if (refAuthorId != null && refAuthorId == selfUser.id) {
            return true
        }
        return false
    }

    internal fun extractMentionedEventId(text: String): Long? =
        EVENT_ID_REGEX.find(text)?.groupValues?.getOrNull(1)?.toLongOrNull()

    internal fun looksLikeAppealIntent(text: String): Boolean {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return false
        if (extractMentionedEventId(trimmed) != null) return true
        val lower = trimmed.lowercase()
        return APPEAL_INTENT_KEYWORDS.any { lower.contains(it) }
    }

    /**
     * 監視対象者による Bot へのメンション／返信を検知し、罰則理由の説明または厳格な異議審査を行う。
     * 異議申し立て／理由確認として処理した場合は true を返す。
     */
    suspend fun handlePossibleAppeal(message: Message): Boolean {
        if (!message.isFromGuild || message.author.isBot) return false
        if (!isAddressedToBot(message)) return false

        val guild = message.guild
        if (!WatchPermissions.isFeatureEnabled(guild.id)) return false

        val config = watchConfigService.getOrCreateConfig(guild.id)
        if (!config.aiEnabled) return false

        val aiClient = OhagiBot.aiModerationClient
        if (aiClient == null || !aiClient.isConfigured) return false

        // Botメンション自体を取り除いた本文をチェック
        val selfId = message.jda.selfUser.id
        val cleanedText = message.contentRaw
            .replace("<@$selfId>", "")
            .replace("<@!$selfId>", "")
            .trim()
        if (cleanedText.isBlank()) return false

        // 1. 監視対象ユーザー以外からの「審査結果／通常判定への反論・再審査依頼」を先に判定
        val selfTarget = watchConfigService.getTarget(guild.id, message.author.id, activeOnly = true)
        if (selfTarget == null) {
            return handleThirdPartyObjection(message, guild, config, aiClient, cleanedText)
        }

        val target = selfTarget
        if (watchConfigService.isHiddenTarget(target.id)) return false
        val cycle = target.currentCycleId?.let { watchCycleService.getCycleById(it) } ?: return false
        if (cycle.status != WatchCycleStatus.ACTIVE) return false

        val chatEnabled = AiChatService.isFeatureEnabled(guild.id)
        val hasAppealHint = looksLikeAppealIntent(cleanedText)

        // 通常AIチャットが有効で、Botの通常チャット返答への返信かつ異議・罰則キーワードを含まない場合は通常チャットへ譲る
        if (chatEnabled && AiChatService.isBotChatMessage(message.referencedMessage?.id) && !hasAppealHint) {
            return false
        }

        // 直近のAI違反イベントを収集（#ID明示指定や返信先メッセージに紐づくイベントがあれば優先して含める）
        val recentViolations = watchCycleService.getRecentViolationsForCycle(cycle.id, limit = 5).toMutableList()
        val explicitEventId = extractMentionedEventId(cleanedText)
        if (explicitEventId != null && recentViolations.none { it.id == explicitEventId }) {
            val explicitEv = watchCycleService.getEventById(explicitEventId)
            if (explicitEv != null && explicitEv.cycleId == cycle.id && explicitEv.eventType == WatchScoreEventType.AI_VIOLATION) {
                recentViolations.add(0, explicitEv)
            }
        }

        val refMsg = message.referencedMessage
        val repliedExcerpt = refMsg
            ?.takeIf { it.author.id == target.userId }
            ?.contentDisplay
            ?.trim()
            ?.take(300)
            ?.takeIf { it.isNotEmpty() }
        val repliedMatchedEvent = refMsg
            ?.takeIf { it.author.id == target.userId }
            ?.let { rm ->
                recentViolations.firstOrNull { it.sourceMessageId == rm.id }
                    ?: watchCycleService.findViolationBySourceMessageId(cycle.id, rm.id)
            }
        if (repliedMatchedEvent != null && recentViolations.none { it.id == repliedMatchedEvent.id }) {
            recentViolations.add(0, repliedMatchedEvent)
        }

        if (recentViolations.isEmpty()) {
            // 通常チャット有効時、罰則・異議の意図が見られない雑談は通常チャットへ流す
            if (chatEnabled && !hasAppealHint) {
                return false
            }
            message.replyComponents(
                simpleTitleAndDescriptionContainer(
                    "⚖️ 罰則記録なし",
                    "現在の第${cycle.cycleNumber}サイクルでは、AIによる違反（罰則）記録はまだありません（現在違反度: **${String.format(Locale.US, "%.1f", cycle.currentScore)}%**）。",
                    Color(0x36, 0xB8, 0xFA),
                )
            ).setAllowedMentions(emptyList()).useComponentsV2().queue()
            return true
        }

        // 連投クールダウン（30秒）— 通常チャット有効時に異議意図のない雑談までブロックしない
        val now = System.currentTimeMillis()
        val lastAppealAt = watchAiService.getLastAppealTimestamp(guild.id, target.id)
        if (lastAppealAt != null && now - lastAppealAt < APPEAL_COOLDOWN_MILLIS) {
            if (chatEnabled && !hasAppealHint) {
                return false
            }
            val remainSec = ((APPEAL_COOLDOWN_MILLIS - (now - lastAppealAt)) / 1000L).coerceAtLeast(1L)
            message.replyComponents(
                simpleTitleAndDescriptionContainer(
                    "⏳ クールダウン中",
                    "異議申し立て・理由確認は連続で実行できません。あと **${remainSec}秒** 待ってから再度お試しください。",
                    Color.GRAY,
                )
            ).setAllowedMentions(emptyList()).useComponentsV2().queue()
            return true
        }

        val alreadyReviewedIds = recentViolations
            .filter { watchAiService.hasFinalizedAppealForEvent(it.id) }
            .map { it.id }
            .toSet()

        val channel = message.channel as? GuildMessageChannel
        val contextMessages = if (channel != null) {
            fetchRecentContext(channel, message.id, target.userId)
        } else {
            emptyList()
        }

        val targetDisplayName = message.member?.effectiveName ?: message.author.effectiveName
        val rules = watchAiService.listRulesForEvaluation(guild.id, target.id)
        val feedbacks = watchAiService.getFewShotFeedbacks(guild.id, target.id, limit = 8)
        val appealTaskCfg = watchAiService.getTaskConfig(guild.id, AiTaskType.APPEAL)

        val request = AppealReviewRequest(
            guildName = guild.name,
            channelName = message.channel.name,
            targetUserId = target.userId,
            targetDisplayName = targetDisplayName,
            currentScore = cycle.currentScore,
            personaNote = target.personaNote,
            rules = rules,
            feedbacks = feedbacks,
            recentViolations = recentViolations,
            alreadyReviewedEventIds = alreadyReviewedIds,
            contextMessages = contextMessages,
            appealMessage = cleanedText,
            repliedMessageExcerpt = repliedExcerpt,
            repliedMatchedEventId = repliedMatchedEvent?.id,
            overrideModel = appealTaskCfg?.modelName,
            overrideThinkingLevel = appealTaskCfg?.thinkingLevel,
        )

        val (result, rawJson) = aiClient.reviewAppeal(request) ?: return false
        if (result.intent.equals("UNRELATED", ignoreCase = true)) {
            // 監視・罰則に無関係な雑談メンションは静かにスルー
            return false
        }

        val resolvedEvent: WatchScoreEvent? = result.targetEventId?.let { id ->
            recentViolations.firstOrNull { it.id == id }
        } ?: repliedMatchedEvent ?: explicitEventId?.let { id ->
            recentViolations.firstOrNull { it.id == id }
        } ?: recentViolations.firstOrNull()

        val alreadyReviewed = resolvedEvent != null && resolvedEvent.id in alreadyReviewedIds
        val (finalDecision, safeDelta) = result.computeSafeAdjustment(
            targetEvent = resolvedEvent,
            alreadyReviewed = alreadyReviewed,
            maxDeltaPerEval = config.aiMaxDeltaPerEval,
        )

        // スコア変動がある場合は排他ロック経由で適用＆ステータスカード更新
        var latestScore = cycle.currentScore
        if (safeDelta != 0.0) {
            val auditReason = buildString {
                append(finalDecision.displayName)
                if (resolvedEvent != null) append(" (#${resolvedEvent.id})")
                if (result.auditReasonJa.isNotBlank()) append(": ").append(result.auditReasonJa.take(120))
            }
            val applied = WatchOrchestrator.applyScoreChange(
                guild = guild,
                target = target,
                eventType = WatchScoreEventType.APPEAL_ADJUST,
                delta = safeDelta,
                category = finalDecision.name,
                reason = auditReason,
                sourceChannelId = message.channel.id,
                sourceMessageId = message.id,
                sourceMessageExcerpt = cleanedText.take(500),
                aiRawJson = rawJson,
                actorUserId = target.userId,
            )
            if (applied != null) {
                latestScore = applied.first.currentScore
            }
        }

        val replyBody = result.replyJa.ifBlank {
            when (finalDecision) {
                AppealDecision.EXPLAIN_ONLY -> "直近の違反理由は `${resolvedEvent?.reason ?: "不適切な発言"}`（+${resolvedEvent?.delta ?: 0.0}%）です。"
                AppealDecision.UPHELD -> "申し立て内容を確認しましたが、元の判定を覆す十分な根拠がないため罰則を維持します。"
                AppealDecision.REDUCED -> "文脈を再確認した結果、罰則を一部軽減しました。"
                AppealDecision.REVOKED -> "文脈を再確認した結果、該当の違反判定を撤回しました。"
                AppealDecision.ESCALATED -> "不適切な申し立て内容のため、異議を却下し追加ペナルティを科しました。"
            }
        }

        // DBへ裁定履歴を記録（同一イベントの再審査防止）
        watchAiService.recordAppeal(
            guildId = guild.id,
            targetId = target.id,
            cycleId = cycle.id,
            scoreEventId = resolvedEvent?.id,
            appealChannelId = message.channel.id,
            appealMessageId = message.id,
            appealContent = cleanedText,
            decision = finalDecision,
            appliedDelta = safeDelta,
            botReply = replyBody,
        )

        val (title, color) = when (finalDecision) {
            AppealDecision.EXPLAIN_ONLY -> "⚖️ 罰則の理由説明" to Color(0x36, 0xB8, 0xFA)
            AppealDecision.UPHELD -> "🚫 異議棄却（罰則維持）" to Color(0xE6, 0x7E, 0x22)
            AppealDecision.REDUCED -> "🔽 異議一部容認（罰則軽減）" to Color(0x2E, 0xCC, 0x71)
            AppealDecision.REVOKED -> "✅ 異議容認（違反撤回）" to Color(0x2E, 0xCC, 0x71)
            AppealDecision.ESCALATED -> "🔥 異議棄却＋加重ペナルティ" to Color(0xE7, 0x4C, 0x3C)
        }

        val fullDesc = buildString {
            append(replyBody)
            append("\n\n")
            if (resolvedEvent != null) {
                append("- **対象違反**: `#${resolvedEvent.id}`（元加算: `+${String.format(Locale.US, "%.1f", resolvedEvent.delta)}%`）\n")
            }
            if (safeDelta != 0.0) {
                val sign = if (safeDelta > 0) "+" else ""
                append("- **見直し結果**: `${String.format(Locale.US, "%s%.1f%%", sign, safeDelta)}` → 現在違反度: **${String.format(Locale.US, "%.1f", latestScore)}%**")
            } else {
                append("- **現在違反度**: **${String.format(Locale.US, "%.1f", latestScore)}%**（変更なし）")
            }
            if (alreadyReviewed && finalDecision == AppealDecision.UPHELD) {
                append("\n-# ※ この違反イベントはすでに審査済みのため、再度の軽減・撤回はできません。")
            }
        }

        WatchMentionHelper.replyContainer(
            message = message,
            guildId = guild.id,
            type = jp.simplespace.db.WatchMessageType.APPEAL_REPLY,
            container = simpleTitleAndDescriptionContainer(title, fullDesc, color),
        ).queue { sent ->
            rememberAppealBotReply(sent.id, target.id, resolvedEvent?.id)
        }

        return true
    }

    /**
     * 監視対象ユーザー以外のメンバーからBotへのメンション／返信で、
     * 通常のAI違反判定または棄却済み（UPHELD）の異議審査に対して反論・指摘があった場合に再審査する。
     */
    private suspend fun handleThirdPartyObjection(
        message: Message,
        guild: net.dv8tion.jda.api.entities.Guild,
        config: jp.simplespace.db.WatchGuildConfig,
        aiClient: jp.simplespace.ai.AiModerationClient,
        cleanedText: String,
    ): Boolean {
        val chatEnabled = AiChatService.isFeatureEnabled(guild.id)
        val refMsg = message.referencedMessage

        // 1) Botの通常チャット返答への返信で、反論・審査キーワードが無ければ通常チャットへ譲る
        val appealReplyMeta = getAppealBotReplyMeta(refMsg?.id)
        if (appealReplyMeta == null && chatEnabled && AiChatService.isBotChatMessage(refMsg?.id) && !looksLikeThirdPartyObjection(cleanedText)) {
            return false
        }

        // 2) 対象の違反イベント・監視対象ユーザーを特定する
        val explicitEventId = extractMentionedEventId(cleanedText)
        val explicitEvent = explicitEventId?.let { watchCycleService.getEventById(it) }
            ?.takeIf { it.guildId == guild.id && it.eventType == WatchScoreEventType.AI_VIOLATION }

        var resolvedTargetId: Long? = null
        var focusedEvent: WatchScoreEvent? = null
        var repliedExcerpt: String? = null

        when {
            // (a) Botの異議審査返信メッセージへの直接返信
            appealReplyMeta != null -> {
                resolvedTargetId = appealReplyMeta.first
                focusedEvent = appealReplyMeta.second?.let { watchCycleService.getEventById(it) }
            }
            // (b) #イベントIDの明示指定
            explicitEvent != null -> {
                resolvedTargetId = explicitEvent.targetId
                focusedEvent = explicitEvent
            }
            // (c) 監視対象ユーザーの発言へ直接返信しながらBotへメンション
            refMsg != null && !refMsg.author.isBot && refMsg.author.id != message.author.id -> {
                val refTarget = watchConfigService.getTarget(guild.id, refMsg.author.id, activeOnly = true)
                val refCycle = refTarget?.currentCycleId?.let { watchCycleService.getCycleById(it) }
                if (refTarget != null && refCycle != null && refCycle.status == WatchCycleStatus.ACTIVE) {
                    val matched = watchCycleService.findViolationBySourceMessageId(refCycle.id, refMsg.id)
                    if (matched != null || looksLikeThirdPartyObjection(cleanedText)) {
                        resolvedTargetId = refTarget.id
                        focusedEvent = matched
                        repliedExcerpt = refMsg.contentDisplay.trim().take(300).takeIf { it.isNotEmpty() }
                    }
                }
            }
        }

        // (d) 明示的な紐づけが無い場合でも、反論・審査関連の発言であれば直近1時間のギルド内AI違反を参照
        if (resolvedTargetId == null) {
            if (!looksLikeThirdPartyObjection(cleanedText)) return false
            val since = System.currentTimeMillis() - THIRD_PARTY_LOOKBACK_MILLIS
            val recentGuildViolations = watchCycleService.getRecentAiViolationsByGuild(guild.id, since, limit = 8)
            val bestEvent = recentGuildViolations.firstOrNull { it.sourceChannelId == message.channel.id }
                ?: recentGuildViolations.firstOrNull()
                ?: return false
            resolvedTargetId = bestEvent.targetId
            focusedEvent = bestEvent
        }

        val target = watchConfigService.getTargetById(resolvedTargetId) ?: return false
        if (!target.active || target.guildId != guild.id || target.userId == message.author.id) return false
        if (watchConfigService.isHiddenTarget(target.id)) return false
        val cycle = target.currentCycleId?.let { watchCycleService.getCycleById(it) } ?: return false
        if (cycle.status != WatchCycleStatus.ACTIVE) return false

        // 連投クールダウン（15秒）
        val cooldownKey = "${guild.id}:${message.author.id}"
        val now = System.currentTimeMillis()
        val lastAt = lastThirdPartyAppealByUser[cooldownKey]
        if (lastAt != null && now - lastAt < THIRD_PARTY_COOLDOWN_MILLIS) {
            return false
        }

        val recentViolations = watchCycleService.getRecentViolationsForCycle(cycle.id, limit = 5).toMutableList()
        if (focusedEvent != null && recentViolations.none { it.id == focusedEvent.id }) {
            recentViolations.add(0, focusedEvent)
        }
        if (recentViolations.isEmpty()) return false

        // 第三者からの反論では「本人の異議が棄却（UPHELD）済み」でも再審査を許可する（既に軽減・撤回済みのみブロック）
        val alreadyRefundedIds = recentViolations
            .filter { watchAiService.hasAlreadyRefundedAppealForEvent(it.id) }
            .map { it.id }
            .toSet()

        val channel = message.channel as? GuildMessageChannel
        val contextMessages = if (channel != null) {
            fetchRecentContext(channel, message.id, target.userId)
        } else {
            emptyList()
        }

        val targetDisplayName = guild.getMemberById(target.userId)?.effectiveName
            ?: guild.jda.getUserById(target.userId)?.effectiveName
            ?: target.userId
        val advocateDisplayName = message.member?.effectiveName ?: message.author.effectiveName
        val rules = watchAiService.listRulesForEvaluation(guild.id, target.id)
        val feedbacks = watchAiService.getFewShotFeedbacks(guild.id, target.id, limit = 8)
        val appealTaskCfg = watchAiService.getTaskConfig(guild.id, AiTaskType.APPEAL)

        val request = AppealReviewRequest(
            guildName = guild.name,
            channelName = message.channel.name,
            targetUserId = target.userId,
            targetDisplayName = targetDisplayName,
            currentScore = cycle.currentScore,
            personaNote = target.personaNote,
            rules = rules,
            feedbacks = feedbacks,
            recentViolations = recentViolations,
            alreadyReviewedEventIds = alreadyRefundedIds,
            contextMessages = contextMessages,
            appealMessage = cleanedText,
            repliedMessageExcerpt = repliedExcerpt ?: focusedEvent?.sourceMessageExcerpt?.take(300),
            repliedMatchedEventId = focusedEvent?.id,
            advocateDisplayName = advocateDisplayName,
            overrideModel = appealTaskCfg?.modelName,
            overrideThinkingLevel = appealTaskCfg?.thinkingLevel,
        )

        val (result, rawJson) = aiClient.reviewAppeal(request) ?: return false
        if (result.intent.equals("UNRELATED", ignoreCase = true)) {
            return false
        }

        lastThirdPartyAppealByUser[cooldownKey] = now

        val resolvedEvent: WatchScoreEvent? = result.targetEventId?.let { id ->
            recentViolations.firstOrNull { it.id == id }
        } ?: focusedEvent ?: recentViolations.firstOrNull()

        val alreadyRefunded = resolvedEvent != null && resolvedEvent.id in alreadyRefundedIds
        val (finalDecision, safeDelta) = result.computeSafeAdjustment(
            targetEvent = resolvedEvent,
            alreadyReviewed = alreadyRefunded,
            maxDeltaPerEval = config.aiMaxDeltaPerEval,
            isThirdParty = true,
        )

        var latestScore = cycle.currentScore
        if (safeDelta != 0.0) {
            val auditReason = buildString {
                append("第三者指摘による再審査・${finalDecision.displayName}")
                if (resolvedEvent != null) append(" (#${resolvedEvent.id})")
                if (result.auditReasonJa.isNotBlank()) append(": ").append(result.auditReasonJa.take(100))
            }
            val applied = WatchOrchestrator.applyScoreChange(
                guild = guild,
                target = target,
                eventType = WatchScoreEventType.APPEAL_ADJUST,
                delta = safeDelta,
                category = "THIRD_PARTY_${finalDecision.name}",
                reason = auditReason,
                sourceChannelId = message.channel.id,
                sourceMessageId = message.id,
                sourceMessageExcerpt = "[指摘者: $advocateDisplayName] $cleanedText".take(500),
                aiRawJson = rawJson,
                actorUserId = message.author.id,
            )
            if (applied != null) {
                latestScore = applied.first.currentScore
            }
        }

        val replyBody = result.replyJa.ifBlank {
            when (finalDecision) {
                AppealDecision.EXPLAIN_ONLY -> "対象違反（`#${resolvedEvent?.id ?: "-"}`）の理由は `${resolvedEvent?.reason ?: "不適切な発言"}` です。"
                AppealDecision.UPHELD -> "ご指摘を踏まえて再確認しましたが、元の判定を維持します。"
                AppealDecision.REDUCED -> "ご指摘を踏まえて文脈を再確認した結果、罰則を軽減しました。"
                AppealDecision.REVOKED -> "ご指摘を踏まえて文脈を再確認した結果、該当の違反判定を撤回しました。"
                AppealDecision.ESCALATED -> "ご指摘を踏まえて再確認しましたが、元の判定を維持します。"
            }
        }

        watchAiService.recordAppeal(
            guildId = guild.id,
            targetId = target.id,
            cycleId = cycle.id,
            scoreEventId = resolvedEvent?.id,
            appealChannelId = message.channel.id,
            appealMessageId = message.id,
            appealContent = "[第三者指摘: $advocateDisplayName] $cleanedText",
            decision = finalDecision,
            appliedDelta = safeDelta,
            botReply = replyBody,
        )

        val (title, color) = when (finalDecision) {
            AppealDecision.EXPLAIN_ONLY -> "⚖️ 判定理由の説明（第三者照会）" to Color(0x36, 0xB8, 0xFA)
            AppealDecision.UPHELD -> "⚖️ 再審査結果（判定維持）" to Color(0xE6, 0x7E, 0x22)
            AppealDecision.REDUCED -> "🔽 第三者指摘により罰則軽減" to Color(0x2E, 0xCC, 0x71)
            AppealDecision.REVOKED -> "✅ 第三者指摘により違反撤回" to Color(0x2E, 0xCC, 0x71)
            AppealDecision.ESCALATED -> "⚖️ 再審査結果（判定維持）" to Color(0xE6, 0x7E, 0x22)
        }

        val fullDesc = buildString {
            append(replyBody)
            append("\n\n")
            append("- **対象メンバー**: <@${target.userId}>\n")
            if (resolvedEvent != null) {
                append("- **対象違反**: `#${resolvedEvent.id}`（元加算: `+${String.format(Locale.US, "%.1f", resolvedEvent.delta)}%`）\n")
            }
            if (safeDelta != 0.0) {
                val sign = if (safeDelta > 0) "+" else ""
                append("- **見直し結果**: `${String.format(Locale.US, "%s%.1f%%", sign, safeDelta)}` → 現在違反度: **${String.format(Locale.US, "%.1f", latestScore)}%**")
            } else {
                append("- **現在違反度**: **${String.format(Locale.US, "%.1f", latestScore)}%**（変更なし）")
            }
            if (alreadyRefunded && finalDecision == AppealDecision.UPHELD) {
                append("\n-# ※ この違反イベントはすでに軽減・撤回済みのため、再度の減額はできません。")
            }
        }

        WatchMentionHelper.replyContainer(
            message = message,
            guildId = guild.id,
            type = jp.simplespace.db.WatchMessageType.APPEAL_REPLY,
            container = simpleTitleAndDescriptionContainer(title, fullDesc, color),
        ).queue { sent ->
            rememberAppealBotReply(sent.id, target.id, resolvedEvent?.id)
        }

        return true
    }

    private fun fetchRecentContext(
        channel: GuildMessageChannel,
        beforeMessageId: String,
        targetUserId: String,
    ): List<ContextMessage> {
        return runCatching {
            channel.getHistoryBefore(beforeMessageId, 10)
                .complete()
                .retrievedHistory
                .asReversed()
                .filter { !it.author.isBot && it.contentDisplay.isNotBlank() }
                .map { msg ->
                    val ref = msg.referencedMessage
                    ContextMessage(
                        authorId = msg.author.id,
                        authorName = msg.member?.effectiveName ?: msg.author.effectiveName,
                        isTarget = msg.author.id == targetUserId,
                        content = msg.contentDisplay.take(250),
                        timestampEpochSec = msg.timeCreated.toEpochSecond(),
                        position = ContextMessage.POSITION_BEFORE,
                        replyToAuthorName = ref?.let { it.member?.effectiveName ?: it.author.effectiveName },
                        replyToExcerpt = ref?.contentDisplay?.trim()?.replace("\n", " ")?.take(60)?.takeIf { it.isNotEmpty() },
                        reactionsSummary = msg.reactions.take(5).joinToString(", ") { "${it.emoji.name}x${it.count}" }.takeIf { it.isNotBlank() },
                    )
                }
        }.getOrDefault(emptyList())
    }
}

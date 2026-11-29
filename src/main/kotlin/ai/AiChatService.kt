package jp.simplespace.ai

import jp.simplespace.db.AiTaskType
import jp.simplespace.db.FeatureKey
import jp.simplespace.discord.OhagiBot
import jp.simplespace.guildFeatureService
import jp.simplespace.watch.WatchAppealService
import jp.simplespace.watchAiService
import net.dv8tion.jda.api.entities.Message
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel
import java.util.concurrent.ConcurrentHashMap

object AiChatService {
    private const val USER_COOLDOWN_MILLIS = 5_000L
    private const val BOT_CHAT_ID_TTL_MILLIS = 24L * 60L * 60_000L
    private const val MAX_DISCORD_REPLY_LENGTH = 1900

    private val lastChatByUser = ConcurrentHashMap<String, Long>()
    private val botChatMessageIds = ConcurrentHashMap<String, Long>()

    fun isFeatureEnabled(guildId: String): Boolean =
        guildFeatureService.isEnabled(guildId, FeatureKey.AI_CHAT)

    fun rememberBotChatMessage(messageId: String, nowMillis: Long = System.currentTimeMillis()) {
        if (botChatMessageIds.size > 2000) {
            val cutoff = nowMillis - BOT_CHAT_ID_TTL_MILLIS
            botChatMessageIds.entries.removeIf { it.value < cutoff }
        }
        botChatMessageIds[messageId] = nowMillis
    }

    fun isBotChatMessage(messageId: String?): Boolean {
        if (messageId.isNullOrBlank()) return false
        val ts = botChatMessageIds[messageId] ?: return false
        if (System.currentTimeMillis() - ts > BOT_CHAT_ID_TTL_MILLIS) {
            botChatMessageIds.remove(messageId)
            return false
        }
        return true
    }

    /**
     * Botへのメンションまたは返信に対して通常のAIチャット返答を行う。
     * サーバーで ai_chat 機能が有効な場合のみ動作する（デフォルト無効）。
     */
    suspend fun handlePossibleChat(message: Message): Boolean {
        if (!message.isFromGuild || message.author.isBot) return false
        if (!WatchAppealService.isAddressedToBot(message)) return false

        val guild = message.guild
        if (!isFeatureEnabled(guild.id)) return false

        val aiClient = OhagiBot.aiModerationClient
        if (aiClient == null || !aiClient.isConfigured) return false

        val selfId = message.jda.selfUser.id
        val cleanedText = message.contentRaw
            .replace("<@$selfId>", "")
            .replace("<@!$selfId>", "")
            .trim()
        if (cleanedText.isBlank()) return false

        val cooldownKey = "${guild.id}:${message.author.id}"
        val now = System.currentTimeMillis()
        val prev = lastChatByUser[cooldownKey]
        if (prev != null && now - prev < USER_COOLDOWN_MILLIS) {
            return false
        }
        lastChatByUser[cooldownKey] = now

        val channel = message.channel as? GuildMessageChannel
        runCatching { message.channel.sendTyping().queue() }

        val history = if (channel != null) {
            runCatching {
                channel.getHistoryBefore(message.id, 10)
                    .complete()
                    .retrievedHistory
                    .asReversed()
                    .filter { it.contentDisplay.isNotBlank() && (!it.author.isBot || it.author.id == selfId) }
                    .map { msg ->
                        ChatHistoryMessage(
                            authorName = msg.member?.effectiveName ?: msg.author.effectiveName,
                            isBot = msg.author.id == selfId,
                            content = msg.contentDisplay.trim().take(300),
                        )
                    }
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val ref = message.referencedMessage
        val taskCfg = watchAiService.getTaskConfig(guild.id, AiTaskType.CHAT)
        val botDisplayName = guild.selfMember.effectiveName.ifBlank { message.jda.selfUser.effectiveName }
        val userDisplayName = message.member?.effectiveName ?: message.author.effectiveName

        val replyText = aiClient.chat(
            ChatRequest(
                guildName = guild.name,
                channelName = message.channel.name,
                botDisplayName = botDisplayName,
                userDisplayName = userDisplayName,
                userMessage = cleanedText.take(1500),
                replyToAuthorName = ref?.let { it.member?.effectiveName ?: it.author.effectiveName },
                replyToContent = ref?.contentDisplay?.trim()?.take(300)?.takeIf { it.isNotEmpty() },
                history = history,
                overrideModel = taskCfg?.modelName,
                overrideThinkingLevel = taskCfg?.thinkingLevel,
            )
        ) ?: return false

        val safeReply = if (replyText.length > MAX_DISCORD_REPLY_LENGTH) {
            replyText.take(MAX_DISCORD_REPLY_LENGTH - 1) + "…"
        } else {
            replyText
        }

        message.reply(safeReply)
            .setAllowedMentions(emptyList())
            .queue(
                { sent -> rememberBotChatMessage(sent.id) },
                { OhagiBot.logger.warn("AI通常チャットの返信送信に失敗しました: guild={}", guild.id, it) },
            )
        return true
    }
}

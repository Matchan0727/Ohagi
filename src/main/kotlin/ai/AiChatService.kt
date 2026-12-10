package jp.simplespace.ai

import jp.simplespace.db.AiTaskType
import jp.simplespace.db.FeatureKey
import jp.simplespace.discord.OhagiBot
import jp.simplespace.guildFeatureService
import jp.simplespace.watch.UrlImageFetcher
import jp.simplespace.watch.WatchAppealService
import jp.simplespace.watchAiService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import net.dv8tion.jda.api.entities.Message
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap

object AiChatService {
    private const val USER_COOLDOWN_MILLIS = 5_000L
    private const val BOT_CHAT_ID_TTL_MILLIS = 24L * 60L * 60_000L
    private const val MAX_DISCORD_REPLY_LENGTH = 1900
    private const val MAX_CHAT_IMAGES = 6
    private const val MAX_IMAGE_BYTES = 8L * 1024L * 1024L
    private const val MAX_TOTAL_IMAGE_BYTES = 15L * 1024L * 1024L

    private val SUPPORTED_IMAGE_MIMES = setOf(
        "image/png",
        "image/jpeg",
        "image/webp",
        "image/gif",
    )
    private val IMAGE_EXT_TO_MIME = mapOf(
        "png" to "image/png",
        "jpg" to "image/jpeg",
        "jpeg" to "image/jpeg",
        "webp" to "image/webp",
        "gif" to "image/gif",
    )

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
        val ref = message.referencedMessage ?: runCatching {
            message.messageReference?.resolve()?.complete()
        }.getOrNull()

        val hasAnyImageCandidate = hasImageCandidate(message) || (ref != null && hasImageCandidate(ref))
        if (cleanedText.isBlank() && !hasAnyImageCandidate) return false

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
                    .filter { (it.contentDisplay.isNotBlank() || it.attachments.isNotEmpty()) && (!it.author.isBot || it.author.id == selfId) }
                    .map { msg ->
                        val attNote = if (msg.attachments.isNotEmpty()) {
                            " " + msg.attachments.joinToString(" ") { "[添付: ${it.fileName}]" }
                        } else {
                            ""
                        }
                        ChatHistoryMessage(
                            authorName = msg.member?.effectiveName ?: msg.author.effectiveName,
                            isBot = msg.author.id == selfId,
                            content = (msg.contentDisplay.trim() + attNote).trim().take(300),
                        )
                    }
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        val chatImages = collectChatImages(refMessage = ref, currentMessage = message)
        val effectiveUserMessage = cleanedText.ifBlank {
            "（添付・参照先の画像を確認してコメントしてください）"
        }
        val refContent = ref?.let { r ->
            val textPart = r.contentDisplay.trim()
            val attPart = if (r.attachments.isNotEmpty()) {
                r.attachments.joinToString(" ") { "[添付: ${it.fileName}]" }
            } else {
                ""
            }
            listOf(textPart, attPart).filter { it.isNotBlank() }.joinToString(" ").take(300).takeIf { it.isNotEmpty() }
        }

        val taskCfg = watchAiService.getTaskConfig(guild.id, AiTaskType.CHAT)
        val botDisplayName = guild.selfMember.effectiveName.ifBlank { message.jda.selfUser.effectiveName }
        val userDisplayName = message.member?.effectiveName ?: message.author.effectiveName

        val replyText = aiClient.chat(
            ChatRequest(
                guildName = guild.name,
                channelName = message.channel.name,
                botDisplayName = botDisplayName,
                userDisplayName = userDisplayName,
                userMessage = effectiveUserMessage.take(1500),
                replyToAuthorName = ref?.let { it.member?.effectiveName ?: it.author.effectiveName },
                replyToContent = refContent,
                history = history,
                attachments = chatImages,
                overrideModel = taskCfg?.modelName,
                overrideThinkingLevel = taskCfg?.thinkingLevel,
                guildId = guild.id,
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

    private fun resolveImageMime(contentType: String?, fileName: String): String? {
        val normalized = contentType
            ?.substringBefore(';')
            ?.trim()
            ?.lowercase()
            ?.let { if (it == "image/jpg") "image/jpeg" else it }
        if (normalized != null && normalized in SUPPORTED_IMAGE_MIMES) return normalized
        val ext = fileName.substringAfterLast('.', "").lowercase()
        return IMAGE_EXT_TO_MIME[ext]
    }

    private fun extractImageUrls(msg: Message): List<String> {
        val embedUrls = buildList {
            msg.embeds.forEach { embed ->
                embed.image?.url?.takeIf { it.isNotBlank() }?.let { add(it) }
                embed.thumbnail?.url?.takeIf { it.isNotBlank() }?.let { add(it) }
            }
        }
        val directUrls = UrlImageFetcher.extractDirectImageUrls(msg.contentDisplay)
        return (embedUrls + directUrls).distinct()
    }

    private fun hasImageCandidate(msg: Message): Boolean {
        if (msg.attachments.any { resolveImageMime(it.contentType, it.fileName) != null }) return true
        return extractImageUrls(msg).isNotEmpty()
    }

    private suspend fun collectChatImages(
        refMessage: Message?,
        currentMessage: Message,
    ): List<ModerationAttachment> = withContext(Dispatchers.IO) {
        val results = mutableListOf<ModerationAttachment>()
        var downloadedCount = 0
        var totalBytes = 0L

        suspend fun appendFromMessage(msg: Message, sourceTag: String) {
            for (att in msg.attachments) {
                if (downloadedCount >= MAX_CHAT_IMAGES) return
                val mime = resolveImageMime(att.contentType, att.fileName) ?: continue
                val size = att.size.toLong()
                if (size > MAX_IMAGE_BYTES || totalBytes + size > MAX_TOTAL_IMAGE_BYTES) continue

                val bytes = runCatching {
                    att.proxy.download().join().use { input ->
                        val out = ByteArrayOutputStream()
                        val buf = ByteArray(8192)
                        var readTotal = 0L
                        while (true) {
                            val n = input.read(buf)
                            if (n <= 0) break
                            readTotal += n
                            if (readTotal > MAX_IMAGE_BYTES) {
                                throw IllegalStateException("画像サイズが上限を超過しました")
                            }
                            out.write(buf, 0, n)
                        }
                        out.toByteArray()
                    }
                }.onFailure {
                    OhagiBot.logger.warn("AIチャット用画像のダウンロードに失敗: file={}, err={}", att.fileName, it.message)
                }.getOrNull()

                if (bytes != null && bytes.isNotEmpty()) {
                    downloadedCount++
                    totalBytes += bytes.size.toLong()
                    results += ModerationAttachment(
                        fileName = "[$sourceTag] ${att.fileName}",
                        mimeType = mime,
                        sizeBytes = bytes.size.toLong(),
                        bytes = bytes,
                    )
                }
            }

            for (url in extractImageUrls(msg)) {
                if (downloadedCount >= MAX_CHAT_IMAGES) return
                val remainingBudget = (MAX_TOTAL_IMAGE_BYTES - totalBytes).coerceAtMost(MAX_IMAGE_BYTES)
                if (remainingBudget <= 0L) return
                val fetched = UrlImageFetcher.fetchImage(url, maxBytes = remainingBudget) ?: continue
                if (fetched.hasInlineData) {
                    downloadedCount++
                    totalBytes += fetched.sizeBytes
                    results += fetched.copy(fileName = "[$sourceTag] ${fetched.fileName}")
                }
            }
        }

        if (refMessage != null) {
            appendFromMessage(refMessage, "返信先メッセージ")
        }
        appendFromMessage(currentMessage, "現在の発言")
        results
    }
}

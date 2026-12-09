package jp.simplespace.watch

import jp.simplespace.db.WatchMessageType
import jp.simplespace.watchConfigService
import net.dv8tion.jda.api.components.MessageTopLevelComponent
import net.dv8tion.jda.api.components.container.Container
import net.dv8tion.jda.api.components.textdisplay.TextDisplay
import net.dv8tion.jda.api.entities.Message
import net.dv8tion.jda.api.entities.channel.concrete.TextChannel
import net.dv8tion.jda.api.requests.restaction.MessageCreateAction

data class ParsedMentionPolicy(
    val mentionText: String?,
    val allowEveryone: Boolean,
    val allowHere: Boolean,
    val roleIds: List<String>,
    val userIds: List<String>,
) {
    val hasMentions: Boolean get() = !mentionText.isNullOrBlank()
}

object WatchMentionHelper {
    private val ROLE_MENTION_REGEX = Regex("""<@&(\d{17,22})>""")
    private val USER_MENTION_REGEX = Regex("""<@!?(\d{17,22})>""")

    fun parsePolicy(mentionText: String?, guildId: String? = null): ParsedMentionPolicy {
        val raw = mentionText?.trim()?.takeIf { it.isNotEmpty() }
            ?: return ParsedMentionPolicy(null, false, false, emptyList(), emptyList())
        // サーバーの @everyone ロールID (<@&guildId>) がそのまま保存されていた場合も @everyone として正規化
        val cleaned = if (!guildId.isNullOrBlank()) {
            raw.replace("<@&$guildId>", "@everyone")
        } else {
            raw
        }
        val allowEveryone = cleaned.contains("@everyone", ignoreCase = true)
        val allowHere = cleaned.contains("@here", ignoreCase = true)
        val roleIds = ROLE_MENTION_REGEX.findAll(cleaned)
            .map { it.groupValues[1] }
            .filter { it != guildId }
            .distinct()
            .toList()
        val userIds = USER_MENTION_REGEX.findAll(cleaned).map { it.groupValues[1] }.distinct().toList()
        return ParsedMentionPolicy(
            mentionText = cleaned,
            allowEveryone = allowEveryone,
            allowHere = allowHere,
            roleIds = roleIds,
            userIds = userIds,
        )
    }

    fun getPolicy(guildId: String, type: WatchMessageType): ParsedMentionPolicy =
        parsePolicy(watchConfigService.getMessageMention(guildId, type), guildId)

    fun buildComponents(container: Container, policy: ParsedMentionPolicy): List<MessageTopLevelComponent> =
        if (policy.hasMentions) {
            listOf(TextDisplay.of(policy.mentionText!!), container)
        } else {
            listOf(container)
        }

    fun resolveAllowedMentionTypes(
        policy: ParsedMentionPolicy,
        allowAllUserMentions: Boolean = false,
    ): Set<Message.MentionType> {
        val types = mutableSetOf<Message.MentionType>()
        // JDA の AllowedMentionsData は EVERYONE と HERE の両方が含まれている場合のみ
        // Discord API の allowed_mentions.parse に "everyone" を出力するため、どちらか一方でも両方付与する
        if (policy.allowEveryone || policy.allowHere) {
            types += Message.MentionType.EVERYONE
            types += Message.MentionType.HERE
        }
        if (allowAllUserMentions) types += Message.MentionType.USER
        return types
    }

    fun applyAllowedMentions(
        action: MessageCreateAction,
        policy: ParsedMentionPolicy,
        extraAllowedUserIds: Collection<String> = emptyList(),
        allowAllUserMentions: Boolean = false,
    ): MessageCreateAction {
        val types = resolveAllowedMentionTypes(policy, allowAllUserMentions)

        action.setAllowedMentions(types)
        if (policy.roleIds.isNotEmpty()) {
            action.mentionRoles(policy.roleIds)
        }
        val mergedUsers = (policy.userIds + extraAllowedUserIds).distinct()
        if (!allowAllUserMentions && mergedUsers.isNotEmpty()) {
            action.mentionUsers(mergedUsers)
        }
        return action
    }

    fun sendContainer(
        channel: TextChannel,
        guildId: String,
        type: WatchMessageType,
        container: Container,
    ): MessageCreateAction {
        val policy = getPolicy(guildId, type)
        val components = buildComponents(container, policy)
        val action = channel.sendMessageComponents(components).useComponentsV2()
        return applyAllowedMentions(action, policy)
    }

    fun replyContainer(
        message: Message,
        guildId: String,
        type: WatchMessageType,
        container: Container,
    ): MessageCreateAction {
        val policy = getPolicy(guildId, type)
        val components = buildComponents(container, policy)
        val action = message.replyComponents(components).useComponentsV2()
        return applyAllowedMentions(action, policy)
    }

    fun sendText(
        channel: TextChannel,
        guildId: String,
        type: WatchMessageType,
        body: String,
        extraAllowedUserIds: Collection<String> = emptyList(),
    ): MessageCreateAction {
        val policy = getPolicy(guildId, type)
        val fullBody = if (policy.hasMentions) "${policy.mentionText}\n$body" else body
        val action = channel.sendMessage(fullBody)
        return applyAllowedMentions(action, policy, extraAllowedUserIds = extraAllowedUserIds)
    }
}

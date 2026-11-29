package jp.simplespace.discord.commands.watch

import com.jagrosh.jdautilities.command.MessageContextMenu
import com.jagrosh.jdautilities.command.MessageContextMenuEvent
import jp.simplespace.discord.listeners.WatchInteractionListener
import jp.simplespace.discord.utils.simpleTitleAndDescriptionContainer
import jp.simplespace.watch.WatchPermissions
import jp.simplespace.watchConfigService
import jp.simplespace.watchCycleService
import net.dv8tion.jda.api.interactions.InteractionContextType
import java.awt.Color

class MissedViolationContextMenu : MessageContextMenu() {
    init {
        name = "AI見逃し報告"
        contexts = arrayOf(InteractionContextType.GUILD)
    }

    override fun execute(event: MessageContextMenuEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val msg = event.target
        if (msg.author.isBot) {
            event.replyComponents(
                simpleTitleAndDescriptionContainer("対象外", "Botのメッセージは監視・見逃し報告の対象外です。", Color.RED)
            ).useComponentsV2().setEphemeral(true).queue()
            return
        }

        val target = watchConfigService.getTarget(guild.id, msg.author.id, activeOnly = true)
        if (target == null) {
            event.replyComponents(
                simpleTitleAndDescriptionContainer(
                    "対象外",
                    "このメッセージの送信者（<@${msg.author.id}>）は現在監視対象に登録されていません。",
                    Color.RED,
                )
            ).setAllowedMentions(emptyList()).useComponentsV2().setEphemeral(true).queue()
            return
        }

        if (WatchPermissions.isSelfProtectionBlocked(event.user.id, target.userId)) {
            event.replyComponents(
                simpleTitleAndDescriptionContainer("操作できません", "監視対象者本人は自分のメッセージに対して見逃し報告できません。", Color.RED)
            ).useComponentsV2().setEphemeral(true).queue()
            return
        }

        if (watchCycleService.hasViolationForSourceMessage(target.id, msg.id)) {
            event.replyComponents(
                simpleTitleAndDescriptionContainer("処理済み", "このメッセージはすでにAI違反として処罰済みです。", Color.ORANGE)
            ).useComponentsV2().setEphemeral(true).queue()
            return
        }

        val displayName = guild.getMemberById(target.userId)?.effectiveName
            ?: msg.author.effectiveName
        event.replyModal(
            WatchInteractionListener.buildFeedbackModalForMessage(
                targetId = target.id,
                targetDisplayName = displayName,
                channelId = msg.channel.id,
                messageId = msg.id,
            )
        ).queue()
    }
}

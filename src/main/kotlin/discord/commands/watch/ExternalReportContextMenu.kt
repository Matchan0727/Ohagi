package jp.simplespace.discord.commands.watch

import com.jagrosh.jdautilities.command.MessageContextMenu
import com.jagrosh.jdautilities.command.MessageContextMenuEvent
import jp.simplespace.db.WatchCycleStatus
import jp.simplespace.discord.listeners.ExternalReportContext
import jp.simplespace.discord.listeners.WatchInteractionListener
import jp.simplespace.discord.utils.simpleTitleAndDescriptionContainer
import jp.simplespace.watch.WatchPermissions
import jp.simplespace.watchConfigService
import jp.simplespace.watchCycleService
import net.dv8tion.jda.api.components.actionrow.ActionRow
import net.dv8tion.jda.api.components.container.Container
import net.dv8tion.jda.api.components.selections.StringSelectMenu
import net.dv8tion.jda.api.components.separator.Separator
import net.dv8tion.jda.api.components.textdisplay.TextDisplay
import net.dv8tion.jda.api.entities.channel.ChannelType
import net.dv8tion.jda.api.interactions.InteractionContextType
import java.awt.Color

class ExternalReportContextMenu : MessageContextMenu() {
    init {
        name = "監視対象を通報"
        contexts = InteractionContextType.ALL.toTypedArray()
    }

    override fun execute(event: MessageContextMenuEvent) {
        val msg = event.target
        if (msg.author.isBot) {
            event.replyComponents(
                simpleTitleAndDescriptionContainer("対象外", "Botのメッセージは通報対象外です。", Color.RED)
            ).useComponentsV2().setEphemeral(true).queue()
            return
        }
        if (msg.author.id == event.user.id) {
            event.replyComponents(
                simpleTitleAndDescriptionContainer("操作できません", "自分自身のメッセージを通報することはできません。", Color.RED)
            ).useComponentsV2().setEphemeral(true).queue()
            return
        }

        val activeTargets = watchConfigService.listActiveTargetsByUserId(msg.author.id)
        val candidates = activeTargets.mapNotNull { target ->
            if (!WatchPermissions.isFeatureEnabled(target.guildId)) return@mapNotNull null
            if (watchConfigService.isHiddenTarget(target.id)) return@mapNotNull null
            val watchGuild = event.jda.getGuildById(target.guildId) ?: return@mapNotNull null
            val cycle = target.currentCycleId?.let { watchCycleService.getCycleById(it) } ?: return@mapNotNull null
            if (cycle.status != WatchCycleStatus.ACTIVE) return@mapNotNull null
            val reporterIsMember = watchGuild.getMemberById(event.user.id) != null ||
                runCatching { watchGuild.retrieveMemberById(event.user.id).complete() }.getOrNull() != null
            if (!reporterIsMember) return@mapNotNull null
            target to watchGuild
        }

        if (candidates.isEmpty()) {
            event.replyComponents(
                simpleTitleAndDescriptionContainer(
                    "通報対象が見つかりません",
                    "このメッセージの送信者（${msg.author.effectiveName}）は、あなたが所属する監視有効サーバーのアクティブな監視対象に登録されていません。",
                    Color.RED,
                )
            ).setAllowedMentions(emptyList()).useComponentsV2().setEphemeral(true).queue()
            return
        }

        val excerpt = buildString {
            val content = msg.contentDisplay.trim()
            if (content.isNotBlank()) append(content)
            if (msg.attachments.isNotEmpty()) {
                if (isNotEmpty()) append(" ")
                append(msg.attachments.joinToString(" ") { "[添付: ${it.fileName}]" })
            }
            if (msg.stickers.isNotEmpty()) {
                if (isNotEmpty()) append(" ")
                append(msg.stickers.joinToString(" ") { "[スタンプ: ${it.name}]" })
            }
        }.trim().ifBlank { "(空メッセージ / 添付なし)" }.take(700)

        val placeLabel = when {
            event.guild != null && candidates.size == 1 && candidates.first().second.id == event.guild!!.id ->
                "テキストチャンネル (#${msg.channel.name})"
            event.guild != null ->
                "サーバー外 (${event.guild!!.name} / #${msg.channel.name})"
            event.channelType == ChannelType.PRIVATE ->
                "DM（サーバー外）"
            event.channelType == ChannelType.GROUP ->
                "グループDM（サーバー外）"
            else ->
                "外部サーバー（サーバー外発言）"
        }.take(64)

        val cacheKey = WatchInteractionListener.cacheExternalReportContext(
            ExternalReportContext(
                authorUserId = msg.author.id,
                authorDisplayName = msg.author.effectiveName,
                reporterUserId = event.user.id,
                placeLabel = placeLabel,
                messageExcerpt = excerpt,
                jumpUrl = msg.jumpUrl.takeIf { it.isNotBlank() },
            )
        )

        if (candidates.size == 1) {
            val (target, watchGuild) = candidates.first()
            val displayName = watchGuild.getMemberById(target.userId)?.effectiveName ?: msg.author.effectiveName
            val reportConfig = watchConfigService.getTargetReportConfig(watchGuild.id, target.id)
            event.replyModal(
                WatchInteractionListener.buildExternalReportModal(
                    targetId = target.id,
                    targetDisplayName = displayName,
                    watchGuildName = watchGuild.name,
                    reportConfig = reportConfig,
                    cacheKey = cacheKey,
                )
            ).queue()
            return
        }

        val selectBuilder = StringSelectMenu.create("${WatchInteractionListener.SELECT_EXT_REPORT_GUILD_PREFIX}$cacheKey")
            .setPlaceholder("通報先（投票を開始する監視サーバー）を選択")
        candidates.take(25).forEach { (target, watchGuild) ->
            selectBuilder.addOption(watchGuild.name.take(100), target.id.toString(), "サーバーID: ${watchGuild.id}")
        }

        val container = Container.of(
            TextDisplay.of(
                "## 🚨 通報先サーバーの選択\n" +
                    "**${msg.author.effectiveName}** は複数の監視サーバーに登録されています。処罰投票を開始するサーバーを選択してください。\n" +
                    "- **発生場所**: $placeLabel"
            ),
            Separator.createInvisible(Separator.Spacing.SMALL),
            ActionRow.of(selectBuilder.build()),
        ).withAccentColor(Color(0xE6, 0x7E, 0x22))

        event.replyComponents(container).setAllowedMentions(emptyList()).useComponentsV2().setEphemeral(true).queue()
    }
}

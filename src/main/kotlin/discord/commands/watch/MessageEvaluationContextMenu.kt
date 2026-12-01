package jp.simplespace.discord.commands.watch

import com.jagrosh.jdautilities.command.MessageContextMenu
import com.jagrosh.jdautilities.command.MessageContextMenuEvent
import jp.simplespace.db.MessageEvalLabel
import jp.simplespace.db.WatchMessageEvaluation
import jp.simplespace.discord.OhagiBot
import jp.simplespace.discord.utils.simpleTitleAndDescriptionContainer
import jp.simplespace.watch.WatchPermissions
import jp.simplespace.watchConfigService
import jp.simplespace.watchCycleService
import kotlinx.coroutines.launch
import net.dv8tion.jda.api.entities.Message
import net.dv8tion.jda.api.interactions.InteractionContextType
import java.awt.Color
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class MessageEvaluationContextMenu : MessageContextMenu() {
    companion object {
        private const val ON_DEMAND_COOLDOWN_MILLIS = 10_000L
        private val lastOnDemandByUser = ConcurrentHashMap<String, Long>()
    }

    init {
        name = "AI発言評価を見る"
        contexts = arrayOf(InteractionContextType.GUILD)
    }

    override fun execute(event: MessageContextMenuEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!

        val msg = event.target
        if (msg.author.isBot) {
            event.replyComponents(
                simpleTitleAndDescriptionContainer("対象外", "BotのメッセージはAI評価の対象外です。", Color.RED)
            ).useComponentsV2().setEphemeral(true).queue()
            return
        }

        val isWatched = watchConfigService.getTarget(guild.id, msg.author.id, activeOnly = true) != null

        // すでにバッチ評価または過去の単体評価が保存されていれば即座に表示（AI再呼び出しなし・クールダウンなし）
        val cached = watchCycleService.getLatestMessageEvaluation(guild.id, msg.id)
        if (cached != null) {
            event.replyComponents(buildEvaluationContainer(msg, cached, isWatched, fromCache = true))
                .setAllowedMentions(emptyList())
                .useComponentsV2()
                .setEphemeral(true)
                .queue()
            return
        }

        // 未評価メッセージの場合はオンデマンド単体評価（連打防止クールダウンあり）
        val cooldownKey = "${guild.id}:${event.user.id}"
        val now = System.currentTimeMillis()
        val prev = lastOnDemandByUser[cooldownKey]
        if (prev != null && now - prev < ON_DEMAND_COOLDOWN_MILLIS) {
            val remain = ((ON_DEMAND_COOLDOWN_MILLIS - (now - prev)) / 1000L).coerceAtLeast(1L)
            event.replyComponents(
                simpleTitleAndDescriptionContainer("⏳ クールダウン中", "新規AI評価はあと **${remain}秒** 後に実行できます。", Color.GRAY)
            ).useComponentsV2().setEphemeral(true).queue()
            return
        }
        lastOnDemandByUser[cooldownKey] = now

        event.deferReply(true).queue { hook ->
            OhagiBot.scope.launch {
                val evaluated = OhagiBot.messageBatchBuffer.evaluateSingleMessageReadOnly(msg)
                if (evaluated == null) {
                    hook.editOriginalComponents(
                        simpleTitleAndDescriptionContainer(
                            "評価できませんでした",
                            "AIクライアントが未設定、またはAI呼び出しに失敗したため評価を取得できませんでした。",
                            Color.RED,
                        )
                    ).useComponentsV2().queue()
                    return@launch
                }
                hook.editOriginalComponents(buildEvaluationContainer(msg, evaluated, isWatched, fromCache = false))
                    .setAllowedMentions(emptyList())
                    .useComponentsV2()
                    .queue()
            }
        }
    }

    private fun buildEvaluationContainer(
        msg: Message,
        eval: WatchMessageEvaluation,
        isWatched: Boolean,
        fromCache: Boolean,
    ): net.dv8tion.jda.api.components.container.Container {
        val isBatchSet = eval.cycleId > 0L
        val modeLabel = when {
            isBatchSet -> "📦 バッチ審査結果（監視時の複数発言セット評価）"
            fromCache -> "🔍 単体AI評価（保存済み・処罰への影響なし）"
            else -> "🔍 単体AI評価（新規実行・処罰への影響なし）"
        }
        val targetBadge = if (isWatched) "監視対象ユーザー" else "一般メンバー（監視対象外）"
        val accent = when (eval.label) {
            MessageEvalLabel.VIOLATION -> Color(0xE7, 0x4C, 0x3C)
            MessageEvalLabel.BORDERLINE -> Color(0xE6, 0x7E, 0x22)
            MessageEvalLabel.OK -> Color(0x2E, 0xCC, 0x71)
        }
        val scoreLine = if (eval.baseDelta > 0.0) {
            String.format(Locale.US, "`+%.1f%%`（カテゴリ: `%s`）", eval.baseDelta, eval.category)
        } else {
            "`+0.0%`（違反なし）"
        }

        val body = buildString {
            append("- **種別**: $modeLabel\n")
            append("- **送信者**: <@${msg.author.id}>（$targetBadge）\n")
            append("- **判定**: ${eval.label.emoji} **${eval.label.displayName}** | 評価スコア: $scoreLine\n")
            append("- **評価内容**: ${eval.commentJa}\n")
            append("- **評価日時**: <t:${eval.createdAt / 1000L}:f>\n")
            append("- **対象発言**: [メッセージへ移動](${msg.jumpUrl})\n")
            append("```\n${eval.messageExcerpt.take(350)}\n```")
            if (!isBatchSet) {
                append("\n-# ※ この評価は確認専用であり、違反度スコアや処罰には影響しません。")
            }
        }

        return simpleTitleAndDescriptionContainer("🤖 AI発言評価", body, accent)
    }
}

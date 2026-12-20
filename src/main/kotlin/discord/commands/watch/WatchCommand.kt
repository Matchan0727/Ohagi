package jp.simplespace.discord.commands.watch

import com.jagrosh.jdautilities.command.SlashCommand
import com.jagrosh.jdautilities.command.SlashCommandEvent
import jp.simplespace.ai.GeminiClientSettings
import jp.simplespace.db.AiAutoTicketMode
import jp.simplespace.db.AiFeedbackVerdict
import jp.simplespace.db.AiRuleType
import jp.simplespace.db.AiTaskType
import jp.simplespace.db.AiWeightHint
import jp.simplespace.db.ReportPunishment
import jp.simplespace.db.WatchAiRule
import jp.simplespace.db.WatchMessageType
import jp.simplespace.db.WatchRoleCounter
import jp.simplespace.db.WatchScoreEventType
import jp.simplespace.db.WatchTargetReportConfig
import jp.simplespace.discord.OhagiBot
import jp.simplespace.discord.utils.simpleTitleAndDescriptionContainer
import jp.simplespace.watch.RoleRestoreService
import jp.simplespace.watch.WatchOrchestrator
import jp.simplespace.watch.WatchPermissions
import jp.simplespace.watchAiService
import jp.simplespace.watchConfigService
import jp.simplespace.watchCycleService
import kotlinx.coroutines.launch
import net.dv8tion.jda.api.components.actionrow.ActionRow
import net.dv8tion.jda.api.components.container.Container
import net.dv8tion.jda.api.components.label.Label
import net.dv8tion.jda.api.components.selections.SelectOption
import net.dv8tion.jda.api.components.selections.StringSelectMenu
import net.dv8tion.jda.api.components.separator.Separator
import net.dv8tion.jda.api.components.textdisplay.TextDisplay
import net.dv8tion.jda.api.components.textinput.TextInput
import net.dv8tion.jda.api.components.textinput.TextInputStyle
import net.dv8tion.jda.api.entities.channel.ChannelType
import net.dv8tion.jda.api.interactions.InteractionContextType
import net.dv8tion.jda.api.interactions.commands.OptionType
import net.dv8tion.jda.api.interactions.commands.build.OptionData
import net.dv8tion.jda.api.interactions.commands.build.SubcommandGroupData
import net.dv8tion.jda.api.modals.Modal
import java.awt.Color
import java.util.Locale

class WatchCommand : SlashCommand() {
    init {
        name = "watch"
        help = "メンバー監視・違反度・AIチューニング・BAN解除を管理します。"
        contexts = arrayOf(InteractionContextType.GUILD)
        children = arrayOf(
            // target グループ
            WatchTargetAddSub(),
            WatchTargetRemoveSub(),
            WatchTargetListSub(),
            WatchTargetStatusSub(),
            WatchTargetReportConfigSub(),
            // config グループ
            WatchConfigShowSub(),
            WatchConfigChannelSub(),
            WatchConfigBanSub(),
            WatchConfigDecaySub(),
            WatchConfigVoteSub(),
            WatchConfigAiSub(),
            WatchConfigMentionSub(),
            WatchConfigPrefilterSub(),
            WatchConfigVcSub(),
            WatchConfigReactionSub(),
            WatchConfigGraveyardSub(),
            // score グループ
            WatchScoreAdjustSub(),
            // ai グループ
            WatchAiRuleAddSub(),
            WatchAiRuleListSub(),
            WatchAiRuleEditSub(),
            WatchAiRuleRemoveSub(),
            WatchAiFeedbackSub(),
            WatchAiFeedbackListSub(),
            WatchAiFeedbackRemoveSub(),
            WatchAiFeedbackClearSub(),
            WatchAiModelSub(),
            // role-counter グループ
            WatchRoleCounterSetSub(),
            WatchRoleCounterListSub(),
            WatchRoleCounterRemoveSub(),
            // 直下コマンド
            WatchUnbanSub(),
            WatchCancelBanSub(),
            WatchRefreshSub(),
        )
    }

    override fun execute(event: SlashCommandEvent) {}
}

private fun targetGroup() = SubcommandGroupData("target", "監視対象メンバーを管理します")
private fun configGroup() = SubcommandGroupData("config", "サーバー単位の監視設定を管理します")
private fun scoreGroup() = SubcommandGroupData("score", "違反度スコアを操作します")
private fun aiGroup() = SubcommandGroupData("ai", "AI判定ルールとフィードバックを管理します")
private fun roleCounterGroup() = SubcommandGroupData("role-counter", "BAN再参加時のロール名自動カウント更新を管理します")

private class WatchTargetAddSub : SlashCommand() {
    init {
        name = "add"
        help = "監視対象メンバーを登録します（個別専用チャンネル・メモ指定可）。"
        subcommandGroup = targetGroup()
        options = listOf(
            OptionData(OptionType.USER, "user", "監視対象にするメンバー", true),
            OptionData(OptionType.CHANNEL, "channel", "このメンバー専用のステータスチャンネル（省略時はサーバーデフォルト）", false)
                .setChannelTypes(ChannelType.TEXT),
            OptionData(OptionType.STRING, "note", "対象者の特徴メモ（AI判定の参考情報）", false),
            OptionData(OptionType.BOOLEAN, "hidden", "隠れ監視モード（BANなし・100%超過可・専用ch非表示）にするか", false),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val targetUser = event.getOption("user")?.asUser ?: return
        if (targetUser.isBot) {
            replyEph(event, "エラー", "Botは監視対象にできません。", Color.RED)
            return
        }
        if (WatchPermissions.isSelfProtectionBlocked(event.user.id, targetUser.id)) {
            replyEph(event, "操作できません", "自分自身を監視対象として登録・変更することはできません。", Color.RED)
            return
        }
        val dedicatedChannel = event.getOption("channel")?.asChannel
        val note = event.optString("note")?.trim()?.takeIf { it.isNotEmpty() }
        val hidden = event.getOption("hidden")?.asBoolean ?: false

        event.deferReply(true).queue { hook ->
            OhagiBot.scope.launch {
                val result = WatchOrchestrator.registerTarget(
                    guild = guild,
                    userId = targetUser.id,
                    dedicatedChannelId = dedicatedChannel?.id,
                    personaNote = note,
                    actorUserId = event.user.id,
                    hidden = hidden,
                )
                val desc = buildString {
                    if (hidden) {
                        append("<@${targetUser.id}> を **🕵️ 隠れ監視対象（評価専用／デモモード）** として登録しました（第${result.cycle.cycleNumber}サイクル開始）。")
                        append("\n- 違反度が **100%を超えても BAN されません**（100%超過で累積記録）")
                        append("\n- 専用チャンネルへのステータスカード表示は行われません")
                        append("\n- ステータスカードの確認: `/watch target status`")
                    } else {
                        append("<@${targetUser.id}> を監視対象に登録しました（第${result.cycle.cycleNumber}サイクル開始）。")
                        if (dedicatedChannel != null) {
                            append("\n- **専用チャンネル**: <#${dedicatedChannel.id}>")
                        }
                    }
                    if (!note.isNullOrBlank()) {
                        append("\n- **特徴メモ**: $note")
                    }
                    if (!result.warningMessage.isNullOrBlank()) {
                        append("\n\n⚠️ **注意**:\n${result.warningMessage}")
                    }
                }
                hook.editOriginalComponents(
                    simpleTitleAndDescriptionContainer(
                        if (hidden) "🕵️ 隠れ監視対象を登録しました" else "🛡️ 監視対象を登録しました",
                        desc,
                        Color(0x2E, 0xCC, 0x71),
                    )
                ).setAllowedMentions(emptyList()).useComponentsV2().queue()
            }
        }
    }
}

private class WatchTargetRemoveSub : SlashCommand() {
    init {
        name = "remove"
        help = "監視対象から解除します（過去ログは保持されます）。"
        subcommandGroup = targetGroup()
        options = listOf(
            OptionData(OptionType.USER, "user", "監視解除するメンバー", true),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val targetUser = event.getOption("user")?.asUser ?: return
        if (WatchPermissions.isSelfProtectionBlocked(event.user.id, targetUser.id)) {
            val existing = watchConfigService.getTarget(guild.id, targetUser.id, activeOnly = true)
            if (existing != null && watchConfigService.isHiddenTarget(existing.id)) {
                replyEph(event, "対象が見つかりません", "<@${targetUser.id}> は現在監視対象ではありません。", Color.RED)
            } else {
                replyEph(event, "操作できません", "自分自身を監視対象から解除することはできません。", Color.RED)
            }
            return
        }

        event.deferReply(true).queue { hook ->
            OhagiBot.scope.launch {
                val removed = WatchOrchestrator.unregisterTarget(guild, targetUser.id)
                val (title, desc, color) = if (removed) {
                    Triple("監視対象を解除しました", "<@${targetUser.id}> の監視を解除しました。", Color.ORANGE)
                } else {
                    Triple("対象が見つかりません", "<@${targetUser.id}> は現在監視対象ではありません。", Color.RED)
                }
                hook.editOriginalComponents(simpleTitleAndDescriptionContainer(title, desc, color))
                    .setAllowedMentions(emptyList()).useComponentsV2().queue()
            }
        }
    }
}

private class WatchTargetListSub : SlashCommand() {
    init {
        name = "list"
        help = "このサーバーの監視対象メンバー一覧と現在違反度を表示します。"
        subcommandGroup = targetGroup()
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        val isAdmin = event.member != null && WatchPermissions.isGuildWatchAdmin(guild, event.member!!)
        val targets = watchConfigService.listTargets(guild.id, activeOnly = true).filter { t ->
            val isHidden = watchConfigService.isHiddenTarget(t.id)
            if (!isHidden) {
                true
            } else {
                // 隠れ監視対象は管理者のみ閲覧可、かつ本人自身の一覧には絶対に出さない
                isAdmin && !WatchPermissions.isSelfProtectionBlocked(event.user.id, t.userId)
            }
        }
        val config = watchConfigService.getOrCreateConfig(guild.id)
        val desc = if (targets.isEmpty()) {
            "現在登録されている監視対象メンバーはいません。"
        } else {
            buildString {
                targets.forEach { t ->
                    val cycle = t.currentCycleId?.let { watchCycleService.getCycleById(it) }
                    val scoreStr = String.format(Locale.US, "%.1f%%", cycle?.currentScore ?: 0.0)
                    val isHidden = watchConfigService.isHiddenTarget(t.id)
                    if (isHidden) {
                        append("- <@${t.userId}> | 🕵️ **隠れ監視** | 違反度: **$scoreStr** | 状態: `${cycle?.status?.name ?: "N/A"}` | `/watch target status` で確認\n")
                    } else {
                        val chId = watchConfigService.resolveStatusChannelId(t, config)
                        val chMention = chId?.let { "<#$it>" } ?: "未設定"
                        val banCount = watchCycleService.countBansByTarget(t.id)
                        append("- <@${t.userId}> | 🛡️ 通常 | 違反度: **$scoreStr** | 状態: `${cycle?.status?.name ?: "N/A"}` | BAN: **${banCount}回** | ch: $chMention\n")
                    }
                }
            }.trim()
        }
        replyEph(event, "🛡️ 監視対象メンバー一覧", desc, Color(0x36, 0xB8, 0xFA))
    }
}

private class WatchTargetStatusSub : SlashCommand() {
    init {
        name = "status"
        help = "監視対象（隠れ監視対象含む）のステータスカードを自分だけに表示します。"
        subcommandGroup = targetGroup()
        options = listOf(
            OptionData(OptionType.STRING, "user", "ステータスカードを確認する監視対象メンバー（省略時は自分自身）", false)
                .setAutoComplete(true),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!

        val rawUser = event.optString("user")?.trim().orEmpty()
        val userId = if (rawUser.isBlank()) {
            event.user.id
        } else {
            rawUser.removePrefix("<@!").removePrefix("<@").removeSuffix(">").trim()
        }

        val target = watchConfigService.getTarget(guild.id, userId, activeOnly = false)
        if (target == null) {
            replyEph(event, "エラー", "<@$userId> (`$userId`) は監視対象に登録されていません。", Color.RED)
            return
        }
        val cycle = target.currentCycleId?.let { watchCycleService.getCycleById(it) }
            ?: watchCycleService.getLatestCycleByTarget(target.id)
        if (cycle == null) {
            replyEph(event, "エラー", "対象の監視サイクルが見つかりません。", Color.RED)
            return
        }

        event.deferReply(true).queue { hook ->
            OhagiBot.scope.launch {
                val (container, _) = jp.simplespace.watch.StatusBoardService.buildEphemeralStatusCard(guild, target, cycle)
                hook.editOriginalComponents(container)
                    .setAllowedMentions(emptyList())
                    .useComponentsV2()
                    .queue()
            }
        }
    }
}

private class WatchTargetReportConfigSub : SlashCommand() {
    init {
        name = "report-config"
        help = "監視対象ユーザーごとの違反報告候補（%）とマイナス違反度許容を設定・確認します。"
        subcommandGroup = targetGroup()
        options = listOf(
            OptionData(OptionType.USER, "user", "対象の監視メンバー", true),
            OptionData(OptionType.NUMBER, "preset1", "候補1の違反度変動（%、デフォルト 5）", false).setRequiredRange(-100.0, 100.0),
            OptionData(OptionType.NUMBER, "preset2", "候補2の違反度変動（%、デフォルト 10）", false).setRequiredRange(-100.0, 100.0),
            OptionData(OptionType.NUMBER, "preset3", "候補3の違反度変動（%、デフォルト 15）", false).setRequiredRange(-100.0, 100.0),
            OptionData(OptionType.BOOLEAN, "allow_negative", "マイナス違反度（減算）の報告投票を許容するか（デフォルト true）", false),
            OptionData(OptionType.BOOLEAN, "reset", "true でデフォルト設定（5% / 10% / 15%、マイナス許容）へ戻す", false),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val targetUser = event.getOption("user")?.asUser ?: return
        val target = watchConfigService.getTarget(guild.id, targetUser.id, activeOnly = false)
        if (target == null || (WatchPermissions.isSelfProtectionBlocked(event.user.id, target.userId) && watchConfigService.isHiddenTarget(target.id))) {
            replyEph(event, "エラー", "<@${targetUser.id}> は監視対象に登録されていません。", Color.RED)
            return
        }

        val reset = event.getOption("reset")?.asBoolean ?: false
        val p1 = event.getOption("preset1")?.asDouble?.let { kotlin.math.round(it * 10.0) / 10.0 }
        val p2 = event.getOption("preset2")?.asDouble?.let { kotlin.math.round(it * 10.0) / 10.0 }
        val p3 = event.getOption("preset3")?.asDouble?.let { kotlin.math.round(it * 10.0) / 10.0 }
        val allowNeg = event.getOption("allow_negative")?.asBoolean

        val isModifying = reset || p1 != null || p2 != null || p3 != null || allowNeg != null
        if (isModifying && WatchPermissions.isSelfProtectionBlocked(event.user.id, target.userId)) {
            replyEph(event, "操作できません", "監視対象者本人は自分の違反報告設定を変更できません。", Color.RED)
            return
        }

        if (!isModifying) {
            val current = watchConfigService.getTargetReportConfig(guild.id, target.id)
            replyEph(event, "🚨 違反報告設定: ${targetUser.effectiveName}", formatReportConfig(target.userId, current), Color(0x36, 0xB8, 0xFA))
            return
        }

        if (reset) {
            watchConfigService.resetTargetReportConfig(target.id)
            val defaults = watchConfigService.getTargetReportConfig(guild.id, target.id)
            replyEph(event, "♻️ 違反報告設定をデフォルトに戻しました", formatReportConfig(target.userId, defaults), Color(0x2E, 0xCC, 0x71))
            return
        }

        val current = watchConfigService.getTargetReportConfig(guild.id, target.id)
        val nextP1 = p1 ?: current.preset1
        val nextP2 = p2 ?: current.preset2
        val nextP3 = p3 ?: current.preset3
        val nextAllowNeg = allowNeg ?: current.allowNegativeDelta

        val invalidZero = listOf(nextP1, nextP2, nextP3).any { kotlin.math.abs(it) < ReportPunishment.MIN_ABS_SCORE_DELTA }
        if (invalidZero) {
            replyEph(event, "入力エラー", "候補の数値に `0` は指定できません（絶対値 `0.1` 〜 `100` で指定してください）。", Color.RED)
            return
        }
        if (!nextAllowNeg && listOf(nextP1, nextP2, nextP3).any { it < 0.0 }) {
            replyEph(event, "入力エラー", "マイナス違反度が禁止（`allow_negative: false`）の状態で、マイナスの候補値は設定できません。", Color.RED)
            return
        }

        val updated = watchConfigService.upsertTargetReportConfig(
            guildId = guild.id,
            targetId = target.id,
            preset1 = nextP1,
            preset2 = nextP2,
            preset3 = nextP3,
            allowNegativeDelta = nextAllowNeg,
        )
        replyEph(event, "✅ 違反報告設定を更新しました", formatReportConfig(target.userId, updated), Color(0x2E, 0xCC, 0x71))
    }

    private fun formatReportConfig(userId: String, cfg: WatchTargetReportConfig): String {
        val p1 = ReportPunishment.score(cfg.preset1).displayName
        val p2 = ReportPunishment.score(cfg.preset2).displayName
        val p3 = ReportPunishment.score(cfg.preset3).displayName
        val negLabel = if (cfg.allowNegativeDelta) "✅ 許容する（減算投票可）" else "🚫 禁止（加算のみ）"
        return buildString {
            append("- **対象メンバー**: <@$userId>\n")
            append("- **候補1**: $p1\n")
            append("- **候補2（デフォルト選択）**: $p2\n")
            append("- **候補3**: $p3\n")
            append("- **マイナス違反度**: $negLabel")
        }
    }
}

private class WatchConfigShowSub : SlashCommand() {
    init {
        name = "show"
        help = "このサーバーの現在の監視設定を一覧表示します。"
        subcommandGroup = configGroup()
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val c = watchConfigService.getOrCreateConfig(guild.id)
        val desc = buildString {
            append("### チャンネル・権限\n")
            append("- デフォルト専用ch: ${c.defaultChannelId?.let { "<#$it>" } ?: "未設定"}\n")
            append("- AI承認通知ch: ${c.approvalChannelId?.let { "<#$it>" } ?: "デフォルトと同じ"}\n")
            append("- 監視管理者ロール: ${c.managerRoleId?.let { "<@&$it>" } ?: "未設定（BAN権限者のみ）"}\n")
            append("- AI監視除外ch: ${if (c.excludedChannelIds.isEmpty()) "なし" else c.excludedChannelIds.joinToString(", ") { "<#$it>" }}\n\n")
            append("### BAN・遺言\n")
            append("- 遺言猶予時間: **${c.banGraceSeconds}秒**\n")
            append("- 投票可決時の遺言: **${if (c.voteUseLastWords) "あり" else "即時BAN"}** / チケット行使時の遺言: **${if (c.ticketUseLastWords) "あり" else "即時BAN"}**\n\n")
            append("### AI判定\n")
            append("- 自動判定: **${if (c.aiEnabled) "ON" else "OFF"}** | 感度倍率: **${c.aiSensitivity}x** | 1回上限: **${c.aiMaxDeltaPerEval}%**\n")
            append("- 処刑チケットAI提案モード: **`${c.aiAutoTicketMode.name}`**\n")
            val taskConfigs = watchAiService.listTaskConfigsByGuild(guild.id)
            AiTaskType.entries.forEach { task ->
                val dbCfg = taskConfigs[task]
                val runtime = OhagiBot.aiModerationClient?.resolveTaskConfig(task, dbCfg?.modelName, dbCfg?.thinkingLevel)
                val modelText = runtime?.model ?: (dbCfg?.modelName ?: GeminiClientSettings.DEFAULT_MODEL)
                val thinkingText = runtime?.thinkingLevel ?: (dbCfg?.thinkingLevel ?: task.defaultThinkingLevel)
                append("- ${task.displayName}: モデル `${modelText}` / 思考量 `${thinkingText}`\n")
            }
            append("\n")
            append("### 時間減衰（更生）\n")
            append("- 減衰: **${if (c.decayEnabled) "ON" else "OFF"}** | 開始猶予: **${c.decayGraceHours}時間** | 間隔: **${c.decayIntervalHours}時間**\n")
            append("- 基本減衰量: **-${c.decayAmount}%** | 落ち着きボーナス倍率: **${c.decayCalmBonusMultiplier}x**\n\n")
            append("### メンバー投票BAN\n")
            append("- 投票: **${if (c.voteEnabled) "ON" else "OFF"}** | 受付時間: **${c.voteDurationMinutes}分** | 最低賛成: **${c.voteMinYesVotes}票** | 賛成率: **${(c.votePassRatio * 100).toInt()}%** | CD: **${c.voteCooldownMinutes}分**")
        }
        replyEph(event, "⚙️ 監視システム設定", desc, Color(0x36, 0xB8, 0xFA))
    }
}

private class WatchConfigChannelSub : SlashCommand() {
    init {
        name = "channel"
        help = "デフォルト専用ch・承認通知ch・AI除外chを設定します。"
        subcommandGroup = configGroup()
        options = listOf(
            OptionData(OptionType.CHANNEL, "default_channel", "デフォルト専用チャンネル", false)
                .setChannelTypes(ChannelType.TEXT),
            OptionData(OptionType.CHANNEL, "approval_channel", "AI処刑チケット承認用チャンネル", false)
                .setChannelTypes(ChannelType.TEXT),
            OptionData(OptionType.CHANNEL, "toggle_exclude", "AI監視から除外するチャンネルをトグル追加/解除", false)
                .setChannelTypes(ChannelType.TEXT),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val defCh = event.getOption("default_channel")?.asChannel
        val appCh = event.getOption("approval_channel")?.asChannel
        val toggleEx = event.getOption("toggle_exclude")?.asChannel
        if (defCh == null && appCh == null && toggleEx == null) {
            replyEph(event, "入力エラー", "変更するオプションを1つ以上指定してください。", Color.RED)
            return
        }

        val updated = watchConfigService.updateConfig(guild.id) { cur ->
            val newExcluded = if (toggleEx != null) {
                if (toggleEx.id in cur.excludedChannelIds) cur.excludedChannelIds - toggleEx.id
                else cur.excludedChannelIds + toggleEx.id
            } else {
                cur.excludedChannelIds
            }
            cur.copy(
                defaultChannelId = defCh?.id ?: cur.defaultChannelId,
                approvalChannelId = appCh?.id ?: cur.approvalChannelId,
                excludedChannelIds = newExcluded,
            )
        }
        replyEph(
            event,
            "チャンネル設定を更新しました",
            "- デフォルト専用ch: ${updated.defaultChannelId?.let { "<#$it>" } ?: "未設定"}\n" +
                "- AI承認ch: ${updated.approvalChannelId?.let { "<#$it>" } ?: "デフォルトと同じ"}\n" +
                "- 除外ch数: ${updated.excludedChannelIds.size}件",
            Color(0x2E, 0xCC, 0x71),
        )
    }
}

private class WatchConfigBanSub : SlashCommand() {
    init {
        name = "ban"
        help = "遺言猶予時間・監視管理者ロール・投票/チケット時の遺言有無を設定します。"
        subcommandGroup = configGroup()
        options = listOf(
            OptionData(OptionType.INTEGER, "grace_seconds", "100%到達〜BANまでの遺言猶予時間（秒・0で即時BAN）", false)
                .setRequiredRange(0, 86400),
            OptionData(OptionType.ROLE, "manager_role", "監視管理コマンドを実行できる追加ロール", false),
            OptionData(OptionType.BOOLEAN, "vote_last_words", "投票可決時に遺言フェーズを挟むか", false),
            OptionData(OptionType.BOOLEAN, "ticket_last_words", "処刑チケット行使時に遺言フェーズを挟むか", false),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val grace = event.getOption("grace_seconds")?.asInt
        val role = event.getOption("manager_role")?.asRole
        val voteLw = event.getOption("vote_last_words")?.asBoolean
        val ticketLw = event.getOption("ticket_last_words")?.asBoolean

        val updated = watchConfigService.updateConfig(guild.id) { cur ->
            cur.copy(
                banGraceSeconds = grace ?: cur.banGraceSeconds,
                managerRoleId = role?.id ?: cur.managerRoleId,
                voteUseLastWords = voteLw ?: cur.voteUseLastWords,
                ticketUseLastWords = ticketLw ?: cur.ticketUseLastWords,
            )
        }
        replyEph(
            event,
            "BAN・遺言設定を更新しました",
            "- 遺言猶予時間: **${updated.banGraceSeconds}秒**\n" +
                "- 管理者ロール: ${updated.managerRoleId?.let { "<@&$it>" } ?: "未設定"}\n" +
                "- 投票時遺言: **${updated.voteUseLastWords}** / チケット時遺言: **${updated.ticketUseLastWords}**",
            Color(0x2E, 0xCC, 0x71),
        )
    }
}

private class WatchConfigDecaySub : SlashCommand() {
    init {
        name = "decay"
        help = "時間経過による違反度の減衰（更生）設定を変更します。"
        subcommandGroup = configGroup()
        options = listOf(
            OptionData(OptionType.BOOLEAN, "enabled", "時間減衰のON/OFF", false),
            OptionData(OptionType.INTEGER, "grace_hours", "最終違反から減衰開始までの無違反時間（時間）", false).setRequiredRange(1, 720),
            OptionData(OptionType.INTEGER, "interval_hours", "減衰を実行する間隔（時間）", false).setRequiredRange(1, 168),
            OptionData(OptionType.NUMBER, "amount", "1回あたりの基本減衰量（%）", false).setRequiredRange(0.5, 50.0),
            OptionData(OptionType.NUMBER, "calm_bonus", "前週比で落ち着いている時の減衰倍率（例: 1.5）", false).setRequiredRange(1.0, 5.0),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val updated = watchConfigService.updateConfig(guild.id) { cur ->
            cur.copy(
                decayEnabled = event.getOption("enabled")?.asBoolean ?: cur.decayEnabled,
                decayGraceHours = event.getOption("grace_hours")?.asInt ?: cur.decayGraceHours,
                decayIntervalHours = event.getOption("interval_hours")?.asInt ?: cur.decayIntervalHours,
                decayAmount = event.getOption("amount")?.asDouble ?: cur.decayAmount,
                decayCalmBonusMultiplier = event.getOption("calm_bonus")?.asDouble ?: cur.decayCalmBonusMultiplier,
            )
        }
        replyEph(
            event,
            "時間減衰設定を更新しました",
            "- 減衰: **${if (updated.decayEnabled) "ON" else "OFF"}**\n" +
                "- 無違反猶予: **${updated.decayGraceHours}時間** / 間隔: **${updated.decayIntervalHours}時間**\n" +
                "- 基本減衰量: **-${updated.decayAmount}%** / 落ち着き倍率: **${updated.decayCalmBonusMultiplier}x**",
            Color(0x2E, 0xCC, 0x71),
        )
    }
}

private class WatchConfigVoteSub : SlashCommand() {
    init {
        name = "vote"
        help = "メンバー投票BANの可決条件や受付時間を設定します。"
        subcommandGroup = configGroup()
        options = listOf(
            OptionData(OptionType.BOOLEAN, "enabled", "投票BAN機能のON/OFF", false),
            OptionData(OptionType.INTEGER, "duration_minutes", "投票受付時間（分）", false).setRequiredRange(1, 1440),
            OptionData(OptionType.INTEGER, "min_yes", "可決に必要な最低賛成票数", false).setRequiredRange(1, 100),
            OptionData(OptionType.NUMBER, "pass_ratio", "可決に必要な賛成率（0.1〜1.0、例: 0.6）", false).setRequiredRange(0.1, 1.0),
            OptionData(OptionType.INTEGER, "cooldown_minutes", "否決後の再発議クールダウン（分）", false).setRequiredRange(0, 10080),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val updated = watchConfigService.updateConfig(guild.id) { cur ->
            cur.copy(
                voteEnabled = event.getOption("enabled")?.asBoolean ?: cur.voteEnabled,
                voteDurationMinutes = event.getOption("duration_minutes")?.asInt ?: cur.voteDurationMinutes,
                voteMinYesVotes = event.getOption("min_yes")?.asInt ?: cur.voteMinYesVotes,
                votePassRatio = event.getOption("pass_ratio")?.asDouble ?: cur.votePassRatio,
                voteCooldownMinutes = event.getOption("cooldown_minutes")?.asInt ?: cur.voteCooldownMinutes,
            )
        }
        replyEph(
            event,
            "投票BAN設定を更新しました",
            "- 投票BAN: **${if (updated.voteEnabled) "ON" else "OFF"}**\n" +
                "- 受付時間: **${updated.voteDurationMinutes}分** | 最低賛成: **${updated.voteMinYesVotes}票** | 賛成率: **${(updated.votePassRatio * 100).toInt()}%** | CD: **${updated.voteCooldownMinutes}分**",
            Color(0x2E, 0xCC, 0x71),
        )
    }
}

private class WatchConfigAiSub : SlashCommand() {
    init {
        name = "ai"
        help = "AI自動判定のON/OFF・感度・上限・チケット自動提案モードを設定します。"
        subcommandGroup = configGroup()
        options = listOf(
            OptionData(OptionType.BOOLEAN, "enabled", "AI自動判定のON/OFF", false),
            OptionData(OptionType.NUMBER, "sensitivity", "違反スコア倍率（0.2〜3.0、デフォルト1.0）", false).setRequiredRange(0.2, 3.0),
            OptionData(OptionType.NUMBER, "max_delta", "1評価あたりの最大加算上限（%）", false).setRequiredRange(1.0, 100.0),
            OptionData(OptionType.STRING, "ticket_mode", "AIによる処刑チケット提案モード", false)
                .addChoice("無効 (OFF)", AiAutoTicketMode.OFF.name)
                .addChoice("管理者承認制 (APPROVAL・推奨)", AiAutoTicketMode.APPROVAL.name)
                .addChoice("自動発行 (AUTO)", AiAutoTicketMode.AUTO.name),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val ticketModeStr = event.optString("ticket_mode")
        val updated = watchConfigService.updateConfig(guild.id) { cur ->
            cur.copy(
                aiEnabled = event.getOption("enabled")?.asBoolean ?: cur.aiEnabled,
                aiSensitivity = event.getOption("sensitivity")?.asDouble ?: cur.aiSensitivity,
                aiMaxDeltaPerEval = event.getOption("max_delta")?.asDouble ?: cur.aiMaxDeltaPerEval,
                aiAutoTicketMode = if (ticketModeStr != null) AiAutoTicketMode.fromString(ticketModeStr) else cur.aiAutoTicketMode,
            )
        }
        replyEph(
            event,
            "AI判定設定を更新しました",
            "- AI自動判定: **${if (updated.aiEnabled) "ON" else "OFF"}**\n" +
                "- 感度倍率: **${updated.aiSensitivity}x** | 1回上限: **${updated.aiMaxDeltaPerEval}%**\n" +
                "- チケット提案モード: **`${updated.aiAutoTicketMode.name}`**",
            Color(0x2E, 0xCC, 0x71),
        )
    }
}

private class WatchConfigMentionSub : SlashCommand() {
    init {
        name = "mention"
        help = "Watchシステムの公開メッセージごとに付与するメンション（@everyone / @here / @ロール等）を設定・確認します。"
        subcommandGroup = configGroup()
        val typeOpt = OptionData(OptionType.STRING, "message_type", "設定対象のメッセージ種別（省略時は一覧表示）", false)
            .addChoice("すべての公開メッセージを一括設定 (ALL)", "ALL")
        WatchMessageType.entries.forEach { t ->
            typeOpt.addChoice("${t.displayName} (${t.key})", t.key)
        }
        options = listOf(
            typeOpt,
            OptionData(OptionType.STRING, "preset", "定型メンション（NONE で解除）", false)
                .addChoice("なし / 解除 (NONE)", "NONE")
                .addChoice("@everyone", "@everyone")
                .addChoice("@here", "@here"),
            OptionData(OptionType.ROLE, "role", "メンションするロール（@ロール）", false),
            OptionData(OptionType.ROLE, "role2", "追加でメンションするロール2（任意）", false),
            OptionData(OptionType.USER, "user", "メンションするユーザー（任意）", false),
            OptionData(OptionType.STRING, "custom", "自由記述のメンション文字列（例: @here <@&ロールID>）", false),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val typeRaw = event.optString("message_type")?.trim()?.takeIf { it.isNotEmpty() }
        val preset = event.optString("preset")?.trim()?.takeIf { it.isNotEmpty() }
        val role = event.getOption("role")?.asRole
        val role2 = event.getOption("role2")?.asRole
        val user = event.getOption("user")?.asUser
        val custom = event.optString("custom")?.trim()?.takeIf { it.isNotEmpty() }

        val hasModifyArgs = preset != null || role != null || role2 != null || user != null || custom != null
        if (typeRaw == null || !hasModifyArgs) {
            val currentMap = watchConfigService.listMessageMentions(guild.id)
            val body = buildString {
                WatchMessageType.entries.forEach { t ->
                    val m = currentMap[t]
                    val label = if (m != null) "`$m`" else "なし"
                    append("- **${t.displayName}** (`${t.key}`): $label\n")
                }
                append("\n-# 例: `/watch config mention message_type:report_vote_start preset:@here role:@モデレーター`")
                append("\n-# 解除: `/watch config mention message_type:report_vote_start preset:NONE`")
            }.trim()
            replyEph(event, "🔔 Watch公開メッセージのメンション設定一覧", body, Color(0x36, 0xB8, 0xFA))
            return
        }

        val mentionValue: String? = if (preset.equals("NONE", ignoreCase = true) && role == null && role2 == null && user == null && custom == null) {
            null
        } else {
            buildList {
                if (preset != null && !preset.equals("NONE", ignoreCase = true)) add(preset)
                if (role != null) add(role.asMention)
                if (role2 != null) add(role2.asMention)
                if (user != null) add(user.asMention)
                if (custom != null) add(custom)
            }.distinct().joinToString(" ").trim().takeIf { it.isNotEmpty() }
        }

        val targetsToUpdate = if (typeRaw.equals("ALL", ignoreCase = true)) {
            WatchMessageType.entries
        } else {
            val single = WatchMessageType.fromKey(typeRaw)
            if (single == null) {
                replyEph(event, "入力エラー", "不明なメッセージ種別 `$typeRaw` です。", Color.RED)
                return
            }
            listOf(single)
        }

        targetsToUpdate.forEach { t ->
            watchConfigService.setMessageMention(guild.id, t, mentionValue)
        }

        val scopeLabel = if (typeRaw.equals("ALL", ignoreCase = true)) {
            "すべての公開メッセージ（${targetsToUpdate.size}種）"
        } else {
            "**${targetsToUpdate.first().displayName}** (`${targetsToUpdate.first().key}`)"
        }
        val valueLabel = if (mentionValue != null) "`$mentionValue`" else "**なし（解除）**"
        replyEph(
            event,
            "🔔 メンション設定を更新しました",
            "- **対象**: $scopeLabel\n- **設定値**: $valueLabel",
            Color(0x2E, 0xCC, 0x71),
        )
    }
}

private class WatchConfigPrefilterSub : SlashCommand() {
    init {
        name = "prefilter"
        help = "AI審査前のプリフィルタ（最小文字数・無視ワードの追加/削除/変更/初期化）を管理します。"
        subcommandGroup = configGroup()
        options = listOf(
            OptionData(OptionType.STRING, "action", "実行する操作（省略時は一覧表示／min_length指定時は最小文字数変更）", false)
                .addChoice("一覧を表示 (list)", "list")
                .addChoice("無視ワードを追加 (add)", "add")
                .addChoice("無視ワードを削除 (remove)", "remove")
                .addChoice("無視ワードを変更 (edit)", "edit")
                .addChoice("最小文字数を変更 (min_length)", "min_length")
                .addChoice("デフォルトに戻す (reset)", "reset"),
            OptionData(OptionType.STRING, "word", "追加・削除・変更前の無視ワード（add/removeはカンマ区切りで複数可）", false),
            OptionData(OptionType.STRING, "new_word", "変更後の無視ワード（action:edit 時に指定）", false),
            OptionData(OptionType.INTEGER, "min_length", "AI審査対象とする最小文字数（1〜10、デフォルト2＝1文字以下のみ無視）", false)
                .setRequiredRange(1, 10),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val wordOpt = event.optString("word")?.trim()?.takeIf { it.isNotEmpty() }
        val newWordOpt = event.optString("new_word")?.trim()?.takeIf { it.isNotEmpty() }
        val minLengthOpt = event.getOption("min_length")?.asInt
        val action = event.optString("action")?.trim()?.lowercase()
            ?: if (minLengthOpt != null && wordOpt == null) "min_length" else "list"

        when (action) {
            "list" -> {
                val cfg = watchConfigService.getPrefilterConfig(guild.id)
                replyEph(event, "🔍 AIプリフィルタ設定", formatPrefilter(cfg), Color(0x36, 0xB8, 0xFA))
            }

            "add" -> {
                if (wordOpt == null) {
                    replyEph(event, "入力エラー", "`word` に追加したい無視ワードを指定してください（カンマ区切りで複数可）。", Color.RED)
                    return
                }
                val toAdd = splitWords(wordOpt)
                if (toAdd.isEmpty()) {
                    replyEph(event, "入力エラー", "有効なワードを指定してください。", Color.RED)
                    return
                }
                val updated = watchConfigService.updatePrefilterConfig(guild.id) { cur ->
                    val existingKeys = cur.ignoreWords.map { it.lowercase() }.toMutableSet()
                    val merged = cur.ignoreWords.toMutableList()
                    toAdd.forEach { w ->
                        if (existingKeys.add(w.lowercase())) {
                            merged += w
                        }
                    }
                    cur.copy(ignoreWords = merged)
                }
                replyEph(
                    event,
                    "✅ プリフィルタ無視ワードを追加しました",
                    "追加: ${toAdd.joinToString(", ") { "`$it`" }}\n\n${formatPrefilter(updated)}",
                    Color(0x2E, 0xCC, 0x71),
                )
            }

            "remove" -> {
                if (wordOpt == null) {
                    replyEph(event, "入力エラー", "`word` に削除したい無視ワードを指定してください（カンマ区切りで複数可）。", Color.RED)
                    return
                }
                val toRemoveKeys = splitWords(wordOpt).map { it.lowercase() }.toSet()
                val before = watchConfigService.getPrefilterConfig(guild.id)
                val removed = before.ignoreWords.filter { it.lowercase() in toRemoveKeys }
                if (removed.isEmpty()) {
                    replyEph(event, "該当なし", "指定されたワードは現在の無視ワード一覧に含まれていません。", Color.ORANGE)
                    return
                }
                val updated = watchConfigService.updatePrefilterConfig(guild.id) { cur ->
                    cur.copy(ignoreWords = cur.ignoreWords.filterNot { it.lowercase() in toRemoveKeys })
                }
                replyEph(
                    event,
                    "🗑️ プリフィルタ無視ワードを削除しました",
                    "削除: ${removed.joinToString(", ") { "`$it`" }}\n\n${formatPrefilter(updated)}",
                    Color(0x2E, 0xCC, 0x71),
                )
            }

            "edit" -> {
                if (wordOpt == null || newWordOpt == null) {
                    replyEph(event, "入力エラー", "変更時は `word`（変更前）と `new_word`（変更後）の両方を指定してください。", Color.RED)
                    return
                }
                val before = watchConfigService.getPrefilterConfig(guild.id)
                val idx = before.ignoreWords.indexOfFirst { it.equals(wordOpt, ignoreCase = true) }
                if (idx < 0) {
                    replyEph(event, "該当なし", "変更前のワード `$wordOpt` が現在の無視ワード一覧に見つかりません。", Color.ORANGE)
                    return
                }
                val updated = watchConfigService.updatePrefilterConfig(guild.id) { cur ->
                    val list = cur.ignoreWords.toMutableList()
                    val pos = list.indexOfFirst { it.equals(wordOpt, ignoreCase = true) }
                    if (pos >= 0) {
                        list[pos] = newWordOpt.take(40)
                    }
                    cur.copy(ignoreWords = list.distinctBy { it.lowercase() })
                }
                replyEph(
                    event,
                    "✏️ プリフィルタ無視ワードを変更しました",
                    "`$wordOpt` → `$newWordOpt`\n\n${formatPrefilter(updated)}",
                    Color(0x2E, 0xCC, 0x71),
                )
            }

            "min_length" -> {
                if (minLengthOpt == null) {
                    replyEph(event, "入力エラー", "`min_length`（1〜10）を指定してください。", Color.RED)
                    return
                }
                val updated = watchConfigService.updatePrefilterConfig(guild.id) { cur ->
                    cur.copy(minLength = minLengthOpt)
                }
                replyEph(
                    event,
                    "✅ プリフィルタ最小文字数を更新しました",
                    formatPrefilter(updated),
                    Color(0x2E, 0xCC, 0x71),
                )
            }

            "reset" -> {
                val defaults = watchConfigService.resetPrefilterConfig(guild.id)
                replyEph(
                    event,
                    "♻️ プリフィルタ設定をデフォルトへ戻しました",
                    formatPrefilter(defaults),
                    Color(0x2E, 0xCC, 0x71),
                )
            }

            else -> replyEph(event, "入力エラー", "不明な操作 `$action` です。", Color.RED)
        }
    }

    private fun splitWords(raw: String): List<String> =
        raw.split(",", "、", "\n")
            .map { it.trim().take(40) }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }

    private fun formatPrefilter(cfg: jp.simplespace.db.WatchPrefilterConfig): String {
        val minDesc = if (cfg.minLength <= 1) "1文字以上すべて審査（文字数スキップなし）" else "${cfg.minLength}文字未満（${cfg.minLength - 1}文字以下）をスキップ"
        val wordsLine = if (cfg.ignoreWords.isEmpty()) {
            "なし"
        } else {
            cfg.ignoreWords.joinToString(", ") { "`$it`" }
        }
        return buildString {
            append("- **最小文字数**: **${cfg.minLength}文字**（$minDesc）\n")
            append("- **記号のみ発言**: 自動スキップ\n")
            append("- **無視ワード（${cfg.ignoreWords.size}件）**:\n$wordsLine")
        }
    }
}

private class WatchConfigVcSub : SlashCommand() {
    init {
        name = "vc"
        help = "VC音声監視（VAD・連続発話まとめ・自動参加/退出）の設定を確認・変更します。"
        subcommandGroup = configGroup()
        options = listOf(
            OptionData(OptionType.BOOLEAN, "enabled", "VC音声監視を有効にするか（デフォルト false）", false),
            OptionData(OptionType.BOOLEAN, "auto_join", "監視対象ユーザーがVCに入ったら自動参加・退出するか（デフォルト false）", false),
            OptionData(OptionType.INTEGER, "min_speech_ms", "AI審査対象とする最小発話時間(ms)（150〜3000、デフォルト 250）", false)
                .setRequiredRange(150, 3000),
            OptionData(OptionType.INTEGER, "silence_flush_ms", "連続発話をまとめる無音待機時間(ms)（1500〜8000、デフォルト 3500）", false)
                .setRequiredRange(1500, 8000),
            OptionData(OptionType.NUMBER, "rms_threshold", "発話検知の音量しきい値 RMS（50〜2000、デフォルト 220）", false)
                .setRequiredRange(50.0, 2000.0),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val enabledOpt = event.getOption("enabled")?.asBoolean
        val autoJoinOpt = event.getOption("auto_join")?.asBoolean
        val minSpeechOpt = event.getOption("min_speech_ms")?.asInt
        val silenceFlushOpt = event.getOption("silence_flush_ms")?.asInt
        val rmsOpt = event.getOption("rms_threshold")?.asDouble

        val hasChange = enabledOpt != null || autoJoinOpt != null || minSpeechOpt != null || silenceFlushOpt != null || rmsOpt != null
        val cfg = if (hasChange) {
            val updated = watchConfigService.updateVcConfig(guild.id) { cur ->
                cur.copy(
                    enabled = enabledOpt ?: cur.enabled,
                    autoJoin = autoJoinOpt ?: cur.autoJoin,
                    minSpeechMs = minSpeechOpt ?: cur.minSpeechMs,
                    silenceFlushMs = silenceFlushOpt ?: cur.silenceFlushMs,
                    rmsThreshold = rmsOpt ?: cur.rmsThreshold,
                )
            }
            if (updated.enabled) {
                jp.simplespace.watch.WatchVoiceMonitor.attachIfEnabled(guild)
                if (updated.autoJoin) {
                    jp.simplespace.watch.WatchVoiceMonitor.autoJoinIfTargetPresent(guild)
                }
            } else {
                jp.simplespace.watch.WatchVoiceMonitor.detach(guild.id, closeIfAutoJoined = true)
            }
            updated
        } else {
            watchConfigService.getVcConfig(guild.id)
        }

        val monitoringNow = jp.simplespace.watch.WatchVoiceMonitor.isMonitoring(guild.id)
        val connectedVc = guild.audioManager.connectedChannel?.name ?: guild.selfMember.voiceState?.channel?.name
        val stats = jp.simplespace.watch.WatchVoiceMonitor.getSessionStats(guild.id)
        val statusLine = if (monitoringNow && connectedVc != null) {
            "🟢 監視稼働中（VC: **$connectedVc**）"
        } else if (monitoringNow) {
            "🟡 接続準備中（受信ハンドラ装着済み）"
        } else {
            "⚫ 待機中（VC未接続またはOFF）"
        }

        val body = buildString {
            append("- **VC音声監視**: **${if (cfg.enabled) "ON" else "OFF"}**（現在: $statusLine）\n")
            append("- **自動参加・自動退出**: **${if (cfg.autoJoin) "ON" else "OFF"}**（OFF時は `/join` で参加中のVCを監視）\n")
            append("- **最小発話時間**: `${cfg.minSpeechMs}ms` | **連続発話まとめ無音待機**: `${cfg.silenceFlushMs}ms`\n")
            append("- **音量しきい値 (RMS)**: `${String.format(Locale.US, "%.0f", cfg.rmsThreshold)}`\n")
            if (stats != null) {
                append("- **現セッション統計**: 受信フレーム `${stats.receivedUserFrames}` / 対象有音 `${stats.receivedTargetVoicedFrames}` / AI審査 `${stats.evaluatedChunks}回` / 短発話スキップ `${stats.droppedShortChunks}回`\n")
            }
            append("-# ※ VC専用モデル・思考量は `/watch ai model task:VC_MODERATION` で個別設定できます。")
        }

        replyEph(
            event,
            if (hasChange) "🎙️ VC音声監視設定を更新しました" else "🎙️ VC音声監視設定",
            body,
            if (hasChange) Color(0x2E, 0xCC, 0x71) else Color(0x36, 0xB8, 0xFA),
        )
    }
}

private class WatchConfigReactionSub : SlashCommand() {
    init {
        name = "reaction"
        help = "違反に該当したメッセージへBotが付けるリアクション絵文字（違反度別）を設定・確認します。"
        subcommandGroup = configGroup()
        options = listOf(
            OptionData(OptionType.BOOLEAN, "enabled", "違反メッセージへの自動リアクションを有効にするか（デフォルト false）", false),
            OptionData(OptionType.STRING, "low_emoji", "軽度違反の絵文字（例: ⚠️ やカスタム絵文字、`none` で無効化）", false),
            OptionData(OptionType.STRING, "medium_emoji", "中度違反の絵文字（例: 🚨 やカスタム絵文字、`none` で無効化）", false),
            OptionData(OptionType.STRING, "high_emoji", "重度違反の絵文字（例: 💀 やカスタム絵文字、`none` で無効化）", false),
            OptionData(OptionType.NUMBER, "medium_threshold", "中度とみなす違反度しきい値（%、デフォルト 6.0）", false)
                .setRequiredRange(0.1, 100.0),
            OptionData(OptionType.NUMBER, "high_threshold", "重度とみなす違反度しきい値（%、デフォルト 13.0）", false)
                .setRequiredRange(0.1, 100.0),
            OptionData(OptionType.BOOLEAN, "reset", "true で絵文字としきい値をデフォルト設定へ戻す", false),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val reset = event.getOption("reset")?.asBoolean ?: false
        if (reset) {
            val defaults = watchConfigService.resetViolationReactionConfig(guild.id)
            replyEph(event, "♻️ 違反リアクション設定をデフォルトへ戻しました", formatConfig(defaults), Color(0x2E, 0xCC, 0x71))
            return
        }

        val enabledOpt = event.getOption("enabled")?.asBoolean
        val lowRaw = event.optString("low_emoji")?.trim()
        val medRaw = event.optString("medium_emoji")?.trim()
        val highRaw = event.optString("high_emoji")?.trim()
        val medThOpt = event.getOption("medium_threshold")?.asDouble?.let { kotlin.math.round(it * 10.0) / 10.0 }
        val highThOpt = event.getOption("high_threshold")?.asDouble?.let { kotlin.math.round(it * 10.0) / 10.0 }

        val hasChange = enabledOpt != null || lowRaw != null || medRaw != null || highRaw != null || medThOpt != null || highThOpt != null
        if (!hasChange) {
            val cur = watchConfigService.getViolationReactionConfig(guild.id)
            replyEph(event, "💬 違反メッセージ リアクション設定", formatConfig(cur), Color(0x36, 0xB8, 0xFA))
            return
        }

        fun parseEmojiOption(label: String, raw: String?): Pair<Boolean, String?>? {
            if (raw == null) return false to null
            if (raw.equals("none", ignoreCase = true) || raw.equals("off", ignoreCase = true) || raw == "なし") {
                return true to null
            }
            val parsed = runCatching { net.dv8tion.jda.api.entities.emoji.Emoji.fromFormatted(raw) }.getOrNull()
            if (parsed == null || parsed.formatted.isBlank()) {
                replyEph(
                    event,
                    "入力エラー",
                    "`$label` に有効な絵文字を指定してください（例: `⚠️`、`:custom:` の場合は `<:name:id>`、`none` で無効化）。",
                    Color.RED,
                )
                return null
            }
            return true to parsed.formatted
        }

        val lowParsed = parseEmojiOption("low_emoji", lowRaw) ?: return
        val medParsed = parseEmojiOption("medium_emoji", medRaw) ?: return
        val highParsed = parseEmojiOption("high_emoji", highRaw) ?: return

        val current = watchConfigService.getViolationReactionConfig(guild.id)
        val nextMedTh = medThOpt ?: current.mediumThreshold
        val nextHighTh = highThOpt ?: current.highThreshold
        if (nextHighTh < nextMedTh) {
            replyEph(
                event,
                "入力エラー",
                "`high_threshold`（${nextHighTh}%）は `medium_threshold`（${nextMedTh}%）以上の値にしてください。",
                Color.RED,
            )
            return
        }

        val updated = watchConfigService.updateViolationReactionConfig(guild.id) { cur ->
            cur.copy(
                enabled = enabledOpt ?: cur.enabled,
                lowEmoji = if (lowParsed.first) lowParsed.second else cur.lowEmoji,
                mediumEmoji = if (medParsed.first) medParsed.second else cur.mediumEmoji,
                highEmoji = if (highParsed.first) highParsed.second else cur.highEmoji,
                mediumThreshold = nextMedTh,
                highThreshold = nextHighTh,
            )
        }

        replyEph(event, "✅ 違反リアクション設定を更新しました", formatConfig(updated), Color(0x2E, 0xCC, 0x71))
    }

    private fun formatConfig(cfg: jp.simplespace.db.WatchViolationReactionConfig): String {
        val state = if (cfg.enabled) "🟢 **ON**" else "⚫ **OFF**"
        val low = cfg.lowEmoji ?: "なし"
        val med = cfg.mediumEmoji ?: "なし"
        val high = cfg.highEmoji ?: "なし"
        return buildString {
            append("- **自動リアクション**: $state\n")
            append("- **軽度違反（〜${String.format(Locale.US, "%.1f", cfg.mediumThreshold)}%未満）**: $low\n")
            append("- **中度違反（${String.format(Locale.US, "%.1f", cfg.mediumThreshold)}%〜${String.format(Locale.US, "%.1f", cfg.highThreshold)}%未満）**: $med\n")
            append("- **重度違反（${String.format(Locale.US, "%.1f", cfg.highThreshold)}%以上）**: $high\n\n")
            append("-# ※ 隠れ監視対象ユーザーのメッセージにはリアクションは付与されません。\n")
            append("-# ※ 例: `/watch config reaction enabled:true low_emoji:⚠️ medium_emoji:🚨 high_emoji:💀`")
        }
    }
}

private class WatchConfigGraveyardSub : SlashCommand() {
    init {
        name = "graveyard"
        help = "処刑アーカイブサイト（Killed by Ohagi）の公開設定を確認・変更します。"
        subcommandGroup = configGroup()
        options = listOf(
            OptionData(OptionType.BOOLEAN, "public", "true で誰でも閲覧可能、false でDiscordログイン済みサーバーメンバー限定（デフォルト false）", false),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val publicOpt = event.getOption("public")?.asBoolean
        val cfg = if (publicOpt != null) {
            watchConfigService.setGraveyardPublic(guild.id, publicOpt)
        } else {
            watchConfigService.getGraveyardConfig(guild.id)
        }

        val stateLabel = if (cfg.isPublic) {
            "🌐 **公開**（ログイン不要で誰でも閲覧可能）"
        } else {
            "🔒 **非公開（サーバーメンバー限定）**（Discord OAuth ログイン必須）"
        }
        val path = "/graveyard/${guild.id}"
        val body = buildString {
            append("- **公開設定**: $stateLabel\n")
            append("- **このサーバーの墓場パス**: `$path`\n\n")
            append("-# 変更: `/watch config graveyard public:true`（公開） / `public:false`（メンバー限定）")
        }
        replyEph(
            event,
            if (publicOpt != null) "🪦 処刑アーカイブ公開設定を更新しました" else "🪦 処刑アーカイブ公開設定",
            body,
            if (publicOpt != null) Color(0x2E, 0xCC, 0x71) else Color(0x36, 0xB8, 0xFA),
        )
    }
}

private class WatchScoreAdjustSub : SlashCommand() {
    init {
        name = "adjust"
        help = "監視対象メンバーの違反度を手動で増減します（管理者用）。"
        subcommandGroup = scoreGroup()
        options = listOf(
            OptionData(OptionType.USER, "user", "対象の監視メンバー", true),
            OptionData(OptionType.NUMBER, "delta", "増減値（例: +10 や -5）", true).setRequiredRange(-100.0, 100.0),
            OptionData(OptionType.STRING, "reason", "調整理由", true),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val targetUser = event.getOption("user")?.asUser ?: return
        val delta = event.getOption("delta")?.asDouble ?: return
        val reason = event.optString("reason")?.trim()?.takeIf { it.isNotEmpty() } ?: "手動調整"

        val target = watchConfigService.getTarget(guild.id, targetUser.id, activeOnly = true)
        if (target == null) {
            replyEph(event, "対象外", "<@${targetUser.id}> は現在の監視対象に登録されていません。", Color.RED)
            return
        }
        if (WatchPermissions.isSelfProtectionBlocked(event.user.id, targetUser.id)) {
            if (watchConfigService.isHiddenTarget(target.id)) {
                replyEph(event, "対象外", "<@${targetUser.id}> は現在の監視対象に登録されていません。", Color.RED)
            } else {
                replyEph(event, "操作できません", "自分自身の違反度は操作できません。", Color.RED)
            }
            return
        }

        event.deferReply(true).queue { hook ->
            OhagiBot.scope.launch {
                val res = WatchOrchestrator.applyScoreChange(
                    guild = guild,
                    target = target,
                    eventType = WatchScoreEventType.MANUAL_ADJUST,
                    delta = delta,
                    category = "MANUAL",
                    reason = reason,
                    actorUserId = event.user.id,
                )
                if (res == null) {
                    hook.editOriginalComponents(
                        simpleTitleAndDescriptionContainer("更新できませんでした", "対象メンバーは現在アクティブな監視状態ではありません。", Color.RED)
                    ).useComponentsV2().queue()
                } else {
                    val (cycle, _) = res
                    val sign = if (delta >= 0) "+" else ""
                    hook.editOriginalComponents(
                        simpleTitleAndDescriptionContainer(
                            "違反度を更新しました",
                            String.format(
                                Locale.US,
                                "<@%s> の違反度を `%s%.1f%%` 調整しました（現在: **%.1f%%**）。\n理由: %s",
                                targetUser.id,
                                sign,
                                delta,
                                cycle.currentScore,
                                reason,
                            ),
                            Color(0x2E, 0xCC, 0x71),
                        )
                    ).setAllowedMentions(emptyList()).useComponentsV2().queue()
                }
            }
        }
    }
}

private class WatchAiRuleAddSub : SlashCommand() {
    init {
        name = "rule-add"
        help = "AI判定用のサーバー固有ルール（NG傾向／許容ルール）を追加します。"
        subcommandGroup = aiGroup()
        options = listOf(
            OptionData(OptionType.STRING, "type", "ルールの種類", true)
                .addChoice("違反ルール (NG傾向)", AiRuleType.VIOLATION.name)
                .addChoice("許容ルール (身内ネタ・セーフ)", AiRuleType.ALLOW.name),
            OptionData(OptionType.STRING, "description", "ルールの内容（自然言語で記述）", true),
            OptionData(OptionType.STRING, "weight", "違反時の重み目安", false)
                .addChoice("軽度 (LOW)", AiWeightHint.LOW.name)
                .addChoice("中度 (MEDIUM)", AiWeightHint.MEDIUM.name)
                .addChoice("重度 (HIGH)", AiWeightHint.HIGH.name),
            OptionData(OptionType.USER, "user", "特定の監視対象専用ルールにする場合に指定", false),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val ruleType = AiRuleType.fromString(event.optString("type"))
        val description = event.optString("description")?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val weight = AiWeightHint.fromString(event.optString("weight"))
        val user = event.getOption("user")?.asUser
        val target = user?.let { watchConfigService.getTarget(guild.id, it.id, activeOnly = false) }
        if (user != null && (target == null || (WatchPermissions.isSelfProtectionBlocked(event.user.id, user.id) && watchConfigService.isHiddenTarget(target.id)))) {
            replyEph(event, "対象外", "<@${user.id}> は監視対象として登録されていません。", Color.RED)
            return
        }
        if (user != null && WatchPermissions.isSelfProtectionBlocked(event.user.id, user.id)) {
            replyEph(event, "操作できません", "自分自身専用のルールは追加できません。", Color.RED)
            return
        }

        val rule = watchAiService.addRule(
            guildId = guild.id,
            targetId = target?.id,
            ruleType = ruleType,
            description = description,
            weightHint = weight,
            createdBy = event.user.id,
        )
        replyEph(
            event,
            "🤖 AI判定ルールを追加しました",
            "- **ルールID**: `#${rule.id}`\n- **種類**: ${rule.ruleType.displayName}（重み: ${rule.weightHint.displayName}）\n- **内容**: ${rule.description}",
            Color(0x2E, 0xCC, 0x71),
        )
    }
}

object WatchAiRuleUi {
    const val SELECT_EDIT_ID = "watch_rule_edit_select"
    const val MODAL_EDIT_PREFIX = "watch_rule_edit_modal:"

    fun buildEditModal(rule: WatchAiRule): Modal {
        val typeMenu = StringSelectMenu.create("rule_type")
            .addOption("違反ルール (NG傾向)", AiRuleType.VIOLATION.name)
            .addOption("許容ルール (身内ネタ・セーフ)", AiRuleType.ALLOW.name)
            .setDefaultValues(rule.ruleType.name)
            .build()

        val weightMenu = StringSelectMenu.create("weight_hint")
            .addOption("軽度 (LOW)", AiWeightHint.LOW.name)
            .addOption("中度 (MEDIUM)", AiWeightHint.MEDIUM.name)
            .addOption("重度 (HIGH)", AiWeightHint.HIGH.name)
            .setDefaultValues(rule.weightHint.name)
            .build()

        val descInput = TextInput.create("description", TextInputStyle.PARAGRAPH)
            .setValue(rule.description.take(1000))
            .setMinLength(1)
            .setMaxLength(1000)
            .setRequired(true)
            .build()

        return Modal.create("$MODAL_EDIT_PREFIX${rule.id}", "AIルール #${rule.id} を編集")
            .addComponents(
                Label.of("ルールの種類", typeMenu),
                Label.of("違反時の重み目安", weightMenu),
                Label.of("ルール内容", "AI判定の基準を自然言語で入力してください", descInput),
            )
            .build()
    }

    fun buildRuleListContainer(rules: List<WatchAiRule>, canEdit: Boolean): Container {
        val desc = if (rules.isEmpty()) {
            "サーバー固有のAI判定ルールはまだ登録されていません。"
        } else {
            buildString {
                rules.forEach { r ->
                    val scope = r.targetId?.let { tid ->
                        watchConfigService.getTargetById(tid)?.let { "<@${it.userId}>専用" } ?: "対象#$tid"
                    } ?: "サーバー共通"
                    val icon = if (r.ruleType == AiRuleType.VIOLATION) "🚫" else "✅"
                    append("- **#${r.id}** $icon [$scope / ${r.weightHint.displayName}] ${r.description}\n")
                }
                if (canEdit) {
                    append("\n-# 下のメニューからルールを選ぶと、そのまま編集フォームが開きます。")
                }
            }.trim()
        }

        val children = mutableListOf<net.dv8tion.jda.api.components.container.ContainerChildComponent>(
            TextDisplay.of("## 🤖 AI判定ルール一覧\n$desc")
        )

        if (canEdit && rules.isNotEmpty()) {
            val options = rules.take(25).map { r ->
                val icon = if (r.ruleType == AiRuleType.VIOLATION) "🚫" else "✅"
                val label = "#${r.id} $icon ${r.description.replace("\n", " ").take(85)}"
                val sub = "${r.ruleType.displayName} / 重み: ${r.weightHint.displayName}"
                SelectOption.of(label.take(100), r.id.toString()).withDescription(sub.take(100))
            }
            val select = StringSelectMenu.create(SELECT_EDIT_ID)
                .setPlaceholder("編集するルールを選択...")
                .addOptions(options)
                .build()
            children += Separator.createInvisible(Separator.Spacing.SMALL)
            children += ActionRow.of(select)
        }

        return Container.of(children).withAccentColor(Color(0x36, 0xB8, 0xFA))
    }
}

private class WatchAiRuleListSub : SlashCommand() {
    init {
        name = "rule-list"
        help = "登録されているAI判定ルール一覧を表示します（管理者はその場で編集可能）。"
        subcommandGroup = aiGroup()
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        val rules = watchAiService.listRulesByGuild(guild.id).filter { r ->
            val tid = r.targetId ?: return@filter true
            val t = watchConfigService.getTargetById(tid) ?: return@filter true
            !(watchConfigService.isHiddenTarget(t.id) && WatchPermissions.isSelfProtectionBlocked(event.user.id, t.userId))
        }
        val canEdit = event.member != null && WatchPermissions.isGuildWatchAdmin(guild, event.member!!)
        val container = WatchAiRuleUi.buildRuleListContainer(rules, canEdit)
        event.replyComponents(container)
            .setAllowedMentions(emptyList())
            .useComponentsV2()
            .setEphemeral(true)
            .queue()
    }
}

private class WatchAiRuleEditSub : SlashCommand() {
    init {
        name = "rule-edit"
        help = "既存のAI判定ルールを編集します（項目を省略すると編集フォームが開きます）。"
        subcommandGroup = aiGroup()
        options = listOf(
            OptionData(OptionType.INTEGER, "rule_id", "編集するルールID（補完候補から選択可）", true)
                .setAutoComplete(true),
            OptionData(OptionType.STRING, "description", "新しいルール内容（省略可）", false),
            OptionData(OptionType.STRING, "type", "新しいルール種類（省略可）", false)
                .addChoice("違反ルール (NG傾向)", AiRuleType.VIOLATION.name)
                .addChoice("許容ルール (身内ネタ・セーフ)", AiRuleType.ALLOW.name),
            OptionData(OptionType.STRING, "weight", "新しい重み目安（省略可）", false)
                .addChoice("軽度 (LOW)", AiWeightHint.LOW.name)
                .addChoice("中度 (MEDIUM)", AiWeightHint.MEDIUM.name)
                .addChoice("重度 (HIGH)", AiWeightHint.HIGH.name),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val ruleId = event.getOption("rule_id")?.asLong ?: return
        val existing = watchAiService.getRuleById(guild.id, ruleId)
        if (existing == null) {
            replyEph(event, "エラー", "AI判定ルール `#${ruleId}` が見つかりません。", Color.RED)
            return
        }

        val target = existing.targetId?.let { watchConfigService.getTargetById(it) }
        if (target != null && WatchPermissions.isSelfProtectionBlocked(event.user.id, target.userId)) {
            if (watchConfigService.isHiddenTarget(target.id)) {
                replyEph(event, "エラー", "AI判定ルール `#${ruleId}` が見つかりません。", Color.RED)
            } else {
                replyEph(event, "操作できません", "監視対象者本人は自分専用のルールを編集できません。", Color.RED)
            }
            return
        }

        val newDesc = event.optString("description")?.trim()?.takeIf { it.isNotEmpty() }
        val newTypeStr = event.optString("type")
        val newWeightStr = event.optString("weight")

        // 変更項目がすべて省略された場合は現在の内容が入った編集モーダルを開く
        if (newDesc == null && newTypeStr == null && newWeightStr == null) {
            event.replyModal(WatchAiRuleUi.buildEditModal(existing)).queue()
            return
        }

        val newType = newTypeStr?.let { AiRuleType.fromString(it) }
        val newWeight = newWeightStr?.let { AiWeightHint.fromString(it) }
        val updated = watchAiService.updateRule(
            guildId = guild.id,
            ruleId = ruleId,
            ruleType = newType,
            description = newDesc,
            weightHint = newWeight,
        )
        if (updated == null) {
            replyEph(event, "エラー", "ルール `#${ruleId}` の更新に失敗しました。", Color.RED)
            return
        }

        replyEph(
            event,
            "✏️ AI判定ルールを更新しました",
            "- **ルールID**: `#${updated.id}`\n" +
                "- **種類**: ${updated.ruleType.displayName}（重み: ${updated.weightHint.displayName}）\n" +
                "- **内容**: ${updated.description}",
            Color(0x2E, 0xCC, 0x71),
        )
    }
}

private class WatchAiRuleRemoveSub : SlashCommand() {
    init {
        name = "rule-remove"
        help = "登録済みのAI判定ルールを削除します。"
        subcommandGroup = aiGroup()
        options = listOf(
            OptionData(OptionType.INTEGER, "rule_id", "削除するルールID（補完候補から選択可）", true)
                .setAutoComplete(true),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val ruleId = event.getOption("rule_id")?.asLong ?: return
        val existing = watchAiService.getRuleById(guild.id, ruleId)
        if (existing == null) {
            replyEph(event, "エラー", "AI判定ルール `#${ruleId}` が見つかりません。", Color.RED)
            return
        }
        val target = existing.targetId?.let { watchConfigService.getTargetById(it) }
        if (target != null && WatchPermissions.isSelfProtectionBlocked(event.user.id, target.userId)) {
            if (watchConfigService.isHiddenTarget(target.id)) {
                replyEph(event, "エラー", "AI判定ルール `#${ruleId}` が見つかりません。", Color.RED)
            } else {
                replyEph(event, "操作できません", "監視対象者本人は自分専用のルールを削除できません。", Color.RED)
            }
            return
        }
        val removed = watchAiService.removeRule(guild.id, ruleId)
        if (removed) {
            replyEph(event, "ルールを削除しました", "AI判定ルール `#${ruleId}` を削除しました。", Color.ORANGE)
        } else {
            replyEph(event, "エラー", "AI判定ルール `#${ruleId}` が見つかりません。", Color.RED)
        }
    }
}

private class WatchAiFeedbackSub : SlashCommand() {
    init {
        name = "feedback"
        help = "過去のAI判定に対するフィードバックを登録し、以降の判定精度をチューニングします。"
        subcommandGroup = aiGroup()
        options = listOf(
            OptionData(OptionType.STRING, "verdict", "判定の評価", true)
                .addChoice("過剰判定 / 誤爆 (FALSE_POSITIVE)", AiFeedbackVerdict.FALSE_POSITIVE.name)
                .addChoice("甘すぎた (UNDERESTIMATED)", AiFeedbackVerdict.UNDERESTIMATED.name)
                .addChoice("見逃し (MISSED)", AiFeedbackVerdict.MISSED.name)
                .addChoice("適正判定 (CORRECT)", AiFeedbackVerdict.CORRECT.name),
            OptionData(OptionType.NUMBER, "expected_delta", "望ましかったスコア増分（0〜25）", true).setRequiredRange(0.0, 25.0),
            OptionData(OptionType.INTEGER, "event_id", "違反ログのイベントID（#番号）", false),
            OptionData(OptionType.STRING, "message_id", "見逃し対象のメッセージIDまたはメッセージリンク（自動取得・再審査）", false),
            OptionData(OptionType.STRING, "message_text", "見逃し等の場合の発言テキスト（event_id・message_id未指定時に必須）", false),
            OptionData(OptionType.USER, "user", "対象メンバー（event_id・message_id未指定時に任意指定）", false),
            OptionData(OptionType.STRING, "note", "なぜその評価になるかの補足説明（AI学習に有効）", false),
            OptionData(OptionType.BOOLEAN, "apply_diff", "event_id指定時、元スコアとの差分を現在違反度にも補正反映するか", false),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val verdict = AiFeedbackVerdict.fromString(event.optString("verdict"))
        val expectedDelta = event.getOption("expected_delta")?.asDouble ?: return
        val eventId = event.getOption("event_id")?.asLong
        val messageIdInput = event.optString("message_id")?.trim()?.takeIf { it.isNotEmpty() }
        val manualText = event.optString("message_text")?.trim()?.takeIf { it.isNotEmpty() }
        val optUser = event.getOption("user")?.asUser
        val note = event.optString("note")?.trim()?.takeIf { it.isNotEmpty() }
        val applyDiff = event.getOption("apply_diff")?.asBoolean ?: false

        val sourceEvent = eventId?.let { watchCycleService.getEventById(it) }
        if (eventId != null && (sourceEvent == null || sourceEvent.guildId != guild.id)) {
            replyEph(event, "エラー", "イベント `#${eventId}` が見つかりません。", Color.RED)
            return
        }

        if (sourceEvent == null && messageIdInput == null && manualText == null) {
            replyEph(event, "入力エラー", "`event_id`、`message_id`、または `message_text` のいずれかを指定してください。", Color.RED)
            return
        }

        val preferredChannel = event.channel as? net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel

        event.deferReply(true).queue { hook ->
            OhagiBot.scope.launch {
                val resolvedMessage = messageIdInput?.let {
                    WatchOrchestrator.resolveMessageByIdOrLink(guild, it, preferredChannel)
                }
                if (messageIdInput != null && resolvedMessage == null) {
                    hook.editOriginalComponents(
                        simpleTitleAndDescriptionContainer(
                            "エラー",
                            "指定されたメッセージ（`$messageIdInput`）が見つかりませんでした。同じサーバー内のメッセージIDまたはメッセージリンクを指定してください。",
                            Color.RED,
                        )
                    ).useComponentsV2().queue()
                    return@launch
                }

                val targetId = sourceEvent?.targetId
                    ?: optUser?.let { watchConfigService.getTarget(guild.id, it.id, activeOnly = false)?.id }
                    ?: resolvedMessage?.let { watchConfigService.getTarget(guild.id, it.author.id, activeOnly = false)?.id }
                val target = targetId?.let { watchConfigService.getTargetById(it) }
                if (target != null && WatchPermissions.isSelfProtectionBlocked(event.user.id, target.userId)) {
                    hook.editOriginalComponents(
                        simpleTitleAndDescriptionContainer(
                            "操作できません",
                            "自分自身に関する判定に対してフィードバックを登録することはできません。",
                            Color.RED,
                        )
                    ).useComponentsV2().queue()
                    return@launch
                }

                val resolvedMsgText = resolvedMessage?.let { msg ->
                    buildString {
                        val content = msg.contentDisplay.trim()
                        if (content.isNotBlank()) append(content)
                        if (msg.attachments.isNotEmpty()) {
                            if (isNotEmpty()) append(" ")
                            append(msg.attachments.joinToString(" ") { "[添付: ${it.fileName}]" })
                        }
                    }.trim().ifBlank { "(添付/メディアメッセージ)" }
                }
                val messageContent = sourceEvent?.sourceMessageExcerpt ?: resolvedMsgText ?: manualText
                if (messageContent.isNullOrBlank()) {
                    hook.editOriginalComponents(
                        simpleTitleAndDescriptionContainer(
                            "入力エラー",
                            "`event_id`、`message_id`、または `message_text` のいずれかを指定してください。",
                            Color.RED,
                        )
                    ).useComponentsV2().queue()
                    return@launch
                }
                val originalDelta = sourceEvent?.delta ?: 0.0
                val validationError = watchAiService.validateFeedbackSubmission(
                    guildId = guild.id,
                    reviewerUserId = event.user.id,
                    scoreEventId = sourceEvent?.id,
                    messageContent = messageContent,
                    note = note,
                    isBotOwner = WatchPermissions.isBotOwner(event.user.id),
                )
                if (validationError != null) {
                    hook.editOriginalComponents(
                        simpleTitleAndDescriptionContainer("登録できません", validationError, Color.RED)
                    ).useComponentsV2().queue()
                    return@launch
                }

                val fb = watchAiService.addFeedback(
                    guildId = guild.id,
                    targetId = targetId,
                    scoreEventId = sourceEvent?.id,
                    messageContent = messageContent,
                    contextExcerpt = null,
                    originalDelta = originalDelta,
                    expectedDelta = expectedDelta,
                    verdict = verdict,
                    note = note,
                    reviewerUserId = event.user.id,
                )

                var diffNote = ""
                var appliedDiff: Double? = null
                if (applyDiff && target != null && sourceEvent != null) {
                    val diff = expectedDelta - originalDelta
                    if (diff != 0.0) {
                        appliedDiff = diff
                        WatchOrchestrator.applyScoreChange(
                            guild = guild,
                            target = target,
                            eventType = WatchScoreEventType.MANUAL_ADJUST,
                            delta = diff,
                            category = "FEEDBACK_CORRECTION",
                            reason = "フィードバック #${fb.id} に基づくスコア補正",
                            actorUserId = event.user.id,
                        )
                        val sign = if (diff >= 0) "+" else ""
                        diffNote = String.format(Locale.US, "\n- 現在違反度にも `%s%.1f%%` 補正反映しました。", sign, diff)
                    }
                }
                var reevalNote = ""
                var reevalSummary: String? = null
                if (verdict == AiFeedbackVerdict.MISSED && sourceEvent == null && target != null) {
                    val reeval = WatchOrchestrator.reevaluateMissedFeedback(
                        guild = guild,
                        target = target,
                        feedback = fb,
                        rawInputText = messageContent,
                        resolvedMessage = resolvedMessage,
                        preferredChannel = preferredChannel,
                    )
                    reevalSummary = reeval.summaryJa
                    reevalNote = "\n- 🔄 **見逃し再審査**: ${reeval.summaryJa}"
                }
                WatchOrchestrator.notifyFeedbackAudit(
                    guild = guild,
                    target = target,
                    feedback = fb,
                    diffApplied = appliedDiff,
                    reevalSummary = reevalSummary,
                )
                val msgLinkNote = resolvedMessage?.let { "\n- **対象メッセージ**: ${it.jumpUrl}" }.orEmpty()
                hook.editOriginalComponents(
                    simpleTitleAndDescriptionContainer(
                        "🧠 AIフィードバックを登録しました",
                        "フィードバック **`#${fb.id}`** を保存しました。以降のAI推論時に Few-shot 事例として自動参照されます。" +
                            msgLinkNote +
                            "\n- **評価**: ${verdict.displayName}（元 `$originalDelta` → 望ましい値 `$expectedDelta`）" +
                            diffNote +
                            reevalNote,
                        Color(0x2E, 0xCC, 0x71),
                    )
                ).useComponentsV2().queue()
            }
        }
    }
}

private class WatchAiFeedbackListSub : SlashCommand() {
    init {
        name = "feedback-list"
        help = "登録済みのAIフィードバック一覧（登録者・内容含む）を確認します。"
        subcommandGroup = aiGroup()
        options = listOf(
            OptionData(OptionType.USER, "user", "対象メンバーで絞り込み（省略時はサーバー全体）", false),
            OptionData(OptionType.INTEGER, "limit", "表示件数（1〜20、既定12）", false).setRequiredRange(1, 20),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val optUser = event.getOption("user")?.asUser
        val limit = (event.getOption("limit")?.asInt ?: 12).coerceIn(1, 20)
        val target = optUser?.let { watchConfigService.getTarget(guild.id, it.id, activeOnly = false) }
        if (optUser != null && target == null) {
            replyEph(event, "該当なし", "<@${optUser.id}> の監視データが見つかりません。", Color.ORANGE)
            return
        }
        val list = watchAiService.listFeedbacks(guild.id, target?.id, limit)
        if (list.isEmpty()) {
            replyEph(event, "🧠 AIフィードバック一覧", "登録されているフィードバックはありません。", Color.GRAY)
            return
        }
        val body = buildString {
            list.forEach { fb ->
                val targetLabel = fb.targetId?.let { tid ->
                    watchConfigService.getTargetById(tid)?.let { "<@${it.userId}>" } ?: "target#$tid"
                } ?: "全体"
                val evLabel = fb.scoreEventId?.let { " / ev:#$it" }.orEmpty()
                val ts = "<t:${fb.createdAt / 1000}:R>"
                append(
                    String.format(
                        Locale.US,
                        "**`#%d`** [%s] %s%s (%s) by <@%s>\n",
                        fb.id,
                        fb.verdict.name,
                        targetLabel,
                        evLabel,
                        ts,
                        fb.reviewerUserId,
                    )
                )
                append(
                    String.format(
                        Locale.US,
                        "- スコア: `%.1f` → `%.1f` / 発言: 「%s」\n",
                        fb.originalDelta,
                        fb.expectedDelta,
                        fb.messageContent.replace("\n", " ").take(80),
                    )
                )
                fb.note?.takeIf { it.isNotBlank() }?.let {
                    append("- 補足: ${it.replace("\n", " ").take(80)}\n")
                }
            }
            append("\n-# 不要・不正なフィードバックは `/watch ai feedback-remove feedback_id:<番号>` で削除できます。")
        }
        event.replyComponents(
            simpleTitleAndDescriptionContainer("🧠 AIフィードバック一覧（最新 ${list.size} 件）", body.take(3900), Color(0x34, 0x98, 0xDB))
        ).useComponentsV2().setAllowedMentions(emptyList()).setEphemeral(true).queue()
    }
}

private class WatchAiFeedbackRemoveSub : SlashCommand() {
    init {
        name = "feedback-remove"
        help = "指定IDのAIフィードバックを削除します。"
        subcommandGroup = aiGroup()
        options = listOf(
            OptionData(OptionType.INTEGER, "feedback_id", "削除するフィードバックID（#番号）", true),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val feedbackId = event.getOption("feedback_id")?.asLong ?: return
        val existing = watchAiService.getFeedbackById(guild.id, feedbackId)
        if (existing == null) {
            replyEph(event, "エラー", "フィードバック `#${feedbackId}` が見つかりません。", Color.RED)
            return
        }
        val target = existing.targetId?.let { watchConfigService.getTargetById(it) }
        if (target != null && WatchPermissions.isSelfProtectionBlocked(event.user.id, target.userId)) {
            replyEph(event, "操作できません", "自分自身に関するフィードバックは削除できません。", Color.RED)
            return
        }
        val removed = watchAiService.removeFeedback(guild.id, feedbackId)
        if (removed) {
            replyEph(event, "🗑️ フィードバックを削除しました", "AIフィードバック **`#${feedbackId}`** を削除しました。", Color(0x2E, 0xCC, 0x71))
        } else {
            replyEph(event, "エラー", "フィードバック `#${feedbackId}` の削除に失敗しました。", Color.RED)
        }
    }
}

private class WatchAiFeedbackClearSub : SlashCommand() {
    init {
        name = "feedback-clear"
        help = "登録済みのAIフィードバックを一括削除（リセット）します。"
        subcommandGroup = aiGroup()
        options = listOf(
            OptionData(OptionType.USER, "user", "対象メンバー（省略時はサーバー全体のフィードバックを全削除）", false),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val optUser = event.getOption("user")?.asUser
        val target = optUser?.let { watchConfigService.getTarget(guild.id, it.id, activeOnly = false) }
        if (optUser != null && target == null) {
            replyEph(event, "該当なし", "<@${optUser.id}> の監視データが見つかりません。", Color.ORANGE)
            return
        }
        if (target != null && WatchPermissions.isSelfProtectionBlocked(event.user.id, target.userId)) {
            replyEph(event, "操作できません", "自分自身に関するフィードバックは削除できません。", Color.RED)
            return
        }
        val deleted = watchAiService.clearFeedbacks(guild.id, target?.id)
        val scopeLabel = target?.let { "<@${it.userId}> 向け" } ?: "サーバー全体"
        replyEph(
            event,
            "🧹 AIフィードバックをリセットしました",
            "${scopeLabel}のAIフィードバックを **`${deleted}件`** 削除しました。",
            Color(0x2E, 0xCC, 0x71),
        )
    }
}

private class WatchAiModelSub : SlashCommand() {
    init {
        name = "model"
        help = "AI機能ごと（通常監視判定／異議申し立て審査）のモデルと思考量を確認・設定します。"
        subcommandGroup = aiGroup()
        val taskOpt = OptionData(OptionType.STRING, "task", "設定するAI機能（省略時は現在の設定一覧を表示）", false)
        AiTaskType.entries.forEach { taskOpt.addChoice("${it.displayName} (${it.configKey})", it.name) }

        val thinkingOpt = OptionData(OptionType.STRING, "thinking", "思考量（DEFAULTで環境変数/既定値へ戻す）", false)
            .addChoice("デフォルトに戻す (DEFAULT)", "DEFAULT")
        GeminiClientSettings.ALLOWED_THINKING_LEVELS.forEach { level ->
            thinkingOpt.addChoice(level, level)
        }

        options = listOf(
            taskOpt,
            OptionData(OptionType.STRING, "model", "モデル名（defaultでapplication.yaml/環境変数の既定値へ戻す）", false)
                .setAutoComplete(true),
            thinkingOpt,
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val taskStr = event.optString("task")
        val rawModel = event.optString("model")?.trim()?.takeIf { it.isNotEmpty() }
        val rawThinking = event.optString("thinking")?.trim()?.takeIf { it.isNotEmpty() }

        if (taskStr == null || (rawModel == null && rawThinking == null)) {
            val taskConfigs = watchAiService.listTaskConfigsByGuild(guild.id)
            val desc = buildString {
                AiTaskType.entries.forEach { task ->
                    val dbCfg = taskConfigs[task]
                    val runtime = OhagiBot.aiModerationClient?.resolveTaskConfig(task, dbCfg?.modelName, dbCfg?.thinkingLevel)
                    val modelVal = runtime?.model ?: (dbCfg?.modelName ?: GeminiClientSettings.DEFAULT_MODEL)
                    val thinkVal = runtime?.thinkingLevel ?: (dbCfg?.thinkingLevel ?: task.defaultThinkingLevel)
                    val maxTok = runtime?.maxOutputTokens ?: task.defaultMaxOutputTokens
                    val modelSrc = if (dbCfg?.modelName != null) "サーバー設定" else "デフォルト/環境変数"
                    val thinkSrc = if (dbCfg?.thinkingLevel != null) "サーバー設定" else "デフォルト/環境変数"
                    append("### ${task.displayName} (`${task.configKey}`)\n")
                    append("- **モデル**: `$modelVal`（$modelSrc）\n")
                    append("- **思考量**: `$thinkVal`（$thinkSrc） | 最大出力トークン: `$maxTok`\n\n")
                }
                append("-# 設定を変更するには `/watch ai model task:... model:... thinking:...` を実行してください。")
            }.trim()
            replyEph(event, "🤖 AI 機能別モデル・思考量設定", desc, Color(0x36, 0xB8, 0xFA))
            return
        }

        val task = AiTaskType.fromString(taskStr)
        if (task == null) {
            replyEph(event, "入力エラー", "無効な機能名です。", Color.RED)
            return
        }

        val updateModel = rawModel != null
        val resolvedModel = when {
            rawModel == null -> null
            rawModel.equals("default", ignoreCase = true) || rawModel.equals("reset", ignoreCase = true) -> null
            else -> rawModel.take(128)
        }

        val updateThinking = rawThinking != null
        val resolvedThinking = when {
            rawThinking == null -> null
            rawThinking.equals("DEFAULT", ignoreCase = true) || rawThinking.equals("RESET", ignoreCase = true) -> null
            rawThinking.uppercase() in GeminiClientSettings.ALLOWED_THINKING_LEVELS -> rawThinking.uppercase()
            else -> {
                replyEph(
                    event,
                    "入力エラー",
                    "思考量には ${GeminiClientSettings.ALLOWED_THINKING_LEVELS.joinToString(", ")} または `DEFAULT` を指定してください。",
                    Color.RED,
                )
                return
            }
        }

        val saved = watchAiService.upsertTaskConfig(
            guildId = guild.id,
            taskType = task,
            modelName = resolvedModel,
            thinkingLevel = resolvedThinking,
            updateModel = updateModel,
            updateThinking = updateThinking,
        )
        val runtime = OhagiBot.aiModerationClient?.resolveTaskConfig(task, saved.modelName, saved.thinkingLevel)
        val effModel = runtime?.model ?: (saved.modelName ?: GeminiClientSettings.DEFAULT_MODEL)
        val effThink = runtime?.thinkingLevel ?: (saved.thinkingLevel ?: task.defaultThinkingLevel)

        replyEph(
            event,
            "🤖 ${task.displayName} の AI 設定を更新しました",
            "- **実効モデル**: `$effModel`" + (if (saved.modelName == null) "（デフォルト参照）" else "") + "\n" +
                "- **実効思考量**: `$effThink`" + (if (saved.thinkingLevel == null) "（デフォルト参照）" else ""),
            Color(0x2E, 0xCC, 0x71),
        )
    }
}

private class WatchUnbanSub : SlashCommand() {
    init {
        name = "unban"
        help = "BANされた監視対象メンバーのBANを解除し、1回限り招待リンクをDM送信します。"
        options = listOf(
            OptionData(OptionType.STRING, "user_id", "BAN解除するユーザーID（補完候補から選択可）", true)
                .setAutoComplete(true),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val raw = event.optString("user_id")?.trim() ?: return
        val userId = raw.replace(Regex("[^0-9]"), "")
        if (userId.isEmpty()) {
            replyEph(event, "入力エラー", "有効なユーザーIDを指定してください。", Color.RED)
            return
        }

        event.deferReply(true).queue { hook ->
            OhagiBot.scope.launch {
                val res = RoleRestoreService.unbanAndInvite(guild, userId)
                hook.editOriginalComponents(
                    simpleTitleAndDescriptionContainer(
                        if (res.success) "🔓 BAN解除＆再招待完了" else "エラー",
                        res.message,
                        if (res.success) Color(0x2E, 0xCC, 0x71) else Color.RED,
                    )
                ).setAllowedMentions(emptyList()).useComponentsV2().queue()
            }
        }
    }
}

private class WatchCancelBanSub : SlashCommand() {
    init {
        name = "cancel-ban"
        help = "遺言待機中（PENDING_BAN）の処刑をキャンセルして通常監視へ戻します。"
        options = listOf(
            OptionData(OptionType.USER, "user", "処刑をキャンセルする監視対象メンバー", true),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val user = event.getOption("user")?.asUser ?: return
        if (WatchPermissions.isSelfProtectionBlocked(event.user.id, user.id)) {
            replyEph(event, "操作できません", "監視対象者本人は自分の処刑をキャンセルできません。", Color.RED)
            return
        }
        val target = watchConfigService.getTarget(guild.id, user.id, activeOnly = true)
        if (target == null) {
            replyEph(event, "対象外", "<@${user.id}> は監視対象ではありません。", Color.RED)
            return
        }

        event.deferReply(true).queue { hook ->
            OhagiBot.scope.launch {
                val cancelled = WatchOrchestrator.cancelPendingBan(guild, target)
                val (title, desc, color) = if (cancelled) {
                    Triple("処刑をキャンセルしました", "<@${user.id}> の遺言待機BANを中止しました。", Color.ORANGE)
                } else {
                    Triple("キャンセルできません", "<@${user.id}> は現在遺言待機状態ではありません。", Color.RED)
                }
                hook.editOriginalComponents(simpleTitleAndDescriptionContainer(title, desc, color))
                    .setAllowedMentions(emptyList()).useComponentsV2().queue()
            }
        }
    }
}

private class WatchRefreshSub : SlashCommand() {
    init {
        name = "refresh"
        help = "専用チャンネルのステータスカードを削除し、チャンネル最下部へ最新状態で再配置します。"
        options = listOf(
            OptionData(OptionType.USER, "user", "特定の監視対象のみ再配置する場合に指定（省略時は全アクティブ対象）", false),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val optUser = event.getOption("user")?.asUser
        val targets = if (optUser != null) {
            val t = watchConfigService.getTarget(guild.id, optUser.id, activeOnly = true)
            if (t == null || (watchConfigService.isHiddenTarget(t.id) && WatchPermissions.isSelfProtectionBlocked(event.user.id, t.userId))) {
                replyEph(event, "対象外", "<@${optUser.id}> は現在の監視対象に登録されていません。", Color.RED)
                return
            }
            listOf(t)
        } else {
            watchConfigService.listTargets(guild.id, activeOnly = true)
                .filterNot { watchConfigService.isHiddenTarget(it.id) }
        }

        if (targets.isEmpty()) {
            replyEph(event, "対象なし", "再配置できるアクティブな監視対象がいません。", Color.GRAY)
            return
        }

        event.deferReply(true).queue { hook ->
            OhagiBot.scope.launch {
                var refreshed = 0
                val skipped = mutableListOf<String>()
                for (t in targets) {
                    val ok = WatchOrchestrator.repositionTargetBoard(guild, t)
                    if (ok) refreshed++ else skipped += "<@${t.userId}>"
                }
                val desc = buildString {
                    append("**${refreshed}件** のステータスカードをチャンネル最下部へ再配置しました。")
                    if (skipped.isNotEmpty()) {
                        append("\n-# スキップ（BAN済み／チャンネル未設定等）: ${skipped.joinToString(", ")}")
                    }
                }
                hook.editOriginalComponents(
                    simpleTitleAndDescriptionContainer("🔄 ステータスカードを再配置しました", desc, Color(0x2E, 0xCC, 0x71))
                ).setAllowedMentions(emptyList()).useComponentsV2().queue()
            }
        }
    }
}

private class WatchRoleCounterSetSub : SlashCommand() {
    init {
        name = "set"
        help = "BAN再参加時にロール名の数値を自動カウントアップする設定を登録します（例: sasalive 9期生 → 10期生）。"
        subcommandGroup = roleCounterGroup()
        options = listOf(
            OptionData(OptionType.USER, "user", "対象の監視メンバー", true),
            OptionData(OptionType.ROLE, "role", "名称を自動更新するロール", true),
            OptionData(OptionType.STRING, "template", "ロール名テンプレート（{n}が数値に置換。省略時は現在のロール名から自動推定）", false),
            OptionData(OptionType.INTEGER, "current_number", "現在の数値（省略時は現在のロール名から自動推定）", false),
            OptionData(OptionType.INTEGER, "step", "1回のBAN再参加ごとの増加量（デフォルト: 1）", false)
                .setRequiredRange(1, 100),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val targetUser = event.getOption("user")?.asUser ?: return
        val role = event.getOption("role")?.asRole ?: return
        val target = watchConfigService.getTarget(guild.id, targetUser.id, activeOnly = false)
        if (target == null || (watchConfigService.isHiddenTarget(target.id) && WatchPermissions.isSelfProtectionBlocked(event.user.id, target.userId))) {
            replyEph(event, "対象外", "<@${targetUser.id}> は監視対象として登録されていません。先に `/watch target add` を実行してください。", Color.RED)
            return
        }
        if (WatchPermissions.isSelfProtectionBlocked(event.user.id, target.userId)) {
            replyEph(event, "操作できません", "自分自身のロール名自動更新設定は変更できません。", Color.RED)
            return
        }

        val inferred = WatchRoleCounter.inferFromRoleName(role.name)
        val template = event.optString("template")?.trim()?.takeIf { it.isNotEmpty() } ?: inferred?.first
        val currentNum = event.getOption("current_number")?.asInt ?: inferred?.second
        val step = event.getOption("step")?.asInt ?: 1

        if (template == null || currentNum == null) {
            replyEph(
                event,
                "自動推定できませんでした",
                "ロール名 `${role.name}` に数値が含まれていないため自動推定できませんでした。\n" +
                    "`template`（例: `sasalive {n}期生`）と `current_number`（例: `9`）を指定して実行してください。",
                Color.RED,
            )
            return
        }
        if (!template.contains(WatchRoleCounter.PLACEHOLDER)) {
            replyEph(
                event,
                "入力エラー",
                "`template` には数値の埋め込み箇所として `${WatchRoleCounter.PLACEHOLDER}` を含めてください（例: `sasalive {n}期生`）。",
                Color.RED,
            )
            return
        }

        val saved = watchConfigService.upsertRoleCounter(
            guildId = guild.id,
            targetId = target.id,
            roleId = role.id,
            nameTemplate = template,
            currentNumber = currentNum,
            step = step,
        )

        val warnings = mutableListOf<String>()
        if (!guild.selfMember.hasPermission(net.dv8tion.jda.api.Permission.MANAGE_ROLES)) {
            warnings += "Botに `ロールの管理 (MANAGE_ROLES)` 権限がありません。"
        }
        if (!guild.selfMember.canInteract(role)) {
            warnings += "対象ロール（${role.asMention}）がBotのロールより上位にあるため名前を変更できません。Botのロール順位を上げてください。"
        }

        val desc = buildString {
            append("<@${targetUser.id}> がBANされ再参加するたびに ${role.asMention} のロール名を自動更新します。\n\n")
            append("- **テンプレート**: `${saved.nameTemplate}`\n")
            append("- **現在値**: `${saved.currentNumber}`（現在名イメージ: `${saved.renderName(saved.currentNumber)}`）\n")
            append("- **次回再参加時**: **`${saved.renderName(saved.nextNumber())}`**（+${saved.step}）")
            if (warnings.isNotEmpty()) {
                append("\n\n⚠️ **注意**:\n${warnings.joinToString("\n")}")
            }
        }
        replyEph(event, "🏷️ ロール名自動更新を設定しました", desc, Color(0x2E, 0xCC, 0x71))
    }
}

private class WatchRoleCounterListSub : SlashCommand() {
    init {
        name = "list"
        help = "登録されているBAN再参加時ロール名自動更新の一覧を表示します。"
        subcommandGroup = roleCounterGroup()
        options = listOf(
            OptionData(OptionType.USER, "user", "特定の監視対象で絞り込む場合に指定", false),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        val optUser = event.getOption("user")?.asUser
        val counters = (if (optUser != null) {
            val target = watchConfigService.getTarget(guild.id, optUser.id, activeOnly = false)
            if (target == null) emptyList() else watchConfigService.listRoleCountersByTarget(target.id)
        } else {
            watchConfigService.listRoleCountersByGuild(guild.id)
        }).filter { c ->
            val t = watchConfigService.getTargetById(c.targetId) ?: return@filter true
            !(watchConfigService.isHiddenTarget(t.id) && WatchPermissions.isSelfProtectionBlocked(event.user.id, t.userId))
        }

        val desc = if (counters.isEmpty()) {
            "登録されているロール名自動更新設定はありません。"
        } else {
            buildString {
                counters.forEach { c ->
                    val target = watchConfigService.getTargetById(c.targetId)
                    append(
                        "- 対象: <@${target?.userId ?: "不明"}> | ロール: <@&${c.roleId}>\n" +
                            "  テンプレート: `${c.nameTemplate}` | 現在: `${c.currentNumber}` → 次回: **`${c.renderName(c.nextNumber())}`**\n"
                    )
                }
            }.trim()
        }
        replyEph(event, "🏷️ ロール名自動更新一覧", desc, Color(0x36, 0xB8, 0xFA))
    }
}

private class WatchRoleCounterRemoveSub : SlashCommand() {
    init {
        name = "remove"
        help = "BAN再参加時のロール名自動更新設定を解除します。"
        subcommandGroup = roleCounterGroup()
        options = listOf(
            OptionData(OptionType.USER, "user", "対象の監視メンバー", true),
            OptionData(OptionType.ROLE, "role", "解除するロール", true),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (!WatchPermissions.ensureFeatureEnabledOrReply(event, guild)) return
        guild!!
        if (!WatchPermissions.ensureAdminOrReply(event, guild, event.member)) return

        val targetUser = event.getOption("user")?.asUser ?: return
        val role = event.getOption("role")?.asRole ?: return
        val target = watchConfigService.getTarget(guild.id, targetUser.id, activeOnly = false)
        if (target == null || (watchConfigService.isHiddenTarget(target.id) && WatchPermissions.isSelfProtectionBlocked(event.user.id, target.userId))) {
            replyEph(event, "エラー", "<@${targetUser.id}> の監視データが見つかりません。", Color.RED)
            return
        }
        if (WatchPermissions.isSelfProtectionBlocked(event.user.id, target.userId)) {
            replyEph(event, "操作できません", "自分自身のロール名自動更新設定は解除できません。", Color.RED)
            return
        }
        val removed = watchConfigService.removeRoleCounter(target.id, role.id)
        if (removed) {
            replyEph(event, "設定を解除しました", "<@${targetUser.id}> の ${role.asMention} ロール名自動更新を解除しました。", Color.ORANGE)
        } else {
            replyEph(event, "見つかりません", "該当するロール名自動更新設定は登録されていません。", Color.RED)
        }
    }
}

private fun replyEph(event: SlashCommandEvent, title: String, description: String, color: Color) {
    event.replyComponents(simpleTitleAndDescriptionContainer(title, description, color))
        .setAllowedMentions(emptyList())
        .useComponentsV2()
        .setEphemeral(true)
        .queue()
}

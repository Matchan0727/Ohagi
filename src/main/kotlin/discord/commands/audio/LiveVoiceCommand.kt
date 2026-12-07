package jp.simplespace.discord.commands.audio

import com.jagrosh.jdautilities.command.SlashCommand
import com.jagrosh.jdautilities.command.SlashCommandEvent
import jp.simplespace.ai.LiveTalkMode
import jp.simplespace.ai.LiveVoiceChatManager
import jp.simplespace.db.AiTaskType
import jp.simplespace.discord.OhagiBot
import jp.simplespace.discord.utils.simpleTitleAndDescriptionContainer
import jp.simplespace.watch.WatchPermissions
import jp.simplespace.watchAiService
import kotlinx.coroutines.launch
import net.dv8tion.jda.api.Permission
import net.dv8tion.jda.api.entities.channel.ChannelType
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel
import net.dv8tion.jda.api.interactions.InteractionContextType
import net.dv8tion.jda.api.interactions.commands.OptionType
import net.dv8tion.jda.api.interactions.commands.build.OptionData
import java.awt.Color
import java.util.Locale

class LiveVoiceCommand : SlashCommand() {
    init {
        name = "live"
        help = "Gemini 4 Live を使った VC リアルタイムAI会話を操作します。"
        contexts = arrayOf(InteractionContextType.GUILD)
        children = arrayOf(
            LiveJoinSub(),
            LiveStopSub(),
            LiveLeaveSub(),
            LiveVoiceSub(),
            LiveStatusSub(),
            LiveMuteSub(),
            LiveUnmuteSub(),
            LiveConfigSub(),
        )
    }

    override fun execute(event: SlashCommandEvent) {}
}

private class LiveJoinSub : SlashCommand() {
    init {
        name = "join"
        help = "VCに参加して Gemini 4 Live によるリアルタイムAI会話を開始します。"
        val modeOpt = OptionData(OptionType.STRING, "mode", "会話モード（デフォルト: 自由会話モード）", false)
            .addChoice("自由会話モード（デフォルト）", LiveTalkMode.FREE_TALK.key)
            .addChoice("呼びかけ応答モード（名前を呼ばれた時だけ返答）", LiveTalkMode.WAKE_WORD.key)

        val voiceOpt = OptionData(OptionType.STRING, "voice", "Botの声プリセット（デフォルト: Aoede）", false)
        LiveVoiceChatManager.SUPPORTED_VOICES.forEach { v -> voiceOpt.addChoice(v, v) }

        options = listOf(
            OptionData(OptionType.CHANNEL, "vc", "参加するボイスチャンネル（省略時は自分が参加中のVC）", false)
                .setChannelTypes(ChannelType.VOICE),
            modeOpt,
            voiceOpt,
            OptionData(OptionType.INTEGER, "idle_minutes", "無音が続いたら自動終了するまでの分数（1〜60、デフォルト 5分）", false)
                .setRequiredRange(1, 60),
            OptionData(OptionType.INTEGER, "max_cost_jpy", "1セッションの自動終了上限額（円・0で無制限、デフォルト 150円）", false)
                .setRequiredRange(0, 5000),
            OptionData(OptionType.STRING, "persona", "追加の話し方・キャラクター指示（任意）", false),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild ?: return
        if (!LiveVoiceChatManager.isFeatureEnabled(guild.id)) {
            replyEph(
                event,
                "機能が無効です",
                "このサーバーでは VC リアルタイムAI会話（`vc_live_chat`）が有効化されていません。\nボット管理者に `/mod feature enable feature:vc_live_chat` での有効化を依頼してください。",
                Color.RED,
            )
            return
        }

        val optVc = event.getOption("vc")?.asChannel as? VoiceChannel
        val memberVc = event.member?.voiceState?.channel as? VoiceChannel
        val targetVc = optVc ?: memberVc
        if (targetVc == null) {
            replyEph(
                event,
                "ボイスチャンネル未参加",
                "先にボイスチャンネルへ参加するか、`vc` オプションで参加先を指定してください。",
                Color.ORANGE,
            )
            return
        }

        val mode = LiveTalkMode.fromKey(event.optString("mode"))
        val voice = event.optString("voice") ?: LiveVoiceChatManager.DEFAULT_VOICE_NAME
        val idleMinutes = event.getOption("idle_minutes")?.asInt ?: LiveVoiceChatManager.DEFAULT_IDLE_TIMEOUT_MINUTES
        val maxCostJpy = event.getOption("max_cost_jpy")?.asInt ?: LiveVoiceChatManager.DEFAULT_MAX_COST_JPY
        val persona = event.optString("persona")?.trim()?.take(300)
        val notifyChannel = event.channel as? GuildMessageChannel

        event.deferReply(false).queue { hook ->
            OhagiBot.scope.launch {
                val res = LiveVoiceChatManager.startSession(
                    guild = guild,
                    voiceChannel = targetVc,
                    notifyChannel = notifyChannel,
                    mode = mode,
                    voiceName = voice,
                    idleTimeoutMinutes = idleMinutes,
                    maxCostJpy = maxCostJpy,
                    customPersona = persona,
                )
                res.onSuccess { snap ->
                    val desc = buildString {
                        append("<#${snap.voiceChannelId}> で **Gemini Live** リアルタイム会話を開始しました！そのまま話しかけてください。\n\n")
                        append("- **モデル**: `${snap.model}` | **思考量**: `${snap.thinkingLevel}` | **声**: `${snap.voiceName}`\n")
                        append("- **会話モード**: ${snap.mode.displayName}\n")
                        val capLabel = if (snap.maxCostJpy > 0) "約**${snap.maxCostJpy}円**で自動停止" else "無制限"
                        append("- **無音オート終了**: **${snap.idleTimeoutMinutes}分間** | **上限キャップ**: $capLabel\n")
                        append("- **コスト最適化**: 圧縮(3.5k→1.8k)・連続発話ゲートVAD・エコーガード有効\n")
                        append("-# 声変更: `/live voice` | 会話のみ終了: `/live stop` | VC退出: `/live leave` | 一時停止: `/live mute` | 状況: `/live status`")
                    }
                    hook.editOriginalComponents(
                        simpleTitleAndDescriptionContainer("🎙️ リアルタイムAI会話を開始しました", desc, Color(0x2E, 0xCC, 0x71))
                    ).useComponentsV2().queue()
                }.onFailure { err ->
                    hook.editOriginalComponents(
                        simpleTitleAndDescriptionContainer(
                            "開始できませんでした",
                            "Gemini Live セッションの開始に失敗しました。\n理由: `${err.message ?: err.javaClass.simpleName}`",
                            Color.RED,
                        )
                    ).useComponentsV2().queue()
                }
            }
        }
    }
}

private class LiveStopSub : SlashCommand() {
    init {
        name = "stop"
        help = "VCに参加したまま、リアルタイムAI会話セッションだけを完全に終了します（課金・音声送信を完全停止）。"
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild ?: return
        if (!LiveVoiceChatManager.isActive(guild.id)) {
            replyEph(event, "未稼働", "現在リアルタイムAI会話セッションは稼働していません。", Color.GRAY)
            return
        }
        event.deferReply(false).queue { hook ->
            OhagiBot.scope.launch {
                val snap = LiveVoiceChatManager.stopSession(
                    guildId = guild.id,
                    reason = null,
                    notify = false,
                    keepVcConnected = true,
                )
                if (snap == null) {
                    hook.editOriginalComponents(
                        simpleTitleAndDescriptionContainer("終了済み", "リアルタイムAI会話セッションはすでに終了しています。", Color.GRAY)
                    ).useComponentsV2().queue()
                    return@launch
                }
                val elapsedSec = ((System.currentTimeMillis() - snap.startedAtMs) / 1000L).coerceAtLeast(0L)
                val tokenTag = if (snap.isActualTokenCount) "実測トークン" else "音声秒数概算"
                val body = buildString {
                    append("<#${snap.voiceChannelId}> に接続したまま、**リアルタイムAI会話セッションを完全に終了**しました（API接続・課金停止済み）。\n\n")
                    append("- **接続時間**: `${elapsedSec / 60}分${elapsedSec % 60}秒` | **会話ターン**: `${snap.turnCount}回`\n")
                    append("- **送信音声（VAD後）**: `${String.format(Locale.US, "%.1f", snap.sentAudioSeconds)}秒` | **Bot発声**: `${String.format(Locale.US, "%.1f", snap.receivedAudioSeconds)}秒`\n")
                    append("- **トークン ($tokenTag)**: 入力 `${snap.inputTokens}` / 出力 `${snap.outputTokens}`" + (if (snap.thinkingTokens > 0L) " / 思考 `${snap.thinkingTokens}`" else "") + "\n")
                    append("- **概算コスト**: **${LiveVoiceChatManager.formatCostJpy(snap.estimatedCostUsd)}**\n")
                    append("-# 再開したいときは `/live join`、VCから退出させたいときは `/bye` を実行してください。")
                }
                hook.editOriginalComponents(
                    simpleTitleAndDescriptionContainer("⏹️ リアルタイムAI会話を終了しました（VC滞在）", body, Color(0x36, 0xB8, 0xFA))
                ).useComponentsV2().queue()
            }
        }
    }
}

private class LiveVoiceSub : SlashCommand() {
    init {
        name = "voice"
        help = "リアルタイムAI会話中にBotのボイス（声）やペルソナ（話し方・キャラ指示）を変更します。"
        val voiceOpt = OptionData(OptionType.STRING, "voice", "変更先のボイス名（省略可）", false)
        LiveVoiceChatManager.SUPPORTED_VOICES.forEach { v -> voiceOpt.addChoice(v, v) }
        options = listOf(
            voiceOpt,
            OptionData(OptionType.STRING, "persona", "新しい話し方・キャラクター指示（省略可）", false),
            OptionData(OptionType.BOOLEAN, "clear_persona", "true で設定中のペルソナ指示をクリアして標準に戻す", false),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild ?: return
        if (!LiveVoiceChatManager.isActive(guild.id)) {
            replyEph(event, "未稼働", "現在リアルタイムAI会話セッションは稼働していません。先に `/live join` で開始してください。", Color.GRAY)
            return
        }
        val newVoice = event.optString("voice")?.trim()?.takeIf { it.isNotEmpty() }
        val newPersona = event.optString("persona")?.trim()?.take(300)
        val clearPersona = event.getOption("clear_persona")?.asBoolean ?: false
        if (newVoice == null && newPersona == null && !clearPersona) {
            replyEph(event, "入力エラー", "`voice`、`persona`、`clear_persona` のいずれかを指定してください。", Color.ORANGE)
            return
        }

        event.deferReply(false).queue { hook ->
            OhagiBot.scope.launch {
                val res = LiveVoiceChatManager.updateSessionStyle(
                    guildId = guild.id,
                    newVoiceName = newVoice,
                    newPersona = newPersona,
                    clearPersona = clearPersona,
                )
                res.onSuccess { snap ->
                    val desc = buildString {
                        append("<#${snap.voiceChannelId}> のリアルタイムAI会話設定を切り替えました！そのまま続けて話しかけてください。\n\n")
                        append("- **ボイス**: `${snap.voiceName}`\n")
                        append("- **ペルソナ**: ${snap.customPersona ?: "標準（未設定）"}")
                    }
                    hook.editOriginalComponents(
                        simpleTitleAndDescriptionContainer(
                            "🗣️ ボイス・ペルソナを更新しました",
                            desc,
                            Color(0x2E, 0xCC, 0x71),
                        )
                    ).useComponentsV2().queue()
                }.onFailure { err ->
                    hook.editOriginalComponents(
                        simpleTitleAndDescriptionContainer(
                            "変更できませんでした",
                            "理由: `${err.message ?: err.javaClass.simpleName}`",
                            Color.RED,
                        )
                    ).useComponentsV2().queue()
                }
            }
        }
    }
}

private class LiveLeaveSub : SlashCommand() {
    init {
        name = "leave"
        help = "リアルタイムAI会話を終了し、VCから退出します。"
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild ?: return
        if (!LiveVoiceChatManager.isActive(guild.id)) {
            replyEph(event, "未稼働", "現在リアルタイムAI会話セッションは稼働していません。", Color.GRAY)
            return
        }
        event.deferReply(false).queue { hook ->
            OhagiBot.scope.launch {
                val snap = LiveVoiceChatManager.stopSession(
                    guildId = guild.id,
                    reason = null,
                    notify = false,
                    forceDisconnectVc = true,
                )
                if (snap == null) {
                    hook.editOriginalComponents(
                        simpleTitleAndDescriptionContainer("終了済み", "リアルタイムAI会話セッションはすでに終了しています。", Color.GRAY)
                    ).useComponentsV2().queue()
                    return@launch
                }
                val elapsedSec = ((System.currentTimeMillis() - snap.startedAtMs) / 1000L).coerceAtLeast(0L)
                val tokenTag = if (snap.isActualTokenCount) "実測トークン" else "音声秒数概算"
                val body = buildString {
                    append("<#${snap.voiceChannelId}> のリアルタイムAI会話を終了しました。\n\n")
                    append("- **接続時間**: `${elapsedSec / 60}分${elapsedSec % 60}秒` | **会話ターン**: `${snap.turnCount}回`\n")
                    append("- **送信音声（VAD後）**: `${String.format(Locale.US, "%.1f", snap.sentAudioSeconds)}秒` | **Bot発声**: `${String.format(Locale.US, "%.1f", snap.receivedAudioSeconds)}秒`\n")
                    append("- **トークン ($tokenTag)**: 入力 `${snap.inputTokens}` / 出力 `${snap.outputTokens}`" + (if (snap.thinkingTokens > 0L) " / 思考 `${snap.thinkingTokens}`" else "") + "\n")
                    append("- **概算コスト**: **${LiveVoiceChatManager.formatCostJpy(snap.estimatedCostUsd)}**")
                }
                hook.editOriginalComponents(
                    simpleTitleAndDescriptionContainer("👋 リアルタイムAI会話を終了しました", body, Color(0x36, 0xB8, 0xFA))
                ).useComponentsV2().queue()
            }
        }
    }
}

private class LiveStatusSub : SlashCommand() {
    init {
        name = "status"
        help = "現在のリアルタイムAI会話の状態・残り無音タイマー・概算コストを確認します。"
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild ?: return
        val snap = LiveVoiceChatManager.getSnapshot(guild.id)
        if (snap == null) {
            val flagStatus = if (LiveVoiceChatManager.isFeatureEnabled(guild.id)) "有効（`/live join` で開始可能）" else "無効（`/mod feature enable feature:vc_live_chat` が必要）"
            replyEph(event, "🎙️ リアルタイムAI会話ステータス", "- **状態**: ⚫ 停止中\n- **サーバー機能フラグ**: $flagStatus", Color.GRAY)
            return
        }
        val elapsedSec = ((System.currentTimeMillis() - snap.startedAtMs) / 1000L).coerceAtLeast(0L)
        val stateBadge = if (snap.muted) "⏸️ 一時停止中（ミュート）" else "🟢 会話稼働中"
        val body = buildString {
            append("- **状態**: $stateBadge（VC: <#${snap.voiceChannelId}>）\n")
            append("- **モデル / 思考量 / 声**: `${snap.model}` / `${snap.thinkingLevel}` / `${snap.voiceName}` | **モード**: ${snap.mode.displayName}\n")
            if (!snap.customPersona.isNullOrBlank()) {
                append("- **ペルソナ**: ${snap.customPersona}\n")
            }
            append("- **経過時間**: `${elapsedSec / 60}分${elapsedSec % 60}秒` | **無音自動終了まで残り**: 約`${snap.remainingIdleSeconds / 60}分${snap.remainingIdleSeconds % 60}秒`\n")
            val tokenTag = if (snap.isActualTokenCount) "実測" else "概算"
            append("- **送信音声（VAD後）**: `${String.format(Locale.US, "%.1f", snap.sentAudioSeconds)}秒` | **Bot発声**: `${String.format(Locale.US, "%.1f", snap.receivedAudioSeconds)}秒` | **ターン**: `${snap.turnCount}回`\n")
            append("- **トークン ($tokenTag)**: 入力 `${snap.inputTokens}` / 出力 `${snap.outputTokens}`" + (if (snap.thinkingTokens > 0L) " / 思考 `${snap.thinkingTokens}`" else "") + "\n")
            append("- **自動再接続回数**: `${snap.reconnectCount}回`\n")
            val capSuffix = if (snap.maxCostJpy > 0) " / 上限: 約${snap.maxCostJpy}円" else " / 上限: 無制限"
            append("- **概算コスト（現セッション）**: **${LiveVoiceChatManager.formatCostJpy(snap.estimatedCostUsd)}**$capSuffix")
        }
        replyEph(event, "🎙️ リアルタイムAI会話ステータス", body, Color(0x36, 0xB8, 0xFA))
    }
}

private class LiveMuteSub : SlashCommand() {
    init {
        name = "mute"
        help = "VCに接続したまま、音声の送信を一時停止します（停止中は音声トークン消費ゼロ）。"
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild ?: return
        val snap = LiveVoiceChatManager.setMuted(guild.id, true)
        if (snap == null) {
            replyEph(event, "未稼働", "現在リアルタイムAI会話セッションは稼働していません。", Color.GRAY)
            return
        }
        replyEph(event, "⏸️ 一時停止しました", "VC音声の送信を一時停止しました（再開するには `/live unmute` を実行してください）。", Color.ORANGE)
    }
}

private class LiveUnmuteSub : SlashCommand() {
    init {
        name = "unmute"
        help = "一時停止していたリアルタイムAI会話の音声送信を再開します。"
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild ?: return
        val snap = LiveVoiceChatManager.setMuted(guild.id, false)
        if (snap == null) {
            replyEph(event, "未稼働", "現在リアルタイムAI会話セッションは稼働していません。", Color.GRAY)
            return
        }
        replyEph(event, "▶️ 会話を再開しました", "<#${snap.voiceChannelId}> でのリアルタイムAI会話を再開しました。", Color(0x2E, 0xCC, 0x71))
    }
}

private class LiveConfigSub : SlashCommand() {
    init {
        name = "config"
        help = "VCリアルタイムAI会話のモデルと思考量（thinking_level）を確認・変更します。"
        val thinkingOpt = OptionData(OptionType.STRING, "thinking", "思考量（DEFAULT で既定値 MINIMAL へ戻す）", false)
            .addChoice("デフォルトに戻す (DEFAULT / MINIMAL)", "DEFAULT")
        LiveVoiceChatManager.ALLOWED_LIVE_THINKING_LEVELS.forEach { level ->
            thinkingOpt.addChoice(level, level)
        }
        options = listOf(
            OptionData(OptionType.STRING, "model", "モデル名（default で既定値 gemini-4-live へ戻す）", false)
                .setAutoComplete(true),
            thinkingOpt,
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild ?: return
        val rawModel = event.optString("model")?.trim()?.takeIf { it.isNotEmpty() }
        val rawThinking = event.optString("thinking")?.trim()?.takeIf { it.isNotEmpty() }

        if (rawModel == null && rawThinking == null) {
            val dbCfg = watchAiService.getTaskConfig(guild.id, AiTaskType.LIVE_CHAT)
            val effModel = LiveVoiceChatManager.resolveLiveModel(guild.id)
            val effThink = LiveVoiceChatManager.resolveLiveThinkingLevel(guild.id)
            val modelSrc = if (dbCfg?.modelName != null) "サーバー設定" else "デフォルト/環境変数"
            val thinkSrc = if (dbCfg?.thinkingLevel != null) "サーバー設定" else "デフォルト/環境変数"
            val desc = buildString {
                append("- **実効モデル**: `$effModel`（$modelSrc）\n")
                append("- **実効思考量 (`thinking_level`)**: `$effThink`（$thinkSrc）\n\n")
                append("-# 変更するには `/live config model:... thinking:...` を実行してください（次回 `/live join` から反映されます）。")
            }
            replyEph(event, "⚙️ VCリアルタイムAI会話モデル設定", desc, Color(0x36, 0xB8, 0xFA))
            return
        }

        val member = event.member
        val canManage = member != null && (
            WatchPermissions.isBotOwner(member.id) ||
                member.hasPermission(Permission.ADMINISTRATOR) ||
                member.hasPermission(Permission.MANAGE_SERVER)
            )
        if (!canManage) {
            replyEph(event, "権限がありません", "設定を変更するにはサーバーの `管理者` または `サーバー管理` 権限が必要です。", Color.RED)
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
            rawThinking.uppercase() in LiveVoiceChatManager.ALLOWED_LIVE_THINKING_LEVELS -> rawThinking.uppercase()
            else -> {
                replyEph(
                    event,
                    "入力エラー",
                    "思考量には ${LiveVoiceChatManager.ALLOWED_LIVE_THINKING_LEVELS.joinToString(", ")} または `DEFAULT` を指定してください。",
                    Color.RED,
                )
                return
            }
        }

        val saved = watchAiService.upsertTaskConfig(
            guildId = guild.id,
            taskType = AiTaskType.LIVE_CHAT,
            modelName = resolvedModel,
            thinkingLevel = resolvedThinking,
            updateModel = updateModel,
            updateThinking = updateThinking,
        )
        val effModel = LiveVoiceChatManager.resolveLiveModel(guild.id)
        val effThink = LiveVoiceChatManager.resolveLiveThinkingLevel(guild.id)
        val activeNote = if (LiveVoiceChatManager.isActive(guild.id)) {
            "\n-# ※ 現在稼働中のセッションには次回 `/live join` から反映されます。"
        } else {
            ""
        }
        replyEph(
            event,
            "⚙️ VCリアルタイムAI会話設定を更新しました",
            "- **実効モデル**: `$effModel`" + (if (saved.modelName == null) "（デフォルト参照）" else "") + "\n" +
                "- **実効思考量 (`thinking_level`)**: `$effThink`" + (if (saved.thinkingLevel == null) "（デフォルト参照）" else "") +
                activeNote,
            Color(0x2E, 0xCC, 0x71),
        )
    }
}

private fun replyEph(event: SlashCommandEvent, title: String, desc: String, color: Color) {
    event.replyComponents(simpleTitleAndDescriptionContainer(title, desc, color))
        .useComponentsV2()
        .setEphemeral(true)
        .queue()
}

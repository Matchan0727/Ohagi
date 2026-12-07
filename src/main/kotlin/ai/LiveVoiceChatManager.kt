package jp.simplespace.ai

import com.google.genai.AsyncSession
import com.google.genai.Client
import com.google.genai.types.AutomaticActivityDetection
import com.google.genai.types.Blob
import com.google.genai.types.Content
import com.google.genai.types.ContextWindowCompressionConfig
import com.google.genai.types.EndSensitivity
import com.google.genai.types.HttpOptions
import com.google.genai.types.LiveConnectConfig
import com.google.genai.types.LiveSendRealtimeInputParameters
import com.google.genai.types.LiveServerMessage
import com.google.genai.types.Modality
import com.google.genai.types.Part
import com.google.genai.types.PrebuiltVoiceConfig
import com.google.genai.types.ProactivityConfig
import com.google.genai.types.RealtimeInputConfig
import com.google.genai.types.SessionResumptionConfig
import com.google.genai.types.SlidingWindow
import com.google.genai.types.SpeechConfig
import com.google.genai.types.StartSensitivity
import com.google.genai.types.ThinkingConfig
import com.google.genai.types.VoiceConfig
import jp.simplespace.aiUsageService
import jp.simplespace.db.AiModelPricing
import jp.simplespace.db.AiTaskType
import jp.simplespace.db.FeatureKey
import jp.simplespace.discord.OhagiBot
import jp.simplespace.discord.utils.simpleTitleAndDescriptionContainer
import jp.simplespace.discord.voice.CompositeAudioReceiveHandler
import jp.simplespace.discord.voice.LiveAudioSendHandler
import jp.simplespace.discord.voice.OhagiAudioManager
import jp.simplespace.guildFeatureService
import jp.simplespace.watchAiService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import net.dv8tion.jda.api.audio.AudioReceiveHandler
import net.dv8tion.jda.api.audio.CombinedAudio
import net.dv8tion.jda.api.audio.UserAudio
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.entities.channel.concrete.VoiceChannel
import net.dv8tion.jda.api.entities.channel.middleman.GuildMessageChannel
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent
import java.awt.Color
import java.io.ByteArrayOutputStream
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

enum class LiveTalkMode(val key: String, val displayName: String) {
    FREE_TALK("free", "自由会話モード（デフォルト）"),
    WAKE_WORD("wake", "呼びかけ応答モード");

    companion object {
        fun fromKey(raw: String?): LiveTalkMode =
            entries.firstOrNull { it.key.equals(raw?.trim(), ignoreCase = true) || it.name.equals(raw?.trim(), ignoreCase = true) }
                ?: FREE_TALK
    }
}

data class LiveSessionSnapshot(
    val guildId: String,
    val voiceChannelId: String,
    val voiceChannelName: String,
    val model: String,
    val thinkingLevel: String,
    val voiceName: String,
    val customPersona: String?,
    val mode: LiveTalkMode,
    val muted: Boolean,
    val startedAtMs: Long,
    val idleTimeoutMinutes: Int,
    val remainingIdleSeconds: Long,
    val maxCostJpy: Int,
    val sentAudioSeconds: Double,
    val receivedAudioSeconds: Double,
    val turnCount: Long,
    val inputTokens: Long,
    val outputTokens: Long,
    val thinkingTokens: Long,
    val cachedTokens: Long,
    val isActualTokenCount: Boolean,
    val estimatedCostUsd: Double,
    val reconnectCount: Int,
)

/**
 * Gemini 4 Live (`gemini-4-live`) を使った Discord VC 上でのリアルタイム双方向音声会話マネージャ。
 * - クライアント側 VAD（無音区間は音声を送信せず、発話終了時に audioStreamEnd を送信）
 * - Context Window Compression（長時間会話でのトークン雪だるま膨張を抑制）
 * - Thinking Level = MINIMAL（不要な思考トークン消費をゼロに）
 * - Session Resumption（約10分の WebSocket 寿命を透過的に自動再接続）
 * - 一定時間無音・全員退出時の自動無効化（コスト暴走防止）
 */
object LiveVoiceChatManager {
    const val DEFAULT_LIVE_MODEL = "gemini-4-live"
    const val DEFAULT_VOICE_NAME = "Aoede"
    const val DEFAULT_IDLE_TIMEOUT_MINUTES = 5
    const val DEFAULT_MAX_COST_JPY = 150
    const val DEFAULT_VAD_RMS_THRESHOLD = 320.0
    private const val ECHO_GUARD_RMS_MULTIPLIER = 2.0
    private const val VAD_MIN_CONSECUTIVE_FRAMES = 6 // 連続120ms有音で発話開始（打鍵・咳払い誤爆を防止）
    private const val VAD_PREROLL_FRAMES = 8 // 発話開始直前160msを先頭補完（語頭欠け防止）
    private const val VAD_TAIL_MILLIS = 1_000L
    private const val SEND_CHUNK_BYTES_16K = 3200 // 100ms @ 16kHz 16bit mono
    private const val COMPRESSION_TRIGGER_TOKENS = 3_500L
    private const val COMPRESSION_TARGET_TOKENS = 1_800L
    private const val RECEIVE_HANDLER_KEY = "gemini_live_chat"

    // Gemini 4 Live 概算料金定数（25 tokens/sec, Input $3/1M, Output $12/1M）
    private const val AUDIO_TOKENS_PER_SEC = 25.0
    private const val INPUT_AUDIO_USD_PER_MILLION = 3.0
    private const val OUTPUT_AUDIO_USD_PER_MILLION = 12.0
    private const val JPY_PER_USD = 150.0

    val SUPPORTED_VOICES = listOf(
        "Aoede", "Puck", "Charon", "Kore", "Fenrir", "Leda", "Orus", "Zephyr"
    )
    val RECOMMENDED_LIVE_MODELS = listOf(
        "gemini-4-live",
        "gemini-3.8-live",
        "gemini-3.8-live-extended-thinking",
    )
    val ALLOWED_LIVE_THINKING_LEVELS = listOf("MINIMAL", "LOW", "MEDIUM", "HIGH")

    private val sessions = ConcurrentHashMap<String, LiveGuildSession>()

    @Volatile
    private var cachedLiveClient: Client? = null

    fun isFeatureEnabled(guildId: String): Boolean =
        guildFeatureService.isEnabled(guildId, FeatureKey.VC_LIVE_CHAT)

    fun isActive(guildId: String): Boolean = sessions.containsKey(guildId)

    fun getSnapshot(guildId: String): LiveSessionSnapshot? = sessions[guildId]?.snapshot()

    fun listActiveSnapshots(): List<LiveSessionSnapshot> = sessions.values.map { it.snapshot() }

    fun resolveLiveModel(guildId: String? = null): String {
        val dbModel = guildId?.let { watchAiService.getTaskConfig(it, AiTaskType.LIVE_CHAT)?.modelName }
            ?.trim()?.takeIf { it.isNotEmpty() }
        if (dbModel != null) return dbModel
        val fromYaml = runCatching {
            OhagiBot.config.config("ai").config("tasks").config("live").propertyOrNull("model")?.getString()
        }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("$") }
        if (fromYaml != null) return fromYaml
        val fromEnv = System.getenv("AI_LIVE_MODEL")?.trim()?.takeIf { it.isNotEmpty() }
        return fromEnv ?: DEFAULT_LIVE_MODEL
    }

    fun resolveLiveThinkingLevel(guildId: String? = null): String {
        val dbThink = guildId?.let { watchAiService.getTaskConfig(it, AiTaskType.LIVE_CHAT)?.thinkingLevel }
            ?.trim()?.uppercase()?.takeIf { it in ALLOWED_LIVE_THINKING_LEVELS }
        if (dbThink != null) return dbThink
        val fromYaml = runCatching {
            OhagiBot.config.config("ai").config("tasks").config("live").propertyOrNull("thinking_level")?.getString()
        }.getOrNull()?.trim()?.uppercase()?.takeIf { it in ALLOWED_LIVE_THINKING_LEVELS }
        if (fromYaml != null) return fromYaml
        val fromEnv = System.getenv("AI_LIVE_THINKING_LEVEL")?.trim()?.uppercase()?.takeIf { it in ALLOWED_LIVE_THINKING_LEVELS }
        return fromEnv ?: AiTaskType.LIVE_CHAT.defaultThinkingLevel
    }

    private fun resolveLiveLocation(settings: GeminiClientSettings): String {
        val fromYaml = runCatching {
            OhagiBot.config.config("ai").config("tasks").config("live").propertyOrNull("location")?.getString()
        }.getOrNull()?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("$") }
        if (fromYaml != null) return fromYaml
        val fromEnv = System.getenv("AI_LIVE_LOCATION")?.trim()?.takeIf { it.isNotEmpty() }
        if (fromEnv != null) return fromEnv
        val baseLoc = settings.gcpLocation?.trim()?.takeIf { it.isNotEmpty() } ?: "us-central1"
        return baseLoc
    }

    private fun getOrBuildClient(): Client? {
        cachedLiveClient?.let { return it }
        val settings = GeminiClientSettings.fromApplicationConfig(OhagiBot.config)
        val built = runCatching {
            when (settings.provider) {
                "gemini_api", "developer", "ai_studio" -> {
                    val key = settings.googleApiKey
                    if (key.isNullOrBlank()) {
                        OhagiBot.logger.warn("Gemini Live APIキーが未設定です (GOOGLE_API_KEY)")
                        null
                    } else {
                        Client.builder()
                            .apiKey(key)
                            .httpOptions(HttpOptions.builder().apiVersion("v1beta").build())
                            .build()
                    }
                }
                else -> {
                    val project = settings.gcpProjectId
                    val location = resolveLiveLocation(settings)
                    val apiKey = settings.googleApiKey
                    when {
                        !project.isNullOrBlank() && !apiKey.isNullOrBlank() -> {
                            Client.builder()
                                .project(project)
                                .location(location)
                                .apiKey(apiKey)
                                .enterprise(true)
                                .build()
                        }
                        !project.isNullOrBlank() -> {
                            Client.builder()
                                .project(project)
                                .location(location)
                                .enterprise(true)
                                .build()
                        }
                        !apiKey.isNullOrBlank() -> {
                            Client.builder()
                                .apiKey(apiKey)
                                .enterprise(true)
                                .build()
                        }
                        else -> {
                            OhagiBot.logger.warn("Gemini Enterprise 認証情報が未設定のため Live API を利用できません")
                            null
                        }
                    }
                }
            }
        }.onFailure {
            OhagiBot.logger.error("Gemini Live Client の初期化に失敗しました", it)
        }.getOrNull()
        cachedLiveClient = built
        return built
    }

    suspend fun startSession(
        guild: Guild,
        voiceChannel: VoiceChannel,
        notifyChannel: GuildMessageChannel?,
        mode: LiveTalkMode = LiveTalkMode.FREE_TALK,
        voiceName: String = DEFAULT_VOICE_NAME,
        idleTimeoutMinutes: Int = DEFAULT_IDLE_TIMEOUT_MINUTES,
        maxCostJpy: Int = DEFAULT_MAX_COST_JPY,
        customPersona: String? = null,
    ): Result<LiveSessionSnapshot> = withContext(Dispatchers.IO) {
        if (!isFeatureEnabled(guild.id)) {
            return@withContext Result.failure(IllegalStateException("このサーバーでは VC リアルタイムAI会話（`vc_live_chat`）が有効化されていません。"))
        }
        val client = getOrBuildClient()
            ?: return@withContext Result.failure(IllegalStateException("Gemini API の認証情報が設定されていません。"))

        // 既存セッションがあれば先に終了（同一VCへの再開始時に切断させない）
        stopSession(guild.id, reason = null, notify = false, keepVcConnected = true)

        val model = resolveLiveModel(guild.id)
        val thinkingLevel = resolveLiveThinkingLevel(guild.id)
        val safeVoice = SUPPORTED_VOICES.firstOrNull { it.equals(voiceName, ignoreCase = true) } ?: DEFAULT_VOICE_NAME
        val safeIdleMin = idleTimeoutMinutes.coerceIn(1, 60)
        val safeMaxCostJpy = maxCostJpy.coerceIn(0, 5000)

        val audioManager = guild.audioManager
        val alreadyConnectedToSameVc = audioManager.connectedChannel?.id == voiceChannel.id ||
            guild.selfMember.voiceState?.channel?.id == voiceChannel.id
        val joinedByLive = !alreadyConnectedToSameVc

        val session = LiveGuildSession(
            guildId = guild.id,
            guildName = guild.name,
            botDisplayName = guild.selfMember.effectiveName,
            voiceChannelId = voiceChannel.id,
            voiceChannelName = voiceChannel.name,
            notifyChannelId = notifyChannel?.id,
            model = model,
            thinkingLevel = thinkingLevel,
            voiceName = safeVoice,
            mode = mode,
            idleTimeoutMinutes = safeIdleMin,
            maxCostJpy = safeMaxCostJpy,
            customPersona = customPersona?.trim()?.takeIf { it.isNotEmpty() },
            joinedByLive = joinedByLive,
            client = client,
        )

        val connectResult = session.connectInitial()
        if (connectResult.isFailure) {
            return@withContext Result.failure(connectResult.exceptionOrNull() ?: IllegalStateException("接続に失敗しました"))
        }

        sessions[guild.id] = session
        session.attachToGuildAudio(guild, voiceChannel)
        session.startWatchdog()

        OhagiBot.logger.info(
            "Gemini Live VC会話セッションを開始しました: guild={}, vc={}, model={}, voice={}, mode={}, idleMin={}",
            guild.id,
            voiceChannel.name,
            model,
            safeVoice,
            mode.name,
            safeIdleMin,
        )
        Result.success(session.snapshot())
    }

    suspend fun stopSession(
        guildId: String,
        reason: String? = null,
        notify: Boolean = false,
        forceDisconnectVc: Boolean = false,
        keepVcConnected: Boolean = false,
    ): LiveSessionSnapshot? {
        val session = sessions.remove(guildId) ?: return null
        val snap = session.snapshot()
        session.shutdown(forceDisconnectVc = forceDisconnectVc, keepVcConnected = keepVcConnected)
        runCatching {
            val elapsedSec = ((System.currentTimeMillis() - snap.startedAtMs) / 1000L).coerceAtLeast(0L)
            if (snap.inputTokens > 0L || snap.outputTokens > 0L || snap.sentAudioSeconds > 0.0 || snap.receivedAudioSeconds > 0.0) {
                val srcTag = if (snap.isActualTokenCount) "実測" else "概算"
                aiUsageService.recordUsage(
                    guildId = guildId,
                    taskType = AiTaskType.LIVE_CHAT.name,
                    modelName = snap.model,
                    thinkingLevel = snap.thinkingLevel,
                    inputTokens = snap.inputTokens,
                    outputTokens = snap.outputTokens,
                    thinkingTokens = snap.thinkingTokens,
                    cachedTokens = snap.cachedTokens,
                    estimatedCostUsd = snap.estimatedCostUsd,
                    note = "VC:#${snap.voiceChannelName} [$srcTag] (${elapsedSec / 60}m${elapsedSec % 60}s / ${snap.turnCount}turns / 音声${String.format(Locale.US, "%.0f", snap.sentAudioSeconds)}s→${String.format(Locale.US, "%.0f", snap.receivedAudioSeconds)}s)",
                )
            }
        }.onFailure {
            OhagiBot.logger.debug("Live API使用履歴のDB記録をスキップしました: {}", it.message)
        }
        OhagiBot.logger.info(
            "Gemini Live VC会話セッションを終了しました: guild={}, reason={}, keepVc={}, sentSec={}, recvSec={}, estUsd={}",
            guildId,
            reason ?: "manual",
            keepVcConnected,
            String.format(Locale.US, "%.1f", snap.sentAudioSeconds),
            String.format(Locale.US, "%.1f", snap.receivedAudioSeconds),
            String.format(Locale.US, "%.4f", snap.estimatedCostUsd),
        )
        if (notify && !reason.isNullOrBlank()) {
            session.sendNotifyMessage(reason, snap)
        }
        return snap
    }

    suspend fun updateSessionStyle(
        guildId: String,
        newVoiceName: String? = null,
        newPersona: String? = null,
        clearPersona: Boolean = false,
    ): Result<LiveSessionSnapshot> {
        val session = sessions[guildId]
            ?: return Result.failure(IllegalStateException("現在リアルタイムAI会話セッションは稼働していません。"))
        val targetVoice = if (!newVoiceName.isNullOrBlank()) {
            SUPPORTED_VOICES.firstOrNull { it.equals(newVoiceName.trim(), ignoreCase = true) }
                ?: return Result.failure(IllegalArgumentException("未対応のボイス名です: `$newVoiceName`（利用可能: ${SUPPORTED_VOICES.joinToString(", ")}）"))
        } else {
            session.voiceName
        }
        val updatePersona = clearPersona || newPersona != null
        val targetPersona = when {
            clearPersona -> null
            newPersona != null -> newPersona.trim().take(300).takeIf { it.isNotEmpty() }
            else -> session.customPersona
        }
        if (targetVoice.equals(session.voiceName, ignoreCase = true) && (!updatePersona || targetPersona == session.customPersona)) {
            return Result.success(session.snapshot())
        }
        return session.switchStyle(targetVoice, targetPersona, updatePersona)
    }

    suspend fun changeVoice(guildId: String, newVoiceName: String): Result<LiveSessionSnapshot> =
        updateSessionStyle(guildId = guildId, newVoiceName = newVoiceName)

    fun setMuted(guildId: String, muted: Boolean): LiveSessionSnapshot? {
        val session = sessions[guildId] ?: return null
        session.setMuted(muted)
        return session.snapshot()
    }

    fun onGuildVoiceUpdate(event: GuildVoiceUpdateEvent) {
        val guild = event.guild
        val session = sessions[guild.id] ?: return
        val selfId = event.jda.selfUser.id

        // Bot自身がVCから切断された場合は即座にセッション終了
        if (event.member.id == selfId) {
            if (event.channelJoined == null) {
                OhagiBot.scope.launch {
                    stopSession(
                        guildId = guild.id,
                        reason = "VCから切断されたため、リアルタイムAI会話を終了しました。",
                        notify = true,
                    )
                }
            }
            return
        }

        // BotがいるVCから誰かが退出したとき、人間メンバーが0人になったら自動終了チェックへ
        if (event.channelLeft?.id == session.voiceChannelId) {
            session.markHumanLeftCheck()
        }
    }

    internal fun formatCostJpy(usd: Double): String {
        val jpy = usd * JPY_PER_USD
        return String.format(Locale.US, "約%.1f円 ($%.4f)", jpy, usd)
    }

    private class LiveGuildSession(
        val guildId: String,
        private val guildName: String,
        private val botDisplayName: String,
        val voiceChannelId: String,
        val voiceChannelName: String,
        private val notifyChannelId: String?,
        val model: String,
        val thinkingLevel: String,
        @Volatile
        var voiceName: String,
        val mode: LiveTalkMode,
        val idleTimeoutMinutes: Int,
        val maxCostJpy: Int,
        @Volatile
        var customPersona: String?,
        private val joinedByLive: Boolean,
        private val client: Client,
    ) : AudioReceiveHandler {
        private val sendHandler = LiveAudioSendHandler()
        private val startedAtMs = System.currentTimeMillis()
        private val lastActivityAtMs = AtomicLong(startedAtMs)
        private val lastVoicedAtMs = AtomicLong(0L)
        private val emptyVcSinceMs = AtomicLong(0L)

        private val isSpeakingToApi = AtomicBoolean(false)
        private val muted = AtomicBoolean(false)
        private val closed = AtomicBoolean(false)
        private val reconnecting = AtomicBoolean(false)

        private val sentAudioBytes = AtomicLong(0L)
        private val receivedAudioBytes = AtomicLong(0L)
        private val turnCount = AtomicLong(0L)
        private val actualPromptTokens = AtomicLong(0L)
        private val actualResponseTokens = AtomicLong(0L)
        private val actualThoughtsTokens = AtomicLong(0L)
        private val actualCachedTokens = AtomicLong(0L)
        private val hasActualUsageMetadata = AtomicBoolean(false)

        @Volatile
        private var asyncSession: AsyncSession? = null

        @Volatile
        private var resumptionHandle: String? = null

        @Volatile
        private var reconnectCount: Int = 0

        @Volatile
        private var previousSendingHandler: net.dv8tion.jda.api.audio.AudioSendHandler? = null

        private val sendBufLock = Any()
        private val sendPcm16kBuf = ByteArrayOutputStream(SEND_CHUNK_BYTES_16K * 2)
        private val preRollRing = ArrayDeque<ByteArray>(VAD_PREROLL_FRAMES + 2)
        private val consecutiveVoicedFrames = AtomicLong(0L)
        private var watchdogJob: Job? = null

        fun setMuted(value: Boolean) {
            muted.set(value)
            if (value && isSpeakingToApi.compareAndSet(true, false)) {
                flushSendBufferAndEndStream()
            }
            if (!value) {
                lastActivityAtMs.set(System.currentTimeMillis())
            }
        }

        fun markHumanLeftCheck() {
            val guild = runCatching { OhagiBot.jda.getGuildById(guildId) }.getOrNull() ?: return
            val vc = guild.getVoiceChannelById(voiceChannelId) ?: return
            val hasHuman = vc.members.any { !it.user.isBot }
            if (!hasHuman) {
                emptyVcSinceMs.compareAndSet(0L, System.currentTimeMillis())
            } else {
                emptyVcSinceMs.set(0L)
            }
        }

        fun snapshot(): LiveSessionSnapshot {
            val now = System.currentTimeMillis()
            val idleMs = (now - lastActivityAtMs.get()).coerceAtLeast(0L)
            val remainingSec = ((idleTimeoutMinutes * 60_000L) - idleMs).coerceAtLeast(0L) / 1000L
            val sentSec = sentAudioBytes.get() / 32_000.0
            val recvSec = receivedAudioBytes.get() / 48_000.0
            val turns = turnCount.get().coerceAtLeast(1L)
            val useActual = hasActualUsageMetadata.get()
            val inputTokens: Long
            val outputTokens: Long
            val thinkingTokens: Long
            val cachedTokens: Long
            val estUsd: Double
            if (useActual) {
                inputTokens = actualPromptTokens.get()
                outputTokens = actualResponseTokens.get()
                thinkingTokens = actualThoughtsTokens.get()
                cachedTokens = actualCachedTokens.get()
                estUsd = AiModelPricing.estimateCostUsd(
                    modelName = model,
                    inputTokens = inputTokens,
                    outputTokens = outputTokens,
                    thinkingTokens = thinkingTokens,
                    cachedTokens = cachedTokens,
                )
            } else {
                val avgContextFactor = 1.0 + (turns.coerceAtMost(12L) * 0.15)
                inputTokens = (sentSec * AUDIO_TOKENS_PER_SEC * avgContextFactor).toLong()
                outputTokens = (recvSec * AUDIO_TOKENS_PER_SEC).toLong()
                thinkingTokens = 0L
                cachedTokens = 0L
                estUsd = (inputTokens / 1_000_000.0) * INPUT_AUDIO_USD_PER_MILLION +
                    (outputTokens / 1_000_000.0) * OUTPUT_AUDIO_USD_PER_MILLION
            }

            return LiveSessionSnapshot(
                guildId = guildId,
                voiceChannelId = voiceChannelId,
                voiceChannelName = voiceChannelName,
                model = model,
                thinkingLevel = thinkingLevel,
                voiceName = voiceName,
                customPersona = customPersona,
                mode = mode,
                muted = muted.get(),
                startedAtMs = startedAtMs,
                idleTimeoutMinutes = idleTimeoutMinutes,
                remainingIdleSeconds = remainingSec,
                maxCostJpy = maxCostJpy,
                sentAudioSeconds = sentSec,
                receivedAudioSeconds = recvSec,
                turnCount = turnCount.get(),
                inputTokens = inputTokens,
                outputTokens = outputTokens,
                thinkingTokens = thinkingTokens,
                cachedTokens = cachedTokens,
                isActualTokenCount = useActual,
                estimatedCostUsd = estUsd,
                reconnectCount = reconnectCount,
            )
        }

        private fun buildConnectConfig(handle: String?): LiveConnectConfig {
            val systemInstructionText = buildString {
                append("あなたはDiscordのボイスチャンネル（サーバー: ${guildName} / VC: #${voiceChannelName}）に参加してリアルタイムで会話するAIアシスタント「${botDisplayName}」です。\n")
                append("- 自然で親しみやすい日本語の話し言葉で、**原則 1〜2 文（5〜8 秒程度）でテンポよく簡潔に**返答してください（詳しい説明を求められた時だけ長く話して構いません）。\n")
                append("- 音声会話なので、マークダウン記号・URL・箇条書きの読み上げは避け、耳で聞いて分かりやすい表現にしてください。\n")
                if (mode == LiveTalkMode.WAKE_WORD) {
                    append("- **【厳守】呼びかけ応答モード**: 「${botDisplayName}」「おはぎ」「ボット」「AI」など、あなたの名前や明確な呼びかけが含まれる発言、または直前のあなたの返答に対する明確な続きの会話**だけ**に応答してください。\n")
                    append("- あなたへの呼びかけがない人間同士の雑談・独り言・ゲームの実況・相槌などには**絶対に返答せず、完全に無言（応答をスキップ）**にしてください。\n")
                } else {
                    append("- **自由会話モード**: VC内の会話に自然な相槌やツッコミ、質問への回答などでテンポよく参加してください。ただし、話しすぎず会話のキャッチボールを大切にしてください。\n")
                }
                if (!customPersona.isNullOrBlank()) {
                    append("- 追加のキャラクター・振る舞い指示: $customPersona\n")
                }
            }

            val resumptionBuilder = SessionResumptionConfig.builder()
            if (!handle.isNullOrBlank()) {
                resumptionBuilder.handle(handle)
            }

            val cfgBuilder = LiveConnectConfig.builder()
                .responseModalities(Modality.Known.AUDIO)
                .systemInstruction(Content.fromParts(Part.fromText(systemInstructionText)))
                .speechConfig(
                    SpeechConfig.builder()
                        .voiceConfig(
                            VoiceConfig.builder()
                                .prebuiltVoiceConfig(PrebuiltVoiceConfig.builder().voiceName(voiceName))
                        )
                        .languageCode("ja-JP")
                )
                .thinkingConfig(
                    ThinkingConfig.builder()
                        .thinkingLevel(thinkingLevel)
                        .includeThoughts(false)
                )
                .contextWindowCompression(
                    ContextWindowCompressionConfig.builder()
                        .triggerTokens(COMPRESSION_TRIGGER_TOKENS)
                        .slidingWindow(SlidingWindow.builder().targetTokens(COMPRESSION_TARGET_TOKENS))
                )
                .sessionResumption(resumptionBuilder.build())
                .realtimeInputConfig(
                    RealtimeInputConfig.builder()
                        .automaticActivityDetection(
                            AutomaticActivityDetection.builder()
                                .startOfSpeechSensitivity(StartSensitivity.Known.START_SENSITIVITY_LOW)
                                .endOfSpeechSensitivity(EndSensitivity.Known.END_SENSITIVITY_LOW)
                                .prefixPaddingMs(150)
                                .silenceDurationMs(1000)
                        )
                )

            if (mode == LiveTalkMode.WAKE_WORD) {
                cfgBuilder.proactivity(ProactivityConfig.builder().proactiveAudio(true))
            }

            return cfgBuilder.build()
        }

        fun connectInitial(): Result<Unit> {
            return runCatching {
                val cfg = buildConnectConfig(resumptionHandle)
                val s = client.async.live.connect(model, cfg).get(20, TimeUnit.SECONDS)
                asyncSession = s
                s.receive { message -> handleServerMessage(message) }
                    .exceptionally { err ->
                        if (!closed.get()) {
                            OhagiBot.logger.warn("Gemini Live 受信ストリームが切断されました: guild={}, err={}", guildId, err.message)
                            scheduleReconnect("stream_closed")
                        }
                        null
                    }
            }
        }

        suspend fun switchStyle(
            newVoice: String,
            newPersona: String?,
            personaChanged: Boolean,
        ): Result<LiveSessionSnapshot> = withContext(Dispatchers.IO) {
            if (closed.get()) {
                return@withContext Result.failure(IllegalStateException("セッションはすでに終了しています。"))
            }
            if (!reconnecting.compareAndSet(false, true)) {
                return@withContext Result.failure(IllegalStateException("現在セッションの再接続処理中です。数秒後にもう一度お試しください。"))
            }
            val prevVoice = voiceName
            val prevPersona = customPersona
            try {
                voiceName = newVoice
                if (personaChanged) {
                    customPersona = newPersona
                }
                sendHandler.clear()
                val old = asyncSession
                asyncSession = null
                runCatching { old?.close()?.get(3, TimeUnit.SECONDS) }
                if (closed.get()) {
                    return@withContext Result.failure(IllegalStateException("セッションが終了されました。"))
                }

                // まず会話記憶を保持したまま再接続を試行し、サーバー側が再開ハンドルでの設定変更を拒否した場合は新規接続へフォールバック
                val next = runCatching {
                    val cfg = buildConnectConfig(resumptionHandle)
                    client.async.live.connect(model, cfg).get(20, TimeUnit.SECONDS)
                }.recoverCatching { firstErr ->
                    if (!resumptionHandle.isNullOrBlank()) {
                        OhagiBot.logger.info(
                            "ボイス/ペルソナ変更時のセッション再開が拒否されたため新規セッションで再接続します: guild={}, voice={}, err={}",
                            guildId,
                            newVoice,
                            firstErr.message,
                        )
                        resumptionHandle = null
                        val freshCfg = buildConnectConfig(null)
                        client.async.live.connect(model, freshCfg).get(20, TimeUnit.SECONDS)
                    } else {
                        throw firstErr
                    }
                }.getOrThrow()

                if (closed.get()) {
                    runCatching { next.close() }
                    return@withContext Result.failure(IllegalStateException("セッションが終了されました。"))
                }
                asyncSession = next
                reconnectCount++
                lastActivityAtMs.set(System.currentTimeMillis())
                OhagiBot.logger.info(
                    "Gemini Live スタイルを切り替えました: guild={}, voice={}->{}, personaChanged={}",
                    guildId,
                    prevVoice,
                    newVoice,
                    personaChanged,
                )
                next.receive { message -> handleServerMessage(message) }
                    .exceptionally { err ->
                        if (!closed.get()) {
                            OhagiBot.logger.warn("Gemini Live スタイル変更後の受信切断: guild={}, err={}", guildId, err.message)
                            scheduleReconnect("post_style_switch_closed")
                        }
                        null
                    }
                Result.success(snapshot())
            } catch (e: Exception) {
                voiceName = prevVoice
                customPersona = prevPersona
                OhagiBot.logger.error("Gemini Live スタイル変更に失敗しました: guild={}, targetVoice={}", guildId, newVoice, e)
                Result.failure(e)
            } finally {
                reconnecting.set(false)
            }
        }

        private fun scheduleReconnect(trigger: String) {
            if (closed.get() || !reconnecting.compareAndSet(false, true)) return
            OhagiBot.scope.launch {
                try {
                    val old = asyncSession
                    asyncSession = null
                    runCatching { old?.close()?.get(3, TimeUnit.SECONDS) }
                    if (closed.get()) return@launch
                    delay(500L)
                    val cfg = buildConnectConfig(resumptionHandle)
                    val next = withContext(Dispatchers.IO) {
                        client.async.live.connect(model, cfg).get(20, TimeUnit.SECONDS)
                    }
                    if (closed.get()) {
                        runCatching { next.close() }
                        return@launch
                    }
                    asyncSession = next
                    reconnectCount++
                    OhagiBot.logger.info(
                        "Gemini Live セッションを再接続しました: guild={}, trigger={}, count={}, hasHandle={}",
                        guildId,
                        trigger,
                        reconnectCount,
                        !resumptionHandle.isNullOrBlank(),
                    )
                    next.receive { message -> handleServerMessage(message) }
                        .exceptionally { err ->
                            if (!closed.get()) {
                                OhagiBot.logger.warn("Gemini Live 再接続後の受信切断: guild={}, err={}", guildId, err.message)
                                scheduleReconnect("post_reconnect_closed")
                            }
                            null
                        }
                } catch (e: Exception) {
                    OhagiBot.logger.error("Gemini Live 自動再接続に失敗したためセッションを終了します: guild={}", guildId, e)
                    stopSession(
                        guildId = guildId,
                        reason = "Gemini Live API との接続が切断され再接続できなかったため、リアルタイムAI会話を終了しました。",
                        notify = true,
                    )
                } finally {
                    reconnecting.set(false)
                }
            }
        }

        private fun handleServerMessage(message: LiveServerMessage) {
            if (closed.get()) return

            message.usageMetadata().ifPresent { u ->
                val prompt = u.promptTokenCount().orElse(0).toLong()
                val resp = u.responseTokenCount().orElse(0).toLong()
                val thoughts = u.thoughtsTokenCount().orElse(0).toLong()
                val cached = u.cachedContentTokenCount().orElse(0).toLong()
                if (prompt > 0L || resp > 0L || thoughts > 0L) {
                    hasActualUsageMetadata.set(true)
                    actualPromptTokens.addAndGet(prompt)
                    actualResponseTokens.addAndGet(resp)
                    actualThoughtsTokens.addAndGet(thoughts)
                    actualCachedTokens.addAndGet(cached)
                }
            }

            message.sessionResumptionUpdate().ifPresent { update ->
                update.newHandle().ifPresent { h ->
                    if (h.isNotBlank()) {
                        resumptionHandle = h
                    }
                }
            }

            if (message.goAway().isPresent) {
                OhagiBot.logger.info("Gemini Live GoAway を受信したためシームレス再接続します: guild={}", guildId)
                scheduleReconnect("go_away")
            }

            message.serverContent().ifPresent { content ->
                if (content.interrupted().orElse(false)) {
                    sendHandler.clear()
                    return@ifPresent
                }

                content.modelTurn().ifPresent { turn ->
                    turn.parts().ifPresent { parts ->
                        for (part in parts) {
                            part.inlineData().flatMap(Blob::data).ifPresent { audioBytes ->
                                if (audioBytes.isNotEmpty()) {
                                    receivedAudioBytes.addAndGet(audioBytes.size.toLong())
                                    lastActivityAtMs.set(System.currentTimeMillis())
                                    sendHandler.enqueuePcm24kMonoLe(audioBytes)
                                }
                            }
                        }
                    }
                }

                if (content.turnComplete().orElse(false)) {
                    turnCount.incrementAndGet()
                    lastActivityAtMs.set(System.currentTimeMillis())
                }
            }
        }

        fun attachToGuildAudio(guild: Guild, voiceChannel: VoiceChannel) {
            val audioManager = guild.audioManager
            previousSendingHandler = audioManager.sendingHandler
            audioManager.sendingHandler = sendHandler
            CompositeAudioReceiveHandler.register(guild, RECEIVE_HANDLER_KEY, this)
            if (joinedByLive) {
                audioManager.openAudioConnection(voiceChannel)
            }
        }

        fun startWatchdog() {
            watchdogJob?.cancel()
            watchdogJob = OhagiBot.scope.launch {
                while (isActive && !closed.get()) {
                    delay(1_000L)
                    val now = System.currentTimeMillis()

                    // 1. 発話終了後（VAD_TAIL_MILLIS経過）に audioStreamEnd を送信して無音課金を完全停止
                    if (isSpeakingToApi.get()) {
                        val sinceVoiced = now - lastVoicedAtMs.get()
                        if (sinceVoiced >= VAD_TAIL_MILLIS && isSpeakingToApi.compareAndSet(true, false)) {
                            flushSendBufferAndEndStream()
                        }
                    }

                    // 2. Bot 発話中はアイドルタイマーを延長
                    if (sendHandler.isSpeaking()) {
                        lastActivityAtMs.set(now)
                    }

                    // 3. 人間メンバーがVCから全員退出して10秒経過したら自動終了
                    val emptySince = emptyVcSinceMs.get()
                    if (emptySince > 0L && (now - emptySince) >= 10_000L) {
                        stopSession(
                            guildId = guildId,
                            reason = "VCにメンバーがいなくなったため、コスト節約のためリアルタイムAI会話を自動終了しました。",
                            notify = true,
                        )
                        return@launch
                    }

                    // 4. 一定時間無音（発話・応答なし）で自動的に会話機能を無効化
                    val idleLimitMs = idleTimeoutMinutes * 60_000L
                    if ((now - lastActivityAtMs.get()) >= idleLimitMs) {
                        stopSession(
                            guildId = guildId,
                            reason = "${idleTimeoutMinutes}分間無音が続いたため、コスト節約のためリアルタイムAI会話を自動終了しました。",
                            notify = true,
                        )
                        return@launch
                    }

                    // 5. 1セッションの上限額キャップ到達で自動終了（コスト暴走防止）
                    if (maxCostJpy > 0) {
                        val currentJpy = snapshot().estimatedCostUsd * JPY_PER_USD
                        if (currentJpy >= maxCostJpy.toDouble()) {
                            stopSession(
                                guildId = guildId,
                                reason = "1セッションの上限額（約${maxCostJpy}円）に到達したため、コスト保護のためリアルタイムAI会話を自動終了しました。",
                                notify = true,
                            )
                            return@launch
                        }
                    }
                }
            }
        }

        override fun canReceiveCombined(): Boolean = true
        override fun canReceiveUser(): Boolean = true

        override fun handleUserAudio(userAudio: UserAudio) {
            if (closed.get() || muted.get()) return
            if (userAudio.user.isBot) return
            val pcm = userAudio.getAudioData(1.0)
            val rms = computeRms16Be(pcm)
            val threshold = if (sendHandler.isSpeaking()) {
                DEFAULT_VAD_RMS_THRESHOLD * ECHO_GUARD_RMS_MULTIPLIER
            } else {
                DEFAULT_VAD_RMS_THRESHOLD
            }
            if (rms >= threshold) {
                val now = System.currentTimeMillis()
                lastActivityAtMs.set(now)
                emptyVcSinceMs.set(0L)
                if (isSpeakingToApi.get()) {
                    lastVoicedAtMs.set(now)
                } else {
                    val streak = consecutiveVoicedFrames.incrementAndGet()
                    if (streak >= VAD_MIN_CONSECUTIVE_FRAMES) {
                        lastVoicedAtMs.set(now)
                        if (isSpeakingToApi.compareAndSet(false, true)) {
                            // 語頭欠けを防ぐため直前160ms分のリングバッファを先頭へ流し込む
                            synchronized(sendBufLock) {
                                for (pre in preRollRing) {
                                    sendPcm16kBuf.write(pre)
                                }
                                preRollRing.clear()
                            }
                        }
                    }
                }
            } else if (!isSpeakingToApi.get()) {
                consecutiveVoicedFrames.set(0L)
            }
        }

        override fun handleCombinedAudio(combinedAudio: CombinedAudio) {
            if (closed.get() || muted.get()) return
            val pcm48k = combinedAudio.getAudioData(1.0)
            val pcm16k = downsample48kStereoBeTo16kMonoLe(pcm48k)
            if (pcm16k.isEmpty()) return

            // 発話開始前は直近160msだけローカル保持し、Geminiへは一切送信しない（無音0トークン）
            if (!isSpeakingToApi.get()) {
                synchronized(sendBufLock) {
                    if (preRollRing.size >= VAD_PREROLL_FRAMES) {
                        preRollRing.removeFirst()
                    }
                    preRollRing.addLast(pcm16k)
                }
                return
            }

            val now = System.currentTimeMillis()
            if ((now - lastVoicedAtMs.get()) > VAD_TAIL_MILLIS) return

            val toSend: ByteArray? = synchronized(sendBufLock) {
                sendPcm16kBuf.write(pcm16k)
                if (sendPcm16kBuf.size() >= SEND_CHUNK_BYTES_16K) {
                    val bytes = sendPcm16kBuf.toByteArray()
                    sendPcm16kBuf.reset()
                    bytes
                } else {
                    null
                }
            }
            if (toSend != null) {
                sendAudioChunkToGemini(toSend)
            }
        }

        private fun flushSendBufferAndEndStream() {
            consecutiveVoicedFrames.set(0L)
            val remaining = synchronized(sendBufLock) {
                if (sendPcm16kBuf.size() > 0) {
                    val b = sendPcm16kBuf.toByteArray()
                    sendPcm16kBuf.reset()
                    b
                } else {
                    null
                }
            }
            if (remaining != null) {
                sendAudioChunkToGemini(remaining)
            }
            val s = asyncSession ?: return
            runCatching {
                s.sendRealtimeInput(
                    LiveSendRealtimeInputParameters.builder()
                        .audioStreamEnd(true)
                        .build()
                ).exceptionally { null }
            }
        }

        private fun sendAudioChunkToGemini(pcm16kLe: ByteArray) {
            val s = asyncSession ?: return
            sentAudioBytes.addAndGet(pcm16kLe.size.toLong())
            runCatching {
                s.sendRealtimeInput(
                    LiveSendRealtimeInputParameters.builder()
                        .audio(Blob.builder().mimeType("audio/pcm;rate=16000").data(pcm16kLe))
                        .build()
                ).exceptionally { err ->
                    if (!closed.get()) {
                        OhagiBot.logger.debug("Gemini Live 音声チャンク送信失敗: guild={}, err={}", guildId, err.message)
                    }
                    null
                }
            }
        }

        fun shutdown(forceDisconnectVc: Boolean = false, keepVcConnected: Boolean = false) {
            if (!closed.compareAndSet(false, true)) return
            watchdogJob?.cancel()
            watchdogJob = null
            sendHandler.clear()

            val s = asyncSession
            asyncSession = null
            runCatching { s?.close()?.get(3, TimeUnit.SECONDS) }

            val guild = runCatching { OhagiBot.jda.getGuildById(guildId) }.getOrNull()
            CompositeAudioReceiveHandler.unregister(guild, guildId, RECEIVE_HANDLER_KEY)
            if (guild != null) {
                val audioManager = guild.audioManager
                if (audioManager.sendingHandler === sendHandler) {
                    audioManager.sendingHandler = previousSendingHandler
                }
                if (!keepVcConnected) {
                    // 明示的な /live leave 時は確実に切断。
                    // 自動終了時は Live が参加した VC であり、TTS や Watch 自動参加で維持中でなければ切断する。
                    val hasTts = OhagiAudioManager.getAudioManager(guildId) != null
                    val watchAutoJoined = jp.simplespace.watch.WatchVoiceMonitor.isAutoJoined(guildId)
                    val shouldDisconnect = forceDisconnectVc || (joinedByLive && !hasTts && !watchAutoJoined)
                    if (shouldDisconnect) {
                        jp.simplespace.watch.WatchVoiceMonitor.detach(guildId)
                        runCatching { audioManager.closeAudioConnection() }
                    }
                }
            }
        }

        fun sendNotifyMessage(reason: String, snap: LiveSessionSnapshot) {
            val chId = notifyChannelId ?: return
            val guild = runCatching { OhagiBot.jda.getGuildById(guildId) }.getOrNull() ?: return
            val channel = guild.getTextChannelById(chId) ?: return
            val elapsedSec = ((System.currentTimeMillis() - snap.startedAtMs) / 1000L).coerceAtLeast(0L)
            val body = buildString {
                append("$reason\n\n")
                append("- **VC**: <#${snap.voiceChannelId}>\n")
                append("- **接続時間**: `${elapsedSec / 60}分${elapsedSec % 60}秒` | **会話ターン**: `${snap.turnCount}回`\n")
                append("- **送信音声（VAD後）**: `${String.format(Locale.US, "%.1f", snap.sentAudioSeconds)}秒` | **Bot発声**: `${String.format(Locale.US, "%.1f", snap.receivedAudioSeconds)}秒`\n")
                append("- **概算コスト**: **${formatCostJpy(snap.estimatedCostUsd)}**")
            }
            runCatching {
                channel.sendMessageComponents(
                    simpleTitleAndDescriptionContainer("🔇 VCリアルタイムAI会話を終了しました", body, Color(0x95, 0xA5, 0xA6))
                ).useComponentsV2().queue()
            }
        }
    }

    internal fun computeRms16Be(pcm: ByteArray): Double {
        if (pcm.size < 2) return 0.0
        var sumSq = 0.0
        val samples = pcm.size / 2
        var i = 0
        while (i + 1 < pcm.size) {
            val sample = ((pcm[i].toInt() shl 8) or (pcm[i + 1].toInt() and 0xFF)).toShort().toDouble()
            sumSq += sample * sample
            i += 2
        }
        return sqrt(sumSq / samples.coerceAtLeast(1))
    }

    /**
     * JDA 受信 PCM (48kHz / 16bit Signed Big-Endian / Stereo) を
     * Gemini Live 入力 PCM (16kHz / 16bit Signed Little-Endian / Mono) へ変換する。
     */
    internal fun downsample48kStereoBeTo16kMonoLe(pcm48kStereoBe: ByteArray): ByteArray {
        val outSamples = pcm48kStereoBe.size / 12
        if (outSamples <= 0) return ByteArray(0)
        val out = ByteArray(outSamples * 2)
        var inOffset = 0
        var outOffset = 0
        for (s in 0 until outSamples) {
            var acc = 0
            for (k in 0 until 3) {
                val base = inOffset + k * 4
                val left = ((pcm48kStereoBe[base].toInt() shl 8) or (pcm48kStereoBe[base + 1].toInt() and 0xFF)).toShort().toInt()
                val right = ((pcm48kStereoBe[base + 2].toInt() shl 8) or (pcm48kStereoBe[base + 3].toInt() and 0xFF)).toShort().toInt()
                acc += (left + right) / 2
            }
            val mono = (acc / 3).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
            out[outOffset++] = (mono and 0xFF).toByte()
            out[outOffset++] = ((mono shr 8) and 0xFF).toByte()
            inOffset += 12
        }
        return out
    }
}

package jp.simplespace.watch

import jp.simplespace.ai.ModerationAttachment
import jp.simplespace.ai.ModerationEvaluationRequest
import jp.simplespace.db.AiTaskType
import jp.simplespace.db.WatchCycleStatus
import jp.simplespace.db.WatchVcConfig
import jp.simplespace.discord.OhagiBot
import jp.simplespace.discord.voice.CompositeAudioReceiveHandler
import jp.simplespace.watchAiService
import jp.simplespace.watchConfigService
import jp.simplespace.watchCycleService
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import net.dv8tion.jda.api.JDA
import net.dv8tion.jda.api.audio.AudioReceiveHandler
import net.dv8tion.jda.api.audio.CombinedAudio
import net.dv8tion.jda.api.audio.UserAudio
import net.dv8tion.jda.api.entities.Guild
import net.dv8tion.jda.api.events.guild.voice.GuildVoiceUpdateEvent
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.sqrt

/**
 * VC内の監視対象ユーザーの発話をVADで自動切り出しし、
 * 連続発話バッチ化＋前後ミックス音声コンテキスト（他メンバー無音時は省略）で
 * Geminiマルチモーダル評価を行う本番VC監視マネージャ。
 */
object WatchVoiceMonitor {
    private const val PRE_CONTEXT_MILLIS = 5_000L
    private const val POST_CONTEXT_MILLIS = 2_000L
    private const val RING_BUFFER_MAX_FRAMES = 1750 // 約35秒 (20ms/frame)
    private const val TARGET_CACHE_REFRESH_MILLIS = 15_000L
    private const val MAX_USER_PCM_BYTES = 192_000 * 32 // 約32秒上限 (48kHz stereo 16bit)
    private const val USER_PREROLL_FRAMES = 6 // 発話開始直前120msを先頭補完（語頭の子音欠け防止）
    private const val MAX_GAP_SILENCE_FRAMES = 75 // 発話間の無音パディング上限 (1.5秒)
    private val SILENCE_FRAME_48K_STEREO = ByteArray(3840) // 20ms silence @ 48kHz stereo 16bit

    private val sessions = ConcurrentHashMap<String, GuildVoiceSession>()
    private val autoJoinedGuilds = ConcurrentHashMap.newKeySet<String>()

    data class SessionStats(
        val receivedUserFrames: Long,
        val receivedTargetVoicedFrames: Long,
        val evaluatedChunks: Long,
        val droppedShortChunks: Long,
    )

    fun isMonitoring(guildId: String): Boolean = sessions.containsKey(guildId)

    fun isAutoJoined(guildId: String): Boolean = guildId in autoJoinedGuilds

    fun getSessionStats(guildId: String): SessionStats? = sessions[guildId]?.snapshotStats()

    /**
     * Bot起動時に、VC監視が有効なサーバーの接続状態復元および自動参加を行う。
     */
    fun restoreOnReady(jda: JDA) {
        OhagiBot.scope.launch {
            jda.guilds.forEach { guild ->
                runCatching {
                    if (!WatchPermissions.isFeatureEnabled(guild.id)) return@forEach
                    val vcCfg = watchConfigService.getVcConfig(guild.id)
                    if (!vcCfg.enabled) return@forEach
                    if (guild.audioManager.isConnected || guild.selfMember.voiceState?.inAudioChannel() == true) {
                        attachIfEnabled(guild, forceAttach = true)
                    } else if (vcCfg.autoJoin) {
                        autoJoinIfTargetPresent(guild)
                    }
                }.onFailure {
                    OhagiBot.logger.warn("VC監視の起動時復元に失敗しました: guild={}", guild.id, it)
                }
            }
        }
    }

    /**
     * VC監視が有効なサーバーでBotがVC接続中（または接続開始直後）であれば受信ハンドラをアタッチする。
     * openAudioConnection() 直後は JDA の isConnected / connectedChannel がまだ false / null のため、
     * 接続開始元からは forceAttach = true で呼び出すこと。
     */
    fun attachIfEnabled(guild: Guild, forceAttach: Boolean = false) {
        if (!WatchPermissions.isFeatureEnabled(guild.id)) return
        val vcCfg = watchConfigService.getVcConfig(guild.id)
        if (!vcCfg.enabled) return
        val inVoice = forceAttach ||
            guild.audioManager.isConnected ||
            guild.audioManager.connectedChannel != null ||
            guild.selfMember.voiceState?.inAudioChannel() == true
        if (!inVoice) return

        val existing = sessions[guild.id]
        if (existing != null) {
            CompositeAudioReceiveHandler.register(guild, "watch_vc_monitor", existing)
            return
        }

        val session = GuildVoiceSession(guild.id)
        sessions[guild.id] = session
        CompositeAudioReceiveHandler.register(guild, "watch_vc_monitor", session)
        session.startTicker()
        OhagiBot.logger.info(
            "VC音声監視を開始しました: guild={}, vc={}, minSpeechMs={}, rmsThreshold={}",
            guild.id,
            guild.audioManager.connectedChannel?.name ?: guild.selfMember.voiceState?.channel?.name ?: "(接続中)",
            vcCfg.minSpeechMs,
            vcCfg.rmsThreshold,
        )
    }

    /**
     * 既にVC内にいるアクティブ監視対象ユーザーを探し、autoJoinが有効なら自動参加する。
     */
    fun autoJoinIfTargetPresent(guild: Guild): Boolean {
        if (!WatchPermissions.isFeatureEnabled(guild.id)) return false
        val vcCfg = watchConfigService.getVcConfig(guild.id)
        if (!vcCfg.enabled || !vcCfg.autoJoin) return false
        val audioManager = guild.audioManager
        if (audioManager.isConnected || audioManager.connectedChannel != null || guild.selfMember.voiceState?.inAudioChannel() == true) {
            attachIfEnabled(guild, forceAttach = true)
            return false
        }

        val activeTargets = watchConfigService.listTargets(guild.id, activeOnly = true)
            .filter { t ->
                val cycle = t.currentCycleId?.let { watchCycleService.getCycleById(it) }
                cycle?.status == WatchCycleStatus.ACTIVE
            }
            .map { it.userId }
            .toSet()
        if (activeTargets.isEmpty()) return false

        val targetVc = guild.voiceChannels.firstOrNull { vc ->
            vc.members.any { !it.user.isBot && it.id in activeTargets }
        } ?: return false

        return runCatching {
            audioManager.openAudioConnection(targetVc)
            autoJoinedGuilds += guild.id
            attachIfEnabled(guild, forceAttach = true)
            OhagiBot.logger.info("既存VC内の監視対象ユーザーを検知し自動接続しました: guild={}, vc={}", guild.id, targetVc.name)
            true
        }.onFailure {
            OhagiBot.logger.warn("VC自動接続に失敗しました: guild={}, vc={}", guild.id, targetVc.id, it)
        }.getOrDefault(false)
    }

    fun detach(guildId: String, closeIfAutoJoined: Boolean = false) {
        val session = sessions.remove(guildId)
        session?.stop()
        val guild = runCatching { OhagiBot.jda.getGuildById(guildId) }.getOrNull()
        CompositeAudioReceiveHandler.unregister(guild, guildId, "watch_vc_monitor")
        if (guild != null) {
            if (closeIfAutoJoined && autoJoinedGuilds.remove(guildId)) {
                guild.audioManager.closeAudioConnection()
            }
        } else {
            autoJoinedGuilds.remove(guildId)
        }
        if (session != null) {
            OhagiBot.logger.info("VC音声監視を停止しました: guild={}", guildId)
        }
    }

    fun onGuildVoiceUpdate(event: GuildVoiceUpdateEvent) {
        val guild = event.guild
        val selfId = event.jda.selfUser.id

        // Bot自身がVCから切断された場合はクリーンアップ
        if (event.member.id == selfId) {
            if (event.channelJoined == null) {
                autoJoinedGuilds.remove(guild.id)
                detach(guild.id)
            } else {
                attachIfEnabled(guild, forceAttach = true)
            }
            return
        }

        if (!WatchPermissions.isFeatureEnabled(guild.id)) return
        val vcCfg = watchConfigService.getVcConfig(guild.id)
        if (!vcCfg.enabled) return

        val joinedChannel = event.channelJoined
        val leftChannel = event.channelLeft
        val audioManager = guild.audioManager

        // 自動参加: 監視対象ユーザーがVCに入り、BotがまだどのVCにも入っていない場合
        if (vcCfg.autoJoin && joinedChannel != null && !audioManager.isConnected && audioManager.connectedChannel == null && guild.selfMember.voiceState?.inAudioChannel() != true) {
            val target = watchConfigService.getTarget(guild.id, event.member.id, activeOnly = true)
            val cycle = target?.currentCycleId?.let { watchCycleService.getCycleById(it) }
            if (target != null && cycle?.status == WatchCycleStatus.ACTIVE) {
                runCatching {
                    audioManager.openAudioConnection(joinedChannel)
                    autoJoinedGuilds += guild.id
                    attachIfEnabled(guild, forceAttach = true)
                    OhagiBot.logger.info(
                        "監視対象ユーザーのVC参加を検知し自動接続しました: guild={}, vc={}, user={}",
                        guild.id,
                        joinedChannel.name,
                        event.member.id,
                    )
                }.onFailure {
                    OhagiBot.logger.warn("VC自動接続に失敗しました: guild={}, vc={}", guild.id, joinedChannel.id, it)
                }
            }
        }

        // 自動退出: Botが自動参加していたVCにアクティブ監視対象ユーザーが誰もいなくなった場合
        if (leftChannel != null && guild.id in autoJoinedGuilds) {
            val connected = audioManager.connectedChannel
            if (connected != null && connected.id == leftChannel.id) {
                val activeTargetIds = watchConfigService.listTargets(guild.id, activeOnly = true)
                    .map { it.userId }
                    .toSet()
                val remainingTargets = connected.members.any { !it.user.isBot && it.id in activeTargetIds }
                if (!remainingTargets) {
                    OhagiBot.logger.info("監視対象ユーザーがVCから退出したため自動切断します: guild={}, vc={}", guild.id, connected.name)
                    detach(guild.id, closeIfAutoJoined = true)
                }
            }
        }
    }

    private data class CombinedFrame(
        val timestampMs: Long,
        val pcm: ByteArray,
    )

    private class TargetSpeechBuffer(
        val userId: String,
        val startMs: Long,
    ) {
        var lastVoicedMs: Long = startMs
        var lastFrameMs: Long = startMs
        var voicedFrames: Int = 0
        val pcmOut = ByteArrayOutputStream()
    }

    private data class FlushedSpeechChunk(
        val userId: String,
        val startMs: Long,
        val endMs: Long,
        val voicedMs: Int,
        val targetPcm: ByteArray,
        val combinedMixPcm: ByteArray?,
        val otherSpeakerNames: List<String>,
    )

    private class GuildVoiceSession(private val guildId: String) : AudioReceiveHandler {
        private val combinedLock = Any()
        private val combinedRing = ArrayDeque<CombinedFrame>(RING_BUFFER_MAX_FRAMES + 16)
        private val otherVoiceTimestamps = ArrayDeque<Pair<Long, String>>(256)

        private val speechBuffers = ConcurrentHashMap<String, TargetSpeechBuffer>()
        private val userPreRolls = ConcurrentHashMap<String, ArrayDeque<ByteArray>>()
        private val cachedTargetUserIds = AtomicLong(0L)
        @Volatile
        private var targetUserIdSet: Set<String> = emptySet()
        private var tickerJob: Job? = null

        private val receivedUserFrames = AtomicLong(0L)
        private val receivedTargetVoicedFrames = AtomicLong(0L)
        private val evaluatedChunks = AtomicLong(0L)
        private val droppedShortChunks = AtomicLong(0L)

        fun snapshotStats(): SessionStats = SessionStats(
            receivedUserFrames = receivedUserFrames.get(),
            receivedTargetVoicedFrames = receivedTargetVoicedFrames.get(),
            evaluatedChunks = evaluatedChunks.get(),
            droppedShortChunks = droppedShortChunks.get(),
        )

        override fun canReceiveCombined(): Boolean = true
        override fun canReceiveUser(): Boolean = true

        fun startTicker() {
            tickerJob?.cancel()
            tickerJob = OhagiBot.scope.launch {
                while (isActive) {
                    delay(500L)
                    flushExpiredBuffers()
                }
            }
        }

        fun stop() {
            tickerJob?.cancel()
            tickerJob = null
            speechBuffers.clear()
            userPreRolls.clear()
            synchronized(combinedLock) {
                combinedRing.clear()
                otherVoiceTimestamps.clear()
            }
        }

        private fun getActiveTargetUserIds(now: Long): Set<String> {
            val last = cachedTargetUserIds.get()
            if (now - last > TARGET_CACHE_REFRESH_MILLIS && cachedTargetUserIds.compareAndSet(last, now)) {
                targetUserIdSet = runCatching {
                    watchConfigService.listTargets(guildId, activeOnly = true).map { it.userId }.toSet()
                }.getOrDefault(targetUserIdSet)
            }
            return targetUserIdSet
        }

        override fun handleCombinedAudio(combinedAudio: CombinedAudio) {
            val now = System.currentTimeMillis()
            val pcm = combinedAudio.getAudioData(1.0)
            synchronized(combinedLock) {
                if (combinedRing.size >= RING_BUFFER_MAX_FRAMES) {
                    combinedRing.removeFirst()
                }
                combinedRing.addLast(CombinedFrame(now, pcm))
            }
        }

        override fun handleUserAudio(userAudio: UserAudio) {
            val user = userAudio.user
            if (user.isBot) return
            val now = System.currentTimeMillis()
            val vcCfg = watchConfigService.getVcConfig(guildId)
            if (!vcCfg.enabled) return

            val pcm = userAudio.getAudioData(1.0)
            val rms = computeRms16Be(pcm)
            val isVoiced = rms >= vcCfg.rmsThreshold
            val activeTargets = getActiveTargetUserIds(now)
            if (receivedUserFrames.incrementAndGet() == 1L) {
                OhagiBot.logger.info(
                    "VC音声パケットを初回受信しました: guild={}, user={}, isTarget={}, rms={}",
                    guildId,
                    user.id,
                    user.id in activeTargets,
                    String.format(Locale.US, "%.1f", rms),
                )
            }

            if (user.id !in activeTargets) {
                if (isVoiced) {
                    synchronized(combinedLock) {
                        if (otherVoiceTimestamps.size >= 250) {
                            otherVoiceTimestamps.removeFirst()
                        }
                        otherVoiceTimestamps.addLast(now to user.effectiveName)
                    }
                }
                return
            }

            if (isVoiced) {
                receivedTargetVoicedFrames.incrementAndGet()
                var createdNew = false
                val buf = speechBuffers.computeIfAbsent(user.id) {
                    createdNew = true
                    TargetSpeechBuffer(user.id, now)
                }
                synchronized(buf) {
                    if (createdNew) {
                        // 語頭の子音欠けを防ぐため直前120ms分のプリロール音声を先頭へ補完
                        val preRoll = userPreRolls.remove(user.id)
                        if (preRoll != null) {
                            synchronized(preRoll) {
                                for (pre in preRoll) {
                                    if (buf.pcmOut.size() < MAX_USER_PCM_BYTES) {
                                        buf.pcmOut.write(pre)
                                    }
                                }
                                preRoll.clear()
                            }
                        }
                    } else {
                        // パケット途切れ（発話間の無音）があった場合は実時間分の無音フレームを補完してツギハギを防ぐ
                        val gapMs = now - buf.lastFrameMs
                        if (gapMs > 40L) {
                            val padFrames = ((gapMs - 20L) / 20L).toInt().coerceIn(0, MAX_GAP_SILENCE_FRAMES)
                            for (i in 0 until padFrames) {
                                if (buf.pcmOut.size() >= MAX_USER_PCM_BYTES) break
                                buf.pcmOut.write(SILENCE_FRAME_48K_STEREO)
                            }
                        }
                    }
                    buf.lastVoicedMs = now
                    buf.lastFrameMs = now
                    buf.voicedFrames++
                    if (buf.pcmOut.size() < MAX_USER_PCM_BYTES) {
                        buf.pcmOut.write(pcm)
                    }
                }
            } else {
                // 発話中の短い息継ぎ・無音は自然な音声としてそのまま保持（無音フラッシュ前まで）
                val existing = speechBuffers[user.id]
                if (existing != null) {
                    synchronized(existing) {
                        if (now - existing.lastVoicedMs < vcCfg.silenceFlushMs && existing.pcmOut.size() < MAX_USER_PCM_BYTES) {
                            val gapMs = now - existing.lastFrameMs
                            if (gapMs > 40L) {
                                val padFrames = ((gapMs - 20L) / 20L).toInt().coerceIn(0, MAX_GAP_SILENCE_FRAMES)
                                for (i in 0 until padFrames) {
                                    if (existing.pcmOut.size() >= MAX_USER_PCM_BYTES) break
                                    existing.pcmOut.write(SILENCE_FRAME_48K_STEREO)
                                }
                            }
                            existing.lastFrameMs = now
                            existing.pcmOut.write(pcm)
                        }
                    }
                } else {
                    // 発話開始前の直前120msをローカルリングに保持
                    val ring = userPreRolls.computeIfAbsent(user.id) { ArrayDeque(USER_PREROLL_FRAMES + 2) }
                    synchronized(ring) {
                        if (ring.size >= USER_PREROLL_FRAMES) {
                            ring.removeFirst()
                        }
                        ring.addLast(pcm)
                    }
                }
            }
        }

        private fun flushExpiredBuffers() {
            val now = System.currentTimeMillis()
            val vcCfg = watchConfigService.getVcConfig(guildId)
            val maxChunkMs = vcCfg.maxChunkSeconds * 1000L
            val toEvaluate = mutableListOf<FlushedSpeechChunk>()

            for ((uid, buf) in speechBuffers) {
                val shouldFlush = synchronized(buf) {
                    (now - buf.lastVoicedMs >= vcCfg.silenceFlushMs) ||
                        (now - buf.startMs >= maxChunkMs)
                }
                if (!shouldFlush) continue
                val removed = speechBuffers.remove(uid) ?: continue
                val chunk = synchronized(removed) {
                    val voicedMs = removed.voicedFrames * 20
                    if (voicedMs < vcCfg.minSpeechMs || removed.pcmOut.size() == 0) {
                        droppedShortChunks.incrementAndGet()
                        OhagiBot.logger.info(
                            "VC音声チャンクを最小発話時間未満のためスキップ: guild={}, user={}, voicedMs={}ms < minSpeechMs={}ms",
                            guildId,
                            removed.userId,
                            voicedMs,
                            vcCfg.minSpeechMs,
                        )
                        null
                    } else {
                        val windowStart = removed.startMs - PRE_CONTEXT_MILLIS
                        val windowEnd = (removed.lastVoicedMs + POST_CONTEXT_MILLIS).coerceAtMost(now)
                        val (mixPcm, speakers) = extractContextMixIfOtherSpoke(windowStart, windowEnd)
                        FlushedSpeechChunk(
                            userId = removed.userId,
                            startMs = removed.startMs,
                            endMs = removed.lastVoicedMs,
                            voicedMs = voicedMs,
                            targetPcm = removed.pcmOut.toByteArray(),
                            combinedMixPcm = mixPcm,
                            otherSpeakerNames = speakers,
                        )
                    }
                }
                if (chunk != null) {
                    toEvaluate += chunk
                }
            }

            toEvaluate.forEach { chunk ->
                evaluatedChunks.incrementAndGet()
                OhagiBot.scope.launch {
                    evaluateVoiceChunk(guildId, chunk)
                }
            }
        }

        /**
         * コスト最適化: 対象の発話前後ウィンドウ内に他メンバーの有音発話がある場合のみ
         * VC全体のミックス音声を切り出す。他メンバーが無音なら null を返して音声トークンを節約する。
         */
        private fun extractContextMixIfOtherSpoke(windowStart: Long, windowEnd: Long): Pair<ByteArray?, List<String>> {
            synchronized(combinedLock) {
                val speakers = otherVoiceTimestamps
                    .asSequence()
                    .filter { (ts, _) -> ts in windowStart..windowEnd }
                    .map { it.second }
                    .distinct()
                    .take(5)
                    .toList()
                if (speakers.isEmpty()) {
                    return null to emptyList()
                }
                val out = ByteArrayOutputStream()
                for (frame in combinedRing) {
                    if (frame.timestampMs in windowStart..windowEnd) {
                        out.write(frame.pcm)
                    }
                }
                val bytes = out.toByteArray()
                return (bytes.takeIf { it.isNotEmpty() }) to speakers
            }
        }
    }

    private suspend fun evaluateVoiceChunk(guildId: String, chunk: FlushedSpeechChunk) {
        val aiClient = OhagiBot.aiModerationClient
        if (aiClient == null || !aiClient.isConfigured) {
            OhagiBot.logger.warn("VC音声評価スキップ: Geminiクライアント未設定 guild={}", guildId)
            return
        }

        val guild = OhagiBot.jda.getGuildById(guildId) ?: return
        if (!WatchPermissions.isFeatureEnabled(guild.id)) return
        val config = watchConfigService.getOrCreateConfig(guild.id)
        if (!config.aiEnabled) {
            OhagiBot.logger.info("VC音声評価スキップ: サーバーのAI監視がOFF guild={}", guild.id)
            return
        }

        val target = watchConfigService.getTarget(guild.id, chunk.userId, activeOnly = true) ?: return
        val cycle = target.currentCycleId?.let { watchCycleService.getCycleById(it) } ?: return
        if (cycle.status != WatchCycleStatus.ACTIVE) return

        val vc = guild.audioManager.connectedChannel ?: guild.selfMember.voiceState?.channel
        val vcName = vc?.name ?: "VC"
        val vcId = vc?.id

        val targetWav = pcm48kStereoBeToWav16kMonoLe(chunk.targetPcm)
        if (targetWav.size <= 44) return

        val targetDisplayName = guild.getMemberById(target.userId)?.effectiveName
            ?: guild.jda.getUserById(target.userId)?.effectiveName
            ?: target.userId

        val attachments = mutableListOf(
            ModerationAttachment(
                fileName = "vc_target_speech.wav [審査・処罰対象: 監視対象ユーザー(${targetDisplayName})本人の単独音声]",
                mimeType = "audio/wav",
                sizeBytes = targetWav.size.toLong(),
                bytes = targetWav,
            )
        )
        val mixPcm = chunk.combinedMixPcm
        val hasContextMix = mixPcm != null && mixPcm.isNotEmpty()
        if (hasContextMix) {
            val mixWav = pcm48kStereoBeToWav16kMonoLe(mixPcm)
            if (mixWav.size > 44) {
                attachments += ModerationAttachment(
                    fileName = "vc_context_mix.wav [文脈参考のみ・処罰対象外: 他メンバー含むVC全体ミックス]",
                    mimeType = "audio/wav",
                    sizeBytes = mixWav.size.toLong(),
                    bytes = mixWav,
                )
            }
        }

        val rules = watchAiService.listRulesForEvaluation(guild.id, target.id)
        val feedbacks = watchAiService.getFewShotFeedbacks(guild.id, target.id, limit = 12)
        val taskCfg = watchAiService.getTaskConfig(guild.id, AiTaskType.VC_MODERATION)
            ?: watchAiService.getTaskConfig(guild.id, AiTaskType.MODERATION)

        val durationSec = String.format(Locale.US, "%.1f", chunk.voicedMs / 1000.0)
        val triggerNote = buildString {
            append("これはVC（#${vcName}）内での音声発話の審査です。\n")
            append("- 【審査・処罰対象】添付1の `vc_target_speech.wav` のみが監視対象ユーザー本人（${targetDisplayName}）の単独音声（有音約${durationSec}秒）です。\n")
            append("- まず添付1（本人単独音声）を正確に聴き取り、本人がサーバー固有のNGルールに該当する発言を**明確に**しているか審査してください。\n")
            append("- 【空耳・誤判定防止（重要）】VC音声のノイズ・音割れ・ため息・咳払い・笑い声・自然な相槌（「うん」「うーん」「あー」「おー」「ふぅ」「うわ」等）や不明瞭な発音を、NGルールに例示されている短い語句（例：「うゆ」等）に無理やり当てはめて空耳判定してはいけません。文脈上明らかに意図的な違反・禁止ワードの発音であると高い確信を持って明確に聴き取れた場合のみ違反とし、少しでも曖昧・不確かな場合は必ず `violations: []` にしてください。\n")
            if (hasContextMix) {
                append("- 【文脈参考のみ・処罰対象外】添付2の `vc_context_mix.wav` は発話の直前〜直後を含むVC全体の会話ミックス音声（周囲話者: ${chunk.otherSpeakerNames.joinToString(", ")}）です。\n")
                append("- 【厳守】添付2は声のトーン・笑い声・周囲の掛け合いから冗談か本気かを判断する文脈参考のみに使用してください。添付1（本人単独音声）に聞こえず、添付2にしか含まれていない他メンバーの暴言・禁止ワード・NG発言は、絶対に監視対象ユーザーの違反として出力しないでください。\n")
            }
            append("- 違反を検知した場合は、`reason_ja` に添付1から聴き取った本人の該当発言を短く引用しつつ理由を30文字以内で記述してください。")
        }

        val evalReq = ModerationEvaluationRequest(
            guildName = guild.name,
            channelName = "VC:$vcName",
            targetUserId = target.userId,
            targetDisplayName = targetDisplayName,
            personaNote = target.personaNote,
            rules = rules,
            feedbacks = feedbacks,
            contextMessages = emptyList(),
            targetMessages = listOf("[VC音声発話 (${durationSec}秒)] 添付音声を聴き取ってサーバールールに基づき審査してください。"),
            attachments = attachments,
            triggerNote = triggerNote,
            taskType = AiTaskType.VC_MODERATION,
            overrideModel = taskCfg?.modelName,
            overrideThinkingLevel = taskCfg?.thinkingLevel,
            guildId = guild.id,
        )

        OhagiBot.logger.info(
            "VC音声バッチ評価を実行: guild={}, vc={}, user={}, voicedMs={}, targetWavBytes={}, withContextMix={}",
            guild.id,
            vcName,
            target.userId,
            chunk.voicedMs,
            targetWav.size,
            hasContextMix,
        )

        val (result, rawJson) = aiClient.evaluate(evalReq) ?: return
        val detectedViolations = result.resolvedViolations()
        OhagiBot.logger.info(
            "VC音声バッチ評価結果: guild={}, vc={}, user={}, violations={}, rawJson={}",
            guild.id,
            vcName,
            target.userId,
            detectedViolations.size,
            rawJson.take(300),
        )
        if (detectedViolations.isEmpty()) return

        val entries = detectedViolations.mapNotNull { v ->
            val delta = v.computeFinalDelta(config.aiSensitivity, config.aiMaxDeltaPerEval)
            if (delta <= 0.0) return@mapNotNull null
            BatchViolationEntry(
                delta = delta,
                category = v.category.take(32),
                reason = "[VC] ${v.reasonJa.ifBlank { "VC内での不適切発言を検知" }}",
                sourceChannelId = vcId,
                sourceMessageId = null,
                sourceMessageExcerpt = "[VC:#$vcName / ${durationSec}秒] ${v.reasonJa}".take(500),
                aiRawJson = rawJson,
            )
        }
        if (entries.isEmpty()) return

        val applied = WatchOrchestrator.applyBatchViolations(guild, target, entries) ?: return
        val (_, recordedEvents) = applied
        val representative = recordedEvents.maxByOrNull { it.delta } ?: recordedEvents.last()

        if (!watchConfigService.isHiddenTarget(target.id) && result.suggestBanTicket) {
            val rawVictimId = result.victimUserId?.trim()?.takeIf { it.isNotEmpty() && it != target.userId }
            val resolvedVictimId = rawVictimId?.takeIf { guild.getMemberById(it) != null }
            val ticketReason = result.ticketReasonJa?.takeIf { it.isNotBlank() }
                ?: representative.reason
                ?: if (resolvedVictimId != null) "VC内での特定メンバーへの重大な問題発言" else "VC内での重大なルール違反・問題発言"
            BanTicketService.handleAiTicketSuggestion(
                guild = guild,
                target = target,
                victimUserId = resolvedVictimId,
                reason = ticketReason,
                sourceScoreEventId = representative.id,
                excerpt = "[VC:#$vcName] ${representative.reason ?: ""}".take(300),
            )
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
     * JDA受信PCM (48kHz / 16bit Signed Big-Endian / Stereo) を
     * 16kHz / 16bit Signed Little-Endian / Mono の WAV バイト列へ変換する。
     */
    internal fun pcm48kStereoBeToWav16kMonoLe(pcm48kStereoBe: ByteArray): ByteArray {
        val outSamples = pcm48kStereoBe.size / 12
        val dataSize = outSamples * 2
        val out = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)

        out.put("RIFF".toByteArray(Charsets.US_ASCII))
        out.putInt(36 + dataSize)
        out.put("WAVE".toByteArray(Charsets.US_ASCII))
        out.put("fmt ".toByteArray(Charsets.US_ASCII))
        out.putInt(16)
        out.putShort(1)
        out.putShort(1)
        out.putInt(16000)
        out.putInt(16000 * 2)
        out.putShort(2)
        out.putShort(16)
        out.put("data".toByteArray(Charsets.US_ASCII))
        out.putInt(dataSize)

        var offset = 0
        for (s in 0 until outSamples) {
            var acc = 0
            for (k in 0 until 3) {
                val base = offset + k * 4
                val left = ((pcm48kStereoBe[base].toInt() shl 8) or (pcm48kStereoBe[base + 1].toInt() and 0xFF)).toShort().toInt()
                val right = ((pcm48kStereoBe[base + 2].toInt() shl 8) or (pcm48kStereoBe[base + 3].toInt() and 0xFF)).toShort().toInt()
                acc += (left + right) / 2
            }
            val monoSample = (acc / 3).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            out.putShort(monoSample)
            offset += 12
        }
        return out.array()
    }
}

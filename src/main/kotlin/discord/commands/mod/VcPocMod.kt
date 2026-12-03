package bot.command.slash.mod

import com.jagrosh.jdautilities.command.SlashCommand
import com.jagrosh.jdautilities.command.SlashCommandEvent
import jp.simplespace.ai.ModerationAttachment
import jp.simplespace.ai.ModerationEvaluationRequest
import jp.simplespace.discord.OhagiBot
import jp.simplespace.discord.utils.simpleTitleAndDescriptionContainer
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import net.dv8tion.jda.api.audio.AudioReceiveHandler
import net.dv8tion.jda.api.audio.UserAudio
import net.dv8tion.jda.api.interactions.commands.OptionType
import net.dv8tion.jda.api.interactions.commands.build.OptionData
import net.dv8tion.jda.api.utils.FileUpload
import java.awt.Color
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.sqrt

/**
 * VC音声受信（DAVE E2EE環境下での AudioReceiveHandler 動作）検証用の一時PoCコマンド。
 * 動作確認完了後、本番VC監視実装時に削除する。
 */
class VcPocMod : SlashCommand() {
    init {
        name = "vc-poc"
        help = "[PoC] VCの音声受信・WAV変換（・任意でGemini認識）を短時間テストします。"
        ownerCommand = true
        options = listOf(
            OptionData(OptionType.INTEGER, "seconds", "録音テスト秒数（3〜15秒、デフォルト5秒）", false)
                .setRequiredRange(3, 15),
            OptionData(OptionType.USER, "user", "WAV録音対象ユーザー（省略時はコマンド実行者本人）", false),
            OptionData(OptionType.BOOLEAN, "test_gemini", "true で録音WAVをGeminiへ送る簡易認識テストも実行", false),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val guild = event.guild
        if (guild == null) {
            event.replyComponents(simpleTitleAndDescriptionContainer("エラー", "サーバー内で実行してください。", Color.RED))
                .useComponentsV2().setEphemeral(true).queue()
            return
        }

        val seconds = event.getOption("seconds")?.asInt?.coerceIn(3, 15) ?: 5
        val targetUser = event.getOption("user")?.asUser ?: event.user
        val testGemini = event.getOption("test_gemini")?.asBoolean ?: false

        val audioManager = guild.audioManager
        val alreadyConnected = audioManager.isConnected
        val memberChannel = event.member?.voiceState?.channel
        val vc = audioManager.connectedChannel ?: memberChannel
        if (vc == null) {
            event.replyComponents(
                simpleTitleAndDescriptionContainer(
                    "VC未参加",
                    "先にVCへ参加するか、Botを `/join` でVCへ参加させてから実行してください。",
                    Color.ORANGE,
                )
            ).useComponentsV2().setEphemeral(true).queue()
            return
        }

        event.deferReply(true).queue { hook ->
            OhagiBot.scope.launch {
                val previousHandler = audioManager.receivingHandler
                val statsByUser = ConcurrentHashMap<String, UserAudioStats>()
                val targetPcmBuffer = ByteArrayOutputStream()
                val bufferLock = Any()

                val pocHandler = object : AudioReceiveHandler {
                    override fun canReceiveCombined(): Boolean = false
                    override fun canReceiveUser(): Boolean = true

                    override fun handleUserAudio(userAudio: UserAudio) {
                        val uid = userAudio.user.id
                        val pcm = userAudio.getAudioData(1.0)
                        val rms = computeRms16Be(pcm)
                        val stats = statsByUser.computeIfAbsent(uid) {
                            UserAudioStats(userName = userAudio.user.effectiveName)
                        }
                        stats.frames.incrementAndGet()
                        if (rms >= 150.0) stats.voicedFrames.incrementAndGet()
                        stats.updateMaxRms(rms)

                        if (uid == targetUser.id) {
                            synchronized(bufferLock) {
                                // 最大15秒分 (48kHz stereo 16bit = 192,000 bytes/sec)
                                if (targetPcmBuffer.size() < 192_000 * 16) {
                                    targetPcmBuffer.write(pcm)
                                }
                            }
                        }
                    }
                }

                try {
                    if (!alreadyConnected) {
                        audioManager.openAudioConnection(vc)
                        // 接続確立・DAVEハンドシェイク待ち（最大4秒）
                        repeat(20) {
                            if (audioManager.isConnected) return@repeat
                            delay(200L)
                        }
                    }
                    audioManager.receivingHandler = pocHandler
                    delay(seconds * 1000L)
                } finally {
                    audioManager.receivingHandler = previousHandler
                    if (!alreadyConnected) {
                        audioManager.closeAudioConnection()
                    }
                }

                val rawPcm = synchronized(bufferLock) { targetPcmBuffer.toByteArray() }
                val wavBytes = if (rawPcm.isNotEmpty()) pcm48kStereoBeToWav16kMonoLe(rawPcm) else ByteArray(0)

                var geminiNote = ""
                if (testGemini && wavBytes.isNotEmpty()) {
                    val aiClient = OhagiBot.aiModerationClient
                    if (aiClient != null && aiClient.isConfigured) {
                        val eval = aiClient.evaluate(
                            ModerationEvaluationRequest(
                                guildName = guild.name,
                                channelName = "VC:${vc.name}",
                                targetUserId = targetUser.id,
                                targetDisplayName = targetUser.effectiveName,
                                personaNote = null,
                                rules = emptyList(),
                                feedbacks = emptyList(),
                                contextMessages = emptyList(),
                                targetMessages = listOf("[VC音声PoCテスト] 添付音声を聴き取り、問題があれば判定してください。"),
                                attachments = listOf(
                                    ModerationAttachment(
                                        fileName = "vc_poc.wav",
                                        mimeType = "audio/wav",
                                        sizeBytes = wavBytes.size.toLong(),
                                        bytes = wavBytes,
                                    )
                                ),
                            )
                        )
                        geminiNote = if (eval != null) {
                            "\n- **Gemini音声テスト**: 成功（応答JSON長: `${eval.second.length}文字` / 検知違反: `${eval.first.resolvedViolations().size}件`）"
                        } else {
                            "\n- **Gemini音声テスト**: 失敗（ログを確認してください）"
                        }
                    } else {
                        geminiNote = "\n- **Gemini音声テスト**: AIクライアント未設定"
                    }
                }

                val summary = buildString {
                    append("## 🎙️ VC音声受信 PoC 結果\n")
                    append("- **対象VC**: ${vc.name} (`${vc.id}`)\n")
                    append("- **録音時間**: ${seconds}秒 | **WAV録音対象**: <@${targetUser.id}>\n")
                    append("- **取得PCM**: `${rawPcm.size} bytes` → **16kHz Mono WAV**: `${wavBytes.size} bytes`\n")
                    if (statsByUser.isEmpty()) {
                        append("- **受信パケット**: 0件（※ 誰も話していないか、DAVE環境で受信復号できていない可能性があります）")
                    } else {
                        append("- **ユーザー別受信統計**:\n")
                        statsByUser.forEach { (uid, st) ->
                            append(
                                String.format(
                                    Locale.US,
                                    "  - <@%s> (%s): `%dフレーム` (約%.1f秒) / 有音 `%dフレーム` / 最大RMS `%.0f`\n",
                                    uid,
                                    st.userName,
                                    st.frames.get(),
                                    st.frames.get() * 0.02,
                                    st.voicedFrames.get(),
                                    st.maxRms.get(),
                                )
                            )
                        }
                    }
                    append(geminiNote)
                    if (wavBytes.isNotEmpty()) {
                        append("\n\n下の `vc_poc.wav` を再生して、声が正しく録れているか確認してください。")
                    }
                }.trim()

                if (wavBytes.isNotEmpty()) {
                    hook.editOriginal(summary)
                        .setAllowedMentions(emptyList())
                        .setAttachments(FileUpload.fromData(wavBytes, "vc_poc.wav"))
                        .queue()
                } else {
                    hook.editOriginal(summary)
                        .setAllowedMentions(emptyList())
                        .queue()
                }
            }
        }
    }

    private class UserAudioStats(val userName: String) {
        val frames = AtomicInteger(0)
        val voicedFrames = AtomicInteger(0)
        val maxRms = AtomicReference(0.0)

        fun updateMaxRms(rms: Double) {
            maxRms.accumulateAndGet(rms) { prev, next -> if (next > prev) next else prev }
        }
    }

    companion object {
        private fun computeRms16Be(pcm: ByteArray): Double {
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
        fun pcm48kStereoBeToWav16kMonoLe(pcm48kStereoBe: ByteArray): ByteArray {
            // 1 stereo frame = 4 bytes (L:2, R:2). 3 stereo frames (12 bytes) -> 1 mono 16kHz sample (2 bytes)
            val outSamples = pcm48kStereoBe.size / 12
            val dataSize = outSamples * 2
            val out = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)

            // RIFF WAV header
            out.put("RIFF".toByteArray(Charsets.US_ASCII))
            out.putInt(36 + dataSize)
            out.put("WAVE".toByteArray(Charsets.US_ASCII))
            out.put("fmt ".toByteArray(Charsets.US_ASCII))
            out.putInt(16) // PCM chunk size
            out.putShort(1) // PCM format
            out.putShort(1) // Mono
            out.putInt(16000) // 16kHz
            out.putInt(16000 * 2) // byte rate
            out.putShort(2) // block align
            out.putShort(16) // bits per sample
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
}

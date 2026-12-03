package jp.simplespace.discord.voice

import net.dv8tion.jda.api.audio.AudioSendHandler
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Gemini Live API から受信した 24kHz / 16bit Signed Little-Endian / Mono PCM を、
 * JDA の AudioSendHandler 形式（48kHz / 16bit Signed Big-Endian / Stereo PCM, 20ms = 3,840 bytes）へ
 * リアルタイム変換・キュー再生する超低遅延送信ハンドラ。
 */
class LiveAudioSendHandler : AudioSendHandler {
    companion object {
        const val FRAME_BYTES_48K_STEREO = 3840 // 48kHz * 0.02s * 2ch * 2bytes
        private const val MAX_QUEUED_FRAMES = 1500 // 最大約30秒バッファ
    }

    private val frameQueue = ConcurrentLinkedQueue<ByteArray>()
    private val queuedCount = AtomicInteger(0)
    private val lastProvidedAtMs = AtomicLong(0L)
    private val writeLock = Any()

    private var partialFrame = ByteArray(FRAME_BYTES_48K_STEREO)
    private var partialPos = 0
    private var lastSample: Short = 0

    /**
     * Gemini Live API の 24kHz Mono 16bit LE PCM チャンクを投入する。
     */
    fun enqueuePcm24kMonoLe(pcm24kLe: ByteArray) {
        if (pcm24kLe.size < 2) return
        val samples24k = pcm24kLe.size / 2

        synchronized(writeLock) {
            for (i in 0 until samples24k) {
                val lo = pcm24kLe[i * 2].toInt() and 0xFF
                val hi = pcm24kLe[i * 2 + 1].toInt()
                val curSample = ((hi shl 8) or lo).toShort()
                // 24kHz -> 48kHz (2倍アップサンプリング: 線形補間)
                val midSample = ((lastSample.toInt() + curSample.toInt()) / 2).toShort()
                lastSample = curSample

                writeStereoBeSample(midSample)
                writeStereoBeSample(curSample)
            }
        }
    }

    private fun writeStereoBeSample(sample: Short) {
        val hi = ((sample.toInt() shr 8) and 0xFF).toByte()
        val lo = (sample.toInt() and 0xFF).toByte()
        // Left + Right (Mono -> Stereo)
        partialFrame[partialPos++] = hi
        partialFrame[partialPos++] = lo
        partialFrame[partialPos++] = hi
        partialFrame[partialPos++] = lo

        if (partialPos >= FRAME_BYTES_48K_STEREO) {
            if (queuedCount.get() < MAX_QUEUED_FRAMES) {
                frameQueue.add(partialFrame)
                queuedCount.incrementAndGet()
            }
            partialFrame = ByteArray(FRAME_BYTES_48K_STEREO)
            partialPos = 0
        }
    }

    /**
     * 割り込み（interrupted）発生時やセッション終了時に再生キューを即座に破棄する。
     */
    fun clear() {
        synchronized(writeLock) {
            frameQueue.clear()
            queuedCount.set(0)
            partialPos = 0
            lastSample = 0
        }
    }

    fun isSpeaking(): Boolean {
        if (queuedCount.get() > 0) return true
        return (System.currentTimeMillis() - lastProvidedAtMs.get()) < 300L
    }

    fun queuedDurationMs(): Long = queuedCount.get().toLong() * 20L

    override fun canProvide(): Boolean = queuedCount.get() > 0

    override fun provide20MsAudio(): ByteBuffer? {
        val frame = frameQueue.poll() ?: return null
        queuedCount.decrementAndGet()
        lastProvidedAtMs.set(System.currentTimeMillis())
        return ByteBuffer.wrap(frame)
    }

    override fun isOpus(): Boolean = false
}

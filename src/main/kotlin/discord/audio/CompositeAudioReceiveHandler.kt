package jp.simplespace.discord.voice

import jp.simplespace.discord.OhagiBot
import net.dv8tion.jda.api.audio.AudioReceiveHandler
import net.dv8tion.jda.api.audio.CombinedAudio
import net.dv8tion.jda.api.audio.UserAudio
import net.dv8tion.jda.api.entities.Guild
import java.util.concurrent.ConcurrentHashMap

/**
 * 1つのサーバーの AudioManager.receivingHandler を複数機能（Watch VC監視・Gemini Live会話など）で
 * 競合せずに共有するための受信マルチプレクサ。
 */
object CompositeAudioReceiveHandler {
    private val hubs = ConcurrentHashMap<String, GuildReceiveHub>()

    fun register(guild: Guild, key: String, handler: AudioReceiveHandler) {
        val hub = hubs.computeIfAbsent(guild.id) { GuildReceiveHub(guild.id) }
        hub.put(key, handler)
        if (guild.audioManager.receivingHandler !== hub) {
            guild.audioManager.receivingHandler = hub
        }
    }

    fun unregister(guild: Guild?, guildId: String, key: String) {
        val hub = hubs[guildId] ?: return
        hub.remove(key)
        if (hub.isEmpty()) {
            hubs.remove(guildId, hub)
            if (guild != null && guild.audioManager.receivingHandler === hub) {
                guild.audioManager.receivingHandler = null
            }
        }
    }

    fun clearGuild(guild: Guild?, guildId: String) {
        val hub = hubs.remove(guildId) ?: return
        hub.clear()
        if (guild != null && guild.audioManager.receivingHandler === hub) {
            guild.audioManager.receivingHandler = null
        }
    }

    private class GuildReceiveHub(private val guildId: String) : AudioReceiveHandler {
        private val delegates = ConcurrentHashMap<String, AudioReceiveHandler>()

        fun put(key: String, handler: AudioReceiveHandler) {
            delegates[key] = handler
        }

        fun remove(key: String) {
            delegates.remove(key)
        }

        fun isEmpty(): Boolean = delegates.isEmpty()

        fun clear() {
            delegates.clear()
        }

        override fun canReceiveCombined(): Boolean = delegates.values.any { it.canReceiveCombined() }

        override fun canReceiveUser(): Boolean = delegates.values.any { it.canReceiveUser() }

        override fun handleCombinedAudio(combinedAudio: CombinedAudio) {
            for ((key, handler) in delegates) {
                if (!handler.canReceiveCombined()) continue
                try {
                    handler.handleCombinedAudio(combinedAudio)
                } catch (e: Exception) {
                    OhagiBot.logger.warn("AudioReceiveHandler(combined) 例外: guild={}, key={}", guildId, key, e)
                }
            }
        }

        override fun handleUserAudio(userAudio: UserAudio) {
            for ((key, handler) in delegates) {
                if (!handler.canReceiveUser()) continue
                try {
                    handler.handleUserAudio(userAudio)
                } catch (e: Exception) {
                    OhagiBot.logger.warn("AudioReceiveHandler(user) 例外: guild={}, key={}", guildId, key, e)
                }
            }
        }
    }
}

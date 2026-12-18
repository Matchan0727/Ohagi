package jp.simplespace.web

import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.withCharset
import io.ktor.server.application.Application
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import jp.simplespace.db.FeatureKey
import jp.simplespace.db.WatchCycle
import jp.simplespace.db.WatchCycleStatus
import jp.simplespace.discord.OhagiBot
import jp.simplespace.guildFeatureService
import jp.simplespace.watch.WatchPermissions
import jp.simplespace.watchConfigService
import jp.simplespace.watchCycleService
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap

@Serializable
data class GraveyardGuildSummary(
    val guildId: String,
    val name: String,
    val iconUrl: String?,
    val isPublic: Boolean,
    val totalKills: Int,
    val uniqueVictims: Int,
    val currentlyBanned: Int,
    val latestBanAt: Long?,
)

@Serializable
data class GraveyardAccessError(
    val error: String,
    val guildId: String,
    val guildName: String?,
    val message: String,
)

@Serializable
data class GraveyardEntry(
    val cycleId: Long,
    val userId: String,
    val displayName: String,
    val username: String,
    val avatarUrl: String?,
    val cycleNumber: Int,
    val startedAt: Long,
    val bannedAt: Long,
    val unbannedAt: Long?,
    val rejoinedAt: Long?,
    val isCurrentlyBanned: Boolean,
    val triggerType: String,
    val triggerLabel: String,
    val reason: String,
    val lastWords: String?,
    val scoreAtBan: Double,
    val violationCount: Int,
)

@Serializable
data class GraveyardGuildResponse(
    val guild: GraveyardGuildSummary,
    val entries: List<GraveyardEntry>,
)

@Serializable
data class GraveyardGuildListResponse(
    val botName: String,
    val guilds: List<GraveyardGuildSummary>,
)

private data class CachedUserProfile(
    val displayName: String,
    val username: String,
    val avatarUrl: String?,
    val fetchedAt: Long,
)

object GraveyardService {
    private const val PROFILE_CACHE_TTL_MS = 30L * 60_000L
    private val userProfileCache = ConcurrentHashMap<String, CachedUserProfile>()

    fun isGuildMemberOrOwner(guildId: String, userId: String): Boolean {
        if (WatchPermissions.isBotOwner(userId)) return true
        val guild = runCatching { OhagiBot.jda.getGuildById(guildId) }.getOrNull() ?: return false
        if (guild.getMemberById(userId) != null) return true
        return runCatching { guild.retrieveMemberById(userId).complete() != null }.getOrDefault(false)
    }

    fun canViewGuild(guildId: String, sessionUser: DiscordSessionUser?): Boolean {
        if (watchConfigService.getGraveyardConfig(guildId).isPublic) return true
        if (sessionUser == null) return false
        return isGuildMemberOrOwner(guildId, sessionUser.userId)
    }

    fun listGuilds(sessionUser: DiscordSessionUser?): GraveyardGuildListResponse {
        val allExecuted = watchCycleService.listAllExecutedCycles()
            .filterNot { watchConfigService.isHiddenTarget(it.targetId) }
        val byGuild = allExecuted.groupBy { it.guildId }

        val jdaGuilds = runCatching {
            if (OhagiBot.jda.guilds.isNotEmpty()) OhagiBot.jda.guilds else emptyList()
        }.getOrDefault(emptyList())
        val jdaById = jdaGuilds.associateBy { it.id }

        val guildIds = LinkedHashSet<String>()
        guildIds.addAll(byGuild.keys)
        jdaGuilds.forEach { g ->
            if (guildFeatureService.isEnabled(g.id, FeatureKey.WATCH_SYSTEM)) {
                guildIds.add(g.id)
            }
        }

        val summaries = guildIds.mapNotNull { gid ->
            val isPub = watchConfigService.getGraveyardConfig(gid).isPublic
            if (!isPub && (sessionUser == null || !isGuildMemberOrOwner(gid, sessionUser.userId))) {
                return@mapNotNull null
            }
            val cycles = byGuild[gid].orEmpty()
            val g = jdaById[gid]
            val currentlyBanned = cycles.count { it.status == WatchCycleStatus.BANNED && it.rejoinedAt == null }
            GraveyardGuildSummary(
                guildId = gid,
                name = g?.name ?: "Server ($gid)",
                iconUrl = g?.iconUrl,
                isPublic = isPub,
                totalKills = cycles.size,
                uniqueVictims = cycles.map { it.userId }.distinct().size,
                currentlyBanned = currentlyBanned,
                latestBanAt = cycles.maxOfOrNull { it.bannedAt ?: 0L }?.takeIf { it > 0L },
            )
        }.sortedWith(
            compareByDescending<GraveyardGuildSummary> { it.totalKills }
                .thenByDescending { it.latestBanAt ?: 0L }
                .thenBy { it.name.lowercase() }
        )

        val botName = runCatching { OhagiBot.jda.selfUser.effectiveName }.getOrDefault("Ohagi")
        return GraveyardGuildListResponse(botName = botName, guilds = summaries)
    }

    fun getGuildGraveyard(guildId: String): GraveyardGuildResponse? {
        val guild = runCatching { OhagiBot.jda.getGuildById(guildId) }.getOrNull()
        val cycles = watchCycleService.listAllExecutedCyclesByGuild(guildId)
            .filterNot { watchConfigService.isHiddenTarget(it.targetId) }

        if (guild == null && cycles.isEmpty()) {
            return null
        }

        val isPub = watchConfigService.getGraveyardConfig(guildId).isPublic
        val violationCounts = watchCycleService.countViolationsByCycleIds(cycles.map { it.id })
        val entries = cycles.map { c -> toEntry(guild, c, violationCounts[c.id] ?: 0) }
        val summary = GraveyardGuildSummary(
            guildId = guildId,
            name = guild?.name ?: "Server ($guildId)",
            iconUrl = guild?.iconUrl,
            isPublic = isPub,
            totalKills = entries.size,
            uniqueVictims = entries.map { it.userId }.distinct().size,
            currentlyBanned = entries.count { it.isCurrentlyBanned },
            latestBanAt = entries.maxOfOrNull { it.bannedAt },
        )
        return GraveyardGuildResponse(guild = summary, entries = entries)
    }

    private fun toEntry(
        guild: net.dv8tion.jda.api.entities.Guild?,
        cycle: WatchCycle,
        violationCount: Int,
    ): GraveyardEntry {
        val profile = resolveUserProfile(guild, cycle.userId)
        val triggerType = cycle.banTriggerType?.name ?: "SCORE_100"
        val triggerLabel = cycle.banTriggerType?.displayName ?: "違反度100%到達"
        val cleanReason = cycle.banTriggerDetail?.trim()?.takeIf { it.isNotEmpty() }
            ?: "監視ルール違反により処刑されました。"

        return GraveyardEntry(
            cycleId = cycle.id,
            userId = cycle.userId,
            displayName = profile.displayName,
            username = profile.username,
            avatarUrl = profile.avatarUrl,
            cycleNumber = cycle.cycleNumber,
            startedAt = cycle.startedAt,
            bannedAt = cycle.bannedAt ?: cycle.startedAt,
            unbannedAt = cycle.unbannedAt,
            rejoinedAt = cycle.rejoinedAt,
            isCurrentlyBanned = cycle.status == WatchCycleStatus.BANNED && cycle.rejoinedAt == null,
            triggerType = triggerType,
            triggerLabel = triggerLabel,
            reason = cleanReason,
            lastWords = cycle.lastWordsContent?.trim()?.takeIf { it.isNotEmpty() },
            scoreAtBan = cycle.currentScore,
            violationCount = violationCount,
        )
    }

    private fun resolveUserProfile(
        guild: net.dv8tion.jda.api.entities.Guild?,
        userId: String,
    ): CachedUserProfile {
        val member = guild?.getMemberById(userId)
        if (member != null) {
            return CachedUserProfile(
                displayName = member.effectiveName,
                username = member.user.name,
                avatarUrl = member.effectiveAvatarUrl,
                fetchedAt = System.currentTimeMillis(),
            )
        }
        val cachedUser = runCatching { OhagiBot.jda.getUserById(userId) }.getOrNull()
        if (cachedUser != null) {
            return CachedUserProfile(
                displayName = cachedUser.effectiveName,
                username = cachedUser.name,
                avatarUrl = cachedUser.effectiveAvatarUrl,
                fetchedAt = System.currentTimeMillis(),
            )
        }
        val now = System.currentTimeMillis()
        val cached = userProfileCache[userId]
        if (cached != null && now - cached.fetchedAt < PROFILE_CACHE_TTL_MS) {
            return cached
        }
        val retrieved = runCatching { OhagiBot.jda.retrieveUserById(userId).complete() }.getOrNull()
        val profile = if (retrieved != null) {
            CachedUserProfile(
                displayName = retrieved.effectiveName,
                username = retrieved.name,
                avatarUrl = retrieved.effectiveAvatarUrl,
                fetchedAt = now,
            )
        } else {
            CachedUserProfile(
                displayName = "User $userId",
                username = userId,
                avatarUrl = null,
                fetchedAt = now,
            )
        }
        userProfileCache[userId] = profile
        return profile
    }
}

fun Route.configureGraveyardRoutes() {
    configureDiscordOAuthRoutes()

    val htmlProvider: () -> String = {
        GraveyardService::class.java.classLoader
            .getResourceAsStream("static/graveyard.html")
            ?.bufferedReader(Charsets.UTF_8)
            ?.use { it.readText() }
            ?: "<!doctype html><html><body><h1>Killed by Ohagi</h1><p>graveyard.html not found</p></body></html>"
    }

    get("/") {
        call.respondRedirect("/graveyard")
    }

    get("/graveyard") {
        call.respondText(htmlProvider(), ContentType.Text.Html.withCharset(Charsets.UTF_8))
    }

    get("/graveyard/{guildId}") {
        call.respondText(htmlProvider(), ContentType.Text.Html.withCharset(Charsets.UTF_8))
    }

    get("/api/graveyard/guilds") {
        val sessionUser = DiscordOAuthService.readSessionUser(call)
        call.respond(GraveyardService.listGuilds(sessionUser))
    }

    get("/api/graveyard/guilds/{guildId}") {
        val guildId = call.parameters["guildId"]?.trim()
        if (guildId.isNullOrBlank() || !guildId.all { it.isDigit() }) {
            call.respond(HttpStatusCode.BadRequest, mapOf("error" to "Invalid guildId"))
            return@get
        }
        val sessionUser = DiscordOAuthService.readSessionUser(call)
        val isPublic = watchConfigService.getGraveyardConfig(guildId).isPublic
        if (!isPublic) {
            val guildName = runCatching { OhagiBot.jda.getGuildById(guildId)?.name }.getOrNull()
            if (sessionUser == null) {
                call.respond(
                    HttpStatusCode.Unauthorized,
                    GraveyardAccessError(
                        error = "auth_required",
                        guildId = guildId,
                        guildName = guildName,
                        message = "このサーバーの処刑アーカイブはメンバー限定です。Discord でログインして閲覧してください。",
                    ),
                )
                return@get
            }
            if (!GraveyardService.isGuildMemberOrOwner(guildId, sessionUser.userId)) {
                call.respond(
                    HttpStatusCode.Forbidden,
                    GraveyardAccessError(
                        error = "not_member",
                        guildId = guildId,
                        guildName = guildName,
                        message = "このサーバーのメンバーではないため閲覧できません。",
                    ),
                )
                return@get
            }
        }
        val data = GraveyardService.getGuildGraveyard(guildId)
        if (data == null) {
            call.respond(HttpStatusCode.NotFound, mapOf("error" to "Guild not found"))
            return@get
        }
        call.respond(data)
    }
}

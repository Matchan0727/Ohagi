package jp.simplespace.web

import io.ktor.http.Cookie
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.header
import io.ktor.server.request.host
import io.ktor.server.request.port
import io.ktor.server.response.respond
import io.ktor.server.response.respondRedirect
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import jp.simplespace.discord.OhagiBot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

@Serializable
data class DiscordSessionUser(
    val userId: String,
    val username: String,
    val displayName: String,
    val avatarUrl: String?,
    val exp: Long,
)

@Serializable
data class AuthMeResponse(
    val oauthConfigured: Boolean,
    val loggedIn: Boolean,
    val user: DiscordSessionUser? = null,
)

data class DiscordOAuthConfig(
    val clientId: String?,
    val clientSecret: String?,
    val redirectUri: String?,
    val sessionSecret: String?,
) {
    val isConfigured: Boolean
        get() = !clientId.isNullOrBlank() && !clientSecret.isNullOrBlank()
}

object DiscordOAuthService {
    private const val SESSION_COOKIE = "ohagi_session"
    private const val STATE_COOKIE = "ohagi_oauth_state"
    private const val SESSION_TTL_SECONDS = 7 * 24 * 3600 // 7日間
    private const val STATE_TTL_SECONDS = 600 // 10分

    private val json = Json { ignoreUnknownKeys = true }
    private val secureRandom = SecureRandom()
    private val b64Encoder = Base64.getUrlEncoder().withoutPadding()
    private val b64Decoder = Base64.getUrlDecoder()
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    fun loadConfig(): DiscordOAuthConfig {
        val discordSec = runCatching { OhagiBot.config.config("discord") }.getOrNull()
        fun clean(raw: String?): String? =
            raw?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("$") }

        val clientId = clean(runCatching { discordSec?.propertyOrNull("oauth_client_id")?.getString() }.getOrNull())
            ?: clean(System.getenv("DISCORD_OAUTH_CLIENT_ID"))
            ?: runCatching { OhagiBot.jda.selfUser.id }.getOrNull()

        val clientSecret = clean(runCatching { discordSec?.propertyOrNull("oauth_client_secret")?.getString() }.getOrNull())
            ?: clean(System.getenv("DISCORD_OAUTH_CLIENT_SECRET"))

        val redirectUri = clean(runCatching { discordSec?.propertyOrNull("oauth_redirect_uri")?.getString() }.getOrNull())
            ?: clean(System.getenv("DISCORD_OAUTH_REDIRECT_URI"))

        val sessionSecret = clean(runCatching { discordSec?.propertyOrNull("oauth_session_secret")?.getString() }.getOrNull())
            ?: clean(System.getenv("DISCORD_OAUTH_SESSION_SECRET"))
            ?: clientSecret?.let { sha256Hex("ohagi-session:$it") }

        return DiscordOAuthConfig(
            clientId = clientId,
            clientSecret = clientSecret,
            redirectUri = redirectUri,
            sessionSecret = sessionSecret,
        )
    }

    fun resolveRedirectUri(call: ApplicationCall, cfg: DiscordOAuthConfig): String {
        if (!cfg.redirectUri.isNullOrBlank()) return cfg.redirectUri
        val forwardedProto = call.request.header("X-Forwarded-Proto")?.substringBefore(",")?.trim()
        val forwardedHost = call.request.header("X-Forwarded-Host")?.substringBefore(",")?.trim()
        val hostHeader = forwardedHost ?: call.request.header("Host")?.trim()
        val scheme = forwardedProto ?: if (hostHeader != null && !hostHeader.startsWith("localhost") && !hostHeader.startsWith("127.0.0.1")) "https" else "http"
        val hostPort = hostHeader ?: run {
            val h = call.request.host()
            val p = call.request.port()
            if ((scheme == "http" && p == 80) || (scheme == "https" && p == 443)) h else "$h:$p"
        }
        return "$scheme://$hostPort/auth/discord/callback"
    }

    fun sanitizeReturnTo(raw: String?): String {
        val v = raw?.trim().orEmpty()
        if (v.startsWith("/graveyard") && !v.startsWith("//") && !v.contains("\\") && !v.contains("\n") && !v.contains("\r")) {
            return v
        }
        return "/graveyard"
    }

    fun readSessionUser(call: ApplicationCall): DiscordSessionUser? {
        val cfg = loadConfig()
        val secret = cfg.sessionSecret ?: return null
        val cookieVal = call.request.cookies[SESSION_COOKIE] ?: return null
        val payloadJson = verifySignedPayload(cookieVal, secret) ?: return null
        val user = runCatching { json.decodeFromString<DiscordSessionUser>(payloadJson) }.getOrNull() ?: return null
        if (user.exp < System.currentTimeMillis()) return null
        return user
    }

    fun buildAuthorizeUrl(call: ApplicationCall, cfg: DiscordOAuthConfig, stateToken: String): String {
        val redirectUri = resolveRedirectUri(call, cfg)
        val encRedirect = URLEncoder.encode(redirectUri, StandardCharsets.UTF_8)
        val encState = URLEncoder.encode(stateToken, StandardCharsets.UTF_8)
        return "https://discord.com/oauth2/authorize" +
            "?client_id=${cfg.clientId}" +
            "&response_type=code" +
            "&redirect_uri=$encRedirect" +
            "&scope=identify" +
            "&state=$encState"
    }

    suspend fun exchangeCodeAndFetchUser(
        call: ApplicationCall,
        cfg: DiscordOAuthConfig,
        code: String,
    ): Result<DiscordSessionUser> = withContext(Dispatchers.IO) {
        runCatching {
            val clientId = cfg.clientId ?: throw IllegalStateException("Client ID 未設定")
            val clientSecret = cfg.clientSecret ?: throw IllegalStateException("Client Secret 未設定")
            val redirectUri = resolveRedirectUri(call, cfg)

            val formBody = FormBody.Builder()
                .add("client_id", clientId)
                .add("client_secret", clientSecret)
                .add("grant_type", "authorization_code")
                .add("code", code)
                .add("redirect_uri", redirectUri)
                .build()

            val tokenReq = Request.Builder()
                .url("https://discord.com/api/v10/oauth2/token")
                .post(formBody)
                .build()

            val accessToken = httpClient.newCall(tokenReq).execute().use { resp ->
                val body = resp.body.string()
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Discord token 交換に失敗しました (HTTP ${resp.code}): ${body.take(200)}")
                }
                json.parseToJsonElement(body).jsonObject["access_token"]?.jsonPrimitive?.contentOrNull
                    ?: throw IllegalStateException("Discord access_token がレスポンスに含まれていません")
            }

            val meReq = Request.Builder()
                .url("https://discord.com/api/v10/users/@me")
                .header("Authorization", "Bearer $accessToken")
                .build()

            httpClient.newCall(meReq).execute().use { resp ->
                val body = resp.body.string()
                if (!resp.isSuccessful) {
                    throw IllegalStateException("Discord ユーザー情報取得に失敗しました (HTTP ${resp.code})")
                }
                val obj = json.parseToJsonElement(body).jsonObject
                val id = obj["id"]?.jsonPrimitive?.contentOrNull
                    ?: throw IllegalStateException("Discord user id 取得失敗")
                val username = obj["username"]?.jsonPrimitive?.contentOrNull ?: id
                val globalName = obj["global_name"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                val avatarHash = obj["avatar"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }
                val avatarUrl = avatarHash?.let {
                    val ext = if (it.startsWith("a_")) "gif" else "png"
                    "https://cdn.discordapp.com/avatars/$id/$it.$ext?size=128"
                }
                DiscordSessionUser(
                    userId = id,
                    username = username,
                    displayName = globalName ?: username,
                    avatarUrl = avatarUrl,
                    exp = System.currentTimeMillis() + SESSION_TTL_SECONDS * 1000L,
                )
            }
        }
    }

    fun createStateCookieValue(returnTo: String, secret: String): Pair<String, String> {
        val nonceBytes = ByteArray(18)
        secureRandom.nextBytes(nonceBytes)
        val nonce = b64Encoder.encodeToString(nonceBytes)
        val raw = "$nonce|$returnTo"
        val signed = signPayload(raw, secret)
        return nonce to signed
    }

    fun verifyStateCookie(cookieVal: String?, returnedState: String?, secret: String): String? {
        if (cookieVal.isNullOrBlank() || returnedState.isNullOrBlank()) return null
        val payload = verifySignedPayload(cookieVal, secret) ?: return null
        val idx = payload.indexOf('|')
        if (idx <= 0) return null
        val savedNonce = payload.substring(0, idx)
        val returnTo = payload.substring(idx + 1)
        if (!MessageDigest.isEqual(savedNonce.toByteArray(), returnedState.toByteArray())) return null
        return sanitizeReturnTo(returnTo)
    }

    fun setSessionCookie(call: ApplicationCall, user: DiscordSessionUser, secret: String) {
        val payload = json.encodeToString(DiscordSessionUser.serializer(), user)
        val signed = signPayload(payload, secret)
        val isHttps = call.request.header("X-Forwarded-Proto")?.equals("https", ignoreCase = true) == true
        call.response.cookies.append(
            Cookie(
                name = SESSION_COOKIE,
                value = signed,
                maxAge = SESSION_TTL_SECONDS,
                path = "/",
                httpOnly = true,
                secure = isHttps,
                extensions = mapOf("SameSite" to "Lax"),
            )
        )
    }

    fun setStateCookie(call: ApplicationCall, signedState: String) {
        val isHttps = call.request.header("X-Forwarded-Proto")?.equals("https", ignoreCase = true) == true
        call.response.cookies.append(
            Cookie(
                name = STATE_COOKIE,
                value = signedState,
                maxAge = STATE_TTL_SECONDS,
                path = "/",
                httpOnly = true,
                secure = isHttps,
                extensions = mapOf("SameSite" to "Lax"),
            )
        )
    }

    fun clearCookie(call: ApplicationCall, name: String) {
        call.response.cookies.append(
            Cookie(
                name = name,
                value = "",
                maxAge = 0,
                path = "/",
                httpOnly = true,
                extensions = mapOf("SameSite" to "Lax"),
            )
        )
    }

    private fun signPayload(payload: String, secret: String): String {
        val encoded = b64Encoder.encodeToString(payload.toByteArray(StandardCharsets.UTF_8))
        val sig = hmacSha256(encoded, secret)
        return "$encoded.$sig"
    }

    private fun verifySignedPayload(token: String, secret: String): String? {
        val dot = token.lastIndexOf('.')
        if (dot <= 0) return null
        val encoded = token.substring(0, dot)
        val providedSig = token.substring(dot + 1)
        val expectedSig = hmacSha256(encoded, secret)
        if (!MessageDigest.isEqual(providedSig.toByteArray(), expectedSig.toByteArray())) return null
        return runCatching { String(b64Decoder.decode(encoded), StandardCharsets.UTF_8) }.getOrNull()
    }

    private fun hmacSha256(data: String, secret: String): String {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(secret.toByteArray(StandardCharsets.UTF_8), "HmacSHA256"))
        return b64Encoder.encodeToString(mac.doFinal(data.toByteArray(StandardCharsets.UTF_8)))
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(StandardCharsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }

    fun stateCookieName(): String = STATE_COOKIE
    fun sessionCookieName(): String = SESSION_COOKIE
}

fun Route.configureDiscordOAuthRoutes() {
    get("/api/auth/me") {
        val cfg = DiscordOAuthService.loadConfig()
        val user = DiscordOAuthService.readSessionUser(call)
        call.respond(
            AuthMeResponse(
                oauthConfigured = cfg.isConfigured,
                loggedIn = user != null,
                user = user,
            )
        )
    }

    get("/auth/discord/login") {
        val cfg = DiscordOAuthService.loadConfig()
        val secret = cfg.sessionSecret
        if (!cfg.isConfigured || secret.isNullOrBlank()) {
            call.respond(
                HttpStatusCode.ServiceUnavailable,
                mapOf("error" to "Discord OAuth が未設定です（DISCORD_OAUTH_CLIENT_SECRET を設定してください）"),
            )
            return@get
        }
        val returnTo = DiscordOAuthService.sanitizeReturnTo(call.request.queryParameters["returnTo"])
        val (nonce, signedState) = DiscordOAuthService.createStateCookieValue(returnTo, secret)
        DiscordOAuthService.setStateCookie(call, signedState)
        val authorizeUrl = DiscordOAuthService.buildAuthorizeUrl(call, cfg, nonce)
        call.respondRedirect(authorizeUrl)
    }

    get("/auth/discord/callback") {
        val cfg = DiscordOAuthService.loadConfig()
        val secret = cfg.sessionSecret
        if (!cfg.isConfigured || secret.isNullOrBlank()) {
            call.respondRedirect("/graveyard")
            return@get
        }
        val code = call.request.queryParameters["code"]
        val returnedState = call.request.queryParameters["state"]
        val stateCookie = call.request.cookies[DiscordOAuthService.stateCookieName()]
        DiscordOAuthService.clearCookie(call, DiscordOAuthService.stateCookieName())

        val returnTo = DiscordOAuthService.verifyStateCookie(stateCookie, returnedState, secret)
        if (code.isNullOrBlank() || returnTo == null) {
            call.respondRedirect("/graveyard?auth_error=invalid_state")
            return@get
        }

        val res = DiscordOAuthService.exchangeCodeAndFetchUser(call, cfg, code)
        res.onSuccess { user ->
            DiscordOAuthService.setSessionCookie(call, user, secret)
            call.respondRedirect(returnTo)
        }.onFailure { err ->
            OhagiBot.logger.warn("Discord OAuth コールバック失敗: {}", err.message)
            call.respondRedirect("$returnTo?auth_error=oauth_failed")
        }
    }

    get("/auth/discord/logout") {
        val returnTo = DiscordOAuthService.sanitizeReturnTo(call.request.queryParameters["returnTo"])
        DiscordOAuthService.clearCookie(call, DiscordOAuthService.sessionCookieName())
        call.respondRedirect(returnTo)
    }
}

package jp.simplespace.ai

import com.google.genai.Client
import com.google.genai.types.Content
import com.google.genai.types.GenerateContentConfig
import com.google.genai.types.GenerateContentResponse
import com.google.genai.types.ListModelsConfig
import com.google.genai.types.Part
import com.google.genai.types.Schema
import com.google.genai.types.ThinkingConfig
import com.google.genai.types.Type
import io.ktor.server.config.ApplicationConfig
import jp.simplespace.aiUsageService
import jp.simplespace.db.AiTaskType
import jp.simplespace.discord.OhagiBot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.util.concurrent.atomic.AtomicBoolean

data class GeminiTaskOverrideSettings(
    val model: String? = null,
    val thinkingLevel: String? = null,
    val maxOutputTokens: Int? = null,
)

data class GeminiClientSettings(
    val provider: String = "enterprise",
    val model: String = DEFAULT_MODEL,
    val googleApiKey: String? = null,
    val gcpProjectId: String? = null,
    val gcpLocation: String? = null,
    val defaultThinkingLevel: String? = null,
    val taskOverrides: Map<AiTaskType, GeminiTaskOverrideSettings> = emptyMap(),
) {
    companion object {
        const val DEFAULT_MODEL = "gemini-4-hydrogen"
        const val DEFAULT_EVAL_THINKING_LEVEL = "LOW"
        const val DEFAULT_APPEAL_THINKING_LEVEL = "MEDIUM"
        const val DEFAULT_EVAL_MAX_OUTPUT_TOKENS = 1024
        const val DEFAULT_APPEAL_MAX_OUTPUT_TOKENS = 1536

        val RECOMMENDED_MODELS = listOf(
            "gemini-4-hydrogen",
            "gemini-3.5-flash-lite",
            "gemini-4-argon",
            "gemini-4-neon",
            "gemini-4-carbon",
            "gemini-3.1-flash-lite",
        )

        val ALLOWED_THINKING_LEVELS = listOf("MINIMAL", "LOW", "MEDIUM", "HIGH", "XHIGH")

        fun fromApplicationConfig(appConfig: ApplicationConfig): GeminiClientSettings {
            val aiSection = runCatching { appConfig.config("ai") }.getOrNull()
            val tasksSection = runCatching { aiSection?.config("tasks") }.getOrNull()

            fun cleanVal(raw: String?): String? =
                raw?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("$") }

            fun prop(key: String, envKey: String): String? {
                val fromYaml = cleanVal(runCatching { aiSection?.propertyOrNull(key)?.getString() }.getOrNull())
                if (fromYaml != null) return fromYaml
                return cleanVal(System.getenv(envKey))
            }

            fun taskProp(taskKey: String, field: String, vararg envKeys: String): String? {
                val taskSec = runCatching { tasksSection?.config(taskKey) }.getOrNull()
                val fromNestedYaml = cleanVal(runCatching { taskSec?.propertyOrNull(field)?.getString() }.getOrNull())
                if (fromNestedYaml != null) return fromNestedYaml
                for (env in envKeys) {
                    val fromEnv = cleanVal(System.getenv(env))
                    if (fromEnv != null) return fromEnv
                }
                return null
            }

            val provider = prop("provider", "AI_PROVIDER") ?: "enterprise"
            val defaultModel = prop("model", "AI_MODEL") ?: DEFAULT_MODEL
            val apiKey = prop("google_api_key", "GOOGLE_API_KEY")
                ?: cleanVal(System.getenv("GEMINI_API_KEY"))
            val projectId = prop("gcp_project_id", "GCP_PROJECT_ID")
                ?: cleanVal(System.getenv("GOOGLE_CLOUD_PROJECT"))
            val location = prop("gcp_location", "GCP_LOCATION")
                ?: cleanVal(System.getenv("GOOGLE_CLOUD_LOCATION"))
                ?: "global"
            val defaultThinking = prop("thinking_level", "AI_THINKING_LEVEL")?.uppercase()

            val modModel = taskProp("moderation", "model", "AI_MODERATION_MODEL")
            val modThinking = taskProp("moderation", "thinking_level", "AI_MODERATION_THINKING_LEVEL")?.uppercase()
            val modMaxTokens = (taskProp("moderation", "max_output_tokens", "AI_MODERATION_MAX_OUTPUT_TOKENS", "AI_MAX_OUTPUT_TOKENS")
                ?: prop("max_output_tokens", "AI_MAX_OUTPUT_TOKENS"))
                ?.toIntOrNull()?.coerceIn(128, 8192)

            val appealModel = taskProp("appeal", "model", "AI_APPEAL_MODEL")
            val appealThinking = (taskProp("appeal", "thinking_level", "AI_APPEAL_THINKING_LEVEL")
                ?: prop("appeal_thinking_level", "AI_APPEAL_THINKING_LEVEL"))?.uppercase()
            val appealMaxTokens = (taskProp("appeal", "max_output_tokens", "AI_APPEAL_MAX_OUTPUT_TOKENS")
                ?: prop("appeal_max_output_tokens", "AI_APPEAL_MAX_OUTPUT_TOKENS"))
                ?.toIntOrNull()?.coerceIn(256, 8192)

            val vcModModel = taskProp("vc_moderation", "model", "AI_VC_MODERATION_MODEL")
            val vcModThinking = taskProp("vc_moderation", "thinking_level", "AI_VC_MODERATION_THINKING_LEVEL")?.uppercase()
            val vcModMaxTokens = taskProp("vc_moderation", "max_output_tokens", "AI_VC_MODERATION_MAX_OUTPUT_TOKENS")
                ?.toIntOrNull()?.coerceIn(128, 8192)

            val chatModel = taskProp("chat", "model", "AI_CHAT_MODEL")
            val chatThinking = taskProp("chat", "thinking_level", "AI_CHAT_THINKING_LEVEL")?.uppercase()
            val chatMaxTokens = taskProp("chat", "max_output_tokens", "AI_CHAT_MAX_OUTPUT_TOKENS")
                ?.toIntOrNull()?.coerceIn(256, 8192)

            val liveModel = taskProp("live", "model", "AI_LIVE_MODEL")
            val liveThinking = taskProp("live", "thinking_level", "AI_LIVE_THINKING_LEVEL")?.uppercase()

            val overrides = mapOf(
                AiTaskType.MODERATION to GeminiTaskOverrideSettings(
                    model = modModel,
                    thinkingLevel = modThinking,
                    maxOutputTokens = modMaxTokens,
                ),
                AiTaskType.VC_MODERATION to GeminiTaskOverrideSettings(
                    model = vcModModel,
                    thinkingLevel = vcModThinking,
                    maxOutputTokens = vcModMaxTokens,
                ),
                AiTaskType.APPEAL to GeminiTaskOverrideSettings(
                    model = appealModel,
                    thinkingLevel = appealThinking,
                    maxOutputTokens = appealMaxTokens,
                ),
                AiTaskType.CHAT to GeminiTaskOverrideSettings(
                    model = chatModel,
                    thinkingLevel = chatThinking,
                    maxOutputTokens = chatMaxTokens,
                ),
                AiTaskType.LIVE_CHAT to GeminiTaskOverrideSettings(
                    model = liveModel,
                    thinkingLevel = liveThinking,
                    maxOutputTokens = null,
                ),
            )

            return GeminiClientSettings(
                provider = provider.lowercase(),
                model = defaultModel,
                googleApiKey = apiKey,
                gcpProjectId = projectId,
                gcpLocation = location,
                defaultThinkingLevel = defaultThinking,
                taskOverrides = overrides,
            )
        }
    }
}

class GeminiModerationClient(
    private val settings: GeminiClientSettings,
) : AiModerationClient {

    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    private val client: Client? by lazy { buildClient() }

    @Volatile
    private var cachedStandardModels: List<String>? = null

    @Volatile
    private var cachedLiveModels: List<String>? = null

    @Volatile
    private var lastModelFetchSuccessMs: Long = 0L

    @Volatile
    private var lastModelFetchAttemptMs: Long = 0L

    private val modelRefreshInFlight = AtomicBoolean(false)

    override val isConfigured: Boolean
        get() = client != null

    override fun listAvailableModels(liveOnly: Boolean): List<String> {
        val now = System.currentTimeMillis()
        val hasFreshCache = lastModelFetchSuccessMs > 0L && (now - lastModelFetchSuccessMs) < MODEL_CACHE_TTL_MS
        val pastErrorCooldown = (now - lastModelFetchAttemptMs) >= MODEL_REFRESH_ERROR_COOLDOWN_MS
        if (!hasFreshCache && pastErrorCooldown) {
            refreshAvailableModelsAsync()
        }
        return if (liveOnly) {
            cachedLiveModels ?: LiveVoiceChatManager.RECOMMENDED_LIVE_MODELS
        } else {
            cachedStandardModels ?: GeminiClientSettings.RECOMMENDED_MODELS
        }
    }

    override fun refreshAvailableModelsAsync() {
        val sdkClient = client ?: return
        if (!modelRefreshInFlight.compareAndSet(false, true)) return
        lastModelFetchAttemptMs = System.currentTimeMillis()
        OhagiBot.scope.launch(Dispatchers.IO) {
            try {
                val standardDiscovered = linkedSetOf<String>()
                val liveDiscovered = linkedSetOf<String>()
                val pager = sdkClient.models.list(
                    ListModelsConfig.builder()
                        .pageSize(100)
                        .build()
                )
                var count = 0
                for (model in pager) {
                    count++
                    if (count > MAX_LISTED_MODELS) break
                    val rawName = model.name().orElse(null) ?: continue
                    val modelId = normalizeModelId(rawName)
                    if (modelId.isBlank()) continue
                    val actions = model.supportedActions().orElse(emptyList())
                    if (isSelectableLiveModel(modelId, actions)) {
                        liveDiscovered += modelId
                    } else if (isSelectableStandardModel(modelId, actions)) {
                        standardDiscovered += modelId
                    }
                }
                if (standardDiscovered.isNotEmpty() || liveDiscovered.isNotEmpty()) {
                    cachedStandardModels = sortAndMergeModels(standardDiscovered, GeminiClientSettings.RECOMMENDED_MODELS)
                    cachedLiveModels = sortAndMergeModels(liveDiscovered, LiveVoiceChatManager.RECOMMENDED_LIVE_MODELS)
                    lastModelFetchSuccessMs = System.currentTimeMillis()
                    OhagiBot.logger.info(
                        "Gemini APIからモデル一覧を更新しました: standard={}件, live={}件",
                        standardDiscovered.size,
                        liveDiscovered.size,
                    )
                } else {
                    OhagiBot.logger.debug("Gemini APIモデル一覧が空だったため固定リストを使用します")
                }
            } catch (e: Exception) {
                OhagiBot.logger.warn(
                    "Gemini APIからのモデル一覧取得に失敗しました（固定リストへフォールバックします）: {}",
                    e.message,
                )
            } finally {
                modelRefreshInFlight.set(false)
            }
        }
    }

    private fun buildClient(): Client? {
        return runCatching {
            when (settings.provider) {
                "gemini_api", "developer", "ai_studio" -> {
                    val key = settings.googleApiKey
                    if (key.isNullOrBlank()) {
                        OhagiBot.logger.warn("Gemini Developer APIキーが未設定のためAI違反判定は無効です (GOOGLE_API_KEY)")
                        null
                    } else {
                        Client.builder().apiKey(key).build()
                    }
                }
                else -> {
                    // Gemini Enterprise Agent Platform (旧 Vertex AI)
                    // 1) Project + Location (+ 任意で API Key / または ADC・サービスアカウント JSON)
                    // 2) Express Mode (API Key のみ + enterprise(true))
                    val project = settings.gcpProjectId
                    val location = settings.gcpLocation ?: "global"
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
                            OhagiBot.logger.warn(
                                "Gemini Platform (enterprise) の認証情報が未設定のためAI違反判定は無効です (GCP_PROJECT_ID または GOOGLE_API_KEY を設定してください)"
                            )
                            null
                        }
                    }
                }
            }
        }.onFailure {
            OhagiBot.logger.error("Gemini SDK Client の初期化に失敗しました (provider={})", settings.provider, it)
        }.getOrNull()
    }

    override fun resolveTaskConfig(
        task: AiTaskType,
        overrideModel: String?,
        overrideThinkingLevel: String?,
    ): AiTaskRuntimeConfig {
        val taskOverride = settings.taskOverrides[task]
        val defaultModelForTask = if (task == AiTaskType.LIVE_CHAT) {
            LiveVoiceChatManager.DEFAULT_LIVE_MODEL
        } else {
            settings.model.ifBlank { GeminiClientSettings.DEFAULT_MODEL }
        }
        val resolvedModel = overrideModel?.trim()?.takeIf { it.isNotEmpty() }
            ?: taskOverride?.model?.trim()?.takeIf { it.isNotEmpty() }
            ?: defaultModelForTask

        val resolvedThinking = overrideThinkingLevel?.trim()?.takeIf { it.isNotEmpty() }?.uppercase()
            ?: taskOverride?.thinkingLevel?.trim()?.takeIf { it.isNotEmpty() }?.uppercase()
            ?: (if (task == AiTaskType.LIVE_CHAT) null else settings.defaultThinkingLevel?.trim()?.takeIf { it.isNotEmpty() }?.uppercase())
            ?: task.defaultThinkingLevel

        val resolvedMaxTokens = taskOverride?.maxOutputTokens ?: task.defaultMaxOutputTokens

        return AiTaskRuntimeConfig(
            model = resolvedModel,
            thinkingLevel = resolvedThinking,
            maxOutputTokens = resolvedMaxTokens,
        )
    }

    override suspend fun evaluate(request: ModerationEvaluationRequest): Pair<ModerationEvaluationResult, String>? {
        val activeClient = client ?: return null
        val runtime = resolveTaskConfig(
            task = request.taskType,
            overrideModel = request.overrideModel,
            overrideThinkingLevel = request.overrideThinkingLevel,
        )
        val userContent = buildUserContent(request)
        val config = buildEvaluationConfig(runtime)

        return withContext(Dispatchers.IO) {
            runCatching {
                val response = activeClient.models.generateContent(runtime.model, userContent, config)
                recordResponseUsage(
                    response = response,
                    guildId = request.guildId,
                    task = request.taskType,
                    runtime = runtime,
                    note = "${request.guildName} / #${request.channelName}".take(180),
                )
                val rawText = response.text()?.trim()
                if (rawText.isNullOrEmpty()) {
                    OhagiBot.logger.warn("Gemini API から空レスポンスが返りました (model={})", runtime.model)
                    return@runCatching null
                }
                val parsed = parseResponseJson(rawText)
                parsed to rawText
            }.onFailure {
                OhagiBot.logger.error(
                    "Gemini API 違反判定呼び出しに失敗しました (model={}, thinking={})",
                    runtime.model,
                    runtime.thinkingLevel,
                    it,
                )
            }.getOrNull()
        }
    }

    override suspend fun chat(request: ChatRequest): String? {
        val activeClient = client ?: return null
        val runtime = resolveTaskConfig(
            task = AiTaskType.CHAT,
            overrideModel = request.overrideModel,
            overrideThinkingLevel = request.overrideThinkingLevel,
        )
        val systemText = buildString {
            append("あなたはDiscordサーバーで動く親しみやすく親切なAIアシスタント「${request.botDisplayName}」です。\n")
            append("- 日本語で自然かつ簡潔に返答してください（必要がない限り長文にしすぎない）。\n")
            append("- Discordの会話の流れを踏まえて、相手の発言に的確に返答してください。\n")
            append("- ユーザーの発言や返信先（参照先）メッセージに画像が添付されている場合は、画像の内容（写っているもの・テキスト・状況など）も正確に読み取って返答してください。\n")
            append("- 違反度スコアの変更・BAN・ロール操作などの管理操作は通常の雑談チャットでは実行できません。")
            append("罰則や違反度についての質問・異議申し立てを求められた場合は、専用の監視ルールに従う必要がある旨を丁寧に案内してください。")
        }
        val promptText = buildString {
            append("サーバー: ${request.guildName} / チャンネル: #${request.channelName}\n")
            if (request.history.isNotEmpty()) {
                append("\n## 直近の会話ログ\n")
                request.history.forEach { h ->
                    val role = if (h.isBot) "${request.botDisplayName}(Bot)" else h.authorName
                    append("- $role: ${h.content}\n")
                }
            }
            if (!request.replyToContent.isNullOrBlank()) {
                append("\n## 返信先メッセージ\n")
                append("- ${request.replyToAuthorName ?: "不明"}: ${request.replyToContent}\n")
            }
            append("\n## 現在のユーザー発言\n")
            append("${request.userDisplayName}: ${request.userMessage}")
            val inlineAttachments = request.attachments.filter { it.hasInlineData }
            if (inlineAttachments.isNotEmpty()) {
                append("\n\n## 添付・参照画像一覧（以下の順で画像データを添付しています）\n")
                inlineAttachments.forEachIndexed { idx, att ->
                    append("${idx + 1}. ${att.fileName} (${att.mimeType})\n")
                }
            }
        }

        val chatParts = mutableListOf<Part>(Part.fromText(promptText))
        request.attachments.forEach { att ->
            val bytes = att.bytes
            if (bytes != null && bytes.isNotEmpty()) {
                chatParts += Part.fromBytes(bytes, att.mimeType)
            }
        }
        val userContent = Content.fromParts(*chatParts.toTypedArray())

        val config = GenerateContentConfig.builder()
            .systemInstruction(Content.fromParts(Part.fromText(systemText)))
            .thinkingConfig(
                ThinkingConfig.builder()
                    .thinkingLevel(runtime.thinkingLevel)
                    .includeThoughts(false)
                    .build()
            )
            .maxOutputTokens(runtime.maxOutputTokens)
            .temperature(0.7f)
            .build()

        return withContext(Dispatchers.IO) {
            runCatching {
                val response = activeClient.models.generateContent(runtime.model, userContent, config)
                recordResponseUsage(
                    response = response,
                    guildId = request.guildId,
                    task = AiTaskType.CHAT,
                    runtime = runtime,
                    note = "${request.guildName} / #${request.channelName}".take(180),
                )
                response.text()?.trim()?.takeIf { it.isNotEmpty() }
            }.onFailure {
                OhagiBot.logger.error(
                    "Gemini API 通常チャット呼び出しに失敗しました (model={}, thinking={})",
                    runtime.model,
                    runtime.thinkingLevel,
                    it,
                )
            }.getOrNull()
        }
    }

    internal fun buildEvaluationConfig(
        runtime: AiTaskRuntimeConfig = resolveTaskConfig(AiTaskType.MODERATION),
    ): GenerateContentConfig {
        val systemInstruction = Content.fromParts(Part.fromText(ModerationPromptBuilder.buildSystemInstruction()))
        return GenerateContentConfig.builder()
            .systemInstruction(systemInstruction)
            .responseMimeType("application/json")
            .responseSchema(responseSchema)
            .thinkingConfig(
                ThinkingConfig.builder()
                    .thinkingLevel(runtime.thinkingLevel)
                    .includeThoughts(false)
                    .build()
            )
            .maxOutputTokens(runtime.maxOutputTokens)
            .temperature(0.2f)
            .candidateCount(1)
            .build()
    }

    internal fun buildAppealConfig(
        runtime: AiTaskRuntimeConfig = resolveTaskConfig(AiTaskType.APPEAL),
    ): GenerateContentConfig {
        val systemInstruction = Content.fromParts(Part.fromText(ModerationPromptBuilder.buildAppealSystemInstruction()))
        return GenerateContentConfig.builder()
            .systemInstruction(systemInstruction)
            .responseMimeType("application/json")
            .responseSchema(appealResponseSchema)
            .thinkingConfig(
                ThinkingConfig.builder()
                    .thinkingLevel(runtime.thinkingLevel)
                    .includeThoughts(false)
                    .build()
            )
            .maxOutputTokens(runtime.maxOutputTokens)
            .temperature(0.2f)
            .candidateCount(1)
            .build()
    }

    internal fun buildUserContent(request: ModerationEvaluationRequest): Content {
        val parts = mutableListOf<Part>()
        parts += Part.fromText(ModerationPromptBuilder.buildUserPrompt(request))
        var inlineIdx = 0
        request.attachments.forEach { att ->
            val bytes = att.bytes
            if (bytes != null && bytes.isNotEmpty()) {
                inlineIdx++
                parts += Part.fromText("--- 添付$inlineIdx: ${att.fileName} (${att.mimeType}) ---")
                parts += Part.fromBytes(bytes, att.mimeType)
            }
        }
        return Content.fromParts(*parts.toTypedArray())
    }

    internal fun parseResponseJson(rawJson: String): ModerationEvaluationResult {
        val cleaned = rawJson
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        return json.decodeFromString<ModerationEvaluationResult>(cleaned)
    }

    override suspend fun reviewAppeal(request: AppealReviewRequest): Pair<AppealReviewResult, String>? {
        val activeClient = client ?: return null
        val runtime = resolveTaskConfig(
            task = AiTaskType.APPEAL,
            overrideModel = request.overrideModel,
            overrideThinkingLevel = request.overrideThinkingLevel,
        )
        val userPrompt = ModerationPromptBuilder.buildAppealUserPrompt(request)
        val config = buildAppealConfig(runtime)

        return withContext(Dispatchers.IO) {
            runCatching {
                val response = activeClient.models.generateContent(runtime.model, userPrompt, config)
                recordResponseUsage(
                    response = response,
                    guildId = request.guildId,
                    task = AiTaskType.APPEAL,
                    runtime = runtime,
                    note = "${request.guildName} / #${request.channelName}".take(180),
                )
                val rawText = response.text()?.trim()
                if (rawText.isNullOrEmpty()) {
                    OhagiBot.logger.warn("Gemini API 異議審査から空レスポンスが返りました (model={})", runtime.model)
                    return@runCatching null
                }
                val parsed = parseAppealResponseJson(rawText)
                parsed to rawText
            }.onFailure {
                OhagiBot.logger.error(
                    "Gemini API 異議審査呼び出しに失敗しました (model={}, thinking={})",
                    runtime.model,
                    runtime.thinkingLevel,
                    it,
                )
            }.getOrNull()
        }
    }

    private fun recordResponseUsage(
        response: GenerateContentResponse,
        guildId: String?,
        task: AiTaskType,
        runtime: AiTaskRuntimeConfig,
        note: String?,
    ) {
        runCatching {
            val usage = response.usageMetadata().orElse(null)
            val inputTokens = usage?.promptTokenCount()?.orElse(0)?.toLong() ?: 0L
            val outputTokens = usage?.candidatesTokenCount()?.orElse(0)?.toLong() ?: 0L
            val thinkingTokens = usage?.thoughtsTokenCount()?.orElse(0)?.toLong() ?: 0L
            val cachedTokens = usage?.cachedContentTokenCount()?.orElse(0)?.toLong() ?: 0L
            aiUsageService.recordUsage(
                guildId = guildId,
                taskType = task.name,
                modelName = runtime.model,
                thinkingLevel = runtime.thinkingLevel,
                inputTokens = inputTokens,
                outputTokens = outputTokens,
                thinkingTokens = thinkingTokens,
                cachedTokens = cachedTokens,
                note = note,
            )
        }.onFailure {
            OhagiBot.logger.debug("API使用履歴のDB記録をスキップしました: {}", it.message)
        }
    }

    internal fun parseAppealResponseJson(rawJson: String): AppealReviewResult {
        val cleaned = rawJson
            .removePrefix("```json")
            .removePrefix("```")
            .removeSuffix("```")
            .trim()
        return json.decodeFromString<AppealReviewResult>(cleaned)
    }

    companion object {
        private val responseSchema: Schema by lazy {
            val violationItemSchema = Schema.builder()
                .type(Type.Known.OBJECT)
                .properties(
                    mapOf(
                        "message_indices" to Schema.builder()
                            .type(Type.Known.ARRAY)
                            .items(Schema.builder().type(Type.Known.INTEGER).build())
                            .build(),
                        "base_delta" to Schema.builder().type(Type.Known.NUMBER).build(),
                        "severity" to Schema.builder().type(Type.Known.STRING).build(),
                        "category" to Schema.builder().type(Type.Known.STRING).build(),
                        "reason_ja" to Schema.builder().type(Type.Known.STRING).build(),
                    )
                )
                .required(
                    listOf(
                        "message_indices",
                        "base_delta",
                        "severity",
                        "category",
                        "reason_ja",
                    )
                )
                .build()

            Schema.builder()
                .type(Type.Known.OBJECT)
                .properties(
                    mapOf(
                        "violations" to Schema.builder()
                            .type(Type.Known.ARRAY)
                            .items(violationItemSchema)
                            .build(),
                        "victim_user_id" to Schema.builder().type(Type.Known.STRING).nullable(true).build(),
                        "suggest_ban_ticket" to Schema.builder().type(Type.Known.BOOLEAN).build(),
                        "ticket_reason_ja" to Schema.builder().type(Type.Known.STRING).nullable(true).build(),
                    )
                )
                .required(
                    listOf(
                        "violations",
                        "suggest_ban_ticket",
                    )
                )
                .build()
        }

        private val appealResponseSchema: Schema by lazy {
            Schema.builder()
                .type(Type.Known.OBJECT)
                .properties(
                    mapOf(
                        "intent" to Schema.builder().type(Type.Known.STRING).build(),
                        "target_event_id" to Schema.builder().type(Type.Known.INTEGER).nullable(true).build(),
                        "decision" to Schema.builder().type(Type.Known.STRING).build(),
                        "score_adjustment" to Schema.builder().type(Type.Known.NUMBER).build(),
                        "reply_ja" to Schema.builder().type(Type.Known.STRING).build(),
                        "audit_reason_ja" to Schema.builder().type(Type.Known.STRING).build(),
                    )
                )
                .required(
                    listOf(
                        "intent",
                        "decision",
                        "score_adjustment",
                        "reply_ja",
                        "audit_reason_ja",
                    )
                )
                .build()
        }

        private const val MODEL_CACHE_TTL_MS = 60L * 60L * 1000L // 1時間
        private const val MODEL_REFRESH_ERROR_COOLDOWN_MS = 5L * 60L * 1000L // 失敗時は5分クールダウン
        private const val MAX_LISTED_MODELS = 500

        private val STANDARD_EXCLUDED_KEYWORDS = listOf(
            "embedding",
            "imagen",
            "veo",
            "aqa",
            "tts",
            "transcribe",
            "translate",
            "robotics",
            "computer-use",
            "deep-research",
            "nano-banana",
            "live",
            "native-audio",
            "dialog",
            "image-generation",
            "tuning",
        )

        private val LIVE_EXCLUDED_KEYWORDS = listOf(
            "embedding",
            "imagen",
            "veo",
            "transcribe",
            "translate",
        )

        private val GEMINI_VERSION_REGEX = Regex("""^gemini-(\d+)(?:\.(\d+))?""", RegexOption.IGNORE_CASE)

        fun normalizeModelId(rawName: String): String =
            rawName.trim().substringAfterLast("/").trim()

        fun isSelectableStandardModel(modelId: String, supportedActions: List<String> = emptyList()): Boolean {
            val lower = modelId.lowercase()
            if (!lower.startsWith("gemini-")) return false
            if (STANDARD_EXCLUDED_KEYWORDS.any { lower.contains(it) }) return false
            if (supportedActions.isNotEmpty() && supportedActions.none { it.equals("generateContent", ignoreCase = true) }) {
                return false
            }
            return true
        }

        fun isSelectableLiveModel(modelId: String, supportedActions: List<String> = emptyList()): Boolean {
            val lower = modelId.lowercase()
            if (!lower.startsWith("gemini-")) return false
            if (LIVE_EXCLUDED_KEYWORDS.any { lower.contains(it) }) return false
            return supportedActions.any { it.equals("bidiGenerateContent", ignoreCase = true) } ||
                lower.contains("live") ||
                lower.contains("native-audio")
        }

        private fun extractVersionKey(modelId: String): Pair<Int, Int> {
            val match = GEMINI_VERSION_REGEX.find(modelId) ?: return 0 to 0
            val major = match.groupValues[1].toIntOrNull() ?: 0
            val minor = match.groupValues[2].toIntOrNull() ?: 0
            return major to minor
        }

        fun sortAndMergeModels(discovered: Collection<String>, recommended: List<String>): List<String> {
            val recommendedIndex = recommended.withIndex().associate { (idx, id) -> id.lowercase() to idx }
            val merged = linkedMapOf<String, String>()
            for (id in discovered) {
                val trimmed = id.trim()
                if (trimmed.isNotEmpty()) merged.putIfAbsent(trimmed.lowercase(), trimmed)
            }
            for (id in recommended) {
                val trimmed = id.trim()
                if (trimmed.isNotEmpty()) merged.putIfAbsent(trimmed.lowercase(), trimmed)
            }
            return merged.values.sortedWith(
                compareByDescending<String> { extractVersionKey(it).first }
                    .thenByDescending { extractVersionKey(it).second }
                    .thenBy { recommendedIndex[it.lowercase()] ?: Int.MAX_VALUE }
                    .thenBy { it.lowercase() }
            )
        }
    }
}

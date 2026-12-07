package bot.command.slash.mod

import com.jagrosh.jdautilities.command.SlashCommand
import com.jagrosh.jdautilities.command.SlashCommandEvent
import jp.simplespace.ai.GcpBillingBigQueryClient
import jp.simplespace.ai.LiveVoiceChatManager
import jp.simplespace.aiUsageService
import jp.simplespace.db.AiModelPricing
import jp.simplespace.db.AiTaskType
import jp.simplespace.discord.OhagiBot
import jp.simplespace.discord.utils.simpleTitleAndDescriptionContainer
import kotlinx.coroutines.launch
import net.dv8tion.jda.api.interactions.DiscordLocale
import net.dv8tion.jda.api.interactions.commands.OptionType
import net.dv8tion.jda.api.interactions.commands.build.OptionData
import net.dv8tion.jda.api.interactions.commands.build.SubcommandGroupData
import java.awt.Color
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Locale

private fun usageSubcommandGroup(): SubcommandGroupData =
    SubcommandGroupData("usage", "Gemini API クレジット使用状況・履歴を確認します（管理者限定）")
        .setNameLocalization(DiscordLocale.JAPANESE, "api使用状況")

private val JST = ZoneId.of("Asia/Tokyo")

private fun resolveSinceMillis(period: String): Pair<Long?, String> {
    val now = ZonedDateTime.now(JST)
    return when (period.lowercase()) {
        "today" -> now.toLocalDate().atStartOfDay(JST).toInstant().toEpochMilli() to "今日（JST 0:00〜）"
        "24h" -> (System.currentTimeMillis() - 24L * 3600_000L) to "直近24時間"
        "7d" -> (System.currentTimeMillis() - 7L * 24L * 3600_000L) to "直近7日間"
        "30d" -> (System.currentTimeMillis() - 30L * 24L * 3600_000L) to "直近30日間"
        "all" -> null to "全期間"
        else -> now.withDayOfMonth(1).toLocalDate().atStartOfDay(JST).toInstant().toEpochMilli() to "今月（${now.year}年${now.monthValue}月）"
    }
}

private fun formatTokens(n: Long): String = when {
    n >= 1_000_000L -> String.format(Locale.US, "%.2fM", n / 1_000_000.0)
    n >= 1_000L -> String.format(Locale.US, "%.1fK", n / 1_000.0)
    else -> n.toString()
}

private fun taskDisplayLabel(taskKey: String): String =
    AiTaskType.fromString(taskKey)?.displayName ?: taskKey

class UsageSummaryMod : SlashCommand() {
    init {
        name = "summary"
        help = "Gemini API のクレジット使用状況・モデル別/機能別内訳を集計表示します（管理者限定）。"
        ownerCommand = true
        subcommandGroup = usageSubcommandGroup()
        val periodOpt = OptionData(OptionType.STRING, "period", "集計期間（デフォルト: 今月）", false)
            .addChoice("今月 (month)", "month")
            .addChoice("今日 (today)", "today")
            .addChoice("直近24時間 (24h)", "24h")
            .addChoice("直近7日間 (7d)", "7d")
            .addChoice("直近30日間 (30d)", "30d")
            .addChoice("全期間 (all)", "all")
        options = listOf(
            periodOpt,
            OptionData(OptionType.BOOLEAN, "this_guild", "true でこのサーバーのみ集計（デフォルト: ボット全体）", false),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val period = event.optString("period") ?: "month"
        val thisGuildOnly = event.getOption("this_guild")?.asBoolean ?: false
        val guildFilter = if (thisGuildOnly) event.guild?.id else null
        val (sinceMs, periodLabel) = resolveSinceMillis(period)

        val summary = aiUsageService.summarize(sinceMs = sinceMs, guildId = guildFilter)
        val activeLive = LiveVoiceChatManager.listActiveSnapshots()
            .filter { guildFilter == null || it.guildId == guildFilter }
        val activeLiveUsd = activeLive.sumOf { it.estimatedCostUsd }

        val scopeLabel = if (guildFilter != null) "このサーバーのみ" else "ボット全体"
        val desc = buildString {
            append("- **対象**: $scopeLabel | **期間**: $periodLabel\n")
            append("- **累計APIコール**: **${summary.totalCalls}回**\n")
            append(
                "- **累計トークン**: 入力 `${formatTokens(summary.totalInputTokens)}` / 出力 `${formatTokens(summary.totalOutputTokens)}`" +
                    (if (summary.totalThinkingTokens > 0L) " / 思考 `${formatTokens(summary.totalThinkingTokens)}`" else "") +
                    (if (summary.totalCachedTokens > 0L) " / キャッシュ `${formatTokens(summary.totalCachedTokens)}`" else "") +
                    "\n"
            )
            append("- **推定消費クレジット**: **${AiModelPricing.formatUsdAndJpy(summary.totalEstimatedCostUsd)}**\n")
            if (activeLive.isNotEmpty()) {
                append("- **🔴 稼働中 Live セッション (${activeLive.size}件)**: 進行中見込み **+${AiModelPricing.formatUsdAndJpy(activeLiveUsd)}**\n")
            }

            if (summary.byModel.isNotEmpty()) {
                append("\n### モデル別内訳\n")
                summary.byModel.take(10).forEach { m ->
                    append(
                        "- `${m.key}`: **${AiModelPricing.formatUsdAndJpy(m.estimatedCostUsd)}** " +
                            "(${m.calls}回 / in `${formatTokens(m.inputTokens)}`, out `${formatTokens(m.outputTokens + m.thinkingTokens)}`)\n"
                    )
                }
            }

            if (summary.byTask.isNotEmpty()) {
                append("\n### 機能別内訳\n")
                summary.byTask.forEach { t ->
                    append(
                        "- **${taskDisplayLabel(t.key)}** (`${t.key}`): **${AiModelPricing.formatUsdAndJpy(t.estimatedCostUsd)}** (${t.calls}回)\n"
                    )
                }
            }

            if (summary.totalCalls == 0L && activeLive.isEmpty()) {
                append("\n（この期間の記録はまだありません）\n")
            }
            append("\n-# ※ 金額は各モデルの公開トークン単価（1$=150円換算）に基づく概算です。直近履歴は `/mod usage history` で確認できます。")
        }.trim()

        event.replyComponents(
            simpleTitleAndDescriptionContainer("📊 Gemini API クレジット使用状況", desc, Color(0x36, 0xB8, 0xFA))
        ).useComponentsV2().setEphemeral(true).queue()
    }
}

class UsageHistoryMod : SlashCommand() {
    init {
        name = "history"
        help = "Gemini API の直近コール履歴（使用モデル・トークン・概算コスト）を表示します（管理者限定）。"
        ownerCommand = true
        subcommandGroup = usageSubcommandGroup()
        val taskOpt = OptionData(OptionType.STRING, "task", "機能で絞り込む（任意）", false)
        AiTaskType.entries.forEach { t -> taskOpt.addChoice("${t.displayName} (${t.name})", t.name) }
        options = listOf(
            OptionData(OptionType.INTEGER, "limit", "表示件数（1〜25、デフォルト 15）", false).setRequiredRange(1, 25),
            OptionData(OptionType.STRING, "model", "モデル名で部分一致フィルタ（任意、例: live / hydrogen）", false),
            taskOpt,
            OptionData(OptionType.BOOLEAN, "this_guild", "true でこのサーバーの履歴のみ表示（デフォルト: ボット全体）", false),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val limit = event.getOption("limit")?.asInt ?: 15
        val modelFilter = event.optString("model")?.trim()?.takeIf { it.isNotEmpty() }
        val taskFilter = event.optString("task")?.trim()?.takeIf { it.isNotEmpty() }
        val thisGuildOnly = event.getOption("this_guild")?.asBoolean ?: false
        val guildFilter = if (thisGuildOnly) event.guild?.id else null

        val records = aiUsageService.listRecent(
            limit = limit,
            guildId = guildFilter,
            modelFilter = modelFilter,
            taskFilter = taskFilter,
        )

        val desc = if (records.isEmpty()) {
            "条件に一致する API 使用履歴はまだありません。"
        } else {
            buildString {
                records.forEach { r ->
                    val ts = r.createdAt / 1000L
                    val thinkTag = r.thinkingLevel?.let { "/$it" }.orEmpty()
                    val thinkTok = if (r.thinkingTokens > 0L) "+思考${formatTokens(r.thinkingTokens)}" else ""
                    val notePart = r.note?.takeIf { it.isNotBlank() }?.let { " — ${it.take(55)}" }.orEmpty()
                    append(
                        "- **#${r.id}** <t:$ts:R> **[${taskDisplayLabel(r.taskType)}]** `${r.modelName}$thinkTag`\n" +
                            "  in `${formatTokens(r.inputTokens)}` / out `${formatTokens(r.outputTokens)}$thinkTok` → **${AiModelPricing.formatUsdAndJpy(r.estimatedCostUsd)}**$notePart\n"
                    )
                }
            }.trim().take(3900)
        }

        event.replyComponents(
            simpleTitleAndDescriptionContainer("🧾 Gemini API 使用履歴（最新${records.size}件）", desc, Color(0x36, 0xB8, 0xFA))
        ).useComponentsV2().setEphemeral(true).queue()
    }
}

class UsageBillingMod : SlashCommand() {
    init {
        name = "billing"
        help = "Google Cloud Billing（BigQuery エクスポート）から実際の請求額・適用クレジット額を取得します（管理者限定）。"
        ownerCommand = true
        subcommandGroup = usageSubcommandGroup()
        val periodOpt = OptionData(OptionType.STRING, "period", "集計期間（デフォルト: 今月）", false)
            .addChoice("今月請求分 (month)", "month")
            .addChoice("先月請求分 (prev_month)", "prev_month")
            .addChoice("直近7日間 (7d)", "7d")
            .addChoice("直近30日間 (30d)", "30d")
        options = listOf(
            periodOpt,
            OptionData(OptionType.BOOLEAN, "all_services", "true で全 GCP サービスの SKU 内訳を表示（デフォルト: Vertex AI / Gemini 系のみ）", false),
        )
    }

    override fun execute(event: SlashCommandEvent) {
        val cfg = GcpBillingBigQueryClient.loadConfig()
        if (!cfg.isConfigured) {
            val guide = buildString {
                append("Google Cloud Billing の BigQuery エクスポート設定がまだ未設定です。\n\n")
                append("### セットアップ手順\n")
                append("1. GCP コンソールの **お支払い → 課金データのエクスポート → BigQuery エクスポート** で標準使用量データのエクスポートを有効化\n")
                append("2. Bot のサービスアカウント（ADC）に `roles/bigquery.jobUser` と対象データセットの `roles/bigquery.dataViewer` を付与\n")
                append("3. 環境変数（または `application.yaml` の `billing:`）に以下を設定：\n")
                append("   - `GCP_BILLING_BQ_TABLE`: `<project>.<dataset>.gcp_billing_export_v1_<BILLING_ID>`\n")
                append("   - `GCP_BILLING_BQ_PROJECT`: クエリ実行プロジェクトID（省略時は `GCP_PROJECT_ID` を使用）\n")
                append("   - `GCP_BILLING_CREDENTIALS_PATH`: 別サービスアカウントJSONを使う場合のみ任意指定")
            }
            event.replyComponents(
                simpleTitleAndDescriptionContainer("⚙️ BigQuery 課金連携が未設定です", guide, Color.ORANGE)
            ).useComponentsV2().setEphemeral(true).queue()
            return
        }

        val period = event.optString("period") ?: "month"
        val allServices = event.getOption("all_services")?.asBoolean ?: false

        event.deferReply(true).queue { hook ->
            OhagiBot.scope.launch {
                val res = GcpBillingBigQueryClient.fetchBillingReport(period = period, allServices = allServices)
                res.onSuccess { rep ->
                    val cur = rep.currency
                    val body = buildString {
                        append("- **対象期間**: ${rep.periodLabel} | **通貨**: `$cur`\n")
                        append("### Vertex AI / Gemini 実請求\n")
                        append("- **利用総額**: **${GcpBillingBigQueryClient.formatMoney(rep.aiGrossCost, cur)}**\n")
                        append("- **クレジット適用額**: `${GcpBillingBigQueryClient.formatMoney(rep.aiCredits, cur)}`\n")
                        append("- **正味請求額**: **${GcpBillingBigQueryClient.formatMoney(rep.aiNetCost, cur)}**\n\n")
                        append("### GCP 全体合計\n")
                        append("- 総額: `${GcpBillingBigQueryClient.formatMoney(rep.totalGrossCost, cur)}` / クレジット: `${GcpBillingBigQueryClient.formatMoney(rep.totalCredits, cur)}` / 正味: **${GcpBillingBigQueryClient.formatMoney(rep.totalNetCost, cur)}**\n")
                        if (rep.skuBreakdown.isNotEmpty()) {
                            append("\n### SKU 別内訳（上位${rep.skuBreakdown.size}件）\n")
                            rep.skuBreakdown.forEach { s ->
                                val svcPrefix = if (allServices) "[${s.serviceName}] " else ""
                                append("- $svcPrefix`${s.skuDescription.take(65)}`: **${GcpBillingBigQueryClient.formatMoney(s.grossCost, cur)}** (正味 `${GcpBillingBigQueryClient.formatMoney(s.netCost, cur)}`)\n")
                            }
                        } else {
                            append("\n（該当期間の課金レコードはまだエクスポートされていません）\n")
                        }
                        if (!rep.latestUsageEndTime.isNullOrBlank()) {
                            append("\n-# 最新エクスポート時刻 (UTC): `${rep.latestUsageEndTime}` ※ BigQuery 反映には数時間の遅延があります")
                        }
                    }.trim().take(3900)
                    hook.editOriginalComponents(
                        simpleTitleAndDescriptionContainer("💳 GCP 実請求・クレジット使用状況", body, Color(0x2E, 0xCC, 0x71))
                    ).useComponentsV2().queue()
                }.onFailure { err ->
                    hook.editOriginalComponents(
                        simpleTitleAndDescriptionContainer(
                            "取得に失敗しました",
                            "BigQuery 課金データの取得に失敗しました。\n理由: `${err.message ?: err.javaClass.simpleName}`",
                            Color.RED,
                        )
                    ).useComponentsV2().queue()
                }
            }
        }
    }
}

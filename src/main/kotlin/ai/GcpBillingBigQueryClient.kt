package jp.simplespace.ai

import com.google.auth.oauth2.GoogleCredentials
import jp.simplespace.discord.OhagiBot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.FileInputStream
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.concurrent.TimeUnit

data class GcpBillingConfig(
    val projectId: String?,
    val bigQueryTable: String?,
    val credentialsPath: String?,
) {
    val isConfigured: Boolean
        get() = !projectId.isNullOrBlank() && !bigQueryTable.isNullOrBlank()
}

data class BillingSkuItem(
    val serviceName: String,
    val skuDescription: String,
    val grossCost: Double,
    val credits: Double,
    val netCost: Double,
)

data class BillingQueryReport(
    val periodLabel: String,
    val currency: String,
    val totalGrossCost: Double,
    val totalCredits: Double,
    val totalNetCost: Double,
    val aiGrossCost: Double,
    val aiCredits: Double,
    val aiNetCost: Double,
    val skuBreakdown: List<BillingSkuItem>,
    val latestUsageEndTime: String?,
)

/**
 * Google Cloud Billing の BigQuery エクスポートテーブルを BigQuery REST API で直接参照し、
 * 実請求額・適用クレジット額・SKU別内訳を取得するクライアント。
 */
object GcpBillingBigQueryClient {
    private const val BQ_SCOPE = "https://www.googleapis.com/auth/bigquery.readonly"
    private val SAFE_TABLE_REGEX = Regex("""^[a-zA-Z0-9_\-.:`]+$""")
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val JST = ZoneId.of("Asia/Tokyo")

    private val json = Json { ignoreUnknownKeys = true }
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    fun loadConfig(): GcpBillingConfig {
        val billingSection = runCatching { OhagiBot.config.config("billing") }.getOrNull()
        val aiSection = runCatching { OhagiBot.config.config("ai") }.getOrNull()

        fun clean(raw: String?): String? =
            raw?.trim()?.takeIf { it.isNotEmpty() && !it.startsWith("$") }

        val table = clean(runCatching { billingSection?.propertyOrNull("bigquery_table")?.getString() }.getOrNull())
            ?: clean(System.getenv("GCP_BILLING_BQ_TABLE"))

        val project = clean(runCatching { billingSection?.propertyOrNull("bigquery_project")?.getString() }.getOrNull())
            ?: clean(System.getenv("GCP_BILLING_BQ_PROJECT"))
            ?: clean(runCatching { aiSection?.propertyOrNull("gcp_project_id")?.getString() }.getOrNull())
            ?: clean(System.getenv("GCP_PROJECT_ID"))
            ?: clean(System.getenv("GOOGLE_CLOUD_PROJECT"))

        val credsPath = clean(runCatching { billingSection?.propertyOrNull("credentials_path")?.getString() }.getOrNull())
            ?: clean(System.getenv("GCP_BILLING_CREDENTIALS_PATH"))

        return GcpBillingConfig(
            projectId = project,
            bigQueryTable = table,
            credentialsPath = credsPath,
        )
    }

    private fun obtainAccessToken(credentialsPath: String?): String {
        val baseCreds = if (!credentialsPath.isNullOrBlank()) {
            FileInputStream(credentialsPath).use { GoogleCredentials.fromStream(it) }
        } else {
            GoogleCredentials.getApplicationDefault()
        }
        val scoped = baseCreds.createScoped(listOf(BQ_SCOPE))
        scoped.refreshIfExpired()
        val token = scoped.accessToken ?: run {
            scoped.refresh()
            scoped.accessToken
        }
        return token?.tokenValue
            ?: throw IllegalStateException("Google Cloud のアクセストークンを取得できませんでした（ADC / サービスアカウント設定を確認してください）。")
    }

    suspend fun fetchBillingReport(
        period: String = "month",
        allServices: Boolean = false,
    ): Result<BillingQueryReport> = withContext(Dispatchers.IO) {
        runCatching {
            val cfg = loadConfig()
            val projectId = cfg.projectId?.trim()
                ?: throw IllegalStateException("GCP プロジェクトID（`GCP_BILLING_BQ_PROJECT` または `GCP_PROJECT_ID`）が未設定です。")
            val rawTable = cfg.bigQueryTable?.trim()?.removeSurrounding("`")
                ?: throw IllegalStateException("BigQuery 課金エクスポートテーブル（`GCP_BILLING_BQ_TABLE`）が未設定です。")
            if (!SAFE_TABLE_REGEX.matches(rawTable)) {
                throw IllegalArgumentException("`GCP_BILLING_BQ_TABLE` の形式が不正です: $rawTable")
            }

            val now = ZonedDateTime.now(JST)
            val (whereClause, periodLabel) = when (period.lowercase()) {
                "prev_month" -> {
                    val prev = now.minusMonths(1)
                    val ym = prev.format(DateTimeFormatter.ofPattern("yyyyMM"))
                    "invoice.month = '$ym'" to "先月（${prev.year}年${prev.monthValue}月 請求分）"
                }
                "7d" -> {
                    "usage_start_time >= TIMESTAMP_SUB(CURRENT_TIMESTAMP(), INTERVAL 7 DAY)" to "直近7日間"
                }
                "30d" -> {
                    "usage_start_time >= TIMESTAMP_SUB(CURRENT_TIMESTAMP(), INTERVAL 30 DAY)" to "直近30日間"
                }
                else -> {
                    val ym = now.format(DateTimeFormatter.ofPattern("yyyyMM"))
                    "invoice.month = '$ym'" to "今月（${now.year}年${now.monthValue}月 請求分）"
                }
            }

            val token = obtainAccessToken(cfg.credentialsPath)

            // 1. 全体＆Vertex AI/Gemini 合計クエリ
            val summarySql = """
                SELECT
                  ANY_VALUE(currency) AS currency,
                  IFNULL(SUM(cost), 0) AS total_gross,
                  IFNULL(SUM((SELECT IFNULL(SUM(c.amount), 0) FROM UNNEST(credits) c)), 0) AS total_credits,
                  IFNULL(SUM(IF(LOWER(service.description) LIKE '%vertex%' OR LOWER(service.description) LIKE '%gemini%' OR LOWER(service.description) LIKE '%generative%', cost, 0)), 0) AS ai_gross,
                  IFNULL(SUM(IF(LOWER(service.description) LIKE '%vertex%' OR LOWER(service.description) LIKE '%gemini%' OR LOWER(service.description) LIKE '%generative%', (SELECT IFNULL(SUM(c.amount), 0) FROM UNNEST(credits) c), 0)), 0) AS ai_credits,
                  CAST(MAX(usage_end_time) AS STRING) AS latest_usage_end
                FROM `$rawTable`
                WHERE $whereClause
            """.trimIndent()

            val summaryRows = executeBigQuery(projectId, token, summarySql)
            val first = summaryRows.firstOrNull()
            val currency = first?.getOrNull(0)?.takeIf { it.isNotBlank() } ?: "JPY"
            val totalGross = first?.getOrNull(1)?.toDoubleOrNull() ?: 0.0
            val totalCredits = first?.getOrNull(2)?.toDoubleOrNull() ?: 0.0
            val aiGross = first?.getOrNull(3)?.toDoubleOrNull() ?: 0.0
            val aiCredits = first?.getOrNull(4)?.toDoubleOrNull() ?: 0.0
            val latestEnd = first?.getOrNull(5)?.takeIf { it.isNotBlank() }

            // 2. SKU別内訳クエリ
            val serviceFilter = if (allServices) {
                ""
            } else {
                "AND (LOWER(service.description) LIKE '%vertex%' OR LOWER(service.description) LIKE '%gemini%' OR LOWER(service.description) LIKE '%generative%')"
            }
            val skuSql = """
                SELECT
                  service.description AS service_name,
                  sku.description AS sku_desc,
                  IFNULL(SUM(cost), 0) AS gross_cost,
                  IFNULL(SUM((SELECT IFNULL(SUM(c.amount), 0) FROM UNNEST(credits) c)), 0) AS credits
                FROM `$rawTable`
                WHERE $whereClause
                  $serviceFilter
                GROUP BY 1, 2
                HAVING gross_cost != 0 OR credits != 0
                ORDER BY gross_cost DESC
                LIMIT 12
            """.trimIndent()

            val skuRows = executeBigQuery(projectId, token, skuSql).map { row ->
                val gross = row.getOrNull(2)?.toDoubleOrNull() ?: 0.0
                val cred = row.getOrNull(3)?.toDoubleOrNull() ?: 0.0
                BillingSkuItem(
                    serviceName = row.getOrNull(0).orEmpty().ifBlank { "Unknown" },
                    skuDescription = row.getOrNull(1).orEmpty().ifBlank { "Unknown SKU" },
                    grossCost = gross,
                    credits = cred,
                    netCost = gross + cred,
                )
            }

            BillingQueryReport(
                periodLabel = periodLabel,
                currency = currency,
                totalGrossCost = totalGross,
                totalCredits = totalCredits,
                totalNetCost = totalGross + totalCredits,
                aiGrossCost = aiGross,
                aiCredits = aiCredits,
                aiNetCost = aiGross + aiCredits,
                skuBreakdown = skuRows,
                latestUsageEndTime = latestEnd,
            )
        }
    }

    private fun executeBigQuery(projectId: String, accessToken: String, sql: String): List<List<String?>> {
        val url = "https://bigquery.googleapis.com/bigquery/v2/projects/$projectId/queries"
        val payload = buildJsonObject {
            put("query", sql)
            put("useLegacySql", false)
            put("timeoutMs", 30_000)
        }.toString()

        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $accessToken")
            .post(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        httpClient.newCall(req).execute().use { resp ->
            val bodyStr = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                val errMsg = runCatching {
                    json.parseToJsonElement(bodyStr).jsonObject["error"]?.jsonObject?.get("message")?.jsonPrimitive?.contentOrNull
                }.getOrNull() ?: bodyStr.take(300)
                throw IllegalStateException("BigQuery API エラー (HTTP ${resp.code}): $errMsg")
            }
            val root = json.parseToJsonElement(bodyStr).jsonObject
            val rowsArr = root["rows"]?.jsonArray ?: return emptyList()
            return rowsArr.map { rowEl ->
                val fields = rowEl.jsonObject["f"]?.jsonArray ?: return@map emptyList()
                fields.map { fEl ->
                    val v = (fEl as? JsonObject)?.get("v")
                    if (v is JsonPrimitive && !v.isString && v.content == "null") null
                    else (v as? JsonPrimitive)?.contentOrNull
                }
            }
        }
    }

    fun formatMoney(amount: Double, currency: String): String {
        return when (currency.uppercase()) {
            "JPY" -> String.format(Locale.US, "¥%,.1f", amount)
            "USD" -> String.format(Locale.US, "$%,.4f", amount)
            else -> String.format(Locale.US, "%,.2f %s", amount, currency)
        }
    }
}

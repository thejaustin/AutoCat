package app.lawnchair.categorization.llm

import android.content.Context
import app.lawnchair.categorization.learning.UserCorrectionLearner
import app.lawnchair.data.tab.TabDatabase
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Perplexity LLM provider implementation.
 *
 * Uses the Perplexity Agent API (`POST https://api.perplexity.ai/v1/agent`) with
 * declarative [ModelParameters], shared [CategorizationPrompts], per-user organization hints,
 * and token/latency telemetry.
 *
 * API Docs: https://docs.perplexity.ai/
 */
class PerplexityProvider(
    private val context: Context,
    private val apiKey: String? = null,
) : LLMProvider {

    override val name: String = "Perplexity"

    override val requiresApiKey: Boolean = true

    override suspend fun getCurrentModel(): ModelInfo? {
        return if (isAvailable()) {
            ModelRegistry.getModelById("perplexity", effectiveModel)
        } else {
            null
        }
    }

    private val effectiveApiKey: String
        get() = LLMProviderUtils.resolveApiKey(
            constructorKey = apiKey,
            context = context,
            prefKeyGetter = { it.llmPerplexityKey.get() },
            envVarName = "PERPLEXITY_API_KEY",
            tag = TAG,
            providerName = "Perplexity",
        )

    private val effectiveModel: String
        get() {
            val resolved = LLMProviderUtils.resolveModel(
                context = context,
                providerId = "perplexity",
                prefModelGetter = { it.llmPerplexityModel.get() },
                defaultModel = DEFAULT_MODEL,
                tag = TAG,
            )
            return normalizeLegacyModelId(resolved)
        }

    private val httpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(5, 5, TimeUnit.MINUTES))
            .connectTimeout(30, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .build()
    }

    private suspend fun loadUserHints(): String = runCatching {
        val dao = TabDatabase.getInstance(context).categoryDao()
        UserCorrectionLearner.getInstance(context, dao).generateLLMHintText()
    }.getOrDefault("")

    override suspend fun isAvailable(): Boolean {
        val available = effectiveApiKey.isNotEmpty()
        android.util.Log.d(TAG, "Perplexity provider available: $available")
        return available
    }

    override suspend fun testConnection(): TestResult = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        try {
            LLMLogger.logInfo(
                provider = name,
                operation = "TEST_CONNECTION",
                message = "Testing connection to Perplexity",
                details = mapOf("model" to effectiveModel),
            )

            val response = callPerplexityAPIWithFallback("Respond with 'OK'")
            val latency = System.currentTimeMillis() - startTime
            val outputText = extractAgentOutputText(response)

            if (outputText.isNotBlank()) {
                LLMLogger.logInfo(
                    provider = name,
                    operation = "TEST_CONNECTION",
                    message = "Connection test successful",
                    details = mapOf(
                        "latencyMs" to latency,
                        "model" to effectiveModel,
                    ),
                )
                TestResult(
                    success = true,
                    message = "Successfully connected to Perplexity",
                    latencyMs = latency,
                    modelVersion = effectiveModel,
                )
            } else {
                val errorMsg = "Invalid response format from Perplexity"
                LLMLogger.logWarning(
                    provider = name,
                    operation = "TEST_CONNECTION",
                    message = errorMsg,
                )
                TestResult(
                    success = false,
                    message = errorMsg,
                    latencyMs = latency,
                )
            }
        } catch (e: Exception) {
            val latency = System.currentTimeMillis() - startTime
            LLMLogger.logError(
                provider = name,
                operation = "TEST_CONNECTION",
                error = e,
                context = mapOf("latencyMs" to latency),
            )
            TestResult(
                success = false,
                message = "Connection test failed: ${e.message}",
                latencyMs = latency,
                error = e,
            )
        }
    }

    companion object {
        private const val TAG = "PerplexityProvider"
        private const val DEFAULT_MODEL = "perplexity/sonar"
        private const val AGENT_ENDPOINT = "https://api.perplexity.ai/v1/agent"

        private fun normalizeLegacyModelId(modelId: String): String = when (modelId) {
            "sonar" -> "perplexity/sonar"
            "sonar-pro" -> "perplexity/sonar-pro"
            "sonar-reasoning" -> "perplexity/sonar-reasoning-pro"
            else -> modelId
        }
    }

    override suspend fun categorizeApp(
        appName: String,
        appPackage: String,
        appDescription: String?,
        availableTabs: List<String>,
    ): CategorizationResult = withContext(Dispatchers.IO) {
        try {
            LLMLogger.logDebug(
                provider = name,
                operation = "CATEGORIZE_APP",
                message = "Categorizing app: $appName",
                details = mapOf(
                    "package" to appPackage,
                    "model" to effectiveModel,
                ),
            )

            val prompt = CategorizationPrompts.buildSingleAppPrompt(
                appName = appName,
                appPackage = appPackage,
                appDescription = appDescription,
                availableTabs = availableTabs,
                userHints = loadUserHints(),
                languageInstruction = LLMProviderUtils.getLanguageInstruction(context),
            )
            val startTime = System.currentTimeMillis()
            val response = callPerplexityAPIWithFallback(prompt)
            val latencyMs = System.currentTimeMillis() - startTime
            val result = parseResponse(response, availableTabs, latencyMs)

            LLMLogger.logInfo(
                provider = name,
                operation = "CATEGORIZE_APP",
                message = "Successfully categorized: $appName -> ${result.tabName}",
                details = mapOf(
                    "package" to appPackage,
                    "tabName" to result.tabName,
                    "confidence" to result.confidence,
                    "latencyMs" to latencyMs,
                ),
            )

            result
        } catch (e: Exception) {
            LLMLogger.logError(
                provider = name,
                operation = "CATEGORIZE_APP",
                error = e,
                context = mapOf(
                    "package" to appPackage,
                    "appName" to appName,
                ),
            )
            throw LLMException("Perplexity categorization failed: ${e.message}", e)
        }
    }

    override suspend fun categorizeAppBatch(
        apps: List<AppBatchInfo>,
        availableTabs: List<String>,
    ): Map<String, CategorizationResult> = withContext(Dispatchers.IO) {
        try {
            LLMLogger.logDebug(
                provider = name,
                operation = "CATEGORIZE_BATCH",
                message = "Categorizing ${apps.size} apps in batch",
                details = mapOf(
                    "batchSize" to apps.size,
                    "model" to effectiveModel,
                ),
            )

            val prompt = CategorizationPrompts.buildBatchPrompt(
                apps = apps,
                availableTabs = availableTabs,
                userHints = loadUserHints(),
                languageInstruction = LLMProviderUtils.getLanguageInstruction(context),
            )
            val startTime = System.currentTimeMillis()
            val response = callPerplexityAPIWithFallback(prompt)
            val latencyMs = System.currentTimeMillis() - startTime
            val results = parseBatchResponse(response, availableTabs, latencyMs)

            LLMLogger.logInfo(
                provider = name,
                operation = "CATEGORIZE_BATCH",
                message = "Successfully categorized ${results.size} apps in batch",
                details = mapOf(
                    "requestedApps" to apps.size,
                    "successfulApps" to results.size,
                    "latencyMs" to latencyMs,
                ),
            )

            results
        } catch (e: Exception) {
            LLMLogger.logWarning(
                provider = name,
                operation = "CATEGORIZE_BATCH",
                message = "Batch categorization failed, falling back to sequential",
                details = mapOf(
                    "error" to (e.message ?: "Unknown error"),
                    "batchSize" to apps.size,
                ),
            )

            val results = mutableMapOf<String, CategorizationResult>()
            apps.forEach { app ->
                try {
                    val result = categorizeApp(
                        appName = app.appName,
                        appPackage = app.packageName,
                        appDescription = app.appDescription,
                        availableTabs = availableTabs,
                    )
                    results[app.packageName] = result
                } catch (ex: Exception) {
                    LLMLogger.logError(
                        provider = name,
                        operation = "CATEGORIZE_BATCH_FALLBACK",
                        error = ex,
                        context = mapOf(
                            "package" to app.packageName,
                            "appName" to app.appName,
                        ),
                    )
                }
            }
            results
        }
    }

    override suspend fun suggestCategories(
        installedApps: List<String>,
        existingTabs: List<String>,
        maxSuggestions: Int,
    ): List<SuggestedCategory> = withContext(Dispatchers.IO) {
        try {
            LLMLogger.logDebug(
                provider = name,
                operation = "SUGGEST_CATEGORIES",
                message = "Suggesting categories for ${installedApps.size} apps",
                details = mapOf(
                    "appsCount" to installedApps.size,
                    "maxSuggestions" to maxSuggestions,
                    "model" to effectiveModel,
                ),
            )

            val prompt = CategorizationPrompts.buildSuggestionPrompt(
                installedApps = installedApps,
                existingTabs = existingTabs,
                maxSuggestions = maxSuggestions,
                userHints = loadUserHints(),
                languageInstruction = LLMProviderUtils.getLanguageInstruction(context),
            )
            val response = callPerplexityAPIWithFallback(prompt)
            val suggestions = CategorizationPrompts.parseSuggestionResults(extractAgentOutputText(response))

            LLMLogger.logInfo(
                provider = name,
                operation = "SUGGEST_CATEGORIES",
                message = "Successfully generated ${suggestions.size} category suggestions",
                details = mapOf("suggestionsCount" to suggestions.size),
            )

            suggestions
        } catch (e: Exception) {
            LLMLogger.logError(
                provider = name,
                operation = "SUGGEST_CATEGORIES",
                error = e,
                context = mapOf(
                    "appsCount" to installedApps.size,
                    "maxSuggestions" to maxSuggestions,
                ),
            )
            throw LLMException("Perplexity category suggestion failed: ${e.message}", e)
        }
    }

    override suspend fun suggestFolders(
        tabName: String,
        apps: List<AppBatchInfo>,
    ): List<SuggestedFolder> = withContext(Dispatchers.IO) {
        try {
            LLMLogger.logDebug(
                provider = name,
                operation = "SUGGEST_FOLDERS",
                message = "Suggesting folders for ${apps.size} apps in '$tabName' tab",
                details = mapOf(
                    "tabName" to tabName,
                    "appsCount" to apps.size,
                    "model" to effectiveModel,
                ),
            )

            val prompt = CategorizationPrompts.buildFolderSuggestionPrompt(
                tabName = tabName,
                apps = apps,
                userHints = loadUserHints(),
                languageInstruction = LLMProviderUtils.getLanguageInstruction(context),
            )
            val response = callPerplexityAPIWithFallback(prompt)
            val folders = CategorizationPrompts.parseFolderSuggestionResults(extractAgentOutputText(response))

            LLMLogger.logInfo(
                provider = name,
                operation = "SUGGEST_FOLDERS",
                message = "Successfully generated ${folders.size} folder suggestions",
                details = mapOf(
                    "tabName" to tabName,
                    "foldersCount" to folders.size,
                ),
            )

            folders
        } catch (e: Exception) {
            LLMLogger.logError(
                provider = name,
                operation = "SUGGEST_FOLDERS",
                error = e,
                context = mapOf(
                    "appsCount" to apps.size,
                    "tabName" to tabName,
                ),
            )
            throw LLMException("Perplexity folder suggestion failed: ${e.message}", e)
        }
    }

    override suspend fun generateText(prompt: String): String = withContext(Dispatchers.IO) {
        try {
            callPerplexityAPIWithFallback(prompt)
        } catch (e: Exception) {
            throw LLMException("Perplexity text generation failed: ${e.message}", e)
        }
    }

    private fun callPerplexityAPIWithFallback(prompt: String): String {
        val availableModels = ModelRegistry.getConcreteAvailableModels("perplexity")
        val modelsToTry = listOf(effectiveModel) +
            availableModels.map { it.id }.filter { it != effectiveModel }

        var lastException: Exception? = null

        for ((index, model) in modelsToTry.withIndex()) {
            try {
                android.util.Log.d(TAG, "Attempting API call with model: $model (attempt ${index + 1}/${modelsToTry.size})")
                val response = callPerplexityAPI(prompt, model)

                if (model != effectiveModel) {
                    LLMLogger.logWarning(
                        provider = name,
                        operation = "MODEL_FALLBACK",
                        message = "Successfully used fallback model: $model",
                        details = mapOf(
                            "preferredModel" to effectiveModel,
                            "fallbackModel" to model,
                            "attemptNumber" to (index + 1),
                        ),
                    )
                }

                return response
            } catch (e: Exception) {
                lastException = e
                val errorMessage = e.message ?: ""
                val isModelSpecificError = errorMessage.contains("model", ignoreCase = true) ||
                    errorMessage.contains("not found", ignoreCase = true) ||
                    errorMessage.contains("deprecated", ignoreCase = true) ||
                    errorMessage.contains("unavailable", ignoreCase = true)

                if (isModelSpecificError && index < modelsToTry.size - 1) {
                    LLMLogger.logWarning(
                        provider = name,
                        operation = "MODEL_FALLBACK",
                        message = "Model $model failed, trying next model",
                        details = mapOf(
                            "failedModel" to model,
                            "error" to errorMessage,
                            "nextModel" to modelsToTry[index + 1],
                        ),
                    )
                    continue
                } else if (!isModelSpecificError) {
                    throw e
                }
            }
        }

        LLMLogger.logError(
            provider = name,
            operation = "MODEL_FALLBACK",
            error = lastException ?: Exception("All models failed"),
            context = mapOf(
                "triedModels" to modelsToTry.joinToString(),
                "totalAttempts" to modelsToTry.size,
            ),
        )

        throw LLMException(
            "All available Perplexity models failed. Last error: ${lastException?.message}",
            lastException,
        )
    }

    private fun callPerplexityAPI(prompt: String, model: String = effectiveModel): String {
        val startTime = System.currentTimeMillis()
        val normalizedModel = normalizeLegacyModelId(model)
        val params = ModelRegistry.getParametersFor("perplexity", normalizedModel)

        try {
            val requestBody = JSONObject().apply {
                put("model", normalizedModel)
                put("input", prompt)
                put("stream", false)
                params.effortLevel?.let { put("effort", it) }
                put("max_output_tokens", params.maxOutputTokens)
            }

            val requestBodyStr = requestBody.toString()

            LLMLogger.logRequest(
                provider = name,
                endpoint = AGENT_ENDPOINT,
                requestBody = requestBodyStr,
                headers = mapOf("Content-Type" to "application/json"),
            )

            val request = Request.Builder()
                .url(AGENT_ENDPOINT)
                .post(requestBodyStr.toRequestBody("application/json".toMediaType()))
                .addHeader("Authorization", "Bearer $effectiveApiKey")
                .addHeader("User-Agent", "AutoCat/1.0")
                .build()

            httpClient.newCall(request).execute().use { response ->
                val durationMs = System.currentTimeMillis() - startTime
                val responseBody = response.body?.string() ?: ""

                LLMLogger.logResponse(
                    provider = name,
                    statusCode = response.code,
                    responseBody = responseBody,
                    durationMs = durationMs,
                )

                if (!response.isSuccessful) {
                    val errorMessage = when (response.code) {
                        401 -> "Authentication failed. Please check your Perplexity API key in settings."
                        403 -> "Access forbidden. Your API key may not have permission for this operation."
                        429 -> "Rate limit exceeded. Please wait before making more requests."
                        else -> "API error: ${response.code}"
                    }
                    throw LLMException("$errorMessage (Details: ${responseBody.take(200)})")
                }

                return responseBody
            }
        } catch (e: Exception) {
            val durationMs = System.currentTimeMillis() - startTime
            if (e !is LLMException) {
                LLMLogger.logError(
                    provider = name,
                    operation = "API_CALL",
                    error = e,
                    context = mapOf(
                        "endpoint" to AGENT_ENDPOINT,
                        "durationMs" to durationMs,
                    ),
                )
            }
            throw e
        }
    }

    /**
     * Extracts assistant text from Perplexity's Agent API (`output_text` or `output[]` message items),
     * with a fallback to legacy OpenAI-style `choices[0].message.content`.
     */
    private fun extractAgentOutputText(responseJson: String): String {
        val response = JSONObject(responseJson)
        val topLevelText = response.optString("output_text", "")
        if (topLevelText.isNotBlank()) return topLevelText

        val outputArray = response.optJSONArray("output")
        if (outputArray != null) {
            val sb = StringBuilder()
            for (i in 0 until outputArray.length()) {
                val item = outputArray.optJSONObject(i) ?: continue
                if (item.optString("type") == "message" || item.optString("role") == "assistant") {
                    val contentArray = item.optJSONArray("content") ?: continue
                    for (j in 0 until contentArray.length()) {
                        val block = contentArray.optJSONObject(j) ?: continue
                        val blockType = block.optString("type")
                        if (blockType == "output_text" || blockType == "text") {
                            sb.append(block.optString("text", ""))
                        }
                    }
                }
            }
            if (sb.isNotEmpty()) return sb.toString()
        }

        val choices = response.optJSONArray("choices")
        if (choices != null && choices.length() > 0) {
            return choices.getJSONObject(0)
                .getJSONObject("message")
                .getString("content")
        }

        throw LLMException("No assistant output text found in Perplexity response")
    }

    private fun extractUsage(responseJson: String): Pair<Int?, Int?> {
        val usage = JSONObject(responseJson).optJSONObject("usage") ?: return null to null
        val prompt = usage.optInt("input_tokens", -1)
            .takeIf { it >= 0 }
            ?: usage.optInt("prompt_tokens", -1).takeIf { it >= 0 }
        val completion = usage.optInt("output_tokens", -1)
            .takeIf { it >= 0 }
            ?: usage.optInt("completion_tokens", -1).takeIf { it >= 0 }
        return prompt to completion
    }

    private fun parseResponse(
        responseJson: String,
        availableTabs: List<String>,
        latencyMs: Long,
    ): CategorizationResult {
        try {
            val (promptTokens, completionTokens) = extractUsage(responseJson)
            return CategorizationPrompts.parseSingleResult(
                content = extractAgentOutputText(responseJson),
                availableTabs = availableTabs,
                latencyMs = latencyMs,
                promptTokens = promptTokens,
                completionTokens = completionTokens,
            )
        } catch (e: Exception) {
            throw LLMException("Failed to parse Perplexity response: ${e.message}", e)
        }
    }

    private fun parseBatchResponse(
        responseJson: String,
        availableTabs: List<String>,
        latencyMs: Long,
    ): Map<String, CategorizationResult> {
        try {
            val (promptTokens, completionTokens) = extractUsage(responseJson)
            return CategorizationPrompts.parseBatchResults(
                content = extractAgentOutputText(responseJson),
                availableTabs = availableTabs,
                providerName = name,
                latencyMs = latencyMs,
                promptTokens = promptTokens,
                completionTokens = completionTokens,
            )
        } catch (e: Exception) {
            throw LLMException("Failed to parse Perplexity batch response: ${e.message}", e)
        }
    }
}

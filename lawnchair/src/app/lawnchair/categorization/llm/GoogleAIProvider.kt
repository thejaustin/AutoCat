package app.lawnchair.categorization.llm

import android.content.Context
import app.lawnchair.categorization.learning.UserCorrectionLearner
import app.lawnchair.data.tab.TabDatabase
import app.lawnchair.preferences.PreferenceManager
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/**
 * Google AI (Gemini) LLM provider implementation.
 *
 * Uses the Gemini API for app categorization with declarative [ModelParameters],
 * shared [CategorizationPrompts], per-user organization hints, and token/latency telemetry.
 *
 * API Docs: https://ai.google.dev/api/rest
 */
class GoogleAIProvider(
    private val context: Context,
    private val apiKey: String? = null,
) : LLMProvider {

    override val name: String = "Google AI (Gemini)"

    override val requiresApiKey: Boolean = true

    override suspend fun getCurrentModel(): ModelInfo? {
        return if (isAvailable()) {
            ModelRegistry.getModelById("google_ai", effectiveModel)
        } else {
            null
        }
    }

    private val effectiveApiKey: String
        get() = LLMProviderUtils.resolveApiKey(
            constructorKey = apiKey,
            context = context,
            prefKeyGetter = { it.llmGoogleAIKey.get() },
            envVarName = "GOOGLE_AI_API_KEY",
            tag = TAG,
            providerName = "Google AI",
        )

    private val effectiveModel: String
        get() = LLMProviderUtils.resolveModel(
            context = context,
            providerId = "google_ai",
            prefModelGetter = { it.llmGoogleAIModel.get() },
            defaultModel = DEFAULT_MODEL,
            tag = TAG,
        )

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
        android.util.Log.d(TAG, "Google AI provider available: $available")
        return available
    }

    companion object {
        private const val TAG = "GoogleAIProvider"
        private const val DEFAULT_MODEL = "gemini-4-hydrogen"
        private const val BASE_URL = "https://generativelanguage.googleapis.com/v1beta/models"
    }

    override suspend fun testConnection(): TestResult = withContext(Dispatchers.IO) {
        val startTime = System.currentTimeMillis()
        try {
            LLMLogger.logInfo(
                provider = name,
                operation = "TEST_CONNECTION",
                message = "Testing connection to Google AI",
                details = mapOf("model" to effectiveModel),
            )

            val response = callGeminiAPIWithFallback("Respond with 'OK'")
            val latency = System.currentTimeMillis() - startTime

            val jsonResponse = JSONObject(response)
            val candidates = jsonResponse.optJSONArray("candidates")

            if (candidates != null && candidates.length() > 0) {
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
                    message = "Successfully connected to Google AI",
                    latencyMs = latency,
                    modelVersion = effectiveModel,
                )
            } else {
                val errorMsg = "Invalid response format from Google AI"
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
                context = mapOf(
                    "latencyMs" to latency,
                    "model" to effectiveModel,
                ),
            )
            TestResult(
                success = false,
                message = "Connection failed: ${e.message}",
                latencyMs = latency,
                error = e,
            )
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
            val response = callGeminiAPIWithFallback(prompt)
            val latencyMs = System.currentTimeMillis() - startTime
            val result = parseResponse(response, availableTabs, latencyMs)

            LLMLogger.logInfo(
                provider = name,
                operation = "CATEGORIZE_APP",
                message = "Successfully categorized app: $appName",
                details = mapOf(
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
                    "appName" to appName,
                    "package" to appPackage,
                ),
            )
            throw LLMException("Google AI categorization failed: ${e.message}", e)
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
            val response = callGeminiAPIWithFallback(prompt)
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
            val response = callGeminiAPIWithFallback(prompt)
            val suggestions = CategorizationPrompts.parseSuggestionResults(extractContent(response))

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
            throw LLMException("Google AI category suggestion failed: ${e.message}", e)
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
            val response = callGeminiAPIWithFallback(prompt)
            val folders = CategorizationPrompts.parseFolderSuggestionResults(extractContent(response))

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
            throw LLMException("Google AI folder suggestion failed: ${e.message}", e)
        }
    }

    override suspend fun generateText(prompt: String): String = withContext(Dispatchers.IO) {
        try {
            callGeminiAPIWithFallback(prompt)
        } catch (e: Exception) {
            throw LLMException("Google AI text generation failed: ${e.message}", e)
        }
    }

    private fun callGeminiAPIWithFallback(prompt: String): String {
        val availableModels = ModelRegistry.getConcreteAvailableModels("google_ai")
        val modelsToTry = listOf(effectiveModel) +
            availableModels.map { it.id }.filter { it != effectiveModel }

        var lastException: Exception? = null

        for ((index, model) in modelsToTry.withIndex()) {
            try {
                android.util.Log.d(TAG, "Attempting API call with model: $model (attempt ${index + 1}/${modelsToTry.size})")
                val response = callGeminiAPI(prompt, model)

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
            "All available Google AI models failed. Last error: ${lastException?.message}",
            lastException,
        )
    }

    private fun callGeminiAPI(prompt: String, model: String = effectiveModel): String {
        val startTime = System.currentTimeMillis()
        val endpoint = "$BASE_URL/$model:generateContent"
        val url = "$endpoint?key=$effectiveApiKey"
        val params = ModelRegistry.getParametersFor("google_ai", model)

        try {
            val requestBody = JSONObject().apply {
                put(
                    "contents",
                    JSONArray().apply {
                        put(
                            JSONObject().apply {
                                put(
                                    "parts",
                                    JSONArray().apply {
                                        put(
                                            JSONObject().apply {
                                                put("text", prompt)
                                            },
                                        )
                                    },
                                )
                            },
                        )
                    },
                )
                put(
                    "generationConfig",
                    JSONObject().apply {
                        params.defaultTemperature?.let { put("temperature", it) }
                        put("maxOutputTokens", params.maxOutputTokens)
                        if (params.supportsJsonMode) {
                            put("responseMimeType", "application/json")
                        }
                    },
                )
            }

            val requestBodyStr = requestBody.toString()

            LLMLogger.logRequest(
                provider = name,
                endpoint = endpoint,
                requestBody = requestBodyStr,
                headers = mapOf("Content-Type" to "application/json"),
            )

            val request = Request.Builder()
                .url(url)
                .post(requestBodyStr.toRequestBody("application/json".toMediaType()))
                .build()

            httpClient.newCall(request).execute().use { response ->
                val duration = System.currentTimeMillis() - startTime
                val responseBody = response.body?.string() ?: ""

                LLMLogger.logResponse(
                    provider = name,
                    statusCode = response.code,
                    responseBody = responseBody,
                    durationMs = duration,
                )

                if (!response.isSuccessful) {
                    throw LLMException("Gemini API error: ${response.code} - $responseBody")
                }

                return responseBody
            }
        } catch (e: Exception) {
            val duration = System.currentTimeMillis() - startTime
            if (e !is LLMException) {
                LLMLogger.logError(
                    provider = name,
                    operation = "API_CALL",
                    error = e,
                    context = mapOf(
                        "endpoint" to endpoint,
                        "durationMs" to duration,
                    ),
                )
            }
            throw e
        }
    }

    private fun extractContent(responseJson: String): String {
        val response = JSONObject(responseJson)
        val candidates = response.getJSONArray("candidates")
        if (candidates.length() == 0) {
            throw LLMException("No response candidates from Gemini")
        }
        return candidates.getJSONObject(0)
            .getJSONObject("content")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
    }

    private fun extractUsage(responseJson: String): Pair<Int?, Int?> {
        val usage = JSONObject(responseJson).optJSONObject("usageMetadata") ?: return null to null
        val prompt = usage.optInt("promptTokenCount", -1).takeIf { it >= 0 }
        val completion = usage.optInt("candidatesTokenCount", -1).takeIf { it >= 0 }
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
                content = extractContent(responseJson),
                availableTabs = availableTabs,
                latencyMs = latencyMs,
                promptTokens = promptTokens,
                completionTokens = completionTokens,
            )
        } catch (e: Exception) {
            throw LLMException("Failed to parse Gemini response: ${e.message}", e)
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
                content = extractContent(responseJson),
                availableTabs = availableTabs,
                providerName = name,
                latencyMs = latencyMs,
                promptTokens = promptTokens,
                completionTokens = completionTokens,
            )
        } catch (e: Exception) {
            throw LLMException("Failed to parse Gemini batch response: ${e.message}", e)
        }
    }
}

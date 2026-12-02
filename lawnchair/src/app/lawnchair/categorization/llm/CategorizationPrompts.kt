package app.lawnchair.categorization.llm

import org.json.JSONObject

/**
 * Shared prompt templates and input/JSON utilities for all AutoCat LLM providers.
 *
 * Centralizes prompt wording across cloud providers so prompt iterations and offline evals
 * (`tools/eval/`) stay in sync, applies a Stax-style anchored confidence rubric, and injects
 * per-user custom-organization hints from [app.lawnchair.categorization.learning.UserCorrectionLearner].
 */
object CategorizationPrompts {

    private const val CONFIDENCE_RUBRIC = """Confidence Rubric (pick the closest anchor):
- 0.95: Unmistakable match (clear app identity and single obvious category)
- 0.75: Clear primary purpose fits this category best
- 0.50: Multi-purpose or genuinely ambiguous between two or more categories
- 0.25: Weak guess or fallback choice"""

    /**
     * Sanitizes untrusted app metadata to prevent prompt injection and token overflow.
     */
    fun sanitizeInput(text: String, maxLength: Int = 200): String {
        return text
            .replace("\"", "\\\"")
            .replace("\n", " ")
            .replace("\r", " ")
            .replace("\t", " ")
            .take(maxLength)
            .trim()
    }

    /**
     * Strips markdown fences and repairs common LLM JSON formatting issues
     * (missing commas between objects/arrays/properties, trailing commas, single quotes).
     */
    fun extractAndRepairJson(rawText: String): String {
        val trimmed = rawText
            .replace("```json", "")
            .replace("```", "")
            .trim()

        var fixed = trimmed
        fixed = fixed.replace(Regex("}\\s*\\{"), "},{")
        fixed = fixed.replace(Regex("]\\s*\\["), "],[")
        fixed = fixed.replace(Regex("}\\s*\""), "},\"")
        fixed = fixed.replace(Regex("]\\s*\""), "],\"")
        fixed = fixed.replace(Regex(",\\s*([}\\]])"), "$1")
        fixed = fixed.replace(Regex("(?<=[:\\[,\\s])'([^']*)'(?=[,\\s}\\]])"), "\"$1\"")
        return fixed.trim()
    }

    fun buildSingleAppPrompt(
        appName: String,
        appPackage: String,
        appDescription: String?,
        availableTabs: List<String>,
        userHints: String = "",
        languageInstruction: String = "",
    ): String {
        val safeAppName = sanitizeInput(appName)
        val safeAppPackage = sanitizeInput(appPackage)
        val safeDescription = appDescription?.let { sanitizeInput(it) }
        val descriptionText = safeDescription?.let { "\nDescription: $it" } ?: ""
        val hintsSection = if (userHints.isNotBlank()) "\n\n$userHints" else ""
        val langSection = if (languageInstruction.isNotBlank()) "\n$languageInstruction" else ""

        return """
You are an expert at categorizing Android apps. Choose the BEST matching category from the Available Categories list below.

App Name: $safeAppName
Package: $safeAppPackage$descriptionText

Available Categories:
${availableTabs.joinToString("\n") { "- $it" }}$hintsSection

Instructions:
1. Analyze the app's name, package, description, and any user organization preferences above.
2. Choose the MOST SPECIFIC category from Available Categories (exact spelling).
3. Prefer narrower categories over broad parent categories (e.g., "Notes" over "Productivity", "Finance" over "Utilities"), unless the user's personal organization patterns indicate otherwise.
4. Assign a confidence score using the rubric below.
5. Give a concise 1-sentence reason for your choice.

$CONFIDENCE_RUBRIC$langSection

Respond ONLY with valid JSON:
{
  "category": "exact category name",
  "confidence": 0.95,
  "reasoning": "brief 1-sentence explanation"
}
        """.trimIndent()
    }

    fun buildBatchPrompt(
        apps: List<AppBatchInfo>,
        availableTabs: List<String>,
        userHints: String = "",
        languageInstruction: String = "",
    ): String {
        val appsList = apps.joinToString("\n") { app ->
            val safeName = sanitizeInput(app.appName)
            val safePackage = sanitizeInput(app.packageName)
            val safeDesc = app.appDescription?.let { " - ${sanitizeInput(it, 120)}" } ?: ""
            "- $safeName ($safePackage)$safeDesc"
        }
        val hintsSection = if (userHints.isNotBlank()) "\n\n$userHints" else ""
        val langSection = if (languageInstruction.isNotBlank()) "\n$languageInstruction" else ""

        return """
You are an expert at categorizing Android apps. Categorize EVERY app in the list below into its BEST matching category from Available Categories.

Apps to Categorize:
$appsList

Available Categories:
${availableTabs.joinToString("\n") { "- $it" }}$hintsSection

Instructions:
1. Categorize every single app using its exact package name as the JSON key.
2. Use ONLY exact category names from Available Categories.
3. Prefer specific categories over broad ones unless the user's personal organization preferences above indicate otherwise.
4. Score each choice with the confidence rubric below and give a brief 1-sentence reason.

$CONFIDENCE_RUBRIC$langSection

Respond ONLY with valid JSON:
{
  "results": {
    "com.example.package1": {
      "category": "exact category name",
      "confidence": 0.95,
      "reasoning": "brief 1-sentence explanation"
    }
  }
}
        """.trimIndent()
    }

    fun buildSuggestionPrompt(
        installedApps: List<String>,
        existingTabs: List<String>,
        maxSuggestions: Int,
        userHints: String = "",
        languageInstruction: String = "",
    ): String {
        val appSample = installedApps.take(50).joinToString("\n") { "- ${sanitizeInput(it, 120)}" }
        val existingText = if (existingTabs.isNotEmpty()) {
            "\n\nExisting Categories (do NOT suggest duplicates of these):\n" +
                existingTabs.joinToString("\n") { "- $it" }
        } else {
            ""
        }
        val hintsSection = if (userHints.isNotBlank()) "\n\n$userHints" else ""
        val langSection = if (languageInstruction.isNotBlank()) "\n$languageInstruction" else ""

        return """
You are an expert at organizing Android apps. Analyze the user's installed apps and suggest up to $maxSuggestions useful custom categories.

Installed Apps (sample of ${installedApps.size} total):
$appSample$existingText$hintsSection

Instructions:
1. Identify clear groups of apps that lack a dedicated category (at least 3 apps per group).
2. Keep category names short (1-2 words, e.g., "Banking", "Dev Tools", "Fitness").
3. Respect the user's existing categories and personal organization style.
4. Score each suggestion with the confidence rubric below.

$CONFIDENCE_RUBRIC$langSection

Respond ONLY with valid JSON:
{
  "suggestions": [
    {
      "name": "Category Name",
      "description": "Brief description of apps in this category",
      "exampleApps": ["App 1", "App 2", "App 3"],
      "confidence": 0.75
    }
  ]
}
        """.trimIndent()
    }

    fun buildFolderSuggestionPrompt(
        tabName: String,
        apps: List<AppBatchInfo>,
        userHints: String = "",
        languageInstruction: String = "",
    ): String {
        val safeTab = sanitizeInput(tabName, 80)
        val appsList = apps.joinToString("\n") { app ->
            val safeName = sanitizeInput(app.appName)
            val safePackage = sanitizeInput(app.packageName)
            val safeDesc = app.appDescription?.let { " - ${sanitizeInput(it, 100)}" } ?: ""
            "- $safeName ($safePackage)$safeDesc"
        }
        val hintsSection = if (userHints.isNotBlank()) "\n\n$userHints" else ""
        val langSection = if (languageInstruction.isNotBlank()) "\n$languageInstruction" else ""

        return """
You are an expert at organizing Android apps into folders. Analyze these apps from the "$safeTab" tab and suggest logical folder groupings.

Apps in "$safeTab" (${apps.size} total):
$appsList$hintsSection

Instructions:
1. Group similar apps into 2-4 folders (at least 2 apps per folder).
2. Keep folder names concise (1-2 words).
3. Use exact package names from the list above; each app should appear in at most one folder.
4. Score each folder grouping with the confidence rubric below.

$CONFIDENCE_RUBRIC$langSection

Respond ONLY with valid JSON:
{
  "folders": [
    {
      "name": "Folder Name",
      "description": "Brief description of these apps",
      "packageNames": ["com.example.app1", "com.example.app2"],
      "confidence": 0.75
    }
  ]
}
        """.trimIndent()
    }

    /**
     * Parses a single-app JSON payload returned by any provider, attaching optional telemetry.
     */
    fun parseSingleResult(
        content: String,
        availableTabs: List<String>,
        latencyMs: Long? = null,
        promptTokens: Int? = null,
        completionTokens: Int? = null,
    ): CategorizationResult {
        val fixedJsonText = extractAndRepairJson(content)
        val result = JSONObject(fixedJsonText)
        val tabName = result.getString("category")
        val confidence = result.getDouble("confidence").toFloat()
        val reasoning = result.optString("reasoning", null)

        val resolvedTab = availableTabs.firstOrNull { it == tabName }
            ?: availableTabs.firstOrNull { it.equals(tabName, ignoreCase = true) }
            ?: throw LLMException("LLM suggested invalid tab: $tabName")

        return CategorizationResult(
            tabName = resolvedTab,
            confidence = confidence.coerceIn(0f, 1f),
            reasoning = reasoning,
            latencyMs = latencyMs,
            promptTokens = promptTokens,
            completionTokens = completionTokens,
        )
    }

    /**
     * Parses a batch categorization JSON payload, distributing per-request latency and tokens.
     */
    fun parseBatchResults(
        content: String,
        availableTabs: List<String>,
        providerName: String,
        latencyMs: Long? = null,
        promptTokens: Int? = null,
        completionTokens: Int? = null,
    ): Map<String, CategorizationResult> {
        val fixedJsonText = extractAndRepairJson(content)
        val result = JSONObject(fixedJsonText)
        val resultsObj = result.getJSONObject("results")
        val itemCount = resultsObj.length().coerceAtLeast(1)
        val perItemLatency = latencyMs?.let { it / itemCount }
        val perItemPromptTokens = promptTokens?.let { it / itemCount }
        val perItemCompletionTokens = completionTokens?.let { it / itemCount }

        val categorizations = mutableMapOf<String, CategorizationResult>()
        resultsObj.keys().forEach { packageName ->
            val appResult = resultsObj.getJSONObject(packageName)
            val tabName = appResult.getString("category")
            val confidence = appResult.getDouble("confidence").toFloat()
            val reasoning = appResult.optString("reasoning", null)

            val resolvedTab = availableTabs.firstOrNull { it == tabName }
                ?: availableTabs.firstOrNull { it.equals(tabName, ignoreCase = true) }

            if (resolvedTab != null) {
                categorizations[packageName] = CategorizationResult(
                    tabName = resolvedTab,
                    confidence = confidence.coerceIn(0f, 1f),
                    reasoning = reasoning,
                    latencyMs = perItemLatency,
                    promptTokens = perItemPromptTokens,
                    completionTokens = perItemCompletionTokens,
                )
            } else {
                LLMLogger.logWarning(
                    provider = providerName,
                    operation = "PARSE_BATCH_RESPONSE",
                    message = "Invalid tab suggested for $packageName: $tabName",
                )
            }
        }
        return categorizations
    }

    fun parseSuggestionResults(content: String): List<SuggestedCategory> {
        val fixedJsonText = extractAndRepairJson(content)
        val result = JSONObject(fixedJsonText)
        val suggestions = result.getJSONArray("suggestions")

        return (0 until suggestions.length()).map { i ->
            val suggestion = suggestions.getJSONObject(i)
            val exampleApps = suggestion.getJSONArray("exampleApps")
            val examples = (0 until exampleApps.length()).map { j ->
                exampleApps.getString(j)
            }
            SuggestedCategory(
                name = suggestion.getString("name"),
                description = suggestion.getString("description"),
                exampleApps = examples,
                confidence = suggestion.getDouble("confidence").toFloat().coerceIn(0f, 1f),
            )
        }
    }

    fun parseFolderSuggestionResults(content: String): List<SuggestedFolder> {
        val fixedJsonText = extractAndRepairJson(content)
        val result = JSONObject(fixedJsonText)
        val foldersArray = result.getJSONArray("folders")

        return (0 until foldersArray.length()).map { i ->
            val folderObj = foldersArray.getJSONObject(i)
            val packageNamesArray = folderObj.getJSONArray("packageNames")
            val packageNames = (0 until packageNamesArray.length()).map { j ->
                packageNamesArray.getString(j)
            }
            SuggestedFolder(
                name = folderObj.getString("name"),
                description = folderObj.getString("description"),
                packageNames = packageNames,
                confidence = folderObj.getDouble("confidence").toFloat().coerceIn(0f, 1f),
            )
        }
    }
}

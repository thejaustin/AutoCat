package app.lawnchair.categorization.llm

/**
 * Declarative request parameter descriptors for a model (inspired by Stax's model descriptors).
 * Keeps provider-specific request quirks in data instead of brittle string checks across providers.
 */
data class ModelParameters(
    val defaultTemperature: Double? = null,
    val maxOutputTokens: Int = 16_000,
    val supportsJsonMode: Boolean = true,
    val effortLevel: String? = null,
    val inputCostPerMillionUsd: Double? = null,
    val outputCostPerMillionUsd: Double? = null,
)

/**
 * Configuration for LLM models across different providers.
 *
 * Defines model capabilities, availability, request parameter descriptors,
 * and recommendations for different categorization tasks.
 */
data class ModelInfo(
    val id: String, // API identifier (e.g., "gemini-4-hydrogen")
    val displayName: String, // UI name (e.g., "Gemini 4 Hydrogen")
    val provider: String, // Provider ID: "google_ai", "claude", "openai", "perplexity"
    val isAvailable: Boolean = true, // False if deprecated/retired
    val costTier: CostTier, // Cost classification
    val contextWindow: Int, // Maximum tokens
    val speedTier: SpeedTier, // Relative speed
    val qualityTier: QualityTier, // Relative quality
    val recommendedFor: List<String> = listOf("categorization"), // Use cases
    val parameters: ModelParameters = ModelParameters(),
) {
    enum class CostTier {
        FREE,
        LOW,
        MEDIUM,
        HIGH,
    }

    enum class SpeedTier {
        SLOW,
        MEDIUM,
        FAST,
        VERY_FAST,
    }

    enum class QualityTier {
        STANDARD,
        HIGH,
        PREMIUM,
    }
}

/**
 * Central registry of all supported models across providers.
 */
object ModelRegistry {

    // Google AI (Gemini) Models
    val GOOGLE_AI_MODELS = listOf(
        ModelInfo(
            id = "gemini-4-hydrogen",
            displayName = "Gemini 4 Hydrogen (Recommended)",
            provider = "google_ai",
            isAvailable = true,
            costTier = ModelInfo.CostTier.LOW,
            contextWindow = 1_048_576,
            speedTier = ModelInfo.SpeedTier.VERY_FAST,
            qualityTier = ModelInfo.QualityTier.PREMIUM,
            recommendedFor = listOf("categorization", "suggestions", "batch"),
            parameters = ModelParameters(
                defaultTemperature = null,
                maxOutputTokens = 16_000,
                supportsJsonMode = true,
            ),
        ),
        ModelInfo(
            id = "gemini-3.5-flash-lite",
            displayName = "Gemini 3.5 Flash-Lite (Fast & Affordable)",
            provider = "google_ai",
            isAvailable = true,
            costTier = ModelInfo.CostTier.LOW,
            contextWindow = 1_048_576,
            speedTier = ModelInfo.SpeedTier.VERY_FAST,
            qualityTier = ModelInfo.QualityTier.HIGH,
            recommendedFor = listOf("categorization", "suggestions", "batch"),
            parameters = ModelParameters(
                defaultTemperature = null,
                maxOutputTokens = 16_000,
                supportsJsonMode = true,
            ),
        ),
        ModelInfo(
            id = "gemini-3.5-flash",
            displayName = "Gemini 3.5 Flash",
            provider = "google_ai",
            isAvailable = true,
            costTier = ModelInfo.CostTier.LOW,
            contextWindow = 1_048_576,
            speedTier = ModelInfo.SpeedTier.FAST,
            qualityTier = ModelInfo.QualityTier.HIGH,
            recommendedFor = listOf("categorization", "batch"),
            parameters = ModelParameters(
                defaultTemperature = null,
                maxOutputTokens = 16_000,
                supportsJsonMode = true,
            ),
        ),
        ModelInfo(
            id = "gemini-3.8-flash",
            displayName = "Gemini 3.8 Flash",
            provider = "google_ai",
            isAvailable = true,
            costTier = ModelInfo.CostTier.LOW,
            contextWindow = 1_048_576,
            speedTier = ModelInfo.SpeedTier.FAST,
            qualityTier = ModelInfo.QualityTier.PREMIUM,
            recommendedFor = listOf("categorization", "suggestions", "batch"),
            parameters = ModelParameters(
                defaultTemperature = null,
                maxOutputTokens = 16_000,
                supportsJsonMode = true,
            ),
        ),
        ModelInfo(
            id = "gemini-4-neon",
            displayName = "Gemini 4 Neon (Fast Frontier)",
            provider = "google_ai",
            isAvailable = true,
            costTier = ModelInfo.CostTier.MEDIUM,
            contextWindow = 1_048_576,
            speedTier = ModelInfo.SpeedTier.FAST,
            qualityTier = ModelInfo.QualityTier.PREMIUM,
            recommendedFor = listOf("suggestions", "batch"),
            parameters = ModelParameters(
                defaultTemperature = null,
                maxOutputTokens = 16_000,
                supportsJsonMode = true,
            ),
        ),
        ModelInfo(
            id = "gemini-4-argon",
            displayName = "Gemini 4 Argon (Deep Reasoning)",
            provider = "google_ai",
            isAvailable = true,
            costTier = ModelInfo.CostTier.MEDIUM,
            contextWindow = 1_048_576,
            speedTier = ModelInfo.SpeedTier.MEDIUM,
            qualityTier = ModelInfo.QualityTier.PREMIUM,
            recommendedFor = listOf("suggestions"),
            parameters = ModelParameters(
                defaultTemperature = null,
                maxOutputTokens = 16_000,
                supportsJsonMode = true,
            ),
        ),
        ModelInfo(
            id = "gemini-4-carbon",
            displayName = "Gemini 4 Carbon (Best Quality)",
            provider = "google_ai",
            isAvailable = true,
            costTier = ModelInfo.CostTier.HIGH,
            contextWindow = 1_048_576,
            speedTier = ModelInfo.SpeedTier.MEDIUM,
            qualityTier = ModelInfo.QualityTier.PREMIUM,
            recommendedFor = listOf("suggestions"),
            parameters = ModelParameters(
                defaultTemperature = null,
                maxOutputTokens = 16_000,
                supportsJsonMode = true,
            ),
        ),
        ModelInfo(
            id = "gemini-2.5-flash",
            displayName = "Gemini 2.5 Flash (Retiring)",
            provider = "google_ai",
            isAvailable = false,
            costTier = ModelInfo.CostTier.LOW,
            contextWindow = 1_048_576,
            speedTier = ModelInfo.SpeedTier.FAST,
            qualityTier = ModelInfo.QualityTier.HIGH,
            recommendedFor = emptyList(),
            parameters = ModelParameters(defaultTemperature = 0.2, maxOutputTokens = 8_192),
        ),
        ModelInfo(
            id = "gemini-2.0-flash",
            displayName = "Gemini 2.0 Flash (Shut down)",
            provider = "google_ai",
            isAvailable = false,
            costTier = ModelInfo.CostTier.FREE,
            contextWindow = 1_048_576,
            speedTier = ModelInfo.SpeedTier.VERY_FAST,
            qualityTier = ModelInfo.QualityTier.STANDARD,
            recommendedFor = emptyList(),
            parameters = ModelParameters(defaultTemperature = 0.2, maxOutputTokens = 8_192),
        ),
        ModelInfo(
            id = "gemini-1.5-flash",
            displayName = "Gemini 1.5 Flash (Shut down)",
            provider = "google_ai",
            isAvailable = false,
            costTier = ModelInfo.CostTier.FREE,
            contextWindow = 1_048_576,
            speedTier = ModelInfo.SpeedTier.FAST,
            qualityTier = ModelInfo.QualityTier.STANDARD,
            recommendedFor = emptyList(),
            parameters = ModelParameters(defaultTemperature = 0.2, maxOutputTokens = 8_192),
        ),
    )

    // Anthropic Claude Models
    val CLAUDE_MODELS = listOf(
        ModelInfo(
            id = "claude-haiku-5-5",
            displayName = "Claude Haiku 5.5 (Recommended)",
            provider = "claude",
            isAvailable = true,
            costTier = ModelInfo.CostTier.LOW,
            contextWindow = 1_000_000,
            speedTier = ModelInfo.SpeedTier.VERY_FAST,
            qualityTier = ModelInfo.QualityTier.HIGH,
            recommendedFor = listOf("categorization", "suggestions", "batch"),
            parameters = ModelParameters(
                defaultTemperature = null,
                maxOutputTokens = 16_000,
                effortLevel = "low",
            ),
        ),
        ModelInfo(
            id = "claude-sonnet-5-5",
            displayName = "Claude Sonnet 5.5",
            provider = "claude",
            isAvailable = true,
            costTier = ModelInfo.CostTier.MEDIUM,
            contextWindow = 1_000_000,
            speedTier = ModelInfo.SpeedTier.FAST,
            qualityTier = ModelInfo.QualityTier.PREMIUM,
            recommendedFor = listOf("categorization", "suggestions", "batch"),
            parameters = ModelParameters(
                defaultTemperature = null,
                maxOutputTokens = 16_000,
                effortLevel = "low",
            ),
        ),
        ModelInfo(
            id = "claude-opus-5-5",
            displayName = "Claude Opus 5.5 (Best Quality)",
            provider = "claude",
            isAvailable = true,
            costTier = ModelInfo.CostTier.HIGH,
            contextWindow = 1_000_000,
            speedTier = ModelInfo.SpeedTier.MEDIUM,
            qualityTier = ModelInfo.QualityTier.PREMIUM,
            recommendedFor = listOf("suggestions"),
            parameters = ModelParameters(
                defaultTemperature = null,
                maxOutputTokens = 16_000,
                effortLevel = "low",
            ),
        ),
        ModelInfo(
            id = "claude-fable-5-2",
            displayName = "Claude Fable 5.2 (Deep Reasoning)",
            provider = "claude",
            isAvailable = true,
            costTier = ModelInfo.CostTier.HIGH,
            contextWindow = 1_000_000,
            speedTier = ModelInfo.SpeedTier.MEDIUM,
            qualityTier = ModelInfo.QualityTier.PREMIUM,
            recommendedFor = listOf("suggestions"),
            parameters = ModelParameters(
                defaultTemperature = null,
                maxOutputTokens = 16_000,
                effortLevel = "low",
            ),
        ),
        ModelInfo(
            id = "claude-3-5-haiku-20241022",
            displayName = "Claude 3.5 Haiku (Retired)",
            provider = "claude",
            isAvailable = false,
            costTier = ModelInfo.CostTier.LOW,
            contextWindow = 200_000,
            speedTier = ModelInfo.SpeedTier.FAST,
            qualityTier = ModelInfo.QualityTier.STANDARD,
            recommendedFor = emptyList(),
            parameters = ModelParameters(maxOutputTokens = 8_192, effortLevel = null),
        ),
        ModelInfo(
            id = "claude-3-7-sonnet-20250219",
            displayName = "Claude 3.7 Sonnet (Retired)",
            provider = "claude",
            isAvailable = false,
            costTier = ModelInfo.CostTier.MEDIUM,
            contextWindow = 200_000,
            speedTier = ModelInfo.SpeedTier.MEDIUM,
            qualityTier = ModelInfo.QualityTier.HIGH,
            recommendedFor = emptyList(),
            parameters = ModelParameters(maxOutputTokens = 8_192, effortLevel = null),
        ),
    )

    // OpenAI Models
    val OPENAI_MODELS = listOf(
        ModelInfo(
            id = "gpt-6-luna",
            displayName = "GPT-6 Luna (Recommended)",
            provider = "openai",
            isAvailable = true,
            costTier = ModelInfo.CostTier.LOW,
            contextWindow = 200_000,
            speedTier = ModelInfo.SpeedTier.VERY_FAST,
            qualityTier = ModelInfo.QualityTier.HIGH,
            recommendedFor = listOf("categorization", "suggestions", "batch"),
            parameters = ModelParameters(
                defaultTemperature = null,
                maxOutputTokens = 16_000,
                supportsJsonMode = true,
            ),
        ),
        ModelInfo(
            id = "gpt-6.2-sol",
            displayName = "GPT-6.2 Sol",
            provider = "openai",
            isAvailable = true,
            costTier = ModelInfo.CostTier.MEDIUM,
            contextWindow = 200_000,
            speedTier = ModelInfo.SpeedTier.FAST,
            qualityTier = ModelInfo.QualityTier.PREMIUM,
            recommendedFor = listOf("categorization", "suggestions", "batch"),
            parameters = ModelParameters(
                defaultTemperature = null,
                maxOutputTokens = 16_000,
                supportsJsonMode = true,
            ),
        ),
        ModelInfo(
            id = "gpt-6.1-terra",
            displayName = "GPT-6.1 Terra (Balanced)",
            provider = "openai",
            isAvailable = true,
            costTier = ModelInfo.CostTier.MEDIUM,
            contextWindow = 200_000,
            speedTier = ModelInfo.SpeedTier.FAST,
            qualityTier = ModelInfo.QualityTier.HIGH,
            recommendedFor = listOf("categorization", "batch"),
            parameters = ModelParameters(
                defaultTemperature = null,
                maxOutputTokens = 16_000,
                supportsJsonMode = true,
            ),
        ),
        ModelInfo(
            id = "gpt-6.2-astra",
            displayName = "GPT-6.2 Astra (Best Quality)",
            provider = "openai",
            isAvailable = true,
            costTier = ModelInfo.CostTier.HIGH,
            contextWindow = 200_000,
            speedTier = ModelInfo.SpeedTier.MEDIUM,
            qualityTier = ModelInfo.QualityTier.PREMIUM,
            recommendedFor = listOf("suggestions"),
            parameters = ModelParameters(
                defaultTemperature = null,
                maxOutputTokens = 16_000,
                supportsJsonMode = true,
            ),
        ),
        ModelInfo(
            id = "gpt-6.1-sol",
            displayName = "GPT-6.1 Sol (Superseded)",
            provider = "openai",
            isAvailable = false,
            costTier = ModelInfo.CostTier.MEDIUM,
            contextWindow = 200_000,
            speedTier = ModelInfo.SpeedTier.FAST,
            qualityTier = ModelInfo.QualityTier.PREMIUM,
            recommendedFor = emptyList(),
            parameters = ModelParameters(defaultTemperature = null, maxOutputTokens = 16_000),
        ),
        ModelInfo(
            id = "gpt-6-astra",
            displayName = "GPT-6 Astra (Superseded)",
            provider = "openai",
            isAvailable = false,
            costTier = ModelInfo.CostTier.HIGH,
            contextWindow = 200_000,
            speedTier = ModelInfo.SpeedTier.MEDIUM,
            qualityTier = ModelInfo.QualityTier.PREMIUM,
            recommendedFor = emptyList(),
            parameters = ModelParameters(defaultTemperature = null, maxOutputTokens = 16_000),
        ),
        ModelInfo(
            id = "gpt-5-mini",
            displayName = "GPT-5 Mini (Retiring)",
            provider = "openai",
            isAvailable = false,
            costTier = ModelInfo.CostTier.LOW,
            contextWindow = 200_000,
            speedTier = ModelInfo.SpeedTier.FAST,
            qualityTier = ModelInfo.QualityTier.HIGH,
            recommendedFor = emptyList(),
            parameters = ModelParameters(defaultTemperature = null, maxOutputTokens = 16_000),
        ),
        ModelInfo(
            id = "gpt-5",
            displayName = "GPT-5 (Retiring)",
            provider = "openai",
            isAvailable = false,
            costTier = ModelInfo.CostTier.MEDIUM,
            contextWindow = 200_000,
            speedTier = ModelInfo.SpeedTier.MEDIUM,
            qualityTier = ModelInfo.QualityTier.PREMIUM,
            recommendedFor = emptyList(),
            parameters = ModelParameters(defaultTemperature = null, maxOutputTokens = 16_000),
        ),
        ModelInfo(
            id = "gpt-4o-mini",
            displayName = "GPT-4o Mini (Legacy)",
            provider = "openai",
            isAvailable = false,
            costTier = ModelInfo.CostTier.LOW,
            contextWindow = 128_000,
            speedTier = ModelInfo.SpeedTier.FAST,
            qualityTier = ModelInfo.QualityTier.STANDARD,
            recommendedFor = emptyList(),
            parameters = ModelParameters(defaultTemperature = 0.2, maxOutputTokens = 4_096),
        ),
        ModelInfo(
            id = "gpt-4o",
            displayName = "GPT-4o (Legacy)",
            provider = "openai",
            isAvailable = false,
            costTier = ModelInfo.CostTier.HIGH,
            contextWindow = 128_000,
            speedTier = ModelInfo.SpeedTier.MEDIUM,
            qualityTier = ModelInfo.QualityTier.HIGH,
            recommendedFor = emptyList(),
            parameters = ModelParameters(defaultTemperature = 0.2, maxOutputTokens = 4_096),
        ),
        ModelInfo(
            id = "o3-mini",
            displayName = "o3-mini (Legacy)",
            provider = "openai",
            isAvailable = false,
            costTier = ModelInfo.CostTier.MEDIUM,
            contextWindow = 200_000,
            speedTier = ModelInfo.SpeedTier.MEDIUM,
            qualityTier = ModelInfo.QualityTier.HIGH,
            recommendedFor = emptyList(),
            parameters = ModelParameters(
                defaultTemperature = null,
                maxOutputTokens = 16_000,
                supportsJsonMode = false,
            ),
        ),
    )

    // Perplexity Models (Agent API /v1/agent - late 2026)
    val PERPLEXITY_MODELS = listOf(
        ModelInfo(
            id = "perplexity/sonar",
            displayName = "Sonar (Recommended, Fast & Web-Grounded)",
            provider = "perplexity",
            isAvailable = true,
            costTier = ModelInfo.CostTier.LOW,
            contextWindow = 128_000,
            speedTier = ModelInfo.SpeedTier.FAST,
            qualityTier = ModelInfo.QualityTier.STANDARD,
            recommendedFor = listOf("categorization", "batch"),
            parameters = ModelParameters(
                defaultTemperature = null,
                maxOutputTokens = 4_096,
                effortLevel = "fast",
            ),
        ),
        ModelInfo(
            id = "perplexity/sonar-pro",
            displayName = "Sonar Pro (Advanced)",
            provider = "perplexity",
            isAvailable = true,
            costTier = ModelInfo.CostTier.MEDIUM,
            contextWindow = 200_000,
            speedTier = ModelInfo.SpeedTier.FAST,
            qualityTier = ModelInfo.QualityTier.HIGH,
            recommendedFor = listOf("categorization", "suggestions", "batch"),
            parameters = ModelParameters(
                defaultTemperature = null,
                maxOutputTokens = 4_096,
                effortLevel = "low",
            ),
        ),
        ModelInfo(
            id = "perplexity/sonar-reasoning-pro",
            displayName = "Sonar Reasoning Pro",
            provider = "perplexity",
            isAvailable = true,
            costTier = ModelInfo.CostTier.MEDIUM,
            contextWindow = 128_000,
            speedTier = ModelInfo.SpeedTier.MEDIUM,
            qualityTier = ModelInfo.QualityTier.HIGH,
            recommendedFor = listOf("suggestions"),
            parameters = ModelParameters(
                defaultTemperature = null,
                maxOutputTokens = 8_192,
                effortLevel = "medium",
            ),
        ),
        ModelInfo(
            id = "perplexity/sonar-deep-research",
            displayName = "Sonar Deep Research (Best Quality)",
            provider = "perplexity",
            isAvailable = true,
            costTier = ModelInfo.CostTier.HIGH,
            contextWindow = 200_000,
            speedTier = ModelInfo.SpeedTier.SLOW,
            qualityTier = ModelInfo.QualityTier.PREMIUM,
            recommendedFor = listOf("suggestions"),
            parameters = ModelParameters(
                defaultTemperature = null,
                maxOutputTokens = 8_192,
                effortLevel = "high",
            ),
        ),
        ModelInfo(
            id = "sonar",
            displayName = "Sonar (Legacy ID)",
            provider = "perplexity",
            isAvailable = false,
            costTier = ModelInfo.CostTier.LOW,
            contextWindow = 128_000,
            speedTier = ModelInfo.SpeedTier.FAST,
            qualityTier = ModelInfo.QualityTier.STANDARD,
            recommendedFor = emptyList(),
            parameters = ModelParameters(defaultTemperature = 0.2, maxOutputTokens = 4_096),
        ),
        ModelInfo(
            id = "sonar-pro",
            displayName = "Sonar Pro (Legacy ID)",
            provider = "perplexity",
            isAvailable = false,
            costTier = ModelInfo.CostTier.MEDIUM,
            contextWindow = 200_000,
            speedTier = ModelInfo.SpeedTier.FAST,
            qualityTier = ModelInfo.QualityTier.HIGH,
            recommendedFor = emptyList(),
            parameters = ModelParameters(defaultTemperature = 0.2, maxOutputTokens = 4_096),
        ),
        ModelInfo(
            id = "sonar-reasoning",
            displayName = "Sonar Reasoning (Legacy ID)",
            provider = "perplexity",
            isAvailable = false,
            costTier = ModelInfo.CostTier.MEDIUM,
            contextWindow = 128_000,
            speedTier = ModelInfo.SpeedTier.FAST,
            qualityTier = ModelInfo.QualityTier.HIGH,
            recommendedFor = emptyList(),
            parameters = ModelParameters(defaultTemperature = 0.2, maxOutputTokens = 4_096),
        ),
    )

    private fun getAutoModel(provider: String): ModelInfo {
        return ModelInfo(
            id = "auto",
            displayName = "Auto (Recommended)",
            provider = provider,
            isAvailable = true,
            costTier = ModelInfo.CostTier.FREE,
            contextWindow = 0,
            speedTier = ModelInfo.SpeedTier.FAST,
            qualityTier = ModelInfo.QualityTier.HIGH,
            recommendedFor = listOf("categorization", "suggestions", "batch"),
        )
    }

    /**
     * Gets all available models for a provider (includes "auto" selector entry for UI pickers).
     */
    fun getAvailableModels(provider: String): List<ModelInfo> {
        val models = getConcreteAvailableModels(provider)
        return listOf(getAutoModel(provider)) + models
    }

    /**
     * Gets concrete (non-"auto") available API models for a provider.
     */
    fun getConcreteAvailableModels(provider: String): List<ModelInfo> {
        return when (provider) {
            "google_ai" -> GOOGLE_AI_MODELS.filter { it.isAvailable }
            "claude" -> CLAUDE_MODELS.filter { it.isAvailable }
            "openai" -> OPENAI_MODELS.filter { it.isAvailable }
            "perplexity" -> PERPLEXITY_MODELS.filter { it.isAvailable }
            else -> emptyList()
        }
    }

    /**
     * Gets all models (including deprecated) for a provider.
     */
    fun getAllModels(provider: String): List<ModelInfo> {
        return when (provider) {
            "google_ai" -> GOOGLE_AI_MODELS
            "claude" -> CLAUDE_MODELS
            "openai" -> OPENAI_MODELS
            "perplexity" -> PERPLEXITY_MODELS
            else -> emptyList()
        }
    }

    /**
     * Gets the default recommended concrete API model for a provider and operation.
     */
    fun getDefaultModel(provider: String, operation: String = "categorization"): ModelInfo? {
        return getConcreteAvailableModels(provider)
            .filter { it.recommendedFor.contains(operation) }
            .sortedWith(
                compareBy<ModelInfo> { it.costTier.ordinal }
                    .thenByDescending { it.speedTier.ordinal }
                    .thenByDescending { it.qualityTier.ordinal },
            )
            .firstOrNull()
    }

    /**
     * Gets model info by ID, or null if not found.
     */
    fun getModelById(provider: String, modelId: String): ModelInfo? {
        return getAllModels(provider).find { it.id == modelId }
    }

    /**
     * Gets declarative request parameters for a provider/model, falling back to safe defaults.
     */
    fun getParametersFor(provider: String, modelId: String): ModelParameters {
        return getModelById(provider, modelId)?.parameters ?: ModelParameters()
    }

    /**
     * Checks if a concrete model is available.
     */
    fun isModelAvailable(provider: String, modelId: String): Boolean {
        return getModelById(provider, modelId)?.isAvailable == true
    }

    /**
     * Gets a fallback concrete model if the specified one is unavailable.
     */
    fun getFallbackModel(provider: String, unavailableModelId: String): ModelInfo? {
        val model = getModelById(provider, unavailableModelId)

        // If model not found or available, return default
        if (model == null || model.isAvailable) {
            return getDefaultModel(provider)
        }

        // Try to find a similar concrete model (same tier)
        val similar = getConcreteAvailableModels(provider)
            .firstOrNull { it.speedTier == model.speedTier && it.costTier == model.costTier }

        return similar ?: getDefaultModel(provider)
    }
}

/**
 * Model selection helper for choosing the best model for a task.
 */
object ModelSelector {

    /**
     * Selects the best concrete model for an operation based on criteria.
     */
    fun selectBestModel(
        provider: String,
        operation: String = "categorization",
        batchSize: Int? = null,
        preferSpeed: Boolean = true,
        maxCostTier: ModelInfo.CostTier = ModelInfo.CostTier.MEDIUM,
    ): ModelInfo? {
        val availableModels = ModelRegistry.getConcreteAvailableModels(provider)
            .filter { it.costTier.ordinal <= maxCostTier.ordinal }

        if (availableModels.isEmpty()) return null

        // Filter by recommended operation
        val suitable = availableModels.filter { it.recommendedFor.contains(operation) }
        if (suitable.isEmpty()) return availableModels.firstOrNull()

        // For batch operations, prefer larger context windows
        if (operation == "batch" && batchSize != null) {
            return suitable
                .filter { it.contextWindow >= estimateRequiredContext(batchSize) }
                .sortedByDescending { it.contextWindow }
                .firstOrNull() ?: suitable.maxByOrNull { it.contextWindow }
        }

        // Otherwise, prefer speed (higher SpeedTier ordinal = faster) vs quality
        return if (preferSpeed) {
            suitable.sortedByDescending { it.speedTier.ordinal }.first()
        } else {
            suitable.sortedByDescending { it.qualityTier.ordinal }.first()
        }
    }

    /**
     * Estimates required context window for a batch size.
     */
    private fun estimateRequiredContext(batchSize: Int): Int {
        // Rough estimate: 50 tokens per app + 200 overhead
        return (batchSize * 50) + 200
    }

    /**
     * Gets model description for UI display.
     */
    fun getModelDescription(model: ModelInfo): String {
        val parts = mutableListOf<String>()

        parts.add(
            when (model.costTier) {
                ModelInfo.CostTier.FREE -> "Free"
                ModelInfo.CostTier.LOW -> "Low cost"
                ModelInfo.CostTier.MEDIUM -> "Medium cost"
                ModelInfo.CostTier.HIGH -> "High cost"
            },
        )

        parts.add(
            when (model.speedTier) {
                ModelInfo.SpeedTier.VERY_FAST -> "Very fast"
                ModelInfo.SpeedTier.FAST -> "Fast"
                ModelInfo.SpeedTier.MEDIUM -> "Medium speed"
                ModelInfo.SpeedTier.SLOW -> "Slow"
            },
        )

        parts.add(
            when (model.qualityTier) {
                ModelInfo.QualityTier.PREMIUM -> "Premium quality"
                ModelInfo.QualityTier.HIGH -> "High quality"
                ModelInfo.QualityTier.STANDARD -> "Standard quality"
            },
        )

        parts.add("${model.contextWindow / 1000}K context")

        return parts.joinToString(", ")
    }
}

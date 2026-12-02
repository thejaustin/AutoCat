package app.lawnchair.categorization.llm

import app.lawnchair.data.tab.entities.ModelAccuracyStats

/**
 * Calibrates raw LLM confidence scores per provider/model.
 *
 * Combines prior calibration factors (including local models) with empirical calibration
 * derived from [ModelAccuracyStats] once enough user-validated predictions exist, using
 * Bayesian smoothing toward the prior to avoid noisy swings on small sample counts.
 */
object ConfidenceCalibrator {
    private const val PRIOR_WEIGHT = 10f
    private const val MIN_FACTOR = 0.70f
    private const val MAX_FACTOR = 1.30f

    private val priorFactors = mapOf(
        "claude" to 0.95f,
        "google_ai" to 1.02f,
        "openai" to 1.00f,
        "perplexity" to 0.96f,
        "local_endpoint" to 0.92f,
        "litert_lm" to 0.90f,
    )

    @Volatile
    private var empiricalFactors: Map<String, Float> = emptyMap()

    /**
     * Normalizes either a registry provider ID (`"google_ai"`) or a display name
     * (`"Google AI (Gemini)"`) into a canonical lookup key.
     */
    fun normalizeProviderKey(provider: String): String {
        val lower = provider.lowercase()
        return when {
            lower == "google_ai" || lower.contains("google") || lower.contains("gemini") -> "google_ai"
            lower == "claude" || lower.contains("claude") || lower.contains("anthropic") -> "claude"
            lower == "openai" || lower.contains("openai") || lower.contains("gpt") -> "openai"
            lower == "perplexity" || lower.contains("perplexity") || lower.contains("sonar") -> "perplexity"
            lower == "local_endpoint" || lower.contains("local server") || lower.contains("ollama") -> "local_endpoint"
            lower == "litert_lm" || lower.contains("litert") || lower.contains("on-device") -> "litert_lm"
            else -> lower
        }
    }

    fun calibrate(confidence: Float, provider: String, model: String? = null): Float {
        val norm = normalizeProviderKey(provider)
        val key = model?.let { "$norm/$it" }
        val factor = (key?.let { empiricalFactors[it] } ?: empiricalFactors[norm] ?: priorFactors[norm] ?: 1.0f)
        return (confidence * factor).coerceIn(0f, 1f)
    }

    /**
     * Updates cached empirical calibration multipliers from [ModelAccuracyStats].
     * Each factor blends `actualAccuracy / avgConfidence` with the provider prior.
     */
    fun updateFromStats(stats: List<ModelAccuracyStats>) {
        if (stats.isEmpty()) return
        val updated = mutableMapOf<String, Float>()
        for (stat in stats) {
            val avgConf = stat.avgConfidence ?: continue
            if (stat.total <= 0 || avgConf < 0.05f) continue
            val norm = normalizeProviderKey(stat.provider)
            val prior = priorFactors[norm] ?: 1.0f
            val actualRate = (stat.accuracy / 100f).coerceIn(0f, 1f)
            val observedRatio = (actualRate / avgConf).coerceIn(MIN_FACTOR, MAX_FACTOR)
            val weight = stat.total.toFloat() / (stat.total + PRIOR_WEIGHT)
            val blended = (prior * (1f - weight) + observedRatio * weight).coerceIn(MIN_FACTOR, MAX_FACTOR)
            updated["$norm/${stat.model}"] = blended
        }
        if (updated.isNotEmpty()) {
            empiricalFactors = updated
        }
    }
}

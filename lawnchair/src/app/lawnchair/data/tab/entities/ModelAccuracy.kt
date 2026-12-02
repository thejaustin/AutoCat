package app.lawnchair.data.tab.entities

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * Tracks the accuracy and telemetry of LLM model predictions based on user behavior.
 *
 * This entity records whether a model's categorization was accepted or corrected
 * by the user, along with inference latency and token usage for cost/speed-aware
 * model selection and empirical confidence calibration.
 */
@Entity(tableName = "model_accuracy")
data class ModelAccuracy(
    @PrimaryKey(autoGenerate = true)
    val id: Int = 0,

    @ColumnInfo(name = "provider")
    val provider: String,

    @ColumnInfo(name = "model")
    val model: String,

    @ColumnInfo(name = "category")
    val category: String,

    @ColumnInfo(name = "was_correct")
    val wasCorrect: Boolean,

    @ColumnInfo(name = "confidence")
    val confidence: Float,

    @ColumnInfo(name = "timestamp")
    val timestamp: Long = System.currentTimeMillis(),

    @ColumnInfo(name = "package_name")
    val packageName: String,

    @ColumnInfo(name = "latency_ms")
    val latencyMs: Long? = null,

    @ColumnInfo(name = "prompt_tokens")
    val promptTokens: Int? = null,

    @ColumnInfo(name = "completion_tokens")
    val completionTokens: Int? = null,
)

/**
 * Aggregated accuracy, calibration, and telemetry statistics by model.
 */
data class ModelAccuracyStats(
    val provider: String,
    val model: String,
    val total: Int,
    val correct: Int,
    val accuracy: Float,
    val avgConfidence: Float? = null,
    val avgLatencyMs: Float? = null,
    val totalTokens: Int? = null,
)

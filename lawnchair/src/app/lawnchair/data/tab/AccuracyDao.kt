package app.lawnchair.data.tab

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import app.lawnchair.data.tab.entities.ModelAccuracy
import app.lawnchair.data.tab.entities.ModelAccuracyStats
import kotlinx.coroutines.flow.Flow

/**
 * Data Access Object for model accuracy and telemetry tracking operations.
 *
 * Provides methods to record and analyze LLM model prediction accuracy,
 * confidence calibration, latency, and token usage based on user acceptance or correction.
 */
@Dao
interface AccuracyDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(accuracy: ModelAccuracy)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(accuracies: List<ModelAccuracy>)

    @Query(
        """
        SELECT
            provider,
            model,
            COUNT(*) as total,
            SUM(CASE WHEN was_correct = 1 THEN 1 ELSE 0 END) as correct,
            (SUM(CASE WHEN was_correct = 1 THEN 1 ELSE 0 END) * 100.0 / COUNT(*)) as accuracy,
            AVG(confidence) as avgConfidence,
            AVG(latency_ms) as avgLatencyMs,
            SUM(COALESCE(prompt_tokens, 0) + COALESCE(completion_tokens, 0)) as totalTokens
        FROM model_accuracy
        WHERE timestamp >= :since
        GROUP BY provider, model
        ORDER BY accuracy DESC
        """,
    )
    suspend fun getAccuracyByModel(since: Long): List<ModelAccuracyStats>

    @Query(
        """
        SELECT
            provider,
            model,
            COUNT(*) as total,
            SUM(CASE WHEN was_correct = 1 THEN 1 ELSE 0 END) as correct,
            (SUM(CASE WHEN was_correct = 1 THEN 1 ELSE 0 END) * 100.0 / COUNT(*)) as accuracy,
            AVG(confidence) as avgConfidence,
            AVG(latency_ms) as avgLatencyMs,
            SUM(COALESCE(prompt_tokens, 0) + COALESCE(completion_tokens, 0)) as totalTokens
        FROM model_accuracy
        WHERE timestamp >= :since
        GROUP BY provider, model
        ORDER BY accuracy DESC
        """,
    )
    fun observeAccuracyByModel(since: Long): Flow<List<ModelAccuracyStats>>

    @Query(
        """
        SELECT
            provider,
            model,
            COUNT(*) as total,
            SUM(CASE WHEN was_correct = 1 THEN 1 ELSE 0 END) as correct,
            (SUM(CASE WHEN was_correct = 1 THEN 1 ELSE 0 END) * 100.0 / COUNT(*)) as accuracy,
            AVG(confidence) as avgConfidence,
            AVG(latency_ms) as avgLatencyMs,
            SUM(COALESCE(prompt_tokens, 0) + COALESCE(completion_tokens, 0)) as totalTokens
        FROM model_accuracy
        WHERE provider = :provider AND timestamp >= :since
        GROUP BY provider, model
        ORDER BY accuracy DESC
        """,
    )
    suspend fun getAccuracyByProvider(provider: String, since: Long): List<ModelAccuracyStats>

    @Query("SELECT COUNT(*) FROM model_accuracy")
    suspend fun getTotalRecords(): Int

    @Query("SELECT COUNT(*) FROM model_accuracy WHERE provider = :provider AND model = :model")
    suspend fun getRecordCount(provider: String, model: String): Int

    @Query("DELETE FROM model_accuracy WHERE timestamp < :before")
    suspend fun deleteOldRecords(before: Long): Int

    @Query("DELETE FROM model_accuracy")
    suspend fun deleteAll()

    @Query(
        """
        SELECT
            provider,
            model,
            COUNT(*) as total,
            SUM(CASE WHEN was_correct = 1 THEN 1 ELSE 0 END) as correct,
            (SUM(CASE WHEN was_correct = 1 THEN 1 ELSE 0 END) * 100.0 / COUNT(*)) as accuracy,
            AVG(confidence) as avgConfidence,
            AVG(latency_ms) as avgLatencyMs,
            SUM(COALESCE(prompt_tokens, 0) + COALESCE(completion_tokens, 0)) as totalTokens
        FROM model_accuracy
        WHERE timestamp >= :since
        GROUP BY provider, model
        HAVING COUNT(*) >= :minSamples
        ORDER BY accuracy DESC, total DESC
        LIMIT 1
        """,
    )
    suspend fun getBestModel(minSamples: Int = 10, since: Long): ModelAccuracyStats?

    @Query(
        """
        SELECT
            provider,
            model,
            COUNT(*) as total,
            SUM(CASE WHEN was_correct = 1 THEN 1 ELSE 0 END) as correct,
            (SUM(CASE WHEN was_correct = 1 THEN 1 ELSE 0 END) * 100.0 / COUNT(*)) as accuracy,
            AVG(confidence) as avgConfidence,
            AVG(latency_ms) as avgLatencyMs,
            SUM(COALESCE(prompt_tokens, 0) + COALESCE(completion_tokens, 0)) as totalTokens
        FROM model_accuracy
        WHERE category = :category AND timestamp >= :since
        GROUP BY provider, model
        ORDER BY accuracy DESC
        """,
    )
    suspend fun getAccuracyByCategory(category: String, since: Long): List<ModelAccuracyStats>
}

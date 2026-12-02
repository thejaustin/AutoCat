package app.lawnchair.categorization.learning

import android.content.Context
import android.util.Log
import app.lawnchair.data.tab.TabDatabase
import app.lawnchair.data.tab.entities.UserOrganizationEvent
import app.lawnchair.preferences.PreferenceManager
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pluggable transport for uploading opt-in anonymized training batches to a future community
 * training endpoint. Kept decoupled so users can inspect local exports first and zero network
 * traffic occurs until both an opt-in toggle and an explicit uploader are configured.
 */
fun interface TrainingContributionUploader {
    suspend fun upload(payloadJson: String): Boolean
}

/**
 * Result of building or exporting an anonymized training contribution bundle.
 */
data class TrainingExportResult(
    val exportedEventCount: Int,
    val canonicalCorrectionCount: Int,
    val coOccurrenceClusterCount: Int,
    val payloadJson: String,
    val outputFile: File? = null,
)

/**
 * Builds privacy-preserving, opt-in anonymized training payloads from [UserOrganizationEvent]s.
 *
 * Privacy guarantees:
 * 1. Strictly opt-in (`pref_autoCatAllowModelTraining` defaults to `false`).
 * 2. Zero device IDs, user IDs, timestamps, or full installed-app inventories.
 * 3. Canonical corrections include only `(package_name, android_category, predicted_category,
 *    chosen_category, provider, model)`.
 * 4. Custom folder organizations (`pref_autoCatAllowCustomOrgTraining`, separate opt-in, defaults
 *    to `false`) NEVER include user-typed folder names — only anonymous package co-occurrence
 *    clusters of 2+ apps grouped together, so personal folder names stay 100% on-device.
 */
class TrainingContributionExporter(
    private val context: Context,
) {
    private val organizationDao by lazy { TabDatabase.getInstance(context).userOrganizationDao() }
    private val prefs by lazy { PreferenceManager.getInstance(context) }

    suspend fun getPendingContributionCount(): Int = withContext(Dispatchers.IO) {
        if (!prefs.autoCatAllowModelTraining.get()) return@withContext 0
        organizationDao.getUnexportedCount()
    }

    /**
     * Builds an anonymized JSON payload from unexported [UserOrganizationEvent] rows without
     * marking them exported yet (useful for previewing or auditing exact contents).
     */
    suspend fun buildAnonymizedBatch(
        limit: Int = 200,
        markAsExported: Boolean = false,
    ): TrainingExportResult? = withContext(Dispatchers.IO) {
        if (!prefs.autoCatAllowModelTraining.get()) {
            Log.d(TAG, "Skipping training export: opt-in toggle is disabled")
            return@withContext null
        }

        val events = organizationDao.getUnexportedEvents(limit)
        if (events.isEmpty()) return@withContext null

        val includeCustomClusters = prefs.autoCatAllowCustomOrgTraining.get()
        val consumedIds = mutableListOf<Int>()

        val canonicalArray = JSONArray()
        val canonicalEvents = events.filter {
            it.organizationType == UserOrganizationEvent.TYPE_CANONICAL_CORRECTION
        }
        for (ev in canonicalEvents) {
            canonicalArray.put(
                JSONObject().apply {
                    put("package_name", ev.packageName)
                    put("android_category", ev.androidCategory)
                    put("predicted_category", ev.implementedCategory ?: JSONObject.NULL)
                    put("chosen_category", ev.targetFolder)
                    put("provider", ev.implementedProvider ?: JSONObject.NULL)
                    put("model", ev.implementedModel ?: JSONObject.NULL)
                },
            )
            consumedIds += ev.id
        }

        // Custom folders are exported ONLY as folder-name-free co-occurrence clusters (>=2 apps)
        val clusterArray = JSONArray()
        if (includeCustomClusters) {
            val customEvents = events.filter {
                it.organizationType == UserOrganizationEvent.TYPE_CUSTOM_ORGANIZATION
            }
            val grouped = customEvents.groupBy { it.targetFolder.lowercase() }
            for ((_, group) in grouped) {
                val distinctApps = group.distinctBy { it.packageName }
                if (distinctApps.size < 2) continue
                clusterArray.put(
                    JSONObject().apply {
                        put(
                            "grouped_packages",
                            JSONArray().apply { distinctApps.forEach { put(it.packageName) } },
                        )
                        put(
                            "android_categories",
                            JSONArray().apply { distinctApps.forEach { put(it.androidCategory) } },
                        )
                    },
                )
                group.forEach { consumedIds += it.id }
            }
        }

        if (canonicalArray.length() == 0 && clusterArray.length() == 0) {
            return@withContext null
        }

        val root = JSONObject().apply {
            put("schema_version", SCHEMA_VERSION)
            put("canonical_corrections", canonicalArray)
            put("co_occurrence_clusters", clusterArray)
        }

        if (markAsExported && consumedIds.isNotEmpty()) {
            organizationDao.markExported(consumedIds)
        }

        TrainingExportResult(
            exportedEventCount = consumedIds.size,
            canonicalCorrectionCount = canonicalArray.length(),
            coOccurrenceClusterCount = clusterArray.length(),
            payloadJson = root.toString(2),
        )
    }

    /**
     * Writes an anonymized contribution batch to a local JSON file in app-private storage so the
     * user can inspect or share it manually, or feed it into `tools/eval/`.
     */
    suspend fun exportToLocalFile(
        markAsExported: Boolean = true,
    ): TrainingExportResult? = withContext(Dispatchers.IO) {
        val batch = buildAnonymizedBatch(markAsExported = false) ?: return@withContext null
        val exportDir = File(context.getExternalFilesDir(null) ?: context.filesDir, "training_exports")
        if (!exportDir.exists()) exportDir.mkdirs()

        val outFile = File(exportDir, "autocat_training_${System.currentTimeMillis()}.json")
        outFile.writeText(batch.payloadJson)

        if (markAsExported) {
            buildAnonymizedBatch(markAsExported = true)
        }

        Log.i(
            TAG,
            "Exported anonymized training batch (${batch.canonicalCorrectionCount} corrections, " +
                "${batch.coOccurrenceClusterCount} co-occurrence clusters) -> ${outFile.absolutePath}",
        )
        batch.copy(outputFile = outFile)
    }

    /**
     * Uploads an anonymized batch using a caller-supplied [TrainingContributionUploader] and marks
     * the events exported only if the upload succeeds.
     */
    suspend fun uploadBatch(uploader: TrainingContributionUploader): TrainingExportResult? = withContext(Dispatchers.IO) {
        val batch = buildAnonymizedBatch(markAsExported = false) ?: return@withContext null
        val ok = runCatching { uploader.upload(batch.payloadJson) }.getOrDefault(false)
        if (ok) {
            buildAnonymizedBatch(markAsExported = true)
            batch
        } else {
            null
        }
    }

    companion object {
        private const val TAG = "TrainingContributionExporter"
        private const val SCHEMA_VERSION = 1
    }
}

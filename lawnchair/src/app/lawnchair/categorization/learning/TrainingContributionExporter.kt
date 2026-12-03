package app.lawnchair.categorization.learning

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.util.Log
import app.lawnchair.data.tab.TabDatabase
import app.lawnchair.data.tab.entities.AppRenameEvent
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
    val renameEventCount: Int = 0,
    val sharedFolderNameCount: Int = 0,
    val consumedOrgIds: List<Int> = emptyList(),
    val consumedRenameIds: List<Int> = emptyList(),
)

/**
 * Prepared GitHub issue submission URL and optional clipboard payload for a training batch.
 */
data class GitHubIssueSubmission(
    val url: String,
    val payloadTooLargeForUrl: Boolean,
    val clipboardPayload: String,
)

/**
 * Builds privacy-preserving, opt-in anonymized training payloads from [UserOrganizationEvent]s
 * and optional non-personal [AppRenameEvent]s.
 *
 * Privacy guarantees:
 * 1. Strictly opt-in (`pref_autoCatAllowModelTraining` defaults to `false`).
 * 2. Zero device IDs, user IDs, timestamps, or full installed-app inventories.
 * 3. Canonical corrections include only `(package_name, android_category, predicted_category,
 *    chosen_category, provider, model)`.
 * 4. Custom folder organizations (`pref_autoCatAllowCustomOrgTraining`, separate opt-in, defaults
 *    to `false`) strip user-typed folder names by default — exporting only anonymous package
 *    co-occurrence clusters of 2+ apps. Only if the user additionally enables
 *    [isFolderNameSharingEnabled] (defaults to `false`) is a PII-sanitized `custom_folder_name`
 *    (<= 32 chars, no emails/phones/URLs/digits-only values) attached to a cluster.
 * 5. Label rename sharing ([isRenameSharingEnabled], separate opt-in, defaults to `false`)
 *    exports ONLY non-personal reasons (`overflow_wraps`, `abbreviation`, `cleaner_label`) and
 *    NEVER exports `personal` renames.
 */
class TrainingContributionExporter(
    private val context: Context,
) {
    private val organizationDao by lazy { TabDatabase.getInstance(context).userOrganizationDao() }
    private val prefs by lazy { PreferenceManager.getInstance(context) }

    suspend fun getPendingContributionCount(): Int = withContext(Dispatchers.IO) {
        if (!prefs.autoCatAllowModelTraining.get()) return@withContext 0
        val orgCount = organizationDao.getUnexportedCount()
        val renameCount = if (isRenameSharingEnabled(context)) {
            runCatching {
                TabDatabase.getInstance(context)
                    .appRenameDao()
                    .getUnexportedEvents(limit = 500)
                    .count { it.reason in AppRenameEvent.EXPORTABLE_REASONS }
            }.getOrDefault(0)
        } else {
            0
        }
        orgCount + renameCount
    }

    /**
     * Builds an anonymized JSON payload from unexported [UserOrganizationEvent] and eligible
     * [AppRenameEvent] rows without marking them exported yet (useful for previewing or auditing
     * exact contents).
     */
    private suspend fun buildBatchInternal(
        limit: Int = 200,
        markAsExported: Boolean = false,
    ): BuiltBatch? = withContext(Dispatchers.IO) {
        if (!prefs.autoCatAllowModelTraining.get()) {
            Log.d(TAG, "Skipping training export: opt-in toggle is disabled")
            return@withContext null
        }

        val events = organizationDao.getUnexportedEvents(limit)
        val includeCustomClusters = prefs.autoCatAllowCustomOrgTraining.get()
        val includeFolderNames = includeCustomClusters && isFolderNameSharingEnabled(context)
        val includeRenames = isRenameSharingEnabled(context)

        val consumedIds = mutableListOf<Int>()
        val consumedRenameIds = mutableListOf<Int>()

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

        // Custom folders are exported as co-occurrence clusters (>=2 apps), with folder names
        // stripped unless the user explicitly opted into sanitized folder-name sharing.
        val clusterArray = JSONArray()
        var sharedFolderNameCount = 0
        if (includeCustomClusters) {
            val customEvents = events.filter {
                it.organizationType == UserOrganizationEvent.TYPE_CUSTOM_ORGANIZATION
            }
            val grouped = customEvents.groupBy { it.targetFolder.lowercase() }
            for ((_, group) in grouped) {
                val distinctApps = group.distinctBy { it.packageName }
                if (distinctApps.size < 2) continue
                val sanitizedFolderName = if (includeFolderNames) {
                    sanitizeShareableFolderName(group.firstOrNull()?.targetFolder)
                } else {
                    null
                }
                if (sanitizedFolderName != null) {
                    sharedFolderNameCount++
                }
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
                        if (sanitizedFolderName != null) {
                            put("custom_folder_name", sanitizedFolderName)
                        }
                    },
                )
                group.forEach { consumedIds += it.id }
            }
        }

        // Non-personal app label rename reasons (never exports REASON_PERSONAL; PII-sanitized)
        val renameArray = JSONArray()
        if (includeRenames) {
            val renameEvents = runCatching {
                TabDatabase.getInstance(context).appRenameDao().getUnexportedEvents(limit)
            }.getOrDefault(emptyList())

            for (ev in renameEvents) {
                if (ev.reason == AppRenameEvent.REASON_PERSONAL) continue
                if (ev.reason !in AppRenameEvent.EXPORTABLE_REASONS) continue
                val safeCustom = sanitizeShareableLabel(ev.customLabel, MAX_SHARED_RENAME_LABEL_LENGTH)
                    ?: continue
                val safeOriginal = sanitizeShareableLabel(ev.originalLabel, MAX_SHARED_FOLDER_NAME_LENGTH)
                    ?: continue
                renameArray.put(
                    JSONObject().apply {
                        put("package_name", ev.packageName)
                        put("original_label", safeOriginal)
                        put("custom_label", safeCustom)
                        put("original_length", ev.originalLength)
                        put("custom_length", safeCustom.length)
                        put("reason", ev.reason)
                    },
                )
                consumedRenameIds += ev.id
            }
        }

        if (canonicalArray.length() == 0 &&
            clusterArray.length() == 0 &&
            renameArray.length() == 0
        ) {
            return@withContext null
        }

        val root = JSONObject().apply {
            put("schema_version", SCHEMA_VERSION)
            put("canonical_corrections", canonicalArray)
            put("co_occurrence_clusters", clusterArray)
            put("app_renames", renameArray)
        }

        if (markAsExported) {
            markConsumedIdsExported(consumedIds, consumedRenameIds)
        }

        BuiltBatch(
            result = TrainingExportResult(
                exportedEventCount = consumedIds.size + consumedRenameIds.size,
                canonicalCorrectionCount = canonicalArray.length(),
                coOccurrenceClusterCount = clusterArray.length(),
                payloadJson = root.toString(2),
                renameEventCount = renameArray.length(),
                sharedFolderNameCount = sharedFolderNameCount,
                consumedOrgIds = consumedIds.toList(),
                consumedRenameIds = consumedRenameIds.toList(),
            ),
            consumedOrgIds = consumedIds,
            consumedRenameIds = consumedRenameIds,
        )
    }

    private data class BuiltBatch(
        val result: TrainingExportResult,
        val consumedOrgIds: List<Int>,
        val consumedRenameIds: List<Int>,
    )

    private suspend fun markConsumedIdsExported(orgIds: List<Int>, renameIds: List<Int>) {
        if (orgIds.isNotEmpty()) {
            organizationDao.markExported(orgIds)
        }
        if (renameIds.isNotEmpty()) {
            runCatching {
                TabDatabase.getInstance(context).appRenameDao().markExported(renameIds)
            }
        }
    }

    suspend fun buildAnonymizedBatch(
        limit: Int = 200,
        markAsExported: Boolean = false,
    ): TrainingExportResult? = buildBatchInternal(limit = limit, markAsExported = markAsExported)?.result

    /**
     * Marks the exact organization and rename events included in a previously previewed
     * [TrainingExportResult] as exported. Call only after the user confirms Copy or Submit.
     */
    suspend fun markBatchExported(result: TrainingExportResult) = withContext(Dispatchers.IO) {
        markConsumedIdsExported(result.consumedOrgIds, result.consumedRenameIds)
    }

    /**
     * Writes an anonymized contribution batch to a local JSON file in app-private storage so the
     * user can inspect or share it manually, or feed it into `tools/eval/`.
     */
    suspend fun exportToLocalFile(
        markAsExported: Boolean = true,
    ): TrainingExportResult? = withContext(Dispatchers.IO) {
        val built = buildBatchInternal(markAsExported = false) ?: return@withContext null
        val exportDir = File(context.getExternalFilesDir(null) ?: context.filesDir, "training_exports")
        if (!exportDir.exists()) exportDir.mkdirs()

        val outFile = File(exportDir, "autocat_training_${System.currentTimeMillis()}.json")
        outFile.writeText(built.result.payloadJson)

        if (markAsExported) {
            markConsumedIdsExported(built.consumedOrgIds, built.consumedRenameIds)
        }

        Log.i(
            TAG,
            "Exported anonymized training batch (${built.result.canonicalCorrectionCount} corrections, " +
                "${built.result.coOccurrenceClusterCount} co-occurrence clusters, " +
                "${built.result.renameEventCount} renames) -> ${outFile.absolutePath}",
        )
        built.result.copy(outputFile = outFile)
    }

    /**
     * Uploads an anonymized batch using a caller-supplied [TrainingContributionUploader] and marks
     * ONLY the exact exported event IDs after upload succeeds.
     */
    suspend fun uploadBatch(uploader: TrainingContributionUploader): TrainingExportResult? = withContext(Dispatchers.IO) {
        val built = buildBatchInternal(markAsExported = false) ?: return@withContext null
        val ok = runCatching { uploader.upload(built.result.payloadJson) }.getOrDefault(false)
        if (ok) {
            markConsumedIdsExported(built.consumedOrgIds, built.consumedRenameIds)
            built.result
        } else {
            null
        }
    }

    companion object {
        private const val TAG = "TrainingContributionExporter"
        private const val SCHEMA_VERSION = 2
        private const val PREFS_NAME = AdaptiveSuggestionEngine.PREFS_NAME
        private const val KEY_SHARE_FOLDER_NAMES = "training_share_folder_names"
        private const val KEY_SHARE_RENAME_REASONS = "training_share_rename_reasons"
        private const val MAX_SHARED_FOLDER_NAME_LENGTH = 32
        private const val MAX_SHARED_RENAME_LABEL_LENGTH = 24
        private const val GITHUB_ISSUE_BASE_URL = "https://github.com/thejaustin/AutoCat/issues/new"
        private const val GITHUB_ISSUE_LABEL = "training-contribution"
        private const val MAX_GITHUB_ISSUE_URL_LENGTH = 5500

        private val MULTI_SPACE_REGEX = Regex("\\s+")
        private val EMAIL_REGEX = Regex("[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}")
        private val URL_REGEX = Regex("(?i)(?:https?://|www\\.)\\S+")
        private val PHONE_OR_LONG_DIGITS_REGEX = Regex("(?:\\+?\\d[\\d\\s().-]{5,}\\d|\\d{6,})")
        private val DIGITS_AND_PUNCT_ONLY_REGEX = Regex("^[\\d\\s\\p{Punct}]+$")

        private fun prefs(context: Context): SharedPreferences = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        fun isFolderNameSharingEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_SHARE_FOLDER_NAMES, false)

        fun setFolderNameSharingEnabled(context: Context, enabled: Boolean) {
            prefs(context).edit().putBoolean(KEY_SHARE_FOLDER_NAMES, enabled).apply()
        }

        fun isRenameSharingEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_SHARE_RENAME_REASONS, false)

        fun setRenameSharingEnabled(context: Context, enabled: Boolean) {
            prefs(context).edit().putBoolean(KEY_SHARE_RENAME_REASONS, enabled).apply()
        }

        /**
         * Returns a trimmed, PII-filtered folder name safe for opt-in community taxonomy learning,
         * or null if the folder name exceeds 32 characters or resembles personal identifiers
         * (email, URL, phone number, or digits-only text).
         */
        fun sanitizeShareableFolderName(rawName: String?): String? = sanitizeShareableLabel(rawName, MAX_SHARED_FOLDER_NAME_LENGTH)

        /**
         * Returns a trimmed, PII-filtered label bounded to [maxLength] characters, or null if it
         * is empty, exceeds [maxLength], or matches personal-identifier patterns.
         */
        fun sanitizeShareableLabel(rawLabel: String?, maxLength: Int): String? {
            val clean = rawLabel?.trim()?.replace(MULTI_SPACE_REGEX, " ") ?: return null
            if (clean.isEmpty() || clean.length > maxLength) return null
            if (EMAIL_REGEX.containsMatchIn(clean)) return null
            if (URL_REGEX.containsMatchIn(clean)) return null
            if (PHONE_OR_LONG_DIGITS_REGEX.containsMatchIn(clean)) return null
            if (DIGITS_AND_PUNCT_ONLY_REGEX.matches(clean)) return null
            return clean
        }

        /**
         * Builds a pre-labeled `training-contribution` GitHub issue URL on `thejaustin/AutoCat`,
         * capping total URL length safely so Android browsers and GitHub never truncate or reject
         * the request. When the fenced JSON payload exceeds the safe URL budget, returns a compact
         * fallback URL and sets [GitHubIssueSubmission.payloadTooLargeForUrl] so the caller can
         * copy the fenced JSON to the clipboard before opening the issue page.
         */
        fun buildGitHubIssueSubmission(result: TrainingExportResult): GitHubIssueSubmission {
            val title = "Community Training Contribution (${result.exportedEventCount} events)"
            val summaryHeader = buildString {
                appendLine("Opt-in anonymized AutoCat training contribution (zero device IDs, user IDs, timestamps, or personal renames).")
                appendLine()
                appendLine("- Canonical corrections: ${result.canonicalCorrectionCount}")
                appendLine("- Co-occurrence clusters: ${result.coOccurrenceClusterCount}")
                appendLine("- Sanitized folder names: ${result.sharedFolderNameCount}")
                appendLine("- Non-personal label renames: ${result.renameEventCount}")
            }
            val fencedJson = "```json\n${result.payloadJson}\n```"
            val fullBody = "$summaryHeader\n$fencedJson"
            val fullUrl = buildIssueUrl(title = title, body = fullBody)
            if (fullUrl.length <= MAX_GITHUB_ISSUE_URL_LENGTH) {
                return GitHubIssueSubmission(
                    url = fullUrl,
                    payloadTooLargeForUrl = false,
                    clipboardPayload = result.payloadJson,
                )
            }

            val compactBody = buildString {
                append(summaryHeader)
                appendLine()
                appendLine("<!-- Anonymized JSON payload copied to clipboard — paste it below -->")
                appendLine("```json")
                appendLine("PASTE_COPIED_JSON_HERE")
                append("```")
            }
            return GitHubIssueSubmission(
                url = buildIssueUrl(title = title, body = compactBody),
                payloadTooLargeForUrl = true,
                clipboardPayload = result.payloadJson,
            )
        }

        private fun buildIssueUrl(title: String, body: String): String {
            return Uri.parse(GITHUB_ISSUE_BASE_URL)
                .buildUpon()
                .appendQueryParameter("labels", GITHUB_ISSUE_LABEL)
                .appendQueryParameter("title", title)
                .appendQueryParameter("body", body)
                .build()
                .toString()
        }
    }
}

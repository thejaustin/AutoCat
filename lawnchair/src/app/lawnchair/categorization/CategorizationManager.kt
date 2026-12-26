package app.lawnchair.categorization

import android.content.Context
import app.lawnchair.categorization.learning.AdaptiveSuggestionEngine
import app.lawnchair.categorization.stages.BuiltInCategorizer
import app.lawnchair.categorization.stages.LLMCategorizer
import app.lawnchair.categorization.stages.MLCategorizer
import app.lawnchair.data.apps.AppMetadataProvider
import app.lawnchair.data.tab.TabDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

/**
 * Represents the current progress of categorization.
 *
 * @property isRunning Whether categorization is currently in progress
 * @property currentStage The current categorization stage (e.g., "Built-in", "LLM", "Complete")
 * @property processedCount Number of apps processed so far
 * @property totalCount Total number of apps to process
 * @property currentAppName Name of the app currently being processed (optional)
 * @property currentBatch Current batch being processed (for batch mode)
 * @property totalBatches Total number of batches (for batch mode)
 * @property batchSize Size of each batch (for batch mode)
 * @property currentProvider Name of the LLM provider currently being used
 * @property estimatedTimeMs Estimated time remaining in milliseconds
 */
data class CategorizationProgress(
    val isRunning: Boolean = false,
    val currentStage: String = "",
    val processedCount: Int = 0,
    val totalCount: Int = 0,
    val currentAppName: String? = null,
    val currentBatch: Int = 0,
    val totalBatches: Int = 0,
    val batchSize: Int = 0,
    val currentProvider: String? = null,
    val estimatedTimeMs: Long = 0,
) {
    val progressPercentage: Float
        get() = if (totalCount > 0) (processedCount.toFloat() / totalCount.toFloat()) else 0f

    val batchProgressText: String?
        get() = if (totalBatches > 0) "Batch $currentBatch/$totalBatches" else null
}

/**
 * Manages the app categorization pipeline.
 *
 * Coordinates categorization stages, database initialization, and
 * provides a clean interface for triggering categorization.
 *
 * Currently implements Stage 1 (Built-in categorizer).
 * Future: Rule-based, ML, and user override stages.
 */
class CategorizationManager(private val context: Context) {

    private val database by lazy { TabDatabase.getInstance(context) }
    private val categoryDao by lazy { database.categoryDao() }
    private val metadataProvider by lazy { AppMetadataProvider(context) }
    private val builtInCategorizer by lazy { BuiltInCategorizer(categoryDao) }
    private val llmCategorizerDelegate = lazy { LLMCategorizer(context, categoryDao) }
    private val llmCategorizer by llmCategorizerDelegate
    private val mlCategorizerDelegate = lazy { MLCategorizer(context, categoryDao) }
    private val mlCategorizer by mlCategorizerDelegate
    private val appProvider by lazy { AutoCatAppProvider.getInstance(context) }
    private val folderSyncService by lazy { CategoryFolderSyncService(context) }

    // Progress tracking
    private val _progress = MutableStateFlow(CategorizationProgress())
    val progress: StateFlow<CategorizationProgress> = _progress.asStateFlow()

    /**
     * Initializes categorization system on first run.
     *
     * - Ensures default categories exist
     * - Categorizes all installed apps using multi-stage pipeline:
     *   1. LLM categorizer (for custom categories - higher priority)
     *   2. Built-in categorizer (Android system categories - fallback)
     *
     * Safe to call multiple times (idempotent).
     */
    suspend fun initializeCategorization() = withContext(Dispatchers.IO) {
        try {
            // Ensure default tabs are initialized
            categoryDao.initializeDefaultCategoriesIfNeeded()

            // Get all installed apps
            val apps = metadataProvider.getInstalledApps()

            // Fetch all categories in one query to avoid N+1 problem
            val allCategories = categoryDao.getAllAppCategories().associateBy { it.packageName }
            val uncategorizedApps = apps.filter { app ->
                !allCategories.containsKey(app.packageName)
            }

            android.util.Log.d(
                TAG,
                "Initialization: ${apps.size} total apps, ${uncategorizedApps.size} uncategorized",
            )

            // Skip if all apps are already categorized
            if (uncategorizedApps.isEmpty()) {
                android.util.Log.d(TAG, "All apps already categorized, skipping initialization")
                return@withContext
            }

            // Stage 0: where the user keeps similar apps
            val learnedCount = mlCategorizer.categorizeLearned(uncategorizedApps)
            val categoriesAfterLearned = categoryDao.getAllAppCategories().associateBy { it.packageName }
            val notLearned = uncategorizedApps.filter { !categoriesAfterLearned.containsKey(it.packageName) }
            android.util.Log.d(TAG, "Stage 0 (Learned) complete: $learnedCount/${uncategorizedApps.size} apps categorized")

            // Stage 1: LLM categorizer for custom categories (PRIORITY)
            // Only run if custom categories exist
            val customCategories = categoryDao.getVisibleCustomCategories()
            val llmCount = if (customCategories.isNotEmpty() && notLearned.isNotEmpty()) {
                llmCategorizer.categorizeBatch(notLearned)
            } else {
                android.util.Log.d(TAG, "No custom categories or nothing left, skipping LLM categorization")
                0
            }

            android.util.Log.d(
                TAG,
                "Stage 1 (LLM) complete: $llmCount/${notLearned.size} apps categorized",
            )

            // Stage 2: On-device ML categorizer (Fallback)
            val categoriesAfterLLM = categoryDao.getAllAppCategories().associateBy { it.packageName }
            val stillUncategorized = notLearned.filter { app ->
                !categoriesAfterLLM.containsKey(app.packageName)
            }

            val mlCount = if (stillUncategorized.isNotEmpty()) {
                android.util.Log.d(
                    TAG,
                    "Starting Stage 2 (ML) for ${stillUncategorized.size} remaining uncategorized apps",
                )
                mlCategorizer.categorizeBatch(stillUncategorized)
            } else {
                0
            }

            android.util.Log.d(
                TAG,
                "Stage 2 (ML) complete: $mlCount/${stillUncategorized.size} apps categorized",
            )

            // Stage 3: Built-in categorizer for remaining apps (FALLBACK)
            val categoriesAfterML = categoryDao.getAllAppCategories().associateBy { it.packageName }
            val finalUncategorized = stillUncategorized.filter { app ->
                !categoriesAfterML.containsKey(app.packageName)
            }

            if (finalUncategorized.isNotEmpty()) {
                android.util.Log.d(
                    TAG,
                    "Starting Stage 3 (Built-in) for ${finalUncategorized.size} remaining uncategorized apps",
                )

                val builtInCount = builtInCategorizer.categorizeBatch(finalUncategorized)

                android.util.Log.d(
                    TAG,
                    "Stage 3 (Built-in) complete: $builtInCount/${finalUncategorized.size} apps categorized",
                )
            }

            android.util.Log.d(
                TAG,
                "All stages complete: ${categoryDao.getAllAppCategories().size}/${apps.size} apps categorized",
            )

            // Refresh cache after categorization
            appProvider.refreshCache()

            // Sync to folders if enabled
            if (folderSyncService.isSyncEnabled()) {
                android.util.Log.d(TAG, "Starting folder sync")

                // Fetch all categories in one query to avoid N+1 problem
                val allCategories = categoryDao.getAllAppCategories()
                val categorizations = allCategories.associate { it.packageName to it.tabName }

                // Sync categorizations to folders
                val syncResult = folderSyncService.syncCategoriesToFolders(categorizations)

                android.util.Log.d(TAG, "Folder sync complete: ${syncResult.message}")
            }
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Error during categorization", e)
        }
    }

    /**
     * Re-categorizes all apps (useful after installing/updating apps).
     *
     * Only re-categorizes apps that don't have user overrides.
     * Emits progress updates via the progress StateFlow.
     */
    suspend fun recategorizeAll() = withContext(Dispatchers.IO) {
        try {
            _progress.value = CategorizationProgress(
                isRunning = true,
                currentStage = "Preparing",
                processedCount = 0,
                totalCount = 0,
            )

            // Delete non-user-override categories
            categoryDao.deleteNonUserOverrides()

            // Get all installed apps
            val apps = metadataProvider.getInstalledApps()

            _progress.value = CategorizationProgress(
                isRunning = true,
                currentStage = "LLM",
                processedCount = 0,
                totalCount = apps.size,
            )

            // Stage 0: where the user keeps similar apps. Their own placements stay as they are.
            val placedByUser = categoryDao.getAllAppCategories().map { it.packageName }.toSet()
            val open = apps.filter { it.packageName !in placedByUser }
            val learnedCount = mlCategorizer.categorizeLearned(open)
            android.util.Log.d(TAG, "Stage 0 (Learned) complete: $learnedCount/${open.size} apps categorized")
            val categoriesAfterLearned = categoryDao.getAllAppCategories().associateBy { it.packageName }
            val notLearned = open.filter { !categoriesAfterLearned.containsKey(it.packageName) }

            // Stage 1: LLM categorizer for custom categories (PRIORITY)
            android.util.Log.d(
                TAG,
                "Starting Stage 1 (LLM) for ${notLearned.size} apps",
            )

            val llmCount = if (notLearned.isEmpty()) {
                0
            } else {
                llmCategorizer.categorizeBatch(notLearned) { progress ->
                    _progress.value = progress
                }
            }

            android.util.Log.d(
                TAG,
                "Stage 1 (LLM) complete: $llmCount/${notLearned.size} apps categorized",
            )

            // Get uncategorized apps for Stage 2 (ML on-device fallback)
            val categoriesAfterLLM = categoryDao.getAllAppCategories().associateBy { it.packageName }
            val uncategorizedAfterLLM = apps.filter { app ->
                !categoriesAfterLLM.containsKey(app.packageName)
            }

            val mlCount = if (uncategorizedAfterLLM.isNotEmpty()) {
                _progress.value = CategorizationProgress(
                    isRunning = true,
                    currentStage = "ML (On-device)",
                    processedCount = learnedCount + llmCount,
                    totalCount = apps.size,
                )
                android.util.Log.d(
                    TAG,
                    "Starting Stage 2 (ML) for ${uncategorizedAfterLLM.size} uncategorized apps",
                )
                mlCategorizer.categorizeBatch(uncategorizedAfterLLM)
            } else {
                0
            }

            android.util.Log.d(
                TAG,
                "Stage 2 (ML) complete: $mlCount/${uncategorizedAfterLLM.size} apps categorized",
            )

            // Get uncategorized apps for Stage 3 (Built-in stage fallback)
            val categoriesAfterML = categoryDao.getAllAppCategories().associateBy { it.packageName }
            val uncategorizedAfterML = uncategorizedAfterLLM.filter { app ->
                !categoriesAfterML.containsKey(app.packageName)
            }

            if (uncategorizedAfterML.isNotEmpty()) {
                _progress.value = CategorizationProgress(
                    isRunning = true,
                    currentStage = "Built-in",
                    processedCount = learnedCount + llmCount + mlCount,
                    totalCount = apps.size,
                )

                android.util.Log.d(
                    TAG,
                    "Starting Stage 3 (Built-in) for ${uncategorizedAfterML.size} uncategorized apps",
                )

                // Stage 3: Built-in categorizer as fallback
                val builtInCount = builtInCategorizer.categorizeBatch(uncategorizedAfterML)

                android.util.Log.d(
                    TAG,
                    "Stage 3 (Built-in) complete: $builtInCount/${uncategorizedAfterML.size} apps categorized",
                )
            }

            android.util.Log.d(
                TAG,
                "All stages complete: ${categoryDao.getAllAppCategories().size}/${apps.size} apps categorized",
            )

            // Refresh cache after categorization
            appProvider.refreshCache()

            // Sync to folders if enabled
            if (folderSyncService.isSyncEnabled()) {
                _progress.value = CategorizationProgress(
                    isRunning = true,
                    currentStage = "Syncing folders",
                    processedCount = apps.size,
                    totalCount = apps.size,
                )

                android.util.Log.d(TAG, "Starting folder sync")

                val allCategories = categoryDao.getAllAppCategories()
                val categorizations = allCategories.associate { it.packageName to it.tabName }

                // Sync categorizations to folders
                val syncResult = folderSyncService.syncCategoriesToFolders(categorizations)

                android.util.Log.d(TAG, "Folder sync complete: ${syncResult.message}")
            }

            // Mark as complete
            _progress.value = CategorizationProgress(
                isRunning = false,
                currentStage = "Complete",
                processedCount = apps.size,
                totalCount = apps.size,
            )
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Error during re-categorization", e)
            _progress.value = CategorizationProgress(
                isRunning = false,
                currentStage = "Error: ${e.message}",
                processedCount = 0,
                totalCount = 0,
            )
        } finally {
            // Ensure running state is cleared even if unexpected error
            if (_progress.value.isRunning) {
                _progress.value = _progress.value.copy(isRunning = false)
            }
        }
    }

    /**
     * Categorizes a single newly installed app.
     *
     * On-device first (learned habits, then rules), then the declared category, then the LLM.
     *
     * @param packageName The package name of the new app
     */
    suspend fun categorizeNewApp(packageName: String) = withContext(Dispatchers.IO) {
        try {
            val appInfo = metadataProvider.getAppInfo(packageName) ?: return@withContext

            // What the user does with similar apps and what the app is known for come first, then
            // the category it declares, and the LLM only when nothing on the phone knows.
            val stage = when {
                mlCategorizer.categorize(appInfo) -> "on-device"
                builtInCategorizer.categorize(appInfo) -> "built-in"
                llmCategorizer.categorize(appInfo) -> "LLM"
                else -> null
            }
            if (stage != null) {
                android.util.Log.d(TAG, "Categorized new app ($stage): $packageName")
                appProvider.updateCacheForApp(packageName, categoryDao.getAppCategory(packageName)?.tabName)
            } else {
                android.util.Log.d(TAG, "Could not categorize new app: $packageName")
            }

            // Record pending adaptive suggestion when cadence == ON_INSTALL (non-intrusive, background only)
            AdaptiveSuggestionEngine.onPackageInstalled(context, packageName)
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Error categorizing app: $packageName", e)
        }
    }

    /**
     * Releases native resources held by the pipeline stages (the TFLite interpreter).
     * Call when the owner is torn down; stages that were never created are not instantiated.
     */
    fun close() {
        if (mlCategorizerDelegate.isInitialized()) mlCategorizer.close()
    }

    /**
     * Resets all circuit breakers for LLM providers.
     * Safe to call from any thread: a categorizer that was never created has nothing to reset,
     * and creating it here would open the Room database on the caller's thread.
     */
    fun resetCircuitBreakers() {
        if (llmCategorizerDelegate.isInitialized()) llmCategorizer.resetCircuitBreakers()
    }

    /**
     * Returns the packages assigned to [tabName], or to the "Other" tab when it is null.
     */
    suspend fun getPackagesInTab(tabName: String?): List<String> = withContext(Dispatchers.IO) {
        categoryDao.getAppsByTab(tabName ?: "Other").map { it.packageName }
    }

    companion object {
        private const val TAG = "CategorizationManager"

        @Volatile
        private var instance: CategorizationManager? = null

        /**
         * Gets singleton instance of CategorizationManager.
         */
        fun getInstance(context: Context): CategorizationManager {
            return instance ?: synchronized(this) {
                instance ?: CategorizationManager(context.applicationContext).also {
                    instance = it
                }
            }
        }
    }
}

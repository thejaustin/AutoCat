package app.lawnchair.categorization.learning

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.util.Log
import app.lawnchair.categorization.AccuracyTracker
import app.lawnchair.data.tab.TabDao
import app.lawnchair.data.tab.TabDatabase
import app.lawnchair.data.tab.UserOrganizationDao
import app.lawnchair.data.tab.entities.AppTab
import app.lawnchair.data.tab.entities.UserOrganizationEvent
import app.lawnchair.preferences.PreferenceManager
import kotlin.math.exp
import kotlin.math.ln
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Learns locally per-user from manual category overrides and icon-to-folder moves.
 *
 * Differentiates:
 * - **Canonical corrections** (user moved an app into another implemented AutoCat category):
 *   updates `AppTab` as a user override, records model accuracy feedback in [AccuracyTracker],
 *   and logs a [UserOrganizationEvent.TYPE_CANONICAL_CORRECTION] event.
 * - **Custom organizations** (user moved an app into a personal folder outside the implemented
 *   taxonomy, e.g. "Gym" or "Work"): preserves user ownership without unfairly penalizing model
 *   accuracy, and logs a [UserOrganizationEvent.TYPE_CUSTOM_ORGANIZATION] event.
 *
 * Feeds learned patterns into BOTH:
 * 1. LLM prompts across all cloud and local providers ([generateLLMHintText])
 * 2. Offline on-device ML classification ([predictLocally])
 */
class UserCorrectionLearner(
    private val context: Context,
    private val categoryDao: TabDao,
) {
    private val organizationDao: UserOrganizationDao by lazy {
        TabDatabase.getInstance(context).userOrganizationDao()
    }

    /**
     * Records a user-initiated folder move or category reassignment, distinguishing canonical
     * category corrections from custom personal folder organizations.
     */
    suspend fun recordFolderMove(
        packageName: String,
        targetFolder: String,
        surface: String,
        appNameOverride: String? = null,
        skipAccuracyTracker: Boolean = false,
    ) = withContext(Dispatchers.IO) {
        val cleanTarget = targetFolder.trim()
        if (packageName.isBlank() || cleanTarget.isBlank()) return@withContext

        val prefs = PreferenceManager.getInstance(context)
        if (!prefs.autoCatLearnFromFolderMoves.get()) return@withContext

        try {
            val currentTab = categoryDao.getAppCategory(packageName)
            val implementedCategory = currentTab?.tabName

            // Skip no-op moves where the app is already in that exact category/folder
            if (implementedCategory != null && implementedCategory.equals(cleanTarget, ignoreCase = true)) {
                return@withContext
            }

            val allCustomTabs = categoryDao.getAllCustomCategories()
            val matchingCanonicalTab = allCustomTabs.firstOrNull {
                it.name.equals(cleanTarget, ignoreCase = true)
            }

            val isCanonical = matchingCanonicalTab != null
            val resolvedTarget = matchingCanonicalTab?.name ?: cleanTarget
            val organizationType = if (isCanonical) {
                UserOrganizationEvent.TYPE_CANONICAL_CORRECTION
            } else {
                UserOrganizationEvent.TYPE_CUSTOM_ORGANIZATION
            }

            val (resolvedAppName, androidCategory) = resolveAppMetadata(packageName, appNameOverride)

            // Only penalize LLM accuracy when the user moved the app to a different canonical category
            if (isCanonical && !skipAccuracyTracker && currentTab != null &&
                currentTab.provider != null && currentTab.model != null
            ) {
                AccuracyTracker(context).recordUserCorrection(
                    packageName = packageName,
                    oldCategory = currentTab.tabName,
                    newCategory = resolvedTarget,
                )
            }

            // Persist the move event for local personalization & optional opt-in training export
            organizationDao.insert(
                UserOrganizationEvent(
                    packageName = packageName,
                    appName = resolvedAppName,
                    androidCategory = androidCategory,
                    implementedCategory = implementedCategory,
                    implementedSource = currentTab?.source,
                    implementedProvider = currentTab?.provider,
                    implementedModel = currentTab?.model,
                    targetFolder = resolvedTarget,
                    surface = surface,
                    organizationType = organizationType,
                ),
            )

            // Protect the app from being overwritten on future re-categorization when moved to a canonical tab
            if (isCanonical && surface != UserOrganizationEvent.SURFACE_SETTINGS_OVERRIDE) {
                val updated = (
                    currentTab?.copy(
                        tabName = resolvedTarget,
                        source = AppTab.SOURCE_USER,
                        isUserOverride = true,
                        confidence = 1.0f,
                        lastUpdated = System.currentTimeMillis(),
                    ) ?: AppTab(
                        packageName = packageName,
                        tabName = resolvedTarget,
                        confidence = 1.0f,
                        source = AppTab.SOURCE_USER,
                        isUserOverride = true,
                    )
                    )
                categoryDao.insertAppCategory(updated)
            }

            Log.i(
                TAG,
                "Learned $organizationType ($surface): $resolvedAppName ($packageName) " +
                    "[${implementedCategory ?: "unassigned"} -> $resolvedTarget]",
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to record folder move for $packageName -> $cleanTarget", e)
        }
    }

    /**
     * Analyzes user corrections and returns package-prefix categorization hints.
     */
    suspend fun getCategoryHints(): Map<String, CategoryHint> = withContext(Dispatchers.IO) {
        val userOverrides = categoryDao.getUserOverriddenApps()
        if (userOverrides.isEmpty()) return@withContext emptyMap()

        val packagePrefixPatterns = mutableMapOf<String, MutableList<String>>()
        userOverrides.forEach { override ->
            val packagePrefix = extractPackagePrefix(override.packageName)
            packagePrefixPatterns
                .getOrPut(packagePrefix) { mutableListOf() }
                .add(override.tabName)
        }

        val hints = mutableMapOf<String, CategoryHint>()
        packagePrefixPatterns.forEach { (prefix, categories) ->
            if (categories.size >= MIN_SAMPLES_FOR_HINT) {
                val mostCommon = categories.groupingBy { it }.eachCount().maxByOrNull { it.value }
                if (mostCommon != null) {
                    val confidence = mostCommon.value.toFloat() / categories.size
                    if (confidence >= MIN_CONFIDENCE_FOR_HINT) {
                        hints[prefix] = CategoryHint(
                            pattern = "$prefix.*",
                            tabName = mostCommon.key,
                            confidence = confidence,
                            sampleCount = categories.size,
                        )
                    }
                }
            }
        }
        hints
    }

    /**
     * Generates a concise natural-language prompt supplement combining:
     * 1. Custom personal folder exemplars (user-created folders diverging from standard taxonomy)
     * 2. Recent manual category move corrections
     * 3. Learned package-prefix preferences
     */
    suspend fun generateLLMHintText(): String = withContext(Dispatchers.IO) {
        val sections = mutableListOf<String>()

        // 1. Custom personal folder exemplars
        val customEvents = runCatching {
            organizationDao.getEventsByType(UserOrganizationEvent.TYPE_CUSTOM_ORGANIZATION)
        }.getOrDefault(emptyList())

        if (customEvents.isNotEmpty()) {
            val folderLines = customEvents
                .groupBy { it.targetFolder }
                .entries
                .sortedByDescending { it.value.size }
                .take(MAX_CUSTOM_FOLDERS_IN_PROMPT)
                .map { (folder, events) ->
                    val examples = events
                        .distinctBy { it.packageName }
                        .take(MAX_EXEMPLARS_PER_FOLDER)
                        .joinToString(", ") { "${it.appName} (${it.packageName})" }
                    "- Folder \"$folder\" contains: $examples"
                }
            if (folderLines.isNotEmpty()) {
                sections += "User's custom folder organizations (respect these personal groupings):\n" +
                    folderLines.joinToString("\n")
            }
        }

        // 2. Recent canonical move corrections
        val moveEvents = runCatching {
            organizationDao.getEventsByType(UserOrganizationEvent.TYPE_CANONICAL_CORRECTION)
        }.getOrDefault(emptyList())

        if (moveEvents.isNotEmpty()) {
            val moveLines = moveEvents
                .distinctBy { it.packageName }
                .take(MAX_RECENT_MOVES_IN_PROMPT)
                .map { ev ->
                    val from = ev.implementedCategory ?: "Unassigned"
                    "- Moved ${ev.appName} (${ev.packageName}) from $from -> ${ev.targetFolder}"
                }
            if (moveLines.isNotEmpty()) {
                sections += "Recent user category moves:\n" + moveLines.joinToString("\n")
            }
        }

        // 3. Learned vendor prefix patterns
        val hints = getCategoryHints()
        if (hints.isNotEmpty()) {
            val hintLines = hints.values
                .sortedByDescending { it.confidence }
                .take(MAX_HINTS_IN_PROMPT)
                .map { hint ->
                    val confidencePercent = (hint.confidence * 100).toInt()
                    "- Apps from ${hint.pattern.removeSuffix(".*")} tend to be in " +
                        "${hint.tabName} ($confidencePercent% confidence, ${hint.sampleCount} samples)"
                }
            if (hintLines.isNotEmpty()) {
                sections += "Based on previous user corrections:\n" + hintLines.joinToString("\n")
            }
        }

        sections.joinToString("\n\n")
    }

    /**
     * Checks if a specific app should be biased toward a category based on learned patterns.
     */
    suspend fun getHintForPackage(packageName: String): CategoryHint? = withContext(Dispatchers.IO) {
        // Exact previous folder move match takes priority
        val exactEvent = runCatching { organizationDao.getLatestForPackage(packageName) }.getOrNull()
        if (exactEvent != null) {
            return@withContext CategoryHint(
                pattern = packageName,
                tabName = exactEvent.targetFolder,
                confidence = 0.95f,
                sampleCount = 1,
            )
        }

        val hints = getCategoryHints()
        val prefix = extractPackagePrefix(packageName)
        hints[prefix]?.takeIf { it.confidence >= MIN_CONFIDENCE_FOR_OVERRIDE }
    }

    /**
     * Lightweight on-device personal Naive Bayes classifier trained instantaneously from the
     * user's own folder moves and overrides. Handles custom folders 100% offline with zero GPU.
     */
    suspend fun predictLocally(
        appName: String,
        packageName: String,
        availableTabs: List<String>,
        androidCategory: Int = -1,
    ): PersonalPrediction? = withContext(Dispatchers.IO) {
        if (availableTabs.isEmpty()) return@withContext null

        val availableLookup = availableTabs.associateBy { it.lowercase() }
        val events = runCatching { organizationDao.getAllEvents() }.getOrDefault(emptyList())
        val overrides = runCatching { categoryDao.getUserOverriddenApps() }.getOrDefault(emptyList())

        // Exact package recall first
        val exactMove = events.firstOrNull { it.packageName == packageName }
        if (exactMove != null) {
            availableLookup[exactMove.targetFolder.lowercase()]?.let { matchedTab ->
                return@withContext PersonalPrediction(
                    tabName = matchedTab,
                    confidence = 0.95f,
                    reason = "Matches your previous placement in \"$matchedTab\"",
                )
            }
        }

        // Build per-folder feature counts from events + user overrides (deduplicated by package)
        data class TrainingSample(
            val packageName: String,
            val appName: String,
            val androidCategory: Int,
            val targetTab: String,
        )

        val samplesByPkg = LinkedHashMap<String, TrainingSample>()
        for (ev in events) {
            val matchedTab = availableLookup[ev.targetFolder.lowercase()] ?: continue
            samplesByPkg.putIfAbsent(
                ev.packageName,
                TrainingSample(ev.packageName, ev.appName, ev.androidCategory, matchedTab),
            )
        }
        for (ov in overrides) {
            val matchedTab = availableLookup[ov.tabName.lowercase()] ?: continue
            samplesByPkg.putIfAbsent(
                ov.packageName,
                TrainingSample(ov.packageName, ov.packageName.substringAfterLast('.'), -1, matchedTab),
            )
        }

        val samples = samplesByPkg.values.toList()
        if (samples.size < MIN_PERSONAL_ML_SAMPLES) return@withContext null

        val classDocs = samples.groupBy { it.targetTab }
        if (classDocs.size < 2 && samples.size < 3) return@withContext null

        val vocab = mutableSetOf<String>()
        val classTokenCounts = mutableMapOf<String, MutableMap<String, Int>>()
        val classTotalTokens = mutableMapOf<String, Int>()

        for ((tab, docs) in classDocs) {
            val counts = mutableMapOf<String, Int>()
            var totalTokens = 0
            for (doc in docs) {
                val feats = extractFeatures(doc.appName, doc.packageName, doc.androidCategory)
                for (f in feats) {
                    vocab += f
                    counts[f] = (counts[f] ?: 0) + 1
                    totalTokens++
                }
            }
            classTokenCounts[tab] = counts
            classTotalTokens[tab] = totalTokens
        }

        val queryFeatures = extractFeatures(appName, packageName, androidCategory)
        val matchedFeatures = queryFeatures.filter { it in vocab }
        if (matchedFeatures.isEmpty()) return@withContext null

        val vocabSize = vocab.size.coerceAtLeast(1)
        val totalDocs = samples.size.toDouble()

        val logScores = classDocs.mapValues { (tab, docs) ->
            var score = ln(docs.size.toDouble() / totalDocs)
            val counts = classTokenCounts[tab] ?: emptyMap()
            val denom = (classTotalTokens[tab] ?: 0) + vocabSize
            for (feat in matchedFeatures) {
                val weight = if (feat.startsWith("prefix:") || feat.startsWith("acat:")) 2.0 else 1.0
                score += weight * ln(((counts[feat] ?: 0) + 1.0) / denom)
            }
            score
        }

        val maxLog = logScores.values.maxOrNull() ?: return@withContext null
        val expScores = logScores.mapValues { exp(it.value - maxLog) }
        val sumExp = expScores.values.sum().coerceAtLeast(1e-9)
        val sorted = expScores.entries
            .map { it.key to (it.value / sumExp).toFloat() }
            .sortedByDescending { it.second }

        val top = sorted.firstOrNull() ?: return@withContext null
        val runnerUpProb = sorted.getOrNull(1)?.second ?: 0f

        if (top.second >= MIN_PERSONAL_ML_CONFIDENCE && (top.second - runnerUpProb) >= MIN_PERSONAL_ML_MARGIN) {
            return@withContext PersonalPrediction(
                tabName = top.first,
                confidence = top.second.coerceAtMost(0.92f),
                reason = "Learned locally from your custom organization (${matchedFeatures.size} matching signals)",
            )
        }
        null
    }

    /**
     * Analyzes categorization accuracy by comparing LLM results with user overrides.
     */
    suspend fun analyzeAccuracy(): AccuracyStats = withContext(Dispatchers.IO) {
        val userOverrides = categoryDao.getUserOverriddenApps()
        val allCategorizations = categoryDao.getAllAppCategories()
        val totalCategorizations = allCategorizations.size
        val totalOverrides = userOverrides.size
        val overrideRate = if (totalCategorizations > 0) {
            (totalOverrides.toFloat() / totalCategorizations) * 100
        } else {
            0f
        }

        val events = runCatching { organizationDao.getAllEvents() }.getOrDefault(emptyList())
        val overridesBySource = if (events.isNotEmpty()) {
            events.groupingBy { it.implementedSource ?: "unknown" }.eachCount()
        } else {
            mapOf("llm" to totalOverrides)
        }

        AccuracyStats(
            totalCategorizations = totalCategorizations,
            userOverrides = totalOverrides,
            overrideRate = overrideRate,
            overridesBySource = overridesBySource,
        )
    }

    private fun resolveAppMetadata(packageName: String, appNameOverride: String?): Pair<String, Int> {
        return runCatching {
            val pm = context.packageManager
            val appInfo = pm.getApplicationInfo(packageName, 0)
            val label = appNameOverride?.takeIf { it.isNotBlank() }
                ?: pm.getApplicationLabel(appInfo).toString()
            label to appInfo.category
        }.getOrElse {
            val fallbackName = appNameOverride?.takeIf { it.isNotBlank() }
                ?: packageName.substringAfterLast('.')
            fallbackName to ApplicationInfo.CATEGORY_UNDEFINED
        }
    }

    private fun extractFeatures(appName: String, packageName: String, androidCategory: Int): List<String> {
        val feats = mutableListOf<String>()
        feats += "prefix:${extractPackagePrefix(packageName)}"
        if (androidCategory >= 0) {
            feats += "acat:$androidCategory"
        }
        val tokens = (appName + " " + packageName)
            .lowercase()
            .split(Regex("[^a-z0-9]+"))
            .filter { it.length >= 3 && it !in STOP_TOKENS }
            .distinct()
        tokens.forEach { feats += "tok:$it" }
        return feats
    }

    private fun extractPackagePrefix(packageName: String): String {
        val parts = packageName.split(".")
        return when {
            parts.size >= 2 && parts[0] in listOf("com", "org", "net", "io", "dev", "app") ->
                "${parts[0]}.${parts[1]}"

            parts.isNotEmpty() -> parts[0]

            else -> packageName
        }
    }

    companion object {
        private const val TAG = "UserCorrectionLearner"

        private const val MIN_SAMPLES_FOR_HINT = 2
        private const val MIN_CONFIDENCE_FOR_HINT = 0.6f
        private const val MIN_CONFIDENCE_FOR_OVERRIDE = 0.85f
        private const val MAX_HINTS_IN_PROMPT = 5
        private const val MAX_CUSTOM_FOLDERS_IN_PROMPT = 5
        private const val MAX_EXEMPLARS_PER_FOLDER = 5
        private const val MAX_RECENT_MOVES_IN_PROMPT = 6

        private const val MIN_PERSONAL_ML_SAMPLES = 3
        private const val MIN_PERSONAL_ML_CONFIDENCE = 0.72f
        private const val MIN_PERSONAL_ML_MARGIN = 0.15f

        private val STOP_TOKENS = setOf(
            "com", "org", "net", "app", "android", "apps", "mobile", "free", "pro", "lite", "client",
        )

        private val backgroundScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        @Volatile
        private var instance: UserCorrectionLearner? = null

        fun getInstance(context: Context, categoryDao: TabDao): UserCorrectionLearner {
            return instance ?: synchronized(this) {
                instance ?: UserCorrectionLearner(context.applicationContext, categoryDao).also {
                    instance = it
                }
            }
        }

        /**
         * Java-friendly fire-and-forget entry point for Launcher3 home-screen folder drops.
         * Executes strictly on [Dispatchers.IO] without blocking UI drag-and-drop animations.
         */
        @JvmStatic
        fun recordHomeFolderDropAsync(
            context: Context?,
            packageName: String?,
            folderTitle: CharSequence?,
        ) {
            if (context == null || packageName.isNullOrBlank() || folderTitle.isNullOrBlank()) return
            val appCtx = context.applicationContext
            val target = folderTitle.toString().trim()
            if (target.isBlank()) return

            backgroundScope.launch {
                val dao = TabDatabase.getInstance(appCtx).categoryDao()
                getInstance(appCtx, dao).recordFolderMove(
                    packageName = packageName,
                    targetFolder = target,
                    surface = UserOrganizationEvent.SURFACE_HOME_FOLDER,
                )
            }
        }
    }
}

data class CategoryHint(
    val pattern: String,
    val tabName: String,
    val confidence: Float,
    val sampleCount: Int,
)

data class PersonalPrediction(
    val tabName: String,
    val confidence: Float,
    val reason: String,
)

data class AccuracyStats(
    val totalCategorizations: Int,
    val userOverrides: Int,
    val overrideRate: Float,
    val overridesBySource: Map<String, Int>,
)

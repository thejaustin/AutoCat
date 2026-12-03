package app.lawnchair.categorization

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherApps
import android.os.Build
import app.lawnchair.categorization.llm.AppBatchInfo
import app.lawnchair.categorization.llm.ClaudeProvider
import app.lawnchair.categorization.llm.GoogleAIProvider
import app.lawnchair.categorization.llm.LLMProvider
import app.lawnchair.categorization.llm.OpenAIProvider
import app.lawnchair.categorization.llm.PerplexityProvider
import app.lawnchair.categorization.llm.SuggestedFolder
import app.lawnchair.categorization.local.LiteRtLmProvider
import app.lawnchair.categorization.local.LocalEndpointProvider
import app.lawnchair.categorization.local.LocalModelStore
import app.lawnchair.data.Converters
import app.lawnchair.data.apps.AppMetadataProvider
import app.lawnchair.data.folder.service.FolderService
import app.lawnchair.data.tab.TabDatabase
import app.lawnchair.preferences.PreferenceManager
import com.android.launcher3.AppFilter
import com.android.launcher3.model.data.AppInfo
import com.android.launcher3.pm.UserCache
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Service for automatically sorting apps with tab assignments into folders.
 *
 * This is designed for apps that have tab metadata (e.g., from Smart Launcher import)
 * but aren't organized into folders yet. When GenAI folder naming is enabled, configured
 * LLM providers analyze these apps and suggest logical folder groupings within each tab,
 * falling back to deterministic grouping if all providers are unavailable or fail.
 *
 * Key behavior:
 * - Only processes apps with tab assignments (AppTab entries)
 * - Skips apps already in folders (respects manual organization)
 * - Honors local/cloud provider priority and GenAI folder naming preference
 * - Creates folders and assigns apps automatically
 */
class FolderAutoSortService(private val context: Context) {

    private val tabDatabase by lazy { TabDatabase.getInstance(context) }
    private val tabDao by lazy { tabDatabase.categoryDao() }
    private val folderService by lazy { FolderService.INSTANCE.get(context) }
    private val launcherApps by lazy { context.getSystemService(LauncherApps::class.java) }
    private val userCache by lazy { UserCache.INSTANCE.get(context) }
    private val appFilter by lazy { AppFilter(context) }
    private val converters = Converters()
    private val adaptiveSelector by lazy { AdaptiveModelSelector(context) }

    // LLM providers for folder suggestions (mirrors LLMCategorizer wiring)
    private val googleProvider by lazy { GoogleAIProvider(context) }
    private val providers by lazy {
        mapOf(
            "google_ai" to googleProvider,
            "claude" to ClaudeProvider(context),
            "openai" to OpenAIProvider(context),
            "perplexity" to PerplexityProvider(context),
        )
    }

    // Cached local providers, rebuilt only when model path or endpoint config changes
    private var onDeviceProvider: LiteRtLmProvider? = null
    private var endpointProvider: LocalEndpointProvider? = null
    private var endpointConfig: Pair<String, String>? = null

    /**
     * Providers in the order to try: local server and on-device model first when
     * "Local AI Engine" is on, then the preferred/auto-selected cloud provider,
     * then the remaining cloud providers as fallbacks.
     */
    @Synchronized
    private fun orderedProviders(preferredProviderId: String): List<LLMProvider> {
        val prefs = PreferenceManager.getInstance(context)
        val local = buildList {
            if (prefs.llmUseLocalModel.get()) {
                val endpointUrl = prefs.localEndpointUrl.get()
                if (prefs.localEndpointEnabled.get() && endpointUrl.isNotBlank()) {
                    val config = endpointUrl to prefs.localEndpointModelId.get()
                    val cached = endpointProvider?.takeIf { endpointConfig == config }
                    add(
                        cached ?: LocalEndpointProvider(context, config.first, config.second).also {
                            endpointProvider = it
                            endpointConfig = config
                        },
                    )
                }
                LocalModelStore.selectedModelPath(context)?.let { path ->
                    val provider = onDeviceProvider?.takeIf { it.modelPath == path }
                        ?: LiteRtLmProvider(context, path).also { onDeviceProvider = it }
                    add(provider)
                }
            }
        }
        val primary = providers[preferredProviderId]
            ?: providers.values.firstOrNull { it.name.equals(preferredProviderId, ignoreCase = true) }
            ?: googleProvider
        val fallbacks = providers.values.filter { it.name != primary.name }
        return local + primary + fallbacks
    }

    companion object {
        private const val TAG = "FolderAutoSortService"
        private const val MIN_FOLDER_SIZE = 2
        private const val DETERMINISTIC_CONFIDENCE = 0.7f

        private val STANDARD_PACKAGE_TLDS = setOf(
            "com",
            "org",
            "net",
            "io",
            "app",
            "me",
            "co",
            "de",
            "uk",
            "jp",
            "fr",
            "ch",
            "ca",
            "au",
            "in",
            "ru",
            "cn",
            "kr",
            "dev",
        )

        private val GENERIC_VENDOR_TOKENS = setOf(
            "android",
            "example",
            "app",
            "apps",
            "mobile",
            "client",
            "browser",
            "webapk",
            "free",
            "lite",
            "pro",
            "studio",
            "labs",
            "dev",
            "tech",
            "inc",
            "corp",
            "soft",
            "software",
            "media",
            "digital",
            "group",
            "global",
            "online",
            "official",
            "launcher",
            "system",
            "service",
            "services",
            "tool",
            "tools",
            "util",
            "utils",
        )

        @Volatile
        private var instance: FolderAutoSortService? = null

        fun getInstance(context: Context): FolderAutoSortService {
            return instance ?: synchronized(this) {
                instance ?: FolderAutoSortService(context.applicationContext).also {
                    instance = it
                }
            }
        }
    }

    /**
     * Detects apps that have tab assignments but aren't in any folder.
     *
     * @return Map of tab name to list of unsorted apps in that tab
     */
    suspend fun detectUnsortedApps(): Map<String, List<AppInfo>> = withContext(Dispatchers.IO) {
        try {
            // Get all apps with tab assignments
            val appsWithTabs = tabDao.getAllAppCategories()

            // Get all folder items to know which apps are already in folders
            val existingFolders = folderService.getAllFolders()
            val appsInFolders = mutableSetOf<String>()

            existingFolders.forEach { folder ->
                appsInFolders.addAll(folder.itemComponentKeys)
            }

            // Build map of all installed apps
            val allInstalledApps = launcherApps?.let { service ->
                userCache.userProfiles.flatMap { userHandle ->
                    service.getActivityList(null, userHandle)
                        .filter { appFilter.shouldShowApp(it.componentName) }
                        .map { AppInfo(context, it, userHandle) }
                }
            } ?: emptyList()

            val appsByPackage = allInstalledApps
                .groupBy { it.componentName?.packageName }
                .filterKeys { it != null }

            // Group unsorted apps by tab
            val unsortedByTab = mutableMapOf<String, MutableList<AppInfo>>()

            appsWithTabs.forEach { appTab ->
                // Get AppInfo for this package
                val appsForPackage = appsByPackage[appTab.packageName] ?: emptyList()

                appsForPackage.forEach { appInfo ->
                    val componentKey = converters.fromComponentKey(appInfo.toComponentKey())

                    // Check if app is NOT in any folder
                    if (componentKey != null && !appsInFolders.contains(componentKey)) {
                        val tabName = appTab.tabName
                        unsortedByTab.getOrPut(tabName) { mutableListOf() }.add(appInfo)
                    }
                }
            }

            android.util.Log.d(TAG, "Found ${unsortedByTab.values.sumOf { it.size }} unsorted apps across ${unsortedByTab.size} tab names")

            unsortedByTab
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Error detecting unsorted apps", e)
            emptyMap()
        }
    }

    /**
     * Suggests folder groupings for apps within a tab.
     *
     * When [PreferenceManager.autoCatGenAIFolderNaming] is enabled, tries all configured LLM
     * providers in priority order (local AI engine if enabled, then adaptive/preferred cloud
     * provider, then remaining cloud providers) and falls back to deterministic grouping if all
     * providers fail or return no usable suggestions.
     *
     * When [PreferenceManager.autoCatGenAIFolderNaming] is disabled, skips all LLM calls and
     * groups apps deterministically.
     *
     * @param tabName The tab name
     * @param apps List of apps to organize
     * @return List of suggested folders with package names
     */
    suspend fun suggestFolderGroupings(
        tabName: String,
        apps: List<AppInfo>,
    ): List<SuggestedFolder> = withContext(Dispatchers.IO) {
        if (apps.size < MIN_FOLDER_SIZE) {
            return@withContext emptyList()
        }

        val prefManager = PreferenceManager.getInstance(context)
        if (!prefManager.autoCatGenAIFolderNaming.get()) {
            android.util.Log.d(
                TAG,
                "GenAI folder naming disabled; using deterministic grouping for ${apps.size} apps in '$tabName' tab",
            )
            return@withContext suggestFoldersDeterministically(tabName, apps)
        }

        try {
            android.util.Log.d(TAG, "Suggesting folder groupings for ${apps.size} apps in '$tabName' tab")

            // Convert AppInfo to AppBatchInfo for LLM
            val appBatch = apps.mapNotNull { app ->
                app.componentName?.let { componentName ->
                    AppBatchInfo(
                        packageName = componentName.packageName,
                        appName = app.title?.toString()?.takeIf { it.isNotBlank() }
                            ?: componentName.packageName,
                        appDescription = null,
                    )
                }
            }.distinctBy { it.packageName }

            if (appBatch.size < MIN_FOLDER_SIZE) {
                return@withContext emptyList()
            }

            val validPackageNames = appBatch.map { it.packageName }.toSet()
            val preferredProviderId = adaptiveSelector.getBestProvider()
                ?: prefManager.llmProviderPreference.get()
            val candidateProviders = orderedProviders(preferredProviderId)

            for (provider in candidateProviders) {
                currentCoroutineContext().ensureActive()
                try {
                    if (!provider.isAvailable()) {
                        android.util.Log.d(TAG, "LLM provider ${provider.name} not available, trying next")
                        continue
                    }

                    val rawSuggestions = provider.suggestFolders(tabName, appBatch)
                    val assignedPackages = mutableSetOf<String>()
                    val usableSuggestions = rawSuggestions.mapNotNull { suggestion ->
                        val cleanName = suggestion.name.trim()
                        val filteredPackages = suggestion.packageNames
                            .filter { it in validPackageNames && it !in assignedPackages }
                            .distinct()
                        if (cleanName.isNotEmpty() && filteredPackages.size >= MIN_FOLDER_SIZE) {
                            assignedPackages.addAll(filteredPackages)
                            suggestion.copy(
                                name = cleanName,
                                packageNames = filteredPackages,
                            )
                        } else {
                            null
                        }
                    }

                    if (usableSuggestions.isNotEmpty()) {
                        android.util.Log.d(
                            TAG,
                            "Provider ${provider.name} suggested ${usableSuggestions.size} folders for '$tabName'",
                        )
                        return@withContext usableSuggestions
                    }

                    android.util.Log.w(
                        TAG,
                        "LLM provider ${provider.name} returned no usable folder suggestions for '$tabName', trying next",
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    android.util.Log.w(
                        TAG,
                        "LLM provider ${provider.name} failed suggesting folders for '$tabName': ${e.message}",
                        e,
                    )
                }
            }

            android.util.Log.w(
                TAG,
                "All LLM providers unavailable or failed for '$tabName'; falling back to deterministic grouping",
            )
            suggestFoldersDeterministically(tabName, apps)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            android.util.Log.e(TAG, "Error suggesting folder groupings for tab: $tabName", e)
            suggestFoldersDeterministically(tabName, apps)
        }
    }

    /**
     * Deterministically groups apps within a tab without invoking any LLM provider.
     *
     * Groups first by common publisher/vendor (for groups of 2+ apps), then by Android
     * system category (API 26+) when distinct from the tab name, and finally places any
     * remaining apps (2+) into a concise tab-based folder.
     */
    private fun suggestFoldersDeterministically(
        tabName: String,
        apps: List<AppInfo>,
    ): List<SuggestedFolder> {
        val safeTabName = tabName.trim().ifBlank { "General" }
        val distinctApps = apps
            .mapNotNull { app -> app.componentName?.packageName?.let { pkg -> pkg to app } }
            .distinctBy { it.first }
            .sortedBy { (pkg, app) -> app.title?.toString()?.lowercase() ?: pkg.lowercase() }

        if (distinctApps.size < MIN_FOLDER_SIZE) {
            return emptyList()
        }

        val suggestions = mutableListOf<SuggestedFolder>()
        val usedFolderNames = mutableSetOf<String>()
        val remaining = distinctApps.toMutableList()

        // Pass 1: Group by common publisher / vendor
        val vendorGroups = remaining
            .mapNotNull { entry -> extractVendorName(entry.first)?.let { vendor -> vendor to entry } }
            .groupBy({ it.first }, { it.second })
            .entries
            .filter { it.value.size >= MIN_FOLDER_SIZE }
            .sortedWith(compareByDescending<Map.Entry<String, List<Pair<String, AppInfo>>>> { it.value.size }.thenBy { it.key })

        for ((vendor, group) in vendorGroups) {
            val folderName = if (vendor.equals(safeTabName, ignoreCase = true)) {
                formatTabAppsFolderName(safeTabName)
            } else {
                vendor
            }
            if (usedFolderNames.add(folderName.lowercase())) {
                val packageNames = group.map { it.first }
                val packageSet = packageNames.toSet()
                suggestions.add(
                    SuggestedFolder(
                        name = folderName,
                        description = "Grouped by publisher ($vendor)",
                        packageNames = packageNames,
                        confidence = DETERMINISTIC_CONFIDENCE,
                    ),
                )
                remaining.removeAll { it.first in packageSet }
            }
        }

        // Pass 2: Group remaining apps by Android system category (API 26+)
        if (remaining.size >= MIN_FOLDER_SIZE && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val categoryGroups = remaining
                .mapNotNull { entry ->
                    resolveAndroidCategoryName(entry.first)
                        ?.takeIf { !it.equals(safeTabName, ignoreCase = true) }
                        ?.let { categoryName -> categoryName to entry }
                }
                .groupBy({ it.first }, { it.second })
                .entries
                .filter { it.value.size >= MIN_FOLDER_SIZE }
                .sortedWith(compareByDescending<Map.Entry<String, List<Pair<String, AppInfo>>>> { it.value.size }.thenBy { it.key })

            for ((categoryName, group) in categoryGroups) {
                if (usedFolderNames.add(categoryName.lowercase())) {
                    val packageNames = group.map { it.first }
                    val packageSet = packageNames.toSet()
                    suggestions.add(
                        SuggestedFolder(
                            name = categoryName,
                            description = "Grouped by Android category ($categoryName)",
                            packageNames = packageNames,
                            confidence = DETERMINISTIC_CONFIDENCE,
                        ),
                    )
                    remaining.removeAll { it.first in packageSet }
                }
            }
        }

        // Pass 3: Place any remaining 2+ apps into a concise tab folder
        if (remaining.size >= MIN_FOLDER_SIZE) {
            val fallbackName = when {
                suggestions.isEmpty() -> formatTabAppsFolderName(safeTabName)
                usedFolderNames.add("more ${safeTabName.lowercase()}") -> "More $safeTabName"
                else -> "Other $safeTabName"
            }
            suggestions.add(
                SuggestedFolder(
                    name = fallbackName,
                    description = "Apps grouped under '$safeTabName'",
                    packageNames = remaining.map { it.first },
                    confidence = DETERMINISTIC_CONFIDENCE,
                ),
            )
        }

        return suggestions
    }

    private fun formatTabAppsFolderName(tabName: String): String {
        return if (tabName.endsWith("apps", ignoreCase = true)) {
            tabName
        } else {
            "$tabName Apps"
        }
    }

    private fun extractVendorName(packageName: String): String? {
        val pkg = packageName.lowercase()
        return when {
            pkg.startsWith("com.google.") -> "Google"

            pkg.startsWith("com.microsoft.") -> "Microsoft"

            pkg.startsWith("com.samsung.") || pkg.startsWith("com.sec.") -> "Samsung"

            pkg.startsWith("com.amazon.") -> "Amazon"

            pkg.startsWith("com.adobe.") -> "Adobe"

            pkg.startsWith("com.facebook.") ||
                pkg.startsWith("com.instagram.") ||
                pkg.startsWith("com.whatsapp") ||
                pkg.startsWith("com.oculus.") -> "Meta"

            pkg.startsWith("org.mozilla.") -> "Mozilla"

            pkg.startsWith("com.apple.") -> "Apple"

            pkg.startsWith("com.sony.") -> "Sony"

            pkg.startsWith("com.xiaomi.") || pkg.startsWith("com.miui.") -> "Xiaomi"

            pkg.startsWith("com.oneplus.") -> "OnePlus"

            pkg.startsWith("me.proton.") || pkg.startsWith("ch.proton") -> "Proton"

            else -> {
                val segments = pkg.split('.')
                if (segments.size >= 3 && segments[0] in STANDARD_PACKAGE_TLDS) {
                    val candidate = segments[1]
                    if (candidate.length >= 3 && candidate !in GENERIC_VENDOR_TOKENS && candidate.all { it.isLetter() }) {
                        candidate.replaceFirstChar { it.uppercase() }
                    } else {
                        null
                    }
                } else {
                    null
                }
            }
        }
    }

    private fun resolveAndroidCategoryName(packageName: String): String? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return null
        return try {
            val appInfo = context.packageManager.getApplicationInfo(packageName, 0)
            val category = appInfo.category
            if (category == ApplicationInfo.CATEGORY_UNDEFINED) {
                null
            } else {
                AppMetadataProvider.getCategoryName(category)
            }
        } catch (e: Exception) {
            null
        }
    }

    /**
     * Auto-sorts all unsorted apps into folders.
     *
     * @return Number of folders created
     */
    suspend fun autoSortAll(): AutoSortResult = withContext(Dispatchers.IO) {
        val unsortedApps = detectUnsortedApps()
        var totalFoldersCreated = 0
        var totalAppsSorted = 0

        unsortedApps.forEach { (tabName, apps) ->
            if (apps.isNotEmpty()) {
                android.util.Log.d(TAG, "Processing ${apps.size} unsorted apps in '$tabName' tab")

                val suggestions = suggestFolderGroupings(tabName, apps)

                android.util.Log.d(TAG, "Got ${suggestions.size} folder suggestions for '$tabName' tab")

                suggestions.forEach { suggestion ->
                    try {
                        // Convert package names to AppInfo objects
                        val appInfos = getAppInfosFromPackageNames(suggestion.packageNames, apps)

                        if (appInfos.size >= 2) {
                            // Only create folder if we have at least 2 apps
                            createFolder(suggestion.name, appInfos)

                            totalFoldersCreated++
                            totalAppsSorted += appInfos.size

                            android.util.Log.d(
                                TAG,
                                "Created folder '${suggestion.name}' with ${appInfos.size} apps",
                            )
                        } else {
                            android.util.Log.w(
                                TAG,
                                "Skipping folder '${suggestion.name}' - only ${appInfos.size} apps found",
                            )
                        }
                    } catch (e: Exception) {
                        android.util.Log.e(TAG, "Error creating folder '${suggestion.name}'", e)
                    }
                }
            }
        }

        android.util.Log.d(
            TAG,
            "Auto-sort complete: $totalFoldersCreated folders created, $totalAppsSorted apps sorted",
        )

        AutoSortResult(
            foldersCreated = totalFoldersCreated,
            appsSorted = totalAppsSorted,
            tabsProcessed = unsortedApps.size,
        )
    }

    /**
     * Gets AppInfo objects from package names.
     */
    private fun getAppInfosFromPackageNames(
        packageNames: List<String>,
        availableApps: List<AppInfo>,
    ): List<AppInfo> {
        val appsByPackage = availableApps
            .filter { it.componentName != null }
            .groupBy { it.componentName!!.packageName }
        return packageNames.flatMap { appsByPackage[it] ?: emptyList() }
    }

    /**
     * Creates a folder with the given apps.
     */
    private suspend fun createFolder(
        folderName: String,
        apps: List<AppInfo>,
    ) {
        // Use 0 for the folder ID - Room will auto-generate a new ID
        folderService.updateFolderWithItems(
            folderInfoId = 0,
            title = folderName,
            appInfos = apps,
            icon = null,
        )
    }
}

/**
 * Result of auto-sort operation.
 */
data class AutoSortResult(
    val foldersCreated: Int,
    val appsSorted: Int,
    val tabsProcessed: Int,
)

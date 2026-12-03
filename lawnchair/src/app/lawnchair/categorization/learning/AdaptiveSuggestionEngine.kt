package app.lawnchair.categorization.learning

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.LauncherApps
import android.os.Process
import android.util.Log
import app.lawnchair.data.apps.AppInfo
import app.lawnchair.data.apps.AppMetadataProvider
import app.lawnchair.data.tab.TabDao
import app.lawnchair.data.tab.TabDatabase
import app.lawnchair.data.tab.entities.AppRenameEvent
import app.lawnchair.data.tab.entities.AppTab
import app.lawnchair.data.tab.entities.UserOrganizationEvent
import app.lawnchair.preferences.PreferenceManager
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Categories of organic adaptive suggestions surfaced by [AdaptiveSuggestionEngine].
 */
enum class SuggestionType {
    ABBREVIATE_LONG_LABEL,
    ORGANIZE_APP,
    FOLDER_GROUPING,
    ZEN_FOCUS_TIP,
    TRAINING_OPT_IN,
}

/**
 * Lightweight, actionable suggestion produced locally on-device.
 */
data class AdaptiveSuggestion(
    val id: String,
    val type: SuggestionType,
    val title: String,
    val description: String,
    val packageName: String? = null,
    val suggestedLabel: String? = null,
    val suggestedCategory: String? = null,
    val actionLabel: String,
)

/**
 * Organic, low-interruption local recommendation engine for AutoCat.
 *
 * Enforces:
 * - User-configurable [Cadence] (default [Cadence.ON_LAUNCH_OR_REBOOT]).
 * - Permanent per-suggestion-ID dismissal persisted in dedicated SharedPreferences.
 * - 3-day cooldown per [SuggestionType] and an in-memory session guard so AutoCat never spams.
 * - 100% on-device execution on [Dispatchers.IO] with fail-safe error handling.
 */
object AdaptiveSuggestionEngine {

    enum class Cadence {
        OFF,
        SETTINGS_ONLY,
        ON_LAUNCH_OR_REBOOT,
        ON_INSTALL,
    }

    const val PREFS_NAME = "autocat_adaptive_suggestions"
    const val ID_TRAINING_OPT_IN = "training_opt_in_prompt"

    private const val TAG = "AdaptiveSuggestionEngine"
    private const val KEY_CADENCE = "cadence"
    private const val KEY_DISMISSED_IDS = "dismissed_ids"
    private const val KEY_COOLDOWN_PREFIX = "cooldown_ms_"
    private const val KEY_LAST_LAUNCH_SURFACE_MS = "last_launch_surface_ms"

    private const val COOLDOWN_MS = 3L * 24L * 60L * 60L * 1000L
    private const val LONG_LABEL_CHAR_THRESHOLD = 14
    private const val LONG_LABEL_WORD_THRESHOLD = 3
    private const val SHORT_LABEL_SKIP_THRESHOLD = 12
    private const val MAX_SHORT_LABEL_TARGET = 14
    private const val MIN_APPS_FOR_FOLDER_GROUPING = 4
    private const val MIN_LOCAL_SIGNALS_FOR_TRAINING_OPT_IN = 5
    private const val MAX_ABBREVIATE_SUGGESTIONS = 3
    private const val MAX_ORGANIZE_SUGGESTIONS = 3
    private const val MAX_FOLDER_GROUP_SUGGESTIONS = 2

    private val MULTI_SPACE_REGEX = Regex("\\s+")
    private val SUBTITLE_SPLIT_REGEX = Regex("\\s*(?::|\\s[-–—|]\\s).*$")
    private val TRAILING_PARENS_REGEX = Regex("\\s*\\([^)]{1,24}\\)\\s*$")
    private val FILLER_PHRASES_REGEX = Regex(
        "(?i)\\b(?:for\\s+android|mobile|app|official|free|pro|edition|lite)\\b",
    )
    private val VENDOR_PREFIXES = listOf(
        "Google ",
        "Samsung ",
        "Microsoft ",
        "Amazon ",
        "Adobe ",
        "Meta ",
    )

    private val KEYWORD_CATEGORY_HINTS: Map<String, List<String>> = mapOf(
        "Games" to listOf("game", "play", "chess", "puzzle", "arcade", "clash", "craft", "casino"),
        "Social" to listOf("chat", "messenger", "social", "gram", "talk", "meet", "forum", "discord"),
        "Communication" to listOf("mail", "email", "sms", "phone", "dialer", "contacts", "call"),
        "Productivity" to listOf("notes", "docs", "sheet", "calendar", "task", "todo", "office", "pdf", "scan"),
        "Finance" to listOf("bank", "pay", "wallet", "credit", "invest", "stock", "crypto", "budget"),
        "Shopping" to listOf("shop", "store", "market", "deal", "cart", "delivery", "order"),
        "Entertainment" to listOf("music", "video", "stream", "tv", "radio", "podcast", "movie", "player"),
        "Navigation" to listOf("map", "maps", "gps", "transit", "uber", "lyft", "flight", "travel", "parking"),
        "Photography" to listOf("camera", "photo", "gallery", "editor", "filter", "collage"),
        "Health & Fitness" to listOf("health", "fitness", "workout", "run", "step", "sleep", "meditation", "diet"),
        "News" to listOf("news", "times", "post", "daily", "weather", "forecast", "reader"),
        "Tools" to listOf("authenticator", "vpn", "calculator", "clock", "files", "file", "cleaner", "terminal", "ssh", "password"),
    )

    private val shownTypesThisSession: MutableSet<SuggestionType> = ConcurrentHashMap.newKeySet()

    @Volatile
    private var launchSurfacedThisSession: Boolean = false

    private fun prefs(context: Context): SharedPreferences = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    // ─── Cadence & Dismissal Controls ───────────────────────────────────────

    fun getCadence(context: Context): Cadence {
        val raw = prefs(context).getString(KEY_CADENCE, Cadence.ON_LAUNCH_OR_REBOOT.name)
        return runCatching { Cadence.valueOf(raw ?: Cadence.ON_LAUNCH_OR_REBOOT.name) }
            .getOrDefault(Cadence.ON_LAUNCH_OR_REBOOT)
    }

    fun setCadence(context: Context, cadence: Cadence) {
        prefs(context).edit().putString(KEY_CADENCE, cadence.name).apply()
    }

    fun dismiss(context: Context, id: String) {
        if (id.isBlank()) return
        val sp = prefs(context)
        val updated = sp.getStringSet(KEY_DISMISSED_IDS, emptySet())?.toMutableSet() ?: mutableSetOf()
        updated.add(id)
        sp.edit().putStringSet(KEY_DISMISSED_IDS, updated).apply()
    }

    fun isDismissed(context: Context, id: String): Boolean {
        val dismissed = prefs(context).getStringSet(KEY_DISMISSED_IDS, emptySet()) ?: emptySet()
        return id in dismissed
    }

    fun resetDismissed(context: Context) {
        val sp = prefs(context)
        val editor = sp.edit()
            .remove(KEY_DISMISSED_IDS)
            .remove(KEY_LAST_LAUNCH_SURFACE_MS)
        SuggestionType.entries.forEach { type ->
            editor.remove(cooldownKey(type))
        }
        editor.apply()
        shownTypesThisSession.clear()
        launchSurfacedThisSession = false
    }

    fun isCoolingDown(context: Context, type: SuggestionType): Boolean {
        if (type in shownTypesThisSession) return true
        val lastShown = prefs(context).getLong(cooldownKey(type), 0L)
        if (lastShown <= 0L) return false
        return (System.currentTimeMillis() - lastShown) < COOLDOWN_MS
    }

    fun markShown(context: Context, type: SuggestionType) {
        shownTypesThisSession.add(type)
        prefs(context).edit().putLong(cooldownKey(type), System.currentTimeMillis()).apply()
    }

    fun markShown(context: Context, suggestion: AdaptiveSuggestion) {
        markShown(context, suggestion.type)
    }

    fun markLaunchSurfaced(context: Context, type: SuggestionType? = null) {
        launchSurfacedThisSession = true
        prefs(context).edit().putLong(KEY_LAST_LAUNCH_SURFACE_MS, System.currentTimeMillis()).apply()
        if (type != null) {
            markShown(context, type)
        }
    }

    private fun cooldownKey(type: SuggestionType): String = "$KEY_COOLDOWN_PREFIX${type.name.lowercase()}"

    // ─── Surface & Install Entry Points ─────────────────────────────────────

    /**
     * Returns true only when cadence allows launch surfacing ([Cadence.ON_LAUNCH_OR_REBOOT] or
     * [Cadence.ON_INSTALL]), session guard and launch cooldown have elapsed, and at least one
     * actionable pending suggestion exists.
     */
    suspend fun shouldSurfaceOnLaunch(context: Context): Boolean = withContext(Dispatchers.IO) {
        val cadence = getCadence(context)
        if (cadence != Cadence.ON_LAUNCH_OR_REBOOT && cadence != Cadence.ON_INSTALL) {
            return@withContext false
        }
        if (launchSurfacedThisSession) return@withContext false

        val lastLaunch = prefs(context).getLong(KEY_LAST_LAUNCH_SURFACE_MS, 0L)
        if (lastLaunch > 0L && (System.currentTimeMillis() - lastLaunch) < COOLDOWN_MS) {
            return@withContext false
        }

        runCatching {
            buildPendingSuggestions(context, respectCooldown = true).isNotEmpty()
        }.getOrDefault(false)
    }

    /**
     * Produces a single lightweight suggestion for a newly installed app ONLY when
     * `cadence == Cadence.ON_INSTALL`, not dismissed, and not cooling down. Otherwise returns
     * null so the app is queued silently for Settings or launch-time review.
     */
    suspend fun suggestOnAppInstall(
        context: Context,
        packageName: String,
    ): AdaptiveSuggestion? = withContext(Dispatchers.IO) {
        if (packageName.isBlank()) return@withContext null
        if (getCadence(context) != Cadence.ON_INSTALL) return@withContext null

        runCatching {
            val appCtx = context.applicationContext
            val appInfo = AppMetadataProvider(appCtx).getAppInfo(packageName) ?: return@withContext null
            val db = TabDatabase.getInstance(appCtx)
            val categoryDao = db.categoryDao()
            val availableTabs = categoryDao.getVisibleCustomCategories().map { it.name }
            val renameEvents = runCatching { db.appRenameDao().getAllEvents() }.getOrDefault(emptyList())

            val shortLabel = if (isLongLabel(appInfo.label)) {
                proposeShortLabel(appInfo.label, renameEvents)
            } else {
                null
            }

            val predictedCategory = predictCategoryForApp(
                context = appCtx,
                appInfo = appInfo,
                availableTabs = availableTabs,
                categoryDao = categoryDao,
            )

            val organizeId = "organize_${appInfo.packageName}"
            if (predictedCategory != null &&
                !isDismissed(appCtx, organizeId) &&
                !isCoolingDown(appCtx, SuggestionType.ORGANIZE_APP)
            ) {
                val renameNote = if (shortLabel != null) {
                    " You can also shorten its label to \"$shortLabel\"."
                } else {
                    ""
                }
                return@withContext AdaptiveSuggestion(
                    id = organizeId,
                    type = SuggestionType.ORGANIZE_APP,
                    title = "Place ${appInfo.label} in $predictedCategory?",
                    description = "New app looks like a fit for $predictedCategory.$renameNote",
                    packageName = appInfo.packageName,
                    suggestedLabel = shortLabel,
                    suggestedCategory = predictedCategory,
                    actionLabel = "Move to $predictedCategory",
                )
            }

            val abbrId = "abbr_${appInfo.packageName}"
            if (shortLabel != null &&
                !isDismissed(appCtx, abbrId) &&
                !isCoolingDown(appCtx, SuggestionType.ABBREVIATE_LONG_LABEL)
            ) {
                return@withContext AdaptiveSuggestion(
                    id = abbrId,
                    type = SuggestionType.ABBREVIATE_LONG_LABEL,
                    title = "Shorten \"${appInfo.label}\"?",
                    description = "Long label may wrap onto two rows. Rename to \"$shortLabel\"?",
                    packageName = appInfo.packageName,
                    suggestedLabel = shortLabel,
                    actionLabel = "Rename to $shortLabel",
                )
            }

            null
        }.onFailure { e ->
            Log.w(TAG, "suggestOnAppInstall failed for $packageName", e)
        }.getOrNull()
    }

    /**
     * Generates all currently relevant, non-dismissed local suggestions on [Dispatchers.IO].
     *
     * @param respectCooldown When true (default), skips suggestion categories currently within
     * their 3-day cooldown window or already shown this session. Pass false when rendering the
     * explicit Settings review list.
     */
    suspend fun buildPendingSuggestions(
        context: Context,
        respectCooldown: Boolean = true,
    ): List<AdaptiveSuggestion> = withContext(Dispatchers.IO) {
        if (getCadence(context) == Cadence.OFF) return@withContext emptyList()

        val appCtx = context.applicationContext
        val suggestions = mutableListOf<AdaptiveSuggestion>()

        runCatching {
            val db = TabDatabase.getInstance(appCtx)
            val categoryDao = db.categoryDao()
            val prefsManager = PreferenceManager.getInstance(appCtx)

            val launchableApps = loadLaunchableApps(appCtx)
            val renameEvents = runCatching { db.appRenameDao().getAllEvents() }.getOrDefault(emptyList())
            val orgEvents = runCatching { db.userOrganizationDao().getAllEvents() }.getOrDefault(emptyList())
            val allAppTabs = runCatching { categoryDao.getAllAppCategories() }.getOrDefault(emptyList())
            val availableTabs = runCatching {
                categoryDao.getVisibleCustomCategories().map { it.name }
            }.getOrDefault(emptyList())

            // 1. Long-label overflow detector
            if (!respectCooldown || !isCoolingDown(appCtx, SuggestionType.ABBREVIATE_LONG_LABEL)) {
                suggestions += buildLongLabelSuggestions(
                    context = appCtx,
                    launchableApps = launchableApps,
                    prefsManager = prefsManager,
                    renameEvents = renameEvents,
                )
            }

            // 2. Uncategorized / newly installed app organizer
            if (!respectCooldown || !isCoolingDown(appCtx, SuggestionType.ORGANIZE_APP)) {
                suggestions += buildUncategorizedSuggestions(
                    context = appCtx,
                    launchableApps = launchableApps,
                    allAppTabs = allAppTabs,
                    availableTabs = availableTabs,
                    categoryDao = categoryDao,
                )
            }

            // 3. Custom folder grouping suggestion
            if (!respectCooldown || !isCoolingDown(appCtx, SuggestionType.FOLDER_GROUPING)) {
                suggestions += buildFolderGroupingSuggestions(
                    context = appCtx,
                    launchableApps = launchableApps,
                    allAppTabs = allAppTabs,
                    orgEvents = orgEvents,
                )
            }

            // 4. Organic one-time opt-in training reminder
            if (!respectCooldown || !isCoolingDown(appCtx, SuggestionType.TRAINING_OPT_IN)) {
                buildTrainingOptInSuggestion(
                    context = appCtx,
                    prefsManager = prefsManager,
                    orgEventCount = orgEvents.size,
                    renameEventCount = renameEvents.size,
                )?.let { suggestions += it }
            }
        }.onFailure { e ->
            Log.w(TAG, "Failed to build pending adaptive suggestions", e)
        }

        suggestions
    }

    // ─── Individual Suggestion Generators ───────────────────────────────────

    private fun buildLongLabelSuggestions(
        context: Context,
        launchableApps: List<AppInfo>,
        prefsManager: PreferenceManager,
        renameEvents: List<AppRenameEvent>,
    ): List<AdaptiveSuggestion> {
        val renamedPackages = buildSet {
            runCatching {
                prefsManager.customAppName.get().keys.forEach { add(it.componentName.packageName) }
            }
            renameEvents.forEach { add(it.packageName) }
        }

        return launchableApps
            .asSequence()
            .filter { it.packageName !in renamedPackages }
            .filter { isLongLabel(it.label) }
            .sortedByDescending { it.label.length }
            .mapNotNull { app ->
                val id = "abbr_${app.packageName}"
                if (isDismissed(context, id)) return@mapNotNull null

                val proposed = proposeShortLabel(app.label, renameEvents) ?: return@mapNotNull null
                AdaptiveSuggestion(
                    id = id,
                    type = SuggestionType.ABBREVIATE_LONG_LABEL,
                    title = "Shorten \"${app.label}\"?",
                    description = "This label is ${app.label.length} characters and may wrap onto two rows. " +
                        "Rename it to \"$proposed\" for a cleaner grid?",
                    packageName = app.packageName,
                    suggestedLabel = proposed,
                    actionLabel = "Use \"$proposed\"",
                )
            }
            .take(MAX_ABBREVIATE_SUGGESTIONS)
            .toList()
    }

    private suspend fun buildUncategorizedSuggestions(
        context: Context,
        launchableApps: List<AppInfo>,
        allAppTabs: List<AppTab>,
        availableTabs: List<String>,
        categoryDao: TabDao,
    ): List<AdaptiveSuggestion> {
        if (availableTabs.isEmpty()) return emptyList()
        val tabByPkg = allAppTabs.associateBy { it.packageName }

        val candidates = launchableApps
            .filter { app ->
                val assigned = tabByPkg[app.packageName]
                assigned == null ||
                    (assigned.tabName.equals("Other", ignoreCase = true) && !assigned.isUserOverride)
            }
            .sortedByDescending { it.installedTime }

        val results = mutableListOf<AdaptiveSuggestion>()
        for (app in candidates) {
            if (results.size >= MAX_ORGANIZE_SUGGESTIONS) break
            val id = "organize_${app.packageName}"
            if (isDismissed(context, id)) continue

            val predicted = predictCategoryForApp(
                context = context,
                appInfo = app,
                availableTabs = availableTabs,
                categoryDao = categoryDao,
            ) ?: continue

            val currentLabel = tabByPkg[app.packageName]?.tabName
            val statusPhrase = if (currentLabel == null) {
                "isn't categorized yet"
            } else {
                "is currently in $currentLabel"
            }

            results += AdaptiveSuggestion(
                id = id,
                type = SuggestionType.ORGANIZE_APP,
                title = "Organize ${app.label}",
                description = "${app.label} $statusPhrase. Move it to $predicted?",
                packageName = app.packageName,
                suggestedCategory = predicted,
                actionLabel = "Move to $predicted",
            )
        }
        return results
    }

    private fun buildFolderGroupingSuggestions(
        context: Context,
        launchableApps: List<AppInfo>,
        allAppTabs: List<AppTab>,
        orgEvents: List<UserOrganizationEvent>,
    ): List<AdaptiveSuggestion> {
        val installedPackages = launchableApps.mapTo(HashSet()) { it.packageName }
        val customGroupedPackages = orgEvents
            .asSequence()
            .filter { it.organizationType == UserOrganizationEvent.TYPE_CUSTOM_ORGANIZATION }
            .map { it.packageName }
            .toSet()

        return allAppTabs
            .asSequence()
            .filter { !it.tabName.equals("Other", ignoreCase = true) }
            .filter { it.packageName in installedPackages && it.packageName !in customGroupedPackages }
            .groupBy { it.tabName }
            .entries
            .filter { it.value.size >= MIN_APPS_FOR_FOLDER_GROUPING }
            .sortedByDescending { it.value.size }
            .mapNotNull { (tabName, apps) ->
                val id = "folder_group_${tabName.lowercase().replace(' ', '_')}"
                if (isDismissed(context, id)) return@mapNotNull null

                AdaptiveSuggestion(
                    id = id,
                    type = SuggestionType.FOLDER_GROUPING,
                    title = "Group $tabName apps into a folder",
                    description = "You have ${apps.size} $tabName apps not yet in a folder. " +
                        "Grouping them can keep your drawer tidy.",
                    suggestedCategory = tabName,
                    actionLabel = "Review $tabName",
                )
            }
            .take(MAX_FOLDER_GROUP_SUGGESTIONS)
            .toList()
    }

    private fun buildTrainingOptInSuggestion(
        context: Context,
        prefsManager: PreferenceManager,
        orgEventCount: Int,
        renameEventCount: Int,
    ): AdaptiveSuggestion? {
        if (prefsManager.autoCatAllowModelTraining.get()) return null
        if (isDismissed(context, ID_TRAINING_OPT_IN)) return null

        val totalSignals = orgEventCount + renameEventCount
        if (totalSignals < MIN_LOCAL_SIGNALS_FOR_TRAINING_OPT_IN) return null

        return AdaptiveSuggestion(
            id = ID_TRAINING_OPT_IN,
            type = SuggestionType.TRAINING_OPT_IN,
            title = "Help improve AutoCat's built-in model?",
            description = "You've made $totalSignals local organization refinements. " +
                "You can optionally share anonymized corrections, folder names, or label renames " +
                "to improve categorization for other AutoCat users.",
            actionLabel = "Review sharing options",
        )
    }

    // ─── Local Classification & App Discovery Helpers ───────────────────────

    private suspend fun predictCategoryForApp(
        context: Context,
        appInfo: AppInfo,
        availableTabs: List<String>,
        categoryDao: TabDao,
    ): String? {
        val nonOtherTabs = availableTabs.filterNot { it.equals("Other", ignoreCase = true) }
        if (nonOtherTabs.isEmpty()) return null

        // 1. Personal on-device Naive Bayes learner
        val personal = runCatching {
            UserCorrectionLearner.getInstance(context, categoryDao).predictLocally(
                appName = appInfo.label,
                packageName = appInfo.packageName,
                availableTabs = nonOtherTabs,
                androidCategory = appInfo.category ?: -1,
            )
        }.getOrNull()
        if (personal != null) return personal.tabName

        val tabLookup = nonOtherTabs.associateBy { it.lowercase() }

        // 2. Android system category hint
        val systemCategory = AppMetadataProvider.getCategoryName(appInfo.category)
        if (systemCategory != null) {
            tabLookup[systemCategory.lowercase()]?.let { return it }
        }

        // 3. Lightweight keyword fallback (read-only, zero DB writes)
        val searchText = "${appInfo.label} ${appInfo.packageName}".lowercase()
        for ((categoryName, keywords) in KEYWORD_CATEGORY_HINTS) {
            val matchedTab = tabLookup[categoryName.lowercase()] ?: continue
            if (keywords.any { kw -> searchText.contains(kw) }) {
                return matchedTab
            }
        }
        return null
    }

    private fun loadLaunchableApps(context: Context): List<AppInfo> {
        val metadataProvider = AppMetadataProvider(context)
        val launcherApps = context.getSystemService(LauncherApps::class.java)
        if (launcherApps != null) {
            val activities = runCatching {
                launcherApps.getActivityList(null, Process.myUserHandle())
            }.getOrDefault(emptyList())

            if (activities.isNotEmpty()) {
                val seenPackages = HashSet<String>(activities.size)
                val apps = ArrayList<AppInfo>(activities.size)
                for (activity in activities) {
                    val pkg = activity.componentName.packageName
                    if (!seenPackages.add(pkg)) continue
                    val label = activity.label?.toString()?.trim().orEmpty()
                    val info = metadataProvider.getAppInfo(pkg)
                    if (info != null) {
                        apps += if (label.isNotEmpty()) info.copy(label = label) else info
                    } else if (label.isNotEmpty()) {
                        apps += AppInfo(
                            packageName = pkg,
                            label = label,
                            category = null,
                            installedTime = activity.firstInstallTime,
                        )
                    }
                }
                if (apps.isNotEmpty()) return apps
            }
        }
        return runCatching { metadataProvider.getInstalledApps() }.getOrDefault(emptyList())
    }

    // ─── Label Shortening Heuristics & Learned Pattern Reuse ────────────────

    private fun isLongLabel(label: String): Boolean {
        val trimmed = label.trim()
        if (trimmed.length >= LONG_LABEL_CHAR_THRESHOLD) return true
        val words = trimmed.split(MULTI_SPACE_REGEX).filter { it.isNotEmpty() }
        return words.size >= LONG_LABEL_WORD_THRESHOLD
    }

    private fun proposeShortLabel(
        originalLabel: String,
        renameEvents: List<AppRenameEvent>,
    ): String? {
        extractLearnedShortLabel(originalLabel, renameEvents)?.let { return it }
        return suggestShortLabel(originalLabel)
    }

    private fun extractLearnedShortLabel(
        originalLabel: String,
        renameEvents: List<AppRenameEvent>,
    ): String? {
        val trimmed = originalLabel.trim()
        val usableEvents = renameEvents.filter {
            it.reason != AppRenameEvent.REASON_PERSONAL &&
                it.customLabel.isNotBlank() &&
                it.customLabel.length < it.originalLabel.length
        }
        if (usableEvents.isEmpty()) return null

        // Exact label recall from a prior non-personal rename
        usableEvents.firstOrNull { it.originalLabel.equals(trimmed, ignoreCase = true) }?.let {
            return it.customLabel.trim()
        }

        // Reuse recurring stripped prefix (e.g., user renamed "Samsung Members" -> "Members")
        val learnedPrefixes = usableEvents.mapNotNull { ev ->
            val orig = ev.originalLabel.trim()
            val custom = ev.customLabel.trim()
            if (orig.endsWith(" $custom", ignoreCase = true)) {
                orig.substring(0, orig.length - custom.length).trim().takeIf { it.length >= 2 }
            } else {
                null
            }
        }.distinctBy { it.lowercase() }

        for (prefix in learnedPrefixes) {
            if (trimmed.startsWith("$prefix ", ignoreCase = true)) {
                val remainder = trimmed.substring(prefix.length).trim()
                if (remainder.length in 2 until trimmed.length) {
                    return remainder
                }
            }
        }

        // Reuse recurring stripped suffix (e.g., user renamed "Authenticator App" -> "Authenticator")
        val learnedSuffixes = usableEvents.mapNotNull { ev ->
            val orig = ev.originalLabel.trim()
            val custom = ev.customLabel.trim()
            if (orig.startsWith("$custom ", ignoreCase = true)) {
                orig.substring(custom.length).trim().takeIf { it.length >= 2 }
            } else {
                null
            }
        }.distinctBy { it.lowercase() }

        for (suffix in learnedSuffixes) {
            if (trimmed.endsWith(" $suffix", ignoreCase = true)) {
                val stem = trimmed.substring(0, trimmed.length - suffix.length).trim()
                if (stem.length in 2 until trimmed.length) {
                    return stem
                }
            }
        }

        return null
    }

    /**
     * Proposes a concise replacement label for long app names likely to wrap onto two lines.
     *
     * Strips subtitles after `:` or `-`, removes common filler words (`"for Android"`, `"Mobile"`,
     * `"App"`, `"Official"`, `"Free"`, `"Pro"`, `"Edition"`, `"Lite"`), and optionally drops
     * redundant vendor prefixes when still long. Returns null if [originalLabel] is already
     * concise (<= 12 chars) or no cleaner shorter label can be derived.
     */
    fun suggestShortLabel(originalLabel: String): String? {
        val trimmed = originalLabel.trim().replace(MULTI_SPACE_REGEX, " ")
        if (trimmed.length <= SHORT_LABEL_SKIP_THRESHOLD) return null

        var candidate = trimmed

        // 1. Trim subtitles after ":", " - ", " – ", " — ", or " | "
        val withoutSubtitle = candidate.replace(SUBTITLE_SPLIT_REGEX, "").trim()
        if (withoutSubtitle.length >= 2) {
            candidate = withoutSubtitle
        }

        // 2. Remove trailing parenthetical qualifiers like "(Beta)"
        val withoutParens = candidate.replace(TRAILING_PARENS_REGEX, "").trim()
        if (withoutParens.length >= 2) {
            candidate = withoutParens
        }

        // 3. Strip common filler words
        val withoutFillers = candidate
            .replace(FILLER_PHRASES_REGEX, " ")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim(' ', '-', ':', '|', ',', '–', '—')
        if (withoutFillers.length >= 2) {
            candidate = withoutFillers
        }

        // 4. Drop leading vendor prefix when still long (e.g. "Samsung Members" -> "Members")
        if (candidate.length > SHORT_LABEL_SKIP_THRESHOLD) {
            for (prefix in VENDOR_PREFIXES) {
                if (candidate.startsWith(prefix, ignoreCase = true)) {
                    val stripped = candidate.substring(prefix.length).trim()
                    if (stripped.length >= 3) {
                        candidate = stripped
                        break
                    }
                }
            }
        }

        // 5. If still overly long with 3+ words, try the first two words if they fit cleanly
        if (candidate.length > MAX_SHORT_LABEL_TARGET) {
            val words = candidate.split(' ').filter { it.isNotEmpty() }
            if (words.size >= 3) {
                val twoWords = "${words[0]} ${words[1]}"
                if (twoWords.length in 3..MAX_SHORT_LABEL_TARGET) {
                    candidate = twoWords
                }
            }
        }

        if (candidate.isBlank() ||
            candidate.length < 2 ||
            candidate.length >= trimmed.length ||
            candidate.equals(trimmed, ignoreCase = true)
        ) {
            return null
        }
        return candidate
    }
}

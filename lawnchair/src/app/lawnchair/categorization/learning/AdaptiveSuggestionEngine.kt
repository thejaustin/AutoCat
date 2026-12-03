package app.lawnchair.categorization.learning

import android.content.Context
import android.content.SharedPreferences
import android.content.pm.LauncherApps
import android.os.Process
import android.util.Log
import app.lawnchair.categorization.AutoCatAppProvider
import app.lawnchair.categorization.CategoryFolderSyncService
import app.lawnchair.data.apps.AppInfo
import app.lawnchair.data.apps.AppMetadataProvider
import app.lawnchair.data.tab.TabDao
import app.lawnchair.data.tab.TabDatabase
import app.lawnchair.data.tab.entities.AppRenameEvent
import app.lawnchair.data.tab.entities.AppTab
import app.lawnchair.data.tab.entities.UserOrganizationEvent
import app.lawnchair.preferences.PreferenceManager
import com.android.launcher3.LauncherAppState
import com.android.launcher3.util.ComponentKey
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
    val originalLabel: String? = null,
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
    private const val KEY_LAST_DIGEST_DISMISSED_MS = "last_digest_dismissed_ms"
    private const val KEY_LAST_INSTALL_SUGGESTION_MS = "last_install_suggestion_ms"
    private const val KEY_PENDING_INSTALL_PACKAGES = "pending_install_packages"

    private const val COOLDOWN_MS = 3L * 24L * 60L * 60L * 1000L
    private const val LONG_LABEL_CHAR_THRESHOLD = 14
    private const val LONG_LABEL_WORD_THRESHOLD = 3
    private const val SHORT_LABEL_SKIP_THRESHOLD = 12
    private const val MAX_SHORT_LABEL_TARGET = 14
    private const val MIN_PERSONAL_SUGGESTION_CONFIDENCE = 0.72f
    private const val MIN_APPS_FOR_FOLDER_GROUPING = 4
    private const val MIN_LOCAL_SIGNALS_FOR_TRAINING_OPT_IN = 5
    private const val MAX_ABBREVIATE_SUGGESTIONS = 3
    private const val MAX_ORGANIZE_SUGGESTIONS = 3
    private const val MAX_FOLDER_GROUP_SUGGESTIONS = 2

    private val MULTI_SPACE_REGEX = Regex("\\s+")
    private val CAMEL_CASE_BOUNDARY_REGEX = Regex("([a-z0-9])([A-Z])")
    private val TOKEN_SPLIT_REGEX = Regex("[^a-z0-9]+")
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

    // High-precision whole-token hints only (never raw substrings like "play" in "display" or "tv" in "activity").
    private val HIGH_PRECISION_TOKEN_HINTS: Map<String, Set<String>> = mapOf(
        "Games" to setOf("game", "games", "gaming", "chess", "puzzle", "arcade", "sudoku", "solitaire", "minecraft", "roblox", "fortnite", "pokemon", "casino"),
        "Social" to setOf("instagram", "facebook", "reddit", "tiktok", "snapchat", "pinterest", "mastodon", "threads", "discord", "social", "linkedin"),
        "Communication" to setOf("gmail", "outlook", "email", "messenger", "messages", "whatsapp", "telegram", "signal", "slack", "sms", "dialer", "contacts", "voicemail"),
        "Productivity" to setOf("notes", "notion", "trello", "evernote", "onenote", "calendar", "todo", "tasks", "docs", "sheets", "slides", "office", "pdf", "planner"),
        "Finance" to setOf("bank", "banking", "wallet", "paypal", "venmo", "cashapp", "coinbase", "robinhood", "crypto", "bitcoin", "budget", "investing", "finance"),
        "Shopping" to setOf("shopping", "amazon", "ebay", "etsy", "walmart", "target", "aliexpress", "instacart", "shopify", "cart"),
        "Entertainment" to setOf("spotify", "netflix", "hulu", "disney", "twitch", "youtube", "crunchyroll", "music", "podcast", "podcasts", "soundcloud", "audible", "radio"),
        "Navigation" to setOf("maps", "navigation", "waze", "uber", "lyft", "transit", "gps", "compass", "parking", "airline", "flights"),
        "Photography" to setOf("camera", "gallery", "lightroom", "snapseed", "vsco", "picsart", "photoshop", "collage"),
        "Health & Fitness" to setOf("health", "fitness", "workout", "strava", "fitbit", "meditation", "headspace", "calories", "yoga", "nutrition"),
        "News" to setOf("news", "weather", "forecast", "nytimes", "guardian", "flipboard", "feedly", "headlines"),
        "Tools" to setOf("authenticator", "vpn", "calculator", "terminal", "termux", "ssh", "password", "bitwarden", "keepass", "flashlight", "files", "benchmark"),
    )

    // High-precision multi-word phrases matched against normalized lowercase labels.
    private val HIGH_PRECISION_PHRASE_HINTS: Map<String, List<String>> = mapOf(
        "Tools" to listOf("file manager", "password manager", "qr scanner", "speed test", "unit converter", "disk usage"),
        "Photography" to listOf("photo editor", "image editor", "video editor"),
        "Entertainment" to listOf("music player", "video player", "media player", "live tv"),
        "Communication" to listOf("voice recorder"),
    )

    private val shownTypesThisSession: MutableSet<SuggestionType> = ConcurrentHashMap.newKeySet()

    @Volatile
    private var launchSurfacedThisSession: Boolean = false

    @Volatile
    private var digestDismissedThisSession: Boolean = false

    /**
     * Collapses embedded newlines, tabs, and repeated whitespace into single spaces.
     */
    fun normalizeLabel(rawLabel: String): String = rawLabel.replace(MULTI_SPACE_REGEX, " ").trim()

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
            .remove(KEY_LAST_DIGEST_DISMISSED_MS)
            .remove(KEY_LAST_INSTALL_SUGGESTION_MS)
            .remove(KEY_PENDING_INSTALL_PACKAGES)
        SuggestionType.entries.forEach { type ->
            editor.remove(cooldownKey(type))
        }
        editor.apply()
        shownTypesThisSession.clear()
        launchSurfacedThisSession = false
        digestDismissedThisSession = false
    }

    /**
     * Dismisses the Smart Categories adaptive-suggestions digest card for the cooldown window.
     */
    fun dismissDigest(context: Context) {
        digestDismissedThisSession = true
        prefs(context).edit()
            .putLong(KEY_LAST_DIGEST_DISMISSED_MS, System.currentTimeMillis())
            .remove(KEY_PENDING_INSTALL_PACKAGES)
            .apply()
    }

    private fun clearPendingInstallPackage(context: Context, packageName: String?) {
        if (packageName.isNullOrBlank()) return
        val sp = prefs(context)
        val existing = sp.getStringSet(KEY_PENDING_INSTALL_PACKAGES, null) ?: return
        if (packageName !in existing) return
        val updated = existing.toMutableSet().apply { remove(packageName) }
        sp.edit().putStringSet(KEY_PENDING_INSTALL_PACKAGES, updated).apply()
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
     * Returns true when the subtle Adaptive Suggestions Digest card should be shown inside
     * Smart Categories settings, honoring [Cadence] and the digest cooldown cleanly.
     */
    suspend fun shouldSurfaceDigest(context: Context): Boolean = withContext(Dispatchers.IO) {
        val cadence = getCadence(context)
        if (cadence == Cadence.OFF) return@withContext false

        val sp = prefs(context)
        val now = System.currentTimeMillis()
        val lastDismissedMs = sp.getLong(KEY_LAST_DIGEST_DISMISSED_MS, 0L)
        val cooldownElapsed = lastDismissedMs <= 0L || (now - lastDismissedMs) >= COOLDOWN_MS

        val hasFreshInstallSignal = if (cadence == Cadence.ON_INSTALL) {
            val lastInstallMs = sp.getLong(KEY_LAST_INSTALL_SUGGESTION_MS, 0L)
            val pendingPkgs = sp.getStringSet(KEY_PENDING_INSTALL_PACKAGES, emptySet()).orEmpty()
            pendingPkgs.isNotEmpty() && lastInstallMs > lastDismissedMs
        } else {
            false
        }

        if (!hasFreshInstallSignal && (digestDismissedThisSession || !cooldownElapsed)) {
            return@withContext false
        }

        runCatching {
            buildPendingSuggestions(context, respectCooldown = false).isNotEmpty()
        }.getOrDefault(false)
    }

    /**
     * Background hook invoked when a new package is installed. When [Cadence.ON_INSTALL] is active,
     * evaluates the newly installed app on [Dispatchers.IO] and records it for low-interruption
     * review in Settings (never opens an intrusive overlay over other apps).
     */
    suspend fun onPackageInstalled(
        context: Context,
        packageName: String,
    ): AdaptiveSuggestion? = withContext(Dispatchers.IO) {
        if (packageName.isBlank()) return@withContext null
        if (getCadence(context) != Cadence.ON_INSTALL) return@withContext null

        val suggestion = suggestOnAppInstall(context, packageName) ?: return@withContext null
        val sp = prefs(context)
        val updated = sp.getStringSet(KEY_PENDING_INSTALL_PACKAGES, emptySet())
            ?.toMutableSet() ?: mutableSetOf()
        updated.add(packageName)
        sp.edit()
            .putStringSet(KEY_PENDING_INSTALL_PACKAGES, updated)
            .putLong(KEY_LAST_INSTALL_SUGGESTION_MS, System.currentTimeMillis())
            .apply()
        digestDismissedThisSession = false
        Log.d(TAG, "Recorded pending adaptive suggestion for installed app $packageName: ${suggestion.id}")
        suggestion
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
            val rawInfo = AppMetadataProvider(appCtx).getAppInfo(packageName) ?: return@withContext null
            val cleanLabel = normalizeLabel(rawInfo.label)
            if (cleanLabel.isEmpty()) return@withContext null
            val appInfo = rawInfo.copy(label = cleanLabel)

            val db = TabDatabase.getInstance(appCtx)
            val categoryDao = db.categoryDao()
            val availableTabs = categoryDao.getVisibleCustomCategories().map { it.name }
            val existingTab = categoryDao.getAppCategory(packageName)
            val renameEvents = runCatching { db.appRenameDao().getAllEvents() }.getOrDefault(emptyList())

            val shortLabel = if (isLongLabel(cleanLabel)) {
                proposeShortLabel(cleanLabel, renameEvents)
            } else {
                null
            }

            val needsCategorization = existingTab == null ||
                (existingTab.tabName.equals("Other", ignoreCase = true) && !existingTab.isUserOverride)

            val predictedCategory = if (needsCategorization) {
                predictCategoryForApp(
                    context = appCtx,
                    appInfo = appInfo,
                    availableTabs = availableTabs,
                    categoryDao = categoryDao,
                )
            } else {
                null
            }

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
                    title = "Place $cleanLabel in $predictedCategory?",
                    description = "New app looks like a fit for $predictedCategory.$renameNote",
                    packageName = appInfo.packageName,
                    originalLabel = cleanLabel,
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
                    title = "Shorten \"$cleanLabel\"?",
                    description = "Long label may wrap onto two rows. Rename to \"$shortLabel\"?",
                    packageName = appInfo.packageName,
                    originalLabel = cleanLabel,
                    suggestedLabel = shortLabel,
                    actionLabel = "Rename to $shortLabel",
                )
            }

            null
        }.onFailure { e ->
            Log.w(TAG, "suggestOnAppInstall failed for $packageName", e)
        }.getOrNull()
    }

    // ─── One-Tap Suggestion Application ─────────────────────────────────────

    /**
     * Applies an [SuggestionType.ABBREVIATE_LONG_LABEL] suggestion by persisting the custom app
     * label via [PreferenceManager.customAppName], refreshing the launcher model icon cache,
     * recording an [AppRenameEvent] with [AppRenameEvent.REASON_OVERFLOW_WRAPS], and marking
     * the suggestion dismissed.
     */
    suspend fun applyShortLabel(
        context: Context,
        suggestion: AdaptiveSuggestion,
    ): Boolean = withContext(Dispatchers.IO) {
        val packageName = suggestion.packageName?.takeIf { it.isNotBlank() } ?: return@withContext false
        val shortLabel = suggestion.suggestedLabel?.let(::normalizeLabel)?.takeIf { it.isNotEmpty() }
            ?: return@withContext false

        runCatching {
            val appCtx = context.applicationContext
            val user = Process.myUserHandle()
            val launcherApps = appCtx.getSystemService(LauncherApps::class.java)
            val activities = runCatching {
                launcherApps?.getActivityList(packageName, user)
            }.getOrNull().orEmpty()

            val componentKeys = if (activities.isNotEmpty()) {
                activities.map { ComponentKey(it.componentName, it.user) }
            } else {
                val launchComponent = appCtx.packageManager
                    .getLaunchIntentForPackage(packageName)
                    ?.component
                if (launchComponent != null) listOf(ComponentKey(launchComponent, user)) else emptyList()
            }
            if (componentKeys.isEmpty()) return@withContext false

            val prefsManager = PreferenceManager.getInstance(appCtx)
            withContext(Dispatchers.Main) {
                componentKeys.forEach { key ->
                    prefsManager.customAppName[key] = shortLabel
                }
            }

            runCatching {
                val model = LauncherAppState.getInstance(appCtx).model
                componentKeys.forEach { key ->
                    model.onAppIconChanged(key.componentName.packageName, key.user)
                }
            }.onFailure { e ->
                Log.w(TAG, "Failed to notify launcher model after renaming $packageName", e)
            }

            val resolvedOriginal = suggestion.originalLabel?.let(::normalizeLabel)?.takeIf { it.isNotEmpty() }
                ?: activities.firstOrNull()?.label?.toString()?.let(::normalizeLabel)?.takeIf { it.isNotEmpty() }
                ?: AppMetadataProvider(appCtx).getAppInfo(packageName)?.label?.let(::normalizeLabel)?.takeIf { it.isNotEmpty() }
                ?: packageName

            runCatching {
                TabDatabase.getInstance(appCtx).appRenameDao().insert(
                    AppRenameEvent(
                        packageName = packageName,
                        originalLabel = resolvedOriginal,
                        customLabel = shortLabel,
                        originalLength = resolvedOriginal.length,
                        customLength = shortLabel.length,
                        reason = AppRenameEvent.REASON_OVERFLOW_WRAPS,
                    ),
                )
            }.onFailure { e ->
                Log.w(TAG, "Failed to record AppRenameEvent for $packageName", e)
            }

            dismiss(appCtx, suggestion.id)
            clearPendingInstallPackage(appCtx, packageName)
            true
        }.onFailure { e ->
            Log.e(TAG, "Failed to apply short label for $packageName", e)
        }.getOrDefault(false)
    }

    /**
     * Applies an [SuggestionType.ORGANIZE_APP] suggestion by updating the app's tab assignment in
     * [TabDatabase], logging a [UserOrganizationEvent] if learning is enabled, refreshing caches,
     * and marking the suggestion dismissed.
     */
    suspend fun applyOrganizeApp(
        context: Context,
        suggestion: AdaptiveSuggestion,
    ): Boolean = withContext(Dispatchers.IO) {
        val packageName = suggestion.packageName?.takeIf { it.isNotBlank() } ?: return@withContext false
        val targetCategory = suggestion.suggestedCategory?.trim()?.takeIf { it.isNotEmpty() }
            ?: return@withContext false

        runCatching {
            val appCtx = context.applicationContext
            val db = TabDatabase.getInstance(appCtx)
            val tabDao = db.categoryDao()
            val prefsManager = PreferenceManager.getInstance(appCtx)
            val existing = tabDao.getAppCategory(packageName)

            if (prefsManager.autoCatLearnFromFolderMoves.get()) {
                runCatching {
                    UserCorrectionLearner.getInstance(appCtx, tabDao).recordFolderMove(
                        packageName = packageName,
                        targetFolder = targetCategory,
                        surface = UserOrganizationEvent.SURFACE_SETTINGS_OVERRIDE,
                        appNameOverride = suggestion.originalLabel,
                    )
                }.onFailure { e ->
                    Log.w(TAG, "Failed to record organization event for $packageName", e)
                }
            }

            val updated = existing?.copy(
                tabName = targetCategory,
                isUserOverride = true,
                source = AppTab.SOURCE_USER,
                confidence = 1.0f,
                lastUpdated = System.currentTimeMillis(),
            ) ?: AppTab(
                packageName = packageName,
                tabName = targetCategory,
                confidence = 1.0f,
                source = AppTab.SOURCE_USER,
                isUserOverride = true,
            )
            tabDao.insertAppCategory(updated)

            runCatching {
                AutoCatAppProvider.getInstance(appCtx)
                    .updateCacheForApp(packageName, targetCategory, updated.subCategory)
            }

            runCatching {
                val syncService = CategoryFolderSyncService(appCtx)
                if (syncService.isSyncEnabled()) {
                    val map = tabDao.getAllAppCategories().associate { it.packageName to it.tabName }
                    syncService.syncCategoriesToFolders(map)
                }
            }

            dismiss(appCtx, suggestion.id)
            clearPendingInstallPackage(appCtx, packageName)
            true
        }.onFailure { e ->
            Log.e(TAG, "Failed to apply organize suggestion for $packageName -> $targetCategory", e)
        }.getOrDefault(false)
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

    private suspend fun buildLongLabelSuggestions(
        context: Context,
        launchableApps: List<AppInfo>,
        prefsManager: PreferenceManager,
        renameEvents: List<AppRenameEvent>,
    ): List<AdaptiveSuggestion> {
        val customNamedPackages = withContext(Dispatchers.Main) {
            runCatching {
                prefsManager.customAppName.get().keys.map { it.componentName.packageName }
            }.getOrDefault(emptyList())
        }
        val renamedPackages = buildSet {
            addAll(customNamedPackages)
            renameEvents.forEach { add(it.packageName) }
        }

        return launchableApps
            .asSequence()
            .filter { it.packageName !in renamedPackages }
            .map { app -> app to normalizeLabel(app.label) }
            .filter { (_, cleanLabel) -> cleanLabel.isNotEmpty() && isLongLabel(cleanLabel) }
            .sortedByDescending { (_, cleanLabel) -> cleanLabel.length }
            .mapNotNull { (app, cleanLabel) ->
                val id = "abbr_${app.packageName}"
                if (isDismissed(context, id)) return@mapNotNull null

                val proposed = proposeShortLabel(cleanLabel, renameEvents) ?: return@mapNotNull null
                AdaptiveSuggestion(
                    id = id,
                    type = SuggestionType.ABBREVIATE_LONG_LABEL,
                    title = "Shorten \"$cleanLabel\"?",
                    description = "This label is ${cleanLabel.length} characters and may wrap onto two rows. " +
                        "Rename it to \"$proposed\" for a cleaner grid?",
                    packageName = app.packageName,
                    originalLabel = cleanLabel,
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

            val cleanLabel = normalizeLabel(app.label)
            if (cleanLabel.isEmpty()) continue

            val predicted = predictCategoryForApp(
                context = context,
                appInfo = app.copy(label = cleanLabel),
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
                title = "Organize $cleanLabel",
                description = "$cleanLabel $statusPhrase. Move it to $predicted?",
                packageName = app.packageName,
                originalLabel = cleanLabel,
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

        val cleanLabel = normalizeLabel(appInfo.label)

        // 1. Personal on-device Naive Bayes learner (only when confidence exceeds threshold)
        val personal = runCatching {
            UserCorrectionLearner.getInstance(context, categoryDao).predictLocally(
                appName = cleanLabel,
                packageName = appInfo.packageName,
                availableTabs = nonOtherTabs,
                androidCategory = appInfo.category ?: -1,
            )
        }.getOrNull()
        if (personal != null && personal.confidence >= MIN_PERSONAL_SUGGESTION_CONFIDENCE) {
            return personal.tabName
        }

        val tabLookup = nonOtherTabs.associateBy { it.lowercase() }

        // 2. Android system ApplicationInfo.category mapped cleanly to an existing visible tab
        val systemCategory = AppMetadataProvider.getCategoryName(appInfo.category)
        if (systemCategory != null) {
            tabLookup[systemCategory.lowercase()]?.let { return it }
        }

        // 3. High-precision whole-token & phrase match (never raw substring or blind first-tab default)
        val normalizedLabelLower = cleanLabel.lowercase()
        val tokens = buildSet {
            addAll(tokenizeForCategoryMatch(cleanLabel))
            addAll(tokenizeForCategoryMatch(appInfo.packageName))
        }
        if (tokens.isEmpty()) return null

        val scores = HashMap<String, Int>()
        for ((categoryName, phrases) in HIGH_PRECISION_PHRASE_HINTS) {
            val matchedTab = tabLookup[categoryName.lowercase()] ?: continue
            val hits = phrases.count { phrase -> containsWholePhrase(normalizedLabelLower, phrase) }
            if (hits > 0) {
                scores[matchedTab] = (scores[matchedTab] ?: 0) + (hits * 2)
            }
        }
        for ((categoryName, keywords) in HIGH_PRECISION_TOKEN_HINTS) {
            val matchedTab = tabLookup[categoryName.lowercase()] ?: continue
            val hits = keywords.count { kw -> kw in tokens }
            if (hits > 0) {
                scores[matchedTab] = (scores[matchedTab] ?: 0) + hits
            }
        }

        if (scores.isEmpty()) return null
        val ranked = scores.entries.sortedByDescending { it.value }
        val top = ranked.first()
        val runnerUp = ranked.getOrNull(1)
        // Refuse ambiguous ties rather than defaulting to whichever tab came first.
        if (runnerUp != null && runnerUp.value == top.value) return null
        return top.key
    }

    private fun tokenizeForCategoryMatch(raw: String): List<String> {
        val splitCamel = raw.replace(CAMEL_CASE_BOUNDARY_REGEX, "$1 $2")
        return splitCamel
            .lowercase()
            .split(TOKEN_SPLIT_REGEX)
            .filter { it.length >= 2 }
    }

    private fun containsWholePhrase(normalizedLower: String, phrase: String): Boolean {
        val index = normalizedLower.indexOf(phrase)
        if (index < 0) return false
        val startOk = index == 0 || !normalizedLower[index - 1].isLetterOrDigit()
        val endIdx = index + phrase.length
        val endOk = endIdx == normalizedLower.length || !normalizedLower[endIdx].isLetterOrDigit()
        return startOk && endOk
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
                    val label = normalizeLabel(activity.label?.toString().orEmpty())
                    val info = metadataProvider.getAppInfo(pkg)
                    if (info != null) {
                        val normalizedInfo = info.copy(label = normalizeLabel(info.label))
                        apps += if (label.isNotEmpty()) normalizedInfo.copy(label = label) else normalizedInfo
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
        return runCatching {
            metadataProvider.getInstalledApps().map { it.copy(label = normalizeLabel(it.label)) }
        }.getOrDefault(emptyList())
    }

    // ─── Label Shortening Heuristics & Learned Pattern Reuse ────────────────

    private fun isLongLabel(label: String): Boolean {
        val trimmed = normalizeLabel(label)
        if (trimmed.length >= LONG_LABEL_CHAR_THRESHOLD) return true
        val words = trimmed.split(MULTI_SPACE_REGEX).filter { it.isNotEmpty() }
        return words.size >= LONG_LABEL_WORD_THRESHOLD
    }

    private fun proposeShortLabel(
        originalLabel: String,
        renameEvents: List<AppRenameEvent>,
    ): String? {
        val clean = normalizeLabel(originalLabel)
        extractLearnedShortLabel(clean, renameEvents)?.let { return it }
        return suggestShortLabel(clean)
    }

    private fun extractLearnedShortLabel(
        originalLabel: String,
        renameEvents: List<AppRenameEvent>,
    ): String? {
        val trimmed = normalizeLabel(originalLabel)
        val usableEvents = renameEvents.filter {
            it.reason != AppRenameEvent.REASON_PERSONAL &&
                it.customLabel.isNotBlank() &&
                normalizeLabel(it.customLabel).length < normalizeLabel(it.originalLabel).length
        }
        if (usableEvents.isEmpty()) return null

        // Exact label recall from a prior non-personal rename
        usableEvents.firstOrNull { normalizeLabel(it.originalLabel).equals(trimmed, ignoreCase = true) }?.let {
            return normalizeLabel(it.customLabel)
        }

        // Reuse recurring stripped prefix (e.g., user renamed "Samsung Members" -> "Members")
        val learnedPrefixes = usableEvents.mapNotNull { ev ->
            val orig = normalizeLabel(ev.originalLabel)
            val custom = normalizeLabel(ev.customLabel)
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
            val orig = normalizeLabel(ev.originalLabel)
            val custom = normalizeLabel(ev.customLabel)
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
        val trimmed = normalizeLabel(originalLabel)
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

package app.lawnchair.categorization.zenmode

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.provider.Settings
import android.provider.Telephony
import android.telecom.TelecomManager
import android.util.Log
import android.view.accessibility.AccessibilityManager
import app.lawnchair.backend.AppStateOps
import app.lawnchair.backend.AppStateResult
import app.lawnchair.backend.BackendSelector
import app.lawnchair.backend.PlusPackageClient
import app.lawnchair.data.tab.TabDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Reconciles optional app suspension during Zen Mode using a crash-safe journal.
 *
 * Strictly opt-in (default off). Uses a dedicated SharedPreferences file
 * (`autocat_zen_safety_journal`) and a journal-first protocol:
 * - A package is ALWAYS committed to [KEY_SUSPENDED_PACKAGES] BEFORE suspending it.
 * - A package is ONLY removed from [KEY_SUSPENDED_PACKAGES] AFTER unsuspending succeeds
 *   (or the package is confirmed uninstalled).
 *
 * Any package that fails to unsuspend (e.g., Shizuku offline after a reboot) remains in
 * the journal and is retried automatically on launcher startup, DND changes, Shizuku
 * binder reconnect, or manual restore.
 */
object ZenSuspensionReconciler {

    private const val TAG = "ZenSuspensionReconciler"
    private const val PREFS_NAME = "autocat_zen_safety_journal"
    private const val KEY_SUSPENDED_PACKAGES = "suspended_packages"
    private const val KEY_ZEN_SUSPEND_ENABLED = "zen_suspend_enabled"

    private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z0-9_.]+$")

    /** Packages that must NEVER be suspended under any circumstance. */
    private val STATIC_DENYLIST = setOf(
        "android",
        "com.android.systemui",
        "com.android.settings",
        "com.android.phone",
        "com.android.dialer",
        "com.google.android.dialer",
        "com.samsung.android.dialer",
        "com.android.mms",
        "com.android.messaging",
        "com.android.apps.messaging",
        "com.google.android.apps.messaging",
        "com.samsung.android.messaging",
        "moe.shizuku.privileged.api",
        "af.shizuku.privileged.api",
        "af.shizuku.plus.api",
        "af.shizuku.manager",
        "com.termux",
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reconcileMutex = Mutex()

    private fun prefs(context: Context): SharedPreferences = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun isZenAppSuspensionEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ZEN_SUSPEND_ENABLED, false)

    fun setZenAppSuspensionEnabled(context: Context, enabled: Boolean) {
        val appContext = context.applicationContext
        prefs(appContext).edit().putBoolean(KEY_ZEN_SUSPEND_ENABLED, enabled).apply()
        if (!enabled) {
            restoreAllSuspendedAppsAsync(appContext)
        } else {
            reconcileAsync(appContext)
        }
    }

    /** Returns an immutable snapshot of packages currently recorded as Zen-suspended. */
    fun getSuspendedPackages(context: Context): Set<String> = readJournal(context)

    /** Launches [reconcile] asynchronously on [Dispatchers.IO]. Safe to call from any thread. */
    fun reconcileAsync(context: Context) {
        val appContext = context.applicationContext
        scope.launch {
            runCatching { reconcile(appContext) }
                .onFailure { Log.e(TAG, "Zen suspension reconciliation failed", it) }
        }
    }

    /** Launches [restoreAllSuspendedApps] asynchronously on [Dispatchers.IO]. */
    fun restoreAllSuspendedAppsAsync(context: Context) {
        val appContext = context.applicationContext
        scope.launch {
            runCatching { restoreAllSuspendedApps(appContext) }
                .onFailure { Log.e(TAG, "Zen suspension restore failed", it) }
        }
    }

    /**
     * Attempts to unsuspend every package in the safety journal regardless of current Zen state.
     * Returns `true` if all journaled packages were restored (journal is now empty).
     */
    suspend fun restoreAllSuspendedApps(context: Context): Boolean = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        reconcileMutex.withLock {
            val journal = readJournal(appContext)
            if (journal.isEmpty()) return@withLock true
            val failed = restorePackagesLocked(appContext, journal)
            failed.isEmpty()
        }
    }

    /**
     * Reconciles suspended packages with the current Zen Mode state and opt-in preference.
     *
     * - When Zen Mode is inactive OR opt-in suspension is disabled: unsuspends every package in
     *   [KEY_SUSPENDED_PACKAGES], keeping failures in the journal for automatic retry.
     * - When Zen Mode is active AND opt-in suspension is enabled: suspends non-denylisted apps
     *   in Zen-hidden tabs and unsuspends any previously-suspended apps that are no longer hidden.
     */
    suspend fun reconcile(context: Context) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        reconcileMutex.withLock {
            val enabled = isZenAppSuspensionEnabled(appContext)
            val journal = readJournal(appContext)

            // Fast path: opt-in is off and nothing is pending restore
            if (!enabled && journal.isEmpty()) return@withLock

            val zenManager = ZenModeManager.getInstance(appContext)
            if (!enabled || !zenManager.isZenActive()) {
                if (journal.isNotEmpty()) {
                    restorePackagesLocked(appContext, journal)
                }
                return@withLock
            }

            val denylist = buildDenylist(appContext)
            val targetToSuspend = computeHiddenPackages(appContext, zenManager, denylist)

            // 1. Unsuspend any journaled app that is no longer hidden (or entered the denylist)
            val toRestore = journal - targetToSuspend
            if (toRestore.isNotEmpty()) {
                restorePackagesLocked(appContext, toRestore)
            }

            if (targetToSuspend.isEmpty()) return@withLock

            val selector = BackendSelector.getInstance(appContext)
            val plusClient = runCatching { selector.plusPackageClient() }.getOrNull()
            val appStateOps = AppStateOps(appContext)
            if (plusClient == null && appStateOps.resolve().isEmpty) {
                Log.d(TAG, "No privileged backend available to suspend Zen-hidden apps")
                return@withLock
            }

            val currentJournal = readJournal(appContext).toMutableSet()
            for (pkg in targetToSuspend) {
                if (pkg in denylist || !pkg.matches(PACKAGE_NAME_REGEX)) continue

                if (pkg in currentJournal) {
                    // Already journaled; if Plus client is available and says it's not suspended, retry
                    val alreadySuspended = plusClient?.let {
                        runCatching { it.isAppSuspended(pkg) }.getOrDefault(true)
                    } ?: true
                    if (alreadySuspended) continue
                } else {
                    // Journal-first protocol: persist synchronously BEFORE calling suspendApp
                    currentJournal.add(pkg)
                    writeJournal(appContext, currentJournal)
                }

                val suspended = trySuspend(pkg, plusClient, appStateOps)
                if (!suspended) {
                    Log.w(TAG, "Failed to suspend $pkg during Zen Mode; entry kept in safety journal")
                }
            }
        }
    }

    private suspend fun restorePackagesLocked(
        appContext: Context,
        packagesToRestore: Set<String>,
    ): Set<String> {
        if (packagesToRestore.isEmpty()) return emptySet()
        val selector = BackendSelector.getInstance(appContext)
        val plusClient = runCatching { selector.plusPackageClient() }.getOrNull()
        val appStateOps = AppStateOps(appContext)
        val journal = readJournal(appContext).toMutableSet()
        val failed = mutableSetOf<String>()

        for (pkg in packagesToRestore) {
            val restored = tryUnsuspend(pkg, plusClient, appStateOps, selector)
            if (restored || !isPackageInstalled(appContext, pkg)) {
                journal.remove(pkg)
                writeJournal(appContext, journal)
            } else {
                failed.add(pkg)
                Log.w(TAG, "Failed to unsuspend $pkg; keeping in safety journal for retry")
            }
        }
        return failed
    }

    private suspend fun trySuspend(
        packageName: String,
        plusClient: PlusPackageClient?,
        appStateOps: AppStateOps,
    ): Boolean {
        if (plusClient != null) {
            if (runCatching { plusClient.suspendApp(packageName) }.getOrDefault(false)) {
                return true
            }
        }
        return appStateOps.suspendApp(packageName) is AppStateResult.Success
    }

    private suspend fun tryUnsuspend(
        packageName: String,
        plusClient: PlusPackageClient?,
        appStateOps: AppStateOps,
        selector: BackendSelector,
    ): Boolean {
        if (!packageName.matches(PACKAGE_NAME_REGEX)) return false
        if (plusClient != null) {
            if (runCatching { plusClient.unsuspendApp(packageName) }.getOrDefault(false)) {
                return true
            }
        }
        if (appStateOps.unsuspendApp(packageName) is AppStateResult.Success) {
            return true
        }
        // Safety fallback: even if archivalMethod opted out, try shell executor to prevent user lockout
        val shell = runCatching { selector.shellExecutor() }.getOrNull()
        return shell?.exec(listOf("pm", "unsuspend", packageName))?.success == true
    }

    private suspend fun computeHiddenPackages(
        appContext: Context,
        zenManager: ZenModeManager,
        denylist: Set<String>,
    ): Set<String> {
        val dao = TabDatabase.getInstance(appContext).categoryDao()
        val visibleTabs = dao.getVisibleCustomCategories()
        val keptTabNames = zenManager.filterTabs(visibleTabs).map { it.name }.toSet()
        val hiddenTabNames = visibleTabs.map { it.name }.toSet() - keptTabNames
        if (hiddenTabNames.isEmpty()) return emptySet()

        val allAppTabs = dao.getAllAppCategories()
        return allAppTabs
            .asSequence()
            .filter { appTab ->
                appTab.tabName !in keptTabNames &&
                    hiddenTabNames.any { hidden ->
                        appTab.tabName == hidden || appTab.tabName.startsWith("$hidden > ")
                    }
            }
            .map { it.packageName }
            .filter { it.matches(PACKAGE_NAME_REGEX) && it !in denylist }
            .toSet()
    }

    private fun buildDenylist(context: Context): Set<String> {
        val denied = HashSet<String>(STATIC_DENYLIST.size + 16)
        denied.addAll(STATIC_DENYLIST)
        denied.add(context.packageName)

        // Protect active and installed home/launcher packages
        runCatching {
            val pm = context.packageManager
            val homeIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
            pm.resolveActivity(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
                ?.activityInfo?.packageName
                ?.let(denied::add)
            pm.queryIntentActivities(homeIntent, PackageManager.MATCH_DEFAULT_ONLY)
                .mapNotNull { it.activityInfo?.packageName }
                .forEach(denied::add)
            pm.queryIntentActivities(homeIntent, 0)
                .mapNotNull { it.activityInfo?.packageName }
                .forEach(denied::add)
        }

        // Protect default dialer and default SMS apps
        runCatching {
            context.getSystemService(TelecomManager::class.java)
                ?.defaultDialerPackage
                ?.takeIf { it.isNotBlank() }
                ?.let(denied::add)
        }
        runCatching {
            Telephony.Sms.getDefaultSmsPackage(context)
                ?.takeIf { it.isNotBlank() }
                ?.let(denied::add)
        }

        // Protect any enabled accessibility service packages
        runCatching {
            val am = context.getSystemService(AccessibilityManager::class.java)
            am?.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)
                ?.mapNotNull { it.resolveInfo?.serviceInfo?.packageName }
                ?.forEach(denied::add)
        }
        runCatching {
            val enabledServices = Settings.Secure.getString(
                context.contentResolver,
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
            )
            enabledServices?.split(':')
                ?.mapNotNull { ComponentName.unflattenFromString(it.trim())?.packageName }
                ?.forEach(denied::add)
        }

        return denied
    }

    private fun isPackageInstalled(context: Context, packageName: String): Boolean = try {
        context.packageManager.getPackageInfo(packageName, 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    } catch (_: Throwable) {
        // On unexpected error, assume installed so we don't drop it from the journal prematurely
        true
    }

    private fun readJournal(context: Context): Set<String> = prefs(context).getStringSet(KEY_SUSPENDED_PACKAGES, emptySet())?.toSet() ?: emptySet()

    private fun writeJournal(context: Context, packages: Set<String>) {
        // Use commit() on Dispatchers.IO for crash-safe durability
        prefs(context).edit()
            .putStringSet(KEY_SUSPENDED_PACKAGES, HashSet(packages))
            .commit()
    }
}

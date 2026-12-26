package app.lawnchair.categorization.zenmode

import android.accessibilityservice.AccessibilityServiceInfo
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Process
import android.provider.Settings
import android.provider.Telephony
import android.telecom.TelecomManager
import android.util.Log
import android.view.accessibility.AccessibilityManager
import app.lawnchair.backend.AppStateOps
import app.lawnchair.backend.AppStateResult
import app.lawnchair.backend.BackendSelector
import app.lawnchair.backend.PlusPackageClient
import app.lawnchair.backend.SuspensionLease
import app.lawnchair.data.tab.TabDatabase
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Reconciles optional app suspension and network muting during Zen Mode using crash-safe journals.
 *
 * Both features are strictly opt-in (default off). Uses a dedicated SharedPreferences file
 * (`autocat_zen_safety_journal`) and a journal-first protocol:
 * - A package is ALWAYS committed to [KEY_SUSPENDED_PACKAGES] / [KEY_MUTED_NETWORK_PACKAGES]
 *   via synchronous `.commit()` BEFORE suspending or restricting its network.
 * - A package is ONLY removed from its journal AFTER restoring succeeds
 *   (or the package is confirmed uninstalled).
 *
 * Any package that fails to restore (e.g., Shizuku+ offline after a reboot) remains in
 * its journal and is retried automatically on launcher startup, DND changes, Shizuku
 * binder reconnect, or manual restore.
 */
object ZenSuspensionReconciler {

    private const val TAG = "ZenSuspensionReconciler"
    private const val PREFS_NAME = "autocat_zen_safety_journal"
    private const val KEY_SUSPENDED_PACKAGES = "suspended_packages"
    private const val KEY_ZEN_SUSPEND_ENABLED = "zen_suspend_enabled"
    private const val KEY_MUTED_NETWORK_PACKAGES = "muted_network_packages"
    private const val KEY_ZEN_NETWORK_MUTE_ENABLED = "zen_network_mute_enabled"

    private val PACKAGE_NAME_REGEX = Regex("^[a-zA-Z0-9_.]+$")

    /**
     * Long enough to outlast a night of Do Not Disturb with the phone asleep (renewals only run
     * while it is awake); also the longest an app stays suspended if AutoCat never comes back.
     */
    private val ZEN_LEASE = SuspensionLease(12L * 60 * 60 * 1000, clearOnBoot = true)
    private const val LEASE_RENEW_MS = 60L * 60 * 1000

    /** Packages that must NEVER be suspended or network-restricted under any circumstance. */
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

    private const val DENYLIST_CACHE_TTL_MS = 60_000L

    private var renewJob: Job? = null

    @Volatile
    private var cachedDenylist: Set<String>? = null

    @Volatile
    private var cachedDenylistAt: Long = 0L

    private fun prefs(context: Context): SharedPreferences = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    /**
     * Returns `true` if [packageName] is critical (launcher, dialer, SMS, Shizuku/Shizuku+,
     * Termux, System UI, enabled accessibility services, or invalid) and must NEVER be
     * suspended or network-restricted.
     */
    fun isCriticalPackage(context: Context, packageName: String): Boolean {
        if (packageName.isBlank() || !packageName.matches(PACKAGE_NAME_REGEX)) return true
        val appContext = context.applicationContext
        if (packageName == appContext.packageName || packageName in STATIC_DENYLIST) return true
        return packageName in getCachedDenylist(appContext)
    }

    private fun getCachedDenylist(appContext: Context): Set<String> {
        val now = android.os.SystemClock.elapsedRealtime()
        val cached = cachedDenylist
        if (cached != null && now - cachedDenylistAt < DENYLIST_CACHE_TTL_MS) {
            return cached
        }
        return buildDenylist(appContext)
    }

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

    fun isNetworkMuteEnabled(context: Context): Boolean = prefs(context).getBoolean(KEY_ZEN_NETWORK_MUTE_ENABLED, false)

    fun setNetworkMuteEnabled(context: Context, enabled: Boolean) {
        val appContext = context.applicationContext
        prefs(appContext).edit().putBoolean(KEY_ZEN_NETWORK_MUTE_ENABLED, enabled).apply()
        if (!enabled) {
            restoreAllNetworkMutedAsync(appContext)
        } else {
            reconcileAsync(appContext)
        }
    }

    /** Returns an immutable snapshot of packages currently recorded as Zen-suspended. */
    fun getSuspendedPackages(context: Context): Set<String> = readJournal(context)

    /** Returns an immutable snapshot of packages currently recorded as Zen network-muted. */
    fun getNetworkMutedPackages(context: Context): Set<String> = readNetworkJournal(context)

    /** Returns the number of unique packages pending restore across both suspension and network journals. */
    fun pendingJournalCount(context: Context): Int = (readJournal(context) + readNetworkJournal(context)).size

    /** Launches [reconcile] asynchronously on [Dispatchers.IO]. Safe to call from any thread. */
    fun reconcileAsync(context: Context) {
        val appContext = context.applicationContext
        scope.launch {
            runCatching { reconcile(appContext) }
                .onFailure { Log.e(TAG, "Zen reconciliation failed", it) }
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

    /** Launches [restoreAllNetworkMuted] asynchronously on [Dispatchers.IO]. */
    fun restoreAllNetworkMutedAsync(context: Context) {
        val appContext = context.applicationContext
        scope.launch {
            runCatching { restoreAllNetworkMuted(appContext) }
                .onFailure { Log.e(TAG, "Zen network mute restore failed", it) }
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
     * Attempts to unmute network access for every package in the network safety journal regardless
     * of current Zen state. Returns `true` if all journaled packages were restored.
     */
    suspend fun restoreAllNetworkMuted(context: Context): Boolean = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        reconcileMutex.withLock {
            val journal = readNetworkJournal(appContext)
            if (journal.isEmpty()) return@withLock true
            val failed = restoreNetworkPackagesLocked(appContext, journal)
            failed.isEmpty()
        }
    }

    /**
     * Emergency restore: attempts to restore ALL Zen-suspended and Zen network-muted packages
     * regardless of current Zen state. Returns `true` if both journals are now empty.
     */
    suspend fun restoreAllNow(context: Context): Boolean = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        reconcileMutex.withLock {
            val suspendedJournal = readJournal(appContext)
            val networkJournal = readNetworkJournal(appContext)
            val suspendedFailed = if (suspendedJournal.isEmpty()) {
                emptySet()
            } else {
                restorePackagesLocked(appContext, suspendedJournal)
            }
            val networkFailed = if (networkJournal.isEmpty()) {
                emptySet()
            } else {
                restoreNetworkPackagesLocked(appContext, networkJournal)
            }
            suspendedFailed.isEmpty() && networkFailed.isEmpty()
        }
    }

    /** Alias for [reconcile]. */
    suspend fun reconcileSuspendedApps(context: Context) = reconcile(context)

    /**
     * Reconciles suspended and network-muted packages with the current Zen Mode state and
     * opt-in preferences.
     *
     * - When Zen Mode is inactive OR an opt-in toggle is disabled: restores every package in
     *   the corresponding journal, keeping failures in the journal for automatic retry.
     * - When Zen Mode is active AND an opt-in toggle is enabled: applies the restriction to
     *   non-denylisted apps in Zen-hidden tabs and restores any previously-restricted apps
     *   that are no longer hidden.
     */
    suspend fun reconcile(context: Context) = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        reconcileMutex.withLock {
            val suspendEnabled = isZenAppSuspensionEnabled(appContext)
            val networkMuteEnabled = isNetworkMuteEnabled(appContext)
            val suspendedJournal = readJournal(appContext)
            val networkJournal = readNetworkJournal(appContext)

            // Fast path: both opt-ins are off and nothing is pending restore
            if (!suspendEnabled && !networkMuteEnabled && suspendedJournal.isEmpty() && networkJournal.isEmpty()) {
                return@withLock
            }

            val zenManager = ZenModeManager.getInstance(appContext)
            val zenActive = zenManager.isZenActive()

            if (!zenActive || !suspendEnabled) {
                if (suspendedJournal.isNotEmpty()) {
                    restorePackagesLocked(appContext, suspendedJournal)
                }
            }
            if (!zenActive || !networkMuteEnabled) {
                if (networkJournal.isNotEmpty()) {
                    restoreNetworkPackagesLocked(appContext, networkJournal)
                }
            }

            if (!zenActive || (!suspendEnabled && !networkMuteEnabled)) {
                return@withLock
            }

            val denylist = buildDenylist(appContext)
            val targetPackages = computeHiddenPackages(appContext, zenManager, denylist)

            if (suspendEnabled) {
                reconcileSuspensionLocked(appContext, suspendedJournal, targetPackages, denylist)
            }
            if (networkMuteEnabled) {
                reconcileNetworkMuteLocked(appContext, networkJournal, targetPackages, denylist)
            }
        }
    }

    private suspend fun reconcileSuspensionLocked(
        appContext: Context,
        journal: Set<String>,
        targetToSuspend: Set<String>,
        denylist: Set<String>,
    ) {
        // 1. Unsuspend any journaled app that is no longer hidden (or entered the denylist)
        val toRestore = journal - targetToSuspend
        if (toRestore.isNotEmpty()) {
            restorePackagesLocked(appContext, toRestore)
        }

        if (targetToSuspend.isEmpty()) return

        val selector = BackendSelector.getInstance(appContext)
        val plusClient = runCatching { selector.plusPackageClient() }.getOrNull()
        val appStateOps = AppStateOps(appContext)
        if (plusClient == null && appStateOps.resolve().isEmpty) {
            Log.d(TAG, "No privileged backend available to suspend Zen-hidden apps")
            return
        }

        // Null unless the server offers suspension leases
        val leased = runCatching { plusClient?.heldLeases() }.getOrNull()?.toSet()
        if (leased != null) scheduleLeaseRenewal(appContext)

        val currentJournal = readJournal(appContext).toMutableSet()
        for (pkg in targetToSuspend) {
            if (pkg in denylist || !pkg.matches(PACKAGE_NAME_REGEX)) continue

            if (pkg in currentJournal) {
                if (leased != null && pkg in leased) {
                    // A failed renewal leaves the old lease to run out
                    runCatching {
                        plusClient?.suspendAppWithLease(pkg, ZEN_LEASE.durationMs, ZEN_LEASE.clearOnBoot)
                    }
                    continue
                }
                // Already journaled; if Plus client is available and says it's not suspended, retry
                val alreadySuspended = plusClient?.let {
                    runCatching { it.isAppSuspended(pkg) }.getOrDefault(true)
                } ?: true
                if (alreadySuspended) continue
            } else {
                // Paused by the user or another tool: not Zen's to lift later
                if (leased != null && runCatching { plusClient?.isAppSuspended(pkg) }.getOrNull() == true) continue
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

    /** Reconciles now and then while Zen suspension lasts, which renews the leases. Call under [reconcileMutex]. */
    private fun scheduleLeaseRenewal(appContext: Context) {
        if (renewJob?.isActive == true) return
        renewJob = scope.launch {
            while (true) {
                delay(LEASE_RENEW_MS)
                if (!isZenAppSuspensionEnabled(appContext) || !ZenModeManager.getInstance(appContext).isZenActive()) break
                runCatching { reconcile(appContext) }
                    .onFailure { Log.e(TAG, "Zen lease renewal failed", it) }
            }
        }
    }

    private suspend fun reconcileNetworkMuteLocked(
        appContext: Context,
        journal: Set<String>,
        targetToMute: Set<String>,
        denylist: Set<String>,
    ) {
        // 1. Unmute any journaled app that is no longer hidden (or entered the denylist)
        val toRestore = journal - targetToMute
        if (toRestore.isNotEmpty()) {
            restoreNetworkPackagesLocked(appContext, toRestore)
        }

        if (targetToMute.isEmpty()) return

        val networkClient = runCatching { BackendSelector.getInstance(appContext).plusNetwork() }.getOrNull()
        if (networkClient == null) {
            Log.d(TAG, "Shizuku+ network governor unavailable to mute Zen-hidden apps")
            return
        }

        val currentJournal = readNetworkJournal(appContext).toMutableSet()
        for (pkg in targetToMute) {
            if (pkg in denylist || !pkg.matches(PACKAGE_NAME_REGEX)) continue

            if (pkg in currentJournal) {
                val alreadyRestricted = runCatching { networkClient.isAppNetworkRestricted(pkg) }.getOrDefault(true)
                if (alreadyRestricted) continue
            } else {
                // Journal-first protocol: persist synchronously BEFORE calling restrictAppNetwork(pkg, true)
                currentJournal.add(pkg)
                writeNetworkJournal(appContext, currentJournal)
            }

            val restricted = runCatching { networkClient.restrictAppNetwork(pkg, true) }.getOrDefault(false)
            if (!restricted) {
                Log.w(TAG, "Failed to mute network for $pkg during Zen Mode; entry kept in safety journal")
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

    private suspend fun restoreNetworkPackagesLocked(
        appContext: Context,
        packagesToRestore: Set<String>,
    ): Set<String> {
        if (packagesToRestore.isEmpty()) return emptySet()
        val selector = BackendSelector.getInstance(appContext)
        val networkClient = runCatching { selector.plusNetwork() }.getOrNull()
        val journal = readNetworkJournal(appContext).toMutableSet()
        val failed = mutableSetOf<String>()

        for (pkg in packagesToRestore) {
            if (!pkg.matches(PACKAGE_NAME_REGEX)) {
                journal.remove(pkg)
                writeNetworkJournal(appContext, journal)
                continue
            }
            val restored = if (networkClient != null) {
                runCatching { networkClient.restrictAppNetwork(pkg, false) }.getOrDefault(false)
            } else {
                false
            }
            if (restored || !isPackageInstalled(appContext, pkg)) {
                journal.remove(pkg)
                writeNetworkJournal(appContext, journal)
            } else {
                failed.add(pkg)
                Log.w(TAG, "Failed to restore network for $pkg; keeping in safety journal for retry")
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
            val suspended = runCatching {
                plusClient.suspendAppWithLease(packageName, ZEN_LEASE.durationMs, ZEN_LEASE.clearOnBoot) ||
                    plusClient.suspendApp(packageName)
            }.getOrDefault(false)
            if (suspended) return true
        }
        return appStateOps.suspendApp(packageName, ZEN_LEASE) is AppStateResult.Success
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
        val userId = Process.myUserHandle().hashCode()
        return shell?.exec(listOf("pm", "unsuspend", "--user", userId.toString(), packageName))?.success == true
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

        cachedDenylist = denied
        cachedDenylistAt = android.os.SystemClock.elapsedRealtime()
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

    private fun readNetworkJournal(context: Context): Set<String> = prefs(context).getStringSet(KEY_MUTED_NETWORK_PACKAGES, emptySet())?.toSet() ?: emptySet()

    private fun writeNetworkJournal(context: Context, packages: Set<String>) {
        // Use commit() on Dispatchers.IO for crash-safe durability
        prefs(context).edit()
            .putStringSet(KEY_MUTED_NETWORK_PACKAGES, HashSet(packages))
            .commit()
    }
}

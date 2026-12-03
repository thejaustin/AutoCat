package app.lawnchair.data.apps

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.LauncherApps
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Process
import app.lawnchair.preferences.PreferenceManager
import com.android.launcher3.pm.UserCache

/**
 * Provides app metadata from PackageManager with a clean interface.
 *
 * Abstracts PackageManager complexity and provides app information
 * needed for categorization. Handles API level differences and honors
 * AutoCat's PWA / WebAPK integration preference.
 */
class AppMetadataProvider(private val context: Context) {

    private val packageManager: PackageManager = context.packageManager

    /**
     * Gets information for all installed user apps (excludes system apps),
     * including or filtering out installed PWAs / WebAPKs based on
     * [PreferenceManager.autoCatPwaIntegrationEnabled].
     *
     * @return List of apps with metadata
     */
    fun getInstalledApps(): List<AppInfo> {
        val pwaIntegrationEnabled = isPwaIntegrationEnabled()
        val packages = packageManager.getInstalledApplications(PackageManager.GET_META_DATA)
        val results = LinkedHashMap<String, AppInfo>()

        for (appInfo in packages) {
            val isPwa = isPwaPackage(appInfo)
            if (isPwa && !pwaIntegrationEnabled) continue
            if (!isUserApp(appInfo) && !isPwa) continue

            buildAppInfo(appInfo, isPwa)?.let { info ->
                results[info.packageName] = info
            }
        }

        if (pwaIntegrationEnabled) {
            collectLauncherPwaApps(results)
        }

        return results.values.toList()
    }

    /**
     * Gets metadata for a specific app by package name.
     *
     * Returns null if the package is not found or is a PWA/WebAPK while
     * [PreferenceManager.autoCatPwaIntegrationEnabled] is disabled.
     *
     * @param packageName The package to query
     * @return AppInfo if found and eligible, null otherwise
     */
    fun getAppInfo(packageName: String): AppInfo? {
        return try {
            val appInfo = packageManager.getApplicationInfo(packageName, PackageManager.GET_META_DATA)
            val isPwa = isPwaPackage(appInfo)
            if (isPwa && !isPwaIntegrationEnabled()) {
                return null
            }

            buildAppInfo(appInfo, isPwa)
        } catch (e: PackageManager.NameNotFoundException) {
            null
        }
    }

    private fun isPwaIntegrationEnabled(): Boolean {
        return PreferenceManager.getInstance(context).autoCatPwaIntegrationEnabled.get()
    }

    private fun buildAppInfo(
        appInfo: ApplicationInfo,
        isPwa: Boolean,
        labelOverride: String? = null,
    ): AppInfo? {
        return try {
            val resolvedLabel = labelOverride?.takeIf { it.isNotBlank() }
                ?: appInfo.loadLabel(packageManager).toString()

            AppInfo(
                packageName = appInfo.packageName,
                label = resolvedLabel,
                category = getCategoryCompat(appInfo),
                installedTime = getInstallTimeCompat(appInfo.packageName),
                description = getAppDescription(appInfo, isPwa),
            )
        } catch (e: Exception) {
            // Skip apps we can't read metadata for
            null
        }
    }

    /**
     * Discovers launcher-queryable WebAPKs / PWAs (e.g., across user profiles or exposed
     * through launcher intents) that may not have been included in the base application scan.
     */
    private fun collectLauncherPwaApps(results: MutableMap<String, AppInfo>) {
        val launcherApps = try {
            context.getSystemService(LauncherApps::class.java)
        } catch (e: Exception) {
            null
        }

        if (launcherApps != null) {
            val profiles = try {
                UserCache.INSTANCE.get(context).userProfiles
            } catch (e: Exception) {
                listOf(Process.myUserHandle())
            }

            for (userHandle in profiles) {
                val activities = try {
                    launcherApps.getActivityList(null, userHandle)
                } catch (e: Exception) {
                    continue
                }

                for (activityInfo in activities) {
                    val baseAppInfo = activityInfo.applicationInfo
                    val packageName = baseAppInfo.packageName
                    if (packageName in results) continue

                    val resolvedAppInfo = resolveApplicationInfoWithMetaData(baseAppInfo)
                    val isPwa = isPwaPackage(resolvedAppInfo) ||
                        activityInfo.componentName.className.contains("webapk", ignoreCase = true)
                    if (!isPwa) continue

                    buildAppInfo(
                        appInfo = resolvedAppInfo,
                        isPwa = true,
                        labelOverride = activityInfo.label?.toString(),
                    )?.let { info ->
                        results[packageName] = info
                    }
                }
            }
            return
        }

        // Fallback when LauncherApps is unavailable: inspect launcher intent activities
        try {
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            val resolvedActivities = packageManager.queryIntentActivities(
                launcherIntent,
                PackageManager.GET_META_DATA,
            )
            for (resolveInfo in resolvedActivities) {
                val activityInfo = resolveInfo.activityInfo ?: continue
                val baseAppInfo = activityInfo.applicationInfo ?: continue
                val packageName = baseAppInfo.packageName
                if (packageName in results) continue

                val resolvedAppInfo = resolveApplicationInfoWithMetaData(baseAppInfo)
                val isPwa = isPwaPackage(resolvedAppInfo) ||
                    activityInfo.name.contains("webapk", ignoreCase = true)
                if (!isPwa) continue

                buildAppInfo(
                    appInfo = resolvedAppInfo,
                    isPwa = true,
                    labelOverride = resolveInfo.loadLabel(packageManager)?.toString(),
                )?.let { info ->
                    results[packageName] = info
                }
            }
        } catch (e: Exception) {
            // Ignore launcher query errors on restricted environments
        }
    }

    private fun resolveApplicationInfoWithMetaData(appInfo: ApplicationInfo): ApplicationInfo {
        if (appInfo.metaData != null) return appInfo
        return try {
            packageManager.getApplicationInfo(appInfo.packageName, PackageManager.GET_META_DATA)
        } catch (e: Exception) {
            appInfo
        }
    }

    /**
     * Determines if an app is a user-installed app (not system app).
     */
    private fun isUserApp(appInfo: ApplicationInfo): Boolean {
        return (appInfo.flags and ApplicationInfo.FLAG_SYSTEM) == 0 ||
            (appInfo.flags and ApplicationInfo.FLAG_UPDATED_SYSTEM_APP) != 0
    }

    /**
     * Determines whether the given application is a WebAPK / installed PWA.
     */
    private fun isPwaPackage(appInfo: ApplicationInfo): Boolean {
        if (isPwaPackageName(appInfo.packageName)) return true
        val metaData = appInfo.metaData ?: return false
        return metaData.keySet().any { key ->
            key.startsWith(CHROMIUM_WEBAPK_META_PREFIX, ignoreCase = true) ||
                key.contains(".webapk.", ignoreCase = true)
        }
    }

    /**
     * Gets the app category with API level compatibility.
     *
     * Returns null for API < 26 or if category is not set.
     */
    private fun getCategoryCompat(appInfo: ApplicationInfo): Int? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val category = appInfo.category
            if (category == ApplicationInfo.CATEGORY_UNDEFINED) null else category
        } else {
            null
        }
    }

    /**
     * Gets the app installation time.
     */
    private fun getInstallTimeCompat(packageName: String): Long {
        return try {
            val packageInfo = packageManager.getPackageInfo(packageName, 0)
            packageInfo.firstInstallTime
        } catch (e: Exception) {
            System.currentTimeMillis()
        }
    }

    /**
     * Extracts app description from PackageManager metadata, falling back to a descriptive
     * PWA label (including WebAPK start URL host when present) for WebAPK/PWA packages.
     */
    private fun getAppDescription(
        appInfo: ApplicationInfo,
        isPwa: Boolean,
    ): String? {
        val loadedDescription = try {
            appInfo.loadDescription(packageManager)
                ?.toString()
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
        } catch (e: Exception) {
            null
        }

        if (loadedDescription != null) {
            return loadedDescription
        }

        if (isPwa) {
            val host = extractPwaHost(appInfo.metaData)
            return if (host != null) {
                "$PWA_DEFAULT_DESCRIPTION - $host"
            } else {
                PWA_DEFAULT_DESCRIPTION
            }
        }

        return null
    }

    private fun extractPwaHost(metaData: Bundle?): String? {
        if (metaData == null) return null
        for (key in WEBAPK_URL_META_KEYS) {
            val rawUrl = metaData.getString(key)?.trim()
            if (!rawUrl.isNullOrEmpty()) {
                val host = try {
                    Uri.parse(rawUrl).host?.trim()?.takeIf { it.isNotEmpty() }
                } catch (e: Exception) {
                    null
                }
                if (host != null) return host
            }
        }
        return null
    }

    companion object {
        private const val PWA_DEFAULT_DESCRIPTION = "Web App (PWA)"
        private const val CHROMIUM_WEBAPK_META_PREFIX = "org.chromium.webapk."

        private val WEBAPK_PACKAGE_PREFIXES = listOf(
            "org.chromium.webapk.",
            "com.sec.android.app.sbrowser.webapk.",
            "com.sec.android.app.sbrowser.beta.webapk.",
            "com.brave.browser.webapk.",
            "com.opera.browser.webapk.",
            "com.opera.gx.webapk.",
            "com.microsoft.emmx.webapk.",
            "com.vivaldi.browser.webapk.",
            "com.google.android.apps.chrome.webapk.",
        )

        private val WEBAPK_URL_META_KEYS = listOf(
            "org.chromium.webapk.shell_apk.startUrl",
            "org.chromium.webapk.shell_apk.scope",
            "org.chromium.webapk.shell_apk.webManifestUrl",
        )

        /**
         * Returns true if [packageName] matches a known browser WebAPK / PWA package pattern.
         */
        fun isPwaPackageName(packageName: String): Boolean {
            val normalized = packageName.lowercase()
            return WEBAPK_PACKAGE_PREFIXES.any { normalized.startsWith(it) } ||
                normalized.contains(".webapk.") ||
                normalized.endsWith(".webapk")
        }

        /**
         * Maps Android system categories to AutoCat tab names.
         */
        fun getCategoryName(category: Int?): String? {
            return when (category) {
                ApplicationInfo.CATEGORY_GAME -> "Games"
                ApplicationInfo.CATEGORY_AUDIO -> "Entertainment"
                ApplicationInfo.CATEGORY_VIDEO -> "Entertainment"
                ApplicationInfo.CATEGORY_IMAGE -> "Photography"
                ApplicationInfo.CATEGORY_SOCIAL -> "Social"
                ApplicationInfo.CATEGORY_NEWS -> "News"
                ApplicationInfo.CATEGORY_MAPS -> "Navigation"
                ApplicationInfo.CATEGORY_PRODUCTIVITY -> "Productivity"
                else -> null
            }
        }
    }
}

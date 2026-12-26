package app.lawnchair.categorization.rules

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.util.Log

/**
 * What [AppCategoryRules] needs to know about the installed apps, and how its answers map to the user's tabs.
 */
object AppTraits {
    private const val TAG = "AppTraits"

    /** Tab names a category may go by, best first. Compared word by word, never as substrings. */
    private val TAB_WORDS = mapOf(
        AppCategoryRules.PHONE to listOf("phone", "communication", "calls", "messaging", "social"),
        AppCategoryRules.INTERNET to listOf("internet", "web", "browsers", "tools", "utilities", "utility"),
        AppCategoryRules.GAMES to listOf("games", "game", "gaming"),
        AppCategoryRules.MEDIA to listOf("media", "entertainment", "video", "music"),
        AppCategoryRules.UTILITY to listOf("utility", "utilities", "tools"),
        AppCategoryRules.SETTINGS to listOf("settings", "system", "tools", "utilities", "utility"),
        AppCategoryRules.SOCIAL to listOf("social", "communication", "phone"),
        AppCategoryRules.CAMERA to listOf("photography", "photos", "photo", "camera", "media"),
        AppCategoryRules.NAVIGATION to listOf("navigation", "maps", "travel", "transport"),
        AppCategoryRules.READING to listOf("reading", "books", "news", "education", "media"),
        AppCategoryRules.MUSIC to listOf("music", "audio", "media", "entertainment"),
        AppCategoryRules.ENTERTAIN to listOf("entertainment", "video", "movies", "media"),
        AppCategoryRules.PRODUCTIVITY to listOf("productivity", "work", "office", "utility", "utilities", "tools"),
        AppCategoryRules.SHOPPING to listOf("shopping", "shops", "stores", "finance"),
        AppCategoryRules.FINANCE to listOf("finance", "money", "banking"),
        AppCategoryRules.BUSINESS to listOf("business", "work", "office", "productivity"),
        AppCategoryRules.EDUCATION to listOf("education", "learning", "school", "reading"),
        AppCategoryRules.TRAVEL to listOf("travel", "navigation", "maps", "transport"),
        AppCategoryRules.LIFESTYLE to listOf("lifestyle", "life"),
        AppCategoryRules.FITNESS to listOf("fitness", "health", "sport", "sports"),
        AppCategoryRules.WEATHER to listOf("weather", "utility", "utilities", "tools"),
        AppCategoryRules.CUSTOMIZE to listOf("theming", "customization", "personalization", "themes", "settings", "tools"),
    )

    /** The user's tab for one of the rules' categories, or null when none of them fits. */
    fun tabFor(category: String, tabs: List<String>): String? {
        val words = tabs.associateWith { tab -> tab.lowercase().split(Regex("[^\\p{L}\\p{N}]+")).toSet() }
        val names = TAB_WORDS[category] ?: listOf(category)
        return names.firstNotNullOfOrNull { name -> tabs.firstOrNull { name in words.getValue(it) } }
    }

    /** Permissions the app asks for, and the system roles its services can fill (keyboard, VPN, tile...). */
    fun signals(pm: PackageManager, packageName: String): List<String> {
        val info = try {
            pm.getPackageInfo(packageName, PackageManager.GET_PERMISSIONS or PackageManager.GET_SERVICES)
        } catch (e: PackageManager.NameNotFoundException) {
            return emptyList()
        } catch (e: RuntimeException) {
            Log.w(TAG, "Could not read permissions of $packageName", e)
            return emptyList()
        }
        val permissions = info.requestedPermissions.orEmpty().filter { it.startsWith("android.") }.map { it.substringAfterLast('.') }
        val roles = info.services.orEmpty().mapNotNull { it.permission }.filter { it.startsWith("android.permission.BIND_") }
        return permissions + roles
    }

    /** Package name to ability bits: browsers, launchers, mail apps and so on say so through their intents. */
    fun abilities(pm: PackageManager): Map<String, Int> {
        val out = HashMap<String, Int>()
        fun note(ability: Int, intent: Intent) {
            try {
                for (info in pm.queryIntentActivities(intent, PackageManager.MATCH_ALL)) {
                    out.merge(info.activityInfo.packageName, ability, Int::or)
                }
            } catch (e: RuntimeException) {
                Log.w(TAG, "Could not look up apps for $intent", e)
            }
        }
        fun main(category: String) = Intent(Intent.ACTION_MAIN).addCategory("android.intent.category.$category")
        val web = Intent(Intent.ACTION_VIEW, Uri.parse("http://example.com")).addCategory(Intent.CATEGORY_BROWSABLE)
        note(AppCategoryRules.CAN_BROWSE, web)
        note(AppCategoryRules.IS_LAUNCHER, main("HOME"))
        note(AppCategoryRules.CAN_DIAL, Intent(Intent.ACTION_DIAL))
        note(AppCategoryRules.CAN_SMS, Intent(Intent.ACTION_SENDTO, Uri.parse("smsto:1")))
        note(AppCategoryRules.CAN_SMS, main("APP_MESSAGING"))
        note(AppCategoryRules.CAN_MAIL, Intent(Intent.ACTION_SENDTO, Uri.parse("mailto:a@example.com")))
        note(AppCategoryRules.CAN_MAIL, main("APP_EMAIL"))
        note(AppCategoryRules.CAN_CAPTURE, Intent("android.media.action.IMAGE_CAPTURE"))
        note(AppCategoryRules.CAN_MAP, Intent(Intent.ACTION_VIEW, Uri.parse("geo:0,0")))
        note(AppCategoryRules.CAN_MAP, main("APP_MAPS"))
        note(AppCategoryRules.IS_MUSIC, main("APP_MUSIC"))
        note(AppCategoryRules.IS_GALLERY, main("APP_GALLERY"))
        note(AppCategoryRules.IS_CALENDAR, main("APP_CALENDAR"))
        note(AppCategoryRules.IS_CALCULATOR, main("APP_CALCULATOR"))
        note(AppCategoryRules.IS_WEATHER, main("APP_WEATHER"))
        note(AppCategoryRules.IS_CONTACTS, main("APP_CONTACTS"))
        note(AppCategoryRules.IS_FILES, main("APP_FILES"))
        return out
    }
}

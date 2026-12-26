package app.lawnchair.categorization.stages

import android.content.Context
import android.util.Log
import app.lawnchair.categorization.learning.PersonalModel
import app.lawnchair.categorization.learning.UserCorrectionLearner
import app.lawnchair.categorization.llm.LLMLogger
import app.lawnchair.categorization.rules.AppCategoryRules
import app.lawnchair.categorization.rules.AppTraits
import app.lawnchair.data.apps.AppInfo
import app.lawnchair.data.tab.TabDao
import app.lawnchair.data.tab.entities.AppTab
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.MappedByteBuffer
import java.nio.channels.FileChannel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.tensorflow.lite.Interpreter

/**
 * On-device ML categorizer using TensorFlow Lite.
 *
 * This is Stage 2 of categorization (between LLM and built-in),
 * running fully offline without requiring an API key.
 *
 * When a trained TFLite model is present at assets/ml/autocat_categorizer.tflite,
 * it uses neural inference. Otherwise it uses [AppCategoryRules]. What the user's own
 * placements say ([UserCorrectionLearner]) goes before both.
 *
 * Model format (when present):
 *   Input:  float[1][INPUT_SIZE]  — character-frequency feature vector
 *   Output: float[1][CATEGORY_COUNT] — category probability distribution
 *
 * Confidence: 0.60 (medium — lower than LLM, higher than built-in fallback)
 */
class MLCategorizer(
    private val context: Context,
    private val categoryDao: TabDao,
) : AutoCloseable {
    private val lock = Any()
    private val personalLearner by lazy { UserCorrectionLearner.getInstance(context, categoryDao) }
    private var loadedInterpreter: Interpreter? = null
    private var loadAttempted = false
    private var closed = false

    // ─── TFLite model loading ───────────────────────────────────────────────

    /**
     * Returns the interpreter, loading it on first use. Loading happens at most once, and only
     * from callers already on [Dispatchers.IO] (all public entry points are). Returns null
     * when the model asset doesn't exist, which is the case in builds that don't ship one.
     */
    private fun interpreter(): Interpreter? = synchronized(lock) {
        if (!loadAttempted && !closed) {
            loadAttempted = true
            loadedInterpreter = tryLoadModel()
        }
        loadedInterpreter
    }

    private fun tryLoadModel(): Interpreter? {
        if (context.assets.list(MODEL_ASSET_DIR)?.contains(MODEL_ASSET_NAME) != true) {
            Log.i(TAG, "No TFLite model in assets – using the rules")
            return null
        }
        return try {
            val modelBuffer = loadModelFromAssets() ?: return null
            Interpreter(modelBuffer).also { Log.d(TAG, "TFLite model loaded from assets") }
        } catch (e: Exception) {
            Log.w(TAG, "TFLite model failed to load – using the rules: ${e.message}")
            null
        }
    }

    private fun loadModelFromAssets(): MappedByteBuffer? {
        val file = File(context.cacheDir, "autocat_model_tmp.tflite")
        return try {
            context.assets.openFd(MODEL_ASSET_PATH).use { assetFd ->
                assetFd.createInputStream().use { inputStream ->
                    file.outputStream().use { out -> inputStream.copyTo(out) }
                }
            }
            file.inputStream().use { input ->
                input.channel.map(FileChannel.MapMode.READ_ONLY, 0, file.length())
            }
        } catch (e: Exception) {
            LLMLogger.logWarning("MLCategorizer", "MODEL_LOAD", "TFLite model could not be read from assets, using the rules", mapOf("error" to (e.message ?: "unknown")))
            null
        } finally {
            file.delete()
        }
    }

    /** Releases the TFLite interpreter. The rules keep working afterwards. */
    override fun close() {
        synchronized(lock) {
            closed = true
            loadedInterpreter?.close()
            loadedInterpreter = null
        }
    }

    // ─── Batch categorize ──────────────────────────────────────────────────

    /** Places apps by the user's own habits, then the others by the model or the rules. */
    suspend fun categorizeBatch(apps: List<AppInfo>): Int = place(apps, learnedOnly = false)

    /**
     * Places only the apps whose tab follows from where the user keeps similar ones. Runs before
     * the LLM: the user's own order beats a general opinion, and nothing has to leave the phone.
     */
    suspend fun categorizeLearned(apps: List<AppInfo>): Int = place(apps, learnedOnly = true)

    suspend fun categorize(appInfo: AppInfo): Boolean = place(listOf(appInfo), learnedOnly = false) > 0

    private suspend fun place(apps: List<AppInfo>, learnedOnly: Boolean): Int = withContext(Dispatchers.IO) {
        val tabNames = categoryDao.getVisibleCustomCategories().map { it.name }
        if (tabNames.isEmpty() || apps.isEmpty()) return@withContext 0
        val personal = personalLearner.personalModel(tabNames)
        val usesModel = !learnedOnly && interpreter() != null
        val abilities = if (learnedOnly) emptyMap() else AppTraits.abilities(context.packageManager)

        val appTabs = apps.mapNotNull { app ->
            currentCoroutineContext().ensureActive()
            val learned = personal?.predict(
                app.label,
                app.packageName,
                app.category ?: -1,
                if (learnedOnly) PersonalModel.CLEAR else PersonalModel.UNSURE,
            )
            if (learned != null) {
                return@mapNotNull AppTab(
                    packageName = app.packageName,
                    tabName = learned.tabName,
                    subCategory = learned.subCategory,
                    confidence = learned.confidence,
                    source = AppTab.SOURCE_ML,
                    isUserOverride = false,
                    reasoning = learned.reason,
                )
            }
            if (learnedOnly) return@mapNotNull null
            val tabName = classify(app, tabNames, abilities[app.packageName] ?: 0) ?: return@mapNotNull null
            AppTab(
                packageName = app.packageName,
                tabName = tabName,
                confidence = CONFIDENCE_ML,
                source = AppTab.SOURCE_ML,
                isUserOverride = false,
                reasoning = if (usesModel) "On-device ML model" else "Name and features of the app",
            )
        }

        if (appTabs.isNotEmpty()) {
            categoryDao.insertAppCategories(appTabs)
        }
        appTabs.size
    }

    // ─── Classification ─────────────────────────────────────────────────────

    private fun classify(appInfo: AppInfo, availableTabs: List<String>, abilities: Int): String? {
        interpreter()?.let { interp ->
            val result = runTFLiteInference(interp, appInfo, availableTabs)
            if (result != null) return result
        }
        return rulesClassify(appInfo, availableTabs, abilities)
    }

    // ─── TFLite inference ───────────────────────────────────────────────────

    private fun runTFLiteInference(
        interp: Interpreter,
        appInfo: AppInfo,
        availableTabs: List<String>,
    ): String? {
        return try {
            // Interpreter isn't thread-safe, and close() may race with a running request
            synchronized(lock) {
                val inputBuffer = buildFeatureVector(appInfo)
                val outputBuffer = ByteBuffer.allocateDirect(CATEGORY_COUNT * 4)
                    .apply { order(ByteOrder.nativeOrder()) }

                interp.run(inputBuffer, outputBuffer)

                outputBuffer.rewind()
                val probabilities = FloatArray(CATEGORY_COUNT) { outputBuffer.float }

                val bestIndex = probabilities.indices.maxByOrNull { probabilities[it] } ?: return null
                if (probabilities[bestIndex] < TFLITE_MIN_CONFIDENCE) return null

                val predictedCategory = MODEL_CATEGORIES.getOrNull(bestIndex) ?: return null
                findBestMatchingTab(predictedCategory, availableTabs)
            }
        } catch (e: Exception) {
            Log.w(TAG, "TFLite inference failed for ${appInfo.packageName}: ${e.message}")
            LLMLogger.logWarning("MLCategorizer", "TFLITE_INFERENCE", "TFLite inference failed, falling back to the rules", mapOf("package" to appInfo.packageName, "error" to (e.message ?: "unknown")))
            null
        }
    }

    /**
     * Builds a fixed-length character-frequency feature vector for the model.
     * Encodes the app label and package name as a float[INPUT_SIZE] buffer.
     */
    private fun buildFeatureVector(appInfo: AppInfo): ByteBuffer {
        val buffer = ByteBuffer.allocateDirect(INPUT_SIZE * 4)
            .apply { order(ByteOrder.nativeOrder()) }

        val text = "${appInfo.label} ${appInfo.packageName}".lowercase()
        val freq = FloatArray(INPUT_SIZE)

        // Character frequency features (a-z = indices 0-25, 0-9 = indices 26-35)
        for (ch in text) {
            val idx = when {
                ch in 'a'..'z' -> ch - 'a'
                ch in '0'..'9' -> 26 + (ch - '0')
                else -> -1
            }
            if (idx >= 0) freq[idx] = (freq[idx] + 1f / text.length.coerceAtLeast(1))
        }

        freq.forEach { buffer.putFloat(it) }
        buffer.rewind()
        return buffer
    }

    // ─── Rules, when there is no model ──────────────────────────────────────

    private fun rulesClassify(appInfo: AppInfo, availableTabs: List<String>, abilities: Int): String? {
        val result = AppCategoryRules.classify(appInfo.packageName, appInfo.label, appInfo.category ?: -1, abilities)
        if (result == null || result.confidence < RULES_MIN_CONFIDENCE) return null
        return AppTraits.tabFor(result.category, availableTabs)
    }

    /**
     * Maps a predicted category to the closest matching user-defined tab.
     * Uses simple substring matching — e.g., "Social" matches "Social Media".
     */
    private fun findBestMatchingTab(predicted: String, tabs: List<String>): String? {
        // Exact match first
        tabs.firstOrNull { it.equals(predicted, ignoreCase = true) }?.let { return it }
        // Partial match: tab contains predicted OR predicted contains tab
        tabs.firstOrNull { tab ->
            tab.contains(predicted, ignoreCase = true) ||
                predicted.contains(tab, ignoreCase = true)
        }?.let { return it }
        return null
    }

    companion object {
        private const val TAG = "MLCategorizer"
        private const val MODEL_ASSET_DIR = "ml"
        private const val MODEL_ASSET_NAME = "autocat_categorizer.tflite"
        private const val MODEL_ASSET_PATH = "$MODEL_ASSET_DIR/$MODEL_ASSET_NAME"
        private const val CONFIDENCE_ML = 0.60f
        private const val TFLITE_MIN_CONFIDENCE = 0.50f
        private const val RULES_MIN_CONFIDENCE = 0.60f

        // Feature vector size — must match the model's input shape
        private const val INPUT_SIZE = 36 // 26 letters + 10 digits

        // Category labels — must match the model's output order
        val MODEL_CATEGORIES = listOf(
            "Social", "Entertainment", "Productivity", "Games",
            "Photography", "Music", "News", "Navigation",
            "Finance", "Health", "Shopping", "Education",
            "Communication", "Tools",
        )
        private val CATEGORY_COUNT = MODEL_CATEGORIES.size

        /**
         * Search synonyms: category → words people type to find it. Not used for sorting apps;
         * see [AppCategoryRules] for that.
         */
        val KEYWORD_RULES: Map<String, List<String>> = linkedMapOf(
            "Social" to listOf(
                "instagram", "facebook", "twitter", "tiktok", "snapchat",
                "pinterest", "reddit", "tumblr", "linkedin", "discord",
                "telegram", "whatsapp", "signal", "mastodon", "threads",
                "social", "dating", "tinder", "bumble", "hinge",
            ),
            "Communication" to listOf(
                "messenger", "messages", "sms", "chat", "email",
                "gmail", "outlook", "mail", "slack", "teams",
                "zoom", "meet", "skype", "viber", "hangouts",
                "inbox", "mms", "communicate",
            ),
            "Music" to listOf(
                "spotify", "music", "soundcloud", "pandora", "deezer",
                "tidal", "amazon music", "youtube music", "shazam",
                "podcast", "audible", "radio", "tunein", "lastfm",
            ),
            "Entertainment" to listOf(
                "netflix", "hulu", "disney", "hbo", "paramount",
                "youtube", "twitch", "peacock", "video", "stream",
                "crunchyroll", "funimation", "pluto", "tubi",
                "entertainment", "watch", "movie", "tv",
            ),
            "Games" to listOf(
                "game", "games", "gaming", "puzzle", "chess",
                "candy", "clash", "minecraft", "roblox", "fortnite",
                "pokemon", "play store game", "arcade", "rpg",
                ".game", "casino", "slot", "sudoku",
            ),
            "Photography" to listOf(
                "camera", "photo", "gallery", "pictures", "snapseed",
                "lightroom", "vsco", "picsart", "facetune", "lens",
                "portrait", "filter", "image editor", "screenshot",
            ),
            "Navigation" to listOf(
                "maps", "gps", "navigation", "waze", "uber",
                "lyft", "transit", "directions", "compass", "radar",
                "traffic", "mapbox", "here maps",
            ),
            "Finance" to listOf(
                "bank", "finance", "wallet", "pay", "paypal",
                "venmo", "cashapp", "robinhood", "mint", "coinbase",
                "crypto", "bitcoin", "stocks", "invest", "budget",
                "insurance", "tax", "expense",
            ),
            "Health" to listOf(
                "health", "fitness", "workout", "gym", "run",
                "yoga", "meditation", "sleep", "diet", "calories",
                "doctor", "medical", "pharmacy", "strava", "fitbit",
                "myfitnesspal", "headspace", "calm",
            ),
            "Shopping" to listOf(
                "amazon", "shop", "shopping", "ebay", "etsy",
                "aliexpress", "walmart", "target", "store", "buy",
                "market", "deals", "coupon", "order",
            ),
            "Productivity" to listOf(
                "calendar", "todo", "notes", "task", "reminder",
                "notion", "trello", "asana", "evernote", "onenote",
                "office", "word", "excel", "sheets", "docs",
                "pdf", "scanner", "productivity", "planner",
            ),
            "Education" to listOf(
                "learn", "study", "education", "school", "course",
                "duolingo", "khan", "coursera", "udemy", "quiz",
                "language", "math", "tutor", "university",
            ),
            "News" to listOf(
                "news", "article", "feed", "rss", "headlines",
                "bbc", "cnn", "nytimes", "guardian", "flipboard",
                "pocket", "feedly",
            ),
            "Tools" to listOf(
                "tool", "utility", "settings", "system", "battery",
                "cleaner", "antivirus", "vpn", "file manager",
                "calculator", "flashlight", "clock", "timer",
                "backup", "launcher", "keyboard",
            ),
        )
    }
}

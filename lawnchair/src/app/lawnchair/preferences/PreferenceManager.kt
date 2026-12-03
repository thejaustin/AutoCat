/*
 * Copyright 2022, Lawnchair
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package app.lawnchair.preferences

import android.content.Context
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import app.lawnchair.AutoCatLauncher
import app.lawnchair.font.FontCache
import app.lawnchair.util.getApkVersionComparison
import app.lawnchair.util.isGestureNavContractCompatible
import app.lawnchair.util.isOnePlusStock
import com.android.launcher3.InvariantDeviceProfile
import com.android.launcher3.InvariantDeviceProfile.INDEX_DEFAULT
import com.android.launcher3.LauncherAppState
import com.android.launcher3.dagger.ApplicationContext
import com.android.launcher3.dagger.LauncherAppComponent
import com.android.launcher3.dagger.LauncherAppSingleton
import com.android.launcher3.icons.LauncherIcons
import com.android.launcher3.model.DeviceGridState
import com.android.launcher3.util.ComponentKey
import com.android.launcher3.util.DaggerSingletonObject
import com.android.launcher3.util.DisplayController
import com.android.launcher3.util.Executors
import com.android.launcher3.util.SafeCloseable
import com.android.quickstep.RecentsModel
import com.google.android.msdl.data.model.FeedbackLevel
import com.google.android.msdl.domain.MSDLPlayer
import javax.inject.Inject
import kotlinx.coroutines.launch

@LauncherAppSingleton
class PreferenceManager @Inject constructor(@ApplicationContext private val context: Context) :
    BasePreferenceManager(context),
    SafeCloseable {
    private val idp get() = InvariantDeviceProfile.INSTANCE.get(context)
    private val dc get() = DisplayController.INSTANCE.get(context)
    private val mRecentsModel get() = RecentsModel.INSTANCE.get(context)
    private val las get() = LauncherAppState.INSTANCE.get(context)
    private val reloadIcons: () -> Unit = {
        mRecentsModel.onThemeChanged()
        Executors.MODEL_EXECUTOR.execute {
            // All of this is like refreshAndReloadLauncher in ModelInitializer
            LauncherIcons.clearPool(context)
            las.iconCache.clearMemoryCache()
            las.iconCache.updateIconParams(idp.fillResIconDpi, idp.iconBitmapSize)
            las.model.forceReload()
        }
    }
    private val reloadGrid: () -> Unit = { idp.onPreferencesChanged(context) }

    private val deviceType = dc.info.deviceType

    private val recreate = {
        AutoCatLauncher.instance?.recreateIfNotScheduled()
        Unit
    }

    val iconPackPackage = StringPref("pref_iconPackPackage", "", reloadIcons)
    val themedIconPackPackage = StringPref("pref_themedIconPackPackage", "", reloadIcons)
    val allowRotation = BoolPref("pref_allowRotation", false)

    /** Enables motion-driven interactions that use the device's motion sensors. */
    val motionEnabled = BoolPref("pref_motionEnabled", false)

    /** Enables tilt-to-page gestures while rearranging home-screen items. */
    val panToMoveEnabled = BoolPref("pref_panToMoveEnabled", false)

    /** Controls how far a motion reading must move toward the gesture threshold. */
    val panToMoveSensitivity = FloatPref("pref_panToMoveSensitivity", 0.5f)
    val wrapAdaptiveIcons = BoolPref("prefs_wrapAdaptive", true)
    val transparentIconBackground = BoolPref("prefs_transparentIconBackground", false)
    val shadowBGIcons = BoolPref("pref_shadowBGIcons", true)
    val addIconToHome = BoolPref("pref_add_icon_to_home", true)

    private val isPhone: Boolean get() = deviceType == InvariantDeviceProfile.TYPE_PHONE
    private val isTablet: Boolean get() = deviceType == InvariantDeviceProfile.TYPE_TABLET
    private val isFoldable: Boolean get() = deviceType == InvariantDeviceProfile.TYPE_MULTI_DISPLAY
    private val isDesktop: Boolean get() = deviceType == InvariantDeviceProfile.TYPE_DESKTOP

    val calculatedGridSpec = when {
        // This grid configuration is perfect for Phone, tested against Pixel 7,
        // alternative dense configuration can be 5x5x7
        isPhone -> LayoutConfig(4, 4, 6)

        // This grid configuration is perfect for Tablet, tested against Pixel Tablet
        isTablet -> LayoutConfig(6, 6, 5)

        // This grid configuration is perfect for Foldable, tested against Pixel 10 Pro Fold
        // Note: Hotseat column is 4 when folded, unfolded uses hotseatColumns + 2 or higher number
        // defined in numExtendedHotseatIcons from device profile
        isFoldable -> LayoutConfig(4, 4, 6, 6)

        // This grid configuration is not tested against actual desktop devices,
        // but tablet configuration works perfectly when displayed via emulator
        isDesktop -> LayoutConfig(6, 6, 5)

        // This grid configuration is the fallback for all devices type, this shouldn't be possible
        else -> LayoutConfig(4, 4, 7)
    }

    val hotseatColumns = IntPref("pref_hotseatColumns", calculatedGridSpec.hotseatColumns, reloadGrid)
    val hotseatColumnsUnfolded = IntPref("pref_hotseatColumnsUnfolded", calculatedGridSpec.hotseatColumnsUnfolded, reloadGrid)
    val hotseatRows = IntPref("pref_hotseatRows", 1, reloadGrid)
    val dockPages = IntPref("pref_dockPages", 1, reloadGrid)
    val workspaceColumns = IntPref("pref_workspaceColumns", calculatedGridSpec.workspaceColumns)
    val workspaceRows = IntPref("pref_workspaceRows", calculatedGridSpec.workspaceRows)
    val workspaceIncreaseMaxGridSize = BoolPref("pref_workspace_increase_max_grid_size", false)
    val folderRows = IdpIntPref("pref_folderRows", { numFolderRows[INDEX_DEFAULT] }, reloadGrid)

    val drawerOpacity = FloatPref("pref_drawerOpacity", .5f, recreate)
    val coloredBackgroundLightness = FloatPref("pref_coloredBackgroundLightness", 1F)
    val feedProvider = StringPref("pref_feedProvider", "")
    val ignoreFeedWhitelist = BoolPref("pref_ignoreFeedWhitelist", false)
    val launcherTheme = StringPref("pref_launcherTheme", "system")
    val overrideWindowCornerRadius = BoolPref("pref_overrideWindowCornerRadius", false, recreate)
    val windowCornerRadius = IntPref("pref_windowCornerRadius", 80, recreate)
    val autoLaunchRoot = BoolPref("pref_autoLaunchRoot", false)
    val wallpaperScrolling = BoolPref("pref_wallpaperScrolling", true)
    val infiniteScrolling = BoolPref("pref_infiniteScrolling", false)
    val enableDebugMenu = BoolPref("pref_enableDebugMenu", false)
    val vibrationFeedbackLevel: IntPref = IntPref(
        "pref_vibrationFeedbackLevel",
        FeedbackLevel.DEFAULT.ordinal,
    ) {
        normalizeVibrationFeedbackLevel()
    }
    val customAppName = object : MutableMapPref<ComponentKey, String>("pref_appNameMap", reloadGrid) {
        override fun flattenKey(key: ComponentKey) = key.toString()
        override fun unflattenKey(key: String) = ComponentKey.fromString(key)!!
        override fun flattenValue(value: String) = value
        override fun unflattenValue(value: String) = value
    }

    val recentActionOrder = StringPref("pref_recentActionOrder", "0,1,2,3,4", recreate)

    /** Task switcher card header: "pixel" centres icon and title, "oneui" puts them at the start above the card. */
    val switcherHeaderStyle = StringPref("pref_switcherHeaderStyle", "pixel")

    /** What holding a switcher card does: "menu", "split", "popup" or "appinfo". */

    // "carousel" (Pixel) or "grid" (One UI Good Lock style: two rows that scroll sideways)
    val switcherLayout = StringPref("pref_switcherLayout", "carousel")

    // Shows the app name next to its icon above each card
    val switcherShowLabel = BoolPref("pref_switcherShowLabel", true)

    // Keeps an outlined Close all pill fixed at the bottom instead of past the last card
    val switcherCloseAllPill = BoolPref("pref_switcherCloseAllPill", false)

    // Outlined "N active apps" pill above the grid
    val switcherActiveAppsPill = BoolPref("pref_switcherActiveAppsPill", true)
    val switcherGridCloseAll = BoolPref("pref_switcherGridCloseAll", true)
    val switcherOverflowMenu = BoolPref("pref_switcherOverflowMenu", false)
    val switcherSwapPills = BoolPref("pref_switcherSwapPills", false)

    // Grid rows: "2" or "3"
    val switcherGridRows = StringPref("pref_switcherGridRows", "2")

    // One UI mini mode: smaller cards that sit at the bottom, within thumb reach
    val switcherMiniMode = BoolPref("pref_switcherMiniMode", false)

    // Background blur strength: "none", "soft" or "strong"
    val switcherBlur = StringPref("pref_switcherBlur", "strong")

    val switcherLongPress = StringPref("pref_switcherLongPress", "menu")

    // OEM / theme preset: "pixel", "oneui", "oxygen", "hyperos", "slim"
    val switcherThemePreset = StringPref("pref_switcherThemePreset", "pixel")

    // Card size: "compact", "standard", "large"
    val switcherCardSize = StringPref("pref_switcherCardSize", "standard")

    // Quick search/filter toggle in the task switcher
    val switcherShowSearch = BoolPref("pref_switcherShowSearch", true)

    // Comma-separated package names pinned/locked in the task switcher so Clear all skips them
    val switcherLockedPackages = StringPref("pref_switcherLockedPackages", "")

    private val fontCache = FontCache.INSTANCE.get(context)
    val fontWorkspace = FontPref("pref_workspaceFont", fontCache.uiText, recreate)
    val fontHeading = FontPref("pref_fontHeading", fontCache.uiRegular, recreate)
    val fontHeadingMedium = FontPref("pref_fontHeadingMedium", fontCache.uiMedium, recreate)
    val fontBody = FontPref("pref_fontBody", fontCache.uiText, recreate)
    val fontBodyMedium = FontPref("pref_fontBodyMedium", fontCache.uiTextMedium, recreate)

    // TODO REMOVE
    val deviceSearch = BoolPref("device_search", false, recreate)
    val searchResultShortcuts = BoolPref("pref_searchResultShortcuts", false)
    val searchResultPeople = BoolPref("pref_searchResultPeople", false, recreate)
    val searchResultPixelTips = BoolPref("pref_searchResultPixelTips", false)
    val searchResultSettings = BoolPref("pref_searchResultSettings", false)
    val searchResultCalculator = BoolPref("pref_searchResultCalculator", false)

    val searchResultApps = BoolPref("pref_searchResultApps", true, recreate)
    val searchResultFilesToggle = BoolPref("pref_searchResultFiles", false, recreate)
    val searchResultAllFiles = BoolPref("pref_searchResultAllFiles", false, recreate)
    val searchResultAudio = BoolPref("pref_searchResultAudio", false, recreate)
    val searchResultVisualMedia = BoolPref("pref_searchResultVisualMedia", false, recreate)
    val searchResultStartPageSuggestion = BoolPref("pref_searchResultStartPageSuggestion", true, recreate)
    val searchResultSettingsEntry = BoolPref("pref_searchResultSettingsEntry", false, recreate)
    val searchResulRecentSuggestion = BoolPref("pref_searchResultRecentSuggestion", false, recreate)

    val allAppBulkIconLoading = BoolPref("pref_allapps_bulk_icon_loading", false, recreate)

    val themedIcons = BoolPref("themed_icons", false, reloadIcons)
    val drawerThemedIcons = BoolPref("drawer_themed_icons", false, reloadIcons)

    val hotseatQsbCornerRadius = FloatPref("pref_hotseatQsbCornerRadius", 1F, recreate)
    val hotseatQsbAlpha = IntPref("pref_searchHotseatTranparency", 100, recreate)
    val hotseatQsbStrokeWidth = FloatPref("pref_searchStrokeWidth", 0F, recreate)
    val hotseatBG = BoolPref("pref_hotseatBG", false, recreate)
    val hotseatBGHorizontalInsetLeft = IntPref("pref_hotseatBGHRinsetLeft", 0, recreate)
    val hotseatBGVerticalInsetTop = IntPref("pref_hotseatBGVRinsetTop", 0, recreate)
    val hotseatBGHorizontalInsetRight = IntPref("pref_hotseatBGHRinsetRight", 0, recreate)
    val hotseatBGVerticalInsetBottom = IntPref("pref_hotseatBGVRinsetBottom", 0, recreate)

    val hotseatBGAlpha = IntPref("pref_hotseatBGTransparency", 100, recreate)

    val enableWallpaperBlur = BoolPref("pref_enableWallpaperBlur", false, recreate)
    val wallpaperBlur = IntPref("pref_wallpaperBlur", 25, recreate)
    val wallpaperBlurFactorThreshold = FloatPref("pref_wallpaperBlurFactor", 3.0F, recreate)

    val drawerList = BoolPref("pref_drawerList", true, recreate)
    val folderApps = BoolPref("pref_hideFolderApps", true, reloadGrid)

    // AutoCat: Work apps settings
    val showWorkTab = BoolPref("pref_showWorkTab", false, recreate)
    val hideWorkApps = BoolPref("pref_hideWorkApps", false, recreate)

    // AutoCat: Category tabs settings
    val useAppTabs = BoolPref("pref_useAppTabs", true, recreate)
    val smartCategoriesOnboardingCompleted = BoolPref("pref_smartCategoriesOnboardingCompleted", false, {})

    // AutoCat: LLM API keys
    val llmGoogleAIKey = StringPref("pref_llmGoogleAIKey", "", {})
    val llmClaudeKey = StringPref("pref_llmClaudeKey", "", {})
    val llmOpenAIKey = StringPref("pref_llmOpenAIKey", "", {})
    val llmPerplexityKey = StringPref("pref_llmPerplexityKey", "", {})
    val llmProviderPreference = StringPref("pref_llmProvider", "google_ai", {})
    val localEndpointEnabled = BoolPref("pref_localEndpointEnabled", false, {})
    val localEndpointUrl = StringPref("pref_localEndpointUrl", "http://localhost:11434/v1", {})
    val localEndpointModelId = StringPref("pref_localEndpointModelId", "", {})
    val localCustomModelPath = StringPref("pref_localCustomModelPath", "", {})
    val selectedLocalModelId = StringPref("pref_selectedLocalModelId", "", {})
    val llmUseLocalModel = BoolPref("pref_llmUseLocalModel", false, {})
    val settingsIconStylePreview = IntPref("pref_settingsIconStylePreview", 0, recreate)
    val llmPromptLanguage = StringPref("pref_llmPromptLanguage", "en", {})
    val llmOnlyOnWifi = BoolPref("pref_llmOnlyOnWifi", false, {})
    val llmOnlyWhileCharging = BoolPref("pref_llmOnlyWhileCharging", false, {})
    val llmMinBatteryLevel = IntPref("pref_llmMinBatteryLevel", 20, {})
    val llmAutoSelectBestModel = BoolPref("pref_llmAutoSelectBestModel", false, {})
    val archivalMethod = StringPref("pref_archivalMethod", "default", {})

    // AutoCat: privileged backend selector (see app.lawnchair.backend.BackendSelector)
    val backendMode = StringPref("pref_backendMode", "Automatic", {})
    val backendRootEnabled = BoolPref("pref_backendRootEnabled", true, {})
    val backendShizukuPlusEnabled = BoolPref("pref_backendShizukuPlusEnabled", true, {})
    val backendShizukuEnabled = BoolPref("pref_backendShizukuEnabled", true, {})
    val backendDhizukuEnabled = BoolPref("pref_backendDhizukuEnabled", true, {})
    val backendAccessibilityEnabled = BoolPref("pref_backendAccessibilityEnabled", true, {})
    val enableWidgetStacks = BoolPref("pref_enableWidgetStacks", false, recreate)
    val settingsCardRadius = IntPref("pref_settingsCardRadius", 24, recreate)

    // AutoCat: LLM model selection
    val llmGoogleAIModel = StringPref("pref_llmGoogleAIModel", "gemini-4-hydrogen", {})
    val llmClaudeModel = StringPref("pref_llmClaudeModel", "claude-haiku-5-5", {})
    val llmOpenAIModel = StringPref("pref_llmOpenAIModel", "gpt-6-luna", {})
    val llmPerplexityModel = StringPref("pref_llmPerplexityModel", "perplexity/sonar", {})

    // AutoCat: Local organization learning & opt-in anonymized training contribution
    val autoCatLearnFromFolderMoves = BoolPref("pref_autoCatLearnFromFolderMoves", true, {})
    val autoCatAllowModelTraining = BoolPref("pref_autoCatAllowModelTraining", false, {})
    val autoCatAllowCustomOrgTraining = BoolPref("pref_autoCatAllowCustomOrgTraining", false, {})

    // AutoCat: Batch processing settings
    val llmEnableBatching = BoolPref("pref_llmEnableBatching", true, {})
    val llmBatchSize = IntPref("pref_llmBatchSize", 0, {}) // 0 = auto-calculate

    // AutoCat: Folder sync settings
    val autoCatSyncFolders = BoolPref("pref_autoCatSyncFolders", true, {})
    val autoCatFolderSyncMode = StringPref("pref_autoCatFolderSyncMode", "DRAWER", {})

    // AutoCat: App tabs in app drawer
    val autoCatUseTabs = BoolPref("pref_autoCatUseTabs", false, recreate)

    // AutoCat: Default drawer launch tab name ("" means All Apps)
    val autoCatDefaultDrawerTab = StringPref("pref_autoCatDefaultDrawerTab", "", {})

    // AutoCat: Developer mode
    val autoCatDevMode = BoolPref("pref_autoCatDevMode", false, {})

    // AutoCat: GenAI Folder Naming
    val autoCatGenAIFolderNaming = BoolPref("pref_autoCatGenAIFolderNaming", true, {})

    // AutoCat: Smart Dock

    // AutoCat: PWA App Drawer Integration
    val autoCatPwaIntegrationEnabled = BoolPref("pref_autoCatPwaIntegrationEnabled", true, recreate)

    // AutoCat: Zen Mode
    val autoCatEnableZenMode = BoolPref("pref_autoCatEnableZenMode", false, recreate)

    // AutoCat: Rate limiting
    val autoCatEnableRateLimiting = BoolPref("pref_autoCatEnableRateLimiting", false, {})

    // AutoCat: Predictive Archive Threshold (days unused)
    val predictiveArchiveThreshold = IntPref("pref_predictiveArchiveThreshold", 30, {})

    // AutoCat: Circuit Breaker settings
    val circuitBreakerEnabled = BoolPref("pref_circuitBreakerEnabled", true, {})
    val circuitBreakerFailureThreshold = IntPref("pref_circuitBreakerFailureThreshold", 3, {})
    val circuitBreakerTimeoutMs = LongPref("pref_circuitBreakerTimeoutMs", 60_000L, {})
    val circuitBreakerHalfOpenDurationMs = LongPref("pref_circuitBreakerHalfOpenDurationMs", 10_000L, {})

    // Advanced / Dev Options
    val hideQuickstepSettings = BoolPref("pref_hideQuickstepSettings", false)
    val hideSettingsWarnings = BoolPref("pref_hideSettingsWarnings", false)

    val recentsActionScreenshot = BoolPref("pref_recentsActionScreenshot", !isOnePlusStock)
    val recentsActionShare = BoolPref("pref_recentsActionShare", isOnePlusStock)
    val recentsActionLens = BoolPref("pref_recentsActionLens", true)
    val taskSwitcherTakeover = BoolPref("pref_taskSwitcherTakeover", false)
    val recentsActionClearAll = BoolPref("pref_clearAllAsAction", false)
    val recentsActionLocked = BoolPref("pref_lockedAsAction", false)
    val recentsTranslucentBackground = BoolPref("pref_recentsTranslucentBackground", false, recreate)
    val recentsTranslucentBackgroundAlpha = FloatPref("pref_recentTranslucentBackgroundAlpha", .8f, recreate)

    val hideVersionInfo = BoolPref("pref_hideVersionInfo", false)
    val pseudonymVersion = StringPref("pref_pseudonymVersion", "Bubble Tea")
    val enableGnc = BoolPref("pref_enableGnc", isGestureNavContractCompatible, recreate)
    val hasOpenedSettings = BoolPref("pref_hasOpenedSettings", false)

    val lawnchairMajorVersion = IntPref(
        "pref_lawnchairMajorVersion",
        context.getApkVersionComparison().first[0],
    )

    val forceIconMonochrome = BoolPref("pref_forceIconMonochrome", false)

    val settingsCategoryOrder = StringPref("pref_settingsCategoryOrder", "")
    val settingsCategoryVisibility = StringPref("pref_settingsCategoryVisibility", "")

    override fun close() = Unit

    /** AutoCat: rewrite stored LLM model ids that providers have retired. */
    private fun migrateDeprecatedLlmModels() {
        fun StringPref.replaceIf(retired: (String) -> Boolean, replacement: String) {
            if (retired(get())) set(replacement)
        }
        llmGoogleAIModel.replaceIf({ it.startsWith("gemini-1.") || it.startsWith("gemini-2.") }, "gemini-4-hydrogen")
        llmClaudeModel.replaceIf({ it.startsWith("claude-3") }, "claude-haiku-5-5")
        llmOpenAIModel.replaceIf({ it == "gpt-6.1-sol" }, "gpt-6.2-sol")
        llmOpenAIModel.replaceIf({ it == "gpt-6-astra" }, "gpt-6.2-astra")
        llmOpenAIModel.replaceIf(
            { it.startsWith("gpt-5") || it.startsWith("gpt-4") || it.startsWith("gpt-3.5") || it.startsWith("o1-") || it.startsWith("o3-") },
            "gpt-6-luna",
        )
        llmPerplexityModel.replaceIf({ it == "sonar" || it.startsWith("llama-") }, "perplexity/sonar")
        llmPerplexityModel.replaceIf({ it == "sonar-pro" }, "perplexity/sonar-pro")
        llmPerplexityModel.replaceIf({ it == "sonar-reasoning" }, "perplexity/sonar-reasoning-pro")
    }

    private fun normalizeVibrationFeedbackLevel() {
        val storedLevel = vibrationFeedbackLevel.get()
        val normalizedLevel = storedLevel.toFeedbackLevel().ordinal
        if (storedLevel != normalizedLevel) {
            vibrationFeedbackLevel.set(normalizedLevel)
        }
        MSDLPlayer.SYSTEM_FEEDBACK_LEVEL = FeedbackLevel.entries[normalizedLevel]
    }

    init {
        sp.registerOnSharedPreferenceChangeListener(this)
        migratePrefs(CURRENT_VERSION) { oldVersion ->
            if (oldVersion < 2) {
                val gridState = DeviceGridState(context).toProtoMessage()
                if (gridState.hotseatCount != -1) {
                    val colsAndRows = gridState.gridSize.split(",")
                    workspaceColumns.set(colsAndRows[0].toInt())
                    workspaceRows.set(colsAndRows[1].toInt())
                    hotseatColumns.set(gridState.hotseatCount)
                }
            }
        }
        migrateDeprecatedLlmModels()
        normalizeVibrationFeedbackLevel()
    }

    companion object {
        private const val CURRENT_VERSION = 2

        @JvmField
        val INSTANCE = DaggerSingletonObject(LauncherAppComponent::getPreferenceManager)

        @JvmStatic
        fun getInstance(context: Context) = INSTANCE.get(context)!!
    }
}

private fun Int.toFeedbackLevel() = FeedbackLevel.entries.getOrNull(this) ?: FeedbackLevel.DEFAULT

@Composable
fun preferenceManager() = PreferenceManager.getInstance(LocalContext.current)

/**
 * Grid layout configuration for a device's workspace.
 *
 * @param hotseatColumns The amount of column the dock can contain
 * @param workspaceColumns The amount of column the home screen can contain
 * @param workspaceRows The amount of row the home screen can contain
 * @param hotseatColumnsUnfolded The amount of column the dock can contain when unfolded (foldables only)
 */
data class LayoutConfig(
    /**
     * Hotseat columns refer to the amount of column the dock can contain.
     * For foldables, this is the folded (closed) state.
     */
    val hotseatColumns: Int,

    /**
     * Workspace columns refer to the amount of column the home screen can contain.
     */
    val workspaceColumns: Int,

    /**
     * Workspace rows refer to the amount of row the home screen can contain.
     */
    val workspaceRows: Int,

    /**
     * Hotseat columns when the foldable is in unfolded (opened) state.
     * For non-foldable devices, this must be equals to [hotseatColumns].
     */
    val hotseatColumnsUnfolded: Int = hotseatColumns,
)

package app.lawnchair.data.tab.entities

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Records when a user moves an app icon into a folder or reassigns its category in a way that
 * diverges from AutoCat's implemented organization.
 *
 * Differentiates two distinct signals:
 * - [TYPE_CANONICAL_CORRECTION]: User moved the app into another implemented AutoCat category.
 * - [TYPE_CUSTOM_ORGANIZATION]: User moved the app into a personal/custom folder outside the
 *   implemented taxonomy (e.g., "Gym", "Work", "Daily").
 *
 * Stored locally per user for immediate personalization (both LLM prompts and offline ML),
 * and optionally exported in anonymized form only when the user opts in via settings.
 */
@Entity(
    tableName = "user_organization_events",
    indices = [
        Index(value = ["package_name"]),
        Index(value = ["target_folder"]),
        Index(value = ["organization_type", "exported"]),
    ],
)
data class UserOrganizationEvent(
    @PrimaryKey(autoGenerate = true)
    val id: Int = 0,

    @ColumnInfo(name = "package_name")
    val packageName: String,

    @ColumnInfo(name = "app_name")
    val appName: String,

    @ColumnInfo(name = "android_category")
    val androidCategory: Int = -1,

    @ColumnInfo(name = "implemented_category")
    val implementedCategory: String?,

    @ColumnInfo(name = "implemented_source")
    val implementedSource: String?,

    @ColumnInfo(name = "implemented_provider")
    val implementedProvider: String?,

    @ColumnInfo(name = "implemented_model")
    val implementedModel: String?,

    @ColumnInfo(name = "target_folder")
    val targetFolder: String,

    @ColumnInfo(name = "surface")
    val surface: String,

    @ColumnInfo(name = "organization_type")
    val organizationType: String,

    @ColumnInfo(name = "timestamp")
    val timestamp: Long = System.currentTimeMillis(),

    @ColumnInfo(name = "exported")
    val exported: Boolean = false,
) {
    companion object {
        const val TYPE_CANONICAL_CORRECTION = "canonical_correction"
        const val TYPE_CUSTOM_ORGANIZATION = "custom_organization"

        const val SURFACE_DRAWER_FOLDER = "drawer_folder"
        const val SURFACE_HOME_FOLDER = "home_folder"
        const val SURFACE_SETTINGS_OVERRIDE = "settings_override"
    }
}

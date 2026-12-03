package app.lawnchair.data.tab.entities

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Records when a user customizes an app's display label along with an optional reason.
 *
 * Used locally by AutoCat's adaptive suggestion engine to learn label-shortening patterns
 * (for example, abbreviating long labels that wrap onto two lines) and optionally exported
 * in anonymized form only for non-personal reasons when the user explicitly opts in.
 */
@Entity(
    tableName = "app_rename_events",
    indices = [
        Index(value = ["package_name"]),
        Index(value = ["reason", "exported"]),
    ],
)
data class AppRenameEvent(
    @PrimaryKey(autoGenerate = true)
    val id: Int = 0,

    @ColumnInfo(name = "package_name")
    val packageName: String,

    @ColumnInfo(name = "original_label")
    val originalLabel: String,

    @ColumnInfo(name = "custom_label")
    val customLabel: String,

    @ColumnInfo(name = "original_length")
    val originalLength: Int,

    @ColumnInfo(name = "custom_length")
    val customLength: Int,

    @ColumnInfo(name = "reason")
    val reason: String,

    @ColumnInfo(name = "timestamp")
    val timestamp: Long = System.currentTimeMillis(),

    @ColumnInfo(name = "exported")
    val exported: Boolean = false,
) {
    companion object {
        const val REASON_OVERFLOW_WRAPS = "overflow_wraps"
        const val REASON_ABBREVIATION = "abbreviation"
        const val REASON_CLEANER_LABEL = "cleaner_label"
        const val REASON_PERSONAL = "personal"
        const val REASON_OTHER = "other"

        /**
         * Reasons eligible for opt-in anonymized training export.
         * [REASON_PERSONAL] is strictly excluded so private nicknames stay on-device.
         */
        val EXPORTABLE_REASONS: Set<String> = setOf(
            REASON_OVERFLOW_WRAPS,
            REASON_ABBREVIATION,
            REASON_CLEANER_LABEL,
        )
    }
}

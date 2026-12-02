package app.lawnchair.data.tab

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import app.lawnchair.data.tab.entities.AppTab
import app.lawnchair.data.tab.entities.CustomTab
import app.lawnchair.data.tab.entities.ModelAccuracy
import app.lawnchair.data.tab.entities.UserOrganizationEvent

/**
 * Room database for app tab assignments, custom tab management, accuracy/telemetry tracking,
 * and per-user folder organization learning.
 *
 * Database version: 9
 * - v9: Added latency/token telemetry columns to app_categories and model_accuracy;
 *       added user_organization_events table for local custom-folder learning & opt-in export
 * - v8: Added show_only_in_zen_mode to CustomTab entity
 * - v7: Added hide_in_zen_mode to CustomTab entity
 * - v6: Added ModelAccuracy entity for accuracy tracking
 * - v5: Added llm_provider and llm_model fields to AppTab entity
 */
@Database(
    entities = [
        AppTab::class,
        CustomTab::class,
        ModelAccuracy::class,
        UserOrganizationEvent::class,
    ],
    version = 9,
    exportSchema = false,
)
abstract class TabDatabase : RoomDatabase() {

    abstract fun categoryDao(): TabDao

    abstract fun accuracyDao(): AccuracyDao

    abstract fun userOrganizationDao(): UserOrganizationDao

    companion object {
        private const val DATABASE_NAME = "category_database"

        @Volatile
        private var instance: TabDatabase? = null

        val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE custom_categories ADD COLUMN hide_in_zen_mode INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE custom_categories ADD COLUMN show_only_in_zen_mode INTEGER NOT NULL DEFAULT 0")
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE app_categories ADD COLUMN last_latency_ms INTEGER")
                db.execSQL("ALTER TABLE app_categories ADD COLUMN last_prompt_tokens INTEGER")
                db.execSQL("ALTER TABLE app_categories ADD COLUMN last_completion_tokens INTEGER")

                db.execSQL("ALTER TABLE model_accuracy ADD COLUMN latency_ms INTEGER")
                db.execSQL("ALTER TABLE model_accuracy ADD COLUMN prompt_tokens INTEGER")
                db.execSQL("ALTER TABLE model_accuracy ADD COLUMN completion_tokens INTEGER")

                db.execSQL(
                    """
                    CREATE TABLE IF NOT EXISTS `user_organization_events` (
                        `id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL,
                        `package_name` TEXT NOT NULL,
                        `app_name` TEXT NOT NULL,
                        `android_category` INTEGER NOT NULL,
                        `implemented_category` TEXT,
                        `implemented_source` TEXT,
                        `implemented_provider` TEXT,
                        `implemented_model` TEXT,
                        `target_folder` TEXT NOT NULL,
                        `surface` TEXT NOT NULL,
                        `organization_type` TEXT NOT NULL,
                        `timestamp` INTEGER NOT NULL,
                        `exported` INTEGER NOT NULL
                    )
                    """.trimIndent(),
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_user_organization_events_package_name` " +
                        "ON `user_organization_events` (`package_name`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_user_organization_events_target_folder` " +
                        "ON `user_organization_events` (`target_folder`)",
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_user_organization_events_organization_type_exported` " +
                        "ON `user_organization_events` (`organization_type`, `exported`)",
                )
            }
        }

        fun getInstance(context: Context): TabDatabase {
            return instance ?: synchronized(this) {
                instance ?: buildDatabase(context).also { instance = it }
            }
        }

        private fun buildDatabase(context: Context): TabDatabase {
            return Room.databaseBuilder(
                context.applicationContext,
                TabDatabase::class.java,
                DATABASE_NAME,
            )
                .addMigrations(MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9)
                .fallbackToDestructiveMigration(dropAllTables = true)
                .allowMainThreadQueries()
                .addCallback(object : RoomDatabase.Callback() {
                    override fun onCreate(db: SupportSQLiteDatabase) {
                        super.onCreate(db)
                    }
                })
                .build()
        }

        @androidx.annotation.VisibleForTesting
        fun clearInstance() {
            instance?.close()
            instance = null
        }
    }
}

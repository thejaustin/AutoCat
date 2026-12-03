package app.lawnchair.data.tab

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import app.lawnchair.data.tab.entities.AppRenameEvent

/**
 * DAO for user app-label rename events used by adaptive label suggestions and optional
 * anonymized training exports.
 */
@Dao
interface AppRenameDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(event: AppRenameEvent)

    @Query("SELECT * FROM app_rename_events ORDER BY timestamp DESC")
    suspend fun getAllEvents(): List<AppRenameEvent>

    @Query("SELECT * FROM app_rename_events WHERE package_name = :packageName ORDER BY timestamp DESC LIMIT 1")
    suspend fun getLatestForPackage(packageName: String): AppRenameEvent?

    @Query(
        """
        SELECT * FROM app_rename_events
        WHERE exported = 0
        ORDER BY timestamp ASC
        LIMIT :limit
        """,
    )
    suspend fun getUnexportedEvents(limit: Int = 200): List<AppRenameEvent>

    @Query("UPDATE app_rename_events SET exported = 1 WHERE id IN (:ids)")
    suspend fun markExported(ids: List<Int>)

    @Query("SELECT COUNT(*) FROM app_rename_events")
    suspend fun getTotalCount(): Int

    @Query("DELETE FROM app_rename_events")
    suspend fun deleteAll()
}

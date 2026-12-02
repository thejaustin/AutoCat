package app.lawnchair.data.tab

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import app.lawnchair.data.tab.entities.UserOrganizationEvent
import kotlinx.coroutines.flow.Flow

/**
 * DAO for user folder-move and custom-organization learning events.
 */
@Dao
interface UserOrganizationDao {

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(event: UserOrganizationEvent)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertAll(events: List<UserOrganizationEvent>)

    @Query("SELECT * FROM user_organization_events ORDER BY timestamp DESC")
    suspend fun getAllEvents(): List<UserOrganizationEvent>

    @Query("SELECT * FROM user_organization_events ORDER BY timestamp DESC LIMIT :limit")
    suspend fun getRecentEvents(limit: Int = 100): List<UserOrganizationEvent>

    @Query("SELECT * FROM user_organization_events ORDER BY timestamp DESC LIMIT :limit")
    fun observeRecentEvents(limit: Int = 50): Flow<List<UserOrganizationEvent>>

    @Query("SELECT * FROM user_organization_events WHERE organization_type = :type ORDER BY timestamp DESC")
    suspend fun getEventsByType(type: String): List<UserOrganizationEvent>

    @Query("SELECT * FROM user_organization_events WHERE package_name = :packageName ORDER BY timestamp DESC LIMIT 1")
    suspend fun getLatestForPackage(packageName: String): UserOrganizationEvent?

    @Query("SELECT * FROM user_organization_events WHERE target_folder = :folderName ORDER BY timestamp DESC")
    suspend fun getEventsForFolder(folderName: String): List<UserOrganizationEvent>

    @Query(
        """
        SELECT * FROM user_organization_events
        WHERE exported = 0
        ORDER BY timestamp ASC
        LIMIT :limit
        """,
    )
    suspend fun getUnexportedEvents(limit: Int = 200): List<UserOrganizationEvent>

    @Query("UPDATE user_organization_events SET exported = 1 WHERE id IN (:ids)")
    suspend fun markExported(ids: List<Int>)

    @Query("SELECT COUNT(*) FROM user_organization_events")
    suspend fun getTotalCount(): Int

    @Query("SELECT COUNT(*) FROM user_organization_events WHERE exported = 0")
    suspend fun getUnexportedCount(): Int

    @Query("DELETE FROM user_organization_events")
    suspend fun deleteAll()
}

package com.mubox.app.database.dao

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import com.mubox.app.database.entity.SettingsEntity

@Dao
interface SettingsDao {

    @Query("SELECT * FROM settings WHERE id = 1")
    suspend fun getSettings(): SettingsEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun saveSettings(settings: SettingsEntity)

    // 跨进程 CAS：仅当 DB 现值仍等于写前基底时才更新，返回受影响行数。
    // 0 行 = 另一进程已改，调用方须以新基底重试，旧值不覆盖新值。
    @Query(
        "UPDATE settings SET version = :version, data = :data, updatedAt = :updatedAt " +
            "WHERE id = 1 AND data = :expectedData"
    )
    suspend fun saveSettingsIfUnchanged(
        version: Int,
        data: String,
        updatedAt: Long,
        expectedData: String
    ): Int

    @Query("DELETE FROM settings")
    suspend fun deleteSettings()

    @Query("SELECT EXISTS(SELECT 1 FROM settings WHERE id = 1)")
    suspend fun hasSettings(): Boolean
}

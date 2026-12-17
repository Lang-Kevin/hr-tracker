package com.kevin.hrtracker.data.db

import androidx.room.Dao
import androidx.room.Insert
import com.kevin.hrtracker.data.entity.ConnectionEvent

@Dao
interface ConnectionEventDao {
    @Insert
    suspend fun insert(event: ConnectionEvent): Long
}

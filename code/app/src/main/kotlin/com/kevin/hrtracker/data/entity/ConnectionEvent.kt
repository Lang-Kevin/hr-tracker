package com.kevin.hrtracker.data.entity

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    foreignKeys = [ForeignKey(
        entity = Session::class, parentColumns = ["id"], childColumns = ["sessionId"],
        onDelete = ForeignKey.CASCADE
    )],
    indices = [Index("sessionId")]
)
data class ConnectionEvent(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val sessionId: Long,
    val timestampMs: Long,
    /** ConnectionEventType.name: CONNECTED, DISCONNECTED, RECONNECT_ATTEMPT. */
    val type: String,
    /** GATT-Status aus onConnectionStateChange (nur DISCONNECTED), sonst null. */
    val gattStatus: Int? = null
)

package com.kevin.hrtracker.ble

/** Persistierte Namen (ConnectionEvent.type) — nicht umbenennen. RECONNECT_ATTEMPT = jeder Verbindungsversuch, auch der erste. */
enum class ConnectionEventType { CONNECTED, DISCONNECTED, RECONNECT_ATTEMPT }

data class BleConnectionEvent(val type: ConnectionEventType, val timestampMs: Long, val gattStatus: Int? = null)

## Gerät und Verbindungsereignisse pro Session (DB v9)

**Problem:**
Bei Aufzeichnungslücken ist nicht erkennbar, ob der Sensor die Verbindung verloren hat, ob die Verbindung stand und keine gültigen Samples kamen, oder welcher Sensor aufgezeichnet hat.

**Lösung:**
- `Session` speichert `deviceName` und `deviceAddress` bei Session-Start (nullable, Altdaten bleiben `NULL`).
- Neue Tabelle `ConnectionEvent` (FK auf `Session` mit CASCADE, Index auf `sessionId`): `CONNECTED`, `DISCONNECTED` (mit GATT-Status), `RECONNECT_ATTEMPT`. Nur während einer aktiven Session gespeichert, auch während Auto-Pause.
- Migration 8→9 rein additiv (zwei Spalten + eine Tabelle), keine Daten werden verändert.
- Interpretation der GATT-Status (8, 19, 22, 133/62) und Grenzen in `docs/SPEC.md` → BLE Auto-Pause / Auto-Resume.
- Noch nicht im UI und nicht im Export sichtbar; Auslesen per DB-Abzug.

**Betroffene Dateien:**
- `code/app/src/main/kotlin/com/kevin/hrtracker/ble/HrBleManager.kt`, `ble/ConnectionEvents.kt`
- `code/app/src/main/kotlin/com/kevin/hrtracker/data/repository/SessionRepository.kt`
- `code/app/src/main/kotlin/com/kevin/hrtracker/data/entity/Session.kt`, `data/entity/ConnectionEvent.kt`, `data/db/HrDatabase.kt`, `data/db/ConnectionEventDao.kt`
- `code/app/src/main/kotlin/com/kevin/hrtracker/di/DatabaseModule.kt`
- `code/app/src/test/.../data/repository/SessionRepositoryTest.kt`
- `docs/SPEC.md`

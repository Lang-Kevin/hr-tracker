## DB v10: HrSample-Index (sessionId, timestampMs)

**Problem:**
Der Einzel-Index `index_HrSample_sessionId` deckt weder die Sortierung nach `timestampMs` beim Laden einer Session ab (temporäre Sortierung) noch das Nachschlagen der letzten Zeit in `closeOrphanedSessions`.

**Lösung:**
- Index `index_HrSample_sessionId` wird durch `index_HrSample_sessionId_timestampMs` (sessionId, timestampMs) ersetzt. Er bedient auch die FK-Kaskade über `sessionId`.
- Migration 9→10 (`MIGRATION_9_10`): Index droppen, neuen Index anlegen. Keine Datenänderung.
- Gemessen auf einer A54-Kopie (258 384 Samples, 35 Sessions): Migration 0,2 s (Desktop), +1,5 MB Datei, Laden aller Sessions −13 %, größte Session 12,2 → 10,4 ms.
- Einmalig ca. 1 s beim ersten Start nach dem Update; temporär einige MB WAL (gemessen 4,8 MB nach Commit).
- Emulator-Upgrade mit v9-Kopie der A54-DB: v10, Identity-Hash passt, nur der neue Index auf `HrSample`, `integrity_check` ok, Aufzeichnung per Fake-Sensor funktioniert.
- Die DB kann nicht zurückgestuft werden: ältere Builds können eine v10-DB nicht öffnen.

**Betroffene Dateien:**
- `code/app/src/main/kotlin/com/kevin/hrtracker/data/entity/HrSample.kt`
- `code/app/src/main/kotlin/com/kevin/hrtracker/data/db/HrDatabase.kt`
- `code/app/src/main/kotlin/com/kevin/hrtracker/di/DatabaseModule.kt`
- `docs/SPEC.md`

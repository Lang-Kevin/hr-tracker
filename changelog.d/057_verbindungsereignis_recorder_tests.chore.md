## Verbindungsereignis-Aufzeichnung als eigene Klasse mit Unit-Tests

**Problem:**
Der Lebenszyklus der Ereignis-Aufzeichnung (`eventJob` in `SessionRepository`) war nur per Emulator-Test belegt; `SessionRepository` lässt sich mit reinem JUnit nicht instanziieren.

**Lösung:**
- Job-Verwaltung verhaltensgleich nach `ConnectionEventRecorder` ausgelagert (`start`/`stop`, weiterhin `UNDISPATCHED`, unabhängig von Pause/Resume).
- 5 Unit-Tests: Abo vor Rückkehr von `start`, Aufzeichnung bis `stop`, Insert-Fehler beendet die Aufzeichnung nicht, neuer `start` ersetzt die alte Session, `stop` ohne `start`.
- Keine neue Abhängigkeit, kein geändertes Verhalten.
- Nicht per Unit-Test abgedeckt: dass `pause`/`resume`/`autoPause`/`autoResume` den Recorder nicht anfassen (nur per Emulator-Test belegt; der Recorder hat bewusst keine Pause-API).

**Betroffene Dateien:**
- `code/app/src/main/kotlin/com/kevin/hrtracker/data/repository/ConnectionEventRecorder.kt` (neu)
- `code/app/src/main/kotlin/com/kevin/hrtracker/data/repository/SessionRepository.kt`
- `code/app/src/test/kotlin/com/kevin/hrtracker/data/repository/ConnectionEventRecorderTest.kt` (neu)

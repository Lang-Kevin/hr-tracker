# HR-Tracker — Spezifikation

Referenzdokument. Wird **nicht automatisch** in jede Claude-Code-Session geladen — gezielt mit `@docs/SPEC.md` referenzieren oder vom `@explorer`-Subagenten lesen lassen.

## Hardware

- moofit HR8 (BLE-Brustgurt)
- Standard BLE Heart Rate Service `0x180D` / Characteristic `0x2A37` / CCCD `0x2902`
- ANT+ ignorieren

> **Hinweis:** Wear-OS-Companion (Samsung Galaxy Watch D227) ist auf Branch
> `feat/wear-os-companion` ausgelagert und auf diesem Branch nicht enthalten.

## Tech-Stack

| Bereich       | Technologie           |
| ------------- | --------------------- |
| Sprache       | Kotlin                |
| UI            | Jetpack Compose       |
| Min SDK       | 26                    |
| Target SDK    | 35                    |
| Async         | Coroutines + Flow     |
| Datenbank     | Room                  |
| BLE           | Nordic Kotlin BLE     |
| Charts        | Shared Lib `LineChart` (Compose Canvas) |
| DI            | Hilt                  |
| Serialization | kotlinx.serialization |

## Datenmodell

```kotlin
Session(id, label, startedAt, endedAt, maxHrUsed, restingHr, note,
        zoneSnapshotJson /* DB v2 */, deletedAt /* DB v4 */,
        activeMs, avgBpm, trimp, hrr60, rmssd, metricsVersion, rpe /* DB v6 */,
        rmssdArtefactPct, rmssdValidBeats, posture /* DB v7 */, zoneSeconds /* DB v8: "s1,…,s5,sU" (sU = unter Z1); Zeilen vor VERSION 8 haben nur 5 Werte */,
        deviceName, deviceAddress /* DB v9 */)

HrSample(id, sessionId, timestampMs, bpm, rrIntervalsMs) /* Index (sessionId, timestampMs), DB v10 */

SportLabel(id, name, isPredefined)

Milestone(id, sessionId, atSeconds, label /* DB v5 */)

ConnectionEvent(id, sessionId /* FK → Session, CASCADE */, timestampMs, type, gattStatus /* DB v9 */)

UserSettings(age, hrMaxOverride, restingHr, zoneModel, targetZone, 
             chartDynamicScale, widgetVariant, weightKg, sex, autoRestingHr /* DataStore */)
```

Vordefinierte Labels: Volleyball, Beach, Krafttraining, Cardio, Trainingbike.

DB-Version 10 (Migration 1→2 `zoneSnapshotJson`; 4→5 Tabelle `milestones` + Index auf `sessionId`; 5→6 Kennzahl-Spalten + `rpe`; 6→7 HRV-Qualität + Haltung: `rmssdArtefactPct`, `rmssdValidBeats`, `posture`; bestehende HRV-Messungen erhalten `posture = SITTING`; 7→8 additiv `zoneSeconds TEXT` nullable, nie destruktiv; 8→9 additiv `deviceName`/`deviceAddress TEXT` nullable auf `Session` + Tabelle `ConnectionEvent` mit FK/CASCADE und Index `index_ConnectionEvent_sessionId`, nie destruktiv; 9→10 ersetzt Index `index_HrSample_sessionId` durch `index_HrSample_sessionId_timestampMs` (sessionId, timestampMs); keine Datenänderung; die DB kann danach nicht mehr von älteren Builds geöffnet werden). `SessionMetrics.VERSION` (aktuell 8): Backfill füllt zusätzlich `zoneSeconds`; HRV-Sessions verwerfen die ersten 60 s (aktive Zeit) und cachen zusätzlich `rmssdValidBeats`/`rmssdArtefactPct`; v4 rechnet RMSSD mit Ektopie-Filter und Sample-Lücken-Regel neu; v5 rechnet `zoneSeconds` ohne Letztes-Sample-Zuschlag neu; v6 synthetische RR → kein RMSSD; v7 Marker `rmssdValidBeats = 0` (ohne Migration); v8 `zoneSeconds` mit Unter-Z1-Wert am Ende, BPM unter Z1 zählt nicht mehr als Z1. **Gecachte Session-Kennzahlen** (`activeMs`, `avgBpm`, `trimp`, `hrr60`, `rmssd`) berechnet `SessionMetrics.compute` aus den Samples und dem Zonen-Snapshot der Session (nicht aus aktuellen Settings) — nach `stopSession` im Repository-Scope, und beim App-Start für alle Sessions mit `metricsVersion < SessionMetrics.VERSION` (Backfill nach Update bzw. Formeländerung: VERSION erhöhen). Fehler beim Nachrechnen werden pro Session gefangen und geloggt (kein App-Crash beim Start; die Session wird beim nächsten Start erneut versucht). History, Trainingslast und Form-Tab lesen nur diese Spalten; der Detail-Screen rechnet weiterhin live aus den Samples. **UserSettings (Alter, Ruhepuls, HRmax-Override, Zonenmodell, Zielzone, Diagramm-Skalierung, Widget-Variante, Körperdaten) sind DataStore-basiert, nicht in Room persistiert. Kalorien werden auf Basis von `weightKg` und `sex` on-read berechnet und nicht persistiert.**

### Meilensteine

Live-FAB markiert den aktuellen Sekundenstand als Meilenstein (vertikale Linie im Live-Chart). Meilensteine werden unmittelbar beim Hinzufügen persistiert (Session-ID = aktive Session, Default-Label `M{i+1}`), überstehen VM/Activity-Zerstörung und Force-Kill; das Verwerfen einer Session löscht deren Meilensteine. Detail-Screen listet die Marker (`formatElapsed(seconds, DurationStyle.Hms)`), Label klickbar editierbar. Im Detail-Chart gilt eine Zeitbasis: Wanduhr seit `startedAt` für Achse, Linie, Lücken, Scrubber und Marker; `atSeconds` (aktive Zeit ohne Pausen) wird dafür über `SampleIntervals.activeToWallMs` auf Wanduhrzeit abgebildet, die Liste zeigt weiter die aktive Zeit.

## BLE-Flow

```text
Scan (Filter 0x180D) → Connect → Service Discovery
  → CCCD aktivieren → Notifications parsen → Flow<HrSample>
```

### Heart-Rate-Measurement-Format

Flags-Byte:

```text
bit0 = HR uint8/uint16
bit3 = Energy Expended vorhanden
bit4 = RR-Intervalle vorhanden
```

RR-Umrechnung: `rr_ms = raw * 1000 / 1024`, kaufmännisch gerundet (`(raw * 1000 + 512) / 1024`, kein Abschneide-Bias)

Gültiger BPM-Bereich: **30–220**. Samples außerhalb dieses Bereichs (z. B. Kein-Kontakt-Readings mit bpm = 0) werden in `HeartRateParser` **verworfen** (Rückgabe `null`), nicht auf 30 geklemmt. So fließen keine Ausreißer in Live-Anzeige, Durchschnitt oder Export ein.

### Device-Adress-Guard

Samsung-BLE-Stack mischt HR-Notifications der Galaxy Watch (über GPS / Google Play Services) in `HrBleManager.onCharacteristicChanged` ein. Daher: in beiden Overrides die MAC-Adresse gegen das erwartete Gerät prüfen, fremde Notifications mit Warn-Log verwerfen. Siehe `docs/CHANGELOG.md` → "BLE Cross-Notification Bugfix".

## Foreground Service

Pflicht während aktiver Session. Type: `connectedDevice`. Aufgaben:

- BLE-Verbindung halten
- Samples inkrementell speichern
- BPM + Laufzeit in der Notification anzeigen (über zentrale `formatElapsed(seconds, DurationStyle.Hms)`, immer `HH:MM:SS`)

Dauer-Anzeigen (Live-Timer, Zone-Zeit, Notification) rendern einheitlich über `formatElapsed(seconds, DurationStyle.Hms)` (shared lib) als `HH:MM:SS`, um Overflow über 60 Minuten zu vermeiden.

Nach App-Kill offen gebliebene Sessions werden beim nächsten Start mit dem Zeitstempel des letzten Samples geschlossen (ohne Samples: startedAt).

### Session-Ownership

Invariante: Session aktiv ⇔ Foreground Service läuft ⇔ Service hat Kommando ausgeführt.

- **UI sendet nur Intents**: `ACTION_START` (optional `EXTRA_HRV_SECONDS`, `EXTRA_HRV_POSTURE`), `ACTION_STOP`, `ACTION_DISCARD` — nie direkt `stopService()`.
- **Service als Single Owner**: `null` Intent → `stopSelf()` + `START_NOT_STICKY`; `onDestroy()` Safety-Net-Stop.
- **SessionRepository = State-Halter**: Mutex, idempotente `start()`, `NonCancellable` in `close()`, `activeSessionId=null` nach Close.
- **Session-gebundener State in Repo/DB**: Meilensteine sofort beim Add in DB, auf Discard gelöscht; `ActiveClock` für Elapsed-Time (Pause ausgeschlossen); HRV-Restzeit in Service (`hrvRemainingSec` StateFlow, 1s-Ticker).
- **HRV-Auto-Stop**: Service entscheidet, nicht ViewModel.
- **MainActivity Lifecycle-Integration**: Navigiert bei service-seitigem Session-Ende (via `lifecycleScope`-Collector) von Live zum Detail.

### BLE Auto-Pause / Auto-Resume

Gilt ausschließlich im BLE-Modus (`hrSource == BLE`). Watch-Sessions sind nicht betroffen.

- **Auto-Pause**: Wechselt der BLE-Verbindungsstatus auf `Disconnected`, `Reconnecting` oder `Error`, pausiert `HrRecordingService` die laufende Aufzeichnung automatisch und setzt das interne Flag `pausedByConnectionLoss = true`.
- **Reconnect-Mechanismus**: Solange `reconnectEnabled == true` (nach `connect()` / vor `disconnect()`), versucht `HrBleManager.startConnectionLoop()` mit Backoff (3s, 5s, 10s, 30s-Obergrenze) zu rekonnektieren. Der Loop läuft bis `disconnect()` / `connectFake()` aufgerufen wird. Permanent-Fehler (fehlende Berechtigung, falsches Gerät: HR-Characteristik/CCCD nicht gefunden) setzen `reconnectEnabled=false` und stoppen den Retry.
- **Auto-Resume**: Erreicht der Status wieder `Ready`, wird die Aufzeichnung automatisch fortgesetzt — jedoch **nur**, wenn `pausedByConnectionLoss == true`. Eine vom Nutzer manuell gestartete Pause bleibt unberührt.
- **Live-Screen**: Zeigt während der Auto-Pause ein Banner „Verbindung verloren — Messung pausiert".
- **Cleanup**: Der `connectionStateJob` (Coroutine, die den BLE-Status beobachtet) wird in `onRecordingStop()` des Service gecancelt.
- **Verbindungsereignisse** (DB v9, `ConnectionEvent`): `HrBleManager.connectionEvents` emittiert `CONNECTED` (HR-Notifications aktiv, also `Ready`), `DISCONNECTED` (mit `gattStatus` der GATT-Verbindung; null bei User-Disconnect oder Fake-Dropout) und `RECONNECT_ATTEMPT` (jeder Verbindungsversuch der Schleife, auch der erste). `SessionRepository` speichert sie in einem eigenen Job, der nur in `stopSession`/`discardSession` gecancelt wird, also auch während Auto-Pause läuft. Ohne aktive Session werden Ereignisse verworfen.
  - Interpretation: `gattStatus` 8 = Supervision-Timeout (außer Reichweite, Sensor aus, Akku leer), 19 = Sensor beendet die Verbindung, 22 = Telefon beendet sie, 0 = sauber bzw. von der App getrennt (z. B. nach Discovery-/CCCD-Fehler), 133/62 = Verbindungsaufbau fehlgeschlagen.
  - Eine Serie von `RECONNECT_ATTEMPT` ohne `CONNECTED` = Sensor war in dieser Zeit nicht erreichbar. Folgt `CONNECTED` erst nach mehreren Versuchen, war der Sensor vorher nicht erreichbar; der Abstand zwischen den Versuchen wächst bis zur 30-s-Backoff-Obergrenze (plus 10 s Timeout je Versuch), die Wiederverbindung kann also bis zu ~40 s nach Rückkehr des Sensors dauern.
  - **Eine Aufzeichnungslücke ohne Ereignisse = die Verbindung stand, der Sensor sendete keine gültigen Samples** (z. B. optisches Armband ohne Hautkontakt sendet bpm 0; `HeartRateParser` verwirft das).
  - Grenzen: Ein Sensorwechsel während der Session ist nicht sichtbar (nur das Start-Gerät steht auf `Session`, Ereignisse haben keine Adresse). Ein Verbindungsversuch, der im 10-s-Timeout ohne Callback endet, erzeugt kein `DISCONNECTED`. Fehler bei Service-Discovery oder CCCD nach dem GATT-Connect erscheinen als `RECONNECT_ATTEMPT` ohne `CONNECTED`.

## HR-Quelle

HR-Quelle ist BLE (`HrBleManager`). `HrRecordingService` und `LiveViewModel`/`PipViewModel`
beziehen Samples direkt aus `HrBleManager.hrSamples` bzw. `HrBleManager.lastHr`.

> Der frühere reaktive HR-Quellen-Switch (BLE | WATCH) inkl. `WearableHrSource`,
> `notifyWatch()` und Health-Connect-Import lag am Wear-OS-Companion und ist auf
> Branch `feat/wear-os-companion` ausgelagert.

`hrSamples: SharedFlow<ParsedHr>` bleibt bewusst bei `replay = 0` — würde `replay = 1` gesetzt, bekäme `SessionRepository.launchSampleJob` bei jedem `startSession()`/`resume()` den zwischengespeicherten Vorgänger-Sample erneut geliefert und schriebe ihn als Phantom-Sample in Room. Für prozessweiten Zugriff auf den letzten Messwert (z. B. PiP-Widget) existiert stattdessen zusätzlich `lastHr: StateFlow<ParsedHr?>` auf `HrBleManager`, per `stateIn` aus dem Flow abgeleitet.

## Zonen-Modell

- HRmax-Formel: Tanaka (`208 - 0.7·Alter`), Manual Override möglich.
- Gemessener HRmax: Settings schlägt den höchsten aufgezeichneten BPM-Wert der letzten 90 Tage vor (`HrSampleDao.getObservedMaxBpm`), sofern er über dem aktiven HRmax liegt. Wird **nie** automatisch übernommen — der Nutzer tippt "Übernehmen", das Ergebnis landet im vorhandenen `manualMaxHr`.
- Zonen-Modell ist eine **explizite Einstellung** (`ZoneModel { HR_MAX, KARVONEN }`, DataStore-Key `zone_model`). Default: **`HR_MAX`** (%HRmax).
- `HR_MAX`: `HRmax · z`. `KARVONEN`: `((HRmax − HRrest) · z) + HRrest`.
- Beide Modelle nutzen die Lehrbuch-Prozentstufen 50/60/70/80/90. Das ist Absicht: die Stufen sind pro Modell standarddefiniert. Weil sich die Bezugsgröße unterscheidet, liegen Karvonen-Grenzen deutlich höher — Alter 30, HRmax 187, Ruhepuls 60: Zone 2 = 112–130 (%HRmax) vs. 136–148 (Karvonen). Früher wurde implizit auf Karvonen umgeschaltet, sobald ein Ruhepuls gesetzt war; das war für den Nutzer unsichtbar.
- `KARVONEN` ohne gesetzten Ruhepuls fällt auf `HR_MAX` zurück (Settings weist darauf hin).
- Pro Session als JSON-Snapshot persistieren (`Session.zoneSnapshotJson`), damit historische Sessions mit ihren Original-Zonengrenzen angezeigt werden, auch wenn HRrest, HRmax oder das Zonen-Modell später geändert werden — ein Default-Wechsel (z. B. `HR_MAX` → `KARVONEN`) bewertet vergangene Sessions dadurch nicht rückwirkend neu. Der Snapshot existiert allerdings nur für Sessions ab DB v2 — `MIGRATION_1_2` hat die Spalte ohne Backfill hinzugefügt, v1-Sessions haben dauerhaft `zoneSnapshotJson == null`.
- `HrZoneCalculator.resolveZones` bewertet genau diese Alt-Sessions nach der **Legacy-Regel** weiter (KARVONEN wenn `restingHr` gesetzt ist, sonst HR_MAX) — nicht nach dem neuen Default. Sonst würden sich die Zonengrenzen alter Sessions rückwirkend verschieben.

Zone-Farben (Z1–Z5): Graphit-zu-Akzent-Rampe (`AppTheme.colors.zones`, lib `ZoneMix`); Z5 = Akzentfarbe (siehe Design-System).

**Unter Z1:** BPM unterhalb der unteren Grenze von Z1 ergibt `HrZoneCalculator.BELOW_ZONE_1` (= 0). Das zählt nicht als Z1. Die Farbe ist neutral (`colorScheme.outlineVariant`).

Custom-Zonen-Editor: Leere Felder zeigen den berechneten Default als Placeholder. Beim Ändern einer Grenze werden Nachbargrenzen automatisch kaskadiert, sodass die Reihenfolge stets streng aufsteigend (30–220 BPM) bleibt. "Was bedeuten die Zonen?" öffnet sich über ein Fragezeichen-Icon als Dialog in der Zonen-Vorschau (ersetzt den bisherigen Inline-Hinweis).

## Screens

| Screen   | Inhalt                                                                  |
| -------- | ----------------------------------------------------------------------- |
| Scan     | Geräteliste, Verbindungsstatus, Auto-Reconnect, Start-Dialog mit Label, HRV-Messung-Button |
| Live     | BPM, Zone, Timer, Live-Chart, Ø-BPM, Ziel-Zone, Zeit-pro-Zone, Puls-Anim |
| History  | Tabs Verlauf (Sessionliste, Summary-Card, Swipe-to-Delete, Label-/Datumsfilter), Statistik (Trainingslast, Wochen, TRIMP-Verlauf), Form (HRV-Bereitschaft, Ruhepuls, HRR60-Trend), Papierkorb |
| Detail   | BPM-Chart, Zonen-Banding, Statistiken (aktive Zeit, Kalorien, HRmax, Ruhepuls), RMSSD, TRIMP, Belastung (RPE), HRR60, Notiz, Label-Edit  |
| Settings | Alter, HRmax-Override, Ruhepuls, Körperdaten (Gewicht, Geschlecht), Zonenmodell, Labels, Ziel-Zone, Diagramm-Standard, HR-Quelle (nur Debug) |
| Onboarding | 3-Step-Dialog (Willkommen, Alter, Ruhepuls) für Pflichtdaten der Zonenberechnung, jederzeit überspringbar |

Tutorial-Overlay: Pro Screen (Scan, Live, History, Settings) ein Spotlight-Overlay (lib `TutorialSpotlight`), das beim ersten Besuch einzelne UI-Elemente nacheinander hervorhebt (dimmt Hintergrund, hebt das Element hervor, zeigt Erklärkarte mit Weiter/Überspringen). Gesehen-Status pro Screen in DataStore (`tutorial_seen_screens`, `SettingsRepository`). Platzierung, Modalität (nichts dahinter bedienbar), Rect-Handling und Scrollen off-screen-Ziele übernimmt die lib-Komponente. Das History-Tutorial startet erst bei mindestens einem vorhandenen Training und aktivem Verlauf-Tab.

Session-Beenden: Sowohl der Stop-Button im Live-Screen als auch die System-Back-Geste öffnen bei aktiver Session **denselben** 3-Wege-Dialog `LeaveSessionDialog` (Speichern / Verwerfen / Weiter messen). Bei Speichern wird die Session beendet, der Foreground Service gestoppt und direkt zum Detail-Screen der Session navigiert (`popUpTo(Route.SCAN)`, `launchSingleTop`); Back-Geste vom Report landet auf Scan-Screen. Scan-Screen hat keinen eigenen Session-Zweig: bei aktiver Session navigiert `LaunchedEffect(activeSessionId)` in `MainActivity` immer zu Live; Stoppen/Verwerfen nur über Live.

HRV-Messung: "HRV messen"-Button im Scan-Screen öffnet `HrvDurationDialog` (nur Full 5min; kürzere Optionen entfallen, da sie das 60-s-Verwerfen plus 180-s-Analyse nie erfüllen). Der Dialog fragt zusätzlich die Körperhaltung ab (Liegend/Sitzend/Stehend, Default Liegend); sie wird in `Session.posture` gespeichert und per `EXTRA_HRV_POSTURE` an den Service übergeben. Startet Session mit Label `"HRV RMSSD"`, navigiert zu LiveScreen mit `hrv`-Nav-Arg. LiveScreen zeigt rosa "VERBLEIBEND"-Countdown statt "GESAMTZEIT" und stoppt Session automatisch bei 0. RMSSD erscheint dann im DetailScreen. HRV-Messungen (`Session.isHrvMeasurement`, Label `Readiness.HRV_LABEL`) zählen nicht als Training: sie fehlen in Summary, Wochenstatistik, TRIMP-Verlauf, Trainingslast und HRR-Trend und werden stattdessen im Form-Tab ausgewertet. Keine RPE-Abfrage für HRV-Messungen.

Belastung (Session-RPE): Nach „Speichern“ im Live-Screen öffnet der Detail-Screen (`detail/{id}?askRpe=true`) einmalig den `RpeDialog` (CR-10, 0–10), sofern noch kein RPE gesetzt ist; „Später“ schließt ohne Wert. Die Karte „Belastung (RPE 0–10)“ im Detail-Screen öffnet den Dialog jederzeit (inkl. „Entfernen“) und zeigt die sRPE-Last = RPE × aktive Minuten (Foster).

Live-Screen Ziel-Zone/Chart: Klick auf **ZIEL-ZONE**-Stat öffnet Zonen-Picker (Z1–Z5), setzt `targetZone`. Ziel-Band + "ZIEL"-Badge im Chart bleiben immer sichtbar.

History-Filter: Label-Filter (Mehrfachauswahl) und Datumsbereich-Filter (Einzeltag oder Zeitraum via lib `DateRangeFilterDialog`) werden UND-verknüpft. Der Label-Filter ist hinter einem FilterChip-Button (FilterList-Icon) versteckt; Klick öffnet ein `ModalBottomSheet` mit der Chip-Auswahl. Der Datumsbereich besteht aus inklusiven lokalen `LocalDate`s (Ende inklusive), gefiltert über `inDateRange` (`HistoryFilters.kt`); keine UTC-Umrechnung. Die Summary-Card (Ø-BPM, Gesamtdauer, Sessionanzahl) reagiert auf beide Filter: Kennzahlen beziehen sich immer nur auf die aktuell gefilterten Trainings (ohne HRV-Messungen); Dauern sind aktive Zeit (`activeMs`, Fallback Wanduhr bis zum Backfill), Ø-BPM ist mit der aktiven Zeit gewichtet.

### Trainingslast (History → Statistik)

`TrainingLoad.series` über die letzten 42 Tage: **akut** = Summe der letzten 7 Tage, **chronisch** = Summe der letzten 28 Tage / 4 (beide als Last pro Woche), **ACWR** = akut / chronisch (gekoppelt, rollende Summen). ACWR erst, wenn das erste Training ≥ 28 Tage zurückliegt. Bereiche: < 0,8 Unterlast, 0,8–1,3 Zielbereich, 1,3–1,5 Vorsicht, > 1,5 Belastungsspitze. Umschaltbar zwischen **TRIMP** und **sRPE** (RPE × aktive Minuten); bei sRPE zeigt die Karte, wie viele Trainings der letzten 28 Tage ohne RPE sind (die fehlen in der Last).

### Form (History → Form)

- **Bereitschaft (Ruhe-HRV):** `Readiness.summarize` über HRV-Messungen; pro Tag zählt die erste **verlässliche** Messung (Qualitäts-Gates, siehe Analytics); unzuverlässige Messungen fließen nicht ein; synthetische Messungen (optischer Sensor) ebenso, der Form-Tab zeigt dafür einen Hinweis mit der Anzahl der letzten 60 Tage. Es werden nur Messungen mit der Körperhaltung der letzten Messung verglichen (Legacy ohne Haltung bildet eine eigene Gruppe). Auswertung auf ln(RMSSD): 7-Tage-Ø (ab 5 Messungen) gegen den Normalbereich = Mittel ± 0,5 SD der letzten 60 Tage (ab 14 Messungen, Plews et al.) → „Unter / Im / Über Normalbereich“. Sonst Grund statt Einordnung: „Basis im Aufbau (x/14)“ bzw. „zu wenige aktuelle Messungen (x/5 in 7 Tagen)“. Auto-Ruhepuls aus verlässlichen Messungen gleicher Haltung (ab 3, `MIN_RESTING_HR`). Eine Zeile Disclaimer: nur Trainingshinweis, keine medizinische Bewertung. Chart: Tageswerte (Punkte), 7-Tage-Ø (Linie), Normalbereich (Fläche), 30 Tage.
- **Ruhepuls:** 7-Tage-Ø des Ø-Pulses der HRV-Messungen (ab 3 Messungen). „Automatisch übernehmen“ (`UserSettings.autoRestingHr`, Default aus) setzt den Ruhepuls nach jeder HRV-Messung (`SessionRepository.updateRestingHrFromHrv`), sonst Button „jetzt übernehmen“. Betrifft nur künftige Sessions (Zonen-Snapshot).
- **HRR60-Trend:** HRR60 je Training der letzten 8 Wochen, Ø letzte 4 Wochen vs. 4 Wochen davor (`Readiness.compareWindows`); Differenz ≥ 1 bpm wird als schneller/langsamer markiert.

## Picture-in-Picture (PiP-BPM-Widget)

Beim Minimieren während einer aktiven Session wechselt die App automatisch in natives Android-Picture-in-Picture — **kein** `SYSTEM_ALERT_WINDOW`-Overlay, keine zusätzliche Berechtigung nötig. Ohne aktive Session minimiert die App normal.

- **Trigger:** gegated auf `SessionRepository.activeSessionId != null`. API 31+: `PictureInPictureParams.Builder().setAutoEnterEnabled(true)`, nahtlos beim Home-Swipe. API 26–30: kein Auto-Enter verfügbar, Fallback über `onUserLeaveHint()` — bei Gesten-Navigation nicht immer zuverlässig (Best Effort).
- **Aspect Ratio:** 4:3.
- **Inhalt (`PipContent`), in `STANDARD`:** Herz-Icon + BPM (Design-Token `headlineLarge`), "Zone N" in Akzentfarbe (`bodyMedium`), Session-Dauer `HH:MM:SS`. Bei pausierter Session steht "PAUSE" statt der Zeit.
- **Datenquelle:** `PipViewModel` kombiniert `HrBleManager.lastHr`, `SessionRepository.activeSession`, `SessionRepository.isPaused` und einen 1-Sekunden-Ticker.
- **Bekannte Grenze:** Die angezeigte Dauer zieht Pausen nicht ab (die Pausen-Akkumulation `pausedAccumMs` lebt bisher nur im nav-scoped `LiveViewModel`, nicht prozessweit) — deshalb "PAUSE" statt einer falschen Zeit während der Pause.
- **Nicht enthalten:** keine PiP-Actions (Pause/Stop-Buttons), kein Chart im PiP-Fenster, kein automatisches Schließen des Fensters bei Session-Ende.
- **State-Erhalt bei PiP-Wechsel:** Der `NavController` wird in `MainActivity.onCreate` (`setContent`) geholt und über beide Zweige (PiP und normale UI) hinweg geteilt. So bleibt der BackStack und die daran gebundenen Entry-Scopes der ViewModels (Live-Chart, Zonentimer) beim PiP-Wechsel erhalten.

### Widget-Varianten

PiP-Fenster und Notification teilen sich eine Einstellung ("Widget-Anzeige" im Settings-Screen, Segmented Buttons), gespeichert als `UserSettings.widgetVariant: WidgetVariant` (DataStore-Key `widget_variant`, Enum-Name; unbekannter/fehlender Wert fällt auf `STANDARD` zurück; keine Room-Migration). Default `STANDARD` — bestehende Installationen sehen keine Änderung. Die reine Funktion `widgetNotificationText` in `domain/WidgetVariant.kt` baut den Notification-Text; `PipContent.kt` verzweigt auf vier Layout-Composables.

| Variante   | PiP                                     | Notification-Text            |
| ---------- | ---------------------------------------- | ----------------------------- |
| `MINIMAL`  | nur BPM, groß, in Zonenfarbe             | `142 BPM`                     |
| `STANDARD` | BPM + Zone + Dauer (heutiges Layout)     | `142 BPM  •  Zone 3  •  00:12:04` |
| `ZONE`     | Zone dominant (große Zahl), BPM klein    | `Zone 3  •  142 BPM`          |
| `TIMER`    | Dauer dominant, BPM klein                | `00:12:04  •  142 BPM`        |

- **Fehlende Werte:** `bpm == null` → `--` an Stelle der Zahl; `zone == null` → das Zonen-Segment entfällt ersatzlos.
- **Pause-Regel:** `PAUSE` ersetzt die Zeile, die sonst die Dauer zeigt — in `STANDARD` die untere Info-Zeile, in `TIMER` die große Zahl. In `MINIMAL` und `ZONE`, die keine Dauer zeigen, kommt `PAUSE` als zusätzliche kleine Zeile dazu. Die Notification zeigt `PAUSE` nicht — dort bleibt der Text unverändert.
- **Unter Z1 (Zone 0):** Notification „Unter Zone 1“; PiP „Unter Z1“ (Standard-Layout) bzw. „`<1`“ (Zonen-Layout), Farbe neutral (`onSurfaceVariant`).

## Analytics (DetailScreen)

- **Aktive Zeit** (`SampleIntervals.activeMs`): Summe der Sample-Intervalle ≤ 5 000 ms — Pausen (manuell und Auto-Pause) und Dropouts zählen nicht. Stat „AKTIV“; der Header zeigt weiter die Gesamtdauer. **Ø-BPM** zeitgewichtet über dieselben Intervalle (`SampleIntervals.avgBpm`).
- **RMSSD** aus RR-Intervallen (`HrvCalculator.analyze`, Wrapper `rmssd()`; Watch-Sessions haben keine RR → "–"; synthetische RR → ebenfalls "–": optische Armbänder wie „HRM BAND“ senden pro Notification genau ein RR = 60000/BPM, erkannt über `HrvCalculator.isSyntheticRr` — ≥ 30 RR-Samples, davon ≥ 90 % mit genau einem RR und |RR × 1,024 × BPM / 1000 − 60| ≤ 0,4). Reihenfolge der Schläge = Einfüge-Reihenfolge (`HrSample.id`), nicht Wanduhr (robust gegen Uhrsprünge; gilt nur für RMSSD — aktive Zeit, Ø-Puls, TRIMP sortieren weiter nach Timestamp, nach einem Uhrsprung können `analysedSeconds` und angezeigte aktive Zeit minimal abweichen). Artefakt: RR außerhalb 300–2000 ms oder > 30 % vom Median des 11-Schlag-Fensters, oder Ektopie-Muster (isolierte Spitze/Senke: eingehende und ausgehende Differenz beide > max(4 × Median |ΔRR| der ±45 umliegenden Differenzen, 50 ms) mit entgegengesetztem Vorzeichen); Differenzen, die einen Artefakt berühren, entfallen (keine Interpolation); gerundet. Nicht differenziert wird über eine Sample-Lücke > 5 000 ms, über Δt ≤ 0 (Uhr zurückgesprungen) und über eine verlorene Notification (Δt > max(1 600 ms, RR-Summe des Folge-Samples + 400 ms); HR8 sendet ~1 Hz). Qualitäts-Gates (`HrvQuality`): ≥ 180 s, ≥ 180 gültige Schläge, ≤ 5 % Artefakte, sonst unzuverlässig. Detail-Screen: Qualitätszeile („Qualität: n Schläge, x % Artefakte“) bzw. „Nicht verlässlich: <Grund>“ mit ausgegrauter RMSSD. Detail zeigt bei synthetischen RR einen Hinweis (live aus den Samples). History-Zeile „— (keine echten RR)“ und Form-Hinweis („n Messungen ohne echte RR nicht gewertet“, letzte 60 Tage) lesen den Cache-Marker `Session.rrSynthetic` = `rmssd == null && rmssdValidBeats == 0` (gesetzt von `SessionMetrics.compute`). Grenze: < 30 RR-Samples werden nicht als synthetisch erkannt.
- **TRIMP** (Bannister, Karvonen-Ratio; Fallback %HRmax × Dauer), sample-weise integriert (`TrimpCalculator`): pro Intervall zwischen zwei Samples `Δt[min] × r × e^(1.92 r)` bzw. `Δt[min] × BPM/HRmax × 100`. Intervalle > 5 000 ms (Pause, BLE-Dropout) zählen nicht. Detail-Screen und TRIMP-Verlauf (History, letzte 15 Sessions) nutzen dieselbe Berechnung.
- **Kalorien** (Aktivkalorien, Keytel minus Grundumsatz): On-read aus den HR-Samples, Gewicht, Alter und Geschlecht berechnet (`CalorieCalculator.estimateActiveKcal`).
  - **Brutto (Keytel, kcal/min):** Männer `(-55.0969 + 0.6309 × BPM + 0.1988 × Gewicht + 0.2017 × Alter) / 4.184`, Frauen `(-20.4022 + 0.4472 × BPM − 0.1263 × Gewicht + 0.074 × Alter) / 4.184` (Formel liefert kJ/min, daher `/ 4.184`).
  - **Grundumsatz (Schofield, WHO/FAO 1985, kcal/Tag ÷ 1440):** nach Geschlecht und Altersband (<18, 18–29, 30–59, ≥60) linear im Gewicht; braucht keine Körpergröße.
  - **Integration:** Pro Intervall zwischen zwei aufeinanderfolgenden Samples `max(0, Brutto(BPM) − Grundumsatz) × Δt`. Intervalle mit Δt > `MAX_SAMPLE_GAP_MS` (5 000 ms; Pause, BLE-Dropout) zählen nicht — Pausen gehen weder mit Trainingspuls noch mit Grundumsatz ein.
  - **Bedingungen:** `null`, wenn Gewicht oder Geschlecht fehlen oder weniger als 2 Samples vorliegen. Keine Persistierung, keine Migration. Hinweistext im Detail-Screen unterscheidet: fehlende Körperdaten → „Gewicht und Geschlecht hinterlegen", sonst → „Zu wenig Messdaten".
- Zonenverteilung über Snapshot-Grenzen via `HrZoneCalculator.resolveZones(zoneSnapshotJson, maxHr, restingHr)`: Snapshot bevorzugt, Fallback auf Neuberechnung bei fehlendem oder ungültigem JSON — stellt Custom-Zonen-Konsistenz in der Statistik sicher.
- **Lücken-Ausschluss:** Eine gemeinsame Regel für alle sample-basierten Kennzahlen (`SampleIntervals.MAX_GAP_MS`). Intervalle mit Δt > 5 000 ms zwischen zwei aufeinanderfolgenden Samples (BLE-Dropout) fließen nicht in die Zonenverweildauer ein (`HrZoneCalculator.aggregateTimeInZone`).
- **Zeit unter Z1:** wird separat ausgewiesen („Unter Z1: m:ss“ unter der Zonenleiste in Detail und Live, nur wenn > 0). Zonenverteilung und dominante Zone nur aus Z1–Z5 (`HrZoneCalculator.dominantZone`: nur unter Z1 → Z1, keine Zeit → Z3). „% in Zielzone“ bezieht sich auf die gesamte aktive Zeit inkl. unter Z1.
- **Millisekunden-genaue Akkumulation:** `aggregateTimeInZone` summiert pro Zone Millisekunden und rundet erst am Ende auf Sekunden — kein Sub-Sekunden-Verlust pro Intervall bei kurzen/unregelmäßigen BLE-Samples. Kein Zuschlag für das letzte Sample: Summe aller Zonen ≈ aktive Zeit (`SampleIntervals.activeMs`; Abrunden pro Zone, max. 1 s je Zone darunter).
- **Lücken-Visualisierung:** Der Detail-Chart zeigt erkannte Dropout-Lücken als Linienbruch (NaN-Punkte, display-only). Lücken-Quelle: `HrZoneCalculator.detectGaps`.

## Charts / Visualisierung (Shared-Lib `LineChart`)

Der Chart (Lib `LineChart`) auf Live- und Detail-Screen unterstützt zwei Anzeigemodi, umschaltbar via IconToggleButton:

- **Dynamic (Standard):** Y-Achse auto-scaled zu gemessenen Min/Max-BPM ±10% Padding; nur Zonen mit `timeInZone>0` werden gezeichnet. BPM-Serien >600 Punkte werden von der Lib per Chunk-Mittel dezimiert (D5: Spitzen werden geglättet; Max-BPM steht weiter im Statistik-Raster).
- **Mittellinie (D4):** Detail zeigt eine volle Breite gestrichelte Akzentlinie `Ø n` (`ChartReferenceLine`); Lücken erscheinen als Linienbrüche (NaN).
- **Static:** Legacy-Verhalten — Y-Range fest auf `[min-8, max+8]`, alle Zonen sichtbar.

**Diagramm-Standard (Setting):** `UserSettings.chartDynamicScale: Boolean` (DataStore, Default `true`) steuert den initialen Modus auf **Live- und Detail-Screen**. Beide Screens halten einen lokalen `dynamicScaleOverride: Boolean?` (`null` = Setting gilt); der IconToggleButton setzt nur diesen Override, gültig für die aktuelle Screen-Instanz. Screens dürfen den Modus nicht hartkodiert initialisieren.

## Erholung / Heart Rate Recovery (HRR)

**HRR60-Kennzahl:** Automatisch nach Session-Ende berechnet, zeigt die Herzfrequenz-Erholungsrate an.

- **Definition:** Peak-HF (höchste beobachtete BPM während Session) minus Herzfrequenz im Fenster [60–65 Sekunden] nach dem Peak.
- **Peak-Kriterium:** Muss ≥ 70 % HRmax erreichen mit ≥ 60 Sekunden Nachlauf; toleriert kurze BLE-Lücken in der HF-Messung.
- **Post-Workout-Zielzone:** 60 % HRmax — die App zeigt an, ob und wann dieser Erholungsbereich erreicht wurde.
- **Rating-Kategorien (sportwissenschaftlicher Standard):**
  - < 12 bpm: Niedrig
  - 12–17 bpm: Normal
  - 18–29 bpm: Gut
  - ≥ 30 bpm: Sehr gut
- **Berechnung:** On-read aus vorhandenen `HrSample`-Daten (timestampMs, bpm) — **keine Room-Migration erforderlich.** HRR-Card wird im Detail-Screen **immer** gerendert: mit numerischem Wert und Rating-Kategorie, wenn Peak-Bedingungen erfüllt sind; sonst mit „—" und Begründung „Zu wenig Daten oder kein Peak ≥ 70 % HRmax mit 60 s Nachlauf."

## Export / Report

V1: **JSON**. CSV ist V2 (Batch 6 erledigt).

Zonengrenzen in JSON und CSV werden über `HrZoneCalculator.resolveZones` aus dem persistierten `zoneSnapshotJson` gelesen (Custom-Zonen-konsistent); Fallback auf Neuberechnung nur bei fehlendem oder ungültigem Snapshot.

`zone_model` wird nicht persistiert, sondern aus den Snapshot-Zonen erkannt (`HrZoneCalculator.detectZoneModel`): Grenzen identisch mit Karvonen (nur mit Ruhepuls) → `karvonen`, mit %HRmax → `percent_hrmax`, sonst `custom`.

Struktur:

```text
session    : Metadaten, Körperhaltung (posture), HRmax, Ruhepuls, ZoneModel, Zonengrenzen
summary    : avg_bpm, max_bpm, min_bpm, time_in_zone (z1..z5, below_z1)
samples[]  : timestamp, elapsed, bpm, rr_ms, zone (0 = unter Z1)
```

Report-JSON (Detail): `zeitInZonen` enthält nur Z1–Z5, `zeitUnterZone1` die Sekunden unter Z1. CSV `zone` ist `0` unter Z1.

Der Detail-Screen bietet einen Report-Dialog mit einem "Kopieren"-Button, der den Report-JSON direkt via `LocalClipboardManager` in die Zwischenablage kopiert; Toast-Feedback "Report kopiert" bestätigt die Aktion.

## Permissions

Android 12+: `BLUETOOTH_SCAN`, `BLUETOOTH_CONNECT`
< 12: `BLUETOOTH`, `BLUETOOTH_ADMIN`, `ACCESS_FINE_LOCATION`
Immer: `FOREGROUND_SERVICE`, `FOREGROUND_SERVICE_CONNECTED_DEVICE`, `POST_NOTIFICATIONS` (runtime auf API 33+, nicht blockierend; wird nach BLE-Berechtigung angefordert; nach erster Ablehnung kein erneuter Dialog).

## Design-System

Quelle: Shared Lib (SP1–SP4) und Mockups `00-final-screens.html`. Alle Screens nutzen die **Night Drive**-Tokens der Lib (`MaterialTheme.colorScheme`, `AppTheme.colors/spacing`, `MaterialTheme.typography/shapes`, `AppTheme.pillShape`); keine eigenen Farben, dp/sp-Rohwerte oder Glows. Akzent (rot) nur für Primary-Buttons, selektierte Segmente/Tabs/Karten, Status-Punkt, Auto-Schalter, GOAL-Band und letzten Punkt/Herz.

- **Strikter Checker:** `tools/check_design_tokens.py` der Lib läuft in der CI ohne `--warn`; Funde lassen den Build scheitern.
- **Escape-Hatch:** `// design-ignore: <Grund>`, nur für das PiP-Fenster (D9: kleinere Schrift als `labelSmall`).
- **Battery Service 0x180F / 0x2A19:** einmal Lesen nach erfolgreichem CCCD-Write pro (Re-)Connect (D12), danach Notifications aktivieren, sofern das Characteristic Notify unterstützt; Fehler beim Lesen/Aktivieren werden geloggt (Log.w). Wert `0xFF` = unbekannt (→ `null`), `101..254` wird auf 100 gekappt. Die Scan-Karte zeigt nur den Gerätenamen, wenn der Service fehlt (`DeviceStatusCard`, D3).
- **History-Filter:** Datumsgrenzen sind inklusive lokale `LocalDate`s.
- **Zahlen-/Datumsformat:** System-Locale (`Locale.getDefault()`, D6); Dauern über `formatElapsed` (Hms/Compact/Clock).
- **Mockup-Abweichungen (D8):** (a) Statistik-Trend nur ACWR-Linie mit Band 0,8–1,3; (b) Form-Baseline = exp(Mitte von ln Normalbereich), „Baseline 44 ms · +9 %“; (c) History behält Label- und Datumsfilter, keine „Workouts/HRV“-Chips; (d) Ruhepuls-Delta = aktuell − `restingHr7`, ausgeblendet wenn einer fehlt; (e) Wochenlabel EN „W36“, DE „KW 36“; (f) Statistik behält 6-Wochen-Tabelle und TRIMP-Verlauf.
- **Form „Messen“ (D10):** Button navigiert zum Scan (dort HRV-Dialog).
- **Room v8 (D2):** `Session.zoneSeconds` cached Zonensekunden für die Mini-Zonenleiste in History; `null` → keine Leiste. Erstes Segment = unter Z1 (neutral, `outlineVariant`).

Statistik-Kachel-Werte (`StatItem`, Shared Lib): immer einzeilig (`maxLines = 1`), `autoSize = TextAutoSize.StepBased` schrumpft bis 14sp bei Überlänge, wächst aber nie über `headlineSmall` hinaus.

## Build & Release

Release-Build: R8 (Minify + Resource-Shrinking), Log.d/v/i werden per `-assumenosideeffects` entfernt.

## Shared Library (shared-app-lib)

Gradle Composite Build, eingebunden via `includeBuild(sharedLibPath)` in `code/settings.gradle.kts`. Pfad per `sharedLibPath=…` in `code/local.properties` überschreibbar, Default `../../shared-app-lib`. Kein Maven/AAR-Publishing. Neue Features wandern nur in die Lib, wenn hr-tracker und jump-tracker sie beide nutzen; ArmSwing ist deprecated.

Alle UI-Texte der Lib sind String-Ressourcen (Englisch Default, Deutsch in `values-de`, Präfix `shared_`).

Geteilter Code (`com.kevin.shared.*`):
- `ble`: `BleConstants`, `ConnectionState`
- `domain`: `SavedDevice`, `DeviceType`, `SoftDeletable`, `DiscoveredDevice`, `Selection`, `LabelFilter`, `ZoneTextError`
- `service`: `RecordingServiceContract`, `BaseRecordingService`
- `ui.theme`: `AppTheme`, `AppTypography`, Farbpalette
- `ui.session`: `TrashTab`, `SoftDeleteConfirmationDialog` (mit `TrashRetention.ON_NEXT_APP_START`), `SessionListItem`, `SummaryCard`, `CategoryFilterRow`, `LeaveSessionDialog`
- `ui.selection`: `SelectionHeader`
- `ui.scan`, `ui.zone`, `ui.chart`, `StatItem`, `LabelPickerDialog`

## Debug-Features

**Pseudo-Sensor (Test-Gerät):** Bei aktivem Debug-Modus (Einstellungen) zeigt die Scan-Liste zusätzlich ein Dummy-Gerät "Pseudo-Sensor [Test]", das eine Sinuswelle (130 BPM Basis ± Amplitude 40) über 120 Sekunden ausstrahlt und alle BLE-Flows durchläuft. Primär für Emulator-Tests ohne physisches Gerät.

**Dropout-Simulation (nur Debug-Build):** Das Test-Gerät durchläuft die **echte Reconnect-Loop** mit Backoff, sodass Verbindungsverluste simulierbar sind:
```bash
adb shell am broadcast -n com.kevin.hrtracker/.debug.DebugDropoutReceiver --el ms 60000
```
Status wechselt zwischen `Verbinde…`/`Reconnecting`, die Session pausiert automatisch. Jeder Versuch während des Dropouts läuft in den 10-s-Timeout, danach Backoff (3 s → 5 s → 10 s → 30 s); Wiederverbindung beim ersten Versuch nach Ablauf von `ms` (60 s → ca. 78 s). `--el` (long) ist Pflicht, `--ei` wird ignoriert.

## Architektur-Entscheidungen

1. HRmax = Tanaka + optional Override
2. Karvonen Default, %HRmax Fallback
3. Vordefinierte Labels + eigene Labels
4. JSON-only V1 (CSV in Batch 6 nachgezogen)
5. Ein gespeicherter Brustgurt
6. Auto-Reconnect zwingend
7. RR-Intervalle verpflichtend speichern
8. HR-Quelle: BLE (Wear-OS-Companion ausgelagert nach `feat/wear-os-companion`)

## Bewusst nicht gebaut (Kalorien & Report Stats)

Diese Features sind **bewusst nicht implementiert**, um MVP-Scope zu halten. Nachrüstbar, wenn die Nutzungsmetriken es rechtfertigen:

- **Keine Kalorien-Persistenz / Migration:** Kalorien werden on-read aus aktuellem Gewicht/Geschlecht berechnet. Alte Sessions profitieren rückwirkend von Gewichtsupdates. Persistierung wird nötig, wenn `UserSettings` historisiert wird (z. B. Gewichtsverlauf-Tracking zur Vermeidung von Report-Drift).
- **Kein separater Post-Session-Summary-Screen:** Der Detail-Screen ist bereits eine vollständige Report-View mit allen Kennzahlen. Ein zusätzlicher Modal/Screen würde Komplexität ohne Mehrwert bringen.
- **Kein Onboarding-Schritt für Körperdaten:** Die Settings-Rubrik "Körperdaten" reicht. Ein zusätzlicher Onboarding-Dialog wird nötig, wenn Nutzer die Kalorien-Kachel dauerhaft leer lassen (Monitoring via Telemetry).
- **Kein strukturiertes HRR-Failure-Result:** Ein einheitlicher Begründungstext („Zu wenig Daten oder kein Peak ≥ 70 % HRmax mit 60 s Nachlauf") deckt beide Null-Ursachen ab. Separate Fehlerkategorien bringen keinen UX-Vorteil bei heute noch niedriger HRR-Häufigkeit.

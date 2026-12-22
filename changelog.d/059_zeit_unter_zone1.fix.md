## Zonen: Zeit unter Zone 1 zählt nicht mehr als Zone 1

**Problem:**
Jeder Puls unterhalb der unteren Grenze von Zone 1 wurde als Z1 gezählt. Aufwärmphasen, Pausen und Gehen füllten so die Zone 1 auf. Besonders bei HRV-Messungen zeigte der Detail-Screen dadurch 100 % Z1, obwohl der Ruhepuls fast immer unter Z1 liegt.

**Lösung:**
- Zeit unter Z1 wird separat erfasst (`HrZoneCalculator.BELOW_ZONE_1` = 0) und zählt nicht mehr als Z1.
- Detail und Live zeigen die Zeit unter Z1 als eigene Zeile „Unter Z1: m:ss“ (nur wenn > 0). Zonenleiste und Zielzone zeigen nur Z1–Z5.
- Dominante Zone nur aus Z1–Z5. Liegt nur Zeit unter Z1 vor, ist es Z1.
- Sichtbare Folgen für bestehende Messungen:
  - Z1-Zeit sinkt bei Sessions mit Zeit unter Z1 (Detail, Live und History-Leiste).
  - HRV-Messungen zeigen meist eine leere Zonenleiste, „0 % in Zielzone“ und „Unter Z1: m:ss“.
  - Detail-Zonen-Pille und Zielband können sich ändern, wenn die Session überwiegend unter Z1 lag.
- History-Mini-Leiste bekommt ein neutrales graues erstes Segment für „unter Z1“.
- Notification zeigt „Unter Zone 1“, PiP zeigt „Unter Z1“ bzw. „<1“ (neutrale Farbe), statt „Zone 1“.
- Export: JSON bekommt `time_in_zone_s.below_z1`; Samples und CSV-Spalte `zone` können `0` sein; der Report bekommt `zeitUnterZone1`.
- Keine Migration. `zoneSeconds` erhält hinten einen Unter-Z1-Wert, `SessionMetrics.VERSION` 7 → 8 (Backfill beim Start, einmalig).
- TRIMP, HRR60, Kalorien, Trainingslast und Bereitschaft bleiben unverändert.

**Betroffene Dateien:**
- `code/app/src/main/kotlin/com/kevin/hrtracker/domain/HrZoneCalculator.kt`, `domain/SessionMetrics.kt`, `domain/WidgetVariant.kt`
- `code/app/src/main/kotlin/com/kevin/hrtracker/ui/detail/DetailViewModel.kt`, `ui/detail/DetailScreen.kt`
- `code/app/src/main/kotlin/com/kevin/hrtracker/ui/live/LiveViewModel.kt`, `ui/live/LiveScreen.kt`
- `code/app/src/main/kotlin/com/kevin/hrtracker/ui/history/HistoryScreen.kt`
- `code/app/src/main/kotlin/com/kevin/hrtracker/ui/pip/PipContent.kt`
- `code/app/src/main/kotlin/com/kevin/hrtracker/service/HrRecordingService.kt`
- `code/app/src/main/kotlin/com/kevin/hrtracker/export/SessionExporter.kt`
- `code/app/src/main/res/values/strings_common.xml`, `values-de/strings_common.xml`, `values/strings_live.xml`, `values-de/strings_live.xml`, `values/strings_service.xml`, `values-de/strings_service.xml`
- `code/app/src/test/.../domain/HrZoneCalculatorTest.kt`, `domain/SessionMetricsTest.kt`, `domain/WidgetVariantTest.kt`, `ui/pip/PipUiStateTest.kt`
- `docs/SPEC.md`

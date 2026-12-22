## Export: Zonenmodell, Zonenzeit, Körperhaltung; Detail-Berechnung abseits Main-Thread

**Problem:**
- `zone_model` im Export wurde aus `restingHr != null` geraten: %HRmax-Sessions mit Ruhepuls erschienen als `karvonen` (Session 23: Zonen 93…187 = %HRmax).
- `aggregateTimeInZone` schrieb dem letzten Sample pauschal 1 s gut → Zonenzeit = Dauer + 1 s (Session 23: 301 s bei 300 s).
- `posture` (seit DB v7) fehlte im JSON-Export.
- `DetailViewModel` berechnete HRV, Statistik, Zonenzeit, Erholung usw. über die komplette Sample-Liste auf dem Main-Thread.

**Lösung:**
- `HrZoneCalculator.detectZoneModel`: vergleicht Snapshot-Zonen mit Karvonen / %HRmax, sonst `custom` — ohne Migration.
- Letzter-Sample-Zuschlag entfernt; Summe ≈ aktive Zeit. `SessionMetrics.VERSION` 4 → 5: gecachte `zoneSeconds` werden neu berechnet. Sessions mit < 2 Samples haben jetzt 0 s Zonenzeit.
- `posture` im Session-Objekt des JSON-Exports.
- `.flowOn(Dispatchers.Default)` vor `stateIn` für alle Flows im `DetailViewModel`, die über die komplette Sample-Liste rechnen.

**Betroffene Dateien:**
- `code/app/src/main/kotlin/com/kevin/hrtracker/domain/HrZoneCalculator.kt`
- `code/app/src/main/kotlin/com/kevin/hrtracker/domain/SessionMetrics.kt`
- `code/app/src/main/kotlin/com/kevin/hrtracker/export/SessionExporter.kt`
- `code/app/src/main/kotlin/com/kevin/hrtracker/ui/detail/DetailViewModel.kt`
- `code/app/src/test/.../domain/HrZoneCalculatorTest.kt`
- `docs/SPEC.md`

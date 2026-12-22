## HRV: Ektopie-Filter, verlorene Notifications, Uhrsprünge, RR-Rundung

**Problem:**
Review der RMSSD-Kette mit echten Messungen (Sessions 23/45/48) ergab Fehlerquellen, die in den Daten noch nicht auftraten:
- Ektopische Schläge (isolierte Spitze/Senke, z. B. kurz-lang) unter 30 % Medianabweichung blieben unerkannt: drei injizierte 20-%-Ektopien hoben RMSSD von 41 auf 58 ms.
- Verlorene Notifications (BLE-Verlust, BPM-Clamp-Reject im Parser, `tryEmit`-Drop, schneller Reconnect ≤ 5 s) wurden überbrückt: nicht benachbarte Schläge wurden differenziert.
- Sortierung nach Wanduhr-Timestamp: ein Uhrsprung zurück vertauscht Schläge.
- RR-Umrechnung schnitt ab (−0,49 ms Bias auf jedes RR; betrifft nur mittlere RR-Werte, nicht RMSSD — konstanter Offset kürzt sich in den Differenzen).
- Fake-Gerät sendete genau ein RR pro Sekunde unabhängig vom Puls → sinnlose HRV-Werte im Testmodus.

**Lösung:**
- `HrvCalculator`: Reihenfolge nach `HrSample.id`; Kettenbruch bei Δt ≤ 0, Δt > 5 s oder Δt > max(1 600 ms, RR-Summe + 400 ms); Ektopie-Kriterium mit lokal adaptivem Schwellwert (4 × Median |ΔRR|, min. 50 ms; Median nur für Kandidaten berechnet). Echte Messungen unverändert (41 / 130 / 169 ms, keine Fehlflags).
- `SessionMetrics.VERSION` 4 → Backfill rechnet gecachte RMSSD-Werte neu.
- `HeartRateParser`: RR gerundet statt abgeschnitten.
- Fake-Gerät: Phasen-Akkumulator, 0–2 RR pro Notification passend zum Puls.

**Betroffene Dateien:**
- `code/app/src/main/kotlin/com/kevin/hrtracker/domain/HrvCalculator.kt`, `domain/SessionMetrics.kt`
- `code/app/src/main/kotlin/com/kevin/hrtracker/ble/HeartRateParser.kt`, `ble/HrBleManager.kt`
- `code/app/src/test/.../domain/HrvCalculatorTest.kt`, `ble/HeartRateParserTest.kt`
- `docs/SPEC.md`

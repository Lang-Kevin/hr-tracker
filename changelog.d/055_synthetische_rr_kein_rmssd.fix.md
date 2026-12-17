## HRV: kein RMSSD aus synthetischen RR-Intervallen (Armband)

**Problem:**
Auswertung der Datenbank vom A54 (35 Sessions, 258 384 Samples): Das optische Armband „HRM BAND 55709-1“ sendet pro Notification genau ein RR-Intervall, das nur aus dem Puls abgeleitet ist (roh 60000/BPM). Für alle 15 Volleyball-Sessions (212 515 Samples) liegt `RR × 1,024 × BPM / 1000` bei 59,8–60,1; 72 % der aufeinanderfolgenden RR sind identisch. Daraus wurde ein RMSSD von 3–4 ms mit 0,0 % Artefakten berechnet, gespeichert und im Detail-Screen angezeigt — ein Wert ohne Aussage.

**Lösung:**
- `HrvCalculator.isSyntheticRr`: synthetisch, wenn ≥ 30 Samples RR tragen und ≥ 90 % davon genau ein RR mit |RR × 1,024 × BPM / 1000 − 60| ≤ 0,4 haben. `analyze` liefert dann `null` → RMSSD, gültige Schläge und Artefaktanteil bleiben leer („–“).
- `SessionMetrics.VERSION` 5 → 6: Backfill beim App-Start entfernt die gecachten Werte der betroffenen Sessions.
- Brustgurt-Daten unverändert (dort erfüllen höchstens 17,8 % der RR-Samples einer Session die Regel, Schwelle 90 %; echte RR liegen rechnerisch bei ~61,44 statt 60).

**Betroffene Dateien:**
- `code/app/src/main/kotlin/com/kevin/hrtracker/domain/HrvCalculator.kt`, `domain/SessionMetrics.kt`
- `code/app/src/test/.../domain/HrvCalculatorTest.kt`
- `docs/SPEC.md`

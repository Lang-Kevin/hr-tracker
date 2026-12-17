## HRV: Hinweis statt nacktem „—“ bei synthetischen RR (optischer Sensor)

**Problem:**
Sensoren, die nur aus dem Puls abgeleitete RR-Werte senden (z. B. optischer Sensor), zeigen RMSSD als „—“ ohne Grund. Im Form-Tab werden solche Messungen still verworfen, und wenn alle Messungen synthetisch sind, steht dort „Noch keine HRV-Messungen“.

**Lösung:**
- Detail-Screen zeigt bei synthetischen RR einen Hinweis unter den Kennzahlen (live aus den Samples).
- History-Zeile zeigt „— (keine echten RR)“ statt „—“.
- Form-Tab zeigt die Anzahl nicht gewerteter Messungen der letzten 60 Tage; „Noch keine HRV-Messungen“ nur noch ohne synthetische Messungen.
- Marker `rmssdValidBeats = 0` bei `rmssd == null` ohne Migration, `SessionMetrics.VERSION` 6 → 7 (Backfill beim Start).
- Grenze: Sessions mit < 30 RR-Samples werden nicht als synthetisch erkannt.

**Betroffene Dateien:**
- `code/app/src/main/kotlin/com/kevin/hrtracker/domain/SessionMetrics.kt`, `domain/HrvCalculator.kt`
- `code/app/src/main/kotlin/com/kevin/hrtracker/data/entity/Session.kt`
- `code/app/src/main/kotlin/com/kevin/hrtracker/ui/detail/DetailViewModel.kt`, `ui/detail/DetailScreen.kt`
- `code/app/src/main/kotlin/com/kevin/hrtracker/ui/history/HistoryViewModel.kt`, `ui/history/HistoryScreen.kt`, `ui/history/TrendCards.kt`
- `code/app/src/main/res/values/strings_detail.xml`, `values-de/strings_detail.xml`, `values/strings_history.xml`, `values-de/strings_history.xml`
- `code/app/src/test/.../domain/SessionMetricsTest.kt`, `code/app/src/test/.../data/entity/SessionTest.kt`
- `docs/SPEC.md`

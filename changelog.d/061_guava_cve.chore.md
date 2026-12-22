## Guava wegen GHSA-xxph-c9ww-hj94 angehoben

**Problem:**
Der CVE-Check schlägt fehl: Guava 32.0.1-jre, 33.3.1-jre und 33.6.0-jre sind von GHSA-xxph-c9ww-hj94 betroffen (behoben ab 33.7.2). Guava kommt nur transitiv über das Build-Tooling herein (AGP-Plugin-Classpath, Android Lint, KSP- und Hilt-Annotation-Processor); die Runtime-Classpaths der App enthalten es nicht.

**Lösung:**
- Regel in `code/settings.gradle.kts` um Guava ergänzt: ältere Versionen werden auf 33.7.2 angehoben, die angeforderte Variante (`-jre` / `-android`) bleibt erhalten.

**Betroffene Dateien:**
- `code/settings.gradle.kts`

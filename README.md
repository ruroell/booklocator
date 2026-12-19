# BookLocator

Companion-App zu [Book Catalogue](https://github.com/eleybourn/Book-Catalogue):
erfasst den physischen Standort von Büchern per ISBN-/QR-Scan.
Konzept und Spezifikation: [`KONZEPT.md`](KONZEPT.md) (deutsch, führend) /
[`CONCEPT.md`](CONCEPT.md) (english). Datenmodell: [`schema.sql`](schema.sql).

## Status

- **M1 (in Arbeit):** Android-Gerüst — Kotlin + Jetpack Compose, minSdk 26.
  - DB (`buchorte.db`) im Nutzer-Ordner per SAF (Cloud-Speicher/Syncthing willkommen)
  - Atomares Schreiben (tmp → rename, Fallback copy+delete)
  - SHA-256 in Sidecar-Datei `buchorte.db.sha256`
  - `PRAGMA integrity_check` beim Laden, Konflikterkennung beim Speichern
    (Fremdänderung → `buchorte.conflict-<ts>.db`, kein Überschreiben)
- **M2:** ISBN-Scan, Standort-Preset, Nachschlagen
- **M3:** Standort-QR-Codes, scan_log-History
- **M4:** Book-Catalogue-CSV-Import (Titel-/Cover-Cache)
- **M5:** Standort-Detailansicht/Inventur, Desktop-Tooling

## Bauen

Projekt in Android Studio (Koala oder neuer) öffnen — alles Weitere geschieht
automatisch (Gradle-Sync, SDK-Download). Alternativ mit installiertem Gradle:

```bash
gradle :app:assembleDebug
```

Der Gradle-Wrapper (`gradlew`) wird beim ersten Android-Studio-Import erzeugt;
CI baut ohne Wrapper über `gradle/actions/setup-gradle`.

## M1 ausprobieren (Selbsttest in der App)

1. **„DB-Ordner wählen"** — z. B. einen Nextcloud-/Syncthing-Ordner wählen
   (Berechtigung wird persistiert)
2. **„DB öffnen / erstellen"** — erste `buchorte.db` entsteht im Ordner
3. **„Demo-Eintrag anlegen"** — Standort + Buch + scan_log
4. **„Atomar speichern"** — DB + Sidecar werden geschrieben
   (`schreib_version` zählt hoch)
5. **„Neu laden"** — simuliert App-Start: Datei wird gelesen, Hash geprüft

Konflikt-Test: nach Schritt 4 die Datei im Cloud-Ordner extern ändern
(z. B. auf dem Desktop mit sqlite3), dann speichern — die App legt eine
`buchorte.conflict-<ts>.db` an und überschreibt nichts.

## Lizenz

GPL-3.0 — siehe [LICENSE](LICENSE).

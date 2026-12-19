# BookLocator — Konzept & Spezifikation (v0.2)

> **Hinweis:** Diese Datei ist das führende Dokument. Eine englische Übersetzung
> für internationale Mitwirkende liegt als [`CONCEPT.md`](CONCEPT.md) vor;
> im Zweifel gilt die deutsche Fassung.

Companion-App zu [Book Catalogue](https://github.com/eleybourn/Book-Catalogue):
erfasst den physischen **Standort** von Büchern per ISBN-/QR-Scan.
Titel und Cover werden **read-only** aus Book Catalogue gezogen (CSV-Import als Cache),
nie zurückgeschrieben. Die eigene Mini-DB liegt in einem vom Nutzer gewählten Ordner
(Cloud-Speicher, Syncthing, …) und aktualisiert sich beim App-Start selbstständig —
angelehnt an das Ökosystem-Prinzip von KeePass (*eine DB, viele Companion-Tools*).

Upstream-Feature-Request: [Book-Catalogue#940](https://github.com/eleybourn/Book-Catalogue/issues/940)
(siehe auch #248, #383, #838).

## 1. Ziele / Nicht-Ziele

**Ziele**
- ISBN + Standort erfassen, ändern, nachschlagen („Wo ist Buch X?")
- Batch-Workflow: Standort einmal setzen → Serie von Buch-Scans
- Titel/Cover-Anreicherung aus Book-Catalogue-CSV (read-only Cache)
- DB-Datei im beliebigen Nutzer-Ordner (SAF), Auto-Reload bei Start/Resume
- Desktop-Zugriff auf dieselbe Datei (sqlite3 / DB-Browser / CLI)

**Nicht-Ziele**
- Titeldaten bearbeiten (bleibt Book Catalogue überlassen)
- Merge nebenläufiger Änderungen (Konflikt → Sicherungsdatei)
- Eigene Cloud-Engine (Sync erledigt der Cloud-Client des Nutzers)

**Annahme für den Anfang:** private Sammlung, i. d. R. ein Exemplar pro Titel.
Das Datenmodell unterstützt aber von Anfang an mehrere Exemplare (vgl. Book-Catalogue#838).

## 2. Datenmodell (SQLite, `buchorte.db`)

Siehe [`schema.sql`](schema.sql). Kernpunkte:

```sql
PRAGMA journal_mode = DELETE;   -- WAL ist Cloud-Sync ungeeignet
PRAGMA foreign_keys = ON;

CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT);
-- schema_version, schreib_version (Generation-Counter), geraete_id,
-- letzter_bc_import, …
-- NICHT hier: db_hash — der Datei-Hash liegt in der Sidecar-Datei
-- 'buchorte.db.sha256' neben der DB (Self-Hash ist unmöglich).

CREATE TABLE standorte (
  id        INTEGER PRIMARY KEY AUTOINCREMENT,
  name      TEXT NOT NULL,                 -- eindeutig pro Elterneintrag
  eltern_id INTEGER REFERENCES standorte(id),   -- optional hierarchisch
  qr_code   TEXT UNIQUE                          -- bookloc://standort/<id>
);

CREATE TABLE buecher (
  id           INTEGER PRIMARY KEY AUTOINCREMENT,
  isbn         TEXT,                -- ISBN-13, nur Ziffern; NULL bei Fallback
  fallback_nr  INTEGER,             -- nur gefüllt wenn isbn IS NULL
  exemplar_nr  INTEGER NOT NULL DEFAULT 1,
  standort_id  INTEGER NOT NULL REFERENCES standorte(id),
  letzter_scan DATETIME NOT NULL,
  bc_uuid      TEXT,                -- Join-Schlüssel zu Book Catalogue
  titel        TEXT,                -- Cache aus CSV-Import
  autor        TEXT,
  cover_datei  TEXT,
  UNIQUE(isbn, exemplar_nr),
  UNIQUE(fallback_nr),
  CHECK (exemplar_nr >= 1),
  CHECK ((isbn IS NOT NULL AND fallback_nr IS NULL)
      OR (isbn IS NULL AND fallback_nr IS NOT NULL))
);
CREATE INDEX idx_buecher_isbn ON buecher(isbn);

CREATE TABLE scan_log (             -- schema.sql ist verbindliche Quelle
  id          INTEGER PRIMARY KEY AUTOINCREMENT,
  buch_id     INTEGER NOT NULL REFERENCES buecher(id),
  standort_id INTEGER NOT NULL REFERENCES standorte(id),
  zeitpunkt   DATETIME NOT NULL    -- ISO-8601 UTC: YYYY-MM-DDTHH:MM:SSZ
);
```

## 3. QR-/Scan-Kennung — Spezifikation (final)

**Kanonischer QR-Inhalt (maschinenlesbar):**

```
bookloc://<isbn_normalisiert>/<exemplar_nr>
```

- `isbn_normalisiert`: **nur Ziffern**, als **ISBN-13** — ISBN-10-Eingaben (auch mit Prüfziffer `X`) werden bei der Erfassung auf ISBN-13 konvertiert, QR-Scan, EAN-Scan und CSV-Import erzeugen damit denselben Schlüssel.
- `exemplar_nr`: getrennt durch `/`, **startet konsequent bei 1** — auch beim einzigen
  Exemplar. Kein „implizit 1", keine Sonderfälle im Parser.
- Präfix `bookloc://` zur eindeutigen Zuordnung.

**Bindestriche im Klartextaufdruck** (`ISBN 978-3-453-14697-7 · Exemplar 2`) dienen
ausschließlich der menschlichen Lesbarkeit und werden **nie** geparst.

**Scan-Erkennung (ein Scanner, kein Moduswechsel):**

| Inhalt | Bedeutung |
|---|---|
| 1D-EAN (978/979) | ISBN, implizit `exemplar_nr = 1` — kein Sticker nötig |
| `bookloc://<isbn>/<nr>` | Buch mit ISBN, Exemplar nr |
| `bookloc://x/<nr>` | Fallback: Buch ohne ISBN, interne ID nr |
| `bookloc://standort/<id>` | Standort-QR (Regal, Kiste, Karton) |

**Etiketten:**

| Etikett | QR-Inhalt | Klebt an |
|---|---|---|
| Standort | `bookloc://standort/7` (+ Klartext „Speicher · Regal 3") | Regal, Kiste, Karton, Raum |
| Buch (nur wenn nötig) | `bookloc://9783453146977/1` | Buch ohne ISBN / Mehrfach-Exemplar |

Bücher mit lesbarem EAN-Barcode brauchen **keinen** Sticker.

**Mehrfachexemplare ohne ISBN:** Ein Fallback-Eintrag identifiziert direkt das
physische Stück (`fallback_nr` ist das physische Etikett), `exemplar_nr`
bleibt bei Fallback-Büchern immer 1. Mehrere Exemplare desselben ISBN-losen
Titels = mehrere Fallback-Einträge mit eigenen Etiketten — es gibt bewusst keine
Gruppierung, da ohne ISBN kein verlässlicher Titel-Schlüssel existiert.

## 4. Scan-Flows

**Flow 1 — Batch (Standort-Preset):** aktiven Standort-Chip wählen („📍 Büro") →
Serie von ISBN-Scans; jeder Scan = Zuordnung zum aktiven Standort.
Kein aktiver Standort gesetzt → Warnung, keine stille Zuordnung.

**Flow 2 — Standort-QR zuerst:** Standort-QR am Regal scannen → aktiver Standort
wechselt → anschließend Bücher scannen. Gleiches Ziel wie Flow 1, nur schneller.

**Flow 3 — Nachschlagen:** Buch-Barcode scannen (über „🔍 Buch suchen") →
Anzeige von Titel, **aktuellen Standort** und letzter Bewegung (aus `scan_log`),
ohne etwas zu ändern. Randfälle:

| Fall | Anzeige |
|---|---|
| Standort gesetzt | Standort + letzte Bewegung |
| Buch erfasst, nie gescannt | „Standort unbekannt — noch kein Scan" |
| Buch nicht in DB | „Nicht erfasst" + ISBN zum Übernehmen (Anlage in Book Catalogue) |
| Keine BC-Daten | Titel-los, trotzdem funktionsfähig |

**Flow 4 — Standort-Detailansicht:** Standort-Chip antippen oder Standort-QR über
„Was liegt hier?" → Liste aller Bücher am Standort (inkl. Unter-Standorte),
sortierbar nach Titel / „ohne BC-Daten" / „zuletzt bewegt".
Optional: Inventur-Modus (Liste gegen Realität abhaken; fehlende Bücher werden
als „vermutlich nicht mehr hier" markiert, nicht gelöscht).

## 5. Book-Catalogue-Anbindung (read-only)

- Import des CSV-Exports (Admin → Export; enthält `book_uuid` + ISBN)
- Import füllt nur Cache-Felder (`bc_uuid`, `titel`, `autor`, `cover_datei`)
- Bücher ohne CSV-Treffer bleiben voll nutzbar (nur ohne Titel/Cover)

**BC-Registrierungs-Hinweis** (pro Buch-Anzeige):

| Situation | Kennzeichnung |
|---|---|
| `bc_uuid` vorhanden | normal ✅ |
| Kein Treffer im BC-Cache, Cache aktuell | ⚠ „In Book Catalogue nicht registriert" + ISBN zum Übernehmen |
| Cache veraltet | neutraler Hinweis „BC-Daten vom <Datum>" (kein falscher Alarm) |
| Buch ohne ISBN (Fallback) | Hinweis nur, wenn auch im CSV kein Titel-Match |

Voraussetzung für scharfe Warnung: `meta.letzter_bc_import` ist frisch.

**Konkrete Regeln für den BC-Cache:**

- **Aktualitätsschwelle:** Der Cache gilt als aktuell, wenn `letzter_bc_import`
  nicht älter als **30 Tage** ist (konfigurierbar). Danach: neutraler
  "BC-Daten vom <Datum>"-Hinweis, keine "nicht registriert"-Warnung.
- **Re-Import-Semantik (idempotent):** Der CSV-Import überschreibt die
  Cache-Felder (`bc_uuid`, `titel`, `autor`, `cover_datei`) **immer komplett**.
  Cache-Felder sind abgeleitete Daten und in der App nicht manuell editierbar —
  manuelle "Bereinigungen" an Cache-Feldern sind nicht vorgesehen und werden
  beim nächsten Import weggeschrieben. Standortdaten sind nie betroffen.
Bis dahin: neutral „ohne BC-Daten".

**Ausblick:** automatisierter Export / read-only ContentProvider upstream
angeregt (Book-Catalogue#940). Schließt auch „In BC anlegen"-Sprung mittelfristig ein.

## 6. Sync & Dateihandling

- Ordner per SAF (`ACTION_OPEN_DOCUMENT_TREE`), persistierbare URI-Berechtigung
- Schreiben **atomar**: tmp-Datei → `rename`; nie direkt in die syncende Datei.
  Hinweis: `DocumentFile.renameTo()` ist über den DocumentsProvider **nicht
  garantiert atomar** — Fallback-Kette `renameTo` → copy+delete; Verhalten pro
  Provider (Nextcloud, Drive, Syncthing) in M1-Tests prüfen
- `journal_mode=DELETE` (kein WAL)
- Änderungserkennung: **SHA-256 über die Datei** (nicht `lastModified`),
  gespeichert in der **Sidecar-Datei `buchorte.db.sha256`** neben der DB
  (gleicher Ordner, gleicher Sync — ein Self-Hash in `meta` ist unmöglich);
  Abgleich bei App-Start und `onResume`.
  **Härtung:** Sync-Clients liefern DB und Sidecar nie als atomares Paar —
  der Hash ist nur ein *Hinweis*; nach `onResume` kurz debouncen (z. B. 2 s),
  vor dem Übernehmen einer veränderten Datei `PRAGMA integrity_check`
  laufen lassen und bei Mismatch die Datei ignorieren/später erneut prüfen.
  Verwaiste `.tmp`-Dateien nach jedem Schreibvorgang aufräumen
- Fremdänderung (anderes Gerät, `meta.geraete_id` weicht ab):
  Zuordnung über den Generation-Counter `meta.schreib_version` (+1 pro
  Schreibvorgang). **Divergenz-Erkennung:** Gleicher Zählerstand bei
  unterschiedlichem Datei-Hash = parallele Schreibvorgänge auf derselben
  Basis-Generation (Offline-Konflikt) → `buchorte.conflict-<ts>.db` anlegen,
  Nutzer informieren — kein Merge. (Ein zusätzliches `write_uuid` ist nicht
  nötig: Zähler + Hash schließen den Fall bereits eindeutig auf.)
- Desktop-Zugriff: dieselbe Datei (sqlite3 / DB-Browser), gleiche Locking-Regel.
  **Nutzungsmodell: einzelnutzend** — kein verteiltes Locking über Cloud-Ordner;
  gleichzeitiger Schreibzugriff wird nicht unterstützt und führt zur
  Konfliktkopie (siehe oben)

## 7. Meilensteine

- **M1:** DB + SAF-Ordner + atomares Schreiben + Auto-Reload (SHA-256)
- **M2:** ISBN-Scan (ML Kit/ZXing), Standort-Preset, Nachschlage-Ansicht (Flow 1, 3)
- **M3:** Standort-QR generieren + Flow 2; scan_log-History
- **M4:** CSV-Import (Cache-Anreicherung) + BC-Registrierungs-Hinweis
- **M5 (optional):** Standort-Detailansicht/Inventur; CLI-Tool / Desktop-Ansicht

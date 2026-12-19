-- BookLocator — Datenbankschema v0.2
-- Siehe KONZEPT.md für Hintergrund und Entscheidungen.
--
-- Wichtig für Cloud-Sync:
--   * journal_mode=DELETE (WAL ist ungeeignet)
--   * Schreiben immer atomar (tmp -> rename, mit Fallback copy+delete, siehe
--     KONZEPT.md Abschnitt 6 — SAF-Rename ist providerabhängig nicht garantiert)
--   * Änderungserkennung per SHA-256 in einer SIDECAR-DateI (buchorte.db.sha256),
--     NICHT als meta.db_hash — ein Self-Hash ist unmöglich.

PRAGMA journal_mode = DELETE;
PRAGMA foreign_keys = ON;

-- Zeitstempel-Konvention: SQLite erzwingt kein Format; die App schreibt
-- DATETIME-Felder konsequent als ISO-8601 UTC: 'YYYY-MM-DDTHH:MM:SSZ'.
-- (Sortierbar als String, zeitzonenstabil für Export/Import.)

-- ---------------------------------------------------------------- meta --
-- Konvention (verbindlich, siehe KONZEPT.md):
--   schema_version  : z.B. "2"
--   geraete_id      : Identität des zuletzt schreibenden Geräts
--   schreib_version : Generation-Counter, +1 pro Schreibvorgang
--                     (Grundlage für Konflikt-Zuordnung, siehe KONZEPT.md 6)
--   letzter_bc_import : Zeitstempel des letzten Book-Catalogue-CSV-Imports
--   aktiver_standort  : id des zuletzt gewählten Standorts (optional)
--
-- NICHT hier: db_hash. Der Datei-Hash liegt in der Sidecar-Datei
-- 'buchorte.db.sha256' neben der DB (gleicher Ordner, gleicher Sync).
CREATE TABLE IF NOT EXISTS meta (
  key   TEXT PRIMARY KEY,
  value TEXT
);

INSERT OR IGNORE INTO meta (key, value) VALUES ('schema_version', '3');
INSERT OR IGNORE INTO meta (key, value) VALUES ('schreib_version', '0');

-- ----------------------------------------------------------- standorte --
-- Namen sind nur pro Elterneintrag eindeutig: "Regal 1" im Keller und
-- "Regal 1" im Büro sind erlaubt.
CREATE TABLE IF NOT EXISTS standorte (
  id        INTEGER PRIMARY KEY AUTOINCREMENT,
  name      TEXT NOT NULL,
  eltern_id INTEGER REFERENCES standorte(id) ON DELETE RESTRICT,
  qr_code   TEXT UNIQUE                          -- 'bookloc://standort/<id>'
);

CREATE UNIQUE INDEX IF NOT EXISTS idx_standorte_name
  ON standorte (eltern_id, name);
-- NULLs gelten in UNIQUE-Indizes als voneinander verschieden:
-- Top-Level-Namen zusätzlich separat eindeutig sperren.
CREATE UNIQUE INDEX IF NOT EXISTS idx_standorte_name_top
  ON standorte (name) WHERE eltern_id IS NULL;

-- -------------------------------------------------------------- buecher --
-- isbn: normalisiert auf ISBN-13, nur Ziffern (ISBN-10 wird bei der
-- Erfassung konvertiert, dadurch entfällt die ISBN-10-Prüfziffer 'X').
CREATE TABLE IF NOT EXISTS buecher (
  id           INTEGER PRIMARY KEY AUTOINCREMENT,
  isbn         TEXT,                             -- ISBN-13, nur Ziffern; NULL => fallback_nr
  fallback_nr  INTEGER,                          -- nur gefüllt wenn isbn IS NULL
  exemplar_nr  INTEGER NOT NULL DEFAULT 1,       -- startet konsequent bei 1
  standort_id  INTEGER NOT NULL REFERENCES standorte(id) ON DELETE RESTRICT,
  letzter_scan DATETIME NOT NULL,
  -- Anreicherungs-Cache aus Book-Catalogue-CSV (read-only, optional):
  bc_uuid      TEXT,                             -- book_uuid aus dem CSV-Export
  titel        TEXT,
  autor        TEXT,
  cover_datei  TEXT,
  UNIQUE (isbn, exemplar_nr),
  UNIQUE (fallback_nr),
  CHECK (exemplar_nr >= 1),
  -- Entweder ISBN oder Fallback-ID, nie beides, nie keins:
  CHECK ( (isbn IS NOT NULL AND fallback_nr IS NULL)
       OR (isbn IS NULL AND fallback_nr IS NOT NULL) )
);

CREATE INDEX IF NOT EXISTS idx_buecher_isbn ON buecher(isbn);
CREATE INDEX IF NOT EXISTS idx_buecher_standort ON buecher(standort_id);

-- ------------------------------------------------------------ scan_log --
-- History: jede Standort-Zuordnung wird protokolliert.
-- buch_id ist ein harter Fremdschlüssel (schema.sql ist verbindliche Quelle;
-- ein legacy `isbn`-Feld gibt es bewusst nicht).
CREATE TABLE IF NOT EXISTS scan_log (
  id          INTEGER PRIMARY KEY AUTOINCREMENT,
  buch_id     INTEGER NOT NULL REFERENCES buecher(id) ON DELETE RESTRICT,
  standort_id INTEGER NOT NULL REFERENCES standorte(id) ON DELETE RESTRICT,
  zeitpunkt   DATETIME NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_scan_log_buch ON scan_log(buch_id);
CREATE INDEX IF NOT EXISTS idx_scan_log_standort_zeit
  ON scan_log(standort_id, zeitpunkt);   -- "zuletzt bewegt"-Abfragen

-- --------------------------------------------------------------- views --
-- "Wo liegt welches Buch?" inkl. Standortname.
CREATE VIEW IF NOT EXISTS v_buecher AS
SELECT b.id, b.isbn, b.fallback_nr, b.exemplar_nr, b.titel, b.autor,
       s.name AS standort, s.id AS standort_id, b.letzter_scan
FROM buecher b
JOIN standorte s ON s.id = b.standort_id;

-- Rekursiver Standortbaum: liefert zu jedem Standort alle (Unter-)Standorte
-- für Flow 4 ("Was liegt hier?" inkl. Unter-Standorte).
CREATE VIEW IF NOT EXISTS v_standort_baum AS
WITH RECURSIVE baum (wurzel_id, knoten_id, tiefe) AS (
  SELECT id, id, 0 FROM standorte
  UNION ALL
  SELECT b.wurzel_id, s.id, b.tiefe + 1
  FROM baum b
  JOIN standorte s ON s.eltern_id = b.knoten_id
)
SELECT wurzel_id, knoten_id, tiefe FROM baum;

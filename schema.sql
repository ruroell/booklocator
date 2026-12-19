-- BookLocator — Datenbankschema v0.1
-- Siehe KONZEPT.md für Hintergrund und Entscheidungen.
--
-- Wichtig für Cloud-Sync: journal_mode=DELETE (WAL ist ungeeignet),
-- Schreiben immer atomar (tmp -> rename), Änderungserkennung per SHA-256.

PRAGMA journal_mode = DELETE;
PRAGMA foreign_keys = ON;

-- ---------------------------------------------------------------- meta --
CREATE TABLE IF NOT EXISTS meta (
  key   TEXT PRIMARY KEY,
  value TEXT
);
-- Belegte Keys (Konvention):
--   schema_version   : z.B. "1"
--   db_hash          : SHA-256 der Datei beim letzten Laden/Schreiben
--   geraete_id       : Identität des zuletzt schreibenden Geräts
--   letzter_bc_import: Zeitstempel des letzten Book-Catalogue-CSV-Imports
--   aktiver_standort : id des zuletzt gewählten Standorts (optional)

INSERT OR IGNORE INTO meta (key, value) VALUES ('schema_version', '1');

-- ----------------------------------------------------------- standorte --
CREATE TABLE IF NOT EXISTS standorte (
  id        INTEGER PRIMARY KEY AUTOINCREMENT,
  name      TEXT NOT NULL UNIQUE,
  eltern_id INTEGER REFERENCES standorte(id),
  qr_code   TEXT UNIQUE                          -- 'bookloc://standort/<id>'
);

-- -------------------------------------------------------------- buecher --
CREATE TABLE IF NOT EXISTS buecher (
  id           INTEGER PRIMARY KEY AUTOINCREMENT,
  isbn         TEXT,                             -- normalisiert, nur Ziffern; NULL => fallback_nr
  fallback_nr  INTEGER,                          -- nur gefüllt wenn isbn IS NULL
  exemplar_nr  INTEGER NOT NULL DEFAULT 1,       -- startet konsequent bei 1
  standort_id  INTEGER NOT NULL REFERENCES standorte(id),
  letzter_scan DATETIME NOT NULL,
  -- Anreicherungs-Cache aus Book-Catalogue-CSV (read-only, optional):
  bc_uuid      TEXT,                             -- book_uuid aus dem CSV-Export
  titel        TEXT,
  autor        TEXT,
  cover_datei  TEXT,
  UNIQUE (isbn, exemplar_nr),
  UNIQUE (fallback_nr)
);

CREATE INDEX IF NOT EXISTS idx_buecher_isbn ON buecher(isbn);
CREATE INDEX IF NOT EXISTS idx_buecher_standort ON buecher(standort_id);

-- ------------------------------------------------------------ scan_log --
-- History: jede Standort-Zuordnung wird protokolliert.
CREATE TABLE IF NOT EXISTS scan_log (
  id          INTEGER PRIMARY KEY AUTOINCREMENT,
  buch_id     INTEGER NOT NULL REFERENCES buecher(id),
  standort_id INTEGER NOT NULL REFERENCES standorte(id),
  zeitpunkt   DATETIME NOT NULL
);

CREATE INDEX IF NOT EXISTS idx_scan_log_buch ON scan_log(buch_id);

-- --------------------------------------------------------------- views --
-- Bequeme Abfrage "Wo liegt welches Buch?" inkl. Standortpfad.
CREATE VIEW IF NOT EXISTS v_buecher AS
SELECT b.id, b.isbn, b.fallback_nr, b.exemplar_nr, b.titel, b.autor,
       s.name AS standort, b.letzter_scan
FROM buecher b
JOIN standorte s ON s.id = b.standort_id;

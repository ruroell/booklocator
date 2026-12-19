# BookLocator — Concept & Specification (v0.1)

> **Note:** The German version `KONZEPT.md` is the authoritative document.
> This is a translation for international contributors; in case of doubt,
> the German wording applies.

Companion app for [Book Catalogue](https://github.com/eleybourn/Book-Catalogue):
tracks the **physical location** of books via ISBN/QR scanning.
Title and cover data is pulled **read-only** from Book Catalogue (CSV import used
as a cache) and is never written back. The app's own mini database lives in a
user-chosen folder (cloud storage, Syncthing, …) and refreshes itself on app
start — modeled after the ecosystem principle of KeePass (*one database, many
companion tools*).

Upstream feature request: [Book-Catalogue#940](https://github.com/eleybourn/Book-Catalogue/issues/940)
(see also #248, #383, #838).

## 1. Goals / Non-Goals

**Goals**
- Capture, change and look up ISBN + location ("Where is book X?")
- Batch workflow: set location once → scan a series of books
- Title/cover enrichment from the Book Catalogue CSV export (read-only cache)
- Database file in any user-chosen folder (SAF), auto-reload on start/resume
- Desktop access to the same file (sqlite3 / DB browser / CLI)

**Non-Goals**
- Editing book metadata (Book Catalogue's job)
- Merging concurrent changes (conflict → backup copy instead)
- A custom sync engine (the user's cloud client handles syncing)

**Initial assumption:** private collection, usually one copy per title.
The data model nevertheless supports multiple copies from day one
(cf. Book-Catalogue#838).

## 2. Data Model (SQLite, `buchorte.db`)

See [`schema.sql`](schema.sql). Key points:

```sql
PRAGMA journal_mode = DELETE;   -- WAL is unsuitable for cloud sync
PRAGMA foreign_keys = ON;

CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT);
-- schema_version, db_hash, geraete_id (device id), letzter_bc_import, …

CREATE TABLE standorte (                -- locations
  id        INTEGER PRIMARY KEY AUTOINCREMENT,
  name      TEXT NOT NULL UNIQUE,
  eltern_id INTEGER REFERENCES standorte(id),   -- optional hierarchy
  qr_code   TEXT UNIQUE                          -- bookloc://standort/<id>
);

CREATE TABLE buecher (                   -- books
  id           INTEGER PRIMARY KEY AUTOINCREMENT,
  isbn         TEXT,                -- normalized, digits only; NULL => fallback
  fallback_nr  INTEGER,             -- only set when isbn IS NULL
  exemplar_nr  INTEGER NOT NULL DEFAULT 1,
  standort_id  INTEGER NOT NULL REFERENCES standorte(id),
  letzter_scan DATETIME NOT NULL,
  bc_uuid      TEXT,                -- join key to Book Catalogue
  titel        TEXT,                -- cached from CSV import
  autor        TEXT,
  cover_datei  TEXT,
  UNIQUE(isbn, exemplar_nr),
  UNIQUE(fallback_nr)
);
CREATE INDEX idx_buecher_isbn ON buecher(isbn);

CREATE TABLE scan_log (                 -- history of every assignment
  id          INTEGER PRIMARY KEY AUTOINCREMENT,
  isbn        TEXT,
  buch_id     INTEGER,
  standort_id INTEGER NOT NULL,
  zeitpunkt   DATETIME NOT NULL
);
```

## 3. QR / Scan Identifier — Specification (final)

**Canonical QR payload (machine-readable):**

```
bookloc://<isbn_normalized>/<copy_number>
```

- `isbn_normalized`: **digits only** (ISBN-10/13, no hyphens) — identical to the
  EAN, so QR scan and barcode scan produce the same key.
- `copy_number`: separated by `/`, **consistently starts at 1** — even for a
  single copy. No "implicit 1", no special cases in the parser.
- The `bookloc://` prefix ensures unambiguous attribution.

**Hyphens in the printed label** (`ISBN 978-3-453-14697-7 · Copy 2`) exist purely
for human readability and are **never** parsed.

**Scan detection (one scanner, no mode switching):**

| Payload | Meaning |
|---|---|
| 1D-EAN (978/979) | ISBN, implicit `copy_number = 1` — no sticker required |
| `bookloc://<isbn>/<nr>` | Book with ISBN, copy nr |
| `bookloc://x/<nr>` | Fallback: book without ISBN, internal ID nr |
| `bookloc://standort/<id>` | Location QR (shelf, box, carton) |

**Labels:**

| Label | QR payload | Attached to |
|---|---|---|
| Location | `bookloc://standort/7` (+ plain text "Storage · Shelf 3") | shelf, box, carton, room |
| Book (only if needed) | `bookloc://9783453146977/1` | book without ISBN / multiple copies |

Books with a readable EAN barcode do **not** need a sticker.

## 4. Scan Flows

**Flow 1 — Batch (location preset):** select the active location chip
("📍 Office") → scan a series of ISBNs; each scan assigns the book to the
active location. If no active location is set → warning, no silent assignment.

**Flow 2 — Location QR first:** scan the location QR at the shelf → the active
location switches → then scan books. Same result as Flow 1, just faster.

**Flow 3 — Lookup:** scan a book's barcode (via "🔍 Find book") → shows title,
**current location** and last movement (from `scan_log`), without changing
anything. Edge cases:

| Case | Display |
|---|---|
| Location set | location + last movement |
| Book recorded, never scanned | "Location unknown — no scan recorded yet" |
| Book not in database | "Not recorded" + ISBN to copy (create it in Book Catalogue) |
| No BC data | no title, but fully functional |

**Flow 4 — Location detail view:** tap the location chip or scan a location QR
via "What's here?" → list of all books at the location (including
sub-locations), sortable by title / "no BC data" / "last moved".
Optional: inventory mode (check the list against reality; missing books are
flagged as "probably no longer here", not deleted).

## 5. Book Catalogue Integration (read-only)

- Import of the CSV export (Admin → Export; contains `book_uuid` + ISBN)
- The import only fills cache fields (`bc_uuid`, `titel`, `autor`, `cover_datei`)
- Books without a CSV match remain fully usable (just without title/cover)

**"Not registered in Book Catalogue" hint** (per book display):

| Situation | Indication |
|---|---|
| `bc_uuid` present | normal ✅ |
| No match in BC cache, cache current | ⚠ "Not registered in Book Catalogue" + ISBN to copy over |
| Cache stale | neutral hint "BC data from <date>" (no false alarm) |
| Book without ISBN (fallback) | hint only if the CSV also has no title match |

Prerequisite for a hard warning: `meta.letzter_bc_import` is fresh enough.
Until then: neutral "no BC data".

**Outlook:** automated export / read-only ContentProvider suggested upstream
(Book-Catalogue#940). Would eventually also enable a direct "create in BC" jump.

## 6. Sync & File Handling

- Folder via SAF (`ACTION_OPEN_DOCUMENT_TREE`), persistable URI permission
- **Atomic writes**: tmp file → `rename`; never write directly into the
  syncing file
- `journal_mode=DELETE` (no WAL)
- Change detection: **SHA-256 over the file** (not `lastModified`),
  stored in `meta.db_hash`; compared on app start and `onResume`
- External change (different device, `meta.geraete_id` differs):
  create `buchorte.conflict-<ts>.db`, inform the user — no merging
- Desktop access: same file (sqlite3 / DB browser), same locking rule

## 7. Milestones

- **M1:** Database + SAF folder + atomic writes + auto-reload (SHA-256)
- **M2:** ISBN scanning (ML Kit/ZXing), location preset, lookup view (Flows 1, 3)
- **M3:** Location QR generation + Flow 2; scan_log history
- **M4:** CSV import (cache enrichment) + "not registered" hint
- **M5 (optional):** Location detail view/inventory; CLI tool / desktop view

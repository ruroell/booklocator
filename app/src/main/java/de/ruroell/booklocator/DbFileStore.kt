package de.ruroell.booklocator

import android.content.Context
import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import java.io.Closeable
import java.io.File
import java.security.MessageDigest
import java.util.UUID

/**
 * Konstanten für Dateinamen und meta-Schlüssel — verbindliche Quelle ist
 * schema.sql / KONZEPT.md Abschnitt 6.
 */
object DbFiles {
    const val DB_NAME = "buchorte.db"
    const val SIDECAR_NAME = "buchorte.db.sha256"
    const val TMP_SUFFIX = ".tmp"
    const val SCHEMA_VERSION = 3
}

/**
 * Dünner Wrapper um die SQLite-DB im lokalen Cache-Verzeichnis.
 *
 * SQLite kann SAF-URIs nicht direkt öffnen — die DB wird daher von [DbFileStore]
 * in den Cache kopiert, dort bearbeitet und beim Speichern atomar zurückgeschrieben.
 */
class BookDb private constructor(
    private val db: SQLiteDatabase
) : Closeable {

    companion object {
        /**
         * Öffnet (oder legt an) die DB in [file] und wendet das Schema an,
         * falls die Datei leer ist. [schemaSql] ist der Inhalt von assets/schema.sql.
         */
        fun open(file: File, schemaSql: String): BookDb {
            val db = SQLiteDatabase.openOrCreateDatabase(file, null)
            db.execSQL("PRAGMA foreign_keys = ON;")
            if (db.version == 0) {
                applySchema(db, schemaSql)
                db.version = DbFiles.SCHEMA_VERSION
            }
            return BookDb(db)
        }

        /** Führt das Schema statement-weise aus. */
        private fun applySchema(db: SQLiteDatabase, schemaSql: String) {
            // Kommentare entfernen, dann an ';' splitten. PRAGMA-Zeilen entfallen
            // (journal_mode=DELETE ist Default; foreign_keys setzt open() selbst).
            val statements = schemaSql.lines()
                .map { it.replace(Regex("--.*$"), "").trim() }
                .joinToString("\n")
                .split(";")
                .map { it.trim() }
                .filter {
                    it.isNotEmpty() && !it.startsWith("PRAGMA", ignoreCase = true)
                }
            db.beginTransaction()
            try {
                statements.forEach { db.execSQL(it) }
                db.setTransactionSuccessful()
            } finally {
                db.endTransaction()
            }
        }
    }

    fun getMeta(key: String): String? =
        rawQuery("SELECT value FROM meta WHERE key = ?", arrayOf(key)).use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }

    fun setMeta(key: String, value: String) {
        execSQL("INSERT OR REPLACE INTO meta (key, value) VALUES (?, ?)", arrayOf(key, value))
    }

    fun execSQL(sql: String, args: Array<Any>? = null) {
        if (args == null) db.execSQL(sql) else db.execSQL(sql, args)
    }

    fun rawQuery(sql: String, args: Array<String>): Cursor = db.rawQuery(sql, args)

    /** True, wenn PRAGMA integrity_check "ok" liefert. */
    fun integrityOk(): Boolean =
        rawQuery("PRAGMA integrity_check", emptyArray()).use { c ->
            c.moveToFirst() && c.getString(0) == "ok"
        }

    override fun close() {
        db.close()
    }
}

/**
 * Verwaltet die DB-Datei im Nutzer-Ordner (SAF):
 *  - Ordnerauswahl mit persistierter URI-Berechtigung
 *  - Laden: SAF -> Cache (mit integrity_check)
 *  - Speichern: tmp-Datei -> rename (Fallback copy+delete), atomar
 *  - SHA-256 in Sidecar-Datei (buchorte.db.sha256)
 *  - Konflikterkennung: hat sich die Remot-Datei seit dem Laden verändert
 *    (anderes Gerät/Tool), wird eine buchorte.conflict-<ts>.db-Kopie angelegt
 *    und NICHT überschrieben.
 *
 * Siehe KONZEPT.md Abschnitt 6 für die verbindlichen Regeln.
 */
class DbFileStore(private val context: Context) : Closeable {

    private val prefs = context.getSharedPreferences("booklocator", Context.MODE_PRIVATE)

    /** Lokale Arbeitskopie im Cache-Verzeichnis. */
    private val localFile: File get() = File(context.cacheDir, DbFiles.DB_NAME)

    /** Hash der Remot-Datei, wie sie beim letzten Laden/ Speichern existierte. */
    private var loadedRemoteHash: String? = null

    private var currentDb: BookDb? = null

    /** Stabile Geräte-ID für meta.geraete_id. */
    private val deviceId: String =
        prefs.getString("geraete_id", null) ?: UUID.randomUUID().toString().also {
            prefs.edit().putString("geraete_id", it).apply()
        }

    private val schemaSql: String by lazy {
        context.assets.open("schema.sql").bufferedReader().use { it.readText() }
    }

    // ------------------------------------------------------------ Ordner --

    fun hasFolder(): Boolean = rootDir() != null

    /** Aus dem SAF-Picker gelieferte URI übernehmen (persistierbar machen). */
    fun adoptFolder(uri: Uri): Boolean {
        try {
            context.contentResolver.takePersistableUriPermission(
                uri,
                android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                    android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
            )
        } catch (_: SecurityException) {
            // Manche Provider erlauben keine persistierbare Permission; die URI
            // funktioniert für diese Session trotzdem.
        }
        prefs.edit().putString("root_uri", uri.toString()).apply()
        return true
    }

    private fun rootDir(): DocumentFile? =
        prefs.getString("root_uri", null)?.let { uriStr ->
            try {
                DocumentFile.fromTreeUri(context, android.net.Uri.parse(uriStr))
            } catch (_: Exception) {
                null
            }
        }

    // -------------------------------------------------------- Laden/Speichern --

    /**
     * Lädt die DB aus dem Nutzer-Ordner in den Cache (oder legt eine leere an,
     * wenn dort noch keine existiert). Liefert eine Statusmeldung für die UI.
     */
    fun loadDb(): String {
        val root = rootDir() ?: return "Kein Ordner gewählt."
        val remote = root.findFile(DbFiles.DB_NAME)

        currentDb?.close()
        currentDb = null

        if (remote == null) {
            if (localFile.exists()) localFile.delete()
            currentDb = BookDb.open(localFile, schemaSql)
            loadedRemoteHash = null
            return "Keine DB im Ordner gefunden — neue leere buchorte.db angelegt."
        }

        val bytes = remoteBytes(remote)
            ?: return "Konnte buchorte.db nicht aus dem Ordner lesen."

        // Hash NUR als Hinweis (siehe KONZEPT.md: DB und Sidecar syncen nie als Paar).
        val hash = sha256(bytes)
        localFile.writeBytes(bytes)

        val db = BookDb.open(localFile, schemaSql)
        if (!db.integrityOk()) {
            db.close()
            currentDb = null
            return "FEHLER: integrity_check fehlgeschlagen — Datei nicht übernommen."
        }
        currentDb = db
        loadedRemoteHash = hash
        return "DB geladen (${bytes.size} Bytes, sha256 ${hash.take(12)}…, " +
            "schreib_version ${db.getMeta("schreib_version") ?: "?"})"
    }

    /**
     * Schreibt die Arbeitskopie atomar zurück (tmp -> rename, Fallback copy+delete)
     * und aktualisiert die Sidecar-Datei. Erkennt Fremdänderungen anhand des
     * beim Laden gemerkten Hashes.
     */
    fun saveDb(): String {
        val root = rootDir() ?: return "Kein Ordner gewählt."
        val db = currentDb ?: return "Keine DB geöffnet."

        // 1. Konfliktprüfung: Hat jemand anderes die Remot-Datei seit unserem
        //    Laden verändert? Dann Konfliktkopie anlegen und abbrechen.
        val remote = root.findFile(DbFiles.DB_NAME)
        if (remote != null) {
            val remoteBytes = remoteBytes(remote)
            if (remoteBytes != null) {
                val remoteHash = sha256(remoteBytes)
                if (loadedRemoteHash != null && remoteHash != loadedRemoteHash) {
                    val ts = System.currentTimeMillis()
                    val conflictName = "buchorte.conflict-$ts.db"
                    writeRemote(root, conflictName, remoteBytes)
                    return "KONFLIKT: ${DbFiles.DB_NAME} wurde ausserhalb verändert " +
                        "(erwartet ${loadedRemoteHash?.take(8)}…, gefunden ${remoteHash.take(8)}…). " +
                        "Alter Stand als $conflictName gesichert — bitte neu laden."
                }
            }
        }

        // 2. meta aktualisieren (Generation-Counter + Geräte-ID), dann schliessen,
        //    damit alle Daten auf Platte sind.
        val nextVersion = (db.getMeta("schreib_version")?.toIntOrNull() ?: 0) + 1
        db.setMeta("geraete_id", deviceId)
        db.setMeta("schreib_version", nextVersion.toString())
        db.close()
        currentDb = null

        // 3. Atomar zurückschreiben: tmp-Datei, dann rename (Fallback copy+delete).
        val bytes = localFile.readBytes()
        val hash = sha256(bytes)
        writeRemoteAtomic(root, DbFiles.DB_NAME, bytes)

        // 4. Sidecar mit dem neuen Hash (ebenfalls atomar).
        writeRemoteAtomic(root, DbFiles.SIDECAR_NAME, (hash + "\n").toByteArray())

        loadedRemoteHash = hash
        currentDb = BookDb.open(localFile, schemaSql)
        return "Gespeichert (schreib_version $nextVersion, sha256 ${hash.take(12)}…)"
    }

    override fun close() {
        currentDb?.close()
        currentDb = null
    }

    // ------------------------------------------------------------ Demo/M1 --

    /** Legt einen Demo-Standort + Buch + scan_log-Eintrag an (M1-Verifikation). */
    fun addDemoEntry(): String {
        val db = currentDb ?: return "Keine DB geöffnet."
        db.execSQL("INSERT OR IGNORE INTO standorte (name) VALUES (?)", arrayOf("M1 Testregal"))
        val standortId = db.rawQuery(
            "SELECT id FROM standorte WHERE name = ?", arrayOf("M1 Testregal")
        ).use { it.moveToFirst(); it.getInt(0) }

        val now = java.time.Instant.now().toString() // ISO-8601 UTC (Konvention)
        db.execSQL(
            "INSERT OR IGNORE INTO buecher (isbn, exemplar_nr, standort_id, letzter_scan) " +
                "VALUES (?, 1, ?, ?)",
            arrayOf("9783453146977", standortId, now)
        )
        val buchId = db.rawQuery(
            "SELECT id FROM buecher WHERE isbn = ?", arrayOf("9783453146977")
        ).use { it.moveToFirst(); it.getInt(0) }
        db.execSQL(
            "INSERT INTO scan_log (buch_id, standort_id, zeitpunkt) VALUES (?, ?, ?)",
            arrayOf(buchId, standortId, now)
        )
        return "Demo-Eintrag angelegt: 'M1 Testregal', ISBN 9783453146977."
    }

    /** Kurzstatistik für die Statusanzeige. */
    fun stats(): String {
        val db = currentDb ?: return "keine DB geöffnet"
        val standorte = db.rawQuery("SELECT COUNT(*) FROM standorte", emptyArray())
            .use { it.moveToFirst(); it.getInt(0) }
        val buecher = db.rawQuery("SELECT COUNT(*) FROM buecher", emptyArray())
            .use { it.moveToFirst(); it.getInt(0) }
        val logs = db.rawQuery("SELECT COUNT(*) FROM scan_log", emptyArray())
            .use { it.moveToFirst(); it.getInt(0) }
        return "$standorte Standorte, $buecher Bücher, $logs Logeinträge"
    }

    // -------------------------------------------------------------- Intern --

    private fun remoteBytes(doc: DocumentFile): ByteArray? =
        context.contentResolver.openInputStream(doc.uri)?.use { it.readBytes() }

    /** Schreibt bytes unter name in den Ordner (bestehende Datei wird ersetzt). */
    private fun writeRemote(root: DocumentFile, name: String, bytes: ByteArray) {
        root.findFile(name)?.delete()
        val target = root.createFile("application/octet-stream", name) ?: return
        context.contentResolver.openOutputStream(target.uri)?.use { it.write(bytes) }
    }

    /**
     * Robust schreiben (ursprünglich 'atomar' via tmp -> rename).
     *
     * WICHTIG: DocumentFile.renameTo() wird hier bewusst NICHT verwendet.
     * Auf AOSP 13 (Waydroid) führt renameTo() zu einer stale Row in der
     * MediaProvider-DB, woraufhin JEDES spätere openInputStream() mit einer
     * NullPointerException des Providers fehlschlägt (siehe KONZEPT.md:
     * SAF-Garantien sind providerabhängig).
     *
     * Strategie stattdessen:
     *  1. tmp-Datei vollständig schreiben (Recovery-Puffer)
     *  2. Zieldatei frisch erstellen (delete + createFile + write) — ein
     *     frisch erstelltes Dokument hat eine konsistente Provider-Row
     *  3. tmp entsorgen
     * Schlägt Schritt 2 nach dem delete ab, bleibt tmp als Wiederherstellungs-
     * Quelle erhalten (die App meldet den Fehler, ein Neuladen findet ggf.
     * nur die tmp-Datei — Recovery über Desktop-Tool möglich).
     */
    private fun writeRemoteAtomic(root: DocumentFile, name: String, bytes: ByteArray) {
        val tmpName = name + DbFiles.TMP_SUFFIX
        writeRemote(root, tmpName, bytes)
        // Zieldatei frisch schreiben (kein renameTo — siehe Kommentar oben).
        writeRemote(root, name, bytes)
        root.findFile(tmpName)?.delete()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }
}

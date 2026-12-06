package app.migaku.bridge.probe

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import app.migaku.bridge.core.DuplicateHistoryStore
import app.migaku.bridge.core.LearningLanguage
import java.io.Closeable
import java.security.MessageDigest
import java.util.Locale

/** Private, hash-only duplicate history shared by AccessibilityService instances. */
class AndroidDuplicateHistoryStore(context: Context) : DuplicateHistoryStore, Closeable {
    private val database: SQLiteDatabase = context.openOrCreateDatabase(DATABASE_NAME, Context.MODE_PRIVATE, null)

    init {
        database.execSQL(
            """CREATE TABLE IF NOT EXISTS delivered_text (
                language TEXT NOT NULL,
                digest TEXT NOT NULL,
                delivered_at_wall_ms INTEGER NOT NULL,
                PRIMARY KEY(language, digest)
            )""".trimIndent(),
        )
    }

    @Synchronized
    override fun findDeliveredAt(
        language: LearningLanguage,
        canonicalText: String,
        nowElapsedMillis: Long,
    ): Long? {
        val digest = digest(canonicalText)
        database.query(
            "delivered_text",
            arrayOf("delivered_at_wall_ms"),
            "language = ? AND digest = ?",
            arrayOf(language.code, digest),
            null,
            null,
            null,
            "1",
        ).use { cursor ->
            if (!cursor.moveToFirst()) return null
            val deliveredAtWall = cursor.getLong(0)
            // Translate persisted wall time into this process's elapsed domain.
            // Clock rollback errs toward temporary suppression, not a duplicate.
            val age = (System.currentTimeMillis() - deliveredAtWall).coerceAtLeast(0L)
            return nowElapsedMillis - age
        }
    }

    @Synchronized
    override fun recordDelivered(
        language: LearningLanguage,
        canonicalText: String,
        deliveredAtElapsedMillis: Long,
    ) {
        val values = ContentValues().apply {
            put("language", language.code)
            put("digest", digest(canonicalText))
            put("delivered_at_wall_ms", System.currentTimeMillis())
        }
        database.insertWithOnConflict("delivered_text", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    @Synchronized
    override fun clear(language: LearningLanguage) {
        database.delete("delivered_text", "language = ?", arrayOf(language.code))
    }

    @Synchronized
    override fun close() {
        if (database.isOpen) database.close()
    }

    private fun digest(text: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(Locale.ROOT, it) }
    }

    private companion object {
        const val DATABASE_NAME = "immersion-duplicate-history.db"
    }
}

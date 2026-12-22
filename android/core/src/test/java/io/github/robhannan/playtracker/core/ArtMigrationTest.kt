package io.github.robhannan.playtracker.core

import io.github.robhannan.playtracker.core.db.Db
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The art part of the schema (core/db/Db.kt) and the opener's file cleanup for it (android/AndroidSql.kt). */
class ArtMigrationTest {
    @Test fun migrationToVersion7KeepsUrlsDropsFilesAndAddsTheMatchTable() {
        val sql = Db.MIGRATION_V7_SQL.joinToString("\n")
        assertTrue(sql.contains("CREATE TABLE art_v7") && sql.contains("ALTER TABLE art_v7 RENAME TO art") && sql.contains("DROP TABLE art"))
        assertTrue("old URLs kept as platform rows", sql.contains("INSERT INTO art_v7(source, source_game_id, role, origin, url, shape, status) SELECT source, source_game_id, role, 'platform', url, shape, 'ok' FROM art"))
        val create = sql.substringAfter("CREATE TABLE art_v7").substringBefore(")\"\"\"").substringBefore("INSERT INTO")
        assertFalse("no file, bytes or fetched_at columns any more", create.contains("file") || create.contains("bytes") || create.contains("fetched_at"))
        assertTrue(sql.contains("CREATE TABLE IF NOT EXISTS sgdb_game") && sql.contains("PRIMARY KEY (source, source_game_id, role, origin)"))
        // The source: version 7, the cache directory deleted on upgrade from an older version, and nothing left that writes files.
        val db = sourceText("core/db/Db.kt")
        assertTrue(db.contains("const val VERSION = 19") && db.contains("7 to { db -> MIGRATION_V7_SQL.forEach(db::execSQL) }"))
        // The cache directory is Android's files dir, so the SHIELD's opener deletes it, not core.
        assertTrue(sourceText("android/AndroidSql.kt").contains("if (oldVersion < 7) runCatching { File(appContext.filesDir, \"art\").deleteRecursively() }"))
        for (gone in listOf("ArtFetcher", "ArtStore", "ArtImage")) assertFalse(gone, listOf("android", "core/host").any { sourceFile("$it/$gone.kt") != null })
    }
}

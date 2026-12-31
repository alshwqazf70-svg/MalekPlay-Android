package com.malekplay

import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.platform.app.InstrumentationRegistry
import com.malekplay.data.local.MalekPlayDatabase
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import androidx.test.ext.junit.runners.AndroidJUnit4

/**
 * Exercises exported Room schemas and real Room migration validation without
 * MigrationTestHelper. The latter currently crashes on this dependency graph
 * with a kotlinx.serialization GeneratedSerializer AbstractMethodError before
 * migration code is reached.
 */
@RunWith(AndroidJUnit4::class)
class RoomMigrationInstrumentedTest {

    @Test
    fun exportedVersionsTwoAndThreeMigrateToTheGeneratedVersionFourSchema() {
        for (version in listOf(2, 3)) {
            val name = "migration-$version-to-4.db"
            val context = InstrumentationRegistry.getInstrumentation().targetContext
            context.deleteDatabase(name)
            createExportedDatabase(context.getDatabasePath(name), version)
            SQLiteDatabase.openDatabase(context.getDatabasePath(name).path, null, SQLiteDatabase.OPEN_READWRITE).use {
                it.execSQL("INSERT INTO playlists (playlistId, name, createdAtMs, sortOrder) VALUES ('kept', 'Saved', 100, 0)")
                it.execSQL("INSERT INTO playlist_items (playlistId, mediaId, position, addedAtMs) VALUES ('kept', 'media', 0, 200)")
            }

            val database = Room.databaseBuilder(context, MalekPlayDatabase::class.java, name)
                .addMigrations(
                    MalekPlayDatabase.MIGRATION_1_2,
                    MalekPlayDatabase.MIGRATION_2_3,
                    MalekPlayDatabase.MIGRATION_3_4
                )
                .allowMainThreadQueries()
                .build()
            try {
                val migrated = database.openHelper.writableDatabase
                assertEquals(4, migrated.version)
                migrated.query("SELECT COUNT(*) FROM playlist_items WHERE playlistId = 'kept'").use {
                    assertTrue(it.moveToFirst())
                    assertEquals(1, it.getInt(0))
                }
                migrated.query("PRAGMA foreign_key_check").use {
                    assertFalse("Migrated schema must have no foreign-key violations", it.moveToFirst())
                }
                migrated.execSQL("DELETE FROM playlists WHERE playlistId = 'kept'")
                migrated.query("SELECT COUNT(*) FROM playlist_items").use {
                    assertTrue(it.moveToFirst())
                    assertEquals(0, it.getInt(0))
                }
            } finally {
                database.close()
                context.deleteDatabase(name)
            }
        }
    }

    @Test
    fun versionThreeDatabaseMigratesThroughRoomWithoutLosingPlaylistData() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val databaseName = "malekplay-migration-v3-to-v4.db"
        context.deleteDatabase(databaseName)
        createExportedDatabase(context.getDatabasePath(databaseName), 3)
        SQLiteDatabase.openDatabase(context.getDatabasePath(databaseName).path, null, SQLiteDatabase.OPEN_READWRITE).use {
            it.execSQL("INSERT INTO playlists (playlistId, name, createdAtMs, sortOrder) VALUES ('saved-list', 'Saved', 100, 0)")
            it.execSQL("INSERT INTO playlist_items (playlistId, mediaId, position, addedAtMs) VALUES ('saved-list', 'media-1', 0, 200)")
            it.execSQL("INSERT INTO playlist_items (playlistId, mediaId, position, addedAtMs) VALUES ('missing-list', 'orphan-media', 1, 300)")
        }

        val database = Room.databaseBuilder(context, MalekPlayDatabase::class.java, databaseName)
            .addMigrations(MalekPlayDatabase.MIGRATION_3_4)
            .allowMainThreadQueries()
            .build()
        try {
            val migrated = database.openHelper.writableDatabase
            assertEquals(4, migrated.version)
            migrated.query("SELECT playlistId, mediaId, position, addedAtMs FROM playlist_items").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("saved-list", cursor.getString(0))
                assertEquals("media-1", cursor.getString(1))
                assertEquals(0, cursor.getInt(2))
                assertEquals(200L, cursor.getLong(3))
                assertFalse(cursor.moveToNext())
            }
            migrated.query("PRAGMA foreign_key_check").use {
                assertFalse("Room migration must preserve referential integrity", it.moveToFirst())
            }
            migrated.execSQL("DELETE FROM playlists WHERE playlistId = 'saved-list'")
            migrated.query("SELECT COUNT(*) FROM playlist_items").use {
                assertTrue(it.moveToFirst())
                assertEquals(0, it.getInt(0))
            }
        } finally {
            database.close()
            context.deleteDatabase(databaseName)
        }
    }

    private fun createExportedDatabase(file: File, version: Int) {
        file.parentFile?.mkdirs()
        val schemaFile = sequenceOf(
            File("schemas/com.malekplay.data.local.MalekPlayDatabase/$version.json"),
            File("app/schemas/com.malekplay.data.local.MalekPlayDatabase/$version.json")
        ).firstOrNull { it.isFile }
            ?: error("Missing exported Room schema for version $version")
        val entities = JSONObject(schemaFile.readText())
            .getJSONObject("database")
            .getJSONArray("entities")
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            for (index in 0 until entities.length()) {
                val entity = entities.getJSONObject(index)
                val table = entity.getString("tableName")
                db.execSQL(entity.getString("createSql").replace("${'$'}{TABLE_NAME}", table))
                val indices = entity.optJSONArray("indices") ?: continue
                for (indexInTable in 0 until indices.length()) {
                    db.execSQL(
                        indices.getJSONObject(indexInTable).getString("createSql")
                            .replace("${'$'}{TABLE_NAME}", table)
                    )
                }
            }
            db.version = version
        }
    }
}

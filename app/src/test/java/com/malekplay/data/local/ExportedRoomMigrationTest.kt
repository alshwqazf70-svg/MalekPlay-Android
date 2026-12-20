package com.malekplay.data.local

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28], manifest = Config.NONE)
class ExportedRoomMigrationTest {
    @Test fun legacyVersionOneMigratesThroughAllThreeStepsWithoutLosingMedia() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val name = "legacy-v1-room.db"
        context.deleteDatabase(name)
        val file = context.getDatabasePath(name)
        file.parentFile!!.mkdirs()
        SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
            db.execSQL("""CREATE TABLE media_items (
                mediaId TEXT NOT NULL PRIMARY KEY, title TEXT NOT NULL,
                duration INTEGER NOT NULL, uri TEXT NOT NULL, mimeType TEXT NOT NULL,
                sizeBytes INTEGER NOT NULL, dateAdded INTEGER NOT NULL,
                isVideo INTEGER NOT NULL, thumbnailPath TEXT)""")
            db.execSQL("INSERT INTO media_items VALUES ('kept', 'Movie', 120000, 'content://media/1', 'video/mp4', 4096, 100, 1, NULL)")
            db.version = 1
        }
        val room = Room.databaseBuilder(context, MalekPlayDatabase::class.java, name)
            .addMigrations(MalekPlayDatabase.MIGRATION_1_2, MalekPlayDatabase.MIGRATION_2_3, MalekPlayDatabase.MIGRATION_3_4)
            .allowMainThreadQueries().build()
        try {
            val db = room.openHelper.writableDatabase
            assertEquals(4, db.version)
            db.query("SELECT title, durationMs FROM media_items WHERE mediaId = 'kept'").use {
                assertTrue(it.moveToFirst())
                assertEquals("Movie", it.getString(0))
                assertEquals(120000L, it.getLong(1))
            }
            db.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
        } finally {
            room.close()
            context.deleteDatabase(name)
        }
    }

    @Test fun exportedVersionsMigrateAndRoomValidatesTheActualSchema() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        for (version in listOf(2, 3)) {
            val name = "exported-room-$version.db"
            context.deleteDatabase(name)
            val file = context.getDatabasePath(name)
            file.parentFile!!.mkdirs()
            val schemaFile = sequenceOf(
                File("schemas/com.malekplay.data.local.MalekPlayDatabase/$version.json"),
                File("app/schemas/com.malekplay.data.local.MalekPlayDatabase/$version.json")
            ).first { it.isFile }
            val entities = JSONObject(schemaFile.readText()).getJSONObject("database").getJSONArray("entities")
            SQLiteDatabase.openOrCreateDatabase(file, null).use { db ->
                for (i in 0 until entities.length()) {
                    val entity = entities.getJSONObject(i)
                    val table = entity.getString("tableName")
                    db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
                    val indices = entity.optJSONArray("indices") ?: continue
                    for (j in 0 until indices.length()) {
                        db.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
                    }
                }
                db.execSQL("INSERT INTO playlists VALUES ('saved', 'Saved', 100, 0)")
                db.execSQL("INSERT INTO playlist_items VALUES ('saved', 'media', 0, 200)")
                db.version = version
            }
            val room = Room.databaseBuilder(context, MalekPlayDatabase::class.java, name)
                .addMigrations(MalekPlayDatabase.MIGRATION_1_2, MalekPlayDatabase.MIGRATION_2_3, MalekPlayDatabase.MIGRATION_3_4)
                .allowMainThreadQueries().build()
            try {
                val db = room.openHelper.writableDatabase
                assertEquals(4, db.version)
                db.query("SELECT COUNT(*) FROM playlist_items WHERE playlistId = 'saved'").use {
                    assertTrue(it.moveToFirst())
                    assertEquals(1, it.getInt(0))
                }
                db.query("PRAGMA foreign_key_check").use { assertFalse(it.moveToFirst()) }
                db.execSQL("DELETE FROM playlists WHERE playlistId = 'saved'")
                db.query("SELECT COUNT(*) FROM playlist_items").use {
                    assertTrue(it.moveToFirst())
                    assertEquals(0, it.getInt(0))
                }
            } finally {
                room.close()
                context.deleteDatabase(name)
            }
        }
    }
}

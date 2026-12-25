package tv.own.owntv.core.database

import androidx.room.Room
import androidx.sqlite.SQLiteConnection
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import androidx.sqlite.execSQL
import org.json.JSONObject
import org.robolectric.RuntimeEnvironment
import java.io.File

/** An in-memory database for Robolectric tests, on the engine the app ships. */
fun jvmTestDatabase(): OwnTVDatabase =
    Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), OwnTVDatabase::class.java)
        .setDriver(BundledSQLiteDriver())
        .allowMainThreadQueries()
        .build()

/** Creates the tables and indexes of an exported schema version, as an installed app of that version has them. */
fun createExportedSchema(db: SQLiteConnection, version: Int) {
    val file = File("schemas/tv.own.owntv.core.database.OwnTVDatabase/$version.json")
    val database = JSONObject(file.readText()).getJSONObject("database")
    val entities = database.getJSONArray("entities")
    for (i in 0 until entities.length()) {
        val entity = entities.getJSONObject(i)
        val table = entity.getString("tableName")
        db.execSQL(entity.getString("createSql").replace("\${TABLE_NAME}", table))
        val indices = entity.optJSONArray("indices") ?: continue
        for (j in 0 until indices.length()) {
            db.execSQL(indices.getJSONObject(j).getString("createSql").replace("\${TABLE_NAME}", table))
        }
    }
    val setup = database.getJSONArray("setupQueries")
    for (i in 0 until setup.length()) db.execSQL(setup.getString(i))
    db.execSQL("PRAGMA user_version = $version")
}

/** Every row of [sql] as text, columns joined by `|`, null as `-`. */
fun SQLiteConnection.rows(sql: String): List<String> = prepare(sql).use { s ->
    buildList {
        while (s.step()) add((0 until s.getColumnCount()).joinToString("|") { if (s.isNull(it)) "-" else s.getText(it) })
    }
}

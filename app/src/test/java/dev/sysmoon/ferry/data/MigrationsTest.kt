package dev.sysmoon.ferry.data

import android.database.Cursor
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy

class MigrationsTest {
    /** Every version from 1 to the current one has an upgrade step, in order, with no gaps. */
    @Test
    fun migrationsCoverEveryVersion() {
        val steps = FerryDatabase.migrations().map { it.startVersion to it.endVersion }
        val expected = (1 until FerryDatabase.VERSION).map { it to it + 1 }
        assertEquals(
            "Add a Migration for the new schema version (and list it in FerryDatabase.migrations)",
            expected, steps,
        )
    }

    private fun entities(version: Int): Map<String, JsonObject> =
        Json.parseToJsonElement(File("schemas/dev.sysmoon.ferry.data.FerryDatabase/$version.json").readText())
            .jsonObject.getValue("database").jsonObject.getValue("entities").jsonArray
            .associate { it.jsonObject.getValue("tableName").jsonPrimitive.content to it.jsonObject }

    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content

    /** Each column as ALTER TABLE would add it. */
    private fun columns(entity: JsonObject): Map<String, String> = (entity.getValue("fields") as JsonArray).map { it.jsonObject }.associate { f ->
        val default = f["defaultValue"]?.jsonPrimitive?.content?.let { " DEFAULT $it" }.orEmpty()
        f.text("columnName") to f.text("affinity") + (if (f.text("notNull") == "true") " NOT NULL" else "") + default
    }

    /** What the v7 step runs on a database whose customised rows are [rows]. */
    private fun upgrade(rows: List<List<Any?>>, hiddenGroups: Set<String>): Pair<List<String>, List<List<Any?>>> {
        val statements = mutableListOf<String>()
        val inserted = mutableListOf<List<Any?>>()
        var at = -1
        val cursor = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(Cursor::class.java)) { _, method, args ->
            when (method.name) {
                "moveToNext" -> ++at < rows.size
                "getLong" -> (rows[at][args[0] as Int] as Number).toLong()
                "getInt" -> (rows[at][args[0] as Int] as Number).toInt()
                "getString" -> rows[at][args[0] as Int]
                else -> null
            }
        } as Cursor
        val db = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(SupportSQLiteDatabase::class.java)) { _, method, args ->
            when (method.name) {
                "query" -> cursor
                "execSQL" -> { if (args.size == 1) statements += args[0] as String else inserted += (args[1] as Array<*>).toList(); null }
                else -> null
            }
        } as SupportSQLiteDatabase
        FerryDatabase.migrations { hiddenGroups }.single { it.startVersion == 6 }.migrate(db)
        return statements to inserted
    }

    /** Room refuses to open a database whose tables differ from the schema it was built with. */
    @Test
    fun v7TablesMatchTheExportedSchema() {
        val (statements, _) = upgrade(emptyList(), emptySet())
        val before = entities(6)
        val after = entities(7)
        val expected = after.flatMap { (table, entity) ->
            val old = before[table] ?: return@flatMap listOf(entity.text("createSql").replace("\${TABLE_NAME}", table))
            (columns(entity) - columns(old).keys).map { (name, type) -> "ALTER TABLE $table ADD COLUMN $name $type" }
        }
        assertEquals(expected.toSet(), statements.toSet())
        assertTrue("no column may change or go", before.all { (table, old) -> columns(after.getValue(table)).entries.containsAll(columns(old).entries) })
    }

    @Test
    fun v7CarriesOverFavouritesHiddenChannelsAndOrder() {
        val live = "http://tv.example/live/u/p"
        val rows = listOf(
            // sourceId, id, streamUrl, groupTitle, primaryId, favourite, hidden, sortOrder
            listOf(1, "fav", "$live/10.ts", "News", null, 1, 0, 2),
            listOf(1, "hand", "$live/11.ts", "News", null, 0, 1, Int.MAX_VALUE),
            listOf(1, "backup", "$live/12.ts", "News", "hand", 0, 0, Int.MAX_VALUE),
            listOf(1, "group", "$live/13.ts", "Kids", null, 0, 1, Int.MAX_VALUE),
            listOf(2, "other", "http://m3u.example/a.m3u8?token=1", null, null, 0, 1, Int.MAX_VALUE),
        )
        val none = Int.MAX_VALUE
        assertEquals(
            listOf(
                listOf(1L, "1:x10", "fav", 1, null, 2),
                listOf(1L, "1:x11", "hand", 0, 1, none),
                listOf(1L, "1:x12", "backup", 0, 1, none),
                listOf(2L, "2:http://m3u.example/a.m3u8", "other", 0, 1, none),
            ),
            upgrade(rows, setOf("Kids")).second,
        )
    }
}

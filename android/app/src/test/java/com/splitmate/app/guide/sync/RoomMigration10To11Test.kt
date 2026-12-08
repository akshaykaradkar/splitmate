package com.splitmate.app.guide.sync

import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.sqlite.db.SupportSQLiteOpenHelper
import androidx.sqlite.db.framework.FrameworkSQLiteOpenHelperFactory
import androidx.test.core.app.ApplicationProvider
import com.splitmate.app.data.SplitMateRoomDatabase
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * rc36: Room 10 -> 11 adds one text column (`cancelInfo`) to `expenses`. Run against a real SQLite
 * database: the table is built the way rc35 had it, a row is put in, the migration runs, and the
 * result is compared with the table Room itself would create for this build.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class RoomMigration10To11Test {

    private fun generatedExpensesDdl(): String? {
        val impl = listOf(
            "build/generated/ksp/debug/java/com/splitmate/app/data/SplitMateRoomDatabase_Impl.java",
            "app/build/generated/ksp/debug/java/com/splitmate/app/data/SplitMateRoomDatabase_Impl.java",
            "build/generated/ksp/debug/kotlin/com/splitmate/app/data/SplitMateRoomDatabase_Impl.kt",
            "app/build/generated/ksp/debug/kotlin/com/splitmate/app/data/SplitMateRoomDatabase_Impl.kt"
        ).map(::File).firstOrNull { it.exists() } ?: return null
        return Regex("\"(CREATE TABLE IF NOT EXISTS `expenses`[^\"]*)\"").find(impl.readText())?.groupValues?.get(1)
    }

    private data class Col(val name: String, val type: String, val notNull: Boolean)

    private fun columns(db: SupportSQLiteDatabase, table: String): List<Col> =
        db.query("PRAGMA table_info(`$table`)").use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(Col(c.getString(c.getColumnIndexOrThrow("name")), c.getString(c.getColumnIndexOrThrow("type")), c.getInt(c.getColumnIndexOrThrow("notnull")) == 1))
                }
            }
        }

    private fun openDb(name: String): SupportSQLiteOpenHelper {
        val config = SupportSQLiteOpenHelper.Configuration.builder(ApplicationProvider.getApplicationContext())
            .name(name)
            .callback(object : SupportSQLiteOpenHelper.Callback(1) {
                override fun onCreate(db: SupportSQLiteDatabase) = Unit
                override fun onUpgrade(db: SupportSQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit
            })
            .build()
        return FrameworkSQLiteOpenHelperFactory().create(config)
    }

    @Test
    fun `an rc35 expenses table gains the column, keeps its row untouched, and ends up exactly as Room expects`() {
        val newDdl = generatedExpensesDdl()
        assumeTrue("Room KSP output not found; skipped (run after compileDebugKotlin)", newDdl != null)
        assertTrue(newDdl!!.contains("`cancelInfo` TEXT NOT NULL"))
        val oldDdl = newDdl.replace(", `cancelInfo` TEXT NOT NULL", "")
        assertTrue("the rc35 table must not have the column", !oldDdl.contains("cancelInfo"))

        val helper = openDb("migration_10_11_test.db")
        try {
            val db = helper.writableDatabase
            db.execSQL("DROP TABLE IF EXISTS `expenses`")
            db.execSQL(oldDdl)
            val before = columns(db, "expenses")
            val names = before.joinToString(",") { "`${it.name}`" }
            val values = before.joinToString(",") { col ->
                when {
                    col.name == "expenseId" -> "'exp_old'"
                    col.name == "totalAmountCents" -> "795000"
                    col.name == "title" -> "'Bike rentals'"
                    !col.notNull -> "NULL"
                    col.type == "TEXT" -> "''"
                    else -> "0"
                }
            }
            db.execSQL("INSERT INTO `expenses` ($names) VALUES ($values)")

            val migration = SplitMateRoomDatabase.MIGRATION_10_11
            assertEquals(10, migration.startVersion)
            assertEquals(11, migration.endVersion)
            migration.migrate(db)

            val migrated = columns(db, "expenses")
            db.execSQL("DROP TABLE IF EXISTS `expenses_fresh`")
            db.execSQL(newDdl.replace("`expenses`", "`expenses_fresh`"))
            assertEquals("migrated table must match a freshly created one", columns(db, "expenses_fresh"), migrated)
            assertEquals(before, migrated.dropLast(1))

            db.query("SELECT `title`, `totalAmountCents`, `cancelInfo` FROM `expenses` WHERE `expenseId` = 'exp_old'").use { c ->
                assertTrue(c.moveToFirst())
                assertEquals("Bike rentals", c.getString(0))
                assertEquals(795000L, c.getLong(1))
                assertEquals("an existing expense reads as not cancelled", "", c.getString(2))
                assertEquals(1, c.count)
            }
        } finally {
            helper.close()
        }
    }

    @Test
    fun `database wiring - version 11, migration registered, a copy is taken before the upgrade`() {
        val srcMain = listOf(File("src/main"), File("app/src/main")).firstOrNull { it.isDirectory }
        assumeTrue(srcMain != null)
        val db = File(srcMain, "java/com/splitmate/app/data/SplitMateRoomDatabase.kt").readText()
        assertTrue(db.contains("version = 11"))
        assertTrue(db.contains("MIGRATION_9_10, MIGRATION_10_11)"))
        assertTrue(db.contains("\"before_v2.4.0_rc36\""))
        val migrationBody = db.substringAfter("val MIGRATION_10_11").substringBefore("fun getInstance")
        assertEquals("the migration must be one additive statement", 1, Regex("execSQL").findAll(migrationBody).count())
        assertTrue(migrationBody.contains("ALTER TABLE `expenses` ADD COLUMN `cancelInfo` TEXT NOT NULL DEFAULT ''"))
    }
}

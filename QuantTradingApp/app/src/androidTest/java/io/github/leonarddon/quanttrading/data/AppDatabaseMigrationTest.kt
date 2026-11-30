package io.github.leonarddon.quanttrading.data

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.room.Room
import androidx.sqlite.db.SupportSQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppDatabaseMigrationTest {
    private val context = ApplicationProvider.getApplicationContext<Context>()

    @After
    fun tearDown() {
        context.deleteDatabase(TEST_DB)
    }

    @Test
    fun migrationFromEmptyVersion1CreatesCurrentTables() {
        createLegacyDatabase(version = 1).close()

        val database = openMigratedDatabase()
        try {
            val tables = database.openHelper.readableDatabase.tableNames()

            assertTrue("user_state should exist", "user_state" in tables)
            assertTrue("post_comments should exist", "post_comments" in tables)
            assertTrue("review_snapshots should exist", "review_snapshots" in tables)
            assertTrue("stock_quote_cache should exist", "stock_quote_cache" in tables)
            assertTrue("portfolio_holdings should exist", "portfolio_holdings" in tables)
            assertTrue("price_alerts should exist", "price_alerts" in tables)
            val userColumns = database.openHelper.readableDatabase.columnNames("user_state")
            assertTrue("accountStatus should exist", "accountStatus" in userColumns)
            assertTrue("legacy extra columns should be removed", "legacyFlag" !in userColumns)
            assertTrue("legacy extra columns should be removed", "legacyExpiresAt" !in userColumns)
            val priceAlertColumns = database.openHelper.readableDatabase.columnNames("price_alerts")
            assertTrue("targetPrice should exist", "targetPrice" in priceAlertColumns)
            assertTrue("direction should exist", "direction" in priceAlertColumns)
            assertTrue("lastTriggeredAt should exist", "lastTriggeredAt" in priceAlertColumns)
            val reviewColumns = database.openHelper.readableDatabase.columnNames("review_snapshots")
            assertTrue("marketScore should exist", "marketScore" in reviewColumns)
            assertTrue("marketGrade should exist", "marketGrade" in reviewColumns)
            assertTrue("marketRegime should exist", "marketRegime" in reviewColumns)
            assertTrue("marketSummary should exist", "marketSummary" in reviewColumns)
        } finally {
            database.close()
        }
    }

    @Test
    fun migrationFromVersion15PreservesFormulaAndLeavesOldMetricsUnverified() {
        createLegacyDatabase(version = 15).use { database ->
            database.execSQL("CREATE TABLE custom_strategies (id TEXT PRIMARY KEY, formula TEXT, winRate REAL)")
            database.execSQL("INSERT INTO custom_strategies VALUES ('example', 'close > ma20', 53.6)")
            database.execSQL("CREATE TABLE review_snapshots (date TEXT PRIMARY KEY, upCount INTEGER)")
            database.execSQL("INSERT INTO review_snapshots VALUES ('2026-11-29', 2)")
        }

        val database = openMigratedDatabase()
        try {
            val sqlite = database.openHelper.readableDatabase
            sqlite.query("SELECT formula, backtestSample FROM custom_strategies").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("close > ma20", cursor.getString(0))
                assertTrue(cursor.isNull(1))
            }
            sqlite.query("SELECT date, tradingDate FROM review_snapshots").use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("2026-11-29", cursor.getString(0))
                assertTrue(cursor.isNull(1))
            }
        } finally {
            database.close()
        }
    }

    @Test
    fun migrationFromLegacyVersion7PreservesLocalStateAndDropsLegacyAccessColumns() {
        createLegacyDatabase(version = 7).use { database ->
            database.execSQL(
                "CREATE TABLE `user_state` (" +
                    "`id` TEXT NOT NULL, `displayName` TEXT NOT NULL, `isLoggedIn` INTEGER NOT NULL, " +
                    "`legacyFlag` INTEGER NOT NULL, `legacyExpiresAt` INTEGER NOT NULL, " +
                    "`createdAt` INTEGER NOT NULL, `lastLoginAt` INTEGER NOT NULL, PRIMARY KEY(`id`))"
            )
            database.execSQL(
                "INSERT INTO `user_state` (`id`, `displayName`, `isLoggedIn`, `legacyFlag`, " +
                    "`legacyExpiresAt`, `createdAt`, `lastLoginAt`) VALUES (?, ?, ?, ?, ?, ?, ?)",
                arrayOf<Any>(LOCAL_USER_ID, "本机测试用户", 1, 1, 1_800_000_000_000L, 100L, 200L)
            )
        }

        val database = openMigratedDatabase()
        try {
            val userColumns = database.openHelper.readableDatabase.columnNames("user_state")
            assertTrue("legacy extra columns should be removed", "legacyFlag" !in userColumns)
            assertTrue("legacy extra columns should be removed", "legacyExpiresAt" !in userColumns)
            database.openHelper.readableDatabase.query(
                "SELECT displayName, isLoggedIn, accountStatus FROM user_state WHERE id = ?",
                arrayOf(LOCAL_USER_ID)
            ).use { cursor ->
                assertTrue(cursor.moveToFirst())
                assertEquals("本机测试用户", cursor.getString(0))
                assertEquals(1, cursor.getInt(1))
                assertEquals("本机账号数据仅保存在设备上", cursor.getString(2))
            }
        } finally {
            database.close()
        }
    }

    private fun createLegacyDatabase(version: Int): SQLiteDatabase {
        context.deleteDatabase(TEST_DB)
        return context.openOrCreateDatabase(TEST_DB, Context.MODE_PRIVATE, null).apply {
            setVersion(version)
        }
    }

    private fun openMigratedDatabase(): AppDatabase =
        Room.databaseBuilder(context, AppDatabase::class.java, TEST_DB)
            .addMigrations(*APP_DATABASE_MIGRATIONS)
            .build()

    private fun SupportSQLiteDatabase.tableNames(): Set<String> {
        val tables = mutableSetOf<String>()
        query("SELECT name FROM sqlite_master WHERE type = 'table'").use { cursor ->
            while (cursor.moveToNext()) {
                tables += cursor.getString(0)
            }
        }
        return tables
    }

    private fun SupportSQLiteDatabase.columnNames(tableName: String): Set<String> {
        val columns = mutableSetOf<String>()
        query("PRAGMA table_info(`$tableName`)").use { cursor ->
            val nameIndex = cursor.getColumnIndex("name")
            while (cursor.moveToNext()) {
                columns += cursor.getString(nameIndex)
            }
        }
        return columns
    }

    private companion object {
        const val TEST_DB = "quanttrading_quant_migration_test.db"
    }
}

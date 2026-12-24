package dev.sysmoon.ferry.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import kotlinx.coroutines.runBlocking

@Database(
    entities = [SourceEntity::class, ChannelEntity::class, ProgrammeEntity::class, ChannelChoice::class],
    version = FerryDatabase.VERSION,
    exportSchema = true,
)
abstract class FerryDatabase : RoomDatabase() {
    abstract fun sources(): SourceDao
    abstract fun channels(): ChannelDao
    abstract fun programmes(): ProgrammeDao

    companion object {
        /** [hiddenGroups] is read only when upgrading from v6 or older. */
        fun create(context: Context, hiddenGroups: suspend () -> Set<String>): FerryDatabase =
            Room.databaseBuilder(context, FerryDatabase::class.java, "ferry.db")
                .addMigrations(*migrations { runCatching { runBlocking { hiddenGroups() } }.getOrDefault(emptySet()) })
                // Lists stay readable while a refresh writes. Room's own choice is no write-ahead
                // log on low-memory devices, which many TV boxes are.
                .setJournalMode(JournalMode.WRITE_AHEAD_LOGGING)
                // Only when an older Ferry is installed over a newer one. Upgrades must have a
                // migration (MigrationsTest checks the chain): a missing one used to wipe
                // favourites and hidden channels without a word.
                .fallbackToDestructiveMigrationOnDowngrade()
                .build()

        /** Schema version. Bump it together with a new entry in [migrations]. */
        const val VERSION = 7

        /** Every upgrade step, oldest first: one per version from 1 to [VERSION]. */
        fun migrations(hiddenGroups: () -> Set<String> = { emptySet() }): Array<Migration> =
            arrayOf(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, migration6to7(hiddenGroups))

        /** v2: catch-up support. */
        val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE channels ADD COLUMN catchupDays INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE sources ADD COLUMN serverTimezone TEXT")
            }
        }

        /** v3: duplicate streams folded into one row. Filled in on the next refresh. */
        val MIGRATION_2_3 = object : Migration(2, 3) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE channels ADD COLUMN primaryId TEXT")
                db.execSQL("ALTER TABLE channels ADD COLUMN quality INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE channels ADD COLUMN streamCount INTEGER NOT NULL DEFAULT 1")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_primaryId` ON `channels` (`primaryId`)")
            }
        }

        /** v4: catch-up offered by a merged row's other streams. */
        val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE channels ADD COLUMN rowCatchupDays INTEGER NOT NULL DEFAULT 0")
            }
        }

        /** v6: programmes carry the refresh generation that wrote them (guide swaps without a blank). */
        val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE programmes ADD COLUMN generation INTEGER NOT NULL DEFAULT 0")
            }
        }

        /**
         * v7: favourites, hidden channels and order get a table of their own, and sources remember a
         * failed guide and a refused playlist. Only customised rows are read, so this is quick
         * however big the guide is.
         */
        private fun migration6to7(hiddenGroups: () -> Set<String>) = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE sources ADD COLUMN guideFailures INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE sources ADD COLUMN guideRetryAt INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE sources ADD COLUMN refusedCount INTEGER NOT NULL DEFAULT 0")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `channel_prefs` (`sourceId` INTEGER NOT NULL, `streamKey` TEXT NOT NULL, `channelId` TEXT NOT NULL, " +
                        "`favourite` INTEGER NOT NULL, `hidden` INTEGER, `sortOrder` INTEGER NOT NULL, PRIMARY KEY(`sourceId`, `streamKey`, `channelId`))"
                )
                val groups = hiddenGroups()
                val rows = ArrayList<ChannelChoices.Row>()
                db.query(ChannelChoices.CUSTOMISED_V6).use { c ->
                    while (c.moveToNext()) rows += ChannelChoices.Row(
                        sourceId = c.getLong(0), id = c.getString(1), streamUrl = c.getString(2), group = c.getString(3),
                        primaryId = c.getString(4), favourite = c.getInt(5) != 0, hidden = c.getInt(6) != 0, sortOrder = c.getInt(7),
                    )
                }
                ChannelChoices.fromV6(rows, groups).forEach {
                    db.execSQL(
                        "INSERT OR REPLACE INTO channel_prefs (sourceId, streamKey, channelId, favourite, hidden, sortOrder) VALUES (?, ?, ?, ?, ?, ?)",
                        arrayOf(it.sourceId, it.streamKey, it.channelId, if (it.favourite) 1 else 0, it.hidden?.let { h -> if (h) 1 else 0 }, it.sortOrder),
                    )
                }
            }
        }

        /** v5: Sky layout (Sky EPG number and section per matched channel). */
        val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE channels ADD COLUMN skyNumber INTEGER")
                db.execSQL("ALTER TABLE channels ADD COLUMN skySection TEXT")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_channels_skyNumber` ON `channels` (`skyNumber`)")
            }
        }
    }
}

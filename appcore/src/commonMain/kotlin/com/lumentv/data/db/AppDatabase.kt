package com.lumentv.data.db

import androidx.room.AutoMigration
import androidx.room.ConstructedBy
import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.RoomDatabaseConstructor

@Database(
    entities = [
        PlaylistEntity::class, ChannelEntity::class, MovieEntity::class, SeriesEntity::class, EpisodeEntity::class,
        PrefEntity::class, ProgramEntity::class, EpgChannelEntity::class, HistoryEntity::class,
        TransferEntity::class, ReminderEntity::class, RatingEntity::class, TmdbLinkEntity::class, TitleEntity::class,
        SeriesSeenEntity::class,
    ],
    version = 11,
    exportSchema = true,
    // v2 only adds tables: Room migrates by itself and keeps playlists, favourites and history.
    // v3 adds an index on programme start times (sports panel). Both migrations keep every row.
    // v4 adds the series' TMDB id (a nullable column), v5 the date a series last changed (0 until the next refresh),
    // v6 its backdrop picture, v7 the personal ratings and the TMDB links (two new tables), v8 the prepared titles (a
    // new table, filled at the next start), v9 drops the index on programme titles (nothing else changes), v10 adds the
    // last episode of each series when the viewer watched it (a new table, "Nouveaux épisodes de vos séries"), v11
    // changes only indexes: those the home needs, without those no query used.
    autoMigrations = [AutoMigration(from = 1, to = 2), AutoMigration(from = 2, to = 3), AutoMigration(from = 3, to = 4), AutoMigration(from = 4, to = 5), AutoMigration(from = 5, to = 6), AutoMigration(from = 6, to = 7), AutoMigration(from = 7, to = 8), AutoMigration(from = 8, to = 9), AutoMigration(from = 9, to = 10), AutoMigration(from = 10, to = 11)],
)
// Shared by the TV / phone (Android's SQLite, file "lumen.db" as before) and the iPhone (bundled SQLite): see
// createAppDatabase in androidMain and iosMain.
@ConstructedBy(AppDatabaseConstructor::class)
abstract class AppDatabase : RoomDatabase() {
    abstract fun playlists(): PlaylistDao
    abstract fun channels(): ChannelDao
    abstract fun vod(): VodDao
    abstract fun ratings(): RatingDao
    abstract fun prefs(): PrefDao
    abstract fun epg(): EpgDao
    abstract fun history(): HistoryDao
    abstract fun transfers(): TransferDao
    abstract fun reminders(): ReminderDao
    abstract fun titles(): TitleDao
}

/** Written by Room's compiler for each platform. */
@Suppress("NO_ACTUAL_FOR_EXPECT", "EXPECT_ACTUAL_CLASSIFIERS_ARE_IN_BETA_WARNING")
expect object AppDatabaseConstructor : RoomDatabaseConstructor<AppDatabase> {
    override fun initialize(): AppDatabase
}

/** Runs [block] in one write transaction: everything or nothing. */
expect suspend fun <R> AppDatabase.transaction(block: suspend () -> R): R

/**
 * Runs SQL Room has no DAO for (indexes dropped and made again around a big write), inside [transaction]. The iPhone
 * leaves it out (its writer connection is not reachable from there): the write is only slower.
 */
expect fun AppDatabase.execInTransaction(sql: String)

/** The indexes of the list's tables, as Room creates them (schemas/…/11.json): dropped while a list is written. */
val LIST_INDEXES = listOf(
    "index_channels_playlistId_groupName_number" to "CREATE INDEX IF NOT EXISTS `index_channels_playlistId_groupName_number` ON `channels` (`playlistId`, `groupName`, `number`)",
    "index_channels_playlistId_uid" to "CREATE INDEX IF NOT EXISTS `index_channels_playlistId_uid` ON `channels` (`playlistId`, `uid`)",
    "index_movies_playlistId_category_number" to "CREATE INDEX IF NOT EXISTS `index_movies_playlistId_category_number` ON `movies` (`playlistId`, `category`, `number`)",
    "index_movies_playlistId_addedAt_number" to "CREATE INDEX IF NOT EXISTS `index_movies_playlistId_addedAt_number` ON `movies` (`playlistId`, `addedAt`, `number`)",
    "index_movies_playlistId_uid" to "CREATE INDEX IF NOT EXISTS `index_movies_playlistId_uid` ON `movies` (`playlistId`, `uid`)",
    "index_series_playlistId_category_number" to "CREATE INDEX IF NOT EXISTS `index_series_playlistId_category_number` ON `series` (`playlistId`, `category`, `number`)",
    "index_series_playlistId_updatedAt_number" to "CREATE INDEX IF NOT EXISTS `index_series_playlistId_updatedAt_number` ON `series` (`playlistId`, `updatedAt`, `number`)",
    "index_series_playlistId_uid" to "CREATE INDEX IF NOT EXISTS `index_series_playlistId_uid` ON `series` (`playlistId`, `uid`)",
)

/** The indexes of the programmes: dropped while an old guide is deleted. */
val GUIDE_INDEXES = listOf(
    "index_programs_playlistId_epgKey_start" to "CREATE INDEX IF NOT EXISTS `index_programs_playlistId_epgKey_start` ON `programs` (`playlistId`, `epgKey`, `start`)",
    "index_programs_playlistId_start" to "CREATE INDEX IF NOT EXISTS `index_programs_playlistId_start` ON `programs` (`playlistId`, `start`)",
)

package dev.sysmoon.ferry.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

enum class SourceType { M3U, XTREAM, BBC }

@Entity(tableName = "sources")
data class SourceEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val name: String,
    val type: SourceType,
    /** M3U: playlist URL. Xtream: server base URL (http://host:port). BBC: BBC One region service id. */
    val url: String,
    val username: String? = null,
    val password: String? = null,
    /** Optional override; Xtream sources default to the provider's xmltv.php. */
    val epgUrl: String? = null,
    val refreshHours: Int = 12,
    val lastRefreshed: Long = 0,
    val lastError: String? = null,
    val channelCount: Int = 0,
    /** Xtream server time zone (from server_info); catch-up start times are in this zone. */
    val serverTimezone: String? = null,
    /** Guide downloads that have failed in a row, and when to try again (0 = nothing to retry). */
    @ColumnInfo(defaultValue = "0") val guideFailures: Int = 0,
    @ColumnInfo(defaultValue = "0") val guideRetryAt: Long = 0,
    /** Size of a playlist turned down for being suspiciously short; [ANY_SIZE] after its address changes. */
    @ColumnInfo(defaultValue = "0") val refusedCount: Int = 0,
) {
    companion object {
        const val ANY_SIZE = -1
    }
}

@Entity(
    tableName = "channels",
    indices = [Index("sourceId"), Index("tvgId"), Index("favourite"), Index("groupTitle"), Index("primaryId"), Index("skyNumber")],
)
data class ChannelEntity(
    /** Stable across refreshes: hash of source + tvg-id + name (URLs often carry rotating tokens). */
    @PrimaryKey val id: String,
    val sourceId: Long,
    val name: String,
    val tvgId: String?,
    val logo: String?,
    val groupTitle: String?,
    val streamUrl: String,
    /** Position in the provider playlist. */
    val position: Int,
    /** Provider channel number (tvg-chno) if supplied. */
    val number: Int?,
    /** Days of catch-up the provider keeps for this channel (0 = none). */
    @ColumnInfo(defaultValue = "0") val catchupDays: Int = 0,
    /** Set on a duplicate (backup / other quality) of another channel: the id of the row shown in lists. */
    val primaryId: String? = null,
    /** Stream quality score from [StreamQuality]; higher plays first. */
    @ColumnInfo(defaultValue = "0") val quality: Int = 0,
    /** On a primary: how many streams the row has (itself + duplicates). */
    @ColumnInfo(defaultValue = "1") val streamCount: Int = 1,
    /** On a primary: the longest catch-up any of its streams has (it may not be the best stream). */
    @ColumnInfo(defaultValue = "0") val rowCatchupDays: Int = 0,
    /** Sky layout: this channel's Sky EPG number and section ("Entertainment", "Sports"…), if matched. */
    val skyNumber: Int? = null,
    val skySection: String? = null,
    // The user's choices, as they stand on this row. [ChannelChoice] is the record of them.
    val favourite: Boolean = false,
    val hidden: Boolean = false,
    val sortOrder: Int = Int.MAX_VALUE,
)

/** Key used to match XMLTV <programme channel="...">. Extension so Room doesn't try to map it. */
val ChannelEntity.epgKey: String get() = tvgId ?: name

/** Days of catch-up this row offers, from whichever of its streams has an archive. */
val ChannelEntity.archiveDays: Int get() = maxOf(catchupDays, rowCatchupDays)

/**
 * Identity that survives provider renames: Xtream's stream id (from the /live/user/pass/<id>.ts
 * URL) when there is one, else the URL itself. Channel ids hash the name, so they change on rename.
 */
fun streamKey(sourceId: Long, streamUrl: String): String =
    LIVE_STREAM.find(streamUrl)?.let { "$sourceId:x${it.groupValues[1]}" }
        ?: "$sourceId:${streamUrl.substringBefore('?')}"

/** An address with the same [streamKey]: what is known of a chosen stream that isn't in the playlist just now. */
fun streamOf(key: String): String = key.substringAfter(':').let { if (it.startsWith("x")) "/live/-/-/${it.drop(1)}" else it }

private val LIVE_STREAM = Regex("""/live/[^/]+/[^/]+/([^/.?]+)""")

val ChannelEntity.streamKey: String get() = streamKey(sourceId, streamUrl)

/**
 * What the user chose for a channel. Kept apart from the channel rows, which every refresh
 * rebuilds, so a channel that drops out of one refresh comes back as it was. Known by both its
 * stream and its id, because either can change while the other stays (see [ChannelChoices]).
 */
@Entity(tableName = "channel_prefs", primaryKeys = ["sourceId", "streamKey", "channelId"])
data class ChannelChoice(
    val sourceId: Long,
    val streamKey: String,
    val channelId: String,
    val favourite: Boolean = false,
    /** Hidden or shown by hand. Null: no choice of its own, so its group decides. */
    val hidden: Boolean? = null,
    val sortOrder: Int = Int.MAX_VALUE,
)

/** Number to show: the Sky number when the Sky layout matched this channel, else the provider's. */
val ChannelEntity.shownNumber: Int get() = skyNumber ?: number ?: (position + 1)

/** Name for lists: quality tags ("FHD (1080p)") describe a stream, not the channel, so they're dropped. */
val ChannelEntity.displayName: String get() = StreamQuality.displayName(name)

@Entity(
    tableName = "programmes",
    primaryKeys = ["channelKey", "start"],
    indices = [Index("stop"), Index("sourceId")],
)
data class ProgrammeEntity(
    val channelKey: String,
    val start: Long,
    val stop: Long,
    val title: String,
    val description: String?,
    val sourceId: Long,
    /** Unused since v7: dropping the column would mean rebuilding a table of up to a million rows. */
    @androidx.room.ColumnInfo(defaultValue = "0") val generation: Long = 0,
)

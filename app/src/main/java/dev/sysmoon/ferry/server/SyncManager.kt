package dev.sysmoon.ferry.server

import dev.sysmoon.ferry.Logs
import dev.sysmoon.ferry.AppGraph
import dev.sysmoon.ferry.net.NsdBrowser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.security.MessageDigest

@Serializable data class SyncStatusDto(val following: Boolean, val name: String?, val url: String?, val lastSync: Long, val lastError: String?)
@Serializable data class PeerDto(val name: String, val url: String)
@Serializable data class FollowRequest(val url: String, val pin: String)
/** What following the box called [name] would mean: its playlists take the place of this one's. */
@Serializable data class FollowLookDto(val name: String, val url: String, val theirs: Int, val ours: Int)

/**
 * "Keep in sync": this box follows another Ferry, pulling its export and applying it whenever it
 * changes (checked every 15 minutes, and on demand). One-way: changes made here are overwritten.
 */
class SyncManager(private val g: AppGraph) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val lock = Mutex()

    suspend fun status(): SyncStatusDto {
        val s = g.settings.sync()
        return SyncStatusDto(s.url != null, s.name, s.url, s.lastAt, s.error)
    }

    /** Other Ferry boxes on the network, excluding this one. */
    suspend fun peers(): List<PeerDto> {
        val me = g.settings.deviceId()
        return NsdBrowser.discover(g.context)
            .filter { it.id != me }
            .map { PeerDto(it.name, it.url) }
    }

    /** A box paired with to see what is on it, waiting for the answer to "Follow it?". */
    private class Looked(val base: String, val pin: String, val token: String, val name: String, val playlists: Int)
    @Volatile private var looked: Looked? = null

    /** Pairs with [url] using its on-screen PIN and says what is there. Changes nothing on this box. */
    suspend fun look(url: String, pin: String): FollowLookDto = withContext(Dispatchers.IO) {
        leaveIt() // the last one looked at, if nobody answered
        val met = meet(normalise(url), pin)
        looked = met
        FollowLookDto(met.name, met.base, met.playlists, g.db.sources().all().size)
    }

    /** Not following the box that was looked at after all: take this one off its list of paired devices. */
    fun leaveIt() {
        val met = looked ?: return
        looked = null
        g.scope.launch(Dispatchers.IO) {
            val id = dev.sysmoon.ferry.data.Settings.tokenId(met.token)
            runCatching { call(authed("${met.base}/api/tokens/$id", met.token).newBuilder().delete().build()) }
        }
    }

    /** Follows [url], and syncs straight away. */
    suspend fun follow(url: String, pin: String): SyncStatusDto = withContext(Dispatchers.IO) {
        val base = normalise(url)
        val met = looked?.takeIf { it.base == base && it.pin == pin } ?: meet(base, pin).also { looked = it }
        val ours = g.db.sources().all().size
        if (met.playlists == 0 && ours > 0) {
            leaveIt()
            error("${met.name} has no playlists, so following it would remove the $ours on this box. To copy this box's setup to it, open its web page and follow this one from there")
        }
        looked = null
        // "Undo last import" goes back to before this box began to follow, not to the last change it picked up.
        Backup.keep(g, met.name)
        g.settings.setSyncPeer(base, met.token, met.name)
        syncNow()
        status()
    }

    private suspend fun meet(base: String, pin: String): Looked {
        val me = dev.sysmoon.ferry.net.Network.localIpv4()
        require(listOfNotNull(me, "127.0.0.1", "localhost").none { base.contains("://$it:") }) { "That's this box — open the web page of the box you're setting up instead" }
        val text = kotlinx.serialization.serializer<String>()
        val pairBody = """{"pin":${json.encodeToString(text, pin.trim())},"label":${json.encodeToString(text, "Ferry: " + g.settings.deviceName())}}"""
        val token = call(Request.Builder().url("$base/api/pair").post(pairBody.toRequestBody(JSON)).build(), refused = "That isn't the PIN on that Ferry's Settings screen")
            .let { json.parseToJsonElement(it).jsonObject["token"]?.jsonPrimitive?.content }
            ?: error("That Ferry didn't accept the PIN")
        val name = runCatching {
            json.parseToJsonElement(call(authed("$base/api/status", token))).jsonObject["deviceName"]?.jsonPrimitive?.content
        }.getOrNull() ?: base
        val playlists = json.parseToJsonElement(call(authed("$base/api/sources", token))).jsonArray.size
        return Looked(base, pin, token, name, playlists)
    }

    suspend fun stop(): SyncStatusDto { g.settings.setSyncPeer(null, null, null); return status() }

    /** Pulls the leader's settings and applies them if anything changed. */
    suspend fun syncNow(): SyncStatusDto = lock.withLock {
        val s = g.settings.sync()
        val url = s.url ?: return status()
        try {
            val body = withContext(Dispatchers.IO) { call(authed("$url/api/export?secrets=1", s.token.orEmpty())) }
            val export = json.decodeFromString(FerryExport.serializer(), body)
            val hash = fingerprint(export)
            if (hash != s.hash) {
                Logs.i(TAG, "Settings changed on ${s.name}: applying")
                val done = Backup.follow(g, export) { g.settings.sync().let { it.url == url && it.token == s.token } }
                if (!done) return status()
            }
            g.settings.setSyncResult(hash, null)
        } catch (e: Exception) {
            Logs.w(TAG, "Sync from $url failed", e)
            g.settings.setSyncResult(null, e.message ?: e.javaClass.simpleName)
        }
        status()
    }

    /**
     * Content hash that ignores when/where the export was made and the leader's own source ids,
     * so an unchanged setup never triggers a re-import.
     */
    private fun fingerprint(e: FerryExport): String {
        val index = e.sources.mapIndexed { i, src -> src.ref to i.toLong() }.toMap()
        fun remapKey(k: String) = "${index[k.substringBefore(':').toLongOrNull()]}:${k.substringAfter(':')}"
        fun remap(r: ExportRef) = r.copy(source = index[r.source] ?: -1, id = null)
        val normal = e.copy(
            exportedAt = 0, from = "",
            sources = e.sources.map { it.copy(ref = index.getValue(it.ref)) },
            channels = e.channels.map { it.copy(source = index[it.source] ?: -1, id = null) }
                .sortedWith(compareBy({ it.source }, { it.name }, { it.streamUrl })),
            settings = e.settings.copy(skyOverrides = e.settings.skyOverrides.mapValues { remapKey(it.value) }.toSortedMap()),
            picks = e.picks?.map { p -> p.copy(channel = remap(p.channel), stream = remap(p.stream)) },
        )
        val bytes = MessageDigest.getInstance("SHA-1").digest(json.encodeToString(FerryExport.serializer(), normal).toByteArray())
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun authed(url: String, token: String) = Request.Builder().url(url)
        .header("Authorization", "Bearer $token").header("User-Agent", "Ferry/${dev.sysmoon.ferry.BuildConfig.VERSION_NAME}").build()

    private fun call(request: Request, refused: String = "The other Ferry no longer accepts this box — follow it again with its PIN"): String = g.http.newCall(request).execute().use { r ->
        val text = r.body?.string().orEmpty()
        if (r.code == 401) error(refused)
        if (!r.isSuccessful) error(runCatching { json.parseToJsonElement(text).jsonObject["error"]?.jsonPrimitive?.content }.getOrNull() ?: "HTTP ${r.code}")
        text
    }

    private fun normalise(url: String): String {
        var u = url.trim().trimEnd('/')
        if (!u.startsWith("http://") && !u.startsWith("https://")) u = "http://$u"
        if (Regex("""^https?://[^/:]+$""").matches(u)) u += ":${dev.sysmoon.ferry.FerryService.PORT}"
        return u
    }

    private companion object {
        const val TAG = "FerrySync"
        val JSON = "application/json".toMediaType()
    }
}

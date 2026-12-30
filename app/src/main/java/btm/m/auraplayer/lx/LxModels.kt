package btm.m.auraplayer.lx

import btm.m.auraplayer.data.Song
import btm.m.auraplayer.data.isQq
import btm.m.auraplayer.data.netease
import btm.m.auraplayer.data.qqMid
import btm.m.auraplayer.playback.StreamInfo
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

enum class LxResolveMode { PREFER_LX, FALLBACK_ONLY }

data class LxScriptMeta(
    val name: String,
    val description: String,
    val version: String,
    val author: String,
    val homepage: String,
)

data class LxSourceInfo(
    val name: String,
    val type: String,
    val actions: List<String>,
    val qualitys: List<String>,
)

data class LxStoredScript(
    val id: String,
    val name: String,
    val description: String,
    val version: String,
    val author: String,
    val homepage: String,
    val sourceUrl: String,
    val importedAt: Long,
    val supportedSources: Map<String, LxSourceInfo>,
    val initOk: Boolean,
    val initError: String = "",
)

data class LxScriptState(
    val enabled: Boolean = false,
    val autoUpdate: Boolean = true,
    val mode: LxResolveMode = LxResolveMode.PREFER_LX,
    val activeScriptId: String? = null,
    val scripts: List<LxStoredScript> = emptyList(),
    val loading: Boolean = false,
    val lastError: String? = null,
    val recentLogs: List<String> = emptyList(),
) {
    val activeScript: LxStoredScript?
        get() = scripts.firstOrNull { it.id == activeScriptId }
}

internal object LxScriptAutoUpdatePolicy {
    const val COOLDOWN_MS = 12L * 60 * 60 * 1000
    const val ALERT_COOLDOWN_MS = 10L * 60 * 1000

    fun shouldCheck(
        enabled: Boolean,
        autoUpdate: Boolean,
        sourceUrl: String,
        nowMs: Long,
        lastCheckMs: Long,
        force: Boolean = false,
    ): Boolean {
        if (!enabled || !autoUpdate) return false
        val trimmed = sourceUrl.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true) &&
            !trimmed.startsWith("https://", ignoreCase = true)
        ) {
            return false
        }
        if (force) return true
        return lastCheckMs <= 0L || (nowMs - lastCheckMs) >= COOLDOWN_MS
    }

    fun isContentChanged(previousRaw: String?, nextRaw: String): Boolean {
        if (previousRaw == null) return true
        fun normalize(text: String): String = text.removePrefix("\uFEFF").replace("\r\n", "\n")
        return normalize(previousRaw) != normalize(nextRaw)
    }
}

data class LxTrackMeta(
    val source: String,
    val songmid: String = "",
    val songId: Long = 0L,
    val hash: String = "",
    val title: String = "",
    val artist: String = "",
    val album: String = "",
    val durationMs: Long = 0L,
)

object LxTrackMetaCache {
    private const val MAX_ENTRIES = 500
    private val KUGOU_HASH_REGEX = Regex("^[a-fA-F0-9]{32}$")

    private val entries = object : LinkedHashMap<String, LxTrackMeta>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LxTrackMeta>?): Boolean =
            size > MAX_ENTRIES
    }

    internal fun extractKugouHash(uri: String): String? {
        if (!uri.startsWith("aura://workshop/", ignoreCase = true)) return null
        val query = uri.substringAfter('?', "")
        if (query.isBlank()) return null
        var isKugou = uri.substringBefore('?').contains("kugou", ignoreCase = true)
        var hash: String? = null
        for (pair in query.split('&')) {
            val idx = pair.indexOf('=')
            if (idx <= 0) continue
            val key = pair.substring(0, idx)
            val rawValue = pair.substring(idx + 1)
            val value = runCatching {
                URLDecoder.decode(rawValue, StandardCharsets.UTF_8.name())
            }.getOrDefault(rawValue)
            if (key.equals("mode", ignoreCase = true) && value.equals("kugou", ignoreCase = true)) {
                isKugou = true
            } else if (key.equals("hash", ignoreCase = true)) {
                hash = value.trim()
            }
        }
        if (!isKugou) return null
        return hash?.takeIf { KUGOU_HASH_REGEX.matches(it) }?.lowercase()
    }

    fun putSong(song: Song) {
        val kugouHash = extractKugouHash(song.uri)
        when {
            kugouHash != null -> {
                put(
                    "kg:$kugouHash",
                    LxTrackMeta(
                        source = "kg",
                        songmid = kugouHash,
                        songId = song.id,
                        hash = kugouHash,
                        title = song.title,
                        artist = song.artist,
                        album = song.album,
                        durationMs = song.duration.coerceAtLeast(0L),
                    ),
                )
            }
            song.isQq -> {
                val mid = song.qqMid()
                if (mid.isNotBlank()) {
                    put(
                        "tx:$mid",
                        LxTrackMeta(
                            source = "tx",
                            songmid = mid,
                            songId = song.id,
                            title = song.title,
                            artist = song.artist,
                            album = song.album,
                            durationMs = song.duration.coerceAtLeast(0L),
                        ),
                    )
                }
            }
            song.netease && song.id > 0L -> {
                put(
                    "wy:${song.id}",
                    LxTrackMeta(
                        source = "wy",
                        songmid = song.id.toString(),
                        songId = song.id,
                        title = song.title,
                        artist = song.artist,
                        album = song.album,
                        durationMs = song.duration.coerceAtLeast(0L),
                    ),
                )
            }
        }
    }

    private fun put(key: String, meta: LxTrackMeta) {
        synchronized(entries) {
            entries[key] = meta
        }
    }

    fun getNetease(id: Long): LxTrackMeta? {
        if (id <= 0L) return null
        return synchronized(entries) { entries["wy:$id"] }
    }

    fun getQq(mid: String): LxTrackMeta? {
        val trimmed = mid.trim()
        if (trimmed.isEmpty()) return null
        return synchronized(entries) { entries["tx:$trimmed"] }
    }

    fun getKugou(hash: String): LxTrackMeta? {
        val normalized = hash.trim().lowercase()
        if (normalized.isEmpty()) return null
        return synchronized(entries) { entries["kg:$normalized"] }
    }

    internal fun clear() {
        synchronized(entries) {
            entries.clear()
        }
    }
}

data class LxResolvedAudio(
    val url: String,
    val lxQuality: String,
    val streamInfo: StreamInfo,
    val headers: Map<String, String> = emptyMap(),
)

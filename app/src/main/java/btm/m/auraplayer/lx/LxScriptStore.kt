package btm.m.auraplayer.lx

import android.content.Context
import btm.m.auraplayer.data.Song
import btm.m.auraplayer.data.isQq
import btm.m.auraplayer.data.netease
import btm.m.auraplayer.data.qqMid
import btm.m.auraplayer.playback.DownloadSource
import btm.m.auraplayer.playback.StreamQuality
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.ConnectionPool
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

class LxScriptStore(context: Context) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val scriptsDir = File(appContext.filesDir, SCRIPTS_DIR_NAME).apply { mkdirs() }
    private val storeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val runtimeMutex = Mutex()
    private val autoUpdateMutex = Mutex()
    private val lastUpdateAlertMsByScript = java.util.concurrent.ConcurrentHashMap<String, Long>()

    private val httpClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    private val _state = MutableStateFlow(loadPersistedState())
    val state: StateFlow<LxScriptState> = _state.asStateFlow()
    val current: LxScriptState
        get() = _state.value

    private var activeRuntime: LxScriptRuntime? = null
    private var activeRuntimeScriptId: String? = null

    private data class CachedAudio(
        val audio: LxResolvedAudio,
        val expiresAtMs: Long,
    )

    private val resolvedCache = object : LinkedHashMap<String, CachedAudio>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedAudio>?): Boolean =
            size > MAX_URL_CACHE_ENTRIES
    }

    fun isActiveFor(source: String): Boolean {
        val normalized = source.trim().lowercase(Locale.ROOT)
        if (normalized.isEmpty()) return false
        val snapshot = current
        if (!snapshot.enabled) return false
        val script = snapshot.activeScript ?: return false
        if (!script.initOk) return false
        val info = script.supportedSources[normalized] ?: return false
        return info.actions.any { it.equals("musicUrl", ignoreCase = true) }
    }

    fun cacheScopeSuffix(source: String): String {
        if (!isActiveFor(source)) return ""
        val snapshot = current
        val scriptId = snapshot.activeScriptId.orEmpty().take(8)
        return "lx_${scriptId}_${snapshot.mode.name.lowercase(Locale.ROOT)}"
    }

    fun setEnabled(enabled: Boolean) {
        _state.update { it.copy(enabled = enabled) }
        prefs.edit().putBoolean(KEY_ENABLED, enabled).apply()
        clearUrlCache()
        if (!enabled) {
            releaseRuntimeAsync()
        }
    }

    fun setAutoUpdate(autoUpdate: Boolean) {
        _state.update { it.copy(autoUpdate = autoUpdate) }
        prefs.edit().putBoolean(KEY_AUTO_UPDATE, autoUpdate).apply()
    }

    fun scheduleStartupAutoUpdate() {
        storeScope.launch {
            delay(STARTUP_AUTO_UPDATE_DELAY_MS)
            runCatching { autoUpdateActiveIfNeeded(force = false) }
        }
    }

    suspend fun autoUpdateActiveIfNeeded(force: Boolean = false): Boolean {
        if (!autoUpdateMutex.tryLock()) return false
        try {
            val snapshot = current
            val active = snapshot.activeScript ?: return false
            val now = System.currentTimeMillis()
            val lastCheckMs = prefs.getLong(KEY_LAST_AUTO_UPDATE_CHECK_MS, 0L)
            if (!LxScriptAutoUpdatePolicy.shouldCheck(
                    enabled = snapshot.enabled,
                    autoUpdate = snapshot.autoUpdate,
                    sourceUrl = active.sourceUrl,
                    nowMs = now,
                    lastCheckMs = lastCheckMs,
                    force = force,
                )
            ) {
                return false
            }
            prefs.edit().putLong(KEY_LAST_AUTO_UPDATE_CHECK_MS, now).apply()

            val rawScript = try {
                withContext(Dispatchers.IO) { downloadScriptText(active.sourceUrl) }.removePrefix("\uFEFF")
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (t: Throwable) {
                appendLog("warn", "Auto-update download skipped: ${t.message ?: t.javaClass.simpleName}")
                return false
            }
            if (rawScript.isBlank() || rawScript.toByteArray(Charsets.UTF_8).size > MAX_SCRIPT_BYTES) {
                appendLog("warn", "Auto-update skipped: downloaded script is empty or too large")
                return false
            }

            val existingRaw = withContext(Dispatchers.IO) { readScriptFile(active.id) }
            if (!LxScriptAutoUpdatePolicy.isContentChanged(existingRaw, rawScript)) {
                appendLog("info", "Auto-update: '${active.name}' is already up to date")
                return false
            }

            val initOutcome = try {
                initializeRuntimeForScript(active.id, rawScript, listenForUpdateAlerts = false)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (t: Throwable) {
                appendLog("warn", "Auto-update init skipped: ${t.message ?: t.javaClass.simpleName}")
                return false
            }
            if (!initOutcome.result.initOk || initOutcome.result.sources.isEmpty()) {
                initOutcome.runtime.close()
                appendLog("warn", "Auto-update kept previous version: ${initOutcome.result.initError.ifBlank { "no sources" }}")
                return false
            }

            val latestSnapshot = current
            val latestActive = latestSnapshot.scripts.firstOrNull { it.id == active.id }
            if (latestActive == null || latestSnapshot.activeScriptId != active.id) {
                initOutcome.runtime.close()
                return false
            }

            val updated = latestActive.copy(
                name = initOutcome.result.meta.name.ifBlank { latestActive.name },
                description = initOutcome.result.meta.description,
                version = initOutcome.result.meta.version,
                author = initOutcome.result.meta.author,
                homepage = initOutcome.result.meta.homepage,
                importedAt = now,
                supportedSources = initOutcome.result.sources,
                initOk = true,
                initError = "",
            )

            withContext(Dispatchers.IO) {
                writeScriptFile(active.id, rawScript)
            }

            runtimeMutex.withLock {
                if (current.activeScriptId == active.id) {
                    activeRuntime?.close()
                    activeRuntime = initOutcome.runtime
                    activeRuntimeScriptId = updated.id
                } else {
                    initOutcome.runtime.close()
                    return false
                }
            }

            clearUrlCache()
            val updatedList = current.scripts.map { if (it.id == updated.id) updated else it }
            persistScripts(updatedList, current.activeScriptId)
            _state.update { it.copy(scripts = updatedList) }
            val oldVer = latestActive.version.ifBlank { "?" }
            val newVer = updated.version.ifBlank { "?" }
            appendLog("info", "Auto-update: updated '${updated.name}' ($oldVer -> $newVer)")
            return true
        } finally {
            autoUpdateMutex.unlock()
        }
    }

    private fun triggerUpdateAlertAutoUpdate(scriptId: String) {
        val snapshot = current
        if (!snapshot.enabled || !snapshot.autoUpdate || snapshot.activeScriptId != scriptId) return
        val active = snapshot.activeScript ?: return
        if (active.sourceUrl.isBlank()) return
        val now = System.currentTimeMillis()
        val prev = lastUpdateAlertMsByScript[scriptId] ?: 0L
        if (now - prev < LxScriptAutoUpdatePolicy.ALERT_COOLDOWN_MS) return
        lastUpdateAlertMsByScript[scriptId] = now
        storeScope.launch {
            runCatching { autoUpdateActiveIfNeeded(force = true) }
        }
    }

    fun setMode(mode: LxResolveMode) {
        _state.update { it.copy(mode = mode) }
        prefs.edit().putString(KEY_MODE, mode.name).apply()
        clearUrlCache()
    }

    fun selectScript(id: String) {
        val target = current.scripts.firstOrNull { it.id == id } ?: return
        if (current.activeScriptId == target.id) return
        _state.update { it.copy(activeScriptId = target.id, lastError = if (target.initOk) null else target.initError.ifBlank { null }) }
        prefs.edit().putString(KEY_ACTIVE_SCRIPT_ID, target.id).apply()
        clearUrlCache()
        releaseRuntimeAsync()
    }

    suspend fun importFromUrl(url: String): Result<LxStoredScript> {
        val trimmedUrl = url.trim()
        val parsed = trimmedUrl.toHttpUrlOrNull()
        if (parsed == null || (parsed.scheme != "http" && parsed.scheme != "https")) {
            val err = IllegalArgumentException("Invalid script URL")
            _state.update { it.copy(lastError = err.message) }
            return Result.failure(err)
        }

        _state.update { it.copy(loading = true, lastError = null) }
        return try {
            val rawScript = withContext(Dispatchers.IO) {
                downloadScriptText(trimmedUrl)
            }
            importFromText(rawScript, sourceUrl = trimmedUrl)
        } catch (cancel: CancellationException) {
            _state.update { it.copy(loading = false) }
            throw cancel
        } catch (t: Throwable) {
            val msg = t.message?.takeIf { it.isNotBlank() } ?: "Failed to download script"
            appendLog("error", "Import from URL failed: $msg")
            _state.update { it.copy(loading = false, lastError = msg) }
            Result.failure(t)
        }
    }

    suspend fun importFromText(rawScript: String, sourceUrl: String = ""): Result<LxStoredScript> {
        val cleaned = rawScript.removePrefix("\uFEFF")
        if (cleaned.isBlank()) {
            val err = IllegalArgumentException("Script content is empty")
            _state.update { it.copy(loading = false, lastError = err.message) }
            return Result.failure(err)
        }
        val bytes = cleaned.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_SCRIPT_BYTES) {
            val err = IllegalArgumentException("Script exceeds maximum size of ${MAX_SCRIPT_BYTES / 1024} KB")
            _state.update { it.copy(loading = false, lastError = err.message) }
            return Result.failure(err)
        }

        _state.update { it.copy(loading = true, lastError = null) }
        return try {
            val scriptId = UUID.randomUUID().toString().replace("-", "")
            val initOutcome = initializeRuntimeForScript(scriptId, cleaned)
            val fallbackName = deriveFallbackName(sourceUrl)
            val stored = LxStoredScript(
                id = scriptId,
                name = initOutcome.result.meta.name.ifBlank { fallbackName },
                description = initOutcome.result.meta.description,
                version = initOutcome.result.meta.version,
                author = initOutcome.result.meta.author,
                homepage = initOutcome.result.meta.homepage,
                sourceUrl = sourceUrl.trim(),
                importedAt = System.currentTimeMillis(),
                supportedSources = initOutcome.result.sources,
                initOk = initOutcome.result.initOk,
                initError = initOutcome.result.initError,
            )

            withContext(Dispatchers.IO) {
                writeScriptFile(scriptId, cleaned)
            }

            runtimeMutex.withLock {
                activeRuntime?.close()
                if (stored.initOk) {
                    activeRuntime = initOutcome.runtime
                    activeRuntimeScriptId = stored.id
                } else {
                    initOutcome.runtime.close()
                    activeRuntime = null
                    activeRuntimeScriptId = null
                }
            }

            clearUrlCache()
            val shouldAutoEnable = current.scripts.isEmpty() && stored.initOk
            val nextEnabled = if (shouldAutoEnable) true else current.enabled
            val updatedScripts = listOf(stored) + current.scripts.filterNot { it.id == stored.id }
            persistScripts(updatedScripts, stored.id)
            if (shouldAutoEnable) {
                prefs.edit().putBoolean(KEY_ENABLED, true).apply()
            }
            _state.update {
                it.copy(
                    enabled = nextEnabled,
                    scripts = updatedScripts,
                    activeScriptId = stored.id,
                    loading = false,
                    lastError = if (stored.initOk) null else stored.initError.ifBlank { "Script initialization failed" },
                )
            }
            if (stored.initOk) {
                Result.success(stored)
            } else {
                Result.failure(IOException(stored.initError.ifBlank { "Script initialization failed" }))
            }
        } catch (cancel: CancellationException) {
            _state.update { it.copy(loading = false) }
            throw cancel
        } catch (t: Throwable) {
            val msg = t.message?.takeIf { it.isNotBlank() } ?: "Script import failed"
            appendLog("error", "Import failed: $msg")
            _state.update { it.copy(loading = false, lastError = msg) }
            Result.failure(t)
        }
    }

    suspend fun updateFromUrl(scriptId: String): Result<LxStoredScript> {
        val existing = current.scripts.firstOrNull { it.id == scriptId }
            ?: return Result.failure(IllegalArgumentException("Script not found"))
        if (existing.sourceUrl.isBlank()) {
            return Result.failure(IllegalStateException("Script has no source URL"))
        }

        _state.update { it.copy(loading = true, lastError = null) }
        return try {
            val rawScript = withContext(Dispatchers.IO) {
                downloadScriptText(existing.sourceUrl)
            }.removePrefix("\uFEFF")
            if (rawScript.isBlank()) {
                throw IOException("Downloaded script is empty")
            }
            if (rawScript.toByteArray(Charsets.UTF_8).size > MAX_SCRIPT_BYTES) {
                throw IOException("Downloaded script exceeds size limit")
            }

            val initOutcome = initializeRuntimeForScript(existing.id, rawScript)
            val updated = existing.copy(
                name = initOutcome.result.meta.name.ifBlank { existing.name },
                description = initOutcome.result.meta.description,
                version = initOutcome.result.meta.version,
                author = initOutcome.result.meta.author,
                homepage = initOutcome.result.meta.homepage,
                importedAt = System.currentTimeMillis(),
                supportedSources = initOutcome.result.sources,
                initOk = initOutcome.result.initOk,
                initError = initOutcome.result.initError,
            )

            withContext(Dispatchers.IO) {
                writeScriptFile(existing.id, rawScript)
            }

            val isActive = current.activeScriptId == existing.id
            runtimeMutex.withLock {
                if (isActive) {
                    activeRuntime?.close()
                    if (updated.initOk) {
                        activeRuntime = initOutcome.runtime
                        activeRuntimeScriptId = updated.id
                    } else {
                        initOutcome.runtime.close()
                        activeRuntime = null
                        activeRuntimeScriptId = null
                    }
                } else {
                    initOutcome.runtime.close()
                }
            }

            clearUrlCache()
            val updatedList = current.scripts.map { if (it.id == updated.id) updated else it }
            persistScripts(updatedList, current.activeScriptId)
            _state.update {
                it.copy(
                    scripts = updatedList,
                    loading = false,
                    lastError = if (updated.initOk) null else updated.initError.ifBlank { "Script initialization failed" },
                )
            }
            if (updated.initOk) {
                Result.success(updated)
            } else {
                Result.failure(IOException(updated.initError.ifBlank { "Script initialization failed" }))
            }
        } catch (cancel: CancellationException) {
            _state.update { it.copy(loading = false) }
            throw cancel
        } catch (t: Throwable) {
            val msg = t.message?.takeIf { it.isNotBlank() } ?: "Script update failed"
            appendLog("error", "Update failed: $msg")
            _state.update { it.copy(loading = false, lastError = msg) }
            Result.failure(t)
        }
    }

    suspend fun reinitializeActive(): Result<LxStoredScript> {
        val active = current.activeScript
            ?: return Result.failure(IllegalStateException("No active LX script"))
        _state.update { it.copy(loading = true, lastError = null) }
        return try {
            val rawScript = withContext(Dispatchers.IO) {
                readScriptFile(active.id)
            } ?: throw IOException("Stored script file not found")

            val initOutcome = initializeRuntimeForScript(active.id, rawScript)
            val updated = active.copy(
                name = initOutcome.result.meta.name.ifBlank { active.name },
                description = initOutcome.result.meta.description,
                version = initOutcome.result.meta.version,
                author = initOutcome.result.meta.author,
                homepage = initOutcome.result.meta.homepage,
                supportedSources = initOutcome.result.sources,
                initOk = initOutcome.result.initOk,
                initError = initOutcome.result.initError,
            )

            runtimeMutex.withLock {
                activeRuntime?.close()
                if (updated.initOk) {
                    activeRuntime = initOutcome.runtime
                    activeRuntimeScriptId = updated.id
                } else {
                    initOutcome.runtime.close()
                    activeRuntime = null
                    activeRuntimeScriptId = null
                }
            }

            clearUrlCache()
            val updatedList = current.scripts.map { if (it.id == updated.id) updated else it }
            persistScripts(updatedList, current.activeScriptId)
            _state.update {
                it.copy(
                    scripts = updatedList,
                    loading = false,
                    lastError = if (updated.initOk) null else updated.initError.ifBlank { "Script initialization failed" },
                )
            }
            if (updated.initOk) {
                Result.success(updated)
            } else {
                Result.failure(IOException(updated.initError.ifBlank { "Script initialization failed" }))
            }
        } catch (cancel: CancellationException) {
            _state.update { it.copy(loading = false) }
            throw cancel
        } catch (t: Throwable) {
            val msg = t.message?.takeIf { it.isNotBlank() } ?: "Script reinitialization failed"
            appendLog("error", "Reinitialize failed: $msg")
            _state.update { it.copy(loading = false, lastError = msg) }
            Result.failure(t)
        }
    }

    fun deleteScript(scriptId: String) {
        val snapshot = current
        if (snapshot.scripts.none { it.id == scriptId }) return
        val remaining = snapshot.scripts.filterNot { it.id == scriptId }
        val nextActiveId = if (snapshot.activeScriptId == scriptId) {
            remaining.firstOrNull()?.id
        } else {
            snapshot.activeScriptId
        }
        persistScripts(remaining, nextActiveId)
        _state.update {
            it.copy(
                scripts = remaining,
                activeScriptId = nextActiveId,
                lastError = if (nextActiveId == null) null else it.lastError,
            )
        }
        clearUrlCache()
        storeScope.launch {
            runCatching { scriptFile(scriptId).delete() }
            if (snapshot.activeScriptId == scriptId) {
                runtimeMutex.withLock {
                    if (activeRuntimeScriptId == scriptId) {
                        activeRuntime?.close()
                        activeRuntime = null
                        activeRuntimeScriptId = null
                    }
                }
            }
        }
    }

    fun resolveForPlaybackBlocking(
        source: String,
        songmid: String = "",
        songId: Long = 0L,
        hash: String = "",
        auraQualityLevel: String = "standard",
        fallbackMeta: LxTrackMeta? = null,
    ): LxResolvedAudio? {
        if (!isActiveFor(source)) return null
        return runCatching {
            runBlocking(Dispatchers.IO) {
                resolveInternal(
                    source = source,
                    songmid = songmid,
                    songId = songId,
                    hash = hash,
                    auraQualityLevel = auraQualityLevel,
                    fallbackMeta = fallbackMeta,
                )
            }
        }.getOrNull()
    }

    suspend fun resolveForDownload(
        song: Song,
        quality: StreamQuality,
    ): DownloadSource? {
        LxTrackMetaCache.putSong(song)
        val kugouHash = LxTrackMetaCache.extractKugouHash(song.uri)
        val (source, songmid, songId, hash) = when {
            kugouHash != null -> Quad("kg", kugouHash, song.id, kugouHash)
            song.isQq -> {
                val mid = song.qqMid()
                if (mid.isBlank()) return null
                Quad("tx", mid, song.id, "")
            }
            song.netease && song.id > 0L -> Quad("wy", song.id.toString(), song.id, "")
            else -> return null
        }
        if (!isActiveFor(source)) return null
        val fallbackMeta = LxTrackMeta(
            source = source,
            songmid = songmid,
            songId = songId,
            hash = hash,
            title = song.title,
            artist = song.artist,
            album = song.album,
            durationMs = song.duration.coerceAtLeast(0L),
        )
        val resolved = withContext(Dispatchers.IO) {
            resolveInternal(
                source = source,
                songmid = songmid,
                songId = songId,
                hash = hash,
                auraQualityLevel = quality.level,
                fallbackMeta = fallbackMeta,
            )
        } ?: return null
        val codec = LxQualityMapper.fileExtensionFor(resolved.url, resolved.streamInfo)
        val actualQuality = LxQualityMapper.streamQualityFromLevel(resolved.streamInfo.level)
        return DownloadSource(
            url = resolved.url,
            codec = codec,
            quality = actualQuality,
        )
    }

    fun close() {
        storeScope.cancel()
        runBlocking {
            runtimeMutex.withLock {
                activeRuntime?.close()
                activeRuntime = null
                activeRuntimeScriptId = null
            }
        }
        clearUrlCache()
    }

    private data class Quad(val source: String, val songmid: String, val songId: Long, val hash: String)
    private data class InitOutcome(val runtime: LxScriptRuntime, val result: LxInitResult)

    private suspend fun resolveInternal(
        source: String,
        songmid: String,
        songId: Long,
        hash: String,
        auraQualityLevel: String,
        fallbackMeta: LxTrackMeta?,
    ): LxResolvedAudio? {
        val src = source.trim().lowercase(Locale.ROOT)
        val snapshot = current
        if (!snapshot.enabled) return null
        val script = snapshot.activeScript ?: return null
        if (!script.initOk) return null
        val sourceInfo = script.supportedSources[src] ?: return null
        if (sourceInfo.actions.none { it.equals("musicUrl", ignoreCase = true) }) return null

        val cachedMeta = when (src) {
            "wy" -> {
                val id = songId.takeIf { it > 0L } ?: songmid.toLongOrNull() ?: 0L
                if (id > 0L) LxTrackMetaCache.getNetease(id) else null
            }
            "tx" -> LxTrackMetaCache.getQq(songmid)
            "kg" -> LxTrackMetaCache.getKugou(hash.ifBlank { songmid })
            else -> null
        }

        val resolvedSongId = songId.takeIf { it > 0L }
            ?: cachedMeta?.songId?.takeIf { it > 0L }
            ?: fallbackMeta?.songId?.takeIf { it > 0L }
            ?: 0L
        val resolvedMid = songmid.ifBlank { cachedMeta?.songmid.orEmpty() }
            .ifBlank { fallbackMeta?.songmid.orEmpty() }
            .ifBlank { if (src == "wy" && resolvedSongId > 0L) resolvedSongId.toString() else "" }
        val resolvedHash = hash.ifBlank { cachedMeta?.hash.orEmpty() }
            .ifBlank { fallbackMeta?.hash.orEmpty() }

        val trackKey = when (src) {
            "wy" -> resolvedSongId.takeIf { it > 0L }?.toString() ?: resolvedMid
            "tx" -> resolvedMid
            "kg" -> resolvedHash.ifBlank { resolvedMid }
            else -> resolvedMid.ifBlank { resolvedHash }
        }
        if (trackKey.isBlank()) return null

        val normalizedLevel = auraQualityLevel.trim().lowercase(Locale.ROOT).ifBlank { StreamQuality.STANDARD.level }
        val cacheKey = "${script.id}:$src:$trackKey:$normalizedLevel"
        val now = System.currentTimeMillis()
        synchronized(resolvedCache) {
            resolvedCache[cacheKey]?.takeIf { it.expiresAtMs > now }?.let { return it.audio }
        }

        val trackMeta = LxTrackMeta(
            source = src,
            songmid = resolvedMid,
            songId = resolvedSongId,
            hash = resolvedHash,
            title = cachedMeta?.title?.ifBlank { fallbackMeta?.title.orEmpty() } ?: fallbackMeta?.title.orEmpty(),
            artist = cachedMeta?.artist?.ifBlank { fallbackMeta?.artist.orEmpty() } ?: fallbackMeta?.artist.orEmpty(),
            album = cachedMeta?.album?.ifBlank { fallbackMeta?.album.orEmpty() } ?: fallbackMeta?.album.orEmpty(),
            durationMs = cachedMeta?.durationMs?.takeIf { it > 0L } ?: fallbackMeta?.durationMs ?: 0L,
        )

        val runtime = ensureActiveRuntime(script) ?: return null
        val candidates = LxQualityMapper.candidateQualities(normalizedLevel, sourceInfo.qualitys)
        for (lxQuality in candidates) {
            val raw = try {
                runtime.resolveMusicUrl(src, lxQuality, trackMeta)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (t: Throwable) {
                appendLog("warn", "[$src/$lxQuality] ${t.message ?: t.javaClass.simpleName}")
                null
            }
            if (raw != null) {
                val streamInfo = LxQualityMapper.inferStreamInfo(raw.url, lxQuality, normalizedLevel)
                val resolved = LxResolvedAudio(
                    url = raw.url,
                    lxQuality = lxQuality,
                    streamInfo = streamInfo,
                    headers = raw.headers,
                )
                synchronized(resolvedCache) {
                    resolvedCache[cacheKey] = CachedAudio(resolved, now + RESOLVED_URL_TTL_MS)
                }
                return resolved
            }
        }
        return null
    }

    private suspend fun ensureActiveRuntime(script: LxStoredScript): LxScriptRuntime? = runtimeMutex.withLock {
        val existing = activeRuntime
        if (existing != null && activeRuntimeScriptId == script.id) {
            return@withLock existing
        }
        existing?.close()
        activeRuntime = null
        activeRuntimeScriptId = null

        val rawScript = readScriptFile(script.id) ?: return@withLock null
        val runtime = LxScriptRuntime(
            httpClient = httpClient,
            onLog = { level, msg -> appendLog(level, msg) },
            onUpdateAlert = { triggerUpdateAlertAutoUpdate(script.id) },
        )
        val initResult = runtime.initialize(rawScript)
        if (!initResult.initOk) {
            runtime.close()
            val updated = script.copy(initOk = false, initError = initResult.initError)
            val updatedList = current.scripts.map { if (it.id == updated.id) updated else it }
            persistScripts(updatedList, current.activeScriptId)
            _state.update {
                it.copy(
                    scripts = updatedList,
                    lastError = initResult.initError.ifBlank { "Script initialization failed" },
                )
            }
            return@withLock null
        }

        if (initResult.sources != script.supportedSources) {
            val updated = script.copy(supportedSources = initResult.sources, initOk = true, initError = "")
            val updatedList = current.scripts.map { if (it.id == updated.id) updated else it }
            persistScripts(updatedList, current.activeScriptId)
            _state.update { it.copy(scripts = updatedList) }
        }

        activeRuntime = runtime
        activeRuntimeScriptId = script.id
        runtime
    }

    private suspend fun initializeRuntimeForScript(
        scriptId: String,
        rawScript: String,
        listenForUpdateAlerts: Boolean = true,
    ): InitOutcome {
        val runtime = LxScriptRuntime(
            httpClient = httpClient,
            onLog = { level, msg -> appendLog(level, "[$scriptId] $msg") },
            onUpdateAlert = if (listenForUpdateAlerts) {
                { triggerUpdateAlertAutoUpdate(scriptId) }
            } else {
                null
            },
        )
        val result = runtime.initialize(rawScript)
        return InitOutcome(runtime, result)
    }

    private fun releaseRuntimeAsync() {
        storeScope.launch {
            runtimeMutex.withLock {
                activeRuntime?.close()
                activeRuntime = null
                activeRuntimeScriptId = null
            }
        }
    }

    private fun downloadScriptText(url: String): String {
        val request = Request.Builder()
            .url(url)
            .get()
            .header("User-Agent", "AuraPlayer-LX/1.0")
            .header("Accept", "application/javascript, text/javascript, text/plain, */*")
            .build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw IOException("HTTP ${response.code} ${response.message}".trim())
            }
            val body = response.body ?: throw IOException("Empty response body")
            val contentLength = body.contentLength()
            if (contentLength > MAX_SCRIPT_BYTES) {
                throw IOException("Script exceeds maximum size of ${MAX_SCRIPT_BYTES / 1024} KB")
            }
            val bytes = body.bytes()
            if (bytes.size > MAX_SCRIPT_BYTES) {
                throw IOException("Script exceeds maximum size of ${MAX_SCRIPT_BYTES / 1024} KB")
            }
            return String(bytes, Charsets.UTF_8)
        }
    }

    private fun deriveFallbackName(sourceUrl: String): String {
        val candidate = sourceUrl
            .substringBefore('?')
            .substringBefore('#')
            .substringAfterLast('/')
            .removeSuffix(".js")
            .trim()
        return candidate.ifBlank { "LX Script" }
    }

    private fun scriptFile(scriptId: String): File = File(scriptsDir, "$scriptId.js")

    private fun writeScriptFile(scriptId: String, rawScript: String) {
        if (!scriptsDir.exists()) scriptsDir.mkdirs()
        val target = scriptFile(scriptId)
        val tmp = File(scriptsDir, "$scriptId.js.tmp")
        tmp.writeText(rawScript, Charsets.UTF_8)
        if (!tmp.renameTo(target)) {
            target.writeText(rawScript, Charsets.UTF_8)
            tmp.delete()
        }
    }

    private fun readScriptFile(scriptId: String): String? {
        val file = scriptFile(scriptId)
        return if (file.isFile) file.readText(Charsets.UTF_8) else null
    }

    private fun clearUrlCache() {
        synchronized(resolvedCache) {
            resolvedCache.clear()
        }
    }

    private fun appendLog(level: String, message: String) {
        val time = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date())
        val line = "[$time] [${level.uppercase(Locale.ROOT)}] $message"
        _state.update { state ->
            val next = (state.recentLogs + line).takeLast(MAX_LOG_ENTRIES)
            state.copy(recentLogs = next)
        }
    }

    private fun loadPersistedState(): LxScriptState {
        val enabled = prefs.getBoolean(KEY_ENABLED, false)
        val autoUpdate = prefs.getBoolean(KEY_AUTO_UPDATE, true)
        val modeRaw = prefs.getString(KEY_MODE, LxResolveMode.PREFER_LX.name)
        val mode = LxResolveMode.entries.firstOrNull { it.name == modeRaw } ?: LxResolveMode.PREFER_LX
        val activeId = prefs.getString(KEY_ACTIVE_SCRIPT_ID, null)?.takeIf { it.isNotBlank() }
        val scriptsJson = prefs.getString(KEY_SCRIPTS_JSON, null)
        val scripts = parseScriptsJson(scriptsJson)
        val resolvedActiveId = activeId?.takeIf { id -> scripts.any { it.id == id } }
            ?: scripts.firstOrNull()?.id
        return LxScriptState(
            enabled = enabled,
            autoUpdate = autoUpdate,
            mode = mode,
            activeScriptId = resolvedActiveId,
            scripts = scripts,
        )
    }

    private fun persistScripts(scripts: List<LxStoredScript>, activeScriptId: String?) {
        val array = JSONArray()
        for (script in scripts) {
            val sourcesObj = JSONObject()
            for ((srcKey, srcInfo) in script.supportedSources) {
                sourcesObj.put(
                    srcKey,
                    JSONObject().apply {
                        put("name", srcInfo.name)
                        put("type", srcInfo.type)
                        put("actions", JSONArray(srcInfo.actions))
                        put("qualitys", JSONArray(srcInfo.qualitys))
                    },
                )
            }
            array.put(
                JSONObject().apply {
                    put("id", script.id)
                    put("name", script.name)
                    put("description", script.description)
                    put("version", script.version)
                    put("author", script.author)
                    put("homepage", script.homepage)
                    put("sourceUrl", script.sourceUrl)
                    put("importedAt", script.importedAt)
                    put("supportedSources", sourcesObj)
                    put("initOk", script.initOk)
                    put("initError", script.initError)
                },
            )
        }
        prefs.edit()
            .putString(KEY_SCRIPTS_JSON, array.toString())
            .putString(KEY_ACTIVE_SCRIPT_ID, activeScriptId)
            .apply()
    }

    private fun parseScriptsJson(raw: String?): List<LxStoredScript> {
        if (raw.isNullOrBlank()) return emptyList()
        return runCatching {
            val array = JSONArray(raw)
            buildList(array.length()) {
                for (i in 0 until array.length()) {
                    val obj = array.optJSONObject(i) ?: continue
                    val id = obj.optString("id", "").trim()
                    if (id.isEmpty()) continue
                    val sourcesMap = linkedMapOf<String, LxSourceInfo>()
                    obj.optJSONObject("supportedSources")?.let { sObj ->
                        val keys = sObj.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val infoObj = sObj.optJSONObject(k) ?: continue
                            sourcesMap[k] = LxSourceInfo(
                                name = infoObj.optString("name", k),
                                type = infoObj.optString("type", "music"),
                                actions = jsonStringList(infoObj.optJSONArray("actions")),
                                qualitys = jsonStringList(infoObj.optJSONArray("qualitys")),
                            )
                        }
                    }
                    add(
                        LxStoredScript(
                            id = id,
                            name = obj.optString("name", "LX Script"),
                            description = obj.optString("description", ""),
                            version = obj.optString("version", ""),
                            author = obj.optString("author", ""),
                            homepage = obj.optString("homepage", ""),
                            sourceUrl = obj.optString("sourceUrl", ""),
                            importedAt = obj.optLong("importedAt", 0L),
                            supportedSources = sourcesMap,
                            initOk = obj.optBoolean("initOk", false),
                            initError = obj.optString("initError", ""),
                        ),
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun jsonStringList(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return buildList(array.length()) {
            for (i in 0 until array.length()) {
                val value = array.optString(i, "").trim()
                if (value.isNotEmpty()) add(value)
            }
        }
    }

    companion object {
        private const val PREFS_NAME = "aura.lx.scripts"
        private const val SCRIPTS_DIR_NAME = "lx_scripts"
        private const val KEY_ENABLED = "enabled"
        private const val KEY_AUTO_UPDATE = "auto_update"
        private const val KEY_LAST_AUTO_UPDATE_CHECK_MS = "last_auto_update_check_ms"
        private const val KEY_MODE = "mode"
        private const val KEY_ACTIVE_SCRIPT_ID = "active_script_id"
        private const val KEY_SCRIPTS_JSON = "scripts_json"
        private const val STARTUP_AUTO_UPDATE_DELAY_MS = 4_000L
        private const val RESOLVED_URL_TTL_MS = 5L * 60 * 1000
        private const val MAX_URL_CACHE_ENTRIES = 256
        private const val MAX_LOG_ENTRIES = 80
        private const val MAX_SCRIPT_BYTES = 2 * 1024 * 1024
    }
}

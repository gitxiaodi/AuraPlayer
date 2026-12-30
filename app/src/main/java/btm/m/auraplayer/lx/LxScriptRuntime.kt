package btm.m.auraplayer.lx

import com.dokar.quickjs.QuickJs
import com.dokar.quickjs.binding.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.FormBody
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.MultipartBody
import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.IOException
import java.nio.charset.StandardCharsets
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.interfaces.RSAPublicKey
import java.security.spec.X509EncodedKeySpec
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.Deflater
import java.util.zip.Inflater
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

data class LxInitResult(
    val meta: LxScriptMeta,
    val sources: Map<String, LxSourceInfo>,
    val initOk: Boolean,
    val initError: String = "",
)

data class LxRawAudioResult(
    val url: String,
    val headers: Map<String, String> = emptyMap(),
)

private val META_TAG_REGEX = Regex(
    """^\s*(?:/\*\*?|//|\*)?\s*@(name|description|version|author|homepage)\s+(.+?)\s*(?:\*/)?$""",
    RegexOption.IGNORE_CASE,
)

/**
 * Parses standard LX Music v2 header metadata tags (`@name`, `@description`, `@version`,
 * `@author`, `@homepage`) from the leading comment block of a script.
 */
fun parseLxScriptMeta(rawScript: String): LxScriptMeta {
    val cleaned = rawScript.removePrefix("\uFEFF")
    val values = mutableMapOf<String, String>()
    var inBlockComment = false
    var sawBlockComment = false

    for (rawLine in cleaned.lineSequence().take(80)) {
        val line = rawLine.trim()
        if (!inBlockComment && line.startsWith("/*")) {
            inBlockComment = true
            sawBlockComment = true
        }
        val match = META_TAG_REGEX.find(line)
        if (match != null) {
            val key = match.groupValues[1].lowercase(Locale.ROOT)
            val value = match.groupValues[2].trim().removeSuffix("*/").trim()
            if (key !in values && value.isNotEmpty()) {
                values[key] = value
            }
        }
        if (inBlockComment && line.contains("*/")) {
            inBlockComment = false
            break
        }
        if (!inBlockComment && sawBlockComment) break
        if (!inBlockComment && line.isNotEmpty() && !line.startsWith("//")) {
            break
        }
    }

    return LxScriptMeta(
        name = values["name"].orEmpty(),
        description = values["description"].orEmpty(),
        version = values["version"].orEmpty(),
        author = values["author"].orEmpty(),
        homepage = values["homepage"].orEmpty(),
    )
}

/**
 * Pure-Kotlin standard LX Music v2 custom-source JavaScript runtime backed by QuickJS (`quickjs-kt`).
 *
 * Uses JSON strings across the Kotlin <-> JS bridge to avoid reflection or ProGuard issues.
 * Contains no Android framework dependencies so JVM unit tests run directly without Robolectric.
 */
class LxScriptRuntime(
    private val httpClient: OkHttpClient = defaultHttpClient(),
    private val onLog: (level: String, message: String) -> Unit = { _, _ -> },
    private val initTimeoutMs: Long = 15_000L,
    private val requestTimeoutMs: Long = 15_000L,
    private val onUpdateAlert: ((String) -> Unit)? = null,
) : Closeable {

    companion object {
        private val SECURE_RANDOM = SecureRandom()

        fun defaultHttpClient(): OkHttpClient = OkHttpClient.Builder()
            .connectionPool(ConnectionPool(4, 30, TimeUnit.SECONDS))
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .callTimeout(20, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()

        internal fun md5Hex(bytes: ByteArray): String {
            val digest = MessageDigest.getInstance("MD5").digest(bytes)
            val sb = StringBuilder(digest.size * 2)
            for (b in digest) {
                val v = b.toInt() and 0xFF
                if (v < 0x10) sb.append('0')
                sb.append(Integer.toHexString(v))
            }
            return sb.toString()
        }

        internal fun aesEncryptBytes(
            data: ByteArray,
            mode: String,
            key: ByteArray,
            iv: ByteArray,
        ): ByteArray {
            val normalized = mode.trim().lowercase(Locale.ROOT)
            val isEcb = normalized.contains("ecb")
            val isNoPadding = normalized.contains("nopadding") || normalized.contains("no-padding")
            val transformation = when {
                isEcb && isNoPadding -> "AES/ECB/NoPadding"
                isEcb -> "AES/ECB/PKCS5Padding"
                isNoPadding -> "AES/CBC/NoPadding"
                else -> "AES/CBC/PKCS5Padding"
            }
            val expectedKeySize = when {
                normalized.contains("128") -> 16
                normalized.contains("192") -> 24
                normalized.contains("256") -> 32
                key.size in setOf(16, 24, 32) -> key.size
                else -> 16
            }
            val sizedKey = if (key.size == expectedKeySize) {
                key
            } else {
                key.copyOf(expectedKeySize)
            }
            val cipher = Cipher.getInstance(transformation)
            val keySpec = SecretKeySpec(sizedKey, "AES")
            if (isEcb) {
                cipher.init(Cipher.ENCRYPT_MODE, keySpec)
            } else {
                val sizedIv = if (iv.size == 16) iv else iv.copyOf(16)
                cipher.init(Cipher.ENCRYPT_MODE, keySpec, IvParameterSpec(sizedIv))
            }
            return cipher.doFinal(data)
        }

        internal fun rsaEncryptBytes(data: ByteArray, keyPem: String): ByteArray {
            val pubKey = parseRsaPublicKey(keyPem)
            val blockSize = (pubKey.modulus.bitLength() + 7) / 8
            val padded = ByteArray(blockSize)
            if (data.size >= blockSize) {
                System.arraycopy(data, data.size - blockSize, padded, 0, blockSize)
            } else {
                System.arraycopy(data, 0, padded, blockSize - data.size, data.size)
            }
            val cipher = Cipher.getInstance("RSA/ECB/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, pubKey)
            return cipher.doFinal(padded)
        }

        private fun parseRsaPublicKey(pem: String): RSAPublicKey {
            val isPkcs1 = pem.contains("BEGIN RSA PUBLIC KEY", ignoreCase = true)
            val base64Body = pem
                .replace(Regex("-----(BEGIN|END)[^-]+-----"), "")
                .replace(Regex("\\s+"), "")
            val rawDer = Base64.getDecoder().decode(base64Body)
            val spkiDer = if (isPkcs1) wrapPkcs1PublicKeyToX509(rawDer) else rawDer
            val factory = KeyFactory.getInstance("RSA")
            return factory.generatePublic(X509EncodedKeySpec(spkiDer)) as RSAPublicKey
        }

        private fun wrapPkcs1PublicKeyToX509(pkcs1Der: ByteArray): ByteArray {
            // AlgorithmIdentifier for rsaEncryption (1.2.840.113549.1.1.1) + NULL
            val algId = byteArrayOf(
                0x30, 0x0D,
                0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x01,
                0x05, 0x00,
            )
            // BIT STRING: 0x03 <len> 0x00 <pkcs1Der>
            val bitStringContent = ByteArray(1 + pkcs1Der.size)
            bitStringContent[0] = 0x00
            System.arraycopy(pkcs1Der, 0, bitStringContent, 1, pkcs1Der.size)
            val bitString = derTag(0x03, bitStringContent)
            val seqContent = ByteArray(algId.size + bitString.size)
            System.arraycopy(algId, 0, seqContent, 0, algId.size)
            System.arraycopy(bitString, 0, seqContent, algId.size, bitString.size)
            return derTag(0x30, seqContent)
        }

        private fun derTag(tag: Int, content: ByteArray): ByteArray {
            val len = content.size
            val lenBytes = when {
                len < 0x80 -> byteArrayOf(len.toByte())
                len <= 0xFF -> byteArrayOf(0x81.toByte(), len.toByte())
                len <= 0xFFFF -> byteArrayOf(0x82.toByte(), (len shr 8).toByte(), len.toByte())
                else -> byteArrayOf(
                    0x83.toByte(),
                    (len shr 16).toByte(),
                    (len shr 8).toByte(),
                    len.toByte(),
                )
            }
            val out = ByteArray(1 + lenBytes.size + len)
            out[0] = tag.toByte()
            System.arraycopy(lenBytes, 0, out, 1, lenBytes.size)
            System.arraycopy(content, 0, out, 1 + lenBytes.size, len)
            return out
        }

        internal fun zlibInflateBytes(input: ByteArray): ByteArray {
            return try {
                runInflater(input, nowrap = false)
            } catch (_: Exception) {
                runInflater(input, nowrap = true)
            }
        }

        private fun runInflater(input: ByteArray, nowrap: Boolean): ByteArray {
            val inflater = Inflater(nowrap)
            try {
                inflater.setInput(input)
                val out = ByteArrayOutputStream(input.size * 2)
                val buf = ByteArray(4096)
                while (!inflater.finished()) {
                    val count = inflater.inflate(buf)
                    if (count == 0) {
                        if (inflater.needsInput() || inflater.needsDictionary()) break
                    } else {
                        out.write(buf, 0, count)
                    }
                }
                return out.toByteArray()
            } finally {
                inflater.end()
            }
        }

        internal fun zlibDeflateBytes(input: ByteArray): ByteArray {
            val deflater = Deflater()
            try {
                deflater.setInput(input)
                deflater.finish()
                val out = ByteArrayOutputStream(input.size)
                val buf = ByteArray(4096)
                while (!deflater.finished()) {
                    val count = deflater.deflate(buf)
                    if (count <= 0) break
                    out.write(buf, 0, count)
                }
                return out.toByteArray()
            } finally {
                deflater.end()
            }
        }

        private fun formatInterval(durationMs: Long): String {
            if (durationMs <= 0L) return ""
            val totalSeconds = durationMs / 1000L
            val minutes = totalSeconds / 60L
            val seconds = totalSeconds % 60L
            return String.format(Locale.ROOT, "%02d:%02d", minutes, seconds)
        }
    }

    private val executor = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "aura-lx-quickjs").apply { isDaemon = true }
    }
    private val jsDispatcher = executor.asCoroutineDispatcher()
    private val mutex = Mutex()

    @Volatile
    private var quickJs: QuickJs? = null

    @Volatile
    private var closed = false

    @Volatile
    private var declaredSources: Map<String, LxSourceInfo> = emptyMap()

    private val nextCallId = AtomicLong(0L)
    private val pendingCalls = ConcurrentHashMap<String, CompletableDeferred<String>>()
    private val activeDelaySignals = ConcurrentHashMap<String, CompletableDeferred<Unit>>()

    private fun clearPendingRuntimeState() {
        for ((_, signal) in activeDelaySignals) {
            signal.complete(Unit)
        }
        activeDelaySignals.clear()
        for ((_, deferred) in pendingCalls) {
            deferred.cancel()
        }
        pendingCalls.clear()
    }

    suspend fun initialize(rawScript: String): LxInitResult = mutex.withLock {
        if (closed) {
            return@withLock LxInitResult(
                meta = parseLxScriptMeta(rawScript),
                sources = emptyMap(),
                initOk = false,
                initError = "Runtime is closed",
            )
        }

        val cleanedScript = rawScript.removePrefix("\uFEFF")
        val meta = parseLxScriptMeta(cleanedScript)

        withContext(jsDispatcher) {
            clearPendingRuntimeState()
            runCatching { quickJs?.close() }
            quickJs = null
            declaredSources = emptyMap()

            val qjs = QuickJs.create(jsDispatcher)
            quickJs = qjs

            try {
                installHostBridge(qjs)
                val scriptInfoJson = JSONObject().apply {
                    put("name", meta.name)
                    put("description", meta.description)
                    put("version", meta.version)
                    put("author", meta.author)
                    put("homepage", meta.homepage)
                    put("rawScript", cleanedScript)
                }.toString()

                qjs.evaluate<Any?>(buildBootstrapJs(scriptInfoJson, initTimeoutMs))

                withTimeout(initTimeoutMs + 2_000L) {
                    qjs.evaluate<Any?>(cleanedScript)
                    val callId = "init_${nextCallId.incrementAndGet()}"
                    val deferred = CompletableDeferred<String>()
                    pendingCalls[callId] = deferred
                    try {
                        qjs.evaluate<Any?>("__lxStartWaitInit(${JSONObject.quote(callId)})")
                        val initJson = deferred.await()
                        parseInitResult(meta, initJson).also { parsed ->
                            declaredSources = parsed.sources
                            if (!parsed.initOk) {
                                onLog("error", "Init failed: ${parsed.initError}")
                            } else {
                                onLog("info", "Initialized ${meta.name.ifBlank { "script" }} (${parsed.sources.keys.joinToString(",")})")
                            }
                        }
                    } finally {
                        pendingCalls.remove(callId)
                    }
                }
            } catch (timeout: TimeoutCancellationException) {
                val msg = "Script initialization timed out after ${initTimeoutMs}ms"
                onLog("error", msg)
                LxInitResult(meta, emptyMap(), initOk = false, initError = msg)
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (t: Throwable) {
                val msg = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName
                onLog("error", "Script error: $msg")
                LxInitResult(meta, emptyMap(), initOk = false, initError = msg)
            }
        }
    }

    suspend fun resolveMusicUrl(
        source: String,
        lxQuality: String,
        meta: LxTrackMeta,
    ): LxRawAudioResult = mutex.withLock {
        if (closed) throw IOException("LX_RUNTIME_CLOSED")
        val qjs = quickJs ?: throw IOException("LX_RUNTIME_NOT_INITIALIZED")
        val normalizedSource = source.trim().lowercase(Locale.ROOT)
        val payloadJson = buildMusicUrlPayload(normalizedSource, lxQuality, meta)

        val responseJson = withContext(jsDispatcher) {
            withTimeout(requestTimeoutMs) {
                val callId = "req_${nextCallId.incrementAndGet()}"
                val deferred = CompletableDeferred<String>()
                pendingCalls[callId] = deferred
                try {
                    qjs.evaluate<Any?>(
                        "__lxStartInvokeRequest(${JSONObject.quote(callId)}, ${JSONObject.quote(payloadJson)})",
                    )
                    deferred.await()
                } finally {
                    pendingCalls.remove(callId)
                }
            }
        }

        val obj = JSONObject(responseJson)
        if (!obj.optBoolean("ok", false)) {
            val err = obj.optString("error", "LX_REQUEST_FAILED")
            onLog("warn", "resolveMusicUrl($normalizedSource, $lxQuality) failed: $err")
            throw IOException(err)
        }

        val url = obj.optString("url", "").trim()
        val parsedUrl = url.toHttpUrlOrNull()
        if (parsedUrl == null || (parsedUrl.scheme != "http" && parsedUrl.scheme != "https")) {
            throw IOException("LX_INVALID_URL: $url")
        }

        val headersMap = linkedMapOf<String, String>()
        obj.optJSONObject("headers")?.let { hObj ->
            val keys = hObj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val value = hObj.optString(key, "").trim()
                if (key.isNotBlank() && value.isNotEmpty()) {
                    headersMap[key] = value
                }
            }
        }
        LxRawAudioResult(url = url, headers = headersMap)
    }

    override fun close() {
        if (closed) return
        closed = true
        clearPendingRuntimeState()
        runCatching {
            executor.submit {
                runCatching { quickJs?.close() }
                quickJs = null
            }.get(2, TimeUnit.SECONDS)
        }
        runCatching { jsDispatcher.close() }
        runCatching { executor.shutdownNow() }
    }

    private fun installHostBridge(qjs: QuickJs) {
        qjs.define("__lxHost") {
            function("log") { args ->
                val level = args.getOrNull(0)?.toString() ?: "info"
                val message = args.getOrNull(1)?.toString() ?: ""
                onLog(level, message)
            }

            function("onEvent") { args ->
                val eventName = args.getOrNull(0)?.toString().orEmpty()
                val payload = args.getOrNull(1)?.toString().orEmpty()
                if (eventName == "updateAlert" && payload.isNotBlank()) {
                    val obj = runCatching { JSONObject(payload) }.getOrNull()
                    val logText = obj?.optString("log").orEmpty()
                    if (logText.isNotBlank()) {
                        onLog("info", "updateAlert: $logText")
                    }
                    onUpdateAlert?.invoke(logText.ifBlank { payload })
                }
            }

            function("md5") { args ->
                val text = args.getOrNull(0)?.toString().orEmpty()
                md5Hex(text.toByteArray(StandardCharsets.UTF_8))
            }

            function("md5Base64") { args ->
                val b64 = args.getOrNull(0)?.toString().orEmpty()
                val bytes = if (b64.isEmpty()) ByteArray(0) else Base64.getDecoder().decode(b64)
                md5Hex(bytes)
            }

            function("randomBytes") { args ->
                val size = (args.getOrNull(0)?.toString()?.toIntOrNull() ?: 0).coerceIn(0, 65_536)
                val bytes = ByteArray(size)
                if (size > 0) SECURE_RANDOM.nextBytes(bytes)
                Base64.getEncoder().encodeToString(bytes)
            }

            function("aesEncrypt") { args ->
                val payload = JSONObject(args.getOrNull(0)?.toString() ?: "{}")
                val data = decodeBase64OrEmpty(payload.optString("dataB64"))
                val mode = payload.optString("mode", "aes-128-cbc")
                val key = decodeBase64OrEmpty(payload.optString("keyB64"))
                val iv = decodeBase64OrEmpty(payload.optString("ivB64"))
                val encrypted = aesEncryptBytes(data, mode, key, iv)
                Base64.getEncoder().encodeToString(encrypted)
            }

            function("rsaEncrypt") { args ->
                val payload = JSONObject(args.getOrNull(0)?.toString() ?: "{}")
                val data = decodeBase64OrEmpty(payload.optString("dataB64"))
                val keyPem = payload.optString("keyPem", "")
                val encrypted = rsaEncryptBytes(data, keyPem)
                Base64.getEncoder().encodeToString(encrypted)
            }

            function("zlibInflate") { args ->
                val data = decodeBase64OrEmpty(args.getOrNull(0)?.toString().orEmpty())
                Base64.getEncoder().encodeToString(zlibInflateBytes(data))
            }

            function("zlibDeflate") { args ->
                val data = decodeBase64OrEmpty(args.getOrNull(0)?.toString().orEmpty())
                Base64.getEncoder().encodeToString(zlibDeflateBytes(data))
            }

            function("completeCall") { args ->
                val callId = args.getOrNull(0)?.toString().orEmpty()
                val payload = args.getOrNull(1)?.toString().orEmpty()
                pendingCalls.remove(callId)?.complete(payload)
            }

            function("cancelDelay") { args ->
                val timerId = args.getOrNull(0)?.toString().orEmpty()
                activeDelaySignals.remove(timerId)?.complete(Unit)
            }

            asyncFunction("delay") { args ->
                val timerId = args.getOrNull(0)?.toString().orEmpty()
                val ms = (args.getOrNull(1)?.toString()?.toLongOrNull() ?: 0L).coerceIn(0L, 60_000L)
                val cancelSignal = CompletableDeferred<Unit>()
                if (timerId.isNotEmpty()) activeDelaySignals[timerId] = cancelSignal
                try {
                    if (ms > 0L) {
                        withTimeoutOrNull(ms) { cancelSignal.await() }
                    }
                    if (cancelSignal.isCompleted) "cancelled" else "ok"
                } finally {
                    if (timerId.isNotEmpty()) activeDelaySignals.remove(timerId, cancelSignal)
                }
            }

            asyncFunction("request") { args ->
                val reqJson = args.getOrNull(0)?.toString() ?: "{}"
                withContext(Dispatchers.IO) {
                    executeHttpRequestJson(reqJson)
                }
            }
        }
    }

    private fun decodeBase64OrEmpty(raw: String): ByteArray =
        if (raw.isEmpty()) ByteArray(0) else Base64.getDecoder().decode(raw)

    private fun executeHttpRequestJson(reqJson: String): String {
        val result = JSONObject()
        return try {
            val reqObj = JSONObject(reqJson)
            val rawUrl = reqObj.optString("url", "").trim()
            val parsedUrl = rawUrl.toHttpUrlOrNull()
                ?: throw IOException("Invalid request URL: $rawUrl")
            if (parsedUrl.scheme != "http" && parsedUrl.scheme != "https") {
                throw IOException("Unsupported URL scheme: ${parsedUrl.scheme}")
            }

            val method = reqObj.optString("method", "GET").trim().uppercase(Locale.ROOT).ifEmpty { "GET" }
            val timeoutMs = reqObj.optLong("timeout", 15_000L).coerceIn(1_000L, 60_000L)
            val followMax = if (reqObj.has("follow_max")) reqObj.optInt("follow_max", 5) else 5

            val builder = Request.Builder().url(parsedUrl)
            var explicitContentType: String? = null
            reqObj.optJSONObject("headers")?.let { headersObj ->
                val keys = headersObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = headersObj.opt(key)
                    if (value is JSONArray) {
                        for (i in 0 until value.length()) {
                            val item = value.optString(i, "")
                            builder.addHeader(key, item)
                        }
                    } else if (value != null && value !== JSONObject.NULL) {
                        val strVal = value.toString()
                        if (key.equals("Content-Type", ignoreCase = true)) {
                            explicitContentType = strVal
                        }
                        builder.header(key, strVal)
                    }
                }
            }

            val bodyType = reqObj.optString("bodyType", "none")
            val requestBody: RequestBody? = when (bodyType) {
                "form" -> {
                    val formBuilder = FormBody.Builder(StandardCharsets.UTF_8)
                    reqObj.optJSONObject("form")?.let { formObj ->
                        val keys = formObj.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val v = formObj.opt(k)
                            if (v != null && v !== JSONObject.NULL) {
                                formBuilder.add(k, v.toString())
                            }
                        }
                    }
                    formBuilder.build()
                }
                "formData" -> {
                    val multipart = MultipartBody.Builder().setType(MultipartBody.FORM)
                    reqObj.optJSONObject("formData")?.let { fdObj ->
                        val keys = fdObj.keys()
                        while (keys.hasNext()) {
                            val k = keys.next()
                            val v = fdObj.opt(k)
                            if (v != null && v !== JSONObject.NULL) {
                                multipart.addFormDataPart(k, v.toString())
                            }
                        }
                    }
                    multipart.build()
                }
                "bytes" -> {
                    val bytes = decodeBase64OrEmpty(reqObj.optString("bodyB64", ""))
                    val mediaType = (explicitContentType ?: "application/octet-stream").toMediaTypeOrNull()
                    bytes.toRequestBody(mediaType)
                }
                "text" -> {
                    val text = reqObj.optString("bodyText", "")
                    val mediaType = (explicitContentType ?: "text/plain; charset=utf-8").toMediaTypeOrNull()
                    text.toByteArray(StandardCharsets.UTF_8).toRequestBody(mediaType)
                }
                "json" -> {
                    val text = reqObj.optString("bodyText", "")
                    val mediaType = (explicitContentType ?: "application/json; charset=utf-8").toMediaTypeOrNull()
                    text.toByteArray(StandardCharsets.UTF_8).toRequestBody(mediaType)
                }
                else -> null
            }

            when (method) {
                "GET" -> builder.get()
                "HEAD" -> builder.head()
                "POST", "PUT", "PATCH" -> builder.method(method, requestBody ?: ByteArray(0).toRequestBody(null))
                else -> builder.method(method, requestBody)
            }

            val callClient = httpClient.newBuilder()
                .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .connectTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .readTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .writeTimeout(timeoutMs, TimeUnit.MILLISECONDS)
                .followRedirects(followMax > 0)
                .followSslRedirects(followMax > 0)
                .build()

            callClient.newCall(builder.build()).execute().use { response ->
                val rawText = response.body?.string().orEmpty()
                val headersJson = JSONObject()
                val grouped = response.headers.toMultimap()
                for ((k, values) in grouped) {
                    val lowerKey = k.lowercase(Locale.ROOT)
                    if (lowerKey == "set-cookie") {
                        headersJson.put(lowerKey, JSONArray(values))
                    } else if (values.size == 1) {
                        headersJson.put(lowerKey, values[0])
                    } else if (values.isNotEmpty()) {
                        headersJson.put(lowerKey, values.joinToString(", "))
                    }
                }
                result.put("ok", true)
                result.put("statusCode", response.code)
                result.put("statusMessage", response.message)
                result.put("headers", headersJson)
                result.put("raw", rawText)
            }
            result.toString()
        } catch (t: Throwable) {
            result.put("ok", false)
            result.put("error", t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName)
            result.toString()
        }
    }

    private fun parseInitResult(meta: LxScriptMeta, initJson: String): LxInitResult {
        val wrapper = JSONObject(initJson)
        if (!wrapper.optBoolean("ok", false)) {
            return LxInitResult(
                meta = meta,
                sources = emptyMap(),
                initOk = false,
                initError = wrapper.optString("error", "Script initialization failed"),
            )
        }
        val data = wrapper.optJSONObject("data") ?: JSONObject()
        val hasRequestHandler = wrapper.optBoolean("hasRequestHandler", false)
        val status = if (data.has("status")) data.optBoolean("status", true) else true
        if (!status) {
            val message = data.optString("message", "").ifBlank { "Script reported status=false" }
            return LxInitResult(meta, emptyMap(), initOk = false, initError = message)
        }

        val sourcesMap = linkedMapOf<String, LxSourceInfo>()
        val sourcesObj = data.optJSONObject("sources")
        if (sourcesObj != null) {
            val keys = sourcesObj.keys()
            while (keys.hasNext()) {
                val rawKey = keys.next()
                val key = rawKey.trim().lowercase(Locale.ROOT)
                val item = sourcesObj.optJSONObject(rawKey) ?: continue
                val actions = readStringArray(item.optJSONArray("actions"))
                val qualitys = readStringArray(
                    item.optJSONArray("qualitys") ?: item.optJSONArray("qualities"),
                )
                sourcesMap[key] = LxSourceInfo(
                    name = item.optString("name", key).ifBlank { key },
                    type = item.optString("type", "music").ifBlank { "music" },
                    actions = actions,
                    qualitys = qualitys,
                )
            }
        }

        if (sourcesMap.isEmpty() && !hasRequestHandler) {
            return LxInitResult(
                meta = meta,
                sources = emptyMap(),
                initOk = false,
                initError = "Script did not declare any sources or request handler",
            )
        }

        return LxInitResult(
            meta = meta,
            sources = sourcesMap,
            initOk = true,
            initError = "",
        )
    }

    private fun readStringArray(array: JSONArray?): List<String> {
        if (array == null) return emptyList()
        return buildList(array.length()) {
            for (i in 0 until array.length()) {
                val value = array.optString(i, "").trim()
                if (value.isNotEmpty()) add(value)
            }
        }
    }

    private fun buildMusicUrlPayload(
        source: String,
        lxQuality: String,
        meta: LxTrackMeta,
    ): String {
        val declared = declaredSources[source]?.qualitys.orEmpty()
        val allTypes = linkedSetOf<String>().apply {
            addAll(declared)
            add(lxQuality)
            if (isEmpty()) {
                addAll(listOf("128k", "320k", "flac", "flac24bit"))
            }
        }
        val typesMap = JSONObject()
        val typesArray = JSONArray()
        for (q in allTypes) {
            typesMap.put(q, JSONObject().put("size", ""))
            typesArray.put(JSONObject().put("type", q).put("size", ""))
        }

        val musicInfo = JSONObject().apply {
            put("name", meta.title)
            put("singer", meta.artist)
            put("albumName", meta.album)
            put("interval", formatInterval(meta.durationMs))
            put("source", source)
            put("_types", typesMap)
            put("types", typesArray)
            when (source) {
                "wy" -> {
                    val wyIdStr = meta.songId.takeIf { it > 0L }?.toString() ?: meta.songmid
                    val wyIdNum = meta.songId.takeIf { it > 0L } ?: meta.songmid.toLongOrNull()
                    put("songmid", wyIdStr)
                    if (wyIdNum != null) put("id", wyIdNum) else put("id", wyIdStr)
                    put("hash", meta.hash)
                }
                "tx" -> {
                    put("songmid", meta.songmid)
                    put("strMediaMid", meta.songmid)
                    if (meta.songId > 0L) put("id", meta.songId) else put("id", meta.songmid)
                    put("hash", meta.hash)
                }
                "kg" -> {
                    val kgHash = meta.hash.ifBlank { meta.songmid }
                    put("hash", kgHash)
                    put("songmid", meta.songmid.ifBlank { kgHash })
                    put("id", kgHash)
                }
                else -> {
                    val fallbackId = meta.songmid.ifBlank {
                        meta.songId.takeIf { it > 0L }?.toString().orEmpty()
                    }.ifBlank { meta.hash }
                    put("songmid", fallbackId)
                    if (meta.songId > 0L) put("id", meta.songId) else put("id", fallbackId)
                    put("hash", meta.hash)
                }
            }
        }

        return JSONObject().apply {
            put("source", source)
            put("action", "musicUrl")
            put(
                "info",
                JSONObject().apply {
                    put("type", lxQuality)
                    put("musicInfo", musicInfo)
                },
            )
        }.toString()
    }

    private fun buildBootstrapJs(scriptInfoJson: String, initTimeoutMs: Long): String = """
(function() {
  globalThis.window = globalThis;
  globalThis.self = globalThis;
  globalThis.global = globalThis;

  function __lxFormatArg(arg) {
    if (arg === undefined) return 'undefined';
    if (arg === null) return 'null';
    if (typeof arg === 'string') return arg;
    if (arg instanceof Error) return arg.stack || (arg.name + ': ' + arg.message);
    if (typeof arg === 'object') {
      try { return JSON.stringify(arg); } catch (_) { return String(arg); }
    }
    return String(arg);
  }

  function __lxEmitLog(level, args) {
    var parts = [];
    for (var i = 0; i < args.length; i++) parts.push(__lxFormatArg(args[i]));
    try { __lxHost.log(level, parts.join(' ')); } catch (_) {}
  }

  globalThis.console = {
    log: function() { __lxEmitLog('info', arguments); },
    info: function() { __lxEmitLog('info', arguments); },
    warn: function() { __lxEmitLog('warn', arguments); },
    error: function() { __lxEmitLog('error', arguments); },
    debug: function() { __lxEmitLog('debug', arguments); }
  };

  var __lxNextTimerId = 1;
  var __lxActiveTimers = Object.create(null);
  globalThis.setTimeout = function(fn, ms) {
    var id = __lxNextTimerId++;
    var extra = Array.prototype.slice.call(arguments, 2);
    var delayMs = Math.max(0, Number(ms) || 0);
    __lxActiveTimers[id] = true;
    Promise.resolve(__lxHost.delay(String(id), String(delayMs))).then(function(status) {
      if (status !== 'cancelled' && __lxActiveTimers[id]) {
        delete __lxActiveTimers[id];
        if (typeof fn === 'function') fn.apply(globalThis, extra);
      } else {
        delete __lxActiveTimers[id];
      }
    }, function() {
      delete __lxActiveTimers[id];
    });
    return id;
  };
  globalThis.clearTimeout = function(id) {
    if (__lxActiveTimers[id]) {
      delete __lxActiveTimers[id];
      try { __lxHost.cancelDelay(String(id)); } catch (_) {}
    }
  };

  // --- Pure JS UTF-8 / Base64 / Hex / Latin1 byte helpers ---
  var B64_CHARS = 'ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/';
  var B64_LOOKUP = new Uint8Array(256);
  B64_LOOKUP.fill(255);
  for (var bi = 0; bi < B64_CHARS.length; bi++) {
    B64_LOOKUP[B64_CHARS.charCodeAt(bi)] = bi;
  }

  function __lxUtf8ToBytes(str) {
    var s = String(str);
    var out = [];
    for (var i = 0; i < s.length; i++) {
      var code = s.charCodeAt(i);
      if (code < 0x80) {
        out.push(code);
      } else if (code < 0x800) {
        out.push(0xC0 | (code >> 6), 0x80 | (code & 0x3F));
      } else if (code >= 0xD800 && code <= 0xDBFF && i + 1 < s.length) {
        var next = s.charCodeAt(i + 1);
        if (next >= 0xDC00 && next <= 0xDFFF) {
          i++;
          var cp = ((code - 0xD800) << 10) + (next - 0xDC00) + 0x10000;
          out.push(
            0xF0 | (cp >> 18),
            0x80 | ((cp >> 12) & 0x3F),
            0x80 | ((cp >> 6) & 0x3F),
            0x80 | (cp & 0x3F)
          );
        } else {
          out.push(0xEF, 0xBF, 0xBD);
        }
      } else {
        out.push(0xE0 | (code >> 12), 0x80 | ((code >> 6) & 0x3F), 0x80 | (code & 0x3F));
      }
    }
    return new Uint8Array(out);
  }

  function __lxBytesToUtf8(bytes) {
    var out = '';
    var i = 0;
    while (i < bytes.length) {
      var b0 = bytes[i++];
      if (b0 < 0x80) {
        out += String.fromCharCode(b0);
      } else if ((b0 & 0xE0) === 0xC0 && i < bytes.length) {
        var b1 = bytes[i++];
        out += String.fromCharCode(((b0 & 0x1F) << 6) | (b1 & 0x3F));
      } else if ((b0 & 0xF0) === 0xE0 && i + 1 < bytes.length) {
        var b1e = bytes[i++], b2e = bytes[i++];
        out += String.fromCharCode(((b0 & 0x0F) << 12) | ((b1e & 0x3F) << 6) | (b2e & 0x3F));
      } else if ((b0 & 0xF8) === 0xF0 && i + 2 < bytes.length) {
        var b1f = bytes[i++], b2f = bytes[i++], b3f = bytes[i++];
        var cp = ((b0 & 0x07) << 18) | ((b1f & 0x3F) << 12) | ((b2f & 0x3F) << 6) | (b3f & 0x3F);
        cp -= 0x10000;
        out += String.fromCharCode(0xD800 + (cp >> 10), 0xDC00 + (cp & 0x3FF));
      } else {
        out += '\uFFFD';
      }
    }
    return out;
  }

  function __lxBytesToBase64(bytes) {
    var out = '';
    var len = bytes.length;
    for (var i = 0; i < len; i += 3) {
      var b0 = bytes[i];
      var has1 = i + 1 < len;
      var has2 = i + 2 < len;
      var b1 = has1 ? bytes[i + 1] : 0;
      var b2 = has2 ? bytes[i + 2] : 0;
      var n = (b0 << 16) | (b1 << 8) | b2;
      out += B64_CHARS[(n >> 18) & 63];
      out += B64_CHARS[(n >> 12) & 63];
      out += has1 ? B64_CHARS[(n >> 6) & 63] : '=';
      out += has2 ? B64_CHARS[n & 63] : '=';
    }
    return out;
  }

  function __lxBase64ToBytes(str) {
    var clean = String(str).replace(/[\s\r\n]+/g, '').replace(/-/g, '+').replace(/_/g, '/');
    while (clean.length % 4 !== 0) clean += '=';
    var out = [];
    for (var i = 0; i < clean.length; i += 4) {
      var c0 = B64_LOOKUP[clean.charCodeAt(i)];
      var c1 = B64_LOOKUP[clean.charCodeAt(i + 1)];
      var p2 = clean[i + 2] === '=';
      var p3 = clean[i + 3] === '=';
      var c2 = p2 ? 0 : B64_LOOKUP[clean.charCodeAt(i + 2)];
      var c3 = p3 ? 0 : B64_LOOKUP[clean.charCodeAt(i + 3)];
      if (c0 === 255 || c1 === 255 || c2 === 255 || c3 === 255) continue;
      var n = (c0 << 18) | (c1 << 12) | (c2 << 6) | c3;
      out.push((n >> 16) & 0xFF);
      if (!p2) out.push((n >> 8) & 0xFF);
      if (!p3) out.push(n & 0xFF);
    }
    return new Uint8Array(out);
  }

  function __lxHexToBytes(str) {
    var clean = String(str).replace(/\s+/g, '');
    var len = Math.floor(clean.length / 2);
    var out = new Uint8Array(len);
    for (var i = 0; i < len; i++) {
      out[i] = parseInt(clean.substr(i * 2, 2), 16) & 0xFF;
    }
    return out;
  }

  function __lxBytesToHex(bytes) {
    var out = '';
    for (var i = 0; i < bytes.length; i++) {
      var h = bytes[i].toString(16);
      out += (h.length === 1 ? '0' : '') + h;
    }
    return out;
  }

  function __lxLatin1ToBytes(str) {
    var s = String(str);
    var out = new Uint8Array(s.length);
    for (var i = 0; i < s.length; i++) out[i] = s.charCodeAt(i) & 0xFF;
    return out;
  }

  function __lxBytesToLatin1(bytes) {
    var out = '';
    for (var i = 0; i < bytes.length; i++) out += String.fromCharCode(bytes[i]);
    return out;
  }

  function __lxToBytes(input, encoding) {
    if (input === null || input === undefined) return new Uint8Array(0);
    if (input instanceof Uint8Array) return input;
    if (ArrayBuffer.isView(input)) return new Uint8Array(input.buffer, input.byteOffset, input.byteLength);
    if (input instanceof ArrayBuffer) return new Uint8Array(input);
    if (Array.isArray(input)) return new Uint8Array(input);
    if (typeof input === 'object' && Array.isArray(input.data)) return new Uint8Array(input.data);
    var enc = String(encoding || 'utf8').toLowerCase();
    var str = String(input);
    if (enc === 'base64') return __lxBase64ToBytes(str);
    if (enc === 'hex') return __lxHexToBytes(str);
    if (enc === 'latin1' || enc === 'binary' || enc === 'ascii') return __lxLatin1ToBytes(str);
    return __lxUtf8ToBytes(str);
  }

  function __lxBufToString(buf, format) {
    var bytes = __lxToBytes(buf, 'utf8');
    var fmt = String(format || 'utf8').toLowerCase();
    if (fmt === 'base64') return __lxBytesToBase64(bytes);
    if (fmt === 'hex') return __lxBytesToHex(bytes);
    if (fmt === 'latin1' || fmt === 'binary' || fmt === 'ascii') return __lxBytesToLatin1(bytes);
    return __lxBytesToUtf8(bytes);
  }

  function __lxWrapBytes(u8) {
    var bytes = u8 instanceof Uint8Array ? u8 : new Uint8Array(u8);
    Object.defineProperty(bytes, 'toString', {
      value: function(encoding) { return __lxBufToString(this, encoding || 'utf8'); },
      configurable: true,
      writable: true
    });
    return bytes;
  }

  globalThis.btoa = function(binStr) {
    return __lxBytesToBase64(__lxLatin1ToBytes(binStr));
  };
  globalThis.atob = function(b64Str) {
    return __lxBytesToLatin1(__lxBase64ToBytes(b64Str));
  };

  if (typeof globalThis.Buffer === 'undefined') {
    globalThis.Buffer = {
      from: function(input, encoding) { return __lxWrapBytes(__lxToBytes(input, encoding)); },
      alloc: function(size, fill) {
        var u8 = new Uint8Array(Number(size) || 0);
        if (fill !== undefined) u8.fill(Number(fill) & 0xFF);
        return __lxWrapBytes(u8);
      },
      concat: function(list) {
        var total = 0;
        var chunks = [];
        for (var i = 0; i < list.length; i++) {
          var b = __lxToBytes(list[i]);
          chunks.push(b);
          total += b.length;
        }
        var out = new Uint8Array(total);
        var offset = 0;
        for (var j = 0; j < chunks.length; j++) {
          out.set(chunks[j], offset);
          offset += chunks[j].length;
        }
        return __lxWrapBytes(out);
      },
      isBuffer: function(v) { return v instanceof Uint8Array; }
    };
  }

  if (typeof globalThis.URLSearchParams === 'undefined') {
    function URLSearchParams(init) {
      this._entries = [];
      if (!init) return;
      if (typeof init === 'string') {
        var q = init.charAt(0) === '?' ? init.slice(1) : init;
        if (!q) return;
        var parts = q.split('&');
        for (var i = 0; i < parts.length; i++) {
          if (!parts[i]) continue;
          var idx = parts[i].indexOf('=');
          var rawK = idx >= 0 ? parts[i].slice(0, idx) : parts[i];
          var rawV = idx >= 0 ? parts[i].slice(idx + 1) : '';
          this._entries.push([
            decodeURIComponent(rawK.replace(/\+/g, ' ')),
            decodeURIComponent(rawV.replace(/\+/g, ' '))
          ]);
        }
      } else if (init instanceof URLSearchParams) {
        for (var j = 0; j < init._entries.length; j++) {
          this._entries.push([init._entries[j][0], init._entries[j][1]]);
        }
      } else if (Array.isArray(init)) {
        for (var a = 0; a < init.length; a++) {
          if (init[a] && init[a].length >= 2) {
            this._entries.push([String(init[a][0]), String(init[a][1])]);
          }
        }
      } else if (typeof init === 'object') {
        var keys = Object.keys(init);
        for (var k = 0; k < keys.length; k++) {
          this._entries.push([keys[k], String(init[keys[k]])]);
        }
      }
    }
    URLSearchParams.prototype.append = function(k, v) { this._entries.push([String(k), String(v)]); };
    URLSearchParams.prototype.delete = function(k) {
      var key = String(k);
      this._entries = this._entries.filter(function(e) { return e[0] !== key; });
    };
    URLSearchParams.prototype.get = function(k) {
      var key = String(k);
      for (var i = 0; i < this._entries.length; i++) if (this._entries[i][0] === key) return this._entries[i][1];
      return null;
    };
    URLSearchParams.prototype.getAll = function(k) {
      var key = String(k);
      return this._entries.filter(function(e) { return e[0] === key; }).map(function(e) { return e[1]; });
    };
    URLSearchParams.prototype.has = function(k) { return this.get(k) !== null; };
    URLSearchParams.prototype.set = function(k, v) {
      var key = String(k), val = String(v), replaced = false;
      var next = [];
      for (var i = 0; i < this._entries.length; i++) {
        if (this._entries[i][0] === key) {
          if (!replaced) { next.push([key, val]); replaced = true; }
        } else {
          next.push(this._entries[i]);
        }
      }
      if (!replaced) next.push([key, val]);
      this._entries = next;
    };
    URLSearchParams.prototype.forEach = function(cb, thisArg) {
      for (var i = 0; i < this._entries.length; i++) cb.call(thisArg, this._entries[i][1], this._entries[i][0], this);
    };
    URLSearchParams.prototype.entries = function() { return this._entries[Symbol.iterator](); };
    URLSearchParams.prototype.keys = function() { return this._entries.map(function(e) { return e[0]; })[Symbol.iterator](); };
    URLSearchParams.prototype.values = function() { return this._entries.map(function(e) { return e[1]; })[Symbol.iterator](); };
    URLSearchParams.prototype[Symbol.iterator] = URLSearchParams.prototype.entries;
    URLSearchParams.prototype.toString = function() {
      return this._entries.map(function(e) {
        return encodeURIComponent(e[0]).replace(/%20/g, '+') + '=' + encodeURIComponent(e[1]).replace(/%20/g, '+');
      }).join('&');
    };
    globalThis.URLSearchParams = URLSearchParams;
  }

  // --- LX Music v2 runtime state ---
  var __lxEventHandlers = Object.create(null);
  var __lxInited = false;
  var __lxInitData = null;
  var __lxInitResolve = null;
  var __lxInitPromise = new Promise(function(resolve) {
    __lxInitResolve = resolve;
  });

  var EVENT_NAMES = {
    request: 'request',
    inited: 'inited',
    updateAlert: 'updateAlert'
  };

  function __lxNormalizeHeaders(headers) {
    var out = {};
    if (!headers || typeof headers !== 'object') return out;
    var keys = Object.keys(headers);
    for (var i = 0; i < keys.length; i++) {
      var k = keys[i];
      var v = headers[k];
      if (v !== undefined && v !== null) out[k] = v;
    }
    return out;
  }

  function __lxFindHeader(headers, name) {
    var target = name.toLowerCase();
    var keys = Object.keys(headers);
    for (var i = 0; i < keys.length; i++) {
      if (keys[i].toLowerCase() === target) return String(headers[keys[i]]);
    }
    return '';
  }

  function __lxRequest(url, options, callback) {
    var opts = options;
    var cb = callback;
    if (typeof options === 'function') {
      cb = options;
      opts = {};
    }
    opts = opts || {};
    var cancelled = false;
    var headers = __lxNormalizeHeaders(opts.headers);
    var payload = {
      url: String(url || ''),
      method: String(opts.method || 'GET').toUpperCase(),
      headers: headers,
      timeout: Number(opts.timeout) || 15000
    };
    if (opts.follow_max !== undefined) payload.follow_max = Number(opts.follow_max);

    if (opts.form !== undefined && opts.form !== null) {
      payload.bodyType = 'form';
      payload.form = opts.form;
    } else if (opts.formData !== undefined && opts.formData !== null) {
      payload.bodyType = 'formData';
      payload.formData = opts.formData;
    } else if (opts.body !== undefined && opts.body !== null) {
      if (opts.body instanceof Uint8Array || ArrayBuffer.isView(opts.body) || opts.body instanceof ArrayBuffer) {
        payload.bodyType = 'bytes';
        payload.bodyB64 = __lxBytesToBase64(__lxToBytes(opts.body));
      } else if (typeof opts.body === 'object') {
        var ct = __lxFindHeader(headers, 'content-type').toLowerCase();
        if (ct.indexOf('application/x-www-form-urlencoded') >= 0) {
          payload.bodyType = 'form';
          payload.form = opts.body;
        } else {
          payload.bodyType = 'json';
          payload.bodyText = JSON.stringify(opts.body);
        }
      } else {
        payload.bodyType = 'text';
        payload.bodyText = String(opts.body);
      }
    } else {
      payload.bodyType = 'none';
    }

    Promise.resolve(__lxHost.request(JSON.stringify(payload))).then(function(rawResultJson) {
      if (cancelled || typeof cb !== 'function') return;
      var res;
      try {
        res = JSON.parse(rawResultJson);
      } catch (parseErr) {
        cb(parseErr, null, null);
        return;
      }
      if (!res.ok) {
        cb(new Error(res.error || 'Request failed'), null, null);
        return;
      }
      var raw = typeof res.raw === 'string' ? res.raw : '';
      var parsedBody = raw;
      var trimmed = raw.trim();
      if (trimmed.length > 0 && (trimmed[0] === '{' || trimmed[0] === '[')) {
        try { parsedBody = JSON.parse(trimmed); } catch (_) { parsedBody = raw; }
      }
      var resp = {
        statusCode: res.statusCode || 0,
        statusMessage: res.statusMessage || '',
        headers: res.headers || {},
        body: parsedBody,
        raw: raw
      };
      cb(null, resp, parsedBody);
    }, function(err) {
      if (cancelled || typeof cb !== 'function') return;
      cb(err instanceof Error ? err : new Error(String(err)), null, null);
    });

    return function cancel() { cancelled = true; };
  }

  globalThis.lx = {
    env: 'mobile',
    version: '2.0.0',
    currentScriptInfo: JSON.parse(${JSONObject.quote(scriptInfoJson)}),
    EVENT_NAMES: EVENT_NAMES,
    on: function(eventName, handler) {
      if (typeof handler !== 'function') {
        throw new TypeError('Handler for ' + eventName + ' must be a function');
      }
      __lxEventHandlers[String(eventName)] = handler;
    },
    send: function(eventName, data) {
      var ev = String(eventName);
      if (ev === EVENT_NAMES.inited) {
        __lxInited = true;
        __lxInitData = data || {};
        try { __lxHost.onEvent(ev, JSON.stringify(__lxInitData)); } catch (_) {}
        if (__lxInitResolve) {
          var resolveFn = __lxInitResolve;
          __lxInitResolve = null;
          resolveFn(__lxInitData);
        }
        return Promise.resolve();
      }
      try { __lxHost.onEvent(ev, JSON.stringify(data || {})); } catch (_) {}
      return Promise.resolve();
    },
    request: __lxRequest,
    utils: {
      buffer: {
        from: function(input, encoding) {
          return __lxWrapBytes(__lxToBytes(input, encoding));
        },
        bufToString: function(buf, format) {
          return __lxBufToString(buf, format || 'utf8');
        }
      },
      crypto: {
        md5: function(input) {
          if (input instanceof Uint8Array || ArrayBuffer.isView(input) || input instanceof ArrayBuffer || Array.isArray(input)) {
            return __lxHost.md5Base64(__lxBytesToBase64(__lxToBytes(input)));
          }
          return __lxHost.md5(String(input === undefined || input === null ? '' : input));
        },
        randomBytes: function(size) {
          var b64 = __lxHost.randomBytes(String(Number(size) || 0));
          return __lxWrapBytes(__lxBase64ToBytes(b64));
        },
        aesEncrypt: function(buffer, mode, key, iv) {
          var payload = {
            dataB64: __lxBytesToBase64(__lxToBytes(buffer, 'utf8')),
            mode: String(mode || 'aes-128-cbc'),
            keyB64: __lxBytesToBase64(__lxToBytes(key, 'utf8')),
            ivB64: iv === undefined || iv === null ? '' : __lxBytesToBase64(__lxToBytes(iv, 'utf8'))
          };
          var resB64 = __lxHost.aesEncrypt(JSON.stringify(payload));
          return __lxWrapBytes(__lxBase64ToBytes(resB64));
        },
        rsaEncrypt: function(buffer, key) {
          var keyPem = (key instanceof Uint8Array || ArrayBuffer.isView(key)) ? __lxBufToString(key, 'utf8') : String(key || '');
          var payload = {
            dataB64: __lxBytesToBase64(__lxToBytes(buffer, 'utf8')),
            keyPem: keyPem
          };
          var resB64 = __lxHost.rsaEncrypt(JSON.stringify(payload));
          return __lxWrapBytes(__lxBase64ToBytes(resB64));
        }
      },
      zlib: {
        inflate: function(buf) {
          return Promise.resolve().then(function() {
            var resB64 = __lxHost.zlibInflate(__lxBytesToBase64(__lxToBytes(buf, 'utf8')));
            return __lxWrapBytes(__lxBase64ToBytes(resB64));
          });
        },
        deflate: function(buf) {
          return Promise.resolve().then(function() {
            var resB64 = __lxHost.zlibDeflate(__lxBytesToBase64(__lxToBytes(buf, 'utf8')));
            return __lxWrapBytes(__lxBase64ToBytes(resB64));
          });
        }
      }
    }
  };

  globalThis.__lxWaitInit = async function() {
    if (__lxInited) {
      return JSON.stringify({
        ok: true,
        data: __lxInitData || {},
        hasRequestHandler: typeof __lxEventHandlers[EVENT_NAMES.request] === 'function'
      });
    }
    var timeoutId;
    var timeoutPromise = new Promise(function(resolve) {
      timeoutId = setTimeout(function() {
        resolve(null);
      }, $initTimeoutMs);
    });
    var result = await Promise.race([__lxInitPromise, timeoutPromise]);
    clearTimeout(timeoutId);
    if (!__lxInited && result === null) {
      return JSON.stringify({
        ok: false,
        error: 'Script did not emit lx.send(EVENT_NAMES.inited, ...) within ${initTimeoutMs}ms'
      });
    }
    return JSON.stringify({
      ok: true,
      data: __lxInitData || {},
      hasRequestHandler: typeof __lxEventHandlers[EVENT_NAMES.request] === 'function'
    });
  };

  globalThis.__lxInvokeRequest = async function(payloadJson) {
    var handler = __lxEventHandlers[EVENT_NAMES.request];
    if (typeof handler !== 'function') {
      return JSON.stringify({ ok: false, error: 'Script did not register lx.on(EVENT_NAMES.request, ...)' });
    }
    try {
      var payload = JSON.parse(payloadJson);
      var res = await handler(payload);
      var url = '';
      var headers = {};
      if (typeof res === 'string') {
        url = res;
      } else if (res && typeof res === 'object') {
        if (typeof res.url === 'string') url = res.url;
        else if (typeof res.data === 'string') url = res.data;
        if (res.headers && typeof res.headers === 'object') {
          var hKeys = Object.keys(res.headers);
          for (var i = 0; i < hKeys.length; i++) {
            var hk = hKeys[i];
            if (res.headers[hk] !== undefined && res.headers[hk] !== null) {
              headers[hk] = String(res.headers[hk]);
            }
          }
        }
      }
      return JSON.stringify({ ok: true, url: url, headers: headers });
    } catch (err) {
      var msg = (err && err.message) ? String(err.message) : String(err);
      return JSON.stringify({ ok: false, error: msg });
    }
  };
  globalThis.__lxStartWaitInit = function(callId) {
    __lxWaitInit().then(function(resJson) {
      __lxHost.completeCall(callId, resJson);
    }, function(err) {
      var msg = (err && err.message) ? String(err.message) : String(err);
      __lxHost.completeCall(callId, JSON.stringify({ ok: false, error: msg }));
    });
  };

  globalThis.__lxStartInvokeRequest = function(callId, payloadJson) {
    __lxInvokeRequest(payloadJson).then(function(resJson) {
      __lxHost.completeCall(callId, resJson);
    }, function(err) {
      var msg = (err && err.message) ? String(err.message) : String(err);
      __lxHost.completeCall(callId, JSON.stringify({ ok: false, error: msg }));
    });
  };
})();
""".trimIndent()
}

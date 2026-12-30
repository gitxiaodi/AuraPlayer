package btm.m.auraplayer.lx

import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.security.KeyPairGenerator
import java.util.Base64

class LxScriptRuntimeTest {
    private lateinit var server: MockWebServer

    @Before
    fun setUp() {
        server = MockWebServer().apply {
            start(InetAddress.getByName("127.0.0.1"), 0)
        }
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun parseLxScriptMetaExtractsHeaderTagsAndIgnoresBody() {
        val script = """
            /**
             * @name Demo Custom Source
             * @description Generic test script
             * @version 2.1.0
             * @author Tester
             * @homepage https://example.test/demo
             */
            const fake = "@name ShouldNotOverride";
            lx.send(lx.EVENT_NAMES.inited, { status: true, sources: {} });
        """.trimIndent()

        val meta = parseLxScriptMeta("\uFEFF$script")
        assertEquals("Demo Custom Source", meta.name)
        assertEquals("Generic test script", meta.description)
        assertEquals("2.1.0", meta.version)
        assertEquals("Tester", meta.author)
        assertEquals("https://example.test/demo", meta.homepage)
    }

    @Test
    fun runtimeSupportsInitCryptoBufferRequestAndMusicUrlResolution() = runBlocking {
        val capturedRequests = mutableListOf<RecordedRequest>()
        val baseUrl = "http://127.0.0.1:${server.port}"

        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                capturedRequests.add(request)
                val path = request.path.orEmpty()
                return when {
                    path.startsWith("/bootstrap") -> {
                        MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody("""{"ready":true,"token":"tok_abc"}""")
                    }
                    path.startsWith("/resolve") -> {
                        val reqUrl = request.requestUrl!!
                        val source = reqUrl.queryParameter("source").orEmpty()
                        val id = reqUrl.queryParameter("id").orEmpty()
                        val quality = reqUrl.queryParameter("quality").orEmpty()
                        val ext = if (quality.startsWith("flac")) "flac" else "mp3"
                        MockResponse()
                            .setHeader("Content-Type", "application/json")
                            .setBody(
                                JSONObject().apply {
                                    put("url", "$baseUrl/cdn/$source/$id/$quality.$ext")
                                    put("echoMd5", reqUrl.queryParameter("md5"))
                                    put("echoAes", reqUrl.queryParameter("aes"))
                                }.toString(),
                            )
                    }
                    else -> MockResponse().setResponseCode(404)
                }
            }
        }

        val rsaKeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(1024) }.generateKeyPair()
        val rsaPubPem = "-----BEGIN PUBLIC KEY-----\n" +
            Base64.getEncoder().encodeToString(rsaKeyPair.public.encoded) +
            "\n-----END PUBLIC KEY-----"

        val script = """
            /**
             * @name Mock LX v2 Source
             * @description Unit test script
             * @version 1.0.0
             * @author TestSuite
             * @homepage https://example.test
             */
            const { EVENT_NAMES, on, send, request, utils } = globalThis.lx;
            let authToken = '';

            // Verify buffer + crypto + zlib + URLSearchParams utilities
            const md5Val = utils.crypto.md5('hello');
            const utf8Buf = utils.buffer.from('Aura音乐', 'utf8');
            const b64 = utils.buffer.bufToString(utf8Buf, 'base64');
            const roundTrip = utils.buffer.bufToString(utils.buffer.from(b64, 'base64'), 'utf8');
            if (roundTrip !== 'Aura音乐') throw new Error('UTF8 roundtrip failed: ' + roundTrip);

            const hexVal = utils.buffer.bufToString(utils.buffer.from('4142', 'hex'), 'utf8');
            if (hexVal !== 'AB') throw new Error('Hex decode failed: ' + hexVal);

            const rnd = utils.crypto.randomBytes(16);
            if (rnd.length !== 16) throw new Error('randomBytes length mismatch');

            const aesCbc = utils.crypto.aesEncrypt(
              utils.buffer.from('secret-payload', 'utf8'),
              'aes-128-cbc',
              '0123456789abcdef',
              'fedcba9876543210'
            );
            const aesCbcHex = utils.buffer.bufToString(aesCbc, 'hex');
            const aesEcb = utils.crypto.aesEncrypt('secret-payload', 'aes-128-ecb', '0123456789abcdef', '');
            if (aesEcb.length === 0) throw new Error('AES ECB returned empty');

            const rsaOut = utils.crypto.rsaEncrypt('test-rsa', ${JSONObject.quote(rsaPubPem)});
            if (rsaOut.length !== 128) throw new Error('RSA block length expected 128, got ' + rsaOut.length);

            on(EVENT_NAMES.request, async ({ source, action, info }) => {
              if (action !== 'musicUrl') throw new Error('Unsupported action: ' + action);
              const inflated = await utils.zlib.inflate(await utils.zlib.deflate('ping'));
              if (utils.buffer.bufToString(inflated, 'utf8') !== 'ping') {
                throw new Error('zlib roundtrip failed');
              }

              const mi = info.musicInfo;
              const trackId = source === 'kg' ? mi.hash : (source === 'tx' ? mi.songmid : String(mi.id));
              const qs = new URLSearchParams({
                source: source,
                id: trackId,
                quality: info.type,
                md5: md5Val,
                aes: aesCbcHex
              }).toString();

              return await new Promise((resolve, reject) => {
                request('$baseUrl/resolve?' + qs, {
                  method: 'POST',
                  headers: { 'X-Auth-Token': authToken },
                  body: { title: mi.name, singer: mi.singer }
                }, (err, resp, body) => {
                  if (err) return reject(err);
                  if (resp.statusCode !== 200) return reject(new Error('HTTP ' + resp.statusCode));
                  if (source === 'kg') {
                    resolve({ url: body.url, headers: { Referer: 'https://example.test/kg' } });
                  } else {
                    resolve(body.url);
                  }
                });
              });
            });

            // Async initialization via lx.request(url, callback)
            request('$baseUrl/bootstrap', (err, resp, body) => {
              if (err || !body || !body.ready) {
                send(EVENT_NAMES.inited, { status: false, message: 'Bootstrap failed' });
                return;
              }
              authToken = body.token;
              send(EVENT_NAMES.inited, {
                status: true,
                openDevTools: false,
                sources: {
                  wy: { name: 'NetEase', type: 'music', actions: ['musicUrl'], qualitys: ['128k', '320k', 'flac', 'flac24bit'] },
                  tx: { name: 'QQ', type: 'music', actions: ['musicUrl'], qualitys: ['128k', '320k', 'flac'] },
                  kg: { name: 'Kugou', type: 'music', actions: ['musicUrl'], qualitys: ['128k', '320k', 'flac'] }
                }
              });
            });
        """.trimIndent()

        val logs = mutableListOf<String>()
        val runtime = LxScriptRuntime(onLog = { level, msg -> logs.add("$level:$msg") })
        try {
            val initResult = runtime.initialize(script)
            assertTrue("Expected initOk=true, error=${initResult.initError}", initResult.initOk)
            assertEquals("Mock LX v2 Source", initResult.meta.name)
            assertEquals(setOf("wy", "tx", "kg"), initResult.sources.keys)
            assertEquals(listOf("128k", "320k", "flac", "flac24bit"), initResult.sources["wy"]!!.qualitys)

            // Resolve NetEase (wy)
            val wy = runtime.resolveMusicUrl(
                source = "wy",
                lxQuality = "flac24bit",
                meta = LxTrackMeta(source = "wy", songId = 424242L, songmid = "424242", title = "Song WY", artist = "Singer WY"),
            )
            assertEquals("$baseUrl/cdn/wy/424242/flac24bit.flac", wy.url)
            assertTrue(wy.headers.isEmpty())

            // Resolve QQ (tx)
            val tx = runtime.resolveMusicUrl(
                source = "tx",
                lxQuality = "320k",
                meta = LxTrackMeta(source = "tx", songmid = "003QQMID", title = "Song TX", artist = "Singer TX"),
            )
            assertEquals("$baseUrl/cdn/tx/003QQMID/320k.mp3", tx.url)

            // Resolve Kugou (kg) returning { url, headers }
            val hash = "a1b2c3d4e5f60718293a4b5c6d7e8f90"
            val kg = runtime.resolveMusicUrl(
                source = "kg",
                lxQuality = "flac",
                meta = LxTrackMeta(source = "kg", hash = hash, title = "Song KG", artist = "Singer KG"),
            )
            assertEquals("$baseUrl/cdn/kg/$hash/flac.flac", kg.url)
            assertEquals("https://example.test/kg", kg.headers["Referer"])

            // Verify HTTP headers, MD5, and AES parameters sent by the script
            val wyReq = capturedRequests.first { it.path.orEmpty().contains("source=wy") }
            assertEquals("POST", wyReq.method)
            assertEquals("tok_abc", wyReq.getHeader("X-Auth-Token"))
            assertEquals("5d41402abc4b2a76b9719d911017c592", wyReq.requestUrl!!.queryParameter("md5"))
            val expectedAesHex = LxScriptRuntime.aesEncryptBytes(
                "secret-payload".toByteArray(),
                "aes-128-cbc",
                "0123456789abcdef".toByteArray(),
                "fedcba9876543210".toByteArray(),
            ).joinToString("") { "%02x".format(it) }
            assertEquals(expectedAesHex, wyReq.requestUrl!!.queryParameter("aes"))
        } finally {
            runtime.close()
        }
    }

    @Test
    fun runtimeReportsFailedInitAndRejectsInvalidUrls() = runBlocking {
        val failInitScript = """
            globalThis.lx.send(globalThis.lx.EVENT_NAMES.inited, {
              status: false,
              message: 'Custom init failure'
            });
        """.trimIndent()

        LxScriptRuntime().use { runtime ->
            val failed = runtime.initialize(failInitScript)
            assertFalse(failed.initOk)
            assertEquals("Custom init failure", failed.initError)

            val badUrlScript = """
                globalThis.lx.on(globalThis.lx.EVENT_NAMES.request, async () => 'ftp://not-http.example/audio.mp3');
                globalThis.lx.send(globalThis.lx.EVENT_NAMES.inited, {
                  status: true,
                  sources: { wy: { name: 'WY', type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } }
                });
            """.trimIndent()
            val ok = runtime.initialize(badUrlScript)
            assertTrue(ok.initOk)

            try {
                runtime.resolveMusicUrl("wy", "128k", LxTrackMeta(source = "wy", songId = 1L))
                fail("Expected IOException for non-HTTP URL")
            } catch (e: IOException) {
                assertTrue(e.message.orEmpty().contains("LX_INVALID_URL"))
            }
        }
    }

    @Test
    fun runtimeNotifiesUpdateAlertCallbackAndAutoUpdatePolicyWorks() = runBlocking {
        val alerts = mutableListOf<String>()
        val script = """
            globalThis.lx.send(globalThis.lx.EVENT_NAMES.updateAlert, {
              log: 'New source version 2.0 available',
              updateUrl: 'https://example.test/source.js'
            });
            globalThis.lx.send(globalThis.lx.EVENT_NAMES.inited, {
              status: true,
              sources: { wy: { name: 'WY', type: 'music', actions: ['musicUrl'], qualitys: ['128k'] } }
            });
        """.trimIndent()

        LxScriptRuntime(onUpdateAlert = { alerts.add(it) }).use { runtime ->
            val result = runtime.initialize(script)
            assertTrue(result.initOk)
        }

        assertEquals(listOf("New source version 2.0 available"), alerts)

        val now = 1_700_000_000_000L
        assertTrue(
            LxScriptAutoUpdatePolicy.shouldCheck(
                enabled = true,
                autoUpdate = true,
                sourceUrl = "https://example.test/lx.js",
                nowMs = now,
                lastCheckMs = 0L,
            ),
        )
        assertFalse(
            LxScriptAutoUpdatePolicy.shouldCheck(
                enabled = true,
                autoUpdate = true,
                sourceUrl = "https://example.test/lx.js",
                nowMs = now,
                lastCheckMs = now - 60_000L,
            ),
        )
        assertTrue(
            LxScriptAutoUpdatePolicy.shouldCheck(
                enabled = true,
                autoUpdate = true,
                sourceUrl = "https://example.test/lx.js",
                nowMs = now,
                lastCheckMs = now - 60_000L,
                force = true,
            ),
        )
        assertFalse(
            LxScriptAutoUpdatePolicy.shouldCheck(
                enabled = true,
                autoUpdate = true,
                sourceUrl = "",
                nowMs = now,
                lastCheckMs = 0L,
                force = true,
            ),
        )
        assertFalse(LxScriptAutoUpdatePolicy.isContentChanged("\uFEFFline1\r\nline2", "line1\nline2"))
        assertTrue(LxScriptAutoUpdatePolicy.isContentChanged("line1\nline2", "line1\nline3"))
    }
}

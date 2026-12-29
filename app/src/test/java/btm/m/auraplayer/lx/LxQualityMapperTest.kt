package btm.m.auraplayer.lx

import btm.m.auraplayer.data.PROVIDER_QQ
import btm.m.auraplayer.data.Song
import btm.m.auraplayer.playback.StreamQuality
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LxQualityMapperTest {

    @After
    fun tearDown() {
        LxTrackMetaCache.clear()
    }

    @Test
    fun candidateQualitiesBuildsOrderedFallbackChains() {
        assertEquals(
            listOf("128k", "320k"),
            LxQualityMapper.candidateQualities(StreamQuality.STANDARD),
        )
        assertEquals(
            listOf("320k", "128k"),
            LxQualityMapper.candidateQualities(StreamQuality.HIGH),
        )
        assertEquals(
            listOf("flac", "ape", "320k", "128k"),
            LxQualityMapper.candidateQualities(StreamQuality.LOSSLESS),
        )
        assertEquals(
            listOf("flac24bit", "hires", "flac", "320k", "128k"),
            LxQualityMapper.candidateQualities(StreamQuality.HIRES),
        )
        assertEquals(
            listOf("master", "flac24bit", "hires", "flac", "320k", "128k"),
            LxQualityMapper.candidateQualities(StreamQuality.MASTER),
        )
        assertEquals(
            listOf("dolby", "atmos_plus", "atmos", "flac24bit", "hires", "flac", "320k", "128k"),
            LxQualityMapper.candidateQualities(StreamQuality.DOLBY),
        )
    }

    @Test
    fun candidateQualitiesFiltersByDeclaredScriptQualities() {
        val declared = listOf("128k", "320k", "flac")
        assertEquals(
            listOf("flac", "320k", "128k"),
            LxQualityMapper.candidateQualities(StreamQuality.MASTER, declared),
        )
        assertEquals(
            listOf("320k", "128k"),
            LxQualityMapper.candidateQualities("exhigh", declared),
        )
        assertEquals(
            listOf("128k", "320k"),
            LxQualityMapper.candidateQualities(StreamQuality.STANDARD, declared),
        )
    }

    @Test
    fun candidateQualitiesPreservesDeclaredCasingAndFallsBackWhenDisjoint() {
        assertEquals(
            listOf("FLAC", "320K"),
            LxQualityMapper.candidateQualities(StreamQuality.HIRES, listOf("320K", "FLAC")),
        )
        // Disjoint: STANDARD requested on a FLAC-only script should still return a usable quality.
        assertEquals(
            listOf("flac", "flac24bit"),
            LxQualityMapper.candidateQualities(StreamQuality.STANDARD, listOf("flac24bit", "flac")),
        )
    }

    @Test
    fun inferStreamInfoHandlesExtensionsQualityAndPrefixes() {
        val hires = LxQualityMapper.inferStreamInfo(
            url = "https://cdn.example.test/tracks/song.flac?token=abc",
            lxQuality = "flac24bit",
            requestedLevel = StreamQuality.HIRES.level,
        )
        assertEquals("hires", hires.level)
        assertEquals("FLAC", hires.codec)
        assertEquals(24, hires.bits)
        assertEquals(96_000, hires.sampleRate)

        val mp3320 = LxQualityMapper.inferStreamInfo(
            url = "https://cdn.example.test/stream?id=42",
            lxQuality = "320k",
            requestedLevel = StreamQuality.HIGH.level,
        )
        assertEquals("exhigh", mp3320.level)
        assertEquals("MP3", mp3320.codec)
        assertEquals(320_000, mp3320.bitrate)

        val downgradedMp3 = LxQualityMapper.inferStreamInfo(
            url = "https://cdn.example.test/audio/track.mp3",
            lxQuality = "flac",
            requestedLevel = StreamQuality.LOSSLESS.level,
        )
        assertEquals("exhigh", downgradedMp3.level)
        assertEquals("MP3", downgradedMp3.codec)

        val qqPrefix = LxQualityMapper.inferStreamInfo(
            url = "https://cdn.example.test/RS01001abc.flac?vkey=1",
            lxQuality = "flac24bit",
        )
        assertEquals("hires", qqPrefix.level)
        assertEquals("FLAC", qqPrefix.codec)
        assertEquals(24, qqPrefix.bits)
    }

    @Test
    fun fileExtensionPrefersUrlThenStreamCodec() {
        val flacInfo = LxQualityMapper.inferStreamInfo("https://cdn.example.test/play", "flac")
        assertEquals("flac", LxQualityMapper.fileExtensionFor("https://cdn.example.test/play", flacInfo))
        assertEquals("m4a", LxQualityMapper.fileExtensionFor("https://cdn.example.test/song.aac?x=1", flacInfo))
    }

    @Test
    fun trackMetaCacheStoresNeteaseQqKugouAndRespectsCapacity() {
        val wySong = Song(
            id = 123456L,
            title = "Cloud Song",
            artist = "Artist A",
            album = "Album A",
            duration = 215_000L,
            uri = "aura://netease/123456",
            cloud = true,
        )
        val qqSong = Song(
            id = 999L,
            title = "QQ Song",
            artist = "Artist B",
            album = "Album B",
            duration = 198_000L,
            uri = "aura://qqmusic/001AbCdEfGh?src=1",
            cloud = true,
            provider = PROVIDER_QQ,
        )
        val kgHash = "0123456789abcdef0123456789abcdef"
        val kgSong = Song(
            id = 77L,
            title = "Kugou Song",
            artist = "Artist C",
            album = "Album C",
            duration = 240_000L,
            uri = "aura://workshop/kugou?mode=kugou&hash=${kgHash.uppercase()}",
            cloud = false,
            provider = "workshop:kugou",
        )

        LxTrackMetaCache.putSong(wySong)
        LxTrackMetaCache.putSong(qqSong)
        LxTrackMetaCache.putSong(kgSong)

        val wy = LxTrackMetaCache.getNetease(123456L)
        assertNotNull(wy)
        assertEquals("wy", wy!!.source)
        assertEquals("123456", wy.songmid)
        assertEquals("Cloud Song", wy.title)

        val tx = LxTrackMetaCache.getQq("001AbCdEfGh")
        assertNotNull(tx)
        assertEquals("tx", tx!!.source)
        assertEquals("001AbCdEfGh", tx.songmid)

        val kg = LxTrackMetaCache.getKugou(kgHash.uppercase())
        assertNotNull(kg)
        assertEquals("kg", kg!!.source)
        assertEquals(kgHash, kg.hash)

        // Fill beyond 500 entries and verify earliest entry gets evicted.
        LxTrackMetaCache.clear()
        for (i in 1L..520L) {
            LxTrackMetaCache.putSong(
                Song(
                    id = i,
                    title = "Song $i",
                    artist = "Artist",
                    album = "Album",
                    uri = "aura://netease/$i",
                    cloud = true,
                ),
            )
        }
        assertNull(LxTrackMetaCache.getNetease(1L))
        assertNotNull(LxTrackMetaCache.getNetease(520L))
        assertTrue(LxTrackMetaCache.getNetease(520L)!!.title == "Song 520")
    }
}

package btm.m.auraplayer.lx

import btm.m.auraplayer.playback.StreamInfo
import btm.m.auraplayer.playback.StreamQuality

/**
 * Pure-Kotlin mapper between AuraPlayer [StreamQuality] / [StreamInfo] and standard
 * LX Music v2 quality identifiers (`128k`, `320k`, `flac`, `flac24bit`, `hires`,
 * `atmos`, `atmos_plus`, `master`, `dolby`, etc.).
 */
object LxQualityMapper {
    private val QUALITY_RANK = mapOf(
        "128k" to 1,
        "192k" to 2,
        "320k" to 3,
        "ape" to 4,
        "flac" to 5,
        "hires" to 6,
        "flac24bit" to 7,
        "atmos" to 8,
        "atmos_plus" to 9,
        "dolby" to 10,
        "master" to 11,
    )

    fun streamQualityFromLevel(level: String): StreamQuality {
        val normalized = level.trim().lowercase()
        return StreamQuality.entries.firstOrNull { it.level == normalized } ?: StreamQuality.STANDARD
    }

    fun candidateQualities(
        auraLevel: String,
        declaredQualitys: List<String> = emptyList(),
    ): List<String> = candidateQualities(streamQualityFromLevel(auraLevel), declaredQualitys)

    fun candidateQualities(
        quality: StreamQuality,
        declaredQualitys: List<String> = emptyList(),
    ): List<String> {
        val preferred = when (quality) {
            StreamQuality.MASTER -> listOf("master", "flac24bit", "hires", "flac", "320k", "128k")
            StreamQuality.DOLBY -> listOf("dolby", "atmos_plus", "atmos", "flac24bit", "hires", "flac", "320k", "128k")
            StreamQuality.VIVID -> listOf("atmos_plus", "atmos", "master", "flac24bit", "hires", "flac", "320k", "128k")
            StreamQuality.SPATIAL -> listOf("atmos", "atmos_plus", "flac24bit", "hires", "flac", "320k", "128k")
            StreamQuality.SURROUND -> listOf("atmos", "flac24bit", "hires", "flac", "320k", "128k")
            StreamQuality.HIRES -> listOf("flac24bit", "hires", "flac", "320k", "128k")
            StreamQuality.LOSSLESS -> listOf("flac", "ape", "320k", "128k")
            StreamQuality.HIGH -> listOf("320k", "128k")
            StreamQuality.HIGHER -> listOf("320k", "192k", "128k")
            StreamQuality.STANDARD -> listOf("128k", "320k")
        }

        val cleanedDeclared = declaredQualitys
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
        if (cleanedDeclared.isEmpty()) return preferred

        val declaredByLower = cleanedDeclared.associateBy { it.lowercase() }
        val filtered = preferred.mapNotNull { declaredByLower[it] }
        if (filtered.isNotEmpty()) return filtered

        // Script declared qualities outside the requested fallback chain (e.g. FLAC-only script
        // when STANDARD was requested). Return declared qualities ordered conservatively.
        return if (quality.ordinal <= StreamQuality.HIGH.ordinal) {
            cleanedDeclared.sortedBy { QUALITY_RANK[it.lowercase()] ?: Int.MAX_VALUE }
        } else {
            cleanedDeclared.sortedByDescending { QUALITY_RANK[it.lowercase()] ?: 0 }
        }
    }

    fun auraLevelForLxQuality(
        lxQuality: String,
        requestedLevel: String = StreamQuality.STANDARD.level,
    ): String {
        val req = requestedLevel.trim().lowercase().ifBlank { StreamQuality.STANDARD.level }
        return when (lxQuality.trim().lowercase()) {
            "master" -> StreamQuality.MASTER.level
            "dolby" -> StreamQuality.DOLBY.level
            "atmos_plus" -> if (req in setOf("vivid", "dolby", "sky")) req else StreamQuality.VIVID.level
            "atmos" -> if (req in setOf("jyeffect", "sky", "vivid", "dolby")) req else StreamQuality.SPATIAL.level
            "flac24bit", "hires" -> StreamQuality.HIRES.level
            "flac", "ape" -> StreamQuality.LOSSLESS.level
            "320k" -> StreamQuality.HIGH.level
            "192k" -> StreamQuality.HIGHER.level
            "128k" -> StreamQuality.STANDARD.level
            else -> req
        }
    }

    fun inferStreamInfo(
        url: String,
        lxQuality: String,
        requestedLevel: String = StreamQuality.STANDARD.level,
    ): StreamInfo {
        val q = lxQuality.trim().lowercase()
        val pathSegment = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
        val upperFile = pathSegment.uppercase()
        val ext = pathSegment.substringAfterLast('.', "").lowercase()

        val prefixMatch = when {
            upperFile.startsWith("RS01") -> PrefixHint(StreamQuality.HIRES.level, "FLAC", 0, 96_000, 24)
            upperFile.startsWith("AI00") -> PrefixHint(StreamQuality.MASTER.level, "FLAC", 0, 96_000, 24)
            upperFile.startsWith("Q000") -> PrefixHint(StreamQuality.SPATIAL.level, "FLAC", 0, 48_000, 24)
            upperFile.startsWith("Q001") || upperFile.startsWith("Q003") -> PrefixHint(StreamQuality.VIVID.level, "FLAC", 0, 48_000, 24)
            upperFile.startsWith("F000") -> PrefixHint(StreamQuality.LOSSLESS.level, "FLAC", 0, 44_100, 16)
            upperFile.startsWith("A000") -> PrefixHint(StreamQuality.LOSSLESS.level, "APE", 0, 44_100, 16)
            upperFile.startsWith("M800") -> PrefixHint(StreamQuality.HIGH.level, "MP3", 320_000, 44_100, 16)
            upperFile.startsWith("O600") -> PrefixHint(StreamQuality.HIGHER.level, "OGG", 192_000, 44_100, 16)
            upperFile.startsWith("C600") -> PrefixHint(StreamQuality.HIGHER.level, "AAC", 192_000, 44_100, 16)
            upperFile.startsWith("M500") -> PrefixHint(StreamQuality.STANDARD.level, "MP3", 128_000, 44_100, 16)
            upperFile.startsWith("C400") -> PrefixHint(StreamQuality.STANDARD.level, "AAC", 96_000, 44_100, 16)
            upperFile.startsWith("C200") -> PrefixHint(StreamQuality.STANDARD.level, "AAC", 48_000, 44_100, 16)
            else -> null
        }

        if (prefixMatch != null) {
            return StreamInfo(
                level = prefixMatch.level,
                codec = prefixMatch.codec,
                bitrate = prefixMatch.bitrate,
                sampleRate = prefixMatch.sampleRate,
                bits = prefixMatch.bits,
            )
        }

        val urlCodec = when (ext) {
            "flac" -> "FLAC"
            "mp3" -> "MP3"
            "m4a", "aac", "mp4" -> "AAC"
            "ogg", "opus" -> "OGG"
            "wav" -> "WAV"
            "ape" -> "APE"
            else -> ""
        }

        val qualityCodec = when (q) {
            "flac", "flac24bit", "hires", "master", "atmos", "atmos_plus", "dolby" -> "FLAC"
            "ape" -> "APE"
            "128k", "192k", "320k" -> "MP3"
            else -> "MP3"
        }

        val finalCodec = urlCodec.ifBlank { qualityCodec }
        val isLosslessCodec = finalCodec in setOf("FLAC", "WAV", "APE")

        val level = when {
            urlCodec.isNotEmpty() && !isLosslessCodec && q in setOf("flac", "flac24bit", "hires", "master", "ape") ->
                StreamQuality.HIGH.level
            else -> auraLevelForLxQuality(q, requestedLevel)
        }

        val (bitrate, sampleRate, bits) = when {
            q == "128k" -> Triple(128_000, 44_100, 16)
            q == "192k" -> Triple(192_000, 44_100, 16)
            q == "320k" -> Triple(320_000, 44_100, 16)
            !isLosslessCodec -> Triple(320_000, 44_100, 16)
            q in setOf("flac24bit", "hires", "master", "atmos", "atmos_plus", "dolby") -> Triple(0, 96_000, 24)
            q in setOf("flac", "ape") -> Triple(0, 44_100, 16)
            else -> Triple(0, 44_100, 16)
        }

        return StreamInfo(
            level = level,
            codec = finalCodec,
            bitrate = bitrate,
            sampleRate = sampleRate,
            bits = bits,
        )
    }

    fun fileExtensionFor(url: String, streamInfo: StreamInfo): String {
        val ext = url.substringBefore('?').substringBefore('#').substringAfterLast('/')
            .substringAfterLast('.', "").lowercase()
        if (ext in setOf("flac", "mp3", "m4a", "aac", "ogg", "opus", "wav", "ape")) {
            return if (ext == "aac") "m4a" else ext
        }
        return when (streamInfo.codec.uppercase()) {
            "FLAC" -> "flac"
            "AAC" -> "m4a"
            "OGG" -> "ogg"
            "WAV" -> "wav"
            "APE" -> "ape"
            else -> "mp3"
        }
    }

    private data class PrefixHint(
        val level: String,
        val codec: String,
        val bitrate: Int,
        val sampleRate: Int,
        val bits: Int,
    )
}

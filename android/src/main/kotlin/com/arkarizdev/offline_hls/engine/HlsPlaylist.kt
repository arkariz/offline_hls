package com.arkarizdev.offline_hls.engine

import java.net.MalformedURLException
import java.net.URL

class HlsKey(val uri: String, val iv: ByteArray?)

class HlsMap(val uri: String, val offset: Long?, val length: Long?) {
    fun sameAs(o: HlsMap) = uri == o.uri && offset == o.offset && length == o.length
}

/** [offset]/[length] null means the whole file. [key] null means not encrypted. */
class HlsSegment(
    val uri: String,
    val duration: Double,
    val offset: Long?,
    val length: Long?,
    val key: HlsKey?,
    val sequence: Long,
    /** The timestamps start anew here (`EXT-X-DISCONTINUITY` before this segment). */
    val discontinuity: Boolean = false,
) {
    /** The explicit IV, or the media sequence number as a 128-bit big-endian integer. */
    fun iv(): ByteArray {
        key?.iv?.let { return it }
        val out = ByteArray(16)
        var s = sequence
        for (i in 15 downTo 8) {
            out[i] = (s and 0xff).toByte()
            s = s shr 8
        }
        return out
    }
}

sealed interface HlsParsed {
    class Master(val bestUri: String) : HlsParsed

    class Media(val segments: List<HlsSegment>, val map: HlsMap?) : HlsParsed {
        val totalDuration: Double get() = segments.sumOf { it.duration }
    }
}

/** HLS playlist parser; pure, no network. */
object HlsPlaylist {
    fun parse(rawText: String, baseUrl: String): HlsParsed {
        val text = rawText.removePrefix("\uFEFF")
        if (!text.startsWith("#EXTM3U")) throw DownloadException("unexpected_content", "not a playlist")
        val base = try {
            URL(baseUrl)
        } catch (e: MalformedURLException) {
            throw DownloadException("unexpected_content", "bad base url")
        }

        val variants = ArrayList<Pair<Long, String>>()
        val segments = ArrayList<HlsSegment>()
        var map: HlsMap? = null
        var key: HlsKey? = null
        var mediaSeq = 0L
        var endList = false
        var pendingBandwidth: Long? = null
        var pendingDuration: Double? = null
        var pendingRange: Pair<Long, Long?>? = null
        var pendingDiscontinuity = false
        // End of the last sub-range, for BYTERANGE entries that omit the offset.
        var lastRangeUri: String? = null
        var lastRangeEnd = 0L

        for (rawLine in text.lineSequence()) {
            val line = rawLine.trim()
            if (line.isEmpty()) continue
            if (!line.startsWith("#")) {
                val uri = resolve(base, line)
                val bw = pendingBandwidth
                val dur = pendingDuration
                if (bw != null) {
                    variants += bw to uri
                    pendingBandwidth = null
                } else if (dur != null) {
                    var off: Long? = null
                    var len: Long? = null
                    val r = pendingRange
                    if (r != null) {
                        val o = r.second ?: if (lastRangeUri == uri) lastRangeEnd else 0L
                        off = o
                        len = r.first
                        lastRangeUri = uri
                        lastRangeEnd = o + r.first
                    }
                    segments += HlsSegment(uri, dur, off, len, key, mediaSeq + segments.size, pendingDiscontinuity)
                    pendingDiscontinuity = false
                    pendingDuration = null
                    pendingRange = null
                }
                continue
            }
            val colon = line.indexOf(':')
            val tag = if (colon < 0) line else line.substring(0, colon)
            val value = if (colon < 0) "" else line.substring(colon + 1)
            when (tag) {
                "#EXT-X-STREAM-INF" -> pendingBandwidth = parseAttrs(value)["BANDWIDTH"]?.toLongOrNull() ?: 0L
                "#EXTINF" -> pendingDuration = value.substringBefore(',').trim().toDoubleOrNull()
                    ?: throw DownloadException("unexpected_content", "bad EXTINF")
                "#EXT-X-MEDIA-SEQUENCE" -> mediaSeq = value.trim().toLongOrNull() ?: 0L
                "#EXT-X-ENDLIST" -> endList = true
                "#EXT-X-DISCONTINUITY" -> pendingDiscontinuity = true
                "#EXT-X-BYTERANGE" -> pendingRange = parseRange(value)
                "#EXT-X-MAP" -> {
                    // An encrypted init segment is not supported; ignoring the key would corrupt the output silently.
                    if (key != null) throw DownloadException("unsupported_protocol", "encrypted MAP")
                    val a = parseAttrs(value)
                    val uri = a["URI"] ?: throw DownloadException("unexpected_content", "MAP without URI")
                    val r = a["BYTERANGE"]?.let { parseRange(it) }
                    val m = HlsMap(resolve(base, uri), r?.let { it.second ?: 0L }, r?.first)
                    // A second, different init segment (or one after the first segment) is not supported.
                    val prev = map
                    if (prev != null && !prev.sameAs(m)) throw DownloadException("unsupported_protocol", "multiple MAP")
                    if (prev == null && segments.isNotEmpty()) throw DownloadException("unsupported_protocol", "late MAP")
                    map = m
                }
                "#EXT-X-KEY" -> {
                    val a = parseAttrs(value)
                    when (a["METHOD"]?.uppercase()) {
                        "NONE" -> key = null
                        "AES-128" -> {
                            val fmt = a["KEYFORMAT"]
                            if (fmt != null && fmt != "identity") throw DownloadException("unsupported_protocol", "keyformat")
                            val uri = a["URI"] ?: throw DownloadException("unexpected_content", "KEY without URI")
                            key = HlsKey(resolve(base, uri), a["IV"]?.let { parseIv(it) })
                        }
                        else -> throw DownloadException("unsupported_protocol", "key method")
                    }
                }
            }
        }

        if (variants.isNotEmpty() && segments.isEmpty()) {
            // Equal bandwidth: the first one wins.
            return HlsParsed.Master(variants.maxByOrNull { it.first }!!.second)
        }
        if (!endList) throw DownloadException("unsupported_protocol", "no ENDLIST")
        if (segments.isEmpty()) throw DownloadException("unexpected_content", "no segments")
        return HlsParsed.Media(segments, map)
    }

    private fun resolve(base: URL, ref: String): String = try {
        URL(base, ref).toString()
    } catch (e: MalformedURLException) {
        throw DownloadException("unexpected_content", "bad uri")
    }

    /** "len" or "len@off". */
    private fun parseRange(s: String): Pair<Long, Long?> {
        val at = s.contains('@')
        val len = s.substringBefore('@').trim().toLongOrNull()
        val off = if (at) s.substringAfter('@').trim().toLongOrNull() else null
        if (len == null || len <= 0 || (at && (off == null || off < 0))) {
            throw DownloadException("unexpected_content", "bad byterange")
        }
        return len to off
    }

    private fun parseIv(s: String): ByteArray {
        val hex = s.trim().removePrefix("0x").removePrefix("0X")
        if (hex.isEmpty() || hex.length > 32 || !hex.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) {
            throw DownloadException("unexpected_content", "bad IV")
        }
        val padded = hex.padStart(32, '0')
        return ByteArray(16) { padded.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    internal fun parseAttrs(s: String): Map<String, String> {
        val out = HashMap<String, String>()
        var i = 0
        while (i < s.length) {
            val eq = s.indexOf('=', i)
            if (eq < 0) break
            val k = s.substring(i, eq).trim().uppercase()
            val j = eq + 1
            if (j < s.length && s[j] == '"') {
                val end = s.indexOf('"', j + 1).let { if (it < 0) s.length else it }
                out[k] = s.substring(j + 1, end)
                i = end + 2
            } else {
                val end = s.indexOf(',', j).let { if (it < 0) s.length else it }
                out[k] = s.substring(j, end).trim()
                i = end + 1
            }
        }
        return out
    }
}

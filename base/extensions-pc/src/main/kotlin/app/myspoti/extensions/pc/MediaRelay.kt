// @file MediaRelay.kt
// @brief Loopback PatternedBlowfish decrypting media relay with opaque tokens, segment-aligned Range handling, and key wiping.
package app.myspoti.extensions.pc

import app.myspoti.extensions.AudioStream
import app.myspoti.extensions.ExtensionMediaHttp
import app.myspoti.extensions.PatternedBlowfish
import com.sun.net.httpserver.HttpExchange
import okhttp3.Response
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps encrypted extension streams behind opaque loopback tokens and streams decrypted bytes
 * through [ExtensionMediaHttp] (with `SafeNet.SafeDns` connect-time IP checks) and
 * [PatternedBlowfish.open]. Keys never leave this JVM and their byte buffers are zeroed on
 * expiration, eviction, removal, or [close].
 */
class MediaRelay(
    private val http: ExtensionMediaHttp = ExtensionMediaHttp(log = RunnerLog::line),
    private val clock: () -> Long = System::currentTimeMillis,
    private val timeoutMs: Int = 15_000,
) : AutoCloseable {
    companion object {
        const val MAX_ENTRIES = 64
        const val DEFAULT_TTL_MS = 10 * 60_000L
        private const val TOKEN_BYTES = 18
        private const val COPY_BUFFER_BYTES = 16 * 1024
        private val CONTENT_RANGE_REGEX = Regex("""^bytes\s+(\d+)-(\d+)/(\d+|\*)$""", RegexOption.IGNORE_CASE)
        private val UNSATISFIED_RANGE_REGEX = Regex("""^bytes\s+\*/(\d+|\*)$""", RegexOption.IGNORE_CASE)
    }

    internal class MediaEntry(
        val url: String,
        val headers: Map<String, String>,
        val mimeType: String?,
        val codec: String?,
        val expiresAt: Long,
        val createdAt: Long,
        val segmentBytes: Int,
        val every: Int,
        val offset: Int,
        private val keyBytes: ByteArray,
        private val ivBytes: ByteArray,
    ) {
        @Volatile private var wiped = false

        @Synchronized fun copyKey(): Pair<ByteArray, ByteArray>? {
            if (wiped) return null
            return keyBytes.copyOf() to ivBytes.copyOf()
        }

        @Synchronized fun wipe() {
            if (wiped) return
            wiped = true
            keyBytes.fill(0)
            ivBytes.fill(0)
        }

        internal fun isWiped(): Boolean = wiped

        @Synchronized internal fun keyBytesAllZero(): Boolean =
            keyBytes.all { it == 0.toByte() } && ivBytes.all { it == 0.toByte() }

        override fun toString(): String = "MediaEntry(redacted)"
    }

    internal sealed interface ByteRange {
        data class Closed(val start: Long, val end: Long) : ByteRange
        data class Open(val start: Long) : ByteRange
        data class Suffix(val length: Long) : ByteRange
    }

    internal sealed interface RangeParse {
        data object None : RangeParse
        data object Unsatisfiable : RangeParse
        data class Valid(val range: ByteRange) : RangeParse
    }

    private data class UpstreamRange(val start: Long, val end: Long, val total: Long?)

    private val entries = ConcurrentHashMap<String, MediaEntry>()
    private val regLock = Any()
    private val random = SecureRandom()
    @Volatile private var closed = false

    /**
     * Registers a transformed [stream] and returns its opaque URL-safe token.
     * Prunes expired entries and evicts the oldest entry when at [MAX_ENTRIES].
     */
    fun register(stream: AudioStream, expiresAt: Long?): String {
        val spec = requireNotNull(stream.transform) { "media relay requires transform" }.checked()
        val keyBytes = decodeHex(spec.keyHex)
        val ivBytes = decodeHex(spec.ivHex)
        val now = clock()
        val exp = expiresAt?.takeIf { it > now } ?: (now + DEFAULT_TTL_MS)
        val sanitizedHeaders = stream.headers.filterKeys { !it.equals("range", ignoreCase = true) }
        val entry = MediaEntry(
            url = stream.url,
            headers = sanitizedHeaders,
            mimeType = stream.mimeType,
            codec = stream.codec ?: Accept.formatOf(stream),
            expiresAt = exp,
            createdAt = now,
            segmentBytes = spec.segmentBytes,
            every = spec.every,
            offset = spec.offset,
            keyBytes = keyBytes,
            ivBytes = ivBytes,
        )
        synchronized(regLock) {
            if (closed) {
                entry.wipe()
                throw IllegalStateException("media relay is closed")
            }
            pruneExpiredLocked(now)
            while (entries.size >= MAX_ENTRIES) {
                val oldest = entries.entries.minByOrNull { it.value.createdAt } ?: break
                entries.remove(oldest.key)?.wipe()
            }
            var token: String
            do {
                val bytes = ByteArray(TOKEN_BYTES).also(random::nextBytes)
                token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
            } while (entries.containsKey(token))
            entries[token] = entry
            return token
        }
    }

    /** Removes [token] and zeroes its key material if present. */
    fun remove(token: String) {
        entries.remove(token)?.wipe()
    }

    override fun close() {
        synchronized(regLock) {
            closed = true
            entries.keys.toList().forEach { entries.remove(it)?.wipe() }
        }
    }

    /** Returns true if [token] is registered, non-expired, and the relay is open. */
    fun isActive(token: String): Boolean = lookup(token) != null

    internal fun entryCount(): Int = entries.size

    internal fun peekEntry(token: String): MediaEntry? = entries[token]

    internal fun lookup(token: String): MediaEntry? {
        if (closed) return null
        val now = clock()
        val entry = entries[token] ?: return null
        if (now >= entry.expiresAt) {
            if (entries.remove(token, entry)) entry.wipe()
            return null
        }
        return entry
    }

    private fun pruneExpiredLocked(now: Long) {
        entries.entries.toList().forEach { (k, v) ->
            if (now >= v.expiresAt && entries.remove(k, v)) v.wipe()
        }
    }

    /** Serves a `GET` or `HEAD` request for [token] on [ex]. */
    fun serve(ex: HttpExchange, token: String, headOnly: Boolean) {
        val entry = lookup(token)
        if (entry == null) {
            sendError(ex, 404, "not-found", headOnly)
            return
        }
        val parsed = parseRange(ex.requestHeaders.getFirst("Range"))
        try {
            if (headOnly) serveHead(ex, entry, parsed) else serveGet(ex, entry, parsed)
        } catch (_: ExtensionMediaHttp.Refused) {
            if (ex.responseCode == -1) sendError(ex, 502, "upstream-refused", headOnly)
        } catch (e: IOException) {
            if (ex.responseCode == -1) {
                RunnerLog.line("media: upstream io error: ${e.javaClass.simpleName}")
                sendError(ex, 502, "bad-gateway", headOnly)
            }
        }
    }

    private fun serveHead(ex: HttpExchange, entry: MediaEntry, parsed: RangeParse) {
        var total: Long? = null
        var contentType: String? = null
        var needGetProbe = false
        var errorStatus: Int? = null
        http.open(entry.url, method = "HEAD", headers = entry.headers, timeoutMs = timeoutMs).use { opened ->
            val resp = opened.response
            when (resp.code) {
                200 -> {
                    total = parseContentLength(resp)
                    contentType = resolveContentType(resp.header("Content-Type"), entry)
                }
                405, 501 -> needGetProbe = true
                else -> errorStatus = resp.code
            }
        }
        errorStatus?.let { sendStatusOnly(ex, it); return }
        if (needGetProbe) {
            var probe416Total: Long? = null
            var sendProbe416 = false
            http.open(entry.url, method = "GET", headers = entry.headers, fixed = mapOf("Range" to "bytes=0-0"), timeoutMs = timeoutMs).use { probe ->
                val resp = probe.response
                contentType = resolveContentType(resp.header("Content-Type"), entry)
                when (resp.code) {
                    206 -> total = parseContentRange(resp.header("Content-Range"))?.total
                    200 -> total = parseContentLength(resp)
                    416 -> {
                        val t = parseUnsatisfiedTotal(resp.header("Content-Range"))
                        if (t == 0L) total = 0L else { sendProbe416 = true; probe416Total = t }
                    }
                    else -> errorStatus = resp.code
                }
            }
            errorStatus?.let { sendStatusOnly(ex, it); return }
            if (sendProbe416) { send416(ex, probe416Total); return }
        }
        val resolvedContentType = contentType ?: resolveContentType(null, entry)
        val resolvedTotal = total
        if (parsed is RangeParse.None || resolvedTotal == null) {
            ex.responseHeaders.set("Content-Type", resolvedContentType)
            ex.responseHeaders.set("Accept-Ranges", "bytes")
            ex.responseHeaders.set("Cache-Control", "no-store")
            if (resolvedTotal != null) ex.responseHeaders.set("Content-Length", resolvedTotal.toString())
            ex.sendResponseHeaders(200, -1L)
            ex.responseBody.close()
            return
        }
        if (parsed is RangeParse.Unsatisfiable || resolvedTotal == 0L) {
            send416(ex, resolvedTotal)
            return
        }
        val range = (parsed as RangeParse.Valid).range
        val (reqStart, reqEnd) = when (range) {
            is ByteRange.Closed -> {
                if (range.start >= resolvedTotal) { send416(ex, resolvedTotal); return }
                range.start to minOf(range.end, resolvedTotal - 1L)
            }
            is ByteRange.Open -> {
                if (range.start >= resolvedTotal) { send416(ex, resolvedTotal); return }
                range.start to (resolvedTotal - 1L)
            }
            is ByteRange.Suffix -> ((resolvedTotal - range.length).coerceAtLeast(0L)) to (resolvedTotal - 1L)
        }
        val outLen = reqEnd - reqStart + 1L
        ex.responseHeaders.set("Content-Type", resolvedContentType)
        ex.responseHeaders.set("Accept-Ranges", "bytes")
        ex.responseHeaders.set("Cache-Control", "no-store")
        ex.responseHeaders.set("Content-Range", "bytes $reqStart-$reqEnd/$resolvedTotal")
        ex.responseHeaders.set("Content-Length", outLen.toString())
        ex.sendResponseHeaders(206, -1L)
        ex.responseBody.close()
    }

    private fun serveGet(ex: HttpExchange, entry: MediaEntry, parsed: RangeParse) {
        when (parsed) {
            is RangeParse.None -> serveFullGet(ex, entry)
            is RangeParse.Unsatisfiable -> send416(ex, probeTotalLength(entry))
            is RangeParse.Valid -> when (val r = parsed.range) {
                is ByteRange.Closed -> serveRangeGet(ex, entry, r.start, r.end)
                is ByteRange.Open -> serveRangeGet(ex, entry, r.start, null)
                is ByteRange.Suffix -> serveSuffixGet(ex, entry, r.length)
            }
        }
    }

    private fun serveFullGet(ex: HttpExchange, entry: MediaEntry) {
        http.open(entry.url, method = "GET", headers = entry.headers, timeoutMs = timeoutMs).use { opened ->
            val resp = opened.response
            if (resp.code != 200) {
                sendStatusOnly(ex, resp.code)
                return
            }
            val total = parseContentLength(resp)
            val contentType = resolveContentType(resp.header("Content-Type"), entry)
            if (total == 0L) {
                ex.responseHeaders.set("Content-Type", contentType)
                ex.responseHeaders.set("Accept-Ranges", "bytes")
                ex.responseHeaders.set("Cache-Control", "no-store")
                ex.responseHeaders.set("Content-Length", "0")
                ex.sendResponseHeaders(200, -1L)
                ex.responseBody.close()
                return
            }
            val decoded = openDecoder(entry, resp.body.byteStream(), 0L) ?: run {
                sendError(ex, 404, "not-found", false)
                return
            }
            decoded.use { stream ->
                ex.responseHeaders.set("Content-Type", contentType)
                ex.responseHeaders.set("Accept-Ranges", "bytes")
                ex.responseHeaders.set("Cache-Control", "no-store")
                ex.sendResponseHeaders(200, total ?: 0L)
                ex.responseBody.use { out ->
                    if (total != null) copyExact(stream, out, total) else copyAll(stream, out)
                }
            }
        }
    }

    private fun serveSuffixGet(ex: HttpExchange, entry: MediaEntry, suffixLen: Long) {
        var totalFromHead: Long? = null
        var headErrorStatus: Int? = null
        http.open(entry.url, method = "HEAD", headers = entry.headers, timeoutMs = timeoutMs).use { head ->
            val code = head.response.code
            when {
                code == 200 -> totalFromHead = parseContentLength(head.response)
                code != 405 && code != 501 -> headErrorStatus = code
            }
        }
        headErrorStatus?.let { sendStatusOnly(ex, it); return }
        totalFromHead?.let { total ->
            if (total == 0L) { send416(ex, 0L); return }
            val reqStart = (total - suffixLen).coerceAtLeast(0L)
            serveRangeGet(ex, entry, reqStart, null)
            return
        }
        // HEAD was unsupported or omitted Content-Length: probe total with a 1-byte range request.
        var probedTotal: Long? = null
        http.open(entry.url, method = "GET", headers = entry.headers, fixed = mapOf("Range" to "bytes=0-0"), timeoutMs = timeoutMs).use { probe ->
            val resp = probe.response
            val contentType = resolveContentType(resp.header("Content-Type"), entry)
            when (resp.code) {
                206 -> {
                    val cr = parseContentRange(resp.header("Content-Range"))
                    if (cr?.total == null) { sendError(ex, 502, "bad-gateway", false); return }
                    probedTotal = cr.total
                }
                200 -> {
                    val total = parseContentLength(resp)
                    if (total == null) {
                        // Unknown length: RFC 9110 allows serving the full representation as 200 OK.
                        val decoded = openDecoder(entry, resp.body.byteStream(), 0L) ?: run { sendError(ex, 404, "not-found", false); return }
                        decoded.use { stream ->
                            ex.responseHeaders.set("Content-Type", contentType)
                            ex.responseHeaders.set("Accept-Ranges", "bytes")
                            ex.responseHeaders.set("Cache-Control", "no-store")
                            ex.sendResponseHeaders(200, 0L)
                            ex.responseBody.use { out -> copyAll(stream, out) }
                        }
                        return
                    }
                    if (total == 0L) { send416(ex, 0L); return }
                    val reqStart = (total - suffixLen).coerceAtLeast(0L)
                    serveFromUpstream200(ex, entry, resp, contentType, reqStart, total - 1L)
                    return
                }
                416 -> {
                    send416(ex, parseUnsatisfiedTotal(resp.header("Content-Range")))
                    return
                }
                else -> {
                    sendStatusOnly(ex, resp.code)
                    return
                }
            }
        }
        val total = probedTotal ?: return
        if (total == 0L) { send416(ex, 0L); return }
        serveRangeGet(ex, entry, (total - suffixLen).coerceAtLeast(0L), null)
    }

    private fun serveRangeGet(ex: HttpExchange, entry: MediaEntry, reqStart: Long, reqEnd: Long?) {
        val seg = entry.segmentBytes.toLong()
        val alignedStart = (reqStart / seg) * seg
        val upstreamRange = if (reqEnd != null) {
            val endSeg = reqEnd / seg
            val alignedEnd = if (endSeg >= (Long.MAX_VALUE - seg) / seg) Long.MAX_VALUE else (endSeg + 1L) * seg - 1L
            "bytes=$alignedStart-$alignedEnd"
        } else {
            "bytes=$alignedStart-"
        }
        http.open(entry.url, method = "GET", headers = entry.headers, fixed = mapOf("Range" to upstreamRange), timeoutMs = timeoutMs).use { opened ->
            val resp = opened.response
            val contentType = resolveContentType(resp.header("Content-Type"), entry)
            when (resp.code) {
                206 -> {
                    val cr = parseContentRange(resp.header("Content-Range"))
                    if (cr == null) { sendError(ex, 502, "bad-gateway", false); return }
                    if (cr.total != null && reqStart >= cr.total) { send416(ex, cr.total); return }
                    if (cr.start > reqStart || cr.start % seg != 0L) { sendError(ex, 502, "bad-gateway", false); return }
                    val rawEffectiveEnd = when {
                        reqEnd != null && cr.total != null -> minOf(reqEnd, cr.end, cr.total - 1L)
                        reqEnd != null -> minOf(reqEnd, cr.end)
                        cr.total != null -> minOf(cr.end, cr.total - 1L)
                        else -> cr.end
                    }
                    val effectiveEnd = if (cr.total != null && cr.end < cr.total - 1L && (cr.end + 1L) % seg != 0L) {
                        minOf(rawEffectiveEnd, ((cr.end + 1L) / seg) * seg - 1L)
                    } else {
                        rawEffectiveEnd
                    }
                    if (effectiveEnd < reqStart) {
                        sendError(ex, 502, "bad-gateway", false)
                        return
                    }
                    val outLen = effectiveEnd - reqStart + 1L
                    val skip = reqStart - cr.start
                    val decoded = openDecoder(entry, resp.body.byteStream(), cr.start) ?: run { sendError(ex, 404, "not-found", false); return }
                    decoded.use { stream ->
                        if (skipExact(stream, skip) < skip) { sendError(ex, 502, "bad-gateway", false); return }
                        ex.responseHeaders.set("Content-Type", contentType)
                        ex.responseHeaders.set("Accept-Ranges", "bytes")
                        ex.responseHeaders.set("Cache-Control", "no-store")
                        ex.responseHeaders.set("Content-Range", "bytes $reqStart-$effectiveEnd/${cr.total?.toString() ?: "*"}")
                        ex.sendResponseHeaders(206, outLen)
                        ex.responseBody.use { out -> copyExact(stream, out, outLen) }
                    }
                }
                200 -> serveFromUpstream200(ex, entry, resp, contentType, reqStart, reqEnd)
                416 -> send416(ex, parseUnsatisfiedTotal(resp.header("Content-Range")))
                else -> sendStatusOnly(ex, resp.code)
            }
        }
    }

    private fun serveFromUpstream200(
        ex: HttpExchange,
        entry: MediaEntry,
        resp: Response,
        contentType: String,
        reqStart: Long,
        reqEnd: Long?,
    ) {
        val total = parseContentLength(resp)
        val body = resp.body.byteStream()
        if (total != null) {
            if (total == 0L || reqStart >= total) { send416(ex, total); return }
            val effectiveEnd = if (reqEnd != null) minOf(reqEnd, total - 1L) else total - 1L
            val outLen = effectiveEnd - reqStart + 1L
            val decoded = openDecoder(entry, body, 0L) ?: run { sendError(ex, 404, "not-found", false); return }
            decoded.use { stream ->
                if (skipExact(stream, reqStart) < reqStart) { sendError(ex, 502, "bad-gateway", false); return }
                ex.responseHeaders.set("Content-Type", contentType)
                ex.responseHeaders.set("Accept-Ranges", "bytes")
                ex.responseHeaders.set("Cache-Control", "no-store")
                ex.responseHeaders.set("Content-Range", "bytes $reqStart-$effectiveEnd/$total")
                ex.sendResponseHeaders(206, outLen)
                ex.responseBody.use { out -> copyExact(stream, out, outLen) }
            }
            return
        }
        // Unknown upstream length on a 200 OK fallback.
        val decoded = openDecoder(entry, body, 0L) ?: run { sendError(ex, 404, "not-found", false); return }
        decoded.use { stream ->
            if (reqEnd == null) {
                ex.responseHeaders.set("Content-Type", contentType)
                ex.responseHeaders.set("Accept-Ranges", "bytes")
                ex.responseHeaders.set("Cache-Control", "no-store")
                ex.sendResponseHeaders(200, 0L)
                ex.responseBody.use { out -> copyAll(stream, out) }
                return
            }
            val skipped = skipExact(stream, reqStart)
            if (skipped < reqStart) { send416(ex, skipped); return }
            val first = stream.read()
            if (first < 0) { send416(ex, skipped); return }
            val want = reqEnd - reqStart + 1L
            ex.responseHeaders.set("Content-Type", contentType)
            ex.responseHeaders.set("Accept-Ranges", "bytes")
            ex.responseHeaders.set("Cache-Control", "no-store")
            ex.responseHeaders.set("Content-Range", "bytes $reqStart-$reqEnd/*")
            ex.sendResponseHeaders(206, 0L)
            ex.responseBody.use { out ->
                out.write(first)
                if (want > 1L) copyExact(stream, out, want - 1L)
            }
        }
    }

    private fun openDecoder(entry: MediaEntry, upstream: InputStream, position: Long): InputStream? {
        val pair = entry.copyKey() ?: return null
        val (keyCopy, ivCopy) = pair
        return try {
            PatternedBlowfish.open(upstream, keyCopy, ivCopy, entry.segmentBytes, entry.every, entry.offset, position)
        } finally {
            keyCopy.fill(0)
            ivCopy.fill(0)
        }
    }

    private fun probeTotalLength(entry: MediaEntry): Long? = runCatching {
        http.open(entry.url, method = "HEAD", headers = entry.headers, timeoutMs = timeoutMs).use { head ->
            if (head.response.code == 200) parseContentLength(head.response) else null
        }
    }.getOrNull()

    private fun send416(ex: HttpExchange, total: Long?) {
        ex.responseHeaders.set("Cache-Control", "no-store")
        ex.responseHeaders.set("Accept-Ranges", "bytes")
        ex.responseHeaders.set("Content-Range", "bytes */${total?.toString() ?: "*"}")
        ex.sendResponseHeaders(416, -1L)
        ex.responseBody.close()
    }

    private fun sendStatusOnly(ex: HttpExchange, status: Int) {
        ex.responseHeaders.set("Cache-Control", "no-store")
        ex.sendResponseHeaders(status, -1L)
        ex.responseBody.close()
    }

    private fun sendError(ex: HttpExchange, status: Int, key: String, headOnly: Boolean) {
        ex.responseHeaders.set("Cache-Control", "no-store")
        if (headOnly) {
            ex.sendResponseHeaders(status, -1L)
            ex.responseBody.close()
            return
        }
        val bytes = """{"error":"$key"}""".toByteArray(Charsets.UTF_8)
        ex.responseHeaders.set("Content-Type", "application/json; charset=utf-8")
        ex.sendResponseHeaders(status, bytes.size.toLong())
        ex.responseBody.use { it.write(bytes) }
    }

    internal fun parseRange(header: String?): RangeParse {
        val raw = header?.trim()?.takeIf { it.isNotEmpty() } ?: return RangeParse.None
        if (!raw.startsWith("bytes=", ignoreCase = true)) return RangeParse.None
        val spec = raw.substring(6).trim()
        if (spec.isEmpty() || ',' in spec) return RangeParse.None
        val dash = spec.indexOf('-')
        if (dash < 0 || spec.indexOf('-', dash + 1) >= 0) return RangeParse.None
        val left = spec.substring(0, dash).trim()
        val right = spec.substring(dash + 1).trim()
        if (left.isEmpty() && right.isEmpty()) return RangeParse.None
        if (left.isEmpty()) {
            val suffix = right.toLongOrNull() ?: return RangeParse.None
            if (suffix < 0L) return RangeParse.None
            return if (suffix == 0L) RangeParse.Unsatisfiable else RangeParse.Valid(ByteRange.Suffix(suffix))
        }
        val start = left.toLongOrNull() ?: return RangeParse.None
        if (start < 0L) return RangeParse.None
        if (right.isEmpty()) return RangeParse.Valid(ByteRange.Open(start))
        val end = right.toLongOrNull() ?: return RangeParse.None
        if (end < start) return RangeParse.None
        return RangeParse.Valid(ByteRange.Closed(start, end))
    }

    internal fun resolveContentType(upstreamHeader: String?, entry: MediaEntry): String {
        val raw = upstreamHeader?.trim()?.takeIf { it.isNotEmpty() }
        val essence = raw?.substringBefore(';')?.trim()?.lowercase()
        if (raw != null && essence != "application/octet-stream" && essence != "binary/octet-stream") return raw
        val announced = entry.mimeType?.trim()?.takeIf {
            it.isNotEmpty() && !it.substringBefore(';').trim().equals("application/octet-stream", ignoreCase = true)
        }
        if (announced != null) return announced
        return mimeForCodec(entry.codec) ?: "application/octet-stream"
    }

    private fun mimeForCodec(codec: String?): String? {
        val c = codec?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
        return when {
            c == "flac" || c == "fla" -> "audio/flac"
            c == "mp3" || c == "mpeg" || c == "mpga" || c == "mp3float" -> "audio/mpeg"
            c == "opus" || c == "vorbis" || c == "ogg" -> "audio/ogg"
            c == "aac" || c == "he-aac" || c == "aac-lc" || c.startsWith("mp4a") -> "audio/mp4"
            else -> null
        }
    }

    private fun parseContentLength(resp: Response): Long? =
        resp.header("Content-Length")?.trim()?.toLongOrNull()?.takeIf { it >= 0L }

    private fun parseContentRange(header: String?): UpstreamRange? {
        val m = CONTENT_RANGE_REGEX.matchEntire(header?.trim() ?: return null) ?: return null
        val start = m.groupValues[1].toLongOrNull() ?: return null
        val end = m.groupValues[2].toLongOrNull() ?: return null
        if (end < start) return null
        val total = m.groupValues[3].let { if (it == "*") null else it.toLongOrNull() ?: return null }
        return UpstreamRange(start, end, total)
    }

    private fun parseUnsatisfiedTotal(header: String?): Long? {
        val m = UNSATISFIED_RANGE_REGEX.matchEntire(header?.trim() ?: return null) ?: return null
        return m.groupValues[1].let { if (it == "*") null else it.toLongOrNull() }
    }

    private fun skipExact(stream: InputStream, count: Long): Long {
        if (count <= 0L) return 0L
        val buf = ByteArray(minOf(count, 8192L).toInt())
        var skipped = 0L
        try {
            while (skipped < count) {
                val want = minOf(buf.size.toLong(), count - skipped).toInt()
                val n = stream.read(buf, 0, want)
                if (n < 0) break
                skipped += n
            }
        } finally {
            buf.fill(0)
        }
        return skipped
    }

    private fun copyExact(input: InputStream, output: OutputStream, count: Long) {
        val buf = ByteArray(COPY_BUFFER_BYTES)
        var left = count
        try {
            while (left > 0L) {
                val want = minOf(buf.size.toLong(), left).toInt()
                val n = input.read(buf, 0, want)
                if (n < 0) break
                output.write(buf, 0, n)
                left -= n
            }
            output.flush()
        } finally {
            buf.fill(0)
        }
    }

    private fun copyAll(input: InputStream, output: OutputStream) {
        val buf = ByteArray(COPY_BUFFER_BYTES)
        try {
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                output.write(buf, 0, n)
            }
            output.flush()
        } finally {
            buf.fill(0)
        }
    }

    private fun decodeHex(hex: String): ByteArray =
        ByteArray(hex.length / 2) { i -> hex.substring(i * 2, i * 2 + 2).toInt(16).toByte() }
}

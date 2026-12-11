// @file MediaRelayTest.kt
// @brief Unit and loopback HTTP tests for MediaRelay: PatternedBlowfish decryption, Range alignment, HEAD, 416, MIME, eviction, and key wiping.
package app.myspoti.extensions.pc

import app.myspoti.extensions.AudioStream
import app.myspoti.extensions.ExtensionMediaHttp
import app.myspoti.extensions.FileTransform
import com.sun.net.httpserver.HttpServer
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.buffer
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

class MediaRelayTest {
    private val keyHex = "000102030405060708090a0b0c0d0e0f"
    private val ivHex = "0001020304050607"
    private val spec = FileTransform(keyHex, ivHex, segmentBytes = 2048, every = 3, offset = 0)

    private val clockMs = AtomicLong(1_000_000L)
    private val upstreamBytes = AtomicReference(ByteArray(0))
    private val upstreamContentType = AtomicReference<String?>("application/octet-stream")
    private val upstreamIgnoreRange = AtomicBoolean(false)
    private val upstreamHeadUnsupported = AtomicBoolean(false)
    private val upstreamHeadStatus = AtomicInteger(0)
    private val upstreamForcedStatus = AtomicInteger(0)
    private val upstreamRangeEndOverride = AtomicReference<((Long, Long) -> Long)?>(null)
    private val upstreamResponseBodiesClosed = AtomicInteger(0)
    private val seenRequests = CopyOnWriteArrayList<Request>()

    private fun trackingBody(bytes: ByteArray): ResponseBody {
        val delegate = Buffer().write(bytes)
        val tracked = object : ForwardingSource(delegate) {
            private val closed = AtomicBoolean(false)
            override fun close() {
                if (closed.compareAndSet(false, true)) upstreamResponseBodiesClosed.incrementAndGet()
                super.close()
            }
        }
        return object : ResponseBody() {
            override fun contentType() = null
            override fun contentLength(): Long = bytes.size.toLong()
            override fun source(): BufferedSource = tracked.buffer()
        }
    }

    private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    private lateinit var relay: MediaRelay
    private lateinit var server: HttpServer
    private var port = 0

    private val fakeTransport = ExtensionMediaHttp.Transport { req, _ ->
        seenRequests += req
        val forced = upstreamForcedStatus.get()
        if (forced != 0) {
            return@Transport Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(forced)
                .message("Forced")
                .body(ByteArray(0).toResponseBody())
                .build()
        }
        val data = upstreamBytes.get()
        val ct = upstreamContentType.get()
        if (req.method == "HEAD") {
            val headErr = upstreamHeadStatus.get().takeIf { it != 0 } ?: if (upstreamHeadUnsupported.get()) 405 else 0
            if (headErr != 0) {
                return@Transport Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(headErr)
                    .message("Unsupported")
                    .body(ByteArray(0).toResponseBody())
                    .build()
            }
            return@Transport Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .apply {
                    ct?.let { header("Content-Type", it) }
                    header("Content-Length", data.size.toString())
                    header("Accept-Ranges", "bytes")
                }
                .body(ByteArray(0).toResponseBody())
                .build()
        }
        val range = req.header("Range")?.takeUnless { upstreamIgnoreRange.get() }
        if (range == null) {
            return@Transport Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .apply {
                    ct?.let { header("Content-Type", it) }
                    header("Content-Length", data.size.toString())
                    header("Accept-Ranges", "bytes")
                }
                .body(trackingBody(data))
                .build()
        }
        val m = Regex("""^bytes=(\d+)-(\d*)$""").matchEntire(range)
            ?: error("unexpected upstream Range: $range")
        val start = m.groupValues[1].toLong()
        if (start >= data.size) {
            return@Transport Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(416)
                .message("Range Not Satisfiable")
                .header("Content-Range", "bytes */${data.size}")
                .body(ByteArray(0).toResponseBody())
                .build()
        }
        val reqEnd = m.groupValues[2].takeIf { it.isNotEmpty() }?.toLong() ?: (data.size - 1L)
        val defaultEnd = minOf(reqEnd, data.size - 1L)
        val end = upstreamRangeEndOverride.get()?.invoke(start, defaultEnd) ?: defaultEnd
        val slice = data.copyOfRange(start.toInt(), end.toInt() + 1)
        Response.Builder()
            .request(req)
            .protocol(Protocol.HTTP_1_1)
            .code(206)
            .message("Partial Content")
            .apply {
                ct?.let { header("Content-Type", it) }
                header("Content-Range", "bytes $start-$end/${data.size}")
                header("Content-Length", slice.size.toString())
                header("Accept-Ranges", "bytes")
            }
            .body(trackingBody(slice))
            .build()
    }

    @Before fun setUp() {
        relay = MediaRelay(http = ExtensionMediaHttp(fakeTransport), clock = clockMs::get)
        server = HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0)
        server.executor = Executors.newCachedThreadPool()
        server.createContext("/media/") { ex ->
            val token = ex.requestURI.rawPath.removePrefix("/media/")
            relay.serve(ex, token, headOnly = ex.requestMethod.equals("HEAD", ignoreCase = true))
            ex.close()
        }
        server.start()
        port = server.address.port
    }

    @After fun tearDown() {
        server.stop(0)
        relay.close()
    }

    private fun hex(s: String) = ByteArray(s.length / 2) { i -> s.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun encrypt(plain: ByteArray, transform: FileTransform = spec): ByteArray {
        val out = plain.copyOf()
        val cipher = Cipher.getInstance("Blowfish/CBC/NoPadding")
        val key = SecretKeySpec(hex(transform.keyHex), "Blowfish")
        val iv = IvParameterSpec(hex(transform.ivHex))
        var offset = 0
        var index = 0
        while (offset + transform.segmentBytes <= plain.size) {
            if (index % transform.every == transform.offset) {
                cipher.init(Cipher.ENCRYPT_MODE, key, iv)
                cipher.doFinal(plain, offset, transform.segmentBytes).copyInto(out, offset)
            }
            offset += transform.segmentBytes
            index++
        }
        return out
    }

    private fun makePlainPayload(size: Int = 2048 * 8 + 117): ByteArray {
        val bytes = ByteArray(size) { ((it * 31 + 17) and 0xff).toByte() }
        if (size >= 4) {
            "fLaC".toByteArray(Charsets.US_ASCII).copyInto(bytes, 0)
        }
        return bytes
    }

    private fun registerStream(
        url: String = "https://cdn.example.com/track.bin",
        mimeType: String? = null,
        codec: String? = "flac",
        transform: FileTransform = spec,
        expiresAt: Long? = null,
        headers: Map<String, String> = mapOf("X-Source" to "test"),
    ): String = relay.register(
        AudioStream(
            url = url,
            headers = headers,
            mimeType = mimeType,
            durationMs = 120_000L,
            codec = codec,
            transform = transform,
        ),
        expiresAt = expiresAt,
    )

    private fun send(method: String, token: String, range: String? = null): HttpResponse<ByteArray> {
        val b = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/media/$token"))
            .method(method, HttpRequest.BodyPublishers.noBody())
        range?.let { b.header("Range", it) }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofByteArray())
    }

    @Test fun fullDecryptionMatchesExactSha256AndRealFlacFixture() {
        val plain = makePlainPayload()
        upstreamBytes.set(encrypt(plain))
        upstreamContentType.set("application/octet-stream")
        val token = registerStream(mimeType = null, codec = "flac")

        val res = send("GET", token)
        assertEquals(200, res.statusCode())
        assertEquals("audio/flac", res.headers().firstValue("Content-Type").orElse(null))
        assertEquals("bytes", res.headers().firstValue("Accept-Ranges").orElse(null))
        assertEquals("no-store", res.headers().firstValue("Cache-Control").orElse(null))
        assertNotEquals("close", res.headers().firstValue("Connection").orElse("")?.lowercase())
        assertEquals(plain.size.toString(), res.headers().firstValue("Content-Length").orElse(null))
        assertEquals(sha256(plain), sha256(res.body()))
        assertArrayEquals(plain, res.body())

        // Verify against the independent Python-encrypted FLAC fixture from :extensions.
        val encFile = File("../extensions/src/test/resources/blowfish/sine.flac.enc")
        val shaFile = File("../extensions/src/test/resources/blowfish/sine.sha256")
        assertTrue("expected fixture ${encFile.absolutePath}", encFile.isFile && shaFile.isFile)
        upstreamBytes.set(encFile.readBytes())
        val flacToken = registerStream(mimeType = null, codec = "flac")
        val flacRes = send("GET", flacToken)
        assertEquals(200, flacRes.statusCode())
        assertEquals(shaFile.readText().trim(), sha256(flacRes.body()))
        assertEquals("fLaC", String(flacRes.body().copyOfRange(0, 4), Charsets.US_ASCII))
    }

    @Test fun probeBytesZeroToZeroAlignsUpstreamAndReturnsSingleDecryptedByte() {
        val plain = makePlainPayload()
        val encrypted = encrypt(plain)
        assertNotEquals("encrypted byte 0 must differ from plaintext", plain[0], encrypted[0])
        upstreamBytes.set(encrypted)
        val token = registerStream()
        seenRequests.clear()

        val res = send("GET", token, range = "bytes=0-0")
        assertEquals(206, res.statusCode())
        assertEquals("bytes 0-0/${plain.size}", res.headers().firstValue("Content-Range").orElse(null))
        assertEquals("1", res.headers().firstValue("Content-Length").orElse(null))
        assertEquals("audio/flac", res.headers().firstValue("Content-Type").orElse(null))
        assertEquals("no-store", res.headers().firstValue("Cache-Control").orElse(null))
        assertArrayEquals(byteArrayOf(plain[0]), res.body())
        assertEquals("bytes=0-2047", seenRequests.single().header("Range"))
    }

    @Test fun boundaryClosedOpenAndSuffixRangesMatchPlaintextExactly() {
        val plain = makePlainPayload(2048 * 8 + 117)
        val total = plain.size
        val tailStart = 2048 * 8
        upstreamBytes.set(encrypt(plain))
        val token = registerStream()

        // Closed ranges across every encrypted/plain segment boundary and the unencrypted tail.
        val closedCases = listOf(
            0 to 0,
            0 to 1,
            1 to 1,
            10 to 25,
            2047 to 2047,
            2047 to 2048,
            2048 to 2048,
            2048 to 4095,
            6143 to 6143,
            6143 to 6144,
            6144 to 6144,
            6144 to 8191,
            6144 to 8192,
            tailStart to (total - 1),
            (tailStart - 50) to (total + 500),
        )
        for ((start, end) in closedCases) {
            seenRequests.clear()
            val res = send("GET", token, range = "bytes=$start-$end")
            val clampedEnd = minOf(end, total - 1)
            assertEquals("bytes=$start-$end status", 206, res.statusCode())
            assertEquals("bytes $start-$clampedEnd/$total", res.headers().firstValue("Content-Range").orElse(null))
            assertEquals((clampedEnd - start + 1).toString(), res.headers().firstValue("Content-Length").orElse(null))
            assertArrayEquals("bytes=$start-$end body", plain.copyOfRange(start, clampedEnd + 1), res.body())
            if (start == 2047 && end == 2048) assertEquals("bytes=0-4095", seenRequests.single().header("Range"))
            if (start == 6143 && end == 6144) assertEquals("bytes=4096-8191", seenRequests.single().header("Range"))
        }

        // Open ranges: bytes=start-
        for (start in listOf(0, 1, 2047, 2048, 6143, 6144, tailStart, total - 1)) {
            val res = send("GET", token, range = "bytes=$start-")
            assertEquals("open bytes=$start-", 206, res.statusCode())
            assertEquals("bytes $start-${total - 1}/$total", res.headers().firstValue("Content-Range").orElse(null))
            assertEquals((total - start).toString(), res.headers().firstValue("Content-Length").orElse(null))
            assertArrayEquals("open bytes=$start- body", plain.copyOfRange(start, total), res.body())
        }

        // Suffix ranges: bytes=-suffix (both via HEAD and via 405 HEAD -> bytes=0-0 fallback).
        for (headUnsupported in listOf(false, true)) {
            upstreamHeadUnsupported.set(headUnsupported)
            for (suffix in listOf(1, 100, 500, 4500, total + 1000)) {
                val res = send("GET", token, range = "bytes=-$suffix")
                val expectedStart = (total - suffix).coerceAtLeast(0)
                assertEquals("suffix -$suffix (head405=$headUnsupported)", 206, res.statusCode())
                assertEquals("bytes $expectedStart-${total - 1}/$total", res.headers().firstValue("Content-Range").orElse(null))
                assertEquals((total - expectedStart).toString(), res.headers().firstValue("Content-Length").orElse(null))
                assertArrayEquals("suffix -$suffix body", plain.copyOfRange(expectedStart, total), res.body())
            }
        }
    }

    @Test fun upstream200FallbackDecryptsFromZeroAndServesExactRanges() {
        val plain = makePlainPayload(2048 * 8 + 117)
        val total = plain.size
        val tailStart = 2048 * 8
        upstreamBytes.set(encrypt(plain))
        upstreamIgnoreRange.set(true)
        val token = registerStream()

        // Closed ranges on 200-only upstream.
        for ((start, end) in listOf(0 to 0, 2047 to 2048, 6143 to 6144, 6144 to 8191, (tailStart - 10) to (total + 99))) {
            val res = send("GET", token, range = "bytes=$start-$end")
            val clampedEnd = minOf(end, total - 1)
            assertEquals("200-fallback $start-$end", 206, res.statusCode())
            assertEquals("bytes $start-$clampedEnd/$total", res.headers().firstValue("Content-Range").orElse(null))
            assertEquals((clampedEnd - start + 1).toString(), res.headers().firstValue("Content-Length").orElse(null))
            assertArrayEquals(plain.copyOfRange(start, clampedEnd + 1), res.body())
        }

        // Open range on 200-only upstream.
        val openRes = send("GET", token, range = "bytes=6144-")
        assertEquals(206, openRes.statusCode())
        assertEquals("bytes 6144-${total - 1}/$total", openRes.headers().firstValue("Content-Range").orElse(null))
        assertArrayEquals(plain.copyOfRange(6144, total), openRes.body())

        // Suffix range on 200-only upstream (with HEAD unsupported so GET 0-0 yields full 200 directly).
        upstreamHeadUnsupported.set(true)
        val suffixRes = send("GET", token, range = "bytes=-500")
        assertEquals(206, suffixRes.statusCode())
        assertEquals("bytes ${total - 500}-${total - 1}/$total", suffixRes.headers().firstValue("Content-Range").orElse(null))
        assertArrayEquals(plain.copyOfRange(total - 500, total), suffixRes.body())

        // Out-of-bounds range on 200-only upstream -> 416.
        val oob = send("GET", token, range = "bytes=$total-")
        assertEquals(416, oob.statusCode())
        assertEquals("bytes */$total", oob.headers().firstValue("Content-Range").orElse(null))
    }

    @Test fun outOfRangeReturns416WithContentRangeTotal() {
        val plain = makePlainPayload(2048 * 8 + 117)
        val total = plain.size
        upstreamBytes.set(encrypt(plain))
        val token = registerStream()

        // reqStart == total has alignedStart (16384) < total (16501), so upstream returns 206 and relay must return 416.
        for (range in listOf("bytes=$total-", "bytes=$total-${total + 50}", "bytes=${total + 5000}-", "bytes=-0")) {
            val res = send("GET", token, range = range)
            assertEquals("range $range", 416, res.statusCode())
            assertEquals("bytes */$total", res.headers().firstValue("Content-Range").orElse(null))
            assertEquals("no-store", res.headers().firstValue("Cache-Control").orElse(null))
            assertEquals(0, res.body().size)
        }
    }

    @Test fun headRequestReturnsMetadataWithoutBodyAndCorrectsMime() {
        val plain = makePlainPayload()
        val total = plain.size
        upstreamBytes.set(encrypt(plain))
        upstreamContentType.set("application/octet-stream")
        val token = registerStream(mimeType = null, codec = "flac")

        val res = send("HEAD", token)
        assertEquals(200, res.statusCode())
        assertEquals(total.toString(), res.headers().firstValue("Content-Length").orElse(null))
        assertEquals("bytes", res.headers().firstValue("Accept-Ranges").orElse(null))
        assertEquals("audio/flac", res.headers().firstValue("Content-Type").orElse(null))
        assertEquals("no-store", res.headers().firstValue("Cache-Control").orElse(null))
        assertNotEquals("close", res.headers().firstValue("Connection").orElse("")?.lowercase())
        assertEquals(0, res.body().size)

        val headRange = send("HEAD", token, range = "bytes=0-0")
        assertEquals(206, headRange.statusCode())
        assertEquals("bytes 0-0/$total", headRange.headers().firstValue("Content-Range").orElse(null))
        assertEquals("1", headRange.headers().firstValue("Content-Length").orElse(null))
        assertEquals(0, headRange.body().size)

        val head416 = send("HEAD", token, range = "bytes=$total-")
        assertEquals(416, head416.statusCode())
        assertEquals("bytes */$total", head416.headers().firstValue("Content-Range").orElse(null))
        assertEquals(0, head416.body().size)
    }

    @Test fun contentTypeCorrectionCoversOctetStreamEmptyAndAllCodecs() {
        val plain = makePlainPayload(4096)
        upstreamBytes.set(encrypt(plain))

        val cases = listOf(
            Triple("application/octet-stream", "audio/x-flac", "flac") to "audio/x-flac",
            Triple("application/octet-stream", null, "flac") to "audio/flac",
            Triple(null, null, "flac") to "audio/flac",
            Triple("application/octet-stream", null, "mp3") to "audio/mpeg",
            Triple("application/octet-stream", null, "opus") to "audio/ogg",
            Triple("application/octet-stream", null, "vorbis") to "audio/ogg",
            Triple("application/octet-stream", null, "aac") to "audio/mp4",
            Triple("audio/flac", null, "mp3") to "audio/flac",
        )
        for ((input, expected) in cases) {
            upstreamContentType.set(input.first)
            val token = registerStream(mimeType = input.second, codec = input.third)
            val res = send("HEAD", token)
            assertEquals(200, res.statusCode())
            assertEquals("input=$input", expected, res.headers().firstValue("Content-Type").orElse(null))
        }
    }

    @Test fun tokenExpirationCap64EvictionAndKeyBufferZeroing() {
        val plain = makePlainPayload(4096)
        upstreamBytes.set(encrypt(plain))

        // 1) Expiration returns 404 and zeroes key/IV buffers.
        val expToken = registerStream(expiresAt = clockMs.get() + 5_000L)
        val expEntry = relay.peekEntry(expToken)
        assertNotNull(expEntry)
        assertFalse(expEntry!!.isWiped())
        assertFalse(expEntry.keyBytesAllZero())
        assertEquals("MediaEntry(redacted)", expEntry.toString())

        clockMs.addAndGet(5_000L)
        assertEquals(404, send("GET", expToken).statusCode())
        assertTrue(expEntry.isWiped())
        assertTrue(expEntry.keyBytesAllZero())

        // 2) Cap at 64 entries evicts oldest and zeroes evicted key buffers.
        val tokensAndEntries = (1..70).map { i ->
            clockMs.addAndGet(10L)
            val tok = registerStream(url = "https://cdn.example.com/$i.bin", expiresAt = clockMs.get() + 600_000L)
            tok to relay.peekEntry(tok)!!
        }
        assertEquals(MediaRelay.MAX_ENTRIES, relay.entryCount())
        tokensAndEntries.take(6).forEach { (tok, entry) ->
            assertNull(relay.peekEntry(tok))
            assertTrue("evicted entry must be wiped", entry.isWiped())
            assertTrue("evicted key bytes must be zeroed", entry.keyBytesAllZero())
            assertEquals(404, send("GET", tok).statusCode())
        }
        tokensAndEntries.drop(6).forEach { (tok, entry) ->
            assertNotNull(relay.peekEntry(tok))
            assertFalse(entry.isWiped())
        }

        // 3) close() wipes every remaining key buffer.
        relay.close()
        assertEquals(0, relay.entryCount())
        tokensAndEntries.drop(6).forEach { (_, entry) ->
            assertTrue(entry.isWiped())
            assertTrue(entry.keyBytesAllZero())
        }
    }

    @Test fun upstreamErrorPassthroughAndSsrfRefusal() {
        val token = registerStream()
        for (status in listOf(401, 403, 404, 410)) {
            upstreamForcedStatus.set(status)
            val res = send("GET", token)
            assertEquals(status, res.statusCode())
            assertEquals("no-store", res.headers().firstValue("Cache-Control").orElse(null))
        }
        upstreamForcedStatus.set(0)

        // Private host URL is refused by ExtensionMediaHttp without touching transport.
        seenRequests.clear()
        val ssrfToken = registerStream(url = "http://127.0.0.1:8080/private.bin")
        val ssrfRes = send("GET", ssrfToken)
        assertEquals(502, ssrfRes.statusCode())
        assertTrue(seenRequests.isEmpty())
        val bodyText = String(ssrfRes.body(), Charsets.UTF_8)
        assertFalse(bodyText.contains(keyHex))
        assertFalse(bodyText.contains(ivHex))
    }

    @Test fun shortUnaligned206FloorsEndToSegmentBoundaryAndReturns502WhenBelowClientStart() {
        val plain = makePlainPayload(2048 * 8 + 117)
        val total = plain.size
        val encrypted = encrypt(plain)
        upstreamBytes.set(encrypted)
        val token = registerStream()

        // 1) Upstream returns a short unaligned 206 cutting encrypted segment 3 (6144..8191) at 7000.
        // Relay must floor effectiveEnd to 6143 (last complete 2048B segment) and never emit raw ciphertext.
        upstreamRangeEndOverride.set { _, _ -> 7000L }
        val resFromZero = send("GET", token, range = "bytes=0-8000")
        assertEquals(206, resFromZero.statusCode())
        assertEquals("bytes 0-6143/$total", resFromZero.headers().firstValue("Content-Range").orElse(null))
        assertEquals("6144", resFromZero.headers().firstValue("Content-Length").orElse(null))
        assertArrayEquals(plain.copyOfRange(0, 6144), resFromZero.body())

        val resMidStart = send("GET", token, range = "bytes=100-8000")
        assertEquals(206, resMidStart.statusCode())
        assertEquals("bytes 100-6143/$total", resMidStart.headers().firstValue("Content-Range").orElse(null))
        assertEquals("6044", resMidStart.headers().firstValue("Content-Length").orElse(null))
        assertArrayEquals(plain.copyOfRange(100, 6144), resMidStart.body())

        // 2) Client range starts inside the truncated segment (6500..7000): floored end 6143 < 6500 -> 502.
        val resBelowStart = send("GET", token, range = "bytes=6500-7000")
        assertEquals(502, resBelowStart.statusCode())

        // 3) Truncated inside segment 0 (0..1500): floored end -1 < 0 -> 502.
        upstreamRangeEndOverride.set { _, _ -> 1500L }
        val resSeg0Truncated = send("GET", token, range = "bytes=0-100")
        assertEquals(502, resSeg0Truncated.statusCode())
    }

    @Test fun headFallsBackToGetBytesZeroToZeroOn405And501AndClosesUpstreamBody() {
        val plain = makePlainPayload(2048 * 8 + 117)
        val total = plain.size
        upstreamBytes.set(encrypt(plain))
        upstreamContentType.set("application/octet-stream")
        val token = registerStream(mimeType = null, codec = "flac")

        // 1) HEAD 405 -> GET bytes=0-0 returning 206 -> 200 with Content-Length, Content-Type, empty body.
        for (headCode in listOf(405, 501)) {
            upstreamIgnoreRange.set(false)
            upstreamHeadStatus.set(headCode)
            seenRequests.clear()
            upstreamResponseBodiesClosed.set(0)

            val res = send("HEAD", token)
            assertEquals("HEAD fallback for $headCode", 200, res.statusCode())
            assertEquals(total.toString(), res.headers().firstValue("Content-Length").orElse(null))
            assertEquals("audio/flac", res.headers().firstValue("Content-Type").orElse(null))
            assertEquals("bytes", res.headers().firstValue("Accept-Ranges").orElse(null))
            assertEquals("no-store", res.headers().firstValue("Cache-Control").orElse(null))
            assertEquals(0, res.body().size)
            assertEquals(listOf("HEAD", "GET"), seenRequests.map { it.method })
            assertEquals("bytes=0-0", seenRequests[1].header("Range"))
            assertEquals("upstream probe body must be closed", 1, upstreamResponseBodiesClosed.get())
        }

        // 2) HEAD 501 + upstream ignores Range (returns 200 with Content-Length) -> 200 and body closed immediately.
        upstreamHeadStatus.set(501)
        upstreamIgnoreRange.set(true)
        seenRequests.clear()
        upstreamResponseBodiesClosed.set(0)
        val res200Fallback = send("HEAD", token)
        assertEquals(200, res200Fallback.statusCode())
        assertEquals(total.toString(), res200Fallback.headers().firstValue("Content-Length").orElse(null))
        assertEquals("audio/flac", res200Fallback.headers().firstValue("Content-Type").orElse(null))
        assertEquals("bytes", res200Fallback.headers().firstValue("Accept-Ranges").orElse(null))
        assertEquals("no-store", res200Fallback.headers().firstValue("Cache-Control").orElse(null))
        assertEquals(0, res200Fallback.body().size)
        assertEquals(1, upstreamResponseBodiesClosed.get())

        // 3) Ranged HEAD on HEAD-405 upstream returns 206 with exact Content-Range and empty body.
        upstreamHeadStatus.set(405)
        upstreamIgnoreRange.set(false)
        val rangedHead = send("HEAD", token, range = "bytes=0-9")
        assertEquals(206, rangedHead.statusCode())
        assertEquals("bytes 0-9/$total", rangedHead.headers().firstValue("Content-Range").orElse(null))
        assertEquals("10", rangedHead.headers().firstValue("Content-Length").orElse(null))
        assertEquals(0, rangedHead.body().size)
    }
}

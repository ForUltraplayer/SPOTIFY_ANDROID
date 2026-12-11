// @file ApiTest.kt
// @brief The runner's HTTP API end to end on 127.0.0.1, with test extensions and a fake network (packages, indexes, the hosts' searches).
package app.myspoti.extensions.pc

import app.myspoti.extensions.Discovery
import app.myspoti.extensions.ExtensionMediaHttp
import app.myspoti.extensions.ExtensionPackage
import app.myspoti.extensions.FileTransform
import app.myspoti.extensions.GitHub
import app.myspoti.extensions.HttpRequest as ExtHttpRequest
import app.myspoti.extensions.HttpResponse as ExtHttpResponse
import okhttp3.Protocol
import okhttp3.Response as OkResponse
import okhttp3.ResponseBody.Companion.toResponseBody
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class ApiTest {
    @get:Rule val tmp = TemporaryFolder()

    private val token = "test-token-0123456789"
    /**
     * What the fake network serves (package addresses, indexes, the hosts' answers); anything else is
     * a 404, and nothing leaves the machine. A Refresh's throwaway `t=` query is ignored, as a CDN would.
     */
    private val served = ConcurrentHashMap<String, ByteArray>()
    private val sendHandler = AtomicReference<(ExtHttpRequest, String) -> ExtHttpResponse>({ _, _ -> throw IllegalStateException("no network in tests") })
    private val mediaTransport = AtomicReference<ExtensionMediaHttp.Transport>(ExtensionMediaHttp.Transport { _, _ ->
        throw IllegalStateException("no media transport in tests")
    })
    private val mediaClock = AtomicReference<() -> Long>({ System.currentTimeMillis() })
    private val fetcher = Fetcher { url, _, _, _ ->
        val at = url.replace(Regex("[?&]t=\\d+$"), "")
        served[at]?.let { Fetched(200, it, null, url) } ?: Fetched(404, null, null, url)
    }
    private val client = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1).build()
    private lateinit var data: File
    /** Where the fake sign-in window keeps the requests it got, and the command that starts it. */
    private lateinit var windows: File
    private var authCommand: List<String>? = null
    private lateinit var runner: Runner
    private lateinit var mediaRelay: MediaRelay
    private lateinit var api: Api
    private var port = 0

    @Before fun setUp() {
        data = tmp.newFolder("extensions")
        windows = tmp.newFolder("windows")
        val classpath = listOf(FakeAuthWindow::class.java, Unit::class.java)
            .joinToString(File.pathSeparator) { File(it.protectionDomain.codeSource.location.toURI()).path }
        authCommand = listOf(ProcessHandle.current().info().command().get(), "-cp", classpath, FakeAuthWindow::class.java.name, windows.path)
        open()
    }

    @After fun tearDown() {
        api.close()
        runner.close()
    }

    private fun open() {
        runner = Runner(data, "2.3.0", fetcher, send = { r, ua -> sendHandler.get().invoke(r, ua) }, autoUpdate = false, authCommand = authCommand)
        runner.init()
        mediaRelay = MediaRelay(
            http = ExtensionMediaHttp(ExtensionMediaHttp.Transport { req, timeoutMs -> mediaTransport.get().execute(req, timeoutMs) }),
            clock = { mediaClock.get().invoke() },
        )
        api = Api(runner, token, "0.7.11", mediaRelay = mediaRelay)
        port = api.start(0)
    }

    private fun reopen() {
        tearDown()
        open()
    }

    private fun call(method: String, path: String, body: String? = null, key: String? = token): Pair<Int, JsonObject> {
        val b = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
            .method(method, if (body == null) HttpRequest.BodyPublishers.noBody() else HttpRequest.BodyPublishers.ofString(body))
            .header("Content-Type", "application/json")
        key?.let { b.header("X-Hangul-Token", it) }
        val r = client.send(b.build(), HttpResponse.BodyHandlers.ofString())
        return r.statusCode() to Json.parseToJsonElement(r.body()).jsonObject
    }

    private fun ok(method: String, path: String, body: String? = null): JsonObject =
        call(method, path, body).let { (status, json) -> assertEquals("$path: $json", 200, status); json }

    private fun pack(name: String): ByteArray = ExtensionPackage.pack(File(javaClass.getResource("/ext/$name")!!.toURI()))

    /** Previews and confirms the test extension [name] with every action it lists; its id. */
    private fun install(name: String): String {
        served["https://example.test/$name.zip"] = pack(name)
        val preview = ok("POST", "/v1/install/preview", """{"url":"https://example.test/$name.zip"}""")
        val granted = preview["asks"]!!.jsonArray.map { it.jsonObject["key"]!! }
        val done = ok("POST", "/v1/install/confirm", JsonObject(mapOf("pending" to preview["pending"]!!, "granted" to JsonArray(granted))).toString())
        return done["extension"]!!.jsonObject.str("id")
    }

    private fun JsonObject.str(k: String) = this[k]!!.jsonPrimitive.content
    private fun track(id: String, title: String = "Song $id") = """{"id":"$id","title":"$title","artist":"Someone, Other","album":"Album","durationMs":200000}"""
    private fun audio(id: String, extra: String = "") = ok("POST", "/v1/audio", """{"track":${track(id)}$extra}""")
    private fun asked(r: JsonObject) = r["attempt"]!!.jsonObject["asked"]!!.jsonArray.map { it.jsonObject }
    private fun order(vararg ids: String) = ok("POST", "/v1/order", """{"order":[${ids.joinToString { "\"$it\"" }}]}""")

    /** Packs an inline synthetic extension [id] with [manifest] and [script] and installs it via the API. */
    private fun installInline(id: String, name: String, script: String, hosts: List<String> = listOf("api.example.test")): String {
        val dir = tmp.newFolder("inline-$id-${System.nanoTime()}")
        val actions = buildString {
            append("""{"name":"audio.source","why":"Test audio"}""")
            if (hosts.isNotEmpty()) {
                append(""",""")
                append("""{"name":"network","why":"Test HTTP","hosts":[${hosts.joinToString { "\"$it\"" }}]}""")
            }
        }
        File(dir, "manifest.json").writeText(
            """{"id":"$id","name":"$name","version":"1.0.0","versionCode":1,"author":"test","description":"Inline test","actions":[$actions]}""",
        )
        File(dir, "main.js").writeText(script)
        val zip = ExtensionPackage.pack(dir)
        val url = "https://example.test/inline/$id.zip"
        served[url] = zip
        val preview = ok("POST", "/v1/install/preview", """{"url":"$url"}""")
        val granted = preview["asks"]!!.jsonArray.map { it.jsonObject["key"]!! }
        val done = ok("POST", "/v1/install/confirm", JsonObject(mapOf("pending" to preview["pending"]!!, "granted" to JsonArray(granted))).toString())
        return done["extension"]!!.jsonObject.str("id")
    }

    /** Polls `GET /v1/audio/scan/{scanId}` until status leaves `"running"` (up to [timeoutMs]). */
    private fun awaitScan(scanId: String, timeoutMs: Long = 10_000): JsonObject {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            val snap = ok("GET", "/v1/audio/scan/$scanId")
            if (snap.str("status") != "running") return snap
            Thread.sleep(25)
        }
        throw AssertionError("scan $scanId did not settle within $timeoutMs ms")
    }

    /** Waits until [condition] holds (up to [timeoutMs]). */
    private fun waitUntil(timeoutMs: Long = 5_000, condition: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (condition()) return
            Thread.sleep(25)
        }
        throw AssertionError("condition not met within $timeoutMs ms")
    }

    @Test fun aRequestWithoutTheExactTokenIsRefused() {
        assertEquals(401, call("GET", "/v1/health", key = null).first)
        assertEquals(401, call("GET", "/v1/health", key = token + "x").first)
        assertEquals("unauthorized", call("GET", "/v1/extensions", key = "wrong").second.str("error"))
        val health = ok("GET", "/v1/health")
        assertEquals(1, health["protocol"]!!.jsonPrimitive.content.toInt())
        assertEquals("2.3.0", health.str("version"))
        assertEquals(413, call("POST", "/v1/install/preview", """{"url":"${"x".repeat(Api.MAX_BODY)}"}""").first)
        assertEquals(404, call("GET", "/v1/nothing").first)
    }

    @Test fun aPackageIsPreviewedThenInstalledWithEveryActionItLists() {
        served["https://example.test/flac.zip"] = pack("flac")
        val preview = ok("POST", "/v1/install/preview", """{"url":"https://example.test/flac.zip"}""")
        assertEquals("install", preview.str("plan"))
        assertEquals("test.pc.flac", preview["manifest"]!!.jsonObject.str("id"))
        assertTrue(preview["critical"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(listOf("audio.source", "storage", "settings.page"), preview["asks"]!!.jsonArray.map { it.jsonObject.str("key") })
        assertTrue(File(data, "registry.json").let { !it.exists() || "test.pc.flac" !in it.readText() })

        // Installing grants every action it lists: one refused is no install.
        val partial = call("POST", "/v1/install/confirm", """{"pending":"${preview.str("pending")}","granted":["audio.source"]}""")
        assertEquals(400, partial.first)
        assertEquals("not-granted", partial.second.str("error"))
        val done = ok("POST", "/v1/install/confirm", """{"pending":"${preview.str("pending")}","granted":["audio.source","storage","settings.page"]}""")
        val e = done["extension"]!!.jsonObject
        assertTrue(e["enabled"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(e["running"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(File(data, "test.pc.flac/package.zip").isFile)
        // A pending is used once.
        assertEquals(404, call("POST", "/v1/install/confirm", """{"pending":"${preview.str("pending")}","granted":[]}""").first)

        // The shape the PC helper reads to decide whether to start the runner.
        val registry = Json.parseToJsonElement(File(data, "registry.json").readText()).jsonObject["extensions"]!!.jsonArray.single().jsonObject
        assertEquals("test.pc.flac", registry.str("id"))
        assertEquals("FLAC source", registry.str("name"))
        assertEquals(true, registry["enabled"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(listOf("audio-source"), registry["hooks"]!!.jsonArray.map { it.jsonPrimitive.content })

        val again = ok("POST", "/v1/install/preview", """{"url":"https://example.test/flac.zip"}""")
        assertEquals("not-newer", again.str("plan"))
        assertEquals(409, call("POST", "/v1/install/confirm", """{"pending":"${again.str("pending")}","granted":["audio.source","storage","settings.page"]}""").first)
        assertEquals(400, call("POST", "/v1/install/preview", """{"url":"https://example.test/missing.zip"}""").first)
        assertEquals(400, call("POST", "/v1/install/preview", """{"url":"http://example.test/flac.zip"}""").first)

        ok("POST", "/v1/extensions/test.pc.flac/remove")
        assertFalse(File(data, "test.pc.flac").exists())
        assertTrue(Json.parseToJsonElement(File(data, "registry.json").readText()).jsonObject["extensions"]!!.jsonArray.isEmpty())
    }

    @Test fun onOffSettingsAndOrderAreKeptAcrossARestart() {
        val flac = install("flac")
        val none = install("nohave")
        ok("POST", "/v1/extensions/$none/enabled", """{"enabled":false}""")
        assertFalse(Json.parseToJsonElement(File(data, "registry.json").readText()).jsonObject["extensions"]!!.jsonArray
            .first { it.jsonObject.str("id") == none }.jsonObject["enabled"]!!.jsonPrimitive.content.toBoolean())

        ok("POST", "/v1/extensions/$flac/settings", """{"values":{"quality":"cd","loud":true,"token":"s3cret"}}""")
        assertEquals("bad-value", call("POST", "/v1/extensions/$flac/settings", """{"values":{"quality":"lossy"}}""").second.str("error"))
        assertEquals("unknown-setting", call("POST", "/v1/extensions/$flac/settings", """{"values":{"other":1}}""").second.str("error"))
        assertEquals("bad-value", call("POST", "/v1/extensions/$flac/settings", """{"values":{"pair":true}}""").second.str("error"))
        ok("POST", "/v1/extensions/$flac/settings", """{"press":"pair"}""")

        assertEquals(listOf(flac, none, "spotify"), ok("GET", "/v1/order")["order"]!!.jsonArray.map { it.jsonPrimitive.content })
        order("spotify", none)
        assertEquals(listOf("spotify", none, flac), ok("GET", "/v1/order")["order"]!!.jsonArray.map { it.jsonPrimitive.content })

        reopen()
        val list = ok("GET", "/v1/extensions")["extensions"]!!.jsonArray.map { it.jsonObject }.associateBy { it.str("id") }
        assertFalse(list.getValue(none)["enabled"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(list.getValue(flac)["enabled"]!!.jsonPrimitive.content.toBoolean())
        val settings = list.getValue(flac)["settings"]!!.jsonArray.map { it.jsonObject }.associateBy { it.str("key") }
        assertEquals("cd", settings.getValue("quality").str("value"))
        assertEquals("true", settings.getValue("loud")["value"]!!.jsonPrimitive.content)
        // A secret's value is never given back, only that it is set.
        assertFalse("value" in settings.getValue("token"))
        assertTrue(settings.getValue("token")["set"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(listOf("spotify", none, flac), ok("GET", "/v1/order")["order"]!!.jsonArray.map { it.jsonPrimitive.content })
        val perms = list.getValue(flac)["permissions"]!!.jsonArray.map { it.jsonObject }
        assertTrue(perms.first { it.str("key") == "audio.source" }.let { it["critical"]!!.jsonPrimitive.content.toBoolean() && it["granted"]!!.jsonPrimitive.content.toBoolean() })
    }

    @Test fun theSourcesAreAskedInOrderAndWhatThePcCannotPlayIsPassedOver() {
        val none = install("nohave")
        val aac = install("aac")
        val enc = install("transform")
        val flac = install("flac")
        order(none, aac, enc, flac, "spotify")

        val r = audio("track0000000000000000a")
        assertTrue(r["found"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(flac, r.str("extension"))
        assertEquals("FLAC source", r.str("name"))
        val stream = r["stream"]!!.jsonObject
        assertEquals("flac", stream.str("codec"))
        assertEquals("24", stream["bitDepth"]!!.jsonPrimitive.content)
        assertEquals("FLAC · 24-bit · 96 kHz", stream.str("quality"))
        assertEquals("yes", stream["headers"]!!.jsonObject.str("X-Test"))
        assertTrue(stream.str("url").startsWith("https://media.example.com/track0000000000000000a.flac?n=1"))

        val a = asked(r).associateBy { it.str("extension") }
        assertEquals(listOf(none, aac, enc, flac), asked(r).map { it.str("extension") })
        assertEquals("not-found", a.getValue(none).str("outcome"))
        assertEquals("skipped", a.getValue(aac).str("outcome"))
        assertTrue(a.getValue(aac).str("detail"), a.getValue(aac).str("detail").contains("aac is not one of"))
        assertEquals("skipped", a.getValue(enc).str("outcome"))
        assertTrue(a.getValue(enc).str("detail"), a.getValue(enc).str("detail").contains("encrypted (transform)"))
        assertEquals("found", a.getValue(flac).str("outcome"))
        assertEquals(flac, r["attempt"]!!.jsonObject.str("chosen"))
        assertEquals("FLAC · 24-bit · 96 kHz", r["attempt"]!!.jsonObject.str("announced"))
        assertEquals("Quality: hi-res", r["attempt"]!!.jsonObject.str("sourceQuality"))

        // Asked again with AAC accepted: the AAC source above wins.
        val withAac = audio("track0000000000000000b", ""","accept":{"codecs":["flac","aac"],"manifest":false}""")
        assertEquals(aac, withAac.str("extension"))
        assertEquals(flac, asked(withAac).last().str("extension"))
    }

    @Test fun aDashManifestIsTakenOnlyWhenTheRequestAcceptsOne() {
        val dash = install("dash")
        val flac = install("flac")
        order(dash, flac, "spotify")

        // Without `manifest: true` (what the PC asked before it played DASH) the manifest is passed over.
        val plain = audio("track0000000000000000f")
        assertEquals(flac, plain.str("extension"))
        val skipped = asked(plain).first()
        assertEquals(dash, skipped.str("extension"))
        assertEquals("skipped", skipped.str("outcome"))
        assertTrue(skipped.str("detail"), skipped.str("detail").contains("a DASH manifest"))

        val taken = audio("track0000000000000000g", ""","accept":{"codecs":["flac","opus","mp3","vorbis"],"manifest":true}""")
        assertEquals(dash, taken.str("extension"))
        assertEquals("found", asked(taken).first().str("outcome"))
        assertEquals(dash, taken["attempt"]!!.jsonObject.str("chosen"))
        val stream = taken["stream"]!!.jsonObject
        assertEquals("", stream.str("url"))
        assertEquals("flac", stream.str("codec"))
        assertEquals("FLAC · 16-bit · 44.1 kHz", stream.str("quality"))
        // The manifest goes to the helper as the extension gave it (base64): the helper reads its segments.
        val mpd = String(java.util.Base64.getDecoder().decode(stream.str("manifest")))
        assertTrue(mpd, mpd.startsWith("<?xml") && mpd.contains("<SegmentTimeline>"))
    }

    @Test fun spotifysPlaceInTheOrderStopsTheAsking() {
        val none = install("nohave")
        val flac = install("flac")
        order(none, "spotify", flac)
        val r = audio("track0000000000000000c")
        assertFalse(r["found"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("not-found", r.str("reason"))
        assertEquals(listOf(none, flac), asked(r).map { it.str("extension") })
        assertEquals("not-found", asked(r)[0].str("outcome"))
        assertEquals("skipped", asked(r)[1].str("outcome"))
        assertEquals("below Spotify", asked(r)[1].str("skippedReason"))
        assertEquals("Spotify: no extension had it", r["attempt"]!!.jsonObject.str("fallback"))
        // A song none had a moment ago is not asked again (until the sources change).
        val missed = audio("track0000000000000000c")
        assertEquals("missed-lately", missed.str("reason"))
        assertEquals("Spotify: no extension had it under a minute ago, not asked again", missed["attempt"]!!.jsonObject.str("fallback"))
        // "Search again" in the playback details forgets that miss and asks every source anew, without the refused note.
        val refreshed = ok("POST", "/v1/audio/again", """{"track":${track("track0000000000000000c")},"refresh":true}""")
        assertEquals("not-found", refreshed.str("reason"))
        assertEquals(listOf(none, flac), asked(refreshed).map { it.str("extension") })
        assertEquals("not-found", asked(refreshed)[0].str("outcome"))
        assertEquals("below Spotify", asked(refreshed)[1].str("skippedReason"))
        assertFalse(refreshed["attempt"]!!.jsonObject.str("fallback").contains("refused"))

        order("spotify", none, flac)
        val first = audio("track0000000000000000d")
        assertEquals("spotify-first", first.str("reason"))
        assertEquals(listOf(none, flac), asked(first).map { it.str("extension") })
        assertTrue(asked(first).all { it.str("outcome") == "skipped" && it.str("skippedReason") == "below Spotify" })
        assertEquals("Spotify: no source to ask", first["attempt"]!!.jsonObject.str("fallback"))
    }

    @Test fun aSourcePickedInThePlayerLeadsForTheSession() {
        val none = install("nohave")
        val flac = install("flac")
        order(none, "spotify", flac)
        assertEquals(JsonNull, ok("GET", "/v1/session")["source"])

        val picked = ok("POST", "/v1/audio/pick", """{"track":${track("track0000000000000000e")},"source":"$flac"}""")
        assertTrue(picked["found"]!!.jsonPrimitive.content.toBoolean())
        assertEquals(flac, picked.str("extension"))
        assertTrue(asked(picked).single().str("detail").startsWith("picked in the player for this session"))
        val session = ok("GET", "/v1/session")
        assertEquals(flac, session.str("source"))
        assertEquals(listOf(flac, none, "spotify"), session["choices"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertEquals(listOf(none, "spotify", flac), ok("GET", "/v1/order")["order"]!!.jsonArray.map { it.jsonPrimitive.content })

        // The next song asks the picked source first; the saved order is unchanged.
        val next = audio("track0000000000000000f")
        assertEquals(flac, next.str("extension"))
        assertEquals(flac, asked(next).first().str("extension"))

        // Spotify picked: nothing is asked for the next songs.
        val spotify = ok("POST", "/v1/audio/pick", """{"track":${track("track0000000000000000g")},"source":"spotify"}""")
        assertFalse(spotify["found"]!!.jsonPrimitive.content.toBoolean())
        assertEquals("spotify", ok("GET", "/v1/session").str("source"))
        assertEquals("spotify-first", audio("track0000000000000000h").str("reason"))
        assertEquals(404, call("POST", "/v1/audio/pick", """{"track":${track("track0000000000000000h")},"source":"nobody"}""").first)

        // Back to the saved order: the next song asks [none] first again.
        assertEquals(JsonNull, ok("POST", "/v1/session", """{"source":null}""")["source"])
        assertEquals(none, asked(audio("track0000000000000000j")).first().str("extension"))
        assertEquals(400, call("POST", "/v1/session", """{"source":"$flac"}""").first)
    }

    @Test fun anAnswerAskedAheadIsPlayedAsGivenAndAskedAgainWhenItsAddressIsRefused() {
        val flac = install("flac")
        val ahead = audio("track0000000000000000i", ""","ahead":true""")
        assertTrue(ahead["attempt"]!!.jsonObject["ahead"]!!.jsonPrimitive.content.toBoolean())
        assertTrue(ahead["stream"]!!.jsonObject.str("url").endsWith("n=1&ahead=true"))

        // When the song starts: the answer asked ahead, not a second ask.
        val now = audio("track0000000000000000i")
        assertEquals(ahead["attempt"]!!.jsonObject["id"]!!.jsonPrimitive.long, now["attempt"]!!.jsonObject["id"]!!.jsonPrimitive.long)
        assertEquals(ahead["stream"]!!.jsonObject.str("url"), now["stream"]!!.jsonObject.str("url"))

        val first = now["attempt"]!!.jsonObject["id"]!!.jsonPrimitive.long
        val again = ok("POST", "/v1/audio/again", """{"track":${track("track0000000000000000i")}}""")
        assertEquals(flac, again.str("extension"))
        assertTrue(again["stream"]!!.jsonObject.str("url").contains("n=2&ahead=false"))
        assertNotEquals(first, again["attempt"]!!.jsonObject["id"]!!.jsonPrimitive.long)
        assertEquals("asked the extensions again: its address was refused (expired or gone)",
            runner.attempts.last().first { it.id == first }.fallback)
    }

    @Test fun whatThePlayerDidIsNotedOnTheLatestAttempt() {
        install("flac")
        val r = audio("track0000000000000000j")
        val noted = ok("POST", "/v1/attempts/note", """{"trackId":"track0000000000000000j","open":{"ok":true,"ms":120,"httpStatus":206,"url":"https://media.example.com/a.flac?token=secret"},"detected":"audio/flac · 96 kHz · 2 ch"}""")
        val latest = ok("GET", "/v1/attempts/latest?track=track0000000000000000j")["attempt"]!!.jsonObject
        assertEquals(noted["attempt"], latest)
        assertEquals(r["attempt"]!!.jsonObject.str("id"), latest.str("id"))
        val open = latest["open"]!!.jsonObject
        assertEquals("206", open["httpStatus"]!!.jsonPrimitive.content)
        // The address is kept without its query: it may carry a token.
        assertEquals("https://media.example.com/a.flac", open.str("url"))
        assertEquals("audio/flac · 96 kHz · 2 ch", latest.str("detected"))

        ok("POST", "/v1/attempts/note", """{"trackId":"track0000000000000000j","error":"MEDIA_ERR_DECODE","fallback":"Spotify"}""")
        val after = ok("GET", "/v1/attempts/latest?track=track0000000000000000j")["attempt"]!!.jsonObject
        assertEquals("MEDIA_ERR_DECODE", after.str("error"))
        assertEquals("206", after["open"]!!.jsonObject["httpStatus"]!!.jsonPrimitive.content)
        assertEquals(JsonNull, ok("GET", "/v1/attempts/latest?track=nothingasked")["attempt"])
        assertEquals(400, call("GET", "/v1/attempts/latest").first)
        assertTrue((latest["asked"] as JsonArray).isNotEmpty())
        assertEquals(JsonPrimitive("track0000000000000000j"), latest["track"])
    }

    // ── Sign-in pages ──

    /** What the test extension kept under [key] in its storage, once it is there (waits up to 20 s). */
    private fun stored(id: String, key: String, until: (JsonObject) -> Boolean = { key in it }): JsonObject {
        val file = File(data, "$id/storage.json")
        val end = System.currentTimeMillis() + 20_000
        while (System.currentTimeMillis() < end) {
            val values = runCatching { Json.parseToJsonElement(file.readText()).jsonObject }.getOrNull()
            val parsed = values?.let { v -> JsonObject(v.mapValues { Json.parseToJsonElement(it.value.jsonPrimitive.content) }) }
            if (parsed != null && until(parsed)) return parsed
            Thread.sleep(50)
        }
        throw AssertionError("$key never came in $id's storage: ${runCatching { file.readText() }.getOrNull()}")
    }

    private fun results(id: String, count: Int) = stored(id, "results") { (it["results"] as? JsonArray)?.size == count }["results"]!!.jsonArray.map { it.jsonObject }

    private fun press(id: String, key: String) = ok("POST", "/v1/extensions/$id/settings", """{"press":"$key"}""")

    @Test fun aSignInPageGivesBackOnlyTheAddressThatReachedTheCallback() {
        val id = install("auth")
        press(id, "reach")
        val done = results(id, 1).single()
        assertEquals(stored(id, "opened").str("opened"), done.str("id"))
        assertEquals("testauth://done?code=s3cret-code&state=x", done.str("url"))
        assertFalse("error" in done)

        // The window got the page, its callback, and the extension's own cookie folder; hidden, as asked.
        val request = Json.parseToJsonElement(File(windows, "reach.json").readText()).jsonObject
        assertEquals("https://login.example.test/reach", request.str("url"))
        assertEquals("testauth://done", request.str("callback"))
        assertEquals("true", request["hidden"]!!.jsonPrimitive.content)
        assertEquals(File(data, "$id/webview").absolutePath, request.str("profile"))
        assertTrue(File(request.str("profile")).isDirectory)
        assertEquals("Sign-in test", request.str("name"))
        assertEquals(listOf("8000", "180000"), listOf("hiddenMs", "timeoutMs").map { request[it]!!.jsonPrimitive.content })

        // The log says where the page was and how it ended, never what the address carried.
        val log = runner.logLines(id)
        assertTrue(log.toString(), log.any { it.endsWith("sign-in ${done.str("id")} opened on login.example.test (hidden)") })
        assertTrue(log.toString(), log.any { it.endsWith("sign-in ${done.str("id")}: reached the callback") })
        assertTrue(log.none { "s3cret" in it })
        assertFalse("s3cret" in File(data, "$id/log.txt").readText())

        press(id, "visible")
        assertTrue(results(id, 2).last().str("url").startsWith("testauth://done?"))
        assertEquals("false", Json.parseToJsonElement(File(windows, "visible.json").readText()).jsonObject["hidden"]!!.jsonPrimitive.content)
    }

    @Test fun aWindowThatCannotSignInEndsWithAnError() {
        val id = install("auth")
        press(id, "error")
        assertEquals("webview2-missing", results(id, 1).last().str("error"))
        // An address that is not the callback is never handed over.
        press(id, "wrong")
        assertEquals("helper-failed", results(id, 2).last().let { assertFalse("url" in it); it.str("error") })
        press(id, "crash")
        assertEquals("helper-failed", results(id, 3).last().str("error"))
        assertTrue(runner.logLines(id).any { it.endsWith(": webview2-missing") })
        assertTrue(runner.logLines(id).none { "s3cret" in it })
    }

    @Test fun oneSignInPageAtATimeItGoesWithItsExtensionAndItEndsInTime() {
        val id = install("auth")
        press(id, "hang")
        val first = stored(id, "opened").str("opened")
        val pidFile = File(windows, "hang.pid")
        while (!pidFile.isFile || pidFile.length() == 0L) Thread.sleep(50)
        val pid = pidFile.readText().toLong()
        press(id, "reach")
        assertTrue(stored(id, "refused").str("refused").contains("a sign-in page is already open"))

        // Turned off: the window is closed and nothing comes back.
        ok("POST", "/v1/extensions/$id/enabled", """{"enabled":false}""")
        val end = System.currentTimeMillis() + 10_000
        while (ProcessHandle.of(pid).map { it.isAlive }.orElse(false) && System.currentTimeMillis() < end) Thread.sleep(50)
        assertFalse(ProcessHandle.of(pid).map { it.isAlive }.orElse(false))
        ok("POST", "/v1/extensions/$id/enabled", """{"enabled":true}""")
        Thread.sleep(300)
        assertTrue((Json.parseToJsonElement(File(data, "$id/storage.json").readText()).jsonObject["results"]) == null)

        // A window that never answers is ended once its time is up.
        runner.authHelperMs = 1_500
        press(id, "hang")
        val timedOut = results(id, 1).single()
        assertEquals("timeout", timedOut.str("error"))
        assertNotEquals(first, timedOut.str("id"))
    }

    /**
     * The real window (the PC's webview-auth.ps1 with its WebView2 parts beside it, as installed), only when
     * HANGUL_EXT_AUTH_REAL names it: a hidden page that starts on its callback ends at once, offline, without being shown.
     */
    @Test fun theRealWindowAnswersThroughTheRunner() {
        val script = System.getenv("HANGUL_EXT_AUTH_REAL")?.let(::File)?.takeIf { it.isFile }
        org.junit.Assume.assumeTrue("HANGUL_EXT_AUTH_REAL is not set", script != null)
        authCommand = listOf(File(System.getenv("SystemRoot"), "System32\\WindowsPowerShell\\v1.0\\powershell.exe").path,
            "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass", "-STA", "-File", script!!.path)
        reopen()
        val id = install("auth")
        press(id, "self")
        val done = results(id, 1).single()
        assertEquals("https://login.example.test/self?code=s3cret-code", done.str("url"))
        assertTrue(File(data, "$id/webview/EBWebView").isDirectory)
        assertTrue(runner.logLines(id).none { "s3cret" in it })
    }

    @Test fun withoutTheSignInWindowAuthOpenSaysSo() {
        authCommand = null
        reopen()
        val id = install("auth")
        press(id, "reach")
        assertTrue(stored(id, "refused").str("refused").contains("the sign-in window is not installed on this PC"))
    }

    // ── The store ──

    private val official = ExtensionStore.OFFICIAL_REPO
    private val mine = "https://example.test/index.json"

    private fun entry(id: String, name: String, version: String, versionCode: Int, url: String, sha256: String, extra: String = "") =
        """{"id":"$id","name":"$name","version":"$version","versionCode":$versionCode,"author":"test","description":"Listed $name","url":"$url","sha256":"$sha256"$extra}"""

    private fun index(name: String, vararg entries: String) = """{"format":1,"name":"$name","extensions":[${entries.joinToString(",")}]}""".toByteArray()

    private fun found(repo: String, pushed: String) =
        """{"full_name":"$repo","owner":{"login":"${repo.substringBefore('/')}","id":7},"id":70,"html_url":"https://github.com/$repo","default_branch":"main","pushed_at":"$pushed","archived":false}"""

    private fun topicManifest(id: String) =
        """{"id":"$id","name":"Topic $id","version":"1.0.0","versionCode":1,"author":"someone","description":"Found by its topic","actions":[{"name":"audio.source","why":"Test"}]}"""

    /** The code hosts' searches: five repositories with the topic on GitHub (one without a manifest), none elsewhere; their ratings issues. */
    private fun serveCommunity() {
        val day = Instant.now().minusSeconds(86_400).toString()
        val days = Instant.now().minusSeconds(3 * 86_400).toString()
        served[Discovery.SEARCH_URL] = """{"items":[${listOf(found("alice/good", days), found("bob/low", day), found("carol/old", "2020-01-01T00:00:00Z"),
            found("dave/blocked", day), found("fay/flagged", days), found("erin/broken", day)).joinToString(",")}]}""".toByteArray()
        served[Discovery.GITLAB_SEARCH_URL] = "[]".toByteArray()
        served[Discovery.CODEBERG_SEARCH_URL] = """{"data":[]}""".toByteArray()
        listOf("alice/good", "bob/low", "carol/old", "dave/blocked", "fay/flagged").forEach { repo ->
            served["https://raw.githubusercontent.com/$repo/main/manifest.json"] = topicManifest("test.store." + repo.substringAfter('/')).toByteArray()
        }
        // Only an issue opened by the repository's owner counts: mallory's 100 👍 on bob/low do not.
        served[Discovery.RATINGS_URL] = """{"items":[
            {"number":3,"user":{"login":"alice","id":1},"repository_url":"https://api.github.com/repos/alice/good","reactions":{"+1":20,"-1":0}},
            {"number":4,"user":{"login":"mallory","id":2},"repository_url":"https://api.github.com/repos/bob/low","reactions":{"+1":100,"-1":0}},
            {"number":5,"user":{"login":"bob","id":3},"repository_url":"https://api.github.com/repos/bob/low","reactions":{"+1":1,"-1":15}}]}""".toByteArray()
        served[GitHub.BLOCKED_URL] = """{"blocked":[{"id":"test.store.blocked","reason":"malware"}],"flagged":[{"id":"test.store.flagged","reason":"reported"}]}""".toByteArray()
    }

    private fun community(store: JsonObject) = store["community"]!!.jsonObject["extensions"]!!.jsonArray.map { it.jsonObject }
    private fun repos(store: JsonObject) = store["repos"]!!.jsonArray.map { it.jsonObject }
    private fun JsonObject.opt(k: String) = (this[k] as? JsonPrimitive)?.takeIf { it !is JsonNull }?.content

    @Test fun theStoreListsTheOfficialIndexTheUsersRepositoriesAndTheTopicSearchByMyspotisRules() {
        serveCommunity()
        val none = install("nohave")
        // The official repository is left out until it lists an extension.
        assertTrue(repos(ok("GET", "/v1/store")).isEmpty())
        served[official] = index("Myspoti", entry("test.pc.flac", "FLAC source", "1.0.0", 1, "packages/flac.zip", ExtensionPackage.sha256(pack("flac")),
            ""","icon_url":"icons/flac.png","updated_at":"2026-10-23","tags":["hi-res"]"""))
        val first = ok("GET", "/v1/store")
        val shown = repos(first).single()
        assertEquals(official, shown.str("url"))
        assertEquals("Myspoti", shown.str("name"))
        assertTrue(shown["official"]!!.jsonPrimitive.content.toBoolean())
        val flac = shown["extensions"]!!.jsonArray.single().jsonObject
        assertEquals("install", flac.str("action"))
        assertEquals("https://raw.githubusercontent.com/kota-zo/myspoti-extensions/main/icons/flac.png", flac.str("icon"))
        // The index entry has no actions listed: the risk is shown from what the index says, before anything is downloaded.
        assertTrue(flac["asks"]!!.jsonArray.isEmpty())
        assertEquals(listOf("hi-res"), flac["tags"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertFalse(flac["rated"]!!.jsonPrimitive.content.toBoolean())

        // The community: by score, then the most recently updated; the stale and low-rated hidden behind "Show all"; erin/broken has no manifest.
        val c = community(first)
        assertEquals(listOf("good", "blocked", "flagged", "old", "low").map { "test.store.$it" }, c.map { it.str("id") })
        assertEquals(listOf(null, null, null, "stale", "low-score"), c.map { it.opt("hidden") })
        assertEquals(2, first["community"]!!.jsonObject.str("hidden").toInt())
        val good = c.first().jsonObject["rating"]!!.jsonObject
        assertEquals(listOf("20", "0", "20", "4.8"), listOf("up", "down", "votes", "stars").map { good.str(it) })
        assertEquals("15", c.last()["rating"]!!.jsonObject.str("down"))
        assertEquals("alice/good", c.first().str("repo"))
        assertEquals("alice", c.first().str("owner"))
        assertEquals(Discovery.SOURCE, c.first().str("index"))
        assertEquals("https://github.com/alice/good", c.first().str("homepage"))
        assertEquals("https://github.com/alice/good", c.first().str("repoPage"))
        assertFalse(c.first()["needsApi"]!!.jsonPrimitive.content.toBoolean())

        // The user's repository: kept in registry.json; an update for what is installed is told.
        assertEquals(400, call("POST", "/v1/store/repos", """{"add":"http://example.test/index.json"}""").first)
        served[mine] = index("Mine", entry(none, "No songs", "1.1.0", 2, "nohave.zip", "0".repeat(64)))
        assertEquals(listOf(mine), ok("POST", "/v1/store/repos", """{"add":"$mine"}""")["repositories"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue(mine in File(data, "registry.json").readText())
        val withMine = repos(ok("GET", "/v1/store"))
        assertEquals(listOf(official, mine), withMine.map { it.str("url") })
        assertFalse(withMine[1]["official"]!!.jsonPrimitive.content.toBoolean())
        val update = withMine[1]["extensions"]!!.jsonArray.single().jsonObject
        assertEquals("update", update.str("action"))
        assertEquals("1.0.0", update.str("installedVersion"))

        // Refresh re-reads the kill switch: the blocked and the flagged are hidden too.
        val fresh = ok("GET", "/v1/store?force=1")
        assertEquals(listOf(null, "blocked", "flagged", "stale", "low-score"), community(fresh).map { it.opt("hidden") })
        assertEquals(4, fresh["community"]!!.jsonObject.str("hidden").toInt())

        ok("POST", "/v1/store/repos", """{"remove":"$mine"}""")
        assertEquals(listOf(official), repos(ok("GET", "/v1/store")).map { it.str("url") })

        // The searches and manifests are kept 6 hours on disk: a new run lists the community without asking the hosts again.
        reopen()
        served.remove(Discovery.SEARCH_URL)
        assertEquals(5, community(ok("GET", "/v1/store")).size)
    }

    @Test fun aStoreEntryGoesThroughTheSamePromptAndItsSha256IsChecked() {
        served["https://raw.githubusercontent.com/kota-zo/myspoti-extensions/main/packages/flac.zip"] = pack("flac")
        served["https://raw.githubusercontent.com/kota-zo/myspoti-extensions/main/packages/aac.zip"] = pack("aac")
        served[official] = index("Myspoti",
            entry("test.pc.flac", "FLAC source", "1.0.0", 1, "packages/flac.zip", ExtensionPackage.sha256(pack("flac"))),
            entry("test.pc.aac", "AAC source", "1.0.0", 1, "packages/aac.zip", "ab".repeat(32)))
        // One repository with the topic, its package built by GitHub from the default branch (no sha256 to check).
        served[Discovery.SEARCH_URL] = """{"items":[${found("alice/good", Instant.now().toString())}]}""".toByteArray()
        served["https://raw.githubusercontent.com/alice/good/main/manifest.json"] = File(javaClass.getResource("/ext/nohave/manifest.json")!!.toURI()).readBytes()
        served["https://codeload.github.com/alice/good/zip/HEAD"] = pack("nohave")

        val offer = ok("POST", "/v1/store/install", """{"index":"$official","id":"test.pc.flac"}""")
        assertEquals("install", offer.str("plan"))
        assertEquals(official, offer.str("source"))
        assertEquals(listOf("audio.source", "storage", "settings.page"), offer["asks"]!!.jsonArray.map { it.jsonObject.str("key") })
        assertEquals(400, call("POST", "/v1/install/confirm", """{"pending":"${offer.str("pending")}","granted":["audio.source"]}""").first)
        ok("POST", "/v1/install/confirm", """{"pending":"${offer.str("pending")}","granted":["audio.source","storage","settings.page"]}""")
        assertEquals("installed", repos(ok("GET", "/v1/store")).single()["extensions"]!!.jsonArray.first().jsonObject.str("action"))

        val wrong = call("POST", "/v1/store/install", """{"index":"$official","id":"test.pc.aac"}""")
        assertEquals(400, wrong.first)
        assertEquals("refused", wrong.second.str("error"))
        assertTrue(wrong.second.str("detail"), wrong.second.str("detail").contains("sha256 differs"))
        assertTrue(runner.registry.find("test.pc.aac") == null)
        assertEquals("not-listed", call("POST", "/v1/store/install", """{"index":"$official","id":"test.pc.none"}""").second.str("error"))
        assertEquals(404, call("POST", "/v1/store/install", """{"index":"https://elsewhere.test/index.json","id":"test.pc.flac"}""").first)

        val topic = ok("POST", "/v1/store/install", """{"index":"${Discovery.SOURCE}","id":"test.pc.nohave"}""")
        assertEquals("install", topic.str("plan"))
        assertEquals("https://github.com/alice/good", topic.str("source"))
        assertEquals("alice/good", topic["origin"]!!.jsonObject.str("repo"))
        ok("POST", "/v1/install/confirm", """{"pending":"${topic.str("pending")}","granted":["audio.source"]}""")
        assertEquals("alice/good", runner.registry.find("test.pc.nohave")!!.origin!!.repo)

        served[Discovery.releaseUrl("alice/good")] = """{"assets":[{"name":"extension.zip","download_count":42},{"name":"other.zip","download_count":5}]}""".toByteArray()
        assertEquals("42", ok("GET", "/v1/store/downloads?repo=alice/good").str("downloads"))
        assertEquals(JsonNull, ok("GET", "/v1/store/downloads?repo=bob/none")["downloads"])
        assertEquals(400, call("GET", "/v1/store/downloads?repo=../x").first)
    }

    // ── Stage 1: manual scan parity, async scan jobs, grace period, latestAny, audioFrom, typo ──

    private fun extResp(status: Int, body: String) = ExtHttpResponse(status, emptyMap(), body)

    @Test fun manualScanReprobesInactiveAndBypassesCooldown() {
        val statusLive = AtomicBoolean(false)
        val rateLimited = AtomicBoolean(true)
        val statusCalls = AtomicInteger(0)
        val audioCalls = AtomicInteger(0)
        sendHandler.set { req, _ ->
            when {
                req.url.endsWith("/status") -> {
                    statusCalls.incrementAndGet()
                    if (statusLive.get()) extResp(200, """{"live":true}""")
                    else extResp(200, """{"live":false,"detail":"sign in required"}""")
                }
                req.url.endsWith("/audio") -> {
                    audioCalls.incrementAndGet()
                    if (rateLimited.get()) extResp(200, """{"outcome":"rate-limited","retryAfterMs":900000}""")
                    else extResp(200, """{"url":"https://media.example.com/ok.flac","mimeType":"audio/flac","codec":"flac","bitDepth":24,"sampleRate":96000}""")
                }
                else -> extResp(404, "")
            }
        }
        val probeExt = installInline(
            "test.pc.reprobe",
            "Reprobe Source",
            """
            myspoti.provide('status', function () {
              return JSON.parse(myspoti.http.get('https://api.example.test/status').body);
            });
            myspoti.provide('audio-source', function (track) {
              return { url: 'https://media.example.com/' + track.id + '.flac', mimeType: 'audio/flac', codec: 'flac', bitDepth: 16, sampleRate: 44100 };
            });
            """.trimIndent(),
        )
        val cdExt = installInline(
            "test.pc.cooldown",
            "Cooldown Source",
            """
            myspoti.provide('audio-source', function (track) {
              return JSON.parse(myspoti.http.get('https://api.example.test/audio').body);
            });
            """.trimIndent(),
        )
        waitUntil { runner.statusOf(probeExt)?.live == false }
        order(probeExt, "spotify", cdExt)

        // 1) Automatic lookup skips inactive source within the 5-minute window and preserves skip reasons.
        val autoInactive = audio("track10000000000000001")
        assertFalse(autoInactive["found"]!!.jsonPrimitive.boolean)
        assertEquals("inactive", autoInactive.str("reason"))
        val autoAsks = asked(autoInactive).associateBy { it.str("extension") }
        assertEquals("inactive: sign in required", autoAsks.getValue(probeExt).str("skippedReason"))
        assertEquals("below Spotify", autoAsks.getValue(cdExt).str("skippedReason"))

        // 2) Manual scan force re-probes even within 5 min; while still inactive, records skipped with accurate detail.
        val probesBefore = statusCalls.get()
        val stillInactiveStart = ok("POST", "/v1/audio/scan", """{"track":${track("track10000000000000001")}}""")
        val stillInactive = awaitScan(stillInactiveStart.str("scanId"))
        assertTrue(statusCalls.get() > probesBefore)
        assertEquals("done", stillInactive.str("status"))
        assertFalse(stillInactive["found"]!!.jsonPrimitive.boolean)
        assertEquals("inactive", stillInactive.str("reason"))
        val stillItem = stillInactive["items"]!!.jsonArray.map { it.jsonObject }.first { it.str("id") == probeExt }
        assertEquals("skipped", stillItem.str("state"))
        assertEquals("inactive: sign in required", stillItem.str("detail"))

        // 3) Once status recovers (live: true), manual scan force re-probes immediately and gets audio.
        statusLive.set(true)
        val recoveredStart = ok("POST", "/v1/audio/scan", """{"track":${track("track10000000000000001")}}""")
        val recovered = awaitScan(recoveredStart.str("scanId"))
        assertEquals("done", recovered.str("status"))
        assertTrue(recovered["found"]!!.jsonPrimitive.boolean)
        assertEquals(probeExt, recovered["audio"]!!.jsonObject.str("extension"))

        // 4) Cooldown bypass: trigger 15-minute cooldown on cdExt, verify automatic skips it, manual bypasses it.
        order(cdExt, "spotify", probeExt)
        val firstCd = audio("track10000000000000002")
        assertFalse(firstCd["found"]!!.jsonPrimitive.boolean)
        assertEquals("rate-limited", asked(firstCd).first { it.str("extension") == cdExt }.str("outcome"))
        assertNotNull(runner.cooldownOf(cdExt))

        val autoCd = audio("track10000000000000003")
        assertFalse(autoCd["found"]!!.jsonPrimitive.boolean)
        assertEquals("set-aside", autoCd.str("reason"))
        assertTrue(asked(autoCd).first { it.str("extension") == cdExt }.str("skippedReason").startsWith("set aside: rate-limited"))

        // Manual scan (and refresh=true) bypasses cooldown and succeeds once the server recovers.
        rateLimited.set(false)
        val callsBeforeManual = audioCalls.get()
        val refreshed = ok("POST", "/v1/audio/again", """{"track":${track("track10000000000000003")},"refresh":true}""")
        assertTrue(refreshed["found"]!!.jsonPrimitive.boolean)
        assertEquals(cdExt, refreshed.str("extension"))
        assertTrue(audioCalls.get() > callsBeforeManual)
    }

    @Test fun disabledAndBelowSpotifyTakePriorityOverInactiveAndAllSkippedReasonsArePreserved() {
        sendHandler.set { req, _ ->
            if (req.url.endsWith("/status")) extResp(200, """{"live":false,"detail":"needs login"}""")
            else extResp(404, "")
        }
        val statusScript = """
            myspoti.provide('status', function () {
              return JSON.parse(myspoti.http.get('https://api.example.test/status').body);
            });
            myspoti.provide('audio-source', function () { return null; });
        """.trimIndent()
        val disabledExt = installInline("test.pc.disabled", "Disabled Source", statusScript)
        val activeInactive = installInline("test.pc.above.inactive", "Above Inactive", statusScript)
        val belowInactive = installInline("test.pc.below.inactive", "Below Inactive", statusScript)
        waitUntil { runner.statusOf(activeInactive)?.live == false && runner.statusOf(belowInactive)?.live == false }
        ok("POST", "/v1/extensions/$disabledExt/enabled", """{"enabled":false}""")
        order(disabledExt, activeInactive, "spotify", belowInactive)

        // Both automatic audio and manual scan must follow: disabled -> below Spotify -> inactive.
        val auto = audio("track20000000000000001")
        assertFalse(auto["found"]!!.jsonPrimitive.boolean)
        assertEquals("inactive", auto.str("reason"))
        val autoById = asked(auto).associateBy { it.str("extension") }
        assertEquals(listOf(disabledExt, activeInactive, belowInactive), asked(auto).map { it.str("extension") })
        assertEquals("disabled", autoById.getValue(disabledExt).str("skippedReason"))
        assertEquals("inactive: needs login", autoById.getValue(activeInactive).str("skippedReason"))
        // Below-Spotify inactive extension MUST be recorded as below Spotify, NOT inactive.
        assertEquals("below Spotify", autoById.getValue(belowInactive).str("skippedReason"))

        val scanDone = awaitScan(ok("POST", "/v1/audio/scan", """{"track":${track("track20000000000000001")}}""").str("scanId"))
        assertEquals("done", scanDone.str("status"))
        assertFalse(scanDone["found"]!!.jsonPrimitive.boolean)
        assertEquals("inactive", scanDone.str("reason"))
        val itemsById = scanDone["items"]!!.jsonArray.map { it.jsonObject }.associateBy { it.str("id") }
        assertEquals("disabled", itemsById.getValue(disabledExt).str("detail"))
        assertEquals("inactive: needs login", itemsById.getValue(activeInactive).str("detail"))
        assertEquals("below Spotify", itemsById.getValue(belowInactive).str("detail"))

        // When all extensions are disabled, reason is no-source and disabled skip reasons are preserved.
        ok("POST", "/v1/extensions/$activeInactive/enabled", """{"enabled":false}""")
        ok("POST", "/v1/extensions/$belowInactive/enabled", """{"enabled":false}""")
        val allOff = audio("track20000000000000002")
        assertEquals("no-source", allOff.str("reason"))
        assertTrue(asked(allOff).all { it.str("skippedReason") == "disabled" })
    }

    @Test fun firstInOrderWithinHandlesNormalDelayedAndRefusedTopSource() {
        val slowDelayMs = AtomicInteger(0)
        val slowMode = AtomicReference("ok")
        sendHandler.set { req, _ ->
            if (req.url.endsWith("/slow")) {
                val ms = slowDelayMs.get()
                if (ms > 0) Thread.sleep(ms.toLong())
                when (slowMode.get()) {
                    "ok" -> extResp(200, """{"url":"https://media.example.com/slow.flac","mimeType":"audio/flac","codec":"flac","bitDepth":24,"sampleRate":96000}""")
                    "aac" -> extResp(200, """{"url":"https://media.example.com/slow.m4a","mimeType":"audio/mp4","codec":"aac"}""")
                    else -> extResp(200, """{"outcome":"not-found"}""")
                }
            } else {
                extResp(404, "")
            }
        }
        val first = installInline(
            "test.pc.first",
            "First Source",
            """
            myspoti.provide('audio-source', function (track) {
              return JSON.parse(myspoti.http.get('https://api.example.test/slow').body);
            });
            """.trimIndent(),
        )
        val second = install("flac")
        order(first, second, "spotify")

        // 1) Top source answers normally within grace -> top source wins.
        slowDelayMs.set(50)
        slowMode.set("ok")
        val normal = audio("track30000000000000001")
        assertTrue(normal["found"]!!.jsonPrimitive.boolean)
        assertEquals(first, normal.str("extension"))

        // 2) Top source delayed past 1,500ms grace -> fast 2nd source adopted after ~1.5s grace (not full 4.5s).
        slowDelayMs.set(4_500)
        slowMode.set("ok")
        val t0 = System.currentTimeMillis()
        val delayed = audio("track30000000000000002")
        val elapsed = System.currentTimeMillis() - t0
        assertTrue("expected adoption before slow source finished, took $elapsed ms", elapsed < 3_500)
        assertTrue("expected grace period wait (~1500ms), took $elapsed ms", elapsed >= 1_200)
        assertTrue(delayed["found"]!!.jsonPrimitive.boolean)
        assertEquals(second, delayed.str("extension"))
        assertEquals("skipped", asked(delayed).first { it.str("extension") == first }.str("outcome"))
        assertEquals("not needed: another source answered first", asked(delayed).first { it.str("extension") == first }.str("skippedReason"))

        // 3) Top source refuses (unplayable AAC) -> 2nd source adopted immediately without waiting 1.5s grace.
        slowDelayMs.set(10)
        slowMode.set("aac")
        val tRefuse = System.currentTimeMillis()
        val refusedScan = awaitScan(ok("POST", "/v1/audio/scan", """{"track":${track("track30000000000000003")}}""").str("scanId"))
        val refuseElapsed = System.currentTimeMillis() - tRefuse
        assertTrue("refusal should not wait full grace, took $refuseElapsed ms", refuseElapsed < 1_200)
        assertTrue(refusedScan["found"]!!.jsonPrimitive.boolean)
        assertEquals(second, refusedScan["audio"]!!.jsonObject.str("extension"))
        val itemsById = refusedScan["items"]!!.jsonArray.map { it.jsonObject }.associateBy { it.str("id") }
        assertEquals("skipped", itemsById.getValue(first).str("state"))
        assertTrue(itemsById.getValue(first).str("detail").contains("aac is not one of"))
        assertEquals("ok", itemsById.getValue(second).str("state"))
        assertTrue(itemsById.getValue(second)["chosen"]!!.jsonPrimitive.boolean)
    }

    @Test fun latestAnyAndAttemptIdTargetedNotesWorkAndEveryAttemptHasNumericId() {
        val flac = install("flac")
        val none = install("nohave")
        order(flac, "spotify", none)

        // Attempt 1 succeeds (chosen = flac).
        val first = audio("track40000000000000001")
        val firstAttempt = first["attempt"]!!.jsonObject
        val firstId = firstAttempt["id"]!!.jsonPrimitive.long
        assertTrue(firstId > 0)
        assertEquals(flac, firstAttempt.str("chosen"))

        // Attempt 2 fails (chosen = null).
        order(none, "spotify", flac)
        val second = ok("POST", "/v1/audio/again", """{"track":${track("track40000000000000001")},"refresh":true}""")
        val secondAttempt = second["attempt"]!!.jsonObject
        val secondId = secondAttempt["id"]!!.jsonPrimitive.long
        assertTrue(secondId > firstId)
        assertEquals(JsonNull, secondAttempt["chosen"])

        // GET /v1/attempts/latest returns latestAny (attempt 2, NOT earlier chosen attempt 1).
        val latest = ok("GET", "/v1/attempts/latest?track=track40000000000000001")["attempt"]!!.jsonObject
        assertEquals(secondId, latest["id"]!!.jsonPrimitive.long)
        assertEquals(JsonNull, latest["chosen"])

        // POST /v1/attempts/note with explicit attemptId updates ONLY attempt 1.
        val noteFirst = ok(
            "POST",
            "/v1/attempts/note",
            """{"trackId":"track40000000000000001","attemptId":$firstId,"open":{"ok":false,"ms":90,"httpStatus":403,"error":"HTTP 403"}}""",
        )["attempt"]!!.jsonObject
        assertEquals(firstId, noteFirst["id"]!!.jsonPrimitive.long)
        assertEquals(403, noteFirst["open"]!!.jsonObject["httpStatus"]!!.jsonPrimitive.int)
        assertEquals(null, runner.attempts.find(secondId)!!.open)

        // POST /v1/attempts/note without attemptId updates latestAny (attempt 2, NOT attempt 1).
        val noteLatest = ok(
            "POST",
            "/v1/attempts/note",
            """{"trackId":"track40000000000000001","error":"PLAY_FAIL"}""",
        )["attempt"]!!.jsonObject
        assertEquals(secondId, noteLatest["id"]!!.jsonPrimitive.long)
        assertEquals("PLAY_FAIL", noteLatest.str("error"))
        assertEquals(null, runner.attempts.find(firstId)!!.error)

        // Non-existent attemptId does not touch latestAny and returns null; malformed attemptId returns 400.
        assertEquals(JsonNull, ok("POST", "/v1/attempts/note", """{"trackId":"track40000000000000001","attemptId":99999,"error":"NOOP"}""")["attempt"])
        assertEquals(400, call("POST", "/v1/attempts/note", """{"trackId":"track40000000000000001","attemptId":"bad"}""").first)

        // Pick and scan attempts also include numeric id.
        val picked = ok("POST", "/v1/audio/pick", """{"track":${track("track40000000000000001")},"source":"$flac"}""")
        assertTrue(picked["attempt"]!!.jsonObject["id"]!!.jsonPrimitive.long > secondId)
        val scan = awaitScan(ok("POST", "/v1/audio/scan", """{"track":${track("track40000000000000001")}}""").str("scanId"))
        assertTrue(scan["attempt"]!!.jsonObject["id"]!!.jsonPrimitive.long > picked["attempt"]!!.jsonObject["id"]!!.jsonPrimitive.long)
    }

    @Test fun asyncScanLifecycleCancellationPriorAskingCancellationAndFixedLengthResponse() {
        val enteredAudio = CountDownLatch(1)
        val blockSlow = AtomicBoolean(true)
        sendHandler.set { req, _ ->
            if (req.url.endsWith("/gate")) {
                enteredAudio.countDown()
                val end = System.currentTimeMillis() + 5_000
                while (blockSlow.get() && System.currentTimeMillis() < end) {
                    Thread.sleep(25)
                }
                extResp(200, """{"url":"https://media.example.com/gated.flac","mimeType":"audio/flac","codec":"flac","bitDepth":16,"sampleRate":44100}""")
            } else {
                extResp(404, "")
            }
        }
        val gated = installInline(
            "test.pc.gated",
            "Gated Source",
            """
            myspoti.provide('audio-source', function (track) {
              return JSON.parse(myspoti.http.get('https://api.example.test/gate').body);
            });
            """.trimIndent(),
        )
        order(gated, "spotify")

        // 1) Unknown scanId returns 404.
        assertEquals(404, call("GET", "/v1/audio/scan/doesNotExist123").first)
        assertEquals(404, call("POST", "/v1/audio/scan/doesNotExist123/cancel").first)

        // 2) Start scan -> immediate HTTP 200 with Content-Length -> cancel while running -> zero empty PlayAttempt.
        val attemptsBeforeCancel = runner.attempts.last().size
        val startReq = HttpRequest.newBuilder(URI("http://127.0.0.1:$port/v1/audio/scan"))
            .POST(HttpRequest.BodyPublishers.ofString("""{"track":${track("track50000000000000001")}}"""))
            .header("Content-Type", "application/json")
            .header("X-Hangul-Token", token)
            .build()
        val rawStart = client.send(startReq, HttpResponse.BodyHandlers.ofString())
        assertEquals(200, rawStart.statusCode())
        assertTrue(rawStart.headers().firstValue("Content-Length").isPresent)
        val initial = Json.parseToJsonElement(rawStart.body()).jsonObject
        val scanId = initial.str("scanId")
        assertEquals("track50000000000000001", initial.str("trackId"))
        assertEquals("running", initial.str("status"))
        assertEquals(1, initial["total"]!!.jsonPrimitive.int)
        assertEquals(0, initial["completed"]!!.jsonPrimitive.int)
        assertFalse(initial["found"]!!.jsonPrimitive.boolean)
        assertEquals(JsonNull, initial["audio"])
        assertEquals(JsonNull, initial["attempt"])

        assertTrue(enteredAudio.await(3, TimeUnit.SECONDS))
        val canceled = ok("POST", "/v1/audio/scan/$scanId/cancel")
        assertEquals("canceled", canceled.str("status"))
        assertFalse(canceled["found"]!!.jsonPrimitive.boolean)
        assertEquals(JsonNull, canceled["audio"])
        assertEquals(JsonNull, canceled["attempt"])
        // Idempotent second cancel.
        val canceledAgain = ok("POST", "/v1/audio/scan/$scanId/cancel")
        assertEquals("canceled", canceledAgain.str("status"))
        Thread.sleep(150)
        // Cancelled scan must NOT leave any empty/incomplete PlayAttempt.
        assertEquals(attemptsBeforeCancel, runner.attempts.last().size)
        assertEquals(JsonNull, ok("GET", "/v1/attempts/latest?track=track50000000000000001")["attempt"])

        // 3) Prior in-flight asking cancelled by manual scan without ExtensionBusy or empty PlayAttempt.
        val askingEntered = CountDownLatch(1)
        val allowSecondCall = AtomicBoolean(false)
        val callCount = AtomicInteger(0)
        sendHandler.set { req, _ ->
            if (req.url.endsWith("/gate")) {
                val n = callCount.incrementAndGet()
                if (n == 1) {
                    askingEntered.countDown()
                    Thread.sleep(5_000)
                }
                allowSecondCall.set(true)
                extResp(200, """{"url":"https://media.example.com/fresh.flac","mimeType":"audio/flac","codec":"flac","bitDepth":24,"sampleRate":48000}""")
            } else {
                extResp(404, "")
            }
        }
        val slowAudioResult = AtomicReference<JsonObject?>(null)
        val slowThread = Thread {
            slowAudioResult.set(ok("POST", "/v1/audio", """{"track":${track("track50000000000000002")}}"""))
        }.apply { start() }
        assertTrue(askingEntered.await(3, TimeUnit.SECONDS))

        val scanStart = ok("POST", "/v1/audio/scan", """{"track":${track("track50000000000000002")}}""")
        val scanDone = awaitScan(scanStart.str("scanId"))
        slowThread.join(3_000)
        assertEquals("done", scanDone.str("status"))
        assertTrue(scanDone["found"]!!.jsonPrimitive.boolean)
        val scanAudio = scanDone["audio"]!!.jsonObject
        assertEquals(gated, scanAudio.str("extension"))
        assertEquals("https://media.example.com/fresh.flac", scanAudio["stream"]!!.jsonObject.str("url"))
        assertEquals(scanDone["attempt"]!!.jsonObject["id"], scanAudio["attempt"]!!.jsonObject["id"])
        // Exactly one PlayAttempt for track50000000000000002 (no empty attempt from cancelled prior asking).
        val track2Attempts = runner.attempts.last().filter { it.trackId == "track50000000000000002" }
        assertEquals(1, track2Attempts.size)
        assertEquals(gated, track2Attempts.single().chosen)

        // Cancel on an already-done scan preserves its completed state.
        val cancelAfterDone = ok("POST", "/v1/audio/scan/${scanStart.str("scanId")}/cancel")
        assertEquals("done", cancelAfterDone.str("status"))
        assertTrue(cancelAfterDone["found"]!!.jsonPrimitive.boolean)
        assertEquals(scanDone["attempt"], cancelAfterDone["attempt"])
    }

    @Test fun audioFromWaitsForStartupAndReprobesInactiveAndBypassesCooldown() {
        val statusLive = AtomicBoolean(false)
        val rateLimited = AtomicBoolean(true)
        val startupDelayMs = AtomicInteger(0)
        sendHandler.set { req, _ ->
            when {
                req.url.endsWith("/boot") -> {
                    val ms = startupDelayMs.get()
                    if (ms > 0) Thread.sleep(ms.toLong())
                    extResp(200, "ok")
                }
                req.url.endsWith("/status") -> {
                    if (statusLive.get()) extResp(200, """{"live":true}""")
                    else extResp(200, """{"live":false,"detail":"login needed"}""")
                }
                req.url.endsWith("/audio") -> {
                    if (rateLimited.get()) extResp(200, """{"outcome":"rate-limited","retryAfterMs":900000}""")
                    else extResp(200, """{"url":"https://media.example.com/picked.flac","mimeType":"audio/flac","codec":"flac","bitDepth":24,"sampleRate":48000}""")
                }
                else -> extResp(404, "")
            }
        }
        val extId = installInline(
            "test.pc.bootpick",
            "Boot Pick Source",
            """
            myspoti.http.get('https://api.example.test/boot');
            myspoti.provide('status', function () {
              return JSON.parse(myspoti.http.get('https://api.example.test/status').body);
            });
            myspoti.provide('audio-source', function (track) {
              return JSON.parse(myspoti.http.get('https://api.example.test/audio').body);
            });
            """.trimIndent(),
        )
        waitUntil { runner.statusOf(extId)?.live == false }

        // 1) Reopen runner with slow extension startup (450ms) and call /v1/audio/pick immediately while !ready.
        startupDelayMs.set(450)
        statusLive.set(true)
        rateLimited.set(false)
        reopen()
        assertFalse("expected runner still starting", runner.ready)
        val pickedAtBoot = ok("POST", "/v1/audio/pick", """{"track":${track("track60000000000000001")},"source":"$extId"}""")
        assertTrue(pickedAtBoot["found"]!!.jsonPrimitive.boolean)
        assertEquals(extId, pickedAtBoot.str("extension"))

        // 2) Put extension into cooldown, then pick it explicitly -> bypasses cooldown and succeeds.
        rateLimited.set(true)
        val failedOnce = audio("track60000000000000002")
        assertFalse(failedOnce["found"]!!.jsonPrimitive.boolean)
        assertNotNull(runner.cooldownOf(extId))

        rateLimited.set(false)
        val pickedOverCooldown = ok("POST", "/v1/audio/pick", """{"track":${track("track60000000000000003")},"source":"$extId"}""")
        assertTrue(pickedOverCooldown["found"]!!.jsonPrimitive.boolean)
        assertEquals(extId, pickedOverCooldown.str("extension"))

        // 3) Mark extension inactive, verify pick re-probes: still inactive -> reason "inactive"; recovered -> succeeds immediately.
        statusLive.set(false)
        reopen()
        waitUntil { runner.statusOf(extId)?.live == false }
        val pickedStillInactive = ok("POST", "/v1/audio/pick", """{"track":${track("track60000000000000004")},"source":"$extId"}""")
        assertFalse(pickedStillInactive["found"]!!.jsonPrimitive.boolean)
        assertEquals("inactive", pickedStillInactive.str("reason"))
        assertEquals("inactive: login needed", asked(pickedStillInactive).single().str("skippedReason"))

        statusLive.set(true)
        val pickedRecovered = ok("POST", "/v1/audio/pick", """{"track":${track("track60000000000000005")},"source":"$extId"}""")
        assertTrue(pickedRecovered["found"]!!.jsonPrimitive.boolean)
        assertEquals(extId, pickedRecovered.str("extension"))
    }

    @Test fun tamperedPackageDisablesExtensionWithOnThisPcMessage() {
        val flac = install("flac")
        // Replace package.zip with another valid zip so sha256 differs from registry.
        File(data, "$flac/package.zip").writeBytes(pack("nohave"))
        reopen()
        waitUntil { runner.ready }
        val ext = ok("GET", "/v1/extensions")["extensions"]!!.jsonArray
            .map { it.jsonObject }
            .first { it.str("id") == flac }
        assertFalse(ext["enabled"]!!.jsonPrimitive.boolean)
        assertEquals("its package changed on this PC", ext.str("disabledReason"))
        assertFalse(ext.str("disabledReason").contains("phone"))
    }

    // ── PatternedBlowfish media relay & accept.transform ──

    private fun hexBytes(s: String) = ByteArray(s.length / 2) { i -> s.substring(i * 2, i * 2 + 2).toInt(16).toByte() }

    private fun sha256Hex(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it.toInt() and 255) }

    private fun encryptBlowfish(plain: ByteArray, keyHex: String, ivHex: String, segmentBytes: Int = 2048, every: Int = 3, offset: Int = 0): ByteArray {
        val out = plain.copyOf()
        val cipher = Cipher.getInstance("Blowfish/CBC/NoPadding")
        val key = SecretKeySpec(hexBytes(keyHex), "Blowfish")
        val iv = IvParameterSpec(hexBytes(ivHex))
        var pos = 0
        var idx = 0
        while (pos + segmentBytes <= plain.size) {
            if (idx % every == offset) {
                cipher.init(Cipher.ENCRYPT_MODE, key, iv)
                cipher.doFinal(plain, pos, segmentBytes).copyInto(out, pos)
            }
            pos += segmentBytes
            idx++
        }
        return out
    }

    private fun mediaRequest(method: String, path: String, key: String? = token, range: String? = null): HttpResponse<ByteArray> {
        val b = HttpRequest.newBuilder(URI("http://127.0.0.1:$port$path"))
            .method(method, HttpRequest.BodyPublishers.noBody())
        key?.let { b.header("X-Hangul-Token", it) }
        range?.let { b.header("Range", it) }
        return client.send(b.build(), HttpResponse.BodyHandlers.ofByteArray())
    }

    private fun configureEncryptedMediaUpstream(encrypted: ByteArray, contentType: String = "application/octet-stream") {
        mediaTransport.set(ExtensionMediaHttp.Transport { req, _ ->
            if (req.method == "HEAD") {
                return@Transport OkResponse.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", contentType)
                    .header("Content-Length", encrypted.size.toString())
                    .header("Accept-Ranges", "bytes")
                    .body(ByteArray(0).toResponseBody())
                    .build()
            }
            val range = req.header("Range")
            if (range == null) {
                return@Transport OkResponse.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", contentType)
                    .header("Content-Length", encrypted.size.toString())
                    .header("Accept-Ranges", "bytes")
                    .body(encrypted.toResponseBody())
                    .build()
            }
            val m = Regex("""^bytes=(\d+)-(\d*)$""").matchEntire(range)!!
            val start = m.groupValues[1].toLong()
            if (start >= encrypted.size) {
                return@Transport OkResponse.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(416)
                    .message("Range Not Satisfiable")
                    .header("Content-Range", "bytes */${encrypted.size}")
                    .body(ByteArray(0).toResponseBody())
                    .build()
            }
            val reqEnd = m.groupValues[2].takeIf { it.isNotEmpty() }?.toLong() ?: (encrypted.size - 1L)
            val end = minOf(reqEnd, encrypted.size - 1L)
            val slice = encrypted.copyOfRange(start.toInt(), end.toInt() + 1)
            OkResponse.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(206)
                .message("Partial Content")
                .header("Content-Type", contentType)
                .header("Content-Range", "bytes $start-$end/${encrypted.size}")
                .header("Content-Length", slice.size.toString())
                .header("Accept-Ranges", "bytes")
                .body(slice.toResponseBody())
                .build()
        })
    }

    @Test fun acceptTransformStreamsDecryptedMediaAndNeverLeaksKeyOrIv() {
        val secretKey = "00112233445566778899aabbccddeeff"
        val secretIv = "0001020304050607"
        val plain = ByteArray(2048 * 8 + 117) { ((it * 29 + 5) and 0xff).toByte() }.also {
            "fLaC".toByteArray(Charsets.US_ASCII).copyInto(it, 0)
        }
        configureEncryptedMediaUpstream(encryptBlowfish(plain, secretKey, secretIv))

        val enc = install("transform")
        val flac = install("flac")
        order(enc, flac, "spotify")

        // 1) Backward compatibility: explicit transform=false refuses encrypted stream.
        val refused = audio("track70000000000000001", ""","accept":{"codecs":["flac","opus","mp3","vorbis"],"manifest":false,"transform":false}""")
        assertEquals(flac, refused.str("extension"))
        assertEquals("skipped", asked(refused).first().str("outcome"))
        assertTrue(asked(refused).first().str("detail").contains("encrypted (transform)"))

        // 2) accept.transform=true succeeds on /v1/audio, /v1/audio/again, /v1/audio/pick, and /v1/audio/scan.
        val acceptJson = """{"codecs":["flac","opus","mp3","vorbis"],"manifest":false,"transform":true}"""
        val fromAudio = audio("track70000000000000002", ""","accept":$acceptJson""")
        val fromAgain = ok("POST", "/v1/audio/again", """{"track":${track("track70000000000000002")},"accept":$acceptJson}""")
        val fromPick = ok("POST", "/v1/audio/pick", """{"track":${track("track70000000000000003")},"source":"$enc","accept":$acceptJson}""")
        val scanInit = ok("POST", "/v1/audio/scan", """{"track":${track("track70000000000000004")},"accept":$acceptJson}""")
        val fromScan = awaitScan(scanInit.str("scanId"))

        val allResponses = listOf(fromAudio, fromAgain, fromPick, scanInit, fromScan)
        val streams = listOf(
            fromAudio["stream"]!!.jsonObject,
            fromAgain["stream"]!!.jsonObject,
            fromPick["stream"]!!.jsonObject,
            fromScan["audio"]!!.jsonObject["stream"]!!.jsonObject,
        )
        val tokenRegex = Regex("^[A-Za-z0-9_-]{1,64}$")
        for (stream in streams) {
            val mediaToken = stream.str("mediaToken")
            assertTrue("invalid mediaToken: $mediaToken", tokenRegex.matches(mediaToken))
            assertTrue(stream["transformed"]!!.jsonPrimitive.boolean)
            assertFalse("url must be omitted", "url" in stream)
            assertFalse("headers must be omitted", "headers" in stream)
            assertFalse("keyHex must be omitted", "keyHex" in stream)
            assertFalse("ivHex must be omitted", "ivHex" in stream)
            assertFalse("transform must be omitted", "transform" in stream)
        }

        // 3) Stream decrypted audio over GET / HEAD /v1/media/{token}.
        val mediaToken = streams.first().str("mediaToken")
        val full = mediaRequest("GET", "/v1/media/$mediaToken")
        assertEquals(200, full.statusCode())
        assertEquals("audio/flac", full.headers().firstValue("Content-Type").orElse(null))
        assertEquals("bytes", full.headers().firstValue("Accept-Ranges").orElse(null))
        assertEquals("no-store", full.headers().firstValue("Cache-Control").orElse(null))
        assertNotEquals("close", full.headers().firstValue("Connection").orElse("")?.lowercase())
        assertEquals(sha256Hex(plain), sha256Hex(full.body()))

        val probe = mediaRequest("GET", "/v1/media/$mediaToken", range = "bytes=0-0")
        assertEquals(206, probe.statusCode())
        assertEquals("bytes 0-0/${plain.size}", probe.headers().firstValue("Content-Range").orElse(null))
        assertEquals(byteArrayOf('f'.code.toByte()).toList(), probe.body().toList())

        val boundary = mediaRequest("GET", "/v1/media/$mediaToken", range = "bytes=6143-6144")
        assertEquals(206, boundary.statusCode())
        assertEquals("bytes 6143-6144/${plain.size}", boundary.headers().firstValue("Content-Range").orElse(null))
        assertEquals(plain.copyOfRange(6143, 6145).toList(), boundary.body().toList())

        val head = mediaRequest("HEAD", "/v1/media/$mediaToken")
        assertEquals(200, head.statusCode())
        assertEquals(plain.size.toString(), head.headers().firstValue("Content-Length").orElse(null))
        assertEquals("audio/flac", head.headers().firstValue("Content-Type").orElse(null))
        assertEquals("no-store", head.headers().firstValue("Cache-Control").orElse(null))
        assertEquals(0, head.body().size)

        // 4) Zero key/IV leakage across JSON responses, PlayAttempts, ExtensionLog, RunnerLog, and toString().
        val latestAttempt = ok("GET", "/v1/attempts/latest?track=track70000000000000002")
        val auditCorpus = buildList {
            allResponses.forEach { add(it.toString()) }
            add(latestAttempt.toString())
            runner.attempts.last().forEach { add(it.toJson().toString()); add(it.summary()) }
            runner.logLines(enc).forEach { add(it) }
            File(data, "$enc/log.txt").takeIf { it.isFile }?.let { add(it.readText()) }
            RunnerLog.bufferedLines().forEach { add(it) }
            add(FileTransform(secretKey, secretIv).toString())
        }
        assertTrue("secretKey leaked", auditCorpus.none { secretKey in it })
        assertTrue("secretIv leaked", auditCorpus.none { secretIv in it })
    }

    @Test fun mediaEndpointEnforcesAuthStrictTokenValidationExpiryAndPoolIsolation() {
        val now = AtomicLong(System.currentTimeMillis())
        mediaClock.set(now::get)
        reopen()

        val enc = install("transform")
        order(enc, "spotify")
        val plain = ByteArray(4096) { it.toByte() }
        val encrypted = encryptBlowfish(plain, "00112233445566778899aabbccddeeff", "0001020304050607")
        configureEncryptedMediaUpstream(encrypted)

        val res = audio("track71000000000000001", ""","accept":{"codecs":["flac"],"manifest":false,"transform":true}""")
        val mediaToken = res["stream"]!!.jsonObject.str("mediaToken")

        // Auth checks on GET and HEAD.
        assertEquals(401, mediaRequest("GET", "/v1/media/$mediaToken", key = null).statusCode())
        assertEquals(401, mediaRequest("GET", "/v1/media/$mediaToken", key = "wrong-token").statusCode())
        assertEquals(401, mediaRequest("HEAD", "/v1/media/$mediaToken", key = "wrong-token").statusCode())

        // Method check.
        assertEquals(405, mediaRequest("POST", "/v1/media/$mediaToken").statusCode())

        // Strict token regex validation and unknown tokens -> 404.
        for (bad in listOf("/v1/media/", "/v1/media/bad!token", "/v1/media/a/b", "/v1/media/${"a".repeat(65)}", "/v1/media/doesNotExist123")) {
            assertEquals("path $bad", 404, mediaRequest("GET", bad).statusCode())
            assertEquals("HEAD $bad", 404, mediaRequest("HEAD", bad).statusCode())
        }

        // Pool isolation: a blocked media stream must not block /v1/health on the API pool.
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        mediaTransport.set(ExtensionMediaHttp.Transport { req, _ ->
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            OkResponse.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .header("Content-Type", "application/octet-stream")
                .header("Content-Length", encrypted.size.toString())
                .body(encrypted.toResponseBody())
                .build()
        })
        val streamStatus = AtomicInteger(0)
        val worker = Thread { streamStatus.set(mediaRequest("GET", "/v1/media/$mediaToken").statusCode()) }.apply { start() }
        assertTrue(entered.await(3, TimeUnit.SECONDS))
        val health = ok("GET", "/v1/health")
        assertEquals(1, health["protocol"]!!.jsonPrimitive.int)
        release.countDown()
        worker.join(5_000)
        assertEquals(200, streamStatus.get())

        // Expiration: advance clock past expiresAt -> 404.
        now.addAndGet(MediaRelay.DEFAULT_TTL_MS + 10_000L)
        assertEquals(404, mediaRequest("GET", "/v1/media/$mediaToken").statusCode())
        assertEquals(404, mediaRequest("HEAD", "/v1/media/$mediaToken").statusCode())
    }

    @Test fun acceptTransformPreservesCodecFilterAndRejectsUnsupportedAlgorithmOrManifestCombo() {
        val encAac = installInline(
            "test.pc.enc.aac",
            "Encrypted AAC",
            """
            myspoti.provide('audio-source', function (track) {
              return {
                url: 'https://media.example.com/' + track.id + '.bin',
                codec: 'aac',
                transform: { algorithm: 'blowfish-cbc-pattern', keyHex: '00112233445566778899aabbccddeeff', ivHex: '0001020304050607' }
              };
            });
            """.trimIndent(),
            hosts = emptyList(),
        )
        val badAlgo = installInline(
            "test.pc.enc.badalgo",
            "Bad Algorithm",
            """
            myspoti.provide('audio-source', function (track) {
              return {
                url: 'https://media.example.com/' + track.id + '.bin',
                codec: 'flac',
                transform: { algorithm: 'aes-256-ctr', keyHex: '00112233445566778899aabbccddeeff', ivHex: '0001020304050607' }
              };
            });
            """.trimIndent(),
            hosts = emptyList(),
        )
        val dashTransform = installInline(
            "test.pc.enc.dash",
            "Encrypted DASH",
            """
            myspoti.provide('audio-source', function (track) {
              return {
                manifest: 'PD94bWwgdmVyc2lvbj0iMS4wIj8+PE1QRD48L01QRD4=',
                codec: 'flac',
                transform: { algorithm: 'blowfish-cbc-pattern', keyHex: '00112233445566778899aabbccddeeff', ivHex: '0001020304050607' }
              };
            });
            """.trimIndent(),
            hosts = emptyList(),
        )
        order(badAlgo, dashTransform, encAac, "spotify")

        // Without "aac" in codecs: badAlgo and dashTransform fail parsing, encAac refused by codec filter.
        val noAac = audio("track72000000000000001", ""","accept":{"codecs":["flac","opus","mp3","vorbis"],"manifest":true,"transform":true}""")
        assertFalse(noAac["found"]!!.jsonPrimitive.boolean)
        val asks = asked(noAac).associateBy { it.str("extension") }
        assertNotEquals("found", asks.getValue(badAlgo).str("outcome"))
        assertNotEquals("found", asks.getValue(dashTransform).str("outcome"))
        assertEquals("skipped", asks.getValue(encAac).str("outcome"))
        assertTrue(asks.getValue(encAac).str("detail").contains("aac is not one of"))

        // With "aac" in codecs and transform=true: encAac succeeds.
        val withAac = audio("track72000000000000002", ""","accept":{"codecs":["flac","aac"],"manifest":true,"transform":true}""")
        assertTrue(withAac["found"]!!.jsonPrimitive.boolean)
        assertEquals(encAac, withAac.str("extension"))
        assertTrue(withAac["stream"]!!.jsonObject["transformed"]!!.jsonPrimitive.boolean)
    }

    @Test fun acceptManifestCodecsRefusesDashAacPreservesProgressiveAacAndKeepsLegacyCompat() {
        val aacMpd = java.util.Base64.getEncoder().encodeToString(
            """<?xml version="1.0"?><MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static"><Period><AdaptationSet mimeType="audio/mp4"><Representation id="1" codecs="mp4a.40.2" bandwidth="256000"><SegmentTemplate timescale="1000" initialization="https://media.example.com/dash/0.mp4" media="https://media.example.com/dash/${'$'}Number${'$'}.mp4" startNumber="1"><SegmentTimeline><S d="4000" r="1"/></SegmentTimeline></SegmentTemplate></Representation></AdaptationSet></Period></MPD>"""
                .toByteArray(Charsets.UTF_8),
        )
        val dashAac = installInline(
            "test.pc.dash.aac",
            "DASH AAC",
            """
            myspoti.provide('audio-source', function () {
              return { manifest: '$aacMpd', codec: 'aac', durationMs: 8000 };
            });
            """.trimIndent(),
            hosts = emptyList(),
        )
        val dashFlac = install("dash")
        val aac = install("aac")
        val flac = install("flac")

        // 1) Multi-source order [dashAac, flac, spotify]: manifestCodecs=["FLAC"] refuses DASH AAC and falls back to FLAC.
        order(dashAac, flac, "spotify")
        val acceptFlacDash = """{"codecs":["flac","aac"],"manifest":true,"manifestCodecs":["FLAC"]}"""
        val fromAudio = audio("track73000000000000001", ""","accept":$acceptFlacDash""")
        assertTrue(fromAudio["found"]!!.jsonPrimitive.boolean)
        assertEquals(flac, fromAudio.str("extension"))
        val asks = asked(fromAudio).associateBy { it.str("extension") }
        assertEquals("skipped", asks.getValue(dashAac).str("outcome"))
        assertTrue(asks.getValue(dashAac).str("detail").contains("aac is not one of"))

        val scanStart = ok("POST", "/v1/audio/scan", """{"track":${track("track73000000000000002")},"accept":$acceptFlacDash}""")
        val scanDone = awaitScan(scanStart.str("scanId"))
        assertEquals("done", scanDone.str("status"))
        assertTrue(scanDone["found"]!!.jsonPrimitive.boolean)
        assertEquals(flac, scanDone["audio"]!!.jsonObject.str("extension"))

        // 2) Same manifestCodecs=["flac"] + codecs=["flac","aac"] still allows progressive AAC.
        order(aac, flac, "spotify")
        val progAac = audio("track73000000000000003", ""","accept":$acceptFlacDash""")
        assertTrue(progAac["found"]!!.jsonPrimitive.boolean)
        assertEquals(aac, progAac.str("extension"))
        assertFalse("manifest" in progAac["stream"]!!.jsonObject)

        // 3) Omitted or null manifestCodecs keeps 100% legacy fallback to codecs.
        order(dashAac, flac, "spotify")
        val omitted = audio("track73000000000000004", ""","accept":{"codecs":["flac","aac"],"manifest":true}""")
        assertTrue(omitted["found"]!!.jsonPrimitive.boolean)
        assertEquals(dashAac, omitted.str("extension"))

        val explicitNull = audio("track73000000000000005", ""","accept":{"codecs":["flac","aac"],"manifest":true,"manifestCodecs":null}""")
        assertTrue(explicitNull["found"]!!.jsonPrimitive.boolean)
        assertEquals(dashAac, explicitNull.str("extension"))

        // 4) Empty manifestCodecs=[] refuses DASH FLAC too and falls back to progressive FLAC.
        order(dashFlac, flac, "spotify")
        val emptyDash = audio("track73000000000000006", ""","accept":{"codecs":["flac","aac"],"manifest":true,"manifestCodecs":[]}""")
        assertTrue(emptyDash["found"]!!.jsonPrimitive.boolean)
        assertEquals(flac, emptyDash.str("extension"))
        assertEquals("skipped", asked(emptyDash).first().str("outcome"))
    }

    @Test fun completedScanReusesMediaTokenAcrossRepeatedPollsAndReregistersAfterExpiry() {
        val now = AtomicLong(System.currentTimeMillis())
        mediaClock.set(now::get)
        reopen()

        val secretKey = "00112233445566778899aabbccddeeff"
        val secretIv = "0001020304050607"
        val plain = ByteArray(2048 * 8 + 117) { ((it * 19 + 3) and 0xff).toByte() }.also {
            "fLaC".toByteArray(Charsets.US_ASCII).copyInto(it, 0)
        }
        configureEncryptedMediaUpstream(encryptBlowfish(plain, secretKey, secretIv))

        val enc = install("transform")
        order(enc, "spotify")

        val acceptJson = """{"codecs":["flac"],"manifest":false,"transform":true}"""
        val scanInit = ok("POST", "/v1/audio/scan", """{"track":${track("track74000000000000001")},"accept":$acceptJson}""")
        val scanId = scanInit.str("scanId")
        val firstDone = awaitScan(scanId)
        assertEquals("done", firstDone.str("status"))
        assertTrue(firstDone["found"]!!.jsonPrimitive.boolean)
        val firstToken = firstDone["audio"]!!.jsonObject["stream"]!!.jsonObject.str("mediaToken")
        assertEquals(1, mediaRelay.entryCount())

        // Repeated GET /v1/audio/scan/{scanId} and POST /cancel on completed scan reuse the exact same token.
        repeat(4) {
            val poll = ok("GET", "/v1/audio/scan/$scanId")
            assertEquals(firstToken, poll["audio"]!!.jsonObject["stream"]!!.jsonObject.str("mediaToken"))
        }
        val cancelAfterDone = ok("POST", "/v1/audio/scan/$scanId/cancel")
        assertEquals(firstToken, cancelAfterDone["audio"]!!.jsonObject["stream"]!!.jsonObject.str("mediaToken"))
        assertEquals(1, mediaRelay.entryCount())

        val streamed1 = mediaRequest("GET", "/v1/media/$firstToken")
        assertEquals(200, streamed1.statusCode())
        assertEquals(sha256Hex(plain), sha256Hex(streamed1.body()))

        // Advance clock past expiry -> old token returns 404, next scan poll re-registers a fresh active token.
        now.addAndGet(MediaRelay.DEFAULT_TTL_MS + 10_000L)
        assertEquals(404, mediaRequest("GET", "/v1/media/$firstToken").statusCode())

        val afterExpiry = ok("GET", "/v1/audio/scan/$scanId")
        val renewedToken = afterExpiry["audio"]!!.jsonObject["stream"]!!.jsonObject.str("mediaToken")
        assertNotEquals(firstToken, renewedToken)
        assertEquals(renewedToken, ok("GET", "/v1/audio/scan/$scanId")["audio"]!!.jsonObject["stream"]!!.jsonObject.str("mediaToken"))

        val streamed2 = mediaRequest("GET", "/v1/media/$renewedToken")
        assertEquals(200, streamed2.statusCode())
        assertEquals(sha256Hex(plain), sha256Hex(streamed2.body()))
    }
}

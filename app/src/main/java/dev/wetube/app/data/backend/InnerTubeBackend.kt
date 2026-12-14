package dev.wetube.app.data.backend

import dev.wetube.app.BuildConfig
import dev.wetube.app.core.compactCount
import dev.wetube.app.core.decodeEntities
import dev.wetube.app.core.encodeUrlValue
import dev.wetube.app.core.parseCount
import dev.wetube.app.core.subscriberLabel
import dev.wetube.app.data.auth.AuthStore
import dev.wetube.app.data.model.AudioStream
import dev.wetube.app.data.model.ChannelInfo
import dev.wetube.app.data.model.CaptionSet
import dev.wetube.app.data.model.CaptionTrack
import dev.wetube.app.data.model.Comment
import dev.wetube.app.data.model.CommentPage
import dev.wetube.app.data.model.CommentThreadInfo
import dev.wetube.app.data.model.FeedChip
import dev.wetube.app.data.model.FeedPage
import dev.wetube.app.data.model.FeedShelf
import dev.wetube.app.data.model.FeedBlock
import dev.wetube.app.data.model.HomePage
import dev.wetube.app.data.model.Playback
import dev.wetube.app.data.model.SearchResult
import dev.wetube.app.data.model.StreamFormat
import dev.wetube.app.data.model.TranslationLanguage
import dev.wetube.app.data.model.VideoDetail
import dev.wetube.app.data.model.VideoItem
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import kotlinx.coroutines.sync.withLock
import android.os.SystemClock
import java.io.IOException
import java.net.URLEncoder

/**
 * Direct InnerTube backend — the transport the official client uses.
 *
 * A JSON envelope is POSTed to `youtubei/v1/<endpoint>` with a client identity
 * in `context.client`; the response is a deeply nested renderer tree. We walk
 * that tree as generic JSON instead of binding DTOs, so new fields on
 * YouTube's side do not break deserialization.
 *
 * Two client profiles carry the load, because they are good at different
 * things:
 *
 * | profile      | used for                      | why                              |
 * |--------------|-------------------------------|----------------------------------|
 * | `ANDROID`    | playback                      | plain progressive URLs, no `n`   |
 * | `ANDROID_VR` | anonymous home, channel, next | only client that answers those   |
 * | `WEB`        | signed-in feed, subscriptions | the only surface that takes a    |
 * |              |                               | session (native clients 400 it)  |
 *
 * Fragility is expected: profiles get rotated or gated by YouTube. That is why
 * [TubeBackend] exists and Invidious/Piped remain selectable in Settings.
 */
class InnerTubeBackend(
    private val http: JsonHttp,
    private val region: String,
    private val auth: AuthStore,
) : TubeBackend {

    override val displayName: String = "Direct (InnerTube)"

    /**
     * The account-write transport, built lazily from the same WEB session the
     * signed-in feeds already use.
     *
     * `by lazy` makes it stable for the lifetime of this backend instance: the
     * engine holds one [SyncBackend] reference and the transport closure stays
     * bound to *this* backend's visitor, auth headers and HTTP client. Because
     * [InnerTubeSync] owns only interpretation, this is the single place that
     * re-implements the session envelope, and it mirrors [call]'s WEB branch
     * exactly so a read and a write can never disagree about who is signed in.
     */
    override val sync: SyncBackend by lazy {
        InnerTubeSync(
            display = displayName,
            transport = SyncTransport { path, extra -> postForSync(path, extra) },
            json = http.json,
            // The one line per read that says whether a `2xx` was an account
            // with nothing in it or a body [InnerTubeSync] could not read.
            log = { if (BuildConfig.DEBUG) android.util.Log.d("WeTube", it) },
        )
    }

    private data class Profile(
        val userAgent: String,
        val context: JsonObject,
        /** Numeric id YouTube uses for this client in `X-Youtube-Client-Name`. */
        val clientId: String,
        val version: String,
        /**
         * Whether this client accepts a session. The native clients answer a
         * cookie-bearing request with HTTP 400 `INVALID_ARGUMENT`, so they are
         * never given one; only the web clients can speak for an account.
         */
        val acceptsAuth: Boolean = true,
    )

    // 1.65.10 is deliberate. Older ANDROID_VR builds (1.60.x) now get
    // "Sign in to confirm you're not a bot" for most videos even when the
    // request is otherwise correct, and unversioned or made-up builds are
    // rejected. The inner `userAgent` field is part of the identity too.
    private val vrUa = "com.google.android.apps.youtube.vr.oculus/1.65.10 " +
        "(Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip"

    private val vr = Profile(
        userAgent = vrUa,
        clientId = "28",
        version = "1.65.10",
        acceptsAuth = false,
        context = clientContext(
            name = "ANDROID_VR",
            version = "1.65.10",
            extra = mapOf(
                "androidSdkVersion" to 32,
                "deviceMake" to "Oculus",
                "deviceModel" to "Quest 3",
                "userAgent" to vrUa,
                "osName" to "Android",
                "osVersion" to "12L",
                "timeZone" to "UTC",
                "utcOffsetMinutes" to 0,
            ),
        ),
    )

    /** The user-agent every `WEB` call is sent with. */
    private val webUserAgent = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    /**
     * The client version to ask as until [visitor] has read the live one.
     *
     * A literal is the one thing this app cannot keep true: the site moves on and
     * the number it was written against ages silently. It is kept so the first
     * call — the one that reads the version the site is serving — has something
     * to send; from then on [web] asks as the advertised build.
     */
    private val webFallbackVersion = "2.20240101.00.00"

    /**
     * The web profile: reads and the signed [sync] envelope writes alike.
     *
     * The client version is part of the identity a request is matched against,
     * so it is not something to freeze at the value it had when this was written.
     * [visitor] scrapes the version youtube.com advertises and rebuilds this
     * profile on it, which leaves the pinned literal as what the very first call
     * sends. One writer, under its own lock, so a call sees either the whole old
     * profile or the whole replacement.
     */
    @Volatile
    private var web: Profile = webProfile(webFallbackVersion)

    /** The `WEB` profile that asks as [version]. */
    private fun webProfile(version: String) = Profile(
        userAgent = webUserAgent,
        clientId = "1",
        version = version,
        context = clientContext(name = "WEB", version = version, extra = emptyMap()),
    )

    /**
     * The plain Android client.
     *
     * The safety net for playback: it always seems to hand out one un-ciphered
     * progressive URL (360p) that stays readable for the whole video, so
     * whatever else fails there is something to play. What it does not give is
     * choice — its adaptive tracks are SABR-only (no URL at all), which is why
     * [iosClient] leads.
     *
     * It cannot be combined with cookies: YouTube rejects ANDROID requests that
     * carry a session ("invalid argument"), so [call] skips the auth headers
     * for this profile.
     */
    private val androidClient = Profile(
        userAgent = "com.google.android.youtube/21.02.35 (Linux; U; Android 11) gzip",
        clientId = "3",
        version = "21.02.35",
        acceptsAuth = false,
        context = clientContext(
            name = "ANDROID",
            version = "21.02.35",
            extra = mapOf(
                "androidSdkVersion" to 30,
                "userAgent" to "com.google.android.youtube/21.02.35 (Linux; U; Android 11) gzip",
                "osName" to "Android",
                "osVersion" to "11",
            ),
        ),
    )

    /**
     * The iOS client, and the source of high-resolution playback.
     *
     * The Android clients now hide their adaptive tracks behind SABR — the
     * player response lists 29 of them and not one carries a URL — and the VR
     * client's URLs are throttled by YouTube's JavaScript `n` challenge after a
     * few tens of megabytes. IOS still answers with plain, un-ciphered adaptive
     * URLs for every quality up to 2160p, and those URLs download at full speed
     * because their `n` is already applied. Its identity is fixed (a made-up
     * build is rejected), and like the other native clients it refuses a
     * session, so playback stays anonymous while signed in.
     */
    private val iosUa = "com.google.ios.youtube/20.10.4 " +
        "(iPhone16,2; U; CPU iOS 18_3_1 like Mac OS X)"

    private val iosClient = Profile(
        userAgent = iosUa,
        clientId = "5",
        version = "20.10.4",
        acceptsAuth = false,
        context = clientContext(
            name = "IOS",
            version = "20.10.4",
            extra = mapOf(
                "deviceMake" to "Apple",
                "deviceModel" to "iPhone16,2",
                "osName" to "iPhone",
                "osVersion" to "18.3.1.22D72",
                "userAgent" to iosUa,
            ),
        ),
    )

    /**
     * YouTube binds freshness to a visitor id. Without one, most player calls
     * are answered with a bot challenge no matter how correct the rest of the
     * request is. We cache whatever the last response handed us and fall back
     * to the homepage when a deep link opens the player before any browse call.
     */
    @Volatile
    private var visitorCache: String = ""

    /**
     * The player signature timestamp (`sts`). The desktop player rejects a
     * request that omits it with "The page needs to be reloaded.", and it can
     * only be read from a watch page, so it is cached for an hour at a time.
     */
    @Volatile
    private var stsCache: Int = 0
    @Volatile
    private var stsAt: Long = 0L

    private suspend fun signatureTimestamp(id: String): Int {
        val age = SystemClock.elapsedRealtime() - stsAt
        if (stsCache > 0 && age < 60 * 60 * 1000L) return stsCache
        return runCatching {
            val html = http.getText(
                "https://www.youtube.com/watch?v=${encodeUrlValue(id)}",
                buildMap {
                    put("User-Agent", web.userAgent)
                    put("Accept-Language", "en-US,en;q=0.9")
                    putAll(auth.headers())
                },
            )
            Regex("\"STS\":(\\d{4,8})").find(html)?.groupValues?.get(1)?.toIntOrNull()
        }.getOrNull()?.also {
            stsCache = it
            stsAt = SystemClock.elapsedRealtime()
        } ?: stsCache
    }

    private val visitorLock = kotlinx.coroutines.sync.Mutex()

    private suspend fun visitor(): String {
        visitorCache.takeIf { it.isNotBlank() }?.let { return it }
        return visitorLock.withLock {
            visitorCache.takeIf { it.isNotBlank() } ?: run {
                runCatching {
                    val html = http.getText(
                        "https://www.youtube.com/",
                        buildMap {
                            put("User-Agent", web.userAgent)
                            put("Accept-Language", "en-US,en;q=0.9")
                            putAll(auth.headers())
                        },
                    )
                    // The same response names the client version the site is
                    // running, which is what every later WEB call asks as.
                    webProfileFrom(html)?.let { web = it }
                    Regex("\"visitorData\":\"([^\"]+)\"")
                        .find(html)
                        ?.groupValues
                        ?.get(1)
                        ?.let { java.net.URLDecoder.decode(it, "UTF-8") }
                }.getOrNull().orEmpty().also { visitorCache = it }
            }
        }
    }

    /**
     * The web profile for the version [home] advertises, or null when the
     * response carries no readable version or names the one already in use.
     */
    private fun webProfileFrom(home: String): Profile? {
        val version = clientVersionFrom(home) ?: return null
        return if (version == web.version) null else webProfile(version)
    }

    private fun clientContext(
        name: String,
        version: String,
        extra: Map<String, Any>,
    ): JsonObject = buildJsonObject {
        put("client", buildJsonObject {
            put("clientName", name)
            put("clientVersion", version)
            put("hl", "en")
            put("gl", region)
            extra.forEach { (key, value) ->
                when (value) {
                    is Int -> put(key, value)
                    else -> put(key, value.toString())
                }
            }
        })
    }

    private suspend fun call(
        path: String,
        profile: Profile,
        extra: JsonObject,
        withAuth: Boolean = true,
    ): JsonObject {
        val visitor = visitor()
        val client = profile.context["client"]!!.jsonObject.toMutableMap().apply {
            if (visitor.isNotBlank()) put("visitorData", JsonPrimitive(visitor))
        }
        val payload = buildJsonObject {
            put("context", buildJsonObject { put("client", JsonObject(client)) })
            extra.forEach { (key, value) -> put(key, value) }
        }
        // Signed in, these turn an anonymous call into an account call: YouTube
        // then answers with the user's own feed, subscriptions and age-gated
        // videos instead of the generic surface. Native clients do not accept a
        // session at all, so only the profile itself decides.
        val session = if (withAuth && profile.acceptsAuth) auth.headers() else emptyMap()
        val response = http.postJson(
            "$endpoint/$path?prettyPrint=false",
            payload,
            buildMap {
                put("User-Agent", profile.userAgent)
                put("X-Goog-Api-Format-Version", "2")
                put("X-Youtube-Client-Name", profile.clientId)
                put("X-Youtube-Client-Version", profile.version)
                put("Origin", "https://www.youtube.com")
                if (visitor.isNotBlank()) put("X-Goog-Visitor-Id", visitor)
                putAll(session)
                if (session.isNotEmpty()) put("X-Youtube-Bootstrap-Logged-In", "true")
            },
        )
        response["responseContext"].obj()?.str("visitorData")
            ?.takeIf { it.isNotBlank() }
            ?.let { visitorCache = it }
        return response
    }

    /**
     * The real [SyncTransport] body: one signed WEB request, returned as data.
     *
     * This mirrors the envelope and headers [call] builds instead of calling
     * [call] itself, for two deliberate reasons. [call] throws on a non-2xx and
     * discards the body, while sync needs the status and the body *together*
     * because a sign-in wall is a 2xx body, not a status code. And keeping
     * [call]'s feed behaviour untouched means a change here cannot alter
     * trending, subscriptions or playback.
     *
     * `X-Goog-Api-Key` is intentionally omitted: docs/SYNC_PROTOCOL.md §1 records
     * it as uncertain for writes and the read path does not send it, so adding
     * it would be an unverifiable guess. An [IOException] is mapped to
     * [SyncReply.Unreachable] so the sync class never sees a transport
     * exception; any HTTP answer (including 4xx/5xx) is passed through verbatim
     * for [InnerTubeSync] to classify.
     */
    private suspend fun postForSync(
        path: String,
        extra: JsonObject,
        label: String = "sync",
    ): SyncReply = try {
        val visitor = visitor()
        val client = web.context["client"]!!.jsonObject.toMutableMap().apply {
            if (visitor.isNotBlank()) put("visitorData", JsonPrimitive(visitor))
        }
        val payload = buildJsonObject {
            put("context", buildJsonObject { put("client", JsonObject(client)) })
            extra.forEach { (key, value) -> put(key, value) }
        }
        // Signed in, these turn an anonymous call into an account call; only the
        // WEB profile accepts a session, which is why sync uses it and not the
        // native profiles.
        val session = auth.headers()
        val headers = buildMap {
            put("User-Agent", web.userAgent)
            put("X-Goog-Api-Format-Version", "2")
            put("X-Youtube-Client-Name", web.clientId)
            put("X-Youtube-Client-Version", web.version)
            put("Origin", "https://www.youtube.com")
            if (visitor.isNotBlank()) put("X-Goog-Visitor-Id", visitor)
            putAll(session)
            if (session.isNotEmpty()) put("X-Youtube-Bootstrap-Logged-In", "true")
        }
        val (code, body) = http.postJsonRaw("$endpoint/$path?prettyPrint=false", payload, headers)
        if (BuildConfig.DEBUG) logSignedReply(path, code, extra, body, label)
        SyncReply.Http(code, body)
    } catch (e: IOException) {
        val reason = e.message?.takeIf { it.isNotBlank() } ?: e::class.simpleName ?: "network error"
        SyncReply.Unreachable(reason)
    }

    /**
     * Debug-only trace of one signed request and its answer.
     *
     * A signed call is the one place a non-2xx is *data* rather than a thrown
     * exception: it becomes a sync status or a refused comment, so without this
     * line a failure names no endpoint at all in the log. The body is appended
     * only for a non-2xx, because that is where the server states its reason for
     * refusing; it is truncated, and this never runs in a release build.
     */
    private fun logSignedReply(
        path: String,
        code: Int,
        extra: JsonObject,
        body: String,
        label: String,
    ) {
        val reason = if (code in 200..299) "" else " ${body.take(200)}"
        android.util.Log.d("WeTube", "$label $path ${extra.brief()} -> $code$reason")
    }

    // ---- TubeBackend ----------------------------------------------------

    override suspend fun trending(region: String): List<VideoItem> = trendingPage(region).videos

    /**
     * The plain list API over the same feed [homeFeed] serves.
     *
     * Callers that only want videos (the flat preview list) get them from the
     * block-ordered page, so both entry points read one parser and cannot drift
     * apart.
     */
    override suspend fun trendingPage(region: String, nextPage: String?): FeedPage {
        val page = homeFeed(region, nextPage)
        return FeedPage(videos = page.videos, nextPage = page.nextPage)
    }

    /**
     * One page of the front feed, chips and shelves included.
     *
     * Three request shapes feed this: a first page (`browseId`), a chip switch and
     * a next page — and the last two are *the same* request, a `browse` carrying a
     * `continuation` token. They differ only in what the answer means, so they
     * differ only here, in which token is passed. The chip only exists on the web
     * surface, so its token has no profile tag; continuation tokens carry theirs.
     */
    override suspend fun homeFeed(region: String, nextPage: String?, chip: String?): HomePage {
        // A continuation must be sent back to the same client that produced it:
        // the token is minted per client profile, and the signed-in personal
        // feed only exists on the web surface. The profile therefore travels
        // inside the token rather than being guessed again later.
        if (nextPage != null) {
            val resumed = decodeFeedToken(nextPage) ?: return HomePage()
            return continuation(resumed.profile, resumed.token)
        }

        // Switching chips is the same request as a next page; the answer is a
        // whole new feed rather than an appended page, and it carries no chip bar
        // of its own, so the caller keeps the bar it already has.
        if (chip != null) return continuation(web, chip)

        // Signed in, the account's own recommendations only exist on the web
        // surface; the native home feed would be the anonymous one. Fall back
        // to the anonymous feed if the web response comes back empty.
        if (auth.headers().isNotEmpty()) {
            val personal = runCatching {
                call("browse", web, buildJsonObject { put("browseId", "FEwhat_to_watch") })
            }.getOrNull()
            if (personal != null) {
                val page = personal.homePage(web)
                if (page.blocks.isNotEmpty()) return page
            }
        }
        val response = call("browse", vr, buildJsonObject {
            put("browseId", "FEwhat_to_watch")
        })
        return response.homePage(vr)
    }

    /** Resumes a feed from an opaque continuation token, on its own client. */
    private suspend fun continuation(profile: Profile, token: String): HomePage {
        val response = call("browse", profile, buildJsonObject { put("continuation", token) })
        return response.homePage(profile)
    }

    /**
     * Reads a whole feed answer into a page.
     *
     * The chip bar is read wherever the answer has one: a first page carries it
     * in its header, and a continuation answer carries none — the bar is the
     * account's, and it stays with the screen rather than with the page.
     */
    private fun JsonObject.homePage(profile: Profile): HomePage {
        val entries = feedEntries(this)
        return HomePage(
            // A surface whose renderers this reader does not know (the older
            // native feeds) still gets its videos, as a flat list.
            blocks = if (entries.isEmpty()) {
                videos().map { FeedBlock.Video(it) }
            } else {
                feedBlocks(entries) { it.feedCard() }
            },
            chips = feedChips(this),
            nextPage = feedNextToken(entries)?.let { encodeFeedToken(profile, it) },
        )
    }

    /**
     * The video a card shows, whichever family it belongs to: the web's
     * `lockupViewModel` / `shortsLockupViewModel`, or the `*VideoRenderer`
     * objects the native surfaces still send.
     */
    private fun JsonObject.feedCard(): VideoItem? =
        this["lockupViewModel"].obj()?.toLockupItem()
            ?: this["shortsLockupViewModel"].obj()?.toShortsLockupItem()
            ?: this["videoRenderer"].obj()?.toVideoItem()
            ?: this["compactVideoRenderer"].obj()?.toVideoItem()
            ?: this["videoWithContextRenderer"].obj()?.toVideoItem()
            ?: this["gridVideoRenderer"].obj()?.toVideoItem()
            ?: this["reelItemRenderer"].obj()?.toVideoItem()

    /** A feed page token, tagged with the client profile that minted it. */
    private fun encodeFeedToken(profile: Profile, token: String): String =
        "${profile.clientId}|$token"

    private fun decodeFeedToken(page: String): ProfileToken? {
        val bar = page.indexOf('|')
        if (bar <= 0) return null
        val profile = when (page.substring(0, bar)) {
            web.clientId -> web
            vr.clientId -> vr
            else -> return null
        }
        val token = page.substring(bar + 1)
        return if (token.isBlank()) null else ProfileToken(profile, token)
    }

    private data class ProfileToken(val profile: Profile, val token: String)

    /**
     * The account's own subscriptions feed. Empty without a session, because the
     * anonymous equivalent is just another list of recommendations.
     */
    override suspend fun subscriptions(): List<VideoItem> {
        if (auth.headers().isEmpty()) return emptyList()
        val response = call("browse", web, buildJsonObject {
            put("browseId", "FEsubscriptions")
        })
        return response.videos()
    }

    /**
     * A Shorts feed for the dedicated section.
     *
     * The section follows the same surface the real Shorts tab uses: the reel
     * watch sequence (`reel_watch_sequence`), a vertical, recommendation-driven
     * feed that answers with the signed-in account's clips and keeps going
     * through its own continuation token. That sequence is re-seeded around its
     * opening clip and walked a few pages deep, which is what builds a full
     * feed.
     *
     * If that surface is unavailable, the section falls back to the account's
     * own Shorts shelf in its home feed, then to the `#shorts` hashtag search,
     * and finally to filtering the regular video feed, so it still shows clips.
     */
    override suspend fun shorts(): List<VideoItem> {
        val sequenced = runCatching { shortsSequence() }.getOrDefault(emptyList())
        if (sequenced.isNotEmpty()) {
            if (BuildConfig.DEBUG) {
                android.util.Log.d(
                    "WeTube",
                    "shorts: source=sequence signed=${auth.headers().isNotEmpty()} n=${sequenced.size}",
                )
            }
            return sequenced
        }

        // The account's own Shorts shelf sits inside its personalised home feed
        // (`FEwhat_to_watch`); the anonymous surface has no such shelf. It is
        // not always present, so it is only a fallback for the sequence above.
        val personal = if (auth.headers().isNotEmpty()) {
            runCatching {
                call("browse", web, buildJsonObject { put("browseId", "FEwhat_to_watch") })
                    .shortsLockups()
            }.getOrDefault(emptyList())
        } else {
            emptyList()
        }

        // The `#shorts` hashtag search, whose real clips arrive as
        // `shortsLockupViewModel` cards. Account clips lead; the search fills.
        val search = runCatching {
            call("search", web, buildJsonObject { put("query", "#shorts") })
        }.getOrNull()
        val searched = buildList {
            search?.shortsLockups()?.let(::addAll)
            search?.videos()?.filterTo(this) { it.durationSeconds in 1..61 }
        }

        val merged = (personal + searched).distinctBy { it.id }
        if (BuildConfig.DEBUG) {
            android.util.Log.d(
                "WeTube",
                "shorts: source=fallback signed=${auth.headers().isNotEmpty()} " +
                    "personal=${personal.size} searched=${searched.size} merged=${merged.size}",
            )
        }
        if (merged.isNotEmpty()) return merged.take(40)

        return runCatching {
            call("browse", vr, buildJsonObject { put("browseId", "FEwhat_to_watch") })
                .videos()
                .filter { it.durationSeconds in 1..61 }
        }.getOrDefault(emptyList())
            .distinctBy { it.id }
            .take(40)
    }

    /**
     * The reel watch sequence, walked through a few continuation pages.
     *
     * A fresh sequence ([SHORTS_SEQUENCE_FRESH]) picks the account's opening
     * clip but hands back only that one clip; re-seeding the sequence around
     * that clip's id makes each page come back full. Each response carries its
     * own `continuationEndpoint` token for the next page, so pages are fetched
     * until [SHORTS_SEQUENCE_TARGET] clips are collected, [SHORTS_SEQUENCE_MAX_PAGES]
     * past the first are read, or the sequence ends.
     */
    private suspend fun shortsSequence(): List<VideoItem> {
        val found = LinkedHashMap<String, VideoItem>()

        val fresh = call(
            "reel/reel_watch_sequence",
            web,
            buildJsonObject { put("sequenceParams", SHORTS_SEQUENCE_FRESH) },
        )
        val seeded = fresh.shortsSequenceItems().firstOrNull()
        seeded?.let { found.putIfAbsent(it.id, it) }

        // Re-seeding around a clip is what unlocks full pages; without a clip to
        // seed with, the fresh response is all the sequence will give.
        var response = if (seeded != null) {
            call(
                "reel/reel_watch_sequence",
                web,
                buildJsonObject { put("sequenceParams", sequenceParamsFor(seeded.id)) },
            )
        } else {
            fresh
        }

        var pages = 0
        while (pages < SHORTS_SEQUENCE_MAX_PAGES) {
            val items = response.shortsSequenceItems()
            items.forEach { found.putIfAbsent(it.id, it) }
            if (found.size >= SHORTS_SEQUENCE_TARGET) break
            val token = response.continuationToken() ?: break
            response = call(
                "reel/reel_watch_sequence",
                web,
                buildJsonObject { put("continuation", token) },
            )
            pages++
        }
        return found.values.toList()
    }

    /**
     * Clips in a reel watch sequence response, in order.
     *
     * Each `entries[]` item hides its clip in
     * `command.reelWatchEndpoint`; the id, poster frame and (when the response
     * prefetched the player) the title, channel and view count all live there.
     * Entries that did not prefetch carry no title, which the Shorts screen
     * fills in once the clip resolves.
     */
    private fun JsonObject.shortsSequenceItems(): List<VideoItem> =
        this["entries"].objects().mapNotNull { entry ->
            val reel = entry["command"].obj()?.get("reelWatchEndpoint").obj()
                ?: return@mapNotNull null
            val id = reel.str("videoId")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val details = reel["unserializedPrefetchData"].obj()
                ?.get("playerResponse").obj()
                ?.get("videoDetails").obj()
            VideoItem(
                id = id,
                title = details?.str("title").orEmpty(),
                channelName = details?.str("author").orEmpty(),
                channelId = details?.str("channelId").orEmpty(),
                thumbnail = reel.get("thumbnail").thumbnailUrl()
                    ?: "https://i.ytimg.com/vi/$id/frame0.jpg",
                durationSeconds = 0,
                views = parseCount(details?.str("viewCount").orEmpty()),
                publishedText = "",
                live = false,
            )
        }

    /**
     * The search filters are YouTube's own protobuf message, so this transport is
     * the one that can express them; the encoding lives in [searchParamsFor].
     */
    override val supportsSearchFilters: Boolean = true

    override suspend fun search(query: String, nextPage: String?, filters: SearchFilters): SearchResult {
        val extra = buildJsonObject {
            if (nextPage != null) {
                put("continuation", nextPage)
            } else {
                put("query", query)
                // The filter message belongs to the first page only: the endpoint
                // mints the continuation token out of it, so a later page would
                // have nothing useful to add — and "no filters" adds nothing,
                // rather than sending an empty string the endpoint has to reject.
                filters.toParams().takeIf { it.isNotEmpty() }?.let { put("params", it) }
            }
        }
        val response = call("search", web, extra)
        // The answer is read twice: [videos] is the flat list a caller without a
        // block renderer can still show, and the blocks keep the order the
        // search returned, so its Shorts shelves stay between the video rows.
        val entries = searchEntries(response)
        return SearchResult(
            videos = response.videos(),
            nextPage = feedNextToken(entries),
            blocks = feedBlocks(entries) { it.feedCard() },
        )
    }

    override suspend fun suggestions(query: String): List<String> = runCatching {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val root = http.get(
            "https://suggestqueries.google.com/complete/search?client=firefox&ds=yt&q=$encoded",
            JsonElement.serializer(),
        )
        (root as? JsonArray)?.getOrNull(1)
            ?.let { it.asArray() }
            ?.mapNotNull { it.text() }
            .orEmpty()
    }.getOrDefault(emptyList())

    /**
     * Two player calls for the same video, made at the same time with the same
     * visitor, invalidate each other: YouTube signs each response against one
     * playback session, and the losing response comes back with media URLs that
     * answer 403. The UI can legitimately ask twice (the screen is recreated
     * while a deep link is handled), so collapse concurrent calls for the same
     * id onto the first response instead of racing them.
     */
    private val playerLock = kotlinx.coroutines.sync.Mutex()
    private var playerMemoId: String = ""
    private var playerMemoAt: Long = 0L
    private var playerMemo: JsonObject? = null

    /**
     * The request a caller can leave for its next resolve instead of passing the
     * answer to [video]: see [PlaybackFallback.Inherit].
     *
     * Read under [playerLock] and only by a resolve that inherits, so a prefetch
     * (which passes [PlaybackFallback.Never]) can neither take it nor be turned
     * into a fallback by it.
     */
    private val fallbackRequested = java.util.concurrent.atomic.AtomicBoolean(false)

    override fun forcePlaybackFallback() {
        fallbackRequested.set(true)
    }

    /**
     * Asks YouTube for stream URLs.
     *
     * Client choice is deliberately narrow, and ordered by quality.
     *
     * `IOS` is the source of real resolution: it answers with un-ciphered
     * adaptive URLs for every quality up to 2160p, and those URLs download at
     * full speed (a 77 MB 1080p file end to end) because they carry no
     * throttling token. `ANDROID` and `ANDROID_VR` follow as last resorts, but
     * today both usually answer with no directly playable URL at all (Android's
     * adaptive tracks are SABR-only, and VR is bot-challenged), so IOS is
     * normally the only profile that yields a stream.
     *
     * A recovery may have just had an IOS URL rejected at playback. Every call
     * mints fresh URLs, so the recovery asks IOS again rather than skipping it;
     * what it does change is the short-lived memo, which is bypassed
     * ([fallback] is [PlaybackFallback.Force]) because it is likely to hold
     * exactly the refused URL being retried. A prefetch passes
     * [PlaybackFallback.Never] and is resolved like any ordinary call, whatever
     * a recovery asked for in parallel.
     *
     * Mobile web and desktop web are not used here: they answer with URLs that
     * need a JavaScript `n` challenge solved, which WeTube does not fake.
     */
    private suspend fun playerResponse(id: String, fallback: PlaybackFallback): JsonObject =
        playerLock.withLock {
            val plan = playbackFallbackPlan(fallback, fallbackRequested.getAndSet(false))
            // A request left for the resolve that asked for it is still waiting:
            // put it back, or the next recovery would silently lose it.
            if (plan.keepArmed) fallbackRequested.set(true)
            val memo = playerMemo
            val fresh = SystemClock.elapsedRealtime() - playerMemoAt < 3_000
            if (!plan.fallback && memo != null && playerMemoId == id && fresh) return@withLock memo

            // Native clients reject a request that carries a session ("invalid
            // argument"), so playback is anonymous even while signed in. The
            // session is still used for feeds and subscriptions.
            //
            // IOS answers with the resolution ladder and is normally the only
            // profile that yields a URL. Android and VR follow for the rare
            // video IOS refuses; only VR wants the desktop signature, and
            // reading the watch page for it is not free, so that payload is
            // built only once the others come back empty.
            var answer: JsonObject? = null
            // A refusal carries YouTube's own explanation in
            // `playabilityStatus.reason` — "Sign in to confirm your age", for
            // instance. The first explanation is kept, except that an age wall
            // replaces it whenever it turns up: the player shows the explanation to
            // the viewer and the mature-content filter matches on it, and an age
            // wall becomes an [AgeGateException] instead, which is what tells the
            // player screen the video is worth reopening in YouTube's own web
            // player.
            var refusal: String? = null
            for (profile in playbackProfileOrder()) {
                val attempt = playerFor(profile, id)
                if (attempt.response != null) {
                    answer = attempt.response
                    break
                }
                // An age wall outranks the order: it is the only refusal the app
                // can answer, so it must not be lost because another profile
                // happened to speak first with a reason of its own.
                if (refusal == null || (!isAgeWallMessage(refusal) && isAgeWallMessage(attempt.refusal))) {
                    refusal = attempt.refusal
                }
            }
            val response = answer ?: throw refusalException(refusal)

            playerMemoId = id
            playerMemoAt = SystemClock.elapsedRealtime()
            playerMemo = response
            response
        }

    /**
     * The failure for a resolve that every profile refused.
     *
     * An age wall gets its own type because it is the one refusal the player
     * screen can work around: YouTube streams such a video only to a browser,
     * so the screen reopens it there instead of showing an error. Every other
     * refusal keeps the plain [IOException] that carries YouTube's sentence.
     */
    private fun refusalException(reason: String?): IOException = when {
        reason == null -> IOException("YouTube did not answer the player request.")
        isAgeWallMessage(reason) -> AgeGateException(reason)
        else -> IOException(reason)
    }

    /**
     * One player request for [profile], and what YouTube answered with.
     *
     * The VR body is built here, so its watch-page read happens only when the
     * order actually reaches VR: a playable IOS or Android response ends the
     * loop before this is called. A failed request is logged with its profile
     * name and treated as a miss, so the next profile still gets a turn.
     *
     * A 200 that carries no playable URL is a refusal, and YouTube explains it
     * in `playabilityStatus.reason` — "Sign in to confirm your age" for an
     * age-gated video. That sentence is worth keeping: it is what the viewer
     * should be told instead of a generic failure, and it is the only signal
     * the mature-content filter has to recognise an age-gated video.
     */
    private suspend fun playerFor(
        profile: PlaybackProfile,
        id: String,
    ): PlayerAttempt {
        val (client, body) = when (profile) {
            PlaybackProfile.IOS -> iosClient to playerBody(id)
            PlaybackProfile.ANDROID -> androidClient to playerBody(id)
            PlaybackProfile.VR -> vr to signedPlayerPayload(id)
        }
        val answer = runCatching { call("player", client, body, withAuth = false) }
            .onFailure {
                if (BuildConfig.DEBUG) {
                    android.util.Log.w(
                        "WeTube",
                        "player (${profile.name.lowercase()}) failed: ${it.javaClass.simpleName} ${it.message}",
                    )
                }
            }
            .getOrNull()
            ?: return PlayerAttempt(response = null, refusal = null)
        if (answer.playableUrlCount() > 0) return PlayerAttempt(response = answer, refusal = null)

        val playability = answer["playabilityStatus"].obj()
        val status = playability.str("status")
        val reason = playability.str("reason")
        if (BuildConfig.DEBUG) {
            android.util.Log.w(
                "WeTube",
                "player (${profile.name.lowercase()}) refused $id: status=$status reason=$reason",
            )
        }
        return PlayerAttempt(response = null, refusal = reason)
    }

    /**
     * What one profile answered to a player request.
     *
     * At most one field is set: [response] when the payload carries a playable
     * URL, [refusal] when YouTube offered none and explained why. A refusal can
     * carry no sentence of its own — an empty `playabilityStatus`, or formats
     * that are all ciphered — in which case the caller falls back to its own
     * wording.
     */
    private data class PlayerAttempt(val response: JsonObject?, val refusal: String?)

    /** The minimal player body: one video id and the two content flags. */
    private fun playerBody(id: String): JsonObject = buildJsonObject {
        put("videoId", id)
        put("contentCheckOk", true)
        put("racyCheckOk", true)
    }

    /**
     * One muxed progressive track, for handing to a DLNA renderer.
     *
     * A television cannot pair an adaptive video with an adaptive audio track,
     * so this never returns a `videoOnly`/`audioOnly` entry and never needs the
     * local player's `wetube-merge://` wrapper: the result is one URL that
     * already carries both. A player response still inside the memo's freshness
     * window is free to read, but casting deliberately does not trigger the full
     * IOS ladder — the ANDROID client exists for exactly this case, and answers
     * with one always-playable progressive file in a single request.
     *
     * Both paths share [playerLock]: two player calls for the same video at the
     * same time invalidate each other's media URLs.
     */
    override suspend fun progressive(id: String): StreamFormat? {
        playerLock.withLock { freshMemoProgressive(id) }?.let { return it }

        return playerLock.withLock {
            // Re-check: a concurrent `video()` call may have filled the memo
            // while we waited for the lock.
            freshMemoProgressive(id)
                ?: runCatching { call("player", androidClient, playerBody(id), withAuth = false) }
                    .getOrNull()
                    ?.muxedProgressive()
        }
    }

    /**
     * The muxed track of the memo, when it is for [id] and still young enough
     * for its URLs to be valid. Caller holds [playerLock].
     */
    private fun freshMemoProgressive(id: String): StreamFormat? {
        val memo = playerMemo ?: return null
        if (playerMemoId != id) return null
        if (SystemClock.elapsedRealtime() - playerMemoAt >= 3_000) return null
        return memo.muxedProgressive()
    }

    /**
     * The payload the VR client wants: the base player body plus the watch
     * page's signature timestamp. Reading the watch page is expensive, so this
     * is built only for the last-resort client, never on the happy path.
     */
    private suspend fun signedPlayerPayload(id: String): JsonObject {
        val sts = signatureTimestamp(id)
        return buildJsonObject {
            put("videoId", id)
            put("contentCheckOk", true)
            put("racyCheckOk", true)
            put("playbackContext", buildJsonObject {
                put("contentPlaybackContext", buildJsonObject {
                    put("html5Preference", "HTML5_PREF_WANTS")
                    if (sts > 0) put("signatureTimestamp", sts)
                })
            })
        }
    }

    override suspend fun video(id: String, fallback: PlaybackFallback): VideoDetail {
        val response = playerResponse(id, fallback)

        val status = response["playabilityStatus"].obj()?.str("status")
        if (status != "OK") {
            val reason = response["playabilityStatus"].obj()?.str("reason")
            if (BuildConfig.DEBUG) {
                android.util.Log.w("WeTube", "video $id playability=$status reason=$reason")
            }
            throw IOException(reason ?: "This video is not playable ($status).")
        }

        val details = response["videoDetails"].obj()
        val streaming = response["streamingData"].obj()

        if (BuildConfig.DEBUG) {
            android.util.Log.d(
                "WeTube",
                "video $id: ${streaming?.get("formats").objects().size ?: 0} muxed, " +
                    "${streaming?.get("adaptiveFormats").objects().size ?: 0} adaptive",
            )
        }
        val muxed = streaming?.get("formats").objects().mapNotNull { it.toFormat(audio = false) }

        val adaptive = streaming?.get("adaptiveFormats").objects()
        val videoOnly = adaptive
            .filter { it.str("mimeType")?.startsWith("video/") == true }
            .mapNotNull { it.toFormat(audio = false) }
        val audioFormats = adaptive.filter { it.str("mimeType")?.startsWith("audio/") == true }
        val audioOnly = audioFormats.mapNotNull { it.toFormat(audio = true) }
        val audioStreams = audioFormats.toAudioStreams()

        val lengthSeconds = details?.str("lengthSeconds")?.toIntOrNull() ?: 0
        val live = details?.str("isLiveContent")?.toBoolean() == true

        // A live stream only exists as an adaptive manifest, so it keeps its
        // HLS URL. A recorded video keeps its per-quality streams instead —
        // that is what the quality picker drives — so its manifest is dropped.
        val hls = streaming?.str("hlsManifestUrl")
            ?.takeIf { it.isNotBlank() && (live || videoOnly.isEmpty()) }

        val item = VideoItem(
            id = id,
            title = details?.str("title").orEmpty(),
            channelName = details?.str("author").orEmpty(),
            channelId = details?.str("channelId").orEmpty(),
            thumbnail = details?.get("thumbnail").thumbnailUrl()
                ?: "https://i.ytimg.com/vi/$id/hqdefault.jpg",
            durationSeconds = lengthSeconds,
            views = details?.str("viewCount")?.toLongOrNull() ?: 0,
            publishedText = "",
            live = live,
        )

        // One extra request fills in the fields the player response omits:
        // likes, subscriber count, publish date, description and related items.
        val watch = runCatching { call("next", vr, buildJsonObject { put("videoId", id) }) }
            .getOrNull()

        val likes = watch?.findAll("likeButtonRenderer")
            ?.firstOrNull()
            ?.let { (it["likeCount"] as? JsonPrimitive)?.longOrNull }
            ?: 0L

        val subscribers = watch?.findAll("subscriberCountText")
            ?.firstOrNull()
            ?.text()
            .orEmpty()

        val description = details?.str("shortDescription").orEmpty().ifBlank {
            watch?.findAll("attributedDescription")
                ?.firstOrNull()
                ?.str("content")
                .orEmpty()
        }

        val publishText = watch?.findAll("dateText")
            ?.firstOrNull()
            ?.text()
            ?.removePrefix("Published on ")
            ?.removePrefix("Streamed live on ")
            ?.removePrefix("Premiered ")

        val related = watch?.videos()
            .orEmpty()
            .filter { it.id != id }

        return VideoDetail(
            item = item.copy(publishedText = publishText.orEmpty()),
            description = description,
            likes = likes,
            subscribersText = subscriberLabel(subscribers),
            playback = Playback(
                muxed = muxed,
                videoOnly = videoOnly,
                audioOnly = audioOnly,
                hls = hls,
                audioStreams = audioStreams,
            ),
            related = related,
            isLive = live,
            captions = response.captionSet(),
            comments = watch?.commentThreadInfo() ?: CommentThreadInfo(),
        )
    }

    override suspend fun channel(id: String): ChannelInfo {
        val response = call("browse", vr, buildJsonObject { put("browseId", id) })

        // Depending on the surface, channel identity arrives either in
        // `metadata.channelMetadataRenderer` or in the tabbed page header.
        val meta = response["metadata"].obj()?.get("channelMetadataRenderer").obj()
        val header = response["header"].obj()?.get("c4TabbedHeaderRenderer").obj()

        return ChannelInfo(
            id = meta?.str("externalId") ?: header?.str("channelId") ?: id,
            name = meta?.str("title") ?: header?.str("title").orEmpty(),
            avatar = (meta?.get("avatar") ?: header?.get("avatar")).thumbnailUrl().orEmpty(),
            banner = (meta?.get("banner") ?: header?.get("banner")).thumbnailUrl().orEmpty(),
            description = meta?.str("description").orEmpty(),
            subscribersText = subscriberLabel(
                response.findAll("subscriberCountText").firstOrNull()?.text().orEmpty(),
            ),
            videos = response.videos(),
        )
    }

    override suspend fun comments(id: String): List<Comment> {
        val watch = commentsWatch(id) ?: return emptyList()
        val token = watch.commentThreadInfo().continuation
        if (token.isBlank()) return emptyList()
        return commentsPage(token).comments
    }

    override suspend fun commentThread(id: String): CommentThreadInfo =
        commentsWatch(id)?.commentThreadInfo() ?: CommentThreadInfo()

    override suspend fun commentsPage(token: String): CommentPage {
        if (token.isBlank()) return CommentPage()
        val response = commentsPageBody(token) ?: return CommentPage()
        return response.toCommentPage()
    }

    /**
     * The watch response the thread is read from.
     *
     * With a session this is the signed WEB envelope rather than the native
     * `vr` profile the rest of the watch page uses, and the difference is not
     * cosmetic: a signed-out answer carries no like commands and no like state,
     * so the native profile can describe a thread but cannot act on one. Read
     * through the session, a comment row knows whether it is already liked, and
     * the page hands out the parameters a like or a reply needs.
     *
     * A signed watch naming no comment panel falls back to the native profile,
     * so a surface that answers differently cannot leave the sheet empty.
     */
    private suspend fun commentsWatch(id: String): JsonObject? {
        if (signedIn()) {
            val reply = postForSync(
                "next",
                buildJsonObject { put("videoId", id) },
                label = "comments",
            )
            val signed = (reply as? SyncReply.Http)?.let { parsed(it.body) }
            if (signed != null && signed.commentThreadInfo().continuation.isNotBlank()) return signed
        }
        return call("next", vr, buildJsonObject { put("videoId", id) })
    }

    /**
     * One page of comments, from the surface that minted the token.
     *
     * The signed surface is asked first when there is a session and the native
     * profile second, because a token minted before signing in belongs to the
     * native profile and answering it with nothing would read as an empty
     * thread rather than as the wrong surface.
     */
    private suspend fun commentsPageBody(token: String): JsonObject? {
        if (signedIn()) {
            val reply = postForSync(
                "next",
                buildJsonObject { put("continuation", token) },
                label = "comments",
            )
            val signed = (reply as? SyncReply.Http)?.let { parsed(it.body) }
            if (signed != null && signed.hasComments()) return signed
        }
        return call("next", vr, buildJsonObject { put("continuation", token) })
    }

    /**
     * Whether a page carries any comment at all.
     *
     * A first page says so with thread renderers, but a replies page lists bare
     * view models bound to entities instead, so both are accepted — otherwise a
     * replies page would be discarded as empty and the thread would silently
     * fall back to a profile that minted no token.
     */
    private fun JsonObject.hasComments(): Boolean =
        findAll("commentThreadRenderer").isNotEmpty() || commentEntities(this).isNotEmpty()

    /** A page in whichever shape the surface answered in. */
    private fun JsonObject.toCommentPage(): CommentPage = commentPageFrom { it.toComment() }

    override val commentComposer: CommentComposer = CommentWriter()

    override val commentReactions: CommentReactions = CommentReactor()

    /**
     * Writes a comment as the selected account.
     *
     * This rides the same signed WEB envelope sync uses, for the same reason:
     * the native client profiles refuse a session outright, and a comment is
     * nothing but a session's opinion. The answer is read as data rather than
     * trusted by status code, because YouTube accepts the request and then
     * explains in the body why it will not create the comment.
     */
    private inner class CommentWriter : CommentComposer {
        override suspend fun post(videoId: String, text: String) = sendWrite(
            "comment/create_comment",
            buildJsonObject {
                put("commentText", text)
                put("createCommentParams", createCommentParams(videoId))
            },
            label = "comment",
        )
    }

    /**
     * Liking and replying, sent the way a comment is sent.
     *
     * Both take the parameter YouTube handed out with the comment and hand it
     * back unchanged: it names the comment, the video and the page's sort, so
     * only the server's own copy of it is accepted. Nothing here is derived
     * from the model, which is why a signed-out page — offering no such
     * parameters — cannot be made to like anything.
     */
    private inner class CommentReactor : CommentReactions {
        override suspend fun like(action: String) = sendWrite(
            "comment/perform_comment_action",
            commentLikeBody(action),
            label = "comment like",
        )

        override suspend fun reply(params: String, text: String) = sendWrite(
            "comment/create_comment_reply",
            commentReplyBody(params, text),
            label = "comment reply",
        )
    }

    /**
     * Sends one comment write and returns only once YouTube accepted it.
     *
     * The status code decides nothing: the same `200` covers both a created
     * comment and a refused one, so the body is read as data and the server's
     * own sentence is what the caller is given. [label] is what the log calls
     * the write, which is the only trace a refusal leaves besides "-> 200".
     */
    private suspend fun sendWrite(path: String, body: JsonObject, label: String) {
        val reply = postForSync(path, body, label)
        val (code, raw) = when (reply) {
            is SyncReply.Unreachable -> throw IOException(reply.reason)
            is SyncReply.Http -> reply.code to reply.body
        }
        // A non-2xx has no action to read, but its body still carries the
        // server's sentence, so it is parsed the same way and only the fallback
        // wording differs.
        val result = parsed(raw)?.let(::commentPostResult)
        if (BuildConfig.DEBUG) {
            android.util.Log.d(
                "WeTube",
                "$label answered $code: " + when (result) {
                    is CommentPost.Posted -> "created"
                    is CommentPost.Refused -> "refused (${result.reason})"
                    null -> "unreadable body ${raw.take(200)}"
                },
            )
        }
        when {
            result is CommentPost.Refused -> throw CommentRefusedException(result.reason)
            result is CommentPost.Posted -> Unit
            code in 200..299 -> throw CommentRefusedException(
                "YouTube did not accept the comment.",
            )
            else -> throw CommentRefusedException("YouTube answered $code.")
        }
    }

    /** Whether a session is attached, i.e. whether an ask can be this account's. */
    private suspend fun signedIn(): Boolean = auth.headers().isNotEmpty()

    /** A response body as a JSON object, or `null` when it is not one. */
    private fun parsed(body: String): JsonObject? =
        runCatching { Json.parseToJsonElement(body).obj() }.getOrNull()

    /**
     * The comment entry point in a watch response. Its header carries the
     * comment count and the sort menu, and its content holds the continuation
     * token for the first page of the default ("Top") sort.
     *
     * The panel is named differently by surface — the native profile calls it
     * `comment-item-section`, the web one `engagement-panel-comments-section` —
     * so both are accepted here rather than one being picked by caller.
     */
    private fun JsonObject.commentThreadInfo(): CommentThreadInfo {
        val panel = findAll("engagementPanelSectionListRenderer")
            .firstOrNull { it.str("panelIdentifier") in COMMENT_PANELS }
            ?: return CommentThreadInfo()

        val header = panel["header"].obj()
            ?.get("engagementPanelTitleHeaderRenderer").obj()

        val content = panel["content"].obj()
        val top = content?.get("sectionListRenderer").obj()
            ?.get("continuations").objects()
            ?.firstOrNull()
            ?.get("reloadContinuationData").obj()
            ?.str("continuation")
            ?: content?.get("continuationItemRenderer").obj()
                ?.get("continuationEndpoint").obj()
                ?.get("continuationCommand").obj()
                ?.str("token")
                .orEmpty()

        val newest = header?.get("menu").obj()
            ?.get("sortFilterSubMenuRenderer").obj()
            ?.get("subMenuItems").objects()
            ?.firstOrNull { it["title"].text()?.equals("Newest", ignoreCase = true) == true }
            ?.get("continuation").obj()
            ?.get("reloadContinuationData").obj()
            ?.str("continuation")
            .orEmpty()

        return CommentThreadInfo(
            continuation = top,
            newestContinuation = newest,
            // The header prints a localised label ("1,234", "222.0K"); compact
            // it here so every surface (player chip, comments sheet, Shorts
            // rail) shows the same "1.2K"/"222K" style.
            countText = compactCountLabel(header?.get("contextualInfo").text().orEmpty()),
        )
    }

    private fun JsonObject.toComment(): Comment? {
        val renderer = this["comment"].obj()?.get("commentRenderer").obj() ?: return null
        val text = renderer["contentText"].text()?.trim().orEmpty()
        if (text.isBlank()) return null

        val actions = renderer["actionButtons"].obj()
            ?.get("commentActionButtonsRenderer").obj()
        val likeLabel = actions?.get("likeButton").obj()
            ?.get("toggleButtonRenderer").obj()
            ?.get("accessibilityData").obj()
            ?.get("accessibilityData").obj()
            ?.str("label")

        return Comment(
            author = renderer["authorText"].text().orEmpty(),
            avatar = renderer["authorThumbnail"].thumbnailUrl().orEmpty(),
            text = text,
            likes = parseCount(renderer["voteCount"].text().orEmpty().ifBlank { likeLabel.orEmpty() }),
            publishedText = renderer["publishedTimeText"].text().orEmpty(),
            replyCount = parseCount(
                actions?.get("replyButton").obj()
                    ?.get("buttonRenderer").obj()
                    ?.get("text").text().orEmpty(),
            ).toInt(),
            id = renderer.str("commentId").orEmpty(),
        )
    }

    override suspend fun related(id: String): List<VideoItem> = runCatching {
        call("next", vr, buildJsonObject { put("videoId", id) })
            .videos()
            .filter { it.id != id }
    }.getOrDefault(emptyList())

    // ---- JSON walking ---------------------------------------------------

    /**
     * Subtitle tracks from a player response.
     *
     * The Android client is asked first for playback, and it is also the client
     * that still returns usable (non-PoToken-gated) subtitle URLs. When a video
     * carries no translation list, the menu simply offers the original tracks.
     */
    private fun JsonObject.captionSet(): CaptionSet {
        val renderer = this["captions"].obj()
            ?.get("playerCaptionsTracklistRenderer").obj()
            ?: return CaptionSet()

        val tracks = renderer["captionTracks"].objects().mapNotNull { track ->
            val url = track.str("baseUrl")?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val code = track.str("languageCode").orEmpty().ifBlank { "und" }
            CaptionTrack(
                languageCode = code,
                name = track["name"].text()?.takeIf { it.isNotBlank() } ?: code,
                baseUrl = url,
                autoGenerated = track.str("kind") == "asr",
            )
        }

        val translations = renderer["translationLanguages"].objects().mapNotNull { language ->
            val code = language.str("languageCode") ?: return@mapNotNull null
            TranslationLanguage(
                languageCode = code,
                name = language["languageName"].text()?.takeIf { it.isNotBlank() } ?: code,
            )
        }

        return CaptionSet(tracks = tracks, translations = translations)
    }

    /** Progressively downloadable tracks (a URL, not a cipher) in a player response. */
    private fun JsonObject.playableUrlCount(): Int {
        val data = this["streamingData"].obj() ?: return 0
        val tracks = data["formats"].objects() + data["adaptiveFormats"].objects()
        return tracks.count { !it.str("url").isNullOrBlank() }
    }

    /**
     * Video cards, in the order the page lists them.
     *
     * Two card families exist: the older `*VideoRenderer` objects used by the
     * native surfaces, and the web's `lockupViewModel` cards. Walking the tree
     * once keeps the feed order instead of grouping by renderer name.
     */
    private fun JsonObject.videos(): List<VideoItem> {
        val found = ArrayList<VideoItem>()

        fun walk(element: JsonElement) {
            when (element) {
                is JsonObject -> element.forEach { (key, value) ->
                    val item = when (key) {
                        "compactVideoRenderer", "videoRenderer", "videoWithContextRenderer",
                        "gridVideoRenderer", "reelItemRenderer",
                        -> (value as? JsonObject)?.toVideoItem()

                        "lockupViewModel" -> (value as? JsonObject)?.toLockupItem()

                        else -> null
                    }
                    if (item != null) found.add(item)
                    walk(value)
                }

                is JsonArray -> element.forEach(::walk)
                else -> Unit
            }
        }

        walk(this)
        return found.distinctBy { it.id }
    }

    /** Web Shorts shelf cards (`shortsLockupViewModel`), in page order. */
    private fun JsonObject.shortsLockups(): List<VideoItem> {
        val found = ArrayList<VideoItem>()

        fun walk(element: JsonElement) {
            when (element) {
                is JsonObject -> element.forEach { (key, value) ->
                    if (key == "shortsLockupViewModel") {
                        (value as? JsonObject)?.toShortsLockupItem()?.let(found::add)
                    }
                    walk(value)
                }

                is JsonArray -> element.forEach(::walk)
                else -> Unit
            }
        }

        walk(this)
        return found.distinctBy { it.id }
    }

    /**
     * A Shorts card. The clip id lives in the reel endpoint, the title and view
     * count in the overlay, and the poster frame in the thumbnail view model.
     * The card carries no channel name or length, so the Shorts screen fills the
     * channel in from the player response once the clip starts.
     */
    private fun JsonObject.toShortsLockupItem(): VideoItem? {
        val reel = this["onTap"].obj()
            ?.get("innertubeCommand").obj()
            ?.get("reelWatchEndpoint").obj()
        val videoId = reel?.str("videoId")
            ?: str("entityId")?.removePrefix("shorts-shelf-item-")?.takeIf { it.isNotBlank() }
            ?: return null

        val overlay = this["overlayMetadata"].obj()
        val title = overlay?.get("primaryText").obj()?.str("content")
            ?.takeIf { it.isNotBlank() }
            ?: str("accessibilityText")?.substringBefore(" - play Short").orEmpty()
        val thumbnail = this["thumbnailViewModel"].obj()
            ?.get("thumbnailViewModel").obj()
            ?.get("image").thumbnailUrl()
            ?: reel?.get("thumbnail").thumbnailUrl()

        return VideoItem(
            id = videoId,
            title = title,
            channelName = "",
            channelId = "",
            thumbnail = thumbnail ?: "https://i.ytimg.com/vi/$videoId/frame0.jpg",
            durationSeconds = 0,
            views = parseCount(overlay?.get("secondaryText").obj()?.str("content").orEmpty()),
            publishedText = "",
            live = false,
        )
    }

    /**
     * A web lockup card ("lockupViewModel"). It carries its video id in
     * `contentId` and its metadata in `lockupMetadataViewModel`.
     */
    private fun JsonObject.toLockupItem(): VideoItem? {
        val type = str("contentType").orEmpty()
        if (!type.endsWith("VIDEO") && !type.endsWith("SHORTS")) return null

        val videoId = str("contentId")?.takeIf { it.isNotBlank() } ?: return null
        val meta = this["metadata"].obj()?.get("lockupMetadataViewModel").obj() ?: return null
        val title = meta["title"].text()?.takeIf { it.isNotBlank() } ?: return null

        val texts = meta["metadata"].obj()
            ?.get("contentMetadataViewModel").obj()
            ?.get("metadataRows").objects()
            .flatMap { it["metadataParts"].objects() }
            .mapNotNull { it["text"].text() }

        val channelName = texts.firstOrNull().orEmpty()
        val viewsText = texts.firstOrNull { it.contains("view", ignoreCase = true) }.orEmpty()
        val published = texts.firstOrNull { it.contains("ago", ignoreCase = true) }.orEmpty()

        val thumbnail = this["contentImage"].obj()
            ?.get("thumbnailViewModel").obj()
            ?.get("image").thumbnailUrl()
            ?: meta["image"].thumbnailUrl()

        val overlays = this["contentImage"].obj()
            ?.get("thumbnailViewModel").obj()
            ?.get("overlays").objects()
            .orEmpty()
        val badgeText = overlays
            .flatMap { it["thumbnailBottomOverlayViewModel"].obj()?.get("badges").objects().orEmpty() }
            .mapNotNull { it["thumbnailBadgeViewModel"].obj()?.str("text") }
            .joinToString(" ")

        return VideoItem(
            id = videoId,
            title = title,
            channelName = channelName,
            channelId = meta.findAll("browseEndpoint").firstOrNull()?.str("browseId").orEmpty(),
            thumbnail = thumbnail ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg",
            durationSeconds = overlays
                .mapNotNull { it["thumbnailBottomOverlayViewModel"].obj() }
                .flatMap { it["badges"].objects() }
                .mapNotNull { it["thumbnailBadgeViewModel"].obj()?.str("text") }
                .map(::parseLength)
                .firstOrNull { it > 0 } ?: 0,
            views = parseCount(viewsText),
            publishedText = published,
            live = badgeText.contains("LIVE", ignoreCase = true) ||
                viewsText.contains("watching", ignoreCase = true),
        )
    }

    private fun JsonObject.toVideoItem(): VideoItem? {
        val videoId = str("videoId") ?: str("contentId") ?: return null
        if (videoId.isBlank()) return null

        val title = (this["title"] ?: this["headline"]).text() ?: return null
        if (title.isBlank()) return null

        val byline = this["longBylineText"] ?: this["shortBylineText"] ?: this["ownerText"]
        val channelId = this["navigationEndpoint"].obj()
            ?.get("browseEndpoint").obj()?.str("browseId")
            ?: byline.obj()?.get("runs").objects().firstOrNull()
                ?.get("navigationEndpoint").obj()
                ?.get("browseEndpoint").obj()?.str("browseId")
            ?: ""

        val viewText = (this["viewCountText"] ?: this["shortViewCountText"]).text().orEmpty()
        val published = this["publishedTimeText"].text().orEmpty()
        val badgeText = this["badges"].text().orEmpty()

        return VideoItem(
            id = videoId,
            title = title,
            channelName = byline.text().orEmpty(),
            channelId = channelId,
            thumbnail = (this["thumbnail"] ?: this["channelThumbnail"]).thumbnailUrl()
                ?: "https://i.ytimg.com/vi/$videoId/hqdefault.jpg",
            durationSeconds = parseLength(this["lengthText"].text()),
            views = parseCount(viewText),
            publishedText = published,
            live = badgeText.contains("LIVE", ignoreCase = true) ||
                viewText.contains("watching", ignoreCase = true),
        )
    }

    /**
     * The best muxed progressive track in a player response, or `null`.
     *
     * Only `streamingData.formats` is considered; `adaptiveFormats` are
     * single-purpose tracks a renderer cannot pair on its own. H.264/AAC is
     * preferred and the pick caps at 1080p, because that is what consumer
     * televisions decode in hardware. A rare progressive file that only exists
     * above the cap is still accepted rather than refusing to cast.
     */
    private fun JsonObject.muxedProgressive(): StreamFormat? {
        val muxed = get("streamingData").obj()?.get("formats").objects()
            .mapNotNull { it.toFormat(audio = false) }
            .filter { it.url.isNotBlank() }
        if (muxed.isEmpty()) return null

        val mp4 = muxed.filter { it.mime == "video/mp4" }
        val capped = (mp4.ifEmpty { muxed }).filter { it.height in 1..1080 }
        return (capped.ifEmpty { mp4.ifEmpty { muxed } }).maxByOrNull { it.height }
    }

    /**
     * Every dub in an `adaptiveFormats` audio list, one row per `audioTrack.id`.
     *
     * YouTube serves each language as a separate audio format; the ones without
     * an `audioTrack` belong to a video with a single audio track, and they are
     * left out so such a video keeps resolving exactly as it always has. A dub
     * arrives once per container and bitrate, so the rows are keyed by
     * `audioTrack.id` and the best copy (MP4 first, because hardware decoders
     * are near-universal, then the highest bitrate) speaks for it.
     *
     * The first row is the original: YouTube lists it before its dubs and does
     * not always flag it, and [AudioStream.original] is the last fallback the
     * default-pick rule has.
     */
    private fun List<JsonObject>.toAudioStreams(): List<AudioStream> {
        val byId = LinkedHashMap<String, Pair<Long, AudioStream>>()
        for (format in this) {
            val track = format["audioTrack"].obj() ?: continue
            val id = track.str("id").orEmpty()
            if (id.isBlank()) continue
            val url = format.str("url")?.takeIf { it.isNotBlank() } ?: continue
            val mime = format.str("mimeType").orEmpty().substringBefore(';').trim()
            val bitrate = (format["bitrate"] as? JsonPrimitive)?.longOrNull ?: 0L
            val stream = AudioStream(
                url = url,
                mime = mime,
                languageCode = id.substringBefore('.'),
                displayName = track.str("displayName").orEmpty(),
                isDefault = track.str("audioIsDefault")?.toBoolean() == true,
            )
            val kept = byId[id]
            if (kept == null || betterCopy(bitrate, mime, kept.first, kept.second.mime)) {
                byId[id] = bitrate to stream
            }
        }
        return byId.values.mapIndexed { index, (_, stream) -> stream.copy(original = index == 0) }
    }

    /** Whether a dub copy of [bitrate]/[mime] beats the one already kept. */
    private fun betterCopy(
        bitrate: Long,
        mime: String,
        keptBitrate: Long,
        keptMime: String,
    ): Boolean {
        val mp4 = mime.startsWith("audio/mp4")
        val keptMp4 = keptMime.startsWith("audio/mp4")
        if (mp4 != keptMp4) return mp4
        return bitrate > keptBitrate
    }

    private fun JsonObject.toFormat(audio: Boolean): StreamFormat? {
        val url = str("url") ?: return null
        val mime = str("mimeType").orEmpty()
        val label = if (audio) {
            str("audioQuality")?.removePrefix("AUDIO_QUALITY_")?.lowercase() ?: "audio"
        } else {
            str("qualityLabel") ?: str("quality") ?: "video"
        }
        return StreamFormat(
            url = url,
            label = label,
            mime = mime.substringBefore(';').trim(),
            bitrate = (this["bitrate"] as? JsonPrimitive)?.longOrNull ?: 0L,
            height = (this["height"] as? JsonPrimitive)?.intOrNull ?: 0,
            audio = audio || mime.startsWith("audio/"),
        )
    }

    /** Pagination token, wherever the tree put it. */
    private fun JsonObject.continuationToken(): String? =
        findAll("continuationCommand").firstOrNull()?.str("token")

    private fun parseLength(text: String?): Int = parseDurationLabel(text)

    /** Leaves non-numeric labels ("Comments are turned off") untouched. */
    private fun compactCountLabel(text: String): String =
        if (text.any { it.isDigit() }) compactCount(parseCount(text)) else text

    private companion object {
        const val endpoint = "https://www.youtube.com/youtubei/v1"

        /**
         * The seed for a fresh reel watch sequence (protobuf, percent-encoded).
         * The web Shorts surface answers this with the first clip plus the
         * continuation token for the rest of the feed.
         */
        const val SHORTS_SEQUENCE_FRESH = "CA8%3D"

        /** Sequence pages read per Shorts load, past the initial entry. */
        const val SHORTS_SEQUENCE_MAX_PAGES = 3

        /** Clips to collect before the Shorts feed is considered full. */
        const val SHORTS_SEQUENCE_TARGET = 24
    }
}

// ---- site identity ------------------------------------------------------
//
// The homepage renders the identity the rest of the site is currently served
// under: the visitor id the account-less surfaces hand back, and the client
// version every WEB call asks as. Both are read from that page rather than
// written down here, because a literal is the one kind of identity this app
// cannot keep true.

/**
 * The `WEB` client version a youtube.com response advertises, or null when the
 * body carries none.
 *
 * The homepage renders it exactly once, in the config block it embeds, so what
 * is found here is the build the site itself is running.
 */
internal fun clientVersionFrom(home: String): String? =
    Regex("\"INNERTUBE_CLIENT_VERSION\":\"([^\"]+)\"")
        .find(home)
        ?.groupValues
        ?.get(1)
        ?.takeIf { it.isNotBlank() }

// ---- feed readers -------------------------------------------------------
//
// The walkers below turn one `browse` answer into Home's page. They are pure and
// take the card reader as a parameter, so the order of a page, the split between
// rows and shelves and the pick of a next-page token can be pinned by a test
// against a fabricated fixture rather than only against a live account.

/**
 * The ordered entries of a feed answer.
 *
 * A first page lists them in `richGridRenderer.contents`. Both continuation
 * answers instead wrap them in `onResponseReceivedActions[0]`: a chip switch
 * under `reloadContinuationItemsCommand` (it replaces the page) and a next page
 * under `appendContinuationItemsAction` (it adds to it). Either way it is one
 * `continuationItems` list of the same entries, so one reader serves all three.
 */
internal fun feedEntries(body: JsonObject): List<JsonObject> {
    val fromAction = body.findArray("continuationItems")?.objects().orEmpty()
    if (fromAction.isNotEmpty()) return fromAction
    val grid = body.findObject("richGridRenderer") ?: return emptyList()
    return (grid["contents"] as? JsonArray)?.objects().orEmpty()
}

/**
 * The ordered entries of a search answer.
 *
 * Both pages say the same thing in different places. A first page lists its
 * groups in the primary column's `sectionListRenderer`; a continuation appends
 * them under `onResponseReceivedCommands[0].appendContinuationItemsAction`. Each
 * group is an `itemSectionRenderer` wrapping its cards, so the wrappers are
 * flattened away and what is left is one list in the order the search sent it —
 * videos, channel shelves and Shorts shelves interleaved as they appear.
 */
internal fun searchEntries(body: JsonObject): List<JsonObject> {
    val sections = body.findArray("continuationItems")?.objects().orEmpty()
        .ifEmpty {
            (body.findObject("sectionListRenderer")?.get("contents") as? JsonArray)
                ?.objects()
                .orEmpty()
        }
    return sections.flatMap { section ->
        (section["itemSectionRenderer"].obj()?.get("contents") as? JsonArray)
            ?.objects()
            ?: listOf(section)
    }
}

/**
 * The page's entries as blocks, in the order the feed gave them.
 *
 * An entry this app cannot show — a Playables card, a statement banner, the
 * terminator — is skipped rather than left as an empty row, and a video is shown
 * once even when the page repeats it: a shelf may re-feature a video that also
 * has its own row, and two list entries with the same key would crash the list.
 *
 * [card] reads one entry's card, injected so this ordering is testable without a
 * transport.
 */
internal fun feedBlocks(
    entries: List<JsonObject>,
    card: (JsonObject) -> VideoItem?,
): List<FeedBlock> {
    val blocks = ArrayList<FeedBlock>(entries.size)
    val seen = HashSet<String>()
    for (entry in entries) {
        val single = feedEntryCard(entry, card)
        if (single != null) {
            if (seen.add(single.id)) blocks += FeedBlock.Video(single)
            continue
        }
        val shelf = feedShelf(entry, card) ?: continue
        val items = shelf.items.filter { seen.add(it.id) }
        if (items.isNotEmpty()) blocks += FeedBlock.Shelf(shelf.copy(items = items))
    }
    return blocks
}

/**
 * The single card an entry shows, or `null` when the entry is a video row at all.
 *
 * A row of the feed (`richItemRenderer`), a card inside a section (YouTube's
 * `brandVideoSingletonRenderer`), or a bare card on surfaces that do not wrap
 * their entries.
 */
internal fun feedEntryCard(entry: JsonObject, card: (JsonObject) -> VideoItem?): VideoItem? {
    val section = entry["richSectionRenderer"].obj()?.get("content") as? JsonObject
        ?: return (entry["richItemRenderer"].obj()?.get("content") as? JsonObject)?.let(card)
            ?: card(entry)
    return card(section)
        ?: section["brandVideoSingletonRenderer"].obj()?.get("content").obj()?.let(card)
}

/**
 * A titled row of cards, or `null` when the entry is not a shelf.
 *
 * Three shapes answer to "shelf": the account's own `richShelfRenderer`, the
 * web's `gridShelfViewModel` (which is what a search puts its Shorts rows in),
 * and a search's plain `shelfRenderer`, whose cards sit one level down inside
 * the list renderer that holds them. They differ only in where the title, the
 * cards and the brand icon are kept.
 *
 * [FeedShelf.isShorts] is decided by the brand icon YouTube puts on the shelf —
 * an `iconType` on the native shape, an image source on the web one — never by
 * the title: titles are localised, so the same shelf reads "Shorts" in one
 * language and something else in the next.
 */
internal fun feedShelf(entry: JsonObject, card: (JsonObject) -> VideoItem?): FeedShelf? {
    val rich = (entry["richSectionRenderer"].obj()?.get("content") as? JsonObject)
        ?.get("richShelfRenderer").obj()
        ?: entry["richShelfRenderer"].obj()
    if (rich != null) {
        return feedShelfOf(
            title = rich["title"].text().orEmpty(),
            items = (rich["contents"] as? JsonArray).objects().mapNotNull { item ->
                (item["richItemRenderer"].obj()?.get("content") as? JsonObject)?.let(card)
                    ?: card(item)
            },
            isShorts = rich["icon"].obj()?.str("iconType")?.startsWith(SHORTS_BRAND) == true,
        )
    }

    val grid = entry["gridShelfViewModel"].obj()
    if (grid != null) {
        val header = grid["header"].obj()?.get("sectionHeaderViewModel").obj()
        return feedShelfOf(
            title = header?.get("headline").text().orEmpty(),
            items = grid["contents"].objects().mapNotNull(card),
            isShorts = header?.get("leadingAccessory").obj()
                ?.get("image").obj()
                ?.findAll("clientResource").orEmpty()
                .any { it.str("imageName")?.startsWith(SHORTS_BRAND) == true },
        )
    }

    val plain = entry["shelfRenderer"].obj() ?: return null
    val content = plain["content"].obj()
    val contents = (content?.get("verticalListRenderer").obj()?.get("items") as? JsonArray)
        ?: (content?.get("horizontalListRenderer").obj()?.get("items") as? JsonArray)
        ?: (content?.get("gridRenderer").obj()?.get("items") as? JsonArray)
        ?: return null
    return feedShelfOf(
        title = plain["title"].text().orEmpty(),
        items = contents.objects().mapNotNull(card),
        isShorts = false,
    )
}

/** A shelf holding the cards [card] could read, or `null` when it read none. */
private fun feedShelfOf(title: String, items: List<VideoItem>, isShorts: Boolean): FeedShelf? {
    val distinct = items.distinctBy { it.id }
    if (distinct.isEmpty()) return null
    return FeedShelf(title = title, items = distinct, isShorts = isShorts)
}

/** How YouTube's brand icon is named, on both the native and the web shape. */
private const val SHORTS_BRAND = "YOUTUBE_SHORTS"

/**
 * The account's chip bar, in the order the server sent it.
 *
 * Every chip but the selected one carries the continuation token that asks for
 * its feed; the selected chip carries none, because its feed is the one already
 * on screen. An empty result means this surface has no bar at all, and Home shows
 * the feed without one rather than inventing chips.
 */
internal fun feedChips(body: JsonObject): List<FeedChip> {
    val bar = body.findObject("feedFilterChipBarRenderer") ?: return emptyList()
    return (bar["contents"] as? JsonArray).objects().mapNotNull { entry ->
        val chip = entry["chipCloudChipRenderer"].obj() ?: return@mapNotNull null
        val title = chip["text"].text()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        FeedChip(
            title = title,
            token = chip["navigationEndpoint"].obj()
                ?.get("continuationCommand").obj()
                ?.str("token")
                ?.takeIf { it.isNotBlank() },
            selected = chip.str("isSelected") == "true",
        )
    }
}

/**
 * The token that asks for what comes after these entries.
 *
 * Only the terminator entry is read — YouTube's `continuationItemRenderer`, which
 * is how "there is more below" is expressed. The page is full of other
 * continuation commands (every chip of the bar carries one), and resuming from
 * one of those would replace the feed instead of continuing it. The entries are
 * searched from the end, because the terminator is the last one.
 */
internal fun feedNextToken(entries: List<JsonObject>): String? =
    entries.asReversed().firstNotNullOfOrNull { entry ->
        entry["continuationItemRenderer"].obj()
            ?.findAll("continuationCommand").orEmpty()
            .firstOrNull()?.str("token")?.takeIf { it.isNotBlank() }
    }

// ---- small JSON helpers -------------------------------------------------

internal fun JsonElement?.obj(): JsonObject? = this as? JsonObject

/**
 * Names a request's parameters in one debug log line.
 *
 * Every InnerTube call shares a host, so a log can only tell a request apart by
 * the parameters that identify it (`browseId`, `playlistId`, `continuation`,
 * ...). Long values — a continuation token, an id array — are truncated: the
 * line has to name the call, not reproduce the payload.
 */
internal fun JsonObject.brief(): String =
    entries.joinToString(" ") { (key, value) ->
        val text = (value as? JsonPrimitive)?.contentOrNull ?: value.toString()
        "$key=${text.take(40)}"
    }.take(200)

internal fun JsonObject?.str(key: String): String? = this?.get(key).text()

/**
 * The panel ids a comment section answers under: the native profile names it
 * `comment-item-section`, the web surface `engagement-panel-comments-section`.
 */
private val COMMENT_PANELS = setOf("comment-item-section", "engagement-panel-comments-section")

/**
 * Human-readable text, decoded at the JSON→model boundary.
 *
 * The walker below deliberately reads through [rawText], so a run array is
 * joined before its entities are decoded. Decoding inside the recursion would
 * run [decodeEntities] on each fragment separately, which can split a
 * multi-character reference across runs and leave it half-decoded; joining
 * first keeps whole references intact.
 */
internal fun JsonElement?.text(): String? = rawText()?.let(::decodeEntities)

/** The structural walker behind [text]: joins runs and arrays without decoding. */
private fun JsonElement?.rawText(): String? = when (this) {
    is JsonPrimitive -> contentOrNull
    is JsonObject -> this["simpleText"].rawText()
        ?: this["runs"].rawText()
        ?: this["content"].rawText()
        ?: this["text"].rawText()
    is JsonArray -> joinToString("") { it.rawText().orEmpty() }.ifBlank { null }
    else -> null
}

internal fun JsonElement?.objects(): List<JsonObject> =
    (this as? JsonArray)?.mapNotNull { it as? JsonObject } ?: emptyList()

private fun JsonElement?.asArray(): JsonArray? = this as? JsonArray

internal fun JsonElement?.thumbnailUrl(): String? {
    val object0 = this as? JsonObject ?: return null
    // Native renderers say `thumbnails`; web view models say `sources`.
    val thumbnails = (object0["thumbnails"] ?: object0["sources"]).objects()
    return thumbnails
        .maxByOrNull { (it["width"] as? JsonPrimitive)?.intOrNull ?: 0 }
        ?.get("url")?.text()
}

/** Every object stored under [key], anywhere in the tree. */
internal fun JsonObject.findAll(key: String): List<JsonObject> {
    val found = ArrayList<JsonObject>()
    fun walk(element: JsonElement) {
        when (element) {
            is JsonObject -> {
                (element[key] as? JsonObject)?.let(found::add)
                element.values.forEach(::walk)
            }
            is JsonArray -> element.forEach(::walk)
            else -> Unit
        }
    }
    walk(this)
    return found
}

/**
 * The first object stored under [key], anywhere in the tree.
 *
 * Used where a response carries exactly one of something — a feed's chip bar, its
 * grid — so the reader does not have to pin down the wrapping path, which is not
 * the same on every surface.
 */
internal fun JsonObject.findObject(key: String): JsonObject? {
    var found: JsonObject? = null
    fun walk(element: JsonElement) {
        if (found != null) return
        when (element) {
            is JsonObject -> element.forEach { (k, v) ->
                if (found != null) return@forEach
                if (k == key) found = v as? JsonObject ?: return@forEach
                walk(v)
            }

            is JsonArray -> element.forEach(::walk)
            else -> Unit
        }
    }
    walk(this)
    return found
}

/** The first array stored under [key], anywhere in the tree. */
internal fun JsonObject.findArray(key: String): JsonArray? {
    var found: JsonArray? = null
    fun walk(element: JsonElement) {
        if (found != null) return
        when (element) {
            is JsonObject -> element.forEach { (k, v) ->
                if (found != null) return@forEach
                if (k == key) found = v as? JsonArray ?: return@forEach
                walk(v)
            }

            is JsonArray -> element.forEach(::walk)
            else -> Unit
        }
    }
    walk(this)
    return found
}

/**
 * Reads a renderer length label (`H:MM:SS`, `M:SS` or a bare `S`) into seconds.
 *
 * Shared by the feed cards and the sync playlist reader so a duration never
 * means two different things on two surfaces. Only the colon forms YouTube
 * actually prints are recognised; anything else is `0` rather than a guess.
 * Top-level (not a member) because the sync reader lives in another file and
 * both need the same answer.
 */
internal fun parseDurationLabel(text: String?): Int {
    if (text.isNullOrBlank()) return 0
    val parts = text.split(':').mapNotNull { it.trim().toIntOrNull() }
    return when (parts.size) {
        3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
        2 -> parts[0] * 60 + parts[1]
        1 -> parts[0]
        else -> 0
    }
}

/**
 * Seed for a reel watch sequence, built around one clip id.
 *
 * The value is a small protobuf: field 1 carries the clip id (`0x0a`, byte
 * length, the id bytes), which is all the `reel_watch_sequence` endpoint needs
 * to answer with a full page of the feed around that clip. Top-level (not a
 * member) so the encoding can be pinned by a unit test without a network stack.
 */
internal fun sequenceParamsFor(clipId: String): String {
    val idBytes = clipId.toByteArray(Charsets.UTF_8)
    val proto = ByteArray(idBytes.size + 2)
    proto[0] = 0x0a
    proto[1] = idBytes.size.toByte()
    idBytes.copyInto(proto, 2)
    return java.util.Base64.getEncoder().encodeToString(proto)
}

package dev.wetube.app.ui.shorts

import android.content.Intent
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.pager.VerticalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChatBubbleOutline
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.ThumbDown
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.annotation.OptIn
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.compose.AsyncImage
import dev.wetube.app.core.isValidVideoId
import dev.wetube.app.data.backend.PlaybackFallback
import dev.wetube.app.data.model.CommentThreadInfo
import dev.wetube.app.data.model.VideoDetail
import dev.wetube.app.data.model.VideoItem
import dev.wetube.app.data.prefs.AppSettings
import dev.wetube.app.di.ServiceLocator
import dev.wetube.app.player.CaptionSession
import dev.wetube.app.player.StreamResolver
import dev.wetube.app.ui.CaptionSpeedBadge
import dev.wetube.app.ui.LoadingBox
import dev.wetube.app.ui.MessageBox
import dev.wetube.app.ui.captions.CaptionOverlay
import dev.wetube.app.ui.captions.CaptionSheet
import dev.wetube.app.ui.comments.CommentsSheet
import dev.wetube.app.ui.compactCount
import dev.wetube.app.ui.friendlyError
import dev.wetube.app.ui.holdToSpeed
import dev.wetube.app.ui.player.PlaybackErrorAction
import dev.wetube.app.ui.player.playbackErrorAction
import dev.wetube.app.ui.rememberIsBuffering
import dev.wetube.app.ui.rememberIsPlaying
import dev.wetube.app.ui.rememberPlayerDuration
import dev.wetube.app.ui.rememberPlayerPosition
import dev.wetube.app.ui.rememberPlayingIntent
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

data class ShortsUiState(
    val loading: Boolean = true,
    val videos: List<VideoItem> = emptyList(),
    val detail: VideoDetail? = null,
    val dislikes: Long? = null,
    val error: String? = null,
    /**
     * Page the pager should open on. Set when a clip is opened from somewhere
     * else (a Shorts shelf in Home) so the section starts on that clip instead
     * of on the reel's first.
     */
    val startIndex: Int = 0,
    /**
     * Bumped by every external start request. A counter rather than the id,
     * because the same clip can be requested twice and the page alone cannot
     * tell the two apart.
     */
    val startRequest: Int = 0,
)

/**
 * Puts a feed that landed after the viewer opened a clip *behind* that clip.
 *
 * The reel's first item must never become page 0 when the viewer asked for a
 * shelf clip: the opened clip keeps the page the pager is already on, and the
 * feed follows it so swiping still reaches the rest of the reel. A clip the feed
 * also carries is taken out of the feed, because one clip must not become two
 * pages.
 */
internal fun feedBehindOpened(opened: List<VideoItem>, feed: List<VideoItem>): List<VideoItem> {
    val already = opened.mapTo(HashSet()) { it.id }
    return opened + feed.filterNot { it.id in already }
}

/** What to do with a clip whose stream recovery could not make play. */
internal enum class ExhaustedClipAction {

    /** Drop the clip and let the reel advance to the next one. */
    SkipNext,

    /** There is no next clip, or too many have been dropped: report instead. */
    Report,
}

/**
 * Whether a clip the CDN keeps refusing is dropped for the next one.
 *
 * A refused URL is normally transient and a fresh resolve clears it, but a clip
 * the media server will not serve at all — a format it answers 403 to no matter
 * how often it is minted — cannot be made to play. Re-showing it on the message
 * would strand the viewer on a clip that will never start, so it is dropped and
 * the reel moves on. Two things stop that:
 *
 *  - no next clip: the last page of the reel has nothing to advance to, so the
 *    message is the only honest answer;
 *  - a [skipStreak] of [maxSkipStreak] drops in a row: a reel where *nothing*
 *    plays is not a run of bad clips, so skipping on forever would race through
 *    the whole feed — the viewer is told instead.
 *
 * The streak is a run, not a total: it is cleared the moment a clip reaches
 * playing, so one bad clip among good ones is skipped rather than written off.
 */
internal fun exhaustedClipAction(
    playing: Int,
    lastIndex: Int,
    skipStreak: Int,
    maxSkipStreak: Int,
): ExhaustedClipAction =
    if (skipStreak < maxSkipStreak && playing + 1 <= lastIndex) {
        ExhaustedClipAction.SkipNext
    } else {
        ExhaustedClipAction.Report
    }

/** What a feed response that has just landed should do to the reel on screen. */
internal enum class FeedArrival {

    /** It is the answer to the load that is still in flight: it replaces the reel. */
    Replace,

    /** It is stale, but the opened clip is still on screen: the feed goes behind it. */
    MergeBehindOpened,

    /**
     * It is stale and nothing on screen is waiting for it. Dropping is the only
     * safe answer: appending it would put one feed under another.
     */
    Drop,
}

/**
 * Decides what a feed response may do, so the rule can be pinned without a
 * ViewModel, a backend or a device.
 *
 * A response is identified by the generation its load took when it started,
 * which is why a load must take the next one on *entry*: two overlapping loads
 * that read the same number both look fresh, and then the older one can land
 * last, replace the newer reel and call `play(0)` over it. When the generation
 * has moved on, the response is stale, and the only thing that still makes it
 * useful is a clip the viewer opened from Home: its pages belong behind that
 * clip.
 *
 * A stale response is merged only while the reel it was requested for is still
 * the one on screen ([responseReel] against [currentReel]). The opened clip
 * cannot stand in for that: an account switch replaces the reel and clears the
 * marker, but the viewer can open a shelf clip of the new account before the old
 * account's feed lands, and the marker then names a clip on screen that the
 * response knows nothing about. The reel number is what still tells the two
 * apart — the old feed's pages must be dropped rather than appended to a reel
 * that now belongs to somebody else.
 */
internal fun feedArrival(
    responseGeneration: Int,
    currentGeneration: Int,
    responseReel: Int,
    currentReel: Int,
    openedClipId: String?,
    showingClipId: String?,
): FeedArrival = when {
    responseGeneration == currentGeneration -> FeedArrival.Replace
    responseReel != currentReel -> FeedArrival.Drop
    openedClipId != null && showingClipId == openedClipId -> FeedArrival.MergeBehindOpened
    else -> FeedArrival.Drop
}

/**
 * The counter that says which in-flight request is still the one the screen is
 * waiting for.
 *
 * Every new request — a feed load, a clip resolve — takes the next number, and
 * a response may only be applied while its number is still the latest. Taking
 * the number when the request *starts* is the point: a response cannot read the
 * counter later and conclude it is current.
 */
internal class ResponseGeneration {

    private var latest = 0

    /** The number the newest request took. */
    val current: Int get() = latest

    /** Starts a request; its response is fresh only until the next one starts. */
    fun next(): Int = ++latest

    /** Whether the response to [ticket] is still the one being waited for. */
    fun isCurrent(ticket: Int): Boolean = ticket == latest
}

/**
 * What a prefetched clip was resolved for: the reel it belongs to and the clip
 * it plays.
 */
internal data class PrefetchStamp(val reel: Int, val videoId: String)

/**
 * Whether a prefetched clip still describes the reel on screen.
 *
 * A prefetch finishes on its own schedule, so it can outlive the reel it was
 * started for: an account switch or a reload replaces the feed, and an entry
 * resolved for the old one must be neither handed to the viewer nor written
 * back. The clip's id alone cannot tell the two reels apart — a fresh account
 * can recommend the same clip — which is why the reel's number is part of the
 * stamp. Checked on both ends, because a resolve can finish before the reload
 * and still be taken after it.
 */
internal fun prefetchStillApplies(
    stamp: PrefetchStamp,
    reel: Int,
    videos: List<VideoItem>,
): Boolean = stamp.reel == reel && videos.any { it.id == stamp.videoId }

/**
 * What a prefetched clip was resolved for.
 *
 * The quality picks the stream, so an entry is only usable for the quality it
 * was built with. The dislike setting is deliberately *not* part of the key:
 * the count is never prefetched (see [ShortsViewModel.resolveStream]), so an
 * entry holds no count and one resolved before the setting was switched on is
 * still a usable stream.
 */
internal fun prefetchKey(videoId: String, settings: AppSettings): String =
    "$videoId|${settings.videoQuality}"

/**
 * Shorts get their own surface: one clip at a time, full height, swipe up for
 * the next. Playback still goes through the shared media session, so audio and
 * the notification behave exactly like the normal player.
 */
class ShortsViewModel(private val locator: ServiceLocator) : ViewModel() {

    var state by mutableStateOf(ShortsUiState())
        private set

    val captions = CaptionSession(locator, viewModelScope)

    private var playing = -1

    /** Guards against a slow response for an old page overwriting a newer one. */
    private val generation = ResponseGeneration()

    /**
     * The clip the viewer opened from a Shorts shelf ([start]) while it is the
     * one the reel is showing.
     *
     * A feed response that lands after the viewer opened a clip is stale, but
     * its pages are still wanted behind that clip, so the marker is what lets
     * such a response be merged instead of dropped — as long as the response was
     * requested for the reel still on screen, which is what [reel] decides. It
     * is cleared whenever the reel is replaced — by [load] and on an account
     * switch — because pages from the previous feed belong to somebody else's
     * reel and appending them would put one account's clips into another's.
     */
    private var openedClipId: String? = null

    /**
     * Identifies the reel on screen; bumped whenever [load] replaces it.
     *
     * A prefetched clip belongs to the reel it was resolved for, and the clip's
     * id cannot tell two reels apart because a new account recommends some of
     * the same clips. See [prefetchStillApplies].
     */
    private var reel = 0

    /**
     * Recovery attempts for the clip on screen. Reset whenever a genuinely new
     * clip is resolved, so a clip that is merely unplayable cannot loop.
     */
    private var recoveries = 0

    /**
     * Clips dropped in a row because recovery could not make any of them play.
     *
     * Counts a run of failures, not failures overall: it is cleared the moment a
     * clip actually reaches playing ([clipStarted]), so a reel the CDN is serving
     * normally keeps skipping past the odd bad clip, while a reel where *nothing*
     * plays gives up and reports instead of racing through the whole feed.
     */
    private var skipStreak = 0

    /**
     * Bumped when recovery is exhausted and the clip on screen is dropped for the
     * next one. The screen watches it and advances the pager; a counter, not a
     * flag, so two drops in a row are each seen.
     */
    var skipRequest by mutableIntStateOf(0)
        private set

    /**
     * Clips resolved while the previous one played, keyed by [prefetchKey]. Small
     * on purpose: only the pages after the one on screen can be useful, and a
     * reel is unbounded.
     */
    private val prefetched = PrefetchCache<String, PrefetchedClip>(PREFETCH_CACHE_SIZE)

    init {
        load()

        // The feed belongs to whoever is signed in: when the active account is
        // added, switched or removed, drop the old clips (which also resets the
        // pager) and fetch the new account's shelf.
        viewModelScope.launch {
            var seeded = false
            locator.auth.account.collect {
                if (!seeded) {
                    seeded = true
                    return@collect
                }
                playing = -1
                // The reel on screen belongs to the account that is leaving:
                // forget where it was and whose clip the viewer opened from Home,
                // so no page of it can be merged into the new account's reel.
                openedClipId = null
                state = ShortsUiState()
                // load() takes the next generation, which also retires every
                // response still in flight for the old account.
                load()
            }
        }
    }

    fun load() {
        // Taken on entry, not when the request leaves: two overlapping loads must
        // not share a number, or both count as fresh and the older reel can land
        // last and call play(0) over the newer one.
        val request = generation.next()
        // A feed that is being fetched now replaces whatever was resolved for the
        // one before it; an account switch lands here too, which is why the
        // cache is dropped rather than kept warm.
        reel++
        // The reel this response will belong to, taken here for the same reason
        // as [request]: a later account switch moves [reel] on, and this
        // response's pages must not land in anything but the reel they were
        // requested for. See [feedArrival].
        val requestReel = reel
        openedClipId = null
        prefetched.clear()
        viewModelScope.launch {
            state = state.copy(loading = state.videos.isEmpty(), error = null)
            runCatching { locator.backend().shorts() }
                .onSuccess { videos ->
                    val arrival = feedArrival(
                        responseGeneration = request,
                        currentGeneration = generation.current,
                        responseReel = requestReel,
                        currentReel = reel,
                        openedClipId = openedClipId,
                        showingClipId = showingClipId(),
                    )
                    when (arrival) {
                        FeedArrival.Replace -> {
                            state = state.copy(loading = false, videos = videos)
                            if (videos.isEmpty()) {
                                state = state.copy(error = "No Shorts right now.")
                            } else {
                                play(0)
                            }
                        }
                        FeedArrival.MergeBehindOpened -> {
                            // The opened clip keeps its page and the reel arrives
                            // behind it, so a swipe continues into the feed.
                            // Nothing is started here: the opened clip is already
                            // resolving or playing, and index 0 is now that clip.
                            state = state.copy(
                                loading = false,
                                videos = feedBehindOpened(state.videos, videos),
                            )
                            // The pages behind the opened clip only arrived just
                            // now, so the first swipe into the feed would otherwise
                            // be the one that has to wait.
                            if (playing >= 0) prefetch(playing)
                        }
                        // A newer load owns the screen; applying or reporting this
                        // one would overwrite the reel it is about to show.
                        FeedArrival.Drop -> Unit
                    }
                }
                .onFailure { failure ->
                    // A stale failure is not news: the request that replaced it
                    // reports for itself, and clearing `loading` here would stop
                    // the newer request's spinner.
                    if (generation.isCurrent(request)) {
                        state = state.copy(loading = false, error = friendlyError(failure))
                    }
                }
        }
    }

    /** The id of the clip the reel is showing, or `null` when it is between pages. */
    private fun showingClipId(): String? = state.videos.getOrNull(playing)?.id

    /**
     * Opens the section on one specific clip.
     *
     * The clip comes from a Shorts shelf in Home, which is not necessarily part
     * of the reel feed: the shelf is the account's, the reel is recommended. A
     * clip that is already in the feed is simply jumped to; one that is not is
     * placed at the front as a bare card, which the Shorts page fills in from the
     * player response once it starts, exactly as it does for its own shelf cards.
     */
    fun start(videoId: String) {
        if (!isValidVideoId(videoId)) return
        val existing = state.videos.indexOfFirst { it.id == videoId }
        // The clip the viewer opened, remembered until the reel is replaced (see
        // [openedClipId]): the feed that lands behind it may be merged under this
        // clip, and nothing else may be.
        openedClipId = videoId
        // A requested clip is a new page, so the "already playing" short-circuit
        // in [play] must not keep whatever was loaded before it.
        playing = -1
        if (existing >= 0) {
            state = state.copy(
                startIndex = existing,
                startRequest = state.startRequest + 1,
                error = null,
            )
            play(existing)
            return
        }
        val card = VideoItem(
            id = videoId,
            title = "",
            channelName = "",
            channelId = "",
            thumbnail = "https://i.ytimg.com/vi/$videoId/frame0.jpg",
            durationSeconds = 0,
            views = 0,
            publishedText = "",
            live = false,
        )
        state = state.copy(
            loading = false,
            videos = listOf(card) + state.videos,
            startIndex = 0,
            startRequest = state.startRequest + 1,
            error = null,
        )
        play(0)
    }

    /**
     * Resolves and starts the clip on [index]. Repeated calls for the same page
     * are ignored.
     *
     * A clip that was resolved ahead of the swipe is taken from [prefetched]
     * instead of being looked up again, which is what keeps a swipe instant.
     *
     * [recover] is set by [playbackFailed] after a stream URL was refused: it
     * skips the "same clip already loaded" short-circuit and asks the backend
     * to drop the profile whose URL just failed, exactly like the full player.
     */
    fun play(index: Int, recover: Boolean = false) {
        val video = state.videos.getOrNull(index) ?: return
        if (!recover) {
            // A genuinely new clip gets a fresh recovery budget.
            recoveries = 0
            // The shared player may have been taken over by the normal player
            // (the Shorts screen is kept alive on the back stack). In that case
            // the page index alone is not enough: check that the loaded media
            // really is this clip, and resume it when coming back to the
            // section.
            if (index == playing) {
                val player = locator.playback.controller.value ?: return
                val loaded = player.currentMediaItem?.mediaId
                if (loaded == video.id) {
                    if (!player.isPlaying) player.play()
                    // Nothing was resolved for the pages ahead while the section
                    // was away, so the next swipe has to be made instant again.
                    prefetch(index)
                    return
                }
                // `loaded` being a different clip — or null, because the shared
                // player was emptied — falls through: the visible page must be
                // re-resolved rather than left as a blank surface.
            }
        }
        playing = index
        val request = generation.next()
        viewModelScope.launch {
            val result = runCatching {
                val settings = locator.settings.settings.first()
                if (recover) {
                    // The URL that just failed came from the leading profile; ask
                    // the backend to start from the next one so the retry is not
                    // the same request that was already rejected.
                    locator.backend().forcePlaybackFallback()
                    resolveStream(video.id, settings, PlaybackFallback.Inherit) to settings
                } else {
                    // A hit here was resolved for exactly these settings while
                    // the previous clip played.
                    val fresh = { entry: PrefetchedClip ->
                        prefetchStillApplies(entry.stamp, reel, state.videos)
                    }
                    val cached = prefetched.take(prefetchKey(video.id, settings), fresh)
                    (cached?.clip ?: resolveStream(video.id, settings, PlaybackFallback.Inherit)) to
                        settings
                }
            }
            // A newer swipe already asked for another clip; this response is
            // stale and must not start playing over the visible page.
            if (!generation.isCurrent(request)) return@launch
            result.fold(
                onSuccess = { (clip, settings) ->
                    state = state.copy(detail = clip.detail, dislikes = null, error = null)
                    captions.attach(clip.detail)
                    locator.playback.play(clip.item, speed = 1f, startAtMs = 0L)
                    locator.library.addToHistory(clip.detail.item)
                    // This clip has the screen; resolve what a swipe would land
                    // on now, rather than when the swipe happens.
                    prefetch(index)
                    // The count is a second request to a third-party instance, so
                    // it waits until the picture is already playing — and it is
                    // only ever asked for the clip on screen. A swipe in the
                    // meantime makes this answer stale, hence the check.
                    val dislikes = dislikesFor(video.id, settings)
                    if (generation.isCurrent(request)) state = state.copy(dislikes = dislikes)
                },
                onFailure = { state = state.copy(error = friendlyError(it)) },
            )
        }
    }

    /**
     * Turns [videoId] into what the media session plays: the backend's player
     * response and the stream picked for the viewer's quality.
     *
     * Stream only, deliberately. The dislike count is a request to a third-party
     * instance that may track nothing at all, so prefetching it would make every
     * swipe ask about clips nobody is watching; [play] fetches the count for the
     * clip that actually has the screen.
     *
     * [fallback] stays a parameter of the call: a prefetch passes
     * [PlaybackFallback.Never] and can neither consume a recovery request left by
     * [play] nor be turned into a recovery itself.
     */
    private suspend fun resolveStream(
        videoId: String,
        settings: AppSettings,
        fallback: PlaybackFallback,
    ): ResolvedClip {
        val detail = locator.backend().video(videoId, fallback)
        val item = StreamResolver.mediaItem(
            detail,
            audioOnly = false,
            preferredHeight = settings.videoQuality,
        ) ?: error("This clip has no playable stream.")
        return ResolvedClip(detail = detail, item = item)
    }

    /** The dislike count for the clip on screen, or `null` when the rail hides it. */
    private suspend fun dislikesFor(videoId: String, settings: AppSettings): Long? =
        if (settings.showDislikes) locator.dislikes.dislikes(videoId) else null

    /**
     * Resolves the clips just after [from] while the viewer is on it, so the
     * next swipe has no lookup to wait on.
     *
     * Deliberately background work: it neither touches the media session nor the
     * state the screen reads, so no clip can start before the viewer swipes to
     * it, and resume points, captions and the rail are left to [play]. A result
     * that no longer belongs to the reel — a feed refresh or an account switch
     * happened while this was in flight — is dropped instead of cached, and so is
     * a cached entry that no longer belongs to the reel by the time it is taken.
     */
    private fun prefetch(from: Int) {
        val resolvedFor = reel
        for (index in (from + 1)..(from + PREFETCH_AHEAD)) {
            val video = state.videos.getOrNull(index) ?: break
            viewModelScope.launch {
                val settings = locator.settings.settings.first()
                val key = prefetchKey(video.id, settings)
                if (prefetched.contains(key)) return@launch
                runCatching { resolveStream(video.id, settings, PlaybackFallback.Never) }
                    .onSuccess { clip ->
                        val entry = PrefetchedClip(clip, PrefetchStamp(resolvedFor, video.id))
                        if (prefetchStillApplies(entry.stamp, reel, state.videos)) {
                            prefetched.put(key, entry)
                        }
                    }
            }
        }
    }

    /**
     * Refreshes the reel. With no clips at all it reloads the feed; otherwise it
     * re-resolves the clip on screen ([index]) so a refresh never starts clip 0
     * under a page the viewer is not looking at.
     */
    fun retry(index: Int? = null) {
        if (state.videos.isEmpty()) {
            load()
            return
        }
        val target = (index ?: playing).coerceIn(0, state.videos.lastIndex)
        playing = -1
        state = state.copy(error = null)
        play(target)
    }

    /**
     * Handles a playback error on the shared player.
     *
     * A 403 or another IO failure is usually a refused or expired stream URL,
     * which a fresh resolve can clear — each call mints new media URLs, the same
     * recovery the full player performs. Only errors a retry cannot fix (a
     * decode or container failure) go straight to the message. Recovery is
     * bounded so a clip that is genuinely unwatchable cannot loop.
     */
    fun playbackFailed(error: PlaybackException) {
        val canRecover = !locator.output.isRemote &&
            playbackErrorAction(error.errorCode, localSource = false) == PlaybackErrorAction.RECOVER &&
            recoveries < MAX_PLAYBACK_RECOVERIES
        if (canRecover) {
            recoveries += 1
            play(playing, recover = true)
            return
        }
        // Recovery is spent. Every retry re-asks the same profile — IOS answers
        // with the only playable URLs the backend can mint, and ANDROID/VR offer
        // none — so a clip the CDN keeps refusing cannot be made to play no matter
        // how often it is resolved. Whether that clip is dropped for the next one,
        // or reported because there is nowhere to skip to, is decided by
        // [exhaustedClipAction] on the clip index and the run of drops so far.
        when (exhaustedClipAction(playing, state.videos.lastIndex, skipStreak, MAX_SKIP_STREAK)) {
            ExhaustedClipAction.SkipNext -> {
                skipStreak += 1
                skipRequest += 1
                android.util.Log.d("WeTube", "shorts: dropping refused clip ${state.videos[playing].id}")
            }
            ExhaustedClipAction.Report -> state = state.copy(
                error = "Couldn't keep this clip playing. Swipe to another one, or try again.",
            )
        }
    }

    /**
     * The clip on screen reached playing.
     *
     * Ends any run of auto-skips ([skipStreak]): one clip that plays proves the
     * reel is watchable, so the next refused clip is skipped rather than counted
     * against a reel that simply has nothing to show.
     */
    fun clipStarted() {
        skipStreak = 0
    }

    companion object {
        /**
         * How many times a refused clip is re-resolved before it is dropped.
         *
         * Low on purpose: a fresh resolve either clears a transient refusal or,
         * more often, re-mints a URL the CDN refuses again — so a couple of tries
         * is enough to tell the two apart without stalling the reel for half a
         * minute on a clip that will never play.
         */
        private const val MAX_PLAYBACK_RECOVERIES = 2

        /** Clips dropped in a row before the reel is reported instead of skipped. */
        private const val MAX_SKIP_STREAK = 4

        /** Clips resolved ahead of the swipe, while the one on screen plays. */
        private const val PREFETCH_AHEAD = 2

        /**
         * Room for a page or two of resolved clips. More than [PREFETCH_AHEAD] so
         * a swipe does not evict the clip resolved after the one it landed on,
         * and small enough that the cache cannot grow with the reel.
         */
        private const val PREFETCH_CACHE_SIZE = 4

        fun factory(locator: ServiceLocator) = viewModelFactory {
            initializer { ShortsViewModel(locator) }
        }
    }
}

/** A clip that is already resolved and can be handed to the media session. */
private data class ResolvedClip(
    val detail: VideoDetail,
    val item: MediaItem,
)

/** A resolved clip and the reel it was resolved for; see [prefetchStillApplies]. */
private data class PrefetchedClip(val clip: ResolvedClip, val stamp: PrefetchStamp)

/**
 * The clips resolved ahead of the swipe, oldest entry dropped first.
 *
 * Insertion order *is* the priority: the entry put in first belongs to the clip
 * the viewer has already scrolled past, so a full cache pays for a new entry by
 * forgetting the one least likely to be swiped back to. [take] removes what it
 * hands over, so one clip is never resolved twice for the same swipe.
 */
internal class PrefetchCache<K, V>(private val capacity: Int) {

    private val entries = LinkedHashMap<K, V>()

    fun contains(key: K): Boolean = entries.containsKey(key)

    /**
     * Hands the entry over; a clip is taken at most once.
     *
     * [fresh] decides whether the entry still describes what is on screen. An
     * entry it refuses is *dropped*, not kept: entries only get staler, so
     * keeping one would hand out the same stale clip the next time round. Both
     * ends check this — a resolve can finish before the reel is replaced and
     * still be taken after it.
     */
    fun take(key: K, fresh: (V) -> Boolean = { true }): V? =
        entries.remove(key)?.takeIf(fresh)

    fun put(key: K, value: V) {
        // Re-inserted so a refreshed entry counts as the newest again.
        entries.remove(key)
        entries[key] = value
        while (entries.size > capacity) entries.remove(entries.keys.first())
    }

    fun clear() = entries.clear()
}

@OptIn(UnstableApi::class)
@Composable
fun ShortsScreen(
    locator: ServiceLocator,
    onOpenChannel: (String) -> Unit,
    modifier: Modifier = Modifier,
    startVideoId: String? = null,
    onStartConsumed: () -> Unit = {},
) {
    val viewModel: ShortsViewModel = viewModel(factory = ShortsViewModel.factory(locator))
    val state = viewModel.state

    // A clip opened from a Shorts shelf arrives as a one-shot request. The
    // caller clears it once it is consumed, so a recomposition cannot replay it.
    val consumeStart = rememberUpdatedState(onStartConsumed)
    LaunchedEffect(startVideoId) {
        val id = startVideoId ?: return@LaunchedEffect
        viewModel.start(id)
        consumeStart.value()
    }
    val controller by locator.playback.controller.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    var showCaptionSheet by remember { mutableStateOf(false) }
    var showComments by remember { mutableStateOf(false) }
    var holding by remember { mutableStateOf(false) }
    var speedBeforeHold by remember { mutableFloatStateOf(1f) }
    val favourites by locator.library.favourites.collectAsStateWithLifecycle(emptyList())

    // These helpers keep the flags in snapshot state; reading
    // `controller?.playbackState` during composition is not observable and was
    // the reason the spinner used to sit on top of a playing clip forever.
    val buffering = rememberIsBuffering(controller)
    val playing = rememberIsPlaying(controller)
    val positionMs = rememberPlayerPosition(controller)
    val durationMs = rememberPlayerDuration(controller)

    val playerView = remember {
        PlayerView(context).apply {
            useController = false
            resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            setShowBuffering(PlayerView.SHOW_BUFFERING_NEVER)
        }
    }
    LaunchedEffect(controller) { playerView.player = controller }

    // A Short fills the screen and keeps playing on its own, so the phone must
    // not fall asleep mid-reel. Hold the display awake whenever the clip has an
    // intent to play, exactly as the full player does — the view-level flag is
    // cleared automatically when the surface leaves the window, so nothing leaks.
    val playingIntent = rememberPlayingIntent(controller)
    SideEffect { playerView.keepScreenOn = playingIntent }

    when {
        state.loading && state.videos.isEmpty() -> LoadingBox(modifier.fillMaxSize())

        state.videos.isEmpty() -> MessageBox(
            title = "Shorts",
            body = state.error ?: "No Shorts right now.",
            modifier = modifier,
        ) {
            Button(onClick = { viewModel.retry() }) { Text("Retry") }
        }

        else -> {
            val pager = rememberPagerState(
                // Opening on a shelf clip must not flash the reel's first page.
                initialPage = state.startIndex.coerceIn(0, state.videos.lastIndex),
                pageCount = { state.videos.size },
            )

            // A later request (a second shelf clip) only changes the index, so
            // the pager is moved rather than recreated.
            LaunchedEffect(state.startRequest) {
                val target = state.startIndex.coerceIn(0, state.videos.lastIndex)
                if (pager.currentPage != target) pager.scrollToPage(target)
            }

            // settledPage, not currentPage: starting a clip halfway through a
            // swipe would briefly play a video the viewer cannot see yet.
            LaunchedEffect(pager.settledPage) { viewModel.play(pager.settledPage) }

            // A clip whose streams keep being refused is dropped for the next one
            // rather than stranding the viewer on the message: the ViewModel bumps
            // skipRequest and the pager follows it. Settling on the new page runs
            // play() for it, with a fresh resolve and a fresh recovery budget.
            LaunchedEffect(viewModel.skipRequest) {
                if (viewModel.skipRequest == 0) return@LaunchedEffect
                val next = pager.currentPage + 1
                if (next < state.videos.size) pager.animateScrollToPage(next)
            }

            DisposableEffect(controller, pager.currentPage) {
                val player = controller ?: return@DisposableEffect onDispose { }
                val listener = object : Player.Listener {
                    override fun onPlaybackStateChanged(playbackState: Int) {
                        // Reaching READY proves this clip plays, which ends any run
                        // of auto-skips so the reel is not written off for one clip.
                        if (playbackState == Player.STATE_READY) viewModel.clipStarted()
                        if (playbackState == Player.STATE_ENDED) {
                            val next = pager.currentPage + 1
                            if (next < state.videos.size) {
                                scope.launch { pager.animateScrollToPage(next) }
                            }
                        }
                    }

                    override fun onPlayerError(error: PlaybackException) {
                        viewModel.playbackFailed(error)
                    }
                }
                player.addListener(listener)
                onDispose { player.removeListener(listener) }
            }

            Box(modifier.fillMaxSize().background(Color.Black)) {
                AndroidView(factory = { playerView }, modifier = Modifier.fillMaxSize())

                VerticalPager(
                    state = pager,
                    modifier = Modifier
                        .fillMaxSize()
                        .holdToSpeed { held ->
                            val player = locator.playback.controller.value
                            if (held) {
                                if (player != null && player.isPlaying) {
                                    speedBeforeHold = player.playbackParameters.speed
                                    player.setPlaybackSpeed(2f)
                                    holding = true
                                }
                            } else if (holding) {
                                player?.setPlaybackSpeed(speedBeforeHold)
                                holding = false
                            }
                        },
                ) { page ->
                    val pageVideo = state.videos[page]
                    // The shelf card has no channel name; once the clip is
                    // resolved, show the full details for the visible page.
                    val shown = state.detail?.item?.takeIf { it.id == pageVideo.id } ?: pageVideo
                    ShortsPage(
                        video = shown,
                        // The player sits *behind* the pager, so a backdrop on
                        // the visible page would paint over the video. Only the
                        // neighbouring pages (revealed mid-swipe) need a still.
                        showBackdrop = page != pager.currentPage,
                        onTogglePlay = {
                            // A hold ends in the same event as the tap under
                            // it; ignore that trailing click instead of also
                            // pausing the clip the viewer just sped up.
                            if (!holding) {
                                controller?.let { player ->
                                    if (player.isPlaying) player.pause() else player.play()
                                }
                            }
                        },
                        onVisitChannel = onOpenChannel,
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 4.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Shorts",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        modifier = Modifier
                            .weight(1f)
                            .padding(start = 12.dp),
                    )
                    if (viewModel.captions.tracks.isNotEmpty()) {
                        IconButton(onClick = { showCaptionSheet = true }) {
                            Icon(
                                Icons.Default.Subtitles,
                                contentDescription = "Subtitles",
                                tint = if (viewModel.captions.enabled) {
                                    MaterialTheme.colorScheme.primary
                                } else {
                                    Color.White
                                },
                            )
                        }
                    }
                    IconButton(onClick = { viewModel.retry(pager.currentPage) }) {
                        Icon(Icons.Default.Refresh, contentDescription = "Refresh", tint = Color.White)
                    }
                }

                // Prefer the resolved detail once it arrives: the shelf card
                // carries no channel name, so saving from the rail would
                // otherwise store a nameless entry in the library.
                val current = state.videos.getOrNull(pager.currentPage)
                val currentDetail = state.detail?.takeIf { it.item.id == current?.id }
                val subject = currentDetail?.item ?: current
                if (subject != null) {
                    val saved = favourites.any { it.id == subject.id }
                    val commentCount = currentDetail?.comments?.countText.orEmpty()
                    ShortActions(
                        likes = currentDetail?.likes ?: 0L,
                        dislikes = if (currentDetail != null) state.dislikes else null,
                        saved = saved,
                        commentCount = commentCount,
                        onSave = {
                            scope.launch {
                                locator.library.toggleFavourite(subject)
                                // A favourite feeds the account's mirror
                                // playlist; the engine debounces this and
                                // refuses to push until the first sync has
                                // been consented, so it is safe to call.
                                locator.syncEngine.onLocalChange()
                            }
                        },
                        onComments = { showComments = true },
                        onShare = {
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = "text/plain"
                                // The canonical watch URL, the same shape the player
                                // shares: one link that resolves everywhere.
                                putExtra(Intent.EXTRA_TEXT, "https://www.youtube.com/watch?v=${subject.id}")
                            }
                            context.startActivity(Intent.createChooser(send, "Share video"))
                        },
                        modifier = Modifier
                            .align(Alignment.CenterEnd)
                            .padding(end = 4.dp),
                    )
                }

                state.error?.let { message ->
                    Text(
                        message,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color.White,
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 116.dp, start = 16.dp, end = 16.dp)
                            .clip(MaterialTheme.shapes.medium)
                            .background(Color(0xCC000000))
                            .padding(12.dp),
                    )
                }

                if (holding) {
                    CaptionSpeedBadge(
                        text = "2×",
                        modifier = Modifier
                            .align(Alignment.TopCenter)
                            .padding(top = 64.dp),
                    )
                }

                // Only the player's own buffering may draw a spinner. Gating it
                // on page bookkeeping is what used to leave a spinner sitting
                // on top of a clip that was already playing.
                if (buffering) {
                    CircularProgressIndicator(
                        color = Color.White,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(36.dp),
                    )
                } else if (!playing) {
                    Icon(
                        Icons.Default.PlayArrow,
                        contentDescription = "Play",
                        tint = Color.White.copy(alpha = 0.9f),
                        modifier = Modifier
                            .align(Alignment.Center)
                            .size(64.dp)
                            .clip(CircleShape)
                            .background(Color(0x66000000))
                            .padding(12.dp),
                    )
                }

                CaptionOverlay(
                    session = viewModel.captions,
                    positionMs = positionMs,
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(start = 16.dp, end = 72.dp, bottom = 190.dp),
                )

                if (durationMs > 0) {
                    LinearProgressIndicator(
                        progress = { (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) },
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .height(2.dp),
                        color = Color(0xFFFF0033),
                        trackColor = Color.White.copy(alpha = 0.20f),
                    )
                }
            }

            if (showComments) {
                val subject = state.videos.getOrNull(pager.settledPage)
                if (subject != null) {
                    CommentsSheet(
                        locator = locator,
                        videoId = subject.id,
                        info = state.detail
                            ?.takeIf { it.item.id == subject.id }
                            ?.comments
                            ?: CommentThreadInfo(),
                        onDismiss = { showComments = false },
                    )
                }
            }
        }
    }

    if (showCaptionSheet) {
        CaptionSheet(
            session = viewModel.captions,
            onDismiss = { showCaptionSheet = false },
        )
    }
    // Leaving the section should not leave a clip playing invisibly. Read the
    // controller at dispose time: it may well be null while this screen is
    // first composed, and a captured value would then never pause anything.
    DisposableEffect(Unit) {
        onDispose {
            playerView.keepScreenOn = false
            locator.playback.controller.value?.pause()
        }
    }
}

@Composable
private fun ShortsPage(
    video: VideoItem,
    showBackdrop: Boolean,
    onTogglePlay: () -> Unit,
    onVisitChannel: (String) -> Unit,
) {
    Box(
        Modifier
            .fillMaxSize()
            .clickable(onClick = onTogglePlay),
    ) {
        // A still image behind the player while the next clip resolves; the
        // player itself covers it as soon as it has video.
        if (showBackdrop) {
            AsyncImage(
                model = video.thumbnail,
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Box(
            Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0.55f to Color.Transparent,
                        1f to Color(0xE6000000),
                    ),
                ),
        )
        Column(
            Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .padding(16.dp, 24.dp, 72.dp, 24.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // The channel line is its own tap target: without it the whole
            // clip's play/pause clickable swallowed the touch. It is only
            // enabled once the resolved detail supplies the channel id.
            Row(
                modifier = Modifier
                    .clip(RoundedCornerShape(50))
                    .clickable(
                        enabled = video.channelId.isNotBlank(),
                        onClick = { onVisitChannel(video.channelId) },
                    )
                    .padding(horizontal = 4.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (video.thumbnail.isNotBlank()) {
                    AsyncImage(
                        model = video.thumbnail,
                        contentDescription = null,
                        modifier = Modifier
                            .size(32.dp)
                            .clip(CircleShape),
                    )
                    Spacer(Modifier.width(8.dp))
                }
                if (video.channelName.isNotBlank()) {
                    Text(
                        video.channelName,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Text(
                video.title,
                style = MaterialTheme.typography.bodyLarge,
                color = Color.White,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
            if (video.views > 0) {
                Text(
                    "${compactCount(video.views)} views",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color.White.copy(alpha = 0.75f),
                )
            }
            Spacer(Modifier.height(4.dp))
        }
    }
}


@Composable
private fun ShortActions(
    likes: Long,
    dislikes: Long?,
    saved: Boolean,
    commentCount: String,
    onSave: () -> Unit,
    onComments: () -> Unit,
    onShare: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // Like and dislike are read-only: anonymous InnerTube clients may not
        // rate a video, so the rail shows YouTube's counts without pretending
        // to change them.
        RailAction(
            icon = Icons.Default.ThumbUp,
            label = if (likes > 0) compactCount(likes) else "Like",
            tint = Color.White,
            onClick = {},
            enabled = false,
        )
        if (dislikes != null) {
            RailAction(
                icon = Icons.Default.ThumbDown,
                label = if (dislikes > 0) compactCount(dislikes) else "Dislike",
                tint = Color.White,
                onClick = {},
                enabled = false,
            )
        }
        RailAction(
            icon = Icons.Default.ChatBubbleOutline,
            label = commentCount.ifBlank { "Comments" },
            tint = Color.White,
            onClick = onComments,
        )
        RailAction(
            icon = Icons.Default.Share,
            label = "Share",
            tint = Color.White,
            onClick = onShare,
        )
        RailAction(
            icon = if (saved) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
            label = if (saved) "Favourited" else "Favourite",
            tint = if (saved) Color(0xFFFF2D55) else Color.White,
            onClick = onSave,
        )
    }
}

@Composable
private fun RailAction(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    label: String,
    tint: Color,
    onClick: () -> Unit,
    /** False for a read-only stat: the pill is drawn but takes no taps. */
    enabled: Boolean = true,
) {
    Column(horizontalAlignment = Alignment.CenterHorizontally) {
        if (enabled) {
            IconButton(
                onClick = onClick,
                modifier = Modifier
                    .size(46.dp)
                    .clip(CircleShape)
                    .background(Color(0x66000000)),
            ) {
                Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(24.dp))
            }
        } else {
            Box(
                modifier = Modifier
                    .size(46.dp)
                    .clip(CircleShape)
                    .background(Color(0x66000000)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(24.dp))
            }
        }
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            color = Color.White,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 58.dp),
        )
    }
}

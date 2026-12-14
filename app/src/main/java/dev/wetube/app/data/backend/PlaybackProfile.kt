package dev.wetube.app.data.backend

/**
 * The client identities a playback resolve can go through, in the order they
 * are tried.
 *
 * `IOS` leads because it answers with plain, un-throttled adaptive URLs for
 * every quality. Each call mints fresh URLs, so a recovery that lost an IOS
 * stream to a CDN 403 simply asks IOS again rather than dropping it.
 * `ANDROID` and `VR` follow as last resorts; both currently return no
 * directly playable URLs for most videos (SABR-only / bot-challenged).
 */
internal enum class PlaybackProfile { IOS, ANDROID, VR }

/**
 * What one playback resolve should do about a pending recovery request.
 *
 * The answer belongs to the call, not to the transport, because resolves overlap:
 * the Shorts section resolves the clips after the one on screen while the player
 * recovers from a URL the CDN just refused. A transport-wide "recover next"
 * flag is consumed by whichever resolve reaches it first, so the prefetch can
 * take the recovery meant for the player and then resolve a neighbour through
 * a path it never asked for.
 */
enum class PlaybackFallback {

    /**
     * Apply a pending
     * [dev.wetube.app.data.backend.TubeBackend.forcePlaybackFallback] request and
     * consume it; resolve normally when there is none.
     *
     * The default, and the route the full player takes: it asks before it
     * resolves instead of passing the answer.
     */
    Inherit,

    /**
     * This resolve is the recovery: bypass the short-lived player memo so the
     * response (and its media URLs) is minted fresh rather than replayed.
     */
    Force,

    /**
     * An ordinary resolve. It is neither affected by a pending request nor able
     * to consume one, which is what makes a prefetch harmless.
     */
    Never,
}

/**
 * What [request] does to a pending `forcePlaybackFallback()` request: [fallback]
 * says whether this resolve bypasses the player memo and asks for a fresh
 * response, and [keepArmed] whether the request is still waiting for the
 * resolve that asked for it.
 */
internal data class PlaybackFallbackPlan(val fallback: Boolean, val keepArmed: Boolean)

/**
 * Resolves one call's [request] against the request a caller armed with
 * `forcePlaybackFallback()` (see [PlaybackFallback]).
 *
 * Pure so the rule can be pinned without a transport: a prefetch must be able to
 * run in the middle of a recovery, so its call may not take an armed request and
 * may not be turned into one either.
 */
internal fun playbackFallbackPlan(
    request: PlaybackFallback,
    armed: Boolean,
): PlaybackFallbackPlan = when (request) {
    PlaybackFallback.Inherit -> PlaybackFallbackPlan(fallback = armed, keepArmed = false)
    PlaybackFallback.Force -> PlaybackFallbackPlan(fallback = true, keepArmed = false)
    PlaybackFallback.Never -> PlaybackFallbackPlan(fallback = false, keepArmed = armed)
}

/**
 * The order to try [PlaybackProfile]s in for one resolve.
 *
 * IOS always leads because it is the only client that currently returns
 * directly playable URLs. Each call mints fresh ones, so a recovery from a
 * CDN 403 simply asks IOS again rather than skipping it. ANDROID and VR
 * follow as last resorts.
 */
internal fun playbackProfileOrder(): List<PlaybackProfile> = PlaybackProfile.entries
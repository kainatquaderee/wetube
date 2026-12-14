package dev.wetube.app.data.backend

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the profile order playback resolves through.
 *
 * The order is the whole point of the failover: IOS leads because it is the
 * only client that currently returns directly playable URLs, and a recovery
 * from a refused URL asks IOS again (fresh URLs) rather than skipping it.
 * ANDROID and VR stay behind it as last resorts.
 */
class PlaybackProfileTest {

    @Test
    fun `the order leads with ios and keeps the rest`() {
        assertEquals(
            listOf(PlaybackProfile.IOS, PlaybackProfile.ANDROID, PlaybackProfile.VR),
            playbackProfileOrder(),
        )
    }

    @Test
    fun `ios stays in the order so a recovery can re-resolve through it`() {
        assertTrue(playbackProfileOrder().contains(PlaybackProfile.IOS))
    }

    // ----- who may take an armed fallback -----------------------------------

    @Test
    fun `an inheriting resolve takes an armed request and spends it`() {
        assertEquals(
            PlaybackFallbackPlan(fallback = true, keepArmed = false),
            playbackFallbackPlan(PlaybackFallback.Inherit, armed = true),
        )
    }

    @Test
    fun `an inheriting resolve without a request resolves normally`() {
        assertEquals(
            PlaybackFallbackPlan(fallback = false, keepArmed = false),
            playbackFallbackPlan(PlaybackFallback.Inherit, armed = false),
        )
    }

    @Test
    fun `a forced resolve falls back whether or not anything was armed`() {
        // The recovery passes the answer instead of asking for it, so it must
        // not depend on the flag still being there.
        assertEquals(
            PlaybackFallbackPlan(fallback = true, keepArmed = false),
            playbackFallbackPlan(PlaybackFallback.Force, armed = true),
        )
        assertEquals(
            PlaybackFallbackPlan(fallback = true, keepArmed = false),
            playbackFallbackPlan(PlaybackFallback.Force, armed = false),
        )
    }

    @Test
    fun `a prefetch neither takes an armed request nor is turned into one`() {
        // The whole point of the explicit parameter: a prefetch running in the
        // middle of a recovery must leave the request for the resolve that asked
        // for it, and must not fall back itself.
        assertEquals(
            PlaybackFallbackPlan(fallback = false, keepArmed = true),
            playbackFallbackPlan(PlaybackFallback.Never, armed = true),
        )
        assertEquals(
            PlaybackFallbackPlan(fallback = false, keepArmed = false),
            playbackFallbackPlan(PlaybackFallback.Never, armed = false),
        )
    }
}
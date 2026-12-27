package com.ts10.inspector.launcher

import org.junit.Assert.assertEquals
import org.junit.Test

class PlaybackStepTest {
    private fun step(
        hasSession: Boolean = false,
        buffering: Boolean = false,
        mediaButtonSent: Boolean = false,
        openedInPanel: Boolean = false,
        attempt: Int = 1,
        openAttempt: Int? = 3,
    ) = nextPlaybackStep(hasSession, buffering, mediaButtonSent, openedInPanel, attempt, openAttempt)

    @Test
    fun `without session it sends the media button once and then waits`() {
        assertEquals(PlaybackStep.MEDIA_BUTTON, step())
        assertEquals(PlaybackStep.WAIT, step(mediaButtonSent = true, attempt = 2))
    }

    @Test
    fun `a session that ignores play is opened in the panel`() {
        assertEquals(PlaybackStep.PLAY, step(hasSession = true, attempt = 2))
        assertEquals(PlaybackStep.OPEN_IN_PANEL, step(hasSession = true, attempt = 3))
        assertEquals(PlaybackStep.PLAY, step(hasSession = true, openedInPanel = true, attempt = 4))
    }

    @Test
    fun `buffering is left alone and the panel is not touched when not allowed`() {
        assertEquals(PlaybackStep.WAIT, step(hasSession = true, buffering = true, attempt = 5))
        assertEquals(PlaybackStep.PLAY, step(hasSession = true, attempt = 10, openAttempt = null))
    }
}

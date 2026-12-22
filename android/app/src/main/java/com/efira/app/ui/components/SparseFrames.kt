package com.efira.app.ui.components

import androidx.compose.runtime.MonotonicFrameClock
import kotlinx.coroutines.delay

/**
 * [clock] with a frame at most about every [everyMs], for an animation the eye follows no faster (rolling digits): each
 * frame of any animation redraws the whole window. Run the animation in `withContext` of it.
 */
internal class SparseFrames(private val clock: MonotonicFrameClock, private val everyMs: Long) : MonotonicFrameClock {
    override suspend fun <R> withFrameNanos(onFrame: (Long) -> R): R {
        // The frame after the pause comes up to a refresh later.
        delay(everyMs - REFRESH_MS)
        return clock.withFrameNanos(onFrame)
    }

    private companion object {
        const val REFRESH_MS = 8L
    }
}

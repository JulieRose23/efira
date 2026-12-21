package com.efira.app.ui.settings

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.tween
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.AndroidUiDispatcher
import androidx.compose.ui.platform.LocalHapticFeedback
import com.efira.app.core.Stored
import com.efira.app.ui.modem.LocalPageTap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Hides the identities that reveal where the phone is and whose it is: cell identities (PCI, TAC or LAC, eNB, gNB,
 * cell ID), site names from the loaded cell files, and the phone's own (TMSI, IP addresses). Pages write [DASH]
 * in their place ([hideId]). Toggled by [togglesHiddenIds] or [set]; kept between runs. Each identity shrinks to its
 * middle and into the dash, or grows back, over [TURN_MS]. The map is not affected: it shows the location anyway.
 *
 * With [inScreenshots] the identities stay on screen; pages mark them ([CoveredIds]) and [ScreenshotCover] covers them
 * wherever Android captures the screen.
 */
object HiddenIds {
    /** Shown for every hidden identity, whatever its length, so the length gives nothing away. */
    const val DASH = "–"

    /** Duration of the shrink into the dash and back. */
    private const val TURN_MS = 360

    private val hidden = mutableStateOf(false)

    /** Fraction of each identity shown: 1 all of it, 0 the dash, in between during a turn. */
    private val shown = mutableFloatStateOf(1f)
    private var stored: Stored<Boolean>? = null
    private val covered = mutableStateOf(false)
    private var storedCovered: Stored<Boolean>? = null
    private var turning: Job? = null

    /** Main thread with its frame clock, so a turn runs even when no page with identities is open. */
    private val scope by lazy { CoroutineScope(AndroidUiDispatcher.Main) }

    /** True while hidden or being hidden. Pages read [part] instead. */
    val on: Boolean get() = hidden.value

    /** True when hidden only in screenshots ([on] hides them on screen too). */
    val inScreenshots: Boolean get() = covered.value

    /** Covers failed on this phone, so hiding in screenshots hides on screen as well. */
    internal var uncoverable by mutableStateOf(false)

    fun setInScreenshots(value: Boolean) {
        covered.value = value
        storedCovered?.set(value)
    }

    /** Read in composition, so whatever writes [hideId] values recomposes on each frame of a turn. */
    internal val part: Float get() = shown.floatValue

    /** Loads the stored choices at app start, without animation. */
    fun attach(choice: Stored<Boolean>, inScreenshots: Stored<Boolean>) {
        stored = choice
        storedCovered = inScreenshots
        covered.value = inScreenshots.value
        hidden.value = choice.value
        shown.floatValue = if (choice.value) 0f else 1f
    }

    /** Hides or shows the identities, animated. */
    fun set(value: Boolean) = set(value, animated = true)

    internal fun set(value: Boolean, animated: Boolean) {
        hidden.value = value
        stored?.set(value)
        turning?.cancel()
        val target = if (value) 0f else 1f
        if (!animated) {
            shown.floatValue = target
            return
        }
        // Starts from the current value if a second double tap interrupts a turn.
        turning = scope.launch {
            animate(shown.floatValue, target, animationSpec = tween(TURN_MS, easing = FastOutSlowInEasing)) { now, _ -> shown.floatValue = now }
        }
    }
}

/**
 * [text] as pages write it: [HiddenIds.DASH] while hidden, its middle during a turn, marked for covering while hidden
 * only in screenshots.
 */
@JvmName("hideIdText")
fun hideId(text: String): String {
    val shown = middle(text, HiddenIds.part)
    return when {
        !HiddenIds.inScreenshots || !ScreenshotCover.supported || shown == HiddenIds.DASH -> shown
        HiddenIds.uncoverable -> HiddenIds.DASH
        else -> CoveredIds.mark(shown)
    }
}

/** Null stays null (shown as a dash). */
fun hideId(text: String?): String? = text?.let { hideId(it) }

/** [hideId] for a numeric identity (PCI, TMSI); null stays null. */
fun hideId(number: Number?): String? = hideId(number?.toString())

/**
 * A caption that goes whole while the identities are hidden (a site's address under its cell's row): its middle while it
 * turns, then nothing — not a dash. Marked as [hideId]'s while they are hidden in screenshots alone.
 */
fun hideCaption(text: String?): String? = text?.let { hideId(it).takeUnless { shown -> shown == HiddenIds.DASH && it != HiddenIds.DASH } }

/**
 * Applies [hideId] to each identity that follows its name in a line of text ("PCI: 748", "eNB 105005/0 · TAC 1498").
 * Channels and the network stay.
 */
fun hideIdsIn(text: String): String {
    if (HiddenIds.part >= 1f && !HiddenIds.inScreenshots) return text
    return NAMED_ID.replace(text) { it.groupValues[1] + hideId(it.groupValues[2]) }
}

private val NAMED_ID = Regex("""\b((?:PCI|PSC|BSIC|eNB|gNB|NCI|RNC|CID|CI|TAC|LAC|RAC):? )(\d+(?:/\d+)?)""")

/**
 * The middle [part] of [text]: all of it at 1, the dash at 0 ("21302", "130", "3", "–"). A middle of only spaces
 * becomes the dash, so the cell never blinks empty.
 */
internal fun middle(text: String, part: Float): String {
    if (part >= 1f) return text
    val kept = (text.length * part).roundToInt()
    if (kept <= 0) return HiddenIds.DASH
    val from = (text.length - kept) / 2
    return text.substring(from, from + kept).trim().ifEmpty { HiddenIds.DASH }
}

/** Double tap toggles [HiddenIds]; a single tap goes to [LocalPageTap] after the double-tap timeout. */
@Composable
fun Modifier.togglesHiddenIds(): Modifier {
    val pageTap = LocalPageTap.current
    val haptics = LocalHapticFeedback.current
    return pointerInput(pageTap, haptics) {
        detectTapGestures(
            onTap = { pageTap() },
            onDoubleTap = {
                val hide = !HiddenIds.on
                HiddenIds.set(hide)
                haptics.performHapticFeedback(if (hide) HapticFeedbackType.ToggleOn else HapticFeedbackType.ToggleOff)
            },
        )
    }
}

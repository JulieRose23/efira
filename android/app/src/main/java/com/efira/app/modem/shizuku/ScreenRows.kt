package com.efira.app.modem.shizuku

import android.accessibilityservice.AccessibilityServiceInfo
import android.annotation.SuppressLint
import android.app.UiAutomation
import android.graphics.Rect
import android.os.Build
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.view.accessibility.AccessibilityNodeInfo
import java.io.IOException

/** A row found on a display: its text and the centre of its bounds there, px. [clicked]: it took a click by itself. */
internal data class PressedRow(val text: String, val x: Int, val y: Int, val clicked: Boolean)

/**
 * Text rows on any display, read and clicked by the shell user through a UiAutomation of its own, as `uiautomator` makes
 * one; without that command's wait for an idle screen, which costs a second or two. A click goes to the row itself, not
 * through the input, so the focus stays where it is. A list's rows take one only if they were made while an
 * accessibility service was on, so this is opened before the list is. Only for the helper's process, and only while a
 * command needs it: Android has one UiAutomation at a time.
 */
@SuppressLint("NewApi", "PrivateApi", "SoonBlockedPrivateApi")
internal class ScreenRows {
    private val thread = HandlerThread("efira-sm-rows").apply { start() }
    private val automation: UiAutomation

    init {
        try {
            // getWindowsOnAllDisplays is Android 11's.
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) throw IOException("needs Android 11")
            val connection = Class.forName("android.app.UiAutomationConnection").getDeclaredConstructor().newInstance()
            automation = UiAutomation::class.java
                .getDeclaredConstructor(Looper::class.java, Class.forName("android.app.IUiAutomationConnection"))
                .apply { isAccessible = true }
                .newInstance(thread.looper, connection)
            // The user's own accessibility services go on working.
            UiAutomation::class.java.getMethod("connect", Int::class.javaPrimitiveType).invoke(automation, UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            automation.serviceInfo = automation.serviceInfo.apply { flags = flags or AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS }
        } catch (failure: Throwable) {
            thread.quitSafely()
            throw failure
        }
    }

    /** Clicks the row of [displayId] whose text [row] matches; null when none came. */
    fun press(displayId: Int, row: Regex): PressedRow? {
        val (node, bounds) = first(displayId) { it.text?.let(row::containsMatchIn) == true } ?: return null
        var target: AccessibilityNodeInfo? = node
        while (target != null && !target.isClickable) target = target.parent
        val clicked = target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        return PressedRow(node.text?.toString().orEmpty().trim(), bounds.centerX(), bounds.centerY(), clicked)
    }

    /** Where the `#` key of [dialer]'s pad is on [displayId], px; null when none came up. */
    fun poundKey(displayId: Int, dialer: String): Pair<Int, Int>? =
        first(displayId) { it.packageName == dialer && isPound(it) }?.let { (_, bounds) -> bounds.centerX() to bounds.centerY() }

    /** By its id as in AOSP's dialpad, else by what is written on it. */
    private fun isPound(node: AccessibilityNodeInfo): Boolean =
        node.viewIdResourceName?.endsWith(":id/pound") == true || node.text?.trim() == "#" || node.contentDescription?.trim() == "#"

    /** The first node of [displayId] that [wanted] takes, with its bounds there; null when none came. */
    private fun first(displayId: Int, wanted: (AccessibilityNodeInfo) -> Boolean): Pair<AccessibilityNodeInfo, Rect>? {
        val until = SystemClock.elapsedRealtime() + ROWS_WAIT_MS
        // The list of windows fills in a moment after it is first asked for.
        while (true) {
            for (window in automation.windowsOnAllDisplays.get(displayId).orEmpty()) {
                val node = window.root?.let { find(it, wanted, 0) } ?: continue
                val bounds = Rect().also(node::getBoundsInScreen)
                if (!bounds.isEmpty) return node to bounds
            }
            if (SystemClock.elapsedRealtime() >= until) return null
            Thread.sleep(ROWS_POLL_MS)
        }
    }

    private fun find(node: AccessibilityNodeInfo, wanted: (AccessibilityNodeInfo) -> Boolean, depth: Int): AccessibilityNodeInfo? {
        if (wanted(node)) return node
        if (depth >= DEEPEST) return null
        for (index in 0 until node.childCount) node.getChild(index)?.let { child -> find(child, wanted, depth + 1) }?.let { return it }
        return null
    }

    fun close() {
        runCatching { UiAutomation::class.java.getMethod("disconnect").invoke(automation) }
        thread.quitSafely()
    }

    private companion object {
        const val ROWS_WAIT_MS = 1_500L
        const val ROWS_POLL_MS = 50L
        const val DEEPEST = 24
    }
}

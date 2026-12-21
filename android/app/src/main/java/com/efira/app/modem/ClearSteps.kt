package com.efira.app.modem

import com.efira.app.modem.qc.RootFailure

/**
 * One text for the refusals of several forcing steps: each cause once, after the steps it refused in first order ("A,
 * B: cause; C: cause"), then the steps not sent. With a single step ([several] false) the cause alone.
 */
internal fun forcingFailures(failures: List<Pair<String, String>>, unsent: List<String>, several: Boolean): String? {
    if (failures.isEmpty()) return null
    val causes = failures.groupBy({ it.second }, { it.first }).entries.joinToString("; ") { (cause, names) ->
        if (several) names.joinToString(", ") + ": " + cause else cause
    }
    return causes + if (unsent.isEmpty()) "" else "; not sent: " + unsent.joinToString(", ")
}

/**
 * The steps of a "Clear all", each tried whatever the one before it did: a failure is kept under the step's name and
 * the next step runs. [RootFailure] (no root, or the helper cannot be reached) stops the rest, which would fail the
 * same way; they are named as not sent. Not thread-safe: one clear at a time.
 */
internal class ClearSteps {
    private val failures = ArrayList<Pair<String, String>>()
    private val unsent = ArrayList<String>()
    private var stopped = false
    private var tried = 0

    fun run(name: String, step: () -> Unit) {
        if (stopped) {
            unsent += name
            return
        }
        tried++
        try {
            step()
        } catch (failure: RootFailure) {
            failures += name to textOf(failure)
            stopped = true
        } catch (failure: Exception) {
            failures += name to textOf(failure)
        }
    }

    /** Every refusal in one text ([forcingFailures]); null when every step went through. */
    fun failure(): String? = forcingFailures(failures, unsent, several = tried + unsent.size > 1)

    private fun textOf(failure: Exception): String = failure.message ?: failure.javaClass.simpleName
}

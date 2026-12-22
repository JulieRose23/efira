package com.efira.app.modem.shizuku

import android.content.Context
import com.efira.app.R
import java.io.IOException

/**
 * A message about what non-root forcing did or could not do: a string resource ([text]) and its format arguments. An
 * argument may be another remark or a list, which reads "B3, B7 and B20".
 */
internal class Remark(val text: Int, vararg parts: Any?) {
    val parts: List<Any?> = parts.asList()

    override fun equals(other: Any?): Boolean = other is Remark && text == other.text && parts == other.parts

    override fun hashCode(): Int = parts.hashCode() xor text

    override fun toString(): String = (listOf<Any?>(text) + parts).joinToString(", ", "Remark(", ")")
}

/** A refused change: [remark] is the readable explanation, [detail] is the system's message for the log. */
internal open class Refusal(val remark: Remark, val detail: String? = null) : IOException(detail ?: remark.toString())

/** [remark] in the phone's language. */
internal fun Context.say(remark: Remark): String = getString(remark.text, *Array(remark.parts.size) { worded(remark.parts[it]) })

/** Formats one argument: a remark as its text, a list (of remarks too) as "a", "a and b", "a, b and c". */
private fun Context.worded(part: Any?): Any? = when (part) {
    is Remark -> say(part)
    is Collection<*> -> {
        val words = part.map { worded(it).toString() }
        if (words.size < 2) words.firstOrNull().orEmpty() else getString(R.string.shizuku_list_and, words.dropLast(1).joinToString(), words.last())
    }
    else -> part
}

/** The message for [failure]: a [Refusal]'s remark, else the system's message. */
internal fun Context.say(failure: Throwable): String = when (failure) {
    is Refusal -> say(failure.remark)
    is NoSuchCall -> getString(R.string.shizuku_no_call, failure.call)
    else -> failure.message ?: failure.javaClass.simpleName
}

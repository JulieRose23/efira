package com.efira.app.core

import java.io.InputStream
import java.nio.charset.Charset

private const val LF = 10
private const val CR = 13
private const val BLOCK = 1 shl 16

/** A first pass over a cell file: its size, the lines that are not empty, and its encoding. */
internal class CellFileSurvey(input: InputStream) {
    var bytes = 0L
        private set
    var lines = 0
        private set

    /** Valid UTF-8; otherwise the file is read as Windows-1251 (Excel CSV on a Cyrillic Windows). */
    var utf8 = true
        private set

    init {
        val block = ByteArray(BLOCK)
        var inLine = false
        // The bytes a character still needs, and the range of the next (RFC 3629, section 4).
        var need = 0
        var low = 0x80
        var high = 0xBF
        while (true) {
            val read = input.read(block)
            if (read < 0) break
            bytes += read
            for (at in 0 until read) {
                val byte = block[at].toInt() and 0xFF
                if (byte == LF || byte == CR) inLine = false else if (!inLine) {
                    inLine = true
                    lines++
                }
                if (need == 0 && byte < 0x80 || !utf8) continue
                if (need > 0) {
                    if (byte in low..high) need-- else utf8 = false
                    low = 0x80
                    high = 0xBF
                } else when (byte) {
                    in 0xC2..0xDF -> need = 1
                    in 0xE0..0xEF -> {
                        need = 2
                        if (byte == 0xE0) low = 0xA0
                        if (byte == 0xED) high = 0x9F
                    }
                    in 0xF0..0xF4 -> {
                        need = 3
                        if (byte == 0xF0) low = 0x90
                        if (byte == 0xF4) high = 0x8F
                    }
                    else -> utf8 = false
                }
            }
        }
        if (need > 0) utf8 = false
    }
}

/** The lines of a cell file but its empty ones and comments (#), each decoded into the same buffer. */
internal class CellFileLines(private val input: InputStream, private val survey: CellFileSurvey, private val progress: (Float) -> Unit) {
    /** The line's characters, the first [length] of them. */
    var chars = CharArray(512)
        private set
    var length = 0
        private set

    private val block = ByteArray(BLOCK)
    private var at = 0
    private var filled = 0
    private var readBytes = 0L
    private var firstLine = true

    fun text(): String = String(chars, 0, length)

    /** Moves to the next line; false at the end of the file. */
    fun next(): Boolean {
        while (read()) {
            if (firstLine) {
                firstLine = false
                if (length > 0 && chars[0] == BOM) {
                    chars.copyInto(chars, 0, 1, length)
                    length--
                }
            }
            var start = 0
            while (start < length && chars[start].isWhitespace()) start++
            if (start < length && chars[start] != '#') return true
        }
        return false
    }

    private fun read(): Boolean {
        length = 0
        var any = false
        while (at < filled || fill()) {
            any = true
            val byte = block[at++].toInt()
            when {
                byte == LF || byte == CR -> return true
                byte >= 0 -> put(byte.toChar())
                survey.utf8 -> wide(byte and 0xFF)
                else -> put(CP1251[byte and 0x7F])
            }
        }
        return any
    }

    private fun fill(): Boolean {
        at = 0
        filled = input.read(block).coerceAtLeast(0)
        readBytes += filled
        if (survey.bytes > 0) progress((readBytes.toFloat() / survey.bytes).coerceAtMost(1f))
        return filled > 0
    }

    /** A character of several UTF-8 bytes, [lead] the first; the survey has found them valid. */
    private fun wide(lead: Int) {
        var left = if (lead >= 0xF0) 3 else if (lead >= 0xE0) 2 else 1
        var code = lead and (0x3F shr left)
        while (left-- > 0 && (at < filled || fill())) code = (code shl 6) or (block[at++].toInt() and 0x3F)
        if (code < 0x10000) put(code.toChar()) else {
            put(Character.highSurrogate(code))
            put(Character.lowSurrogate(code))
        }
    }

    private fun put(char: Char) {
        if (length == chars.size) {
            // No line of a cell file is this long: the rest of it is dropped.
            if (length >= LONGEST) return
            chars = chars.copyOf(length * 2)
        }
        chars[length++] = char
    }

    private companion object {
        const val BOM = '﻿'
        const val LONGEST = 1 shl 16

        /** Windows-1251's upper half. */
        val CP1251: CharArray = String(ByteArray(128) { (it + 128).toByte() }, Charset.forName("windows-1251")).toCharArray()
    }
}

/** A line cut into fields: ranges of its characters, so that no string is made for a number. [columns]: how many are read. */
internal class CellFileFields(columns: Int) {
    var chars = CharArray(0)
        private set
    private var unquoted = CharArray(0)
    private val starts = IntArray(columns)
    private val ends = IntArray(columns)

    /** Fields the line has, of the first [starts]' size. */
    var count = 0
        private set

    /** The field [find] has found, in [chars]. */
    var from = 0
        private set
    var to = 0
        private set

    /** With [quotes], a double-quoted field may hold the separator, and "" is a quote. */
    fun cut(line: CharArray, length: Int, separator: Char, quotes: Boolean) {
        chars = line
        count = 0
        var start = 0
        for (at in 0 until length) {
            val char = line[at]
            if (quotes && char == '"') return cutQuoted(line, length, separator)
            if (char != separator) continue
            if (!put(start, at)) return
            start = at + 1
        }
        put(start, length)
    }

    private fun cutQuoted(line: CharArray, length: Int, separator: Char) {
        if (unquoted.size < length) unquoted = CharArray(length)
        chars = unquoted
        count = 0
        var size = 0
        var start = 0
        var quoted = false
        var at = 0
        while (at < length) {
            val char = line[at]
            when {
                quoted && char == '"' && at + 1 < length && line[at + 1] == '"' -> {
                    unquoted[size++] = '"'
                    at++
                }
                char == '"' -> quoted = !quoted
                !quoted && char == separator -> {
                    if (!put(start, size)) return
                    start = size
                }
                else -> unquoted[size++] = char
            }
            at++
        }
        put(start, size)
    }

    private fun put(start: Int, end: Int): Boolean {
        if (count < starts.size) {
            starts[count] = start
            ends[count++] = end
        }
        return count < starts.size
    }

    /** Finds a column's field, without the spaces and quotes around it; false if it is empty or not there (−1 too). */
    fun find(column: Int): Boolean {
        if (column < 0 || column >= count) return false
        from = starts[column]
        to = ends[column]
        trim()
        if (to - from >= 2 && chars[from] == '"' && chars[to - 1] == '"') {
            from++
            to--
        }
        return to > from
    }

    /** Narrows the found field to [start]..[end] (exclusive), without the spaces around; false if nothing is left. */
    fun narrow(start: Int, end: Int): Boolean {
        from = start
        to = end
        trim()
        return to > from
    }

    private fun trim() {
        while (from < to && chars[from].isWhitespace()) from++
        while (to > from && chars[to - 1].isWhitespace()) to--
    }

    fun text(column: Int): String? = if (find(column)) String(chars, from, to - from) else null

    /** A whole number, also written as a decimal ("12345.0", as Excel does) or in hex ("0x1F"); −1 if there is none. */
    fun long(column: Int): Long {
        if (!find(column)) return -1
        val negative = chars[from] == '-'
        var at = if (negative) from + 1 else from
        if (to - at in 1..18) {
            var value = 0L
            while (at < to && chars[at] in '0'..'9') value = value * 10 + (chars[at++] - '0')
            if (at == to) return if (negative) -value else value
        }
        return longOf(String(chars, from, to - from)) ?: -1
    }

    private fun longOf(text: String): Long? {
        val clean = text.trim()
        clean.toLongOrNull()?.let { return it }
        if (clean.startsWith("0x", ignoreCase = true)) return clean.drop(2).toLongOrNull(16)
        val number = clean.replace(',', '.').toDoubleOrNull() ?: return null
        return if (number == Math.floor(number) && number >= 0) number.toLong() else null
    }

    /** A number, NaN if there is none; with [comma], a decimal comma is read too. */
    fun double(column: Int, comma: Boolean): Double {
        if (!find(column)) return Double.NaN
        val negative = chars[from] == '-'
        var at = if (negative) from + 1 else from
        var value = 0L
        var digits = 0
        var point = -1
        // Up to 15 digits over a power of ten is exact, as Double.parseDouble gives it.
        while (at < to && digits <= 15) {
            val char = chars[at]
            if (char in '0'..'9') {
                value = value * 10 + (char - '0')
                digits++
            } else if (point < 0 && (char == '.' || comma && char == ',')) point = digits else break
            at++
        }
        if (at == to && digits in 1..15) return (value / TENS[if (point < 0) 0 else digits - point]).let { if (negative) -it else it }
        val text = String(chars, from, to - from)
        return (if (comma) text.replace(',', '.') else text).toDoubleOrNull() ?: Double.NaN
    }

    private companion object {
        val TENS = DoubleArray(16).also { tens ->
            var ten = 1L
            for (at in tens.indices) {
                tens[at] = ten.toDouble()
                ten *= 10
            }
        }
    }
}

/** What [read] makes of a text, kept per distinct text: the same few come a million times. */
internal class Known<T>(private val read: (String) -> T) {
    private val texts = TextTable()
    private val values = ArrayList<T>()

    /** For the field [fields] has found. */
    fun of(fields: CellFileFields): T {
        val id = texts.idOf(fields.chars, fields.from, fields.to)
        if (id == values.size) values += read(texts[id])
        return values[id]
    }
}
